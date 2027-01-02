package dev.omnilink

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.AgentTaskEnded
import dev.omnilink.protocol.v1.AgentTaskOutput
import dev.omnilink.protocol.v1.AgentTaskStarted
import dev.omnilink.protocol.v1.AgentTaskState
import dev.omnilink.protocol.v1.startAgentTask
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** StartAgentTask carries at most this many bytes (UTF-8) of prompt. */
const val MAX_PROMPT_BYTES = 16 * 1024

/** A start that gets neither AgentTaskStarted nor an Error in this long is marked failed. */
const val START_TIMEOUT_MS = 75_000L // the computer asks its user Run or Reject for up to 60 s

/** How many tasks started from this phone are remembered, newest first. */
const val KEPT_TASKS = 10

/** How much of one reply task's answer the phone keeps (the computer sends at most 256 KiB). */
const val MAX_ANSWER_CHARS = 64 * 1024

private const val CHANNEL_ID = "agent-tasks"

/**
 * Agentic actions from the phone (feature 4.7): starts a task for a computer's default AI agent, which opens in
 * a terminal window there once the computer's user chooses Run (the agent then acts unattended). The computer decides whether this phone may ("Allow agent
 * tasks" there, off by default, never while locked) and says so in AgentTaskState after every Hello and on each
 * change, like remote input, so the phone has no switch. Tasks started from here are kept in memory only.
 */
class AgentTasks(private val app: OmniLinkApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: like RemoteInput, entries of unpaired devices stay until the process ends.
    private val links = ConcurrentHashMap<String, Link>()
    private val _states = MutableStateFlow<Map<String, AgentTaskState>>(emptyMap())
    /** The latest AgentTaskState of each connected computer. */
    val states: StateFlow<Map<String, AgentTaskState>> = _states
    val book = TaskBook()

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        link.whileConnected {
            try {
                awaitCancellation()
            } finally {
                // Only a state from this session counts, and its running tasks will get no AgentTaskEnded.
                _states.update { it - deviceId }
                book.disconnected(deviceId)
            }
        }
        link.on(Types.AGENT_TASK_STATE) { envelope ->
            val state = AgentTaskState.parseFrom(envelope.payload)
            _states.update { it + (deviceId to state) }
        }
        link.on(Types.AGENT_TASK_STARTED) { envelope ->
            book.started(deviceId, envelope.requestId, AgentTaskStarted.parseFrom(envelope.payload).taskId)
        }
        link.on(Types.AGENT_TASK_OUTPUT) { envelope ->
            val output = AgentTaskOutput.parseFrom(envelope.payload)
            book.output(deviceId, output.taskId, output.text)
        }
        link.on(Types.AGENT_TASK_ENDED) { envelope ->
            val ended = AgentTaskEnded.parseFrom(envelope.payload)
            book.ended(deviceId, ended.taskId, ended.ok)?.let { notify(name(deviceId), it) }
        }
    }

    /** An Error from [deviceId]: true if it answered a task start of this phone (then it is shown on that task). */
    suspend fun refused(deviceId: String, requestId: String, message: String) = book.refused(deviceId, requestId, message)

    fun allowed(deviceId: String) = _states.value[deviceId]?.allowed == true

    /** Whether [deviceId] answers on this phone (feature 4.14), and the AI choices it offers, default first. */
    fun replies(deviceId: String) = _states.value[deviceId]?.replies == true
    fun replyAgents(deviceId: String): List<String> = _states.value[deviceId]?.replyAgentsList.orEmpty()

    /**
     * Sends [prompt] to [deviceId]'s agent; the outcome shows in [TaskBook.tasks]. With [reply] the computer's reply
     * agent answers here instead of opening a window there, using [agent] (one of [replyAgents], or "" for its default).
     */
    fun start(deviceId: String, prompt: String, reply: Boolean = false, agent: String = "") {
        val text = normalizePrompt(prompt)
        if (!validPrompt(text)) return
        val link = links[deviceId] ?: return
        scope.launch {
            val requestId = book.start(deviceId, text, System.currentTimeMillis(), reply, agent) {
                link.send(Types.START_AGENT_TASK, startAgentTask { this.prompt = text; this.reply = reply; this.agent = agent })
            } ?: return@launch
            delay(START_TIMEOUT_MS)
            book.timedOut(requestId)
        }
    }

    /** The share target: starts [text] on the first connected computer that allows agent tasks. */
    fun share(text: CharSequence?) {
        val prompt = normalizePrompt(text?.toString().orEmpty())
        if (!validPrompt(prompt)) return app.toast("Nothing to ask, or too long")
        val states = app.linkStates.value
        val target = app.paired.value.firstOrNull { states[it.id] is LinkState.Connected && allowed(it.id) }
            ?: return app.toast("No connected computer allows agent tasks")
        // Shared from another app, the answer is most useful here: reply when the computer can.
        val reply = replies(target.id)
        start(target.id, prompt, reply)
        app.toast(if (reply) "Asking ${target.name}; the answer comes here" else "Asking ${target.name} to start the agent")
    }

    fun forget(deviceId: String) = book.forget(deviceId)

    private fun name(deviceId: String) = app.paired.value.find { it.id == deviceId }?.name ?: "computer"

    private fun notify(computer: String, task: AgentTask) {
        val manager = app.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Agent tasks", NotificationManager.IMPORTANCE_DEFAULT))
        val id = task.taskId.hashCode()
        // ponytail: a framework icon until the app has its own.
        manager.notify(
            "agent-task", id,
            Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_agent_tasks)
                .setContentTitle(if (task.reply) "$computer answered" else "Agent task finished on $computer")
                .setContentText(if (task.status == TaskStatus.FAILED) "Ended with an error: ${task.excerpt}" else answerPreview(task))
                .setStyle(Notification.BigTextStyle().bigText(answerPreview(task, 600)))
                .setContentIntent(PendingIntent.getActivity(app, id, pluginIntent(app, Plugin.AGENTS), PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build(),
        )
    }
}

enum class TaskStatus(val label: String) {
    STARTING("waiting for Run on the computer"),
    RUNNING("running"),
    DONE("finished"),
    FAILED("failed"),
    REFUSED("refused"),
    /** The session ended while it ran: the computer will not say when it ends. */
    LOST("connection lost"),
}

/** A task started from this phone. [detail] says why it failed or was refused. */
data class AgentTask(
    val deviceId: String,
    val excerpt: String,
    val startedAt: Long,
    val requestId: String,
    val status: TaskStatus,
    val taskId: String = "",
    val detail: String = "",
    /** Feature 4.14: the computer's reply agent answers here; [output] is what it has written so far. */
    val reply: Boolean = false,
    val agent: String = "",
    val output: String = "",
)

/**
 * The tasks started from this phone and the matching of the computer's replies to them: AgentTaskStarted or an
 * Error by request id, AgentTaskEnded by task id. Without Android, for tests.
 *
 * The lock spans the send, so a reply the reader loop handles before `send` has returned the message id
 * waits until the task is recorded instead of finding nothing.
 */
class TaskBook {
    private val lock = Mutex()
    private val _tasks = MutableStateFlow<List<AgentTask>>(emptyList())
    /** Newest first, at most [KEPT_TASKS]. */
    val tasks: StateFlow<List<AgentTask>> = _tasks

    /** Sends a start with [send] (which returns the message id) and records it; null if sending failed. */
    suspend fun start(
        deviceId: String,
        prompt: String,
        now: Long,
        reply: Boolean = false,
        agent: String = "",
        send: suspend () -> String,
    ): String? = lock.withLock {
        val (requestId, status, detail) = try {
            Triple(send(), TaskStatus.STARTING, "")
        } catch (e: IOException) {
            Triple("", TaskStatus.FAILED, e.message ?: "not connected")
        }
        val task = AgentTask(deviceId, excerpt(prompt), now, requestId, status, detail = detail, reply = reply, agent = agent)
        _tasks.update { (listOf(task) + it).take(KEPT_TASKS) }
        requestId.ifEmpty { null }
    }

    suspend fun started(deviceId: String, requestId: String, taskId: String) {
        lock.withLock { change({ it.deviceId == deviceId && it.requestId == requestId && it.status == TaskStatus.STARTING }) { it.copy(status = TaskStatus.RUNNING, taskId = taskId) } }
    }

    /** An Error: true if it answers one of this phone's pending starts, which is then marked refused. */
    suspend fun refused(deviceId: String, requestId: String, message: String): Boolean = lock.withLock {
        requestId.isNotEmpty() &&
            change({ it.deviceId == deviceId && it.requestId == requestId && it.status == TaskStatus.STARTING }) {
                it.copy(status = TaskStatus.REFUSED, detail = message)
            } != null
    }

    /** The next piece of a reply task's answer; kept up to [MAX_ANSWER_CHARS]. */
    suspend fun output(deviceId: String, taskId: String, text: String) {
        lock.withLock {
            change({ it.deviceId == deviceId && it.taskId == taskId && it.status == TaskStatus.RUNNING }) {
                it.copy(output = appendAnswer(it.output, text))
            }
        }
    }

    /** The task's window closed; returns the task if it was one of this phone's. */
    suspend fun ended(deviceId: String, taskId: String, ok: Boolean): AgentTask? = lock.withLock {
        change({ it.deviceId == deviceId && it.taskId == taskId && it.status == TaskStatus.RUNNING }) {
            it.copy(status = if (ok) TaskStatus.DONE else TaskStatus.FAILED, detail = if (ok) "" else "the agent exited with an error")
        }
    }

    suspend fun timedOut(requestId: String) {
        lock.withLock { change({ it.requestId == requestId && it.status == TaskStatus.STARTING }) { it.copy(status = TaskStatus.FAILED, detail = "no answer") } }
    }

    fun disconnected(deviceId: String) = _tasks.update { list ->
        list.map { if (it.deviceId == deviceId && it.status == TaskStatus.RUNNING) it.copy(status = TaskStatus.LOST) else it }
    }

    fun forget(deviceId: String) = _tasks.update { list -> list.filterNot { it.deviceId == deviceId } }

    /** Applies [how] to the first task matching [which]; returns the changed task, or null if none matched. */
    private fun change(which: (AgentTask) -> Boolean, how: (AgentTask) -> AgentTask): AgentTask? {
        var changed: AgentTask? = null
        _tasks.update { list ->
            val i = list.indexOfFirst(which)
            if (i < 0) list else list.toMutableList().also { changed = how(it[i]); it[i] = changed!! }
        }
        return changed
    }
}

/** [answer] with [piece] added, cut at [MAX_ANSWER_CHARS] with a note once it is full. */
fun appendAnswer(answer: String, piece: String): String {
    if (answer.length >= MAX_ANSWER_CHARS) return answer
    val joined = answer + piece
    return if (joined.length <= MAX_ANSWER_CHARS) joined else joined.take(MAX_ANSWER_CHARS) + "\n[cut on this phone]"
}

/** What a finished task's notification says: the start of the answer for a reply task, else the prompt. */
fun answerPreview(task: AgentTask, max: Int = 120): String {
    val answer = task.output.trim()
    if (!task.reply || answer.isEmpty()) return task.excerpt
    return if (answer.length <= max) answer else answer.take(max - 1) + "…"
}

/** Line breaks as the computer expects them (\r is a control character), and no surrounding blanks. */
fun normalizePrompt(text: String) = text.replace("\r\n", "\n").replace('\r', '\n').trim()

/** What the computer accepts: not blank, at most 16 KiB of UTF-8, no control characters but newline and tab. */
fun validPrompt(prompt: String) =
    prompt.isNotBlank() &&
        prompt.encodeToByteArray().size <= MAX_PROMPT_BYTES &&
        prompt.none { it.isISOControl() && it != '\n' && it != '\t' }

/** The prompt's first line, cut to 80 characters, as the task list shows it. */
fun excerpt(prompt: String): String {
    val line = prompt.trim().lineSequence().first()
    return if (line.length <= 80) line else line.take(79) + "…"
}

/** Whether this phone may start a task on [computer], as the plugin screen says it. */
fun taskStatus(state: AgentTaskState?, connected: Boolean, computer: String): String = when {
    !connected -> "$computer is not connected"
    state == null -> "$computer's OmniLink has no agent tasks"
    state.allowed && state.replies -> "Allowed, answers on this phone"
    state.allowed -> "Allowed"
    else -> when (state.reason) {
        "", "off" -> "Turn on Allow agent tasks for this phone on $computer"
        "locked" -> "$computer is locked"
        "unsupported" -> "$computer has no agent launcher"
        "no-agent" -> "Choose a default agent on $computer first (omarchy default agent <name>)"
        else -> state.reason
    }
}

/** How a task in the list is described: its status, and why if it failed. */
fun taskLine(task: AgentTask): String = if (task.detail.isEmpty()) task.status.label else "${task.status.label}: ${task.detail}"

/** The share-sheet target "Ask agent on computer": starts the shared text as an agent task. */
class ShareAgentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        if (intent.action != Intent.ACTION_SEND || text == null) return finish()
        confirmShare("Ask the agent on your computer?", text) { (application as OmniLinkApp).agentTasks.share(text) }
    }
}
