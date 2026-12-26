package dev.omnilink.net

import com.google.protobuf.MessageLite
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.Error
import dev.omnilink.protocol.v1.ErrorCode
import dev.omnilink.protocol.v1.Ping
import dev.omnilink.protocol.v1.Pong
import dev.omnilink.protocol.v1.error
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Handles one incoming message. Runs on the reader loop, so slow work belongs in another coroutine. */
typealias Handler = suspend (Envelope) -> Unit

/**
 * An open session after `Hello`: one reader loop dispatching whatever the peer
 * sends, and a send path any coroutine may use. Takes the transport as two
 * functions so the dispatch logic can be tested without sockets.
 */
class Session(
    private val ownId: String,
    private val read: suspend () -> Envelope,
    private val write: suspend (Envelope) -> Unit,
    /** Feature handlers by message type, looked up per message. */
    private val handlers: Map<String, Handler> = emptyMap(),
) {
    private val writeLock = Mutex()
    private val pongs = Channel<Unit>(Channel.CONFLATED)

    /** Sends one message and returns its message id. Safe to call from several coroutines at once. */
    suspend fun send(type: String, message: MessageLite, requestId: String = ""): String {
        val envelope = pack(ownId, type, message, requestId)
        writeLock.withLock { write(envelope) }
        return envelope.messageId
    }

    /**
     * Pings every [pingIntervalMs] and dispatches incoming messages until the
     * connection fails; it never returns normally. Throws [RevokedException] if the peer revoked the pairing,
     * [SocketTimeoutException] if a Pong is late.
     */
    suspend fun run(
        pingIntervalMs: Long,
        replyTimeoutMs: Long = REPLY_TIMEOUT_MS.toLong(),
        onRoundTrip: (Long) -> Unit = {},
    ): Unit = coroutineScope {
        launch {
            while (true) {
                val started = System.nanoTime()
                // Not withTimeout: its exception would only cancel this child, not fail the session.
                withTimeoutOrNull(replyTimeoutMs) {
                    send(Types.PING, Ping.getDefaultInstance())
                    pongs.receive()
                } ?: throw SocketTimeoutException("no Pong within $replyTimeoutMs ms")
                onRoundTrip((System.nanoTime() - started) / 1_000_000)
                delay(pingIntervalMs)
            }
        }
        while (true) dispatch(read())
    }

    private suspend fun dispatch(envelope: Envelope) {
        if (envelope.protocolVersion.major != PROTOCOL_VERSION.major) {
            throw IOException("Unsupported protocol version ${envelope.protocolVersion.major}")
        }
        when (envelope.messageType) {
            Types.PONG -> pongs.trySend(Unit)
            // The desktop checks on a quiet phone: with the screen off this phone's own pings stop (issue #78).
            Types.PING -> send(Types.PONG, Pong.getDefaultInstance(), requestId = envelope.messageId)
            Types.REVOKE -> throw RevokedException()
            Types.ERROR -> {
                if (Error.parseFrom(envelope.payload).code == ErrorCode.ERROR_CODE_UNAUTHORIZED) {
                    throw RevokedException()
                }
                // Any other error answers one message (request_id) and leaves the session up.
                handlers[Types.ERROR]?.invoke(envelope)
            }
            else -> {
                val handler = handlers[envelope.messageType]
                if (handler == null) {
                    send(Types.ERROR, error {
                        code = ErrorCode.ERROR_CODE_UNSUPPORTED_MESSAGE
                        message = envelope.messageType
                    }, requestId = envelope.messageId)
                    return
                }
                // A failing feature answers that one message, as the daemon does; the session stays up.
                try {
                    handler(envelope)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    send(Types.ERROR, error {
                        code = ErrorCode.ERROR_CODE_INVALID
                        message = e.message ?: e.javaClass.simpleName
                    }, requestId = envelope.messageId)
                }
            }
        }
    }
}
