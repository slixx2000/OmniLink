package dev.omnilink.net

import com.google.protobuf.MessageLite
import dev.omnilink.protocol.v1.DeviceInfo
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface LinkState {
    data object Connecting : LinkState
    data class Connected(val roundTripMs: Long) : LinkState
    data class Disconnected(val reason: String) : LinkState
    /** The other device revoked the pairing; the link has stopped. */
    data object Unpaired : LinkState
}

/**
 * Keeps a session open to one paired device, reconnecting with backoff when
 * the connection is lost. Features talk to the device through [send] and [on].
 */
class Link(
    private val deviceId: String,
    private val identity: Identity,
    private val own: DeviceInfo,
    private val trust: TrustStore,
    private val pingIntervalMs: Long = 10_000,
    /** Where the device currently is, or null if unknown. Asked before every attempt. */
    private val address: () -> InetSocketAddress?,
) {
    private val _state = MutableStateFlow<LinkState>(LinkState.Disconnected("Not connected yet"))
    val state: StateFlow<LinkState> = _state

    private val handlers = ConcurrentHashMap<String, Handler>()
    private val sessionTasks = CopyOnWriteArrayList<suspend () -> Unit>()
    @Volatile private var session: Session? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /**
     * Handles every incoming message of [type] (a [Types] constant), on every
     * connection from now on. The handler runs on the reader loop: hand slow
     * work to another coroutine. Unhandled types are answered with
     * `Error{UNSUPPORTED_MESSAGE}`. Errors other than UNAUTHORIZED arrive under
     * [Types.ERROR].
     */
    fun on(type: String, handler: Handler) {
        handlers[type] = handler
    }

    /**
     * Runs [task] alongside every session from now on, starting right after
     * `Hello`; it is cancelled when the session ends. For features that push
     * state: send the current value, then each change. An exception from
     * [task] drops the connection, which then reconnects.
     */
    fun whileConnected(task: suspend () -> Unit) {
        sessionTasks += task
    }

    /**
     * Sends a message on the current connection and returns its id; throws [IOException] if there is none.
     * [requestId] is the id of the message being answered, if any.
     */
    suspend fun send(type: String, message: MessageLite, requestId: String = "") =
        (session ?: throw IOException("Not connected")).send(type, message, requestId)

    /**
     * Opens a data connection for an accepted transfer: a new TLS connection to the device, checked like the
     * session's, whose first frame is `TransferOpen`. [body] then reads or writes the raw bytes (blocking);
     * the connection closes when it returns. Cancelling closes it at once.
     */
    suspend fun <T> openTransfer(transferId: String, offset: Long, body: (InputStream, OutputStream) -> T): T =
        openData { it.openTransfer(transferId, offset, body) }

    /** A data connection whose first frame is [first], for a live capture (`StreamOpen`). */
    suspend fun <T> openStream(type: String, first: MessageLite, body: (InputStream, OutputStream) -> T): T =
        openData { it.openData(type, first, body) }

    private suspend fun <T> openData(open: suspend (OlpConnection) -> T): T {
        val target = address() ?: throw IOException("Device not found on this network")
        return OlpConnection.connect(identity, own, trust, target.hostString, target.port).use { connection ->
            if (connection.peerId != deviceId) throw IOException("A different device answered")
            open(connection)
        }
    }

    /** Skips the current backoff wait, e.g. because the network just came back. */
    fun retryNow() {
        wake.trySend(Unit)
    }

    /** Runs until cancelled or until the peer revokes the pairing. */
    suspend fun run() {
        var backoffMs = 1_000L
        while (true) {
            try {
                val target = address() ?: throw IOException("Device not found on this network")
                _state.value = LinkState.Connecting
                OlpConnection.connect(identity, own, trust, target.hostString, target.port).use { connection ->
                    if (connection.peerId != deviceId) throw IOException("A different device answered")
                    val current = connection.openSession(handlers)
                    backoffMs = 1_000L
                    session = current
                    try {
                        coroutineScope {
                            sessionTasks.forEach { launch { it() } }
                            current.run(pingIntervalMs) { _state.value = LinkState.Connected(it) }
                        }
                    } finally {
                        session = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RevokedException) {
                trust.revoke(deviceId)
                _state.value = LinkState.Unpaired
                return
            } catch (e: java.net.ConnectException) {
                // The raw message is a wall of addresses and errno names.
                _state.value = LinkState.Disconnected("Can't reach the device")
            } catch (e: java.net.SocketTimeoutException) {
                _state.value = LinkState.Disconnected("The device stopped responding")
            } catch (e: Exception) {
                _state.value = LinkState.Disconnected(e.message ?: e.javaClass.simpleName)
            }
            val woken = withTimeoutOrNull(backoffMs) { wake.receive() } != null
            backoffMs = if (woken) 1_000L else (backoffMs * 2).coerceAtMost(30_000L)
        }
    }
}
