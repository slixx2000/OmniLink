//! Features 3.1 and 3.2: the phone's notifications on the desktop, relayed
//! through the desktop notification server (`notify`).
//!
//! `PhoneNotification` posts a card (app name "<app> · <phone>", summary the
//! title, body the text as escaped body markup, the app icon as an
//! `image-path` file, actions keyed "a<index>"); a repeated key replaces its
//! card. The phone's `NotificationDismissed` closes the card. The user
//! dismissing a card sends `NotificationDismissed` to the phone, pressing an
//! action `NotificationActionInvoked`. While the screen is locked a card
//! says only "<app>: new notification". A device's cards are closed when its
//! session ends. Nothing about notifications goes over the daemon's D-Bus API.
//!
//! There is no switch on the desktop: the phone sends only while its user has
//! the feature on for this desktop.

use crate::{
    clipboard::Desktop,
    identity::hex,
    notify::{self, Reply},
    server::Daemon,
    wire,
};
use anyhow::{Context, Result, ensure};
use futures_util::StreamExt;
use olp::v1;
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    fs,
    sync::{Arc, Mutex, OnceLock},
    time::{Duration, Instant},
};
use tracing::{debug, info, warn};

/// Title and text longer than this are cut, with an ellipsis.
pub const MAX_TEXT: usize = 4 * 1024;
/// App names and action labels longer than this are cut.
const MAX_LABEL: usize = 256;
const MAX_KEY: usize = 1024;
/// A larger icon, or one that is not a PNG, is left out.
pub const MAX_ICON: usize = 64 * 1024;
/// Further actions are left out.
pub const MAX_ACTIONS: usize = 3;
/// Notifications a device may post per second; more are dropped.
pub const MAX_PER_SECOND: u32 = 20;
/// A card "dismissed by the user" this soon after it was posted was never
/// seen: the server took it straight off (Omarchy's Do Not Disturb files it
/// in history and reports exactly that). Not passed on to the phone.
pub const UNSEEN: Duration = Duration::from_secs(1);
const DISMISSED_BY_USER: u32 = 2;
const PNG: &[u8] = b"\x89PNG\r\n\x1a\n";

struct Card {
    device: String,
    key: String,
    posted: Instant,
    /// Posted without its content (screen locked): dismissing it on the
    /// desktop does not dismiss what the user never saw.
    private: bool,
}

#[derive(Default)]
pub struct Notifications {
    /// The bus of the notification server, once `attach`ed.
    bus: OnceLock<zbus::Connection>,
    /// Cards on the desktop by notification id.
    // ponytail: found by (device, key) with a scan; index them if a phone
    // ever keeps thousands.
    cards: Mutex<HashMap<u32, Card>>,
    /// Device → (start of its current second, notifications in it).
    rate: Mutex<HashMap<String, (Instant, u32)>>,
}

impl Notifications {
    /// The notification server's bus, once `attach`ed.
    pub(crate) fn bus(&self) -> Option<&zbus::Connection> {
        self.bus.get()
    }

    fn id_of(&self, device: &str, key: &str) -> Option<u32> {
        let cards = self.cards.lock().unwrap();
        cards
            .iter()
            .find(|(_, card)| card.device == device && card.key == key)
            .map(|(id, _)| *id)
    }

    fn flooding(&self, device: &str) -> bool {
        let mut rate = self.rate.lock().unwrap();
        let now = Instant::now();
        let (start, count) = rate.entry(device.into()).or_insert((now, 0));
        if now.duration_since(*start) >= Duration::from_secs(1) {
            (*start, *count) = (now, 0);
        }
        *count += 1;
        if *count == MAX_PER_SECOND + 1 {
            warn!(peer = %device, "over {MAX_PER_SECOND} notifications a second; dropping");
        }
        *count > MAX_PER_SECOND
    }
}

/// Relays phone notifications to the notification server on `bus` and
/// follows what the user does with them. Once; later calls do nothing.
pub fn attach(daemon: &Arc<Daemon>, bus: zbus::Connection) {
    if daemon.notifications.bus.set(bus.clone()).is_ok() {
        tokio::spawn(follow(daemon.clone(), bus));
    }
}

/// `PhoneNotification` from a connected device. `Error{INVALID}` without a
/// key or when it cannot be posted; oversized fields are cut, not refused.
pub async fn received(
    daemon: &Daemon,
    device_id: &str,
    message: v1::PhoneNotification,
) -> Result<()> {
    let key = message.key;
    ensure!(!key.is_empty(), "the notification has no key");
    ensure!(key.len() <= MAX_KEY, "the key is over {MAX_KEY} bytes");
    let state = &daemon.notifications;
    if state.flooding(device_id) {
        return Ok(());
    }
    let bus = state.bus.get().context("no desktop notification service")?;
    let device = daemon.connected().remove(device_id).unwrap_or_default();
    let app_name = match message.app_name.is_empty() {
        true => &message.app_id,
        false => &message.app_name,
    };
    let app_name = truncate(app_name, MAX_LABEL);
    let private = daemon.desktop.locked().await;
    let (summary, body, actions) = if private {
        let summary = format!("{app_name}: new notification");
        (summary, String::new(), Vec::new())
    } else if message.title.is_empty() {
        let body = escape(&truncate(&message.text, MAX_TEXT));
        (app_name.clone(), body, actions(&message.actions))
    } else {
        let body = escape(&truncate(&message.text, MAX_TEXT));
        (
            truncate(&message.title, MAX_TEXT),
            body,
            actions(&message.actions),
        )
    };
    let image = icon(&*daemon.desktop, &message.icon_png);
    let app = format!("{app_name} · {device}");
    let replaces = state.id_of(device_id, &key).unwrap_or(0);
    let id = notify::relay(
        bus,
        replaces,
        &app,
        &summary,
        &body,
        &actions,
        image.as_deref(),
    )
    .await
    .context("could not post the notification")?;
    let card = Card {
        device: device_id.into(),
        key,
        posted: Instant::now(),
        private,
    };
    let mut cards = state.cards.lock().unwrap();
    cards.remove(&replaces);
    cards.insert(id, card);
    debug!(peer = %device_id, id, private, "phone notification posted");
    Ok(())
}

/// `NotificationDismissed` from a connected device: its card is closed.
pub async fn dismissed(
    daemon: &Daemon,
    device_id: &str,
    message: v1::NotificationDismissed,
) -> Result<()> {
    ensure!(!message.key.is_empty(), "the notification has no key");
    let state = &daemon.notifications;
    let Some(id) = state.id_of(device_id, &message.key) else {
        return Ok(());
    };
    state.cards.lock().unwrap().remove(&id);
    if let Some(bus) = state.bus.get() {
        // Omarchy keeps a visible card on screen, without its buttons,
        // until it expires; a normal one does within seconds.
        if let Err(error) = notify::close(bus, id).await {
            debug!("could not close notification {id}: {error}");
        }
    }
    Ok(())
}

/// The device's session ended: its cards are closed, as their buttons and
/// dismissals could no longer reach it.
pub fn forget(daemon: &Daemon, device_id: &str) {
    let state = &daemon.notifications;
    state.rate.lock().unwrap().remove(device_id);
    let mut ids = Vec::new();
    state.cards.lock().unwrap().retain(|id, card| {
        let ours = card.device == device_id;
        if ours {
            ids.push(*id);
        }
        !ours
    });
    if let (false, Some(bus)) = (ids.is_empty(), state.bus.get()) {
        let bus = bus.clone();
        tokio::spawn(async move {
            for id in ids {
                let _ = notify::close(&bus, id).await;
            }
        });
    }
}

/// Action presses and user dismissals of our cards go to their phone;
/// expiry and our own closing do not.
async fn follow(daemon: Arc<Daemon>, bus: zbus::Connection) {
    let mut replies = match notify::replies(&bus).await {
        Ok(replies) => Box::pin(replies),
        Err(error) => return warn!("cannot follow phone notifications: {error}"),
    };
    while let Some(reply) = replies.next().await {
        let (id, index) = match &reply {
            Reply::Action(id, action) => {
                let index = action.strip_prefix('a').and_then(|n| n.parse().ok());
                // Not one of ours: if the card closes, that counts.
                let Some(index) = index else { continue };
                (*id, Some(index))
            }
            Reply::Closed(id, _) => (*id, None),
        };
        // Forgotten after an action too: the server then closes the card,
        // and that is not a dismissal.
        let Some(card) = daemon.notifications.cards.lock().unwrap().remove(&id) else {
            continue;
        };
        let sent = match (reply, index) {
            (_, Some(index)) => {
                let message = v1::NotificationActionInvoked {
                    key: card.key,
                    index,
                };
                daemon.send_to(&card.device, &message).await
            }
            (Reply::Closed(_, DISMISSED_BY_USER), _)
                if !card.private && card.posted.elapsed() >= UNSEEN =>
            {
                let message = v1::NotificationDismissed { key: card.key };
                daemon.send_to(&card.device, &message).await
            }
            _ => continue,
        };
        match sent {
            Ok(()) => {
                info!(peer = %card.device, id, "desktop dismissal or action sent to the phone")
            }
            Err(error) => debug!(peer = %card.device, "not sent to the phone: {error:#}"),
        }
    }
}

/// Up to three buttons, keyed by the phone's index.
fn actions(actions: &[v1::NotificationAction]) -> Vec<String> {
    actions
        .iter()
        .filter(|action| !action.title.is_empty())
        .take(MAX_ACTIONS)
        .flat_map(|action| {
            [
                format!("a{}", action.index),
                truncate(&action.title, MAX_LABEL),
            ]
        })
        .collect()
}

/// The icon as a file the notification server can read, named by its hash
/// in the desktop's icon directory (`$XDG_RUNTIME_DIR/omnilink/icons`).
/// None when there is none, or it is not a PNG of at most `MAX_ICON` bytes.
// ponytail: never deleted; one small file per app icon, and the runtime
// directory is emptied at logout. Prune by age if that ever adds up.
fn icon(desktop: &dyn Desktop, png: &[u8]) -> Option<String> {
    if png.is_empty() {
        return None;
    }
    if png.len() > MAX_ICON || !png.starts_with(PNG) {
        warn!("notification icon left out: not a PNG of at most {MAX_ICON} bytes");
        return None;
    }
    let dir = desktop.icon_dir()?;
    let name = hex(&Sha256::digest(png));
    let path = dir.join(format!("{name}.png"));
    if !path.exists() {
        // Renamed into place, so the server never reads half a file.
        let partial = dir.join(format!("{name}.{}.part", hex(&wire::random::<4>())));
        let written = fs::create_dir_all(&dir)
            .and_then(|()| fs::write(&partial, png))
            .and_then(|()| fs::rename(&partial, &path));
        if let Err(error) = written {
            let _ = fs::remove_file(&partial);
            warn!("could not save a notification icon: {error}");
            return None;
        }
    }
    path.into_os_string().into_string().ok()
}

/// `text` cut to at most `max` bytes, ending in "…" when cut.
pub fn truncate(text: &str, max: usize) -> String {
    if text.len() <= max {
        return text.into();
    }
    let mut end = max - '…'.len_utf8();
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    format!("{}…", &text[..end])
}

/// Plain text as body markup.
pub fn escape(text: &str) -> String {
    text.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn truncates_on_a_character_boundary() {
        assert_eq!(truncate("short", 10), "short");
        assert_eq!(truncate("abcdefghij", 10), "abcdefghij");
        assert_eq!(truncate("abcdefghijk", 10), "abcdefg…");
        // "ü" is two bytes and would be split at 7.
        let cut = truncate("abcdefüxyz", 10);
        assert_eq!(cut, "abcdef…");
        assert!(cut.len() <= 10);
    }

    #[test]
    fn escapes_markup() {
        assert_eq!(
            escape("<b>Tom & Jerry</b>"),
            "&lt;b&gt;Tom &amp; Jerry&lt;/b&gt;"
        );
    }

    #[test]
    fn rate_limits_per_device() {
        let state = Notifications::default();
        for _ in 0..MAX_PER_SECOND {
            assert!(!state.flooding("a"));
        }
        assert!(state.flooding("a"));
        assert!(!state.flooding("b"));
    }
}
