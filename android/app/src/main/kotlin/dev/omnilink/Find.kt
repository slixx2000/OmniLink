package dev.omnilink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.RingPhone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How long the phone rings unless it is stopped first. */
const val RING_MS = 2 * 60_000L

private const val CHANNEL_ID = "find"
private const val TAG = "find"

/**
 * Find my phone (feature 3.4): a paired desktop makes this phone ring. Pairing
 * is the permission, as with links, so there is no per-device switch.
 *
 * It plays the default alarm sound through the alarm stream, which silent mode
 * does not mute and Do Not Disturb lets through when it allows alarms, at the
 * stream's full volume (the user's volume is put back afterwards), vibrates
 * with alarm usage, and posts a high-importance alarm notification whose tap
 * and Stop button stop it. [LinkService] is a foreground service, which is
 * what Android 15 requires of an app that takes audio focus while not on
 * screen; playing and vibrating with alarm usage need nothing more.
 *
 * [Ringing] makes the decisions; everything here runs on the main thread.
 */
class Find(private val app: OmniLinkApp) {
    private val main = Handler(Looper.getMainLooper())
    private val ringing = Ringing()
    private val _ringingFor = MutableStateFlow<String?>(null)
    /** The desktop the phone rings for, or null: lets the plugin screen offer Stop. */
    val ringingFor: StateFlow<String?> = _ringingFor
    private var ringtone: Ringtone? = null
    private var focus: AudioFocusRequest? = null
    private var previousVolume: Int? = null

    fun attach(deviceId: String, link: Link) {
        link.on(Types.RING_PHONE) { envelope ->
            val ring = RingPhone.parseFrom(envelope.payload).ring
            main.post { if (ring) start(deviceId) else if (ringing.stopFor(deviceId)) silence() }
        }
    }

    /** The user's Stop: the notification, its tap, or the plugin screen. */
    fun stop() {
        main.post { if (ringing.stop()) silence() }
    }

    /** [deviceId] is no longer paired: stop if it rings for it. */
    fun forget(deviceId: String) {
        main.post { if (ringing.stopFor(deviceId)) silence() }
    }

    private fun start(deviceId: String) {
        val number = ringing.start(deviceId) ?: return
        _ringingFor.value = deviceId
        main.postDelayed({ if (ringing.expire(number)) silence() }, RING_MS)

        val alarm = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val audio = app.getSystemService(AudioManager::class.java)
        previousVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        try {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: SecurityException) {
            Log.w("OmniLink", "could not raise the alarm volume", e)
        }
        // Pauses music the way an alarm clock does; ringing works without it.
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(alarm).build()
            .also(audio::requestAudioFocus)
        // The settings URI of a default sound is a cached copy any app may read. "None" as the alarm
        // sound falls back to the ringtone, then the notification sound.
        val uri = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_NOTIFICATION)
            .firstOrNull { RingtoneManager.getActualDefaultRingtoneUri(app, it) != null }
            ?.let(RingtoneManager::getDefaultUri)
        ringtone = uri?.let { RingtoneManager.getRingtone(app, it) }?.apply {
            audioAttributes = alarm
            isLooping = true
            play()
        }
        if (ringtone == null) Log.w("OmniLink", "no sound to ring with; vibrating only")

        val pattern = VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0)
        val vibrator = app.getSystemService(Vibrator::class.java)
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(pattern, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(pattern, alarm)
        }

        notify(app.paired.value.find { it.id == deviceId }?.name ?: "computer")
    }

    private fun silence() {
        _ringingFor.value = null
        ringtone?.stop()
        ringtone = null
        app.getSystemService(Vibrator::class.java).cancel()
        val audio = app.getSystemService(AudioManager::class.java)
        focus?.let(audio::abandonAudioFocusRequest)
        focus = null
        previousVolume?.let {
            try {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0)
            } catch (e: SecurityException) {
                Log.w("OmniLink", "could not restore the alarm volume", e)
            }
        }
        previousVolume = null
        app.getSystemService(NotificationManager::class.java).cancel(TAG, 0)
    }

    /** Without notification permission it still rings; the plugin screen and the timeout stop it. */
    private fun notify(from: String) {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Find my phone", NotificationManager.IMPORTANCE_HIGH).apply {
                // The ring is played above; the channel only shows it.
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
        val stop = PendingIntent.getBroadcast(app, 0, Intent(app, StopRingingReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(
            TAG, 0,
            Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Ringing from $from")
                .setContentText("Tap to stop")
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setContentIntent(stop)
                // Android 14 lets an ongoing notification be swiped away; that stops it too.
                .setDeleteIntent(stop)
                .addAction(Notification.Action.Builder(Icon.createWithResource(app, android.R.drawable.ic_lock_idle_alarm), "Stop", stop).build())
                .build(),
        )
    }
}

/**
 * Find my phone's decisions, without Android: whether a RingPhone starts a
 * ring, and whether a stop applies to the ring in progress. Not thread-safe.
 */
class Ringing {
    /** The desktop the phone rings for, or null. */
    var desktop: String? = null
        private set
    private var number = 0

    /** RingPhone{true}: the new ring's number, or null while the phone already rings (for any desktop). */
    fun start(desktop: String): Int? {
        if (this.desktop != null) return null
        this.desktop = desktop
        return ++number
    }

    /** RingPhone{false} from [desktop], or its unpairing: true if this ends a ring for it. */
    fun stopFor(desktop: String): Boolean = (this.desktop == desktop).also { if (it) this.desktop = null }

    /** The user's Stop: true if the phone was ringing. */
    fun stop(): Boolean = (desktop != null).also { desktop = null }

    /** Ring [number]'s timer ran out: true if that ring, not a later one, still sounds. */
    fun expire(number: Int): Boolean = (desktop != null && number == this.number).also { if (it) desktop = null }
}

/** Stop on the ringing notification, and its tap or dismissal. */
class StopRingingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as OmniLinkApp).find.stop()
    }
}
