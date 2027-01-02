package dev.omnilink

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.PowerManager
import android.text.format.DateUtils
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import dev.omnilink.net.LinkState
import dev.omnilink.protocol.v1.ComputerScreen
import java.io.IOException
import java.text.DateFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long one look keeps the widget live, and the pause between its pictures. */
private const val LIVE_MS = 30_000L
private const val PAUSE_MS = 1_500L

/** How long a look waits for the computer to connect. */
private const val CONNECT_MS = 8_000L

/** Small: a widget's bitmaps together must fit Android's limit for one. */
private const val WIDGET_SIZE = 640
private const val WIDGET_SCREENS = 4

/**
 * The home-screen widget of the computer's screens (feature 7.7). It looks for [LIVE_MS] when the phone is unlocked,
 * when it is placed and when its button is tapped: looking all day would cost both batteries and keep the computer's
 * "is viewing" notice up. What it saw is in memory only and goes when the phone's screen turns off, or as soon as
 * the computer refuses.
 */
// ponytail: one computer, the first connected (else the first paired). A configuration screen when someone pairs two.
class ScreensWidgets(private val app: OmniLinkApp) {
    private class Seen(val deviceId: String, val screens: List<ComputerScreen>, val pictures: Map<String, Bitmap>, val at: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var seen: Seen? = null
    private var note = ""
    private var live = false
    private var looking: Job? = null

    private fun placed(): IntArray =
        AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, ScreensWidget::class.java))

    /** The phone was unlocked, or a widget placed. */
    fun wake() {
        if (placed().isNotEmpty()) look()
    }

    /** The phone's screen went off: nothing of the computer's stays on the home screen. */
    fun sleep() {
        looking?.cancel()
        if (seen != null || note.isNotEmpty()) show(null, "")
    }

    /** Look for [LIVE_MS] from now. */
    fun look() {
        val before = looking
        looking = scope.launch {
            before?.cancelAndJoin()
            live = true
            try {
                watch()
            } finally {
                live = false
            }
            draw()
        }
    }

    private suspend fun watch() {
        note = "looking…"
        draw()
        val id = withTimeoutOrNull(CONNECT_MS) { app.linkStates.map(::target).first { it != null } }
        if (id == null) return show(null, if (app.paired.value.isEmpty()) "Pair a computer first" else "Not connected")
        val until = System.currentTimeMillis() + LIVE_MS
        val power = app.getSystemService(PowerManager::class.java)
        while (System.currentTimeMillis() < until && power.isInteractive) {
            try {
                val answer = app.computerScreens.request(id, null, WIDGET_SIZE)
                screensBlocked(answer.unavailable)?.let { return show(null, it) }
                val new = decoded(answer.screensList)
                val old = seen?.takeIf { it.deviceId == id }?.pictures.orEmpty()
                val list = answer.screensList.map { it.toBuilder().clearPicture().build() }
                show(Seen(id, list, merged(old, list, new), System.currentTimeMillis()), "")
            } catch (e: ScreensRefused) {
                if (e.unsupported) return show(null, "Update OmniLink on the computer")
            } catch (e: IOException) {
                Log.w("OmniLink", "no screens for the widget", e)
                if (target(app.linkStates.value) == null) return show(null, "Not connected")
            }
            delay(PAUSE_MS)
        }
    }

    private fun target(states: Map<String, LinkState>) = app.paired.value.firstOrNull { states[it.id] is LinkState.Connected }?.id

    private fun show(now: Seen?, text: String) {
        seen = now
        note = text
        draw()
    }

    /** An unpaired computer's pictures go at once. */
    fun forget(deviceId: String) {
        scope.launch {
            if (seen?.deviceId == deviceId) {
                looking?.cancel()
                show(null, "")
            }
        }
    }

    /** Redraws every placed widget; main thread. */
    fun draw() {
        val manager = AppWidgetManager.getInstance(app)
        placed().forEach { manager.updateAppWidget(it, views(manager, it)) }
    }

    private fun views(manager: AppWidgetManager, widget: Int): RemoteViews {
        val views = RemoteViews(app.packageName, R.layout.screens_widget)
        val seen = seen
        val screens = seen?.screens.orEmpty().take(WIDGET_SCREENS)
        val options = manager.getAppWidgetOptions(widget)
        // In portrait a widget is as wide as its least width and as high as its greatest height.
        val stacked = stacked(
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH), options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT), screens.size,
        )
        val box = if (stacked) R.id.column else R.id.row
        views.removeAllViews(R.id.row)
        views.removeAllViews(R.id.column)
        views.setViewVisibility(R.id.row, if (screens.isNotEmpty() && !stacked) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.column, if (screens.isNotEmpty() && stacked) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.note, if (screens.isEmpty()) View.VISIBLE else View.GONE)
        views.setTextViewText(R.id.note, note.ifEmpty { "Tap ↻ to see the computer's screens" })
        views.setTextViewText(R.id.title, if (screens.isEmpty()) "# screens" else "# ${app.paired.value.firstOrNull { it.id == seen!!.deviceId }?.name ?: "computer"} · ${screenCount(seen!!.screens.size)}")
        views.setTextViewText(
            R.id.time,
            when {
                seen == null -> ""
                live -> "● live"
                else -> DateUtils.formatSameDayTime(seen.at, System.currentTimeMillis(), DateFormat.SHORT, DateFormat.SHORT)
            },
        )
        screens.forEachIndexed { i, screen ->
            val item = RemoteViews(app.packageName, if (stacked) R.layout.screens_widget_column else R.layout.screens_widget_row)
            val picture = seen!!.pictures[screen.name]
            if (picture != null) item.setImageViewBitmap(R.id.picture, picture)
            item.setTextViewText(R.id.name, screenTitle(screen) + if (screen.asleep) " · asleep" else "")
            item.setContentDescription(R.id.picture, "What ${screenTitle(screen)} shows")
            item.setOnClickPendingIntent(R.id.screen, open(i + 1, screensRoute(seen.deviceId, screen.name)))
            views.addView(box, item)
        }
        views.setOnClickPendingIntent(R.id.root, open(0, seen?.let { screensRoute(it.deviceId) } ?: "plugin/${Plugin.SCREENS.key}"))
        val look = PendingIntent.getBroadcast(app, 0, Intent(app, LookAtScreensReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        views.setOnClickPendingIntent(R.id.look, look)
        views.setOnClickPendingIntent(R.id.note, look)
        return views
    }

    // A data-less intent's extras do not tell two PendingIntents apart; the action does.
    private fun open(slot: Int, route: String) = PendingIntent.getActivity(
        app, slot, routeIntent(app, route).setAction("dev.omnilink.SCREENS_$slot"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Asks the launcher to place the widget; false where it cannot. */
    fun pin(): Boolean {
        val manager = AppWidgetManager.getInstance(app)
        return manager.isRequestPinAppWidgetSupported && manager.requestPinAppWidget(ComponentName(app, ScreensWidget::class.java), null, null)
    }
}

/** Drawn by [ScreensWidgets]. */
class ScreensWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        draw(context)
        (context.applicationContext as OmniLinkApp).screensWidgets.wake()
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = draw(context)
    private fun draw(context: Context) = (context.applicationContext as OmniLinkApp).screensWidgets.draw()
}

/** The widget's ↻, and its text while it has no pictures. */
class LookAtScreensReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = (context.applicationContext as OmniLinkApp).screensWidgets.look()
}

/** Whether [count] wide pictures are larger one above the other than side by side in [width] by [height] dp. */
fun stacked(width: Int, height: Int, count: Int): Boolean {
    if (count < 2 || width <= 0 || height <= 0) return false
    // The header takes about 40 dp, each name about 16.
    val room = (height - 40).coerceAtLeast(1)
    val beside = minOf(width / count * 9f / 16f, room - 16f)
    val above = minOf(width * 9f / 16f, room.toFloat() / count - 16f)
    return above > beside
}
