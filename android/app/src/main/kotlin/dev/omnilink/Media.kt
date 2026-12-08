package dev.omnilink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.util.Log
import dev.omnilink.net.Handler
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.MediaAction
import dev.omnilink.protocol.v1.MediaState
import dev.omnilink.protocol.v1.mediaCommand
import dev.omnilink.protocol.v1.mediaControl
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val CHANNEL_ID = "media"
/** With the device id as tag, one notification per desktop. */
private const val NOTIFICATION_ID = 3

/**
 * Media control from the phone (feature 3.3), opt-in per desktop. With it on,
 * the desktop reports its current player and the phone shows it as a media
 * notification backed by a [MediaSession], so its controls appear in the shade
 * and on the lock screen; pressing them sends a MediaCommand. The session
 * only mirrors the desktop: the phone plays nothing and never asks for audio
 * focus.
 *
 * Sessions and notifications are touched only on the main thread, where the
 * session's callbacks also run; [render] makes them match [states].
 */
class Media(private val app: OmniLinkApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: like Clipboard, entries of unpaired devices stay until the process ends.
    private val links = ConcurrentHashMap<String, Link>()
    private val sessions = HashMap<String, MediaSession>()
    private val _states = MutableStateFlow<Map<String, MediaState>>(emptyMap())
    /** The latest state of each connected desktop with media control on. */
    val states: StateFlow<Map<String, MediaState>> = _states

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        link.whileConnected {
            try {
                mediaSetting(app.paired, deviceId).collect { on ->
                    if (!on) forget(deviceId)
                    link.send(Types.MEDIA_CONTROL, mediaControl { enabled = on })
                }
            } finally {
                forget(deviceId)
            }
        }
        link.on(Types.MEDIA_STATE, mediaReceiver({ enabled(deviceId) }) { state ->
            _states.update { it + (deviceId to state) }
            app.mainExecutor.execute { render(deviceId) }
        })
    }

    private fun enabled(deviceId: String) = app.paired.value.any { it.id == deviceId && it.mediaControl }

    /** The session ended, the setting was turned off or the desktop was unpaired: drop its state and notification. */
    fun forget(deviceId: String) {
        if (deviceId !in _states.value) return
        _states.update { it - deviceId }
        app.mainExecutor.execute { render(deviceId) }
    }

    /** Sends [action] to [deviceId] if its current state allows it. */
    fun command(deviceId: String, action: MediaAction) {
        val state = _states.value[deviceId] ?: return
        if (!allowed(state, action)) return
        scope.launch {
            try {
                links[deviceId]?.send(Types.MEDIA_COMMAND, mediaCommand { this.action = action })
            } catch (e: IOException) {
                Log.w("OmniLink", "media command to $deviceId failed", e)
            }
        }
    }

    private fun render(deviceId: String) {
        val manager = app.getSystemService(NotificationManager::class.java)
        val state = _states.value[deviceId]?.takeIf { it.active }
        if (state == null) {
            manager.cancel(deviceId, NOTIFICATION_ID)
            sessions.remove(deviceId)?.release()
            return
        }
        val session = sessions.getOrPut(deviceId) {
            MediaSession(app, "omnilink-$deviceId").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() = command(deviceId, MediaAction.MEDIA_ACTION_PLAY)
                    override fun onPause() = command(deviceId, MediaAction.MEDIA_ACTION_PAUSE)
                    override fun onSkipToNext() = command(deviceId, MediaAction.MEDIA_ACTION_NEXT)
                    override fun onSkipToPrevious() = command(deviceId, MediaAction.MEDIA_ACTION_PREVIOUS)
                })
                isActive = true
            }
        }
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, state.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, state.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, state.album)
                .build(),
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(playbackActions(state))
                .setState(
                    if (state.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (state.playing) 1f else 0f,
                )
                .build(),
        )

        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Media", NotificationManager.IMPORTANCE_LOW))
        val computer = app.paired.value.find { it.id == deviceId }?.name ?: "computer"
        val buttons = mediaButtons(state)
        val open = PendingIntent.getActivity(
            app, 0, app.packageManager.getLaunchIntentForPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE,
        )
        // ponytail: a framework icon until the app has its own.
        val builder = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(state.title.ifBlank { state.player })
            .setContentText(listOf(state.artist, state.album).filter { it.isNotBlank() }.joinToString(" — "))
            .setSubText(listOf(state.player, computer).filter { it.isNotBlank() }.joinToString(" on "))
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(*buttons.indices.toList().toIntArray()),
            )
        buttons.forEach { action ->
            val intent = Intent(app, MediaCommandReceiver::class.java)
                .setIdentifier("$deviceId/${action.number}")
                .putExtra("device", deviceId)
                .putExtra("action", action.number)
            val (icon, label) = when (action) {
                MediaAction.MEDIA_ACTION_PREVIOUS -> android.R.drawable.ic_media_previous to "Previous"
                MediaAction.MEDIA_ACTION_PAUSE -> android.R.drawable.ic_media_pause to "Pause"
                MediaAction.MEDIA_ACTION_NEXT -> android.R.drawable.ic_media_next to "Next"
                else -> android.R.drawable.ic_media_play to "Play"
            }
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(app, icon), label,
                    PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
                ).build(),
            )
        }
        manager.notify(deviceId, NOTIFICATION_ID, builder.build())
    }
}

/** The media notification's buttons (used before Android 13, which builds its own from the session). */
class MediaCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = MediaAction.forNumber(intent.getIntExtra("action", 0)) ?: return
        (context.applicationContext as OmniLinkApp).media.command(intent.getStringExtra("device") ?: return, action)
    }
}

/** Whether media control is on for [deviceId]: the current value, then each change. */
fun mediaSetting(paired: Flow<List<PairedDevice>>, deviceId: String): Flow<Boolean> =
    paired.map { list -> list.any { it.id == deviceId && it.mediaControl } }.distinctUntilChanged()

/** Applies incoming MediaState only while [enabled]; a desktop with control off has nothing to show. */
fun mediaReceiver(enabled: () -> Boolean, apply: (MediaState) -> Unit): Handler = { envelope ->
    val state = MediaState.parseFrom(envelope.payload)
    if (enabled()) apply(state)
}

/** Whether [state] lets the phone send [action]: an active player that says it can do it. */
fun allowed(state: MediaState, action: MediaAction): Boolean = state.active && when (action) {
    MediaAction.MEDIA_ACTION_PLAY -> state.canPlay
    MediaAction.MEDIA_ACTION_PAUSE -> state.canPause
    MediaAction.MEDIA_ACTION_PLAY_PAUSE -> state.canPlay || state.canPause
    MediaAction.MEDIA_ACTION_NEXT -> state.canGoNext
    MediaAction.MEDIA_ACTION_PREVIOUS -> state.canGoPrevious
    else -> false
}

/** What the play/pause button does now: pause while playing, else play. */
fun playPause(state: MediaState): MediaAction =
    if (state.playing) MediaAction.MEDIA_ACTION_PAUSE else MediaAction.MEDIA_ACTION_PLAY

/** The buttons to show, in order: previous, play or pause, next; each only if allowed. */
fun mediaButtons(state: MediaState): List<MediaAction> =
    listOf(MediaAction.MEDIA_ACTION_PREVIOUS, playPause(state), MediaAction.MEDIA_ACTION_NEXT).filter { allowed(state, it) }

/** The session's PlaybackState actions for [state], so the system shows only controls that work. */
fun playbackActions(state: MediaState): Long {
    var actions = 0L
    if (allowed(state, MediaAction.MEDIA_ACTION_PLAY)) actions = actions or PlaybackState.ACTION_PLAY
    if (allowed(state, MediaAction.MEDIA_ACTION_PAUSE)) actions = actions or PlaybackState.ACTION_PAUSE
    if (allowed(state, MediaAction.MEDIA_ACTION_PLAY_PAUSE)) actions = actions or PlaybackState.ACTION_PLAY_PAUSE
    if (allowed(state, MediaAction.MEDIA_ACTION_NEXT)) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
    if (allowed(state, MediaAction.MEDIA_ACTION_PREVIOUS)) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
    return actions
}
