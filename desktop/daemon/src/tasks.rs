//! Feature 4.7: agentic actions from the phone. The phone sends a prompt and
//! the desktop's default AI agent opens with it in a terminal window.
//! Omarchy starts that agent unattended (no "may I run this?" questions), so
//! a task is as good as running commands on this computer: each one waits for
//! the user to choose Run in a notification here (`Desktop::confirm`, at most
//! `CONFIRM_TIMEOUT`), one question per phone at a time, and at most
//! `MAX_RUNNING` tasks per phone run at once.
//!
//! The desktop authorizes it per phone, like remote input (`input`): a
//! registry setting "Allow agent tasks", off by default (D-Bus
//! `AgentTasks`/`SetAgentTasks`), and `AgentTaskState` after every Hello and
//! on change ("off", "locked", "unsupported": no agent launcher), sharing
//! remote input's `Gate` and lock polling. `StartAgentTask` is checked
//! (`validate`), against a fresh state and against the phone's last start
//! (`START_INTERVAL`), then started through `Desktop::start_agent` and
//! answered with `AgentTaskStarted`; any refusal is `Error{INVALID}`.
//!
//! While a task started on its current session runs, the phone "has agent
//! tasks running": `Event::AgentTaskActive` (D-Bus `AgentTaskActive`,
//! `AgentTaskRunning`) for the bar widget and the app, and a low-urgency
//! notification "<phone> started an agent task" with the prompt's start,
//! closed when the agent's window closes. Then the phone gets
//! `AgentTaskEnded`, unless its session ended meanwhile: the session's end
//! forgets its tasks but never closes an agent's window.

use crate::{
    files, input, notifications, notify,
    server::{Daemon, Event},
};
use anyhow::{Context, Result, ensure};
use olp::v1;
use std::{
    collections::{HashMap, HashSet},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{io::AsyncReadExt, process::Child};
use tracing::{info, warn};

/// The longest prompt, in bytes of UTF-8.
pub const MAX_PROMPT: usize = 16 * 1024;
/// At most one start per phone this often.
const START_INTERVAL: Duration = Duration::from_secs(5);
/// How much of the prompt the notification shows, in bytes.
const PREVIEW: usize = 80;
/// How much of the prompt the Run/Reject question shows, in bytes.
const QUESTION: usize = 600;
/// Unanswered this long, the question counts as Reject.
pub const CONFIRM_TIMEOUT: Duration = Duration::from_secs(60);
/// Tasks one phone may have running at once.
const MAX_RUNNING: usize = 3;
/// The most one AgentTaskOutput carries, in bytes of UTF-8.
pub const OUTPUT_PIECE: usize = 8 * 1024;
/// The most of a reply task's output sent to the phone.
pub const OUTPUT_LIMIT: usize = 256 * 1024;
/// A reply agent still running after this is stopped.
const REPLY_LIMIT: Duration = Duration::from_secs(600);
/// How long the reply agent's list of AI choices is reused.
const AGENTS_FRESH: Duration = Duration::from_secs(60);
/// The most AI choices passed on, and the longest name.
const MAX_AGENTS: usize = 16;
const MAX_AGENT_NAME: usize = 40;

#[derive(Default)]
pub struct Tasks {
    gate: input::Gate<v1::AgentTaskState>,
    /// Devices → their current session's tasks that still run; never an
    /// empty set.
    running: Mutex<HashMap<String, HashSet<String>>>,
    /// When each device last started one, across sessions.
    started: Mutex<HashMap<String, Instant>>,
    /// Devices whose task waits for the user's Run or Reject.
    asking: Mutex<HashSet<String>>,
    /// The reply agent's AI choices, and when they were asked for: the
    /// state is rebuilt every 2 s while a phone is connected.
    agents: Mutex<Option<(Instant, Vec<String>)>>,
    /// The reply agent is being asked for them now.
    listing: AtomicBool,
    /// `REPLY_LIMIT` unless a test set another.
    reply_limit: Mutex<Option<Duration>>,
}

impl Tasks {
    /// Whether a task the device started on its current session runs now
    /// (D-Bus `AgentTaskRunning`).
    pub fn running(&self, device_id: &str) -> bool {
        self.running.lock().unwrap().contains_key(device_id)
    }

    /// How long a reply agent may run (tests).
    pub fn set_reply_limit(&self, limit: Duration) {
        *self.reply_limit.lock().unwrap() = Some(limit);
    }

    fn reply_limit(&self) -> Duration {
        self.reply_limit.lock().unwrap().unwrap_or(REPLY_LIMIT)
    }
}

/// A reply agent's process group. An agent app such as Claude Code runs
/// below `omnilink-reply-agent`, so stopping only the child would leave it
/// working: dropped before `finished`, this kills the whole group.
struct Group(Option<libc::pid_t>);

impl Group {
    /// `child` must not have been waited for, and lead its own group
    /// (`Desktop::start_reply_agent`).
    fn of(child: &Child) -> Self {
        Self(child.id().and_then(|id| id.try_into().ok()))
    }

    /// The agent exited by itself. What it left open on purpose (a window
    /// for the user) stays.
    fn finished(&mut self) {
        self.0 = None;
    }
}

impl Drop for Group {
    fn drop(&mut self) {
        if let Some(group) = self.0 {
            // SAFETY: only sends a signal. The leader has not been reaped,
            // so its id cannot belong to another process; a child that
            // leads no group makes this fail with ESRCH.
            unsafe { libc::killpg(group, libc::SIGKILL) };
        }
    }
}

/// A launcher that exits non-zero sooner than this failed to open the
/// agent; later, the user closed its window.
const OPEN_FAILURE: std::time::Duration = std::time::Duration::from_secs(3);

/// Reason: the launcher is there, but no default agent is chosen.
pub const NO_AGENT: &str = "no-agent";

/// What the device may do now. With a reply agent (4.14), tasks are
/// allowed even without a terminal launcher or a chosen default agent; a
/// start of the other kind is then refused in `start`. A phone with the
/// setting off is told nothing about the reply agent. Awaited in the
/// handshake, so nothing slow here.
async fn state(daemon: &Arc<Daemon>, device_id: &str) -> v1::AgentTaskState {
    let setting = daemon.registry.agent_tasks(device_id);
    let replies = setting == Some(true) && daemon.desktop.reply_supported().await;
    let supported = async { replies || daemon.desktop.agent_supported().await };
    let mut refused = input::refusal(daemon, setting, supported).await;
    if refused.is_none() && !replies && !daemon.desktop.agent_chosen().await {
        refused = Some(NO_AGENT);
    }
    let reply_agents = if replies {
        reply_agents(daemon, device_id)
    } else {
        Vec::new()
    };
    v1::AgentTaskState {
        allowed: refused.is_none(),
        reason: refused.unwrap_or_default().into(),
        replies,
        reply_agents,
    }
}

/// The reply agent's AI choices as last listed, none at first. Older than
/// `AGENTS_FRESH`, they are asked for again in the background (a process
/// start, up to seconds), and the device gets its state if they changed.
fn reply_agents(daemon: &Arc<Daemon>, device_id: &str) -> Vec<String> {
    let tasks = &daemon.tasks;
    let (fresh, agents) = match &*tasks.agents.lock().unwrap() {
        Some((at, agents)) => (at.elapsed() < AGENTS_FRESH, agents.clone()),
        None => (false, Vec::new()),
    };
    if !fresh && !tasks.listing.swap(true, Ordering::Relaxed) {
        let (daemon, device_id) = (daemon.clone(), device_id.to_string());
        tokio::spawn(async move {
            let agents = daemon.desktop.reply_agents().await;
            *daemon.tasks.agents.lock().unwrap() = Some((Instant::now(), agents));
            daemon.tasks.listing.store(false, Ordering::Relaxed);
            // Other connected devices get it from the 2 s poll.
            refresh(&daemon, &device_id).await;
        });
    }
    agents
}

/// The AI choices in `omnilink-reply-agent --list-agents` output: one per
/// line, plain names only (letters, digits, `.`, `_`, `-`), no repeats, at
/// most `MAX_AGENTS`.
pub fn agent_names(listed: &str) -> Vec<String> {
    let plain = |name: &&str| {
        !name.is_empty()
            && name.len() <= MAX_AGENT_NAME
            && name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
    };
    let mut names: Vec<String> = Vec::new();
    for name in listed.lines().map(str::trim).filter(plain) {
        if !names.iter().any(|known| known == name) {
            names.push(name.into());
        }
    }
    names.truncate(MAX_AGENTS);
    names
}

/// The device's session is starting: its first state, to go right after
/// the Hello (and remote input's state). `input::hello` started the lock
/// polling.
pub async fn hello(daemon: &Arc<Daemon>, device_id: &str) -> v1::AgentTaskState {
    let state = state(daemon, device_id);
    daemon.tasks.gate.hello(device_id, state).await
}

/// Sends the device its state if it changed.
pub async fn refresh(daemon: &Arc<Daemon>, device_id: &str) {
    let changed = |state: &v1::AgentTaskState| {
        info!(peer = %device_id, allowed = state.allowed, reason = %state.reason, "agent tasks");
    };
    let state = state(daemon, device_id);
    daemon
        .tasks
        .gate
        .refresh(daemon, device_id, state, changed)
        .await;
}

/// D-Bus `SetAgentTasks`. Returns whether the device is paired.
pub async fn set(daemon: &Arc<Daemon>, device_id: &str, on: bool) -> Result<bool> {
    if !daemon.registry.set_agent_tasks(device_id, on)? {
        return Ok(false);
    }
    input::poll(daemon);
    refresh(daemon, device_id).await;
    Ok(true)
}

/// A prompt the agent may get: not blank, at most `MAX_PROMPT` bytes, no
/// control characters but newline and tab.
pub fn validate(prompt: &str) -> Result<()> {
    ensure!(!prompt.trim().is_empty(), "the prompt is empty");
    ensure!(
        prompt.len() <= MAX_PROMPT,
        "the prompt is over {MAX_PROMPT} bytes"
    );
    let control = |c: char| c.is_control() && c != '\n' && c != '\t';
    ensure!(
        !prompt.chars().any(control),
        "the prompt has control characters"
    );
    Ok(())
}

/// `StartAgentTask` with message id `request_id` from a connected device.
pub async fn start(
    daemon: &Arc<Daemon>,
    device_id: &str,
    request_id: &str,
    message: v1::StartAgentTask,
) -> Result<()> {
    let (prompt, reply, agent) = (message.prompt, message.reply, message.agent);
    validate(&prompt)?;
    // Not the last state polled: the screen may have locked since.
    refresh(daemon, device_id).await;
    let tasks = &daemon.tasks;
    let state = tasks.gate.get(device_id).unwrap_or_default();
    ensure!(
        state.allowed,
        "agent tasks are not allowed ({}); wait for AgentTaskState{{allowed: true}}",
        state.reason
    );
    if reply {
        ensure!(state.replies, "this computer has no reply agent");
        ensure!(
            agent.is_empty() || state.reply_agents.contains(&agent),
            "the reply agent does not offer {agent:?}"
        );
    } else {
        ensure!(
            daemon.desktop.agent_supported().await && daemon.desktop.agent_chosen().await,
            "this computer only takes tasks that reply to the phone"
        );
    }
    {
        let mut started = tasks.started.lock().unwrap();
        let now = Instant::now();
        let recent = started
            .get(device_id)
            .is_some_and(|last| now.duration_since(*last) < START_INTERVAL);
        ensure!(!recent, "another agent task started less than 5 s ago");
        let running = tasks
            .running
            .lock()
            .unwrap()
            .get(device_id)
            .map_or(0, |ids| ids.len());
        ensure!(
            running < MAX_RUNNING,
            "{MAX_RUNNING} agent tasks are already running"
        );
        ensure!(
            tasks.asking.lock().unwrap().insert(device_id.into()),
            "another agent task waits for an answer on the computer"
        );
        started.insert(device_id.into(), now);
    }
    // Asking takes up to a minute: not on the session's reader loop.
    let (daemon, device_id, request_id) = (
        daemon.clone(),
        device_id.to_string(),
        request_id.to_string(),
    );
    tokio::spawn(async move {
        let kind = Kind { reply, agent };
        let result = confirm_and_start(&daemon, &device_id, &request_id, prompt, kind).await;
        daemon.tasks.asking.lock().unwrap().remove(&device_id);
        if let Err(error) = result {
            info!(peer = %device_id, "agent task refused: {error:#}");
            let refused = v1::Error {
                code: v1::ErrorCode::Invalid as i32,
                message: format!("{error:#}"),
            };
            let _ = daemon.reply_to(&device_id, &request_id, &refused).await;
        }
    });
    Ok(())
}

/// What kind of task to start: the default agent in a window, or the
/// reply agent (4.14) with `agent` as its AI choice.
struct Kind {
    reply: bool,
    agent: String,
}

async fn confirm_and_start(
    daemon: &Arc<Daemon>,
    device_id: &str,
    request_id: &str,
    prompt: String,
    kind: Kind,
) -> Result<()> {
    let tasks = &daemon.tasks;
    let name = daemon.connected().remove(device_id).unwrap_or_default();
    let question = format!("Run an agent task from {name}?");
    let mut warning = "The agent will act without asking first.".to_string();
    if kind.reply {
        warning += " Its answer goes to the phone.";
        if !kind.agent.is_empty() {
            warning += &format!(" AI: {}.", kind.agent);
        }
    }
    let body = format!(
        "{}\n\n{}",
        notifications::escape(&notifications::truncate(prompt.trim(), QUESTION)),
        notifications::escape(&warning)
    );
    let answer = tokio::time::timeout(CONFIRM_TIMEOUT, daemon.desktop.confirm(&question, &body));
    ensure!(
        matches!(answer.await, Ok(true)),
        "the computer's user did not choose Run"
    );
    // The screen may have locked, or the setting gone off, while it asked.
    refresh(daemon, device_id).await;
    ensure!(
        tasks.gate.get(device_id).unwrap_or_default().allowed,
        "agent tasks are no longer allowed"
    );
    let child = if kind.reply {
        daemon.desktop.start_reply_agent(&prompt, &kind.agent)
    } else {
        daemon.desktop.start_agent(&prompt)
    }
    .context("could not start the agent")?;
    let group = kind.reply.then(|| Group::of(&child));
    let task_id = files::uuid();
    let first = {
        let mut running = tasks.running.lock().unwrap();
        let ids = running.entry(device_id.into()).or_default();
        ids.insert(task_id.clone());
        ids.len() == 1
    };
    if first {
        daemon.emit(Event::AgentTaskActive(device_id.into(), true));
    }
    info!(peer = %device_id, task = %task_id, "agent task started");
    let started = v1::AgentTaskStarted {
        task_id: task_id.clone(),
    };
    let _ = daemon.reply_to(device_id, request_id, &started).await;
    let summary = format!("{name} started an agent task");
    let body = notifications::escape(&notifications::truncate(prompt.trim(), PREVIEW));
    tokio::spawn(watch(
        daemon.clone(),
        device_id.into(),
        task_id,
        child,
        group,
        summary,
        body,
    ));
    Ok(())
}

/// Shows the task until its window closes (or, with `group`, its reply agent
/// ends), then tells the phone.
async fn watch(
    daemon: Arc<Daemon>,
    device_id: String,
    task_id: String,
    mut child: Child,
    group: Option<Group>,
    summary: String,
    body: String,
) {
    let (bus, desktop) = (daemon.notifications.bus().cloned(), daemon.desktop.clone());
    let daemon = Arc::downgrade(&daemon);
    let notification = match &bus {
        Some(bus) => notify::indicator(bus, &summary, &body)
            .await
            .inspect_err(|error| warn!("could not show the agent task notice: {error}"))
            .ok(),
        None => None,
    };
    let started = std::time::Instant::now();
    let ok = if let Some(mut group) = group {
        let limit = daemon
            .upgrade()
            .map_or(REPLY_LIMIT, |daemon| daemon.tasks.reply_limit());
        let stdout = child.stdout.take();
        let send = forward(daemon.clone(), device_id.clone(), task_id.clone(), stdout);
        // Waited for only once its output ended: until then its group's id
        // stays its own.
        let run = async {
            send.await;
            child.wait().await
        };
        match tokio::time::timeout(limit, run).await {
            Ok(Ok(status)) => {
                group.finished();
                status.success()
            }
            Ok(Err(error)) => {
                warn!(task = %task_id, "lost the reply agent: {error}");
                false
            }
            Err(_) => {
                warn!(task = %task_id, "the reply agent ran too long; stopping it");
                drop(group);
                let _ = child.wait().await;
                false
            }
        }
    } else {
        match child.wait().await {
            // Closing the window ends the agent with a signal, so the terminal
            // exits non-zero: only an early exit means it never opened.
            Ok(status) => status.success() || started.elapsed() >= OPEN_FAILURE,
            Err(error) => {
                warn!(task = %task_id, "lost the agent: {error}");
                false
            }
        }
    };
    info!(peer = %device_id, task = %task_id, ok, "agent task ended");
    if let Some(daemon) = daemon.upgrade()
        && ended(&daemon, &device_id, &task_id)
    {
        let message = v1::AgentTaskEnded { task_id, ok };
        let _ = daemon.send_to(&device_id, &message).await;
    }
    if let (Some(bus), Some(notification)) = (bus, notification) {
        let _ = notify::close(&bus, notification).await;
        desktop.dismiss_notification(&summary).await;
    }
}

/// Sends what the reply agent writes to the phone as AgentTaskOutput, in
/// order, until it closes its stdout, at most `OUTPUT_LIMIT` bytes.
async fn forward(
    daemon: std::sync::Weak<Daemon>,
    device_id: String,
    task_id: String,
    stdout: Option<tokio::process::ChildStdout>,
) {
    let Some(mut stdout) = stdout else { return };
    let mut pending = Vec::new();
    let mut sent = 0usize;
    let mut buf = [0u8; 4096];
    loop {
        let read = stdout.read(&mut buf).await.unwrap_or(0);
        let done = read == 0;
        if sent < OUTPUT_LIMIT {
            pending.extend_from_slice(&buf[..read]);
            while let Some(text) = take_text(&mut pending, OUTPUT_PIECE, done) {
                let Some(daemon) = daemon.upgrade() else {
                    return;
                };
                let cut = sent + text.len() > OUTPUT_LIMIT;
                let text = if cut {
                    "\n[the rest of the answer was cut: over 256 KiB]".to_string()
                } else {
                    text
                };
                sent += text.len().max(if cut { OUTPUT_LIMIT } else { 0 });
                if !daemon
                    .tasks
                    .running
                    .lock()
                    .unwrap()
                    .get(&device_id)
                    .is_some_and(|ids| ids.contains(&task_id))
                {
                    return;
                }
                let piece = v1::AgentTaskOutput {
                    task_id: task_id.clone(),
                    text,
                };
                let _ = daemon.send_to(&device_id, &piece).await;
                if cut {
                    pending.clear();
                    break;
                }
            }
        }
        // Past the limit the agent's output is read and dropped, so it never
        // blocks on a full pipe.
        if done {
            return;
        }
    }
}

/// The next piece of `pending` to send: the longest prefix of at most `max`
/// bytes that ends on a character boundary. Without `flush` an incomplete
/// character at the end waits for its next bytes; with it (the output has
/// ended) what is left goes as is. Invalid bytes become U+FFFD.
pub fn take_text(pending: &mut Vec<u8>, max: usize, flush: bool) -> Option<String> {
    if pending.is_empty() {
        return None;
    }
    let n = pending.len().min(max);
    let valid = match std::str::from_utf8(&pending[..n]) {
        Ok(_) => n,
        Err(error) if error.valid_up_to() > 0 => error.valid_up_to(),
        // Bytes that can never be a character: replace them and go on.
        Err(error) if error.error_len().is_some() => error.error_len().unwrap(),
        // An incomplete character at the very start.
        Err(_) if n < pending.len() || flush => n,
        Err(_) => return None,
    };
    let text = String::from_utf8_lossy(&pending[..valid]).into_owned();
    pending.drain(..valid);
    Some(text)
}

/// Removes a finished task. Returns whether it was one of the device's
/// current session.
fn ended(daemon: &Daemon, device_id: &str, task_id: &str) -> bool {
    let mut running = daemon.tasks.running.lock().unwrap();
    let Some(ids) = running.get_mut(device_id) else {
        return false;
    };
    if !ids.remove(task_id) {
        return false;
    }
    if ids.is_empty() {
        running.remove(device_id);
        drop(running);
        daemon.emit(Event::AgentTaskActive(device_id.into(), false));
    }
    true
}

/// A new session replaced the device's last one: its tasks are no longer
/// reported. Their windows stay.
pub fn restart(daemon: &Daemon, device_id: &str) {
    let gone = daemon.tasks.running.lock().unwrap().remove(device_id);
    if gone.is_some() {
        daemon.emit(Event::AgentTaskActive(device_id.into(), false));
    }
}

/// The device's session ended or it was unpaired.
pub fn forget(daemon: &Daemon, device_id: &str) {
    daemon.tasks.gate.forget(device_id);
    restart(daemon, device_id);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prompts_are_checked() {
        assert!(validate("Review this project").is_ok());
        assert!(validate("Line one\n\tindented\r\n").is_err());
        assert!(validate("Line one\n\tindented\n").is_ok());
        assert!(validate("").is_err());
        assert!(validate(" \n\t ").is_err());
        assert!(validate("bell\u{7}").is_err());
        assert!(validate("escape\u{1b}[31m").is_err());
        assert!(validate("delete\u{7f}").is_err());
        assert!(validate("c1\u{85}").is_err());
        assert!(validate("ünïcødé ✓").is_ok());
        assert!(validate(&"a".repeat(MAX_PROMPT)).is_ok());
        assert!(validate(&"a".repeat(MAX_PROMPT + 1)).is_err());
        // Bytes, not characters: 8193 two-byte characters are too many.
        assert!(validate(&"ü".repeat(MAX_PROMPT / 2 + 1)).is_err());
    }

    #[test]
    fn agent_names_are_plain_and_unique() {
        let listed = "claude\n gpt-5 \n\nlocal.llama\nclaude\nbad name\nsemi;colon\n";
        assert_eq!(agent_names(listed), ["claude", "gpt-5", "local.llama"]);
        assert!(agent_names("").is_empty());
        let many: String = (0..40).map(|i| format!("a{i}\n")).collect();
        assert_eq!(agent_names(&many).len(), MAX_AGENTS);
        assert!(agent_names(&"x".repeat(MAX_AGENT_NAME + 1)).is_empty());
    }

    #[test]
    fn output_is_cut_on_character_boundaries() {
        let mut pending = "aü".as_bytes().to_vec();
        pending.push(0xe2); // the first byte of a three-byte character
        assert_eq!(take_text(&mut pending, 8, false).as_deref(), Some("aü"));
        assert_eq!(take_text(&mut pending, 8, false), None);
        pending.extend_from_slice(&[0x9c, 0x93]); // the rest of the check mark
        assert_eq!(take_text(&mut pending, 8, false).as_deref(), Some("✓"));
        // A piece never splits a character, even when max lands inside one.
        let mut pending = "üüü".as_bytes().to_vec();
        assert_eq!(take_text(&mut pending, 3, false).as_deref(), Some("ü"));
        // Invalid bytes are replaced rather than stalling the output.
        let mut pending = vec![0xff, b'o', b'k'];
        assert_eq!(
            take_text(&mut pending, 8, false).as_deref(),
            Some("\u{fffd}")
        );
        assert_eq!(take_text(&mut pending, 8, false).as_deref(), Some("ok"));
        // At the end, a cut-off character is sent as it is.
        let mut pending = vec![0xe2, 0x9c];
        assert_eq!(
            take_text(&mut pending, 8, true).as_deref(),
            Some("\u{fffd}")
        );
        assert!(pending.is_empty());
    }
}
