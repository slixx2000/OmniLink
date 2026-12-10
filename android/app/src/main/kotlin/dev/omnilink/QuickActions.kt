package dev.omnilink

import android.Manifest
import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.omnilink.net.LinkState
import dev.omnilink.ui.Cream
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Ink
import dev.omnilink.ui.Line
import dev.omnilink.ui.Mint
import dev.omnilink.ui.Panel
import dev.omnilink.ui.Paper
import dev.omnilink.ui.SectionLabel
import kotlin.concurrent.thread

// The home screen's quick actions, laid out by the user like Android's Quick Settings and iOS's Control Center:
// one page of tiles in four columns, each tile wide (two columns: icon, name, state) or compact (one: the icon).

enum class TileGroup(val label: String) { SEND("send"), CONTROL("control"), CAPTURE("capture"), SYNC("sync") }

/** Everything a tile can do. [toggle]s are settings, filled with the accent while on; the rest are actions. */
enum class QuickAction(val key: String, @DrawableRes val icon: Int, val title: String, val group: TileGroup, val toggle: Boolean = false) {
    SEND_CLIPBOARD("clipboard", R.drawable.ic_send_clipboard, "Send clipboard", TileGroup.SEND),
    SEND_FILE("file", R.drawable.ic_send_file, "Send file", TileGroup.SEND),
    TOUCHPAD("touchpad", R.drawable.ic_touchpad, "Touchpad", TileGroup.CONTROL),
    PRESENT("present", R.drawable.ic_presentation, "Presentation", TileGroup.CONTROL),
    AGENT("agent", R.drawable.ic_agent_tasks, "Ask agent", TileGroup.CONTROL),
    SCREEN("screen", R.drawable.ic_screen_mirror, "Mirror screen", TileGroup.CAPTURE, toggle = true),
    WEBCAM("webcam", R.drawable.ic_webcam, "Webcam", TileGroup.CAPTURE, toggle = true),
    MICROPHONE("microphone", R.drawable.ic_microphone, "Microphone", TileGroup.CAPTURE, toggle = true),
    NOTIFICATIONS("notifications", R.drawable.ic_notifications, "Notifications", TileGroup.SYNC, toggle = true),
    CLIPBOARD_SYNC("clipboard-sync", R.drawable.ic_clipboard_sync, "Clipboard sync", TileGroup.SYNC, toggle = true),
    MEDIA("media", R.drawable.ic_media_control, "Media control", TileGroup.SYNC, toggle = true),
    CALLS("calls", R.drawable.ic_pause_for_calls, "Pause for calls", TileGroup.SYNC, toggle = true),
    PHOTOS("photos", R.drawable.ic_photos, "Send photos", TileGroup.SYNC, toggle = true),
}

data class Tile(val action: QuickAction, val wide: Boolean = true)

/** The saved layout and the edits on it; pure, so [QuickActionsTest] runs it without Android. */
object Tiles {
    const val COLUMNS = 4

    val DEFAULT = listOf(
        Tile(QuickAction.SEND_CLIPBOARD), Tile(QuickAction.SEND_FILE),
        Tile(QuickAction.NOTIFICATIONS), Tile(QuickAction.CLIPBOARD_SYNC),
    )

    /** "clipboard:w,touchpad:c"; unknown or repeated keys are skipped (an older or newer app wrote them). */
    fun parse(saved: String?): List<Tile> {
        if (saved == null) return DEFAULT
        if (saved.isEmpty()) return emptyList()
        return saved.split(',').mapNotNull { item ->
            val action = QuickAction.entries.find { it.key == item.substringBefore(':') } ?: return@mapNotNull null
            Tile(action, item.substringAfter(':', "w") != "c")
        }.distinctBy { it.action }
    }

    fun format(tiles: List<Tile>) = tiles.joinToString(",") { it.action.key + if (it.wide) ":w" else ":c" }

    /** Rows of [columns], filled in order; a wide tile (two columns) that does not fit starts the next row. */
    fun rows(tiles: List<Tile>, columns: Int = COLUMNS): List<List<Tile>> {
        val rows = mutableListOf<MutableList<Tile>>()
        var used = columns
        for (tile in tiles) {
            val span = if (tile.wide) 2 else 1
            if (used + span > columns) {
                rows += mutableListOf<Tile>()
                used = 0
            }
            rows.last() += tile
            used += span
        }
        return rows
    }

    fun move(tiles: List<Tile>, from: Int, to: Int): List<Tile> =
        if (from !in tiles.indices || to !in tiles.indices) tiles
        else tiles.toMutableList().apply { add(to, removeAt(from)) }

    fun add(tiles: List<Tile>, action: QuickAction) =
        if (tiles.any { it.action == action }) tiles else tiles + Tile(action)

    fun remove(tiles: List<Tile>, action: QuickAction) = tiles.filter { it.action != action }

    fun resize(tiles: List<Tile>, action: QuickAction) = tiles.map { if (it.action == action) it.copy(wide = !it.wide) else it }
}

/** How a tile looks and what a tap does, for one computer. */
private data class TileState(val detail: String, val on: Boolean, val enabled: Boolean, val tap: () -> Unit)

/** The quick actions on Home: the chosen computer's tiles; long-press or "edit" opens [onEdit]. */
@Composable
fun QuickTiles(app: OmniLinkApp, paired: List<PairedDevice>, states: Map<String, LinkState>, device: PairedDevice, onEdit: () -> Unit, onRoute: (String) -> Unit) {
    val tiles by app.tiles.collectAsState()
    val state = tileStates(app, paired, states, device, onRoute)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { SectionLabel("quick actions") }
        TextButton(onClick = onEdit) { Text("edit", color = Dim, style = MaterialTheme.typography.labelMedium) }
    }
    if (tiles.isEmpty()) {
        OutlinedButton(onClick = onEdit, shape = MaterialTheme.shapes.small) { Text("Add quick actions") }
        return
    }
    TileGrid(tiles) { tile, width, modifier ->
        val s = state(tile.action)
        TileView(
            tile, s, width,
            modifier.combinedClickable(enabled = s.enabled, onLongClick = onEdit, onClick = s.tap),
        )
    }
}

/** Each action's look and tap for [device], with the launchers the taps need. */
@Composable
private fun tileStates(app: OmniLinkApp, paired: List<PairedDevice>, states: Map<String, LinkState>, device: PairedDevice, onRoute: (String) -> Unit): (QuickAction) -> TileState {
    val context = LocalContext.current
    val access by app.notifications.access.collectAsState()
    val remote by app.remoteInput.states.collectAsState()
    val agents by app.agentTasks.states.collectAsState()
    val screen by app.screen.streaming.collectAsState()
    val webcam by app.camera.streaming.collectAsState()
    val microphone by app.microphone.streaming.collectAsState()
    val connected = paired.filter { states[it.id] is LinkState.Connected }
    val reachable = states[device.id] is LinkState.Connected
    val id = device.id
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) thread { app.files.send(uris, listOf(id)) }
    }
    val share = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            app.screen.consent = result.data
            app.screen.start(id)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        when (waiting.takeIf { granted }) {
            QuickAction.WEBCAM.key -> app.camera.start(id)
            QuickAction.MICROPHONE.key -> app.microphone.start(id)
            QuickAction.PHOTOS.key -> app.setSendPhotos(id, true)
        }
        waiting = null
    }
    fun capture(capture: Capture, streaming: String?, key: String, start: () -> Unit) = TileState(
        detail = when { streaming == id -> "on"; !reachable -> "not connected"; streaming != null -> "in use"; else -> "off" },
        on = streaming == id,
        enabled = streaming == id || (reachable && streaming == null),
        tap = {
            when {
                streaming == id -> capture.stop()
                capture.permitted() -> start()
                else -> { waiting = key; permission.launch(capture.permission!!) }
            }
        },
    )
    fun setting(on: Boolean, set: (Boolean) -> Unit, detail: String = if (on) "on" else "off") = TileState(detail, on, true) { set(!on) }
    val targets = connected.filter { it.clipboardSync }
    return { action ->
        when (action) {
            QuickAction.SEND_CLIPBOARD -> TileState(
                when { connected.isEmpty() -> "not connected"; targets.isEmpty() -> "sync is off"; targets.size == 1 -> "to ${targets[0].name}"; else -> "to ${targets.size} computers" },
                on = false, enabled = targets.isNotEmpty(),
            ) { context.startActivity(SendClipboardActivity.intent(context)) }
            QuickAction.SEND_FILE -> TileState(if (reachable) "to ${device.name}" else "not connected", false, reachable) { pickFile.launch(arrayOf("*/*")) }
            QuickAction.TOUCHPAD, QuickAction.PRESENT -> {
                val allowed = remote[id]?.allowed == true
                TileState(
                    when { !reachable -> "not connected"; !allowed -> "not allowed"; else -> "on ${device.name}" }, false, reachable && allowed,
                ) { onRoute(if (action == QuickAction.PRESENT) "present/$id" else "touchpad/$id") }
            }
            QuickAction.AGENT -> {
                val allowed = agents[id]?.allowed == true
                TileState(when { !reachable -> "not connected"; !allowed -> "not allowed"; else -> "on ${device.name}" }, false, reachable && allowed) {
                    onRoute("plugin/${Plugin.AGENTS.key}")
                }
            }
            QuickAction.SCREEN -> capture(app.screen, screen, action.key) { share.launch(app.screen.consentIntent()) }
            QuickAction.WEBCAM -> capture(app.camera, webcam, action.key) { app.camera.start(id) }
            QuickAction.MICROPHONE -> capture(app.microphone, microphone, action.key) { app.microphone.start(id) }
            QuickAction.NOTIFICATIONS -> setting(device.notificationSync, { app.setNotificationSync(id, it) },
                if (device.notificationSync && !access) "no access" else if (device.notificationSync) "on" else "off")
            QuickAction.CLIPBOARD_SYNC -> setting(device.clipboardSync, { app.setClipboardSync(id, it) })
            QuickAction.MEDIA -> setting(device.mediaControl, { app.setMediaControl(id, it) })
            QuickAction.CALLS -> if (Calls.supported) setting(device.pauseForCalls, { app.setPauseForCalls(id, it) })
                else TileState("needs Android 12", false, false) {}
            QuickAction.PHOTOS -> setting(device.sendPhotos, { on ->
                if (on && !app.photos.permitted()) { waiting = action.key; permission.launch(app.photos.permission) }
                else app.setSendPhotos(id, on)
            })
        }
    }
}

/** Lays [tiles] out in rows of four columns; [tile] draws one at the given width. */
@Composable
private fun TileGrid(tiles: List<Tile>, tile: @Composable (Tile, Dp, Modifier) -> Unit) {
    // With a very large font a wide tile takes the whole row, so names break between words, not inside them.
    val columns = if (LocalDensity.current.fontScale >= 1.5f) 2 else Tiles.COLUMNS
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 10.dp
        val column = (maxWidth - gap * (columns - 1)) / columns
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            Tiles.rows(tiles, columns).forEach { row ->
                // As tall as the tallest tile, so a two-line name or a large font never cuts a row short.
                Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEach { t ->
                        val width = if (t.wide) column * 2 + gap else column
                        // A fixed minimum, not the column width: on a tablet that made tiles twice as tall as their content.
                        tile(t, width, Modifier.width(width).fillMaxHeight().heightIn(min = 80.dp))
                    }
                }
            }
        }
    }
}

/** One tile: filled with the accent while on, dimmed while unavailable. [modifier] carries size and clicks. */
@Composable
private fun TileView(tile: Tile, state: TileState?, width: Dp, modifier: Modifier, selected: Boolean = false) {
    val on = state?.on == true
    val enabled = state?.enabled != false
    val content = if (on) Ink else Paper
    val alpha = if (enabled) 1f else 0.4f
    Box(
        modifier
            .clip(MaterialTheme.shapes.large)
            .background(if (on) Mint else Panel)
            .then(if (selected) Modifier.border(2.dp, Cream, MaterialTheme.shapes.large) else Modifier)
            .clearAndSetSemantics {
                contentDescription = tile.action.title
                state?.let { stateDescription = it.detail }
                if (tile.action.toggle) role = Role.Switch else role = Role.Button
            },
        contentAlignment = if (tile.wide) Alignment.TopStart else Alignment.Center,
    ) {
        if (tile.wide) {
            // Icon above the name, as in Control Center: the name gets the tile's whole width.
            Column(Modifier.padding(12.dp).graphicsLayer { this.alpha = alpha }) {
                Icon(painterResource(tile.action.icon), null, Modifier.size(22.dp), tint = if (on) Ink else Cream)
                Spacer(Modifier.height(6.dp))
                Text(tile.action.title, color = content, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                state?.let {
                    Text(it.detail, color = if (on) Ink else Dim, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else {
            Icon(painterResource(tile.action.icon), null, Modifier.size(24.dp).graphicsLayer { this.alpha = alpha }, tint = if (on) Ink else Cream)
        }
    }
}

/**
 * Editing the quick actions: long-press a tile and drag it to move it; tap one to select it, then make it wide or
 * compact, or remove it; tap an action below to add it. Screen readers get the same as actions on each tile.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EditTiles(app: OmniLinkApp) {
    val tiles by app.tiles.collectAsState()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var dragging by remember { mutableStateOf<QuickAction?>(null) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val bounds = remember { mutableStateMapOf<QuickAction, Rect>() }
    val current by rememberUpdatedState(tiles)
    fun save(list: List<Tile>) = app.setTiles(list)

    SectionLabel("your quick actions")
    Text("Hold and drag to move. Tap one to resize or remove it.", color = Dim, style = MaterialTheme.typography.bodySmall)
    if (tiles.isEmpty()) Text("None yet: add some below.", color = Dim, style = MaterialTheme.typography.bodyMedium)
    TileGrid(tiles) { tile, width, modifier ->
        val action = tile.action
        val index = tiles.indexOf(tile)
        val moving = dragging == action
        TileView(
            tile, null, width,
            modifier
                .onGloballyPositioned { bounds[action] = it.boundsInRoot() }
                .zIndex(if (moving) 1f else 0f)
                .graphicsLayer {
                    if (moving) { translationX = offset.x; translationY = offset.y; scaleX = 1.05f; scaleY = 1.05f }
                }
                .pointerInput(action) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { dragging = action; offset = Offset.Zero; selected = null },
                        onDragEnd = { dragging = null; offset = Offset.Zero },
                        onDragCancel = { dragging = null; offset = Offset.Zero },
                    ) { change, amount ->
                        change.consume()
                        offset += amount
                        val from = bounds[action] ?: return@detectDragGesturesAfterLongPress
                        val point = from.center + offset
                        val over = bounds.entries.firstOrNull { it.key != action && it.value.contains(point) }?.key ?: return@detectDragGesturesAfterLongPress
                        val list = current
                        val to = list.indexOfFirst { it.action == over }
                        val at = list.indexOfFirst { it.action == action }
                        if (to < 0 || at < 0) return@detectDragGesturesAfterLongPress
                        save(Tiles.move(list, at, to))
                        // The tile now sits where [over] was: keep it under the finger.
                        bounds[over]?.let { offset -= it.topLeft - from.topLeft }
                    }
                }
                .combinedClickable { selected = if (selected == action.key) null else action.key }
                .clearAndSetSemantics {
                    contentDescription = action.title + if (tile.wide) ", wide" else ", compact"
                    customActions = listOfNotNull(
                        CustomAccessibilityAction("Move earlier") { save(Tiles.move(current, index, index - 1)); true }.takeIf { index > 0 },
                        CustomAccessibilityAction("Move later") { save(Tiles.move(current, index, index + 1)); true }.takeIf { index < tiles.size - 1 },
                        CustomAccessibilityAction(if (tile.wide) "Make compact" else "Make wide") { save(Tiles.resize(current, action)); true },
                        CustomAccessibilityAction("Remove") { save(Tiles.remove(current, action)); true },
                    )
                },
            selected = selected == action.key,
        )
    }
    tiles.find { it.action.key == selected }?.let { tile ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { save(Tiles.resize(tiles, tile.action)) }, shape = MaterialTheme.shapes.small) {
                Text(if (tile.wide) "Make compact" else "Make wide")
            }
            OutlinedButton(onClick = { save(Tiles.remove(tiles, tile.action)); selected = null }, shape = MaterialTheme.shapes.small) {
                Text("Remove")
            }
        }
    }

    val unused = QuickAction.entries.filter { a -> tiles.none { it.action == a } }
    TileGroup.entries.forEach { group ->
        val actions = unused.filter { it.group == group }
        if (actions.isEmpty()) return@forEach
        SectionLabel("add · ${group.label}")
        TileGrid(actions.map { Tile(it) }) { tile, width, modifier ->
            TileView(
                tile, TileState("tap to add", false, true) {}, width,
                modifier
                    .border(1.dp, Line, MaterialTheme.shapes.large)
                    .combinedClickable(onClickLabel = "Add") { save(Tiles.add(tiles, tile.action)) },
            )
        }
    }
    TextButton(onClick = { save(Tiles.DEFAULT); selected = null }) { Text("Reset to default", color = Dim) }
}
