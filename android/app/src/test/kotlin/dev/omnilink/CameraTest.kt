package dev.omnilink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Feature 5.1: which camera films. LENS_FACING: 0 front, 1 back, 2 external. */
class CameraTest {
    @Test
    fun picksTheFirstCameraFacingTheWayAsked() {
        val cameras = listOf("2" to 2, "0" to 1, "1" to 0, "3" to 1, "4" to null)
        assertEquals("0", pickCamera(cameras, front = false))
        assertEquals("1", pickCamera(cameras, front = true))
        assertNull(pickCamera(listOf("0" to 1), front = true))
    }
}
