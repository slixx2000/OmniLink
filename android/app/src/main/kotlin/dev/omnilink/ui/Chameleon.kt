package dev.omnilink.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

// Feature 4.11: the mark as animated ASCII art. The same drawing and timings are in the desktop app's Chameleon.qml;
// change both together.

/** What the chameleon is doing. */
enum class Mood { IDLE, SEARCHING, FOUND, ASLEEP }

/** One frame: where the eye looks (-1 back, 0 ahead, 1 forward), closed, tongue length (0-4), z's over its head (0-3). */
data class Pose(val eye: Int = 0, val closed: Boolean = false, val tongue: Int = 0, val z: Int = 0)

private val TONGUE = listOf("", "-", "~-", "~~~", "~~~~*")
private val ZS = listOf("", "  z", "  z Z", "  z Z z")
const val CHAMELEON_WIDTH = 24

/** The drawing in [pose]: seven lines, each [CHAMELEON_WIDTH] wide, so nothing around it moves between frames. */
fun art(pose: Pose): String = listOf(
    "           /`." + ZS[pose.z],
    "      .--~'   `.",
    "    .'" + " ".repeat(6 + pose.eye) + (if (pose.closed) "(-)" else "(o)") + " ".repeat(1 - pose.eye) + "`.",
    "   /             _>" + TONGUE[pose.tongue],
    "  |   ._____.--''",
    " (@)-' /|     |\\",
    "o======''=====''======o",
).joinToString("\n") { it.padEnd(CHAMELEON_WIDTH) }

private val blink = Pose(closed = true)
private val flick = (1..4).map { Pose(tongue = it) to 60L } + (Pose(tongue = 4) to 280L) + (3 downTo 1).map { Pose(tongue = it) to 50L }

/** Each mood's loop: poses and how long each shows, in milliseconds. The first pose is the still one. */
fun timeline(mood: Mood): List<Pair<Pose, Long>> = when (mood) {
    Mood.IDLE -> listOf(Pose() to 3_800L, blink to 150L, Pose() to 2_600L, blink to 120L, Pose() to 110L, blink to 120L)
    Mood.SEARCHING -> listOf(Pose() to 1_100L, Pose(eye = -1) to 900L, Pose() to 400L, Pose(eye = 1) to 900L, blink to 140L, Pose() to 700L) +
        flick + listOf(Pose(eye = 1) to 700L, Pose() to 500L, Pose(eye = -1) to 700L)
    Mood.FOUND -> listOf(Pose(eye = 1) to 500L) + flick + listOf(Pose() to 3_000L, blink to 150L)
    Mood.ASLEEP -> (0..3).map { Pose(closed = true, z = it) to 700L } + (Pose(closed = true) to 1_200L)
}

/**
 * The animated ASCII chameleon. Decorative, so hidden from screen readers. A change of [color] (a state change, or the
 * computer's theme switching) sweeps across it left to right. Still when the system's animations are off.
 */
@Composable
fun Chameleon(mood: Mood, modifier: Modifier = Modifier, color: Color = Mint) {
    val context = LocalContext.current
    val still = remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    var pose by remember { mutableStateOf(timeline(mood).first().first) }
    LaunchedEffect(mood, still) {
        pose = timeline(mood).first().first
        if (still) return@LaunchedEffect
        while (true) for ((next, ms) in timeline(mood)) {
            pose = next
            delay(ms)
        }
    }
    var from by remember { mutableStateOf(color) }
    val sweep = remember { Animatable(1f) }
    LaunchedEffect(color) {
        if (color != from && !still) {
            sweep.snapTo(0f)
            sweep.animateTo(1f, tween(700, easing = LinearEasing))
        }
        from = color
    }
    val p = sweep.value
    val style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, lineHeight = 15.sp, fontFeatureSettings = "liga 0, calt 0")
    Text(
        art(pose),
        modifier.clearAndSetSemantics {},
        style = if (p >= 1f) style.copy(color = color)
        else style.copy(brush = Brush.horizontalGradient(0f to color, p to color, p to from, 1f to from)),
        softWrap = false,
    )
}
