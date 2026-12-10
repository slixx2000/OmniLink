package dev.omnilink

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareTest {
    @Test
    fun onlyAnotherAppsContentIsShared() {
        assertTrue(shareable("content", "com.android.providers.media.documents", "dev.omnilink"))
        assertFalse(shareable("file", null, "dev.omnilink"))
        assertFalse(shareable("content", "dev.omnilink.androidx-startup", "dev.omnilink"))
        assertFalse(shareable("content", null, "dev.omnilink"))
        assertFalse(shareable(null, null, "dev.omnilink"))
    }
}
