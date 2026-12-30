package io.hafa.mideakt

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory
import kotlin.random.Random

/**
 * Thrown when a version-3 device turns down the token, or answers with a reply the key
 * can't verify: the token/key pair is wrong for this device, and trying again won't help.
 */
class HandshakeRejectedException(message: String) : ProtocolException(message)

/**
 * When this process last closed a connection to each address, or gave up on one that timed
 * out while opening, shared by every [MideaConnection].
 */
internal object LastClosed {
    private val nanoTimes = ConcurrentHashMap<InetSocketAddress, Long>()

    /** Notes that a connection to [address] closed just now. */
    fun record(address: InetSocketAddress) {
        nanoTimes[address] = System.nanoTime()
    }

    /** How much of [delayMs] is left since the last close to [address]; 0 if there was none. */
    fun remainingMs(address: InetSocketAddress, delayMs: Int): Long {
        val closedAt = nanoTimes[address] ?: return 0
        return (delayMs - (System.nanoTime() - closedAt) / 1_000_000).coerceAtLeast(0)
    }

    /** Waits until [delayMs] have passed since the last close to [address]. */
    fun await(address: InetSocketAddress, delayMs: Int) {
        var remaining = remainingMs(address, delayMs)
        while (remaining > 0) {
            Thread.sleep(remaining)
            remaining = remainingMs(address, delayMs)
        }
    }
}

/**
 * Blocking TCP transport for the Midea LAN protocol. [version] 3 uses the "8370"
 * framing with the key handshake; version 2 uses the unauthenticated `0x5A5A`
 * framing directly (no handshake). [connect] first waits until [reconnectDelayMs] have
 * passed since the last connection to the same host and port closed or timed out while
 * opening. Call from a background thread/coroutine; not thread-safe.
 */
@Suppress("TooManyFunctions")
internal class MideaConnection(
    private val host: String,
    private val port: Int,
    private val deviceId: Long,
    private val version: Int,
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    private val reconnectDelayMs: Int = 0,
) {
    private var socket: Socket? = null
    private var address: InetSocketAddress? = null
    private var pushback: PushbackInputStream? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var packetId = 0
    private var localKey: ByteArray? = null

    fun connect(connectTimeoutMs: Int = 6000, readTimeoutMs: Int = 6000) {
        val newAddress = InetSocketAddress(host, port)
        LastClosed.await(newAddress, reconnectDelayMs)
        val newSocket = socketFactory.createSocket()
        try {
            newSocket.connect(newAddress, connectTimeoutMs)
        } catch (e: SocketTimeoutException) {
            // the device may have accepted the connection anyway
            newSocket.close()
            LastClosed.record(newAddress)
            throw e
        }
        socket = newSocket
        address = newAddress
        newSocket.soTimeout = readTimeoutMs
        val newPushback = PushbackInputStream(newSocket.getInputStream())
        pushback = newPushback
        input = DataInputStream(newPushback)
        output = newSocket.getOutputStream()
    }

    fun disconnect() {
        try { socket?.close() } catch (_: Exception) {}
        address?.let(LastClosed::record)
        socket = null; address = null; pushback = null; input = null; output = null; localKey = null
    }

    /** Runs the key handshake; throws [HandshakeRejectedException] when the pair is wrong for the device. */
    @Suppress("ThrowsCount")
    fun authenticate(token: ByteArray, key: ByteArray) {
        writeRaw(encodeHandshake(token))
        val packet = readPacket()
        if (packet.size >= 6 && packet[5].toInt() and 0xF == 0xF) {
            throw HandshakeRejectedException("device rejected the token")
        }
        val data = process(packet)
        if (data.size != 64) throw ProtocolException("invalid handshake length")
        val payload = data.copyOfRange(0, 32)
        val receivedHash = data.copyOfRange(32, 64)
        val decrypted = Crypto.decryptCBC(key, payload)
        if (!Crypto.sha256(decrypted).contentEquals(receivedHash)) {
            throw HandshakeRejectedException("handshake reply doesn't verify against the key")
        }
        localKey = Crypto.xor(decrypted, key)
    }

    fun sendApplicationFrame(frame: ByteArray) {
        val packet = V2Packet.encode(deviceId, frame)
        // V3 wraps the 0x5A5A packet in the encrypted 8370 layer; V2 sends it bare.
        writeRaw(if (version >= 3) encodeEncrypted(packet) else packet)
    }

    fun readApplicationFrame(): ByteArray =
        if (version >= 3) V2Packet.decode(process(readPacket())) else V2Packet.decode(readV2Packet())

    /** Bytes already received and waiting to be read, without blocking. */
    fun bytesAvailable(): Int = input?.available() ?: 0

    /**
     * Whether a frame, or the start of one, is waiting to be read, blocking for about a
     * millisecond if not. Throws an [IOException] if the device has closed the connection.
     */
    @Suppress("ThrowsCount")
    fun hasUnreadBytes(): Boolean {
        val openSocket = socket ?: throw ProtocolException("not connected")
        val stream = pushback ?: throw ProtocolException("not connected")
        val readTimeoutMs = openSocket.soTimeout
        openSocket.soTimeout = 1
        try {
            val next = stream.read()
            if (next < 0) throw EOFException("the device closed the connection")
            stream.unread(next)
            return true
        } catch (_: SocketTimeoutException) {
            return false
        } finally {
            openSocket.soTimeout = readTimeoutMs
        }
    }

    private fun nextPacketId(): Int {
        val id = packetId
        packetId = (packetId + 1) and 0xFFF
        return id
    }

    private fun be16(value: Int): ByteArray =
        byteArrayOf(((value shr 8) and 0xFF).toByte(), (value and 0xFF).toByte())

    private fun encodeHandshake(token: ByteArray): ByteArray {
        val id = nextPacketId()
        val header = byteArrayOf(0x83.toByte(), 0x70) + be16(token.size) + byteArrayOf(0x20, 0x00)
        return header + be16(id) + token
    }

    private fun encodeEncrypted(data: ByteArray): ByteArray {
        val key = localKey ?: throw ProtocolException("not authenticated")
        val id = nextPacketId()
        val remainder = (data.size + 2) % 16
        val pad = if (remainder != 0) 16 - remainder else 0
        val length = data.size + pad + 32
        val header = byteArrayOf(0x83.toByte(), 0x70) + be16(length) +
            byteArrayOf(0x20, ((pad shl 4) or 0x06).toByte())
        val payload = be16(id) + data + Random.nextBytes(pad)
        val hash = Crypto.sha256(header + payload)
        return header + Crypto.encryptCBC(key, payload) + hash
    }

    @Suppress("ThrowsCount")
    private fun process(packet: ByteArray): ByteArray {
        if (packet.size < 6 || packet[0].toInt() and 0xFF != 0x83 || packet[1].toInt() and 0xFF != 0x70) {
            throw ProtocolException("bad start of packet")
        }
        if (packet[4].toInt() and 0xFF != 0x20) throw ProtocolException("bad magic byte")
        return when (packet[5].toInt() and 0xF) {
            0x1 -> packet.copyOfRange(8, packet.size)  // handshake: 6 header + 2 packet id
            0x3 -> {
                if (packet.size < 38) throw ProtocolException("short packet")  // 6 header + 32 hash
                val key = localKey ?: throw ProtocolException("not authenticated")
                val header = packet.copyOfRange(0, 6)
                val encrypted = packet.copyOfRange(6, packet.size - 32)
                val receivedHash = packet.copyOfRange(packet.size - 32, packet.size)
                val decrypted = Crypto.decryptCBC(key, encrypted)
                if (!Crypto.sha256(header + decrypted).contentEquals(receivedHash)) {
                    throw ProtocolException("response hash mismatch")
                }
                val pad = (header[5].toInt() and 0xFF) shr 4
                if (decrypted.size < 2 + pad) throw ProtocolException("short packet")
                decrypted.copyOfRange(2, decrypted.size - pad)
            }
            0xF -> throw ProtocolException("error packet received")
            else -> throw ProtocolException("unexpected packet type")
        }
    }

    private fun readPacket(): ByteArray {
        val stream = input ?: throw ProtocolException("not connected")
        val header = ByteArray(6)
        stream.readFully(header)
        if (header[0].toInt() and 0xFF != 0x83 || header[1].toInt() and 0xFF != 0x70) {
            throw ProtocolException("bad start of packet in stream")
        }
        val total = (((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)) + 8
        val rest = ByteArray(total - 6)
        stream.readFully(rest)
        return header + rest
    }

    /** Reads one bare `0x5A5A` packet (V2 transport); its length lives at bytes 4-5, little-endian. */
    @Suppress("ThrowsCount")
    private fun readV2Packet(): ByteArray {
        val stream = input ?: throw ProtocolException("not connected")
        val header = ByteArray(6)
        stream.readFully(header)
        if (header[0].toInt() and 0xFF != 0x5A || header[1].toInt() and 0xFF != 0x5A) {
            throw ProtocolException("bad start of packet in stream")
        }
        val length = (header[4].toInt() and 0xFF) or ((header[5].toInt() and 0xFF) shl 8)
        if (length < 6) throw ProtocolException("packet truncated")
        val rest = ByteArray(length - 6)
        stream.readFully(rest)
        return header + rest
    }

    private fun writeRaw(data: ByteArray) {
        val stream = output ?: throw ProtocolException("not connected")
        stream.write(data)
        stream.flush()
    }
}
