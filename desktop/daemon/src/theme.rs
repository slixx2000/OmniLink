//! Feature 4.10: the phone app follows the desktop theme, desktop → phone.
//!
//! The source is Omarchy's current theme,
//! `$XDG_STATE_HOME/omarchy/current/theme/colors.toml` (the file the desktop
//! app reads too) and `theme.name` next to it. Every session gets a
//! `DesktopTheme` right after its `AgentTaskState`; `watch` re-reads the file
//! and sends the new one to every connected device when it changes. Without
//! a background, foreground and accent the theme is empty, which tells the
//! phone to use its own palette.

use crate::server::Daemon;
use olp::v1;
use std::{
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::Duration,
};
use tracing::info;

/// How often `watch` re-reads the theme.
pub const POLL: Duration = Duration::from_secs(2);

pub struct Theme {
    /// Omarchy's `current` directory; see `Daemon::with_theme`.
    pub(crate) dir: PathBuf,
    pub(crate) poll: Duration,
    /// The theme as last read. The session handshake copies it rather than
    /// reading the file: an await there would let a replaced session's
    /// teardown undo the new session's state.
    pub(crate) current: Mutex<v1::DesktopTheme>,
}

impl Theme {
    pub(crate) fn new(dir: PathBuf, poll: Duration) -> Self {
        Self {
            current: Mutex::new(read(&dir)),
            dir,
            poll,
        }
    }
}

impl Default for Theme {
    fn default() -> Self {
        let state = match std::env::var_os("XDG_STATE_HOME") {
            Some(dir) if !dir.is_empty() => PathBuf::from(dir),
            _ => PathBuf::from(std::env::var_os("HOME").unwrap_or_default()).join(".local/state"),
        };
        Self::new(state.join("omarchy/current"), POLL)
    }
}

/// The current theme, empty if there is none.
pub fn current(daemon: &Daemon) -> v1::DesktopTheme {
    daemon.theme.current.lock().unwrap().clone()
}

fn read(dir: &Path) -> v1::DesktopTheme {
    let read = |path| std::fs::read_to_string(dir.join(path)).unwrap_or_default();
    parse(&read("theme/colors.toml"), read("theme.name").trim())
}

/// Re-reads the theme and sends it to every connected device whenever it
/// changes. Runs for the daemon's lifetime.
// ponytail: polls a small file every 2 s; watch it with inotify if that
// ever shows up in a profile. A session whose handshake straddles a change
// keeps the old theme until the next one.
pub async fn watch(daemon: Arc<Daemon>) {
    loop {
        tokio::time::sleep(daemon.theme.poll).await;
        let dir = daemon.theme.dir.clone();
        let Ok(theme) = tokio::task::spawn_blocking(move || read(&dir)).await else {
            continue;
        };
        {
            let mut current = daemon.theme.current.lock().unwrap();
            if *current == theme {
                continue;
            }
            *current = theme.clone();
        }
        info!(name = %theme.name, "desktop theme changed");
        for id in daemon.connected().keys() {
            // A session that just ended is not an error.
            let _ = daemon.send_to(id, &theme).await;
        }
    }
}

/// Reads the colours out of a `colors.toml`. Only `key = "#rrggbb"` lines
/// count; a theme without a background, foreground and accent is empty.
pub fn parse(colors: &str, name: &str) -> v1::DesktopTheme {
    let get = |key: &str| {
        colors
            .lines()
            .filter_map(|line| line.split_once('='))
            .find(|(k, _)| k.trim() == key)
            .map(|(_, v)| v.trim().trim_matches(['"', '\'']).to_ascii_lowercase())
            .filter(|v| {
                v.len() == 7 && v.starts_with('#') && v[1..].bytes().all(|b| b.is_ascii_hexdigit())
            })
            .unwrap_or_default()
    };
    let theme = v1::DesktopTheme {
        name: name.into(),
        background: get("background"),
        foreground: get("foreground"),
        accent: get("accent"),
        red: get("red"),
    };
    if theme.background.is_empty() || theme.foreground.is_empty() || theme.accent.is_empty() {
        return v1::DesktopTheme::default();
    }
    theme
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_omarchy_colors() {
        let colors = "mode = \"dark\"\naccent = \"#E68E0D\"\nbackground = '#121212'\n\
                      dark_background = \"#0d0d0d\"\nforeground = \"#bebebe\"\nred = \"#D35F5F\"\n";
        let theme = parse(colors, "matte-black");
        assert_eq!(theme.name, "matte-black");
        assert_eq!(theme.background, "#121212");
        assert_eq!(theme.foreground, "#bebebe");
        assert_eq!(theme.accent, "#e68e0d");
        assert_eq!(theme.red, "#d35f5f");
    }

    #[test]
    fn incomplete_or_invalid_is_no_theme() {
        assert_eq!(parse("", "x"), v1::DesktopTheme::default());
        let bad = "background = \"#121212\"\nforeground = \"white\"\naccent = \"#e68e0d\"\n";
        assert_eq!(parse(bad, "x"), v1::DesktopTheme::default());
        let no_red = "background = \"#121212\"\nforeground = \"#ffffff\"\naccent = \"#e68e0d\"\n";
        assert_eq!(parse(no_red, "").red, "");
    }
}
