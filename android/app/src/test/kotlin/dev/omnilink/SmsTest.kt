package dev.omnilink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Feature 5.3: what the phone sends for a computer. The same cases as the daemon's `numbers_and_texts`. */
class SmsTest {
    @Test
    fun refusesUnlessAllowedAndValid() {
        assertNull(refusal(allowed = true, permitted = true, "+1 (555) 010-9999", "hi"))
        assertTrue(refusal(allowed = false, permitted = true, "555", "hi")!!.startsWith("Sending SMS is not allowed"))
        assertTrue(refusal(allowed = true, permitted = false, "555", "hi")!!.startsWith("The phone app may not"))
        assertEquals("The message is empty.", refusal(true, true, "555", " \n"))
        assertNull(refusal(true, true, "555", "é".repeat(MAX_SMS_TEXT)))
        assertEquals("The message is over 1600 characters.", refusal(true, true, "555", "😀".repeat(MAX_SMS_TEXT / 2 + 1)))
        assertTrue(validNumber("0712.345.678"))
        for (number in listOf("", "+", "abc", "555;1", "1".repeat(33), "+-")) assertFalse(number, validNumber(number))
    }

    @Test
    fun atMostFiveAMinute() {
        val sent = ArrayDeque<Long>()
        repeat(5) {
            assertTrue(rateAllows(sent, 1_000L * it))
            sent.addLast(1_000L * it)
        }
        assertFalse(rateAllows(sent, 59_999))
        assertTrue(rateAllows(sent, 60_000)) // the first one is a minute old
        assertEquals(4, sent.size)
    }
}
