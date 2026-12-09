package dev.omnilink

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.text.format.DateUtils
import android.view.View
import android.widget.RemoteViews
import dev.omnilink.net.Handler
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.Agent
import dev.omnilink.protocol.v1.AgentBalance
import dev.omnilink.protocol.v1.AgentLimit
import dev.omnilink.protocol.v1.AgentUsage
import dev.omnilink.protocol.v1.agentUsageSync
import java.text.DateFormat
import java.util.Base64
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** A computer's latest AgentUsage and when it arrived (milliseconds). */
data class Received(val usage: AgentUsage, val at: Long)

/**
 * AI agent usage on the phone (feature 4.6), opt-in per desktop. With it on,
 * the desktop sends its agents' limits, balances and today's totals; the
 * latest list per desktop is kept here and in SharedPreferences (`agents`), so
 * the plugin screen and the home-screen widget show the last known numbers
 * while the desktop is away. Turning the setting off or unpairing forgets it.
 */
class Agents(private val app: OmniLinkApp) {
    // Lazy: the app is not a usable Context while its fields are initialised.
    private val prefs by lazy { app.getSharedPreferences("agents", Context.MODE_PRIVATE) }
    private val state by lazy { MutableStateFlow(load()) }
    /** The last AgentUsage from each desktop, kept across restarts. */
    val usage: StateFlow<Map<String, Received>> get() = state

    fun attach(deviceId: String, link: Link) {
        link.whileConnected {
            agentSetting(app.paired, deviceId).collect { on ->
                link.send(Types.AGENT_USAGE_SYNC, agentUsageSync { enabled = on })
            }
        }
        link.on(Types.AGENT_USAGE, agentsReceiver({ enabled(deviceId) }) { save(deviceId, it) })
    }

    private fun enabled(deviceId: String) = app.paired.value.any { it.id == deviceId && it.agentUsage }

    private fun save(deviceId: String, usage: AgentUsage) {
        val received = Received(usage, System.currentTimeMillis())
        prefs.edit().putString(
            deviceId,
            JSONObject().put("at", received.at).put("usage", Base64.getEncoder().encodeToString(usage.toByteArray())).toString(),
        ).apply()
        state.update { it + (deviceId to received) }
        updateWidget()
    }

    /** The setting was turned off or the desktop unpaired: drop its numbers. */
    fun forget(deviceId: String) {
        if (deviceId !in state.value) return
        prefs.edit().remove(deviceId).apply()
        state.update { it - deviceId }
        updateWidget()
    }

    private fun load(): Map<String, Received> = prefs.all.mapNotNull { (id, value) ->
        runCatching {
            val json = JSONObject(value as String)
            id to Received(AgentUsage.parseFrom(Base64.getDecoder().decode(json.getString("usage"))), json.getLong("at"))
        }.getOrNull()
    }.toMap()

    /** Redraws every placed widget from the kept numbers. */
    fun updateWidget() {
        val manager = AppWidgetManager.getInstance(app)
        val ids = manager.getAppWidgetIds(ComponentName(app, AgentsWidget::class.java))
        if (ids.isEmpty()) return
        val views = RemoteViews(app.packageName, R.layout.agents_widget)
        val rows = widgetRows(app.paired.value, usage.value)
        val slots = listOf(
            Triple(R.id.row0, R.id.name0, R.id.value0) to R.id.bar0,
            Triple(R.id.row1, R.id.name1, R.id.value1) to R.id.bar1,
            Triple(R.id.row2, R.id.name2, R.id.value2) to R.id.bar2,
            Triple(R.id.row3, R.id.name3, R.id.value3) to R.id.bar3,
        )
        slots.forEachIndexed { i, (ids3, bar) ->
            val (row, name, value) = ids3
            val shown = rows.getOrNull(i)
            views.setViewVisibility(row, if (shown == null) View.GONE else View.VISIBLE)
            if (shown == null) return@forEachIndexed
            views.setTextViewText(name, shown.name)
            views.setTextViewText(value, shown.value)
            views.setTextColor(value, if (shown.stale) DIM else PAPER)
            views.setViewVisibility(bar, if (shown.percent == null) View.GONE else View.VISIBLE)
            views.setImageViewResource(bar, if (app.tongueMeters.value) R.drawable.meter_tongue else R.drawable.meter_plain)
            views.setInt(bar, "setImageLevel", (shown.percent ?: 0) * 100)
        }
        views.setViewVisibility(R.id.empty, if (rows.isEmpty()) View.VISIBLE else View.GONE)
        val latest = usage.value.filterKeys { id -> app.paired.value.any { it.id == id } }.values.maxOfOrNull { it.at }
        views.setTextViewText(
            R.id.time,
            latest?.let { DateUtils.formatSameDayTime(it, System.currentTimeMillis(), DateFormat.SHORT, DateFormat.SHORT) } ?: "",
        )
        views.setOnClickPendingIntent(
            R.id.root,
            PendingIntent.getActivity(app, 0, pluginIntent(app, Plugin.AGENTS), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
        )
        manager.updateAppWidget(ids, views)
    }

    private companion object {
        // Theme.kt's Paper and Dim, as ARGB ints for RemoteViews.
        const val PAPER = 0xFFE6EDE9.toInt()
        const val DIM = 0xFF8FA39A.toInt()
    }
}

/** The home-screen widget; [Agents.updateWidget] draws it whenever new numbers arrive. */
class AgentsWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) =
        (context.applicationContext as OmniLinkApp).agents.updateWidget()
}

/** Whether agent usage is on for [deviceId]: the current value, then each change. */
fun agentSetting(paired: Flow<List<PairedDevice>>, deviceId: String): Flow<Boolean> =
    paired.map { list -> list.any { it.id == deviceId && it.agentUsage } }.distinctUntilChanged()

/** Applies incoming AgentUsage only while [enabled]; a desktop with the setting off gets nothing kept. */
fun agentsReceiver(enabled: () -> Boolean, apply: (AgentUsage) -> Unit): Handler = { envelope ->
    val usage = AgentUsage.parseFrom(envelope.payload)
    if (enabled()) apply(usage)
}

enum class Pace(val label: String) { AHEAD("ahead of pace"), ON("on pace"), BEHIND("behind pace") }

/** Used and elapsed fractions closer than this count as on pace. */
const val PACE_TOLERANCE = 0.05f

/**
 * Used fraction against the elapsed fraction of the window, at [now] (Unix seconds): ahead means it is being
 * used up faster than time passes. Unknown (null) without a window length or reset time, or once it has reset.
 */
fun pace(limit: AgentLimit, now: Long): Pace? {
    if (limit.windowSeconds <= 0 || limit.resetsAt <= 0 || now >= limit.resetsAt) return null
    val elapsed = (1 - (limit.resetsAt - now).toFloat() / limit.windowSeconds).coerceIn(0f, 1f)
    val gap = limit.used - elapsed
    return when {
        gap > PACE_TOLERANCE -> Pace.AHEAD
        gap < -PACE_TOLERANCE -> Pace.BEHIND
        else -> Pace.ON
    }
}

/** "resets in 2h 10m", "resets in 3d"; null if unknown. */
fun resetsIn(resetsAt: Long, now: Long): String? {
    if (resetsAt <= 0) return null
    val minutes = (resetsAt - now + 59) / 60
    if (minutes <= 0) return "resetting"
    val days = minutes / (24 * 60)
    val hours = minutes / 60 % 24
    val text = when {
        days > 0 && hours > 0 -> "${days}d ${hours}h"
        days > 0 -> "${days}d"
        minutes >= 60 && minutes % 60 > 0 -> "${minutes / 60}h ${minutes % 60}m"
        minutes >= 60 -> "${minutes / 60}h"
        else -> "${minutes}m"
    }
    return "resets in $text"
}

/** "$6.63" for US dollars, "6.63 EUR" for any other currency. */
fun balanceText(balance: AgentBalance): String {
    val amount = String.format(Locale.US, "%.2f", abs(balance.remaining))
    val sign = if (balance.remaining < 0) "-" else ""
    return when (balance.currency) {
        "USD" -> "$sign\$$amount"
        "" -> "$sign$amount"
        else -> "$sign$amount ${balance.currency}"
    }
}

/** The agent's most used limit, the one to show when there is room for one. */
fun headline(agent: Agent): AgentLimit? = agent.limitsList.maxByOrNull { it.used }

fun percent(used: Float): Int = (used.coerceIn(0f, 1f) * 100).roundToInt()

/** 950, "12.3k", "1.2M". */
fun compact(n: Long): String = when {
    n < 1_000 -> "$n"
    n < 1_000_000 -> String.format(Locale.US, "%.1fk", n / 1_000.0).replace(".0k", "k")
    else -> String.format(Locale.US, "%.1fM", n / 1_000_000.0).replace(".0M", "M")
}

/** "updated just now", "updated 5 min ago", "updated 3h ago", "updated 2d ago" ([at] and [now] in seconds). */
fun updatedAgo(at: Long, now: Long): String {
    val minutes = (now - at) / 60
    return when {
        minutes < 1 -> "updated just now"
        minutes < 60 -> "updated $minutes min ago"
        minutes < 24 * 60 -> "updated ${minutes / 60}h ago"
        else -> "updated ${minutes / (24 * 60)}d ago"
    }
}

/** One widget row: name, headline percent or balance, the bar's percent if there is a limit. */
data class WidgetRow(val name: String, val value: String, val percent: Int?, val stale: Boolean)

/** Up to [max] agents of the paired desktops, in pairing order; the desktop's name is added when several have some. */
fun widgetRows(paired: List<PairedDevice>, usage: Map<String, Received>, max: Int = 4): List<WidgetRow> {
    val sources = paired.mapNotNull { device -> usage[device.id]?.takeIf { it.usage.agentsCount > 0 }?.let { device to it.usage } }
    return sources.flatMap { (device, usage) ->
        usage.agentsList.map { agent ->
            val top = headline(agent)
            WidgetRow(
                if (sources.size > 1) "${agent.name} · ${device.name}" else agent.name,
                top?.let { "${percent(it.used)}%" } ?: agent.balance.takeIf { agent.hasBalance() }?.let(::balanceText) ?: "-",
                top?.let { percent(it.used) },
                agent.stale,
            )
        }
    }.take(max)
}
