package dev.omnilink.net

import com.google.protobuf.MessageLite
import dev.omnilink.protocol.v1.DeviceInfo
import dev.omnilink.protocol.v1.Hello
import dev.omnilink.protocol.v1.PairingConfirm
import dev.omnilink.protocol.v1.PairingResponse
import dev.omnilink.protocol.v1.hello
import dev.omnilink.protocol.v1.pairingConfirm
import dev.omnilink.protocol.v1.pairingRequest
import dev.omnilink.protocol.v1.pairingReveal
import dev.omnilink.protocol.v1.transferOpen
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import com.google.protobuf.ByteString

internal const val REPLY_TIMEOUT_MS = 10_000
/** Silence on a data connection after which it counts as broken. */
private const val DATA_TIMEOUT_MS = 30_000
/** Pairing waits on a human at the other device. */
private const val PAIRING_TIMEOUT_MS = 120_000

/** One TLS connection to another OmniLink device, with this device as the client. */
class OlpConnection private constructor(
    private val socket: SSLSocket,
    /** The TCP socket under [socket]: closing it unblocks a blocked write, which closing [socket] does not. */
    private val tcp: Socket,
    private val identity: Identity,
    private val own: DeviceInfo,
    private val trust: TrustStore,
) : Closeable {
    private val peerCert: ByteArray = socket.session.peerCertificates.first().encoded

    /** Fingerprint of the certificate the peer proved it holds. */
    val peerId: String = fingerprint(peerCert)

    private val input = DataInputStream(socket.inputStream.buffered())
    private val output = DataOutputStream(socket.outputStream.buffered())

    companion object {
        suspend fun connect(
            identity: Identity,
            own: DeviceInfo,
            trust: TrustStore,
            host: String,
            port: Int,
            connectTimeoutMs: Int = REPLY_TIMEOUT_MS,
        ): OlpConnection = withContext(Dispatchers.IO) {
            val tcp = Socket()
            try {
                tcp.connect(InetSocketAddress(host, port), connectTimeoutMs)
                tcp.tcpNoDelay = true
                val socket = identity.sslContext.socketFactory.createSocket(tcp, host, port, true) as SSLSocket
                socket.soTimeout = REPLY_TIMEOUT_MS
                socket.enabledProtocols = arrayOf("TLSv1.3")
                socket.startHandshake()
                OlpConnection(socket, tcp, identity, own, trust)
            } catch (e: Exception) {
                tcp.close()
                throw e
            }
        }
    }

    /**
     * Runs blocking socket work. A blocked read ignores thread interruption, so
     * cancellation closes the socket, which makes the read fail at once. It closes
     * the TCP socket: closing the TLS one waits for a blocked write to finish first.
     */
    private suspend fun <T> io(block: () -> T): T = coroutineScope {
        val work = async(Dispatchers.IO) { block() }
        try {
            work.await()
        } catch (e: CancellationException) {
            tcp.close()
            throw e
        }
    }

    private fun send(type: String, message: MessageLite) =
        output.writeEnvelope(pack(own.deviceId, type, message))

    private fun receive(type: String): ByteString = input.readEnvelope().expect(type)

    /** Pairs with the peer. Returns true, and records the peer as trusted, only if both users accept. */
    suspend fun pair(approve: suspend (PairingPrompt) -> Boolean): Boolean {
        val nonce = randomBytes(32)
        val response = io {
            send(Types.PAIRING_REQUEST, pairingRequest {
                device = own
                commitment = ByteString.copyFrom(Pairing.commitment(nonce))
            })
            PairingResponse.parseFrom(receive(Types.PAIRING_RESPONSE))
        }
        if (!response.accepted) throw IOException("The other device is not accepting pairing requests")
        if (response.nonce.size() != 32) throw IOException("bad pairing nonce")
        io { send(Types.PAIRING_REVEAL, pairingReveal { this.nonce = ByteString.copyFrom(nonce) }) }

        val code = Pairing.code(identity.certDer, peerCert, nonce, response.nonce.toByteArray())
        val accepted = approve(PairingPrompt(peerId, response.device.name, code))
        val theirs = io {
            send(Types.PAIRING_CONFIRM, pairingConfirm { confirmed = accepted })
            socket.soTimeout = PAIRING_TIMEOUT_MS
            try {
                PairingConfirm.parseFrom(receive(Types.PAIRING_CONFIRM))
            } finally {
                socket.soTimeout = REPLY_TIMEOUT_MS
            }
        }
        val paired = accepted && theirs.confirmed
        if (paired) trust.trust(peerId, response.device.name)
        return paired
    }

    /**
     * Starts a session with an already-paired peer. Incoming feature messages
     * go to [handlers]; call [Session.run] to keep it alive.
     */
    suspend fun openSession(handlers: Map<String, Handler> = emptyMap()): Session {
        if (!trust.isTrusted(peerId)) throw IOException("The other device is not paired")
        val peer = revocable {
            send(Types.HELLO, hello { device = own })
            Hello.parseFrom(receive(Types.HELLO)).device
        }
        if (peer.deviceId != peerId) throw IOException("device id does not match certificate")
        // The reader now waits indefinitely between messages; the session's Ping deadline detects a dead peer.
        socket.soTimeout = 0
        return Session(
            own.deviceId,
            read = { io { input.readEnvelope() } },
            // A write cancelled halfway closes the socket, which is right: the stream would be corrupt.
            write = { io { output.writeEnvelope(it) } },
            handlers,
        )
    }

    /**
     * Makes this a data connection: sends `TransferOpen` instead of `Hello`, then hands the raw streams to
     * [body], which runs blocking. Only for a paired peer; the daemon checks the transfer itself.
     */
    suspend fun <T> openTransfer(transferId: String, offset: Long, body: (InputStream, OutputStream) -> T): T =
        openData(Types.TRANSFER_OPEN, transferOpen {
            this.transferId = transferId
            this.offset = offset
        }, body)

    /** The same with any first frame: `TransferOpen`, or `StreamOpen` for a live capture. */
    suspend fun <T> openData(type: String, first: MessageLite, body: (InputStream, OutputStream) -> T): T {
        if (!trust.isTrusted(peerId)) throw IOException("The other device is not paired")
        return io {
            // A peer that stops sending without closing fails the read after this, as the daemon does.
            socket.soTimeout = DATA_TIMEOUT_MS
            send(type, first)
            body(input, output)
        }
    }

    /** If the peer says we are not paired, forget the pairing on this side too. */
    private suspend fun <T> revocable(block: () -> T): T = try {
        io(block)
    } catch (e: RevokedException) {
        trust.revoke(peerId)
        throw e
    }

    override fun close() = socket.close()
}
