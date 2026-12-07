package dev.omnilink

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which discovered addresses replace saved ones. */
class DiscoveryTest {
    @Test
    fun savesOnlyNewAddressesOfPairedDevices() {
        val paired = listOf(
            PairedDevice("d1", "desk", "fe80::eeaa:d9b2:acdd:8a4%wlan0", 47821),
            PairedDevice("d2", "laptop", "10.0.0.5", 47821),
            PairedDevice("d3", "never reached", null, 0),
        )
        val found = mapOf(
            "d1" to Found("d1", "desk", "10.160.38.7", 47821), // moved to another network
            "d2" to Found("d2", "laptop", "10.0.0.5", 47821), // unchanged
            "d3" to Found("d3", "never reached", "10.0.0.9", 47821),
            "x" to Found("x", "stranger", "10.0.0.6", 47821), // not paired: ignored
        )
        assertEquals(listOf("d1", "d3"), moved(found, paired).map { it.id })
        assertEquals(listOf("d2"), moved(mapOf("d2" to Found("d2", "laptop", "10.0.0.5", 47822)), paired).map { it.id })
        assertEquals(emptyList<Found>(), moved(emptyMap(), paired))
    }
}
