package dev.omnilink

import com.google.protobuf.MessageLite
import dev.omnilink.net.Handler
import dev.omnilink.net.RevokedException
import dev.omnilink.net.Session
import dev.omnilink.net.Types
import dev.omnilink.net.pack
import dev.omnilink.protocol.v1.BatteryStatus
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.Error
import dev.omnilink.protocol.v1.ErrorCode
import dev.omnilink.protocol.v1.Ping
import dev.omnilink.protocol.v1.Pong
import dev.omnilink.protocol.v1.Revoke
import dev.omnilink.protocol.v1.batteryStatus
import dev.omnilink.protocol.v1.error
import java.net.SocketTimeoutException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The session's reader and dispatch logic, with channels standing in for the socket. */
class SessionTest {
    private val battery = Types.BATTERY_STATUS

    private class Peer(handlers: Map<String, Handler> = emptyMap()) {
        val incoming = Channel<Envelope>(Channel.UNLIMITED)
        val outgoing = Channel<Envelope>(Channel.UNLIMITED)
        val session = Session("phone", read = { incoming.receive() }, write = { outgoing.send(it) }, handlers)

        fun push(type: String, message: MessageLite): Envelope =
            pack("desktop", type, message).also { incoming.trySend(it) }

        suspend fun next(): Envelope = withTimeout(5_000) { outgoing.receive() }
    }

    @Test
    fun pingsDispatchesAndSends() = runBlocking {
        val received = Channel<Envelope>(Channel.UNLIMITED)
        val peer = Peer(mapOf(
            battery to { envelope -> received.send(envelope) },
            "olp.v1.Broken" to { _ -> throw IllegalStateException("bad payload") },
        ))
        val roundTrips = Channel<Long>(Channel.UNLIMITED)
        // One ping in this test: the next is a minute away.
        val job = launch { peer.session.run(pingIntervalMs = 60_000) { roundTrips.trySend(it) } }

        assertEquals(Types.PING, peer.next().messageType)
        peer.push(Types.PONG, Pong.getDefaultInstance())
        withTimeout(5_000) { roundTrips.receive() }

        // A message the desktop pushes unprompted reaches its handler.
        peer.push(battery, batteryStatus { percent = 42 })
        val pushed = withTimeout(5_000) { received.receive() }
        assertEquals(42, BatteryStatus.parseFrom(pushed.payload).percent)

        // The desktop's own Ping, sent when this phone has gone quiet.
        val ping = peer.push(Types.PING, Ping.getDefaultInstance())
        val pong = peer.next()
        assertEquals(Types.PONG, pong.messageType)
        assertEquals(ping.messageId, pong.requestId)

        // An unknown type is answered, not fatal.
        val unknown = peer.push("olp.v1.Unknown", Pong.getDefaultInstance())
        val reply = peer.next()
        assertEquals(Types.ERROR, reply.messageType)
        assertEquals(unknown.messageId, reply.requestId)
        assertEquals(ErrorCode.ERROR_CODE_UNSUPPORTED_MESSAGE, Error.parseFrom(reply.payload).code)

        // A failing handler answers INVALID for that message and the session stays up.
        val broken = peer.push("olp.v1.Broken", Pong.getDefaultInstance())
        val failed = peer.next()
        assertEquals(broken.messageId, failed.requestId)
        assertEquals(ErrorCode.ERROR_CODE_INVALID, Error.parseFrom(failed.payload).code)

        // An ordinary error leaves the session up: the next message is still read.
        peer.push(Types.ERROR, error { code = ErrorCode.ERROR_CODE_UNSUPPORTED_MESSAGE })
        val later = peer.push("olp.v1.Unknown", Pong.getDefaultInstance())
        assertEquals(later.messageId, peer.next().requestId)

        // Another coroutine can send while the reader runs.
        peer.session.send(battery, batteryStatus { percent = 7 })
        val sent = peer.next()
        assertEquals(battery, sent.messageType)
        assertEquals("phone", sent.senderId)

        assertTrue(job.isActive)
        job.cancelAndJoin()
    }

    @Test
    fun revokeAndUnauthorizedEndTheSession() = runBlocking {
        val endings = listOf(
            Types.REVOKE to Revoke.getDefaultInstance(),
            Types.ERROR to error { code = ErrorCode.ERROR_CODE_UNAUTHORIZED },
        )
        for ((type, message) in endings) {
            val peer = Peer()
            peer.push(type, message)
            val failure = runCatching { peer.session.run(pingIntervalMs = 60_000) }.exceptionOrNull()
            assertTrue("$type gave $failure", failure is RevokedException)
        }
    }

    @Test
    fun missingPongTimesOut() = runBlocking {
        val peer = Peer()
        val failure = runCatching { peer.session.run(pingIntervalMs = 60_000, replyTimeoutMs = 100) }.exceptionOrNull()
        assertTrue("got $failure", failure is SocketTimeoutException)
    }
}
