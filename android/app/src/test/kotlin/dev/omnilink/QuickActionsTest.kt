package dev.omnilink

import dev.omnilink.QuickAction.*
import org.junit.Assert.assertEquals
import org.junit.Test

class QuickActionsTest {
    @Test fun nothingSavedMeansTheDefaults() = assertEquals(Tiles.DEFAULT, Tiles.parse(null))

    @Test fun savedLayoutsRoundTripAndSkipUnknownOrRepeatedKeys() {
        val tiles = listOf(Tile(TOUCHPAD, TileSize.COMPACT), Tile(SEND_FILE))
        assertEquals(tiles, Tiles.parse(Tiles.format(tiles)))
        assertEquals(emptyList<Tile>(), Tiles.parse(""))
        assertEquals(tiles, Tiles.parse("touchpad:c,teleport:w,file:w,touchpad:w"))
    }

    @Test fun aWideTileThatDoesNotFitStartsTheNextRow() {
        val c = { a: QuickAction -> Tile(a, TileSize.COMPACT) }
        val rows = Tiles.rows(listOf(c(TOUCHPAD), c(PRESENT), c(AGENT), Tile(SEND_FILE), c(MEDIA), c(CALLS), c(PHOTOS), c(SCREEN), c(WEBCAM)))
        assertEquals(listOf(3, 3, 3), rows.map { it.size })
        assertEquals(SEND_FILE, rows[1][0].action)
        // Two columns (a very large font): a wide tile fills its row.
        assertEquals(listOf(1, 2), Tiles.rows(listOf(Tile(SEND_FILE), c(MEDIA), c(CALLS)), columns = 2).map { it.size })
    }

    @Test fun editsMoveAddResizeAndRemove() {
        val start = Tiles.DEFAULT
        assertEquals(listOf(SEND_FILE, NOTIFICATIONS, CLIPBOARD_SYNC, SEND_CLIPBOARD), Tiles.move(start, 0, 3).map { it.action })
        assertEquals(start, Tiles.move(start, 0, 9))
        assertEquals(start + Tile(MEDIA), Tiles.add(start, MEDIA))
        assertEquals(start, Tiles.add(start, SEND_FILE))
        assertEquals(false, Tiles.resize(start, SEND_FILE)[1].wide)
        assertEquals(3, Tiles.remove(start, SEND_FILE).size)
    }

    @Test fun theUsageTileComesLargeAndKeepsItsAgents() {
        val usage = Tile(USAGE, TileSize.LARGE, setOf("codex", "claude"))
        assertEquals(listOf(usage), Tiles.parse(Tiles.format(listOf(usage))))
        assertEquals("usage:l:claude+codex", Tiles.format(listOf(usage)))
        // Only the usage tile comes large; an old layout's size letters still read.
        assertEquals(TileSize.WIDE, Tiles.parse("file:l")[0].size)
        assertEquals(Tile(USAGE), Tiles.add(emptyList(), USAGE)[0])
        assertEquals(TileSize.LARGE, Tile(USAGE).size)
        // Large takes a whole row.
        assertEquals(listOf(1, 1, 1), Tiles.rows(listOf(Tile(SEND_FILE), Tile(USAGE), Tile(MEDIA, TileSize.COMPACT))).map { it.size })
        // Resize cycles large, wide, compact.
        val cycled = generateSequence(listOf(Tile(USAGE))) { Tiles.resize(it, USAGE) }.take(4).map { it[0].size }.toList()
        assertEquals(listOf(TileSize.LARGE, TileSize.WIDE, TileSize.COMPACT, TileSize.LARGE), cycled)
    }

    @Test fun choosingAgentsStartsFromAllOfThem() {
        val all = listOf("claude", "codex", "deepseek")
        val hidden = Tiles.toggleAgent(listOf(Tile(USAGE)), "codex", all)
        assertEquals(setOf("claude", "deepseek"), hidden[0].agents)
        assertEquals(all.toSet(), Tiles.toggleAgent(hidden, "codex", all)[0].agents)
    }

    @Test fun searchFindsActionsByTitleGroupAndKeyword() {
        assertEquals(emptyList<QuickAction>(), searchActions("  "))
        assertEquals(listOf(DICTATE), searchActions("DICT"))
        // "remote" finds everything that controls the computer, whatever it is called.
        assertEquals(setOf(TOUCHPAD, PRESENT, WORKSPACES, DICTATE), searchActions("remote").toSet())
        // Every word must match.
        assertEquals(listOf(DICTATE), searchActions("remote voice"))
        assertEquals(emptyList<QuickAction>(), searchActions("zzz"))
        assertEquals(true, SCREEN in searchActions("capture"))
    }
}
