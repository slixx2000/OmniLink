package dev.omnilink

import dev.omnilink.net.PairingInvite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingInviteTest {
    /** The string the daemon's `invite_uri_matches_the_phone` and the app's test build. */
    @Test
    fun readsTheComputersQrCode() {
        assertEquals(
            PairingInvite("ab12", listOf("192.168.1.5", "10.0.0.2"), 47821),
            PairingInvite.parse("omnilink://pair?id=ab12&port=47821&hosts=192.168.1.5,10.0.0.2"),
        )
    }

    @Test
    fun refusesAnythingElse() {
        for (text in listOf(
            "https://example.com/pair?id=ab12&port=47821&hosts=10.0.0.2",
            "omnilink://pair?id=AB12&port=47821&hosts=10.0.0.2", // ids are lower-case hex
            "omnilink://pair?id=ab12&port=0&hosts=10.0.0.2",
            "omnilink://pair?id=ab12&port=47821&hosts=",
            "omnilink://pair?port=47821&hosts=10.0.0.2",
            "not a uri at all",
        )) assertNull(text, PairingInvite.parse(text))
    }
}
