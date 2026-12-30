package io.hafa.mideakt

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ClientTest {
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
            val state = MideaClient(credentials, reconnectDelayMs = 0).use { client ->
                client.update { it.targetTemperature += 1 }
            }
            assertEquals(23.0, state.targetTemperature)
            device.join(5_000)
        }
    }

    /** A report that arrives between the state reply and the change isn't taken for the change's reply. */
    @Test
    fun reportBeforeChangeIsIgnored() {
        val reported = Semaphore(0)
        val serve = { socket: Socket ->
            val output = socket.getOutputStream()
            readCommand(socket)
            output.write(V2Packet.encode(1, stateResponse(0x46)))
            output.write(V2Packet.encode(1, stateResponse(0x46)))
            reported.release()
            readCommand(socket)?.let { output.write(V2Packet.encode(1, stateResponse(it[12]))) }
            readCommand(socket)
            Unit
        }
        withDevice(serve = serve) { port ->
            MideaClient(localCredentials(port), reconnectDelayMs = 0).use { client ->
                val state = client.update {
                    assertTrue(reported.tryAcquire(5, TimeUnit.SECONDS))
                    it.targetTemperature += 1
                }
                assertEquals(23.0, state.targetTemperature)
            }
        }
    }

    /** A change is worked out once when the device closes the connection before it is sent. */
    @Test
    fun closeBeforeChangeResendsIt() {
        val closed = Semaphore(0)
        val commands = CopyOnWriteArrayList<ByteArray>()
        val serve = { socket: Socket ->
            readCommand(socket)?.let { command ->
                commands += command
                val setting = if (command[10].toInt() == 0x40) command[12] else 0x46
                socket.getOutputStream().write(V2Packet.encode(1, stateResponse(setting)))
            }
            socket.close()
            closed.release()
        }
        var changes = 0
        withDevice(serve = serve) { port ->
            MideaClient(localCredentials(port), reconnectDelayMs = 0).use { client ->
                val state = client.update {
                    assertTrue(closed.tryAcquire(5, TimeUnit.SECONDS))
                    changes++
                    it.targetTemperature += 1
                }
                assertEquals(23.0, state.targetTemperature)
            }
        }
        assertEquals(1, changes)
        assertEquals(listOf(0x41, 0x40), commands.map { it[10].toInt() })
    }

    private fun localCredentials(port: Int, version: Int = 2) = DeviceCredentials(
        DiscoveredDevice(1, "127.0.0.1", port, version, "ac", null),
        ByteArray(64),
        ByteArray(32),
    )

    /**
     * Runs [block] with a client of a version-2 device that waits [reconnectDelayMs] to
     * reconnect, and returns how many commands the device got. The device closes the
     * connection on the first [drops] commands and answers the rest with its state. It drops
     * connections that arrive within [busyMs] of the last one ending.
     */
    private fun commandsReceived(
        factory: SocketFactory,
        drops: Int = 0,
        busyMs: Long = 0,
        reconnectDelayMs: Int = 0,
        block: (MideaClient) -> Unit,
    ): Int {
        val received = AtomicInteger()
        val serve = { socket: Socket ->
            while (readCommand(socket) != null) {
                if (received.incrementAndGet() <= drops) break
                socket.getOutputStream().write(V2Packet.encode(1, stateResponse(0x46)))
            }
        }
        withDevice(busyMs, serve) { port ->
            MideaClient(
                localCredentials(port),
                socketFactory = factory,
                reconnectDelayMs = reconnectDelayMs,
            ).use(block)
        }
        return received.get()
    }

    /** A call that can't connect fails after one attempt. */
    @Test
    fun refusedConnectionIsNotRetried() {
        val factory = CountingFactory(ConnectException("refused"))
        val received = commandsReceived(factory) { client ->
            assertFailsWith<ConnectException> { client.refresh() }
        }
        assertEquals(0, received)
        assertEquals(1, factory.created)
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

    /** A connection that a version-3 device closes during the handshake isn't tried again. */
    @Test
    fun droppedHandshakeIsNotRetried() {
        val factory = CountingFactory()
        withDevice(serve = {}) { port ->
            MideaClient(localCredentials(port, version = 3), socketFactory = factory, reconnectDelayMs = 0).use {
                assertFailsWith<IOException> { it.refresh() }
            }
        }
        assertEquals(1, factory.created)
    }

    /** A call whose connection drops sends again on a new one. */
    @Test
    fun dropIsResent() {
        val factory = CountingFactory()
        val received = commandsReceived(factory, drops = 1) { client ->
            assertEquals(22.0, client.refresh().targetTemperature)
        }
        assertEquals(2, received)
        assertEquals(2, factory.created)
    }

    /** A call whose connection drops again after it reconnects fails. */
    @Test
    fun dropIsResentOnlyOnce() {
        val factory = CountingFactory()
        val received = commandsReceived(factory, drops = 2) { client ->
            assertFailsWith<IOException> { client.refresh() }
        }
        assertEquals(2, received)
        assertEquals(2, factory.created)
    }

    /** A call whose connection drops fails if it can't reconnect. */
    @Test
    fun refusedReconnectIsNotRetried() {
        val factory = CountingFactory(null, ConnectException("refused"))
        val received = commandsReceived(factory, drops = 1) { client ->
            assertFailsWith<ConnectException> { client.refresh() }
        }
        assertEquals(1, received)
        assertEquals(2, factory.created)
    }

    /** The display toggle is sent only once when its reply is lost. */
    @Test
    fun toggleIsSentOnlyOnce() {
        val factory = CountingFactory()
        val received = commandsReceived(factory, drops = 1) { client ->
            assertFailsWith<IOException> { client.toggleDisplay() }
        }
        assertEquals(1, received)
        assertEquals(1, factory.created)
    }

    /** The display toggle reconnects, and is sent once, when the device closed the connection while idle. */
    @Test
    fun toggleReconnectsAfterIdleClose() {
        val factory = CountingFactory()
        val commands = CopyOnWriteArrayList<ByteArray>()
        val closed = Semaphore(0)
        val serveOne = { socket: Socket ->
            readCommand(socket)?.let { command ->
                commands += command
                socket.getOutputStream().write(V2Packet.encode(1, stateResponse(0x46)))
            }
            socket.close()
            closed.release()
        }
        withDevice(serve = serveOne) { port ->
            MideaClient(localCredentials(port), socketFactory = factory, reconnectDelayMs = 0).use { client ->
                client.refresh()
                assertTrue(closed.tryAcquire(5, TimeUnit.SECONDS))
                client.toggleDisplay()
            }
        }
        // the last bytes are a message id and checksums
        val sent = commands.map { it.copyOfRange(0, 12).toHexString() }
        val expected = listOf(Command.getState(), Command.toggleDisplay(true))
        assertEquals(expected.map { it.copyOfRange(0, 12).toHexString() }, sent)
        assertEquals(2, factory.created)
    }

    /** Frames left over from an earlier call, even invalid ones, aren't taken for the next call's reply. */
    @Test
    fun leftoverFramesAreDiscarded() {
        val sent = Semaphore(0)
        val serve = { socket: Socket ->
            val output = socket.getOutputStream()
            while (readCommand(socket) != null) {
                val leftover = V2Packet.encode(1, stateResponse(0x47))
                val invalid = leftover.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
                output.write(V2Packet.encode(1, stateResponse(0x46)) + invalid + leftover)
                sent.release()
            }
        }
        withDevice(serve = serve) { port ->
            val factory = CountingFactory()
            MideaClient(localCredentials(port), socketFactory = factory).use { client ->
                repeat(3) {
                    assertEquals(22.0, client.refresh().targetTemperature)
                    assertTrue(sent.tryAcquire(5, TimeUnit.SECONDS))
                }
            }
            assertEquals(1, factory.created)
        }
    }

    private fun answerQueries(socket: Socket) {
        while (readCommand(socket) != null) {
            socket.getOutputStream().write(V2Packet.encode(1, stateResponse(0x46)))
        }
    }

    /** A call whose connection drops waits for the device to free it before reconnecting. */
    @Test
    fun dropWaitsBeforeReconnecting() {
        val received = commandsReceived(CountingFactory(), drops = 1, busyMs = 300, reconnectDelayMs = 700) { client ->
            client.refresh()
        }
        assertEquals(2, received)
    }

    /** With no delay, a call whose connection drops reconnects while the device is still busy. */
    @Test
    fun zeroDelayReconnectsAtOnce() {
        val received = commandsReceived(CountingFactory(), drops = 1, busyMs = 10_000) { client ->
            assertFailsWith<IOException> { client.refresh() }
        }
        assertEquals(1, received)
    }

    /** By default, a second client of a device waits for it to free the first one's connection. */
    @Test
    fun secondClientWaits() {
        withDevice(busyMs = 500, ::answerQueries) { port ->
            MideaClient(localCredentials(port)).use { it.refresh() }
            MideaClient(localCredentials(port)).use { it.refresh() }
        }
    }

    @Test
    fun negativeTimeoutsAreRejected() {
        assertFailsWith<IllegalArgumentException> { MideaClient(localCredentials(1), connectTimeoutMs = -1) }
        assertFailsWith<IllegalArgumentException> { MideaClient(localCredentials(1), readTimeoutMs = -1) }
    }

    @Test
    fun negativeReconnectDelayIsRejected() {
        assertFailsWith<IllegalArgumentException> { MideaClient(localCredentials(1), reconnectDelayMs = -1) }
        assertFailsWith<IllegalArgumentException> { Setup.run(devices = emptyList(), reconnectDelayMs = -1) }
    }
}
