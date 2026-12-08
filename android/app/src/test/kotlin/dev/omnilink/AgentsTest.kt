package dev.omnilink

import dev.omnilink.net.Types
import dev.omnilink.net.pack
import dev.omnilink.protocol.v1.AgentUsage
import dev.omnilink.protocol.v1.AgentUsageSync
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.agent
import dev.omnilink.protocol.v1.agentBalance
import dev.omnilink.protocol.v1.agentLimit
import dev.omnilink.protocol.v1.agentUsage
import dev.omnilink.protocol.v1.agentUsageSync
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Agent usage without Android: the setting per session, the receive gate, pace and the texts. */
class AgentsTest {
    private val desktop = PairedDevice("d1", "desk", "10.0.0.2", 47821)
    private val other = PairedDevice("d2", "laptop", null, 0)
    private val now = 1_800_000_000L
    private val hour = 3_600L

    private val claude = agent {
        id = "claude"
        name = "Claude"
        tier = "Max 20x"
        limits += agentLimit { label = "Session (5-hour)"; used = 0.42f; resetsAt = now + 2 * hour; windowSeconds = 5 * hour }
        limits += agentLimit { label = "Weekly (7-day)"; used = 0.7f; resetsAt = now + 3 * 24 * hour; windowSeconds = 7 * 24 * hour }
        todayPrompts = 31
        todayTokens = 1_234_567
        updatedAt = now - 120
    }
    private val prepaid = agent {
        id = "deepseek"
        name = "DeepSeek"
        tier = "Prepaid"
        balance = agentBalance { remaining = 6.63; currency = "USD" }
        updatedAt = now
        stale = true
    }
    private val usage = agentUsage { agents += listOf(claude, prepaid) }

    @Test
    fun messagesRoundTrip() {
        val envelope = Envelope.parseFrom(pack("desktop", Types.AGENT_USAGE, usage).toByteArray())
        assertEquals("olp.v1.AgentUsage", envelope.messageType)
        assertEquals(usage, AgentUsage.parseFrom(envelope.payload))
        assertEquals(0.42f, AgentUsage.parseFrom(envelope.payload).getAgents(0).getLimits(0).used)
        assertEquals(false, AgentUsage.parseFrom(envelope.payload).getAgents(0).hasBalance())

        val sync = Envelope.parseFrom(pack("phone", Types.AGENT_USAGE_SYNC, agentUsageSync { enabled = true }).toByteArray())
        assertEquals("olp.v1.AgentUsageSync", sync.messageType)
        assertEquals(true, AgentUsageSync.parseFrom(sync.payload).enabled)
    }

    @Test
    fun sendsSettingOnConnectAndOnChange() = runBlocking {
        val paired = MutableStateFlow(listOf(desktop, other))
        val sent = Channel<Boolean>(Channel.UNLIMITED)
        suspend fun next() = withTimeout(5_000) { sent.receive() }
        suspend fun nothing() = assertNull(withTimeoutOrNull(200) { sent.receive() })

        // Off is sent too: the desktop sends nothing until it hears on.
        var session = launch(Dispatchers.Default) { agentSetting(paired, "d1").collect { sent.send(it) } }
        assertEquals(false, next())
        nothing()
        paired.update { list -> list.map { if (it.id == "d1") it.copy(agentUsage = true) else it } }
        assertEquals(true, next())
        paired.update { list -> list.map { if (it.id == "d2") it.copy(agentUsage = true) else it.copy(mediaControl = true) } }
        nothing()
        session.cancelAndJoin()

        // A new session sends it again.
        session = launch(Dispatchers.Default) { agentSetting(paired, "d1").collect { sent.send(it) } }
        assertEquals(true, next())
        paired.value = listOf(other)
        assertEquals(false, next())
        session.cancelAndJoin()
    }

    @Test
    fun keepsIncomingUsageOnlyWhenEnabled() = runBlocking {
        var enabled = false
        val kept = mutableListOf<AgentUsage>()
        val handler = agentsReceiver({ enabled }) { kept += it }
        handler(pack("desktop", Types.AGENT_USAGE, usage))
        assertEquals(emptyList<AgentUsage>(), kept)
        enabled = true
        handler(pack("desktop", Types.AGENT_USAGE, usage))
        assertEquals(listOf(usage), kept)

        // Garbage throws, which the session answers with Error{INVALID}; nothing is kept.
        val garbage = pack("desktop", Types.AGENT_USAGE, usage).toBuilder()
            .setPayload(com.google.protobuf.ByteString.copyFrom(byteArrayOf(0x0a, 0x7f))).build()
        assertThrows(Exception::class.java) { runBlocking { handler(garbage) } }
        assertEquals(1, kept.size)
    }

    @Test
    fun paceComparesUsedWithElapsed() {
        fun limit(used: Float, resetsIn: Long, window: Long = 10 * hour) =
            agentLimit { this.used = used; resetsAt = now + resetsIn; windowSeconds = window }
        // Half the window gone.
        assertEquals(Pace.ON, pace(limit(0.5f, 5 * hour), now))
        assertEquals(Pace.ON, pace(limit(0.54f, 5 * hour), now))
        assertEquals(Pace.AHEAD, pace(limit(0.7f, 5 * hour), now))
        assertEquals(Pace.BEHIND, pace(limit(0.3f, 5 * hour), now))
        // Just started, nothing used: on pace; a reset further away than the window counts as just started.
        assertEquals(Pace.ON, pace(limit(0f, 10 * hour), now))
        assertEquals(Pace.AHEAD, pace(limit(0.2f, 20 * hour), now))
        // Unknown without a window, a reset time, or once the reset has passed.
        assertNull(pace(limit(0.5f, 5 * hour, window = 0), now))
        assertNull(pace(agentLimit { used = 0.5f; windowSeconds = 10 * hour }, now))
        assertNull(pace(limit(0.5f, -60), now))
        assertEquals("ahead of pace", Pace.AHEAD.label)
    }

    @Test
    fun formatsResetsBalancesAndCounts() {
        assertEquals("resets in 2h 10m", resetsIn(now + 2 * hour + 600, now))
        assertEquals("resets in 2h", resetsIn(now + 2 * hour, now))
        assertEquals("resets in 45m", resetsIn(now + 45 * 60, now))
        assertEquals("resets in 1m", resetsIn(now + 10, now))
        assertEquals("resets in 3d", resetsIn(now + 3 * 24 * hour, now))
        assertEquals("resets in 1d 5h", resetsIn(now + 29 * hour, now))
        assertEquals("resetting", resetsIn(now - 5, now))
        assertNull(resetsIn(0, now))

        assertEquals("$6.63", balanceText(agentBalance { remaining = 6.63; currency = "USD" }))
        assertEquals("6.63 EUR", balanceText(agentBalance { remaining = 6.625; currency = "EUR" }))
        assertEquals("-$1.50", balanceText(agentBalance { remaining = -1.5; currency = "USD" }))
        assertEquals("12.00", balanceText(agentBalance { remaining = 12.0 }))

        assertEquals("950", compact(950))
        assertEquals("12.3k", compact(12_345))
        assertEquals("2k", compact(2_000))
        assertEquals("1.2M", compact(1_234_567))

        assertEquals("updated just now", updatedAgo(now - 20, now))
        assertEquals("updated 5 min ago", updatedAgo(now - 300, now))
        assertEquals("updated 3h ago", updatedAgo(now - 3 * hour, now))
        assertEquals("updated 2d ago", updatedAgo(now - 49 * hour, now))
    }

    @Test
    fun headlineIsTheMostUsedLimit() {
        assertEquals("Weekly (7-day)", headline(claude)?.label)
        assertNull(headline(prepaid))
        assertEquals(42, percent(0.42f))
        assertEquals(100, percent(1.3f))
    }

    @Test
    fun widgetShowsUpToFourAgentsOfPairedComputers() {
        val one = mapOf("d1" to Received(usage, 0))
        assertEquals(
            listOf(WidgetRow("Claude", "70%", 70, false), WidgetRow("DeepSeek", "$6.63", null, true)),
            widgetRows(listOf(desktop, other), one),
        )
        // Several computers with numbers: each row says which; an unpaired computer's are not shown.
        val two = one + ("d2" to Received(agentUsage { agents += claude }, 0)) + ("gone" to Received(usage, 0))
        assertEquals(listOf("Claude · desk", "DeepSeek · desk", "Claude · laptop"), widgetRows(listOf(desktop, other), two).map { it.name })
        val many = mapOf("d1" to Received(agentUsage { repeat(6) { agents += claude } }, 0))
        assertEquals(4, widgetRows(listOf(desktop), many).size)
        assertEquals(emptyList<WidgetRow>(), widgetRows(listOf(desktop), emptyMap()))
    }
}
