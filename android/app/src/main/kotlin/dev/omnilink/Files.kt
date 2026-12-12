package dev.omnilink

import android.app.Activity
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.util.Log
import android.util.Size
import dev.omnilink.net.FileSource
import dev.omnilink.net.Inbox
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Outcome
import dev.omnilink.net.Partial
import dev.omnilink.net.Progress
import dev.omnilink.net.Transfers
import dev.omnilink.net.safeName
import dev.omnilink.protocol.v1.FileOffer
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Where received files land, as RELATIVE_PATH and as users see it. */
const val RECEIVED_FOLDER = "Download/OmniLink"

private const val PROGRESS_CHANNEL = "transfers"
private const val RESULT_CHANNEL = "files"
private const val TAG = "file"

/** One transfer as the app shows it. */
data class Shown(val deviceId: String, val computer: String, val progress: Progress)

/**
 * File transfer (features 2.3 and 2.4, a screenshot being just a file), both ways. Pairing is the permission:
 * files from a paired computer are accepted automatically into Download/OmniLink, and the user sends files
 * from the share menu ("Send to computer"), the Send file quick action or the Files plugin page. The protocol
 * lives in [Transfers], one per link, running in [LinkService]'s scope so a transfer outlives the screen.
 *
 * Received files are written straight into a pending MediaStore entry: no second copy at the end (a cache
 * file would need twice the space and a copy of the whole file), MediaStore picks a free name, and an
 * entry abandoned by process death expires by itself. A resume reopens the same entry.
 */
class Files(private val app: OmniLinkApp) {
    // ponytail: like Clipboard, entries of unpaired devices stay until the process ends.
    private val transfers = ConcurrentHashMap<String, Transfers>()
    /** Transfers in progress, by "<device id>/<transfer id>", oldest first. */
    val active = MutableStateFlow<Map<String, Shown>>(emptyMap())
    /** Ended transfers' last state, by the same key, for screens that show results (the flick screen). */
    // ponytail: kept for the process's life, one small entry per transfer; prune if processes live for weeks.
    val ended = MutableStateFlow<Map<String, Progress>>(emptyMap())
    private val posted = ConcurrentHashMap<String, Long>()
    /** Transfer ids of photos sent as a theme (feature 7.4). */
    private val themed = ConcurrentHashMap.newKeySet<String>()
    /** Each computer's latest theme photo (7.4) as it goes, by device id; the photo theme screen shows it. */
    val themeSends = MutableStateFlow<Map<String, Progress>>(emptyMap())
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    fun attach(deviceId: String, link: Link, scope: CoroutineScope) {
        transfers[deviceId] = Transfers(link, MediaStoreInbox(app), scope) { update(deviceId, it) }
    }

    /** Connected computers: where the share menu and the Files page send. */
    fun connected(): List<String> {
        val states = app.linkStates.value
        return app.paired.value.filter { states[it.id] is LinkState.Connected }.map { it.id }
    }

    /**
     * Sends [uris] to each of [deviceIds] that is connected. Blocking: it opens the files on the calling
     * thread, because a share's read grant ends with the activity that received it, while a descriptor
     * opened before then stays readable. Call it off the main thread.
     */
    fun send(uris: List<Uri>, deviceIds: List<String>) {
        if (uris.isEmpty()) return
        val connected = connected()
        val targets = deviceIds.filter { it in connected }.mapNotNull { id -> transfers[id]?.let { id to it } }
        if (targets.isEmpty()) return app.toast("No computer is connected")
        var started = 0
        for (uri in uris) for ((_, transfer) in targets) {
            try {
                transfer.send(open(uri))
                started++
            } catch (e: Exception) {
                Log.w("OmniLink", "cannot send $uri", e)
                app.toast("Cannot read ${uri.lastPathSegment ?: "the file"}: ${e.message}")
            }
        }
        if (started > 0) {
            val names = targets.map { (id, _) -> name(id) }
            app.toast("Sending ${if (uris.size == 1) "1 file" else "${uris.size} files"} to ${names.joinToString()}")
        }
    }

    /**
     * Sends a photo the camera just took to [deviceId] (feature 5.4), quietly: its transfer notification shows
     * it. Blocking. The caller knows it is connected (Photos tracks that from the session's start).
     */
    fun sendPhoto(uri: Uri, deviceId: String) {
        transfers[deviceId]?.send(open(uri, photo = true))
    }

    /** Sends [jpeg] to [deviceId] to make its theme from [colors] (feature 7.4). Returns the transfer id, or null if not connected. */
    fun sendTheme(deviceId: String, jpeg: ByteArray, colors: List<String>): String? {
        val transfer = transfers[deviceId] ?: return null
        // Marked before it starts, so its first report is already seen as a theme's.
        val id = UUID.randomUUID().toString()
        themed += id
        return transfer.send(ThemeSource(jpeg, colors), id)
    }

    /**
     * Sends one file to [deviceId] quietly (the flick screen shows what happens) and returns its transfer id.
     * Blocking, like [send]; throws if the computer is not connected or the file cannot be read.
     */
    fun sendTo(uri: Uri, deviceId: String): String {
        val transfer = transfers[deviceId]?.takeIf { deviceId in connected() } ?: throw IOException("${name(deviceId)} is not connected")
        return transfer.send(open(uri))
    }

    fun cancel(deviceId: String, transferId: String) = transfers[deviceId]?.cancel(transferId)

    private fun open(uri: Uri, photo: Boolean = false): FileSource {
        val resolver = app.contentResolver
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment ?: "file"
        val pfd = resolver.openFileDescriptor(uri, "r") ?: throw IOException("the app sharing it gave no file")
        // ponytail: a pipe (no size) cannot be read twice or from an offset; spool it to the cache if apps do this.
        if (pfd.statSize < 0) {
            pfd.close()
            throw IOException("it is a stream, not a file")
        }
        return ContentSource(safeName(name), resolver.getType(uri).orEmpty(), pfd, photo)
    }

    private fun name(deviceId: String) = app.paired.value.find { it.id == deviceId }?.name ?: "computer"

    private fun update(deviceId: String, p: Progress) {
        val key = "$deviceId/${p.transferId}"
        val computer = name(deviceId)
        val outcome = p.outcome
        val theme = p.transferId in themed
        if (theme) {
            themeSends.update { it + (deviceId to p) }
            if (outcome != null) themed.remove(p.transferId)
        }
        if (outcome == null) {
            active.update { it + (key to Shown(deviceId, computer, p)) }
            // At most two updates a second: Android drops a busy app's notification updates.
            val now = SystemClock.elapsedRealtime()
            if (now - (posted[key] ?: 0) >= 500) {
                posted[key] = now
                manager.notify(TAG, key.hashCode(), progressNotification(key, deviceId, computer, p))
            }
            return
        }
        active.update { it - key }
        ended.update { it + (key to p) }
        posted.remove(key)
        manager.cancel(TAG, key.hashCode())
        val (title, text) = when (outcome) {
            Outcome.Cancelled -> return
            Outcome.Sent if theme -> "Theme applied on $computer" to "Made from your photo"
            is Outcome.Failed if theme -> "Could not change $computer's theme" to themeRefusal(outcome.reason)
            Outcome.Sent -> "Sent ${p.name} to $computer" to "Done"
            is Outcome.Received -> return received(key, computer, p, Uri.parse(outcome.location))
            is Outcome.Failed -> (if (p.incoming) "Could not receive ${p.name}" else "Could not send ${p.name}") to outcome.reason
        }
        manager.createNotificationChannel(NotificationChannel(RESULT_CHANNEL, "Files", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(
            TAG, key.hashCode(),
            Notification.Builder(app, RESULT_CHANNEL)
                .setSmallIcon(R.drawable.ic_files)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun progressNotification(key: String, deviceId: String, computer: String, p: Progress): Notification {
        manager.createNotificationChannel(NotificationChannel(PROGRESS_CHANNEL, "Transfers in progress", NotificationManager.IMPORTANCE_LOW))
        val cancel = PendingIntent.getBroadcast(
            app, key.hashCode(),
            Intent(app, CancelTransferReceiver::class.java).putExtra("device", deviceId).putExtra("transfer", p.transferId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val measured = p.size > 0 || p.bytes > 0 || p.incoming
        return Notification.Builder(app, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.ic_transferring)
            .setContentTitle(if (p.incoming) "Receiving ${p.name} from $computer" else "Sending ${p.name} to $computer")
            .setContentText(if (measured) progressText(app, p) else "Preparing…")
            .setProgress(1000, permille(p), !measured)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(app, R.drawable.ic_cancel), "Cancel", cancel).build())
            .build()
    }

    /** "Received <name> from <computer>"; a tap opens the file, an image shows inline. */
    private fun received(key: String, computer: String, p: Progress, uri: Uri) {
        val resolver = app.contentResolver
        // MediaStore makes a taken name unique (" (1)") only when the entry is published, so ask for it now.
        val name = runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: p.name
        val type = resolver.getType(uri)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        manager.createNotificationChannel(NotificationChannel(RESULT_CHANNEL, "Files", NotificationManager.IMPORTANCE_DEFAULT))
        val builder = Notification.Builder(app, RESULT_CHANNEL)
            .setSmallIcon(R.drawable.ic_files)
            .setContentTitle("Received $name from $computer")
            .setContentText("In $RECEIVED_FOLDER · tap to open")
            .setContentIntent(PendingIntent.getActivity(app, key.hashCode(), view, PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
        if (type?.startsWith("image/") == true) {
            runCatching { resolver.loadThumbnail(uri, Size(1024, 1024), null) }.getOrNull()?.let {
                builder.setLargeIcon(it).setStyle(Notification.BigPictureStyle().bigPicture(it).bigLargeIcon(null as Icon?))
            }
        }
        manager.notify(TAG, key.hashCode(), builder.build())
    }

    /** Opens Download/OmniLink in a file manager, or the system's Downloads view where that is not possible. */
    fun openFolder(context: Context) {
        val folder = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$RECEIVED_FOLDER")
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(folder, DocumentsContract.Document.MIME_TYPE_DIR)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: ActivityNotFoundException) {
            context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

fun permille(p: Progress): Int = if (p.size <= 0) 0 else (p.bytes * 1000 / p.size).toInt()

/** "1.2 MB of 4.5 MB". */
fun progressText(context: Context, p: Progress) =
    "${Formatter.formatShortFileSize(context, p.bytes)} of ${Formatter.formatShortFileSize(context, p.size)}"

/** A file another app handed over, held open by [pfd]; each read gets its own descriptor. */
private class ContentSource(
    override val name: String,
    override val mimeType: String,
    private val pfd: ParcelFileDescriptor,
    override val photo: Boolean = false,
) : FileSource {
    override fun open(offset: Long): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(pfd.dup()).also { it.channel.position(offset) }

    override fun close() = pfd.close()
}

/** A theme photo (7.4), re-encoded in memory. */
private class ThemeSource(private val jpeg: ByteArray, override val theme: List<String>) : FileSource {
    override val name = "theme-photo.jpg"
    override val mimeType = "image/jpeg"
    override fun open(offset: Long): InputStream = jpeg.inputStream(offset.toInt(), jpeg.size - offset.toInt())
    override fun close() {}
}

/** Pending entries in the Downloads collection under Download/OmniLink. Needs no permission on Android 10+. */
private class MediaStoreInbox(private val context: Context) : Inbox {
    override fun free(): Long = runCatching {
        context.getSystemService(StorageManager::class.java).getAllocatableBytes(StorageManager.UUID_DEFAULT)
    }.getOrElse { Environment.getDataDirectory().usableSpace }

    override fun create(offer: FileOffer): Partial {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName(offer.name))
            if (offer.mimeType.isNotEmpty()) put(MediaStore.MediaColumns.MIME_TYPE, offer.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, RECEIVED_FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore refused the file")
        // A pending entry has no file on disk until first opened for writing; reading it would fail (ENOENT).
        context.contentResolver.openFileDescriptor(uri, "w")?.close()
        return MediaStorePartial(context, uri)
    }
}

private class MediaStorePartial(context: Context, private val uri: Uri) : Partial {
    private val resolver = context.contentResolver

    override val length: Long
        get() = resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0

    override fun read(): InputStream = resolver.openInputStream(uri) ?: throw IOException("cannot read $uri")

    // "rw" neither truncates nor depends on a provider honouring append mode; write after what is there.
    override fun append(): OutputStream {
        val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("cannot write $uri")
        return ParcelFileDescriptor.AutoCloseOutputStream(pfd).also { it.channel.position(it.channel.size()) }
    }

    override fun commit(): String {
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri.toString()
    }

    override fun discard() {
        resolver.delete(uri, null, null)
    }
}

/** The Cancel button on a transfer's progress notification. */
class CancelTransferReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val files = (context.applicationContext as OmniLinkApp).files
        files.cancel(intent.getStringExtra("device") ?: return, intent.getStringExtra("transfer") ?: return)
    }
}

/**
 * The share-sheet target "Send to computer": shared files go to every connected computer, shared text to
 * the clipboard of those with clipboard sync on. Translucent rather than invisible, because it must stay
 * alive (and so keep the read grant) while it opens the files off the main thread.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as OmniLinkApp
        val uris = sharedUris(intent).filter { shareable(it.scheme, it.authority, packageName) }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        when {
            uris.isNotEmpty() -> {
                val what = if (uris.size == 1) "this file" else "these ${uris.size} files"
                confirmShare("Send $what to your computer?", null, finishes = false) {
                    thread {
                        try {
                            app.files.send(uris, app.files.connected())
                        } finally {
                            runOnUiThread { finish() }
                        }
                    }
                }
            }
            intent.action == Intent.ACTION_SEND && text != null ->
                confirmShare("Copy this to your computer's clipboard?", text) { app.clipboard.send(text, sensitive = false) }
            else -> finish()
        }
    }

}

/** The files a share intent carries. */
@Suppress("DEPRECATION") // The typed getters are API 33.
fun sharedUris(intent: Intent): List<Uri> = when (intent.action) {
    Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
    Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
    else -> emptyList()
}

/**
 * Only another app's content URIs: a `file:` URI or one of our own would have this app read what the sharing
 * app itself cannot (its private files, or photos once photo sync holds the permission).
 */
fun shareable(scheme: String?, authority: String?, ownPackage: String): Boolean =
    scheme == "content" && authority != null && !authority.startsWith(ownPackage)

/**
 * Asks before a share reaches the computer. Any app can start the share activities directly, not only the
 * share sheet, so nothing goes without this tap. Finishes the activity unless [finishes] is false (then
 * [send] must).
 */
fun Activity.confirmShare(question: String, detail: CharSequence?, finishes: Boolean = true, send: () -> Unit) {
    var sent = false
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle(question)
        .setMessage(detail?.let { if (it.length > 300) "${it.take(300)}…" else it })
        .setPositiveButton("Send") { _, _ ->
            sent = true
            send()
        }
        .setNegativeButton("Cancel", null)
        .setOnDismissListener { if (!sent || finishes) finish() }
        .show()
}
