package dev.omnilink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/** Feature 5.2: what goes from the recorder to the computer. */
class MicrophoneTest {
    @Test
    fun copiesWhatIsRecordedUntilTheRecorderFails() {
        val reads = ArrayDeque(listOf(byteArrayOf(1, 2), byteArrayOf(), byteArrayOf(3)))
        val out = ByteArrayOutputStream()
        val failure = assertThrows(IllegalStateException::class.java) {
            pumpAudio({ buffer ->
                val next = reads.removeFirstOrNull() ?: return@pumpAudio -3 // ERROR_DEAD_OBJECT-like
                next.copyInto(buffer)
                next.size
            }, out)
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), out.toByteArray())
        assertEquals("The microphone stopped (-3)", failure.message)
    }

    @Test
    fun stopsWhenTheComputerGoes() {
        var reads = 0
        val gone = object : OutputStream() {
            override fun write(b: Int) = throw IOException("closed")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("closed")
        }
        assertThrows(IOException::class.java) { pumpAudio({ reads++; it.size }, gone) }
        assertEquals(1, reads)
        assertEquals(1920, Microphone.CHUNK) // 20 ms at 48 kHz, mono 16-bit
    }
}
