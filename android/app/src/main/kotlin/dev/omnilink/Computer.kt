package dev.omnilink

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.text.format.DateUtils
import android.widget.RemoteViews
import dev.omnilink.net.Handler
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.ComputerStatus
import dev.omnilink.protocol.v1.computerStatusSync
import java.text.DateFormat
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** A computer's latest ComputerStatus and when it arrived (milliseconds). */
data class ComputerReading(val status: ComputerStatus, val at: Long)

/**
 * The computer's battery and lock state (feature 4.12), opt-in per desktop.
 * The latest per desktop is kept here and in SharedPreferences (`computer`),
 * so the plugin screen and the home-screen widget show the last known state
 * while the desktop is away. Turning the setting off or unpairing forgets it.
 */
class Computer(private val app: OmniLinkApp) {
    // Lazy: the app is not a usable Context while its fields are initialised.
    private val prefs by lazy { app.getSharedPreferences("computer", Context.MODE_PRIVATE) }
    private val state by lazy { MutableStateFlow(load()) }
    val readings: StateFlow<Map<String, ComputerReading>> get() = state

    fun attach(deviceId: String, link: Link) {
        link.whileConnected {
            app.paired.map { list -> list.any { it.id == deviceId && it.computerStatus } }
                .distinctUntilChanged()
                .collect { on -> link.send(Types.COMPUTER_STATUS_SYNC, computerStatusSync { enabled = on }) }
        }
        link.on(Types.COMPUTER_STATUS, computerReceiver({ enabled(deviceId) }) { save(deviceId, it) })
    }

    private fun enabled(deviceId: String) = app.paired.value.any { it.id == deviceId && it.computerStatus }

    private fun save(deviceId: String, status: ComputerStatus) {
        val reading = ComputerReading(status, System.currentTimeMillis())
        prefs.edit().putString(
            deviceId,
            JSONObject().put("at", reading.at).put("status", Base64.getEncoder().encodeToString(status.toByteArray())).toString(),
        ).apply()
        state.update { it + (deviceId to reading) }
        updateWidget()
    }

    /** The setting was turned off or the desktop unpaired: drop its state. */
    fun forget(deviceId: String) {
        if (deviceId !in state.value) return
        prefs.edit().remove(deviceId).apply()
        state.update { it - deviceId }
        updateWidget()
    }

    private fun load(): Map<String, ComputerReading> = prefs.all.mapNotNull { (id, value) ->
        runCatching {
            val json = JSONObject(value as String)
            id to ComputerReading(ComputerStatus.parseFrom(Base64.getDecoder().decode(json.getString("status"))), json.getLong("at"))
        }.getOrNull()
    }.toMap()

    /** Redraws every placed widget from the kept state. */
    fun updateWidget() {
        val manager = AppWidgetManager.getInstance(app)
        val ids = manager.getAppWidgetIds(ComponentName(app, ComputerWidget::class.java))
        if (ids.isEmpty()) return
        val views = RemoteViews(app.packageName, R.layout.computer_widget)
        views.setTextViewText(R.id.text, computerWidgetText(app.paired.value, readings.value))
        val latest = readings.value.values.maxOfOrNull { it.at }
        views.setTextViewText(
            R.id.time,
            latest?.let { DateUtils.formatSameDayTime(it, System.currentTimeMillis(), DateFormat.SHORT, DateFormat.SHORT) } ?: "",
        )
        views.setOnClickPendingIntent(
            R.id.root,
            PendingIntent.getActivity(app, 0, pluginIntent(app, Plugin.COMPUTER), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
        )
        manager.updateAppWidget(ids, views)
    }
}

/** The home-screen widget; [Computer.updateWidget] draws it whenever the state changes. */
class ComputerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) =
        (context.applicationContext as OmniLinkApp).computer.updateWidget()
}

/** Applies incoming ComputerStatus only while [enabled]. */
fun computerReceiver(enabled: () -> Boolean, apply: (ComputerStatus) -> Unit): Handler = { envelope ->
    val status = ComputerStatus.parseFrom(envelope.payload)
    if (enabled()) apply(status)
}

/** "72% · charging · unlocked", "no battery · locked". */
fun computerSummary(status: ComputerStatus): String = listOfNotNull(
    if (status.hasBattery) "${status.batteryPercent}%" else "no battery",
    "charging".takeIf { status.charging },
    if (status.locked) "locked" else "unlocked",
).joinToString(" · ")

/** The widget's text: each paired computer with a known state, in pairing order. */
fun computerWidgetText(paired: List<PairedDevice>, readings: Map<String, ComputerReading>): String =
    paired.mapNotNull { device -> readings[device.id]?.let { "${device.name}\n${computerSummary(it.status)}" } }
        .joinToString("\n\n")
        .ifEmpty { "Nothing yet. Turn on Computer status for a computer in OmniLink." }
