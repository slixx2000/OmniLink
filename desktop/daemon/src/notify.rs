//! Desktop notifications: a client of `org.freedesktop.Notifications` on the
//! session bus. The daemon asks the user to approve a pairing code in one
//! (`dbus.rs` wires it to the pairing approver), so a phone pairs without a
//! terminal, phone notifications are relayed through it (`notifications`),
//! received files are announced in it (`files`), and it shows when a phone
//! controls the pointer (`input`) or started an agent task (`tasks`).

use futures_util::{Stream, StreamExt};
use std::collections::HashMap;
use zbus::Variant;

pub const NAME: &str = "org.freedesktop.Notifications";
pub const PATH: &str = "/org/freedesktop/Notifications";
pub const INTERFACE: &str = "org.freedesktop.Notifications";
/// The sender's name, and the `desktop-entry` hint naming the launcher entry
/// (`packages/desktop-entry/omnilink-pair.desktop`).
const APP: &str = "OmniLink";
const DESKTOP_ENTRY: &str = "omnilink-pair";
/// The app icon, `packages/icons/hicolor/scalable/apps/omnilink.svg`.
const ICON: &str = "omnilink";
pub const ACCEPT: &str = "accept";
pub const REJECT: &str = "reject";

/// A new notification. Critical ones never expire on their own and have
/// the server's urgent look.
async fn notify(
    bus: &zbus::Connection,
    summary: &str,
    body: &str,
    actions: &[&str],
    critical: bool,
) -> zbus::Result<u32> {
    let mut hints = HashMap::from([("desktop-entry", Variant::from(DESKTOP_ENTRY))]);
    if critical {
        hints.insert("urgency", Variant::from(2u8));
    }
    let expire: i32 = if critical { 0 } else { -1 };
    let args = (APP, 0u32, ICON, summary, body, actions, hints, expire);
    let reply = bus
        .call_method(Some(NAME), PATH, Some(INTERFACE), "Notify", &args)
        .await?;
    reply.body().deserialize()
}

/// Asks whether `code` matches the one on the device, with Accept and Reject.
/// The body mentions "code" next to it, which also lets Omarchy's
/// notification server show it through Do Not Disturb as a verification code.
pub async fn pairing_request(
    bus: &zbus::Connection,
    device_name: &str,
    code: &str,
) -> zbus::Result<u32> {
    let summary = request_summary(device_name);
    let body = format!("Code {code}\nAccept only if the phone shows the same code.");
    let actions = [ACCEPT, "Accept", REJECT, "Reject"];
    notify(bus, &summary, &body, &actions, true).await
}

pub fn request_summary(device_name: &str) -> String {
    format!("Pair with {device_name}?")
}

/// Tells how a pairing ended.
pub async fn pairing_result(
    bus: &zbus::Connection,
    device_name: &str,
    paired: bool,
) -> zbus::Result<u32> {
    let summary = if paired {
        format!("Paired with {device_name}")
    } else {
        format!("Pairing with {device_name} was cancelled")
    };
    notify(bus, &summary, "", &[], false).await
}

/// A phone's battery is low (`battery`).
pub async fn battery_low(
    bus: &zbus::Connection,
    device_name: &str,
    percent: u32,
) -> zbus::Result<u32> {
    let summary = format!("{device_name}: battery at {percent}%");
    notify(bus, &summary, "Time to charge the phone.", &[], false).await
}

/// A notification relayed from a phone (`notifications`): normal urgency, the
/// server's default expiry, replacing `replaces` unless it is 0. `body` is
/// body markup, already escaped. `actions` are (key, label) pairs; `image` a
/// PNG file for the `image-path` hint.
pub async fn relay(
    bus: &zbus::Connection,
    replaces: u32,
    app: &str,
    summary: &str,
    body: &str,
    actions: &[String],
    image: Option<&str>,
) -> zbus::Result<u32> {
    let mut hints = HashMap::from([("urgency", Variant::from(1u8))]);
    if let Some(path) = image {
        hints.insert("image-path", Variant::from(path));
    }
    let args = (app, replaces, "", summary, body, actions, hints, -1i32);
    let reply = bus
        .call_method(Some(NAME), PATH, Some(INTERFACE), "Notify", &args)
        .await?;
    reply.body().deserialize()
}

/// A reply typed here did not reach the phone's app (`notifications`).
/// `body` is body markup.
pub async fn reply_failed(bus: &zbus::Connection, summary: &str, body: &str) -> zbus::Result<u32> {
    notify(bus, summary, body, &[], false).await
}

/// A received file: normal urgency, the server's default expiry, with
/// `actions` as (key, label) pairs.
pub async fn file_received(
    bus: &zbus::Connection,
    summary: &str,
    actions: &[&str],
) -> zbus::Result<u32> {
    let hints = HashMap::from([("urgency", Variant::from(1u8))]);
    let args = (APP, 0u32, ICON, summary, "", actions, hints, -1i32);
    let reply = bus
        .call_method(Some(NAME), PATH, Some(INTERFACE), "Notify", &args)
        .await?;
    reply.body().deserialize()
}

/// Says that a phone is doing something here, where the bar widget may not
/// show it: controlling the pointer (feature 3.8) or running an agent task
/// (4.7). Low urgency, no sound, shown until closed. `body` is body markup.
pub async fn indicator(bus: &zbus::Connection, summary: &str, body: &str) -> zbus::Result<u32> {
    let hints = HashMap::from([
        ("urgency", Variant::from(0u8)),
        ("suppress-sound", Variant::from(true)),
    ]);
    let actions: &[&str] = &[];
    let args = (APP, 0u32, ICON, summary, body, actions, hints, 0i32);
    let reply = bus
        .call_method(Some(NAME), PATH, Some(INTERFACE), "Notify", &args)
        .await?;
    reply.body().deserialize()
}

pub async fn close(bus: &zbus::Connection, id: u32) -> zbus::Result<()> {
    bus.call_method(Some(NAME), PATH, Some(INTERFACE), "CloseNotification", &id)
        .await?;
    Ok(())
}

/// What the user did with a notification.
#[derive(Debug, PartialEq, Eq)]
pub enum Reply {
    /// Chose an action (`ActionInvoked`).
    Action(u32, String),
    /// It closed (`NotificationClosed`) for a reason: 1 expired, 2 dismissed
    /// by the user, 3 closed by us (`close`), 4 other.
    Closed(u32, u32),
}

/// Every notification's replies, ours among them; callers match the ids.
// ponytail: not filtered by sender, so any session-bus client could forge
// one; it could call AnswerPairing just as well. Filter on the server's
// unique name if the D-Bus API ever gets access control.
pub async fn replies(bus: &zbus::Connection) -> zbus::Result<impl Stream<Item = Reply> + use<>> {
    let rule = format!("type='signal',interface='{INTERFACE}',path='{PATH}'");
    let signals = zbus::MessageStream::for_match_rule(rule.as_str(), bus, None).await?;
    Ok(signals.filter_map(|message| async move {
        let message = message.ok()?;
        let body = message.body();
        match message.header().member()?.as_str() {
            "ActionInvoked" => {
                let (id, action): (u32, String) = body.deserialize().ok()?;
                Some(Reply::Action(id, action))
            }
            "NotificationClosed" => {
                let (id, reason): (u32, u32) = body.deserialize().ok()?;
                Some(Reply::Closed(id, reason))
            }
            _ => None,
        }
    }))
}
