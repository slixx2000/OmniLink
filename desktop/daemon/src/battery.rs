//! Feature 2.1: the phone reports its battery with an unsolicited
//! `BatteryStatus` after `Hello` and on every change. The daemon keeps the
//! latest reading per connected device, in memory only, and forgets it when
//! the device's session ends. D-Bus exposes it as `Battery` and
//! `BatteryChanged`.

use crate::server::{Daemon, Event};
use anyhow::{Result, ensure};
use olp::v1;
use std::{collections::HashMap, sync::Mutex};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Reading {
    pub percent: u32,
    pub charging: bool,
}

/// Latest reading by device id.
#[derive(Default)]
pub struct Readings(Mutex<HashMap<String, Reading>>);

impl Readings {
    pub fn get(&self, device_id: &str) -> Option<Reading> {
        self.0.lock().unwrap().get(device_id).copied()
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
        .0
        .lock()
        .unwrap()
        .insert(device_id.into(), reading);
    daemon.emit(Event::Battery(device_id.into(), Some(reading)));
    Ok(())
}

/// The device's session ended: its reading is no longer current.
pub fn forget(daemon: &Daemon, device_id: &str) {
    let removed = daemon.battery.0.lock().unwrap().remove(device_id);
    if removed.is_some() {
        daemon.emit(Event::Battery(device_id.into(), None));
    }
}
