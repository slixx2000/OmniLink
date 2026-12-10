package dev.omnilink

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import dev.omnilink.net.Handler
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.OpenUrl
import dev.omnilink.protocol.v1.openUrl
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** OpenUrl carries at most this many bytes (UTF-8) of URL. */
const val MAX_URL_BYTES = 8 * 1024

private const val CHANNEL_ID = "links"

/**
 * Link sharing (feature 2.5). Pairing is the authorization, so there is no
 * per-device switch: any connected desktop may send a link, and the phone
 * sends one to every connected desktop when the user shares it.
 *
 * Android does not let a background app open an activity, and the protocol
 * forbids opening a received URL unasked anyway, so each received link
 * becomes a notification that opens it when tapped.
 */
class Links(private val app: OmniLinkApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: like Clipboard, entries of unpaired devices stay until the process ends.
    private val links = ConcurrentHashMap<String, Link>()
    // Seeded from the clock so links from an earlier process keep their notifications.
    private val nextId = AtomicInteger(System.currentTimeMillis().toInt())

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        link.on(Types.OPEN_URL, urlReceiver { url ->
            notify(app.paired.value.find { it.id == deviceId }?.name ?: "computer", url)
        })
    }

    private fun notify(from: String, url: String) {
        val manager = app.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) {
            Log.w("OmniLink", "link from $from not shown: notifications are not allowed")
            return
        }
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Links", NotificationManager.IMPORTANCE_DEFAULT))
        val id = nextId.incrementAndGet()
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // ponytail: a framework icon until the app has its own.
        manager.notify(
            "link", id,
            Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_links)
                .setContentTitle("Link from $from")
                .setContentText(url)
                .setContentIntent(PendingIntent.getActivity(app, id, view, PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Sends the first link in [text] to every connected desktop, reporting the outcome in a Toast. */
    fun share(text: CharSequence?) {
        val url = extractUrl(text) ?: return app.toast("No link to open")
        val states = app.linkStates.value
        val targets = app.paired.value.filter { states[it.id] is LinkState.Connected }
        if (targets.isEmpty()) return app.toast("No computer is connected")
        val message = openUrl { this.url = url }
        scope.launch {
            val sent = targets.filter { device ->
                try {
                    links[device.id]?.send(Types.OPEN_URL, message) != null
                } catch (e: IOException) {
                    Log.w("OmniLink", "link to ${device.name} failed", e)
                    false
                }
            }
            app.toast(
                if (sent.isEmpty()) "Could not reach ${targets.joinToString { it.name }}"
                else "Opened on ${sent.joinToString { it.name }}",
            )
        }
    }
}

/** Passes on the URL of an incoming OpenUrl; throws (so the sender gets Error{INVALID}) if it is not a valid one. */
fun urlReceiver(show: (String) -> Unit): Handler = { envelope ->
    val url = OpenUrl.parseFrom(envelope.payload).url
    require(validUrl(url)) { "not an http(s) URL of at most 8 KiB" }
    show(url)
}

/** An absolute http or https URL with a host part, at most 8 KiB, without whitespace or control characters. */
fun validUrl(url: String): Boolean {
    if (url.encodeToByteArray().size > MAX_URL_BYTES) return false
    if (url.any { it.isWhitespace() || it.isISOControl() }) return false
    val rest = when {
        url.startsWith("http://", ignoreCase = true) -> url.substring(7)
        url.startsWith("https://", ignoreCase = true) -> url.substring(8)
        else -> return false
    }
    return rest.isNotEmpty() && rest[0] !in "/?#"
}

private val URL_IN_TEXT = Regex("""\bhttps?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

/**
 * The first valid http(s) URL in shared text, which browsers often send as
 * "Title https://…". Sentence punctuation after the URL is dropped, and so is
 * a closing parenthesis that has no opening one in the URL.
 */
fun extractUrl(text: CharSequence?): String? = text?.let { URL_IN_TEXT.findAll(it) }.orEmpty()
    .map { trimTrailing(it.value) }
    .firstOrNull(::validUrl)

private fun trimTrailing(url: String): String {
    var result = url
    while (true) {
        val trimmed = result.trimEnd('.', ',', ';', ':', '!', '?', '\'')
        result = if (trimmed.endsWith(')') && trimmed.count { it == ')' } > trimmed.count { it == '(' }) {
            trimmed.dropLast(1)
        } else {
            return trimmed
        }
    }
}

/** The share-sheet target "Open on computer": opens the first link in the shared text on the connected desktops. */
class ShareLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        if (intent.action != Intent.ACTION_SEND || text == null) return finish()
        confirmShare("Open this on your computer?", text) { (application as OmniLinkApp).links.share(text) }
    }
}
