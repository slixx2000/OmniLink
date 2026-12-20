package dev.omnilink

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.HapticFeedbackConstants
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.omnilink.protocol.v1.remoteInput
import dev.omnilink.protocol.v1.typeText
import dev.omnilink.ui.Amber
import dev.omnilink.ui.BackButton
import dev.omnilink.ui.Chameleon
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Line
import dev.omnilink.ui.Mint
import dev.omnilink.ui.MintTint
import dev.omnilink.ui.Mood
import dev.omnilink.ui.Panel
import dev.omnilink.ui.Paper
import dev.omnilink.ui.TopBar
import java.util.Locale
import dev.omnilink.protocol.v1.RemoteInput as InputEvent

/*
 * Dictation (feature 7.6): speak to the phone, and what it hears is typed on the computer where its keyboard focus is.
 * Only Android's on-device recognizer (Android 12+), never SpeechRecognizer.createSpeechRecognizer, which may send the
 * audio to a cloud service: nothing said leaves the phone but the text. Typing is remote input, so it goes through
 * app.remoteInput and only while the computer allows remote input (3.8).
 */

/** The most one TypeText may hold. */
const val TYPE_TEXT_MAX = 1000

/** [text] without control characters, except newline and tab (the computer types those as Return and Tab). */
fun sanitize(text: String) = text.filter { it == '\n' || it == '\t' || !Character.isISOControl(it) }

/** [text] in pieces of at most [max] UTF-16 units, never between the halves of a surrogate pair. */
fun split(text: String, max: Int = TYPE_TEXT_MAX): List<String> {
    val out = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        var end = minOf(start + max, text.length)
        if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
        out += text.substring(start, end)
        start = end
    }
    return out
}

/**
 * Spacing between phrases in one dictation session: a single space before each phrase that follows another on the
 * same line, none before the first or after a newline.
 */
class Phrases {
    private var midLine = false

    /** What to type for the recognizer's final [text], or null if there is nothing to type. */
    fun next(text: String): String? {
        val clean = sanitize(text).trim()
        if (clean.isEmpty()) return null
        val out = if (midLine) " $clean" else clean
        midLine = true
        return out
    }

    fun newline(): String {
        midLine = false
        return "\n"
    }
}

enum class Phase {
    IDLE,
    /** Listening; restarted after each final result until stopped, so long dictation goes on. */
    LISTENING,
    /** Asked to stop: the recognizer still delivers what it heard last. */
    STOPPING,
}

/** The recognizer's state as the screen shows it; pure, so [DictationTest] runs it. */
data class Heard(val phase: Phase = Phase.IDLE, val partial: String = "", val error: String? = null) {
    fun start() = Heard(Phase.LISTENING)
    fun partial(text: String) = if (phase == Phase.IDLE) this else copy(partial = text)
    fun stop() = if (phase == Phase.LISTENING) copy(phase = Phase.STOPPING) else this

    /** A final result ([error] null) or an error ended one recognition: listen again unless asked to stop. */
    fun ended(error: Int? = null): Heard = when {
        phase == Phase.LISTENING && (error == null || error in QUIET) -> Heard(Phase.LISTENING)
        else -> Heard(error = error?.let(::recognitionError))
    }

    /** Whether to start the recognizer again. */
    val again get() = phase == Phase.LISTENING

    companion object {
        /** Silence: while still listening these only mean "start again". */
        val QUIET = setOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
    }
}

/** A recognizer error as the screen says it, or null when there is nothing to say (cancelled by us). */
fun recognitionError(code: Int): String? = when (code) {
    SpeechRecognizer.ERROR_CLIENT -> null
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Nothing heard."
    SpeechRecognizer.ERROR_AUDIO -> "The microphone could not be used."
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "OmniLink may not use the microphone. Allow it in the phone's settings."
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The speech recognizer is busy. Try again."
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "The on-device recognizer does not know this phone's language."
    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "The speech model for this phone's language is not downloaded."
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER,
    SpeechRecognizer.ERROR_SERVER_DISCONNECTED, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS,
    -> "The speech recognizer stopped ($code)."
    else -> "Speech recognition failed ($code)."
}

/** Whether the on-device model for [tag] is on the phone: an exact match, else the same language. */
fun modelInstalled(tag: String, installed: List<String>): Boolean {
    val language = tag.substringBefore('-').lowercase()
    return installed.any { it.equals(tag, ignoreCase = true) } || installed.any { it.substringBefore('-').lowercase() == language }
}

/** The on-device recognizer for one screen; main thread only. */
class Recognizer(private val context: Context, private val onText: (String) -> Unit) {
    private val tag = Locale.getDefault().toLanguageTag()
    private val recognizer: SpeechRecognizer? =
        if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else null

    var heard by mutableStateOf(Heard())
        private set
    /** Why dictation cannot work on this phone now, or null. */
    var problem by mutableStateOf(
        when {
            Build.VERSION.SDK_INT < 31 -> "Dictation needs Android 12 or newer, for on-device speech recognition."
            recognizer == null -> "This phone has no on-device speech recognizer. OmniLink does not send your voice to a cloud service, so dictation is not available."
            else -> null
        },
    )
        private set
    /** The model is missing and can be downloaded (Android 13+). */
    var downloadable by mutableStateOf(false)
        private set

    private val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
        .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)

    init {
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                first(partialResults)?.let { heard = heard.partial(it) }
            }
            override fun onResults(results: Bundle?) {
                first(results)?.let(onText)
                next(heard.ended())
            }
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE && Build.VERSION.SDK_INT >= 33) downloadable = true
                next(heard.ended(error))
            }
        })
        if (recognizer != null && Build.VERSION.SDK_INT >= 33) check()
    }

    private fun first(bundle: Bundle?) = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

    private fun next(state: Heard) {
        heard = state
        if (state.again) recognizer?.startListening(intent)
    }

    fun start() {
        val r = recognizer ?: return
        if (problem != null || heard.phase != Phase.IDLE) return
        heard = heard.start()
        r.startListening(intent)
    }

    /** Stops listening; what was heard so far still arrives as a final result. */
    fun stop() {
        if (heard.phase != Phase.LISTENING) return
        heard = heard.stop()
        recognizer?.stopListening()
    }

    /** Stops at once, dropping what was not final yet. */
    fun cancel() {
        recognizer?.cancel()
        heard = Heard()
    }

    fun destroy() = recognizer?.destroy()

    /** Whether the model for the phone's language is installed, so a missing one is said before the first try. */
    private fun check() {
        if (Build.VERSION.SDK_INT < 33) return
        recognizer?.checkRecognitionSupport(intent, context.mainExecutor, object : RecognitionSupportCallback {
            override fun onSupportResult(support: RecognitionSupport) {
                when {
                    modelInstalled(tag, support.installedOnDeviceLanguages) -> { problem = null; downloadable = false }
                    modelInstalled(tag, support.pendingOnDeviceLanguages) -> problem = "The speech model for ${language()} is downloading."
                    modelInstalled(tag, support.supportedOnDeviceLanguages) -> {
                        problem = "The speech model for ${language()} is not on this phone yet."
                        downloadable = true
                    }
                    else -> problem = "The on-device recognizer does not know ${language()}."
                }
            }
            // Some recognizers cannot say: try listening and let its errors tell.
            override fun onError(error: Int) {}
        })
    }

    private fun language() = Locale.getDefault().displayName

    /** Asks the recognizer to fetch the model for the phone's language (Android 13+), then checks again. */
    fun download() {
        if (Build.VERSION.SDK_INT < 33) return
        val r = recognizer ?: return
        downloadable = false
        problem = "Downloading the speech model for ${language()}…"
        if (Build.VERSION.SDK_INT >= 34) {
            r.triggerModelDownload(intent, context.mainExecutor, object : ModelDownloadListener {
                override fun onProgress(completedPercent: Int) {
                    problem = "Downloading the speech model for ${language()}: $completedPercent%"
                }
                override fun onSuccess() = check()
                override fun onScheduled() {
                    problem = "The speech model for ${language()} will download when the phone is ready (Wi-Fi, charging)."
                }
                override fun onError(error: Int) {
                    problem = "The speech model could not be downloaded ($error)."
                    downloadable = true
                }
            })
        } else {
            r.triggerModelDownload(intent)
            problem = "Downloading the speech model for ${language()}. Open this screen again when it is done."
        }
    }
}

/** Shorter than this, a press of the talk button is a tap: it keeps listening until tapped again. */
private const val TAP_TO_TOGGLE_MS = 300L

@Composable
fun DictationScreen(app: OmniLinkApp, device: PairedDevice, onBack: () -> Unit) {
    KeepScreenOn()
    val context = LocalContext.current
    val view = LocalView.current
    val why = inputBlocked(app, device.id)
    val phrases = remember { Phrases() }
    var typed by remember { mutableStateOf("") }
    val type = { text: String ->
        val events: List<InputEvent> = split(text).map { remoteInput { this.text = typeText { this.text = it } } }
        app.remoteInput.send(device.id, events)
        typed = (typed + text).takeLast(400)
    }
    val recognizer = remember { Recognizer(context.applicationContext) { text -> phrases.next(text)?.let(type) } }
    DisposableEffect(recognizer) { onDispose { recognizer.destroy() } }
    // No longer allowed (locked, turned off, disconnected): stop at once rather than type later.
    LaunchedEffect(why) { if (why != null) recognizer.cancel() }
    val listening = recognizer.heard.phase != Phase.IDLE
    var toggled by remember { mutableStateOf(false) }
    LaunchedEffect(listening) { if (!listening) toggled = false }
    // After the user has refused twice Android no longer shows the question and answers "no" at once, so
    // the answer is what says the microphone is blocked, and the app settings are the way out.
    var blocked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { blocked = !it }
    fun permitted() = (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        .also { if (!it) ask.launch(Manifest.permission.RECORD_AUDIO) else blocked = false }
    // Stopping is two short pulses straight from the vibrator: the framework's lighter haptic constants
    // (CONTEXT_CLICK, CONFIRM) are not felt on every phone, a Galaxy A05s among them.
    fun buzz(start: Boolean) {
        if (start) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        else context.getSystemService(Vibrator::class.java)
            ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 50, 70, 50), -1))
    }
    fun begin() { if (permitted()) { buzz(true); recognizer.start() } }
    fun end() { if (recognizer.heard.phase == Phase.LISTENING) { buzz(false); recognizer.stop() } }
    val ready = why == null && recognizer.problem == null

    Column(Modifier.fillMaxSize()) {
        TopBar("Dictate · ${device.name}") { BackButton(onBack) }
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val problem = why ?: recognizer.problem ?: recognizer.heard.error
                ?: if (blocked) recognitionError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) else null
            Text(
                problem ?: "Hold to talk, or tap to keep listening. Words are typed where the computer's cursor is.",
                color = if (problem == null) Dim else Amber,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (blocked) {
                OutlinedButton(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    },
                    shape = MaterialTheme.shapes.small,
                    border = BorderStroke(1.dp, Line),
                ) { Text("open settings") }
            }
            if (why == null && recognizer.downloadable) {
                OutlinedButton(onClick = recognizer::download, shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, Line)) {
                    Text("download the speech model")
                }
            }
            Chameleon(if (listening) Mood.SEARCHING else Mood.IDLE, Modifier.align(Alignment.CenterHorizontally))
            Text(
                when {
                    recognizer.heard.partial.isNotEmpty() -> recognizer.heard.partial
                    listening -> "listening…"
                    else -> ""
                },
                Modifier.fillMaxWidth(),
                color = Paper,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            if (typed.isNotEmpty()) Text(typed, color = Dim, style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth().height(120.dp).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val label = when { !listening -> "hold to talk"; toggled -> "listening · tap to stop"; else -> "listening" }
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .background(if (listening) MintTint else Panel, MaterialTheme.shapes.medium)
                    .border(1.dp, if (listening) Mint else Line, MaterialTheme.shapes.medium)
                    .semantics {
                        role = Role.Button
                        contentDescription = if (listening) "Stop dictation" else "Start dictation"
                        onClick { if (listening) end() else if (ready) { toggled = true; begin() }; true }
                    }
                    .pointerInput(ready) {
                        if (!ready) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            down.consume()
                            if (recognizer.heard.phase != Phase.IDLE) {
                                // Tapped while it keeps listening: stop.
                                end()
                                waitForUpOrCancellation()
                                return@awaitEachGesture
                            }
                            begin()
                            val up = waitForUpOrCancellation()
                            if (up != null && up.uptimeMillis - down.uptimeMillis < TAP_TO_TOGGLE_MS && recognizer.heard.phase != Phase.IDLE) {
                                toggled = true
                            } else end()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) { Text(label, color = if (ready) (if (listening) Mint else Paper) else Dim, style = MaterialTheme.typography.titleMedium) }
            OutlinedButton(
                onClick = { type(phrases.newline()) },
                enabled = why == null,
                modifier = Modifier.fillMaxHeight(),
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, Line),
            ) { Text("↵", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { contentDescription = "New line" }) }
        }
    }
}
