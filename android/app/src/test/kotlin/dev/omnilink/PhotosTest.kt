package dev.omnilink

import org.junit.Assert.assertEquals
import org.junit.Test

/** Feature 5.4: which new images are camera photos to send. */
class PhotosTest {
    @Test
    fun sendsOnlyNewCameraPhotosOldestFirst() {
        val rows = listOf(
            12L to "DCIM/Camera/",
            10L to "DCIM/Camera/",
            11L to "DCIM/Screenshots/",
            13L to "Pictures/WhatsApp/",
            9L to "DCIM/Camera/",
            14L to "Download/",
        )
        assertEquals(listOf(10L, 12L), photosToSend(rows, mark = 9))
        assertEquals(emptyList<Long>(), photosToSend(rows, mark = 12))
    }

    @Test
    fun pagesStayWithinOneFrame() {
        assertEquals(1, pageSize(0))
        assertEquals(30, pageSize(30))
        assertEquals(60, pageSize(500))
        assertEquals(true, fits(0, 20_000))
        assertEquals(false, fits(900 * 1024 - 10, 20_000))
    }
}
