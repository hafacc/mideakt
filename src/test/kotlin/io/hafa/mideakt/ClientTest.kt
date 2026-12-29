package io.hafa.mideakt

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ClientTest {
    /** A captured 0xC0 response, with [setting] as its mode and temperature byte. */
    private fun stateResponse(setting: Byte): ByteArray {
        val frame = "aa23ac00000000000303c00146507f7f000000000064580000000000000000000000001a".hexToByteArray()
        frame[12] = setting
        frame[frame.size - 1] = Frame.checksum(frame, 1, frame.size - 1).toByte()
        return frame
    }

    /** Reads one command from a version-2 client, or null once it has disconnected. */
    private fun readCommand(socket: Socket): ByteArray? {
        val buffer = ByteArray(1024)
        val count = socket.getInputStream().read(buffer)
        return if (count < 0) null else V2Packet.decode(buffer.copyOf(count))
    }

    /** A relative change whose reply is lost is sent again as it was, not worked out again. */
    @Test
    fun retriedChangeIsAppliedOnce() {
        var setting: Byte = 0x46 // cooling to 22 °C
        var stored = 0
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val device = thread {
                repeat(2) {
                    server.accept().use { socket ->
                        while (true) {
                            val command = readCommand(socket) ?: break
                            if (command[10].toInt() == 0x40) {
                                setting = command[12]
                                stored++
                                if (stored == 1) break
                            }
                            socket.getOutputStream().write(V2Packet.encode(1, stateResponse(setting)))
                        }
                    }
                }
            }
            val credentials = DeviceCredentials(
                DiscoveredDevice(1, "127.0.0.1", server.localPort, 2, "ac", null),
            )
            val state = MideaClient(credentials).use { client -> client.update { it.targetTemperature += 1 } }
            assertEquals(23.0, state.targetTemperature)
            device.join(5_000)
        }
    }

    /** Makes sockets, failing the nth connection with the nth of [errors], if there is one. */
    private class CountingFactory(private vararg val errors: IOException?) : SocketFactory() {
        var created = 0

        override fun createSocket(): Socket {
            val error = errors.getOrNull(created++) ?: return Socket()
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

    /**
     * Runs [block] with a client of a version-2 device, made with [connectRetries] and
     * [dropRetries], and returns how many commands the device got. The device closes the
     * connection on the first [drops] commands and answers the rest with its state.
     */
    private fun commandsReceived(
        factory: SocketFactory,
        drops: Int = 0,
        connectRetries: Int = 1,
        dropRetries: Int = 1,
        block: (MideaClient) -> Unit,
    ): Int {
        val received = AtomicInteger()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                try {
                    while (true) {
                        server.accept().use { socket ->
                            while (readCommand(socket) != null) {
                                if (received.incrementAndGet() <= drops) break
                                socket.getOutputStream().write(V2Packet.encode(1, stateResponse(0x46)))
                            }
                        }
                    }
                } catch (_: IOException) {
                    // the server closed
                }
            }
            val credentials = DeviceCredentials(
                DiscoveredDevice(1, "127.0.0.1", server.localPort, 2, "ac", null),
            )
            MideaClient(
                credentials,
                socketFactory = factory,
                connectRetries = connectRetries,
                dropRetries = dropRetries,
            ).use(block)
        }
        return received.get()
    }

    /** A call whose first connection is refused connects again and succeeds. */
    @Test
    fun refusedConnectionIsRetried() {
        val factory = CountingFactory(ConnectException("refused"))
        val received = commandsReceived(factory) { client ->
            assertEquals(22.0, client.refresh().targetTemperature)
        }
        assertEquals(1, received)
        assertEquals(2, factory.created)
    }

    /** A connection that a version-3 device closes during the handshake is tried once more. */
    @Test
    fun droppedHandshakeIsRetried() {
        val factory = CountingFactory()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val device = thread { repeat(2) { server.accept().close() } }
            val credentials = DeviceCredentials(
                DiscoveredDevice(1, "127.0.0.1", server.localPort, 3, "ac", null),
                ByteArray(64),
                ByteArray(32),
            )
            MideaClient(credentials, socketFactory = factory).use { client ->
                assertFailsWith<IOException> { client.refresh() }
            }
            device.join(5_000)
        }
        assertEquals(2, factory.created)
    }

    /** A connection that times out isn't tried again. */
    @Test
    fun connectTimeoutIsNotRetried() {
        val factory = CountingFactory(SocketTimeoutException("timed out"))
        val received = commandsReceived(factory) { client ->
            assertFailsWith<SocketTimeoutException> { client.refresh() }
        }
        assertEquals(0, received)
        assertEquals(1, factory.created)
    }

    /** A call recovers when its connection drops and the first attempt to reconnect is refused. */
    @Test
    fun refusedReconnectIsRetried() {
        val factory = CountingFactory(null, ConnectException("refused"))
        val received = commandsReceived(factory, drops = 1) { client -> client.refresh() }
        assertEquals(2, received)
        assertEquals(3, factory.created)
    }

    /** A call whose connection drops again after it reconnects fails. */
    @Test
    fun dropIsRetriedOnlyOnce() {
        val factory = CountingFactory()
        val received = commandsReceived(factory, drops = 2) { client ->
            assertFailsWith<IOException> { client.refresh() }
        }
        assertEquals(2, received)
        assertEquals(2, factory.created)
    }

    /** The display toggle connects again after a refused connection. */
    @Test
    fun toggleRetriesRefusedConnection() {
        val factory = CountingFactory(ConnectException("refused"))
        val received = commandsReceived(factory) { client -> client.toggleDisplay() }
        assertEquals(1, received)
        assertEquals(2, factory.created)
    }

    /** The display toggle is sent only once when its reply is lost, however many retries are allowed. */
    @Test
    fun toggleIsSentOnlyOnce() {
        val factory = CountingFactory()
        val received = commandsReceived(factory, drops = 1, dropRetries = 2) { client ->
            assertFailsWith<IOException> { client.toggleDisplay() }
        }
        assertEquals(1, received)
        assertEquals(1, factory.created)
    }

    /** With two connection retries, a call recovers from two refused connections. */
    @Test
    fun twoConnectRetriesRecoverFromTwoRefusals() {
        val factory = CountingFactory(ConnectException("refused"), ConnectException("refused"))
        val received = commandsReceived(factory, connectRetries = 2) { client -> client.refresh() }
        assertEquals(1, received)
        assertEquals(3, factory.created)
    }

    /** With no connection retries, a refused connection fails the call. */
    @Test
    fun zeroConnectRetriesSurfacesRefusal() {
        val factory = CountingFactory(ConnectException("refused"))
        val received = commandsReceived(factory, connectRetries = 0) { client ->
            assertFailsWith<ConnectException> { client.refresh() }
        }
        assertEquals(0, received)
        assertEquals(1, factory.created)
    }

    /** With no connection retries, a call still recovers from a dropped connection. */
    @Test
    fun zeroConnectRetriesStillRecoversFromDrop() {
        val factory = CountingFactory()
        val received = commandsReceived(factory, drops = 1, connectRetries = 0) { client -> client.refresh() }
        assertEquals(2, received)
        assertEquals(2, factory.created)
    }

    /** With no drop retries, a refused connection is still retried, but a drop fails the call. */
    @Test
    fun zeroDropRetriesSurfacesDrop() {
        val factory = CountingFactory(ConnectException("refused"))
        val received = commandsReceived(factory, drops = 1, dropRetries = 0) { client ->
            assertFailsWith<IOException> { client.refresh() }
        }
        assertEquals(1, received)
        assertEquals(2, factory.created)
    }
}
