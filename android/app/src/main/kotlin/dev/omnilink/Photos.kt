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
import dev.omnilink.net.Link
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.ConcurrentHashMap

/**
 * Feature 5.4: each photo the camera takes goes to the computers that have it on, as a file transfer marked
 * as a photo (the desktop keeps those in Pictures/OmniLink). Per computer, the newest MediaStore id sent is
 * kept, so photos taken while it was away go when it reconnects.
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

    /** Called when it is turned on for [deviceId]. */
    fun startFromNow(deviceId: String) = worker.post {
        sent.edit().putLong(deviceId, newest()).apply()
    }

    /** Sends each computer that has it on the camera's photos it has not had. On [worker]. */
    private fun sendNew() {
        if (!permitted()) return
        for (device in app.paired.value.filter { it.sendPhotos && it.id in online }) {
            val mark = sent.getLong(device.id, -1)
            if (mark < 0) {
                sent.edit().putLong(device.id, newest()).apply()
                continue
            }
            for (id in photosToSend(since(mark), mark)) {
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

    /** (id, relative path) of finished images newer than [mark], oldest first. */
    private fun since(mark: Long): List<Pair<Long, String>> = try {
        app.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.RELATIVE_PATH),
            "${MediaStore.Images.Media._ID} > ? AND ${MediaStore.Images.Media.IS_PENDING} = 0",
            arrayOf(mark.toString()),
            "${MediaStore.Images.Media._ID} ASC",
        )?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to (c.getString(1) ?: "")) } }.orEmpty()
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

/**
 * The ids, oldest first, among [rows] (id, relative path) newer than [mark] that the camera took: under
 * DCIM/Camera, where Android's camera apps save. Not screenshots (Samsung keeps those in DCIM/Screenshots),
 * downloads or other apps' pictures.
 */
fun photosToSend(rows: List<Pair<Long, String>>, mark: Long): List<Long> =
    rows.filter { (id, path) -> id > mark && path.startsWith("DCIM/Camera/") }.map { it.first }.sorted()
