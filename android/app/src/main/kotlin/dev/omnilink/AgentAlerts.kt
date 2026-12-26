package dev.omnilink

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.AgentState
import dev.omnilink.protocol.v1.AgentStates
import dev.omnilink.protocol.v1.AgentStatus
import dev.omnilink.protocol.v1.agentAlertsSync
import dev.omnilink.ui.Amber
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Dot
import dev.omnilink.ui.Mint
import dev.omnilink.ui.NavRow
import dev.omnilink.ui.Rows
import dev.omnilink.ui.SectionLabel
import dev.omnilink.ui.ToggleRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

private const val BLOCKED_CHANNEL = "agent-blocked"
private const val FINISHED_CHANNEL = "agent-finished"
private const val EXTRA_ALERT = "dev.omnilink.ALERT"
/** The group of all agent alerts, and the tag of its summary; a single alert's tag starts with "agent:". */
private const val GROUP = "agents"

/** A computer's latest AgentStates and when it arrived ([SystemClock.elapsedRealtime]). */
data class AgentList(val agents: List<AgentStatus>, val at: Long)

/** What this phone's user wants to hear about, from every computer. */
data class AlertSettings(
    val blocked: Boolean = true,
    val finished: Boolean = true,
    /** A run shorter than this finishes quietly. */
    val minRunSeconds: Long = 60,
    val muted: Set<String> = emptySet(),
) {
    fun wants(agent: AgentStatus) = agent.project !in muted && when (agent.state) {
        AgentState.AGENT_STATE_BLOCKED -> blocked
        // Unknown (0) is a run already under way when the computer started watching: rather one too many.
        else -> finished && (agent.ranSeconds == 0L || agent.ranSeconds >= minRunSeconds)
    }
}

/** What to do about one AgentStates: alerts to [post], those that may stay on screen, and all ids now dealt with. */
data class Alerting(val post: List<AgentStatus>, val standing: Set<String>, val seen: Set<String>)

/**
 * [seen] are the alerts already dealt with, shown or not: each alert sounds once, however often the computer
 * repeats it after a reconnect, also when the user swiped it away. One the settings silenced is dealt with too,
 * so relaxing them later does not bring up old ones.
 */
fun alerting(agents: List<AgentStatus>, seen: Set<String>, settings: AlertSettings): Alerting {
    val current = agents.filter { it.alertId.isNotEmpty() }
    val wanted = current.filter(settings::wants)
    return Alerting(
        wanted.filter { it.alertId !in seen },
        wanted.map { it.alertId }.toSet(),
        current.map { it.alertId }.toSet(),
    )
}

/** "Claude is blocked" over "omnilink", "Claude finished" over "omnilink · 12m". Finished, never succeeded. */
// Two lines: Android cuts a long title, and the project is what tells two agents apart.
fun alertText(agent: AgentStatus): Pair<String, String> {
    val blocked = agent.state == AgentState.AGENT_STATE_BLOCKED
    val ran = if (blocked || agent.ranSeconds == 0L) "" else span(agent.ranSeconds)
    return (if (blocked) "${agent.name} is blocked" else "${agent.name} finished") to
        listOf(agent.project, ran).filter { it.isNotEmpty() }.joinToString(" · ")
}

/** "45s", "12m", "1h 4m", "2d 3h". */
fun span(seconds: Long): String {
    val (minutes, hours, days) = Triple(seconds / 60, seconds / 3600, seconds / 86400)
    fun two(big: String, small: Long, unit: String) = if (small == 0L) big else "$big $small$unit"
    return when {
        minutes == 0L -> "${seconds}s"
        hours == 0L -> "${minutes}m"
        days == 0L -> two("${hours}h", minutes % 60, "m")
        else -> two("${days}d", hours % 24, "h")
    }
}

/** How long the agent has been in its state, [sinceMs] after the list arrived; null if unknown. */
fun timeInState(agent: AgentStatus, sinceMs: Long): String? =
    if (agent.stateSeconds == 0L) null else span(agent.stateSeconds + sinceMs.coerceAtLeast(0) / 1000)

fun stateWord(state: AgentState) = when (state) {
    AgentState.AGENT_STATE_WORKING -> "working"
    AgentState.AGENT_STATE_BLOCKED -> "blocked"
    AgentState.AGENT_STATE_DONE -> "done"
    AgentState.AGENT_STATE_IDLE -> "idle"
    else -> "unknown"
}

/** Those that need the user first. */
fun byUrgency(agents: List<AgentStatus>): List<AgentStatus> {
    val order = listOf(AgentState.AGENT_STATE_BLOCKED, AgentState.AGENT_STATE_DONE, AgentState.AGENT_STATE_WORKING, AgentState.AGENT_STATE_IDLE)
    return agents.sortedWith(compareBy({ order.indexOf(it.state).let { i -> if (i < 0) order.size else i } }, { it.project }, { it.name }))
}

/**
 * Agent alerts (feature 4.13), opt-in per computer: a notification when a coding agent there is blocked or has
 * finished, one per agent, gone once it no longer holds. The computer decides what is an alert and sends the
 * whole list on every change (alerts.rs); here only what the user wants to hear about is decided. Read-only:
 * nothing goes back but the switch.
 */
class AgentAlerts(private val app: OmniLinkApp) {
    // Lazy: the app is not a usable Context while its fields are initialised.
    private val prefs by lazy { app.getSharedPreferences("agent-alerts", Context.MODE_PRIVATE) }
    private val manager by lazy { app.getSystemService(NotificationManager::class.java) }
    val settings by lazy {
        val default = AlertSettings()
        MutableStateFlow(
            AlertSettings(
                prefs.getBoolean("blocked", default.blocked),
                prefs.getBoolean("finished", default.finished),
                prefs.getLong("minRunSeconds", default.minRunSeconds),
                prefs.getStringSet("muted", null)?.toSet() ?: default.muted,
            ),
        )
    }

    /** The last list from each computer, in memory only; kept while it is away. */
    val agents = MutableStateFlow<Map<String, AgentList>>(emptyMap())

    fun attach(deviceId: String, link: Link) {
        createChannels()
        link.whileConnected {
            app.paired.map { list -> list.any { it.id == deviceId && it.agentAlerts } }.distinctUntilChanged().collect { on ->
                link.send(Types.AGENT_ALERTS_SYNC, agentAlertsSync { enabled = on })
            }
        }
        link.on(Types.AGENT_STATES) { envelope ->
            val states = AgentStates.parseFrom(envelope.payload)
            if (app.paired.value.any { it.id == deviceId && it.agentAlerts }) {
                agents.update { it + (deviceId to AgentList(states.agentsList, SystemClock.elapsedRealtime())) }
                show(deviceId)
            }
        }
    }

    fun set(new: AlertSettings) {
        prefs.edit().putBoolean("blocked", new.blocked).putBoolean("finished", new.finished)
            .putLong("minRunSeconds", new.minRunSeconds).putStringSet("muted", new.muted).apply()
        settings.value = new
        // Takes away what is no longer wanted.
        agents.value.keys.forEach(::show)
    }

    /** Turned off for this computer, or unpaired. */
    @Synchronized
    fun forget(deviceId: String) {
        agents.update { it - deviceId }
        prefs.edit().remove("seen:$deviceId").apply()
        update(deviceId, emptySet(), emptyList())
    }

    // Two channels, so that each has its own sound, vibration and Do Not Disturb rule in Android's settings.
    private fun createChannels() = manager.createNotificationChannels(
        listOf(
            NotificationChannel(BLOCKED_CHANNEL, "Agent blocked", NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) },
            NotificationChannel(FINISHED_CHANNEL, "Agent finished", NotificationManager.IMPORTANCE_DEFAULT),
        ),
    )

    /**
     * Takes this computer's notifications off the screen but those of the [standing] alerts, then posts [new] ones
     * by tag. Cancelled rather than replaced, also for a new alert of the same agent, so that one sounds.
     */
    private fun update(deviceId: String, standing: Set<String>, new: List<Pair<String, Notification>>) {
        val shown = manager.activeNotifications.filter { it.tag?.startsWith("agent:") == true }
        val over = shown.filter { it.tag.startsWith("agent:$deviceId:") && it.notification.extras.getString(EXTRA_ALERT) !in standing }
        over.forEach { manager.cancel(it.tag, it.id) }
        new.forEach { (tag, notification) -> manager.notify(tag, 0, notification) }
        // Android would group several itself, and a tap on its group opens Home and clears them all.
        if ((shown - over.toSet()).isEmpty() && new.isEmpty()) manager.cancel(GROUP, 0)
        else new.firstOrNull()?.let { (_, first) ->
            val summary = builder(first.channelId).setGroupSummary(true).build()
            manager.notify(GROUP, 0, summary)
        }
    }

    /** Brings the notifications in line with this computer's list. From its reader loop and, for settings, the UI. */
    @Synchronized
    private fun show(deviceId: String) {
        val list = agents.value[deviceId] ?: return
        // Not marked as seen: one that still holds shows once notifications are allowed.
        if (!manager.areNotificationsEnabled()) return
        val key = "seen:$deviceId"
        val next = alerting(list.agents, prefs.getStringSet(key, null).orEmpty(), settings.value)
        // Which computer matters only with several.
        val computer = app.paired.value.takeIf { it.size > 1 }?.find { it.id == deviceId }?.name
        update(deviceId, next.standing, next.post.map { "agent:$deviceId:${it.id}" to notification(it, computer) })
        prefs.edit().putStringSet(key, next.seen).apply()
    }

    private fun builder(channel: String) = Notification.Builder(app, channel)
        .setSmallIcon(R.drawable.ic_agent_alerts)
        .setGroup(GROUP)
        .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
        .setContentIntent(
            PendingIntent.getActivity(
                // Its own request code: the widgets' intents differ only in extras, which do not tell them apart.
                app, R.drawable.ic_agent_alerts, pluginIntent(app, Plugin.ALERTS), PendingIntent.FLAG_IMMUTABLE,
            ),
        )

    private fun notification(agent: AgentStatus, computer: String?): Notification {
        val (title, text) = alertText(agent)
        return builder(if (agent.state == AgentState.AGENT_STATE_BLOCKED) BLOCKED_CHANNEL else FINISHED_CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(computer)
            // When it happened, which after a reconnect is not now.
            .setWhen(System.currentTimeMillis() - agent.stateSeconds * 1000)
            .setShowWhen(true)
            .setAutoCancel(true)
            .addExtras(Bundle().apply { putString(EXTRA_ALERT, agent.alertId) })
            .build()
    }
}

// ---- The plugin's screen: the agents on top, since a notification leads here, then the settings. -----------------

/** Each computer's agents: name, project, state, time in state. */
@Composable
fun AgentList(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    val lists by app.agentAlerts.agents.collectAsState()
    val links by app.linkStates.collectAsState()
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) {
            delay(1_000)
            value = SystemClock.elapsedRealtime()
        }
    }
    paired.filter { it.agentAlerts }.forEach { device ->
        SectionLabel("agents on ${device.name}")
        val list = lists[device.id]
        val connected = links[device.id] is LinkState.Connected
        if (!connected) Dot("not connected", Amber, if (list == null) null else "last known")
        when {
            list == null -> if (connected) Text("Waiting for ${device.name}.", color = Dim, style = MaterialTheme.typography.bodyMedium)
            list.agents.isEmpty() -> Text("No agents running.", color = Dim, style = MaterialTheme.typography.bodyMedium)
            else -> Rows(byUrgency(list.agents)) { AgentRow(it, timeInState(it, now - list.at)) }
        }
    }
}

@Composable
private fun AgentRow(agent: AgentStatus, time: String?) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(agent.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (agent.project.isNotEmpty()) {
                Text(agent.project, color = Dim, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val color = when (agent.state) {
            AgentState.AGENT_STATE_BLOCKED -> Amber
            AgentState.AGENT_STATE_WORKING, AgentState.AGENT_STATE_DONE -> Mint
            else -> Dim
        }
        Dot(stateWord(agent.state), color, time)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentAlertSettings(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    val settings by app.agentAlerts.settings.collectAsState()
    val lists by app.agentAlerts.agents.collectAsState()

    // Android 13 asks once more here, where the reason is plain, if it was refused at the start.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val on = paired.any { it.agentAlerts }
    LaunchedEffect(on) {
        if (on && Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    SectionLabel("alert me when an agent")
    Rows(listOf(true, false)) { blocked ->
        if (blocked) ToggleRow("Is blocked", null, settings.blocked) { app.agentAlerts.set(settings.copy(blocked = it)) }
        else ToggleRow("Finishes", null, settings.finished) { app.agentAlerts.set(settings.copy(finished = it)) }
    }
    if (settings.finished) {
        SectionLabel("after a run of at least")
        val choices = listOf(0L, 60L, 300L, 900L)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            choices.forEachIndexed { i, seconds ->
                SegmentedButton(
                    selected = settings.minRunSeconds == seconds,
                    onClick = { app.agentAlerts.set(settings.copy(minRunSeconds = seconds)) },
                    shape = SegmentedButtonDefaults.itemShape(i, choices.size, MaterialTheme.shapes.small),
                ) { Text(if (seconds == 0L) "any" else span(seconds), maxLines = 1) }
            }
        }
    }
    val projects = (lists.values.flatMap { list -> list.agents.map { it.project } } + settings.muted).filter { it.isNotEmpty() }.toSortedSet()
    if (projects.isNotEmpty()) {
        SectionLabel("muted projects")
        Rows(projects.toList()) { project ->
            ToggleRow(project, null, project in settings.muted) { mute ->
                app.agentAlerts.set(settings.copy(muted = if (mute) settings.muted + project else settings.muted - project))
            }
        }
    }

    SectionLabel("android")
    // Read again while the screen is open: the user may come back from the settings.
    val (allowed, unrestricted) = produceState(true to true) {
        while (true) {
            value = app.getSystemService(NotificationManager::class.java).areNotificationsEnabled() to
                app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName)
            delay(1_000)
        }
    }.value
    Rows(listOf(true, false)) { notifications ->
        if (notifications) {
            NavRow("Notifications", if (allowed) "Sound, vibration, Do Not Disturb" else "Off: no alert can show") {
                app.open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
            }
        } else {
            NavRow("Battery", if (unrestricted) "Unrestricted" else "Set to Unrestricted, or alerts can be late") {
                app.open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.packageName, null)))
            }
        }
    }
}

private fun Context.open(intent: Intent) = startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
