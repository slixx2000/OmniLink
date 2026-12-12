//! Feature 4.12: the computer's battery and lock state on the phone,
//! desktop → phone.
//!
//! The battery comes from `/sys/class/power_supply`, the lock state from
//! `Desktop::locked`. A device is off on every new session until it sends
//! `ComputerStatusSync{enabled: true}`; it then gets the current
//! `ComputerStatus` at once and again whenever it changes, never the same one
//! twice in a row.

use crate::server::Daemon;
use olp::v1;
use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::Duration,
};
use tracing::{debug, info};

/// How often the status is re-read while any device has sync on.
pub const POLL: Duration = Duration::from_secs(10);

pub struct Computer {
    /// The power supplies; see `Daemon::with_computer`.
    pub(crate) dir: PathBuf,
    pub(crate) poll: Duration,
    state: Mutex<State>,
    /// One `publish` at a time, so an older status never overtakes a newer.
    publishing: tokio::sync::Mutex<()>,
}

#[derive(Default)]
struct State {
    /// Devices with sync on → the last status sent to each.
    enabled: HashMap<String, Option<v1::ComputerStatus>>,
    /// The poll task is running.
    polling: bool,
}

impl Default for Computer {
    fn default() -> Self {
        Self {
            dir: "/sys/class/power_supply".into(),
            poll: POLL,
            state: Mutex::default(),
            publishing: tokio::sync::Mutex::default(),
        }
    }
}

/// `ComputerStatusSync` from a connected device. Turning it on sends the
/// current status, also when it already was on.
pub async fn sync(daemon: &Arc<Daemon>, device_id: &str, message: v1::ComputerStatusSync) {
    let start_polling = {
        let mut state = daemon.computer.state.lock().unwrap();
        if message.enabled {
            state.enabled.insert(device_id.into(), None);
        } else {
            state.enabled.remove(device_id);
        }
        let start = message.enabled && !state.polling;
        state.polling |= start;
        start
    };
    info!(peer = %device_id, enabled = message.enabled, "computer status sync");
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
        .computer
        .state
        .lock()
        .unwrap()
        .enabled
        .remove(device_id);
}

// ponytail: polling, so a change reaches the phone up to 10 s late. Listen
// to UPower's signals if that delay matters.
async fn poll(daemon: Arc<Daemon>) {
    loop {
        tokio::time::sleep(daemon.computer.poll).await;
        {
            let mut state = daemon.computer.state.lock().unwrap();
            if state.enabled.is_empty() {
                state.polling = false;
                return;
            }
        }
        publish(&daemon).await;
    }
}

/// Sends the current status to every enabled device that does not have it.
async fn publish(daemon: &Daemon) {
    let computer = &daemon.computer;
    let _one = computer.publishing.lock().await;
    let mut status = battery(&computer.dir);
    status.locked = daemon.desktop.locked().await;
    let targets: Vec<String> = computer
        .state
        .lock()
        .unwrap()
        .enabled
        .iter_mut()
        .filter(|(_, last)| last.as_ref() != Some(&status))
        .map(|(id, last)| {
            *last = Some(status);
            id.clone()
        })
        .collect();
    for id in targets {
        if let Err(error) = daemon.send_to(&id, &status).await {
            debug!(peer = %id, "computer status not sent: {error:#}");
        }
    }
}

/// A battery's charge in percent. The kernel's `capacity` file cuts the
/// fraction off (91.5% reads 91), while UPower and the bar round it, so the
/// phone would show one less than the computer does. Round from the raw
/// charge when the battery reports it, and fall back to `capacity`.
fn charge(path: &Path, read: &dyn Fn(&Path, &str) -> String) -> Option<u32> {
    for (now, full) in [("energy_now", "energy_full"), ("charge_now", "charge_full")] {
        let now = read(path, now).parse::<u64>();
        let full = read(path, full).parse::<u64>();
        if let Some(percent) = now
            .ok()
            .zip(full.ok())
            .and_then(|(now, full)| (now * 100 + full / 2).checked_div(full))
        {
            return Some(percent.min(100) as u32);
        }
    }
    read(path, "capacity").parse().ok()
}

/// The computer's own batteries in `dir`, as one: their mean charge, charging
/// if any is. Batteries of peripherals (a mouse, a headset) have scope
/// `Device` and are left out.
fn battery(dir: &Path) -> v1::ComputerStatus {
    let read = |path: &Path, file: &str| {
        std::fs::read_to_string(path.join(file))
            .map(|text| text.trim().to_owned())
            .unwrap_or_default()
    };
    let batteries: Vec<(u32, bool)> = std::fs::read_dir(dir)
        .into_iter()
        .flatten()
        .flatten()
        .map(|entry| entry.path())
        .filter(|path| read(path, "type") == "Battery" && read(path, "scope") != "Device")
        .filter_map(|path| {
            let percent = charge(&path, &read)?;
            let charging = matches!(read(&path, "status").as_str(), "Charging" | "Full");
            Some((percent.min(100), charging))
        })
        .collect();
    let count = batteries.len() as u32;
    v1::ComputerStatus {
        has_battery: count > 0,
        battery_percent: batteries
            .iter()
            .map(|b| b.0)
            .sum::<u32>()
            .checked_div(count)
            .unwrap_or(0),
        charging: batteries.iter().any(|b| b.1),
        locked: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn supply(dir: &Path, name: &str, files: &[(&str, &str)]) {
        let path = dir.join(name);
        std::fs::create_dir_all(&path).unwrap();
        for (file, text) in files {
            std::fs::write(path.join(file), format!("{text}\n")).unwrap();
        }
    }

    #[test]
    fn reads_the_computers_own_batteries() {
        let dir = std::env::temp_dir().join(format!("omnilink-power-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        // No directory, or only mains power: no battery.
        assert_eq!(battery(&dir), v1::ComputerStatus::default());
        supply(&dir, "AC", &[("type", "Mains"), ("online", "1")]);
        assert!(!battery(&dir).has_battery);

        supply(
            &dir,
            "BAT0",
            &[
                ("type", "Battery"),
                ("capacity", "80"),
                ("status", "Discharging"),
            ],
        );
        supply(
            &dir,
            "mouse",
            &[("type", "Battery"), ("scope", "Device"), ("capacity", "5")],
        );
        let one = battery(&dir);
        assert!(one.has_battery && !one.charging);
        assert_eq!(one.battery_percent, 80);

        supply(
            &dir,
            "BAT1",
            &[
                ("type", "Battery"),
                ("capacity", "40"),
                ("status", "Charging"),
            ],
        );
        let two = battery(&dir);
        assert!(two.charging);
        assert_eq!(two.battery_percent, 60);
        // Rounded from the raw charge, as UPower does: 2930000 of 3223000 is
        // 90.9%, which the kernel's `capacity` would cut to 90.
        supply(
            &dir,
            "BAT2",
            &[
                ("type", "Battery"),
                ("capacity", "90"),
                ("charge_now", "2930000"),
                ("charge_full", "3223000"),
                ("status", "Discharging"),
            ],
        );
        std::fs::remove_dir_all(dir.join("BAT0")).unwrap();
        std::fs::remove_dir_all(dir.join("BAT1")).unwrap();
        assert_eq!(battery(&dir).battery_percent, 91);
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
