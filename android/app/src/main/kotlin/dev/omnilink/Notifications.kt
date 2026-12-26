package dev.omnilink

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.google.protobuf.ByteString
import dev.omnilink.net.Handler
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.NotificationActionInvoked
import dev.omnilink.protocol.v1.NotificationDismissed
import dev.omnilink.protocol.v1.NotificationReplied
import dev.omnilink.protocol.v1.NotificationReply
import dev.omnilink.protocol.v1.PhoneNotification
import dev.omnilink.protocol.v1.notificationAction
import dev.omnilink.protocol.v1.notificationDismissed
import dev.omnilink.protocol.v1.phoneNotification
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Buttons offered to the desktop per notification. */
const val MAX_ACTIONS = 3
/** Title and text are cut to this many characters (big-text emails can be huge). */
const val MAX_NOTIFICATION_CHARS = 4096
/** Repeats of the same content for one key within this window are dropped. */
const val COALESCE_MS = 1_000L
/** Notifications a desktop gets on reconnecting, the newest of those it missed: coming home is no flood. */
const val MAX_MISSED = 10
/** Longest reply taken from a desktop, in characters. */
const val MAX_REPLY_CHARS = 4096
const val ICON_PX = 96
const val MAX_ICON_BYTES = 64 * 1024

/**
 * Phone notifications on the desktop (features 3.1 and 3.2), opt-in per
 * desktop with per-app exclusions shared by all desktops.
 *
 * [NotificationRelay], the listener the system binds once the user grants
 * notification access, runs in this process and hands every post and removal
 * to `app.notifications`; this class sends them on the links [LinkService]
 * attaches, like [Clipboard]. Only notifications posted while a desktop has
 * the feature on reach it. Those posted while it was not connected follow
 * when it is, if they are still showing here.
 */
// ponytail: what a desktop missed is kept in memory, and one sent into a connection that had just died, unnoticed,
// counts as sent. Have the desktop confirm each one if that loses notifications.
class Notifications(private val app: OmniLinkApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: like Clipboard, entries of unpaired devices stay until the process ends.
    private val links = ConcurrentHashMap<String, Link>()
    private val relayed = Relayed()
    private val labels = ConcurrentHashMap<String, String>()
    private val icons = ConcurrentHashMap<String, ByteString>()
    // One consumer keeps a post and its removal in order.
    private val outbox = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val prefs by lazy { app.getSharedPreferences("notifications", android.content.Context.MODE_PRIVATE) }

    @Volatile var listener: NotificationRelay? = null
    /** Whether the user has granted notification access; refreshed by [refreshAccess]. */
    val access = MutableStateFlow(false)
    /** Packages that posted a notification since the process started, for the exclusion list. */
    val recent = MutableStateFlow<Set<String>>(emptySet())
    /** Packages whose notifications never leave the phone. */
    val excluded by lazy { MutableStateFlow(prefs.getStringSet("excluded", null).orEmpty().toSet()) }

    init {
        scope.launch {
            for (job in outbox) {
                try {
                    job()
                } catch (e: Exception) {
                    Log.w("OmniLink", "notification relay failed", e)
                }
            }
        }
    }

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        link.on(Types.NOTIFICATION_DISMISSED, dismissReceiver({ enabled(deviceId) && relayed.knows(deviceId, it) }) { key ->
            runCatching { listener?.cancelNotification(key) }.onFailure { Log.w("OmniLink", "cancel $key failed", it) }
        })
        link.on(Types.NOTIFICATION_ACTION_INVOKED, actionReceiver({ key, index ->
            enabled(deviceId) && relayed.knowsAction(deviceId, key, index)
        }, ::invoke))
        link.on(Types.NOTIFICATION_REPLY, replyReceiver({ key, index ->
            enabled(deviceId) && relayed.knowsAction(deviceId, key, index)
        }, ::reply) { requestId ->
            link.send(Types.NOTIFICATION_REPLIED, NotificationReplied.getDefaultInstance(), requestId)
        })
        // The link can send by now, so what [deliver] could not send before this is in, and the rest goes itself.
        link.whileConnected { outbox.trySend { catchUp(deviceId) } }
    }

    private fun enabled(deviceId: String) = app.paired.value.any { it.id == deviceId && it.notificationSync }

    fun refreshAccess() {
        access.value = app.getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(ComponentName(app, NotificationRelay::class.java))
    }

    fun setExcluded(packageName: String, exclude: Boolean) {
        excluded.update { if (exclude) it + packageName else it - packageName }
        prefs.edit().putStringSet("excluded", excluded.value).apply()
    }

    /** The feature was turned off for [deviceId] or it was unpaired: forget what it was sent. */
    fun forget(deviceId: String) = relayed.forget(deviceId)

    fun seen(packageName: String) {
        if (packageName != app.packageName) recent.update { it + packageName }
    }

    fun label(packageName: String): String = labels.getOrPut(packageName) {
        runCatching {
            val pm = app.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(packageName)
    }

    fun posted(n: Posted) {
        outbox.trySend { deliver(n) }
    }

    fun removed(key: String) {
        outbox.trySend { dismiss(key) }
    }

    private suspend fun deliver(n: Posted) {
        seen(n.packageName)
        if (!forwardable(n, app.packageName, excluded.value)) return dismiss(n.key)
        if (!relayed.fresh(n)) return
        val targets = app.paired.value.filter { it.notificationSync }.map { it.id }
        if (targets.isNotEmpty()) send(n, targets)
    }

    /** Tells [deviceId] what is gone since, then sends what it missed, as it is now. */
    private suspend fun catchUp(deviceId: String) {
        relayed.takeGone(deviceId).forEach { dismissed(deviceId, it) }
        val service = listener ?: return
        val keys = relayed.takeMissed(deviceId)
        if (keys.isEmpty() || !enabled(deviceId)) return
        // Null or an exception while Android is unbinding the listener: they are for the next session then.
        val active = runCatching { service.getActiveNotifications(keys.toTypedArray()) }.getOrNull()
            ?: return keys.forEach { relayed.missed(deviceId, it) }
        worthCatchingUp(active.map { it.toPosted() }, app.packageName, excluded.value).forEach { send(it, listOf(deviceId)) }
    }

    private suspend fun send(n: Posted, targets: List<String>) {
        val message = phoneNotification(n, label(n.packageName), icon(n.packageName))
        // The reply's index too: [invoke] and [reply] check which kind of action it is.
        val indexes = message.actionsList.map { it.index }.toSet() + listOfNotNull(message.reply.index.takeIf { message.hasReply() })
        for (id in targets) {
            try {
                links[id]?.send(Types.PHONE_NOTIFICATION, message) ?: throw IOException("Not connected")
                relayed.sent(id, n.key, indexes)
            } catch (e: IOException) {
                relayed.missed(id, n.key)
            }
        }
    }

    private suspend fun dismiss(key: String) {
        val to = relayed.removed(key).toSet()
        if (to.isEmpty()) return
        app.paired.value.filter { it.notificationSync && it.id in to }.forEach { dismissed(it.id, key) }
    }

    private suspend fun dismissed(deviceId: String, key: String) {
        try {
            links[deviceId]?.send(Types.NOTIFICATION_DISMISSED, notificationDismissed { this.key = key })
                ?: throw IOException("Not connected")
        } catch (e: IOException) {
            // Its card there closed with the session, but one posted while its screen was locked is kept.
            relayed.gone(deviceId, key)
        }
    }

    /** The action as it is on the phone now; null once the notification is gone. */
    private fun action(key: String, index: Int): Notification.Action? {
        val sbn = runCatching { listener?.getActiveNotifications(arrayOf(key)) }.getOrNull()?.firstOrNull()
        return sbn?.notification?.actions?.getOrNull(index)
    }

    /** Hands [text] to the app as if typed into the notification's reply field; throws if it cannot. */
    private fun reply(key: String, index: Int, text: String) {
        val action = checkNotNull(action(key, index)) { "the notification is gone" }
        val inputs = action.remoteInputs.orEmpty()
        val field = checkNotNull(inputs.firstOrNull { it.allowFreeFormInput }) { "the notification takes no reply" }
        val intent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(inputs, intent, Bundle().apply { putCharSequence(field.resultKey, text) })
        RemoteInput.setResultsSource(intent, RemoteInput.SOURCE_FREE_FORM_INPUT)
        try {
            checkNotNull(action.actionIntent) { "the notification takes no reply" }.send(app, 0, intent)
        } catch (e: PendingIntent.CanceledException) {
            throw IllegalStateException("the app no longer takes this reply", e)
        }
    }

    private fun invoke(key: String, index: Int) {
        val action = action(key, index) ?: return
        if (!action.remoteInputs.isNullOrEmpty()) return
        try {
            // ponytail: no background-activity-start opt-in, so an action that opens
            // an activity may be blocked on Android 14+; most actions are broadcasts.
            action.actionIntent?.send()
        } catch (e: PendingIntent.CanceledException) {
            Log.w("OmniLink", "action $index of $key is no longer valid", e)
        }
    }

    /** The app's launcher icon as a PNG of at most [ICON_PX] px and [MAX_ICON_BYTES], cached per package. */
    private fun icon(packageName: String): ByteString = icons.getOrPut(packageName) {
        runCatching {
            val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
            app.packageManager.getApplicationIcon(packageName).apply {
                setBounds(0, 0, ICON_PX, ICON_PX)
                draw(Canvas(bitmap))
            }
            val out = ByteString.newOutput()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteString().takeIf { it.size() <= MAX_ICON_BYTES }
        }.getOrNull() ?: ByteString.EMPTY
    }
}

/**
 * Bound by the system once the user grants notification access. Forwards
 * posts and removals to [Notifications]; the work happens off its main thread.
 */
class NotificationRelay : NotificationListenerService() {
    private val feature get() = (application as OmniLinkApp).notifications

    override fun onListenerConnected() {
        feature.listener = this
        feature.refreshAccess()
        // Fills the exclusion list; nothing already showing is sent.
        runCatching { activeNotifications }.getOrNull()?.forEach { feature.seen(it.packageName) }
    }

    override fun onListenerDisconnected() {
        if (feature.listener === this) feature.listener = null
        feature.refreshAccess()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        feature.posted(sbn?.toPosted() ?: return)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        feature.removed(sbn?.key ?: return)
    }
}

/** What the relay needs to know about a notification, without Android types. */
data class Posted(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postTime: Long,
    val actions: List<PostedAction> = emptyList(),
    val ongoing: Boolean = false,
    val clearable: Boolean = true,
    val foregroundService: Boolean = false,
    val groupSummary: Boolean = false,
    val media: Boolean = false,
    val secret: Boolean = false,
    /** The latest thing in it is the user's own message: they have just replied, here or from a desktop. */
    val answered: Boolean = false,
    val channel: String = "",
    /** Notification.category; "call" for a dialer's incoming or ongoing call (feature 5.3). */
    val category: String = "",
)

/**
 * An action of the notification; [index] is its position in Notification.actions. A [reply] action takes
 * input, and unless [freeForm] only from a list of choices.
 */
data class PostedAction(val index: Int, val title: String, val reply: Boolean, val freeForm: Boolean = reply)

fun StatusBarNotification.toPosted(): Posted {
    val n = notification
    val extras = n.extras
    @Suppress("DEPRECATION")
    val last = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        ?.let { Notification.MessagingStyle.Message.getMessagesFromBundleArray(it).lastOrNull() }
    val text = last?.text ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT)
    val title = extras.getCharSequence(Notification.EXTRA_TITLE) ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
    return Posted(
        key = key,
        packageName = packageName,
        title = title?.toString().orEmpty(),
        text = text?.toString().orEmpty(),
        postTime = postTime,
        // An action the app wants only from an unlocked phone (a bank's Approve, say) is left on the phone.
        actions = n.actions.orEmpty().mapIndexedNotNull { i, action ->
            if (Build.VERSION.SDK_INT >= 31 && action.isAuthenticationRequired) return@mapIndexedNotNull null
            val inputs = action.remoteInputs.orEmpty()
            PostedAction(i, action.title?.toString().orEmpty(), inputs.isNotEmpty(), inputs.any { it.allowFreeFormInput })
        },
        ongoing = n.flags and Notification.FLAG_ONGOING_EVENT != 0,
        clearable = isClearable,
        foregroundService = n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0,
        groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
        // Notification$MediaStyle and Notification$DecoratedMediaCustomViewStyle.
        media = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().contains("Media") ||
            extras.containsKey(Notification.EXTRA_MEDIA_SESSION),
        secret = n.visibility == Notification.VISIBILITY_SECRET,
        // A message without a sender is the user's own. Apps without MessagingStyle list sent replies instead.
        answered = if (last != null) last.senderPerson == null
        else !extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY).isNullOrEmpty(),
        channel = n.channelId.orEmpty(),
        category = n.category.orEmpty(),
    )
}

/**
 * Whether [n] may go to a desktop: a call, or a clearable, non-ongoing notification
 * that is not a foreground-service one; not a group-summary, media or secret one, not one
 * the user has just answered, from an app other than OmniLink that is not
 * excluded, with something to show.
 */
fun forwardable(n: Posted, ownPackage: String, excluded: Set<String>): Boolean =
    // A call is ongoing and often a foreground service, but it is what the desktop most needs to show; WhatsApp
    // also marks its call a group summary, which otherwise only repeats the notifications grouped under it.
    (n.category == "call" || n.clearable && !n.ongoing && !n.foregroundService && !n.groupSummary) &&
        !n.media && !n.secret && !n.answered &&
        n.packageName != ownPackage && n.packageName !in excluded && !batteryWarning(n) &&
        (n.title.isNotBlank() || n.text.isNotBlank())

/** Of the missed notifications still [showing], the ones to send now, oldest first. */
fun worthCatchingUp(showing: List<Posted>, ownPackage: String, excluded: Set<String>): List<Posted> =
    showing.filter { forwardable(it, ownPackage, excluded) }.sortedBy { it.postTime }.takeLast(MAX_MISSED)

/**
 * Android's own low battery warning. The computer shows one itself from the battery level (feature 3.9), and
 * this one is posted again at every percent.
 */
private fun batteryWarning(n: Posted) =
    n.packageName == "com.android.systemui" && n.channel in setOf("BAT", "LOWBAT") // Android's own, Samsung's

/**
 * The message for [n]: at most [MAX_ACTIONS] actions, each keeping its index, untitled ones dropped. The first
 * one taking typed text goes apart, as `reply`; others taking input are dropped.
 */
fun phoneNotification(n: Posted, appName: String, icon: ByteString): PhoneNotification = phoneNotification {
    key = n.key
    appId = n.packageName
    this.appName = appName
    title = n.title.take(MAX_NOTIFICATION_CHARS)
    text = n.text.take(MAX_NOTIFICATION_CHARS)
    posted = n.postTime
    n.actions.filter { !it.reply && it.title.isNotBlank() }.take(MAX_ACTIONS).forEach { action ->
        actions += notificationAction {
            index = action.index
            title = action.title
        }
    }
    n.actions.firstOrNull { it.freeForm && it.title.isNotBlank() }?.let { action ->
        reply = notificationAction {
            index = action.index
            title = action.title
        }
    }
    iconPng = icon
}

/**
 * What was sent where: drops repeats of a key's content within [windowMs]
 * (apps re-post unchanged notifications in bursts), and remembers which keys
 * and action indexes each desktop was sent, the only ones it may act on, and
 * which keys it missed or was not told are gone.
 */
class Relayed(private val windowMs: Long = COALESCE_MS, private val clock: () -> Long = System::currentTimeMillis) {
    private val last = HashMap<String, Pair<Posted, Long>>()
    private val sent = HashMap<String, HashMap<String, Set<Int>>>()
    private val missed = HashMap<String, HashSet<String>>()
    private val gone = HashMap<String, HashSet<String>>()

    /** False if [n] repeats the content last let through for its key less than [windowMs] ago. */
    @Synchronized
    fun fresh(n: Posted): Boolean {
        val now = clock()
        val content = n.copy(postTime = 0)
        val previous = last[n.key]
        if (previous != null && previous.first == content && now - previous.second < windowMs) return false
        last[n.key] = content to now
        return true
    }

    @Synchronized
    fun sent(deviceId: String, key: String, actionIndexes: Set<Int>) {
        sent.getOrPut(deviceId, ::HashMap)[key] = actionIndexes
        missed[deviceId]?.remove(key)
    }

    /** [key] was posted or updated and could not be sent to [deviceId]. */
    @Synchronized
    fun missed(deviceId: String, key: String) {
        missed.getOrPut(deviceId, ::HashSet) += key
    }

    /** What [deviceId] missed since the last call. */
    @Synchronized
    fun takeMissed(deviceId: String): Set<String> = missed.remove(deviceId).orEmpty()

    /** [key], sent to [deviceId] before, went away, and [deviceId] could not be told. */
    @Synchronized
    fun gone(deviceId: String, key: String) {
        gone.getOrPut(deviceId, ::HashSet) += key
    }

    /** What went away without [deviceId] being told, since the last call. */
    @Synchronized
    fun takeGone(deviceId: String): Set<String> = gone.remove(deviceId).orEmpty()

    /** Forgets [key]; returns the desktops it had been sent to. */
    @Synchronized
    fun removed(key: String): List<String> {
        last.remove(key)
        missed.values.forEach { it.remove(key) }
        return sent.mapNotNull { (id, keys) -> id.takeIf { keys.remove(key) != null } }
    }

    @Synchronized
    fun knows(deviceId: String, key: String) = sent[deviceId]?.containsKey(key) == true

    @Synchronized
    fun knowsAction(deviceId: String, key: String, index: Int) = sent[deviceId]?.get(key)?.contains(index) == true

    @Synchronized
    fun forget(deviceId: String) {
        sent.remove(deviceId)
        missed.remove(deviceId)
        gone.remove(deviceId)
    }
}

/** Cancels the notification a desktop dismissed, if [allowed] (feature on, key sent to it); else ignores it. */
fun dismissReceiver(allowed: (String) -> Boolean, cancel: (String) -> Unit): Handler = { envelope ->
    val key = NotificationDismissed.parseFrom(envelope.payload).key
    if (allowed(key)) cancel(key)
}

/** Runs the action a desktop pressed, if [allowed] (feature on, key and index sent to it); else ignores it. */
fun actionReceiver(allowed: (String, Int) -> Boolean, invoke: (String, Int) -> Unit): Handler = { envelope ->
    val request = NotificationActionInvoked.parseFrom(envelope.payload)
    // uint32 on the wire: a huge value arrives negative and is unknown anyway.
    if (allowed(request.key, request.index)) invoke(request.key, request.index)
}

/**
 * Hands a desktop's typed reply to the app and confirms it. If not [allowed] (feature on, key and index sent to
 * it), or if [reply] throws, the desktop gets an Error and tells its user.
 */
fun replyReceiver(
    allowed: (String, Int) -> Boolean,
    reply: (String, Int, String) -> Unit,
    confirm: suspend (String) -> Unit,
): Handler = { envelope ->
    val request = NotificationReply.parseFrom(envelope.payload)
    check(allowed(request.key, request.index)) { "the notification is gone" }
    require(request.text.isNotBlank() && request.text.length <= MAX_REPLY_CHARS) { "the reply is blank or too long" }
    reply(request.key, request.index, request.text)
    confirm(envelope.messageId)
}
