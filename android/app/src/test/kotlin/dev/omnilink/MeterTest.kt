package dev.omnilink

import dev.omnilink.ui.tipCentre
import org.junit.Assert.assertEquals
import org.junit.Test

class MeterTest {
    @Test
    fun tongueReachesFromTheMouthToTheEnd() {
        assertEquals(35f, tipCentre(0f, mouth = 30f, width = 200f, radius = 5f))
        assertEquals(115f, tipCentre(0.5f, mouth = 30f, width = 200f, radius = 5f))
        assertEquals(195f, tipCentre(1f, mouth = 30f, width = 200f, radius = 5f))
        // No room for a tongue: it stays in the mouth rather than going backwards.
        assertEquals(35f, tipCentre(1f, mouth = 30f, width = 32f, radius = 5f))
    }
}
