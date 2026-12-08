package dev.omnilink

import android.view.KeyEvent
import dev.omnilink.protocol.v1.MouseButton
import dev.omnilink.protocol.v1.PresentationKey
import dev.omnilink.protocol.v1.RemoteInput
import dev.omnilink.protocol.v1.remoteInputState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The touchpad's gestures, the motion coalescer and the volume keys, without Android. */
class RemoteInputTest {
    private val leftClick = listOf(buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, true), buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, false))
    private val rightClick = listOf(buttonEvent(MouseButton.MOUSE_BUTTON_RIGHT, true), buttonEvent(MouseButton.MOUSE_BUTTON_RIGHT, false))

    private fun List<RemoteInput>.cases() = map { it.eventCase }

    @Test
    fun tapIsLeftClick() {
        val g = Gestures()
        assertEquals(emptyList<RemoteInput>(), g.down(1, 100f, 100f, 0))
        // A wobble within the slop is still a tap.
        assertEquals(emptyList<RemoteInput>(), g.move(1, 103f, 102f, 50))
        assertEquals(leftClick, g.up(1, 120))
    }

    @Test
    fun slowTouchOrMoveIsNoClick() {
        val g = Gestures()
        g.down(1, 100f, 100f, 0)
        assertEquals(emptyList<RemoteInput>(), g.up(1, TAP_MS + 1))
        g.down(1, 100f, 100f, 10_000)
        g.move(1, 140f, 100f, 10_050)
        assertEquals(emptyList<RemoteInput>(), g.up(1, 10_100))
    }

    @Test
    fun oneFingerMovesWithAcceleration() {
        val g = Gestures()
        g.down(1, 0f, 0f, 0)
        val first = g.move(1, 20f, 0f, 100)
        assertEquals(listOf(RemoteInput.EventCase.MOTION), first.cases())
        // Slow: the whole movement since the touch, at near the resting gain.
        assertEquals(20f * gain(0.2f), first[0].motion.dx, 0.001f)
        assertEquals(0f, first[0].motion.dy, 0.001f)
        // The same distance faster goes further.
        val fast = g.move(1, 40f, 0f, 104)
        assertTrue(fast[0].motion.dx > first[0].motion.dx)
        assertEquals(MAX_GAIN, gain(100f), 0f)
        // Back the other way is negative.
        assertTrue(g.move(1, 30f, -5f, 200)[0].motion.dx < 0)
    }

    @Test
    fun twoFingerTapIsRightClick() {
        val g = Gestures()
        g.down(1, 100f, 100f, 0)
        g.down(2, 160f, 100f, 20)
        assertEquals(emptyList<RemoteInput>(), g.up(1, 100))
        assertEquals(rightClick, g.up(2, 110))
    }

    @Test
    fun twoFingersScrollWithTheContent() {
        val g = Gestures()
        g.down(1, 100f, 100f, 0)
        g.down(2, 160f, 100f, 10)
        // Both fingers up 30 dp: the centre moves after the second finger's move too.
        assertEquals(emptyList<RemoteInput>(), g.move(1, 100f, 95f, 30))
        val scroll = g.move(2, 160f, 70f, 40) + g.move(1, 100f, 70f, 50)
        assertTrue(scroll.all { it.eventCase == RemoteInput.EventCase.SCROLL })
        // Fingers moving up scroll down (positive), as on a phone screen; no pointer motion.
        assertEquals(30f * SCROLL_GAIN, scroll.sumOf { it.scroll.dy.toDouble() }.toFloat(), 0.001f)
        assertEquals(0f, scroll.sumOf { it.scroll.dx.toDouble() }.toFloat(), 0.001f)
        // A scroll is not a right click, and the finger left behind does not move the pointer.
        assertEquals(emptyList<RemoteInput>(), g.up(1, 60))
        assertEquals(emptyList<RemoteInput>(), g.move(2, 160f, 20f, 70))
        assertEquals(emptyList<RemoteInput>(), g.up(2, 80))
    }

    @Test
    fun doubleTapHoldAndMoveDrags() {
        val g = Gestures()
        g.down(1, 100f, 100f, 0)
        assertEquals(leftClick, g.up(1, 80))
        g.down(1, 102f, 101f, 200)
        // Held still: nothing yet.
        assertEquals(emptyList<RemoteInput>(), g.move(1, 104f, 101f, 600))
        val start = g.move(1, 130f, 101f, 700)
        assertEquals(listOf(RemoteInput.EventCase.BUTTON, RemoteInput.EventCase.MOTION), start.cases())
        assertEquals(buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, true), start[0])
        // A second finger while dragging is ignored.
        assertEquals(emptyList<RemoteInput>(), g.down(2, 200f, 200f, 750))
        assertEquals(listOf(RemoteInput.EventCase.MOTION), g.move(1, 160f, 101f, 800).cases())
        assertEquals(emptyList<RemoteInput>(), g.up(2, 850))
        assertEquals(listOf(buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, false)), g.up(1, 900))
    }

    @Test
    fun doubleTapIsTwoClicks() {
        val g = Gestures()
        g.down(1, 100f, 100f, 0)
        assertEquals(leftClick, g.up(1, 80))
        g.down(1, 100f, 100f, 200)
        assertEquals(leftClick, g.up(1, 280))
    }

    @Test
    fun lateOrDistantSecondTouchOnlyMoves() {
        val g = Gestures()
        g.down(1, 100f, 100f, 0)
        g.up(1, 80)
        g.down(1, 100f, 100f, 80 + DOUBLE_TAP_MS + 1)
        assertEquals(listOf(RemoteInput.EventCase.MOTION), g.move(1, 150f, 100f, 500).cases())
        g.up(1, 600)

        g.down(1, 100f, 100f, 1_000)
        g.up(1, 1_050)
        g.down(1, 100f + DOUBLE_TAP_SLOP + 10, 100f, 1_100)
        assertEquals(listOf(RemoteInput.EventCase.MOTION), g.move(1, 250f, 100f, 1_200).cases())
    }

    @Test
    fun cancelReleasesAHeldButton() {
        val g = Gestures()
        assertEquals(emptyList<RemoteInput>(), g.cancel())
        g.down(1, 100f, 100f, 0)
        g.up(1, 50)
        g.down(1, 100f, 100f, 100)
        g.move(1, 150f, 100f, 150)
        assertEquals(listOf(buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, false)), g.cancel())
        assertEquals(emptyList<RemoteInput>(), g.cancel())
    }

    @Test
    fun coalescerSumsMotionAndKeepsOrder() {
        val c = Coalescer()
        val g = Gestures()
        g.down(1, 0f, 0f, 0)
        val moves = (1..10).flatMap { g.move(1, it * 10f, it * 5f, it * 8L) }
        assertEquals(10, moves.size)
        assertEquals(emptyList<RemoteInput>(), moves.flatMap(c::add))
        val sent = c.take()
        assertEquals(1, sent.size)
        assertEquals(moves.sumOf { it.motion.dx.toDouble() }.toFloat(), sent[0].motion.dx, 0.01f)
        assertEquals(moves.sumOf { it.motion.dy.toDouble() }.toFloat(), sent[0].motion.dy, 0.01f)
        assertEquals(emptyList<RemoteInput>(), c.take())

        // A click goes out at once, after the motion pending before it.
        c.add(moves[0])
        val click = buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, true)
        assertEquals(listOf(RemoteInput.EventCase.MOTION, RemoteInput.EventCase.BUTTON), c.add(click).cases())
        assertEquals(emptyList<RemoteInput>(), c.take())

        // Scroll is summed too.
        val g2 = Gestures()
        g2.down(1, 0f, 0f, 0)
        g2.down(2, 50f, 0f, 0)
        (1..5).flatMap { g2.move(1, 0f, it * -10f, it * 8L) + g2.move(2, 50f, it * -10f, it * 8L) }.flatMap(c::add)
        assertEquals(listOf(RemoteInput.EventCase.SCROLL), c.take().cases())
    }

    @Test
    fun volumeKeysTurnSlides() {
        assertEquals(PresentationKey.PRESENTATION_KEY_NEXT, volumeKey(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertEquals(PresentationKey.PRESENTATION_KEY_PREVIOUS, volumeKey(KeyEvent.KEYCODE_VOLUME_UP))
        assertNull(volumeKey(KeyEvent.KEYCODE_VOLUME_MUTE))
        assertEquals(PresentationKey.PRESENTATION_KEY_NEXT, keyEvent(PresentationKey.PRESENTATION_KEY_NEXT).key)
    }

    @Test
    fun blockedSaysWhy() {
        assertNull(inputBlocked(remoteInputState { allowed = true }, connected = true))
        assertEquals("Not connected.", inputBlocked(remoteInputState { allowed = true }, connected = false))
        assertTrue(inputBlocked(null, connected = true)!!.contains("no remote input"))
        assertTrue(inputBlocked(remoteInputState { reason = "off" }, connected = true)!!.contains("Allow remote input"))
        assertTrue(inputBlocked(remoteInputState { reason = "locked" }, connected = true)!!.contains("locked"))
        assertTrue(inputBlocked(remoteInputState { reason = "unsupported" }, connected = true)!!.contains("not supported"))
        assertEquals("Something else", inputBlocked(remoteInputState { reason = "Something else" }, connected = true))
    }
}
