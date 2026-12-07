package dev.omnilink

import dev.omnilink.net.Types
import dev.omnilink.net.pack
import dev.omnilink.protocol.v1.openUrl
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Link sharing without Android: which URLs are valid, which one shared text yields, and the receive check. */
class LinksTest {
    @Test
    fun acceptsOnlyHttpUrls() {
        assertTrue(validUrl("https://example.com"))
        assertTrue(validUrl("HTTP://example.com/a?b=c#d"))
        assertTrue(validUrl("https://[::1]:8080/"))
        assertTrue(validUrl("https://example.com/" + "a".repeat(MAX_URL_BYTES - 20)))

        assertFalse(validUrl(""))
        assertFalse(validUrl("example.com"))
        assertFalse(validUrl("/relative/path"))
        assertFalse(validUrl("file:///etc/passwd"))
        assertFalse(validUrl("javascript:alert(1)"))
        assertFalse(validUrl("intent://scan#Intent;scheme=zxing;end"))
        assertFalse(validUrl("https://"))
        assertFalse(validUrl("https:///path"))
        assertFalse(validUrl("https://example.com/a b"))
        assertFalse(validUrl("https://example.com/\n"))
        assertFalse(validUrl("https://example.com/\u0000"))
        assertFalse(validUrl("https://example.com/ "))
        assertFalse(validUrl("https://example.com/" + "a".repeat(MAX_URL_BYTES)))
        // The limit counts bytes, not characters.
        assertFalse(validUrl("https://example.com/" + "é".repeat(MAX_URL_BYTES / 2)))
    }

    @Test
    fun extractsFirstUrlFromSharedText() {
        assertEquals("https://example.com/?omnilink-test", extractUrl("Example https://example.com/?omnilink-test"))
        assertEquals("https://example.com/a", extractUrl("https://example.com/a"))
        assertEquals("https://a.example/", extractUrl("Title\nhttps://a.example/ and http://b.example/"))
        assertEquals("http://example.com/x", extractUrl("Look at this: http://example.com/x."))
        assertEquals("https://example.com/x", extractUrl("(see https://example.com/x)"))
        assertEquals("https://en.wikipedia.org/wiki/Foo_(bar)", extractUrl("https://en.wikipedia.org/wiki/Foo_(bar)"))
        assertEquals("https://example.com/x", extractUrl("\"https://example.com/x\""))
        assertEquals("https://example.com/x", extractUrl("<https://example.com/x>"))
        assertEquals("HTTPS://Example.com", extractUrl("go HTTPS://Example.com!"))
        // An invalid candidate is skipped in favour of a later valid one.
        assertEquals("https://b.example", extractUrl("https://? then https://b.example"))

        assertNull(extractUrl(null))
        assertNull(extractUrl(""))
        assertNull(extractUrl("no link here, just example.com"))
        assertNull(extractUrl("ftp://example.com/file"))
        assertNull(extractUrl("notahttps://example.com"))
    }

    @Test
    fun receiverRejectsInvalidUrls() = runBlocking {
        val shown = mutableListOf<String>()
        val receive = urlReceiver { shown += it }
        receive(pack("desktop", Types.OPEN_URL, openUrl { url = "https://example.com/" }))
        assertEquals(listOf("https://example.com/"), shown)

        // Throwing is what makes the session answer Error{INVALID}.
        for (bad in listOf("", "file:///etc/passwd", "https://example.com/ x")) {
            val result = runCatching { receive(pack("desktop", Types.OPEN_URL, openUrl { url = bad })) }
            assertTrue(bad, result.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(1, shown.size)
    }
}
