package io.hafa.mideakt

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * High-level local control of one air conditioner over a persistent
 * authenticated connection. Blocking — call from a background thread or
 * coroutine, and don't interleave calls on one instance (not thread-safe).
 *
 * Construct it from the [DeviceCredentials] that [Setup] returns, then reuse the
 * instance. It is [AutoCloseable], so prefer `use { }`. Protocol V3 uses a token/key
 * handshake; version-2 devices use an unauthenticated `0x5A5A` transport with no handshake.
 *
 * If an open connection drops, a call reconnects and sends again once, except as noted on
 * [toggleDisplay]. If opening a connection fails or times out, the call throws at once, and
 * trying again is up to the app: wait 1 second first, then 2 seconds. Try again only after an
 * [IOException], including a [SocketTimeoutException] but no other
 * [InterruptedIOException][java.io.InterruptedIOException]. Trying again won't help after this
 * library's [ProtocolException], such as [HandshakeRejectedException]. If it still fails, the
 * device may have a new address, which [Discovery] can find.
 *
 * Opening a connection may take up to `connectTimeoutMs`, and each read from the device up to
 * `readTimeoutMs`. Both are 6 seconds by default, and 0 waits forever.
 *
 * A new connection waits until `reconnectDelayMs` have passed since this process last closed
 * one to the same host and port, whichever client closed it. An attempt that timed out counts
 * as a close, but a refused one doesn't. The delay is a second by default; raise it for a
 * device that takes longer to accept another connection, or pass 0 to never wait. The wait
 * isn't part of `connectTimeoutMs`, and interrupting it throws [InterruptedException] without
 * connecting.
 *
 * Pass a [SocketFactory] to choose the network the device connection uses, such as an
 * Android `Network.socketFactory` for Wi-Fi.
 *
 * ```kotlin
 * val credentials = Setup.run("you@example.com", "password").first()
 * MideaClient(credentials).use { client ->
 *     val state = client.refresh()
 *     println("${state.targetTemperature}°C ${state.mode}")
 *
 *     client.update { set ->
 *         set.powerOn = true
 *         set.targetTemperature = 22.0
 *         set.mode = OperationalMode.COOL
 *     }
 * }
 * ```
 */
@Suppress("TooGenericExceptionCaught", "TooManyFunctions")
class MideaClient(
    credentials: DeviceCredentials,
    private val connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    private val reconnectDelayMs: Int = DEFAULT_RECONNECT_DELAY_MS,
) : AutoCloseable {
    init {
        require(connectTimeoutMs >= 0) { "connectTimeoutMs must be at least 0, got $connectTimeoutMs" }
        require(readTimeoutMs >= 0) { "readTimeoutMs must be at least 0, got $readTimeoutMs" }
        requireReconnectDelay(reconnectDelayMs)
    }

    private val host = credentials.ip
    private val port = credentials.port
    private val deviceId = credentials.id
    private val version = credentials.version
    private val token = credentials.token
    private val key = credentials.key

    private var connection: MideaConnection? = null
    private var authenticatedAt = 0L
    private val sessionLifetimeMs = 11L * 3600 * 1000

    // Guards against concurrent use of the single, non-thread-safe connection.
    private val inUse = AtomicBoolean(false)

    // A freshly authenticated device needs a brief delay before it answers queries.
    private val warmUpFloorMs = 200L
    private val warmUpPollMs = 40L
    private val warmUpCeilingMs = 1200L

    /** Closes the underlying connection; a later call reconnects automatically. */
    fun disconnect() {
        connection?.disconnect()
        connection = null
        authenticatedAt = 0
    }

    /** Queries and returns the device's current state. */
    fun refresh(): ACState = withConnection {
        it.sendApplicationFrame(Command.getState())
        readState(it)
    }

    /**
     * Toggles the LED display (beeping unless [beep] is false) and returns the
     * resulting state. This is a relative toggle, so — unlike the other calls — it is
     * never sent twice: a lost reply throws, since sending it again would toggle the
     * display back. If the device closed the connection before the toggle is sent, such
     * as while idle, the call still reconnects once and then sends it.
     *
     * If the call throws, check [ACState.displayOn] with [refresh] before repeating it.
     * The device can keep reporting the old value for a while after a toggle, so don't
     * toggle again on the first reading; wait and check again.
     */
    fun toggleDisplay(beep: Boolean = true): ACState = withConnection(resend = false) {
        it.sendApplicationFrame(Command.toggleDisplay(beep))
        readState(it)
    }

    /**
     * Applies changes to the device: [change] mutates a [SetState] seeded from the
     * current state, which is then sent. Returns the resulting state. Only the fields
     * you touch change; the rest carry over from the current state.
     *
     * The AC can keep reporting its old state for a while after a change, so a second
     * update soon after can undo the first. Put changes made close together in one update.
     *
     * If the connection drops, the same values are sent again, so a relative change (such
     * as raising the temperature by one) isn't applied twice. If the call throws, for
     * example on a timeout, the device may still have applied the change, so call [refresh]
     * before repeating a relative one. The device can keep reporting its old state for a
     * while, so don't repeat it on the first reading; wait and check again.
     *
     * ```kotlin
     * client.update { set ->
     *     set.powerOn = true
     *     set.targetTemperature = 21.5
     *     set.fanSpeed = FanSpeed.AUTO
     * }
     * ```
     */
    fun update(change: (SetState) -> Unit): ACState {
        var changed: SetState? = null
        return withConnection { connection ->
            val set = changed ?: run {
                connection.sendApplicationFrame(Command.getState())
                SetState(readState(connection)).also(change).also { changed = it }
            }
            // a report that arrived since the state reply would be read as the change's reply
            drainStaleFrames(connection)
            connection.sendApplicationFrame(set.encode())
            readState(connection)
        }
    }

    /** Opens the connection, in one attempt, unless one is already open. */
    private fun ensureConnected() {
        if (connection != null && System.currentTimeMillis() - authenticatedAt < sessionLifetimeMs) return
        disconnect()
        connection = openConnection()
        authenticatedAt = System.currentTimeMillis()
    }

    private fun openConnection(): MideaConnection {
        val fresh = MideaConnection(host, port, deviceId, version, socketFactory, reconnectDelayMs)
        try {
            fresh.connect(connectTimeoutMs, readTimeoutMs)
            if (version >= 3) {
                // V2 has no handshake, so no post-auth warm-up either.
                fresh.authenticate(token, key)
                warmUp(fresh)
            }
        } catch (e: Exception) {
            fresh.disconnect()  // don't leak the half-open socket
            throw e
        }
        return fresh
    }

    /**
     * Sends a throwaway getState after auth and waits up to [warmUpCeilingMs] for
     * the reply, consuming it, so the device is responsive before the first real
     * call. getState is idempotent, so the probe is harmless if the device drops it.
     */
    private fun warmUp(connection: MideaConnection) {
        Thread.sleep(warmUpFloorMs)
        try {
            connection.sendApplicationFrame(Command.getState())
        } catch (_: Exception) {
            return
        }
        val deadline = System.currentTimeMillis() + warmUpCeilingMs
        while (System.currentTimeMillis() < deadline) {
            if (connection.bytesAvailable() > 0) {
                runCatching { connection.readApplicationFrame() }  // consume the probe reply
                return
            }
            Thread.sleep(warmUpPollMs)
        }
    }

    /**
     * Consumes and discards any frames already received, so each op reads its own reply.
     * Throws an [IOException] if the device has closed the connection.
     */
    private fun drainStaleFrames(connection: MideaConnection) {
        while (connection.hasUnreadBytes()) {
            try {
                connection.readApplicationFrame()
            } catch (_: SocketTimeoutException) {
                return
            } catch (e: IOException) {
                throw e
            } catch (_: Exception) {
                // an invalid frame is discarded too
            }
        }
    }

    /** Runs [op] as [resendingAfterDrops] does, refusing concurrent calls and disconnecting if it fails. */
    private fun <T> withConnection(resend: Boolean = true, op: (MideaConnection) -> T): T {
        check(inUse.compareAndSet(false, true)) {
            "MideaClient accessed concurrently; it is not thread-safe — serialize access (e.g. behind a Mutex)."
        }
        try {
            return resendingAfterDrops(resend, op)
        } catch (e: Exception) {
            // Any error escaping here — a protocol/auth desync, or a failed retry — may have left
            // the stream mid-frame; drop the connection so the next call reconnects on a clean one.
            disconnect()
            throw e
        } finally {
            inUse.set(false)
        }
    }

    /**
     * Runs [op] on an open connection. If the connection drops, reconnects and tries again
     * once; if the reconnect fails, throws its error. A timeout is thrown immediately. With
     * [resend] false, [op] is never run twice, but a drop before it starts still reconnects.
     */
    @Suppress("ThrowsCount")
    private fun <T> resendingAfterDrops(resend: Boolean, op: (MideaConnection) -> T): T {
        var canReconnect = true
        while (true) {
            ensureConnected()
            var started = false
            try {
                drainStaleFrames(connection!!)
                started = true
                return op(connection!!)
            } catch (e: SocketTimeoutException) {
                throw e
            } catch (e: IOException) {
                if (!canReconnect || (started && !resend)) throw e
                canReconnect = false
                disconnect()
            }
        }
    }

    private fun readState(connection: MideaConnection): ACState {
        repeat(4) {
            ACState.parse(connection.readApplicationFrame())?.let { return it }
        }
        throw ProtocolException("no state response")
    }

    /** Releases the persistent connection; [AutoCloseable] so callers can `use { }`. */
    override fun close() = disconnect()

    /** Holds the defaults. */
    companion object {
        /** The connect and read timeout used unless one is given, in milliseconds. */
        const val DEFAULT_TIMEOUT_MS = 6000

        /** The wait between closing a connection and opening the next unless one is given, in milliseconds. */
        const val DEFAULT_RECONNECT_DELAY_MS = 1000
    }
}

/** Throws [IllegalArgumentException] if [reconnectDelayMs] is negative. */
internal fun requireReconnectDelay(reconnectDelayMs: Int) =
    require(reconnectDelayMs >= 0) { "reconnectDelayMs must be at least 0, got $reconnectDelayMs" }
