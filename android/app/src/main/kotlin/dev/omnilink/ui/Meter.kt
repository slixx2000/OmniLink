package dev.omnilink.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.omnilink.R

/**
 * How far something is, from 0 to 1 (null: not known yet). Drawn as the chameleon's tongue, or with [tongue]
 * off as a plain bar. [low] (running out) is amber, and the tongue gets a hollow tip and a dotted track.
 */
@Composable
fun Meter(fraction: Float?, tongue: Boolean, low: Boolean = false) {
    val color = if (low) Amber else Mint
    val value = fraction?.coerceIn(0f, 1f)
    when {
        tongue -> Tongue(value, color, low)
        value == null -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = color, trackColor = Line)
        else -> LinearProgressIndicator({ value }, Modifier.fillMaxWidth(), color = color, trackColor = Line, drawStopIndicator = {})
    }
}

@Composable
private fun Tongue(value: Float?, color: Color, low: Boolean) {
    val head = painterResource(R.drawable.ic_tongue_head)
    // Not known yet: the tongue flicks out and back.
    val shown by if (value != null) {
        animateFloatAsState(value, label = "tongue")
    } else {
        rememberInfiniteTransition(label = "flick").animateFloat(0f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "flick")
    }
    val range = if (value == null) ProgressBarRangeInfo.Indeterminate else ProgressBarRangeInfo(value, 0f..1f)
    Canvas(Modifier.fillMaxWidth().height(24.dp).semantics { progressBarRangeInfo = range }) {
        // The head's own units: 72 x 56, the mouth at 65,27.
        val unit = size.height / 56
        val line = 5 * unit
        val radius = 6.5f * unit
        val mouth = Offset(65 * unit, 27 * unit)
        val tip = Offset(tipCentre(shown, mouth.x, size.width, radius), mouth.y)
        val end = Offset(size.width - line / 2, mouth.y)
        if (low) {
            var x = end.x
            while (x - line / 2 > tip.x + radius) {
                drawCircle(Line, line / 2, Offset(x, mouth.y))
                x -= 9 * unit
            }
        } else {
            drawLine(Line, mouth, end, line, StrokeCap.Round)
        }
        with(head) { draw(Size(72 * unit, size.height), colorFilter = ColorFilter.tint(color)) }
        if (low) {
            drawLine(color, mouth, Offset(tip.x - radius, mouth.y), line)
            drawCircle(color, radius - 1.5f * unit, tip, style = Stroke(3 * unit))
        } else {
            drawLine(color, mouth, tip, line)
            drawCircle(color, radius, tip)
        }
    }
}

/** Where the tip's centre is: just out of the mouth at 0, touching the end of the meter at 1. */
internal fun tipCentre(fraction: Float, mouth: Float, width: Float, radius: Float): Float =
    mouth + radius + (width - mouth - 2 * radius).coerceAtLeast(0f) * fraction
