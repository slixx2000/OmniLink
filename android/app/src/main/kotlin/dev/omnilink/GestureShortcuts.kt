package dev.omnilink

import dev.omnilink.protocol.v1.Gesture
import dev.omnilink.protocol.v1.RemoteInputState
import dev.omnilink.protocol.v1.remoteInput
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import dev.omnilink.protocol.v1.RemoteInput as InputEvent

/*
 * Gesture shortcuts (feature 7.3), without Android: the phone recognizes swipes, pinches and shapes on the
 * touchpad and only names them (RemoteInput.gesture); the computer's config decides what each one runs.
 * Positions in dp. Multi-finger touches are tracked by [Gestures]; this file classifies them.
 */

// Calibration knobs, in dp.
/** The fingers' centre must move this far for a three- or four-finger swipe. */
const val SWIPE_DISTANCE = 60f
/** The two fingers' spread must change this much for a pinch. */
const val PINCH_DISTANCE = 40f
/** A shape smaller than this (its longer side) is not one. */
const val SHAPE_MIN_SIZE = 40f
/** The $1 score (1 = a perfect match) a shape needs. */
const val SHAPE_MIN_SCORE = 0.8f
/** A stroke no longer than this times the distance between its ends is a line, not a shape. */
const val SHAPE_MIN_BEND = 1.2f

/** Every gesture name the protocol knows, in the order the bindings list shows them. */
val GESTURE_NAMES = listOf(3, 4).flatMap { n -> listOf("left", "right", "up", "down").map { "swipe$n-$it" } } +
    listOf("pinch-in", "pinch-out", "shape-circle", "shape-check", "shape-z")

fun gestureEvent(name: String): InputEvent = remoteInput { gesture = Gesture.newBuilder().setName(name).build() }

/** A three- or four-finger swipe whose centre moved ([dx], [dy]), named by the direction it moved most, or null. */
fun swipeName(fingers: Int, dx: Float, dy: Float): String? {
    if (fingers !in 3..4 || maxOf(abs(dx), abs(dy)) < SWIPE_DISTANCE) return null
    val direction = if (abs(dx) >= abs(dy)) (if (dx > 0) "right" else "left") else (if (dy > 0) "down" else "up")
    return "swipe$fingers-$direction"
}

/** A two-finger move is a pinch when the spread changes more than the centre moves; otherwise it scrolls. */
fun isPinch(spreadChange: Float, centreMove: Float) = abs(spreadChange) > centreMove

/** The pinch for a spread that changed by [spreadChange] in all, or null under [PINCH_DISTANCE]. */
fun pinchName(spreadChange: Float): String? = when {
    spreadChange <= -PINCH_DISTANCE -> "pinch-in"
    spreadChange >= PINCH_DISTANCE -> "pinch-out"
    else -> null
}

/** The computer's bindings, gesture name to label, from its last RemoteInputState. */
fun gestureBindings(state: RemoteInputState?): Map<String, String> =
    state?.gesturesList?.associate { it.gesture to it.label }.orEmpty()

/** What the touchpad shows when [name] is sent. */
fun gestureFeedback(name: String, bindings: Map<String, String>) = bindings[name] ?: "Not bound"

/** "Three fingers left", "Pinch in", "Draw a circle". */
fun gestureTitle(name: String): String = when {
    name.startsWith("swipe") -> (if (name[5] == '3') "Three" else "Four") + " fingers " + name.substringAfter('-')
    name == "pinch-in" -> "Pinch in"
    name == "pinch-out" -> "Pinch out"
    name == "shape-check" -> "Draw a check mark"
    name == "shape-z" -> "Draw a Z"
    name.startsWith("shape-") -> "Draw a " + name.substringAfter('-')
    else -> name
}

data class Pt(val x: Float, val y: Float)

/**
 * A $1-style unistroke recognizer (Wobbrock et al. 2007): resample to [POINTS] evenly spaced points, scale
 * uniformly (so a line stays a line), move the centroid to the origin and take the mean distance to each
 * template. No rotation to an indicative angle: a check and a Z mean something only the right way up, so a
 * stroke is only tried within [TILT] of upright. A circle has templates for both directions and eight
 * starting points, since $1 compares points in drawing order.
 */
object ShapeMatcher {
    private const val POINTS = 64
    private const val TILT = 15.0
    private val tilts = (-3..3).map { it * TILT / 3 * PI / 180 }
    private val halfDiagonal = 0.5f * sqrt(2f)

    private val templates: List<Pair<String, List<Pt>>> = buildList {
        for (start in 0 until 8) for (dir in listOf(1, -1)) {
            add("shape-circle" to (0..32).map { i ->
                val a = start * PI / 4 + dir * 2 * PI * i / 32
                Pt(cos(a).toFloat(), sin(a).toFloat())
            })
        }
        // Screen coordinates: y grows downwards.
        add("shape-check" to listOf(Pt(0f, 0.55f), Pt(0.35f, 1f), Pt(1f, 0f)))
        add("shape-check" to listOf(Pt(0f, 0.7f), Pt(0.25f, 1f), Pt(1f, 0f)))
        add("shape-z" to listOf(Pt(0f, 0f), Pt(1f, 0f), Pt(0f, 1f), Pt(1f, 1f)))
    }.map { (name, path) -> name to normalize(path) }

    /** The shape [stroke] is, or null when it is too small or like none of them. */
    fun recognize(stroke: List<Pt>): String? {
        if (stroke.size < 8) return null
        val w = stroke.maxOf { it.x } - stroke.minOf { it.x }
        val h = stroke.maxOf { it.y } - stroke.minOf { it.y }
        if (maxOf(w, h) < SHAPE_MIN_SIZE) return null
        // $1 scores a straight line close to a check's long stroke, so lines are ruled out first.
        val ends = hypot(stroke.last().x - stroke[0].x, stroke.last().y - stroke[0].y)
        if (length(stroke) <= SHAPE_MIN_BEND * ends) return null
        val candidate = normalize(stroke)
        val (name, distance) = templates
            .map { (name, t) -> name to tilts.minOf { a -> distance(rotate(candidate, a), t) } }
            .minBy { it.second }
        return name.takeIf { score(distance) >= SHAPE_MIN_SCORE }
    }

    /** The best score [stroke] gets against [name]'s templates, for tests and tuning. */
    fun score(stroke: List<Pt>, name: String): Float {
        val candidate = normalize(stroke)
        return score(templates.filter { it.first == name }.minOf { (_, t) -> tilts.minOf { a -> distance(rotate(candidate, a), t) } })
    }

    private fun score(distance: Float) = 1 - distance / halfDiagonal

    private fun normalize(path: List<Pt>): List<Pt> {
        val points = resample(path)
        val size = maxOf(points.maxOf { it.x } - points.minOf { it.x }, points.maxOf { it.y } - points.minOf { it.y }, 1e-6f)
        val cx = points.sumOf { it.x.toDouble() }.toFloat() / points.size
        val cy = points.sumOf { it.y.toDouble() }.toFloat() / points.size
        return points.map { Pt((it.x - cx) / size, (it.y - cy) / size) }
    }

    private fun resample(path: List<Pt>): List<Pt> {
        val step = length(path) / (POINTS - 1)
        val out = mutableListOf(path[0])
        var prev = path[0]
        var carried = 0f
        var i = 1
        while (i < path.size) {
            val next = path[i]
            val d = hypot(next.x - prev.x, next.y - prev.y)
            if (d > 0 && carried + d >= step) {
                val t = (step - carried) / d
                prev = Pt(prev.x + t * (next.x - prev.x), prev.y + t * (next.y - prev.y))
                out += prev
                carried = 0f
            } else {
                carried += d
                prev = next
                i++
            }
        }
        while (out.size < POINTS) out += path.last()
        return out.take(POINTS)
    }

    private fun length(path: List<Pt>) = path.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) }.sum()

    private fun rotate(points: List<Pt>, angle: Double): List<Pt> {
        if (angle == 0.0) return points
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        return points.map { Pt(it.x * c - it.y * s, it.x * s + it.y * c) }
    }

    private fun distance(a: List<Pt>, b: List<Pt>) = a.indices.sumOf { hypot(a[it].x - b[it].x, a[it].y - b[it].y).toDouble() }.toFloat() / a.size
}
