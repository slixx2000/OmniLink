package dev.omnilink

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.omnilink.net.LinkState
import dev.omnilink.protocol.v1.WorkspaceCommand
import dev.omnilink.protocol.v1.WorkspaceMap
import dev.omnilink.protocol.v1.workspaceCommand
import dev.omnilink.ui.Amber
import dev.omnilink.ui.BackButton
import dev.omnilink.ui.Chameleon
import dev.omnilink.ui.Coral
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Ink
import dev.omnilink.ui.Line
import dev.omnilink.ui.Mint
import dev.omnilink.ui.MintTint
import dev.omnilink.ui.Mood
import dev.omnilink.ui.Panel
import dev.omnilink.ui.Paper
import dev.omnilink.ui.Raised
import dev.omnilink.ui.SectionLabel
import dev.omnilink.ui.TopBar
import dev.omnilink.ui.dots
import kotlin.math.roundToInt

/** The computer's workspaces as miniatures of its monitors, live while this screen is in front (feature 7.2). */
@Composable
fun WorkspacesScreen(app: OmniLinkApp, device: PairedDevice, onBack: () -> Unit) {
    // Watched only while visible: the map carries window titles.
    LifecycleStartEffect(device.id) {
        app.workspaces.watch(device.id, true)
        onStopOrDispose { app.workspaces.watch(device.id, false) }
    }
    val states by app.remoteInput.states.collectAsState()
    val links by app.linkStates.collectAsState()
    val maps by app.workspaces.maps.collectAsState()
    val map = maps[device.id]
    val why = mapBlocked(states[device.id], links[device.id] is LinkState.Connected, map)

    Column(Modifier.fillMaxSize()) {
        TopBar("Workspaces · ${device.name}") { BackButton(onBack) }
        when {
            why != null -> Waiting(Mood.ASLEEP, why, Amber)
            map == null -> Waiting(Mood.SEARCHING, "reading the desktop" + dots(), Dim)
            else -> MapView(map) { app.workspaces.send(device.id, it) }
        }
    }
}

@Composable
private fun Waiting(mood: Mood, text: String, color: androidx.compose.ui.graphics.Color) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Chameleon(mood, color = if (mood == Mood.ASLEEP) Dim else Mint)
        Text(text, color = color, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
    }
}

/** A window being dragged: picked up at [from] (root pixels), its corner [corner] away from the finger. */
private class Drag(val window: WindowTile, val from: Offset, val corner: Offset, val size: Size) {
    var moved by mutableStateOf(Offset.Zero)
    val point get() = from + moved
}

@Composable
private fun MapView(map: WorkspaceMap, send: (WorkspaceCommand) -> Unit) {
    val tiles = remember(map) { workspaceTiles(map) }
    // Where each miniature is drawn, in root pixels, for dropping.
    val placed = remember { mutableStateMapOf<Int, Area>() }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var drag by remember { mutableStateOf<Drag?>(null) }
    var menu by remember { mutableStateOf<String?>(null) }
    var closing by remember { mutableStateOf<WindowTile?>(null) }
    val haptics = LocalHapticFeedback.current
    val target = drag?.let { d -> dropAt(d.window, d.point.x, d.point.y, tiles, placed) }
    val windows = tiles.flatMap { it.windows }
    LaunchedEffect(target) { if (target != null) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick) }
    // The window went away under the finger (closed on the computer).
    LaunchedEffect(tiles) { if (drag != null && windows.none { it.address == drag?.window?.address }) drag = null }

    val actions = Actions(
        send = send,
        pick = { window, from, corner, size ->
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            drag = Drag(window, from, corner, size)
        },
        move = { delta -> drag?.let { it.moved += delta } },
        drop = { lifted ->
            val d = drag
            drag = null
            if (d != null && lifted) {
                val command = dropAt(d.window, d.point.x, d.point.y, tiles, placed)
                if (command != null) {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    send(command)
                }
            }
        },
        menu = { menu = it.address },
    )

    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
        val columns = (maxWidth / 180.dp).toInt().coerceIn(2, 4)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState(), enabled = drag == null)
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("tap: focus · hold: more · hold and drag: move or swap", color = Dim, style = MaterialTheme.typography.labelSmall)
            tiles.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { tile ->
                        key(tile.id) {
                            WorkspaceCard(
                                tile, map.monitorsCount > 1, placed, drag?.window?.address, target, actions, Modifier.weight(1f),
                            )
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        drag?.let { d ->
            val density = LocalDensity.current
            Box(
                Modifier
                    .offset { (d.point + d.corner - origin).let { IntOffset(it.x.roundToInt(), it.y.roundToInt()) } }
                    .size(with(density) { d.size.width.toDp() }, with(density) { d.size.height.toDp() })
                    .graphicsLayer { scaleX = 1.08f; scaleY = 1.08f }
                    .shadow(12.dp, RoundedCornerShape(4.dp)),
            ) { WindowFace(d.window, lifted = true, target = false) }
        }
    }

    menu?.let { address ->
        val window = windows.find { it.address == address }
        if (window == null) {
            LaunchedEffect(Unit) { menu = null }
        } else {
            WindowSheet(window, tiles, windows, send, onClose = { closing = window; menu = null }) { menu = null }
        }
    }
    closing?.let { window ->
        AlertDialog(
            onDismissRequest = { closing = null },
            title = { Text("Close ${window.label}?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("As its close button would: the app may still ask about unsaved work.") },
            confirmButton = {
                TextButton(
                    onClick = { send(workspaceCommand { closeWindow = window.address }); closing = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = Coral),
                ) { Text("Close") }
            },
            dismissButton = { TextButton(onClick = { closing = null }) { Text("Cancel") } },
        )
    }
}

private class Actions(
    val send: (WorkspaceCommand) -> Unit,
    val pick: (window: WindowTile, from: Offset, corner: Offset, size: Size) -> Unit,
    val move: (Offset) -> Unit,
    val drop: (lifted: Boolean) -> Unit,
    val menu: (WindowTile) -> Unit,
)

@Composable
private fun WorkspaceCard(
    tile: WorkspaceTile,
    multi: Boolean,
    placed: MutableMap<Int, Area>,
    dragging: String?,
    target: WorkspaceCommand?,
    actions: Actions,
    modifier: Modifier,
) {
    val current by rememberUpdatedState(tile)
    val dropHere = target?.actionCase == WorkspaceCommand.ActionCase.MOVE && target.move.workspace == tile.id
    val swapWith = target?.takeIf { it.actionCase == WorkspaceCommand.ActionCase.SWAP }?.swap?.other
    DisposableEffect(tile.id) { onDispose { placed.remove(tile.id) } }

    Column(
        modifier.background(Panel, MaterialTheme.shapes.medium).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                tile.id.toString(),
                color = when { tile.focused -> Mint; tile.shown -> Paper; else -> Dim },
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                tile.name, Modifier.weight(1f).padding(start = 6.dp),
                color = Dim, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val where = listOfNotNull(tile.monitor.takeIf { multi && it.isNotEmpty() }, "shown".takeIf { tile.shown && !multi })
            if (where.isNotEmpty()) {
                Text(
                    where.joinToString(" "), color = if (tile.focused) Mint else Dim,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1,
                )
            }
        }
        BoxWithConstraints(
            Modifier.fillMaxWidth().aspectRatio(tile.aspect)
                .clip(MaterialTheme.shapes.small)
                .background(if (dropHere) MintTint else Ink)
                .then(if (tile.shown) Modifier.border(1.dp, if (tile.focused) Mint.copy(alpha = 0.6f) else Line, MaterialTheme.shapes.small) else Modifier)
                .onGloballyPositioned { c ->
                    val p = c.positionInRoot()
                    placed[tile.id] = Area(p.x, p.y, c.size.width.toFloat(), c.size.height.toFloat())
                }
                .semantics {
                    contentDescription = listOfNotNull(
                        "Workspace ${tile.id}", tile.name.ifEmpty { null },
                        if (tile.windows.isEmpty()) "empty" else "${tile.windows.size} windows",
                        "shown".takeIf { tile.shown }, "focused".takeIf { tile.focused },
                    ).joinToString(", ")
                    role = Role.Button
                    onClick("Show workspace") { actions.send(tapCommand(tile, null)); true }
                }
                // One handler for the whole miniature, so a tap is either a window's or the workspace's, never both.
                .pointerInput(tile.id) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        val window = windowAt(current, down.position.x, down.position.y, w, h)
                        val long = awaitLongPressOrCancellation(down.id)
                        if (long == null) {
                            val lifted = currentEvent.changes.any { it.id == down.id && !it.pressed }
                            if (lifted) actions.send(tapCommand(current, window))
                            return@awaitEachGesture
                        }
                        if (window == null) return@awaitEachGesture
                        val area = placed[current.id] ?: return@awaitEachGesture
                        val box = window.area.within(Area(0f, 0f, w, h))
                        actions.pick(
                            window,
                            Offset(area.x, area.y) + long.position,
                            Offset(box.x, box.y) - long.position,
                            Size(box.w, box.h),
                        )
                        var travelled = Offset.Zero
                        val lifted = drag(long.id) { change ->
                            travelled += change.positionChange()
                            actions.move(change.positionChange())
                            change.consume()
                        }
                        if (lifted && travelled.getDistance() <= viewConfiguration.touchSlop) {
                            actions.drop(false)
                            actions.menu(window)
                        } else {
                            actions.drop(lifted)
                        }
                    }
                },
        ) {
            if (tile.windows.isEmpty()) {
                Text("+", Modifier.align(Alignment.Center), color = if (dropHere) Mint else Line, style = MaterialTheme.typography.titleMedium)
            }
            tile.windows.forEach { window ->
                key(window.address) {
                    PlacedWindow(window, maxWidth, maxHeight, window.address == dragging, window.address == swapWith, actions)
                }
            }
        }
    }
}

/** A window at its place on the miniature, sliding there when the map changes and growing in when new. */
@Composable
private fun PlacedWindow(window: WindowTile, width: Dp, height: Dp, dragged: Boolean, target: Boolean, actions: Actions) {
    val spec = spring<Dp>(stiffness = Spring.StiffnessMediumLow)
    val x by animateDpAsState(width * window.area.x, spec, label = "x")
    val y by animateDpAsState(height * window.area.y, spec, label = "y")
    val w by animateDpAsState(width * window.area.w, spec, label = "w")
    val h by animateDpAsState(height * window.area.h, spec, label = "h")
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, spring(stiffness = Spring.StiffnessMediumLow)) }
    Box(
        Modifier.offset(x, y).size(w, h)
            .graphicsLayer {
                alpha = if (dragged) 0.25f else appear.value
                val s = 0.85f + 0.15f * appear.value
                scaleX = s; scaleY = s
            }
            .semantics {
                contentDescription = describe(window)
                role = Role.Button
                onClick("Focus") { actions.send(workspaceCommand { focusWindow = window.address }); true }
                onLongClick("More actions") { actions.menu(window); true }
            },
    ) { WindowFace(window, lifted = false, target = target) }
}

@Composable
private fun WindowFace(window: WindowTile, lifted: Boolean, target: Boolean) {
    val shape = RoundedCornerShape(4.dp)
    val small = MaterialTheme.typography.labelSmall
    Column(
        Modifier.fillMaxSize().padding(if (lifted) 0.dp else 1.5.dp).clip(shape)
            .background(if (target) MintTint else Raised)
            .then(if (window.focused || target) Modifier.border(1.dp, Mint, shape) else Modifier)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Text(
            window.label, color = if (window.focused) Mint else Paper,
            style = small.copy(fontSize = 10.sp, lineHeight = 12.sp), maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (window.title.isNotEmpty() && window.title != window.label) {
            Text(
                window.title, color = Dim,
                style = small.copy(fontSize = 8.sp, lineHeight = 10.sp), maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Everything a window can do, without dragging: the long-press menu, and the way for a screen reader. */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun WindowSheet(
    window: WindowTile,
    tiles: List<WorkspaceTile>,
    windows: List<WindowTile>,
    send: (WorkspaceCommand) -> Unit,
    onClose: () -> Unit,
    onDismiss: () -> Unit,
) {
    val act = { command: WorkspaceCommand -> send(command); onDismiss() }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Raised) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(window.label, style = MaterialTheme.typography.titleMedium, color = if (window.focused) Mint else Paper)
            if (window.title.isNotEmpty()) Text(window.title, color = Dim, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice("focus") { act(workspaceCommand { focusWindow = window.address }) }
                Choice(if (window.floating) "tile" else "float") { act(workspaceCommand { toggleFloating = window.address }) }
                Choice(if (window.fullscreen) "leave fullscreen" else "fullscreen") { act(workspaceCommand { toggleFullscreen = window.address }) }
            }
            SectionLabel("move to workspace")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                tiles.filter { it.id != window.workspace }.forEach { tile ->
                    Choice(tile.id.toString(), "Move to workspace ${tile.id}") { act(moveCommand(window, tile.id)) }
                }
            }
            val others = windows.filter { it.address != window.address }
            if (others.isNotEmpty()) {
                SectionLabel("swap with")
                others.forEach { other ->
                    Choice("${other.label} · ${other.workspace}", "Swap with ${describe(other)}", Modifier.fillMaxWidth()) {
                        act(swapCommand(window, other))
                    }
                }
            }
            OutlinedButton(
                onClick = onClose,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, Coral.copy(alpha = 0.5f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Coral),
            ) { Text("Close window…") }
        }
    }
}

@Composable
private fun Choice(label: String, description: String? = null, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = if (description != null) modifier.semantics { contentDescription = description } else modifier,
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, Line),
    ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}
