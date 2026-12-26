package dev.omnilink

import org.junit.Assert.assertEquals
import org.junit.Test

/** Feature 5.4: which new images are camera photos to send. */
class PhotosTest {
    @Test
    fun sendsOnlyNewCameraPhotosOldestFirst() {
        val rows = listOf(
            Image(12, "DCIM/Camera/", 100),
            Image(10, "DCIM/Camera/", 100),
            Image(11, "DCIM/Screenshots/", 100),
            Image(13, "Pictures/WhatsApp/", 100),
            Image(9, "DCIM/Camera/", 100),
            Image(14, "Download/", 100),
        )
        assertEquals(listOf(10L, 12L), photosToSend(rows, mark = 9, from = 0))
        assertEquals(emptyList<Long>(), photosToSend(rows, mark = 12, from = 0))
    }

    /** Issue #77: turned on while Android showed no photos, or only some, the mark is 0 or very old. */
    @Test
    fun neverSendsPhotosFromBeforeItWasTurnedOn() {
        val gallery = listOf(Image(10, "DCIM/Camera/", 100), Image(11, "DCIM/Camera/", 199), Image(12, "DCIM/Camera/", 200))
        assertEquals(listOf(12L), photosToSend(gallery, mark = 0, from = 200))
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
