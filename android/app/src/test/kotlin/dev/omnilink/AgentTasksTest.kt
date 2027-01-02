package dev.omnilink

import dev.omnilink.net.Types
import dev.omnilink.net.pack
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.StartAgentTask
import dev.omnilink.protocol.v1.agentTaskState
import dev.omnilink.protocol.v1.startAgentTask
import java.io.IOException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Agent tasks without Android: prompt rules, the status texts and matching the computer's replies. */
class AgentTasksTest {
    @Test
    fun startRoundTrips() {
        val envelope = Envelope.parseFrom(pack("phone", Types.START_AGENT_TASK, startAgentTask { prompt = "fix the build" }).toByteArray())
        assertEquals("olp.v1.StartAgentTask", envelope.messageType)
        assertEquals("fix the build", StartAgentTask.parseFrom(envelope.payload).prompt)
    }

    @Test
    fun replyStartRoundTrips() {
        val message = startAgentTask { prompt = "bring me the contract"; reply = true; agent = "claude" }
        val envelope = Envelope.parseFrom(pack("phone", Types.START_AGENT_TASK, message).toByteArray())
        val parsed = StartAgentTask.parseFrom(envelope.payload)
        assertTrue(parsed.reply)
        assertEquals("claude", parsed.agent)
        assertEquals("olp.v1.AgentTaskOutput", Types.AGENT_TASK_OUTPUT)
    }

    @Test
    fun answersAreCollectedInOrderAndCapped() = runBlocking {
        val book = TaskBook()
        val requestId = book.start("desk", "what is on my calendar", 0L, reply = true, agent = "gpt") { "r1" }
        assertEquals("r1", requestId)
        book.started("desk", "r1", "t1")
        book.output("desk", "t1", "You have ")
        book.output("desk", "t1", "two meetings.")
        book.output("desk", "other", "not mine")
        val task = book.tasks.value.single()
        assertTrue(task.reply)
        assertEquals("gpt", task.agent)
        assertEquals("You have two meetings.", task.output)
        assertEquals("You have two meetings.", answerPreview(task))
        book.ended("desk", "t1", true)
        // After the end nothing more is added.
        book.output("desk", "t1", " late")
        assertEquals("You have two meetings.", book.tasks.value.single().output)
        val full = appendAnswer("", "x".repeat(MAX_ANSWER_CHARS + 10))
        assertTrue(full.endsWith("[cut on this phone]"))
        assertEquals(full, appendAnswer(full, "more"))
    }

    @Test
    fun promptsAreCheckedLikeTheComputerDoes() {
        assertTrue(validPrompt("fix the build"))
        assertTrue(validPrompt("line one\n\tline two"))
        assertFalse(validPrompt(""))
        assertFalse(validPrompt(" \n\t "))
        assertFalse(validPrompt("bell\u0007"))
        assertFalse(validPrompt("escape\u001b[31m"))
        assertFalse(validPrompt("c1\u0085"))
        assertTrue(validPrompt("a".repeat(MAX_PROMPT_BYTES)))
        assertFalse(validPrompt("a".repeat(MAX_PROMPT_BYTES + 1)))
        // Bytes, not characters: é is two.
        assertFalse(validPrompt("é".repeat(MAX_PROMPT_BYTES / 2 + 1)))
        assertEquals("a\nb\nc", normalizePrompt("  a\r\nb\rc \n"))
        assertTrue(validPrompt(normalizePrompt("a\r\nb")))
    }

    @Test
    fun excerptIsTheFirstLineCut() {
        assertEquals("fix it", excerpt("fix it\nplease"))
        assertEquals(80, excerpt("x".repeat(200)).length)
        assertTrue(excerpt("x".repeat(200)).endsWith("…"))
    }

    @Test
    fun statusTexts() {
        assertEquals("desk is not connected", taskStatus(agentTaskState { allowed = true }, false, "desk"))
        assertEquals("desk's OmniLink has no agent tasks", taskStatus(null, true, "desk"))
        assertEquals("Allowed", taskStatus(agentTaskState { allowed = true }, true, "desk"))
        assertEquals("Allowed, answers on this phone", taskStatus(agentTaskState { allowed = true; replies = true }, true, "desk"))
        assertEquals("Turn on Allow agent tasks for this phone on desk", taskStatus(agentTaskState { reason = "off" }, true, "desk"))
        assertEquals("desk is locked", taskStatus(agentTaskState { reason = "locked" }, true, "desk"))
        assertEquals("desk has no agent launcher", taskStatus(agentTaskState { reason = "unsupported" }, true, "desk"))
        assertEquals("Choose a default agent on desk first (omarchy default agent <name>)", taskStatus(agentTaskState { reason = "no-agent" }, true, "desk"))
        assertEquals("busy", taskStatus(agentTaskState { reason = "busy" }, true, "desk"))
    }

    @Test
    fun startedThenEnded() = runBlocking {
        val book = TaskBook()
        assertEquals("m1", book.start("d1", "fix the build\nnow", 5) { "m1" })
        assertEquals(TaskStatus.STARTING, book.tasks.value.single().status)
        assertEquals("fix the build", book.tasks.value.single().excerpt)
        book.started("d2", "m1", "t1") // another computer's reply does not match
        assertEquals(TaskStatus.STARTING, book.tasks.value.single().status)
        book.started("d1", "m1", "t1")
        assertEquals(TaskStatus.RUNNING, book.tasks.value.single().status)
        assertNull(book.ended("d1", "other", true))
        assertEquals(TaskStatus.DONE, book.ended("d1", "t1", true)?.status)
        assertNull(book.ended("d1", "t1", true)) // only once
        book.timedOut("m1") // too late to matter
        assertEquals(TaskStatus.DONE, book.tasks.value.single().status)
    }

    @Test
    fun endedWithAnError() = runBlocking {
        val book = TaskBook()
        book.start("d1", "p", 0) { "m1" }
        book.started("d1", "m1", "t1")
        assertEquals(TaskStatus.FAILED, book.ended("d1", "t1", false)?.status)
    }

    @Test
    fun errorsMatchOnlyPendingStarts() = runBlocking {
        val book = TaskBook()
        book.start("d1", "p", 0) { "m1" }
        assertFalse(book.refused("d1", "", "unrelated"))
        assertFalse(book.refused("d1", "clipboard-msg", "locked"))
        assertTrue(book.refused("d1", "m1", "agent tasks are off for this phone"))
        val task = book.tasks.value.single()
        assertEquals(TaskStatus.REFUSED, task.status)
        assertEquals("refused: agent tasks are off for this phone", taskLine(task))
        assertFalse(book.refused("d1", "m1", "again")) // answered already: logged instead
    }

    @Test
    fun noAnswerFails() = runBlocking {
        val book = TaskBook()
        book.start("d1", "p", 0) { "m1" }
        book.timedOut("m1")
        assertEquals("failed: no answer", taskLine(book.tasks.value.single()))
        book.started("d1", "m1", "t1") // a late start no longer counts
        assertEquals(TaskStatus.FAILED, book.tasks.value.single().status)
    }

    @Test
    fun replyBeforeSendReturns() = runBlocking {
        val book = TaskBook()
        book.start("d1", "p", 0) {
            // The reader loop gets the answer while send has not returned yet.
            launch { book.started("d1", "m1", "t1") }
            yield()
            "m1"
        }
        yield()
        repeat(10) { yield() }
        assertEquals(TaskStatus.RUNNING, book.tasks.value.single().status)
    }

    @Test
    fun sendFailureIsShown() = runBlocking {
        val book = TaskBook()
        assertNull(book.start("d1", "p", 0) { throw IOException("Not connected") })
        assertEquals("failed: Not connected", taskLine(book.tasks.value.single()))
    }

    @Test
    fun sessionEndLosesRunningTasksAndForgetDropsThem() = runBlocking {
        val book = TaskBook()
        book.start("d1", "a", 0) { "m1" }
        book.started("d1", "m1", "t1")
        book.start("d2", "b", 0) { "m2" }
        book.started("d2", "m2", "t2")
        book.disconnected("d1")
        assertEquals(listOf(TaskStatus.RUNNING, TaskStatus.LOST), book.tasks.value.map { it.status })
        assertNull(book.ended("d1", "t1", true))
        book.forget("d2")
        assertEquals(listOf("d1"), book.tasks.value.map { it.deviceId })
    }

    @Test
    fun keepsTheNewest() = runBlocking {
        val book = TaskBook()
        repeat(KEPT_TASKS + 3) { i -> book.start("d1", "task $i", i.toLong()) { "m$i" } }
        assertEquals(KEPT_TASKS, book.tasks.value.size)
        assertEquals("task ${KEPT_TASKS + 2}", book.tasks.value.first().excerpt)
    }
}
