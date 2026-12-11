package dev.omnilink

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dictation's decisions without Android: spacing, sanitizing and splitting, the listening states, error texts. */
class DictationTest {
    @Test
    fun aSpaceBetweenPhrasesNoneFirstOrAfterANewline() {
        val p = Phrases()
        assertEquals("Hello there", p.next(" Hello there "))
        assertEquals(" how are you", p.next("how are you"))
        assertNull(p.next("   "))
        assertEquals("\n", p.newline())
        assertEquals("Next line", p.next("Next line"))
        assertEquals(" again", p.next("again"))
    }

    @Test
    fun controlCharactersGoExceptNewlineAndTab() {
        assertEquals("a\nb\tc d", sanitize("a\nb\tc\u0007 \u001bd\r"))
        assertEquals("one", Phrases().next("o\u0000ne"))
    }

    @Test
    fun longTextIsSplitAt1000() {
        assertEquals(emptyList<String>(), split(""))
        assertEquals(listOf("short"), split("short"))
        val parts = split("x".repeat(2500))
        assertEquals(listOf(1000, 1000, 500), parts.map { it.length })
        // Never between the halves of a surrogate pair.
        val emoji = "x".repeat(999) + "😀" + "y"
        val cut = split(emoji)
        assertEquals(listOf(999, 3), cut.map { it.length })
        assertEquals(emoji, cut.joinToString(""))
    }

    @Test
    fun listeningGoesOnUntilStopped() {
        var h = Heard().start()
        assertEquals(Phase.LISTENING, h.phase)
        h = h.partial("hel")
        assertEquals("hel", h.partial)
        // A final result while still listening: start again, partial cleared.
        h = h.ended()
        assertTrue(h.again)
        assertEquals("", h.partial)
        // Silence while listening also starts again, silently.
        h = h.ended(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        assertTrue(h.again)
        assertNull(h.error)
        // Stopped: the last result still arrives, then idle.
        h = h.stop()
        assertEquals(Phase.STOPPING, h.phase)
        h = h.ended()
        assertEquals(Phase.IDLE, h.phase)
        assertFalse(h.again)
        // Idle ignores partials and stops.
        assertEquals(h, h.partial("late").stop())
    }

    @Test
    fun aRealErrorEndsListening() {
        val h = Heard().start().ended(SpeechRecognizer.ERROR_AUDIO)
        assertEquals(Phase.IDLE, h.phase)
        assertNotNull(h.error)
        // Nothing heard after a release is said; our own cancel is not.
        assertEquals("Nothing heard.", Heard().start().stop().ended(SpeechRecognizer.ERROR_NO_MATCH).error)
        assertNull(Heard().start().ended(SpeechRecognizer.ERROR_CLIENT).error)
        assertTrue(recognitionError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)!!.contains("not downloaded"))
        assertTrue(recognitionError(999)!!.contains("999"))
    }

    @Test
    fun modelMatchesTheTagOrTheLanguage() {
        assertTrue(modelInstalled("en-US", listOf("en-US")))
        assertTrue(modelInstalled("en-GB", listOf("de-DE", "en-US")))
        assertFalse(modelInstalled("fr-FR", listOf("en-US")))
        assertFalse(modelInstalled("en-US", emptyList()))
    }
}
