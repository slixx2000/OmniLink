package dev.omnilink

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenTest {
    @Test
    fun videoKeepsTheScreensShapeInWholeBlocks() {
        assertEquals(864 to 1920, videoSize(1080, 2400, 1920)) // Galaxy S21, portrait
        assertEquals(1920 to 864, videoSize(2400, 1080, 1920)) // turned
        assertEquals(576 to 1280, videoSize(1080, 2400, 1280))
        assertEquals(720 to 1280, videoSize(720, 1280, 1920)) // never scaled up
        val (w, h) = videoSize(1080, 2340, 1600)
        assertEquals(0, w % 16)
        assertEquals(0, h % 16)
        assertEquals(1080.0 / 2340, w.toDouble() / h, 0.02)
    }
}
