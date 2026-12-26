package dev.omnilink

import dev.omnilink.net.Types
import dev.omnilink.net.pack
import dev.omnilink.protocol.v1.AgentAlertsSync
import dev.omnilink.protocol.v1.AgentState
import dev.omnilink.protocol.v1.AgentState.AGENT_STATE_BLOCKED
import dev.omnilink.protocol.v1.AgentState.AGENT_STATE_DONE
import dev.omnilink.protocol.v1.AgentState.AGENT_STATE_IDLE
import dev.omnilink.protocol.v1.AgentState.AGENT_STATE_WORKING
import dev.omnilink.protocol.v1.AgentStates
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.agentAlertsSync
import dev.omnilink.protocol.v1.agentStates
import dev.omnilink.protocol.v1.agentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which alerts show, once, and the texts; without Android. */
class AgentAlertsTest {
    private val on = AlertSettings()

    private fun agent(project: String, state: AgentState, alert: String = "", ran: Long = 0, since: Long = 5) = agentStatus {
        id = "id-$project"
        name = "Claude"
        this.project = project
        this.state = state
        alertId = alert
        ranSeconds = ran
        stateSeconds = since
    }

    @Test
    fun messagesRoundTrip() {
        val states = agentStates { agents += agent("omnilink", AGENT_STATE_BLOCKED, "a1") }
        val envelope = Envelope.parseFrom(pack("desktop", Types.AGENT_STATES, states).toByteArray())
        assertEquals("olp.v1.AgentStates", envelope.messageType)
        assertEquals(states, AgentStates.parseFrom(envelope.payload))
        val sync = Envelope.parseFrom(pack("phone", Types.AGENT_ALERTS_SYNC, agentAlertsSync { enabled = true }).toByteArray())
        assertEquals("olp.v1.AgentAlertsSync", sync.messageType)
        assertTrue(AgentAlertsSync.parseFrom(sync.payload).enabled)
    }

    @Test
    fun eachAlertShowsOnceAndGoesWhenItIsOver() {
        val blocked = agent("omnilink", AGENT_STATE_BLOCKED, "a1")
        val other = agent("site", AGENT_STATE_WORKING)
        var now = alerting(listOf(blocked, other), emptySet(), on)
        assertEquals(listOf(blocked), now.post)
        assertEquals(setOf("a1"), now.standing)

        // The same list after a reconnect: it stays, silently.
        now = alerting(listOf(blocked, other), now.seen, on)
        assertEquals(emptyList<Any>(), now.post)
        assertEquals(setOf("a1"), now.standing)

        // A second agent alerts on its own.
        val done = agent("site", AGENT_STATE_DONE, "b1", ran = 720)
        now = alerting(listOf(blocked, done), now.seen, on)
        assertEquals(listOf(done), now.post)
        assertEquals(setOf("a1", "b1"), now.standing)

        // Resumed: over. Blocked again: a new one.
        now = alerting(listOf(agent("omnilink", AGENT_STATE_WORKING), done), now.seen, on)
        assertEquals(setOf("b1"), now.standing)
        val again = agent("omnilink", AGENT_STATE_BLOCKED, "a2")
        now = alerting(listOf(again, done), now.seen, on)
        assertEquals(listOf(again), now.post)
        // The computer has no agents any more.
        assertEquals(Alerting(emptyList(), emptySet(), emptySet()), alerting(emptyList(), now.seen, on))
    }

    @Test
    fun settingsSilence() {
        val blocked = agent("omnilink", AGENT_STATE_BLOCKED, "a1")
        fun finished(ran: Long, state: AgentState = AGENT_STATE_DONE) = agent("site", state, "b1", ran)
        fun posts(settings: AlertSettings, vararg agents: dev.omnilink.protocol.v1.AgentStatus) =
            alerting(agents.toList(), emptySet(), settings).post.map { it.alertId }

        assertEquals(listOf("b1"), posts(on.copy(blocked = false), blocked, finished(720)))
        assertEquals(listOf("a1"), posts(on.copy(finished = false), blocked, finished(720)))
        assertEquals(listOf("b1"), posts(on.copy(muted = setOf("omnilink")), blocked, finished(720)))
        // A minute by default; how long blocked took does not matter, and an unknown length counts.
        assertEquals(emptyList<String>(), posts(on, finished(59)))
        assertEquals(listOf("b1"), posts(on, finished(60, AGENT_STATE_IDLE)))
        assertEquals(listOf("b1"), posts(on, finished(0)))
        assertEquals(listOf("b1"), posts(on.copy(minRunSeconds = 0), finished(1)))

        // Silenced is dealt with: unmuting does not bring it up; muting takes a shown one away.
        val muted = alerting(listOf(blocked), emptySet(), on.copy(muted = setOf("omnilink")))
        assertEquals(emptySet<String>(), muted.standing)
        assertEquals(emptyList<Any>(), alerting(listOf(blocked), muted.seen, on).post)
    }

    @Test
    fun texts() {
        assertEquals("Claude is blocked" to "omnilink", alertText(agent("omnilink", AGENT_STATE_BLOCKED, "a")))
        assertEquals("Claude finished" to "omnilink · 12m", alertText(agent("omnilink", AGENT_STATE_DONE, "a", 720)))
        assertEquals("Claude finished" to "omnilink", alertText(agent("omnilink", AGENT_STATE_IDLE, "a")))
        assertEquals("Claude is blocked" to "", alertText(agent("", AGENT_STATE_BLOCKED, "a")))
        assertEquals(
            listOf("45s", "1m", "59m", "1h", "1h 4m", "1d", "2d 3h"),
            listOf(45L, 60, 3599, 3600, 3840, 86400, 183600).map(::span),
        )
        assertEquals("1m", timeInState(agent("a", AGENT_STATE_WORKING, since = 50), 10_000))
        assertNull(timeInState(agent("a", AGENT_STATE_WORKING, since = 0), 10_000))
    }

    @Test
    fun blockedAgentsComeFirst() {
        val agents = listOf(AGENT_STATE_IDLE, AgentState.AGENT_STATE_UNKNOWN, AGENT_STATE_WORKING, AGENT_STATE_DONE, AGENT_STATE_BLOCKED)
        assertEquals(
            listOf("blocked", "done", "working", "idle", "unknown"),
            byUrgency(agents.map { agent("p", it) }).map { stateWord(it.state) },
        )
    }
}
