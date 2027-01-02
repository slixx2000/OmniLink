//! Feature 7.7: the computer's screens on the phone. The phone asks
//! (`ScreensRequest`) about once a second while its page is open and gets
//! the monitors with a JPEG of each (`Screens`). Asking again only after the
//! answer paces it to the connection, and nothing is captured unless a phone
//! asks.
//!
//! Seeing the screens gives away whatever is on them, so it has a setting of
//! its own per phone, "Allow viewing screens", off by default (D-Bus
//! `ScreenView`/`SetScreenView`): remote input does not include it. It is
//! checked for every request, before the capture and again after it, and
//! refused while the screen is locked.
//!
//! From the first picture until `INDICATOR_IDLE` after the last, the phone
//! is "viewing": `Event::ScreenViewActive` (D-Bus `ScreenViewActive`,
//! `Viewing`) for the bar widget and the app, and a notification "<phone> is
//! viewing this computer's screens", like remote input's.
//!
//! Capturing sits behind `Desktop::monitors` and `Desktop::picture`;
//! `Wayland` lists them from Hyprland and pictures them with `grim`, so
//! windows with Hyprland's `no_screen_share` rule stay black.

use crate::{
    input::{self, Indicator},
    server::{Daemon, Event},
};
use anyhow::{Context, Result, ensure};
use olp::v1;
use serde::Deserialize;
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
    time::Duration,
};
use tracing::{debug, info, warn};

/// The indicator goes this long after the last request.
const INDICATOR_IDLE: Duration = Duration::from_secs(5);
/// All pictures of one answer together, within one 1 MiB frame.
const BUDGET: usize = 900 * 1024;
/// JPEG qualities tried, best first, until a picture fits its share.
const QUALITIES: [u8; 3] = [75, 50, 25];
/// The longer side of a picture: when not given, and the limits.
const SIZE: u32 = 960;
const SIZES: std::ops::RangeInclusive<u32> = 160..=2560;

/// A monitor of this computer, without a picture.
#[derive(Clone, Debug, PartialEq)]
pub struct Monitor {
    pub screen: v1::ComputerScreen,
    /// Pixels per logical pixel.
    pub scale: f64,
}

pub struct ScreenView {
    pub(crate) indicator: Indicator,
    /// Devices whose request is being answered.
    busy: Mutex<HashSet<String>>,
}

impl Default for ScreenView {
    fn default() -> Self {
        Self {
            indicator: Indicator::new(
                "is viewing this computer's screens",
                INDICATOR_IDLE,
                Event::ScreenViewActive,
                |daemon| &daemon.screens.indicator,
            ),
            busy: Mutex::default(),
        }
    }
}

/// Ends a device's turn however the answer went.
struct Turn(Arc<Daemon>, String);

impl Drop for Turn {
    fn drop(&mut self) {
        self.0.screens.busy.lock().unwrap().remove(&self.1);
    }
}

/// `ScreensRequest` from a connected device. Captures in the background: the
/// session's reader must not wait for it.
pub fn requested(
    daemon: &Arc<Daemon>,
    device_id: &str,
    request_id: &str,
    request: v1::ScreensRequest,
) -> Result<()> {
    ensure!(
        daemon.screens.busy.lock().unwrap().insert(device_id.into()),
        "the previous request is still being answered"
    );
    let turn = Turn(daemon.clone(), device_id.into());
    let (daemon, device_id) = (daemon.clone(), device_id.to_string());
    let request_id = request_id.to_string();
    tokio::spawn(async move {
        let answer = answer(&daemon, &device_id, &request).await;
        // Before the send: the phone may ask again as soon as it has this.
        drop(turn);
        if let Err(error) = daemon.reply_to(&device_id, &request_id, &answer).await {
            debug!(peer = %device_id, "screens not sent: {error:#}");
        }
    });
    Ok(())
}

fn unavailable(reason: &str) -> v1::Screens {
    v1::Screens {
        unavailable: reason.into(),
        ..Default::default()
    }
}

/// Why the device may not see the screens now ("off" or "locked").
async fn refusal(daemon: &Daemon, device_id: &str) -> Option<&'static str> {
    let setting = daemon.registry.screen_view(device_id);
    input::refusal(daemon, setting, async { true }).await
}

async fn answer(
    daemon: &Arc<Daemon>,
    device_id: &str,
    request: &v1::ScreensRequest,
) -> v1::Screens {
    if let Some(reason) = refusal(daemon, device_id).await {
        return unavailable(reason);
    }
    let monitors = match daemon.desktop.monitors().await {
        Ok(Some(monitors)) => monitors,
        Ok(None) => return unavailable(input::UNSUPPORTED),
        Err(error) => {
            warn!("could not list the monitors: {error:#}");
            return unavailable(input::UNSUPPORTED);
        }
    };
    daemon.screens.indicator.mark(daemon, device_id);
    let wanted = |screen: &v1::ComputerScreen| {
        !screen.asleep && (request.screen.is_empty() || request.screen == screen.name)
    };
    let pictures = monitors.iter().filter(|m| wanted(&m.screen)).count();
    let mut screens = Vec::with_capacity(monitors.len());
    for monitor in monitors {
        let mut screen = monitor.screen.clone();
        if wanted(&screen) {
            screen.picture = picture(daemon, &monitor, request.max_size, BUDGET / pictures).await;
        }
        screens.push(screen);
    }
    // The screen was locked or the setting turned off while capturing.
    if let Some(reason) = refusal(daemon, device_id).await {
        return unavailable(reason);
    }
    v1::Screens {
        unavailable: String::new(),
        screens,
    }
}

/// What the monitor shows, in at most `budget` bytes; empty if that fails.
async fn picture(daemon: &Daemon, monitor: &Monitor, max_size: u32, budget: usize) -> Vec<u8> {
    let name = &monitor.screen.name;
    let scale = scale(monitor, max_size);
    for quality in QUALITIES {
        match daemon.desktop.picture(name, scale, quality).await {
            Ok(picture) if picture.len() <= budget => return picture,
            Ok(_) => {}
            Err(error) => {
                warn!("could not picture {name}: {error:#}");
                return Vec::new();
            }
        }
    }
    warn!("the picture of {name} is too large to send");
    Vec::new()
}

/// Picture pixels per logical pixel, so that the longer side is at most
/// `max_size` and nothing is enlarged.
fn scale(monitor: &Monitor, max_size: u32) -> f64 {
    let size = match max_size {
        0 => SIZE,
        size => size.clamp(*SIZES.start(), *SIZES.end()),
    };
    let side = monitor.screen.width.max(monitor.screen.height).max(1);
    monitor.scale * (f64::from(size) / f64::from(side)).min(1.0)
}

/// D-Bus `SetScreenView`. Returns whether the device is paired. The phone
/// learns it from its next request.
pub fn set(daemon: &Daemon, device_id: &str, on: bool) -> Result<bool> {
    let paired = daemon.registry.set_screen_view(device_id, on)?;
    if paired {
        info!(peer = %device_id, on, "screen viewing");
        if !on {
            forget(daemon, device_id);
        }
    }
    Ok(paired)
}

/// The device's session ended, or it may no longer see the screens.
pub fn forget(daemon: &Daemon, device_id: &str) {
    daemon.screens.indicator.forget(daemon, device_id);
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct HyprMonitor {
    name: String,
    #[serde(default)]
    model: String,
    x: i32,
    y: i32,
    width: u32,
    height: u32,
    scale: f64,
    transform: i32,
    active_workspace: HyprWorkspace,
    focused: bool,
    dpms_status: bool,
}

#[derive(Deserialize)]
struct HyprWorkspace {
    id: i32,
}

/// The monitors in Hyprland's `j/monitors`, left to right.
pub(crate) fn hyprland_monitors(json: &str) -> Result<Vec<Monitor>> {
    let mut monitors: Vec<HyprMonitor> = serde_json::from_str(json).context("j/monitors")?;
    monitors.sort_by_key(|m| (m.x, m.y));
    Ok(monitors
        .into_iter()
        .map(|m| {
            // 90 and 270 degrees, flipped or not.
            let (width, height) = match m.transform % 2 {
                1 => (m.height, m.width),
                _ => (m.width, m.height),
            };
            Monitor {
                scale: if m.scale > 0.0 { m.scale } else { 1.0 },
                screen: v1::ComputerScreen {
                    name: m.name,
                    model: m.model,
                    width,
                    height,
                    workspace: m.active_workspace.id,
                    focused: m.focused,
                    asleep: !m.dpms_status,
                    picture: Vec::new(),
                },
            }
        })
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hyprlands_monitors_are_listed_left_to_right() {
        let json = r#"[
            {"name": "HDMI-A-1", "model": "S24", "x": 1280, "y": 0, "width": 1920, "height": 1080,
             "scale": 1, "transform": 1, "activeWorkspace": {"id": 11, "name": "11"},
             "focused": false, "dpmsStatus": false},
            {"name": "eDP-1", "model": "0x1521", "x": 0, "y": 0, "width": 2560, "height": 1600,
             "scale": 2.0, "transform": 0, "activeWorkspace": {"id": 3, "name": "3"},
             "focused": true, "dpmsStatus": true}]"#;
        let monitors = hyprland_monitors(json).unwrap();
        let names: Vec<_> = monitors.iter().map(|m| m.screen.name.as_str()).collect();
        assert_eq!(names, ["eDP-1", "HDMI-A-1"]);
        let (laptop, turned) = (&monitors[0], &monitors[1]);
        assert!(laptop.screen.focused && !laptop.screen.asleep);
        assert_eq!(laptop.screen.workspace, 3);
        assert_eq!((turned.screen.width, turned.screen.height), (1080, 1920));
        assert!(turned.screen.asleep);

        // 2560 pixels at scale 2 are 1280 logical ones.
        assert_eq!(scale(laptop, 1280), 1.0);
        assert_eq!(scale(laptop, 0), 0.75);
        // Never enlarged, and the size is kept in its limits.
        assert_eq!(scale(turned, 99_999), 1.0);
        assert_eq!(scale(laptop, 1), 0.125);
        assert!(hyprland_monitors("no").is_err());
    }
}
