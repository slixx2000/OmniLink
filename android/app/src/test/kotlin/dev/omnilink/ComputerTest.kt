package dev.omnilink

import dev.omnilink.protocol.v1.computerStatus
import dev.omnilink.protocol.v1.envelope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ComputerTest {
    private val laptop = computerStatus {
        hasBattery = true
        batteryPercent = 72
        charging = true
    }

    @Test
    fun summary() {
        assertEquals("72% · charging · unlocked", computerSummary(laptop))
        assertEquals("no battery · locked", computerSummary(computerStatus { locked = true }))
    }

    @Test
    fun keptOnlyWhileOn() = runBlocking {
        var on = false
        val kept = mutableListOf<Any>()
        val receive = computerReceiver({ on }) { kept += it }
        val message = envelope { payload = laptop.toByteString() }
        receive(message)
        assertEquals(emptyList<Any>(), kept)
        on = true
        receive(message)
        assertEquals(listOf<Any>(laptop), kept)
    }

    @Test
    fun widgetListsPairedComputersWithAState() {
        val paired = listOf(PairedDevice("a", "reaper", null, 0), PairedDevice("b", "other", null, 0))
        assertEquals(
            "reaper\n72% · charging · unlocked",
            computerWidgetText(paired, mapOf("a" to ComputerReading(laptop, 0), "gone" to ComputerReading(laptop, 0))),
        )
        assertEquals("Nothing yet. Turn on Computer status for a computer in OmniLink.", computerWidgetText(paired, emptyMap()))
    }
}
