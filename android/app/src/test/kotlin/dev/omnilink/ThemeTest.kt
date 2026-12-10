package dev.omnilink

import androidx.compose.ui.graphics.Color
import dev.omnilink.ui.Palette
import dev.omnilink.ui.Palette.Companion.contrast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {
    private fun Palette.readsEverywhere() {
        for (text in listOf(paper, mint, dim, amber, coral, cream)) {
            for (surface in listOf(ink, panel, raised, mintTint)) {
                assertTrue("$text on $surface: ${contrast(text, surface)}", contrast(text, surface) >= 4.4f)
            }
        }
        assertTrue(contrast(edge, ink) >= 3f)
        assertTrue("cards set apart: ${contrast(panel, ink)}", contrast(panel, ink) >= 1.13f)
    }

    @Test
    fun theGoldenRuleTakesTheMintToTheCream() {
        val cream = Palette.golden(Color(0xFF7CE3B6))
        val want = Color(0xFFFBFFBA)
        for ((a, b) in listOf(cream.red to want.red, cream.green to want.green, cream.blue to want.blue)) {
            assertEquals(b, a, 1.5f / 255)
        }
    }

    @Test
    fun followsADarkTheme() {
        val p = Palette.from("#121212", "#bebebe", "#e68e0d", "#D35F5F")!! // Omarchy's matte-black
        assertEquals(Color(0xFF121212), p.ink)
        assertEquals(Color(0xFFE68E0D), p.mint) // already reads: kept as it is
        assertFalse(p.light)
        p.readsEverywhere()
    }

    @Test
    fun followsALightThemeWithAWeakAccent() {
        val p = Palette.from("#fafafa", "#202020", "#ffd866", "")!!
        assertTrue(p.light)
        assertTrue(p.mint != Color(0xFFFFD866)) // a pale yellow cannot be text on white: darkened
        p.readsEverywhere()
    }

    @Test
    fun noUsableThemeIsNull() {
        assertNull(Palette.from("", "", "", "")) // the computer has no theme
        assertNull(Palette.from("#121212", "white", "#e68e0d", ""))
        assertNull(Palette.from("#121212", "#151515", "#e68e0d", "")) // text that cannot be read
        Palette.Default.readsEverywhere()
    }
}
