package dev.omnilink

import android.media.AudioManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pausing for calls without Android: which audio modes are calls, and what one session sends. */
class CallsTest {
    @Test
    fun callModes() {
        listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_CALL_SCREENING)
            .forEach { assertTrue("mode $it", isCallMode(it)) }
        listOf(AudioManager.MODE_NORMAL, AudioManager.MODE_INVALID, AudioManager.MODE_CURRENT)
            .forEach { assertFalse("mode $it", isCallMode(it)) }
    }

    @Test
    fun sendsOnlyWhileOnAndAFinalFalseWhenTurnedOffMidCall() = runBlocking {
        val setting = MutableStateFlow(false)
        val inCall = MutableStateFlow(false)
        val sent = Channel<Boolean>(Channel.UNLIMITED)
        suspend fun next() = withTimeout(5_000) { sent.receive() }
        suspend fun nothing() = assertNull(withTimeoutOrNull(200) { sent.receive() })

        // Off: nothing, whatever the phone does.
        var session = launch(Dispatchers.Default) { callStates(setting, inCall).collect { sent.send(it) } }
        nothing()
        inCall.value = true
        nothing()
        // Turned on mid-call: the current state at once, then each change.
        setting.value = true
        assertEquals(true, next())
        inCall.value = false
        assertEquals(false, next())
        inCall.value = true
        assertEquals(true, next())
        // Turned off mid-call: one false, so the desktop resumes; then silence.
        setting.value = false
        assertEquals(false, next())
        inCall.value = false
        inCall.value = true
        nothing()
        // Turned off when false was the last thing sent: nothing more to say.
        inCall.value = false
        nothing() // let combine see it first, or it may pair the new setting with the old call state
        setting.value = true
        assertEquals(false, next())
        setting.value = false
        nothing()
        session.cancelAndJoin()

        // A new session (after Hello) with the setting on starts with the current state, false included.
        setting.value = true
        session = launch(Dispatchers.Default) { callStates(setting, inCall).collect { sent.send(it) } }
        assertEquals(false, next())
        nothing()
        session.cancelAndJoin()
    }
}
