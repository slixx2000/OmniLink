//! The daemon's local API on the D-Bus session bus: interface
//! `dev.omnilink.Daemon1` at `/dev/omnilink/Daemon`, name `dev.omnilink.Daemon`.
//!
//! A feature extends it in place: a method or property on `Api`, and, when
//! daemon state changes on its own (a phone reports its battery), a
//! `server::Event` variant turned into a signal in `forward`.
//!
//! Pairing approval lives here: a request is announced as `PairingRequested`
//! and as a desktop notification (`notify`) with Accept and Reject; whichever
//! answers first (`AnswerPairing` or the notification) decides, and the other
//! is withdrawn.

use crate::{
    battery::Reading,
    clipboard::Desktop,
    files, find,
    identity::hex,
    input, link,
    notify::{self, Reply},
    pairing::Prompt,
    presence, screens,
    server::{Approver, Daemon, Event},
    sms, tasks, wire,
};
use anyhow::{Context, Result, bail};
use futures_util::StreamExt;
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::{broadcast::error::RecvError, oneshot};
use tracing::warn;
use zbus::{connection, fdo, interface, object_server::SignalEmitter};

pub const NAME: &str = "dev.omnilink.Daemon";
pub const PATH: &str = "/dev/omnilink/Daemon";
/// For clients; `#[interface]` below needs the literal.
pub const INTERFACE: &str = "dev.omnilink.Daemon1";

/// A pairing request the D-Bus approver asked about, kept until it ends
/// (`Event::PairingEnded`).
struct Request {
    device_id: String,
    device_name: String,
    /// Taken by whichever answer comes first.
    answer: Option<oneshot::Sender<bool>>,
    /// The notification asking, while it shows.
    notification: Option<u32>,
}

/// By request id.
type Pending = Arc<Mutex<HashMap<String, Request>>>;

/// Takes the answer and the notification of the request `pick` selects.
fn take(
    pending: &Pending,
    pick: impl Fn(&String, &Request) -> bool,
) -> (Option<oneshot::Sender<bool>>, Option<u32>) {
    let mut pending = pending.lock().unwrap();
    match pending.iter_mut().find(|(id, request)| pick(id, request)) {
        Some((_, request)) => (request.answer.take(), request.notification.take()),
        None => (None, None),
    }
}

struct Api {
    daemon: Arc<Daemon>,
    pending: Pending,
    /// How long `SetPairing(true)` lasts if nothing pairs.
    window: Duration,
}

#[interface(name = "dev.omnilink.Daemon1")]
impl Api {
    /// Paired devices as (device id, name, connected).
    fn devices(&self) -> fdo::Result<Vec<(String, String, bool)>> {
        let connected = self.daemon.connected();
        let devices = self.daemon.registry.list().map_err(failed)?;
        Ok(devices
            .into_iter()
            .map(|(id, device)| {
                let online = connected.contains_key(&id);
                (id, device.name, online)
            })
            .collect())
    }

    /// Revokes a paired device; a connected one is told and disconnected.
    fn unpair(&self, id: &str) -> fdo::Result<()> {
        paired(id, self.daemon.unpair(id))
    }

    /// Pairing requests are declined unless pairing mode is on.
    #[zbus(property)]
    fn pairing(&self) -> bool {
        self.daemon.pairing()
    }

    /// This computer's name, as phones see it.
    #[zbus(property)]
    fn name(&self) -> String {
        self.daemon.name.clone()
    }

    /// This computer's device id: the SHA-256 fingerprint of its certificate.
    #[zbus(property)]
    fn id(&self) -> String {
        self.daemon.identity.device_id.clone()
    }

    /// On: until one device pairs or the window (2 minutes) passes. The
    /// `Pairing` property changes when it ends.
    fn set_pairing(&self, enabled: bool) {
        if enabled {
            self.daemon.open_pairing(self.window);
        } else {
            self.daemon.set_pairing(false);
        }
    }

    /// Answers a `PairingRequested` signal: does the code match? Withdraws
    /// the request's notification.
    async fn answer_pairing(
        &self,
        request_id: &str,
        accept: bool,
        #[zbus(connection)] bus: &zbus::Connection,
    ) -> fdo::Result<()> {
        let name = self
            .pending
            .lock()
            .unwrap()
            .get(request_id)
            .map(|r| r.device_name.clone());
        let (answer, shown) = take(&self.pending, |id, _| id == request_id);
        if let (Some(id), Some(name)) = (shown, name) {
            withdraw(bus, &*self.daemon.desktop, id, &name).await;
        }
        match answer.map(|answer| answer.send(accept)) {
            Some(Ok(())) => Ok(()),
            _ => Err(fdo::Error::InvalidArgs(format!(
                "no pending pairing request {request_id}"
            ))),
        }
    }

    /// The latest battery reading of a device; `known` is false when there is
    /// none (not connected, or not reported yet).
    #[zbus(out_args("known", "percent", "charging"))]
    fn battery(&self, id: &str) -> (bool, u32, bool) {
        battery_args(self.daemon.battery.get(id))
    }

    /// Whether the device has clipboard sync on for its current session
    /// (false when not connected).
    fn clipboard(&self, id: &str) -> bool {
        self.daemon.clipboard.enabled(id)
    }

    /// Whether the device locks this computer when it leaves (feature 3.6).
    /// InvalidArgs for a device not paired.
    fn presence_lock(&self, id: &str) -> fdo::Result<bool> {
        let on = self.daemon.registry.presence_lock(id);
        on.ok_or_else(|| not_paired(id))
    }

    /// Turns the presence lock on or off for a paired device (InvalidArgs
    /// otherwise). Off cancels a pending lock.
    fn set_presence_lock(&self, id: &str, on: bool) -> fdo::Result<()> {
        paired(id, presence::set(&self.daemon, id, on))
    }

    /// Whether the device may move the pointer and press keys here
    /// (feature 3.8). InvalidArgs for a device not paired.
    fn remote_input(&self, id: &str) -> fdo::Result<bool> {
        let on = self.daemon.registry.remote_input(id);
        on.ok_or_else(|| not_paired(id))
    }

    /// Whether the device is controlling this computer with remote input
    /// now: from its first input until 10 s after its last (false when not
    /// connected). InvalidArgs for a device not paired.
    fn controlling(&self, id: &str) -> fdo::Result<bool> {
        match self.daemon.registry.is_trusted(id) {
            true => Ok(self.daemon.input.controlling(id)),
            false => Err(not_paired(id)),
        }
    }

    /// Allows or forbids remote input for a paired device (InvalidArgs
    /// otherwise). A connected device is told at once.
    async fn set_remote_input(&self, id: &str, on: bool) -> fdo::Result<()> {
        paired(id, input::set(&self.daemon, id, on).await)
    }

    /// Whether the device may start this computer's AI agent with a prompt
    /// (feature 4.7). InvalidArgs for a device not paired.
    fn agent_tasks(&self, id: &str) -> fdo::Result<bool> {
        let on = self.daemon.registry.agent_tasks(id);
        on.ok_or_else(|| not_paired(id))
    }

    /// Allows or forbids agent tasks for a paired device (InvalidArgs
    /// otherwise). A connected device is told at once.
    async fn set_agent_tasks(&self, id: &str, on: bool) -> fdo::Result<()> {
        paired(id, tasks::set(&self.daemon, id, on).await)
    }

    /// Whether an agent task the device started on its current session is
    /// still running (false when not connected). InvalidArgs for a device
    /// not paired.
    fn agent_task_running(&self, id: &str) -> fdo::Result<bool> {
        match self.daemon.registry.is_trusted(id) {
            true => Ok(self.daemon.tasks.running(id)),
            false => Err(not_paired(id)),
        }
    }

    /// Whether the device may see what this computer's screens show
    /// (feature 7.7). InvalidArgs for a device not paired.
    fn screen_view(&self, id: &str) -> fdo::Result<bool> {
        let on = self.daemon.registry.screen_view(id);
        on.ok_or_else(|| not_paired(id))
    }

    /// Allows or forbids viewing the screens for a paired device
    /// (InvalidArgs otherwise).
    fn set_screen_view(&self, id: &str, on: bool) -> fdo::Result<()> {
        paired(id, screens::set(&self.daemon, id, on))
    }

    /// Whether the device is viewing this computer's screens now: until 5 s
    /// after its last request (false when not connected). InvalidArgs for a
    /// device not paired.
    fn viewing(&self, id: &str) -> fdo::Result<bool> {
        match self.daemon.registry.is_trusted(id) {
            true => Ok(self.daemon.screens.indicator.active(id)),
            false => Err(not_paired(id)),
        }
    }

    /// Whether the device's microphone is a microphone here now (feature
    /// 5.2; false when not streaming).
    fn microphone(&self, id: &str) -> bool {
        self.daemon
            .captures
            .active(id, olp::v1::StreamKind::Microphone)
    }

    /// The same for its camera (feature 5.1).
    fn camera(&self, id: &str) -> bool {
        self.daemon.captures.active(id, olp::v1::StreamKind::Camera)
    }

    /// Whether the device's screen is shown in a window here (feature 5.6).
    fn screen(&self, id: &str) -> bool {
        self.daemon.captures.active(id, olp::v1::StreamKind::Screen)
    }

    /// Sends `url` to a connected device, which offers to open it. Refused
    /// (InvalidArgs) unless it is an http(s) link of at most 8 KiB with no
    /// whitespace, and the device is connected.
    async fn send_link(&self, id: &str, url: &str) -> fdo::Result<()> {
        link::send(&self.daemon, id, url).await.map_err(invalid)
    }

    /// Has a connected device send an SMS (feature 5.3) and returns once it
    /// went out. InvalidArgs for a number or text the phone would refuse;
    /// Failed, with the reason, when the phone refuses it (its user has not
    /// allowed this computer, too many in a minute), fails to send it, is not
    /// connected or does not answer within 40 s.
    async fn send_sms(&self, id: &str, number: &str, text: &str) -> fdo::Result<()> {
        sms::validate(number, text).map_err(invalid)?;
        sms::send(&self.daemon, id, number, text)
            .await
            .map_err(failed)
    }

    /// Rings a connected device at full volume until its user stops it
    /// there, `StopRinging` or two minutes pass. InvalidArgs when it is not
    /// connected.
    async fn ring(&self, id: &str) -> fdo::Result<()> {
        find::ring(&self.daemon, id, true).await.map_err(invalid)
    }

    /// A page of a connected device's photos, newest first, older than photo
    /// `before` (0 for the newest), at most `limit` (up to 60): (id, name,
    /// taken in ms since the epoch, size, thumbnail path or ""). Thumbnails
    /// are JPEG files under `$XDG_RUNTIME_DIR`. InvalidArgs when not
    /// connected, Failed when the phone refuses (browsing off for this
    /// computer) or does not answer (feature 5.5).
    async fn photos(
        &self,
        id: &str,
        before: i64,
        limit: u32,
    ) -> fdo::Result<Vec<crate::photos::Listed>> {
        if !self.daemon.connected().contains_key(id) {
            return Err(fdo::Error::InvalidArgs(format!("{id} is not connected")));
        }
        crate::photos::list(&self.daemon, id, before, limit)
            .await
            .map_err(failed)
    }

    /// Asks a connected device to send photo `photo` (an id from `Photos`).
    /// It arrives as a file transfer into the photo folder
    /// (`TransferProgress`/`TransferEnded`). InvalidArgs when not connected.
    async fn fetch_photo(&self, id: &str, photo: i64) -> fdo::Result<()> {
        crate::photos::fetch(&self.daemon, id, photo)
            .await
            .map_err(invalid)
    }

    /// Stops a connected device's ringing (InvalidArgs when not connected).
    async fn stop_ringing(&self, id: &str) -> fdo::Result<()> {
        find::ring(&self.daemon, id, false).await.map_err(invalid)
    }

    /// Sends a file to a connected device; `path` must be absolute and a
    /// readable regular file (InvalidArgs otherwise). Returns the transfer
    /// id; `TransferProgress` and `TransferEnded` follow.
    async fn send_file(&self, id: &str, path: &str) -> fdo::Result<String> {
        files::send(&self.daemon, id, std::path::Path::new(path))
            .await
            .map_err(invalid)
    }

    /// Sends the newest file in the screenshot folder, like `SendFile`.
    /// InvalidArgs when the folder is empty or missing.
    async fn send_screenshot(&self, id: &str) -> fdo::Result<String> {
        files::send_screenshot(&self.daemon, id)
            .await
            .map_err(invalid)
    }

    /// Cancels a transfer in either direction and tells the device.
    async fn cancel_transfer(&self, transfer_id: &str) -> fdo::Result<()> {
        match files::cancel(&self.daemon, transfer_id).await {
            true => Ok(()),
            false => Err(fdo::Error::InvalidArgs(format!(
                "no running transfer {transfer_id}"
            ))),
        }
    }

    /// Bytes of a transfer moved so far, either direction, about four times
    /// a second and once at the end.
    #[zbus(signal)]
    async fn transfer_progress(
        emitter: &SignalEmitter<'_>,
        transfer_id: &str,
        id: &str,
        done: u64,
        total: u64,
    ) -> zbus::Result<()>;

    /// A transfer ended, either direction; `error` is empty when `ok`.
    #[zbus(signal)]
    async fn transfer_ended(
        emitter: &SignalEmitter<'_>,
        transfer_id: &str,
        id: &str,
        ok: bool,
        error: &str,
    ) -> zbus::Result<()>;

    /// A device connected, disconnected, paired or was unpaired.
    #[zbus(signal)]
    async fn devices_changed(emitter: &SignalEmitter<'_>) -> zbus::Result<()>;

    /// A device wants to pair; the user compares `code` with the one on the
    /// device and calls `AnswerPairing`.
    #[zbus(signal)]
    async fn pairing_requested(
        emitter: &SignalEmitter<'_>,
        request_id: &str,
        device_name: &str,
        code: &str,
    ) -> zbus::Result<()>;

    /// A pairing request has ended: `paired`, or rejected on either side,
    /// timed out or abandoned by the device. Comes before the `Pairing`
    /// property turns off because of it.
    #[zbus(signal)]
    async fn pairing_ended(
        emitter: &SignalEmitter<'_>,
        id: &str,
        device_name: &str,
        paired: bool,
    ) -> zbus::Result<()>;

    /// A device reported its battery, or its reading was forgotten because
    /// it disconnected (`known` false).
    #[zbus(signal)]
    async fn battery_changed(
        emitter: &SignalEmitter<'_>,
        id: &str,
        known: bool,
        percent: u32,
        charging: bool,
    ) -> zbus::Result<()>;

    /// The desktop clipboard was set from the device. The text itself never
    /// goes over D-Bus.
    #[zbus(signal)]
    async fn clipboard_received(emitter: &SignalEmitter<'_>, id: &str) -> zbus::Result<()>;

    /// The device started or stopped controlling this computer (see
    /// `Controlling`).
    #[zbus(signal)]
    async fn remote_input_active(
        emitter: &SignalEmitter<'_>,
        id: &str,
        active: bool,
    ) -> zbus::Result<()>;

    /// The device's first running agent task started, or its last one
    /// ended (see `AgentTaskRunning`).
    #[zbus(signal)]
    async fn agent_task_active(
        emitter: &SignalEmitter<'_>,
        id: &str,
        active: bool,
    ) -> zbus::Result<()>;

    /// The device started or stopped viewing this computer's screens (see
    /// `Viewing`).
    #[zbus(signal)]
    async fn screen_view_active(
        emitter: &SignalEmitter<'_>,
        id: &str,
        active: bool,
    ) -> zbus::Result<()>;

    /// The device's microphone started or stopped being a microphone here
    /// (see `Microphone`).
    #[zbus(signal)]
    async fn microphone_active(
        emitter: &SignalEmitter<'_>,
        id: &str,
        active: bool,
    ) -> zbus::Result<()>;

    /// The same for its camera (see `Camera`).
    #[zbus(signal)]
    async fn camera_active(emitter: &SignalEmitter<'_>, id: &str, active: bool)
    -> zbus::Result<()>;

    /// The same for its screen (see `Screen`).
    #[zbus(signal)]
    async fn screen_active(emitter: &SignalEmitter<'_>, id: &str, active: bool)
    -> zbus::Result<()>;

    /// A link from the device was opened in the browser. The URL itself
    /// never goes over D-Bus.
    #[zbus(signal)]
    async fn link_opened(emitter: &SignalEmitter<'_>, id: &str) -> zbus::Result<()>;

    /// The device left and the presence lock locked the screen.
    #[zbus(signal)]
    async fn presence_locked(emitter: &SignalEmitter<'_>, id: &str) -> zbus::Result<()>;

    /// A file from the device was received and placed. Neither its name nor
    /// its content goes over D-Bus.
    #[zbus(signal)]
    async fn file_received(emitter: &SignalEmitter<'_>, id: &str) -> zbus::Result<()>;
}

fn battery_args(reading: Option<Reading>) -> (bool, u32, bool) {
    reading.map_or((false, 0, false), |r| (true, r.percent, r.charging))
}

fn invalid(error: anyhow::Error) -> fdo::Error {
    fdo::Error::InvalidArgs(format!("{error:#}"))
}

fn failed(error: anyhow::Error) -> fdo::Error {
    fdo::Error::Failed(format!("{error:#}"))
}

fn not_paired(id: &str) -> fdo::Error {
    fdo::Error::InvalidArgs(format!("no paired device {id}"))
}

/// A change to a device's setting: `Ok(false)` means it is not paired.
fn paired(id: &str, changed: anyhow::Result<bool>) -> fdo::Result<()> {
    match changed {
        Ok(true) => Ok(()),
        Ok(false) => Err(not_paired(id)),
        Err(error) => Err(failed(error)),
    }
}

/// Closes a pairing request's notification.
async fn withdraw(bus: &zbus::Connection, desktop: &dyn Desktop, id: u32, device_name: &str) {
    if let Err(error) = notify::close(bus, id).await {
        warn!("could not close the pairing notification: {error}");
    }
    desktop
        .dismiss_notification(&notify::request_summary(device_name))
        .await;
}

/// Serves the API on the bus `builder` connects to (`Builder::session()` in
/// the daemon), and posts notifications on that bus. Keep the returned
/// connection alive. The approver asks the user to confirm pairing codes in
/// a notification and D-Bus clients. `window`: how long `SetPairing(true)`
/// lasts (`server::PAIRING_WINDOW`).
pub async fn serve(
    daemon: Arc<Daemon>,
    builder: connection::Builder<'_>,
    window: Duration,
) -> Result<(zbus::Connection, Approver)> {
    let pending = Pending::default();
    let api = Api {
        daemon: daemon.clone(),
        pending: pending.clone(),
        window,
    };
    // A second daemon (a test run, say) must not take over the user's.
    let connection = builder
        .name(NAME)
        .allow_name_replacements(false)
        .replace_existing_names(false)
        .serve_at(PATH, api)
        .build()
        .await?;
    let emitter = SignalEmitter::new(&connection, PATH)?.into_owned();
    let desktop = daemon.desktop.clone();
    tokio::spawn(forward(
        daemon,
        emitter.clone(),
        connection.clone(),
        pending.clone(),
    ));
    tokio::spawn(answer_from_notifications(
        connection.clone(),
        pending.clone(),
    ));

    let bus = connection.clone();
    let approver: Approver = Arc::new(move |prompt: Prompt| {
        let (pending, emitter, bus) = (pending.clone(), emitter.clone(), bus.clone());
        let desktop = desktop.clone();
        Box::pin(async move {
            let request_id = hex(&wire::random::<8>());
            let (answer, answered) = oneshot::channel();
            let request = Request {
                device_id: prompt.device_id.clone(),
                device_name: prompt.device_name.clone(),
                answer: Some(answer),
                notification: None,
            };
            pending.lock().unwrap().insert(request_id.clone(), request);
            let asked =
                Api::pairing_requested(&emitter, &request_id, &prompt.device_name, &prompt.code);
            if let Err(error) = asked.await {
                warn!("could not ask for pairing approval: {error}");
                return false;
            }
            // A task of its own: this future is dropped when the phone gives
            // up, and a notification posted then must still be recorded (so
            // it is closed when the request ends) or closed now.
            let pending = pending.clone();
            tokio::spawn(async move {
                let posted = notify::pairing_request(&bus, &prompt.device_name, &prompt.code);
                let id = match posted.await {
                    Ok(id) => id,
                    Err(error) => {
                        return warn!(
                            "no desktop notification for the pairing request ({error}); \
                             it can still be answered over D-Bus (AnswerPairing)"
                        );
                    }
                };
                let answered = match pending.lock().unwrap().get_mut(&request_id) {
                    Some(request) if request.answer.is_some() => {
                        request.notification = Some(id);
                        false
                    }
                    _ => true,
                };
                // Answered over D-Bus, or over, while it was on its way.
                if answered {
                    withdraw(&bus, &*desktop, id, &prompt.device_name).await;
                }
            });
            answered.await.unwrap_or(false)
        })
    });
    Ok((connection, approver))
}

/// Accept, Reject, or closing a pairing notification answers its request.
async fn answer_from_notifications(bus: zbus::Connection, pending: Pending) {
    let mut replies = match notify::replies(&bus).await {
        Ok(replies) => Box::pin(replies),
        Err(error) => {
            warn!("cannot follow desktop notifications: {error}");
            return;
        }
    };
    while let Some(reply) = replies.next().await {
        let (id, accept) = match &reply {
            Reply::Action(id, action) if action == notify::ACCEPT => (*id, true),
            Reply::Action(id, action) if action == notify::REJECT => (*id, false),
            Reply::Action(..) => continue,
            Reply::Closed(id, _) => (*id, false),
        };
        let (answer, _) = take(&pending, |_, request| request.notification == Some(id));
        if let Some(answer) = answer {
            let _ = answer.send(accept);
        }
    }
}

/// Turns daemon events into signals, and tells the user how a pairing they
/// were asked about ended.
async fn forward(
    daemon: Arc<Daemon>,
    emitter: SignalEmitter<'static>,
    bus: zbus::Connection,
    pending: Pending,
) {
    let mut events = daemon.subscribe();
    let desktop = daemon.desktop.clone();
    drop(daemon);
    loop {
        let sent = match events.recv().await {
            Ok(Event::DevicesChanged) | Err(RecvError::Lagged(_)) => {
                Api::devices_changed(&emitter).await
            }
            Ok(Event::Battery(id, reading)) => {
                let (known, percent, charging) = battery_args(reading);
                Api::battery_changed(&emitter, &id, known, percent, charging).await
            }
            Ok(Event::ClipboardReceived(id)) => Api::clipboard_received(&emitter, &id).await,
            Ok(Event::LinkOpened(id)) => Api::link_opened(&emitter, &id).await,
            Ok(Event::RemoteInputActive(id, active)) => {
                Api::remote_input_active(&emitter, &id, active).await
            }
            Ok(Event::AgentTaskActive(id, active)) => {
                Api::agent_task_active(&emitter, &id, active).await
            }
            Ok(Event::ScreenViewActive(id, active)) => {
                Api::screen_view_active(&emitter, &id, active).await
            }
            Ok(Event::MicrophoneActive(id, active)) => {
                Api::microphone_active(&emitter, &id, active).await
            }
            Ok(Event::CameraActive(id, active)) => Api::camera_active(&emitter, &id, active).await,
            Ok(Event::ScreenActive(id, active)) => Api::screen_active(&emitter, &id, active).await,
            Ok(Event::PresenceLocked(id)) => Api::presence_locked(&emitter, &id).await,
            Ok(Event::FileReceived(id)) => Api::file_received(&emitter, &id).await,
            Ok(Event::Pairing(_)) => pairing_changed(&bus).await,
            Ok(Event::TransferProgress {
                transfer_id,
                device_id,
                done,
                total,
            }) => Api::transfer_progress(&emitter, &transfer_id, &device_id, done, total).await,
            Ok(Event::TransferEnded {
                transfer_id,
                device_id,
                ok,
                error,
            }) => Api::transfer_ended(&emitter, &transfer_id, &device_id, ok, &error).await,
            Ok(Event::PairingEnded {
                device_id,
                name,
                paired,
            }) => {
                let asked: Vec<_> = {
                    let mut pending = pending.lock().unwrap();
                    let ended: Vec<_> = pending
                        .iter()
                        .filter(|(_, request)| request.device_id == device_id)
                        .map(|(id, _)| id.clone())
                        .collect();
                    ended.iter().filter_map(|id| pending.remove(id)).collect()
                };
                // Withdraw a request still showing (timed out, or the device
                // gave up); only requests this approver asked about get a result.
                for request in &asked {
                    if let Some(id) = request.notification {
                        withdraw(&bus, &*desktop, id, &request.device_name).await;
                    }
                }
                if !asked.is_empty() {
                    let told = notify::pairing_result(&bus, &name, paired).await;
                    if let Err(error) = told {
                        warn!("could not post the pairing result: {error}");
                    }
                }
                Api::pairing_ended(&emitter, &device_id, &name, paired).await
            }
            Err(RecvError::Closed) => return,
        };
        if let Err(error) = sent {
            warn!("D-Bus signal failed: {error}");
        }
    }
}

/// PropertiesChanged for `Pairing`, with its current value.
async fn pairing_changed(bus: &zbus::Connection) -> zbus::Result<()> {
    let api = bus.object_server().interface::<_, Api>(PATH).await?;
    api.get().await.pairing_changed(api.signal_emitter()).await
}

/// A property of the running daemon on `bus`.
pub async fn property<T>(bus: &zbus::Connection, name: &str) -> Result<T>
where
    T: TryFrom<zbus::OwnedVariant>,
    anyhow::Error: From<T::Error>,
{
    let props = Some("org.freedesktop.DBus.Properties");
    let reply = bus
        .call_method(Some(NAME), PATH, props, "Get", &(INTERFACE, name))
        .await?;
    let value: zbus::OwnedVariant = reply.body().deserialize()?;
    Ok(T::try_from(value)?)
}

/// `omnilinkd pair`: turns pairing mode on in the running daemon on `bus`,
/// calls `started`, and waits until pairing mode ends. Returns the name of
/// the device that paired, or `None` when it ended without one (time ran
/// out, or it was turned off). The user approves the code in the daemon's
/// notification, not here.
pub async fn pair(bus: &zbus::Connection, started: impl FnOnce()) -> Result<Option<String>> {
    let rule = format!("type='signal',path='{PATH}'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), bus, None).await?;
    bus.call_method(Some(NAME), PATH, Some(INTERFACE), "SetPairing", &true)
        .await
        .context("is the daemon running?")?;
    started();
    loop {
        let Ok(next) = tokio::time::timeout(Duration::from_secs(5), signals.next()).await else {
            // Quiet for a while: is the daemon still there, still pairing?
            if !property::<bool>(bus, "Pairing")
                .await
                .context("the daemon went away")?
            {
                return Ok(None);
            }
            continue;
        };
        let Some(message) = next else {
            bail!("lost the D-Bus connection");
        };
        let message = message?;
        let body = message.body();
        match message.header().member().map(|m| m.as_str()) {
            Some("PairingEnded") => {
                let (_, name, paired): (String, String, bool) = body.deserialize()?;
                if paired {
                    return Ok(Some(name));
                }
            }
            Some("PropertiesChanged") => {
                type Changed = (String, HashMap<String, zbus::OwnedVariant>, Vec<String>);
                let (interface, changed, _): Changed = body.deserialize()?;
                let pairing = changed.get("Pairing").map(|v| bool::try_from(v.clone()));
                if interface == INTERFACE && matches!(pairing, Some(Ok(false))) {
                    return Ok(None);
                }
            }
            _ => {}
        }
    }
}
