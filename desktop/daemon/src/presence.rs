//! Feature 3.6: presence lock. Locks this computer when a paired phone
//! leaves, for each phone the user opted in on the desktop (the registry's
//! `presence_lock`, off by default; D-Bus `SetPresenceLock`).
//!
//! "Leaves": its session ended and no new one began within the grace
//! (`GRACE`, `Daemon::with_presence_grace` in tests), on tokio's monotonic
//! clock, so time the computer spends suspended does not count. Only a
//! device that had a session while its setting was on arms the lock: a phone
//! not seen since the daemon started, or since the setting was turned on,
//! never locks anything. A new session, turning the setting off or unpairing
//! cancels a pending lock. It only ever locks, never unlocks, and does
//! nothing when the screen is locked already. A lock done is announced as
//! `Event::PresenceLocked`.

use crate::server::{Daemon, Event};
use anyhow::Result;
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::Duration,
};
use tracing::{info, warn};

/// How long a device may be gone before the lock. "Gone" starts when its
/// session ends: up to `Keepalive::gone` after a phone goes out of range.
// ponytail: one constant for every device; make it a setting if users ask.
pub const GRACE: Duration = Duration::from_secs(60);

pub struct Presence {
    pub(crate) grace: Duration,
    state: Mutex<State>,
}

#[derive(Default)]
struct State {
    /// Devices seen in a session with the setting on → the token of their
    /// pending lock, `None` while they are present.
    seen: HashMap<String, Option<u64>>,
    next: u64,
}

impl Default for Presence {
    fn default() -> Self {
        Self {
            grace: GRACE,
            state: Mutex::default(),
        }
    }
}

fn enabled(daemon: &Daemon, device_id: &str) -> bool {
    daemon.registry.presence_lock(device_id) == Some(true)
}

/// A session of the device began.
pub fn connected(daemon: &Daemon, device_id: &str) {
    let on = enabled(daemon, device_id);
    let mut state = daemon.presence.state.lock().unwrap();
    let before = match on {
        true => state.seen.insert(device_id.into(), None),
        false => state.seen.remove(device_id),
    };
    if let Some(Some(_)) = before {
        info!(peer = %device_id, "presence lock cancelled: the device is back");
    }
}

/// The device's last session ended: arms the lock if it was seen with the
/// setting on.
pub fn left(daemon: &Arc<Daemon>, device_id: &str) {
    let on = enabled(daemon, device_id);
    let mut state = daemon.presence.state.lock().unwrap();
    // A newer session may have registered between the old one ending and
    // this call; checked under the state lock, which `connected` takes after
    // the session is in place.
    if state.seen.get(device_id) != Some(&None) || daemon.connected().contains_key(device_id) {
        return;
    }
    if !on {
        state.seen.remove(device_id);
        return;
    }
    state.next += 1;
    let token = state.next;
    state.seen.insert(device_id.into(), Some(token));
    drop(state);
    info!(peer = %device_id, "presence lock armed");
    let (weak, id, grace) = (
        Arc::downgrade(daemon),
        device_id.to_string(),
        daemon.presence.grace,
    );
    tokio::spawn(async move {
        tokio::time::sleep(grace).await;
        if let Some(daemon) = weak.upgrade() {
            fire(&daemon, &id, token).await;
        }
    });
}

/// Whether the device's lock is still the one `token` armed; `take` ends it.
fn pending(daemon: &Daemon, device_id: &str, token: u64, take: bool) -> bool {
    let mut state = daemon.presence.state.lock().unwrap();
    let ours = state.seen.get(device_id) == Some(&Some(token));
    if ours && take {
        state.seen.remove(device_id);
    }
    ours
}

async fn fire(daemon: &Daemon, device_id: &str, token: u64) {
    if !pending(daemon, device_id, token, false) {
        return;
    }
    let locked = daemon.desktop.locked().await;
    // Checked again: the device may have come back while we asked.
    if !pending(daemon, device_id, token, true) {
        return;
    }
    // Turned off or unpaired by another process (`omnilinkd unpair`).
    if !enabled(daemon, device_id) {
        return;
    }
    if locked {
        info!(peer = %device_id, "presence lock not needed: the screen is locked already");
        return;
    }
    match daemon.desktop.lock_screen().await {
        Ok(()) => {
            info!(peer = %device_id, "presence lock: the device left, screen locked");
            daemon.emit(Event::PresenceLocked(device_id.into()));
        }
        Err(error) => warn!(peer = %device_id, "presence lock failed: {error:#}"),
    }
}

/// D-Bus `SetPresenceLock`. Returns whether the device is paired. On while
/// it is connected counts as seen; off cancels a pending lock.
pub fn set(daemon: &Daemon, device_id: &str, on: bool) -> Result<bool> {
    if !daemon.registry.set_presence_lock(device_id, on)? {
        return Ok(false);
    }
    info!(peer = %device_id, on, "presence lock setting");
    if !on {
        forget(daemon, device_id);
    } else {
        // Connected checked under the state lock, so a session ending
        // meanwhile either sees this or comes after `left` gave up.
        let mut state = daemon.presence.state.lock().unwrap();
        if daemon.connected().contains_key(device_id) {
            state.seen.entry(device_id.into()).or_insert(None);
        }
    }
    Ok(true)
}

/// Unpaired or turned off: not seen, nothing pending.
pub fn forget(daemon: &Daemon, device_id: &str) {
    let before = daemon.presence.state.lock().unwrap().seen.remove(device_id);
    if let Some(Some(_)) = before {
        info!(peer = %device_id, "presence lock cancelled");
    }
}
