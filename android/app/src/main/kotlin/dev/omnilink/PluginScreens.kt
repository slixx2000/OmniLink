package dev.omnilink

import android.app.Activity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.text.selection.SelectionContainer
import android.content.pm.PackageManager
import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.omnilink.ui.Amber
import dev.omnilink.ui.Card
import dev.omnilink.ui.Chevron
import dev.omnilink.ui.Coral
import dev.omnilink.ui.Cream
import dev.omnilink.ui.Dim
import dev.omnilink.ui.HelpLabel
import dev.omnilink.ui.Dot
import dev.omnilink.ui.Field
import dev.omnilink.ui.Line
import dev.omnilink.ui.Mark
import dev.omnilink.ui.Meter
import dev.omnilink.ui.Mint
import dev.omnilink.ui.NavRow
import dev.omnilink.ui.Page
import dev.omnilink.ui.PluginIcon
import dev.omnilink.ui.Rows
import dev.omnilink.ui.SectionLabel
import dev.omnilink.ui.ToggleRow
import dev.omnilink.ui.TopBar
import dev.omnilink.net.LinkState
import dev.omnilink.protocol.v1.Agent
import dev.omnilink.protocol.v1.MediaAction
import dev.omnilink.protocol.v1.RemoteInputState
import android.text.format.DateUtils
import java.text.DateFormat
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The built-in features, presented as plugins. Only the UI groups them this way;
 * each is still statically wired (see CLAUDE.md). File transfer, link sharing, find my
 * phone and battery have no switch: pairing is their permission.
 */
enum class Plugin(val key: String, @DrawableRes val icon: Int, val title: String, val blurb: String, val switchable: Boolean) {
    CLIPBOARD("clipboard", R.drawable.ic_clipboard_sync, "Clipboard sync", "Copy on one device, paste on the other.", true),
    NOTIFICATIONS("notifications", R.drawable.ic_notifications, "Phone notifications", "This phone's notifications on the computer, with replies.", true),
    MEDIA("media", R.drawable.ic_media_control, "Media control", "Play, pause and skip the computer's music from this phone.", true),
    CALLS("calls", R.drawable.ic_pause_for_calls, "Pause media during calls", "The computer's music pauses while this phone rings or is in a call.", true),
    SMS("sms", R.drawable.ic_sms, "SMS", "Text from the computer through this phone.", true),
    AGENTS("agents", R.drawable.ic_agent_usage, "AI agents", "Your AI coding agents' usage on the computer, and tasks for them from this phone.", true),
    ALERTS("alerts", R.drawable.ic_agent_alerts, "Agent alerts", "Know when a coding agent on the computer is blocked or finished.", true),
    COMPUTER("computer", R.drawable.ic_computers, "Computer status", "The computer's battery and whether it is locked, here and on a widget.", true),
    WALLPAPER("wallpaper", R.drawable.ic_wallpaper, "Wallpaper", "The computer's wallpaper on this phone, moving if it moves there.", true),
    PHOTOS("photos", R.drawable.ic_photos, "Photos", "Photos you take go to the computer, which can also browse them.", true),
    FILES("files", R.drawable.ic_files, "File transfer", "Send files either way, screenshots included.", false),
    LINKS("links", R.drawable.ic_links, "Link sharing", "Open links on the other device.", false),
    FIND("find", R.drawable.ic_find_phone, "Find my phone", "The computer makes this phone ring.", false),
    CAMERA("camera", R.drawable.ic_webcam, "Webcam", "This phone as the computer's camera.", false),
    SCREEN("screen", R.drawable.ic_screen_mirror, "Screen mirroring", "This phone's screen in a window on the computer.", false),
    MICROPHONE("microphone", R.drawable.ic_microphone, "Microphone", "This phone as the computer's microphone.", false),
    INPUT("input", R.drawable.ic_touchpad, "Remote input", "This phone as the computer's touchpad, presentation remote or workspace map.", false),
    BATTERY("battery", R.drawable.ic_battery, "Battery", "This phone's battery level on the computer.", false);

    fun enabled(device: PairedDevice) = when (this) {
        CLIPBOARD -> device.clipboardSync
        NOTIFICATIONS -> device.notificationSync
        MEDIA -> device.mediaControl
        CALLS -> device.pauseForCalls
        AGENTS -> device.agentUsage
        ALERTS -> device.agentAlerts
        COMPUTER -> device.computerStatus
        WALLPAPER -> device.wallpaper
        PHOTOS -> device.sendPhotos
        SMS -> device.sendSms
        FILES, LINKS, FIND, BATTERY, MICROPHONE, CAMERA, SCREEN -> true
        // The computer allows it, not the phone: see forDevice.
        INPUT -> false
    }

    fun set(app: OmniLinkApp, device: PairedDevice, on: Boolean) = when (this) {
        CLIPBOARD -> app.setClipboardSync(device.id, on)
        NOTIFICATIONS -> app.setNotificationSync(device.id, on)
        MEDIA -> app.setMediaControl(device.id, on)
        CALLS -> app.setPauseForCalls(device.id, on)
        AGENTS -> app.setAgentUsage(device.id, on)
        ALERTS -> app.setAgentAlerts(device.id, on)
        COMPUTER -> app.setComputerStatus(device.id, on)
        WALLPAPER -> app.setWallpaper(device.id, on)
        PHOTOS -> app.setSendPhotos(device.id, on)
        SMS -> app.setSendSms(device.id, on)
        FILES, LINKS, FIND, BATTERY, INPUT, MICROPHONE, CAMERA, SCREEN -> Unit
    }

    /** One computer's status word and its colour, as the detail screen shows it. */
    fun forDevice(device: PairedDevice, access: Boolean, remoteAllowed: Boolean = false) = when {
        this == INPUT -> if (remoteAllowed) "allowed" to Mint else "not allowed" to Dim
        this == MICROPHONE || this == CAMERA || this == SCREEN -> "starts from this phone" to Dim
        // Dim: not a choice, so it should not draw the eye like a switch the user turned on.
        !switchable -> "always on" to Dim
        this == CALLS && !Calls.supported -> "needs Android 12" to Dim
        !enabled(device) -> "off" to Dim
        this == NOTIFICATIONS && !access -> "no access" to Amber
        else -> "on" to Mint
    }
}

// ---- Plugins -----------------------------------------------------------------------------------

@Composable
fun PluginsScreen(app: OmniLinkApp, menu: @Composable () -> Unit, onOpen: (Plugin) -> Unit) {
    val paired by app.paired.collectAsState()
    val access by app.notifications.access.collectAsState()
    val remote by app.remoteInput.states.collectAsState()
    Page("Plugins", menu) {
        Rows(Plugin.entries) { plugin ->
            Row(
                Modifier.fillMaxWidth().clickable { onOpen(plugin) }.heightIn(min = 72.dp).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                PluginIcon(plugin.icon)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(plugin.title, style = MaterialTheme.typography.titleSmall)
                    Text(plugin.blurb, color = Dim, style = MaterialTheme.typography.bodySmall)
                    PluginStatus(plugin, paired, access, remote)
                }
                Chevron()
            }
        }
        Text(
            "Third-party plugins are planned once a sandboxed plugin model exists.",
            Modifier.padding(top = 8.dp),
            color = Dim,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
private fun PluginStatus(plugin: Plugin, paired: List<PairedDevice>, access: Boolean, remote: Map<String, RemoteInputState>) {
    val on = paired.count(plugin::enabled)
    val allowed = paired.count { remote[it.id]?.allowed == true }
    when {
        plugin == Plugin.INPUT && paired.isEmpty() -> Dot("no computer paired", Dim)
        plugin == Plugin.INPUT -> if (allowed == 0) Dot("allow it on the computer", Dim) else Dot("allowed by $allowed of ${paired.size}", Mint)
        plugin == Plugin.MICROPHONE || plugin == Plugin.CAMERA || plugin == Plugin.SCREEN -> Dot("starts from this phone", Dim)
        !plugin.switchable -> Dot("always on", Dim)
        plugin == Plugin.CALLS && !Calls.supported -> Dot("needs Android 12", Dim)
        paired.isEmpty() -> Dot("no computer paired", Dim)
        on == 0 -> Dot("off", Dim)
        plugin == Plugin.NOTIFICATIONS && !access -> Dot("needs notification access", Amber)
        else -> Dot("on for $on of ${paired.size}", Mint)
    }
}

@Composable
fun PluginScreen(
    app: OmniLinkApp,
    plugin: Plugin,
    back: @Composable () -> Unit,
    onExcluded: () -> Unit,
    /** A remote screen's route: "touchpad/<id>", "present/<id>", "workspaces/<id>" or "dictate/<id>". */
    onRemote: (route: String) -> Unit,
) {
    val paired by app.paired.collectAsState()
    val access by app.notifications.access.collectAsState()
    val remote by app.remoteInput.states.collectAsState()
    val excluded by app.notifications.excluded.collectAsState()
    // Photos need read access to the gallery: asked for when first turned on, for that computer.
    var photosFor by rememberSaveable { mutableStateOf<String?>(null) }
    var browseFor by rememberSaveable { mutableStateOf<String?>(null) }
    var shotsFor by rememberSaveable { mutableStateOf<String?>(null) }
    var photosAllowed by remember { mutableStateOf(app.photos.permitted()) }
    val askPhotos = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        photosAllowed = granted
        photosFor?.let { if (granted) app.setSendPhotos(it, true) }
        browseFor?.let { if (granted) app.setBrowsePhotos(it, true) }
        shotsFor?.let { if (granted) app.setScreenshotsToClipboard(it, true) }
        photosFor = null
        browseFor = null
        shotsFor = null
    }
    Page(plugin.title, back) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            PluginIcon(plugin.icon)
            Column {
                Text(plugin.blurb, style = MaterialTheme.typography.bodyMedium)
                PluginStatus(plugin, paired, access, remote)
            }
        }

        if (plugin == Plugin.ALERTS) AgentList(app)

        if (plugin.switchable) {
            SectionLabel("computers")
            if (paired.isEmpty()) {
                Text("Pair a computer first.", color = Dim, style = MaterialTheme.typography.bodyMedium)
            } else {
                // Calls are detected through a listener Android 12 added (see Calls.start).
                val usable = plugin != Plugin.CALLS || Calls.supported
                // SMS: Android's permission first, asked for when the first computer is allowed.
                var asking by rememberSaveable { mutableStateOf<String?>(null) }
                val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                    asking?.let { id -> if (granted) app.setSendSms(id, true) }
                    asking = null
                }
                Rows(paired) { device ->
                    ToggleRow(device.name, null, plugin.enabled(device), usable) { on ->
                        if (plugin == Plugin.PHOTOS && on && !app.photos.permitted()) {
                            photosFor = device.id
                            askPhotos.launch(app.photos.permission)
                        } else if (plugin == Plugin.SMS && on && !app.sms.permitted()) {
                            asking = device.id
                            ask.launch(android.Manifest.permission.SEND_SMS)
                        } else {
                            plugin.set(app, device, on)
                        }
                    }
                }
            }
        }

        when (plugin) {
            Plugin.CLIPBOARD -> {
                SectionLabel("screenshots go to the clipboard")
                Rows(paired) { device ->
                    ToggleRow(device.name, null, device.screenshotsToClipboard) { on ->
                        if (on && !app.photos.permitted()) {
                            shotsFor = device.id
                            askPhotos.launch(app.photos.permission)
                        } else {
                            app.setScreenshotsToClipboard(device.id, on)
                        }
                    }
                }
                if (paired.any { it.screenshotsToClipboard } && !photosAllowed) {
                    Text("OmniLink cannot see your screenshots, so none are sent.", color = Amber, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { askPhotos.launch(app.photos.permission) }, shape = MaterialTheme.shapes.small) { Text("Allow access to photos") }
                }
                Explain(
                    "how it works",
                    "Text and images a computer copies land on this phone's clipboard. Android lets only the app in front " +
                        "read the clipboard, so the phone sends what you copied when you ask: Send clipboard on the home " +
                        "screen or on the OmniLink notification, the Send clipboard Quick Settings tile, or sharing to " +
                        "Send to computer. Screenshots need none of that: turn on a computer above (or the Screenshots to " +
                        "clipboard tile on the home screen) and each screenshot you take goes straight to its clipboard " +
                        "while it is connected, ready to paste. That one switch turns on clipboard sync too and asks " +
                        "for access to photos, which is how it sees new screenshots. Only one taken in the last two " +
                        "minutes goes, so reconnecting later does not fill the clipboard with old ones.",
                )
            }
            Plugin.NOTIFICATIONS -> {
                SectionLabel("notification access")
                AccessCard(app)
                Rows(listOf(Unit)) {
                    NavRow(
                        "Excluded apps",
                        when (excluded.size) { 0 -> "None: every app is forwarded"; 1 -> "1 app never forwarded"; else -> "${excluded.size} apps never forwarded" },
                        onClick = onExcluded,
                    )
                }
            }
            Plugin.MEDIA -> MediaSection(app)
            Plugin.CALLS -> Explain(
                "how it works",
                "While this phone rings or is in a call, phone or VoIP, each connected computer with this on pauses " +
                    "whatever is playing, and plays it again when the call ends if it is still paused (not if the " +
                    "connection dropped meanwhile). Calls are noticed from the phone's audio mode, so no phone " +
                    "permission is needed and nothing about the call is sent. Needs Android 12 or newer.",
            )
            Plugin.SMS -> Explain(
                "how it works",
                "A computer allowed here can send SMS from this phone: from its OmniLink app or with omnilinkd " +
                    "send-sms. They appear under Sent in your messages app, cost what your plan charges, and at " +
                    "most 5 go out in a minute. Incoming texts and calls reach the computer with Phone " +
                    "notifications, where you can reply to a text or answer or decline a call.",
            )
            Plugin.AGENTS -> AgentsSection(app)
            Plugin.ALERTS -> {
                AgentAlertSettings(app)
                Explain(
                    "how it works",
                    "The computer watches the agents running in Herdr and sends their name, project, state and how long: " +
                        "never what they write or run. A state counts once it has lasted 3 seconds. Finished means the " +
                        "agent stopped, not that it succeeded. This phone can only look: answer the agent at the computer.",
                )
            }
            Plugin.COMPUTER -> ComputerSection(app)
            Plugin.WALLPAPER -> {
                WallpaperSection(app)
                Explain(
                    "how it works",
                    "The computer sends its current wallpaper over Wi-Fi, the moving version if its theme has one, and the " +
                        "new one when you change it there. It shows behind this app, and on the home and lock screen if " +
                        "you set it as this phone's wallpaper. It holds still in battery saver, with animations turned " +
                        "off, and stops while it is not on screen. Turning this off deletes it from this phone.",
                )
            }
            Plugin.PHOTOS -> {
                SectionLabel("can browse your photos")
                Rows(paired) { device ->
                    ToggleRow(device.name, null, device.browsePhotos) { on ->
                        if (on && !app.photos.permitted()) {
                            browseFor = device.id
                            askPhotos.launch(app.photos.permission)
                        } else {
                            app.setBrowsePhotos(device.id, on)
                        }
                    }
                }
                if (paired.any { it.sendPhotos || it.browsePhotos } && !photosAllowed) {
                    Text("OmniLink cannot see your photos, so none are sent.", color = Amber, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { askPhotos.launch(app.photos.permission) }, shape = MaterialTheme.shapes.small) { Text("Allow access to photos") }
                }
                Explain(
                    "how it works",
                    "Each photo your camera saves (in DCIM/Camera) goes to the computers turned on at the top, into the " +
                        "OmniLink folder in their Pictures. Photos taken while a computer is away go when it next " +
                        "connects. Only photos taken after you turn it on are sent; screenshots, downloads and other " +
                        "apps' pictures stay here. It needs access to all photos: with only some selected, new ones " +
                        "stay hidden from it. A computer allowed to browse sees all your " +
                        "pictures, newest first as small previews, in its OmniLink app, and fetches the ones you pick " +
                        "into the same folder.",
                )
            }
            Plugin.FILES -> FilesSection(app)
            Plugin.LINKS -> Explain(
                "always on",
                "Pairing is the permission, so there is no per-computer switch; unpair a computer to stop it. A link " +
                    "from a computer arrives as a notification that opens it when tapped. To send one, share a link " +
                    "to Open on computer.",
            )
            Plugin.FIND -> FindSection(app)
            Plugin.MICROPHONE -> CaptureSection(
                app, app.microphone, "microphone",
                "While it is on, apps on that computer can pick this phone as a microphone (\"<phone> (OmniLink)\"), and " +
                    "the computer shows that it is on. It records only while you keep it on here; stop it here or on its " +
                    "notification. The phone's own echo and noise cancelling applies, as in a call.",
            )
            Plugin.CAMERA -> {
                val front by app.camera.front.collectAsState()
                val streaming by app.camera.streaming.collectAsState()
                Rows(listOf(Unit)) { ToggleRow("Front camera", "The one on the screen's side; off is the back camera.", front, streaming == null) { app.camera.front.value = it } }
                CaptureSection(
                    app, app.camera, "camera",
                    "While it is on, apps on that computer can pick \"OmniLink\" as a camera, and the computer shows " +
                        "that it is on. The picture stands the way you hold the phone when you start it: upright " +
                        "gives portrait, sideways gives landscape (1280×720, 30 frames a second). The computer " +
                        "needs the v4l2loopback module set up once (see the README).",
                )
            }
            Plugin.SCREEN -> CaptureSection(
                app, app.screen, "screen",
                "While it is on, that computer shows everything on this screen in a window, as it happens, notifications " +
                    "included. Android asks each time and shows that it is casting; stop it here, on its notification, " +
                    "from Android's casting indicator, or by closing the window on the computer. The computer only " +
                    "watches: it cannot touch the phone. The picture keeps the shape the phone had when it started.",
            )
            Plugin.INPUT -> InputSection(app, onRemote)
            Plugin.BATTERY -> Explain(
                "always on",
                "Every connected computer sees this phone's battery level and whether it is charging, for example in " +
                    "its top bar. It is sent when a connection starts and whenever the level changes. Pairing is the " +
                    "permission, so there is no per-computer switch.",
            )
        }
    }
}

/** What each computer with media control on is playing, with its controls. */
@Composable
private fun MediaSection(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    val states by app.media.states.collectAsState()
    val playing = paired.mapNotNull { device -> states[device.id]?.takeIf { it.active }?.let { device to it } }
    SectionLabel("now playing")
    if (playing.isEmpty()) {
        Text("Nothing is playing on a connected computer with media control on.", color = Dim, style = MaterialTheme.typography.bodyMedium)
    }
    playing.forEach { (device, state) ->
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(state.title.ifBlank { state.player }, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                listOf(state.artist, state.album).filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.let {
                    Text(it.joinToString(" — "), color = Dim, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text(listOf(state.player, device.name).filter { it.isNotBlank() }.joinToString(" on "), color = Dim, style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val toggle = playPause(state)
                    listOf(
                        MediaAction.MEDIA_ACTION_PREVIOUS to "prev",
                        toggle to if (toggle == MediaAction.MEDIA_ACTION_PAUSE) "pause" else "play",
                        MediaAction.MEDIA_ACTION_NEXT to "next",
                    ).forEach { (action, label) ->
                        OutlinedButton(
                            onClick = { app.media.command(device.id, action) },
                            enabled = allowed(state, action),
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.small,
                            border = BorderStroke(1.dp, Line),
                        ) { Text(label, maxLines = 1) }
                    }
                }
            }
        }
    }
    Explain(
        "how it works",
        "With media control on, a computer shows its current player here and as a media notification, so its " +
            "controls are also in the notification shade and on the lock screen. Nothing plays on this phone.",
    )
}

/** Each computer's battery and lock state, for those with this on. */
@Composable
private fun ComputerSection(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    val readings by app.computer.readings.collectAsState()
    paired.filter { it.computerStatus }.forEach { device ->
        SectionLabel(device.name)
        Text(
            readings[device.id]?.let { computerSummary(it.status) } ?: "Waiting for ${device.name} to send its status.",
            color = Dim,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    Explain(
        "how it works",
        "With this on, a computer sends its battery level, whether it is charging and whether its screen is locked, " +
            "within a few seconds of a change. The last state stays here and on the home-screen widget while the " +
            "computer is away; turning this off forgets it.",
    )
}

/** Each computer's agents with this on: a meter per limit, balance, today's totals, how fresh it is. */
@Composable
private fun AgentsSection(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    val usage by app.agents.usage.collectAsState()
    val tongue by app.tongueMeters.collectAsState()
    // Relative times ("updated 5 min ago", "resets in 2h") move on while the screen is open.
    val now by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    paired.filter { it.agentUsage || it.id in usage }.forEach { device ->
        val received = usage[device.id]
        SectionLabel(device.name)
        when {
            received == null -> Text("Waiting for ${device.name} to send its agents' usage.", color = Dim, style = MaterialTheme.typography.bodyMedium)
            received.usage.agentsCount == 0 -> Text("${device.name} has no agent usage to show.", color = Dim, style = MaterialTheme.typography.bodyMedium)
        }
        received?.usage?.agentsList?.forEach { agent -> AgentCard(agent, received.at / 1000, now, tongue) }
    }
    AgentTaskSection(app)
    Explain(
        "how it works",
        "With usage on, a computer sends what it knows about your AI coding agents: how much of each usage limit " +
            "is used and when it resets, prepaid balances, and today's prompts and tokens. Numbers and names only, " +
            "never prompts, code or account details. Pace compares the share used with the share of the window gone " +
            "by. The last numbers stay here and on the home-screen widget while the computer is away; turning this " +
            "off forgets them.\n\n" +
            "A task opens in a terminal window on the computer with its default agent, exactly as if the prompt " +
            "were typed there: the agent's own permission settings apply (Omarchy starts Claude Code in auto mode, " +
            "which runs what it judges safe without asking). The computer decides: turn on Allow agent tasks for this " +
            "phone there; it is off by default and never allowed while the computer is locked, so this phone has no " +
            "switch for it. Each task waits for someone at the computer to choose Run. Sharing text to Ask agent on computer starts it on the first connected computer that " +
            "allows it. You get a notification when the task's window closes.",
    )
}

/** Per computer: whether it takes agent tasks, a prompt to start one, and the tasks this phone started there. */
@Composable
private fun AgentTaskSection(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    if (paired.isEmpty()) return
    SectionLabel("start a task")
    paired.forEach { device -> AgentTaskCard(app, device) }
}

/**
 * One computer's prompt, start button and the tasks this phone started there. With [focus] (the Ask agent
 * quick action's page) the prompt takes the focus, so the keyboard is up at once.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentTaskCard(app: OmniLinkApp, device: PairedDevice, focus: Boolean = false) {
    val links by app.linkStates.collectAsState()
    val states by app.agentTasks.states.collectAsState()
    val tasks by app.agentTasks.book.tasks.collectAsState()
    run {
        val state = states[device.id]
        val status = taskStatus(state, links[device.id] is LinkState.Connected, device.name)
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(device.name, style = MaterialTheme.typography.titleSmall)
                if (state?.allowed == true && links[device.id] is LinkState.Connected) {
                    Dot("allowed", Mint)
                    var prompt by rememberSaveable(device.id) { mutableStateOf("") }
                    val focused = remember { FocusRequester() }
                    if (focus) LaunchedEffect(Unit) { focused.requestFocus() }
                    // Feature 4.14: the computer's reply agent answers here, with the AI chosen below.
                    val replies = state.replies
                    var reply by rememberSaveable(device.id) { mutableStateOf(true) }
                    val choices = state.replyAgentsList
                    var agent by rememberSaveable(device.id) { mutableStateOf("") }
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        modifier = Modifier.fillMaxWidth().focusRequester(focused),
                        placeholder = { Text(if (replies && reply) "Ask, e.g. bring me the latest invoice…" else "Ask the agent…") },
                        minLines = 3,
                        maxLines = 8,
                    )
                    AskByVoice { heard -> prompt = if (prompt.isBlank()) heard else prompt.trimEnd() + " " + heard }
                    if (replies) {
                        Row(
                            Modifier.fillMaxWidth().toggleable(value = reply, onValueChange = { reply = it }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = reply, onCheckedChange = null)
                            Text("Answer on this phone", style = MaterialTheme.typography.bodyMedium)
                        }
                        if (reply && choices.size > 1) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                choices.forEachIndexed { i, name ->
                                    val picked = agent == name || (agent.isEmpty() && i == 0)
                                    if (picked) {
                                        Button(onClick = { agent = name }, shape = MaterialTheme.shapes.small) { Text(name) }
                                    } else {
                                        OutlinedButton(onClick = { agent = name }, shape = MaterialTheme.shapes.small) { Text(name) }
                                    }
                                }
                            }
                        }
                    }
                    val asReply = replies && reply
                    Button(
                        onClick = {
                            app.agentTasks.start(device.id, prompt, asReply, if (asReply && agent in choices) agent else "")
                            prompt = ""
                        },
                        enabled = validPrompt(normalizePrompt(prompt)),
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(if (asReply) "ask ${device.name}" else "start on ${device.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    Text(status, color = Dim, style = MaterialTheme.typography.bodySmall)
                }
                tasks.filter { it.deviceId == device.id }.forEach { task ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(task.excerpt, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val color = when (task.status) {
                            TaskStatus.STARTING, TaskStatus.LOST -> Amber
                            TaskStatus.RUNNING, TaskStatus.DONE -> Mint
                            TaskStatus.FAILED, TaskStatus.REFUSED -> Coral
                        }
                        Dot(taskLine(task), color, DateUtils.formatSameDayTime(task.startedAt, System.currentTimeMillis(), DateFormat.SHORT, DateFormat.SHORT).toString())
                        if (task.reply && task.output.isNotBlank()) {
                            SelectionContainer {
                                Text(
                                    task.output.trim(),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentCard(agent: Agent, receivedAt: Long, now: Long, tongue: Boolean) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(agent.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (agent.tier.isNotBlank()) Text(agent.tier, color = Dim, style = MaterialTheme.typography.labelMedium)
            }
            agent.limitsList.forEach { limit ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row {
                        Text(limit.label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${percent(limit.used)}%", style = MaterialTheme.typography.labelMedium)
                    }
                    Meter(limit.used, tongue, low = limit.used >= 0.9f)
                    listOfNotNull(resetsIn(limit.resetsAt, now), pace(limit, now)?.label).takeIf { it.isNotEmpty() }?.let {
                        Text(it.joinToString(" · "), color = Dim, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            if (agent.hasBalance()) Field("balance", balanceText(agent.balance))
            if (agent.todayPrompts > 0 || agent.todayTokens > 0) {
                Field("today", "${agent.todayPrompts} prompts · ${compact(agent.todayTokens)} tokens")
            }
            val updated = updatedAgo(agent.updatedAt.takeIf { it > 0 } ?: receivedAt, now)
            if (agent.stale) Dot("stale", Amber, "last known numbers, $updated") else Text(updated, color = Dim, style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** Each computer: whether it allows remote input, and the way to its touchpad, presentation remote, workspace map and dictation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InputSection(app: OmniLinkApp, onRemote: (route: String) -> Unit) {
    val paired by app.paired.collectAsState()
    SectionLabel("computers")
    if (paired.isEmpty()) Text("Pair a computer first.", color = Dim, style = MaterialTheme.typography.bodyMedium)
    paired.forEach { device ->
        val why = inputBlocked(app, device.id)
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(device.name, style = MaterialTheme.typography.titleSmall)
                if (why == null) Dot("allowed", Mint) else Text(why, color = Dim, style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), maxItemsInEachRow = 2) {
                    listOf("touchpad" to "touchpad", "present" to "presentation", "workspaces" to "workspaces", "dictate" to "dictate").forEach { (screen, label) ->
                        OutlinedButton(
                            onClick = { onRemote("$screen/${device.id}") },
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.small,
                            border = BorderStroke(1.dp, Line),
                        ) { Text(label, maxLines = 1) }
                    }
                }
            }
        }
    }
    Explain(
        "how it works",
        "The computer decides: turn on Allow remote input for this phone there; it is off by default and never " +
            "allowed while the computer is locked, so this phone has no switch. Touchpad: one finger moves the " +
            "pointer, a tap clicks, a two-finger tap right-clicks, two fingers scroll, and double-tap, hold and move " +
            "drags. Presentation: next and previous slide, start and end the show; while it is open the volume " +
            "keys turn slides (down = next). Workspaces: the computer's workspaces and " +
            "windows, live; tap a window to focus it, hold one for more, or hold and drag it onto another workspace " +
            "(move) or window (swap). Window titles are only sent while that screen is open. Dictate: speak, and the " +
            "words are typed where the computer's cursor is; the phone's on-device recognizer hears them, so your " +
            "voice never leaves the phone. All but workspaces keep the screen on.",
    )
}

/** How it works, and Stop while it rings (also the way to stop it when notifications are not allowed). */
@Composable
private fun FindSection(app: OmniLinkApp) {
    val ringing by app.find.ringingFor.collectAsState()
    if (ringing != null) {
        Button(onClick = app.find::stop, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small) { Text("Stop ringing") }
    }
    Explain(
        "always on",
        "A paired computer can make this phone ring to help you find it: the alarm sound at full volume, even on " +
            "silent and, when Do Not Disturb lets alarms through, in Do Not Disturb, with vibration. It rings for " +
            "two minutes or until you tap Stop on its notification; the computer can stop it too. Your alarm volume " +
            "is put back afterwards. Pairing is the permission, so there is no per-computer switch.",
    )
}

/** Start or stop a capture ([what]) for one connected computer at a time. */
@Composable
private fun CaptureSection(app: OmniLinkApp, capture: Capture, what: String, explanation: String) {
    val paired by app.paired.collectAsState()
    val states by app.linkStates.collectAsState()
    val streaming by capture.streaming.collectAsState()
    val error by capture.error.collectAsState()
    var asking by rememberSaveable { mutableStateOf<String?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        asking?.let { if (granted) capture.start(it) }
        asking = null
    }
    // The screen: Android's own dialog, every time.
    val share = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val device = asking
        asking = null
        if (device != null && result.resultCode == Activity.RESULT_OK && result.data != null) {
            app.screen.consent = result.data
            capture.start(device)
        }
    }
    SectionLabel("computers")
    if (paired.isEmpty()) Text("Pair a computer first.", color = Dim, style = MaterialTheme.typography.bodyMedium)
    Rows(paired) { device ->
        val connected = states[device.id] is LinkState.Connected
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(device.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    when { streaming == device.id -> "● $what on"; connected -> "connected"; else -> "not connected" },
                    color = if (streaming == device.id) Mint else Dim,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            if (streaming == device.id) {
                Button(onClick = capture::stop, shape = MaterialTheme.shapes.small) { Text("Stop") }
            } else {
                OutlinedButton(
                    onClick = {
                        when {
                            capture is Screen -> { asking = device.id; share.launch(capture.consentIntent()) }
                            capture.permitted() -> capture.start(device.id)
                            else -> { asking = device.id; ask.launch(capture.permission!!) }
                        }
                    },
                    enabled = connected && streaming == null,
                    shape = MaterialTheme.shapes.small,
                ) { Text(if (capture is Screen) "Share" else "Use") }
            }
        }
    }
    error?.let { Text(it, color = Coral, style = MaterialTheme.typography.bodySmall) }
    Explain("how it works", explanation)
}

/** Send, where received files go, and what is moving now. */
@Composable
private fun FilesSection(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    val states by app.linkStates.collectAsState()
    val context = LocalContext.current
    val connected = paired.filter { states[it.id] is LinkState.Connected }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) thread { app.files.send(uris, app.files.connected()) }
    }

    TransferList(app)
    SectionLabel("send")
    Button(
        onClick = { pick.launch(arrayOf("*/*")) },
        enabled = connected.isNotEmpty(),
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
    ) { Text("Send a file") }
    Text(
        if (connected.isEmpty()) "No computer is connected."
        else "Goes to ${connected.joinToString { it.name }}. Any app's share menu works too: pick Send to computer.",
        color = Dim,
        style = MaterialTheme.typography.bodySmall,
    )

    SectionLabel("received files")
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Field("folder", RECEIVED_FOLDER)
            Text(
                "Files from a paired computer, such as a screenshot it sends, are saved here without asking. " +
                    "Pairing is the permission; unpair a computer to stop it.",
                color = Dim,
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(
                onClick = { app.files.openFolder(context) },
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, Line),
            ) { Text("Open folder") }
        }
    }
}

/** Transfers in progress, with progress and a way to cancel; nothing when there are none. */
@Composable
fun TransferList(app: OmniLinkApp) {
    val active by app.files.active.collectAsState()
    val tongue by app.tongueMeters.collectAsState()
    if (active.isEmpty()) return
    SectionLabel("transfers")
    Rows(active.values.toList()) { shown ->
        val p = shown.progress
        val measured = p.size > 0 || p.bytes > 0 || p.incoming
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (p.incoming) "↓" else "↑", Modifier.padding(end = 12.dp).clearAndSetSemantics {}, color = Cream, style = MaterialTheme.typography.titleMedium)
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        (if (p.incoming) "from " else "to ") + shown.computer + " · " + (if (measured) progressText(context = LocalContext.current, p) else "preparing…"),
                        color = Dim,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(onClick = { app.files.cancel(shown.deviceId, p.transferId) }) { Text("cancel") }
            }
            Meter(if (measured) permille(p) / 1000f else null, tongue)
        }
    }
}

@Composable
private fun Explain(label: String, text: String) {
    if (label == "how it works") HelpLabel() else SectionLabel(label)
    Text(text, color = Dim, style = MaterialTheme.typography.bodyMedium)
}

/** Whether Android lets OmniLink read notifications, with the way to grant it. */
@Composable
fun AccessCard(app: OmniLinkApp) {
    val access by app.notifications.access.collectAsState()
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (access) {
                Dot("granted", Mint)
                Text("Android lets OmniLink read notifications to forward them.", color = Dim, style = MaterialTheme.typography.bodySmall)
            } else {
                Dot("not granted", Amber)
                Text("Notification access is off, so no notifications reach your computers.", color = Dim, style = MaterialTheme.typography.bodySmall)
                Button(
                    onClick = {
                        app.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    },
                    shape = MaterialTheme.shapes.small,
                ) { Text("Allow notification access") }
            }
        }
    }
}

// ---- Excluded apps -----------------------------------------------------------------------------

/** Apps that posted notifications recently, plus those already excluded; a checked app is never forwarded. */
@Composable
fun ExcludedScreen(notifications: Notifications, back: @Composable () -> Unit) {
    val recent by notifications.recent.collectAsState()
    val excluded by notifications.excluded.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    val apps = (recent + excluded).map { it to notifications.label(it) }.sortedBy { it.second.lowercase() }
    val shown = apps.filter { (pkg, label) -> label.contains(query.trim(), ignoreCase = true) || pkg.contains(query.trim(), ignoreCase = true) }

    Column(Modifier.fillMaxSize()) {
        TopBar("Excluded apps", back)
        LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            item {
                Text(
                    "Checked apps never send notifications to any computer. Apps appear here once they post one.",
                    color = Dim,
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                    placeholder = { Text("Search apps") },
                    leadingIcon = { Text(">", color = Mint, style = MaterialTheme.typography.labelLarge) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                )
                if (shown.isEmpty()) {
                    Text(
                        if (apps.isEmpty()) "No app has posted a notification yet." else "No app matches \"${query.trim()}\".",
                        color = Dim,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            items(shown, key = { it.first }) { (packageName, label) ->
                val checked = packageName in excluded
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(checked, role = Role.Checkbox) { notifications.setExcluded(packageName, it) }
                        .heightIn(min = 56.dp)
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(packageName, color = Dim, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Checkbox(checked, onCheckedChange = null)
                }
            }
        }
    }
}

// ---- Settings and About ------------------------------------------------------------------------

@Composable
fun SettingsScreen(app: OmniLinkApp, menu: @Composable () -> Unit, onPhotoTheme: (deviceId: String) -> Unit) {
    // The key store is slow on first use, so the id is read off the main thread.
    val id by produceState<String?>(null) { value = withContext(Dispatchers.IO) { runCatching { app.deviceId }.getOrNull() } }
    val tongue by app.tongueMeters.collectAsState()
    val follow by app.followTheme.collectAsState()
    val paired by app.paired.collectAsState()
    val links by app.linkStates.collectAsState()
    // The theme photo goes to the first connected computer, else the first paired one.
    val themed = paired.firstOrNull { links[it.id] is LinkState.Connected } ?: paired.firstOrNull()
    Page("Settings", menu) {
        SectionLabel("notification access")
        AccessCard(app)
        SectionLabel("appearance")
        Rows(if (themed == null) listOf(0, 1) else listOf(0, 2, 1)) {
            if (it == 0) ToggleRow("Match the computer's theme", "Takes the colours of your computer's desktop theme, such as Omarchy's, and changes with it.", follow, onChange = app::setFollowTheme)
            else if (it == 2 && themed != null) NavRow("Make the computer's theme from a photo", "Its colours and wallpaper, from a photo you take or choose, on ${themed.name}.") { onPhotoTheme(themed.id) }
            else ToggleRow("Chameleon meters", "Draws progress and usage as the chameleon's tongue, here and in the widget.", tongue, onChange = app::setTongueMeters)
        }
        SectionLabel("this phone")
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Field("name", app.deviceName)
                Field("id", id?.let { it.take(16).chunked(4).joinToString(" ") + " …" } ?: "…")
            }
        }
        Text(
            "Computers know this phone by this name and id. The id is the fingerprint of its certificate.",
            color = Dim,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
fun AboutScreen(app: OmniLinkApp, version: String, menu: @Composable () -> Unit) {
    var showLicence by rememberSaveable { mutableStateOf(false) }
    val licence = remember { reflow(app.assets.open("licenses/JetBrainsMono-OFL.txt").bufferedReader().use { it.readText() }) }
    Page("About", menu) {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Mark(Modifier.size(width = 104.dp, height = 80.dp))
            Text("OmniLink", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            Text("One Connection. Infinite Possibilities.", color = Dim, style = MaterialTheme.typography.labelMedium)
            Text("v$version", color = Mint, style = MaterialTheme.typography.labelMedium)
        }
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Local-first: no account, no cloud. Phone and computer talk directly over your network.", style = MaterialTheme.typography.bodyMedium)
                Text("Open source under the MIT License.", color = Dim, style = MaterialTheme.typography.bodyMedium)
            }
        }
        SectionLabel("authors")
        Rows(AUTHORS) { (name, role) ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(name, style = MaterialTheme.typography.titleSmall)
                Text(role, color = Dim, style = MaterialTheme.typography.bodySmall)
            }
        }
        SectionLabel("credits")
        Text(
            "JetBrains Mono, by JetBrains, used under the SIL Open Font License 1.1.",
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = { showLicence = !showLicence }, contentPadding = PaddingValues(0.dp)) { Text(if (showLicence) "Hide licence" else "Show licence") }
        if (showLicence) {
            Card { Text(licence, Modifier.padding(16.dp), color = Dim, style = MaterialTheme.typography.labelSmall) }
        }
    }
}

/** The people behind OmniLink and what each did, as the About screen lists them. */
private val AUTHORS = listOf(
    "slixx2000" to "Maintainer and developer",
    "EMMD474" to "Developer",
    "nullcandyy" to "UI/UX design",
)

/**
 * Joins the hard-wrapped lines of each paragraph so the text wraps to the screen. An all-caps first line is a
 * heading and keeps its own line; the dashed rules around the title are dropped, as they would wrap on a phone.
 */
internal fun reflow(text: String) = text.trim().split(Regex("\n\\s*\n")).joinToString("\n\n") { paragraph ->
    val lines = paragraph.lines().map(String::trim).filterNot { it.matches(Regex("-+")) }
    val heading = lines.first().takeIf { lines.size > 1 && it == it.uppercase() }
    if (heading == null) lines.joinToString(" ") else heading + "\n" + lines.drop(1).joinToString(" ")
}


/**
 * A button that fills the agent prompt by voice (feature 4.14), with Android's on-device recognizer like dictation
 * (7.6): nothing said leaves the phone but the text. Tap to listen, tap again to stop. Hidden when the phone has no
 * on-device recognizer.
 */
@Composable
private fun AskByVoice(onHeard: (String) -> Unit) {
    val context = LocalContext.current
    val recognizer = remember { Recognizer(context.applicationContext) { text -> sanitize(text).trim().takeIf { it.isNotEmpty() }?.let(onHeard) } }
    DisposableEffect(recognizer) { onDispose { recognizer.destroy() } }
    if (recognizer.problem != null) return
    var blocked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        blocked = !granted
        if (granted) recognizer.start()
    }
    val listening = recognizer.heard.phase != Phase.IDLE
    OutlinedButton(
        onClick = {
            when {
                listening -> recognizer.stop()
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> recognizer.start()
                else -> ask.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            when {
                listening && recognizer.heard.partial.isNotBlank() -> recognizer.heard.partial
                listening -> "listening… tap to stop"
                blocked -> "microphone blocked: allow it in the app settings"
                else -> "speak instead"
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
