package dev.omnilink

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.google.protobuf.ByteString
import dev.omnilink.net.Handler
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.NotificationActionInvoked
import dev.omnilink.protocol.v1.NotificationDismissed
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
 * the feature on reach it: nothing is replayed.
 */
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
        val targets = targets()
        if (targets.isEmpty()) return
        val message = phoneNotification(n, label(n.packageName), icon(n.packageName))
        val indexes = message.actionsList.map { it.index.toInt() }.toSet()
        for (id in targets) {
            try {
                links[id]?.send(Types.PHONE_NOTIFICATION, message) ?: continue
                relayed.sent(id, n.key, indexes)
            } catch (e: IOException) {
                Log.w("OmniLink", "notification to $id failed", e)
            }
        }
    }

    private suspend fun dismiss(key: String) {
        val to = relayed.removed(key).toSet()
        if (to.isEmpty()) return
        val message = notificationDismissed { this.key = key }
        for (id in targets().filter { it in to }) {
            try {
                links[id]?.send(Types.NOTIFICATION_DISMISSED, message)
            } catch (e: IOException) {
                Log.w("OmniLink", "dismissal to $id failed", e)
            }
        }
    }

    /** Connected desktops with the feature on. */
    private fun targets(): List<String> {
        val states = app.linkStates.value
        return app.paired.value.filter { it.notificationSync && states[it.id] is LinkState.Connected }.map { it.id }
    }

    private fun invoke(key: String, index: Int) {
        val listener = listener ?: return
        val sbn = runCatching { listener.getActiveNotifications(arrayOf(key)) }.getOrNull()?.firstOrNull() ?: return
        val action = sbn.notification.actions?.getOrNull(index) ?: return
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
)

/** An action of the notification; [index] is its position in Notification.actions. */
data class PostedAction(val index: Int, val title: String, val reply: Boolean)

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
        actions = n.actions.orEmpty().mapIndexed { i, action ->
            PostedAction(i, action.title?.toString().orEmpty(), !action.remoteInputs.isNullOrEmpty())
        },
        ongoing = n.flags and Notification.FLAG_ONGOING_EVENT != 0,
        clearable = isClearable,
        foregroundService = n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0,
        groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
        // Notification$MediaStyle and Notification$DecoratedMediaCustomViewStyle.
        media = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().contains("Media") ||
            extras.containsKey(Notification.EXTRA_MEDIA_SESSION),
        secret = n.visibility == Notification.VISIBILITY_SECRET,
    )
}

/**
 * Whether [n] may go to a desktop: a clearable, non-ongoing notification that
 * is not a foreground-service, group-summary, media or secret one, from an
 * app other than OmniLink that is not excluded, with something to show.
 */
fun forwardable(n: Posted, ownPackage: String, excluded: Set<String>): Boolean =
    n.clearable && !n.ongoing && !n.foregroundService && !n.groupSummary && !n.media && !n.secret &&
        n.packageName != ownPackage && n.packageName !in excluded &&
        (n.title.isNotBlank() || n.text.isNotBlank())

/** The message for [n]: reply actions and untitled ones dropped, at most [MAX_ACTIONS], each keeping its index. */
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
    iconPng = icon
}

/**
 * What was sent where: drops repeats of a key's content within [windowMs]
 * (apps re-post unchanged notifications in bursts), and remembers which keys
 * and action indexes each desktop was sent, the only ones it may act on.
 */
class Relayed(private val windowMs: Long = COALESCE_MS, private val clock: () -> Long = System::currentTimeMillis) {
    private val last = HashMap<String, Pair<Posted, Long>>()
    private val sent = HashMap<String, HashMap<String, Set<Int>>>()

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
    }

    /** Forgets [key]; returns the desktops it had been sent to. */
    @Synchronized
    fun removed(key: String): List<String> {
        last.remove(key)
        return sent.mapNotNull { (id, keys) -> id.takeIf { keys.remove(key) != null } }
    }

    @Synchronized
    fun knows(deviceId: String, key: String) = sent[deviceId]?.containsKey(key) == true

    @Synchronized
    fun knowsAction(deviceId: String, key: String, index: Int) = sent[deviceId]?.get(key)?.contains(index) == true

    @Synchronized
    fun forget(deviceId: String) {
        sent.remove(deviceId)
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
