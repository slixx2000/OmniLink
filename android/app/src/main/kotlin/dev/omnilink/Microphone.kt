package dev.omnilink

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.util.Log
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.StreamKind
import dev.omnilink.protocol.v1.streamOpen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * This phone's microphone as a microphone on a computer (feature 5.2). The user starts it here, in the
 * foreground (Android lets nothing else record); [MicrophoneService] records while it runs, and the
 * computer shows it in use. No setting: starting it is the permission, each time.
 */
class Microphone(private val app: OmniLinkApp) {
    private val links = ConcurrentHashMap<String, Link>()
    private val _streaming = MutableStateFlow<String?>(null)
    /** The computer the microphone goes to now, if any. */
    val streaming: StateFlow<String?> = _streaming
    val error = MutableStateFlow<String?>(null)

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
    }

    fun permitted() = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** From the UI, with the app in front and RECORD_AUDIO granted. */
    fun start(deviceId: String) {
        error.value = null
        app.startForegroundService(Intent(app, MicrophoneService::class.java).putExtra(EXTRA_DEVICE, deviceId))
    }

    fun stop() {
        app.startService(Intent(app, MicrophoneService::class.java).setAction(ACTION_STOP))
    }

    /** Records and sends until cancelled or the connection fails; runs in the service. */
    @SuppressLint("MissingPermission") // checked by the UI before start; a revoked one fails below
    internal suspend fun stream(deviceId: String) {
        val link = links[deviceId] ?: throw IllegalStateException("Not connected")
        val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), CHUNK * 4)
        // Voice communication: the phone's echo cancelling and noise suppression, as for a call.
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("The microphone is not available")
            recorder.startRecording()
            _streaming.value = deviceId
            val open = streamOpen {
                kind = StreamKind.STREAM_KIND_MICROPHONE
                sampleRate = RATE
                channels = 1
            }
            link.openStream(Types.STREAM_OPEN, open) { _, output ->
                pumpAudio({ recorder.read(it, 0, it.size) }, output)
            }
        } finally {
            _streaming.value = null
            recorder.release()
        }
    }

    companion object {
        const val RATE = 48_000
        /** 20 ms of mono 16-bit audio. */
        const val CHUNK = RATE / 50 * 2
        const val EXTRA_DEVICE = "device"
        const val ACTION_STOP = "dev.omnilink.STOP_MICROPHONE"
    }
}

/**
 * Copies audio from [read] (bytes read, or negative on error) to [out] in [Microphone.CHUNK]s until [read]
 * fails or [out] throws; the caller's cancellation closes the connection, which makes the write throw.
 */
fun pumpAudio(read: (ByteArray) -> Int, out: OutputStream) {
    val buffer = ByteArray(Microphone.CHUNK)
    while (true) {
        val count = read(buffer)
        if (count < 0) throw IllegalStateException("The microphone stopped ($count)")
        if (count > 0) {
            out.write(buffer, 0, count)
            out.flush()
        }
    }
}

/** Holds the microphone in the foreground, as Android requires, with a Stop button. */
class MicrophoneService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as OmniLinkApp
        val deviceId = intent?.getStringExtra(Microphone.EXTRA_DEVICE)
        if (intent?.action == Microphone.ACTION_STOP || deviceId == null) {
            job?.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        val name = app.paired.value.firstOrNull { it.id == deviceId }?.name ?: "the computer"
        startForeground(NOTIFICATION_ID, notification(name), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        job?.cancel()
        job = scope.launch {
            try {
                app.microphone.stream(deviceId)
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    Log.w("OmniLink", "microphone stream ended", e)
                    app.microphone.error.value = e.message ?: e.javaClass.simpleName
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
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Microphone", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, MicrophoneService::class.java).setAction(Microphone.ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_microphone)
            .setContentTitle("Microphone on for $name")
            .setContentText("Apps on $name can hear this phone")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_cancel), "Stop", stop).build())
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "microphone"
        const val NOTIFICATION_ID = 5
    }
}
