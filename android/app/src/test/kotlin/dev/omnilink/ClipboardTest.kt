package dev.omnilink

import dev.omnilink.net.Types
import dev.omnilink.net.pack
import dev.omnilink.protocol.v1.clipboardText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The clipboard feature without Android: the setting sent per session, the receive gate, the send checks. */
class ClipboardTest {
    private val desktop = PairedDevice("d1", "desk", "10.0.0.2", 47821)
    private val other = PairedDevice("d2", "laptop", null, 0)

    @Test
    fun sendsSettingOnConnectAndOnChange() = runBlocking {
        val paired = MutableStateFlow(listOf(desktop, other))
        val sent = Channel<Boolean>(Channel.UNLIMITED)
        suspend fun next() = withTimeout(5_000) { sent.receive() }
        suspend fun nothing() = assertNull(withTimeoutOrNull(200) { sent.receive() })

        // A session starts by sending the current value, off included.
        var session = launch(Dispatchers.Default) { clipboardSetting(paired, "d1").collect { sent.send(it) } }
        assertEquals(false, next())
        nothing()

        paired.update { list -> list.map { if (it.id == "d1") it.copy(clipboardSync = true) else it } }
        assertEquals(true, next())
        // Another device's setting or a new address changes nothing for this one.
        paired.update { list -> list.map { if (it.id == "d2") it.copy(clipboardSync = true) else it.copy(port = 1) } }
        nothing()
        session.cancelAndJoin()

        // A reconnect sends again.
        session = launch(Dispatchers.Default) { clipboardSetting(paired, "d1").collect { sent.send(it) } }
        assertEquals(true, next())
        // Unpairing turns it off.
        paired.value = listOf(other)
        assertEquals(false, next())
        session.cancelAndJoin()
    }

    @Test
    fun appliesIncomingTextOnlyWhenEnabled() = runBlocking {
        var enabled = false
        val applied = mutableListOf<String>()
        val handler = clipboardReceiver({ enabled }) { applied += it }
        val envelope = pack("desktop", Types.CLIPBOARD_TEXT, clipboardText { text = "omnilink-test-1" })

        handler(envelope)
        assertEquals(emptyList<String>(), applied)
        enabled = true
        handler(envelope)
        assertEquals(listOf("omnilink-test-1"), applied)
    }

    @Test
    fun refusesSensitiveEmptyAndOversizedText() {
        assertNull(refusal("omnilink-test-1", sensitive = false))
        assertNotNull(refusal("hunter2", sensitive = true))
        assertNotNull(refusal(null, sensitive = false))
        assertNotNull(refusal("", sensitive = false))
        assertNull(refusal("a".repeat(MAX_CLIPBOARD_BYTES), sensitive = false))
        assertNotNull(refusal("a".repeat(MAX_CLIPBOARD_BYTES + 1), sensitive = false))
        // The limit is UTF-8 bytes, not characters: "é" is two bytes.
        assertNull(refusal("é".repeat(MAX_CLIPBOARD_BYTES / 2), sensitive = false))
        assertNotNull(refusal("é".repeat(MAX_CLIPBOARD_BYTES / 2 + 1), sensitive = false))
    }
}
