//! Feature 4.6: AI agent usage on the phone, desktop → phone.
//!
//! The source is Omarchy's agents panel: one display-ready JSON record per
//! agent in `$XDG_STATE_HOME/omarchy/agents/usage/<id>.json`, which the
//! Omarchy shell refreshes on its own timer. Only the fields in `Record` are
//! read, so account names, emails, help texts and per-model usage never
//! leave the desktop. An agent goes out only if it has a limit or a balance
//! with a currency; the list is sorted by name.
//!
//! A device is off on every new session until it sends
//! `AgentUsageSync{enabled: true}`; it then gets the current `AgentUsage` at
//! once and again whenever it changes, never the same list twice in a row.
//! The phone never sends `AgentUsage`; if it does, no `dispatch` arm takes
//! it, so it gets `Error{UNSUPPORTED_MESSAGE}`. A missing directory or an
//! unreadable or malformed file is skipped, never an error.

use crate::server::Daemon;
use olp::v1;
use serde::Deserialize;
use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::Duration,
};
use tracing::{debug, info};

/// How often the directory is re-read while any device has sync on.
pub const POLL: Duration = Duration::from_secs(30);

pub struct Agents {
    /// Where the records are; see `Daemon::with_agents`.
    pub(crate) dir: PathBuf,
    pub(crate) poll: Duration,
    state: Mutex<State>,
    /// One `publish` at a time, so an older list never overtakes a newer.
    publishing: tokio::sync::Mutex<()>,
}

#[derive(Default)]
struct State {
    /// Devices with sync on → the last list sent to each.
    enabled: HashMap<String, Option<v1::AgentUsage>>,
    /// The poll task is running.
    polling: bool,
}

impl Default for Agents {
    fn default() -> Self {
        let state = match std::env::var_os("XDG_STATE_HOME") {
            Some(dir) if !dir.is_empty() => PathBuf::from(dir),
            _ => PathBuf::from(std::env::var_os("HOME").unwrap_or_default()).join(".local/state"),
        };
        Self {
            dir: state.join("omarchy/agents/usage"),
            poll: POLL,
            state: Mutex::default(),
            publishing: tokio::sync::Mutex::default(),
        }
    }
}

/// `AgentUsageSync` from a connected device. Turning it on sends the current
/// list, also when it already was on.
pub async fn sync(daemon: &Arc<Daemon>, device_id: &str, message: v1::AgentUsageSync) {
    let start_polling = {
        let mut state = daemon.agents.state.lock().unwrap();
        if message.enabled {
            state.enabled.insert(device_id.into(), None);
        } else {
            state.enabled.remove(device_id);
        }
        let start = message.enabled && !state.polling;
        state.polling |= start;
        start
    };
    info!(peer = %device_id, enabled = message.enabled, "agent usage sync");
    if start_polling {
        tokio::spawn(poll(daemon.clone()));
    }
    if message.enabled {
        publish(daemon).await;
    }
}

/// The device's session ended, a new one began or it was unpaired: sync is
/// off again.
pub fn forget(daemon: &Daemon, device_id: &str) {
    daemon
        .agents
        .state
        .lock()
        .unwrap()
        .enabled
        .remove(device_id);
}

// ponytail: polling, so a change reaches the phone up to 30 s late. Watch
// the directory with inotify if that delay matters.
async fn poll(daemon: Arc<Daemon>) {
    loop {
        tokio::time::sleep(daemon.agents.poll).await;
        {
            let mut state = daemon.agents.state.lock().unwrap();
            if state.enabled.is_empty() {
                state.polling = false;
                return;
            }
        }
        publish(&daemon).await;
    }
}

/// Sends the current list to every enabled device that does not have it.
async fn publish(daemon: &Daemon) {
    let agents = &daemon.agents;
    let _one = agents.publishing.lock().await;
    let dir = agents.dir.clone();
    let usage = tokio::task::spawn_blocking(move || read(&dir))
        .await
        .unwrap_or_default();
    let targets: Vec<String> = agents
        .state
        .lock()
        .unwrap()
        .enabled
        .iter_mut()
        .filter(|(_, last)| last.as_ref() != Some(&usage))
        .map(|(id, last)| {
            *last = Some(usage.clone());
            id.clone()
        })
        .collect();
    for id in targets {
        if let Err(error) = daemon.send_to(&id, &usage).await {
            debug!(peer = %id, "agent usage not sent: {error:#}");
        }
    }
}

/// Every agent in `dir` with something to show, sorted by name.
fn read(dir: &Path) -> v1::AgentUsage {
    let entries = match std::fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(error) => {
            debug!(dir = %dir.display(), "no agent usage: {error}");
            return v1::AgentUsage::default();
        }
    };
    let mut agents: Vec<v1::Agent> = entries
        .flatten()
        .map(|entry| entry.path())
        .filter(|path| path.extension().is_some_and(|e| e == "json"))
        .filter_map(|path| {
            let record = std::fs::read(&path)
                .map_err(anyhow::Error::from)
                .and_then(|bytes| Ok(serde_json::from_slice::<Record>(&bytes)?));
            match record {
                Ok(record) => agent(record),
                Err(error) => {
                    debug!(file = %path.display(), "agent usage skipped: {error}");
                    None
                }
            }
        })
        .collect();
    agents.sort_by(|a, b| a.name.cmp(&b.name).then_with(|| a.id.cmp(&b.id)));
    v1::AgentUsage { agents }
}

/// The fields of an Omarchy usage record that may go to the phone; serde
/// ignores the rest.
#[derive(Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
struct Record {
    id: String,
    name: String,
    tier_label: String,
    limits: Vec<Limit>,
    balance: Option<Balance>,
    today_prompts: u32,
    today_total_tokens: u64,
    updated_at: String,
    limits_stale: bool,
}

#[derive(Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
struct Limit {
    label: String,
    percent: f32,
    resets_at: Option<String>,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Balance {
    remaining: f64,
    currency: String,
}

/// The record as sent, or `None` if it has neither a limit nor a balance.
fn agent(record: Record) -> Option<v1::Agent> {
    let balance = record.balance.filter(|b| !b.currency.is_empty());
    if record.limits.is_empty() && balance.is_none() {
        return None;
    }
    let limits = record.limits.into_iter().map(|limit| v1::AgentLimit {
        window_seconds: window_seconds(&limit.label),
        used: limit.percent.clamp(0.0, 1.0),
        resets_at: limit.resets_at.as_deref().and_then(unix).unwrap_or(0),
        label: limit.label,
    });
    Some(v1::Agent {
        id: record.id,
        name: record.name,
        tier: record.tier_label,
        limits: limits.collect(),
        balance: balance.map(|b| v1::AgentBalance {
            remaining: b.remaining,
            currency: b.currency,
        }),
        today_prompts: record.today_prompts,
        today_tokens: record.today_total_tokens,
        updated_at: unix(&record.updated_at).unwrap_or(0),
        stale: record.limits_stale,
    })
}

/// The window a limit's label names: "Session (5-hour)", "Weekly (7-day)",
/// "720h window"; 0 if it names none.
fn window_seconds(label: &str) -> i64 {
    label
        .split(|c: char| c.is_whitespace() || c == '(' || c == ')')
        .find_map(|word| {
            let digits = word.find(|c: char| !c.is_ascii_digit())?;
            let count: i64 = word[..digits].parse().ok()?;
            let unit = match word[digits..].trim_start_matches('-') {
                "h" | "hour" | "hours" => 3600,
                "d" | "day" | "days" => 86400,
                _ => return None,
            };
            Some(count * unit)
        })
        // A label without a length ("Fable Weekly") still names its window.
        .or_else(|| {
            let label = label.to_lowercase();
            [("weekly", 604800), ("daily", 86400), ("monthly", 2592000)]
                .into_iter()
                .find(|(word, _)| label.contains(word))
                .map(|(_, seconds)| seconds)
        })
        .unwrap_or(0)
}

/// Unix seconds of an ISO 8601 date and time such as
/// `2026-12-08T14:20:17.870470+00:00`; no offset means UTC.
fn unix(text: &str) -> Option<i64> {
    let number = |s: &str| match s.bytes().all(|b| b.is_ascii_digit()) && !s.is_empty() {
        true => s.parse::<i64>().ok(),
        false => None,
    };
    let (date, time) = text.split_once(['T', ' '])?;
    let mut date = date.split('-').map(number);
    let (y, m, d) = (date.next()??, date.next()??, date.next()??);
    if date.next().is_some() || !(1..=12).contains(&m) || !(1..=31).contains(&d) {
        return None;
    }
    let (clock, offset) = match time.strip_suffix('Z') {
        Some(clock) => (clock, 0),
        None => match time.rfind(['+', '-']) {
            Some(at) => {
                let (hours, minutes) = time[at + 1..].split_once(':')?;
                let offset = number(hours)? * 3600 + number(minutes)? * 60;
                let sign = if time.as_bytes()[at] == b'-' { -1 } else { 1 };
                (&time[..at], sign * offset)
            }
            None => (time, 0),
        },
    };
    let clock = clock.split('.').next()?;
    let mut clock = clock.split(':').map(number);
    let (h, min, s) = (clock.next()??, clock.next()??, clock.next()??);
    // Days since 1970-01-01 (Howard Hinnant's days_from_civil).
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let doy = (153 * ((m + 9) % 12) + 2) / 5 + d - 1;
    let days = era * 146097 + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719468;
    Some(days * 86400 + h * 3600 + min * 60 + s - offset)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_from_labels() {
        assert_eq!(window_seconds("Session (5-hour)"), 18000);
        assert_eq!(window_seconds("Weekly (7-day)"), 604800);
        assert_eq!(window_seconds("720h window"), 2592000);
        assert_eq!(window_seconds("Fable Weekly"), 604800);
        assert_eq!(window_seconds("Daily requests"), 86400);
        assert_eq!(window_seconds("Key limit"), 0);
        assert_eq!(window_seconds("GPT-5 (3-weeks)"), 0);
    }

    #[test]
    fn iso_dates() {
        assert_eq!(unix("1970-01-01T00:00:00Z"), Some(0));
        assert_eq!(unix("2026-12-08T14:20:17.870470+00:00"), Some(1796739617));
        assert_eq!(unix("2026-12-08T16:20:17+02:00"), Some(1796739617));
        assert_eq!(unix("2026-12-08T09:50:17-04:30"), Some(1796739617));
        assert_eq!(unix("2000-02-29T00:00:00"), Some(951782400));
        assert_eq!(unix(""), None);
        assert_eq!(unix("soon"), None);
        assert_eq!(unix("2026-13-01T00:00:00Z"), None);
    }

    #[test]
    fn records_become_agents() {
        let json = r#"{
            "id": "claude", "name": "Claude", "tierLabel": "Max 5x",
            "accountName": "someone@example.com", "authHelpText": "sign in",
            "limits": [
                {"label": "Session (5-hour)", "percent": 0.14, "resetsAt": "1970-01-01T00:01:00Z"},
                {"label": "Key limit", "percent": 1.5, "resetsAt": ""}
            ],
            "todayPrompts": 32, "todayTotalTokens": 151315262,
            "modelUsage": {"m": {"inputTokens": 1}},
            "updatedAt": "1970-01-01T00:00:10+00:00", "limitsStale": true
        }"#;
        let claude = agent(serde_json::from_str(json).unwrap()).unwrap();
        assert_eq!(
            claude,
            v1::Agent {
                id: "claude".into(),
                name: "Claude".into(),
                tier: "Max 5x".into(),
                limits: vec![
                    v1::AgentLimit {
                        label: "Session (5-hour)".into(),
                        used: 0.14,
                        resets_at: 60,
                        window_seconds: 18000,
                    },
                    v1::AgentLimit {
                        label: "Key limit".into(),
                        used: 1.0,
                        resets_at: 0,
                        window_seconds: 0,
                    },
                ],
                balance: None,
                today_prompts: 32,
                today_tokens: 151315262,
                updated_at: 10,
                stale: true,
            }
        );
        let prepaid = r#"{"id": "d", "name": "D", "limits": [],
            "balance": {"remaining": 6.63, "funded": 0, "currency": "USD"}}"#;
        let prepaid = agent(serde_json::from_str(prepaid).unwrap()).unwrap();
        assert_eq!(prepaid.balance.unwrap().currency, "USD");
        // Neither limits nor a balance with a currency: nothing to show.
        let empty = r#"{"id": "e", "name": "E", "limits": [], "balance": {"remaining": 1}}"#;
        assert!(agent(serde_json::from_str(empty).unwrap()).is_none());
    }
}
