package io.hafa.mideakt

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory
import kotlin.concurrent.thread

/** A captured 0xC0 response, with [setting] as its mode and temperature byte. */
internal fun stateResponse(setting: Byte): ByteArray {
    val frame = "aa23ac00000000000303c00146507f7f000000000064580000000000000000000000001a".hexToByteArray()
    frame[12] = setting
    frame[frame.size - 1] = Frame.checksum(frame, 1, frame.size - 1).toByte()
    return frame
}

/**
 * Runs [block] with the port of a local device that handles one connection at a time with
 * [serve], and drops any that arrive within [busyMs] of the last one ending.
 */
internal fun <T> withDevice(busyMs: Long = 0, serve: (Socket) -> Unit, block: (port: Int) -> T): T =
    ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
        thread(isDaemon = true) {
            var endedAt: Long? = null
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        val sinceEndMs = endedAt?.let { (System.nanoTime() - it) / 1_000_000 }
                        if (sinceEndMs == null || sinceEndMs >= busyMs) {
                            try {
                                serve(socket)
                            } finally {
                                endedAt = System.nanoTime()
                            }
                        }
                    }
                } catch (_: IOException) {
                    // the client or the server closed
                }
            }
        }
        block(server.localPort)
    }

/** Makes sockets, failing the nth connection with the nth of [errors], if there is one. */
internal class CountingFactory(private vararg val errors: IOException?) : SocketFactory() {
    var created = 0

    /** The last socket made that wasn't set to fail. */
    var lastSocket: Socket? = null

    override fun createSocket(): Socket {
        val error = errors.getOrNull(created++) ?: return Socket().also { lastSocket = it }
        return object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) = throw error
        }
    }

    override fun createSocket(host: String, port: Int): Socket = error("unused")
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        error("unused")
    override fun createSocket(host: InetAddress, port: Int): Socket = error("unused")
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        error("unused")
}
