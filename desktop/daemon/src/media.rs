//! Feature 3.3: media control from the phone, over MPRIS.
//!
//! A device is off on every new session until it sends
//! `MediaControl{enabled: true}`; it then gets the current `MediaState` at
//! once and again whenever it changes, never the same state twice in a row.
//! Its `MediaCommand`s go to the current player; one the player cannot do,
//! or with no player, is ignored. With control off, or an unspecified
//! action, a command gets `Error{INVALID}`.
//!
//! `attach` watches the `org.mpris.MediaPlayer2.*` names on the session bus
//! and re-reads a player's properties whenever it reports a change. The
//! current player (`current`) is the one playing that started last; with
//! none playing, the one that played last. Players that have not played
//! since the daemon started rank below those that have, by name.
//!
//! Feature 3.7: `CallState` pauses media during the phone's calls. No opt-in
//! here; the phone sends it only when its user turned it on. When a device's
//! `in_call` turns true, every player that is playing and can pause is
//! paused and remembered for that device; when it turns false, those of them
//! still there (same owner) and still paused are played again, and the rest
//! are forgotten: one the user stopped, resumed or restarted meanwhile is
//! left alone. A repeated value does nothing. Each device has its own list,
//! so with two phones in calls a player is resumed when the call that paused
//! it ends, even while the other call goes on. A session that ends (or an
//! unpair) forgets the device's call and its players without resuming them;
//! a newer session replacing the old one keeps them, and its first
//! `CallState` settles them.

use crate::server::Daemon;
use anyhow::{Result, ensure};
use futures_util::StreamExt;
use olp::v1::{self, MediaAction};
use std::{
    cmp::Reverse,
    collections::HashMap,
    sync::{Arc, Mutex, OnceLock},
    time::Duration,
};
use tokio::time::timeout;
use tracing::{debug, info, warn};
use zbus::{Array, MessageStream, OwnedVariant};

const PREFIX: &str = "org.mpris.MediaPlayer2.";
const PATH: &str = "/org/mpris/MediaPlayer2";
const ROOT: &str = "org.mpris.MediaPlayer2";
const PLAYER: &str = "org.mpris.MediaPlayer2.Player";
const PROPERTIES: &str = "org.freedesktop.DBus.Properties";
/// A player that does not answer in this time is left out until it next
/// reports a change; a command to it is dropped.
const CALL_TIMEOUT: Duration = Duration::from_secs(2);

type Props = HashMap<String, OwnedVariant>;

#[derive(Clone, Debug, Default, PartialEq)]
struct Player {
    /// The unique name owning the player's name: the sender of its signals.
    owner: String,
    identity: String,
    playing: bool,
    /// `PlaybackStatus` is `Paused` (not `Stopped`).
    paused: bool,
    title: String,
    artist: String,
    album: String,
    can_play: bool,
    can_pause: bool,
    can_go_next: bool,
    can_go_previous: bool,
    /// When it last started playing, on `Players::clock`; 0 never.
    started: u64,
    /// When it last started or stopped playing; 0 never.
    last: u64,
}

#[derive(Default)]
struct Players {
    by_name: HashMap<String, Player>,
    /// Counts start and stop events, to order players by them.
    clock: u64,
}

#[derive(Default)]
pub struct Media {
    /// The session bus, once `attach`ed.
    bus: OnceLock<zbus::Connection>,
    /// Devices with control on → the last state sent to each.
    enabled: Mutex<HashMap<String, Option<v1::MediaState>>>,
    players: Mutex<Players>,
    /// One `publish` at a time, so an older state never overtakes a newer.
    publishing: tokio::sync::Mutex<()>,
    /// Devices in a call → the players paused for it: (bus name, owner).
    calls: Mutex<HashMap<String, Vec<(String, String)>>>,
}

impl Media {
    /// Whether the device has media control on for its current session.
    pub fn enabled(&self, device_id: &str) -> bool {
        self.enabled.lock().unwrap().contains_key(device_id)
    }
}

/// Follows the MPRIS players on `bus` and sends their commands there. Once;
/// later calls do nothing.
pub fn attach(daemon: &Arc<Daemon>, bus: zbus::Connection) {
    if daemon.media.bus.set(bus.clone()).is_ok() {
        tokio::spawn(watch(daemon.clone(), bus));
    }
}

/// `MediaControl` from a connected device. Turning it on sends the current
/// state, also when it already was on.
pub async fn control(daemon: &Daemon, device_id: &str, message: v1::MediaControl) {
    {
        let mut enabled = daemon.media.enabled.lock().unwrap();
        if message.enabled {
            enabled.insert(device_id.into(), None);
        } else {
            enabled.remove(device_id);
        }
    }
    info!(peer = %device_id, enabled = message.enabled, "media control");
    if message.enabled {
        publish(daemon).await;
    }
}

/// `MediaCommand` from a connected device.
pub fn command(daemon: &Daemon, device_id: &str, message: v1::MediaCommand) -> Result<()> {
    ensure!(
        daemon.media.enabled(device_id),
        "media control is off for this device; send MediaControl first"
    );
    ensure!(
        message.action() != MediaAction::Unspecified,
        "unspecified media action"
    );
    run(daemon, message.action());
    Ok(())
}

/// Sends `action` to the current player if it can do it; else, or with no
/// player, nothing. Also for gestures (feature 7.3), which need no
/// `MediaControl`.
pub fn run(daemon: &Daemon, action: MediaAction) {
    let media = &daemon.media;
    let (method, able): (&str, fn(&Player) -> bool) = match action {
        MediaAction::PlayPause => ("PlayPause", |p| match p.playing {
            true => p.can_pause,
            false => p.can_play,
        }),
        MediaAction::Play => ("Play", |p| p.can_play),
        MediaAction::Pause => ("Pause", |p| p.can_pause),
        MediaAction::Next => ("Next", |p| p.can_go_next),
        MediaAction::Previous => ("Previous", |p| p.can_go_previous),
        MediaAction::Unspecified => return,
    };
    let Some(bus) = media.bus.get().cloned() else {
        return;
    };
    let name = match current(&media.players.lock().unwrap().by_name) {
        Some((name, player)) if able(player) => name.clone(),
        _ => {
            debug!(method, "no player can do that; ignored");
            return;
        }
    };
    call(bus, name, method);
}

/// `CallState` from a connected device: pauses or resumes for its call.
pub fn call_state(daemon: &Daemon, device_id: &str, message: v1::CallState) {
    let media = &daemon.media;
    let names: Vec<String> = {
        let mut calls = media.calls.lock().unwrap();
        if calls.contains_key(device_id) == message.in_call {
            return;
        }
        let players = &media.players.lock().unwrap().by_name;
        if message.in_call {
            let playing = players.iter().filter(|(_, p)| p.playing && p.can_pause);
            let paused: Vec<_> = playing.map(|(n, p)| (n.clone(), p.owner.clone())).collect();
            let names = paused.iter().map(|(name, _)| name.clone()).collect();
            calls.insert(device_id.into(), paused);
            names
        } else {
            let paused = calls.remove(device_id).unwrap_or_default();
            let still = |(name, owner): &(String, String)| {
                players
                    .get(name)
                    .is_some_and(|p| p.paused && p.owner == *owner)
            };
            paused
                .into_iter()
                .filter(still)
                .map(|(name, _)| name)
                .collect()
        }
    };
    let method = if message.in_call { "Pause" } else { "Play" };
    info!(peer = %device_id, in_call = message.in_call, players = ?names, "{method} media for a call");
    if let Some(bus) = media.bus.get() {
        for name in names {
            call(bus.clone(), name, method);
        }
    }
}

/// Calls `method` on the player at `name`, in the background: a stuck
/// player must not hold up the session's reader loop.
fn call(bus: zbus::Connection, name: String, method: &'static str) {
    tokio::spawn(async move {
        let call = bus.call_method(Some(name.as_str()), PATH, Some(PLAYER), method, &());
        match timeout(CALL_TIMEOUT, call).await {
            Ok(Ok(_)) => debug!(player = %name, method, "media command"),
            Ok(Err(error)) => debug!(player = %name, method, "media command failed: {error}"),
            Err(_) => debug!(player = %name, method, "media command timed out"),
        }
    });
}

/// A newer session replaced the device's: control is off again; a call
/// stays until the new session's `CallState`.
pub fn restart(daemon: &Daemon, device_id: &str) {
    daemon.media.enabled.lock().unwrap().remove(device_id);
}

/// The device's session ended or it was unpaired: control is off, and its
/// call and paused players are forgotten without resuming them.
pub fn forget(daemon: &Daemon, device_id: &str) {
    restart(daemon, device_id);
    daemon.media.calls.lock().unwrap().remove(device_id);
}

/// The current player and its bus name: the one playing that started last;
/// else the one that played last; ties go to the first name.
fn current(players: &HashMap<String, Player>) -> Option<(&String, &Player)> {
    players.iter().max_by_key(|(name, player)| {
        let when = match player.playing {
            true => player.started,
            false => player.last,
        };
        (player.playing, when, Reverse(*name))
    })
}

fn state(player: Option<&Player>) -> v1::MediaState {
    let Some(player) = player else {
        return v1::MediaState::default();
    };
    v1::MediaState {
        active: true,
        player: player.identity.clone(),
        title: player.title.clone(),
        artist: player.artist.clone(),
        album: player.album.clone(),
        playing: player.playing,
        can_play: player.can_play,
        can_pause: player.can_pause,
        can_go_next: player.can_go_next,
        can_go_previous: player.can_go_previous,
    }
}

/// Sends the current state to every enabled device that does not have it.
async fn publish(daemon: &Daemon) {
    let media = &daemon.media;
    let _one = media.publishing.lock().await;
    let state = state(current(&media.players.lock().unwrap().by_name).map(|(_, p)| p));
    let targets: Vec<String> = media
        .enabled
        .lock()
        .unwrap()
        .iter_mut()
        .filter(|(_, last)| last.as_ref() != Some(&state))
        .map(|(id, last)| {
            *last = Some(state.clone());
            id.clone()
        })
        .collect();
    for id in targets {
        if let Err(error) = daemon.send_to(&id, &state).await {
            debug!(peer = %id, "media state not sent: {error:#}");
        }
    }
}

async fn watch(daemon: Arc<Daemon>, bus: zbus::Connection) {
    // Subscribed before listing, so a player that appears in between is seen.
    let owners = "type='signal',interface='org.freedesktop.DBus',member='NameOwnerChanged',\
                  arg0namespace='org.mpris.MediaPlayer2'";
    let changes = format!("type='signal',interface='{PROPERTIES}',path='{PATH}'");
    let streams = async {
        let owners = MessageStream::for_match_rule(owners, &bus, None).await?;
        let changes = MessageStream::for_match_rule(changes.as_str(), &bus, None).await?;
        let names = bus
            .call_method(
                Some("org.freedesktop.DBus"),
                "/org/freedesktop/DBus",
                Some("org.freedesktop.DBus"),
                "ListNames",
                &(),
            )
            .await?;
        let names: Vec<String> = names.body().deserialize()?;
        zbus::Result::Ok((owners, changes, names))
    };
    let (owners, changes, names) = match streams.await {
        Ok(streams) => streams,
        Err(error) => return warn!("cannot follow media players: {error}"),
    };
    for name in names.iter().filter(|name| name.starts_with(PREFIX)) {
        refresh(&daemon, &bus, name).await;
    }
    let mut signals = futures_util::stream::select(owners, changes);
    while let Some(message) = signals.next().await {
        let Ok(message) = message else { continue };
        let header = message.header();
        match header.member().map(|m| m.as_str()) {
            Some("NameOwnerChanged") => {
                let Ok((name, _, owner)) = message.body().deserialize::<(String, String, String)>()
                else {
                    continue;
                };
                if !name.starts_with(PREFIX) {
                    continue;
                }
                if owner.is_empty() {
                    daemon.media.players.lock().unwrap().by_name.remove(&name);
                    publish(&daemon).await;
                } else {
                    refresh(&daemon, &bus, &name).await;
                }
            }
            Some("PropertiesChanged") => {
                let Some(sender) = header.sender().map(|s| s.as_str()) else {
                    continue;
                };
                // Re-read rather than apply the change: simpler, and right
                // for players that only invalidate. One connection may own
                // several player names.
                let names: Vec<String> = {
                    let players = daemon.media.players.lock().unwrap();
                    let ours = players.by_name.iter().filter(|(_, p)| p.owner == sender);
                    ours.map(|(name, _)| name.clone()).collect()
                };
                for name in names {
                    refresh(&daemon, &bus, &name).await;
                }
            }
            _ => {}
        }
    }
}

/// Re-reads the player at bus name `name` and publishes the result.
async fn refresh(daemon: &Daemon, bus: &zbus::Connection, name: &str) {
    let get_all = |interface: &'static str| async move {
        let reply = bus
            .call_method(Some(name), PATH, Some(PROPERTIES), "GetAll", &interface)
            .await?;
        let owner = reply.header().sender().map(|s| s.to_string());
        zbus::Result::Ok((
            owner.unwrap_or_default(),
            reply.body().deserialize::<Props>()?,
        ))
    };
    let loaded = timeout(CALL_TIMEOUT, async {
        let (owner, props) = get_all(PLAYER).await?;
        let (_, root) = get_all(ROOT).await?;
        zbus::Result::Ok(read(name, owner, &root, &props))
    })
    .await;
    {
        let mut players = daemon.media.players.lock().unwrap();
        let old = players.by_name.remove(name).unwrap_or_default();
        match loaded {
            Ok(Ok(mut player)) => {
                (player.started, player.last) = (old.started, old.last);
                if player.playing != old.playing {
                    players.clock += 1;
                    player.last = players.clock;
                    if player.playing {
                        player.started = players.clock;
                    }
                }
                players.by_name.insert(name.into(), player);
            }
            Ok(Err(error)) => debug!(player = %name, "not a usable media player: {error}"),
            Err(_) => debug!(player = %name, "media player does not answer"),
        }
    }
    publish(daemon).await;
}

/// A player from its `org.mpris.MediaPlayer2` (`root`) and
/// `org.mpris.MediaPlayer2.Player` properties.
fn read(name: &str, owner: String, root: &Props, props: &Props) -> Player {
    let text = |props: &Props, key: &str| {
        let value = props.get(key).and_then(|v| v.downcast_ref::<&str>().ok());
        value.unwrap_or_default().to_string()
    };
    let flag = |key: &str| props.get(key).and_then(|v| v.downcast_ref::<bool>().ok());
    // Without CanControl the player takes no commands at all.
    let control = flag("CanControl").unwrap_or(true);
    let can = |key: &str| control && flag(key).unwrap_or(false);
    let metadata = props.get("Metadata").and_then(|v| v.try_clone().ok());
    let metadata = metadata
        .and_then(|v| Props::try_from(v).ok())
        .unwrap_or_default();
    let artists = metadata.get("xesam:artist");
    let artists = artists.and_then(|v| v.downcast_ref::<&Array>().ok());
    let artist = artists.map(|artists| {
        let names = artists
            .inner()
            .iter()
            .filter_map(|v| v.downcast_ref::<&str>().ok());
        names.collect::<Vec<_>>().join(", ")
    });
    let identity = text(root, "Identity");
    Player {
        owner,
        identity: match identity.is_empty() {
            true => name.trim_start_matches(PREFIX).into(),
            false => identity,
        },
        playing: text(props, "PlaybackStatus") == "Playing",
        paused: text(props, "PlaybackStatus") == "Paused",
        title: text(&metadata, "xesam:title"),
        artist: artist.unwrap_or_default(),
        album: text(&metadata, "xesam:album"),
        can_play: can("CanPlay"),
        can_pause: can("CanPause"),
        can_go_next: can("CanGoNext"),
        can_go_previous: can("CanGoPrevious"),
        started: 0,
        last: 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn player(playing: bool, started: u64, last: u64) -> Player {
        Player {
            playing,
            started,
            last,
            ..Player::default()
        }
    }

    fn pick(players: &[(&str, Player)]) -> Option<String> {
        let players = players.iter().map(|(n, p)| (n.to_string(), p.clone()));
        current(&players.collect()).map(|(name, _)| name.clone())
    }

    #[test]
    fn picks_the_current_player() {
        assert_eq!(pick(&[]), None);
        // Playing beats paused; the most recently started of those playing.
        let a = ("a", player(true, 1, 1));
        let b = ("b", player(true, 3, 3));
        let c = ("c", player(false, 2, 4));
        assert_eq!(pick(&[a.clone(), b.clone(), c.clone()]).unwrap(), "b");
        assert_eq!(pick(&[a.clone(), c.clone()]).unwrap(), "a");
        // None playing: the one that stopped last, not the one started last.
        let d = ("d", player(false, 1, 5));
        assert_eq!(pick(&[c.clone(), d.clone()]).unwrap(), "d");
        // Never played since we started watching: the first by name, below
        // any that has played.
        let (x, y) = (("x", player(false, 0, 0)), ("y", player(false, 0, 0)));
        assert_eq!(pick(&[y.clone(), x.clone()]).unwrap(), "x");
        assert_eq!(pick(&[x, y, c]).unwrap(), "c");
    }
}
