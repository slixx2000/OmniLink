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
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use tokio::process::Child;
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
}

impl Tasks {
    /// Whether a task the device started on its current session runs now
    /// (D-Bus `AgentTaskRunning`).
    pub fn running(&self, device_id: &str) -> bool {
        self.running.lock().unwrap().contains_key(device_id)
    }
}

/// A launcher that exits non-zero sooner than this failed to open the
/// agent; later, the user closed its window.
const OPEN_FAILURE: std::time::Duration = std::time::Duration::from_secs(3);

/// Reason: the launcher is there, but no default agent is chosen.
pub const NO_AGENT: &str = "no-agent";

/// What the device may do now.
async fn state(daemon: &Daemon, device_id: &str) -> v1::AgentTaskState {
    let setting = daemon.registry.agent_tasks(device_id);
    let mut refused = input::refusal(daemon, setting, daemon.desktop.agent_supported()).await;
    if refused.is_none() && !daemon.desktop.agent_chosen().await {
        refused = Some(NO_AGENT);
    }
    v1::AgentTaskState {
        allowed: refused.is_none(),
        reason: refused.unwrap_or_default().into(),
    }
}

/// The device's session is starting: its first state, to go right after
/// the Hello (and remote input's state). `input::hello` started the lock
/// polling.
pub async fn hello(daemon: &Daemon, device_id: &str) -> v1::AgentTaskState {
    let state = state(daemon, device_id);
    daemon.tasks.gate.hello(device_id, state).await
}

/// Sends the device its state if it changed.
pub async fn refresh(daemon: &Daemon, device_id: &str) {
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
    let prompt = message.prompt;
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
        let result = confirm_and_start(&daemon, &device_id, &request_id, prompt).await;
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

async fn confirm_and_start(
    daemon: &Arc<Daemon>,
    device_id: &str,
    request_id: &str,
    prompt: String,
) -> Result<()> {
    let tasks = &daemon.tasks;
    let name = daemon.connected().remove(device_id).unwrap_or_default();
    let question = format!("Run an agent task from {name}?");
    let body = format!(
        "{}\n\nThe agent will act without asking first.",
        notifications::escape(&notifications::truncate(prompt.trim(), QUESTION))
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
    let child = daemon
        .desktop
        .start_agent(&prompt)
        .context("could not start the agent")?;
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
        summary,
        body,
    ));
    Ok(())
}

/// Shows the task until its window closes, then tells the phone.
async fn watch(
    daemon: Arc<Daemon>,
    device_id: String,
    task_id: String,
    mut child: Child,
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
    let ok = match child.wait().await {
        // Closing the window ends the agent with a signal, so the terminal
        // exits non-zero: only an early exit means it never opened.
        Ok(status) => status.success() || started.elapsed() >= OPEN_FAILURE,
        Err(error) => {
            warn!(task = %task_id, "lost the agent: {error}");
            false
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
}
