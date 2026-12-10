package dev.omnilink

import dev.omnilink.ui.CHAMELEON_WIDTH
import dev.omnilink.ui.Mood
import dev.omnilink.ui.Pose
import dev.omnilink.ui.art
import dev.omnilink.ui.timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChameleonTest {
    @Test
    fun everyFrameHasTheSameShape() {
        for (mood in Mood.entries) for ((pose, ms) in timeline(mood)) {
            val lines = art(pose).lines()
            assertEquals("$mood $pose", 7, lines.size)
            lines.forEach { assertEquals("$mood $pose: '$it'", CHAMELEON_WIDTH, it.length) }
            assertTrue(ms > 0)
        }
    }

    @Test
    fun moodsDoWhatTheySay() {
        val still = art(Pose())
        assertTrue(still.contains("(o)") && still.contains("o======''=====''======o"))
        assertTrue(timeline(Mood.ASLEEP).all { it.first.closed })
        assertTrue(art(Pose(z = 3)).lines()[0].trimEnd().endsWith("z Z z"))
        assertTrue(timeline(Mood.FOUND).any { art(it.first).contains("_>~~~~*") })
        assertTrue(timeline(Mood.SEARCHING).map { it.first.eye }.containsAll(listOf(-1, 0, 1)))
        // Looking moves the eye, not the head around it.
        assertEquals(art(Pose(eye = -1)).lines()[2].indexOf('`'), art(Pose(eye = 1)).lines()[2].indexOf('`'))
        // Blinks are short: the eye is open most of the time.
        val idle = timeline(Mood.IDLE)
        assertTrue(idle.filter { it.first.closed }.sumOf { it.second } * 10 < idle.sumOf { it.second })
    }
}
