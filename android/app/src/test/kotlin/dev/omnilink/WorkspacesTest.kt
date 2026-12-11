package dev.omnilink

import dev.omnilink.protocol.v1.WorkspaceCommand.ActionCase
import dev.omnilink.protocol.v1.WorkspaceMap
import dev.omnilink.protocol.v1.monitor
import dev.omnilink.protocol.v1.remoteInputState
import dev.omnilink.protocol.v1.window
import dev.omnilink.protocol.v1.workspace
import dev.omnilink.protocol.v1.workspaceMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The workspace map's miniatures, hit-testing and commands, without Android. */
class WorkspacesTest {
    // Two monitors side by side: DP-1 1920x1080 at 0,0 showing 1 (focused), HDMI-A-1 1280x1024 at 1920,0 showing 3.
    private val map: WorkspaceMap = workspaceMap {
        monitors += monitor { name = "DP-1"; width = 1920; height = 1080; activeWorkspace = 1; focused = true }
        monitors += monitor { name = "HDMI-A-1"; x = 1920; width = 1280; height = 1024; activeWorkspace = 3 }
        workspaces += workspace { id = 1; name = "1"; monitor = "DP-1" }
        workspaces += workspace { id = 3; name = "web"; monitor = "HDMI-A-1" }
        windows += window { address = "0xa"; workspace = 1; x = 0; y = 0; width = 960; height = 1080; app = "kitty"; focused = true }
        windows += window { address = "0xb"; workspace = 1; x = 960; y = 0; width = 960; height = 1080; app = "code"; title = "main.rs" }
        windows += window { address = "0xf"; workspace = 1; x = 500; y = 300; width = 400; height = 300; app = "pavucontrol"; floating = true }
        windows += window { address = "0xc"; workspace = 3; x = 1920; y = 0; width = 1280; height = 1024; app = "firefox" }
        // A special (scratchpad) workspace is never sent, but a stray negative id is skipped all the same.
        windows += window { address = "0xs"; workspace = -98; app = "scratch" }
    }

    @Test
    fun miniaturesInOrderWithEmptyOnes() {
        val tiles = workspaceTiles(map)
        // 2 is empty, 4 is one past the highest: both drop targets.
        assertEquals(listOf(1, 2, 3, 4), tiles.map { it.id })
        assertEquals(listOf(true, false, true, false), tiles.map { it.shown })
        assertEquals(listOf(true, false, false, false), tiles.map { it.focused })
        assertEquals(1920f / 1080, tiles[0].aspect, 1e-4f)
        assertEquals(1280f / 1024, tiles[2].aspect, 1e-4f)
        assertEquals("web", tiles[2].name)
        assertEquals("", tiles[0].name) // the same as its number
        assertTrue(tiles[1].windows.isEmpty())
        assertEquals("DP-1", tiles[3].monitor) // a new workspace opens on the focused monitor
    }

    @Test
    fun windowsAtTheirPlaceOnTheirMonitor() {
        val tiles = workspaceTiles(map)
        // Tiled first, floating on top.
        assertEquals(listOf("0xa", "0xb", "0xf"), tiles[0].windows.map { it.address })
        assertEquals(Area(0.5f, 0f, 0.5f, 1f), tiles[0].windows[1].area)
        // Relative to its own monitor, not the layout.
        assertEquals(Area(0f, 0f, 1f, 1f), tiles[2].windows[0].area)
    }

    @Test
    fun oddMapsStillDraw() {
        // No monitors at all: 16:9, and a window on a workspace no monitor lists still shows.
        val bare = workspaceTiles(workspaceMap { windows += window { address = "0x1"; workspace = 2; width = 100; height = 100; app = "a" } })
        assertEquals(listOf(1, 2, 3), bare.map { it.id })
        assertEquals(16f / 9, bare[1].aspect, 1e-4f)
        // A window on an unlisted monitor, partly off it, or tiny: kept on the focused monitor and big enough to touch.
        val odd = workspaceTiles(workspaceMap {
            monitors += monitor { name = "DP-1"; width = 1000; height = 1000; activeWorkspace = 1; focused = true }
            workspaces += workspace { id = 1; monitor = "gone" }
            windows += window { address = "0x1"; workspace = 1; x = 900; y = -50; width = 300; height = 2 }
        })
        val area = odd[0].windows[0].area
        assertEquals(0.9f, area.x, 1e-4f)
        assertEquals(0.1f, area.w, 1e-4f)
        assertEquals(0f, area.y, 1e-4f)
        assertEquals(0.08f, area.h, 1e-4f)
        assertEquals("window", odd[0].windows[0].label)
        // Nothing yet: one empty workspace to show.
        assertEquals(listOf(1), workspaceTiles(workspaceMap {}).map { it.id })
        // Never past the computer's limit.
        assertEquals(100, workspaceTiles(workspaceMap { workspaces += workspace { id = 100 } }).last().id)
    }

    @Test
    fun tapsFocus() {
        val tiles = workspaceTiles(map)
        val window = windowAt(tiles[0], 150f, 50f, 200f, 100f)
        assertEquals("0xb", window?.address)
        assertEquals("0xb", tapCommand(tiles[0], window).focusWindow)
        // The floating window is on top of the tiled one under it.
        assertEquals("0xf", windowAt(tiles[0], 60f, 40f, 200f, 100f)?.address)
        val empty = tapCommand(tiles[1], windowAt(tiles[1], 10f, 10f, 200f, 100f))
        assertEquals(ActionCase.FOCUS_WORKSPACE, empty.actionCase)
        assertEquals(2, empty.focusWorkspace)
    }

    @Test
    fun dropsMoveOrSwap() {
        val tiles = workspaceTiles(map)
        // Miniatures in a 2x2 grid, 200x100 each (workspace 3's is 200x160).
        val placed = mapOf(1 to Area(0f, 0f, 200f, 100f), 2 to Area(220f, 0f, 200f, 100f), 3 to Area(0f, 120f, 200f, 160f), 4 to Area(220f, 120f, 200f, 100f))
        val kitty = tiles[0].windows[0]
        // Onto an empty workspace, or the new one: move.
        val move = dropAt(kitty, 300f, 50f, tiles, placed)!!
        assertEquals(ActionCase.MOVE, move.actionCase)
        assertEquals(2, move.move.workspace)
        assertEquals("0xa", move.move.window)
        assertEquals(4, dropAt(kitty, 300f, 200f, tiles, placed)!!.move.workspace)
        // Onto another window, here or elsewhere: swap.
        val swap = dropAt(kitty, 150f, 50f, tiles, placed)!!
        assertEquals(ActionCase.SWAP, swap.actionCase)
        assertEquals("0xb", swap.swap.other)
        assertEquals("0xc", dropAt(kitty, 100f, 200f, tiles, placed)!!.swap.other)
        // Back onto itself, or between the miniatures: nothing.
        assertNull(dropAt(kitty, 20f, 90f, tiles, placed))
        assertNull(dropAt(kitty, 210f, 50f, tiles, placed))
    }

    @Test
    fun describedForScreenReaders() {
        val tiles = workspaceTiles(map)
        assertEquals("kitty, workspace 1, focused", describe(tiles[0].windows[0]))
        assertEquals("code, main.rs, workspace 1", describe(tiles[0].windows[1]))
        assertEquals("pavucontrol, workspace 1, floating", describe(tiles[0].windows[2]))
    }

    @Test
    fun blockedLikeRemoteInput() {
        val allowed = remoteInputState { this.allowed = true }
        assertNull(mapBlocked(allowed, true, null))
        assertNull(mapBlocked(allowed, true, map))
        assertEquals("Not connected.", mapBlocked(allowed, false, map))
        assertEquals("The computer is locked.", mapBlocked(remoteInputState { reason = "locked" }, true, null))
        // The map's own reason, e.g. after remote input was turned off before the state arrived.
        assertTrue(mapBlocked(allowed, true, workspaceMap { unavailable = "off" })!!.contains("Allow remote input"))
        assertTrue(mapBlocked(allowed, true, workspaceMap { unavailable = "unsupported" })!!.contains("Hyprland"))
    }
}
