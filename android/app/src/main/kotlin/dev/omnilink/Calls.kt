package dev.omnilink

import android.media.AudioManager
import android.os.Build
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.callState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * Pause the desktop's media during calls (feature 3.7), opt-in per desktop.
 * With it on, the phone tells the desktop whether it is ringing or in a call
 * and the desktop pauses (then resumes) its players.
 *
 * Calls are read from the AudioManager mode rather than telephony: no
 * permission, and VoIP calls count too.
 */
class Calls(private val app: OmniLinkApp) {
    private val _inCall = MutableStateFlow(false)
    /** Whether the phone is ringing or in a call, cellular or VoIP. */
    val inCall: StateFlow<Boolean> = _inCall

    /**
     * Called once from [OmniLinkApp.onCreate]; the listener lives as long as the process.
     */
    // ponytail: needs addOnModeChangedListener (Android 12); below it the feature is off and
    // its switch disabled. Poll getMode or use TelephonyCallback if Android 10/11 matter.
    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val audio = app.getSystemService(AudioManager::class.java)
        audio.addOnModeChangedListener(app.mainExecutor) { _inCall.value = isCallMode(it) }
        _inCall.value = isCallMode(audio.mode)
    }

    fun attach(deviceId: String, link: Link) = link.whileConnected {
        val setting = app.paired.map { list -> list.any { it.id == deviceId && it.pauseForCalls } }
        callStates(setting, inCall).collect { link.send(Types.CALL_STATE, callState { inCall = it }) }
    }

    companion object {
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    }
}

/** Whether an AudioManager mode means a call: ringing, in a cellular or VoIP call, or screening one. */
fun isCallMode(mode: Int) = mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL ||
    mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_CALL_SCREENING

/**
 * The in_call values to send to one desktop during one session: whenever [setting]
 * turns on (or is on after Hello), the current value, then each change; when it
 * turns off after true was sent, a last false so the desktop resumes what it
 * paused; otherwise nothing.
 */
fun callStates(setting: Flow<Boolean>, inCall: Flow<Boolean>): Flow<Boolean> = flow {
    var sent: Boolean? = null
    combine(setting, inCall) { on, call -> on to call }.collect { (on, call) ->
        if (on) {
            if (call != sent) emit(call)
            sent = call
        } else {
            if (sent == true) emit(false)
            sent = null
        }
    }
}
