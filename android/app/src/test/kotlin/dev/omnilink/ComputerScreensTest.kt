package dev.omnilink

import dev.omnilink.protocol.v1.computerScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ComputerScreensTest {
    private fun screen(name: String, model: String = "", asleep: Boolean = false) = computerScreen {
        this.name = name
        this.model = model
        this.asleep = asleep
        width = 1920
        height = 1080
        workspace = 11
    }

    @Test fun namesAMonitorByWhatThePersonKnows() {
        assertEquals("Built-in screen", screenTitle(screen("eDP-1", "0x1521")))
        assertEquals("DELL U2720Q", screenTitle(screen("HDMI-A-1", "DELL U2720Q")))
        assertEquals("HDMI-A-1", screenTitle(screen("HDMI-A-1")))
        assertEquals("DP-2", screenTitle(screen("DP-2", "0x0001")))
    }

    @Test fun describesItWithoutRepeatingTheName() {
        assertEquals("HDMI-A-1 · 1920×1080 · workspace 11", screenDetail(screen("HDMI-A-1", "DELL U2720Q")))
        assertEquals("1920×1080 · workspace 11", screenDetail(screen("HDMI-A-1")))
        assertEquals("1 screen", screenCount(1))
        assertEquals("2 screens", screenCount(2))
    }

    @Test fun saysWhyThereIsNothingToSee() {
        assertNull(screensBlocked(""))
        listOf("off", "locked", "unsupported").forEach { assertNotNull(screensBlocked(it)) }
        assertEquals("a newer reason", screensBlocked("a newer reason"))
    }

    @Test fun keepsTheLastPictureOfAScreenNotAskedFor() {
        val both = listOf(screen("eDP-1"), screen("HDMI-A-1"))
        assertEquals(mapOf("eDP-1" to 1, "HDMI-A-1" to 3), merged(mapOf("eDP-1" to 1, "HDMI-A-1" to 2), both, mapOf("HDMI-A-1" to 3)))
        // Unplugged, or asleep: its picture goes.
        assertEquals(mapOf("eDP-1" to 1), merged(mapOf("eDP-1" to 1, "HDMI-A-1" to 2), both.take(1), emptyMap()))
        assertEquals(emptyMap<String, Int>(), merged(mapOf("eDP-1" to 1), listOf(screen("eDP-1", asleep = true)), emptyMap()))
    }

    @Test fun theWidgetUsesItsRoom() {
        assertEquals(false, stacked(330, 180, 2))
        assertEquals(true, stacked(330, 400, 2))
        // One screen, or a launcher that gives no size.
        assertEquals(false, stacked(330, 400, 1))
        assertEquals(false, stacked(0, 0, 2))
    }

    @Test fun aZoomedPictureStaysInView() {
        assertEquals(0f, panLimit(1000, 1f))
        assertEquals(500f, panLimit(1000, 2f))
    }
}
