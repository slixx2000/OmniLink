package dev.omnilink

import dev.omnilink.protocol.v1.RemoteInput
import dev.omnilink.protocol.v1.gestureBinding
import dev.omnilink.protocol.v1.remoteInputState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Feature 7.3: swipes, pinches and shapes, without Android. */
class GesturesTest {
    private val none = emptyList<RemoteInput>()

    /** [fingers] land 60 dp apart, move together by ([dx], [dy]) in ten steps, then lift; everything sent. */
    private fun swipe(fingers: Int, dx: Float, dy: Float): List<RemoteInput> {
        val g = Gestures()
        val out = mutableListOf<RemoteInput>()
        (1..fingers).forEach { out += g.down(it.toLong(), 100f + it * 60f, 300f, it.toLong()) }
        for (step in 1..10) (1..fingers).forEach {
            out += g.move(it.toLong(), 100f + it * 60f + dx * step / 10, 300f + dy * step / 10, 10L + step * 16)
        }
        (1..fingers).forEach { out += g.up(it.toLong(), 300L + it) }
        return out
    }

    @Test
    fun swipesAreNamedByFingersAndDirection() {
        for (n in 3..4) {
            assertEquals(listOf(gestureEvent("swipe$n-left")), swipe(n, -120f, 10f))
            assertEquals(listOf(gestureEvent("swipe$n-right")), swipe(n, 120f, -20f))
            assertEquals(listOf(gestureEvent("swipe$n-up")), swipe(n, 15f, -100f))
            assertEquals(listOf(gestureEvent("swipe$n-down")), swipe(n, 0f, 100f))
        }
    }

    @Test
    fun shortOrStillThreeFingersSendNothing() {
        // No pointer motion, scroll or click while three fingers are down, and no swipe under the distance.
        assertEquals(none, swipe(3, SWIPE_DISTANCE - 5, 0f))
        assertEquals(none, swipe(3, 0f, 0f))
        assertEquals(none, swipe(5, 200f, 0f))
        assertNull(swipeName(2, 200f, 0f))
    }

    @Test
    fun liftingOneFingerFirstDoesNotChangeTheSwipe() {
        val g = Gestures()
        (1..3).forEach { g.down(it.toLong(), it * 60f, 300f, 0) }
        (1..3).forEach { g.move(it.toLong(), it * 60f + 100f, 300f, 50) }
        assertEquals(none, g.up(1, 100))
        // The two left behind slide back: the swipe was already measured.
        (2..3).forEach { g.move(it.toLong(), it * 60f, 300f, 120) }
        assertEquals(none, g.up(2, 130))
        assertEquals(listOf(gestureEvent("swipe3-right")), g.up(3, 140))
    }

    /** Two fingers on a horizontal line, their spread changed by [change] and centre moved by [shift]. */
    private fun twoFingers(change: Float, shift: Float): List<RemoteInput> {
        val g = Gestures()
        val out = mutableListOf<RemoteInput>()
        out += g.down(1, 100f, 300f, 0)
        out += g.down(2, 200f, 300f, 5)
        for (step in 1..10) {
            val c = change * step / 10 / 2
            val s = shift * step / 10
            out += g.move(1, 100f - c, 300f + s, 10L + step * 16)
            out += g.move(2, 200f + c, 300f + s, 12L + step * 16)
        }
        out += g.up(1, 300)
        out += g.up(2, 301)
        return out
    }

    @Test
    fun pinchesAreTheSpreadChangingMoreThanTheCentre() {
        assertEquals(listOf(gestureEvent("pinch-out")), twoFingers(80f, 10f))
        assertEquals(listOf(gestureEvent("pinch-in")), twoFingers(-70f, 0f))
        // Too small a pinch is nothing, not a scroll or a right click.
        assertEquals(none, twoFingers(PINCH_DISTANCE - 10, 0f))
        // Moving together is still a scroll, however much the fingers drift apart on the way.
        val scroll = twoFingers(20f, 80f)
        assert(scroll.isNotEmpty() && scroll.all { it.eventCase == RemoteInput.EventCase.SCROLL })
    }

    @Test
    fun bindingsAndFeedback() {
        val bindings = gestureBindings(remoteInputState {
            gestures += gestureBinding { gesture = "swipe3-right"; label = "Next workspace" }
        })
        assertEquals("Next workspace", gestureFeedback("swipe3-right", bindings))
        assertEquals("Not bound", gestureFeedback("pinch-in", bindings))
        assertEquals(emptyMap<String, String>(), gestureBindings(null))
        assertEquals("Three fingers right", gestureTitle("swipe3-right"))
        assertEquals("Draw a circle", gestureTitle("shape-circle"))
        assertEquals(13, GESTURE_NAMES.size)
        assertEquals("pinch-out", gestureEvent("pinch-out").gesture.name)
    }

    // Shapes, in dp, screen coordinates (y down).

    private fun polyline(vararg corners: Pair<Float, Float>, steps: Int = 20) = corners.toList().zipWithNext { (ax, ay), (bx, by) ->
        (0 until steps).map { Pt(ax + (bx - ax) * it / steps, ay + (by - ay) * it / steps) }
    }.flatten() + Pt(corners.last().first, corners.last().second)

    private fun circle(start: Double, clockwise: Boolean, rx: Float = 100f, ry: Float = 100f, turns: Double = 1.0) = (0..60).map {
        val a = start + (if (clockwise) 1 else -1) * 2 * PI * turns * it / 60
        Pt(300f + rx * cos(a).toFloat(), 300f + ry * sin(a).toFloat())
    }

    private fun List<Pt>.noisy(amount: Float, seed: Int = 1): List<Pt> {
        val r = Random(seed)
        return map { Pt(it.x + (r.nextFloat() - 0.5f) * 2 * amount, it.y + (r.nextFloat() - 0.5f) * 2 * amount) }
    }

    @Test
    fun circlesAnyWayRoundAndFromAnywhere() {
        for (start in listOf(0.0, 1.0, 2.5, 4.0, -PI / 2)) for (clockwise in listOf(true, false)) {
            assertEquals("start $start clockwise $clockwise", "shape-circle", ShapeMatcher.recognize(circle(start, clockwise)))
        }
        // An oval, a little past closed, wobbly and small.
        assertEquals("shape-circle", ShapeMatcher.recognize(circle(0.7, true, 60f, 40f, 1.08).noisy(4f)))
    }

    @Test
    fun checkAndZ() {
        assertEquals("shape-check", ShapeMatcher.recognize(polyline(0f to 100f, 60f to 160f, 200f to 0f)))
        // Larger, steeper and noisy.
        assertEquals("shape-check", ShapeMatcher.recognize(polyline(50f to 420f, 140f to 520f, 380f to 140f).noisy(6f, 2)))
        assertEquals("shape-z", ShapeMatcher.recognize(polyline(0f to 0f, 200f to 0f, 0f to 200f, 200f to 200f)))
        // A narrower Z with sloppy corners.
        assertEquals("shape-z", ShapeMatcher.recognize(polyline(10f to 20f, 150f to 0f, 0f to 230f, 160f to 220f).noisy(5f, 3)))
    }

    @Test
    fun orientationMatters() {
        // An upside-down check (a V the other way up) and a mirrored Z (an S-like N) are not shapes.
        assertNull(ShapeMatcher.recognize(polyline(0f to 60f, 60f to 0f, 200f to 160f)))
        assertNull(ShapeMatcher.recognize(polyline(200f to 0f, 0f to 0f, 200f to 200f, 0f to 200f)))
    }

    @Test
    fun linesScribblesAndDotsAreRejected() {
        assertNull(ShapeMatcher.recognize(polyline(0f to 0f, 300f to 0f)))
        assertNull(ShapeMatcher.recognize(polyline(0f to 300f, 300f to 0f)))
        assertNull(ShapeMatcher.recognize(polyline(0f to 0f, 0f to 300f).noisy(5f)))
        val r = Random(7)
        assertNull(ShapeMatcher.recognize((0..40).map { Pt(r.nextFloat() * 300, r.nextFloat() * 300) }))
        assertNull(ShapeMatcher.recognize(circle(0.0, true, 10f, 10f)))
        assertNull(ShapeMatcher.recognize(listOf(Pt(0f, 0f), Pt(100f, 100f))))
    }
}
