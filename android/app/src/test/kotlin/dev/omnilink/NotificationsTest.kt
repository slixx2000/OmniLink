package dev.omnilink

import com.google.protobuf.ByteString
import dev.omnilink.net.Types
import dev.omnilink.net.pack
import dev.omnilink.protocol.v1.notificationActionInvoked
import dev.omnilink.protocol.v1.notificationDismissed
import dev.omnilink.protocol.v1.notificationReply
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The notification feature without Android: what is forwarded, the message, coalescing, and desktop requests. */
class NotificationsTest {
    private val own = "dev.omnilink"
    private val chat = Posted("0|com.whatsapp|1|null|10", "com.whatsapp", "Ana", "omnilink-test hello", 1_000)

    @Test
    fun forwardsOnlyPlainClearableNotifications() {
        assertTrue(forwardable(chat, own, emptySet()))
        assertTrue(forwardable(chat.copy(title = ""), own, emptySet()))

        assertFalse(forwardable(chat.copy(ongoing = true), own, emptySet()))
        assertFalse(forwardable(chat.copy(clearable = false), own, emptySet()))
        assertFalse(forwardable(chat.copy(foregroundService = true), own, emptySet()))
        // A call (feature 5.3) is ongoing, unclearable and a foreground service, and still goes.
        val call = chat.copy(category = "call", ongoing = true, clearable = false, foregroundService = true)
        assertTrue(forwardable(call, own, emptySet()))
        // WhatsApp marks its call a group summary too.
        assertTrue(forwardable(call.copy(groupSummary = true), own, emptySet()))
        assertFalse(forwardable(call, own, setOf(call.packageName)))
        assertFalse(forwardable(chat.copy(groupSummary = true), own, emptySet()))
        assertFalse(forwardable(chat.copy(media = true), own, emptySet()))
        assertFalse(forwardable(chat.copy(secret = true), own, emptySet()))
        // The user's own message, which apps add to the notification after a reply.
        assertFalse(forwardable(chat.copy(answered = true), own, emptySet()))
        assertFalse(forwardable(chat.copy(title = " ", text = ""), own, emptySet()))
        assertFalse(forwardable(chat, own, setOf("com.whatsapp")))
        assertTrue(forwardable(chat, own, setOf("com.other")))
        // Android's low battery warning, not the rest of System UI.
        val system = chat.copy(packageName = "com.android.systemui")
        assertFalse(forwardable(system.copy(channel = "BAT"), own, emptySet()))
        assertFalse(forwardable(system.copy(channel = "LOWBAT"), own, emptySet()))
        assertTrue(forwardable(system.copy(channel = "ALR"), own, emptySet()))
        // OmniLink's own notifications (connection, received links) never go out.
        assertFalse(forwardable(chat.copy(packageName = own), own, emptySet()))
    }

    @Test
    fun mapsActionsAndCutsLongText() {
        val n = chat.copy(
            text = "x".repeat(MAX_NOTIFICATION_CHARS + 10),
            actions = listOf(
                PostedAction(0, "Reply", reply = true),
                PostedAction(1, "Mark as read", reply = false),
                PostedAction(2, "", reply = false),
                PostedAction(3, "Mute", reply = false),
                PostedAction(4, "Archive", reply = false),
                PostedAction(5, "Delete", reply = false),
            ),
        )
        val message = phoneNotification(n, "WhatsApp", ByteString.copyFromUtf8("png"))
        assertEquals(n.key, message.key)
        assertEquals("com.whatsapp", message.appId)
        assertEquals("WhatsApp", message.appName)
        assertEquals("Ana", message.title)
        assertEquals(MAX_NOTIFICATION_CHARS, message.text.length)
        assertEquals(1_000L, message.posted)
        // No reply, no untitled action, at most three, each with its index on the phone.
        assertEquals(listOf(1 to "Mark as read", 3 to "Mute", 4 to "Archive"), message.actionsList.map { it.index to it.title })
        assertEquals("png", message.iconPng.toStringUtf8())
        // The reply goes apart from them.
        assertEquals(0 to "Reply", message.reply.index to message.reply.title)

        // Choices only, nothing to type into: not a reply, and not a button either.
        val choices = chat.copy(actions = listOf(PostedAction(0, "Pick", reply = true, freeForm = false)))
        val none = phoneNotification(choices, "WhatsApp", ByteString.EMPTY)
        assertFalse(none.hasReply())
        assertEquals(0, none.actionsCount)
    }

    @Test
    fun confirmsOnlyRepliesTheAppGot() {
        val relayed = Relayed()
        relayed.sent("d1", chat.key, setOf(0))
        var enabled = true
        var gone = false
        val replies = mutableListOf<Triple<String, Int, String>>()
        val confirmed = mutableListOf<String>()
        val receiver = replyReceiver({ key, index -> enabled && relayed.knowsAction("d1", key, index) }, { key, index, text ->
            check(!gone)
            replies += Triple(key, index, text)
        }) { confirmed += it }
        fun typed(key: String, index: Int, text: String) =
            pack("d1", Types.NOTIFICATION_REPLY, notificationReply { this.key = key; this.index = index; this.text = text })

        val reply = typed(chat.key, 0, "on my way")
        runBlocking { receiver(reply) }
        assertEquals(listOf(Triple(chat.key, 0, "on my way")), replies)
        assertEquals(listOf(reply.messageId), confirmed)

        // Everything else throws, which the session answers with an Error.
        fun refused(key: String, index: Int, text: String) {
            assertThrows(RuntimeException::class.java) { runBlocking { receiver(typed(key, index, text)) } }
        }
        refused("unknown", 0, "hi")
        refused(chat.key, 1, "hi")
        refused(chat.key, 0, " ")
        refused(chat.key, 0, "x".repeat(MAX_REPLY_CHARS + 1))
        gone = true
        refused(chat.key, 0, "hi")
        gone = false
        enabled = false
        refused(chat.key, 0, "hi")
        assertEquals(1, replies.size)
        assertEquals(1, confirmed.size)
    }

    @Test
    fun coalescesIdenticalUpdatesWithinOneSecond() {
        var now = 0L
        val relayed = Relayed(windowMs = 1_000) { now }
        assertTrue(relayed.fresh(chat))
        now = 300
        // Same content, new post time: dropped.
        assertFalse(relayed.fresh(chat.copy(postTime = 1_300)))
        // Changed content goes through at once, and so does another key.
        assertTrue(relayed.fresh(chat.copy(text = "edited")))
        assertTrue(relayed.fresh(chat.copy(key = "other")))
        now = 900
        assertFalse(relayed.fresh(chat.copy(text = "edited")))
        // After the window, a repeat goes through again (at most one per second).
        now = 1_300
        assertTrue(relayed.fresh(chat.copy(text = "edited")))
        // A removal resets the key.
        relayed.removed(chat.key)
        assertTrue(relayed.fresh(chat.copy(text = "edited")))
    }

    @Test
    fun dismissalsGoOnlyWhereTheNotificationWent() {
        val relayed = Relayed()
        relayed.sent("d1", chat.key, setOf(1))
        relayed.sent("d2", chat.key, emptySet())
        relayed.sent("d2", "other", emptySet())
        assertEquals(setOf("d1", "d2"), relayed.removed(chat.key).toSet())
        assertEquals(emptyList<String>(), relayed.removed(chat.key))
        assertEquals(listOf("d2"), relayed.removed("other"))

        // Turning the feature off (or unpairing) forgets what a desktop was sent.
        relayed.sent("d1", chat.key, setOf(1))
        relayed.forget("d1")
        assertEquals(emptyList<String>(), relayed.removed(chat.key))
    }

    @Test
    fun aDesktopThatWasAwayCatchesUpOnce() {
        val relayed = Relayed()
        relayed.missed("d1", "a")
        relayed.missed("d1", "b")
        relayed.missed("d1", "a") // updated meanwhile
        relayed.missed("d1", "read on the phone")
        relayed.missed("d2", "a")
        relayed.removed("read on the phone")
        relayed.sent("d1", "b", emptySet())
        assertEquals(setOf("a"), relayed.takeMissed("d1"))
        assertEquals(emptySet<String>(), relayed.takeMissed("d1"))
        relayed.gone("d1", "b")
        relayed.gone("d2", "b")
        assertEquals(setOf("b"), relayed.takeGone("d1"))
        assertEquals(emptySet<String>(), relayed.takeGone("d1"))
        relayed.forget("d2")
        assertEquals(emptySet<String>(), relayed.takeMissed("d2"))
        assertEquals(emptySet<String>(), relayed.takeGone("d2"))

        // Still showing: the newest few that may go, oldest first.
        val showing = (1L..MAX_MISSED + 2L).map { chat.copy(key = "$it", postTime = it) }.shuffled()
        val answered = chat.copy(key = "answered", postTime = 99, answered = true)
        assertEquals((3L..MAX_MISSED + 2L).toList(), worthCatchingUp(showing + answered, own, emptySet()).map { it.postTime })
        assertEquals(emptyList<Posted>(), worthCatchingUp(showing, own, setOf(chat.packageName)))
    }

    @Test
    fun obeysDesktopRequestsOnlyForWhatItWasSent() = runBlocking {
        val relayed = Relayed()
        relayed.sent("d1", chat.key, setOf(1, 3))
        var enabled = true
        val cancelled = mutableListOf<String>()
        val invoked = mutableListOf<Pair<String, Int>>()
        val dismiss = dismissReceiver({ enabled && relayed.knows("d1", it) }) { cancelled += it }
        val action = actionReceiver({ key, index -> enabled && relayed.knowsAction("d1", key, index) }) { key, index ->
            invoked += key to index
        }
        fun dismissed(key: String) = pack("d1", Types.NOTIFICATION_DISMISSED, notificationDismissed { this.key = key })
        fun pressed(key: String, index: Int) =
            pack("d1", Types.NOTIFICATION_ACTION_INVOKED, notificationActionInvoked { this.key = key; this.index = index })

        action(pressed(chat.key, 3))
        action(pressed(chat.key, 0)) // a reply action, never offered
        action(pressed(chat.key, 7))
        action(pressed("unknown", 1))
        dismiss(dismissed("unknown"))
        // Another desktop's notification is not this one's to touch.
        relayed.sent("d2", "theirs", setOf(1))
        dismiss(dismissed("theirs"))
        action(pressed("theirs", 1))
        assertEquals(listOf(chat.key to 3), invoked)
        assertEquals(emptyList<String>(), cancelled)

        // With the feature off for this desktop, nothing is obeyed.
        enabled = false
        dismiss(dismissed(chat.key))
        action(pressed(chat.key, 1))
        assertEquals(emptyList<String>(), cancelled)
        assertEquals(1, invoked.size)

        enabled = true
        dismiss(dismissed(chat.key))
        assertEquals(listOf(chat.key), cancelled)
    }
}
