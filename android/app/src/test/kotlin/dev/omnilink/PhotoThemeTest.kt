package dev.omnilink

import dev.omnilink.net.FileSource
import dev.omnilink.net.offerFor
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Feature 7.4 without Android: colours picked from pixels, their names, the refusals, and the offer. */
class PhotoThemeTest {
    private val hex = Regex("#[0-9a-f]{6}")

    private fun image(size: Int = 96 * 96, pixel: (Int) -> Int) = IntArray(size) { 0xFF000000.toInt() or pixel(it) }

    @Test
    fun twoColoursInPopulationOrder() {
        // 30% orange, 70% blue: blue first.
        val pixels = image { if (it % 10 < 3) 0xE8772E else 0x1F4E79 }
        assertEquals(listOf("#1f4e79", "#e8772e"), PhotoPalette.extract(pixels))
    }

    @Test
    fun keepsAVividMinority() {
        // A grey street with a little noise, and a red umbrella on 1% of it.
        val pixels = image { i ->
            val (x, y) = i % 96 to i / 96
            if (x in 40..49 && y in 40..48) 0xD62828
            else (0x70 + (x * 7 + y * 13) % 24).let { (it shl 16) or (it shl 8) or it }
        }
        val colors = PhotoPalette.extract(pixels)
        assertTrue(colors.toString(), colors.any { PhotoPalette.name(it).endsWith("red") })
        assertFalse(PhotoPalette.name(colors.first()).endsWith("red"))
    }

    @Test
    fun alwaysOneToEightValidColoursAndDeterministic() {
        var seed = 12345
        val noisy = image { seed = seed * 1103515245 + 12345; seed ushr 8 and 0xFFFFFF }
        for (pixels in listOf(noisy, image { 0x123456 }, IntArray(10) /* all transparent */)) {
            val colors = PhotoPalette.extract(pixels)
            assertTrue(colors.toString(), colors.size in 1..8 && colors.all { hex.matches(it) })
            assertEquals(colors, PhotoPalette.extract(pixels.copyOf()))
        }
    }

    @Test
    fun namesColours() {
        assertEquals("red", PhotoPalette.name("#ff0000"))
        assertEquals("deep teal", PhotoPalette.name("#0f4f4f"))
        assertEquals("black", PhotoPalette.name("#050505"))
        assertTrue(PhotoPalette.name("#1f4e79").endsWith("blue"))
    }

    @Test
    fun refusalsInWords() {
        assertEquals("This computer has no themes to switch; only Omarchy so far.", themeRefusal("unsupported"))
        assertEquals("The computer is locked.", themeRefusal("locked"))
        assertTrue(themeRefusal("off").contains("Allow remote input"))
        assertEquals("disk full", themeRefusal("disk full"))
    }

    @Test
    fun theOfferCarriesTheColours() {
        val source = object : FileSource {
            override val name = "theme-photo.jpg"
            override val mimeType = "image/jpeg"
            override val theme = listOf("#112233", "#ddeeff")
            override fun open(offset: Long): InputStream = InputStream.nullInputStream()
            override fun close() {}
        }
        val offer = offerFor("t1", source, 0, ByteArray(32))
        assertTrue(offer.hasTheme())
        assertEquals(listOf("#112233", "#ddeeff"), offer.theme.colorsList)
        assertFalse(offerFor("t2", object : FileSource by source { override val theme: List<String>? = null }, 0, ByteArray(32)).hasTheme())
    }
}
