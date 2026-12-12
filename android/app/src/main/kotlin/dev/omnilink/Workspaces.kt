package dev.omnilink

import android.util.Log
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.RemoteInputState
import dev.omnilink.protocol.v1.WorkspaceCommand
import dev.omnilink.protocol.v1.WorkspaceMap
import dev.omnilink.protocol.v1.moveWindow
import dev.omnilink.protocol.v1.remoteInputState
import dev.omnilink.protocol.v1.swapWindows
import dev.omnilink.protocol.v1.workspaceCommand
import dev.omnilink.protocol.v1.workspaceMap
import dev.omnilink.protocol.v1.workspaceMapWatch
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The workspace map (feature 7.2): the computer's workspaces and windows, live while the map screen is open, and
 * commands to rearrange them. It rides on remote input's permission (3.8), so it has no setting of its own. Maps
 * hold window titles, so they live in memory only and are dropped when the screen closes or the session ends.
 */
class Workspaces(private val app: OmniLinkApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: like RemoteInput, entries of unpaired devices stay until the process ends.
    private val links = ConcurrentHashMap<String, Link>()
    /** Computers whose map screen is open. */
    private val watching = MutableStateFlow<Set<String>>(emptySet())
    private val _maps = MutableStateFlow<Map<String, WorkspaceMap>>(emptyMap())
    /** The latest map of each watched computer; one with `unavailable` set has empty lists. */
    val maps: StateFlow<Map<String, WorkspaceMap>> = _maps

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        // A new session starts unwatched: say so again after every Hello while the screen is open.
        link.whileConnected {
            try {
                watching.map { deviceId in it }.distinctUntilChanged().dropWhile { !it }.collect { on ->
                    try {
                        link.send(Types.WORKSPACE_MAP_WATCH, workspaceMapWatch { this.on = on })
                    } catch (e: IOException) {
                        Log.w("OmniLink", "workspace watch to $deviceId failed", e)
                    }
                }
            } finally {
                _maps.update { it - deviceId }
            }
        }
        link.on(Types.WORKSPACE_MAP) { envelope ->
            val map = WorkspaceMap.parseFrom(envelope.payload)
            // Only the reason is kept when there is no map, so no title outlives the permission.
            val kept = if (map.unavailable.isEmpty()) map else workspaceMap { unavailable = map.unavailable }
            if (deviceId in watching.value) _maps.update { it + (deviceId to kept) }
        }
    }

    /** The map screen for [deviceId] opened (true) or closed (false). */
    fun watch(deviceId: String, on: Boolean) {
        watching.update { if (on) it + deviceId else it - deviceId }
        if (!on) _maps.update { it - deviceId }
    }

    /** Sends [command] to [deviceId] if it currently allows remote input; the next map shows the result. */
    fun send(deviceId: String, command: WorkspaceCommand) {
        if (!app.remoteInput.allowed(deviceId)) return
        scope.launch {
            try {
                links[deviceId]?.send(Types.WORKSPACE_COMMAND, command)
            } catch (e: IOException) {
                Log.w("OmniLink", "workspace command to $deviceId failed", e)
            }
        }
    }
}

/** The highest workspace id the computer accepts. */
const val MAX_WORKSPACE = 100

/** A rectangle: in fractions of its monitor in [WindowTile], in pixels for hit-testing. */
data class Area(val x: Float, val y: Float, val w: Float, val h: Float) {
    fun contains(px: Float, py: Float) = px >= x && px < x + w && py >= y && py < y + h

    /** This area (in fractions) drawn inside [outer]. */
    fun within(outer: Area) = Area(outer.x + x * outer.w, outer.y + y * outer.h, w * outer.w, h * outer.h)
}

data class WindowTile(
    val address: String,
    val workspace: Int,
    val app: String,
    val title: String,
    val area: Area,
    val floating: Boolean,
    val fullscreen: Boolean,
    val focused: Boolean,
) {
    val label get() = app.ifEmpty { title.ifEmpty { "window" } }
}

/** A workspace as the screen draws it: [aspect] is its monitor's width over height, [shown] on its monitor. */
data class WorkspaceTile(
    val id: Int,
    val name: String,
    val monitor: String,
    val aspect: Float,
    val shown: Boolean,
    val focused: Boolean,
    val windows: List<WindowTile>,
)

/**
 * The map as miniatures, by id: every workspace with windows or listed, and the empty numbers from 1 to one past
 * the highest (where a window can go to start a new workspace). A workspace or window whose monitor is not listed
 * is drawn on the focused monitor (else the first, else a 16:9 one). Windows are drawn in order: tiled, floating,
 * fullscreen on top.
 */
fun workspaceTiles(map: WorkspaceMap): List<WorkspaceTile> {
    val monitors = map.monitorsList.filter { it.width > 0 && it.height > 0 }
    val home = monitors.firstOrNull { it.focused } ?: monitors.firstOrNull()
    val listed = map.workspacesList.filter { it.id in 1..MAX_WORKSPACE }.associateBy { it.id }
    val windows = map.windowsList.filter { it.workspace in 1..MAX_WORKSPACE }.groupBy { it.workspace }
    val used = listed.keys + windows.keys
    val ids = (used + (1..minOf((used.maxOrNull() ?: 0) + 1, MAX_WORKSPACE))).sorted()
    return ids.map { id ->
        val workspace = listed[id]
        val monitor = workspace?.let { w -> monitors.find { it.name == w.monitor } } ?: home
        val (mx, my) = (monitor?.x ?: 0) to (monitor?.y ?: 0)
        val (mw, mh) = (monitor?.width ?: 16) to (monitor?.height ?: 9)
        WorkspaceTile(
            id = id,
            name = workspace?.name?.takeIf { it != id.toString() }.orEmpty(),
            monitor = monitor?.name.orEmpty(),
            aspect = mw.toFloat() / mh,
            shown = map.monitorsList.any { it.activeWorkspace == id },
            focused = map.monitorsList.any { it.activeWorkspace == id && it.focused },
            windows = windows[id].orEmpty()
                .sortedBy { if (it.fullscreen) 2 else if (it.floating) 1 else 0 }
                .map { w ->
                    val (x, width) = span(w.x - mx, w.width, mw)
                    val (y, height) = span(w.y - my, w.height, mh)
                    WindowTile(w.address, id, w.app, w.title, Area(x, y, width, height), w.floating, w.fullscreen, w.focused)
                },
        )
    }
}

/** The smallest share of a monitor a window is drawn at, so a tiny or off-screen one can still be touched. */
private const val MIN_SPAN = 0.08f

/** Where a window from [start] of [length] pixels sits on a monitor [size] wide, in fractions kept on the monitor. */
private fun span(start: Int, length: Int, size: Int): Pair<Float, Float> {
    val a = (start.toFloat() / size).coerceIn(0f, 1f)
    val b = ((start + length).toFloat() / size).coerceIn(0f, 1f)
    val len = maxOf(b - a, MIN_SPAN)
    return minOf(a, 1f - len) to len
}

/** The window drawn at ([x], [y]) in [tile]'s miniature, [width] by [height], topmost first. */
fun windowAt(tile: WorkspaceTile, x: Float, y: Float, width: Float, height: Float): WindowTile? =
    tile.windows.lastOrNull { it.area.within(Area(0f, 0f, width, height)).contains(x, y) }

/** A tap: on a window focuses it, elsewhere on a workspace shows that workspace. */
fun tapCommand(tile: WorkspaceTile, window: WindowTile?): WorkspaceCommand =
    if (window != null) workspaceCommand { focusWindow = window.address } else workspaceCommand { focusWorkspace = tile.id }

fun moveCommand(window: WindowTile, workspace: Int) = workspaceCommand {
    move = moveWindow { this.window = window.address; this.workspace = workspace }
}

fun swapCommand(window: WindowTile, other: WindowTile) = workspaceCommand {
    swap = swapWindows { this.window = window.address; this.other = other.address }
}

/**
 * What dropping [window] at ([x], [y]) does, given where each workspace's miniature is drawn ([placed], in the
 * same units): onto another window swaps them, onto another workspace moves it there, anywhere else nothing.
 */
fun dropAt(window: WindowTile, x: Float, y: Float, tiles: List<WorkspaceTile>, placed: Map<Int, Area>): WorkspaceCommand? {
    val tile = tiles.find { placed[it.id]?.contains(x, y) == true } ?: return null
    val area = placed.getValue(tile.id)
    val other = tile.windows.lastOrNull { it.address != window.address && it.area.within(area).contains(x, y) }
    return when {
        other != null -> swapCommand(window, other)
        tile.id == window.workspace -> null
        else -> moveCommand(window, tile.id)
    }
}

/** What a screen reader says for a window: "firefox, workspace 3, focused". */
fun describe(window: WindowTile): String = listOfNotNull(
    window.label,
    window.title.takeIf { it.isNotEmpty() && it != window.label },
    "workspace ${window.workspace}",
    "floating".takeIf { window.floating },
    "fullscreen".takeIf { window.fullscreen },
    "focused".takeIf { window.focused },
).joinToString(", ")

/** Why there is no map to show, or null when there is (or one is on its way). */
fun mapBlocked(state: RemoteInputState?, connected: Boolean, map: WorkspaceMap?): String? =
    inputBlocked(state, connected) ?: when (val reason = map?.unavailable) {
        null, "" -> null
        "unsupported" -> "This desktop has no workspace map. Only Hyprland has one so far."
        else -> inputBlocked(remoteInputState { this.reason = reason }, true)
    }
