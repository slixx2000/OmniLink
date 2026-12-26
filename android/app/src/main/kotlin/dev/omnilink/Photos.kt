package dev.omnilink

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.graphics.Bitmap
import android.util.Size
import com.google.protobuf.ByteString
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.ErrorCode
import dev.omnilink.protocol.v1.PhotoEntry
import dev.omnilink.protocol.v1.PhotoListRequest
import dev.omnilink.protocol.v1.PhotoRequest
import dev.omnilink.protocol.v1.error
import dev.omnilink.protocol.v1.photoEntry
import dev.omnilink.protocol.v1.photoList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.ConcurrentHashMap

/**
 * Feature 5.4: each photo the camera takes goes to the computers that have it on, as a file transfer marked
 * as a photo (the desktop keeps those in Pictures/OmniLink). Per computer, the newest MediaStore id sent is
 * kept, so photos taken while it was away go when it reconnects. When it was turned on is kept too: that id says
 * nothing if Android showed only some photos then (issue #77).
 *
 * Feature 5.5: a computer this phone allows may browse its images, a page at a time with small thumbnails,
 * and fetch one, which goes the same way as a new photo.
 *
 * ponytail: a photo counts as sent once its transfer starts; one that then fails shows a failed transfer
 * notification and is not retried. Track outcomes if that loses photos.
 */
class Photos(private val app: OmniLinkApp) {
    // Lazy: this is made with OmniLinkApp, before it has a context to read preferences from.
    private val sent by lazy { app.getSharedPreferences("photos", Context.MODE_PRIVATE) }
    // One thread: queries, opening files and the marks never race.
    private val worker = Handler(HandlerThread("photos").apply { start() }.looper)
    private val observer = object : ContentObserver(worker) {
        override fun onChange(selfChange: Boolean) = sendNew()
    }
    private var watching = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Computers with a session now, from its start: app.linkStates may say Connected only a moment later.
    private val online = ConcurrentHashMap.newKeySet<String>()

    val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    /** All photos, not just some picked (Android 14 can grant only those): new ones must be visible. */
    fun permitted() = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun attach(deviceId: String, link: Link) {
        synchronized(this) {
            if (!watching) {
                app.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
                watching = true
            }
        }
        link.on(Types.PHOTO_LIST_REQUEST) { envelope ->
            allowed(deviceId)
            val request = PhotoListRequest.parseFrom(envelope.payload)
            // Thumbnails take a while: not on the reader loop.
            scope.launch {
                val reply = runCatching { photoList { photos.addAll(page(request.beforeId, request.limit)) } }
                reply.onSuccess { link.send(Types.PHOTO_LIST, it, envelope.messageId) }
                reply.onFailure {
                    Log.w("OmniLink", "photo page failed", it)
                    link.send(Types.ERROR, error {
                        code = ErrorCode.ERROR_CODE_INVALID
                        message = it.message ?: it.javaClass.simpleName
                    }, envelope.messageId)
                }
            }
        }
        // A refusal throws here, which the session answers as Error INVALID with this message.
        link.on(Types.PHOTO_REQUEST) { envelope ->
            allowed(deviceId)
            val id = PhotoRequest.parseFrom(envelope.payload).id
            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            worker.post {
                try {
                    app.files.sendPhoto(uri, deviceId)
                } catch (e: Exception) {
                    Log.w("OmniLink", "cannot send photo $id", e)
                    scope.launch {
                        runCatching {
                            link.send(Types.ERROR, error {
                                code = ErrorCode.ERROR_CODE_INVALID
                                message = "No such photo on the phone"
                            }, envelope.messageId)
                        }
                    }
                }
            }
        }
        link.whileConnected {
            online.add(deviceId)
            try {
                worker.post(::sendNew)
                awaitCancellation()
            } finally {
                online.remove(deviceId)
            }
        }
    }

    private fun allowed(deviceId: String) {
        check(app.paired.value.any { it.id == deviceId && it.browsePhotos }) { "Browsing photos is off for this computer on the phone" }
        check(permitted()) { "OmniLink on the phone has no access to photos" }
    }

    /** Images older than [before] (0: the newest), newest first, with thumbnails, fitting one frame. */
    private fun page(before: Long, limit: Int): List<PhotoEntry> {
        val columns = arrayOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.SIZE,
        )
        val selection = if (before > 0) "${MediaStore.Images.Media._ID} < ?" else null
        val args = if (before > 0) arrayOf(before.toString()) else null
        val entries = mutableListOf<PhotoEntry>()
        var bytes = 0
        app.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, columns, selection, args, "${MediaStore.Images.Media._ID} DESC")?.use { c ->
            while (entries.size < pageSize(limit) && c.moveToNext()) {
                val id = c.getLong(0)
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                val thumbnail = runCatching {
                    val bitmap = app.contentResolver.loadThumbnail(uri, Size(THUMBNAIL, THUMBNAIL), null)
                    ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                }.getOrDefault(ByteArray(0))
                if (!fits(bytes, thumbnail.size)) break
                bytes += thumbnail.size
                entries += photoEntry {
                    this.id = id
                    name = c.getString(1).orEmpty()
                    takenMs = if (c.isNull(2)) c.getLong(3) * 1000 else c.getLong(2)
                    size = c.getLong(4)
                    this.thumbnail = ByteString.copyFrom(thumbnail)
                }
            }
        }
        return entries
    }

    /** Called when it is turned on for [deviceId]. */
    fun startFromNow(deviceId: String) {
        val now = System.currentTimeMillis() / 1000
        worker.post { sent.edit().putLong(deviceId, newest()).putLong("from:$deviceId", now).apply() }
    }

    /** Sends each computer that has it on the camera's photos it has not had. On [worker]. */
    private fun sendNew() {
        if (!permitted()) return
        for (device in app.paired.value.filter { it.sendPhotos && it.id in online }) {
            val mark = sent.getLong(device.id, -1)
            if (mark < 0) {
                startFromNow(device.id)
                continue
            }
            for (id in photosToSend(since(mark), mark, sent.getLong("from:${device.id}", 0))) {
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                try {
                    app.files.sendPhoto(uri, device.id)
                } catch (e: Exception) {
                    Log.w("OmniLink", "cannot send photo $id", e)
                }
                sent.edit().putLong(device.id, id).apply()
            }
        }
    }

    /** Finished images newer than [mark], oldest first. */
    private fun since(mark: Long): List<Image> = try {
        app.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DATE_ADDED),
            "${MediaStore.Images.Media._ID} > ? AND ${MediaStore.Images.Media.IS_PENDING} = 0",
            arrayOf(mark.toString()),
            "${MediaStore.Images.Media._ID} ASC",
        )?.use { c -> buildList { while (c.moveToNext()) add(Image(c.getLong(0), c.getString(1) ?: "", c.getLong(2))) } }.orEmpty()
    } catch (e: SecurityException) {
        emptyList()
    }

    private fun newest(): Long = try {
        app.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Images.Media._ID), null, null,
            "${MediaStore.Images.Media._ID} DESC",
        )?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
    } catch (e: SecurityException) {
        0L
    }
}

/** An image in the MediaStore; [added] is when it got there, in seconds since 1970. */
data class Image(val id: Long, val path: String, val added: Long)

/**
 * The ids, oldest first, among [images] newer than [mark] and added at [from] or later that the camera took: under
 * DCIM/Camera, where Android's camera apps save. Not screenshots (Samsung keeps those in DCIM/Screenshots),
 * downloads or other apps' pictures.
 */
fun photosToSend(images: List<Image>, mark: Long, from: Long): List<Long> =
    images.filter { it.id > mark && it.added >= from && it.path.startsWith("DCIM/Camera/") }.map { it.id }.sorted()

/** The size asked of `loadThumbnail`, in pixels; Android may return a little more. */
const val THUMBNAIL = 256

/** Photos in one page: what the computer asked for, at least 1 and at most 60. */
fun pageSize(asked: Int) = asked.coerceIn(1, 60)

/** Whether a thumbnail of [next] bytes still fits a page holding [used]: under 1 MiB frames, with room to spare. */
fun fits(used: Int, next: Int) = used + next <= 900 * 1024
