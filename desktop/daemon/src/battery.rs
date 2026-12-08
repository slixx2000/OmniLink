//! Feature 2.1: the phone reports its battery with an unsolicited
//! `BatteryStatus` after `Hello` and on every change. The daemon keeps the
//! latest reading per connected device, in memory only, and forgets it when
//! the device's session ends. D-Bus exposes it as `Battery` and
//! `BatteryChanged`.
//!
//! Feature 3.9: a desktop notification when a phone not charging gets down to
//! `LOW` percent, once until it charges or is back over `RECOVERED`.

use crate::{
    notify,
    server::{Daemon, Event},
};
use anyhow::{Result, ensure};
use olp::v1;
use std::{
    collections::{HashMap, HashSet},
    sync::Mutex,
};
use tracing::warn;

/// Android's own low battery mark on most phones.
// ponytail: fixed, and no switch; add a setting if users ask.
pub const LOW: u32 = 15;
pub const RECOVERED: u32 = 20;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Reading {
    pub percent: u32,
    pub charging: bool,
}

#[derive(Default)]
pub struct Readings {
    /// Latest reading by device id.
    latest: Mutex<HashMap<String, Reading>>,
    /// Devices whose low battery the user was told about. Outlives sessions,
    /// so a reconnect does not repeat it.
    low: Mutex<HashSet<String>>,
}

impl Readings {
    pub fn get(&self, device_id: &str) -> Option<Reading> {
        self.latest.lock().unwrap().get(device_id).copied()
    }

    /// Whether `reading` is the one to tell the user about.
    fn turned_low(&self, device_id: &str, reading: Reading) -> bool {
        let mut low = self.low.lock().unwrap();
        if reading.charging || reading.percent > RECOVERED {
            low.remove(device_id);
            return false;
        }
        reading.percent <= LOW && low.insert(device_id.into())
    }
}

/// A `BatteryStatus` from a connected device. An out-of-range percent is an
/// error, which the peer receives as `Error{INVALID}`.
pub fn received(daemon: &Daemon, device_id: &str, status: v1::BatteryStatus) -> Result<()> {
    ensure!(
        status.percent <= 100,
        "battery percent {} is over 100",
        status.percent
    );
    let reading = Reading {
        percent: status.percent,
        charging: status.charging,
    };
    daemon
        .battery
        .latest
        .lock()
        .unwrap()
        .insert(device_id.into(), reading);
    daemon.emit(Event::Battery(device_id.into(), Some(reading)));
    if daemon.battery.turned_low(device_id, reading)
        && let Some(bus) = daemon.notifications.bus().cloned()
    {
        let name = daemon.connected().remove(device_id).unwrap_or_default();
        tokio::spawn(async move {
            if let Err(error) = notify::battery_low(&bus, &name, reading.percent).await {
                warn!("could not show a low battery: {error}");
            }
        });
    }
    Ok(())
}

/// The device's session ended: its reading is no longer current.
pub fn forget(daemon: &Daemon, device_id: &str) {
    let removed = daemon.battery.latest.lock().unwrap().remove(device_id);
    if removed.is_some() {
        daemon.emit(Event::Battery(device_id.into(), None));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tells_once_per_discharge() {
        let readings = Readings::default();
        let low = |id, percent, charging| readings.turned_low(id, Reading { percent, charging });
        assert!(!low("a", 16, false));
        assert!(low("a", 15, false));
        // Dropping further, a reconnect, and wavering around the mark.
        assert!(!low("a", 14, false));
        assert!(!low("a", 20, false));
        assert!(!low("a", 15, false));
        // Each device by itself; first seen already low counts.
        assert!(low("b", 3, false));
        // Charging, or being back over the second mark, starts over.
        assert!(!low("a", 10, true));
        assert!(low("a", 10, false));
        assert!(!low("a", 21, false));
        assert!(low("a", 15, false));
    }
}
