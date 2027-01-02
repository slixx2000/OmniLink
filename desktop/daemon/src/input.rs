//! Feature 3.8: remote touchpad and presentation remote. The phone moves
//! the pointer, clicks, scrolls and presses four keys (Right, Left, F5,
//! Escape).
//!
//! This is remote control, so the desktop must authorize it: a per-phone
//! setting "Allow remote input" in the registry, off by default (D-Bus
//! `RemoteInput`/`SetRemoteInput`). After every `Hello`, and whenever it
//! changes, the phone gets `RemoteInputState`: not allowed while the setting
//! is off (reason "off"), the screen is locked ("locked") or this desktop
//! cannot inject input ("unsupported"). The lock state is polled every
//! `LOCK_POLL` while a session exists. `RemoteInput` is injected only if the
//! last state sent said allowed; otherwise it gets `Error{INVALID}`, at most
//! once a second per device. A button still held is released when the
//! session ends or input stops being allowed.
//!
//! From the first input until `INDICATOR_IDLE` without input (or the
//! session's end) the device is "controlling": `Event::RemoteInputActive`
//! (D-Bus `RemoteInputActive`, `Controlling`) says so for the bar widget and
//! the app, which show it even under Do Not Disturb, and a low-urgency
//! notification "<phone> is controlling this computer" says it on desktops
//! without them.
//!
//! Feature 7.6, dictation: `RemoteInput.text` is typed where the keyboard
//! focus is, through the same gate. The keyboard starts with a keymap that
//! has a key for every ordinary character (ASCII, Latin-1, common
//! punctuation) next to the presentation keys, so text never changes it:
//! Hyprland and the focused app take up the first keymap they see and
//! ignore later ones, which turned every phrase after the first into
//! gibberish. Other characters (emoji, CJK) get a temporary keymap.
//!
//! Feature 7.3: a `Gesture` passes the same gate and marks the phone
//! controlling; `gestures` runs it, and every `RemoteInputState` carries
//! the gesture bindings.
//!
//! Injection sits behind `Desktop::input`; `Injector` is the real one, a
//! Wayland client on its own thread using the wlroots virtual pointer and
//! the virtual keyboard protocols, so no privileges are needed.

use crate::{
    notify,
    server::{Daemon, Event},
    tasks,
};
use anyhow::{Context, Result, bail, ensure};
use olp::{
    Message, Name,
    v1::{self, MouseButton, PresentationKey},
};
use std::{
    collections::{HashMap, HashSet},
    future::Future,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::time::sleep;
use tracing::{info, warn};
use wayland_client::{
    Connection, Dispatch, EventQueue, QueueHandle, delegate_noop,
    globals::{GlobalListContents, registry_queue_init},
    protocol::{wl_pointer, wl_registry, wl_seat},
};
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::{
    zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1,
    zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1,
};
use wayland_protocols_wlr::virtual_pointer::v1::client::{
    zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1,
    zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1,
};

/// How often the lock state is checked while a phone with the setting on
/// is connected.
const LOCK_POLL: Duration = Duration::from_secs(2);
/// The indicator goes after this long without input.
pub const INDICATOR_IDLE: Duration = Duration::from_secs(10);
/// At most one refusal a second per device.
const REFUSAL_INTERVAL: Duration = Duration::from_secs(1);

pub const OFF: &str = "off";
pub const LOCKED: &str = "locked";
pub const UNSUPPORTED: &str = "unsupported";

/// One input event for the desktop.
#[derive(Clone, Debug, PartialEq)]
pub enum Input {
    /// Relative motion in logical pixels.
    Motion(f64, f64),
    /// A button pressed (true) or released.
    Button(MouseButton, bool),
    /// Scroll in logical pixels, positive = down / right.
    Scroll(f64, f64),
    /// A key pressed and released.
    Key(PresentationKey),
    /// Text to type (checked by `text`).
    Text(String),
}

/// What each device with a session was last told about a per-phone
/// permission (remote input here, agent tasks in `tasks`): sent right after
/// its Hello and whenever it changes.
pub(crate) struct Gate<S> {
    /// Devices that had a Hello → the last state sent to each.
    sent: Mutex<HashMap<String, S>>,
    /// One refresh at a time, so an older state never overtakes a newer.
    refreshing: tokio::sync::Mutex<()>,
}

impl<S> Default for Gate<S> {
    fn default() -> Self {
        Self {
            sent: Mutex::default(),
            refreshing: tokio::sync::Mutex::default(),
        }
    }
}

impl<S: Clone + PartialEq + Message + Name> Gate<S> {
    /// The device's session is starting: records its first state, to go
    /// right after the Hello.
    pub(crate) async fn hello(&self, device_id: &str, state: impl Future<Output = S>) -> S {
        let _one = self.refreshing.lock().await;
        let state = state.await;
        let sent = &self.sent;
        sent.lock().unwrap().insert(device_id.into(), state.clone());
        state
    }

    /// Sends the device `state` if it changed, after calling `changed` with
    /// it. Nothing for a device without a session.
    pub(crate) async fn refresh(
        &self,
        daemon: &Daemon,
        device_id: &str,
        state: impl Future<Output = S>,
        changed: impl FnOnce(&S),
    ) {
        let _one = self.refreshing.lock().await;
        if !self.sent.lock().unwrap().contains_key(device_id) {
            return;
        }
        let state = state.await;
        match self.sent.lock().unwrap().get_mut(device_id) {
            Some(old) if *old != state => *old = state.clone(),
            _ => return,
        }
        changed(&state);
        let _ = daemon.send_to(device_id, &state).await;
    }

    /// The last state sent to the device.
    pub(crate) fn get(&self, device_id: &str) -> Option<S> {
        self.sent.lock().unwrap().get(device_id).cloned()
    }

    pub(crate) fn forget(&self, device_id: &str) {
        self.sent.lock().unwrap().remove(device_id);
    }
}

/// Why a per-phone permission is refused now, in the protocol's order
/// ("off", "locked", "unsupported"); `None` when it is allowed.
pub(crate) async fn refusal(
    daemon: &Daemon,
    setting: Option<bool>,
    supported: impl Future<Output = bool>,
) -> Option<&'static str> {
    if setting != Some(true) {
        return Some(OFF);
    }
    if daemon.desktop.locked().await {
        return Some(LOCKED);
    }
    if !supported.await {
        return Some(UNSUPPORTED);
    }
    None
}

pub struct RemoteInput {
    gate: Gate<v1::RemoteInputState>,
    /// Buttons each device holds down.
    held: Mutex<HashMap<String, HashSet<MouseButton>>>,
    /// When each device was last refused.
    refused: Mutex<HashMap<String, Instant>>,
    /// Devices controlling the desktop.
    indicator: Indicator,
    polling: AtomicBool,
}

impl Default for RemoteInput {
    fn default() -> Self {
        Self {
            gate: Gate::default(),
            held: Mutex::default(),
            refused: Mutex::default(),
            indicator: Indicator::new(
                "is controlling this computer",
                INDICATOR_IDLE,
                Event::RemoteInputActive,
                |daemon| &daemon.input.indicator,
            ),
            polling: AtomicBool::default(),
        }
    }
}

impl RemoteInput {
    /// Whether the last state sent to the device said allowed.
    pub(crate) fn allowed(&self, device_id: &str) -> bool {
        self.gate.get(device_id).is_some_and(|state| state.allowed)
    }

    /// The last state sent to the device (the workspace map shares it).
    pub(crate) fn last_state(&self, device_id: &str) -> Option<v1::RemoteInputState> {
        self.gate.get(device_id)
    }

    /// Whether the device is controlling the desktop now (D-Bus
    /// `Controlling`).
    pub fn controlling(&self, device_id: &str) -> bool {
        self.indicator.active(device_id)
    }

    /// How long without input before the device stops controlling (tests).
    pub fn set_idle(&self, idle: Duration) {
        *self.indicator.idle.lock().unwrap() = idle;
    }
}

/// What the device may do now.
async fn state(daemon: &Daemon, device_id: &str) -> v1::RemoteInputState {
    let setting = daemon.registry.remote_input(device_id);
    let refused = refusal(daemon, setting, daemon.desktop.input_supported()).await;
    v1::RemoteInputState {
        allowed: refused.is_none(),
        reason: refused.unwrap_or_default().into(),
        gestures: crate::gestures::state(daemon),
    }
}

/// The device's session is starting: its first state, to go right after
/// the Hello. Releases what an older session left held.
pub async fn hello(daemon: &Arc<Daemon>, device_id: &str) -> v1::RemoteInputState {
    poll(daemon);
    release(daemon, device_id);
    daemon
        .input
        .gate
        .hello(device_id, state(daemon, device_id))
        .await
}

/// Sends the device its state if it changed; releases its buttons when it
/// is no longer allowed. Nothing for a device without a session.
pub async fn refresh(daemon: &Daemon, device_id: &str) {
    let changed = |state: &v1::RemoteInputState| {
        if !state.allowed {
            release(daemon, device_id);
        }
        daemon.workspaces.wake();
        info!(peer = %device_id, allowed = state.allowed, reason = %state.reason, "remote input");
    };
    let state = state(daemon, device_id);
    daemon
        .input
        .gate
        .refresh(daemon, device_id, state, changed)
        .await;
}

/// D-Bus `SetRemoteInput`. Returns whether the device is paired.
pub async fn set(daemon: &Arc<Daemon>, device_id: &str, on: bool) -> Result<bool> {
    if !daemon.registry.set_remote_input(device_id, on)? {
        return Ok(false);
    }
    poll(daemon);
    refresh(daemon, device_id).await;
    Ok(true)
}

/// Refreshes every session's remote input and agent task state every
/// `LOCK_POLL`, for as long as the daemon lives. Only a device with a
/// setting on costs a lock check.
pub(crate) fn poll(daemon: &Arc<Daemon>) {
    if daemon.input.polling.swap(true, Ordering::Relaxed) {
        return;
    }
    let daemon = Arc::downgrade(daemon);
    tokio::spawn(async move {
        loop {
            sleep(LOCK_POLL).await;
            let Some(daemon) = daemon.upgrade() else {
                return;
            };
            let ids: Vec<String> = daemon
                .input
                .gate
                .sent
                .lock()
                .unwrap()
                .keys()
                .cloned()
                .collect();
            for id in ids {
                refresh(&daemon, &id).await;
                tasks::refresh(&daemon, &id).await;
            }
        }
    });
}

/// `RemoteInput` from a connected device.
pub fn received(daemon: &Arc<Daemon>, device_id: &str, message: v1::RemoteInput) -> Result<()> {
    let input = &daemon.input;
    if !input.allowed(device_id) {
        return refuse(daemon, device_id);
    }
    if let Some(v1::remote_input::Event::Gesture(gesture)) = &message.event {
        crate::gestures::received(daemon, device_id, &gesture.name)?;
        indicate(daemon, device_id);
        return Ok(());
    }
    let event = event(message)?;
    if let Input::Button(button, pressed) = event {
        let mut held = input.held.lock().unwrap();
        let buttons = held.entry(device_id.into()).or_default();
        match pressed {
            true => buttons.insert(button),
            false => buttons.remove(&button),
        };
    }
    daemon
        .desktop
        .input(event)
        .context("could not inject input")?;
    indicate(daemon, device_id);
    Ok(())
}

/// Refuses input (or a workspace command) from a device that may not use
/// it: an error, unless it was refused within `REFUSAL_INTERVAL`.
pub(crate) fn refuse(daemon: &Daemon, device_id: &str) -> Result<()> {
    let mut refused = daemon.input.refused.lock().unwrap();
    let now = Instant::now();
    let recent = refused
        .get(device_id)
        .is_some_and(|last| now.duration_since(*last) < REFUSAL_INTERVAL);
    if recent {
        return Ok(());
    }
    refused.insert(device_id.into(), now);
    bail!("remote input is not allowed; wait for RemoteInputState{{allowed: true}}");
}

fn event(message: v1::RemoteInput) -> Result<Input> {
    use v1::remote_input::Event;
    let finite = |x: f32| {
        ensure!(x.is_finite(), "not a finite number");
        Ok(f64::from(x))
    };
    Ok(
        match message.event.context("RemoteInput without an event")? {
            Event::Motion(m) => Input::Motion(finite(m.dx)?, finite(m.dy)?),
            Event::Scroll(s) => Input::Scroll(finite(s.dx)?, finite(s.dy)?),
            Event::Button(b) => {
                ensure!(b.button() != MouseButton::Unspecified, "unknown button");
                Input::Button(b.button(), b.pressed)
            }
            Event::Key(key) => {
                let key = PresentationKey::try_from(key).unwrap_or_default();
                ensure!(key != PresentationKey::Unspecified, "unknown key");
                Input::Key(key)
            }
            Event::Text(t) => Input::Text(text(t.text)?),
            Event::Gesture(_) => bail!("a gesture is not an input event"),
        },
    )
}

/// Most characters `TypeText` may hold.
const TEXT_MAX: usize = 1000;

/// `TypeText`'s rules: not empty, at most `TEXT_MAX` characters, no control
/// characters but newline and tab.
fn text(text: String) -> Result<String> {
    ensure!(!text.is_empty(), "empty text");
    ensure!(
        text.chars().count() <= TEXT_MAX,
        "text longer than {TEXT_MAX} characters"
    );
    ensure!(
        !text
            .chars()
            .any(|c| c.is_control() && c != '\n' && c != '\t'),
        "control characters in the text"
    );
    Ok(text)
}

/// Releases every button the device holds.
fn release(daemon: &Daemon, device_id: &str) {
    let held = daemon.input.held.lock().unwrap().remove(device_id);
    for button in held.into_iter().flatten() {
        if let Err(error) = daemon.desktop.input(Input::Button(button, false)) {
            warn!(peer = %device_id, "could not release a button: {error:#}");
        }
    }
}

/// The device's session ended or it was unpaired.
pub fn forget(daemon: &Daemon, device_id: &str) {
    let input = &daemon.input;
    input.gate.forget(device_id);
    input.refused.lock().unwrap().remove(device_id);
    daemon.gestures.forget(device_id);
    input.indicator.forget(daemon, device_id);
    release(daemon, device_id);
}

/// Shows that the device is in control, or keeps it shown.
pub(crate) fn indicate(daemon: &Arc<Daemon>, device_id: &str) {
    daemon.input.indicator.mark(daemon, device_id);
}

/// Which devices are doing something the user here should see (controlling
/// the desktop, or viewing its screens in `screens`): from the first `mark`
/// until `idle` after the last, as an event and a quiet notification.
pub(crate) struct Indicator {
    /// Devices shown → their last mark.
    shown: Mutex<HashMap<String, Instant>>,
    idle: Mutex<Duration>,
    /// The notification's summary, after the device's name.
    what: &'static str,
    event: fn(String, bool) -> Event,
    /// Where the daemon keeps this indicator.
    of: fn(&Daemon) -> &Indicator,
}

impl Indicator {
    pub(crate) fn new(
        what: &'static str,
        idle: Duration,
        event: fn(String, bool) -> Event,
        of: fn(&Daemon) -> &Indicator,
    ) -> Self {
        Self {
            shown: Mutex::default(),
            idle: Mutex::new(idle),
            what,
            event,
            of,
        }
    }

    pub(crate) fn active(&self, device_id: &str) -> bool {
        self.shown.lock().unwrap().contains_key(device_id)
    }

    /// The device stopped. Its task sees this and withdraws the notification.
    pub(crate) fn forget(&self, daemon: &Daemon, device_id: &str) {
        if self.shown.lock().unwrap().remove(device_id).is_some() {
            daemon.emit((self.event)(device_id.into(), false));
        }
    }

    pub(crate) fn mark(&self, daemon: &Arc<Daemon>, device_id: &str) {
        let now = Instant::now();
        let before = self.shown.lock().unwrap().insert(device_id.into(), now);
        if before.is_some() {
            return;
        }
        daemon.emit((self.event)(device_id.into(), true));
        let bus = daemon.notifications.bus().cloned();
        let name = daemon.connected().remove(device_id).unwrap_or_default();
        let summary = format!("{name} {}", self.what);
        let (desktop, id) = (daemon.desktop.clone(), device_id.to_string());
        let (of, event) = (self.of, self.event);
        let daemon = Arc::downgrade(daemon);
        tokio::spawn(async move {
            let notification = match &bus {
                Some(bus) => notify::indicator(bus, &summary, "")
                    .await
                    .inspect_err(|error| warn!("could not show \"{summary}\": {error}"))
                    .ok(),
                None => None,
            };
            while let Some(daemon) = daemon.upgrade() {
                let indicator = of(&daemon);
                let last = indicator.shown.lock().unwrap().get(&id).copied();
                // Gone: `forget` said so.
                let Some(last) = last else { break };
                let (idle, quiet) = (*indicator.idle.lock().unwrap(), last.elapsed());
                if quiet < idle {
                    drop(daemon);
                    sleep(idle - quiet).await;
                    continue;
                }
                // Unless it was marked meanwhile, in which case keep going.
                let mut shown = indicator.shown.lock().unwrap();
                if shown.get(&id) == Some(&last) {
                    shown.remove(&id);
                    drop(shown);
                    daemon.emit(event(id.clone(), false));
                    break;
                }
            }
            if let (Some(bus), Some(notification)) = (bus, notification) {
                let _ = notify::close(&bus, notification).await;
                desktop.dismiss_notification(&summary).await;
            }
        });
    }
}

/// Linux input event codes (`linux/input-event-codes.h`).
fn button_code(button: MouseButton) -> u32 {
    match button {
        MouseButton::Left | MouseButton::Unspecified => 0x110,
        MouseButton::Right => 0x111,
        MouseButton::Middle => 0x112,
    }
}

/// The presentation keys: evdev code, XKB key name, keysym.
const KEYS: [(PresentationKey, u32, &str, &str); 4] = [
    (PresentationKey::Next, 106, "RGHT", "Right"),
    (PresentationKey::Previous, 105, "LEFT", "Left"),
    (PresentationKey::Start, 63, "FK05", "F5"),
    (PresentationKey::End, 1, "ESC", "Escape"),
];

fn key_code(key: PresentationKey) -> Option<u32> {
    KEYS.iter().find(|k| k.0 == key).map(|k| k.1)
}

/// The characters that have a key of their own in the keymap the keyboard
/// starts with: Return, Tab, printable ASCII and Latin-1, and the
/// punctuation speech recognizers produce. Hyprland and the focused app take
/// up the first text keymap they see and then ignore later ones, so
/// whatever can be typed without a new keymap is.
fn fixed_chars() -> Vec<char> {
    let mut chars = vec!['\n', '\t'];
    chars.extend(
        (0x20u32..=0x7e)
            .chain(0xa0..=0xff)
            .filter_map(char::from_u32),
    );
    chars.extend(
        "\u{2014}\u{2013}\u{2018}\u{2019}\u{201c}\u{201d}\u{2026}\u{20ac}\u{2713}\u{2022}".chars(),
    );
    chars
}

/// The evdev code of each fixed character: the lowest codes the
/// presentation keys do not use.
fn fixed_codes() -> HashMap<char, u32> {
    let free = (1..=TEXT_KEYS).filter(|code| !KEYS.iter().any(|k| k.1 == *code));
    fixed_chars().into_iter().zip(free).collect()
}

/// The keymap the keyboard starts with and goes back to: the presentation
/// keys and the fixed characters.
fn keymap() -> String {
    let mut keys: Vec<_> = KEYS
        .iter()
        .map(|(_, code, name, sym)| (name.to_string(), *code, sym.to_string()))
        .collect();
    for (c, code) in fixed_codes() {
        keys.push((format!("K{code}"), code, format!("0x{:x}", keysym(c))));
    }
    keys.sort_by_key(|key| key.1);
    xkb(&keys)
}

/// An XKB keymap of (key name, evdev code, keysym) keys, one level each
/// (XKB code = evdev + 8).
fn xkb(keys: &[(String, u32, String)]) -> String {
    let codes: String = keys
        .iter()
        .map(|(name, code, _)| format!("    <{name}> = {};\n", code + 8))
        .collect();
    let symbols: String = keys
        .iter()
        .map(|(name, _, sym)| format!("    key <{name}> {{ [ {sym} ] }};\n"))
        .collect();
    format!(
        "xkb_keymap {{\n  xkb_keycodes \"omnilink\" {{\n    minimum = 8;\n    maximum = 255;\n{codes}  }};\n  \
         xkb_types \"omnilink\" {{ include \"complete\" }};\n  \
         xkb_compatibility \"omnilink\" {{ include \"complete\" }};\n  \
         xkb_symbols \"omnilink\" {{\n{symbols}  }};\n}};\n"
    )
}

/// Most keys one keymap holds: evdev codes 1..=247, XKB 9..=255.
const TEXT_KEYS: u32 = 247;

/// The keysym typing `c`: Return and Tab for newline and tab, Latin-1 as
/// itself, the rest as Unicode keysyms.
fn keysym(c: char) -> u32 {
    match c {
        '\n' => 0xff0d,
        '\t' => 0xff09,
        c if (c as u32) < 0x100 => c as u32,
        c => 0x0100_0000 + c as u32,
    }
}

/// The text as keymaps, each with the evdev codes to press in order: one
/// key per distinct character, a new keymap every `TEXT_KEYS` of them.
fn text_keymaps(text: &str) -> Vec<(String, Vec<u32>)> {
    let mut chunks = Vec::new();
    let mut codes: HashMap<char, u32> = HashMap::new();
    let mut presses = Vec::new();
    let mut flush = |codes: &mut HashMap<char, u32>, presses: &mut Vec<u32>| {
        let mut keys: Vec<_> = codes
            .drain()
            .map(|(c, code)| (format!("K{code}"), code, format!("0x{:x}", keysym(c))))
            .collect();
        keys.sort_by_key(|key| key.1);
        chunks.push((xkb(&keys), std::mem::take(presses)));
    };
    for c in text.chars() {
        if !codes.contains_key(&c) && codes.len() as u32 == TEXT_KEYS {
            flush(&mut codes, &mut presses);
        }
        let next = codes.len() as u32 + 1;
        presses.push(*codes.entry(c).or_insert(next));
    }
    if !presses.is_empty() {
        flush(&mut codes, &mut presses);
    }
    chunks
}

/// Scroll as (wl_pointer axis, value) pairs, leaving out still axes.
fn scroll_axes(dx: f64, dy: f64) -> Vec<(wl_pointer::Axis, f64)> {
    [
        (wl_pointer::Axis::VerticalScroll, dy),
        (wl_pointer::Axis::HorizontalScroll, dx),
    ]
    .into_iter()
    .filter(|(_, value)| *value != 0.0)
    .collect()
}

enum Status {
    Untried,
    Unsupported,
    Running(std::sync::mpsc::Sender<Input>),
}

/// The real injector: a Wayland client on a thread of its own, connected
/// the first time `ready` is asked. Needs a compositor offering
/// `zwlr_virtual_pointer_manager_v1` and `zwp_virtual_keyboard_manager_v1`
/// (Hyprland, Sway and other wlroots compositors).
// ponytail: GNOME and KDE offer neither, so remote input is "unsupported"
// there. The upgrade path is the RemoteDesktop portal with libei.
pub struct Injector {
    display: Option<String>,
    status: Mutex<Status>,
    starting: tokio::sync::Mutex<()>,
}

impl Injector {
    /// `display`: a Wayland socket name in `XDG_RUNTIME_DIR`, or a path.
    pub fn new(display: Option<String>) -> Self {
        Self {
            display,
            status: Mutex::new(Status::Untried),
            starting: tokio::sync::Mutex::new(()),
        }
    }

    /// Whether input can be injected, connecting on first use. A compositor
    /// without the protocols is not asked again; a lost connection is.
    pub async fn ready(&self) -> bool {
        let _one = self.starting.lock().await;
        match &*self.status.lock().unwrap() {
            Status::Running(_) => return true,
            Status::Unsupported => return false,
            Status::Untried => {}
        }
        let Some(display) = self.display.clone() else {
            *self.status.lock().unwrap() = Status::Unsupported;
            return false;
        };
        let (inputs, queue) = std::sync::mpsc::channel();
        let (ready, connected) = tokio::sync::oneshot::channel();
        std::thread::spawn(move || run(&display, ready, queue));
        let ok = matches!(
            tokio::time::timeout(Duration::from_secs(3), connected).await,
            Ok(Ok(true))
        );
        *self.status.lock().unwrap() = match ok {
            true => Status::Running(inputs),
            false => Status::Unsupported,
        };
        ok
    }

    pub fn send(&self, input: Input) -> Result<()> {
        let mut status = self.status.lock().unwrap();
        let Status::Running(inputs) = &*status else {
            bail!("remote input is not available on this desktop");
        };
        if inputs.send(input).is_err() {
            *status = Status::Untried;
            bail!("the Wayland connection was lost");
        }
        Ok(())
    }
}

struct State;

impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for State {
    fn event(
        _: &mut Self,
        _: &wl_registry::WlRegistry,
        _: wl_registry::Event,
        _: &GlobalListContents,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

delegate_noop!(State: ignore wl_seat::WlSeat);
delegate_noop!(State: ZwlrVirtualPointerManagerV1);
delegate_noop!(State: ZwlrVirtualPointerV1);
delegate_noop!(State: ZwpVirtualKeyboardManagerV1);
delegate_noop!(State: ZwpVirtualKeyboardV1);

struct Devices {
    connection: Connection,
    queue: EventQueue<State>,
    pointer: ZwlrVirtualPointerV1,
    keyboard: ZwpVirtualKeyboardV1,
    started: Instant,
    /// The keyboard holds a text keymap, not the presentation keys'.
    text_keymap: bool,
}

/// How long the compositor and the focused app get to take up a new keymap
/// before keys are sent: they read it lazily, and keys pressed at once are
/// decoded with the old one, which came out as gibberish.
const KEYMAP_SETTLE: Duration = Duration::from_millis(40);
/// Between the key events of typed text, so each has its own time.
const KEY_GAP: Duration = Duration::from_millis(2);

impl Devices {
    fn connect(display: &str) -> Result<Self> {
        let path = match display.starts_with('/') {
            true => display.into(),
            false => {
                let runtime = std::env::var_os("XDG_RUNTIME_DIR").context("no XDG_RUNTIME_DIR")?;
                std::path::PathBuf::from(runtime).join(display)
            }
        };
        let socket = std::os::unix::net::UnixStream::connect(&path)
            .with_context(|| format!("connecting to {}", path.display()))?;
        let connection = Connection::from_socket(socket)?;
        let (globals, queue) = registry_queue_init::<State>(&connection)?;
        let qh = queue.handle();
        let seat: wl_seat::WlSeat = globals.bind(&qh, 1..=1, ())?;
        let pointers: ZwlrVirtualPointerManagerV1 = globals
            .bind(&qh, 1..=1, ())
            .context("no wlroots virtual pointer")?;
        let keyboards: ZwpVirtualKeyboardManagerV1 = globals
            .bind(&qh, 1..=1, ())
            .context("no virtual keyboard")?;
        let pointer = pointers.create_virtual_pointer(Some(&seat), &qh, ());
        let keyboard = keyboards.create_virtual_keyboard(&seat, &qh, ());
        let mut devices = Self {
            connection,
            queue,
            pointer,
            keyboard,
            started: Instant::now(),
            text_keymap: false,
        };
        // An unauthorized client gets a protocol error here.
        devices.upload(&keymap())?;
        Ok(devices)
    }

    /// Gives the virtual keyboard `keymap`, waiting for the compositor to
    /// have it.
    fn upload(&mut self, keymap: &str) -> Result<()> {
        let file = keymap_file(keymap)?;
        let size = file.metadata()?.len() as u32;
        use std::os::fd::AsFd;
        self.keyboard.keymap(1, file.as_fd(), size); // 1: XKB_V1
        self.queue.roundtrip(&mut State)?;
        Ok(())
    }

    /// Types `text`. Characters with a key in the starting keymap are typed
    /// with it, so the keymap never changes for ordinary text. Others (emoji,
    /// CJK) get a temporary keymap, which the focused app may not take up;
    /// the starting one is put back before the next key that needs it, not
    /// at once.
    // ponytail: the compositor ignores keymaps after the first one, so text
    // outside `fixed_chars` can come out wrong; the upgrade path is the
    // RemoteDesktop portal / libei, which types by keysym.
    fn type_text(&mut self, text: &str) -> Result<()> {
        let fixed = fixed_codes();
        let chars: Vec<char> = text.chars().collect();
        let mut i = 0;
        while i < chars.len() {
            let mapped = fixed.contains_key(&chars[i]);
            let end = chars[i..]
                .iter()
                .position(|c| fixed.contains_key(c) != mapped)
                .map_or(chars.len(), |n| i + n);
            let run: String = chars[i..end].iter().collect();
            i = end;
            if mapped {
                self.presentation()?;
                let codes: Vec<u32> = run.chars().map(|c| fixed[&c]).collect();
                self.press(&codes);
            } else {
                for (keymap, presses) in text_keymaps(&run) {
                    self.upload(&keymap)?;
                    self.text_keymap = true;
                    std::thread::sleep(KEYMAP_SETTLE);
                    self.press(&presses);
                }
            }
            self.queue.roundtrip(&mut State)?;
        }
        Ok(())
    }

    /// Presses and releases each key in turn.
    fn press(&self, codes: &[u32]) {
        for &code in codes {
            let time = self.started.elapsed().as_millis() as u32;
            self.keyboard.key(time, code, 1);
            std::thread::sleep(KEY_GAP);
            let time = self.started.elapsed().as_millis() as u32;
            self.keyboard.key(time, code, 0);
            std::thread::sleep(KEY_GAP);
        }
    }

    /// Gives the keyboard the starting keymap back if a temporary one replaced it.
    fn presentation(&mut self) -> Result<()> {
        if self.text_keymap {
            self.upload(&keymap())?;
            self.text_keymap = false;
            std::thread::sleep(KEYMAP_SETTLE);
        }
        Ok(())
    }

    fn inject(&mut self, input: Input) {
        let time = self.started.elapsed().as_millis() as u32;
        let pointer = &self.pointer;
        match input {
            Input::Motion(dx, dy) => pointer.motion(time, dx, dy),
            Input::Button(button, pressed) => {
                let state = match pressed {
                    true => wl_pointer::ButtonState::Pressed,
                    false => wl_pointer::ButtonState::Released,
                };
                pointer.button(time, button_code(button), state);
            }
            Input::Scroll(dx, dy) => {
                pointer.axis_source(wl_pointer::AxisSource::Continuous);
                for (axis, value) in scroll_axes(dx, dy) {
                    pointer.axis(time, axis, value);
                }
            }
            Input::Key(key) => {
                if let Err(error) = self.presentation() {
                    warn!("remote input: could not restore the keymap: {error:#}");
                }
                if let Some(code) = key_code(key) {
                    self.keyboard.key(time, code, 1);
                    self.keyboard.key(time, code, 0);
                }
                return;
            }
            Input::Text(text) => {
                if let Err(error) = self.type_text(&text) {
                    warn!("remote input: could not type: {error:#}");
                }
                return;
            }
        }
        pointer.frame();
    }

    /// Sends what is queued and reads (and ignores) what the compositor
    /// sent, so its buffer never fills. Fails once the connection is gone.
    fn pump(&mut self) -> Result<()> {
        self.connection.flush()?;
        if let Some(guard) = self.queue.prepare_read() {
            match guard.read() {
                Ok(_) => {}
                Err(wayland_client::backend::WaylandError::Io(e))
                    if e.kind() == std::io::ErrorKind::WouldBlock => {}
                Err(error) => return Err(error.into()),
            }
        }
        self.queue.dispatch_pending(&mut State)?;
        Ok(())
    }
}

/// The keymap in an unlinked file, as the protocol passes it.
fn keymap_file(keymap: &str) -> Result<std::fs::File> {
    use std::{io::Write, os::fd::FromRawFd};
    // SAFETY: a fresh descriptor we own, checked before use.
    let fd = unsafe { libc::memfd_create(c"omnilink-keymap".as_ptr(), libc::MFD_CLOEXEC) };
    ensure!(fd >= 0, "memfd_create: {}", std::io::Error::last_os_error());
    let mut file = unsafe { std::fs::File::from_raw_fd(fd) };
    file.write_all(keymap.as_bytes())?;
    file.write_all(&[0])?;
    Ok(file)
}

fn run(
    socket: &str,
    ready: tokio::sync::oneshot::Sender<bool>,
    queue: std::sync::mpsc::Receiver<Input>,
) {
    let mut devices = match Devices::connect(socket) {
        Ok(devices) => {
            info!("remote input: virtual pointer and keyboard on {socket}");
            let _ = ready.send(true);
            devices
        }
        Err(error) => {
            warn!("remote input unavailable: {error:#}");
            let _ = ready.send(false);
            return;
        }
    };
    loop {
        match queue.recv_timeout(Duration::from_secs(1)) {
            Ok(input) => devices.inject(input),
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {}
            Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => return,
        }
        if let Err(error) = devices.pump() {
            warn!("remote input: lost the Wayland connection: {error:#}");
            return;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn buttons_and_keys_map_to_linux_codes() {
        assert_eq!(button_code(MouseButton::Left), 0x110); // BTN_LEFT
        assert_eq!(button_code(MouseButton::Right), 0x111);
        assert_eq!(button_code(MouseButton::Middle), 0x112);
        assert_eq!(key_code(PresentationKey::Next), Some(106)); // KEY_RIGHT
        assert_eq!(key_code(PresentationKey::Previous), Some(105)); // KEY_LEFT
        assert_eq!(key_code(PresentationKey::Start), Some(63)); // KEY_F5
        assert_eq!(key_code(PresentationKey::End), Some(1)); // KEY_ESC
        assert_eq!(key_code(PresentationKey::Unspecified), None);
    }

    #[test]
    fn keymap_names_each_key_at_its_xkb_code() {
        let keymap = keymap();
        for line in [
            "<RGHT> = 114;",
            "<LEFT> = 113;",
            "<FK05> = 71;",
            "<ESC> = 9;",
            "key <RGHT> { [ Right ] };",
            "key <FK05> { [ F5 ] };",
            "key <ESC> { [ Escape ] };",
        ] {
            assert!(keymap.contains(line), "{line} missing from\n{keymap}");
        }
    }

    #[test]
    fn text_is_checked() {
        assert_eq!(text("Hi\tthere\n".into()).unwrap(), "Hi\tthere\n");
        assert!(text("✓".repeat(TEXT_MAX)).is_ok());
        assert!(text("a".repeat(TEXT_MAX + 1)).is_err());
        assert!(text(String::new()).is_err());
        for bad in ["a\rb", "\u{1b}[2J", "\u{7f}", "\u{85}", "\0"] {
            assert!(text(bad.into()).is_err(), "{bad:?}");
        }
        use v1::remote_input::Event;
        let typed = |text: &str| {
            event(v1::RemoteInput {
                event: Some(Event::Text(v1::TypeText { text: text.into() })),
            })
        };
        assert_eq!(typed("ok").unwrap(), Input::Text("ok".into()));
        assert!(typed("").is_err());
    }

    #[test]
    fn the_starting_keymap_types_ordinary_text() {
        let codes = fixed_codes();
        assert_eq!(codes.len(), fixed_chars().len());
        let mut used: Vec<u32> = codes.values().copied().collect();
        used.sort_unstable();
        used.dedup();
        assert_eq!(used.len(), codes.len(), "one key each");
        assert!(used.iter().all(|c| (1..=TEXT_KEYS).contains(c)));
        for (_, code, ..) in KEYS {
            assert!(!used.contains(&code), "presentation key {code} reused");
        }
        for c in "Destiny dictation, works: \u{e9}\u{fc} \u{201c}ok\u{201d}\n\t".chars() {
            assert!(codes.contains_key(&c), "{c:?}");
        }
        assert!(!codes.contains_key(&'\u{1f600}'));
        let map = keymap();
        assert!(map.contains("key <ESC>") && map.contains("key <RGHT>"));
        assert!(map.contains(&format!("key <K{}> {{ [ 0x44 ] }};", codes[&'D'])));
    }

    #[test]
    fn text_keymaps_hold_each_character_once() {
        assert_eq!(keysym('a'), 0x61);
        assert_eq!(keysym('ö'), 0xf6);
        assert_eq!(keysym('—'), 0x100_2014);
        assert_eq!(keysym('你'), 0x100_4f60);
        assert_eq!(keysym('😀'), 0x101_f600);
        assert_eq!(keysym('\n'), 0xff0d); // Return
        assert_eq!(keysym('\t'), 0xff09); // Tab

        let chunks = text_keymaps("abba ö\n你");
        let [(keymap, presses)] = &chunks[..] else {
            panic!("{chunks:?}")
        };
        assert_eq!(presses, &[1, 2, 2, 1, 3, 4, 5, 6]);
        for line in [
            "<K1> = 9;",
            "<K6> = 14;",
            "key <K1> { [ 0x61 ] };",
            "key <K3> { [ 0x20 ] };",
            "key <K4> { [ 0xf6 ] };",
            "key <K5> { [ 0xff0d ] };",
            "key <K6> { [ 0x1004f60 ] };",
        ] {
            assert!(keymap.contains(line), "{line} missing from\n{keymap}");
        }
        assert!(!keymap.contains("<K7>"));

        // More distinct characters than keys: a new keymap each time.
        let many: String = (0..600)
            .map(|i| char::from_u32(0x4e00 + i).unwrap())
            .collect();
        let chunks = text_keymaps(&format!("{many}{many}"));
        let sizes: Vec<_> = chunks.iter().map(|(_, presses)| presses.len()).collect();
        assert_eq!(sizes, [247, 247, 247, 247, 212]);
        assert!(
            chunks
                .iter()
                .all(|(_, p)| p.iter().all(|&c| (1..=247).contains(&c)))
        );
        assert!(chunks[0].0.contains("key <K247> { [ 0x1004ef6 ] };"));
        assert!(chunks[1].0.contains("key <K1> { [ 0x1004ef7 ] };"));
    }

    /// Types into a compositor: `OMNILINK_TYPE_DISPLAY=/path/to/socket cargo
    /// test -p omnilinkd types_into_a_compositor -- --ignored`. Never the
    /// real desktop.
    #[tokio::test]
    #[ignore]
    async fn types_into_a_compositor() {
        let display = std::env::var("OMNILINK_TYPE_DISPLAY").expect("OMNILINK_TYPE_DISPLAY");
        let injector = Injector::new(Some(display));
        assert!(injector.ready().await);
        let text = std::env::var("OMNILINK_TYPE_TEXT")
            .unwrap_or_else(|_| "Hello, wörld — ünïcode ✓ 你好\tend\nsecond line\n".into());
        injector.send(Input::Text(text)).unwrap();
        // The presentation keymap is back: Escape, then a line end.
        injector.send(Input::Key(PresentationKey::End)).unwrap();
        injector.send(Input::Text("\n".into())).unwrap();
        // The thread types on its own; give it time before exiting.
        sleep(Duration::from_secs(3)).await;
    }

    #[test]
    fn scroll_goes_on_the_moving_axes() {
        use wl_pointer::Axis::*;
        assert_eq!(scroll_axes(0.0, 12.5), vec![(VerticalScroll, 12.5)]);
        assert_eq!(
            scroll_axes(-3.0, 4.0),
            vec![(VerticalScroll, 4.0), (HorizontalScroll, -3.0)]
        );
        assert!(scroll_axes(0.0, 0.0).is_empty());
    }

    #[test]
    fn events_are_checked() {
        use v1::remote_input::Event;
        let message = |event| v1::RemoteInput { event: Some(event) };
        let motion = v1::PointerMotion { dx: 1.5, dy: -2.0 };
        assert_eq!(
            event(message(Event::Motion(motion))).unwrap(),
            Input::Motion(1.5, -2.0)
        );
        let nan = v1::PointerScroll {
            dx: f32::NAN,
            dy: 0.0,
        };
        assert!(event(message(Event::Scroll(nan))).is_err());
        assert!(event(message(Event::Key(0))).is_err());
        assert!(event(message(Event::Key(99))).is_err());
        assert!(event(message(Event::Button(v1::PointerButton::default()))).is_err());
        assert!(event(v1::RemoteInput { event: None }).is_err());
    }
}
