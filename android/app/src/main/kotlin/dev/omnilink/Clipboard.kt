package dev.omnilink

import android.app.Activity
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import dev.omnilink.net.Handler
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.ClipboardText
import dev.omnilink.protocol.v1.clipboardSync
import dev.omnilink.protocol.v1.clipboardText
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Senders drop text over this size (UTF-8) rather than truncating it. */
const val MAX_CLIPBOARD_BYTES = 256 * 1024

/** The extra password managers set on a ClipDescription; ClipDescription.EXTRA_IS_SENSITIVE from API 33. */
private const val IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

/**
 * Clipboard sync (feature 2.2), opt-in per desktop. With it on, text the
 * desktop copies lands on the phone's clipboard, and the user can send the
 * phone's clipboard (or shared text) to it.
 *
 * Android 10+ lets only the focused app read the clipboard, so the phone
 * never watches it: [SendClipboardActivity] reads it when the user asks,
 * from the notification action or the Quick Settings tile. Writing has no
 * such limit and happens straight from the service.
 */
class Clipboard(private val app: OmniLinkApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: entries of unpaired devices stay until the process ends; sends
    // skip them because they are no longer in app.paired.
    private val links = ConcurrentHashMap<String, Link>()

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        link.whileConnected {
            clipboardSetting(app.paired, deviceId).collect { link.send(Types.CLIPBOARD_SYNC, clipboardSync { enabled = it }) }
        }
        link.on(Types.CLIPBOARD_TEXT, clipboardReceiver({ enabled(deviceId) }) { text ->
            app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("OmniLink", text))
        })
    }

    private fun enabled(deviceId: String) = app.paired.value.any { it.id == deviceId && it.clipboardSync }

    /** Sends [text] to every connected desktop with clipboard sync on, reporting the outcome in a Toast. */
    fun send(text: CharSequence?, sensitive: Boolean) {
        refusal(text, sensitive)?.let { return app.toast(it) }
        val states = app.linkStates.value
        val targets = app.paired.value.filter { it.clipboardSync && states[it.id] is LinkState.Connected }
        if (targets.isEmpty()) return app.toast("No computer with clipboard sync is connected")
        val message = clipboardText { this.text = text.toString() }
        scope.launch {
            val sent = targets.filter { device ->
                try {
                    links[device.id]?.send(Types.CLIPBOARD_TEXT, message) != null
                } catch (e: IOException) {
                    Log.w("OmniLink", "clipboard to ${device.name} failed", e)
                    false
                }
            }
            app.toast(
                if (sent.isEmpty()) "Could not reach ${targets.joinToString { it.name }}"
                else "Sent to ${sent.joinToString { it.name }}",
            )
        }
    }
}

/** Shows a short Toast from any thread. */
fun OmniLinkApp.toast(text: String) = mainExecutor.execute { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }

/** Whether clipboard sync is on for [deviceId]: the current value, then each change. */
fun clipboardSetting(paired: Flow<List<PairedDevice>>, deviceId: String): Flow<Boolean> =
    paired.map { list -> list.any { it.id == deviceId && it.clipboardSync } }.distinctUntilChanged()

/** Applies incoming ClipboardText only while [enabled]; text from a desktop with sync off is dropped. */
fun clipboardReceiver(enabled: () -> Boolean, apply: (String) -> Unit): Handler = { envelope ->
    val text = ClipboardText.parseFrom(envelope.payload).text
    if (enabled()) apply(text)
}

/** Why [text] must not be sent, as a Toast message, or null if it may be. */
fun refusal(text: CharSequence?, sensitive: Boolean): String? = when {
    sensitive -> "Not sent: the clipboard content is marked sensitive"
    text.isNullOrEmpty() -> "There is no text to send"
    text.toString().encodeToByteArray().size > MAX_CLIPBOARD_BYTES -> "Not sent: the text is over 256 KiB"
    else -> null
}

/**
 * Reads the clipboard and sends it. Invisible: it exists because only the
 * focused app may read the clipboard, and focus arrives after onResume, so
 * the read happens in [onWindowFocusChanged]. Not exported: other apps must
 * not be able to make it send the clipboard.
 */
class SendClipboardActivity : Activity() {
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || isFinishing) return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        // ponytail: the first item only; multi-item clips are rare for text.
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)
        (application as OmniLinkApp).clipboard.send(text, clip?.description?.extras?.getBoolean(IS_SENSITIVE) == true)
        finish()
    }

    companion object {
        fun intent(context: Context) = Intent(context, SendClipboardActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** The share-sheet target "Send to computer": sends the shared text, never the clipboard. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_SEND) {
            (application as OmniLinkApp).clipboard.send(intent.getCharSequenceExtra(Intent.EXTRA_TEXT), sensitive = false)
        }
        finish()
    }
}

/** Quick Settings tile "Send clipboard". */
class ClipboardTile : TileService() {
    override fun onClick() {
        val intent = SendClipboardActivity.intent(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
