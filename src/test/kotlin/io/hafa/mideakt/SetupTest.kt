package io.hafa.mideakt

import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SetupTest {
    private val device = DiscoveredDevice(1, "10.0.0.7", 6444, 3, "ac", null)

    @Test
    fun reportsNoDevices() {
        val error = assertFailsWith<SetupException> { Setup.run(devices = emptyList()) }
        assertTrue(error.failures.isEmpty())
    }

    /** Without an account, a version-3 device fails on its own and the failure names it. */
    @Test
    fun versionThreeNeedsAnAccount() {
        val error = assertFailsWith<SetupException> { Setup.run(devices = listOf(device)) }
        assertEquals(listOf(device), error.failures.map { it.device })
        assertIs<AccountRequiredException>(error.failures.single().error)
    }

    /** A rejected pair yields to a cloud error, since the other pair never got checked. */
    @Test
    fun cloudErrorBeatsRejection() {
        val cloudError = CloudException("no key", 1)
        assertEquals(cloudError, Setup.credentialsError(null, cloudError, HandshakeRejectedException("no"), null))
    }

    /** A rejected pair yields to a timed-out check of the other pair. */
    @Test
    fun checkErrorBeatsRejection() {
        val timeout = SocketTimeoutException("slow")
        assertEquals(timeout, Setup.credentialsError(timeout, null, HandshakeRejectedException("no"), null))
    }

    /** A failed check of a returned pair says more than a fetch that failed. */
    @Test
    fun checkErrorBeatsCloudError() {
        val timeout = SocketTimeoutException("slow")
        assertEquals(timeout, Setup.credentialsError(timeout, CloudException("no key", 1), null, null))
    }

    /** With every returned pair rejected and no fetch failing, the rejection stands. */
    @Test
    fun rejectionWhenEveryPairRejected() {
        val rejection = HandshakeRejectedException("no")
        assertEquals(rejection, Setup.credentialsError(null, null, rejection, null))
    }

    /** A pair the cloud doesn't have for one byte order doesn't hide a rejection of the other. */
    @Test
    fun rejectionBeatsMissingPair() {
        val rejection = HandshakeRejectedException("no")
        assertEquals(rejection, Setup.credentialsError(null, null, rejection, KeyNotFoundException("none")))
    }

    /** With no pair for either byte order, the missing pair is reported. */
    @Test
    fun missingPairWhenNoneReturned() {
        val missing = KeyNotFoundException("none")
        assertEquals(missing, Setup.credentialsError(null, null, null, missing))
    }

    /** A pair returned for one byte order means the account owns the device, so its rejection stands. */
    @Test
    fun rejectionBeatsNotInAccount() {
        val rejection = HandshakeRejectedException("no")
        assertEquals(rejection, Setup.credentialsError(null, DeviceNotInAccountException("no"), rejection, null))
    }

    /** With no pair returned, not being in the account stands. */
    @Test
    fun notInAccountWithoutPair() {
        val notInAccount = DeviceNotInAccountException("no")
        assertEquals(notInAccount, Setup.credentialsError(null, notInAccount, null, KeyNotFoundException("none")))
    }

    private val firstPair = ByteArray(64) { 1 } to ByteArray(32) { 1 }
    private val secondPair = ByteArray(64) { 2 } to ByteArray(32) { 2 }

    /** Reads one packet from a version-3 client, or null once it has disconnected. */
    private fun readPacket(input: InputStream): ByteArray? {
        val header = input.readNBytes(6)
        if (header.size < 6) return null
        val length = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        return header + input.readNBytes(length + 2)
    }

    /** Acts as a version-3 device that accepts only [secondPair] and answers queries with its state. */
    private fun acceptSecondPair(socket: Socket) {
        val output = socket.getOutputStream()
        val handshake = readPacket(socket.getInputStream()) ?: return
        val (token, key) = secondPair
        if (!handshake.copyOfRange(8, handshake.size).contentEquals(token)) {
            output.write("83700002200f00000000".hexToByteArray())
            return
        }
        val secret = ByteArray(32) { 3 }
        output.write("8370004020010000".hexToByteArray() + Crypto.encryptCBC(key, secret) + Crypto.sha256(secret))
        val localKey = Crypto.xor(secret, key)
        while (readPacket(socket.getInputStream()) != null) {
            val packet = V2Packet.encode(1, stateResponse(0x46))
            val padding = (16 - (packet.size + 2) % 16) % 16
            val length = packet.size + padding + 32
            val header = "8370".hexToByteArray() +
                byteArrayOf((length shr 8).toByte(), length.toByte(), 0x20, ((padding shl 4) or 0x3).toByte())
            val payload = ByteArray(2) + packet + ByteArray(padding)
            output.write(header + Crypto.encryptCBC(localKey, payload) + Crypto.sha256(header + payload))
        }
    }

    /** Checks [firstPair], then [secondPair], against the device on [port]. */
    private fun checkPairs(
        port: Int,
        factory: CountingFactory = CountingFactory(),
        reconnectDelayMs: Int = MideaClient.DEFAULT_RECONNECT_DELAY_MS,
    ): DeviceCredentials {
        val local = DiscoveredDevice(1, "127.0.0.1", port, 3, "ac", null)
        return Setup.acceptedCredentials(local, { Setup.checked(it, factory, reconnectDelayMs) }) { bigEndian ->
            if (bigEndian) secondPair else firstPair
        }
    }

    /** By default, the second key waits for the device to free the first key's connection. */
    @Test
    fun secondKeyWaits() {
        withDevice(busyMs = 500, ::acceptSecondPair) { port ->
            val factory = CountingFactory()
            assertContentEquals(secondPair.first, checkPairs(port, factory).token)
            assertEquals(2, factory.created)
        }
    }

    /** With no delay, the second key is checked while the device is still busy. */
    @Test
    fun secondKeyDoesNotWaitWithoutDelay() {
        withDevice(busyMs = 10_000, ::acceptSecondPair) { port ->
            assertFailsWith<IOException> { checkPairs(port, reconnectDelayMs = 0) }
        }
    }

    /** Interrupting the wait before the second key ends setup without another connection. */
    @Test
    fun interruptedWaitEndsKeyCheck() {
        val rejected = AtomicInteger()
        val failure = AtomicReference<Throwable>()
        val factory = CountingFactory()
        withDevice(serve = { acceptSecondPair(it); rejected.incrementAndGet() }) { port ->
            val setup = thread {
                failure.set(runCatching { checkPairs(port, factory, reconnectDelayMs = 60_000) }.exceptionOrNull())
            }
            while (rejected.get() == 0) Thread.sleep(10)
            setup.interrupt()
            setup.join(5_000)
            assertFalse(setup.isAlive)
        }
        assertIs<InterruptedException>(failure.get())
        assertEquals(1, factory.created)
    }

    /** An interrupted check of the first key ends setup before the second. */
    @Test
    fun interruptedFirstKeySkipsSecond() {
        var checks = 0
        assertFailsWith<InterruptedException> {
            Setup.acceptedCredentials(device, { checks++; throw InterruptedException() }) { firstPair }
        }
        assertEquals(1, checks)
    }

    /** Interrupting a run ends it and its device checks, rather than reporting failed devices. */
    @Test
    fun interruptedRunEnds() {
        withDevice(serve = {}) { port ->
            MideaConnection("127.0.0.1", port, 1, 2).run {
                connect()
                disconnect()
            }
            val old = DiscoveredDevice(1, "127.0.0.1", port, 2, "ac", null)
            val factory = CountingFactory()
            Thread.currentThread().interrupt()
            assertFailsWith<InterruptedException> {
                Setup.run(listOf(old), factory, reconnectDelayMs = 60_000)
            }
            assertEquals(0, factory.created)
        }
    }

    /** Each key that can't connect is tried once. */
    @Test
    fun refusedKeysAreNotRetried() {
        val factory = CountingFactory(ConnectException("refused"), SocketTimeoutException("slow"))
        assertFailsWith<SocketTimeoutException> { checkPairs(1, factory, reconnectDelayMs = 0) }
        assertEquals(2, factory.created)
    }
}
