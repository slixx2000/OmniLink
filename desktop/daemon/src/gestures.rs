//! Feature 7.3: gesture shortcuts. The phone names a gesture it recognized
//! (`RemoteInput.gesture`); this computer's config decides what it runs, so
//! a phone never sends a command. It rides on 3.8's "Allow remote input":
//! `input::received` gates it like any input and marks the phone
//! controlling.
//!
//! The config is `$XDG_CONFIG_HOME/omnilink/gestures.conf`, one
//! `gesture = action` per line, `#` comments, `none` to unbind; a line that
//! does not parse is logged and skipped. It is read again for every
//! `RemoteInputState` and every gesture, so an edit applies without a
//! restart. `RemoteInputState.gestures` lists what is bound, with labels,
//! leaving out what this desktop cannot do (`Desktop::can_gesture`).
//! At most `RATE` gestures a second per device are run; the rest are
//! dropped.

use crate::server::Daemon;
use anyhow::{Result, bail};
use olp::v1::{self, MediaAction};
use std::{
    collections::{HashMap, VecDeque},
    path::PathBuf,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use tracing::{info, warn};

/// The gesture names the protocol allows, in the order bindings are sent.
pub const NAMES: [&str; 13] = [
    "swipe3-left",
    "swipe3-right",
    "swipe3-up",
    "swipe3-down",
    "swipe4-left",
    "swipe4-right",
    "swipe4-up",
    "swipe4-down",
    "pinch-in",
    "pinch-out",
    "shape-circle",
    "shape-check",
    "shape-z",
];

/// At most this many gestures a second per device.
const RATE: usize = 4;

#[derive(Clone, Debug, PartialEq)]
pub enum Action {
    WorkspaceNext,
    WorkspacePrevious,
    WindowToNextWorkspace,
    WindowToPreviousWorkspace,
    Fullscreen,
    Screenshot,
    Lock,
    PlayPause,
    NextTrack,
    PreviousTrack,
    /// A command line for `sh -c`.
    Exec(String),
}

/// The actions without an argument: config name, action, label.
const ACTIONS: [(&str, Action, &str); 10] = [
    ("workspace-next", Action::WorkspaceNext, "Next workspace"),
    (
        "workspace-previous",
        Action::WorkspacePrevious,
        "Previous workspace",
    ),
    (
        "window-to-next-workspace",
        Action::WindowToNextWorkspace,
        "Move window to next workspace",
    ),
    (
        "window-to-previous-workspace",
        Action::WindowToPreviousWorkspace,
        "Move window to previous workspace",
    ),
    ("fullscreen", Action::Fullscreen, "Fullscreen"),
    ("screenshot", Action::Screenshot, "Screenshot"),
    ("lock", Action::Lock, "Lock screen"),
    ("play-pause", Action::PlayPause, "Play/pause"),
    ("next-track", Action::NextTrack, "Next track"),
    ("previous-track", Action::PreviousTrack, "Previous track"),
];

/// After Omarchy's own touchpad gestures.
const DEFAULTS: [(&str, &str); 8] = [
    ("swipe3-left", "workspace-previous"),
    ("swipe3-right", "workspace-next"),
    ("swipe4-left", "window-to-previous-workspace"),
    ("swipe4-right", "window-to-next-workspace"),
    ("swipe4-down", "fullscreen"),
    ("shape-circle", "screenshot"),
    ("shape-check", "play-pause"),
    ("shape-z", "lock"),
];

impl Action {
    /// `none` is `Some(None)`; something unknown is `None`.
    fn parse(text: &str) -> Option<Option<Self>> {
        if text == "none" {
            return Some(None);
        }
        if let Some(command) = text.strip_prefix("exec ") {
            let command = command.trim();
            return (!command.is_empty()).then(|| Some(Self::Exec(command.into())));
        }
        let found = ACTIONS.iter().find(|(name, ..)| *name == text);
        found.map(|(_, action, _)| Some(action.clone()))
    }

    /// What the phone shows; never the command.
    pub fn label(&self) -> &'static str {
        match self {
            Self::Exec(_) => "Run a command",
            action => ACTIONS.iter().find(|a| a.1 == *action).map_or("", |a| a.2),
        }
    }
}

/// The action bound to each of `NAMES`: the defaults, then `config`'s lines.
fn bindings(config: &str) -> Vec<Option<Action>> {
    let index = |gesture: &str| NAMES.iter().position(|name| *name == gesture);
    let mut bound = vec![None; NAMES.len()];
    for (gesture, action) in DEFAULTS {
        bound[index(gesture).unwrap()] = Action::parse(action).unwrap();
    }
    for (number, line) in config.lines().enumerate() {
        let line = line.split('#').next().unwrap_or_default().trim();
        if line.is_empty() {
            continue;
        }
        let parsed = line.split_once('=').and_then(|(gesture, action)| {
            Some((index(gesture.trim())?, Action::parse(action.trim())?))
        });
        match parsed {
            Some((i, action)) => bound[i] = action,
            None => warn!("gestures.conf line {}: not understood: {line}", number + 1),
        }
    }
    bound
}

pub struct Gestures {
    file: PathBuf,
    /// When each device's last `RATE` gestures ran.
    recent: Mutex<HashMap<String, VecDeque<Instant>>>,
}

impl Default for Gestures {
    fn default() -> Self {
        let config = crate::files::xdg("XDG_CONFIG_HOME", ".config");
        Self::new(config.join("omnilink/gestures.conf"))
    }
}

impl Gestures {
    pub fn new(file: PathBuf) -> Self {
        Self {
            file,
            recent: Mutex::default(),
        }
    }

    fn load(&self) -> Vec<Option<Action>> {
        let config = match std::fs::read_to_string(&self.file) {
            Ok(config) => config,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => String::new(),
            Err(error) => {
                warn!("cannot read {}: {error}", self.file.display());
                String::new()
            }
        };
        bindings(&config)
    }

    /// Whether the device may run one more gesture now; counts it if so.
    fn take(&self, device_id: &str) -> bool {
        let now = Instant::now();
        let mut recent = self.recent.lock().unwrap();
        let times = recent.entry(device_id.into()).or_default();
        if times.len() == RATE {
            if now.duration_since(times[0]) < Duration::from_secs(1) {
                return false;
            }
            times.pop_front();
        }
        times.push_back(now);
        true
    }

    pub(crate) fn forget(&self, device_id: &str) {
        self.recent.lock().unwrap().remove(device_id);
    }
}

/// What this desktop does for each bound gesture, for `RemoteInputState`.
pub(crate) fn state(daemon: &Daemon) -> Vec<v1::GestureBinding> {
    let bound = daemon.gestures.load();
    NAMES
        .iter()
        .zip(bound)
        .filter_map(|(gesture, action)| {
            let action = action.filter(|a| daemon.desktop.can_gesture(a))?;
            Some(v1::GestureBinding {
                gesture: (*gesture).into(),
                label: action.label().into(),
            })
        })
        .collect()
}

/// A gesture from a device allowed remote input. Runs its action in the
/// background; an unknown name is an error.
pub(crate) fn received(daemon: &Arc<Daemon>, device_id: &str, name: &str) -> Result<()> {
    let Some(index) = NAMES.iter().position(|n| *n == name) else {
        bail!("unknown gesture {name:?}");
    };
    if !daemon.gestures.take(device_id) {
        return Ok(());
    }
    let Some(action) = daemon.gestures.load().swap_remove(index) else {
        return Ok(());
    };
    if !daemon.desktop.can_gesture(&action) {
        return Ok(());
    }
    info!(peer = %device_id, gesture = name, action = action.label(), "gesture");
    let media = match action {
        Action::PlayPause => Some(MediaAction::PlayPause),
        Action::NextTrack => Some(MediaAction::Next),
        Action::PreviousTrack => Some(MediaAction::Previous),
        _ => None,
    };
    if let Some(media) = media {
        crate::media::run(daemon, media);
        return Ok(());
    }
    let daemon = daemon.clone();
    tokio::spawn(async move {
        if let Err(error) = daemon.desktop.gesture(&action).await {
            warn!("gesture {:?}: {error:#}", action.label());
        }
    });
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bound(config: &str, gesture: &str) -> Option<Action> {
        let i = NAMES.iter().position(|n| *n == gesture).unwrap();
        bindings(config).swap_remove(i)
    }

    #[test]
    fn defaults_follow_omarchy() {
        assert_eq!(bound("", "swipe3-left"), Some(Action::WorkspacePrevious));
        assert_eq!(bound("", "swipe3-right"), Some(Action::WorkspaceNext));
        assert_eq!(
            bound("", "swipe4-right"),
            Some(Action::WindowToNextWorkspace)
        );
        assert_eq!(bound("", "swipe4-down"), Some(Action::Fullscreen));
        assert_eq!(bound("", "shape-z"), Some(Action::Lock));
        assert_eq!(bound("", "pinch-in"), None);
        assert_eq!(bindings("").iter().flatten().count(), DEFAULTS.len());
    }

    #[test]
    fn config_overrides_unbinds_and_skips_bad_lines() {
        let config = "# mine\n\
                      pinch-out = exec  notify-send 'a = b' \n\
                      swipe3-left=none   # off\n\
                      shape-z = screenshot\n\
                      swipe9-up = lock\n\
                      shape-check = dance\n\
                      just words\n\
                      pinch-in = exec \n";
        assert_eq!(
            bound(config, "pinch-out"),
            Some(Action::Exec("notify-send 'a = b'".into()))
        );
        assert_eq!(bound(config, "swipe3-left"), None);
        assert_eq!(bound(config, "shape-z"), Some(Action::Screenshot));
        // Bad lines leave the default.
        assert_eq!(bound(config, "shape-check"), Some(Action::PlayPause));
        assert_eq!(bound(config, "pinch-in"), None);
        assert_eq!(bound(config, "swipe3-right"), Some(Action::WorkspaceNext));
    }

    #[test]
    fn labels_never_show_the_command() {
        assert_eq!(Action::Exec("rm -rf ~".into()).label(), "Run a command");
        assert_eq!(
            Action::WindowToPreviousWorkspace.label(),
            "Move window to previous workspace"
        );
        for (_, action, label) in &ACTIONS {
            assert_eq!(action.label(), *label);
        }
    }

    #[test]
    fn at_most_four_a_second() {
        let gestures = Gestures::new(PathBuf::from("/nonexistent"));
        for _ in 0..RATE {
            assert!(gestures.take("a"));
        }
        assert!(!gestures.take("a"));
        assert!(gestures.take("b"));
    }
}
