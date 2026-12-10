package dev.omnilink.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.omnilink.R

/**
 * Every colour the app draws with. [Default] is OmniLink's own; [from] follows a computer's desktop theme (4.10).
 * Contrast against Ink (the background) in brackets for [Default]; all text colours pass 4.5:1 on every surface,
 * and [from] keeps that by moving a colour toward the text until it does.
 */
data class Palette(
    val ink: Color,
    val panel: Color, // cards
    val raised: Color, // dialogs, fields
    val line: Color, // hairlines, decorative only
    val mint: Color, // accent, the logo's mint (12.8:1)
    val paper: Color, // text (16.5:1)
    val dim: Color, // secondary text (7.3:1, 5.8:1 on Raised)
    val amber: Color, // connecting (12.4:1)
    val coral: Color, // errors, disconnected (8.7:1)
    // The second accent, used sparingly: plugin glyphs and the drawer's selected item. From the mint by the golden
    // rule (hue +270°, brightness +61%, saturation −40%), so it sits with the mint instead of fighting it
    // (19.1:1 on Ink, 15.4:1 on CreamTint). A followed theme uses its text colour.
    val cream: Color,
    val creamTint: Color, // Ink with 10% Cream
    val mintTint: Color, // a pressed touchpad button (Paper 11.6:1, Mint 9.0:1, Dim 5.1:1 on it)
    val edge: Color, // control outlines (3.0:1 or more, the non-text minimum)
) {
    val light get() = ink.luminance() > 0.4f

    companion object {
        val Default = Palette(
            // "Graphite" (picked 2026-12-10): neutral greys, so the mint is the only colour on screen.
            ink = Color(0xFF08090A),
            panel = Color(0xFF17191C),
            raised = Color(0xFF1F2225),
            line = Color(0xFF2A2D31),
            mint = Color(0xFF7CE3B6),
            paper = Color(0xFFE8EAEC),
            dim = Color(0xFF979DA2),
            amber = Color(0xFFF2C66D),
            coral = Color(0xFFFF8A80),
            cream = Color(0xFFFBFFBA),
            creamTint = Color(0xFF20221C),
            mintTint = Color(0xFF1D3029),
            edge = Color(0xFF626364),
        )

        /** A computer's theme ("#rrggbb" colours, [red] may be empty), or null if it has none. */
        fun from(background: String, foreground: String, accent: String, red: String): Palette? {
            val bg = hex(background) ?: return null
            val fg = hex(foreground) ?: return null
            val accentColor = hex(accent) ?: return null
            if (contrast(fg, bg) < 4.5f) return null // not a usable theme
            val panel = lerp(bg, fg, 0.06f)
            val raised = lerp(bg, fg, 0.10f)
            val mintTint = lerp(bg, accentColor, 0.18f)
            val surfaces = listOf(bg, panel, raised, mintTint)
            // Moved toward the text until it reads on every surface.
            fun readable(color: Color) = (0..20).map { lerp(color, fg, it / 20f) }
                .firstOrNull { c -> surfaces.all { contrast(c, it) >= 4.5f } } ?: fg
            return Palette(
                ink = bg,
                panel = panel,
                raised = raised,
                line = lerp(bg, fg, 0.16f),
                mint = readable(accentColor),
                paper = fg,
                dim = readable(lerp(fg, bg, 0.35f)),
                amber = readable(Default.amber),
                coral = readable(hex(red) ?: Default.coral),
                cream = fg,
                creamTint = raised,
                mintTint = mintTint,
                edge = (6..20).map { lerp(bg, fg, it / 20f) }.firstOrNull { contrast(it, bg) >= 3f } ?: fg,
            )
        }

        private fun hex(value: String): Color? =
            if (Regex("#[0-9a-fA-F]{6}").matches(value)) Color(0xFF000000 or value.substring(1).toLong(16)) else null

        /** WCAG contrast ratio. */
        fun contrast(a: Color, b: Color): Float {
            val (x, y) = a.luminance() to b.luminance()
            return (maxOf(x, y) + 0.05f) / (minOf(x, y) + 0.05f)
        }
    }
}

/** The palette in use; [dev.omnilink.OmniLinkApp] swaps it when the followed theme changes. Compose state, so the UI redraws. */
var palette by mutableStateOf(Palette.Default)

val Ink get() = palette.ink
val Panel get() = palette.panel
val Raised get() = palette.raised
val Line get() = palette.line
val Mint get() = palette.mint
val Paper get() = palette.paper
val Dim get() = palette.dim
val Amber get() = palette.amber
val Coral get() = palette.coral
val Cream get() = palette.cream
val CreamTint get() = palette.creamTint
val MintTint get() = palette.mintTint
private val Edge get() = palette.edge

/** Headings, labels, codes, addresses and status lines. */
val Mono = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
)

private fun colors(p: Palette) = (if (p.light) lightColorScheme() else darkColorScheme()).copy(
    primary = Mint,
    onPrimary = Ink,
    primaryContainer = MintTint,
    onPrimaryContainer = Mint,
    secondary = Mint,
    onSecondary = Ink,
    secondaryContainer = MintTint,
    onSecondaryContainer = Mint,
    tertiary = Amber,
    background = Ink,
    onBackground = Paper,
    surface = Ink,
    onSurface = Paper,
    surfaceVariant = Raised,
    onSurfaceVariant = Dim,
    surfaceContainerLowest = Ink,
    surfaceContainerLow = Panel,
    surfaceContainer = Panel,
    surfaceContainerHigh = Raised,
    surfaceContainerHighest = Raised,
    outline = Edge,
    outlineVariant = Line,
    error = Coral,
    onError = Ink,
)

private fun mono(size: Int, weight: FontWeight = FontWeight.Normal, line: Int = size + 6) =
    TextStyle(fontFamily = Mono, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp)

private fun sans(size: Int, line: Int) = TextStyle(fontFamily = FontFamily.Default, fontSize = size.sp, lineHeight = line.sp)

// Monospace for everything short; explanations stay in the system sans, which reads better at body size.
private val type = Typography(
    displaySmall = mono(36, FontWeight.Bold, 44),
    headlineSmall = mono(22, FontWeight.Bold, 28),
    titleLarge = mono(20, FontWeight.Bold, 26),
    titleMedium = mono(16, FontWeight.Bold, 22),
    titleSmall = mono(14, FontWeight.Bold, 20),
    bodyLarge = sans(16, 24),
    bodyMedium = sans(14, 20),
    bodySmall = sans(13, 18),
    labelLarge = mono(14, FontWeight.Bold, 20),
    labelMedium = mono(12, line = 16),
    labelSmall = mono(11, line = 16),
)

private val shapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

@Composable
fun OmniLinkTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = colors(palette), typography = type, shapes = shapes, content = content)
