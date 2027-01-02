use crate::{
    agents, alerts, battery, capture, clipboard, computer, device_info, files,
    identity::{Identity, fingerprint},
    input, link, media, notifications,
    pairing::{self, Prompt},
    presence,
    registry::Registry,
    tasks, tls, wire, workspaces,
};
use anyhow::{Context, Result, ensure};
use olp::{Message, Name, v1};
use std::{
    collections::{BTreeMap, HashMap},
    future::Future,
    path::PathBuf,
    pin::Pin,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    io::{AsyncWriteExt, ReadHalf, WriteHalf},
    net::{TcpListener, TcpStream},
    sync::{OwnedSemaphorePermit, Semaphore, broadcast, mpsc, oneshot},
    time::timeout,
};
use tokio_rustls::{TlsAcceptor, server::TlsStream};
use tracing::{info, warn};

/// A step of a connection (handshake, first message, a write) that takes this
/// long has failed. Sessions are kept alive by [`Keepalive`] instead.
pub const IDLE_TIMEOUT: Duration = Duration::from_secs(30);
/// How long pairing mode lasts when turned on over D-Bus if no device pairs.
pub const PAIRING_WINDOW: Duration = Duration::from_secs(120);
/// Pairing waits on two humans.
const PAIRING_TIMEOUT: Duration = Duration::from_secs(120);
/// Outgoing messages queued per session before `send_to` waits.
const SEND_QUEUE: usize = 64;
/// Connections not yet known to come from a paired device. Each may hold a
/// 1 MiB frame, so this bounds what a stranger on the network can cost.
const UNTRUSTED: usize = 64;
/// Longest peer-supplied device name kept, in characters.
const NAME_MAX: usize = 64;

/// When a session is quiet. A phone pings every `client::PING_INTERVAL` while
/// it is awake, but with the screen off its CPU sleeps and its timers stop
/// (issue #78). A packet from here wakes it, so the daemon pings too.
#[derive(Clone, Copy)]
pub struct Keepalive {
    /// Ping a peer silent for this long, and again after as long.
    pub ping: Duration,
    /// A peer silent for this long is gone.
    pub gone: Duration,
}

impl Default for Keepalive {
    fn default() -> Self {
        Self {
            ping: Duration::from_secs(20),
            gone: Duration::from_secs(90),
        }
    }
}

/// Asks the local user whether the pairing code matches.
/// What a phone answered a request with: the message, or its Error's reason.
type Answer = Result<v1::Envelope, String>;

pub type Approver = Arc<dyn Fn(Prompt) -> Pin<Box<dyn Future<Output = bool> + Send>> + Send + Sync>;

/// Something the D-Bus API (or a test) may want to tell its clients about.
/// A feature whose state changes on its own adds a variant here.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Event {
    /// A device connected, disconnected, paired or was unpaired.
    DevicesChanged,
    /// A device reported its battery (`Some`), or its reading was forgotten
    /// because its session ended (`None`).
    Battery(String, Option<battery::Reading>),
    /// The desktop clipboard was set from this device's `ClipboardText`.
    ClipboardReceived(String),
    /// A link from this device's `OpenUrl` was opened.
    LinkOpened(String),
    /// Pairing mode turned on or off.
    Pairing(bool),
    /// The device started (true) or stopped controlling the desktop with
    /// remote input (feature 3.8).
    RemoteInputActive(String, bool),
    /// The device's first agent task on its session started (true), or its
    /// last one ended or was forgotten (feature 4.7).
    AgentTaskActive(String, bool),
    /// The device's microphone started (true) or stopped being a microphone
    /// here (feature 5.2).
    MicrophoneActive(String, bool),
    /// The same for its camera (feature 5.1).
    CameraActive(String, bool),
    /// The same for its screen in a window here (feature 5.6).
    ScreenActive(String, bool),
    /// The device started (true) or stopped viewing this computer's screens
    /// (feature 7.7).
    ScreenViewActive(String, bool),
    /// This device left and the screen was locked (`presence`).
    PresenceLocked(String),
    /// A file from this device was placed in the download (or photo) folder
    /// (feature 7.5: the bar widget animates the arrival).
    FileReceived(String),
    /// Bytes of a file transfer moved so far, either direction, about four
    /// times a second per transfer and once at the end.
    TransferProgress {
        transfer_id: String,
        device_id: String,
        done: u64,
        total: u64,
    },
    /// A file transfer ended, either direction; `error` is empty when ok.
    TransferEnded {
        transfer_id: String,
        device_id: String,
        ok: bool,
        error: String,
    },
    /// A pairing request that pairing mode let in has ended: the device
    /// paired, or the code was rejected on either side, the request timed
    /// out or the device hung up.
    PairingEnded {
        device_id: String,
        name: String,
        paired: bool,
    },
}

#[derive(Default)]
struct PairingMode {
    on: bool,
    /// Ends when a device pairs (`Daemon::open_pairing`).
    once: bool,
    /// Bumped on every change, so a stale window timer does nothing.
    generation: u64,
}

/// A live connection to a paired device.
struct Session {
    name: String,
    outgoing: mpsc::Sender<v1::Envelope>,
    /// Dropping this ends the connection: a newer one replaced it, or the
    /// device was unpaired.
    _stop: oneshot::Sender<()>,
}

pub struct Daemon {
    pub identity: Identity,
    pub registry: Registry,
    pub name: String,
    pairing: Mutex<PairingMode>,
    /// Held by the one pairing request being answered.
    pairing_busy: tokio::sync::Mutex<()>,
    sessions: Mutex<HashMap<String, Session>>,
    /// Requests waiting for the phone's answer: message id → device, answer.
    waiting: Mutex<HashMap<String, (String, oneshot::Sender<Answer>)>>,
    events: broadcast::Sender<Event>,
    pub battery: battery::Readings,
    pub clipboard: clipboard::Clipboard,
    pub notifications: notifications::Notifications,
    pub files: files::Transfers,
    pub media: media::Media,
    pub input: input::RemoteInput,
    pub gestures: crate::gestures::Gestures,
    pub agents: agents::Agents,
    pub alerts: alerts::Alerts,
    pub computer: computer::Computer,
    pub tasks: tasks::Tasks,
    pub captures: capture::Captures,
    pub presence: presence::Presence,
    keepalive: Keepalive,
    pub theme: crate::theme::Theme,
    pub wallpaper: crate::wallpaper::Wallpapers,
    pub workspaces: workspaces::Workspaces,
    pub screens: crate::screens::ScreenView,
    /// Clipboard, lock state, browser and icon directory; a fake in tests.
    pub(crate) desktop: Arc<dyn clipboard::Desktop>,
}

impl Daemon {
    /// Pairing mode starts off. The desktop is the real Wayland one; see
    /// `with_desktop`.
    pub fn new(identity: Identity, registry: Registry, name: String) -> Self {
        Self {
            identity,
            registry,
            name,
            pairing: Mutex::default(),
            pairing_busy: tokio::sync::Mutex::default(),
            sessions: Mutex::default(),
            waiting: Mutex::default(),
            events: broadcast::channel(64).0,
            battery: battery::Readings::default(),
            clipboard: clipboard::Clipboard::default(),
            notifications: notifications::Notifications::default(),
            files: files::Transfers::default(),
            media: media::Media::default(),
            input: input::RemoteInput::default(),
            gestures: crate::gestures::Gestures::default(),
            agents: agents::Agents::default(),
            alerts: alerts::Alerts::default(),
            computer: computer::Computer::default(),
            tasks: tasks::Tasks::default(),
            captures: capture::Captures::default(),
            presence: presence::Presence::default(),
            keepalive: Keepalive::default(),
            theme: crate::theme::Theme::default(),
            wallpaper: crate::wallpaper::Wallpapers::default(),
            workspaces: workspaces::Workspaces::default(),
            screens: crate::screens::ScreenView::default(),
            desktop: Arc::new(clipboard::Wayland::from_env()),
        }
    }

    /// Replaces the desktop clipboard, lock state and browser (tests use a
    /// fake).
    pub fn with_desktop(mut self, desktop: Arc<dyn clipboard::Desktop>) -> Self {
        self.desktop = desktop;
        self
    }

    /// Reads agent usage records from `dir` every `poll` instead of
    /// Omarchy's directory every `agents::POLL` (tests).
    pub fn with_agents(mut self, dir: PathBuf, poll: Duration) -> Self {
        (self.agents.dir, self.agents.poll) = (dir, poll);
        self
    }

    /// Watches `sources` for agent alerts instead of the real Herdr, with
    /// `settle` in place of `alerts::SETTLE` (tests).
    pub fn with_alerts(
        mut self,
        sources: Vec<Arc<dyn alerts::AgentSource>>,
        settle: Duration,
    ) -> Self {
        (self.alerts.sources, self.alerts.settle) = (sources, settle);
        self
    }

    /// Reads the power supplies in `dir` every `poll` (tests).
    pub fn with_computer(mut self, dir: PathBuf, poll: Duration) -> Self {
        (self.computer.dir, self.computer.poll) = (dir, poll);
        self
    }

    /// Reads the theme from `dir` (in place of Omarchy's `current`) every
    /// `poll` (tests).
    pub fn with_theme(mut self, dir: PathBuf, poll: Duration) -> Self {
        self.theme = crate::theme::Theme::new(dir, poll);
        self
    }

    /// Reads gesture bindings from `file` in place of
    /// `$XDG_CONFIG_HOME/omnilink/gestures.conf` (tests).
    pub fn with_gestures(mut self, file: PathBuf) -> Self {
        self.gestures = crate::gestures::Gestures::new(file);
        self
    }

    /// Replaces how long a device may be gone before the presence lock
    /// (`presence::GRACE`); tests shorten it.
    pub fn with_presence_grace(mut self, grace: Duration) -> Self {
        self.presence.grace = grace;
        self
    }

    /// Replaces when quiet sessions are pinged and dropped (tests).
    pub fn with_keepalive(mut self, keepalive: Keepalive) -> Self {
        self.keepalive = keepalive;
        self
    }

    pub fn info(&self) -> v1::DeviceInfo {
        device_info(&self.identity.device_id, &self.name)
    }

    /// Whether pairing requests are answered. Off, they are declined.
    pub fn pairing(&self) -> bool {
        self.pairing.lock().unwrap().on
    }

    /// Pairing mode on until turned off (`--pair`, tests), or off.
    pub fn set_pairing(&self, enabled: bool) {
        if enabled {
            self.start_pairing(false);
        } else {
            self.end_pairing(|_| true);
        }
    }

    /// Pairing mode for one device (D-Bus `SetPairing`): on until a device
    /// pairs or `window` passes, whichever comes first.
    pub fn open_pairing(self: &Arc<Self>, window: Duration) {
        let generation = self.start_pairing(true);
        let daemon = Arc::downgrade(self);
        tokio::spawn(async move {
            tokio::time::sleep(window).await;
            if let Some(daemon) = daemon.upgrade() {
                daemon.end_pairing(|mode| mode.generation == generation);
            }
        });
    }

    fn start_pairing(&self, once: bool) -> u64 {
        let mut mode = self.pairing.lock().unwrap();
        let was_on = mode.on;
        mode.on = true;
        mode.once = once;
        mode.generation += 1;
        let generation = mode.generation;
        drop(mode);
        if !was_on {
            self.emit(Event::Pairing(true));
        }
        generation
    }

    /// Turns pairing mode off if it is on and `ends` says so.
    fn end_pairing(&self, ends: impl FnOnce(&PairingMode) -> bool) {
        let mut mode = self.pairing.lock().unwrap();
        if !mode.on || !ends(&mode) {
            return;
        }
        mode.on = false;
        mode.once = false;
        mode.generation += 1;
        drop(mode);
        self.emit(Event::Pairing(false));
    }

    pub fn subscribe(&self) -> broadcast::Receiver<Event> {
        self.events.subscribe()
    }

    pub(crate) fn emit(&self, event: Event) {
        // No subscriber is fine.
        let _ = self.events.send(event);
    }

    /// Connected devices: device id → the name it sent in `Hello`.
    pub fn connected(&self) -> BTreeMap<String, String> {
        let sessions = self.sessions.lock().unwrap();
        sessions
            .iter()
            .map(|(id, session)| (id.clone(), session.name.clone()))
            .collect()
    }

    /// Queues `message` for a connected device. Fails if it is not connected.
    // ponytail: fire-and-forget, no Ack or retry. Add both when a feature
    // needs delivery guarantees (the envelope already has request_id for it).
    pub async fn send_to<M: Message + Name>(&self, device_id: &str, message: &M) -> Result<()> {
        self.reply_to(device_id, "", message).await
    }

    /// `send_to` for an answer to the message with id `request_id`.
    pub async fn reply_to<M: Message + Name>(
        &self,
        device_id: &str,
        request_id: &str,
        message: &M,
    ) -> Result<()> {
        let envelope = wire::pack(&self.identity.device_id, request_id, message);
        self.queue(device_id, envelope).await
    }

    /// Queues an envelope already packed (its message id known).
    pub(crate) async fn queue(&self, device_id: &str, envelope: v1::Envelope) -> Result<()> {
        let outgoing = self
            .sessions
            .lock()
            .unwrap()
            .get(device_id)
            .map(|session| session.outgoing.clone())
            .context("device is not connected")?;
        outgoing
            .send(envelope)
            .await
            .ok()
            .context("connection closed")
    }

    /// Sends `envelope` to `device` and waits up to `wait` for the message
    /// answering it (passed to [`Daemon::answered`] by `dispatch`); the
    /// phone's Error is a refusal. Used by replies, SMS and photo pages.
    pub(crate) async fn request(
        &self,
        device: &str,
        envelope: v1::Envelope,
        wait: Duration,
    ) -> Result<v1::Envelope> {
        let id = envelope.message_id.clone();
        let (sender, answer) = oneshot::channel();
        let entry = (device.to_string(), sender);
        self.waiting.lock().unwrap().insert(id.clone(), entry);
        let answer = async {
            let queued = self.queue(device, envelope).await;
            queued.context("The phone is not connected.")?;
            let answer = answer.await.context("The phone disconnected.")?;
            answer.map_err(|reason| anyhow::anyhow!("The phone refused it: {reason}"))
        };
        let answer = timeout(wait, answer).await;
        self.waiting.lock().unwrap().remove(&id);
        answer.context("The phone did not answer.")?
    }

    /// The device's answer to a [`Daemon::request`] with id `request_id`.
    /// False if it answers no request of ours.
    fn answered(&self, device: &str, request_id: &str, answer: Answer) -> bool {
        let mut waiting = self.waiting.lock().unwrap();
        if waiting
            .get(request_id)
            .is_none_or(|(asked, _)| asked != device)
        {
            return false;
        }
        if let Some((_, sender)) = waiting.remove(request_id) {
            let _ = sender.send(answer);
        }
        true
    }

    /// Revokes a paired device, telling it so if it is connected. Returns
    /// whether it was paired.
    pub fn unpair(&self, device_id: &str) -> Result<bool> {
        let removed = self.registry.revoke(device_id)?;
        let session = self.sessions.lock().unwrap().remove(device_id);
        if let Some(session) = session {
            let revoke = wire::pack(&self.identity.device_id, "", &v1::Revoke {});
            // Queued before the session is dropped, so it goes out before the
            // connection closes. A full queue means the peer is stuck; it
            // learns on its next connection instead.
            let _ = session.outgoing.try_send(revoke);
        }
        if removed {
            self.emit(Event::DevicesChanged);
        }
        battery::forget(self, device_id);
        clipboard::forget(self, device_id);
        notifications::forget(self, device_id);
        // Its requests end now ("The phone disconnected."), not at their timeout.
        self.waiting
            .lock()
            .unwrap()
            .retain(|_, (asked, _)| asked != device_id);
        files::forget(self, device_id);
        media::forget(self, device_id);
        input::forget(self, device_id);
        agents::forget(self, device_id);
        alerts::forget(self, device_id);
        computer::forget(self, device_id);
        tasks::forget(self, device_id);
        workspaces::forget(self, device_id);
        crate::screens::forget(self, device_id);
        crate::wallpaper::forget(self, device_id);
        presence::forget(self, device_id);
        Ok(removed)
    }

    /// Records a new session, ending any older one from the same device.
    fn register(
        &self,
        device_id: &str,
        name: &str,
        outgoing: mpsc::Sender<v1::Envelope>,
    ) -> oneshot::Receiver<()> {
        let (stop, stopped) = oneshot::channel();
        // Clipboard sync, media control and agent usage are per session: off
        // until this one turns them on.
        clipboard::forget(self, device_id);
        media::restart(self, device_id);
        agents::forget(self, device_id);
        alerts::away(self, device_id);
        computer::forget(self, device_id);
        tasks::restart(self, device_id);
        workspaces::forget(self, device_id);
        crate::wallpaper::forget(self, device_id);
        let session = Session {
            name: name.into(),
            outgoing,
            _stop: stop,
        };
        let older = self
            .sessions
            .lock()
            .unwrap()
            .insert(device_id.into(), session);
        if older.is_some() {
            info!(peer = %device_id, "newer connection replaces the older one");
        }
        // After the insert: `presence::left` for an older session ending
        // meanwhile sees this one, or is cancelled by this call.
        presence::connected(self, device_id);
        self.emit(Event::DevicesChanged);
        stopped
    }

    /// Forgets a session unless a newer one already took its place.
    fn unregister(self: &Arc<Self>, device_id: &str, outgoing: &mpsc::Sender<v1::Envelope>) {
        let mut sessions = self.sessions.lock().unwrap();
        let ours = sessions
            .get(device_id)
            .is_some_and(|session| session.outgoing.same_channel(outgoing));
        if ours {
            sessions.remove(device_id);
        }
        // Also when `unpair` removed the session while a reading was in flight.
        let gone = !sessions.contains_key(device_id);
        drop(sessions);
        if ours {
            self.emit(Event::DevicesChanged);
        }
        if gone {
            battery::forget(self, device_id);
            clipboard::forget(self, device_id);
            notifications::forget(self, device_id);
            // Its requests end now ("The phone disconnected."), not at their timeout.
            self.waiting
                .lock()
                .unwrap()
                .retain(|_, (asked, _)| asked != device_id);
            media::forget(self, device_id);
            input::forget(self, device_id);
            agents::forget(self, device_id);
            alerts::away(self, device_id);
            computer::forget(self, device_id);
            tasks::forget(self, device_id);
            workspaces::forget(self, device_id);
            crate::screens::forget(self, device_id);
            crate::wallpaper::forget(self, device_id);
            presence::left(self, device_id);
        }
    }
}

/// Accepts connections until the task is dropped. Pairing requests are
/// answered through `approver` while `Daemon::pairing` is on.
pub async fn serve(daemon: Arc<Daemon>, listener: TcpListener, approver: Approver) -> Result<()> {
    let acceptor = TlsAcceptor::from(tls::server_config(&daemon.identity)?);
    let untrusted = Arc::new(Semaphore::new(UNTRUSTED));
    loop {
        // Out of file descriptors, say: wait, never stop listening.
        let (tcp, addr) = match listener.accept().await {
            Ok(accepted) => accepted,
            Err(error) => {
                warn!("accept failed: {error}");
                tokio::time::sleep(Duration::from_millis(100)).await;
                continue;
            }
        };
        let Ok(permit) = untrusted.clone().try_acquire_owned() else {
            continue; // Dropping the socket refuses it.
        };
        let (daemon, acceptor, approver) = (daemon.clone(), acceptor.clone(), approver.clone());
        tokio::spawn(async move {
            match handle(&daemon, tcp, acceptor, approver, permit).await {
                Ok(()) => {}
                // The peer hanging up is the normal way a connection ends.
                Err(error) if is_hangup(&error) => info!(%addr, "peer disconnected: {error:#}"),
                Err(error) => warn!(%addr, "connection ended: {error:#}"),
            }
        });
    }
}

fn is_hangup(error: &anyhow::Error) -> bool {
    error
        .downcast_ref::<std::io::Error>()
        .is_some_and(|e| e.kind() == std::io::ErrorKind::UnexpectedEof)
}

async fn handle(
    daemon: &Arc<Daemon>,
    tcp: TcpStream,
    acceptor: TlsAcceptor,
    approver: Approver,
    permit: OwnedSemaphorePermit,
) -> Result<()> {
    tcp.set_nodelay(true)?;
    let mut stream = timeout(IDLE_TIMEOUT, acceptor.accept(tcp))
        .await?
        .context("TLS handshake")?;
    let peer_cert = stream
        .get_ref()
        .1
        .peer_certificates()
        .and_then(|certs| certs.first())
        .context("peer sent no certificate")?
        .to_vec();
    let peer_id = fingerprint(&peer_cert);
    let own = daemon.info();
    let own_id = own.device_id.as_str();

    let mut first = timeout(IDLE_TIMEOUT, wire::read(&mut stream)).await??;
    if let Err(error) = wire::check_version(&first) {
        let code = v1::ErrorCode::UnsupportedVersion;
        wire::send_error(
            &mut stream,
            own_id,
            &first.message_id,
            code,
            &error.to_string(),
        )
        .await?;
        return Err(error);
    }

    if first.message_type == v1::PairingRequest::full_name() {
        if !daemon.pairing() {
            let declined = v1::PairingResponse::default();
            wire::send(&mut stream, own_id, &first.message_id, &declined).await?;
            return Ok(());
        }
        // One request at a time: a second phone (or a flood) is declined.
        let Ok(_busy) = daemon.pairing_busy.try_lock() else {
            let declined = v1::PairingResponse::default();
            wire::send(&mut stream, own_id, &first.message_id, &declined).await?;
            return Ok(());
        };
        let mut request: v1::PairingRequest = wire::unpack(&first)?;
        if let Some(device) = &mut request.device {
            device.name = display_name(&device.name);
        }
        let name = request.device.clone().unwrap_or_default().name;
        let outcome = async {
            let pairing = pairing::respond(
                &mut stream,
                request,
                &own,
                &daemon.identity.cert_der,
                &peer_cert,
                |prompt| approver(prompt),
            );
            let peer = timeout(PAIRING_TIMEOUT, pairing).await??;
            if let Some(peer) = &peer {
                // Pairing mode may have ended (another phone, the time) meanwhile.
                ensure!(daemon.pairing(), "pairing mode ended");
                daemon.registry.trust(&peer_id, &peer.name)?;
            }
            anyhow::Ok(peer.is_some())
        }
        .await;
        let paired = matches!(outcome, Ok(true));
        if paired {
            info!(peer = %peer_id, %name, "paired");
            daemon.emit(Event::DevicesChanged);
        }
        // Before pairing mode ends, so `omnilinkd pair` learns why it ended.
        daemon.emit(Event::PairingEnded {
            device_id: peer_id.clone(),
            name,
            paired,
        });
        if paired {
            daemon.end_pairing(|mode| mode.once);
        }
        if !outcome? {
            info!(peer = %peer_id, "pairing rejected");
            return Ok(());
        }
        first = timeout(IDLE_TIMEOUT, wire::read(&mut stream)).await??;
    }

    // A data connection of a file transfer (`files`): raw bytes follow, so
    // anything wrong closes it without a word.
    if first.message_type == v1::TransferOpen::full_name() {
        if !daemon.registry.is_trusted(&peer_id) {
            warn!(peer = %peer_id, "data connection from an unpaired device; closed");
            return Ok(());
        }
        drop(permit);
        let open: v1::TransferOpen = wire::unpack(&first)?;
        files::serve(daemon, &peer_id, open, stream).await;
        return Ok(());
    }

    // A live capture from the phone (`capture`): raw media follows.
    if first.message_type == v1::StreamOpen::full_name() {
        if !daemon.registry.is_trusted(&peer_id) {
            warn!(peer = %peer_id, "stream from an unpaired device; closed");
            return Ok(());
        }
        drop(permit);
        let open: v1::StreamOpen = wire::unpack(&first)?;
        capture::serve(daemon, &peer_id, open, stream).await;
        return Ok(());
    }

    // Everything below is a device service: paired devices only.
    if !daemon.registry.is_trusted(&peer_id) {
        let code = v1::ErrorCode::Unauthorized;
        wire::send_error(&mut stream, own_id, &first.message_id, code, "not paired").await?;
        return Ok(());
    }

    drop(permit);
    let hello: v1::Hello = wire::unpack(&first)?;
    let mut peer = hello.device.unwrap_or_default();
    peer.name = display_name(&peer.name);
    ensure!(
        peer.device_id == peer_id,
        "device id does not match certificate"
    );
    // From here on, messages flow both ways: a writer task drains the
    // session's queue, which replies and `Daemon::send_to` both feed. The
    // Hello reply goes first, and the session is registered before it is
    // sent, so a peer that has its Hello can already be reached.
    let (outgoing, queue) = mpsc::channel(SEND_QUEUE);
    let reply = v1::Hello {
        device: Some(own.clone()),
    };
    outgoing
        .send(wire::pack(own_id, &first.message_id, &reply))
        .await?;
    // Right after the Hello, before anything `send_to` could queue.
    let remote_input = input::hello(daemon, &peer_id).await;
    outgoing.send(wire::pack(own_id, "", &remote_input)).await?;
    let agent_tasks = tasks::hello(daemon, &peer_id).await;
    outgoing.send(wire::pack(own_id, "", &agent_tasks)).await?;
    let theme = crate::theme::current(daemon);
    outgoing.send(wire::pack(own_id, "", &theme)).await?;
    let stop = daemon.register(&peer_id, &peer.name, outgoing.clone());
    info!(peer = %peer_id, name = %peer.name, "connected");
    let (mut reader, writer) = tokio::io::split(stream);
    let writer = tokio::spawn(write_queue(writer, queue));
    let result = session(daemon, &peer_id, &mut reader, &outgoing, stop).await;
    daemon.unregister(&peer_id, &outgoing);
    drop(outgoing);
    // Let queued messages (a final Revoke) go out before the connection closes.
    let _ = timeout(IDLE_TIMEOUT, writer).await;
    result
}

async fn write_queue(
    mut writer: WriteHalf<TlsStream<TcpStream>>,
    mut queue: mpsc::Receiver<v1::Envelope>,
) -> Result<()> {
    while let Some(envelope) = queue.recv().await {
        // A peer that stops reading must not stall every sender: ending the
        // writer closes the queue, and with it the session.
        timeout(IDLE_TIMEOUT, wire::write(&mut writer, &envelope))
            .await
            .context("peer stopped reading")??;
    }
    writer.shutdown().await?;
    Ok(())
}

/// A peer-chosen device name, safe to show and log: no control or direction
/// characters (which could disguise it), at most `NAME_MAX` characters.
pub fn display_name(name: &str) -> String {
    name.chars()
        .filter(|c| !c.is_control() && !crate::files::is_direction_mark(*c))
        .take(NAME_MAX)
        .collect::<String>()
        .trim()
        .to_string()
}

fn error(code: v1::ErrorCode, message: &str) -> v1::Error {
    v1::Error {
        code: code as i32,
        message: message.into(),
    }
}

/// Reads and answers messages until the peer goes away, is revoked, or the
/// session is stopped.
async fn session(
    daemon: &Arc<Daemon>,
    peer_id: &str,
    reader: &mut ReadHalf<TlsStream<TcpStream>>,
    outgoing: &mpsc::Sender<v1::Envelope>,
    mut stop: oneshot::Receiver<()>,
) -> Result<()> {
    let own_id = daemon.identity.device_id.as_str();
    loop {
        let envelope = {
            // One read for as long as the peer is quiet: starting it again
            // after a ping would lose a half-read frame.
            let read = timeout(daemon.keepalive.gone, wire::read(reader));
            tokio::pin!(read);
            loop {
                tokio::select! {
                    read = &mut read => break read.context("peer went silent")??,
                    // Cancelling a half-read frame is fine: the connection is ending.
                    _ = &mut stop => {
                        info!(peer = %peer_id, "session ended by the daemon");
                        return Ok(());
                    }
                    _ = tokio::time::sleep(daemon.keepalive.ping) => {
                        // A full queue is already traffic on its way.
                        let _ = outgoing.try_send(wire::pack(own_id, "", &v1::Ping {}));
                    }
                }
            }
        };
        let id = envelope.message_id.as_str();
        // Checked on every message so revocation cuts off a live connection.
        if !daemon.registry.is_trusted(peer_id) {
            outgoing
                .send(wire::pack(own_id, id, &v1::Revoke {}))
                .await?;
            info!(peer = %peer_id, "disconnected revoked device");
            return Ok(());
        }
        let kind = envelope.message_type.as_str();
        let answer = if kind == v1::Ping::full_name() {
            wire::pack(own_id, id, &v1::Pong {})
        } else if kind == v1::Pong::full_name() {
            continue; // To our Ping: having arrived was the answer.
        } else if kind == v1::Revoke::full_name() {
            daemon.unpair(peer_id)?;
            info!(peer = %peer_id, "peer revoked the pairing");
            return Ok(());
        } else {
            match dispatch(daemon, peer_id, &envelope).await {
                Ok(true) => continue,
                // An unknown message must not cost the peer its connection.
                Ok(false) => {
                    wire::pack(own_id, id, &error(v1::ErrorCode::UnsupportedMessage, kind))
                }
                Err(e) => wire::pack(
                    own_id,
                    id,
                    &error(v1::ErrorCode::Invalid, &format!("{e:#}")),
                ),
            }
        };
        outgoing.send(answer).await?;
    }
}

/// Feature messages from a connected, paired device. Each first-party
/// feature adds one arm like the battery's.
///
/// Returns false for a type no feature handles. A handler answers with
/// `daemon.send_to(peer_id, ..)`; an error is reported to the peer as
/// `Error{INVALID}` and the connection stays open.
async fn dispatch(daemon: &Arc<Daemon>, peer_id: &str, envelope: &v1::Envelope) -> Result<bool> {
    let kind = envelope.message_type.as_str();
    if kind == v1::BatteryStatus::full_name() {
        battery::received(daemon, peer_id, wire::unpack(envelope)?)?;
        return Ok(true);
    }
    if kind == v1::ClipboardSync::full_name() {
        clipboard::sync(daemon, peer_id, wire::unpack(envelope)?);
        return Ok(true);
    }
    if kind == v1::ClipboardText::full_name() {
        clipboard::received(daemon, peer_id, wire::unpack(envelope)?).await?;
        return Ok(true);
    }
    if kind == v1::OpenUrl::full_name() {
        link::received(daemon, peer_id, wire::unpack(envelope)?).await?;
        return Ok(true);
    }
    if kind == v1::PhoneNotification::full_name() {
        notifications::received(daemon, peer_id, wire::unpack(envelope)?).await?;
        return Ok(true);
    }
    if kind == v1::NotificationDismissed::full_name() {
        notifications::dismissed(daemon, peer_id, wire::unpack(envelope)?).await?;
        return Ok(true);
    }
    if kind == v1::PhotoList::full_name() {
        // One that comes too late is ignored.
        daemon.answered(peer_id, &envelope.request_id, Ok(envelope.clone()));
        return Ok(true);
    }
    if kind == v1::NotificationReplied::full_name() || kind == v1::SmsSent::full_name() {
        daemon.answered(peer_id, &envelope.request_id, Ok(envelope.clone()));
        return Ok(true);
    }
    if kind == v1::FileOffer::full_name() {
        let offer = wire::unpack(envelope)?;
        files::offered(daemon, peer_id, &envelope.message_id, offer).await?;
        return Ok(true);
    }
    if kind == v1::FileResponse::full_name() {
        files::answered(daemon, peer_id, wire::unpack(envelope)?)?;
        return Ok(true);
    }
    if kind == v1::FileDone::full_name() {
        files::done(daemon, peer_id, wire::unpack(envelope)?)?;
        return Ok(true);
    }
    if kind == v1::FileCancel::full_name() {
        files::cancelled(daemon, peer_id, wire::unpack(envelope)?)?;
        return Ok(true);
    }
    if kind == v1::MediaControl::full_name() {
        media::control(daemon, peer_id, wire::unpack(envelope)?).await;
        return Ok(true);
    }
    if kind == v1::MediaCommand::full_name() {
        media::command(daemon, peer_id, wire::unpack(envelope)?)?;
        return Ok(true);
    }
    if kind == v1::RemoteInput::full_name() {
        input::received(daemon, peer_id, wire::unpack(envelope)?)?;
        return Ok(true);
    }
    if kind == v1::WorkspaceMapWatch::full_name() {
        workspaces::watch(daemon, peer_id, wire::unpack(envelope)?);
        return Ok(true);
    }
    if kind == v1::WorkspaceCommand::full_name() {
        workspaces::command(daemon, peer_id, wire::unpack(envelope)?).await?;
        return Ok(true);
    }
    if kind == v1::ScreensRequest::full_name() {
        let request = wire::unpack(envelope)?;
        crate::screens::requested(daemon, peer_id, &envelope.message_id, request)?;
        return Ok(true);
    }
    if kind == v1::CallState::full_name() {
        media::call_state(daemon, peer_id, wire::unpack(envelope)?);
        return Ok(true);
    }
    if kind == v1::StartAgentTask::full_name() {
        let start = wire::unpack(envelope)?;
        tasks::start(daemon, peer_id, &envelope.message_id, start).await?;
        return Ok(true);
    }
    if kind == v1::AgentUsageSync::full_name() {
        agents::sync(daemon, peer_id, wire::unpack(envelope)?).await;
        return Ok(true);
    }
    if kind == v1::AgentAlertsSync::full_name() {
        alerts::sync(daemon, peer_id, wire::unpack(envelope)?).await;
        return Ok(true);
    }
    if kind == v1::WallpaperSync::full_name() {
        crate::wallpaper::sync(daemon, peer_id, wire::unpack(envelope)?).await;
        return Ok(true);
    }
    if kind == v1::WallpaperRequest::full_name() {
        crate::wallpaper::requested(daemon, peer_id, wire::unpack(envelope)?).await?;
        return Ok(true);
    }
    if kind == v1::ComputerStatusSync::full_name() {
        computer::sync(daemon, peer_id, wire::unpack(envelope)?).await;
        return Ok(true);
    }
    // Never answered, or two peers could trade Errors forever.
    if kind == v1::Error::full_name() {
        let reason = wire::unpack::<v1::Error>(envelope).map(|error| error.message);
        let reason = reason.unwrap_or_default();
        if !daemon.answered(peer_id, &envelope.request_id, Err(reason)) {
            files::error(daemon, peer_id, envelope);
        }
        return Ok(true);
    }
    Ok(false)
}
