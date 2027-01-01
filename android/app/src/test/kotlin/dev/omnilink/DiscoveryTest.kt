package dev.omnilink

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which discovered addresses replace saved ones, and which are not worth trying from here. */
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

    /** On mobile data only: attempts that would just wake the radio. */
    @Test
    fun privateAddressesAreElsewhereUnlessOnOneOfOurNetworks() {
        fun own(vararg networks: Pair<String, Int>) = networks.map { (address, prefix) -> InetAddress.getByName(address) to prefix }
        fun away(target: String, own: List<Pair<InetAddress, Int>>) = elsewhere(InetAddress.getByName(target), own)
        val mobile = own("127.0.0.1" to 8, "10.251.200.61" to 24, "fe80::1" to 64, "2001:db8::5" to 64)
        assertEquals(true, away("192.168.0.165", mobile))
        assertEquals(true, away("10.251.201.7", mobile))
        assertEquals(true, away("172.16.4.4", mobile))
        assertEquals(true, away("fd12::7", mobile))
        // The computer is on this phone's hotspot; also with a prefix that ends inside a byte.
        assertEquals(false, away("192.168.43.20", mobile + own("192.168.43.1" to 24)))
        assertEquals(false, away("172.20.10.9", mobile + own("172.20.10.1" to 28)))
        assertEquals(true, away("172.20.10.17", mobile + own("172.20.10.1" to 28)))
        assertEquals(false, away("fd12::7", mobile + own("fd12::1" to 64)))
        // Public, or link-local (which never leaves on mobile data): not for this to judge.
        assertEquals(false, away("203.0.113.9", mobile))
        assertEquals(false, away("2001:db8:1::9", mobile))
        assertEquals(false, away("fe80::9", mobile))
    }

    /** What may go to the computer although the phone's own internet is metered. */
    @Test
    fun onlyTheHotspotCostsNoMobileData() {
        fun on(address: String, prefix: Int) = listOf(InetAddress.getByName(address) to prefix)
        fun free(target: String, upstream: Set<String>) = onHotspot(
            InetAddress.getByName(target),
            mapOf("rmnet_data5" to on("10.68.44.80", 27), "tun0" to on("10.8.0.2", 24), "swlan0" to on("10.71.16.28", 24)),
            upstream,
        )
        val upstream = setOf("rmnet_data5", "tun0")
        assertEquals(true, free("10.71.16.44", upstream))
        assertEquals("another network", false, free("192.168.0.165", upstream))
        assertEquals("the mobile network itself", false, free("10.68.44.90", upstream))
        assertEquals("a VPN over mobile data", false, free("10.8.0.1", upstream))
        // The same interface as the way to the internet is a Wi-Fi network, not a hotspot.
        assertEquals(false, free("10.71.16.44", upstream + "swlan0"))
    }
}
