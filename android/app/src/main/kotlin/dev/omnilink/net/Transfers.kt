package dev.omnilink.net

import com.google.protobuf.ByteString
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.FileCancel
import dev.omnilink.protocol.v1.FileDone
import dev.omnilink.protocol.v1.FileOffer
import dev.omnilink.protocol.v1.FileResponse
import dev.omnilink.protocol.v1.fileCancel
import dev.omnilink.protocol.v1.fileDone
import dev.omnilink.protocol.v1.fileOffer
import dev.omnilink.protocol.v1.fileResponse
import dev.omnilink.protocol.v1.photoTheme
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Attempts at one outgoing file before giving up; each later one resumes where the receiver stopped. */
private const val ATTEMPTS = 3

/**
 * How long a broken data connection waits for a `FileCancel` before counting as an interruption: a peer that
 * cancels closes the data connection just before its `FileCancel` arrives on the session.
 */
private const val CANCEL_GRACE_MS = 2_000L

private const val CANCELLED_THERE = "Cancelled on the computer"

/** A file to send: opened once to measure and hash it, then once per attempt from the offset asked for. */
interface FileSource : Closeable {
    val name: String
    val mimeType: String
    /** A photo just taken (feature 5.4), which the desktop keeps apart. */
    val photo: Boolean get() = false
    /** The colours to make the desktop's theme from, with this photo as its wallpaper (feature 7.4); null for a plain file. */
    val theme: List<String>? get() = null
    fun open(offset: Long): InputStream
}

/** Where received files go. */
interface Inbox {
    /** Bytes that may still be stored. */
    fun free(): Long
    /** A new, empty file for [offer], invisible until committed. */
    fun create(offer: FileOffer): Partial
}

/** A file being received. */
interface Partial {
    /** Bytes held so far. */
    val length: Long
    fun read(): InputStream
    /** Writes after the [length] bytes already held. */
    fun append(): OutputStream
    /** Makes the file visible and returns where it is. */
    fun commit(): String
    fun discard()
}

sealed interface Outcome {
    data object Sent : Outcome
    data class Received(val location: String) : Outcome
    data class Failed(val reason: String) : Outcome
    /** Cancelled on this device. */
    data object Cancelled : Outcome
}

/** One transfer's state as reported to the app. [size] is 0 until an outgoing file is measured. */
data class Progress(
    val transferId: String,
    val name: String,
    val incoming: Boolean,
    val size: Long = 0,
    val bytes: Long = 0,
    /** Null while the transfer runs. */
    val outcome: Outcome? = null,
)

/** Writing failed on this side (storage), as opposed to the connection failing. */
class WriteFailed(cause: Exception) : IOException(cause.message ?: cause.javaClass.simpleName, cause)

/**
 * File transfer (feature 2.3) with one device, both ways, as `files.proto` describes it. Control messages
 * travel on [link]'s session; contents go over a data connection this side always opens ([Link.openTransfer]).
 * Incoming files are accepted automatically into [inbox]. Every change is passed to [report]; jobs run in
 * [scope]. File messages about a transfer this device does not know get `Error{INVALID}`.
 */
class Transfers(
    private val link: Link,
    private val inbox: Inbox,
    private val scope: CoroutineScope,
    private val replyTimeoutMs: Long = 120_000,
    private val report: (Progress) -> Unit,
) {
    private class Outgoing {
        lateinit var job: Job
        val responses = Channel<FileResponse>(Channel.CONFLATED)
        val done = Channel<FileDone>(Channel.CONFLATED)
        /** An offer is out, so giving up must tell the receiver. */
        @Volatile var offered = false
        @Volatile var peerCancelled = false
    }

    private class Incoming(val offer: FileOffer) {
        lateinit var job: Job
        /** Kept after an interruption, so a new offer with the same transfer id resumes it. */
        @Volatile var partial: Partial? = null
        @Volatile var peerCancelled = false
    }

    private val outgoing = ConcurrentHashMap<String, Outgoing>()
    // ponytail: in memory, so a resume works only while the process lives; a partial left behind by process
    // death is never resumed (on Android its pending MediaStore entry expires after a week).
    private val incoming = ConcurrentHashMap<String, Incoming>()

    init {
        link.on(Types.FILE_OFFER) { onOffer(it) }
        link.on(Types.FILE_RESPONSE) {
            val response = FileResponse.parseFrom(it.payload)
            sending(response.transferId).responses.trySend(response)
        }
        link.on(Types.FILE_DONE) {
            val done = FileDone.parseFrom(it.payload)
            sending(done.transferId).done.trySend(done)
        }
        link.on(Types.FILE_CANCEL) {
            val id = FileCancel.parseFrom(it.payload).transferId
            require(stop(id, byPeer = true)) { "unknown transfer $id" }
        }
    }

    private fun sending(id: String) = outgoing[id] ?: throw IllegalArgumentException("unknown transfer $id")

    /** Starts sending [source], which this then owns and closes. Returns the transfer id. */
    fun send(source: FileSource, id: String = UUID.randomUUID().toString()): String {
        val out = Outgoing()
        out.job = scope.launch(Dispatchers.IO, CoroutineStart.LAZY) { upload(id, source, out) }
        outgoing[id] = out
        out.job.start()
        return id
    }

    /** Cancels a transfer on this side and tells the other device. */
    fun cancel(transferId: String) {
        val offered = outgoing[transferId]?.offered ?: true
        if (stop(transferId, byPeer = false) && offered) scope.launch {
            runCatching { link.send(Types.FILE_CANCEL, fileCancel { this.transferId = transferId }) }
        }
    }

    private fun stop(id: String, byPeer: Boolean): Boolean {
        outgoing[id]?.let {
            it.peerCancelled = byPeer
            it.job.cancel()
            return true
        }
        val record = incoming.remove(id) ?: return false
        record.peerCancelled = byPeer
        scope.launch(Dispatchers.IO) {
            record.job.cancelAndJoin()
            record.partial?.let { runCatching { it.discard() } }
        }
        return true
    }

    private suspend fun upload(id: String, source: FileSource, out: Outgoing) {
        var progress = Progress(id, source.name, incoming = false)
        report(progress)
        try {
            val (size, sha) = source.open(0).use(::measure)
            progress = progress.copy(size = size)
            report(progress)
            val offer = offerFor(id, source, size, sha)
            var attempt = 1
            while (true) {
                out.offered = true
                link.send(Types.FILE_OFFER, offer)
                val response = withTimeoutOrNull(replyTimeoutMs) { out.responses.receive() }
                    ?: throw IOException("No answer from the other device")
                if (!response.accepted) {
                    out.offered = false
                    report(progress.copy(outcome = Outcome.Failed(response.reason.ifEmpty { "Refused by the other device" })))
                    return
                }
                if (response.offset !in 0..size) throw IOException("The other device asked for offset ${response.offset}")
                try {
                    link.openTransfer(id, response.offset) { _, output ->
                        source.open(response.offset).use { copyExactly(it, output, size - response.offset, null, reporter(progress, response.offset)) }
                        output.flush()
                    }
                } catch (e: IOException) {
                    // A dropped connection: offer again once the session is back; the receiver says where to resume.
                    // Not at once: a receiver that cancelled would otherwise get the offer again before its FileCancel lands.
                    delay(CANCEL_GRACE_MS)
                    if (attempt++ >= ATTEMPTS) throw e
                    withTimeoutOrNull(60_000) { link.state.first { it is LinkState.Connected } } ?: throw e
                    continue
                }
                val done = withTimeoutOrNull(replyTimeoutMs) { out.done.receive() }
                    ?: throw IOException("No answer from the other device")
                out.offered = false
                report(progress.copy(bytes = size, outcome = if (done.ok) Outcome.Sent else Outcome.Failed(done.error.ifEmpty { "Failed" })))
                return
            }
        } catch (e: CancellationException) {
            report(progress.copy(outcome = if (out.peerCancelled) Outcome.Failed(CANCELLED_THERE) else Outcome.Cancelled))
            throw e
        } catch (e: Exception) {
            if (out.offered) runCatching { link.send(Types.FILE_CANCEL, fileCancel { transferId = id }) }
            report(progress.copy(outcome = Outcome.Failed(e.message ?: e.javaClass.simpleName)))
        } finally {
            outgoing.remove(id)
            source.close()
        }
    }

    private fun onOffer(envelope: Envelope) {
        val offer = FileOffer.parseFrom(envelope.payload)
        require(offer.transferId.length in 1..64) { "transfer_id must have 1 to 64 characters" }
        require(offer.sha256.size() == 32) { "sha256 must be 32 bytes" }
        val record = Incoming(offer)
        val previous = incoming.put(offer.transferId, record)
        record.job = scope.launch(Dispatchers.IO, CoroutineStart.LAZY) { receive(record, previous, envelope.messageId) }
        record.job.start()
    }

    private suspend fun receive(record: Incoming, previous: Incoming?, requestId: String) {
        val offer = record.offer
        val id = offer.transferId
        val progress = Progress(id, safeName(offer.name), incoming = true, size = offer.size)
        try {
            // An offer again for a transfer this side holds part of: resume it if it is the same file.
            record.partial = previous?.partial
            previous?.job?.cancelAndJoin()
            var partial = previous?.partial
            if (partial != null && !(previous!!.offer.size == offer.size && previous.offer.sha256 == offer.sha256 && partial.length <= offer.size)) {
                partial.discard()
                partial = null
                record.partial = null
            }
            var response = answer(offer, partial?.length ?: 0, inbox.free())
            if (response.accepted && partial == null) {
                partial = try {
                    inbox.create(offer)
                } catch (e: Exception) {
                    response = fileResponse { transferId = id; accepted = false; reason = "The phone could not create the file" }
                    null
                }
                record.partial = partial
            }
            link.send(Types.FILE_RESPONSE, response, requestId)
            val target = partial ?: run {
                incoming.remove(id, record)
                report(progress.copy(outcome = Outcome.Failed(response.reason)))
                return
            }
            val offset = response.offset
            val digest = MessageDigest.getInstance("SHA-256")
            // Only a resume reads the part held (a fresh MediaStore entry has no file to read). The partial's own
            // storage failing is not an interrupted connection: nothing to resume.
            if (offset > 0) try {
                target.read().use { copyExactly(it, null, offset, digest) }
            } catch (e: IOException) {
                throw WriteFailed(e)
            }
            report(progress.copy(bytes = offset))
            link.openTransfer(id, offset) { input, _ ->
                target.append().use { copyExactly(input, it, offer.size - offset, digest, reporter(progress, offset)) }
            }
            incoming.remove(id, record)
            if (!digest.digest().contentEquals(offer.sha256.toByteArray())) {
                target.discard()
                finish(id, ok = false, "checksum mismatch")
                report(progress.copy(outcome = Outcome.Failed("The file arrived damaged (checksum mismatch)")))
                return
            }
            val location = try {
                target.commit()
            } catch (e: Exception) {
                throw WriteFailed(e)
            }
            finish(id, ok = true, "")
            report(progress.copy(bytes = offer.size, outcome = Outcome.Received(location)))
        } catch (e: CancellationException) {
            report(progress.copy(outcome = if (record.peerCancelled) Outcome.Failed(CANCELLED_THERE) else Outcome.Cancelled))
            throw e
        } catch (e: IOException) {
            if (e !is WriteFailed) {
                // The connection dropped: keep the partial for a new offer with this transfer id, unless the
                // FileCancel that explains the drop follows (stop() then cancels this wait and deletes the partial).
                try {
                    delay(CANCEL_GRACE_MS)
                } catch (c: CancellationException) {
                    report(progress.copy(outcome = if (record.peerCancelled) Outcome.Failed(CANCELLED_THERE) else Outcome.Cancelled))
                    throw c
                }
                report(progress.copy(outcome = Outcome.Failed("Interrupted; it resumes if the computer sends it again")))
                return
            }
            fail(record, e)
        } catch (e: Exception) {
            fail(record, e)
        }
    }

    /** Storage failed: nothing to resume. */
    private suspend fun fail(record: Incoming, e: Exception) {
        val id = record.offer.transferId
        incoming.remove(id, record)
        record.partial?.let { runCatching { it.discard() } }
        val reason = "Could not save the file: ${e.message ?: e.javaClass.simpleName}"
        finish(id, ok = false, reason)
        report(Progress(id, safeName(record.offer.name), incoming = true, size = record.offer.size, outcome = Outcome.Failed(reason)))
    }

    private suspend fun finish(id: String, ok: Boolean, error: String) {
        runCatching {
            link.send(Types.FILE_DONE, fileDone {
                transferId = id
                this.ok = ok
                this.error = error
            })
        }
    }

    /** Reports [base] with a new byte count whenever the whole percentage changes. */
    private fun reporter(base: Progress, offset: Long): (Long) -> Unit {
        var last = -1L
        return { n ->
            val bytes = offset + n
            val percent = if (base.size == 0L) 100 else bytes * 100 / base.size
            if (percent != last) {
                last = percent
                report(base.copy(bytes = bytes))
            }
        }
    }
}

/** The offer for [source], measured as [size] bytes with SHA-256 [sha]. */
fun offerFor(id: String, source: FileSource, size: Long, sha: ByteArray): FileOffer = fileOffer {
    transferId = id
    name = source.name
    this.size = size
    sha256 = ByteString.copyFrom(sha)
    mimeType = source.mimeType
    photo = source.photo
    source.theme?.let { theme = photoTheme { colors += it } }
}

/** The receiver's answer: resume from the [held] bytes, unless the rest does not fit in [free] bytes. */
fun answer(offer: FileOffer, held: Long, free: Long): FileResponse = fileResponse {
    transferId = offer.transferId
    val offset = held.coerceIn(0, offer.size)
    if (offer.size - offset > free) {
        accepted = false
        reason = "Not enough storage on the phone"
    } else {
        accepted = true
        this.offset = offset
    }
}

/** Size and SHA-256 of everything [input] yields. */
fun measure(input: InputStream): Pair<Long, ByteArray> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return size to digest.digest()
        digest.update(buffer, 0, n)
        size += n
    }
}

/**
 * Copies exactly [count] bytes from [from] to [to] (or nowhere), feeding them to [digest] and reporting the
 * running total. Fails if [from] ends early; a failed write is a [WriteFailed].
 */
fun copyExactly(from: InputStream, to: OutputStream?, count: Long, digest: MessageDigest?, progress: (Long) -> Unit = {}) {
    val buffer = ByteArray(64 * 1024)
    var done = 0L
    while (done < count) {
        val n = from.read(buffer, 0, minOf(buffer.size.toLong(), count - done).toInt())
        if (n < 0) throw EOFException("The connection ended after $done of $count bytes")
        digest?.update(buffer, 0, n)
        try {
            to?.write(buffer, 0, n)
        } catch (e: IOException) {
            throw WriteFailed(e)
        }
        done += n
        progress(done)
    }
}

/** Keeps under the 255-byte file name limit, leaving room for the " (1)" a store adds to make a name unique. */
private const val MAX_NAME_BYTES = 200

/**
 * A received name made safe to save: the base name only, no control characters, no leading dots, at most
 * [MAX_NAME_BYTES] of UTF-8 with the extension kept, and "file" when nothing is left.
 */
fun safeName(name: String): String {
    val base = name.substringAfterLast('/').substringAfterLast('\\').filterNot { it.isISOControl() }.trim().trimStart('.')
    if (base.isEmpty()) return "file"
    val ext = base.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 16 }?.let { ".$it" }.orEmpty()
    var stem = base.removeSuffix(ext)
    while ((stem + ext).encodeToByteArray().size > MAX_NAME_BYTES) stem = stem.dropLast(1)
    return (stem.trimEnd() + ext).ifEmpty { "file" }
}
