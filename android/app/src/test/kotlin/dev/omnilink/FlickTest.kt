package dev.omnilink

import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlickTest {
    @Test fun aDragUpPastTheLineSends() = assertEquals(Release.SEND, Flick.release(10f, -150f, 0f, 0f))

    @Test fun aShortDragUpReturns() = assertEquals(Release.RETURN, Flick.release(0f, -80f, 0f, 0f))

    @Test fun aQuickFlickUpSendsEvenWhenShort() = assertEquals(Release.SEND, Flick.release(0f, -40f, 0f, -1200f))

    @Test fun aFlickBackDownCancelsALongDrag() = assertEquals(Release.RETURN, Flick.release(0f, -150f, 0f, 500f))

    @Test fun sidewaysSkips() {
        assertEquals(Release.SKIP, Flick.release(140f, -20f, 0f, 0f))
        assertEquals(Release.SKIP, Flick.release(-30f, 0f, -1500f, 0f))
    }

    @Test fun downSkips() = assertEquals(Release.SKIP, Flick.release(0f, 140f, 0f, 0f))

    @Test fun moreSidewaysThanUpSkips() = assertEquals(Release.SKIP, Flick.release(200f, -150f, 0f, 0f))

    @Test fun aSmallWobbleReturns() = assertEquals(Release.RETURN, Flick.release(20f, 30f, 100f, 100f))

    @Test fun nearnessGrowsToOneAtTheLine() {
        assertEquals(0f, Flick.nearness(40f))
        assertEquals(0.5f, Flick.nearness(-Flick.SEND_DP / 2))
        assertEquals(1f, Flick.nearness(-500f))
    }

    @Test fun aThrowFliesAlongItsVelocity() {
        val (x, y) = Flick.direction(0f, -100f, 1000f, 0f, send = false)
        assertEquals(1f, x, 1e-4f)
        assertEquals(0f, y, 1e-4f)
    }

    @Test fun aDropFliesAlongItsOffset() {
        val (x, y) = Flick.direction(0f, 150f, 10f, 10f, send = false)
        assertEquals(0f, x, 1e-4f)
        assertEquals(1f, y, 1e-4f)
    }

    @Test fun aSentCardAlwaysGoesUpAndBendsTowardTheComputer() {
        val (x, y) = Flick.direction(100f, -100f, 0f, 0f, send = true)
        assertEquals(1f, hypot(x, y), 1e-4f)
        assertTrue(y < 0f && abs(x) < abs(y))
        val (_, up) = Flick.direction(0f, 0f, 0f, 0f, send = true)
        assertEquals(-1f, up, 1e-4f)
        val (_, still) = Flick.direction(0f, 0f, 2000f, 100f, send = true)
        assertTrue(still < 0f)
    }

    @Test fun theStackGoesInOrder() {
        var stack = FlickStack(listOf("a", "b", "c"))
        assertEquals("a", stack.top)
        stack = stack.send()
        assertEquals("b", stack.top)
        stack = stack.skip().send()
        assertTrue(stack.done)
        assertEquals(listOf("a", "c"), stack.sent)
        assertEquals(listOf("b"), stack.skipped)
        assertEquals(stack, stack.send().skip())
    }
}
