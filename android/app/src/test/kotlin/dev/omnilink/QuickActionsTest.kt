package dev.omnilink

import dev.omnilink.QuickAction.*
import org.junit.Assert.assertEquals
import org.junit.Test

class QuickActionsTest {
    @Test fun nothingSavedMeansTheDefaults() = assertEquals(Tiles.DEFAULT, Tiles.parse(null))

    @Test fun savedLayoutsRoundTripAndSkipUnknownOrRepeatedKeys() {
        val tiles = listOf(Tile(TOUCHPAD, wide = false), Tile(SEND_FILE))
        assertEquals(tiles, Tiles.parse(Tiles.format(tiles)))
        assertEquals(emptyList<Tile>(), Tiles.parse(""))
        assertEquals(tiles, Tiles.parse("touchpad:c,teleport:w,file:w,touchpad:w"))
    }

    @Test fun aWideTileThatDoesNotFitStartsTheNextRow() {
        val c = { a: QuickAction -> Tile(a, wide = false) }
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
}
