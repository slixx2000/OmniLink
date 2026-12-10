package dev.omnilink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.IBinder
import android.util.Log
import dev.omnilink.net.Link
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * A live capture from this phone to one computer at a time: the microphone (feature 5.2), the camera
 * (5.1) or the screen (5.6). The user starts it here, in the foreground (Android lets nothing else start
 * one); its [CaptureService] runs it, and the computer shows it in use. No setting: starting it is the
 * permission.
 */
abstract class Capture(
    protected val app: OmniLinkApp,
    private val service: Class<out CaptureService>,
    /** The runtime permission to ask for first; null if there is none (the screen asks each time instead). */
    val permission: String?,
) {
    private val links = ConcurrentHashMap<String, Link>()
    private val _streaming = MutableStateFlow<String?>(null)
    /** The computer it goes to now, if any. */
    val streaming: StateFlow<String?> = _streaming
    val error = MutableStateFlow<String?>(null)

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
    }

    fun permitted() = permission == null || app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** From the UI, with the app in front and [permission] granted. */
    fun start(deviceId: String) {
        error.value = null
        app.startForegroundService(Intent(app, service).putExtra(EXTRA_DEVICE, deviceId))
    }

    fun stop() {
        app.startService(Intent(app, service).setAction(ACTION_STOP))
    }

    /** Captures and sends until cancelled or the connection fails; runs in the service. */
    internal suspend fun run(deviceId: String) {
        val link = links[deviceId] ?: throw IllegalStateException("Not connected")
        _streaming.value = deviceId
        try {
            stream(link)
        } finally {
            _streaming.value = null
        }
    }

    protected abstract suspend fun stream(link: Link)

    companion object {
        const val EXTRA_DEVICE = "device"
        const val ACTION_STOP = "dev.omnilink.STOP_CAPTURE"
    }
}

/** Holds a [Capture] in the foreground, as Android requires, with a Stop button. */
abstract class CaptureService(
    /** "microphone", "camera" or "screen": the notification's words and channel. */
    private val what: String,
    private val type: Int,
    private val icon: Int,
    private val notificationId: Int,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    protected abstract fun capture(app: OmniLinkApp): Capture

    /** The notification's title and text, for computer [name]. */
    protected open fun title(name: String) = "${what.replaceFirstChar { it.uppercase() }} on for $name"
    protected open fun text(name: String) = "Apps on $name can use this phone's $what"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as OmniLinkApp
        val deviceId = intent?.getStringExtra(Capture.EXTRA_DEVICE)
        if (intent?.action == Capture.ACTION_STOP || deviceId == null) {
            job?.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        val name = app.paired.value.firstOrNull { it.id == deviceId }?.name ?: "the computer"
        startForeground(notificationId, notification(name), type)
        val capture = capture(app)
        job?.cancel()
        job = scope.launch {
            try {
                capture.run(deviceId)
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    Log.w("OmniLink", "$what stream ended", e)
                    // A write that fails: the computer closed it (the screen's window, say) or the network went.
                    capture.error.value = if (e is java.io.IOException) "Stopped by the computer, or the connection dropped"
                    else e.message ?: e.javaClass.simpleName
                }
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(name: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        val title = what.replaceFirstChar { it.uppercase() }
        manager.createNotificationChannel(NotificationChannel(what, title, NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, javaClass).setAction(Capture.ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, what)
            .setSmallIcon(icon)
            .setContentTitle(title(name))
            .setContentText(text(name))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_cancel), "Stop", stop).build())
            .build()
    }
}
