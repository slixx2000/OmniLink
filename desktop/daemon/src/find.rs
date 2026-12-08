//! Feature 3.4: find my phone, desktop → phone only, as `RingPhone`.
//!
//! D-Bus `Ring(id)` and `StopRinging(id)` send `RingPhone{ring}` to a
//! connected device; `omnilinkd ring [--stop]` calls them (`request`). The
//! phone answers nothing and reports no ringing state. It never sends
//! `RingPhone`; if it does, no `dispatch` arm takes it, so it gets
//! `Error{UNSUPPORTED_MESSAGE}` like any other desktop-to-phone message.
//! No opt-in: pairing authorizes it, as with links.

use crate::{dbus, link, server::Daemon};
use anyhow::{Context, Result};
use olp::v1;

/// Starts (`ring`) or stops the connected device's ringing.
pub async fn ring(daemon: &Daemon, device_id: &str, ring: bool) -> Result<()> {
    daemon.send_to(device_id, &v1::RingPhone { ring }).await
}

/// `omnilinkd ring [--stop]`: asks the running daemon on `bus` to ring (or
/// stop ringing) the connected device whose id starts with `prefix`, or the
/// only connected device. Returns that device's name.
pub async fn request(bus: &zbus::Connection, ring: bool, prefix: Option<&str>) -> Result<String> {
    let (id, name) = link::pick_device(bus, prefix).await?;
    let method = if ring { "Ring" } else { "StopRinging" };
    let (dest, path, iface) = (Some(dbus::NAME), dbus::PATH, Some(dbus::INTERFACE));
    bus.call_method(dest, path, iface, method, &id)
        .await
        .with_context(|| format!("could not reach {name}"))?;
    Ok(name)
}
