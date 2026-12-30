package io.hafa.mideakt

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectionTest {
    /** A device that answers the handshake with an error packet has turned the token down. */
    @Test
    fun handshakeErrorPacketIsRejection() {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val device = thread {
                server.accept().use { socket ->
                    socket.getInputStream().read(ByteArray(256))
                    socket.getOutputStream().write(
                        byteArrayOf(0x83.toByte(), 0x70, 0x00, 0x02, 0x20, 0x0F, 0x00, 0x00, 0x00, 0x00),
                    )
                    runCatching { socket.getInputStream().read() }
                }
            }
            val connection = MideaConnection("127.0.0.1", server.localPort, 1, 3)
            connection.connect()
            assertFailsWith<HandshakeRejectedException> { connection.authenticate(ByteArray(64), ByteArray(32)) }
            connection.disconnect()
            device.join(5_000)
        }
    }

    /** The connection makes its socket with the given factory. */
    @Test
    fun connectUsesSocketFactory() {
        val factory = CountingFactory()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val connection = MideaConnection("127.0.0.1", server.localPort, 1, 3, factory)
            connection.connect()
            connection.disconnect()
        }
        assertEquals(1, factory.created)
    }

    private fun connectAndClose(port: Int, reconnectDelayMs: Int = 0) {
        val connection = MideaConnection("127.0.0.1", port, 1, 2, reconnectDelayMs = reconnectDelayMs)
        connection.connect()
        connection.disconnect()
    }

    private fun remainingMs(port: Int) = LastClosed.remainingMs(InetSocketAddress("127.0.0.1", port), 60_000)

    /** A connection waits out the delay, which can be longer than the connect timeout. */
    @Test
    fun connectWaitsOutTheDelay() {
        withDevice(serve = {}) { port ->
            val startedAt = System.nanoTime()
            connectAndClose(port)
            val connection = MideaConnection("127.0.0.1", port, 1, 2, reconnectDelayMs = 600)
            connection.connect(connectTimeoutMs = 300)
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            connection.disconnect()
            assertTrue(elapsedMs >= 600, "connected after $elapsedMs ms")
        }
    }

    /** Closing a connection to one port doesn't delay one to another. */
    @Test
    fun otherPortDoesNotWait() {
        withDevice(serve = {}) { closedPort ->
            withDevice(serve = {}) { otherPort ->
                connectAndClose(closedPort)
                assertTrue(remainingMs(closedPort) > 0)
                assertEquals(0, remainingMs(otherPort))
            }
        }
    }

    /** Disconnecting again doesn't restart the delay. */
    @Test
    fun repeatedDisconnectKeepsTheTime() {
        withDevice(serve = {}) { port ->
            val connection = MideaConnection("127.0.0.1", port, 1, 2)
            connection.connect()
            connection.disconnect()
            Thread.sleep(200)
            connection.disconnect()
            assertTrue(remainingMs(port) <= 59_800)
        }
    }

    /** A connect that times out makes the next one wait, as the device may have accepted it. */
    @Test
    fun timedOutConnectionStartsTheDelay() {
        withDevice(serve = {}) { port ->
            val startedAt = System.nanoTime()
            val factory = CountingFactory(SocketTimeoutException("slow"))
            val connection = MideaConnection("127.0.0.1", port, 1, 2, factory, reconnectDelayMs = 600)
            assertFailsWith<SocketTimeoutException> { connection.connect() }
            connection.connect()
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            connection.disconnect()
            assertTrue(elapsedMs >= 600, "connected after $elapsedMs ms")
        }
    }

    /** A refused connection doesn't start the delay. */
    @Test
    fun refusedConnectionDoesNotStartTheDelay() {
        val address = InetSocketAddress("127.0.0.1", 1)
        val connection = MideaConnection("127.0.0.1", 1, 1, 2, CountingFactory(ConnectException("refused")))
        assertFailsWith<ConnectException> { connection.connect() }
        connection.disconnect()
        assertEquals(0, LastClosed.remainingMs(address, 60_000))
    }

    /** Interrupting the wait throws without making a socket. */
    @Test
    fun interruptedWaitDoesNotConnect() {
        withDevice(serve = {}) { port ->
            connectAndClose(port)
            val factory = CountingFactory()
            val connection = MideaConnection("127.0.0.1", port, 1, 2, factory, reconnectDelayMs = 60_000)
            Thread.currentThread().interrupt()
            assertFailsWith<InterruptedException> { connection.connect() }
            assertEquals(0, factory.created)
        }
    }

    /** Checking for unread bytes leaves them in place and keeps the read timeout, even if infinite. */
    @Test
    fun unreadBytesCheckLeavesNoTrace() {
        for (readTimeoutMs in listOf(0, 4_000)) {
            val serve = { socket: Socket ->
                socket.getInputStream().read()
                socket.getOutputStream().write(V2Packet.encode(1, stateResponse(0x46)))
                socket.getInputStream().read(ByteArray(1024))
                Unit
            }
            withDevice(serve = serve) { port ->
                val factory = CountingFactory()
                val connection = MideaConnection("127.0.0.1", port, 1, 2, factory)
                connection.connect(readTimeoutMs = readTimeoutMs)
                val socket = factory.lastSocket!!
                assertFalse(connection.hasUnreadBytes())
                assertEquals(readTimeoutMs, socket.soTimeout)
                socket.getOutputStream().write(1)
                while (!connection.hasUnreadBytes()) Thread.sleep(5)
                assertTrue(connection.hasUnreadBytes())
                assertEquals(readTimeoutMs, socket.soTimeout)
                assertContentEquals(stateResponse(0x46), connection.readApplicationFrame())
                connection.disconnect()
            }
        }
    }

    /** Checking for unread bytes throws once the device has closed the connection. */
    @Test
    fun unreadBytesCheckNoticesClose() {
        withDevice(serve = {}) { port ->
            val connection = MideaConnection("127.0.0.1", port, 1, 2)
            connection.connect()
            assertFailsWith<IOException> { while (true) { connection.hasUnreadBytes() } }
            connection.disconnect()
        }
    }
}
