package dev.omnilink.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.omnilink.R

// Contrast against Ink (the background) in brackets; all text colours pass 4.5:1 on every surface.
val Ink = Color(0xFF0D1110)
val Panel = Color(0xFF151B19) // cards
val Raised = Color(0xFF1C2421) // dialogs, fields
val Line = Color(0xFF2A3430) // hairlines, decorative only
val Mint = Color(0xFF7CE3B6) // accent, the logo's mint (12.2:1)
val Paper = Color(0xFFE6EDE9) // text (16.0:1)
val Dim = Color(0xFF8FA39A) // secondary text (7.1:1, 6.0:1 on Raised)
val Amber = Color(0xFFF2C66D) // connecting (11.8:1)
val Coral = Color(0xFFFF8A80) // errors, disconnected (8.3:1)
// The second accent, used sparingly: plugin glyphs and the drawer's selected item. From the mint by the golden
// rule (hue +270°, brightness +61%, saturation −40%), so it sits with the mint instead of fighting it
// (18.2:1 on Ink, 16.7:1 on Panel, 14.2:1 on CreamTint).
val Cream = Color(0xFFFBFFBA)
val CreamTint = Color(0xFF252921) // Ink with 10% Cream
val MintTint = Color(0xFF173A2F) // a pressed touchpad button (Paper 10.5:1, Mint 8.0:1, Dim 4.7:1 on it)
private val Edge = Color(0xFF617069) // control outlines (3.0:1 or more, the non-text minimum)

/** Headings, labels, codes, addresses and status lines. */
val Mono = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
)

private val colors = darkColorScheme(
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
    MaterialTheme(colorScheme = colors, typography = type, shapes = shapes, content = content)
