package dev.omnilink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Find my phone's decisions without Android: start, repeat, whose stop counts, and the timeout. */
class FindTest {
    @Test
    fun repeatWhileRingingChangesNothing() {
        val ringing = Ringing()
        val first = ringing.start("a")
        assertEquals(1, first)
        assertNull(ringing.start("a"))
        // Another desktop neither restarts it nor takes it over.
        assertNull(ringing.start("b"))
        assertEquals("a", ringing.desktop)
    }

    @Test
    fun onlyTheRingingDesktopStopsIt() {
        val ringing = Ringing()
        assertFalse(ringing.stopFor("a"))
        ringing.start("a")
        assertFalse(ringing.stopFor("b"))
        assertEquals("a", ringing.desktop)
        assertTrue(ringing.stopFor("a"))
        assertNull(ringing.desktop)
        assertFalse(ringing.stopFor("a"))
    }

    @Test
    fun userStopEndsAnyRing() {
        val ringing = Ringing()
        assertFalse(ringing.stop())
        ringing.start("a")
        assertTrue(ringing.stop())
        assertFalse(ringing.stop())
        // Ringing again after a stop works.
        assertEquals(2, ringing.start("b"))
    }

    @Test
    fun timeoutEndsOnlyItsOwnRing() {
        val ringing = Ringing()
        val first = ringing.start("a")!!
        assertTrue(ringing.expire(first))
        assertNull(ringing.desktop)
        assertFalse(ringing.expire(first))

        // A ring stopped early and started again is not cut short by the first ring's timer.
        val second = ringing.start("a")!!
        ringing.stop()
        val third = ringing.start("a")!!
        assertFalse(ringing.expire(second))
        assertEquals("a", ringing.desktop)
        assertTrue(ringing.expire(third))
    }
}
