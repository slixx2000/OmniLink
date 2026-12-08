package dev.omnilink

import android.media.session.PlaybackState
import dev.omnilink.net.Types
import dev.omnilink.net.pack
import dev.omnilink.protocol.v1.MediaAction
import dev.omnilink.protocol.v1.MediaAction.MEDIA_ACTION_NEXT
import dev.omnilink.protocol.v1.MediaAction.MEDIA_ACTION_PAUSE
import dev.omnilink.protocol.v1.MediaAction.MEDIA_ACTION_PLAY
import dev.omnilink.protocol.v1.MediaAction.MEDIA_ACTION_PLAY_PAUSE
import dev.omnilink.protocol.v1.MediaAction.MEDIA_ACTION_PREVIOUS
import dev.omnilink.protocol.v1.MediaAction.MEDIA_ACTION_UNSPECIFIED
import dev.omnilink.protocol.v1.MediaState
import dev.omnilink.protocol.v1.mediaState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Media control without Android: the setting sent per session, the receive gate, which controls a state allows. */
class MediaTest {
    private val desktop = PairedDevice("d1", "desk", "10.0.0.2", 47821)
    private val other = PairedDevice("d2", "laptop", null, 0)

    private val playing = mediaState {
        active = true
        player = "Spotify"
        title = "omnilink-test-1"
        artist = "A, B"
        playing = true
        canPlay = true
        canPause = true
        canGoNext = true
        canGoPrevious = true
    }

    @Test
    fun sendsSettingOnConnectAndOnChange() = runBlocking {
        val paired = MutableStateFlow(listOf(desktop, other))
        val sent = Channel<Boolean>(Channel.UNLIMITED)
        suspend fun next() = withTimeout(5_000) { sent.receive() }
        suspend fun nothing() = assertNull(withTimeoutOrNull(200) { sent.receive() })

        // Off is sent too: the desktop sends nothing until it hears on.
        var session = launch(Dispatchers.Default) { mediaSetting(paired, "d1").collect { sent.send(it) } }
        assertEquals(false, next())
        nothing()
        paired.update { list -> list.map { if (it.id == "d1") it.copy(mediaControl = true) else it } }
        assertEquals(true, next())
        // Another setting of this device, or this setting of another, changes nothing.
        paired.update { list -> list.map { if (it.id == "d2") it.copy(mediaControl = true) else it.copy(clipboardSync = true) } }
        nothing()
        session.cancelAndJoin()

        session = launch(Dispatchers.Default) { mediaSetting(paired, "d1").collect { sent.send(it) } }
        assertEquals(true, next())
        paired.value = listOf(other)
        assertEquals(false, next())
        session.cancelAndJoin()
    }

    @Test
    fun appliesIncomingStateOnlyWhenEnabled() = runBlocking {
        var enabled = false
        val applied = mutableListOf<MediaState>()
        val handler = mediaReceiver({ enabled }) { applied += it }
        val envelope = pack("desktop", Types.MEDIA_STATE, playing)

        handler(envelope)
        assertEquals(emptyList<MediaState>(), applied)
        enabled = true
        handler(envelope)
        assertEquals(listOf(playing), applied)
    }

    @Test
    fun controlsFollowTheCanFlags() {
        assertEquals(listOf(MEDIA_ACTION_PREVIOUS, MEDIA_ACTION_PAUSE, MEDIA_ACTION_NEXT), mediaButtons(playing))
        val paused = playing.toBuilder().setPlaying(false).build()
        assertEquals(listOf(MEDIA_ACTION_PREVIOUS, MEDIA_ACTION_PLAY, MEDIA_ACTION_NEXT), mediaButtons(paused))

        // A stream that can only be paused: no skip buttons, and once paused no play button either.
        val live = mediaState { active = true; playing = true; canPause = true }
        assertEquals(listOf(MEDIA_ACTION_PAUSE), mediaButtons(live))
        assertEquals(emptyList<MediaAction>(), mediaButtons(live.toBuilder().setPlaying(false).build()))
        assertTrue(allowed(live, MEDIA_ACTION_PLAY_PAUSE))
        assertFalse(allowed(live, MEDIA_ACTION_PLAY))

        // No player, or flags left over on an inactive state: nothing may be sent.
        val gone = playing.toBuilder().setActive(false).build()
        assertEquals(emptyList<MediaAction>(), mediaButtons(gone))
        MediaAction.entries.filter { it != MediaAction.UNRECOGNIZED }.forEach { assertFalse(it.name, allowed(gone, it)) }
        assertFalse(allowed(playing, MEDIA_ACTION_UNSPECIFIED))
    }

    @Test
    fun sessionActionsFollowTheCanFlags() {
        val all = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        assertEquals(all, playbackActions(playing))
        assertEquals(
            PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE,
            playbackActions(mediaState { active = true; playing = true; canPause = true }),
        )
        assertEquals(0L, playbackActions(playing.toBuilder().setActive(false).build()))
    }
}
