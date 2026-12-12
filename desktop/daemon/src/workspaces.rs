//! Feature 7.2: the workspace map. The phone sees the desktop's monitors,
//! workspaces and windows live and can focus, move, swap, float, fullscreen
//! and close windows.
//!
//! Window titles and arranging windows are control of the desktop, so this
//! rides on remote input's authorization (`input`): a watching session gets
//! the map only while the last `RemoteInputState` sent to it said allowed,
//! and otherwise `WorkspaceMap{unavailable}` with the gate's reason, once.
//! `WorkspaceMapWatch` is per session. One task serves every watcher: it
//! publishes on start, on every compositor event and when a gate changes
//! (`wake`), then waits `MIN_INTERVAL`, so a terminal animating its title
//! costs at most four maps a second. Each session gets a map only when it
//! differs from the last one it got.
//!
//! Commands are typed: a window is an [`Address`], which only `0x` plus hex
//! digits can become, and it must be in the desktop's current map; a
//! workspace is 1 to 100. Hyprland's dispatchers are Lua, built by [`lua`]
//! from those two kinds of value only.
//!
//! The compositor sits behind `Desktop::workspaces`, `watch_workspaces` and
//! `workspace_command`; `Wayland` implements them on Hyprland's sockets.

use crate::{input, server::Daemon};
use anyhow::{Context, Result, ensure};
use olp::v1;
use serde::Deserialize;
use std::{
    collections::HashMap,
    fmt,
    sync::{Arc, Mutex},
    time::Duration,
};
use tracing::{debug, info, warn};

/// At most four maps a second.
pub const MIN_INTERVAL: Duration = Duration::from_millis(250);
/// Longer titles and app ids are cut.
const TEXT_MAX: usize = 256;

#[derive(Default)]
pub struct Workspaces {
    state: Mutex<State>,
    /// Publish now: watching started or stopped, or a gate changed.
    wake: tokio::sync::Notify,
}

#[derive(Default)]
struct State {
    /// Watching devices → the last map sent to each.
    watching: HashMap<String, Option<v1::WorkspaceMap>>,
    /// The publishing task is running.
    running: bool,
}

impl Workspaces {
    /// Something a watcher's map depends on changed (`input::refresh`).
    pub(crate) fn wake(&self) {
        self.wake.notify_one();
    }
}

/// A window address as the compositor lists it: `0x` and 1 to 16 lowercase
/// hex digits. Nothing else can become one, so it is safe inside Lua.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Address(String);

impl Address {
    pub fn parse(text: &str) -> Result<Self> {
        let digits = text.strip_prefix("0x").unwrap_or_default();
        let hex = |b: u8| b.is_ascii_digit() || (b'a'..=b'f').contains(&b);
        ensure!(
            (1..=16).contains(&digits.len()) && digits.bytes().all(hex),
            "not a window address"
        );
        Ok(Self(text.into()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

impl fmt::Display for Address {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

/// A checked `WorkspaceCommand`; workspaces are 1 to 100.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Command {
    FocusWindow(Address),
    FocusWorkspace(i32),
    Move(Address, i32),
    Swap(Address, Address),
    ToggleFloating(Address),
    ToggleFullscreen(Address),
    Close(Address),
}

impl Command {
    fn windows(&self) -> Vec<&Address> {
        match self {
            Command::FocusWorkspace(_) => vec![],
            Command::Swap(a, b) => vec![a, b],
            Command::FocusWindow(a)
            | Command::Move(a, _)
            | Command::ToggleFloating(a)
            | Command::ToggleFullscreen(a)
            | Command::Close(a) => vec![a],
        }
    }
}

/// The Hyprland (0.57, Lua config) dispatcher for `command`, sent as
/// `dispatch <lua>`. Built only from an `Address` and an integer.
pub fn lua(command: &Command) -> String {
    match command {
        Command::FocusWindow(w) => format!(r#"hl.dsp.focus({{ window = "address:{w}" }})"#),
        Command::FocusWorkspace(n) => format!(r#"hl.dsp.focus({{ workspace = "{n}" }})"#),
        Command::Move(w, n) => format!(
            r#"hl.dsp.window.move({{ workspace = "{n}", follow = false, window = "address:{w}" }})"#
        ),
        Command::Swap(w, o) => {
            format!(r#"hl.dsp.window.swap({{ window = "address:{w}", target = "address:{o}" }})"#)
        }
        Command::ToggleFloating(w) => {
            format!(r#"hl.dsp.window.float({{ action = "toggle", window = "address:{w}" }})"#)
        }
        Command::ToggleFullscreen(w) => format!(
            r#"hl.dsp.window.fullscreen({{ mode = "fullscreen", action = "toggle", window = "address:{w}" }})"#
        ),
        Command::Close(w) => format!(r#"hl.dsp.window.close({{ window = "address:{w}" }})"#),
    }
}

fn parse(message: v1::WorkspaceCommand) -> Result<Command> {
    use v1::workspace_command::Action;
    let window = |text: String| Address::parse(&text);
    let workspace = |id: i32| {
        ensure!((1..=100).contains(&id), "workspaces are 1 to 100");
        Ok(id)
    };
    Ok(
        match message
            .action
            .context("WorkspaceCommand without an action")?
        {
            Action::FocusWindow(w) => Command::FocusWindow(window(w)?),
            Action::FocusWorkspace(n) => Command::FocusWorkspace(workspace(n)?),
            Action::Move(m) => Command::Move(window(m.window)?, workspace(m.workspace)?),
            Action::Swap(s) => Command::Swap(window(s.window)?, window(s.other)?),
            Action::ToggleFloating(w) => Command::ToggleFloating(window(w)?),
            Action::ToggleFullscreen(w) => Command::ToggleFullscreen(window(w)?),
            Action::CloseWindow(w) => Command::Close(window(w)?),
        },
    )
}

fn unavailable(reason: &str) -> v1::WorkspaceMap {
    v1::WorkspaceMap {
        unavailable: reason.into(),
        ..Default::default()
    }
}

/// `WorkspaceMapWatch` from a connected device. Turning it on sends the
/// map, also when it already was on.
pub fn watch(daemon: &Arc<Daemon>, device_id: &str, message: v1::WorkspaceMapWatch) {
    let start = {
        let mut state = daemon.workspaces.state.lock().unwrap();
        match message.on {
            true => state.watching.insert(device_id.into(), None),
            false => state.watching.remove(device_id),
        };
        let start = message.on && !state.running;
        state.running |= start;
        start
    };
    info!(peer = %device_id, on = message.on, "workspace map watch");
    match start {
        true => drop(tokio::spawn(run(daemon.clone()))),
        false => daemon.workspaces.wake(),
    }
}

/// The device's session ended, a new one began or it was unpaired.
pub fn forget(daemon: &Daemon, device_id: &str) {
    let workspaces = &daemon.workspaces;
    if workspaces
        .state
        .lock()
        .unwrap()
        .watching
        .remove(device_id)
        .is_some()
    {
        // The task ends (and lets go of the event socket) if it was the last.
        workspaces.wake();
    }
}

/// Publishes until no one watches. The compositor's events are followed
/// only meanwhile.
async fn run(daemon: Arc<Daemon>) {
    let mut changes = daemon.desktop.watch_workspaces();
    loop {
        publish(&daemon).await;
        tokio::time::sleep(MIN_INTERVAL).await;
        {
            let mut state = daemon.workspaces.state.lock().unwrap();
            if state.watching.is_empty() {
                state.running = false;
                return;
            }
        }
        let change = async {
            match &mut changes {
                Some(changes) => changes.recv().await,
                None => std::future::pending().await,
            }
        };
        tokio::select! {
            Some(()) = change => {}
            _ = daemon.workspaces.wake.notified() => {}
        }
    }
}

/// Sends every watcher what it should see now, unless it already has it.
async fn publish(daemon: &Daemon) {
    let watchers: Vec<(String, Option<v1::RemoteInputState>)> = {
        let state = daemon.workspaces.state.lock().unwrap();
        let ids = state.watching.keys();
        ids.map(|id| (id.clone(), daemon.input.last_state(id)))
            .collect()
    };
    let allowed = |gate: &Option<v1::RemoteInputState>| gate.as_ref().is_some_and(|s| s.allowed);
    let map = match watchers.iter().any(|(_, gate)| allowed(gate)) {
        false => v1::WorkspaceMap::default(),
        true => match daemon.desktop.workspaces().await {
            Ok(Some(map)) => map,
            Ok(None) => unavailable(input::UNSUPPORTED),
            Err(error) => {
                debug!("could not read the workspace map: {error:#}");
                return;
            }
        },
    };
    for (id, gate) in watchers {
        let target = match gate {
            Some(gate) if gate.allowed => map.clone(),
            Some(gate) => unavailable(&gate.reason),
            None => unavailable(input::OFF),
        };
        let send = match daemon
            .workspaces
            .state
            .lock()
            .unwrap()
            .watching
            .get_mut(&id)
        {
            Some(last) if last.as_ref() != Some(&target) => {
                *last = Some(target.clone());
                true
            }
            _ => false,
        };
        if send && let Err(error) = daemon.send_to(&id, &target).await {
            debug!(peer = %id, "workspace map not sent: {error:#}");
        }
    }
}

/// `WorkspaceCommand` from a connected device.
pub async fn command(
    daemon: &Arc<Daemon>,
    device_id: &str,
    message: v1::WorkspaceCommand,
) -> Result<()> {
    if !daemon.input.allowed(device_id) {
        return input::refuse(daemon, device_id);
    }
    let command = parse(message)?;
    if !command.windows().is_empty() {
        let map = daemon.desktop.workspaces().await?;
        let map = map.context("this desktop has no workspace map")?;
        for window in command.windows() {
            ensure!(
                map.windows.iter().any(|w| w.address == window.as_str()),
                "no such window on this desktop"
            );
        }
    }
    input::indicate(daemon, device_id);
    // The phone sees the outcome in the next map.
    if let Err(error) = daemon.desktop.workspace_command(&command).await {
        warn!(peer = %device_id, "workspace command {command:?}: {error:#}");
    }
    Ok(())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct HyprMonitor {
    name: String,
    x: i32,
    y: i32,
    width: i32,
    height: i32,
    scale: f64,
    transform: i32,
    active_workspace: HyprWorkspaceRef,
    focused: bool,
}

#[derive(Deserialize)]
struct HyprWorkspaceRef {
    id: i32,
}

#[derive(Deserialize)]
struct HyprWorkspace {
    id: i32,
    name: String,
    monitor: String,
}

#[derive(Deserialize)]
struct HyprClient {
    address: String,
    mapped: bool,
    hidden: bool,
    at: [i32; 2],
    size: [i32; 2],
    workspace: HyprWorkspaceRef,
    floating: bool,
    class: String,
    title: String,
    fullscreen: i32,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct HyprActive {
    address: String,
}

fn cut(text: String) -> String {
    text.chars().take(TEXT_MAX).collect()
}

/// The map from Hyprland's `j/monitors`, `j/workspaces`, `j/clients` and
/// `j/activewindow`.
pub(crate) fn hyprland_map(
    monitors: &str,
    workspaces: &str,
    clients: &str,
    active: &str,
) -> Result<v1::WorkspaceMap> {
    let monitors: Vec<HyprMonitor> = serde_json::from_str(monitors).context("j/monitors")?;
    let workspaces: Vec<HyprWorkspace> =
        serde_json::from_str(workspaces).context("j/workspaces")?;
    let clients: Vec<HyprClient> = serde_json::from_str(clients).context("j/clients")?;
    // "{}" with no window focused.
    let active: HyprActive = serde_json::from_str(active).unwrap_or_default();
    let mut workspaces: Vec<v1::Workspace> = workspaces
        .into_iter()
        .filter(|w| w.id > 0)
        .map(|w| v1::Workspace {
            id: w.id,
            name: cut(w.name),
            monitor: w.monitor,
        })
        .collect();
    workspaces.sort_by_key(|w| w.id);
    Ok(v1::WorkspaceMap {
        unavailable: String::new(),
        monitors: monitors
            .into_iter()
            .map(|m| {
                let scale = if m.scale > 0.0 { m.scale } else { 1.0 };
                let logical = |pixels: i32| (f64::from(pixels) / scale).round() as i32;
                let (mut width, mut height) = (logical(m.width), logical(m.height));
                // 90 and 270 degrees, flipped or not.
                if m.transform % 2 == 1 {
                    (width, height) = (height, width);
                }
                v1::Monitor {
                    name: m.name,
                    x: m.x,
                    y: m.y,
                    width,
                    height,
                    active_workspace: m.active_workspace.id,
                    focused: m.focused,
                }
            })
            .collect(),
        workspaces,
        windows: clients
            .into_iter()
            .filter(|c| c.mapped && !c.hidden && c.workspace.id > 0)
            .map(|c| v1::Window {
                focused: !active.address.is_empty() && c.address == active.address,
                address: c.address,
                workspace: c.workspace.id,
                x: c.at[0],
                y: c.at[1],
                width: c.size[0],
                height: c.size[1],
                app: cut(c.class),
                title: cut(c.title),
                floating: c.floating,
                fullscreen: c.fullscreen != 0,
            })
            .collect(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const MONITORS: &str = r#"[{
        "id": 0, "name": "eDP-1", "description": "BOE 0x0A2D", "width": 2560, "height": 1440,
        "refreshRate": 165.00301, "x": 0, "y": 0,
        "activeWorkspace": {"id": 2, "name": "2"},
        "specialWorkspace": {"id": 0, "name": ""},
        "reserved": [0, 26, 0, 0], "scale": 1.25, "transform": 0, "focused": true,
        "dpmsStatus": true, "vrr": false, "disabled": false
    }, {
        "id": 1, "name": "DP-1", "width": 1920, "height": 1080, "x": 2048, "y": 0,
        "activeWorkspace": {"id": 5, "name": "5"}, "scale": 1.0, "transform": 1, "focused": false
    }]"#;
    const WORKSPACES: &str = r#"[
        {"id": 2, "name": "2", "monitor": "eDP-1", "monitorID": 0, "windows": 2,
         "hasfullscreen": false, "lastwindow": "0x55b772f23e50", "lastwindowtitle": "a"},
        {"id": -98, "name": "special:scratch", "monitor": "eDP-1", "windows": 1},
        {"id": 1, "name": "1", "monitor": "eDP-1", "monitorID": 0, "windows": 1},
        {"id": 5, "name": "5", "monitor": "DP-1", "monitorID": 1, "windows": 0}
    ]"#;
    const CLIENTS: &str = r#"[{
        "address": "0x55b772f23e50", "mapped": true, "hidden": false, "visible": true,
        "at": [12, 38], "size": [2024, 1102],
        "workspace": {"id": 2, "name": "2"}, "floating": false, "monitor": 0,
        "class": "foot", "title": "a terminal", "initialClass": "foot", "pid": 1,
        "xwayland": false, "pinned": false, "fullscreen": 0, "fullscreenClient": 0,
        "grouped": [], "tags": ["terminal*"], "swallowing": "0x0", "focusHistoryID": 0
    }, {
        "address": "0x55b772851530", "mapped": true, "hidden": false,
        "at": [400, 300], "size": [800, 600],
        "workspace": {"id": 1, "name": "1"}, "floating": true,
        "class": "google-chrome", "title": "a page", "fullscreen": 2, "focusHistoryID": 1
    }, {
        "address": "0x1", "mapped": true, "hidden": false, "at": [0, 0], "size": [1, 1],
        "workspace": {"id": -98, "name": "special:scratch"}, "floating": true,
        "class": "x", "title": "scratch", "fullscreen": 0
    }, {
        "address": "0x2", "mapped": false, "hidden": false, "at": [0, 0], "size": [1, 1],
        "workspace": {"id": 1, "name": "1"}, "floating": false,
        "class": "x", "title": "unmapped", "fullscreen": 0
    }, {
        "address": "0x3", "mapped": true, "hidden": true, "at": [0, 0], "size": [1, 1],
        "workspace": {"id": 1, "name": "1"}, "floating": false,
        "class": "x", "title": "hidden in a group", "fullscreen": 0
    }]"#;
    const ACTIVE: &str = r#"{"address": "0x55b772f23e50", "mapped": true}"#;

    #[test]
    fn hyprland_json_becomes_the_map() {
        let map = hyprland_map(MONITORS, WORKSPACES, CLIENTS, ACTIVE).unwrap();
        assert_eq!(map.unavailable, "");
        let edp = &map.monitors[0];
        // 2560x1440 at 1.25 is 2048x1152 logical.
        assert_eq!(
            (edp.name.as_str(), edp.x, edp.width, edp.height),
            ("eDP-1", 0, 2048, 1152)
        );
        assert_eq!((edp.active_workspace, edp.focused), (2, true));
        // Turned 90 degrees: portrait.
        let dp = &map.monitors[1];
        assert_eq!(
            (dp.x, dp.width, dp.height, dp.focused),
            (2048, 1080, 1920, false)
        );
        let ids: Vec<i32> = map.workspaces.iter().map(|w| w.id).collect();
        assert_eq!(ids, [1, 2, 5]);
        assert_eq!(map.workspaces[2].monitor, "DP-1");
        let addresses: Vec<&str> = map.windows.iter().map(|w| w.address.as_str()).collect();
        assert_eq!(addresses, ["0x55b772f23e50", "0x55b772851530"]);
        let foot = &map.windows[0];
        assert_eq!(
            (foot.workspace, foot.x, foot.y, foot.width, foot.height),
            (2, 12, 38, 2024, 1102)
        );
        assert_eq!(
            (foot.app.as_str(), foot.title.as_str()),
            ("foot", "a terminal")
        );
        assert!(foot.focused && !foot.floating && !foot.fullscreen);
        let chrome = &map.windows[1];
        assert!(!chrome.focused && chrome.floating && chrome.fullscreen);
        // Nothing focused: Hyprland answers "{}".
        let map = hyprland_map(MONITORS, WORKSPACES, CLIENTS, "{}").unwrap();
        assert!(map.windows.iter().all(|w| !w.focused));
        assert!(hyprland_map("nonsense", WORKSPACES, CLIENTS, ACTIVE).is_err());
    }

    #[test]
    fn long_titles_are_cut() {
        let long = "é".repeat(1000);
        let clients = CLIENTS.replace("a terminal", &long);
        let map = hyprland_map(MONITORS, WORKSPACES, &clients, ACTIVE).unwrap();
        assert_eq!(map.windows[0].title.chars().count(), TEXT_MAX);
    }

    #[test]
    fn only_addresses_become_addresses() {
        assert!(Address::parse("0x55b772f23e50").is_ok());
        assert!(Address::parse("0xffffffffffffffff").is_ok());
        for bad in [
            "",
            "0x",
            "55b772f23e50",
            "0x55B772F23E50",
            "0x1ffffffffffffffff",
            "0x12 ",
            "0x1\"",
            r#"0x1" }) os.execute("x") --"#,
            "0x1\n",
        ] {
            assert!(Address::parse(bad).is_err(), "{bad:?} accepted");
        }
    }

    fn message(action: v1::workspace_command::Action) -> v1::WorkspaceCommand {
        v1::WorkspaceCommand {
            action: Some(action),
        }
    }

    #[test]
    fn commands_are_checked() {
        use v1::workspace_command::Action;
        let evil = r#"0x1" }) os.execute("x") --"#.to_string();
        for action in [
            Action::FocusWindow(evil.clone()),
            Action::CloseWindow(evil.clone()),
            Action::Swap(v1::SwapWindows {
                window: "0x1".into(),
                other: evil.clone(),
            }),
            Action::Move(v1::MoveWindow {
                window: evil,
                workspace: 1,
            }),
            Action::FocusWorkspace(0),
            Action::FocusWorkspace(101),
            Action::Move(v1::MoveWindow {
                window: "0x1".into(),
                workspace: -1,
            }),
        ] {
            assert!(parse(message(action.clone())).is_err(), "{action:?}");
        }
        assert!(parse(v1::WorkspaceCommand { action: None }).is_err());
        let w = || Address::parse("0xabc").unwrap();
        assert_eq!(
            parse(message(Action::Move(v1::MoveWindow {
                window: "0xabc".into(),
                workspace: 100,
            })))
            .unwrap(),
            Command::Move(w(), 100)
        );
        assert_eq!(
            parse(message(Action::ToggleFullscreen("0xabc".into()))).unwrap(),
            Command::ToggleFullscreen(w())
        );
    }

    #[test]
    fn commands_become_hyprlands_lua() {
        let w = || Address::parse("0xabc").unwrap();
        let o = Address::parse("0xdef").unwrap();
        let cases = [
            (
                Command::FocusWindow(w()),
                r#"hl.dsp.focus({ window = "address:0xabc" })"#,
            ),
            (
                Command::FocusWorkspace(3),
                r#"hl.dsp.focus({ workspace = "3" })"#,
            ),
            (
                Command::Move(w(), 3),
                r#"hl.dsp.window.move({ workspace = "3", follow = false, window = "address:0xabc" })"#,
            ),
            (
                Command::Swap(w(), o),
                r#"hl.dsp.window.swap({ window = "address:0xabc", target = "address:0xdef" })"#,
            ),
            (
                Command::ToggleFloating(w()),
                r#"hl.dsp.window.float({ action = "toggle", window = "address:0xabc" })"#,
            ),
            (
                Command::ToggleFullscreen(w()),
                r#"hl.dsp.window.fullscreen({ mode = "fullscreen", action = "toggle", window = "address:0xabc" })"#,
            ),
            (
                Command::Close(w()),
                r#"hl.dsp.window.close({ window = "address:0xabc" })"#,
            ),
        ];
        for (command, expected) in cases {
            assert_eq!(lua(&command), expected);
        }
    }
}
