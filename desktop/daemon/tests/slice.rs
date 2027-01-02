//! The Phase 1 vertical slice end to end over loopback TLS:
//! pair, open a session, exchange a message, reconnect, revoke.
//! Then sessions carrying messages both ways, and the D-Bus API.

mod fake_herdr;

use fake_herdr::FakeHerdr;
use olp::v1;
use omnilinkd::{
    battery::Reading,
    client::Connection,
    clipboard::{self, Desktop},
    gestures::Action,
    herdr::Herdr,
    identity::{Identity, hex},
    input::Input,
    pairing::Prompt,
    presence,
    registry::Registry,
    server::{self, Approver, Daemon, Event},
    wire,
};
use std::{
    net::SocketAddr,
    path::PathBuf,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{net::TcpListener, time::timeout};
use zbus::object_server::SignalEmitter;

fn temp_dir() -> PathBuf {
    let dir = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join(hex(&wire::random::<8>()));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

/// Records the code it was shown and answers `accept`.
fn approver(seen: Arc<Mutex<Vec<String>>>, accept: bool) -> Approver {
    Arc::new(move |prompt: Prompt| {
        seen.lock().unwrap().push(prompt.code);
        Box::pin(async move { accept })
    })
}

/// Stands in for the desktop clipboard, lock screen, browser and folders.
/// Its download and screenshot folders are fresh scratch directories.
struct FakeDesktop {
    clipboard: Mutex<Vec<String>>,
    locked: std::sync::atomic::AtomicBool,
    /// URLs and paths opened.
    opened: Mutex<Vec<String>>,
    /// lock_screen calls.
    screen_locks: std::sync::atomic::AtomicUsize,
    icons: Option<PathBuf>,
    downloads: PathBuf,
    screenshots: PathBuf,
    /// Remote input injected, in order.
    inputs: Mutex<Vec<Input>>,
    no_input: std::sync::atomic::AtomicBool,
    /// Prompts the agent was started with, in order.
    prompts: Mutex<Vec<String>>,
    /// The input of each agent still running (`cat`, which ends when it
    /// closes).
    agents: Mutex<Vec<tokio::process::ChildStdin>>,
    /// The agent fails at once (`false`).
    agent_fails: std::sync::atomic::AtomicBool,
    /// The user at the desktop chooses Reject for agent tasks.
    rejects_tasks: std::sync::atomic::AtomicBool,
    /// Feature 4.14: a reply agent offering "claude" and "gpt", which
    /// prints "<agent>|<prompt>".
    replies: std::sync::atomic::AtomicBool,
    /// (agent, prompt) of each reply agent started, in order.
    reply_prompts: Mutex<Vec<(String, String)>>,
    /// How often its AI choices were asked for, and how long that takes.
    listed: std::sync::atomic::AtomicUsize,
    listing_takes: Mutex<Duration>,
    /// It starts an agent app that never ends, and prints that one's pid.
    reply_hangs: std::sync::atomic::AtomicBool,
    /// The body of each Run or Reject question, in order.
    questions: Mutex<Vec<String>>,
    /// The image the desktop clipboard holds (2.2 images), if any.
    image: Mutex<Option<Vec<u8>>>,
    /// Images put on the clipboard, as (type, content).
    images_set: Mutex<Vec<(String, Vec<u8>)>>,
    no_agent: std::sync::atomic::AtomicBool,
    /// What the user types when asked; None cancels.
    typed: Mutex<Option<String>>,
    no_ask: std::sync::atomic::AtomicBool,
    /// Questions asked, in order.
    asked: Mutex<Vec<String>>,
    /// Virtual microphones made ("name|label|rate|channels"), and what the
    /// latest one receives.
    microphones: Mutex<Vec<String>>,
    microphone: Mutex<Option<tokio::net::unix::pipe::Receiver>>,
    /// What the virtual camera is fed, and the rotations asked for.
    camera: Mutex<Option<tokio::io::DuplexStream>>,
    rotations: Mutex<Vec<u32>>,
    /// Screen windows opened (their titles), and what the latest one shows.
    screens: Mutex<Vec<String>>,
    screen: Mutex<Option<tokio::io::DuplexStream>>,
    /// The workspace map (None: unsupported), how to say it changed, and
    /// the commands run.
    workspaces: Mutex<Option<v1::WorkspaceMap>>,
    workspaces_changed: Mutex<Option<tokio::sync::mpsc::Sender<()>>>,
    workspace_commands: Mutex<Vec<omnilinkd::workspaces::Command>>,
    /// Where photo themes are received; None: no themes here.
    theme_dir: Option<PathBuf>,
    /// Photo themes applied: (colors.toml, the photo's bytes).
    themes: Mutex<Vec<(String, Vec<u8>)>>,
    /// Applying a photo theme fails with this.
    theme_error: Mutex<Option<String>>,
    /// The gesture config (a scratch file), whether gestures can do
    /// anything here, and the actions done, in order.
    gesture_file: PathBuf,
    can_gestures: std::sync::atomic::AtomicBool,
    gestures: Mutex<Vec<Action>>,
}

impl Default for FakeDesktop {
    fn default() -> Self {
        let dir = temp_dir();
        Self {
            clipboard: Mutex::default(),
            locked: Default::default(),
            opened: Mutex::default(),
            screen_locks: Default::default(),
            icons: None,
            downloads: dir.join("Downloads"),
            screenshots: dir.join("Screenshots"),
            inputs: Mutex::default(),
            no_input: Default::default(),
            prompts: Mutex::default(),
            agents: Mutex::default(),
            agent_fails: Default::default(),
            rejects_tasks: Default::default(),
            replies: Default::default(),
            reply_prompts: Default::default(),
            listed: Default::default(),
            listing_takes: Mutex::default(),
            reply_hangs: Default::default(),
            questions: Mutex::default(),
            image: Default::default(),
            images_set: Default::default(),
            no_agent: Default::default(),
            typed: Mutex::default(),
            no_ask: Default::default(),
            asked: Mutex::default(),
            microphones: Mutex::default(),
            microphone: Mutex::default(),
            camera: Mutex::default(),
            screens: Mutex::default(),
            screen: Mutex::default(),
            rotations: Mutex::default(),
            workspaces: Mutex::default(),
            workspaces_changed: Mutex::default(),
            workspace_commands: Mutex::default(),
            theme_dir: Some(dir.join("theme")),
            themes: Mutex::default(),
            theme_error: Mutex::default(),
            gesture_file: dir.join("gestures.conf"),
            can_gestures: Default::default(),
            gestures: Mutex::default(),
        }
    }
}

impl FakeDesktop {
    fn set(&self) -> Vec<String> {
        self.clipboard.lock().unwrap().clone()
    }

    fn opened(&self) -> Vec<String> {
        self.opened.lock().unwrap().clone()
    }

    /// The remote input injected so far, taken.
    fn inputs(&self) -> Vec<Input> {
        std::mem::take(&mut *self.inputs.lock().unwrap())
    }

    fn prompts(&self) -> Vec<String> {
        self.prompts.lock().unwrap().clone()
    }

    /// Closes every running agent's window: they exit with status 0.
    fn end_agents(&self) {
        self.agents.lock().unwrap().clear();
    }

    /// Replaces the workspace map and says it changed.
    fn set_workspaces(&self, map: Option<v1::WorkspaceMap>) {
        *self.workspaces.lock().unwrap() = map;
        if let Some(changed) = &*self.workspaces_changed.lock().unwrap() {
            let _ = changed.try_send(());
        }
    }

    fn workspace_commands(&self) -> Vec<omnilinkd::workspaces::Command> {
        std::mem::take(&mut *self.workspace_commands.lock().unwrap())
    }

    fn lock(&self, locked: bool) {
        self.locked
            .store(locked, std::sync::atomic::Ordering::Relaxed);
    }
}

type Pending<'a, T> = std::pin::Pin<Box<dyn std::future::Future<Output = T> + Send + 'a>>;

impl Desktop for FakeDesktop {
    fn set_clipboard<'a>(&'a self, text: &'a str) -> Pending<'a, anyhow::Result<()>> {
        self.clipboard.lock().unwrap().push(text.into());
        Box::pin(async { Ok(()) })
    }

    fn clipboard_image<'a>(&'a self, _mime: &'a str) -> Pending<'a, anyhow::Result<Vec<u8>>> {
        let image = self.image.lock().unwrap().clone();
        Box::pin(async move { image.ok_or_else(|| anyhow::anyhow!("no image")) })
    }

    fn set_clipboard_image<'a>(
        &'a self,
        mime: &'a str,
        path: &'a std::path::Path,
    ) -> Pending<'a, anyhow::Result<()>> {
        let data = std::fs::read(path).unwrap();
        self.images_set.lock().unwrap().push((mime.into(), data));
        Box::pin(async { Ok(()) })
    }

    fn clipboard_dir(&self) -> PathBuf {
        self.downloads.join("clipboard")
    }

    fn locked(&self) -> Pending<'_, bool> {
        let locked = self.locked.load(std::sync::atomic::Ordering::Relaxed);
        Box::pin(async move { locked })
    }

    fn open_url<'a>(&'a self, url: &'a str) -> Pending<'a, anyhow::Result<()>> {
        self.opened.lock().unwrap().push(url.into());
        Box::pin(async { Ok(()) })
    }

    fn lock_screen(&self) -> Pending<'_, anyhow::Result<()>> {
        self.screen_locks
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        Box::pin(async { Ok(()) })
    }

    fn icon_dir(&self) -> Option<PathBuf> {
        self.icons.clone()
    }

    fn open_path<'a>(&'a self, path: &'a std::path::Path) -> Pending<'a, anyhow::Result<()>> {
        let path = path.to_string_lossy().into_owned();
        self.opened.lock().unwrap().push(path);
        Box::pin(async { Ok(()) })
    }

    fn open_received<'a>(&'a self, path: &'a std::path::Path) -> Pending<'a, anyhow::Result<()>> {
        let path = format!("asked: {}", path.display());
        self.opened.lock().unwrap().push(path);
        Box::pin(async { Ok(()) })
    }

    fn download_dir(&self) -> PathBuf {
        self.downloads.clone()
    }

    fn screenshot_dir(&self) -> PathBuf {
        self.screenshots.clone()
    }

    fn photo_dir(&self) -> PathBuf {
        self.downloads.with_file_name("Photos")
    }

    fn photo_theme_dir(&self) -> Option<PathBuf> {
        self.theme_dir.clone()
    }

    fn apply_photo_theme<'a>(
        &'a self,
        colors: &'a str,
        photo: &'a std::path::Path,
    ) -> Pending<'a, anyhow::Result<()>> {
        let photo = std::fs::read(photo).unwrap();
        self.themes.lock().unwrap().push((colors.into(), photo));
        let error = self.theme_error.lock().unwrap().clone();
        Box::pin(async move {
            match error {
                Some(error) => anyhow::bail!(error),
                None => Ok(()),
            }
        })
    }

    fn can_ask(&self) -> bool {
        !self.no_ask.load(std::sync::atomic::Ordering::Relaxed)
    }

    fn ask<'a>(&'a self, question: &'a str) -> Pending<'a, anyhow::Result<Option<String>>> {
        self.asked.lock().unwrap().push(question.into());
        let typed = self.typed.lock().unwrap().clone();
        Box::pin(async move { Ok(typed) })
    }

    fn input_supported(&self) -> Pending<'_, bool> {
        let no = self.no_input.load(std::sync::atomic::Ordering::Relaxed);
        Box::pin(async move { !no })
    }

    fn input(&self, input: Input) -> anyhow::Result<()> {
        self.inputs.lock().unwrap().push(input);
        Ok(())
    }

    fn agent_supported(&self) -> Pending<'_, bool> {
        let no = self.no_agent.load(std::sync::atomic::Ordering::Relaxed);
        Box::pin(async move { !no })
    }

    fn microphone<'a>(
        &'a self,
        name: &'a str,
        label: &'a str,
        rate: u32,
        channels: u32,
    ) -> Pending<'a, anyhow::Result<omnilinkd::capture::Source>> {
        let made = format!("{name}|{label}|{rate}|{channels}");
        self.microphones.lock().unwrap().push(made);
        // A real pipe, as on the desktop: full means a write waits, all or nothing.
        let (writer, reader) = tokio::net::unix::pipe::pipe().unwrap();
        *self.microphone.lock().unwrap() = Some(reader);
        let source = omnilinkd::capture::Source::new(Box::new(writer), Box::new(|| {}));
        Box::pin(async move { Ok(source) })
    }

    fn camera(&self, rotation: u32) -> Pending<'_, anyhow::Result<omnilinkd::capture::Source>> {
        self.rotations.lock().unwrap().push(rotation);
        let (writer, reader) = tokio::io::duplex(1 << 16);
        *self.camera.lock().unwrap() = Some(reader);
        let source = omnilinkd::capture::Source::new(Box::new(writer), Box::new(|| {}));
        Box::pin(async move { Ok(source) })
    }

    fn screen<'a>(
        &'a self,
        title: &'a str,
    ) -> Pending<'a, anyhow::Result<omnilinkd::capture::Source>> {
        self.screens.lock().unwrap().push(title.into());
        let (writer, reader) = tokio::io::duplex(1 << 16);
        *self.screen.lock().unwrap() = Some(reader);
        let source = omnilinkd::capture::Source::new(Box::new(writer), Box::new(|| {}));
        Box::pin(async move { Ok(source) })
    }

    fn can_gesture(&self, _action: &Action) -> bool {
        self.can_gestures.load(std::sync::atomic::Ordering::Relaxed)
    }

    fn gesture<'a>(&'a self, action: &'a Action) -> Pending<'a, anyhow::Result<()>> {
        self.gestures.lock().unwrap().push(action.clone());
        Box::pin(async { Ok(()) })
    }

    fn confirm<'a>(&'a self, _summary: &'a str, body: &'a str) -> Pending<'a, bool> {
        self.questions.lock().unwrap().push(body.into());
        let run = !self
            .rejects_tasks
            .load(std::sync::atomic::Ordering::Relaxed);
        Box::pin(async move { run })
    }

    fn workspaces(&self) -> Pending<'_, anyhow::Result<Option<v1::WorkspaceMap>>> {
        let map = self.workspaces.lock().unwrap().clone();
        Box::pin(async move { Ok(map) })
    }

    fn watch_workspaces(&self) -> Option<tokio::sync::mpsc::Receiver<()>> {
        let (changed, changes) = tokio::sync::mpsc::channel(1);
        *self.workspaces_changed.lock().unwrap() = Some(changed);
        Some(changes)
    }

    fn workspace_command<'a>(
        &'a self,
        command: &'a omnilinkd::workspaces::Command,
    ) -> Pending<'a, anyhow::Result<()>> {
        self.workspace_commands
            .lock()
            .unwrap()
            .push(command.clone());
        Box::pin(async { Ok(()) })
    }

    fn reply_supported(&self) -> Pending<'_, bool> {
        let on = self.replies.load(std::sync::atomic::Ordering::Relaxed);
        Box::pin(async move { on })
    }

    fn reply_agents(&self) -> Pending<'_, Vec<String>> {
        self.listed
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let takes = *self.listing_takes.lock().unwrap();
        Box::pin(async move {
            tokio::time::sleep(takes).await;
            omnilinkd::tasks::agent_names("claude\ngpt\n")
        })
    }

    fn start_reply_agent(
        &self,
        prompt: &str,
        agent: &str,
    ) -> anyhow::Result<tokio::process::Child> {
        use std::process::Stdio;
        let agent = if agent.is_empty() { "claude" } else { agent };
        self.reply_prompts
            .lock()
            .unwrap()
            .push((agent.into(), prompt.into()));
        if self.reply_hangs.load(std::sync::atomic::Ordering::Relaxed) {
            return Ok(tokio::process::Command::new("sh")
                .args(["-c", "sleep 300 & echo $!; wait"])
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .process_group(0)
                .kill_on_drop(true)
                .spawn()?);
        }
        Ok(tokio::process::Command::new("printf")
            .args(["%s|%s", agent, prompt])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .spawn()?)
    }

    fn start_agent(&self, prompt: &str) -> anyhow::Result<tokio::process::Child> {
        use std::process::Stdio;
        self.prompts.lock().unwrap().push(prompt.into());
        if self.agent_fails.load(std::sync::atomic::Ordering::Relaxed) {
            return Ok(tokio::process::Command::new("false").spawn()?);
        }
        let mut agent = tokio::process::Command::new("cat")
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .spawn()?;
        let input = agent.stdin.take().unwrap();
        self.agents.lock().unwrap().push(input);
        Ok(agent)
    }
}

/// Starts a daemon; `None` means pairing mode is off.
async fn start(approver: Option<Approver>) -> (Arc<Daemon>, SocketAddr) {
    start_with(approver, Arc::new(FakeDesktop::default()), presence::GRACE).await
}

async fn start_with(
    approver: Option<Approver>,
    desktop: Arc<FakeDesktop>,
    grace: Duration,
) -> (Arc<Daemon>, SocketAddr) {
    let dir = temp_dir();
    let daemon = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_gestures(desktop.gesture_file.clone())
        .with_desktop(desktop)
        .with_presence_grace(grace),
    );
    daemon.set_pairing(approver.is_some());
    let approver = approver.unwrap_or_else(|| self::approver(Arc::default(), false));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(server::serve(daemon.clone(), listener, approver));
    (daemon, addr)
}

fn phone() -> (Identity, Registry) {
    let dir = temp_dir();
    (
        Identity::load_or_create(&dir).unwrap(),
        Registry::new(dir.join("devices.json")),
    )
}

#[tokio::test]
async fn pair_connect_reconnect_revoke() {
    let desktop_codes = Arc::new(Mutex::new(Vec::new()));
    let (desktop, addr) = start(Some(approver(desktop_codes.clone(), true))).await;
    let (identity, registry) = phone();

    // Pair. Both sides must show the same code.
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    assert_eq!(conn.peer_id, desktop.identity.device_id);
    let phone_codes = Arc::new(Mutex::new(Vec::new()));
    let shown = phone_codes.clone();
    let paired = conn
        .pair(&registry, |prompt| async move {
            shown.lock().unwrap().push(prompt.code);
            true
        })
        .await
        .unwrap();
    assert!(paired);
    assert_eq!(*phone_codes.lock().unwrap(), *desktop_codes.lock().unwrap());
    assert_eq!(phone_codes.lock().unwrap()[0].len(), 6);
    assert!(registry.is_trusted(&desktop.identity.device_id));
    assert!(desktop.registry.is_trusted(&identity.device_id));

    // Session and test message on the connection that paired.
    assert_eq!(conn.open_session(&registry).await.unwrap().name, "desktop");
    conn.ping(&registry).await.unwrap();

    // Reconnect after the connection is lost: no pairing needed.
    drop(conn);
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    conn.open_session(&registry).await.unwrap();
    conn.ping(&registry).await.unwrap();

    // Revocation cuts off the live connection and later ones, and the
    // revoked side forgets the pairing too.
    desktop.registry.revoke(&identity.device_id).unwrap();
    assert!(conn.ping(&registry).await.is_err());
    assert!(!registry.is_trusted(&desktop.identity.device_id));
    registry
        .trust(&desktop.identity.device_id, "desktop")
        .unwrap();
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    assert!(conn.open_session(&registry).await.is_err());
    assert!(!registry.is_trusted(&desktop.identity.device_id));
}

#[tokio::test]
async fn unpaired_device_gets_nothing() {
    // Not in pairing mode: pairing is declined and sessions are refused.
    let (desktop, addr) = start(None).await;
    let (identity, registry) = phone();

    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    assert!(conn.pair(&registry, |_| async { true }).await.is_err());
    assert!(!desktop.registry.is_trusted(&identity.device_id));

    // Even a client that wrongly believes it is paired is turned away.
    registry
        .trust(&desktop.identity.device_id, "desktop")
        .unwrap();
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    assert!(conn.open_session(&registry).await.is_err());
}

#[tokio::test]
async fn rejected_pairing_trusts_no_one() {
    // The desktop user says the codes differ.
    let (desktop, addr) = start(Some(approver(Arc::default(), false))).await;
    let (identity, registry) = phone();

    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    let paired = conn.pair(&registry, |_| async { true }).await.unwrap();
    assert!(!paired);
    assert!(!registry.is_trusted(&desktop.identity.device_id));
    assert!(!desktop.registry.is_trusted(&identity.device_id));
}

#[tokio::test]
async fn one_pairing_request_at_a_time() {
    // The desktop user has not answered the first phone yet.
    let answer = Arc::new(tokio::sync::Notify::new());
    let waiting = answer.clone();
    let slow: Approver = Arc::new(move |_| {
        let waiting = waiting.clone();
        Box::pin(async move {
            waiting.notified().await;
            true
        })
    });
    let (desktop, addr) = start(Some(slow)).await;
    let (first, first_registry) = phone();
    let mut conn = Connection::connect(&first, "phone", addr).await.unwrap();
    let pairing = tokio::spawn(async move { conn.pair(&first_registry, |_| async { true }).await });
    tokio::time::sleep(Duration::from_millis(300)).await;

    // A second request meanwhile is declined at once, named or not.
    let (second, second_registry) = phone();
    let mut conn = Connection::connect(&second, "\u{202e}Pixel 9\n", addr)
        .await
        .unwrap();
    assert!(
        conn.pair(&second_registry, |_| async { true })
            .await
            .is_err()
    );
    assert!(!desktop.registry.is_trusted(&second.device_id));

    answer.notify_one();
    assert!(pairing.await.unwrap().unwrap());
    assert!(desktop.registry.is_trusted(&first.device_id));
}

#[test]
fn device_names_are_cleaned() {
    assert_eq!(server::display_name(" \u{202e}Pixel\n 9 "), "Pixel 9");
    assert_eq!(server::display_name(&"x".repeat(500)).len(), 64);
}

#[tokio::test]
async fn a_quiet_phone_is_pinged_and_dropped_only_when_it_stays_silent() {
    let dir = temp_dir();
    let desktop = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_desktop(Arc::new(FakeDesktop::default()))
        .with_keepalive(server::Keepalive {
            ping: Duration::from_millis(100),
            gone: Duration::from_millis(500),
        }),
    );
    desktop.set_pairing(true);
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let approve = approver(Arc::default(), true);
    tokio::spawn(server::serve(desktop.clone(), listener, approve));
    let mut phone = Phone::connect(addr).await;

    // It never pings, only answers, for well over `gone`: still connected.
    for _ in 0..10 {
        let ping = phone.conn.receive_envelope(&phone.registry).await.unwrap();
        assert_eq!(ping.message_type, "olp.v1.Ping");
        let id = &ping.message_id;
        phone.conn.reply(id, &v1::Pong {}).await.unwrap();
    }
    assert!(desktop.connected().contains_key(&phone.id));

    // It stops answering: a few more pings, then the connection ends.
    let ended = async { while phone.conn.receive_envelope(&phone.registry).await.is_ok() {} };
    timeout(Duration::from_secs(3), ended).await.unwrap();
    assert!(!desktop.connected().contains_key(&phone.id));
}

/// A phone already paired with a fresh daemon, not yet connected.
async fn paired() -> (Arc<Daemon>, SocketAddr, Identity, Registry) {
    let (desktop, addr) = start(Some(approver(Arc::default(), true))).await;
    let (identity, registry) = phone();
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    assert!(conn.pair(&registry, |_| async { true }).await.unwrap());
    (desktop, addr, identity, registry)
}

async fn next_event(events: &mut tokio::sync::broadcast::Receiver<Event>) -> Event {
    timeout(Duration::from_secs(5), events.recv())
        .await
        .expect("no event")
        .unwrap()
}

#[tokio::test]
async fn daemon_pushes_to_connected_phone() {
    let (desktop, addr, identity, registry) = paired().await;
    let phone_id = identity.device_id.as_str();
    assert!(desktop.send_to(phone_id, &v1::Ping {}).await.is_err());

    // Registered as soon as the phone has the daemon's Hello.
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    conn.open_session(&registry).await.unwrap();
    assert_eq!(desktop.connected()[phone_id], "phone");

    // Unprompted, in between the phone's own request and reply.
    desktop.send_to(phone_id, &v1::Ping {}).await.unwrap();
    let _: v1::Ping = conn.receive(&registry).await.unwrap();
    conn.ping(&registry).await.unwrap();

    // Disconnecting removes the session.
    let mut events = desktop.subscribe();
    drop(conn);
    assert_eq!(next_event(&mut events).await, Event::DevicesChanged);
    assert!(desktop.connected().is_empty());
    assert!(desktop.send_to(phone_id, &v1::Ping {}).await.is_err());

    // Unpairing from the daemon tells a connected phone at once.
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    conn.open_session(&registry).await.unwrap();
    assert!(desktop.unpair(phone_id).unwrap());
    assert!(conn.receive::<v1::Pong>(&registry).await.is_err());
    assert!(!registry.is_trusted(&desktop.identity.device_id));
    assert!(desktop.connected().is_empty());
}

#[tokio::test]
async fn newer_connection_replaces_older() {
    let (desktop, addr, identity, registry) = paired().await;
    let phone_id = identity.device_id.as_str();

    let mut older = Connection::connect(&identity, "phone", addr).await.unwrap();
    older.open_session(&registry).await.unwrap();
    let mut newer = Connection::connect(&identity, "phone", addr).await.unwrap();
    newer.open_session(&registry).await.unwrap();
    assert_eq!(desktop.connected().len(), 1);

    // The older connection is closed; pushes reach the newer one.
    assert!(older.receive::<v1::Ping>(&registry).await.is_err());
    desktop.send_to(phone_id, &v1::Ping {}).await.unwrap();
    let _: v1::Ping = newer.receive(&registry).await.unwrap();
    newer.ping(&registry).await.unwrap();
    // The older one ending did not unregister the newer one.
    assert_eq!(desktop.connected().len(), 1);
    assert!(registry.is_trusted(&desktop.identity.device_id));
}

#[tokio::test]
async fn unknown_message_keeps_the_session() {
    let (_desktop, addr, identity, registry) = paired().await;
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    conn.open_session(&registry).await.unwrap();
    conn.send(&v1::DeviceInfo::default()).await.unwrap();
    let error: v1::Error = conn.receive(&registry).await.unwrap();
    assert_eq!(error.code(), v1::ErrorCode::UnsupportedMessage);
    conn.ping(&registry).await.unwrap();
}

fn battery(percent: u32, charging: bool) -> v1::BatteryStatus {
    v1::BatteryStatus { percent, charging }
}

#[tokio::test]
async fn battery_reading_lives_as_long_as_the_session() {
    let (desktop, addr, identity, registry) = paired().await;
    let phone_id = identity.device_id.as_str();
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    conn.open_session(&registry).await.unwrap();
    assert_eq!(desktop.battery.get(phone_id), None);

    // Stored without a reply; the ping's Pong is the next message.
    let mut events = desktop.subscribe();
    conn.send(&battery(85, true)).await.unwrap();
    conn.ping(&registry).await.unwrap();
    let reading = Some(Reading {
        percent: 85,
        charging: true,
    });
    assert_eq!(desktop.battery.get(phone_id), reading);
    assert_eq!(
        next_event(&mut events).await,
        Event::Battery(phone_id.into(), reading)
    );

    // Out of range: rejected, the last good reading and the session stay.
    conn.send(&battery(101, false)).await.unwrap();
    let error: v1::Error = conn.receive(&registry).await.unwrap();
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    conn.ping(&registry).await.unwrap();
    assert_eq!(desktop.battery.get(phone_id), reading);

    // Disconnecting forgets it.
    drop(conn);
    assert_eq!(next_event(&mut events).await, Event::DevicesChanged);
    assert_eq!(
        next_event(&mut events).await,
        Event::Battery(phone_id.into(), None)
    );
    assert_eq!(desktop.battery.get(phone_id), None);
}

const TEXT: &str = "text/plain;charset=utf-8";

fn types(types: &[&str]) -> Vec<String> {
    types.iter().map(|t| t.to_string()).collect()
}

fn text(text: &str) -> v1::ClipboardText {
    v1::ClipboardText { text: text.into() }
}

fn sync(enabled: bool) -> v1::ClipboardSync {
    v1::ClipboardSync { enabled }
}

/// A phone paired with the daemon at `addr`, in a session.
struct Phone {
    id: String,
    identity: Identity,
    conn: Connection,
    registry: Registry,
}

impl Phone {
    async fn connect(addr: SocketAddr) -> Self {
        let (identity, registry) = phone();
        let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
        assert!(conn.pair(&registry, |_| async { true }).await.unwrap());
        conn.open_session(&registry).await.unwrap();
        Self {
            id: identity.device_id.clone(),
            identity,
            conn,
            registry,
        }
    }

    /// A new session, replacing the current one.
    async fn reconnect(&mut self, addr: SocketAddr) {
        self.conn = Connection::connect(&self.identity, "phone", addr)
            .await
            .unwrap();
        self.conn.open_session(&self.registry).await.unwrap();
    }

    async fn send<M: olp::Message + olp::Name>(&mut self, message: &M) {
        self.conn.send(message).await.unwrap();
        // The Pong comes after the daemon has handled `message`.
        self.conn.ping(&self.registry).await.unwrap();
    }

    async fn receive<M: olp::Message + olp::Name + Default>(&mut self) -> M {
        self.conn.receive(&self.registry).await.unwrap()
    }

    /// Asserts the daemon pushed nothing: a marker Ping sent now is the next
    /// message.
    async fn got_nothing(&mut self, desktop: &Daemon) {
        desktop.send_to(&self.id, &v1::Ping {}).await.unwrap();
        let _: v1::Ping = self.receive().await;
    }
}

/// A daemon with a fake desktop, in pairing mode.
async fn clipboard_desktop() -> (Arc<Daemon>, Arc<FakeDesktop>, SocketAddr) {
    let fake = Arc::new(FakeDesktop::default());
    let (desktop, addr) = start_with(
        Some(approver(Arc::default(), true)),
        fake.clone(),
        presence::GRACE,
    )
    .await;
    (desktop, fake, addr)
}

#[tokio::test]
async fn clipboard_is_off_until_enabled() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    assert!(!desktop.clipboard.enabled(&phone.id));

    // Off: incoming text is refused, the session stays, nothing is pushed.
    phone.conn.send(&text("from phone")).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    phone.conn.ping(&phone.registry).await.unwrap();
    assert!(fake.set().is_empty());
    clipboard::changed(&desktop, &types(&[TEXT]), b"from desktop").await;
    phone.got_nothing(&desktop).await;

    // On: both directions.
    phone.send(&sync(true)).await;
    assert!(desktop.clipboard.enabled(&phone.id));
    phone.send(&text("from phone")).await;
    assert_eq!(fake.set(), ["from phone"]);
    clipboard::changed(&desktop, &types(&[TEXT, "text/plain"]), b"from desktop").await;
    assert_eq!(
        phone.receive::<v1::ClipboardText>().await.text,
        "from desktop"
    );

    // Off again.
    phone.send(&sync(false)).await;
    clipboard::changed(&desktop, &types(&[TEXT]), b"again").await;
    phone.got_nothing(&desktop).await;
    phone.conn.send(&text("again")).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);

    // A new session starts with it off, and so does a disconnect.
    phone.send(&sync(true)).await;
    phone.reconnect(addr).await;
    assert!(!desktop.clipboard.enabled(&phone.id));
    phone.send(&sync(true)).await;
    let mut events = desktop.subscribe();
    drop(phone.conn);
    assert_eq!(next_event(&mut events).await, Event::DevicesChanged);
    assert!(!desktop.clipboard.enabled(&phone.id));
}

fn image_offer(id: &str, mime: &str, data: &[u8]) -> v1::FileOffer {
    v1::FileOffer {
        mime_type: mime.into(),
        clipboard: true,
        ..offer(id, "clip.png", data)
    }
}

#[tokio::test]
async fn clipboard_images_travel_as_file_transfers() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let png = b"\x89PNG from the phone".to_vec();

    // Sync off: refused.
    phone
        .conn
        .send(&image_offer("a", "image/png", &png))
        .await
        .unwrap();
    let response: v1::FileResponse = phone.receive().await;
    assert!(!response.accepted);
    phone.send(&sync(true)).await;

    // Not an image type, or locked: refused.
    phone
        .conn
        .send(&image_offer("b", "text/html", &png))
        .await
        .unwrap();
    assert!(!phone.receive::<v1::FileResponse>().await.accepted);
    fake.lock(true);
    phone
        .conn
        .send(&image_offer("c", "image/png", &png))
        .await
        .unwrap();
    let response: v1::FileResponse = next_skipping_state(&mut phone).await;
    assert_eq!(
        (response.accepted, response.reason.as_str()),
        (false, "locked")
    );
    fake.lock(false);

    // Phone to desktop: on the clipboard, not in downloads, file gone.
    phone
        .conn
        .send(&image_offer("d", "image/png", &png))
        .await
        .unwrap();
    let response: v1::FileResponse = next_skipping_state(&mut phone).await;
    assert!(response.accepted, "{}", response.reason);
    upload(&phone, addr, "d", &png, 0).await;
    let done: v1::FileDone = phone.receive().await;
    assert!(done.ok, "{}", done.error);
    assert_eq!(
        *fake.images_set.lock().unwrap(),
        [("image/png".to_string(), png.clone())]
    );
    assert!(listing(&fake.downloads.join("clipboard")).is_empty());
    assert!(
        !listing(&fake.downloads)
            .iter()
            .any(|n| n.starts_with("pasted"))
    );

    // Its echo from the clipboard watcher is not sent back.
    *fake.image.lock().unwrap() = Some(png.clone());
    clipboard::changed(&desktop, &types(&["image/png"]), b"").await;
    phone.got_nothing(&desktop).await;

    // Desktop to phone: a new image is offered for the clipboard, once.
    let jpeg = b"jpeg from the desktop".to_vec();
    *fake.image.lock().unwrap() = Some(jpeg.clone());
    let image = types(&["image/jpeg", "image/png"]);
    clipboard::changed(&desktop, &image, b"").await;
    let offer: v1::FileOffer = phone.receive().await;
    assert!(offer.clipboard);
    assert_eq!(offer.mime_type, "image/png");
    assert_eq!(offer.sha256, sha256(&jpeg));
    clipboard::changed(&desktop, &image, b"").await;
    phone.got_nothing(&desktop).await;
}

#[tokio::test]
async fn clipboard_filters_what_it_sends_and_applies() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    phone.send(&sync(true)).await;

    // Not sent: password-manager content, non-text, invalid UTF-8, too big.
    let secret = types(&[TEXT, "x-kde-passwordManagerHint"]);
    clipboard::changed(&desktop, &secret, b"hunter2").await;
    clipboard::changed(&desktop, &types(&["image/png"]), b"png").await;
    clipboard::changed(&desktop, &types(&["text/uri-list"]), b"file:///x").await;
    let files = types(&["x-special/gnome-copied-files", "text/uri-list", TEXT]);
    clipboard::changed(&desktop, &files, b"/home/me/a.txt").await;
    clipboard::changed(&desktop, &types(&[TEXT]), &[0xff, 0xfe]).await;
    let big = "x".repeat(clipboard::MAX_TEXT + 1);
    clipboard::changed(&desktop, &types(&[TEXT]), big.as_bytes()).await;
    phone.got_nothing(&desktop).await;

    // The limit itself is fine.
    let max = "y".repeat(clipboard::MAX_TEXT);
    clipboard::changed(&desktop, &types(&["UTF8_STRING"]), max.as_bytes()).await;
    assert_eq!(phone.receive::<v1::ClipboardText>().await.text, max);

    // Too big from the phone: refused, not truncated; the session stays.
    phone.conn.send(&text(&big)).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    phone.conn.ping(&phone.registry).await.unwrap();
    assert!(fake.set().is_empty());

    // Locked: neither sent nor applied, and not sent after unlocking.
    fake.lock(true);
    phone.send(&text("while locked")).await;
    clipboard::changed(&desktop, &types(&[TEXT]), b"locked change").await;
    fake.lock(false);
    phone.got_nothing(&desktop).await;
    assert!(fake.set().is_empty());
}

#[tokio::test]
async fn clipboard_from_a_phone_goes_to_the_others_but_not_back() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut sender = Phone::connect(addr).await;
    let mut other = Phone::connect(addr).await;
    sender.send(&sync(true)).await;
    other.send(&sync(true)).await;

    let mut events = desktop.subscribe();
    sender.send(&text("shared")).await;
    assert_eq!(fake.set(), ["shared"]);
    assert_eq!(
        next_event(&mut events).await,
        Event::ClipboardReceived(sender.id.clone())
    );
    // The watcher sees the clipboard change the daemon just made.
    clipboard::changed(&desktop, &types(&[TEXT]), b"shared").await;
    assert_eq!(other.receive::<v1::ClipboardText>().await.text, "shared");
    sender.got_nothing(&desktop).await;
    other.got_nothing(&desktop).await;

    // A new desktop change goes to both.
    clipboard::changed(&desktop, &types(&[TEXT]), b"next").await;
    assert_eq!(sender.receive::<v1::ClipboardText>().await.text, "next");
    assert_eq!(other.receive::<v1::ClipboardText>().await.text, "next");
}

fn open_url(url: &str) -> v1::OpenUrl {
    v1::OpenUrl { url: url.into() }
}

#[tokio::test]
async fn link_from_phone_opens_unless_invalid_or_locked() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;

    let mut events = desktop.subscribe();
    phone.send(&open_url("https://example.com/?q=1")).await;
    assert_eq!(fake.opened(), ["https://example.com/?q=1"]);
    assert_eq!(
        next_event(&mut events).await,
        Event::LinkOpened(phone.id.clone())
    );

    // Invalid: refused, nothing opened, the session stays.
    let long = format!(
        "https://example.com/{}",
        "x".repeat(omnilinkd::link::MAX_URL)
    );
    for bad in [
        "javascript:alert(1)",
        "file:///etc/passwd",
        "-x",
        long.as_str(),
        "https://example.com/a b",
        "",
    ] {
        phone.conn.send(&open_url(bad)).await.unwrap();
        let error: v1::Error = phone.receive().await;
        assert_eq!(error.code(), v1::ErrorCode::Invalid, "{bad}");
        assert!(error.message.contains("invalid link"), "{}", error.message);
        phone.conn.ping(&phone.registry).await.unwrap();
    }

    // Locked: refused, nothing opened.
    fake.lock(true);
    phone
        .conn
        .send(&open_url("https://example.com/"))
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    assert!(error.message.contains("locked"), "{}", error.message);
    phone.conn.ping(&phone.registry).await.unwrap();
    assert_eq!(fake.opened().len(), 1);
}

#[tokio::test]
async fn link_from_desktop_reaches_the_phone() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    omnilinkd::link::send(&desktop, &phone.id, "https://example.com/")
        .await
        .unwrap();
    assert_eq!(
        phone.receive::<v1::OpenUrl>().await.url,
        "https://example.com/"
    );
    // Invalid links and unknown devices are refused; nothing is pushed.
    assert!(
        omnilinkd::link::send(&desktop, &phone.id, "file:///x")
            .await
            .is_err()
    );
    assert!(
        omnilinkd::link::send(&desktop, "nobody", "https://example.com/")
            .await
            .is_err()
    );
    phone.got_nothing(&desktop).await;
    assert!(fake.opened().is_empty());
}

/// A private bus for one test, so tests never touch the user's session bus.
struct Bus {
    process: std::process::Child,
    address: String,
}

impl Bus {
    fn start() -> Option<Self> {
        use std::io::BufRead;
        let mut process = std::process::Command::new("dbus-daemon")
            .args(["--session", "--nofork", "--print-address"])
            .stdout(std::process::Stdio::piped())
            .spawn()
            .ok()?;
        let mut address = String::new();
        std::io::BufReader::new(process.stdout.take()?)
            .read_line(&mut address)
            .ok()?;
        let address = address.trim().to_string();
        Some(Self { process, address })
    }

    fn connect(&self) -> zbus::connection::Builder<'_> {
        zbus::connection::Builder::address(self.address.as_str())
    }
}

impl Drop for Bus {
    fn drop(&mut self) {
        let _ = self.process.kill();
        let _ = self.process.wait();
    }
}

const IFACE: &str = "dev.omnilink.Daemon1";

async fn call<B>(bus: &zbus::Connection, method: &str, body: &B) -> zbus::Result<zbus::Message>
where
    B: serde::Serialize + zbus::zvariant::DynamicType,
{
    let (name, path) = (omnilinkd::dbus::NAME, omnilinkd::dbus::PATH);
    bus.call_method(Some(name), path, Some(IFACE), method, body)
        .await
}

type Devices = Vec<(String, String, bool)>;

async fn pairing_mode(bus: &zbus::Connection) -> bool {
    let (name, path) = (omnilinkd::dbus::NAME, omnilinkd::dbus::PATH);
    let props = Some("org.freedesktop.DBus.Properties");
    let reply = bus
        .call_method(Some(name), path, props, "Get", &(IFACE, "Pairing"))
        .await
        .unwrap();
    let value: zbus::OwnedVariant = reply.body().deserialize().unwrap();
    bool::try_from(value).unwrap()
}

async fn devices(bus: &zbus::Connection) -> Devices {
    let reply = call(bus, "Devices", &()).await.unwrap();
    reply.body().deserialize().unwrap()
}

/// Waits for the named signal and returns it.
async fn signal(signals: &mut zbus::MessageStream, member: &str) -> zbus::Message {
    use futures_util::StreamExt;
    timeout(Duration::from_secs(5), async {
        loop {
            let message = signals.next().await.unwrap().unwrap();
            if message
                .header()
                .member()
                .is_some_and(|m| m.as_str() == member)
            {
                return message;
            }
        }
    })
    .await
    .expect("signal not emitted")
}

#[tokio::test]
async fn dbus_api() {
    let Some(bus) = Bus::start() else {
        eprintln!("dbus-daemon not installed; skipping");
        return;
    };
    let dir = temp_dir();
    let fake = Arc::new(FakeDesktop::default());
    let desktop = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_desktop(fake.clone()),
    );
    let window = server::PAIRING_WINDOW;
    let (_served, approver) = omnilinkd::dbus::serve(desktop.clone(), bus.connect(), window)
        .await
        .unwrap();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(server::serve(desktop.clone(), listener, approver));

    let client = bus.connect().build().await.unwrap();
    let rule = format!("type='signal',interface='{IFACE}'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), &client, None)
        .await
        .unwrap();
    let (identity, registry) = phone();
    let phone_id = identity.device_id.clone();

    // The computer's own name and id, for clients such as the desktop app.
    let property = async |name: &str| -> String {
        let props = Some("org.freedesktop.DBus.Properties");
        let (dest, path) = (omnilinkd::dbus::NAME, omnilinkd::dbus::PATH);
        let reply = client
            .call_method(Some(dest), path, props, "Get", &(IFACE, name))
            .await
            .unwrap();
        let value: zbus::OwnedVariant = reply.body().deserialize().unwrap();
        String::try_from(value).unwrap()
    };
    assert_eq!(property("Name").await, "desktop");
    assert_eq!(property("Id").await, desktop.identity.device_id);

    // Pairing mode is off until a client turns it on. No notification
    // server runs on this bus: pairing still works over D-Bus alone.
    assert!(!pairing_mode(&client).await);
    call(&client, "SetPairing", &true).await.unwrap();
    assert!(pairing_mode(&client).await);

    // The phone pairs; the D-Bus client sees the code and confirms it.
    let phone_code = Arc::new(Mutex::new(String::new()));
    let shown = phone_code.clone();
    let pairing_phone = tokio::spawn(async move {
        let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
        let paired = conn
            .pair(&registry, |prompt| async move {
                *shown.lock().unwrap() = prompt.code;
                true
            })
            .await
            .unwrap();
        (paired, conn, registry)
    });
    let request = signal(&mut signals, "PairingRequested").await;
    let (request_id, name, code): (String, String, String) = request.body().deserialize().unwrap();
    assert_eq!(name, "phone");
    assert!(
        call(&client, "AnswerPairing", &("nope", true))
            .await
            .is_err()
    );
    call(&client, "AnswerPairing", &(request_id.as_str(), true))
        .await
        .unwrap();
    let (paired, mut conn, registry) = pairing_phone.await.unwrap();
    assert!(paired);
    assert_eq!(*phone_code.lock().unwrap(), code);
    signal(&mut signals, "DevicesChanged").await;
    let ended = signal(&mut signals, "PairingEnded").await;
    let args: (String, String, bool) = ended.body().deserialize().unwrap();
    assert_eq!(args, (phone_id.clone(), "phone".into(), true));
    // One device paired, so pairing mode is over.
    assert!(!pairing_mode(&client).await);
    assert_eq!(
        devices(&client).await,
        vec![(phone_id.clone(), "phone".into(), false)]
    );

    // Connecting shows up as connected.
    conn.open_session(&registry).await.unwrap();
    signal(&mut signals, "DevicesChanged").await;
    assert!(devices(&client).await[0].2);
    let status = omnilinkd::status::query(Some(&client)).await;
    assert_eq!(status["class"], "connected");
    assert!(status.get("percentage").is_none());

    // Battery: unknown until reported, then signalled and returned.
    let battery_of = async |id: &str| -> (bool, u32, bool) {
        call(&client, "Battery", &id)
            .await
            .unwrap()
            .body()
            .deserialize()
            .unwrap()
    };
    assert_eq!(battery_of(&phone_id).await, (false, 0, false));
    conn.send(&battery(42, false)).await.unwrap();
    let changed = signal(&mut signals, "BatteryChanged").await;
    let args: (String, bool, u32, bool) = changed.body().deserialize().unwrap();
    assert_eq!(args, (phone_id.clone(), true, 42, false));
    assert_eq!(battery_of(&phone_id).await, (true, 42, false));
    let status = omnilinkd::status::query(Some(&client)).await;
    assert_eq!(status["percentage"], 42);
    assert_eq!(status["tooltip"], "phone: 42%");

    // Clipboard: off until the phone enables it; a received text is
    // signalled without its content.
    let clipboard_of = async |id: &str| -> bool {
        let reply = call(&client, "Clipboard", &id).await.unwrap();
        reply.body().deserialize().unwrap()
    };
    assert!(!clipboard_of(&phone_id).await);
    conn.send(&sync(true)).await.unwrap();
    conn.send(&text("hi")).await.unwrap();
    let received = signal(&mut signals, "ClipboardReceived").await;
    let args: (String,) = received.body().deserialize().unwrap();
    assert_eq!(args.0, phone_id);
    assert!(clipboard_of(&phone_id).await);
    assert_eq!(fake.set(), ["hi"]);
    let status = omnilinkd::status::query(Some(&client)).await;
    assert_eq!(status["phones"][0]["id"], phone_id.as_str());
    assert_eq!(status["phones"][0]["clipboard"], true);

    // Links: an opened one is signalled without its URL; SendLink (and
    // `send-link`, which calls it) pushes OpenUrl to the phone.
    conn.send(&open_url("https://example.com/")).await.unwrap();
    let opened = signal(&mut signals, "LinkOpened").await;
    let args: (String,) = opened.body().deserialize().unwrap();
    assert_eq!(args.0, phone_id);
    assert_eq!(fake.opened(), ["https://example.com/"]);
    let link = ("https://example.com/b", phone_id.as_str());
    call(&client, "SendLink", &(link.1, link.0)).await.unwrap();
    assert_eq!(
        conn.receive::<v1::OpenUrl>(&registry).await.unwrap().url,
        link.0
    );
    let name = omnilinkd::link::request(&client, link.0, Some(&phone_id[..8]))
        .await
        .unwrap();
    assert_eq!(name, "phone");
    assert_eq!(
        conn.receive::<v1::OpenUrl>(&registry).await.unwrap().url,
        link.0
    );
    omnilinkd::link::request(&client, link.0, None)
        .await
        .unwrap();
    assert_eq!(
        conn.receive::<v1::OpenUrl>(&registry).await.unwrap().url,
        link.0
    );
    assert!(call(&client, "SendLink", &(link.1, "-x")).await.is_err());
    assert!(
        call(&client, "SendLink", &("nobody", link.0))
            .await
            .is_err()
    );
    assert!(
        omnilinkd::link::request(&client, link.0, Some("zz"))
            .await
            .is_err()
    );

    // Unpairing tells the phone and forgets it and its reading.
    call(&client, "Unpair", &phone_id).await.unwrap();
    signal(&mut signals, "DevicesChanged").await;
    let changed = signal(&mut signals, "BatteryChanged").await;
    let args: (String, bool, u32, bool) = changed.body().deserialize().unwrap();
    assert_eq!(args, (phone_id.clone(), false, 0, false));
    assert_eq!(battery_of(&phone_id).await, (false, 0, false));
    assert!(devices(&client).await.is_empty());
    let status = omnilinkd::status::query(Some(&client)).await;
    assert_eq!(status["class"], "unpaired");
    assert!(conn.receive::<v1::Pong>(&registry).await.is_err());
    assert!(!registry.is_trusted(&desktop.identity.device_id));
    assert!(call(&client, "Unpair", &phone_id).await.is_err());
}

/// What the daemon asked of the fake notification server.
#[derive(Debug)]
enum Call {
    Notify(Notification),
    Close(u32),
}

#[derive(Debug)]
struct Notification {
    id: u32,
    app: String,
    replaces: u32,
    summary: String,
    body: String,
    actions: Vec<String>,
    hints: std::collections::HashMap<String, zbus::OwnedVariant>,
    expire: i32,
}

/// Stands in for the desktop's `org.freedesktop.Notifications`.
struct FakeNotifications {
    calls: tokio::sync::mpsc::UnboundedSender<Call>,
    next_id: std::sync::atomic::AtomicU32,
}

#[zbus::interface(name = "org.freedesktop.Notifications")]
impl FakeNotifications {
    #[allow(clippy::too_many_arguments)]
    fn notify(
        &self,
        app: String,
        replaces: u32,
        _icon: String,
        summary: String,
        body: String,
        actions: Vec<String>,
        hints: std::collections::HashMap<String, zbus::OwnedVariant>,
        expire: i32,
    ) -> u32 {
        let id = match replaces {
            0 => {
                1 + self
                    .next_id
                    .fetch_add(1, std::sync::atomic::Ordering::Relaxed)
            }
            id => id,
        };
        let notification = Notification {
            id,
            app,
            replaces,
            summary,
            body,
            actions,
            hints,
            expire,
        };
        self.calls.send(Call::Notify(notification)).unwrap();
        id
    }

    async fn close_notification(
        &self,
        id: u32,
        #[zbus(signal_emitter)] emitter: SignalEmitter<'_>,
    ) -> zbus::fdo::Result<()> {
        self.calls.send(Call::Close(id)).unwrap();
        Ok(Self::notification_closed(&emitter, id, 3).await?)
    }

    #[zbus(signal)]
    async fn notification_closed(
        emitter: &SignalEmitter<'_>,
        id: u32,
        reason: u32,
    ) -> zbus::Result<()>;

    #[zbus(signal)]
    async fn action_invoked(emitter: &SignalEmitter<'_>, id: u32, action: &str)
    -> zbus::Result<()>;
}

/// A daemon serving D-Bus on a private bus that also has a fake
/// notification server. `window`: how long `SetPairing(true)` lasts.
struct NotifyingDesktop {
    _bus: Bus,
    daemon: Arc<Daemon>,
    _served: zbus::Connection,
    _server: zbus::Connection,
    addr: SocketAddr,
    client: zbus::Connection,
    emitter: zbus::object_server::SignalEmitter<'static>,
    calls: tokio::sync::mpsc::UnboundedReceiver<Call>,
}

impl NotifyingDesktop {
    async fn start(window: Duration) -> Option<Self> {
        Self::start_with(window, Arc::default()).await
    }

    async fn start_with(window: Duration, screen: Arc<FakeDesktop>) -> Option<Self> {
        Self::start_grace(window, screen, presence::GRACE).await
    }

    /// Also shortens the presence lock's grace.
    async fn start_grace(
        window: Duration,
        screen: Arc<FakeDesktop>,
        grace: Duration,
    ) -> Option<Self> {
        let Some(bus) = Bus::start() else {
            eprintln!("dbus-daemon not installed; skipping");
            return None;
        };
        let (calls, received) = tokio::sync::mpsc::unbounded_channel();
        let fake = FakeNotifications {
            calls,
            next_id: Default::default(),
        };
        let path = "/org/freedesktop/Notifications";
        let server = bus
            .connect()
            .name("org.freedesktop.Notifications")
            .serve_at(path, fake)
            .build()
            .await
            .unwrap();
        let emitter = zbus::object_server::SignalEmitter::new(&server, path)
            .unwrap()
            .into_owned();
        let dir = temp_dir();
        let desktop = Arc::new(
            Daemon::new(
                Identity::load_or_create(&dir).unwrap(),
                Registry::new(dir.join("devices.json")),
                "desktop".into(),
            )
            .with_desktop(screen)
            .with_presence_grace(grace),
        );
        let (served, approver) = omnilinkd::dbus::serve(desktop.clone(), bus.connect(), window)
            .await
            .unwrap();
        omnilinkd::notifications::attach(&desktop, served.clone());
        omnilinkd::files::attach(&desktop, served.clone());
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(server::serve(desktop.clone(), listener, approver));
        let client = bus.connect().build().await.unwrap();
        Some(Self {
            _bus: bus,
            daemon: desktop,
            _served: served,
            _server: server,
            addr,
            client,
            emitter,
            calls: received,
        })
    }

    async fn next_call(&mut self) -> Call {
        timeout(Duration::from_secs(5), self.calls.recv())
            .await
            .expect("no call to the notification server")
            .unwrap()
    }

    async fn next_notification(&mut self) -> Notification {
        match self.next_call().await {
            Call::Notify(notification) => notification,
            call => panic!("expected a notification, got {call:?}"),
        }
    }

    /// A new phone asks to pair and accepts on its side; returns the task
    /// (paired?, the code it showed) and the notification the user got.
    async fn phone_asks(&mut self) -> (tokio::task::JoinHandle<(bool, String)>, Notification) {
        let addr = self.addr;
        let phone = tokio::spawn(async move {
            let (identity, registry) = phone();
            let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
            let code = Arc::new(Mutex::new(String::new()));
            let shown = code.clone();
            let paired = conn
                .pair(&registry, |prompt| async move {
                    *shown.lock().unwrap() = prompt.code;
                    true
                })
                .await
                .unwrap_or(false);
            let code = code.lock().unwrap().clone();
            (paired, code)
        });
        let request = self.next_notification().await;
        (phone, request)
    }

    /// The result notification that follows a request.
    async fn result(&mut self, expected: &str) {
        let result = self.next_notification().await;
        assert_eq!(result.summary, expected);
        assert_eq!(result.replaces, 0);
        assert!(result.actions.is_empty());
    }
}

#[tokio::test]
async fn pairing_is_approved_in_a_notification() {
    let Some(mut desktop) = NotifyingDesktop::start(Duration::from_secs(30)).await else {
        return;
    };
    let client = desktop.client.clone();

    // `omnilinkd pair` turns pairing mode on and waits for a phone.
    let waiting = tokio::spawn(async move { omnilinkd::dbus::pair(&client, || ()).await });
    timeout(Duration::from_secs(5), async {
        while !pairing_mode(&desktop.client).await {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();

    // The request: critical, never expires, the phone's code, two actions.
    let (phone, request) = desktop.phone_asks().await;
    assert_eq!(request.app, "OmniLink");
    assert_eq!(request.replaces, 0);
    assert_eq!(request.summary, "Pair with phone?");
    assert_eq!(request.actions, ["accept", "Accept", "reject", "Reject"]);
    assert_eq!(request.expire, 0);
    assert_eq!(u8::try_from(request.hints["urgency"].clone()).unwrap(), 2);
    let entry = String::try_from(request.hints["desktop-entry"].clone()).unwrap();
    assert_eq!(entry, "omnilink-pair");

    // Accept, then the server closes it, as real ones do.
    let emitter = &desktop.emitter.clone();
    FakeNotifications::action_invoked(emitter, request.id, "accept")
        .await
        .unwrap();
    FakeNotifications::notification_closed(emitter, request.id, 2)
        .await
        .unwrap();
    let (paired, code) = phone.await.unwrap();
    assert!(paired);
    assert!(
        request.body.contains(&format!("Code {code}")),
        "{}",
        request.body
    );
    desktop.result("Paired with phone").await;
    // One phone paired: pairing mode is over and `pair` reports it.
    let outcome = timeout(Duration::from_secs(5), waiting).await.unwrap();
    assert_eq!(outcome.unwrap().unwrap().as_deref(), Some("phone"));
    assert!(!pairing_mode(&desktop.client).await);

    // Reject: not paired, and pairing mode stays on.
    call(&desktop.client, "SetPairing", &true).await.unwrap();
    let (phone, request) = desktop.phone_asks().await;
    FakeNotifications::action_invoked(emitter, request.id, "reject")
        .await
        .unwrap();
    assert!(!phone.await.unwrap().0);
    desktop.result("Pairing with phone was cancelled").await;
    assert!(pairing_mode(&desktop.client).await);

    // Closed without choosing: rejected.
    let (phone, request) = desktop.phone_asks().await;
    FakeNotifications::notification_closed(emitter, request.id, 2)
        .await
        .unwrap();
    assert!(!phone.await.unwrap().0);
    desktop.result("Pairing with phone was cancelled").await;

    // Answered over D-Bus: the notification is withdrawn.
    let rule = format!("type='signal',interface='{IFACE}',member='PairingRequested'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), &desktop.client, None)
        .await
        .unwrap();
    let (phone, request) = desktop.phone_asks().await;
    let asked = signal(&mut signals, "PairingRequested").await;
    let (request_id, _, _): (String, String, String) = asked.body().deserialize().unwrap();
    call(
        &desktop.client,
        "AnswerPairing",
        &(request_id.as_str(), true),
    )
    .await
    .unwrap();
    assert!(matches!(desktop.next_call().await, Call::Close(id) if id == request.id));
    assert!(phone.await.unwrap().0);
    desktop.result("Paired with phone").await;
    assert!(!pairing_mode(&desktop.client).await);
}

#[tokio::test]
async fn phone_cancelling_withdraws_the_request() {
    let Some(mut desktop) = NotifyingDesktop::start(Duration::from_secs(30)).await else {
        return;
    };
    call(&desktop.client, "SetPairing", &true).await.unwrap();
    // The phone's user rejects the code while the desktop's is still asking:
    // the request is withdrawn at once.
    let addr = desktop.addr;
    let (reject, rejected) = tokio::sync::oneshot::channel::<()>();
    let phone = tokio::spawn(async move {
        let (identity, registry) = phone();
        let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
        let approve = |_| async {
            let _ = rejected.await;
            false
        };
        conn.pair(&registry, approve).await.unwrap()
    });
    let request = desktop.next_notification().await;
    // Time for the daemon to get the notification's id back.
    tokio::time::sleep(Duration::from_millis(100)).await;
    reject.send(()).unwrap();
    assert!(!phone.await.unwrap());
    assert!(matches!(desktop.next_call().await, Call::Close(id) if id == request.id));
    desktop.result("Pairing with phone was cancelled").await;
    assert!(pairing_mode(&desktop.client).await);

    // The phone accepts, then goes away before the desktop answers.
    let (phone, request) = desktop.phone_asks().await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    phone.abort();
    assert!(matches!(desktop.next_call().await, Call::Close(id) if id == request.id));
    desktop.result("Pairing with phone was cancelled").await;
}

#[tokio::test]
async fn pairing_mode_ends_after_its_window() {
    let Some(desktop) = NotifyingDesktop::start(Duration::from_millis(300)).await else {
        return;
    };
    // Well before `pair`'s 5 s fallback check: PropertiesChanged ended it.
    let outcome = timeout(
        Duration::from_secs(3),
        omnilinkd::dbus::pair(&desktop.client, || ()),
    )
    .await
    .expect("pairing mode did not end");
    assert_eq!(outcome.unwrap(), None);
    assert!(!pairing_mode(&desktop.client).await);

    // A request after the window is declined.
    let (identity, registry) = phone();
    let mut conn = Connection::connect(&identity, "phone", desktop.addr)
        .await
        .unwrap();
    assert!(conn.pair(&registry, |_| async { true }).await.is_err());
}

impl NotifyingDesktop {
    /// A phone trusted on both sides (no pairing notification), in a session.
    async fn phone(&self) -> Phone {
        let (identity, registry) = phone();
        let daemon = &self.daemon;
        daemon.registry.trust(&identity.device_id, "phone").unwrap();
        registry
            .trust(&daemon.identity.device_id, "desktop")
            .unwrap();
        let mut conn = Connection::connect(&identity, "phone", self.addr)
            .await
            .unwrap();
        conn.open_session(&registry).await.unwrap();
        Phone {
            id: identity.device_id.clone(),
            identity,
            conn,
            registry,
        }
    }
}

fn notification(key: &str, title: &str, text: &str) -> v1::PhoneNotification {
    v1::PhoneNotification {
        key: key.into(),
        app_id: "com.example.chat".into(),
        app_name: "Chat".into(),
        title: title.into(),
        text: text.into(),
        ..Default::default()
    }
}

fn action(index: u32, title: &str) -> v1::NotificationAction {
    v1::NotificationAction {
        index,
        title: title.into(),
    }
}

#[tokio::test]
async fn phone_notifications_are_posted_replaced_and_closed() {
    let icons = temp_dir().join("icons");
    let fake = Arc::new(FakeDesktop {
        icons: Some(icons.clone()),
        ..Default::default()
    });
    let window = Duration::from_secs(30);
    let Some(mut desktop) = NotifyingDesktop::start_with(window, fake).await else {
        return;
    };
    let mut phone = desktop.phone().await;

    // The app and phone name the sender, the text is body markup, at most
    // three actions keyed by the phone's index, the icon as a file.
    let png = [b"\x89PNG\r\n\x1a\n".as_slice(), b"pixels"].concat();
    let mut message = notification("k1", "Ann", "<b>Tom & Jerry</b>");
    message.actions = (0..5).map(|i| action(i + 1, &format!("Do {i}"))).collect();
    message.icon_png = png.clone();
    phone.send(&message).await;
    let card = desktop.next_notification().await;
    assert_eq!(card.app, "Chat · phone");
    assert_eq!(card.replaces, 0);
    assert_eq!(card.summary, "Ann");
    assert_eq!(card.body, "&lt;b&gt;Tom &amp; Jerry&lt;/b&gt;");
    assert_eq!(card.actions, ["a1", "Do 0", "a2", "Do 1", "a3", "Do 2"]);
    assert_eq!(card.expire, -1);
    assert_eq!(u8::try_from(card.hints["urgency"].clone()).unwrap(), 1);
    assert!(!card.hints.contains_key("desktop-entry"));
    let path = String::try_from(card.hints["image-path"].clone()).unwrap();
    assert!(path.starts_with(icons.to_str().unwrap()), "{path}");
    assert_eq!(std::fs::read(&path).unwrap(), png);

    // The same key replaces it. Oversized text is cut, not refused; an icon
    // that is not a PNG is left out.
    let mut update = notification("k1", "Ann", &"x".repeat(5000));
    update.icon_png = b"GIF89a".to_vec();
    phone.send(&update).await;
    let replaced = desktop.next_notification().await;
    assert_eq!(replaced.replaces, card.id);
    assert_eq!(replaced.id, card.id);
    assert!(replaced.body.len() <= omnilinkd::notifications::MAX_TEXT);
    assert!(replaced.body.ends_with('…'));
    assert!(!replaced.hints.contains_key("image-path"));
    assert!(replaced.actions.is_empty());

    // Dismissed on the phone: the card is closed. An unknown key is ignored.
    phone
        .send(&v1::NotificationDismissed { key: "k1".into() })
        .await;
    assert!(matches!(desktop.next_call().await, Call::Close(id) if id == card.id));
    phone
        .send(&v1::NotificationDismissed { key: "k1".into() })
        .await;

    // Malformed: refused, and the session stays.
    phone.conn.send(&notification("", "t", "x")).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    // Nothing was posted for it: this is the next call. A new card, as the
    // key's old one was closed.
    phone.send(&notification("k1", "Bob", "hi")).await;
    let again = desktop.next_notification().await;
    assert_eq!((again.summary.as_str(), again.replaces), ("Bob", 0));
}

#[tokio::test]
async fn a_low_phone_battery_is_shown_once() {
    let window = Duration::from_secs(30);
    let fake = Arc::new(FakeDesktop::default());
    let Some(mut desktop) = NotifyingDesktop::start_with(window, fake).await else {
        return;
    };
    let mut phone = desktop.phone().await;
    phone.send(&battery(16, false)).await;
    phone.send(&battery(15, false)).await;
    let notice = desktop.next_notification().await;
    assert_eq!(notice.summary, "phone: battery at 15%");

    // Lower, and again after a reconnect: not repeated, as the next
    // notification shows.
    phone.send(&battery(14, false)).await;
    phone.reconnect(desktop.addr).await;
    phone.send(&battery(14, false)).await;
    phone.send(&battery(14, true)).await;
    phone.send(&battery(13, false)).await;
    let notice = desktop.next_notification().await;
    assert_eq!(notice.summary, "phone: battery at 13%");
}

#[tokio::test]
async fn what_the_user_does_with_a_card_reaches_the_phone() {
    let fake = Arc::new(FakeDesktop::default());
    let window = Duration::from_secs(30);
    let Some(mut desktop) = NotifyingDesktop::start_with(window, fake.clone()).await else {
        return;
    };
    let mut phone = desktop.phone().await;
    let emitter = desktop.emitter.clone();
    let closed = |id, reason| FakeNotifications::notification_closed(&emitter, id, reason);

    // Expired, and taken off at once (as Omarchy does in Do Not Disturb):
    // neither is a dismissal.
    phone.send(&notification("expires", "a", "b")).await;
    let expires = desktop.next_notification().await;
    phone.send(&notification("unseen", "a", "b")).await;
    let unseen = desktop.next_notification().await;
    closed(expires.id, 1).await.unwrap();
    closed(unseen.id, 2).await.unwrap();

    phone.send(&notification("acted", "a", "b")).await;
    let acted = desktop.next_notification().await;
    phone.send(&notification("dismissed", "a", "b")).await;
    let dismissed = desktop.next_notification().await;

    // Locked: no content, no actions.
    fake.lock(true);
    let mut secret = notification("secret", "Ann", "the secret");
    secret.actions = vec![action(0, "Reply")];
    phone.send(&secret).await;
    let private = desktop.next_notification().await;
    fake.lock(false);
    assert_eq!(private.summary, "Chat: new notification");
    assert_eq!(private.body, "");
    assert!(private.actions.is_empty());

    // Signals are handled in order, so what the phone gets proves what was
    // not sent in between.
    tokio::time::sleep(omnilinkd::notifications::UNSEEN).await;
    FakeNotifications::action_invoked(&emitter, acted.id, "a7")
        .await
        .unwrap();
    // A server closes the card after an action: not a dismissal.
    closed(acted.id, 2).await.unwrap();
    // Dismissing the content-free card does not dismiss the real one.
    closed(private.id, 2).await.unwrap();
    closed(dismissed.id, 2).await.unwrap();
    let invoked: v1::NotificationActionInvoked = phone.receive().await;
    assert_eq!((invoked.key.as_str(), invoked.index), ("acted", 7));
    let gone: v1::NotificationDismissed = phone.receive().await;
    assert_eq!(gone.key, "dismissed");

    // The session ends: its cards are closed.
    phone.send(&notification("left", "a", "b")).await;
    let left = desktop.next_notification().await;
    drop(phone);
    assert!(matches!(desktop.next_call().await, Call::Close(id) if id == left.id));
}

#[tokio::test]
async fn notifications_from_a_locked_screen_show_in_full_after_unlocking() {
    let fake = Arc::new(FakeDesktop::default());
    let window = Duration::from_secs(30);
    let Some(mut desktop) = NotifyingDesktop::start_with(window, fake.clone()).await else {
        return;
    };
    let mut phone = desktop.phone().await;
    let emitter = desktop.emitter.clone();
    let max = omnilinkd::notifications::MAX_HELD;

    fake.lock(true);
    let mut ids = Vec::new();
    for i in 0..max + 2 {
        let mut message = notification(&format!("k{i}"), &format!("Ann {i}"), "hi");
        message.actions = vec![action(1, "Mark as read")];
        phone.send(&message).await;
        let card = desktop.next_notification().await;
        assert_eq!(
            (&*card.summary, &*card.body),
            ("Chat: new notification", "")
        );
        ids.push(card.id);
    }
    // An update while locked counts as the newest; one read on the phone is
    // not shown again. The card of another expires, which loses nothing.
    phone.send(&notification("k5", "Ann 5", "edited")).await;
    assert_eq!(desktop.next_notification().await.body, "");
    phone
        .send(&v1::NotificationDismissed { key: "k6".into() })
        .await;
    assert!(matches!(desktop.next_call().await, Call::Close(id) if id == ids[6]));
    FakeNotifications::notification_closed(&emitter, ids[7], 1)
        .await
        .unwrap();
    // Still locked after a look at the lock: nothing.
    tokio::time::sleep(Duration::from_millis(2500)).await;
    assert!(desktop.calls.try_recv().is_err());

    fake.lock(false);
    let mut shown = Vec::new();
    for _ in 0..max - 1 {
        let card = desktop.next_notification().await;
        // In place of its card, unless that has expired.
        let i: usize = card.summary["Ann ".len()..].parse().unwrap();
        assert_eq!(card.replaces, if i == 7 { 0 } else { ids[i] });
        if i != 5 {
            assert_eq!(card.actions, ["a1", "Mark as read"]);
        }
        shown.push((i, card.body));
    }
    let mut expected: Vec<_> = [2, 3, 4, 7, 8, 9, 10, 11]
        .map(|i| (i, "hi".to_string()))
        .into();
    expected.push((5, "edited".into()));
    assert_eq!(shown, expected);

    // The phone's connection drops, and the screen is unlocked before it is
    // back: held until then, without what was read on the phone meanwhile.
    let get_ready = async |phone: &mut Phone, desktop: &mut NotifyingDesktop| {
        fake.lock(true);
        phone.send(&notification("read", "Ann", "read")).await;
        phone.send(&notification("kept", "Ann", "kept")).await;
        desktop.next_notification().await;
        let last = desktop.next_notification().await.id;
        phone.conn = Connection::connect(&phone.identity, "phone", desktop.addr)
            .await
            .unwrap();
        // All cards are closed with the session, in any order.
        while !matches!(desktop.next_call().await, Call::Close(id) if id == last) {}
        tokio::time::sleep(Duration::from_millis(300)).await;
        while desktop.calls.try_recv().is_ok() {}
    };
    let quiet = async |desktop: &mut NotifyingDesktop| {
        tokio::time::sleep(Duration::from_millis(2500)).await;
        while let Ok(call) = desktop.calls.try_recv() {
            assert!(matches!(call, Call::Close(_)), "{call:?}");
        }
    };
    get_ready(&mut phone, &mut desktop).await;
    phone.reconnect(desktop.addr).await;
    phone
        .send(&v1::NotificationDismissed { key: "read".into() })
        .await;
    fake.lock(false);
    let kept = desktop.next_notification().await;
    assert_eq!((kept.replaces, &*kept.body), (0, "kept"));
    // Once.
    quiet(&mut desktop).await;

    get_ready(&mut phone, &mut desktop).await;
    fake.lock(false);
    quiet(&mut desktop).await;
    // Unpaired, then paired anew: nothing of before.
    desktop.daemon.unpair(&phone.id).unwrap();
    quiet(&mut desktop).await;
    let registry = &desktop.daemon.registry;
    registry.trust(&phone.id, "phone").unwrap();
    phone.reconnect(desktop.addr).await;
    quiet(&mut desktop).await;
}

#[tokio::test]
async fn a_typed_reply_reaches_the_phone_or_the_user_hears_why_not() {
    let fake = Arc::new(FakeDesktop::default());
    let window = Duration::from_secs(30);
    let Some(mut desktop) = NotifyingDesktop::start_with(window, fake.clone()).await else {
        return;
    };
    let mut phone = desktop.phone().await;
    let emitter = desktop.emitter.clone();
    let press = |id| FakeNotifications::action_invoked(&emitter, id, "r4");
    let mut message = notification("k", "Ann", "hi");
    message.actions = (0..3).map(|i| action(i, &format!("Do {i}"))).collect();
    message.reply = Some(action(4, "Reply"));

    // Nowhere to type: no Reply button.
    fake.no_ask
        .store(true, std::sync::atomic::Ordering::Relaxed);
    phone.send(&message).await;
    let card = desktop.next_notification().await;
    assert_eq!(card.actions, ["a0", "Do 0", "a1", "Do 1", "a2", "Do 2"]);
    fake.no_ask
        .store(false, std::sync::atomic::Ordering::Relaxed);

    // Reply comes first. Cancelled: nothing is sent, as what the phone gets
    // next shows.
    phone.send(&message).await;
    let card = desktop.next_notification().await;
    assert_eq!(card.actions, ["r4", "Reply", "a0", "Do 0", "a1", "Do 1"]);
    press(card.id).await.unwrap();
    timeout(Duration::from_secs(5), async {
        while fake.asked.lock().unwrap().is_empty() {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("not asked");
    assert_eq!(*fake.asked.lock().unwrap(), ["Reply to Ann"]);

    // Typed, and refused by the phone: the user is told, with the text.
    *fake.typed.lock().unwrap() = Some("on <my> way".into());
    phone.send(&message).await;
    press(desktop.next_notification().await.id).await.unwrap();
    let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    let reply: v1::NotificationReply = wire::unpack(&envelope).unwrap();
    assert_eq!(
        (reply.key.as_str(), reply.index, reply.text.as_str()),
        ("k", 4, "on <my> way")
    );
    let refusal = v1::Error {
        code: v1::ErrorCode::Invalid as i32,
        message: "it is gone".into(),
    };
    let request = &envelope.message_id;
    phone.conn.reply(request, &refusal).await.unwrap();
    let notice = desktop.next_notification().await;
    assert_eq!(notice.summary, "Reply to Ann may not have been sent");
    assert_eq!(
        notice.body,
        "The phone refused it: it is gone\nYou wrote: on &lt;my&gt; way"
    );

    // Confirmed: nothing more is said, as the next card shows.
    phone.send(&message).await;
    press(desktop.next_notification().await.id).await.unwrap();
    let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    let request = &envelope.message_id;
    let replied = v1::NotificationReplied {};
    phone.conn.reply(request, &replied).await.unwrap();
    phone.send(&message).await;
    let card = desktop.next_notification().await;
    assert_eq!(card.summary, "Ann");

    // The phone goes away before confirming.
    press(card.id).await.unwrap();
    phone.conn.receive_envelope(&phone.registry).await.unwrap();
    drop(phone);
    let notice = desktop.next_notification().await;
    assert_eq!(
        notice.body,
        "The phone disconnected.\nYou wrote: on &lt;my&gt; way"
    );
}

// ---------- File transfer (2.3) and the screenshot (2.4) ----------

/// Deterministic, not repetitive enough to hide an offset mistake.
fn bytes(len: usize) -> Vec<u8> {
    (0..len).map(|i| (i * 7 + i / 251) as u8).collect()
}

fn sha256(data: &[u8]) -> Vec<u8> {
    use sha2::Digest;
    sha2::Sha256::digest(data).to_vec()
}

fn offer(id: &str, name: &str, data: &[u8]) -> v1::FileOffer {
    v1::FileOffer {
        transfer_id: id.into(),
        name: name.into(),
        size: data.len() as u64,
        sha256: sha256(data),
        mime_type: String::new(),
        photo: false,
        theme: None,
        wallpaper: false,
        clipboard: false,
    }
}

fn listing(dir: &std::path::Path) -> Vec<String> {
    let mut names: Vec<String> = std::fs::read_dir(dir)
        .map(|entries| {
            entries
                .map(|e| e.unwrap().file_name().into_string().unwrap())
                .collect()
        })
        .unwrap_or_default();
    names.sort();
    names
}

type DataStream = tokio_rustls::client::TlsStream<tokio::net::TcpStream>;

/// A data connection from `identity` for a transfer, as the phone opens it.
async fn open_data(identity: &Identity, addr: SocketAddr, id: &str, offset: u64) -> DataStream {
    Connection::connect(identity, "phone", addr)
        .await
        .unwrap()
        .open_transfer(id, offset)
        .await
        .unwrap()
}

/// The daemon closed the connection without serving it.
async fn closed(stream: &mut DataStream) {
    use tokio::io::AsyncReadExt;
    let mut byte = [0u8; 1];
    let read = timeout(Duration::from_secs(5), stream.read(&mut byte))
        .await
        .expect("the connection stayed open");
    assert!(matches!(read, Ok(0) | Err(_)), "got data: {read:?}");
}

/// The phone offers `data` and checks it was accepted at `offset`.
async fn offer_accepted(phone: &mut Phone, id: &str, name: &str, data: &[u8], offset: u64) {
    phone.conn.send(&offer(id, name, data)).await.unwrap();
    let response: v1::FileResponse = phone.receive().await;
    assert!(response.accepted, "{}", response.reason);
    assert_eq!(response.transfer_id, id);
    assert_eq!(response.offset, offset);
}

/// Sends `data` from `offset` over a new data connection.
async fn upload(phone: &Phone, addr: SocketAddr, id: &str, data: &[u8], offset: usize) {
    use tokio::io::AsyncWriteExt;
    let mut stream = open_data(&phone.identity, addr, id, offset as u64).await;
    for chunk in data[offset..].chunks(1024 * 1024) {
        stream.write_all(chunk).await.unwrap();
    }
    stream.shutdown().await.unwrap();
}

/// The next `TransferEnded` for `id`, as (ok, error); checks that progress
/// reached the total first.
async fn transfer_ended(
    events: &mut tokio::sync::broadcast::Receiver<Event>,
    id: &str,
) -> (bool, String) {
    let mut last = None;
    loop {
        match next_event(events).await {
            Event::TransferProgress {
                transfer_id,
                done,
                total,
                ..
            } if transfer_id == id => last = Some((done, total)),
            Event::TransferEnded {
                transfer_id,
                ok,
                error,
                ..
            } if transfer_id == id => {
                if ok {
                    let (done, total) = last.expect("no progress");
                    assert_eq!(done, total);
                }
                return (ok, error);
            }
            _ => {}
        }
    }
}

#[tokio::test]
async fn file_from_phone_is_saved() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let mut events = desktop.subscribe();
    let data = bytes(300_000);

    offer_accepted(&mut phone, "t1", "photo.jpg", &data, 0).await;
    // Only the hidden partial file until it is complete and checked.
    assert_eq!(listing(&fake.downloads), [".photo.jpg.omnilink-partial"]);
    upload(&phone, addr, "t1", &data, 0).await;
    let done: v1::FileDone = phone.receive().await;
    assert!(done.ok, "{}", done.error);
    assert_eq!(done.transfer_id, "t1");
    assert_eq!(listing(&fake.downloads), ["photo.jpg"]);
    assert_eq!(
        std::fs::read(fake.downloads.join("photo.jpg")).unwrap(),
        data
    );
    assert_eq!(
        transfer_ended(&mut events, "t1").await,
        (true, String::new())
    );

    // The same offer again gets its result again, not a second copy.
    phone
        .conn
        .send(&offer("t1", "photo.jpg", &data))
        .await
        .unwrap();
    assert!(phone.receive::<v1::FileDone>().await.ok);
    assert_eq!(listing(&fake.downloads), ["photo.jpg"]);
    // A finished transfer takes no data connection; a late cancel is fine.
    closed(&mut open_data(&phone.identity, addr, "t1", 0).await).await;
    phone
        .send(&v1::FileCancel {
            transfer_id: "t1".into(),
        })
        .await;

    // Bad control messages get Error{INVALID}; the session stays.
    for bad in [
        offer("", "x", b"x"),
        v1::FileOffer {
            sha256: vec![1, 2],
            ..offer("t2", "x", b"x")
        },
    ] {
        phone.conn.send(&bad).await.unwrap();
        let error: v1::Error = phone.receive().await;
        assert_eq!(error.code(), v1::ErrorCode::Invalid);
    }
    let unknown = v1::FileResponse {
        transfer_id: "nope".into(),
        accepted: true,
        ..Default::default()
    };
    phone.conn.send(&unknown).await.unwrap();
    assert_eq!(
        phone.receive::<v1::Error>().await.code(),
        v1::ErrorCode::Invalid
    );
    phone
        .conn
        .send(&v1::FileCancel {
            transfer_id: "nope".into(),
        })
        .await
        .unwrap();
    assert_eq!(
        phone.receive::<v1::Error>().await.code(),
        v1::ErrorCode::Invalid
    );
    phone.conn.ping(&phone.registry).await.unwrap();

    // Too big for the disk: refused with a reason, nothing left behind.
    let huge = v1::FileOffer {
        size: u64::MAX / 2,
        ..offer("t3", "huge.iso", b"")
    };
    phone.conn.send(&huge).await.unwrap();
    let response: v1::FileResponse = phone.receive().await;
    assert!(!response.accepted);
    assert_eq!(response.reason, "not enough space");
    assert_eq!(listing(&fake.downloads), ["photo.jpg"]);
}

#[tokio::test]
async fn photo_from_phone_goes_to_the_photo_folder() {
    let (_desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let data = bytes(50_000);
    let photo = v1::FileOffer {
        photo: true,
        ..offer("p1", "IMG_0001.jpg", &data)
    };
    phone.conn.send(&photo).await.unwrap();
    assert!(phone.receive::<v1::FileResponse>().await.accepted);
    upload(&phone, addr, "p1", &data, 0).await;
    assert!(phone.receive::<v1::FileDone>().await.ok);
    let photos = fake.downloads.with_file_name("Photos");
    assert_eq!(listing(&photos), ["IMG_0001.jpg"]);
    assert_eq!(std::fs::read(photos.join("IMG_0001.jpg")).unwrap(), data);
    assert!(listing(&fake.downloads).is_empty());
}

// ---------- Theme from a photo (7.4) ----------

fn theme_offer(id: &str, data: &[u8], colors: &[&str]) -> v1::FileOffer {
    v1::FileOffer {
        theme: Some(v1::PhotoTheme {
            colors: colors.iter().map(|c| c.to_string()).collect(),
        }),
        ..offer(id, "IMG_0002.jpg", data)
    }
}

/// The next message that is not a `RemoteInputState` (the lock poll may
/// send one at any time while the settings change).
async fn next_skipping_state<M: olp::Message + olp::Name + Default>(phone: &mut Phone) -> M {
    use olp::Name;
    loop {
        let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
        if envelope.message_type != v1::RemoteInputState::full_name() {
            return wire::unpack(&envelope).unwrap();
        }
    }
}

async fn theme_refused(phone: &mut Phone, offer: v1::FileOffer) -> String {
    phone.conn.send(&offer).await.unwrap();
    let response: v1::FileResponse = next_skipping_state(phone).await;
    assert!(!response.accepted);
    response.reason
}

/// Offers, uploads and returns the FileDone.
async fn theme_sent(phone: &mut Phone, addr: SocketAddr, id: &str, data: &[u8]) -> v1::FileDone {
    phone
        .conn
        .send(&theme_offer(id, data, &["#2b1d3a", "#f08a4b"]))
        .await
        .unwrap();
    let response: v1::FileResponse = next_skipping_state(phone).await;
    assert!(response.accepted, "{}", response.reason);
    upload(phone, addr, id, data, 0).await;
    next_skipping_state(phone).await
}

#[tokio::test]
async fn a_photo_becomes_the_theme_when_remote_input_is_allowed() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let mut jpeg = vec![0xff, 0xd8, 0xff];
    jpeg.extend(bytes(200_000));
    let colors = ["#2b1d3a", "#f08a4b"];

    assert_eq!(
        theme_refused(&mut phone, theme_offer("t1", &jpeg, &colors)).await,
        "off"
    );
    omnilinkd::input::set(&desktop, &phone.id, true)
        .await
        .unwrap();
    fake.lock(true);
    assert_eq!(
        theme_refused(&mut phone, theme_offer("t2", &jpeg, &colors)).await,
        "locked"
    );
    fake.lock(false);
    for bad in [&[][..], &["#ABCDEF"], &["red"], &["#000000"; 9]] {
        let reason = theme_refused(&mut phone, theme_offer("t3", &jpeg, bad)).await;
        assert_eq!(reason, "invalid colours", "{bad:?}");
    }
    let huge = v1::FileOffer {
        size: 20 * 1024 * 1024 + 1,
        ..theme_offer("t4", &jpeg, &colors)
    };
    assert_eq!(
        theme_refused(&mut phone, huge).await,
        "the photo is too large"
    );
    assert!(fake.themes.lock().unwrap().is_empty());

    let done = theme_sent(&mut phone, addr, "t5", &jpeg).await;
    assert!(done.ok, "{}", done.error);
    let (toml, photo) = fake.themes.lock().unwrap().pop().unwrap();
    assert_eq!(photo, jpeg);
    assert!(toml.starts_with("# Made by OmniLink from a photo\n"));
    for key in [
        "mode",
        "accent",
        "selection",
        "background",
        "foreground",
        "brown",
        "bright_magenta",
    ] {
        assert!(
            toml.contains(&format!("\n{key} = \"")),
            "{key} missing: {toml}"
        );
    }
    // Nowhere the user would see it, and gone once applied.
    assert!(listing(&fake.downloads).is_empty());
    assert!(listing(&fake.downloads.with_file_name("Photos")).is_empty());
    assert!(listing(fake.theme_dir.as_ref().unwrap()).is_empty());

    // Not a JPEG: no theme.
    let done = theme_sent(&mut phone, addr, "t6", &bytes(1000)).await;
    assert!(!done.ok);
    assert_eq!(done.error, "theme not applied: the photo is not a JPEG");
    assert!(fake.themes.lock().unwrap().is_empty());

    // The desktop could not switch.
    *fake.theme_error.lock().unwrap() = Some("Theme 'x' does not exist".into());
    let done = theme_sent(&mut phone, addr, "t7", &jpeg).await;
    assert!(!done.ok);
    assert_eq!(done.error, "theme not applied: Theme 'x' does not exist");
    assert!(listing(fake.theme_dir.as_ref().unwrap()).is_empty());
}

#[tokio::test]
async fn no_photo_theme_without_themes() {
    let fake = Arc::new(FakeDesktop {
        theme_dir: None,
        ..Default::default()
    });
    let (desktop, addr) = start_with(
        Some(approver(Arc::default(), true)),
        fake.clone(),
        presence::GRACE,
    )
    .await;
    let mut phone = Phone::connect(addr).await;
    omnilinkd::input::set(&desktop, &phone.id, true)
        .await
        .unwrap();
    let offer = theme_offer("t1", b"\xff\xd8\xff", &["#ffffff"]);
    assert_eq!(theme_refused(&mut phone, offer).await, "unsupported");
}

#[tokio::test]
async fn desktop_browses_the_phones_photos() {
    let icons = temp_dir().join("icons");
    let fake = Arc::new(FakeDesktop {
        icons: Some(icons.clone()),
        ..Default::default()
    });
    let (desktop, addr) =
        start_with(Some(approver(Arc::default(), true)), fake, presence::GRACE).await;
    let mut phone = Phone::connect(addr).await;
    let id = phone.id.clone();

    // A page: the limit is capped, thumbnails land as files named by id.
    let asking = tokio::spawn({
        let (desktop, id) = (desktop.clone(), id.clone());
        async move { omnilinkd::photos::list(&desktop, &id, 0, 500).await }
    });
    let request = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    let asked: v1::PhotoListRequest = olp::Message::decode(&request.payload[..]).unwrap();
    assert_eq!(
        (asked.before_id, asked.limit),
        (0, omnilinkd::photos::MAX_PAGE)
    );
    let page = v1::PhotoList {
        photos: vec![
            v1::PhotoEntry {
                id: 42,
                name: "../IMG_1.jpg".into(),
                taken_ms: 1_765_000_000_000,
                size: 3_000_000,
                thumbnail: b"jpeg".to_vec(),
            },
            v1::PhotoEntry {
                id: 41,
                name: "IMG_0.jpg".into(),
                ..Default::default()
            },
        ],
    };
    phone.conn.reply(&request.message_id, &page).await.unwrap();
    let listed = asking.await.unwrap().unwrap();
    let thumb = icons.with_file_name("photos").join(&id[..8]).join("42.jpg");
    assert_eq!(
        listed,
        [
            (
                42,
                "../IMG_1.jpg".into(),
                1_765_000_000_000,
                3_000_000,
                thumb.to_string_lossy().into_owned()
            ),
            (41, "IMG_0.jpg".into(), 0, 0, String::new()),
        ]
    );
    assert_eq!(std::fs::read(&thumb).unwrap(), b"jpeg");

    // Browsing off on the phone: its Error is the answer.
    let asking = tokio::spawn({
        let (desktop, id) = (desktop.clone(), id.clone());
        async move { omnilinkd::photos::list(&desktop, &id, 41, 10).await }
    });
    let request = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    let refusal = v1::Error {
        code: v1::ErrorCode::Invalid as i32,
        message: "browsing is off".into(),
    };
    phone
        .conn
        .reply(&request.message_id, &refusal)
        .await
        .unwrap();
    let refused = asking.await.unwrap().unwrap_err();
    assert_eq!(
        format!("{refused:#}"),
        "The phone refused it: browsing is off"
    );

    // Fetching asks for that photo; it then comes as a file transfer.
    omnilinkd::photos::fetch(&desktop, &id, 42).await.unwrap();
    let wanted: v1::PhotoRequest = phone.receive().await;
    assert_eq!(wanted.id, 42);
}

#[tokio::test]
async fn checksum_mismatch_leaves_no_file() {
    let (_desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let data = bytes(10_000);
    let mut bad = offer("t1", "a.bin", &data);
    bad.sha256 = sha256(b"something else");
    phone.conn.send(&bad).await.unwrap();
    assert!(phone.receive::<v1::FileResponse>().await.accepted);
    upload(&phone, addr, "t1", &data, 0).await;
    let done: v1::FileDone = phone.receive().await;
    assert!(!done.ok);
    assert_eq!(done.error, "checksum mismatch");
    assert!(listing(&fake.downloads).is_empty());
}

#[tokio::test]
async fn names_are_made_safe_and_never_overwrite() {
    let (_desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    std::fs::create_dir_all(&fake.downloads).unwrap();
    std::fs::write(fake.downloads.join("a.txt"), "mine").unwrap();

    for (id, name, data) in [
        ("t1", "a.txt", &b"first"[..]),
        ("t2", "../../a.txt", b"second"),
        ("t3", "../../../evil.sh", b"third"),
        ("t4", "..", b"fourth"),
        ("t5", ".hidden", b"fifth"),
    ] {
        offer_accepted(&mut phone, id, name, data, 0).await;
        upload(&phone, addr, id, data, 0).await;
        assert!(phone.receive::<v1::FileDone>().await.ok);
    }
    assert_eq!(
        listing(&fake.downloads),
        [
            "a (1).txt",
            "a (2).txt",
            "a.txt",
            "evil.sh",
            "file",
            "hidden"
        ]
    );
    let read = |name: &str| std::fs::read_to_string(fake.downloads.join(name)).unwrap();
    assert_eq!(read("a.txt"), "mine");
    assert_eq!(read("a (1).txt"), "first");
    assert_eq!(read("a (2).txt"), "second");
    // Nothing escaped the download folder.
    assert_eq!(listing(fake.downloads.parent().unwrap()), ["Downloads"]);
}

#[tokio::test]
async fn cancel_midway_deletes_the_partial() {
    use tokio::io::AsyncWriteExt;
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let mut events = desktop.subscribe();
    let data = bytes(4 * 1024 * 1024);
    offer_accepted(&mut phone, "t1", "big.bin", &data, 0).await;
    let mut stream = open_data(&phone.identity, addr, "t1", 0).await;
    stream.write_all(&data[..1024 * 1024]).await.unwrap();
    stream.flush().await.unwrap();

    phone
        .send(&v1::FileCancel {
            transfer_id: "t1".into(),
        })
        .await;
    assert_eq!(
        transfer_ended(&mut events, "t1").await,
        (false, "cancelled on the phone".into())
    );
    assert!(listing(&fake.downloads).is_empty());
    // The daemon closed the data connection.
    closed(&mut stream).await;
}

#[tokio::test]
async fn interrupted_transfer_resumes() {
    use tokio::io::AsyncWriteExt;
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let mut events = desktop.subscribe();
    let data = bytes(1_000_000);
    let part = 400_000;
    offer_accepted(&mut phone, "t1", "video.mp4", &data, 0).await;
    let mut stream = open_data(&phone.identity, addr, "t1", 0).await;
    stream.write_all(&data[..part]).await.unwrap();
    stream.flush().await.unwrap();
    // The Wi-Fi drops: no clean close.
    drop(stream);
    let partial = fake.downloads.join(".video.mp4.omnilink-partial");
    timeout(Duration::from_secs(5), async {
        while std::fs::metadata(&partial).map(|m| m.len()).ok() != Some(part as u64) {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("the partial file never reached the bytes sent");

    // The phone offers it again on a new session and continues from there.
    phone.reconnect(addr).await;
    offer_accepted(&mut phone, "t1", "video.mp4", &data, part as u64).await;
    // Only at the accepted offset.
    closed(&mut open_data(&phone.identity, addr, "t1", 0).await).await;
    upload(&phone, addr, "t1", &data, part).await;
    let done: v1::FileDone = phone.receive().await;
    assert!(done.ok, "{}", done.error);
    assert_eq!(
        std::fs::read(fake.downloads.join("video.mp4")).unwrap(),
        data
    );
    assert_eq!(listing(&fake.downloads), ["video.mp4"]);
    assert_eq!(
        transfer_ended(&mut events, "t1").await,
        (true, String::new())
    );
}

#[tokio::test]
async fn data_connections_need_a_paired_device_and_its_transfer() {
    let (_desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let mut other = Phone::connect(addr).await;
    let data = bytes(5_000);
    offer_accepted(&mut phone, "t1", "a.bin", &data, 0).await;

    // An unpaired device, even with a real transfer id.
    let (stranger, _) = self::phone();
    closed(&mut open_data(&stranger, addr, "t1", 0).await).await;
    // Another paired device naming this phone's transfer.
    closed(&mut open_data(&other.identity, addr, "t1", 0).await).await;
    // An unknown transfer.
    closed(&mut open_data(&phone.identity, addr, "t9", 0).await).await;
    other.conn.ping(&other.registry).await.unwrap();

    // The transfer itself is untouched.
    upload(&phone, addr, "t1", &data, 0).await;
    assert!(phone.receive::<v1::FileDone>().await.ok);
    assert_eq!(listing(&fake.downloads), ["a.bin"]);
}

#[tokio::test]
async fn twenty_megabytes_stream_through() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let mut events = desktop.subscribe();
    let data = bytes(20 * 1024 * 1024);
    offer_accepted(&mut phone, "t1", "large.bin", &data, 0).await;
    upload(&phone, addr, "t1", &data, 0).await;
    let done: v1::FileDone = timeout(Duration::from_secs(60), phone.receive())
        .await
        .unwrap();
    assert!(done.ok, "{}", done.error);
    assert_eq!(
        transfer_ended(&mut events, "t1").await,
        (true, String::new())
    );
    let saved = std::fs::read(fake.downloads.join("large.bin")).unwrap();
    assert!(saved == data);
}

#[tokio::test]
async fn received_file_is_announced_with_open_and_show() {
    let fake = Arc::new(FakeDesktop::default());
    let Some(mut desktop) =
        NotifyingDesktop::start_with(Duration::from_secs(30), fake.clone()).await
    else {
        return;
    };
    let mut phone = desktop.phone().await;
    let addr = desktop.addr;
    offer_accepted(&mut phone, "t1", "notes.txt", b"hello", 0).await;
    upload(&phone, addr, "t1", b"hello", 0).await;
    assert!(phone.receive::<v1::FileDone>().await.ok);
    let card = desktop.next_notification().await;
    assert_eq!(card.summary, "Received notes.txt from phone");
    assert_eq!(card.actions, ["open", "Open", "show", "Show"]);

    let path = fake.downloads.join("notes.txt");
    FakeNotifications::action_invoked(&desktop.emitter, card.id, "open")
        .await
        .unwrap();
    FakeNotifications::action_invoked(&desktop.emitter, card.id, "show")
        .await
        .unwrap();
    // Open asks how; Show goes straight to the folder.
    let expected = [
        format!("asked: {}", path.display()),
        fake.downloads.display().to_string(),
    ];
    timeout(Duration::from_secs(5), async {
        while fake.opened() != expected {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("the file and its folder were not opened");

    // Locked: still saved, but the card does not name it.
    fake.lock(true);
    offer_accepted(&mut phone, "t2", "secret.pdf", b"x", 0).await;
    upload(&phone, addr, "t2", b"x", 0).await;
    assert!(phone.receive::<v1::FileDone>().await.ok);
    let card = desktop.next_notification().await;
    assert_eq!(card.summary, "Received a file from phone");
    assert!(fake.downloads.join("secret.pdf").exists());
}

#[tokio::test]
async fn only_a_placed_file_is_signalled_as_received() {
    use futures_util::StreamExt;
    let fake = Arc::new(FakeDesktop::default());
    let Some(desktop) = NotifyingDesktop::start_with(Duration::from_secs(30), fake.clone()).await
    else {
        return;
    };
    let mut phone = desktop.phone().await;
    let addr = desktop.addr;
    let rule = format!("type='signal',interface='{IFACE}'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), &desktop.client, None)
        .await
        .unwrap();

    // A checksum mismatch and a cancel end without FileReceived; a placed
    // file ends with it, carrying the phone's id and nothing else.
    let mut bad = offer("t1", "a.bin", b"hello");
    bad.sha256 = sha256(b"something else");
    phone.conn.send(&bad).await.unwrap();
    assert!(phone.receive::<v1::FileResponse>().await.accepted);
    upload(&phone, addr, "t1", b"hello", 0).await;
    assert!(!phone.receive::<v1::FileDone>().await.ok);
    offer_accepted(&mut phone, "t2", "b.bin", b"hello", 0).await;
    phone
        .send(&v1::FileCancel {
            transfer_id: "t2".into(),
        })
        .await;
    offer_accepted(&mut phone, "t3", "c.bin", b"hello", 0).await;
    upload(&phone, addr, "t3", b"hello", 0).await;

    let mut seen = Vec::new();
    let received = timeout(Duration::from_secs(10), async {
        loop {
            let message = signals.next().await.unwrap().unwrap();
            let member = message.header().member().unwrap().to_string();
            match member.as_str() {
                "TransferEnded" => seen.push(member),
                "FileReceived" => return message,
                _ => {}
            }
        }
    })
    .await
    .expect("FileReceived not emitted");
    assert_eq!(seen.len(), 3, "FileReceived before the placed file's end");
    let args: (String,) = received.body().deserialize().unwrap();
    assert_eq!(args.0, phone.id);
}

/// Signals of the D-Bus API until `TransferEnded` for `id`: the progress
/// seen and (ok, error).
async fn transfer_signals(
    signals: &mut zbus::MessageStream,
    id: &str,
) -> (Vec<(u64, u64)>, bool, String) {
    let mut progress = Vec::new();
    loop {
        use futures_util::StreamExt;
        let message = timeout(Duration::from_secs(10), signals.next())
            .await
            .expect("no transfer signal")
            .unwrap()
            .unwrap();
        let member = message.header().member().unwrap().to_string();
        if !member.starts_with("Transfer") {
            continue;
        }
        let body = message.body();
        if member == "TransferProgress" {
            let (t, _, done, total): (String, String, u64, u64) = body.deserialize().unwrap();
            if t == id {
                progress.push((done, total));
            }
        } else {
            let (t, _, ok, error): (String, String, bool, String) = body.deserialize().unwrap();
            if t == id {
                return (progress, ok, error);
            }
        }
    }
}

#[tokio::test]
async fn send_file_over_dbus() {
    use tokio::io::AsyncReadExt;
    let fake = Arc::new(FakeDesktop::default());
    let Some(desktop) = NotifyingDesktop::start_with(Duration::from_secs(30), fake.clone()).await
    else {
        return;
    };
    let mut phone = desktop.phone().await;
    let client = desktop.client.clone();
    let rule = format!("type='signal',interface='{IFACE}'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), &client, None)
        .await
        .unwrap();
    let dir = temp_dir();
    let file = dir.join("report.pdf");
    let data = bytes(3 * 1024 * 1024 + 17);
    std::fs::write(&file, &data).unwrap();

    // Refused at once: unknown device, relative path, a folder, no file.
    let path = file.to_str().unwrap();
    let missing = dir.join("missing").to_string_lossy().into_owned();
    for (id, path) in [
        ("nobody", path),
        (phone.id.as_str(), "report.pdf"),
        (phone.id.as_str(), dir.to_str().unwrap()),
        (phone.id.as_str(), missing.as_str()),
    ] {
        assert!(
            call(&client, "SendFile", &(id, path)).await.is_err(),
            "{path}"
        );
    }

    let reply = call(&client, "SendFile", &(phone.id.as_str(), path))
        .await
        .unwrap();
    let transfer: String = reply.body().deserialize().unwrap();
    let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    let offered: v1::FileOffer = wire::unpack(&envelope).unwrap();
    assert_eq!(offered.transfer_id, transfer);
    assert_eq!(offered.name, "report.pdf");
    assert_eq!(offered.size, data.len() as u64);
    assert_eq!(offered.sha256, sha256(&data));

    // Resuming from what the phone already has.
    let have = 1_000_000;
    let accept = v1::FileResponse {
        transfer_id: transfer.clone(),
        accepted: true,
        offset: have,
        reason: String::new(),
    };
    phone
        .conn
        .reply(&envelope.message_id, &accept)
        .await
        .unwrap();
    // The phone opens the data connection and reads to the end.
    let mut stream = timeout(Duration::from_secs(5), async {
        loop {
            // The answer may still be on its way to the daemon.
            let mut stream = open_data(&phone.identity, desktop.addr, &transfer, have).await;
            let mut first = [0u8; 1];
            if let Ok(1) = stream.read(&mut first).await {
                return (stream, first[0]);
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap();
    let mut got = vec![stream.1];
    stream.0.read_to_end(&mut got).await.unwrap();
    assert!(got == data[have as usize..]);
    let done = v1::FileDone {
        transfer_id: transfer.clone(),
        ok: true,
        error: String::new(),
    };
    phone.conn.send(&done).await.unwrap();

    let (progress, ok, error) = transfer_signals(&mut signals, &transfer).await;
    assert!(ok, "{error}");
    let total = data.len() as u64;
    assert_eq!(progress.first(), Some(&(have, total)));
    assert_eq!(progress.last(), Some(&(total, total)));
    // Throttled: nowhere near one per chunk.
    assert!(progress.len() < 10, "{progress:?}");
}

/// The phone closes the data connection before its FileCancel goes out; the
/// user should read "cancelled", not "connection lost".
#[tokio::test]
async fn a_cancel_after_the_connection_closed_still_counts() {
    use tokio::io::AsyncReadExt;
    let (desktop, _fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    let mut events = desktop.subscribe();
    // More than the socket buffers hold, so the daemon is still writing.
    let file = temp_dir().join("big.bin");
    std::fs::File::create(&file)
        .unwrap()
        .set_len(24 * 1024 * 1024)
        .unwrap();

    for cancels in [true, false] {
        let transfer = omnilinkd::files::send(&desktop, &phone.id, &file)
            .await
            .unwrap();
        let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
        wire::unpack::<v1::FileOffer>(&envelope).unwrap();
        let accept = v1::FileResponse {
            transfer_id: transfer.clone(),
            accepted: true,
            offset: 0,
            reason: String::new(),
        };
        phone
            .conn
            .reply(&envelope.message_id, &accept)
            .await
            .unwrap();
        timeout(Duration::from_secs(5), async {
            loop {
                // The answer may still be on its way to the daemon.
                let mut stream = open_data(&phone.identity, addr, &transfer, 0).await;
                if let Ok(1) = stream.read(&mut [0u8; 1]).await {
                    return;
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await
        .unwrap();
        if cancels {
            tokio::time::sleep(Duration::from_millis(300)).await;
            let cancel = v1::FileCancel {
                transfer_id: transfer.clone(),
            };
            phone.send(&cancel).await;
        }
        let (ok, error) = transfer_ended(&mut events, &transfer).await;
        assert!(!ok);
        match cancels {
            true => assert_eq!(error, "cancelled on the phone"),
            false => assert!(error.starts_with("the connection was lost"), "{error}"),
        }
    }
}

#[tokio::test]
async fn screenshot_to_a_phone_without_file_transfer_fails_cleanly() {
    let fake = Arc::new(FakeDesktop::default());
    let Some(desktop) = NotifyingDesktop::start_with(Duration::from_secs(30), fake.clone()).await
    else {
        return;
    };
    let mut phone = desktop.phone().await;
    let client = desktop.client.clone();

    // No screenshot yet.
    assert!(
        call(&client, "SendScreenshot", &phone.id.as_str())
            .await
            .is_err()
    );
    std::fs::create_dir_all(&fake.screenshots).unwrap();
    let old = fake.screenshots.join("screenshot-old.png");
    std::fs::write(&old, "old").unwrap();
    let hour_ago = std::time::SystemTime::now() - Duration::from_secs(3600);
    std::fs::File::options()
        .write(true)
        .open(&old)
        .unwrap()
        .set_modified(hour_ago)
        .unwrap();
    std::fs::write(fake.screenshots.join("screenshot-new.png"), "new").unwrap();
    std::fs::write(fake.screenshots.join(".hidden-newer"), "no").unwrap();

    // `omnilinkd send-screenshot`, against a phone that predates 2.3.
    let cli = tokio::spawn(async move {
        omnilinkd::files::request(
            &client,
            omnilinkd::files::What::Screenshot,
            None,
            |_, _| {},
            std::future::pending(),
        )
        .await
    });
    let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    let offered: v1::FileOffer = wire::unpack(&envelope).unwrap();
    assert_eq!(offered.name, "screenshot-new.png");
    let unsupported = v1::Error {
        code: v1::ErrorCode::UnsupportedMessage as i32,
        message: "olp.v1.FileOffer".into(),
    };
    phone
        .conn
        .reply(&envelope.message_id, &unsupported)
        .await
        .unwrap();
    let error = timeout(Duration::from_secs(5), cli)
        .await
        .expect("the CLI hung")
        .unwrap()
        .unwrap_err();
    assert!(
        error.to_string().contains("does not support file transfer"),
        "{error:#}"
    );
    // The daemon did not answer the Error with another one.
    phone.got_nothing(&desktop.daemon).await;
}

#[tokio::test]
async fn cancel_while_hashing_offers_nothing() {
    use futures_util::StreamExt;
    let fake = Arc::new(FakeDesktop::default());
    let Some(desktop) = NotifyingDesktop::start_with(Duration::from_secs(30), fake.clone()).await
    else {
        return;
    };
    let mut phone = desktop.phone().await;
    let client = desktop.client.clone();
    let rule = format!("type='signal',interface='{IFACE}'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), &client, None)
        .await
        .unwrap();
    // Sparse: no disk used, but hashing it takes far longer than the cancel.
    let file = temp_dir().join("huge.bin");
    std::fs::File::create(&file)
        .unwrap()
        .set_len(1024 * 1024 * 1024)
        .unwrap();

    let path = file.to_str().unwrap();
    let reply = call(&client, "SendFile", &(phone.id.as_str(), path))
        .await
        .unwrap();
    let transfer: String = reply.body().deserialize().unwrap();
    call(&client, "CancelTransfer", &transfer).await.unwrap();
    let (progress, ok, error) = transfer_signals(&mut signals, &transfer).await;
    assert!(progress.is_empty());
    assert!(!ok);
    assert_eq!(error, "cancelled");
    // Ended once: no second TransferEnded once the hashing notices.
    let later = timeout(Duration::from_millis(500), async {
        while let Some(Ok(message)) = signals.next().await {
            let member = message.header().member().unwrap().to_string();
            if member.starts_with("Transfer") {
                return member;
            }
        }
        String::new()
    })
    .await;
    assert!(later.is_err(), "another signal: {later:?}");
    // The phone heard nothing: no offer, no FileCancel for it.
    phone.got_nothing(&desktop.daemon).await;
    assert!(call(&client, "CancelTransfer", &transfer).await.is_err());
    std::fs::remove_file(&file).unwrap();
}

/// Stands in for an MPRIS player: `org.mpris.MediaPlayer2.Player`, with
/// the methods it is asked for sent down `calls`. `Pause` and `Play` also
/// change its `PlaybackStatus`, as a real player's would.
struct FakePlayer {
    status: String,
    title: String,
    calls: tokio::sync::mpsc::UnboundedSender<String>,
}

#[zbus::interface(name = "org.mpris.MediaPlayer2.Player")]
impl FakePlayer {
    fn next(&self) {
        self.calls.send("Next".into()).unwrap();
    }

    fn play_pause(&self) {
        self.calls.send("PlayPause".into()).unwrap();
    }

    async fn pause(&mut self, #[zbus(signal_emitter)] emitter: SignalEmitter<'_>) {
        self.set("Pause", "Paused", &emitter).await;
    }

    async fn play(&mut self, #[zbus(signal_emitter)] emitter: SignalEmitter<'_>) {
        self.set("Play", "Playing", &emitter).await;
    }

    #[zbus(property)]
    fn playback_status(&self) -> String {
        self.status.clone()
    }

    #[zbus(property)]
    fn metadata(&self) -> std::collections::HashMap<String, zbus::OwnedVariant> {
        let owned = |value: zbus::Variant| value.try_into().unwrap();
        let artists = vec!["Ann".to_string(), "Bo".into()];
        std::collections::HashMap::from([
            ("xesam:title".into(), owned(self.title.clone().into())),
            ("xesam:artist".into(), owned(artists.into())),
            ("xesam:album".into(), owned("Album".into())),
        ])
    }

    #[zbus(property)]
    fn can_go_next(&self) -> bool {
        true
    }

    #[zbus(property)]
    fn can_pause(&self) -> bool {
        true
    }
}

impl FakePlayer {
    async fn set(&mut self, method: &str, status: &str, emitter: &SignalEmitter<'_>) {
        self.calls.send(method.into()).unwrap();
        self.status = status.into();
        self.playback_status_changed(emitter).await.unwrap();
    }
}

/// `org.mpris.MediaPlayer2`, for the player's name.
struct FakePlayerRoot;

#[zbus::interface(name = "org.mpris.MediaPlayer2")]
impl FakePlayerRoot {
    #[zbus(property)]
    fn identity(&self) -> &str {
        "Fake Player"
    }
}

fn media_control(enabled: bool) -> v1::MediaControl {
    v1::MediaControl { enabled }
}

fn media_command(action: v1::MediaAction) -> v1::MediaCommand {
    v1::MediaCommand {
        action: action as i32,
    }
}

#[tokio::test]
async fn media_control_follows_the_player() {
    let Some(bus) = Bus::start() else {
        eprintln!("dbus-daemon not installed; skipping");
        return;
    };
    let (calls, mut called) = tokio::sync::mpsc::unbounded_channel();
    let fake = FakePlayer {
        status: "Playing".into(),
        title: "Song".into(),
        calls,
    };
    let path = "/org/mpris/MediaPlayer2";
    let player = bus
        .connect()
        .name("org.mpris.MediaPlayer2.fake")
        .serve_at(path, fake)
        .serve_at(path, FakePlayerRoot)
        .build()
        .await
        .unwrap();
    let (desktop, _, addr) = clipboard_desktop().await;
    omnilinkd::media::attach(&desktop, bus.connect().build().await.unwrap());
    let mut phone = Phone::connect(addr).await;
    let mut other = Phone::connect(addr).await;

    // Off: commands are refused, nothing is pushed.
    phone
        .conn
        .send(&media_command(v1::MediaAction::Next))
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);

    // On: the state at once (the watcher may report the player a moment
    // after an inactive first state).
    phone.conn.send(&media_control(true)).await.unwrap();
    let mut state: v1::MediaState = phone.receive().await;
    if !state.active {
        state = phone.receive().await;
    }
    let expected = v1::MediaState {
        active: true,
        player: "Fake Player".into(),
        title: "Song".into(),
        artist: "Ann, Bo".into(),
        album: "Album".into(),
        playing: true,
        can_play: false,
        can_pause: true,
        can_go_next: true,
        can_go_previous: false,
    };
    assert_eq!(state, expected);

    // A change on the player is pushed, to the enabled phone only.
    let iface = player
        .object_server()
        .interface::<_, FakePlayer>(path)
        .await
        .unwrap();
    iface.get_mut().await.title = "Next song".into();
    let emitter = iface.signal_emitter();
    iface.get().await.metadata_changed(emitter).await.unwrap();
    let state: v1::MediaState = phone.receive().await;
    assert_eq!(state.title, "Next song");
    other.got_nothing(&desktop).await;

    // Commands reach the player; one it cannot do is ignored.
    phone.send(&media_command(v1::MediaAction::Previous)).await;
    phone.send(&media_command(v1::MediaAction::Next)).await;
    let call = timeout(Duration::from_secs(5), called.recv())
        .await
        .unwrap();
    assert_eq!(call.unwrap(), "Next");
    phone
        .conn
        .send(&media_command(v1::MediaAction::Unspecified))
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);

    // The player going away is pushed as no player.
    iface.get_mut().await.status = "Paused".into();
    drop(iface);
    drop(player);
    let mut state: v1::MediaState = phone.receive().await;
    while state.active {
        state = phone.receive().await;
    }
    assert_eq!(state, v1::MediaState::default());

    // Off again: refused, and the other phone, never on, is refused too.
    phone.send(&media_control(false)).await;
    phone
        .conn
        .send(&media_command(v1::MediaAction::PlayPause))
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    other.got_nothing(&desktop).await;
    assert!(called.try_recv().is_err());
}

fn call_state(in_call: bool) -> v1::CallState {
    v1::CallState { in_call }
}

/// The next `MediaState` whose `playing` is `playing`: the daemon has seen
/// the player change.
async fn playing(phone: &mut Phone, playing: bool) {
    while phone.receive::<v1::MediaState>().await.playing != playing {}
}

#[tokio::test]
async fn calls_pause_and_resume_the_player() {
    let Some(bus) = Bus::start() else {
        eprintln!("dbus-daemon not installed; skipping");
        return;
    };
    let (calls, mut called) = tokio::sync::mpsc::unbounded_channel();
    let fake = FakePlayer {
        status: "Playing".into(),
        title: "Song".into(),
        calls,
    };
    let path = "/org/mpris/MediaPlayer2";
    let player = bus
        .connect()
        .name("org.mpris.MediaPlayer2.fake")
        .serve_at(path, fake)
        .serve_at(path, FakePlayerRoot)
        .build()
        .await
        .unwrap();
    let iface = player
        .object_server()
        .interface::<_, FakePlayer>(path)
        .await
        .unwrap();
    // The user plays or pauses on the desktop.
    let user = |status: &'static str| {
        let iface = iface.clone();
        async move {
            iface.get_mut().await.status = status.into();
            let emitter = iface.signal_emitter();
            iface
                .get()
                .await
                .playback_status_changed(emitter)
                .await
                .unwrap();
        }
    };
    let mut next_call = async || {
        timeout(Duration::from_secs(5), called.recv())
            .await
            .unwrap()
            .unwrap()
    };
    let (desktop, _, addr) = clipboard_desktop().await;
    omnilinkd::media::attach(&desktop, bus.connect().build().await.unwrap());
    let mut phone = Phone::connect(addr).await;
    // Media control only to see what the daemon has seen of the player.
    // With it on, a push may come before a Pong, so `conn.send`.
    phone.conn.send(&media_control(true)).await.unwrap();
    playing(&mut phone, true).await;

    // A call pauses it, its end plays it again; repeats change nothing.
    phone.conn.send(&call_state(true)).await.unwrap();
    phone.conn.send(&call_state(true)).await.unwrap();
    assert_eq!(next_call().await, "Pause");
    playing(&mut phone, false).await;
    phone.conn.send(&call_state(false)).await.unwrap();
    phone.conn.send(&call_state(false)).await.unwrap();
    assert_eq!(next_call().await, "Play");
    playing(&mut phone, true).await;

    // Paused before the call: not played after it.
    user("Paused").await;
    playing(&mut phone, false).await;
    phone.conn.send(&call_state(true)).await.unwrap();
    phone.conn.send(&call_state(false)).await.unwrap();
    // Turning control on again answers with the (unchanged) state, after
    // the daemon handled both.
    phone.conn.send(&media_control(true)).await.unwrap();
    playing(&mut phone, false).await;
    user("Playing").await;
    playing(&mut phone, true).await;

    // The session ends mid-call: forgotten, not resumed, and the next
    // session's end of the call plays nothing either.
    phone.conn.send(&call_state(true)).await.unwrap();
    assert_eq!(next_call().await, "Pause");
    playing(&mut phone, false).await;
    let mut events = desktop.subscribe();
    let fresh = Connection::connect(&phone.identity, "phone", addr).await;
    drop(std::mem::replace(&mut phone.conn, fresh.unwrap()));
    assert_eq!(next_event(&mut events).await, Event::DevicesChanged);
    phone.conn.open_session(&phone.registry).await.unwrap();
    phone.send(&call_state(false)).await;
    // Only the next call's Pause follows.
    phone.conn.send(&media_control(true)).await.unwrap();
    user("Playing").await;
    playing(&mut phone, true).await;
    phone.conn.send(&call_state(true)).await.unwrap();
    assert_eq!(next_call().await, "Pause");
    assert!(called.try_recv().is_err());
}

#[tokio::test]
async fn ring_over_dbus() {
    let Some(desktop) = NotifyingDesktop::start(Duration::from_secs(30)).await else {
        return;
    };
    let mut phone = desktop.phone().await;
    let client = &desktop.client;
    let id = phone.id.clone();

    call(client, "Ring", &id).await.unwrap();
    assert!(phone.receive::<v1::RingPhone>().await.ring);
    call(client, "StopRinging", &id).await.unwrap();
    assert!(!phone.receive::<v1::RingPhone>().await.ring);
    // `omnilinkd ring [--stop] [ID]` calls the same methods.
    let name = omnilinkd::find::request(client, true, Some(&id[..8]))
        .await
        .unwrap();
    assert_eq!(name, "phone");
    assert!(phone.receive::<v1::RingPhone>().await.ring);
    omnilinkd::find::request(client, false, None).await.unwrap();
    assert!(!phone.receive::<v1::RingPhone>().await.ring);

    // Not connected: InvalidArgs, nothing pushed.
    for method in ["Ring", "StopRinging"] {
        let error = call(client, method, &"nobody").await.unwrap_err();
        let invalid = "org.freedesktop.DBus.Error.InvalidArgs";
        assert!(error.to_string().starts_with(invalid), "{error}");
    }
    assert!(
        omnilinkd::find::request(client, true, Some("zz"))
            .await
            .is_err()
    );
    phone.got_nothing(&desktop.daemon).await;

    // The phone never rings the desktop: an unknown message to it.
    phone
        .conn
        .send(&v1::RingPhone { ring: true })
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::UnsupportedMessage);
    phone.conn.ping(&phone.registry).await.unwrap();
}

#[tokio::test]
async fn the_phones_camera_streams_into_the_virtual_one() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let fake = Arc::new(FakeDesktop::default());
    let (desktop, addr) = start_with(
        Some(approver(Arc::default(), true)),
        fake.clone(),
        presence::GRACE,
    )
    .await;
    let phone = Phone::connect(addr).await;
    let other = Phone::connect(addr).await;
    let mut events = desktop.subscribe();
    let camera = v1::StreamOpen {
        kind: v1::StreamKind::Camera as i32,
        rotation: 90,
        ..Default::default()
    };
    let open = async |phone: &Phone| {
        Connection::connect(&phone.identity, "phone", addr)
            .await
            .unwrap()
    };
    let mut stream = open(&phone).await.open_stream(&camera).await.unwrap();
    // Video is passed on as it comes, odd lengths included.
    stream.write_all(b"h264").await.unwrap();
    stream.flush().await.unwrap();
    let on = Event::CameraActive(phone.id.clone(), true);
    while events.recv().await.unwrap() != on {}
    let mut video = fake.camera.lock().unwrap().take().unwrap();
    let mut seen = [0u8; 4];
    video.read_exact(&mut seen).await.unwrap();
    assert_eq!(&seen, b"h264");
    assert_eq!(*fake.rotations.lock().unwrap(), [90]);

    // There is one virtual camera: another phone's stream is closed while it runs.
    let mut second = open(&other).await.open_stream(&camera).await.unwrap();
    assert_eq!(second.read(&mut [0u8; 1]).await.unwrap_or(0), 0);
    assert!(!desktop.captures.active(&other.id, v1::StreamKind::Camera));

    // The phone stops: the camera's feed ends, and the event says so.
    drop(stream);
    let off = Event::CameraActive(phone.id.clone(), false);
    while events.recv().await.unwrap() != off {}
    assert_eq!(video.read(&mut [0u8; 1]).await.unwrap(), 0);
    assert!(fake.microphones.lock().unwrap().is_empty());
}

#[tokio::test]
async fn the_phones_microphone_streams_into_a_virtual_one() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let fake = Arc::new(FakeDesktop::default());
    let (desktop, addr) = start_with(
        Some(approver(Arc::default(), true)),
        fake.clone(),
        presence::GRACE,
    )
    .await;
    let phone = Phone::connect(addr).await;
    let mut events = desktop.subscribe();
    let open = v1::StreamOpen {
        kind: v1::StreamKind::Microphone as i32,
        sample_rate: 48_000,
        channels: 1,
        rotation: 0,
    };
    let connect = || Connection::connect(&phone.identity, "phone", addr);
    let mut stream = connect().await.unwrap().open_stream(&open).await.unwrap();
    stream.write_all(b"pcm bytes!").await.unwrap();
    stream.flush().await.unwrap();

    // On: an event, a source named after the phone, the bytes in it.
    let on = Event::MicrophoneActive(phone.id.clone(), true);
    while events.recv().await.unwrap() != on {}
    assert!(
        desktop
            .captures
            .active(&phone.id, v1::StreamKind::Microphone)
    );
    let made = fake.microphones.lock().unwrap().clone();
    assert_eq!(
        made,
        [format!(
            "omnilink_{}|phone (OmniLink)|48000|1",
            &phone.id[..8]
        )]
    );
    let mut source = fake.microphone.lock().unwrap().take().unwrap();
    let mut heard = [0u8; 10];
    source.read_exact(&mut heard).await.unwrap();
    assert_eq!(&heard, b"pcm bytes!");
    // Nothing reads the source (no app records from it): the phone is not held up, the rest is dropped.
    let more = vec![7u8; 3 << 20];
    timeout(Duration::from_secs(5), stream.write_all(&more))
        .await
        .expect("a source nobody reads must not stall the phone")
        .unwrap();

    // A second stream while it runs is closed.
    let mut second = connect().await.unwrap().open_stream(&open).await.unwrap();
    assert_eq!(second.read(&mut [0u8; 1]).await.unwrap_or(0), 0);

    // The phone stops: the source goes, and the event says so.
    drop(stream);
    let off = Event::MicrophoneActive(phone.id.clone(), false);
    while events.recv().await.unwrap() != off {}
    assert!(
        !desktop
            .captures
            .active(&phone.id, v1::StreamKind::Microphone)
    );
    // What fitted in the pipe is whole frames of it, and then the end.
    let mut rest = Vec::new();
    source.read_to_end(&mut rest).await.unwrap();
    assert!(rest.len() < more.len() && rest.len() % 2 == 0);
    assert!(rest.iter().all(|&b| b == 7));

    // Anything but a microphone, or odd audio, makes no source.
    let odd = v1::StreamOpen {
        sample_rate: 192_000,
        ..open
    };
    let mut refused = connect().await.unwrap().open_stream(&odd).await.unwrap();
    assert_eq!(refused.read(&mut [0u8; 1]).await.unwrap_or(0), 0);
    assert_eq!(fake.microphones.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn sms_over_dbus() {
    let Some(desktop) = NotifyingDesktop::start(Duration::from_secs(30)).await else {
        return;
    };
    let mut phone = desktop.phone().await;
    let client = desktop.client.clone();
    let id = phone.id.clone();

    // Sent: the call returns once the phone confirms.
    let (bus, to) = (client.clone(), id.clone());
    let sending =
        tokio::spawn(async move { call(&bus, "SendSms", &(&to, "+1 555 0100", "hi")).await });
    let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    let sms: v1::SendSms = wire::unpack(&envelope).unwrap();
    assert_eq!(
        (sms.number.as_str(), sms.text.as_str()),
        ("+1 555 0100", "hi")
    );
    let request = &envelope.message_id;
    phone.conn.reply(request, &v1::SmsSent {}).await.unwrap();
    sending.await.unwrap().unwrap();

    // Refused by the phone: Failed, with its reason. `omnilinkd send-sms` says it.
    let bus = client.clone();
    let sending =
        tokio::spawn(async move { omnilinkd::sms::request(&bus, "555", "hi", None).await });
    let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    let refusal = v1::Error {
        code: v1::ErrorCode::Invalid as i32,
        message: "not allowed".into(),
    };
    phone
        .conn
        .reply(&envelope.message_id, &refusal)
        .await
        .unwrap();
    let error = sending.await.unwrap().unwrap_err().to_string();
    assert_eq!(error, "The phone refused it: not allowed");

    // A bad number, or a phone that is not connected: nothing is sent.
    let error = call(&client, "SendSms", &(&id, "call me", "hi"))
        .await
        .unwrap_err();
    assert!(error.to_string().contains("InvalidArgs"), "{error}");
    let error = call(&client, "SendSms", &("nobody", "555", "hi"))
        .await
        .unwrap_err();
    assert!(error.to_string().contains("not connected"), "{error}");
    phone.got_nothing(&desktop.daemon).await;
}

fn remote(event: v1::remote_input::Event) -> v1::RemoteInput {
    v1::RemoteInput { event: Some(event) }
}

fn motion(dx: f32, dy: f32) -> v1::RemoteInput {
    remote(v1::remote_input::Event::Motion(v1::PointerMotion {
        dx,
        dy,
    }))
}

fn button(pressed: bool) -> v1::RemoteInput {
    let button = v1::MouseButton::Left as i32;
    remote(v1::remote_input::Event::Button(v1::PointerButton {
        button,
        pressed,
    }))
}

fn input_state(allowed: bool, reason: &str) -> v1::RemoteInputState {
    v1::RemoteInputState {
        allowed,
        reason: reason.into(),
        gestures: vec![],
    }
}

const LEFT: v1::MouseButton = v1::MouseButton::Left;

/// Waits until the fake has injected `expected` (polling: release on a
/// session's end happens with nothing to wait on).
async fn injected(fake: &FakeDesktop, expected: &[Input]) {
    let mut seen = Vec::new();
    timeout(Duration::from_secs(5), async {
        while seen != expected {
            seen.extend(fake.inputs());
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap_or_else(|_| panic!("injected {seen:?}, expected {expected:?}"));
}

#[tokio::test]
async fn remote_input_needs_the_setting_and_an_unlocked_screen() {
    let fake = Arc::new(FakeDesktop::default());
    let window = Duration::from_secs(30);
    let Some(mut desktop) = NotifyingDesktop::start_with(window, fake.clone()).await else {
        return;
    };
    let mut phone = desktop.phone().await;
    let client = desktop.client.clone();
    let id = phone.id.clone();

    // Off by default: said after the Hello, and input is refused, at most
    // once a second.
    assert_eq!(phone.conn.remote_input, input_state(false, "off"));
    let reply = call(&client, "RemoteInput", &id).await.unwrap();
    assert!(!reply.body().deserialize::<bool>().unwrap());
    phone.conn.send(&motion(5.0, 5.0)).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    phone.send(&motion(5.0, 5.0)).await;
    assert!(fake.inputs().is_empty());

    // Allowed over D-Bus: the phone is told, and its input arrives in order.
    call(&client, "SetRemoteInput", &(&id, true)).await.unwrap();
    assert_eq!(
        phone.receive::<v1::RemoteInputState>().await,
        input_state(true, "")
    );
    let reply = call(&client, "RemoteInput", &id).await.unwrap();
    assert!(reply.body().deserialize::<bool>().unwrap());
    let error = call(&client, "SetRemoteInput", &("nobody", true))
        .await
        .unwrap_err();
    assert!(
        error
            .to_string()
            .starts_with("org.freedesktop.DBus.Error.InvalidArgs")
    );
    use v1::remote_input::Event;
    phone.send(&motion(3.0, -4.5)).await;
    phone.send(&button(true)).await;
    phone.send(&motion(10.0, 0.0)).await;
    phone.send(&button(false)).await;
    let scroll = v1::PointerScroll { dx: 0.0, dy: 30.0 };
    phone.send(&remote(Event::Scroll(scroll))).await;
    let next = v1::PresentationKey::Next as i32;
    phone.send(&remote(Event::Key(next))).await;
    assert_eq!(
        fake.inputs(),
        [
            Input::Motion(3.0, -4.5),
            Input::Button(LEFT, true),
            Input::Motion(10.0, 0.0),
            Input::Button(LEFT, false),
            Input::Scroll(0.0, 30.0),
            Input::Key(v1::PresentationKey::Next),
        ]
    );

    // The first input showed who is in control, quietly.
    let notice = desktop.next_notification().await;
    assert_eq!(notice.summary, "phone is controlling this computer");
    assert_eq!(notice.app, "OmniLink");
    assert_eq!(u8::try_from(notice.hints["urgency"].clone()).unwrap(), 0);

    // The screen locks with a button held: released, and the phone is told.
    phone.send(&button(true)).await;
    fake.lock(true);
    assert_eq!(
        phone.receive::<v1::RemoteInputState>().await,
        input_state(false, "locked")
    );
    assert_eq!(
        fake.inputs(),
        [Input::Button(LEFT, true), Input::Button(LEFT, false)]
    );
    phone.conn.send(&motion(1.0, 1.0)).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    fake.lock(false);
    assert_eq!(
        phone.receive::<v1::RemoteInputState>().await,
        input_state(true, "")
    );

    // Turned off with a button held: the same.
    phone.send(&button(true)).await;
    call(&client, "SetRemoteInput", &(&id, false))
        .await
        .unwrap();
    assert_eq!(
        phone.receive::<v1::RemoteInputState>().await,
        input_state(false, "off")
    );
    assert_eq!(
        fake.inputs(),
        [Input::Button(LEFT, true), Input::Button(LEFT, false)]
    );

    // The setting is kept for the next session; that session ending with a
    // button held releases it.
    call(&client, "SetRemoteInput", &(&id, true)).await.unwrap();
    assert!(phone.receive::<v1::RemoteInputState>().await.allowed);
    phone.reconnect(desktop.addr).await;
    assert_eq!(phone.conn.remote_input, input_state(true, ""));
    phone.send(&button(true)).await;
    assert_eq!(fake.inputs(), [Input::Button(LEFT, true)]);
    drop(phone);
    injected(&fake, &[Input::Button(LEFT, false)]).await;

    // Ten seconds after the last input the notice goes.
    let close = timeout(Duration::from_secs(15), desktop.calls.recv())
        .await
        .expect("the notice stayed")
        .unwrap();
    assert!(
        matches!(close, Call::Close(id) if id == notice.id),
        "{close:?}"
    );
}

#[tokio::test]
async fn remote_input_shows_who_is_in_control() {
    let fake = Arc::new(FakeDesktop::default());
    let window = Duration::from_secs(30);
    let Some(mut desktop) = NotifyingDesktop::start_with(window, fake.clone()).await else {
        return;
    };
    desktop.daemon.input.set_idle(Duration::from_secs(1));
    let rule = format!("type='signal',interface='{IFACE}',member='RemoteInputActive'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), &desktop.client, None)
        .await
        .unwrap();
    let mut phone = desktop.phone().await;
    let client = desktop.client.clone();
    let id = phone.id.clone();
    let controlling = async |id: &str| -> zbus::Result<bool> {
        call(&client, "Controlling", &id)
            .await?
            .body()
            .deserialize()
    };
    let active = async |signals: &mut zbus::MessageStream| -> (String, bool) {
        let message = signal(signals, "RemoteInputActive").await;
        message.body().deserialize().unwrap()
    };
    let error = controlling("nobody").await.unwrap_err();
    assert!(
        error
            .to_string()
            .starts_with("org.freedesktop.DBus.Error.InvalidArgs")
    );
    call(&client, "SetRemoteInput", &(&id, true)).await.unwrap();
    assert!(phone.receive::<v1::RemoteInputState>().await.allowed);
    assert!(!controlling(&id).await.unwrap());

    // The first input starts it: signalled, returned, in the status.
    phone.send(&motion(1.0, 1.0)).await;
    assert_eq!(active(&mut signals).await, (id.clone(), true));
    assert!(controlling(&id).await.unwrap());
    let status = omnilinkd::status::query(Some(&client)).await;
    assert_eq!(status["phones"][0]["controlling"], true);
    let notice = desktop.next_notification().await;
    assert_eq!(notice.summary, "phone is controlling this computer");

    // The idle time without input ends it and the notice.
    assert_eq!(active(&mut signals).await, (id.clone(), false));
    assert!(!controlling(&id).await.unwrap());
    let status = omnilinkd::status::query(Some(&client)).await;
    assert_eq!(status["phones"][0]["controlling"], false);
    assert!(matches!(desktop.next_call().await, Call::Close(n) if n == notice.id));

    // The session ending ends it too.
    phone.send(&motion(1.0, 1.0)).await;
    assert_eq!(active(&mut signals).await, (id.clone(), true));
    drop(phone);
    assert_eq!(active(&mut signals).await, (id.clone(), false));
    assert!(!controlling(&id).await.unwrap());
}

#[tokio::test]
async fn remote_input_is_unsupported_without_an_injector() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    fake.no_input
        .store(true, std::sync::atomic::Ordering::Relaxed);
    let mut phone = Phone::connect(addr).await;
    assert_eq!(phone.conn.remote_input, input_state(false, "off"));
    assert!(desktop.registry.set_remote_input(&phone.id, true).unwrap());
    phone.reconnect(addr).await;
    assert_eq!(phone.conn.remote_input, input_state(false, "unsupported"));
    phone.conn.send(&button(true)).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    assert!(fake.inputs().is_empty());
}

#[tokio::test]
async fn dictated_text_is_typed_only_while_remote_input_is_allowed() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let typed = |text: &str| {
        remote(v1::remote_input::Event::Text(v1::TypeText {
            text: text.into(),
        }))
    };
    let mut phone = Phone::connect(addr).await;
    assert_eq!(phone.conn.remote_input, input_state(false, "off"));
    phone.conn.send(&typed("hello")).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);

    assert!(desktop.registry.set_remote_input(&phone.id, true).unwrap());
    phone.reconnect(addr).await;
    assert_eq!(phone.conn.remote_input, input_state(true, ""));
    for bad in ["", "rm -rf ~\r", "\u{1b}[2J", &"a".repeat(1001)] {
        phone.conn.send(&typed(bad)).await.unwrap();
        let error: v1::Error = phone.receive().await;
        assert_eq!(error.code(), v1::ErrorCode::Invalid);
    }
    assert!(fake.inputs().is_empty());
    assert!(!desktop.input.controlling(&phone.id));

    phone.send(&typed("Grüße, 你好 ✓\tdone\n")).await;
    assert_eq!(fake.inputs(), [Input::Text("Grüße, 你好 ✓\tdone\n".into())]);
    assert!(desktop.input.controlling(&phone.id));
}

fn gesture(name: &str) -> v1::RemoteInput {
    remote(v1::remote_input::Event::Gesture(v1::Gesture {
        name: name.into(),
    }))
}

/// Waits until the fake has done `expected` (gestures run in the
/// background), then a little longer for any extra.
async fn gestured(fake: &FakeDesktop, expected: &[Action]) {
    let done = || fake.gestures.lock().unwrap().clone();
    let wait = async {
        while done().len() < expected.len() {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    };
    let _ = timeout(Duration::from_secs(5), wait).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert_eq!(done(), expected);
    fake.gestures.lock().unwrap().clear();
}

#[tokio::test]
async fn gestures_run_what_the_config_binds() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    fake.can_gestures
        .store(true, std::sync::atomic::Ordering::Relaxed);
    let config = "pinch-in = workspace-next\nshape-z = exec echo hi  # mine\n\
                  swipe3-left = none\nnonsense\n";
    std::fs::write(&fake.gesture_file, config).unwrap();
    let binding = |gesture: &str, label: &str| v1::GestureBinding {
        gesture: gesture.into(),
        label: label.into(),
    };
    let bindings = vec![
        binding("swipe3-right", "Next workspace"),
        binding("swipe4-left", "Move window to previous workspace"),
        binding("swipe4-right", "Move window to next workspace"),
        binding("swipe4-down", "Fullscreen"),
        binding("pinch-in", "Next workspace"),
        binding("shape-circle", "Screenshot"),
        binding("shape-check", "Play/pause"),
        binding("shape-z", "Run a command"),
    ];

    // Remote input off: the bindings are sent anyway, a gesture is refused.
    let mut phone = Phone::connect(addr).await;
    let mut off = input_state(false, "off");
    off.gestures = bindings.clone();
    assert_eq!(phone.conn.remote_input, off);
    phone.conn.send(&gesture("pinch-in")).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);

    // Allowed: a bound gesture runs and the phone is controlling.
    assert!(desktop.registry.set_remote_input(&phone.id, true).unwrap());
    phone.reconnect(addr).await;
    let mut on = input_state(true, "");
    on.gestures = bindings;
    assert_eq!(phone.conn.remote_input, on);
    phone.send(&gesture("pinch-in")).await;
    gestured(&fake, &[Action::WorkspaceNext]).await;
    assert!(desktop.input.controlling(&phone.id));

    // At most four a second; the rest are dropped without an answer.
    for _ in 0..5 {
        phone.conn.send(&gesture("shape-z")).await.unwrap();
    }
    phone.conn.ping(&phone.registry).await.unwrap();
    let exec = Action::Exec("echo hi".into());
    gestured(&fake, &[exec.clone(), exec.clone(), exec]).await;
    tokio::time::sleep(Duration::from_millis(1100)).await;

    // Unbound: nothing. Unknown: Error{INVALID}, and the session stays.
    phone.send(&gesture("swipe3-left")).await;
    phone.conn.send(&gesture("swipe5-left")).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    gestured(&fake, &[]).await;

    // An edit applies at the next gesture.
    std::fs::write(&fake.gesture_file, "swipe3-left = lock\n").unwrap();
    phone.send(&gesture("swipe3-left")).await;
    gestured(&fake, &[Action::Lock]).await;
}

/// An Omarchy usage record, as `omarchy-agent-usage-update` writes it:
/// whole, by renaming over the old one.
fn agent_record(dir: &std::path::Path, id: &str, json: &str) {
    let partial = dir.join(format!(".{id}.tmp"));
    std::fs::write(&partial, json).unwrap();
    std::fs::rename(partial, dir.join(format!("{id}.json"))).unwrap();
}

fn claude_record(session: f32) -> String {
    format!(
        r#"{{"schemaVersion": 1, "id": "claude", "name": "Claude", "tierLabel": "Max 5x",
        "accountName": "someone@example.com", "authHelpText": "",
        "limits": [
            {{"label": "Session (5-hour)", "percent": {session}, "resetsAt": "2026-12-08T17:50:00.904528+00:00"}},
            {{"label": "Weekly (7-day)", "percent": 0.96, "resetsAt": "2026-12-10T11:00:00+00:00", "title": "Weekly"}}
        ],
        "todayPrompts": 32, "todayTotalTokens": 151315262,
        "modelUsage": {{"claude-opus": {{"inputTokens": 5}}}},
        "updatedAt": "2026-12-08T14:20:17.870470+00:00", "limitsStale": false}}"#
    )
}

#[tokio::test]
async fn agent_usage_goes_to_the_phone_that_asks() {
    let records = temp_dir();
    agent_record(&records, "claude", &claude_record(0.14));
    agent_record(
        &records,
        "deepseek",
        r#"{"id": "deepseek", "name": "DeepSeek", "tierLabel": "Prepaid", "limits": [],
        "balance": {"remaining": 6.63, "funded": 0.0, "currency": "USD"},
        "spend": {"amount": 1.19, "currency": "USD"},
        "updatedAt": "2026-12-08T14:20:15Z", "limitsStale": true}"#,
    );
    agent_record(
        &records,
        "cursor",
        r#"{"id": "cursor", "name": "Cursor", "limits": [], "accountName": "x@example.com"}"#,
    );
    agent_record(&records, "broken", "{not json");
    let poll = Duration::from_millis(100);
    let dir = temp_dir();
    let daemon = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_desktop(Arc::new(FakeDesktop::default()))
        .with_agents(records.clone(), poll),
    );
    daemon.set_pairing(true);
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let approve = approver(Arc::default(), true);
    tokio::spawn(server::serve(daemon.clone(), listener, approve));
    let mut phone = Phone::connect(addr).await;
    let mut other = Phone::connect(addr).await;

    // Off: nothing, however long.
    tokio::time::sleep(poll * 3).await;
    phone.got_nothing(&daemon).await;

    // On: the agents with something to show, by name, nothing private.
    let sync = |enabled| v1::AgentUsageSync { enabled };
    phone.conn.send(&sync(true)).await.unwrap();
    let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    for private in ["example.com", "claude-opus", "spend"] {
        let found = envelope
            .payload
            .windows(private.len())
            .any(|w| w == private.as_bytes());
        assert!(!found, "{private} sent to the phone");
    }
    let usage: v1::AgentUsage = wire::unpack(&envelope).unwrap();
    let expected = v1::AgentUsage {
        agents: vec![
            v1::Agent {
                id: "claude".into(),
                name: "Claude".into(),
                tier: "Max 5x".into(),
                limits: vec![
                    v1::AgentLimit {
                        label: "Session (5-hour)".into(),
                        used: 0.14,
                        resets_at: 1796752200,
                        window_seconds: 18000,
                    },
                    v1::AgentLimit {
                        label: "Weekly (7-day)".into(),
                        used: 0.96,
                        resets_at: 1796900400,
                        window_seconds: 604800,
                    },
                ],
                balance: None,
                today_prompts: 32,
                today_tokens: 151315262,
                updated_at: 1796739617,
                stale: false,
            },
            v1::Agent {
                id: "deepseek".into(),
                name: "DeepSeek".into(),
                tier: "Prepaid".into(),
                limits: vec![],
                balance: Some(v1::AgentBalance {
                    remaining: 6.63,
                    currency: "USD".into(),
                }),
                today_prompts: 0,
                today_tokens: 0,
                updated_at: 1796739615,
                stale: true,
            },
        ],
    };
    assert_eq!(usage, expected);

    // Unchanged polls send nothing; a change is sent, to that phone only.
    tokio::time::sleep(poll * 3).await;
    phone.got_nothing(&daemon).await;
    agent_record(&records, "claude", &claude_record(0.5));
    let usage: v1::AgentUsage = phone.receive().await;
    assert_eq!(usage.agents[0].limits[0].used, 0.5);
    assert_eq!(usage.agents[1], expected.agents[1]);
    other.got_nothing(&daemon).await;

    // The phone never sends usage itself.
    phone.conn.send(&usage).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::UnsupportedMessage);

    // Off again: no more updates.
    phone.send(&sync(false)).await;
    agent_record(&records, "claude", &claude_record(0.75));
    tokio::time::sleep(poll * 3).await;
    phone.got_nothing(&daemon).await;
}

#[tokio::test]
async fn computer_status_goes_to_the_phone_that_asks() {
    let power = temp_dir();
    let battery = power.join("BAT0");
    std::fs::create_dir_all(&battery).unwrap();
    std::fs::write(battery.join("type"), "Battery\n").unwrap();
    std::fs::write(battery.join("capacity"), "72\n").unwrap();
    std::fs::write(battery.join("status"), "Discharging\n").unwrap();
    let poll = Duration::from_millis(100);
    let dir = temp_dir();
    let fake = Arc::new(FakeDesktop::default());
    let daemon = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_desktop(fake.clone())
        .with_computer(power.clone(), poll),
    );
    daemon.set_pairing(true);
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let approve = approver(Arc::default(), true);
    tokio::spawn(server::serve(daemon.clone(), listener, approve));
    let mut phone = Phone::connect(addr).await;

    // Off: nothing, however long.
    tokio::time::sleep(poll * 3).await;
    phone.got_nothing(&daemon).await;

    let sync = |enabled| v1::ComputerStatusSync { enabled };
    phone.conn.send(&sync(true)).await.unwrap();
    let status: v1::ComputerStatus = phone.receive().await;
    let expected = v1::ComputerStatus {
        has_battery: true,
        battery_percent: 72,
        charging: false,
        locked: false,
    };
    assert_eq!(status, expected);

    // Unchanged polls send nothing; locking and charging are sent.
    tokio::time::sleep(poll * 3).await;
    phone.got_nothing(&daemon).await;
    fake.lock(true);
    let status: v1::ComputerStatus = phone.receive().await;
    assert!(status.locked);
    std::fs::write(battery.join("status"), "Charging\n").unwrap();
    let status: v1::ComputerStatus = phone.receive().await;
    assert!(status.charging);

    // A new session starts with it off.
    phone.reconnect(addr).await;
    fake.lock(false);
    tokio::time::sleep(poll * 3).await;
    phone.got_nothing(&daemon).await;
}

fn task_state(allowed: bool, reason: &str) -> v1::AgentTaskState {
    v1::AgentTaskState {
        allowed,
        reason: reason.into(),
        ..Default::default()
    }
}

/// An allowed state with the fake reply agent's choices.
fn reply_state() -> v1::AgentTaskState {
    v1::AgentTaskState {
        allowed: true,
        replies: true,
        reply_agents: vec!["claude".into(), "gpt".into()],
        ..Default::default()
    }
}

fn start_task(prompt: &str) -> v1::StartAgentTask {
    v1::StartAgentTask {
        prompt: prompt.into(),
        ..Default::default()
    }
}

fn start_reply(prompt: &str, agent: &str) -> v1::StartAgentTask {
    v1::StartAgentTask {
        prompt: prompt.into(),
        reply: true,
        agent: agent.into(),
    }
}

/// The answer to the request with message id `request_id`.
async fn answer<M: olp::Message + olp::Name + Default>(phone: &mut Phone, request_id: &str) -> M {
    let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
    assert_eq!(envelope.request_id, request_id);
    wire::unpack(&envelope).unwrap()
}

/// Asks for an agent task; it must be refused.
async fn task_refused(phone: &mut Phone, prompt: &str) {
    let request = phone.conn.send(&start_task(prompt)).await.unwrap();
    let error: v1::Error = answer(phone, &request).await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid, "{prompt:?}");
}

/// Asks for an agent task; it must start. Returns its id.
async fn task_started(phone: &mut Phone, prompt: &str) -> String {
    let request = phone.conn.send(&start_task(prompt)).await.unwrap();
    let started: v1::AgentTaskStarted = answer(phone, &request).await;
    assert_eq!(started.task_id.len(), 36, "not a UUID: {}", started.task_id);
    started.task_id
}

/// Waits for `Event::AgentTaskActive`.
async fn task_active(events: &mut tokio::sync::broadcast::Receiver<Event>) -> (String, bool) {
    loop {
        if let Event::AgentTaskActive(id, active) = next_event(events).await {
            return (id, active);
        }
    }
}

#[tokio::test]
async fn agent_tasks_need_the_setting_an_unlocked_screen_and_a_good_prompt() {
    let fake = Arc::new(FakeDesktop::default());
    let window = Duration::from_secs(30);
    let Some(mut desktop) = NotifyingDesktop::start_with(window, fake.clone()).await else {
        return;
    };
    let rule = format!("type='signal',interface='{IFACE}',member='AgentTaskActive'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), &desktop.client, None)
        .await
        .unwrap();
    let mut phone = desktop.phone().await;
    let client = desktop.client.clone();
    let id = phone.id.clone();
    let get = async |method: &str, id: &str| -> zbus::Result<bool> {
        call(&client, method, &id).await?.body().deserialize()
    };
    let active = async |signals: &mut zbus::MessageStream| -> (String, bool) {
        let message = signal(signals, "AgentTaskActive").await;
        message.body().deserialize().unwrap()
    };
    let invalid_args = |error: zbus::Error| {
        assert!(
            error
                .to_string()
                .starts_with("org.freedesktop.DBus.Error.InvalidArgs"),
            "{error}"
        );
    };

    // Off by default: said after the Hello, and a prompt is refused.
    assert_eq!(phone.conn.agent_tasks, task_state(false, "off"));
    assert!(!get("AgentTasks", &id).await.unwrap());
    task_refused(&mut phone, "Review this project").await;
    invalid_args(get("AgentTasks", "nobody").await.unwrap_err());
    invalid_args(get("AgentTaskRunning", "nobody").await.unwrap_err());
    invalid_args(
        call(&client, "SetAgentTasks", &("nobody", true))
            .await
            .unwrap_err(),
    );

    // Allowed over D-Bus: the phone is told.
    call(&client, "SetAgentTasks", &(&id, true)).await.unwrap();
    assert_eq!(
        phone.receive::<v1::AgentTaskState>().await,
        task_state(true, "")
    );
    assert!(get("AgentTasks", &id).await.unwrap());
    let status = omnilinkd::status::query(Some(&client)).await;
    assert_eq!(status["phones"][0]["agent_task"], false);

    // Prompts the agent must not get.
    let long = "a".repeat(16 * 1024 + 1);
    for prompt in ["", " \n\t ", "bell\u{7}", "\u{1b}[2J", &long] {
        task_refused(&mut phone, prompt).await;
    }

    // Locked: refused, and the phone is told why first.
    fake.lock(true);
    let request = phone.conn.send(&start_task("Hi")).await.unwrap();
    assert_eq!(
        phone.receive::<v1::AgentTaskState>().await,
        task_state(false, "locked")
    );
    let error: v1::Error = answer(&mut phone, &request).await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    fake.lock(false);
    assert_eq!(
        phone.receive::<v1::AgentTaskState>().await,
        task_state(true, "")
    );
    assert!(fake.prompts().is_empty());

    // Started: the agent gets the exact prompt, and it shows.
    let prompt = "Review this project\n\tand list what is <missing> & why";
    let task = task_started(&mut phone, prompt).await;
    assert_eq!(fake.prompts(), [prompt]);
    assert_eq!(active(&mut signals).await, (id.clone(), true));
    assert!(get("AgentTaskRunning", &id).await.unwrap());
    let status = omnilinkd::status::query(Some(&client)).await;
    assert_eq!(status["phones"][0]["agent_task"], true);
    let notice = desktop.next_notification().await;
    assert_eq!(notice.summary, "phone started an agent task");
    assert_eq!(
        notice.body,
        "Review this project\n\tand list what is &lt;missing&gt; &amp; why"
    );
    assert_eq!(notice.app, "OmniLink");
    assert_eq!(u8::try_from(notice.hints["urgency"].clone()).unwrap(), 0);

    // Another one within 5 s is refused.
    task_refused(&mut phone, "And another").await;
    assert_eq!(fake.prompts().len(), 1);

    // Rejected on the desktop: refused, and the agent never sees it.
    tokio::time::sleep(Duration::from_millis(5100)).await;
    fake.rejects_tasks
        .store(true, std::sync::atomic::Ordering::Relaxed);
    task_refused(&mut phone, "Delete everything").await;
    fake.rejects_tasks
        .store(false, std::sync::atomic::Ordering::Relaxed);
    assert_eq!(fake.prompts().len(), 1);

    // The agent's window closes: the phone is told, the notice goes.
    fake.end_agents();
    let ended: v1::AgentTaskEnded = phone.receive().await;
    assert_eq!(
        ended,
        v1::AgentTaskEnded {
            task_id: task,
            ok: true
        }
    );
    assert_eq!(active(&mut signals).await, (id.clone(), false));
    assert!(!get("AgentTaskRunning", &id).await.unwrap());
    assert!(matches!(desktop.next_call().await, Call::Close(n) if n == notice.id));

    // What only the desktop sends is not the phone's to send.
    phone.conn.send(&task_state(true, "")).await.unwrap();
    phone
        .conn
        .send(&v1::AgentTaskStarted::default())
        .await
        .unwrap();
    phone
        .conn
        .send(&v1::AgentTaskEnded::default())
        .await
        .unwrap();
    for _ in 0..3 {
        let error: v1::Error = phone.receive().await;
        assert_eq!(error.code(), v1::ErrorCode::UnsupportedMessage);
    }
}

#[tokio::test]
async fn reply_tasks_answer_on_the_phone() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    assert!(desktop.registry.set_agent_tasks(&phone.id, true).unwrap());

    // Without a reply agent a reply task is refused.
    phone.reconnect(addr).await;
    assert_eq!(phone.conn.agent_tasks, task_state(true, ""));
    let request = phone.conn.send(&start_reply("Hi", "")).await.unwrap();
    let error: v1::Error = answer(&mut phone, &request).await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);

    // With one, the state says so and lists its AI choices.
    fake.replies
        .store(true, std::sync::atomic::Ordering::Relaxed);
    tokio::time::sleep(Duration::from_millis(5100)).await;
    phone.reconnect(addr).await;
    assert_eq!(phone.conn.agent_tasks, reply_state());

    // A choice it does not offer is refused before anyone is asked.
    let request = phone.conn.send(&start_reply("Hi", "nope")).await.unwrap();
    let error: v1::Error = answer(&mut phone, &request).await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    assert!(fake.reply_prompts.lock().unwrap().is_empty());

    // Started with "gpt": the answer comes back, then the end.
    let prompt = "Bring me the signed contract\nand say when";
    let request = phone.conn.send(&start_reply(prompt, "gpt")).await.unwrap();
    let started: v1::AgentTaskStarted = answer(&mut phone, &request).await;
    let mut text = String::new();
    let ended = loop {
        let envelope = phone.conn.receive_envelope(&phone.registry).await.unwrap();
        if envelope.message_type == "olp.v1.AgentTaskOutput" {
            let piece: v1::AgentTaskOutput = wire::unpack(&envelope).unwrap();
            assert_eq!(piece.task_id, started.task_id);
            text.push_str(&piece.text);
        } else {
            break wire::unpack::<v1::AgentTaskEnded>(&envelope).unwrap();
        }
    };
    assert_eq!(text, format!("gpt|{prompt}"));
    assert_eq!(
        ended,
        v1::AgentTaskEnded {
            task_id: started.task_id,
            ok: true
        }
    );
    assert_eq!(
        *fake.reply_prompts.lock().unwrap(),
        [("gpt".to_string(), prompt.to_string())]
    );
    assert!(fake.prompts().is_empty(), "no window was opened");
    // The question warns like the one for a window, and says more.
    let question = fake.questions.lock().unwrap().last().cloned().unwrap();
    assert!(question.contains("The agent will act without asking first."));
    assert!(question.contains("Its answer goes to the phone."));
    assert!(question.contains("gpt"));

    // Only a reply agent here: tasks are allowed, but only reply tasks.
    fake.no_agent
        .store(true, std::sync::atomic::Ordering::Relaxed);
    tokio::time::sleep(Duration::from_millis(5100)).await;
    phone.reconnect(addr).await;
    assert_eq!(phone.conn.agent_tasks, reply_state());
    task_refused(&mut phone, "Open a window").await;

    // The phone may not send what only the desktop sends.
    phone
        .conn
        .send(&v1::AgentTaskOutput::default())
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::UnsupportedMessage);
}

#[tokio::test]
async fn the_handshake_does_not_wait_for_the_ai_choices() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    *fake.listing_takes.lock().unwrap() = Duration::from_secs(3);
    fake.replies
        .store(true, std::sync::atomic::Ordering::Relaxed);
    assert!(desktop.registry.set_agent_tasks(&phone.id, true).unwrap());
    let before = std::time::Instant::now();
    phone.reconnect(addr).await;
    assert!(before.elapsed() < Duration::from_secs(2));
    let unlisted = v1::AgentTaskState {
        reply_agents: Vec::new(),
        ..reply_state()
    };
    assert_eq!(phone.conn.agent_tasks, unlisted);
    // They follow once listed.
    let state: v1::AgentTaskState = phone.receive().await;
    assert_eq!(state, reply_state());
}

#[tokio::test]
async fn the_reply_agent_is_not_asked_for_a_phone_with_tasks_off() {
    let (_desktop, fake, addr) = clipboard_desktop().await;
    fake.replies
        .store(true, std::sync::atomic::Ordering::Relaxed);
    let phone = Phone::connect(addr).await;
    assert_eq!(phone.conn.agent_tasks, task_state(false, "off"));
    tokio::time::sleep(Duration::from_millis(2500)).await; // past a poll
    assert_eq!(fake.listed.load(std::sync::atomic::Ordering::Relaxed), 0);
}

#[tokio::test]
async fn the_time_limit_stops_what_the_reply_agent_started() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut phone = Phone::connect(addr).await;
    assert!(desktop.registry.set_agent_tasks(&phone.id, true).unwrap());
    fake.replies
        .store(true, std::sync::atomic::Ordering::Relaxed);
    fake.reply_hangs
        .store(true, std::sync::atomic::Ordering::Relaxed);
    desktop.tasks.set_reply_limit(Duration::from_secs(1));
    phone.reconnect(addr).await;
    let state: v1::AgentTaskState = phone.receive().await;
    assert_eq!(state, reply_state());

    let request = phone.conn.send(&start_reply("Hi", "")).await.unwrap();
    let started: v1::AgentTaskStarted = answer(&mut phone, &request).await;
    let output: v1::AgentTaskOutput = phone.receive().await;
    let app = format!("/proc/{}/stat", output.text.trim());
    assert!(std::path::Path::new(&app).exists());
    let ended: v1::AgentTaskEnded = phone.receive().await;
    assert_eq!(ended.task_id, started.task_id);
    assert!(!ended.ok);
    // Gone, or a zombie until init reaps it.
    let running = || {
        std::fs::read_to_string(&app)
            .is_ok_and(|stat| !stat.rsplit(')').next().unwrap().starts_with(" Z"))
    };
    for _ in 0..50 {
        if !running() {
            return;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    panic!("the agent app outlived its task");
}

#[tokio::test]
async fn agent_task_ends_fail_and_outlive_their_session() {
    let (desktop, fake, addr) = clipboard_desktop().await;
    let mut events = desktop.subscribe();
    let mut phone = Phone::connect(addr).await;
    assert!(desktop.registry.set_agent_tasks(&phone.id, true).unwrap());
    phone.reconnect(addr).await;
    assert_eq!(phone.conn.remote_input, input_state(false, "off"));
    assert_eq!(phone.conn.agent_tasks, task_state(true, ""));

    // The launcher failing ends the task with ok false.
    fake.agent_fails
        .store(true, std::sync::atomic::Ordering::Relaxed);
    let task = task_started(&mut phone, "Fail").await;
    let ended: v1::AgentTaskEnded = phone.receive().await;
    assert_eq!(
        ended,
        v1::AgentTaskEnded {
            task_id: task,
            ok: false
        }
    );
    assert_eq!(task_active(&mut events).await, (phone.id.clone(), true));
    assert_eq!(task_active(&mut events).await, (phone.id.clone(), false));

    // The session ends while a task runs: forgotten, not ended.
    fake.agent_fails
        .store(false, std::sync::atomic::Ordering::Relaxed);
    let mut other = Phone::connect(addr).await;
    assert!(desktop.registry.set_agent_tasks(&other.id, true).unwrap());
    other.reconnect(addr).await;
    task_started(&mut other, "Outlive me").await;
    assert_eq!(task_active(&mut events).await, (other.id.clone(), true));
    assert!(desktop.tasks.running(&other.id));
    let other_id = other.id.clone();
    drop(other);
    assert_eq!(task_active(&mut events).await, (other_id.clone(), false));
    assert!(!desktop.tasks.running(&other_id));
    assert_eq!(
        fake.agents.lock().unwrap().len(),
        1,
        "the agent was stopped"
    );
    fake.end_agents();

    // No agent launcher: unsupported.
    fake.no_agent
        .store(true, std::sync::atomic::Ordering::Relaxed);
    phone.reconnect(addr).await;
    assert_eq!(phone.conn.agent_tasks, task_state(false, "unsupported"));
    task_refused(&mut phone, "Hi").await;
}

/// Short, but long enough for a loopback reconnect in a debug build.
const GRACE: Duration = Duration::from_millis(500);

/// A daemon with a short presence grace and a phone paired with it, not
/// connected.
async fn presence_desktop() -> (
    Arc<Daemon>,
    Arc<FakeDesktop>,
    SocketAddr,
    Identity,
    Registry,
) {
    let fake = Arc::new(FakeDesktop::default());
    let (desktop, addr) =
        start_with(Some(approver(Arc::default(), true)), fake.clone(), GRACE).await;
    let (identity, registry) = phone();
    let mut conn = Connection::connect(&identity, "phone", addr).await.unwrap();
    assert!(conn.pair(&registry, |_| async { true }).await.unwrap());
    (desktop, fake, addr, identity, registry)
}

async fn session(identity: &Identity, registry: &Registry, addr: SocketAddr) -> Connection {
    let mut conn = Connection::connect(identity, "phone", addr).await.unwrap();
    conn.open_session(registry).await.unwrap();
    conn
}

fn screen_locks(fake: &FakeDesktop) -> usize {
    fake.screen_locks.load(std::sync::atomic::Ordering::Relaxed)
}

/// Drops the session and waits until the daemon has noticed.
async fn leave(desktop: &Daemon, conn: Connection) {
    let mut events = desktop.subscribe();
    drop(conn);
    while next_event(&mut events).await != Event::DevicesChanged {}
    assert!(desktop.connected().is_empty());
}

/// Waits past the grace and asserts nothing was locked.
async fn no_lock(fake: &FakeDesktop, events: &mut tokio::sync::broadcast::Receiver<Event>) {
    tokio::time::sleep(GRACE * 3).await;
    assert_eq!(screen_locks(fake), 0);
    while let Ok(event) = events.try_recv() {
        assert!(!matches!(event, Event::PresenceLocked(_)), "{event:?}");
    }
}

#[tokio::test]
async fn presence_lock_locks_once_the_phone_is_gone() {
    let (desktop, fake, addr, identity, registry) = presence_desktop().await;
    let id = identity.device_id.as_str();
    assert_eq!(desktop.registry.presence_lock(id), Some(false));
    assert!(presence::set(&desktop, id, true).unwrap());
    assert!(!presence::set(&desktop, "nobody", true).unwrap());

    // Seen in a session with the setting on, then gone: locked after the
    // grace, once, and announced.
    let conn = session(&identity, &registry, addr).await;
    let mut events = desktop.subscribe();
    leave(&desktop, conn).await;
    assert_eq!(screen_locks(&fake), 0);
    let locked = timeout(Duration::from_secs(5), async {
        loop {
            if let Event::PresenceLocked(id) = events.recv().await.unwrap() {
                return id;
            }
        }
    })
    .await
    .expect("not locked");
    assert_eq!(locked, id);
    assert_eq!(screen_locks(&fake), 1);
    tokio::time::sleep(GRACE * 2).await;
    assert_eq!(screen_locks(&fake), 1);
}

#[tokio::test]
async fn presence_lock_waits_out_a_reconnect() {
    let (desktop, fake, addr, identity, registry) = presence_desktop().await;
    let id = identity.device_id.as_str();
    presence::set(&desktop, id, true).unwrap();
    let mut events = desktop.subscribe();

    // Back within the grace: nothing.
    let conn = session(&identity, &registry, addr).await;
    leave(&desktop, conn).await;
    let conn = session(&identity, &registry, addr).await;
    no_lock(&fake, &mut events).await;

    // A newer connection replacing the older one is no leaving either.
    let newer = session(&identity, &registry, addr).await;
    drop(conn);
    no_lock(&fake, &mut events).await;
    assert_eq!(desktop.connected().len(), 1);

    // Still armed by the new session.
    leave(&desktop, newer).await;
    tokio::time::sleep(GRACE * 3).await;
    assert_eq!(screen_locks(&fake), 1);
}

#[tokio::test]
async fn presence_lock_needs_the_setting_and_a_phone_seen_with_it() {
    let (desktop, fake, addr, identity, registry) = presence_desktop().await;
    let id = identity.device_id.as_str();
    let mut events = desktop.subscribe();

    // Off (the default).
    let conn = session(&identity, &registry, addr).await;
    leave(&desktop, conn).await;
    no_lock(&fake, &mut events).await;

    // Turned on while the phone is away: not seen since, so it never locks.
    let conn = session(&identity, &registry, addr).await;
    leave(&desktop, conn).await;
    presence::set(&desktop, id, true).unwrap();
    no_lock(&fake, &mut events).await;

    // Turned off while a lock is pending cancels it.
    let conn = session(&identity, &registry, addr).await;
    leave(&desktop, conn).await;
    presence::set(&desktop, id, false).unwrap();
    no_lock(&fake, &mut events).await;

    // So does unpairing.
    presence::set(&desktop, id, true).unwrap();
    let conn = session(&identity, &registry, addr).await;
    leave(&desktop, conn).await;
    assert!(desktop.unpair(id).unwrap());
    no_lock(&fake, &mut events).await;
}

#[tokio::test]
async fn presence_lock_skips_a_locked_screen() {
    let (desktop, fake, addr, identity, registry) = presence_desktop().await;
    presence::set(&desktop, &identity.device_id, true).unwrap();
    let mut events = desktop.subscribe();
    fake.lock(true);
    let conn = session(&identity, &registry, addr).await;
    leave(&desktop, conn).await;
    no_lock(&fake, &mut events).await;
}

#[tokio::test]
async fn presence_lock_over_dbus() {
    let fake = Arc::new(FakeDesktop::default());
    let window = Duration::from_secs(30);
    let Some(desktop) = NotifyingDesktop::start_grace(window, fake.clone(), GRACE).await else {
        return;
    };
    let phone = desktop.phone().await;
    let client = &desktop.client;
    let id = phone.id.as_str();
    let presence_lock = async |id: &str| -> zbus::Result<bool> {
        call(client, "PresenceLock", &id)
            .await?
            .body()
            .deserialize()
    };

    // Off by default; set, it is saved in the registry and read back.
    assert!(!presence_lock(id).await.unwrap());
    call(client, "SetPresenceLock", &(id, true)).await.unwrap();
    assert!(presence_lock(id).await.unwrap());
    assert_eq!(desktop.daemon.registry.presence_lock(id), Some(true));

    // Unknown devices: InvalidArgs, nothing saved.
    let invalid = "org.freedesktop.DBus.Error.InvalidArgs";
    let error = presence_lock("nobody").await.unwrap_err();
    assert!(error.to_string().starts_with(invalid), "{error}");
    let error = call(client, "SetPresenceLock", &("nobody", true))
        .await
        .unwrap_err();
    assert!(error.to_string().starts_with(invalid), "{error}");
    assert_eq!(desktop.daemon.registry.presence_lock("nobody"), None);

    // Turned on while connected counts as seen: leaving locks, signalled.
    let rule = format!("type='signal',interface='{IFACE}',member='PresenceLocked'");
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), client, None)
        .await
        .unwrap();
    leave(&desktop.daemon, phone.conn).await;
    let locked = signal(&mut signals, "PresenceLocked").await;
    let locked: String = locked.body().deserialize().unwrap();
    assert_eq!(locked, id);
    assert_eq!(screen_locks(&fake), 1);
}

#[tokio::test]
async fn desktop_theme_follows_omarchy() {
    let current = temp_dir();
    std::fs::create_dir_all(current.join("theme")).unwrap();
    let colors = |accent: &str| {
        format!(
            "background = \"#121212\"\nforeground = \"#bebebe\"\naccent = \"{accent}\"\nred = \"#d35f5f\"\n"
        )
    };
    std::fs::write(current.join("theme/colors.toml"), colors("#e68e0d")).unwrap();
    std::fs::write(current.join("theme.name"), "matte-black\n").unwrap();
    let poll = Duration::from_millis(50);
    let dir = temp_dir();
    let daemon = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_desktop(Arc::new(FakeDesktop::default()))
        .with_theme(current.clone(), poll),
    );
    daemon.set_pairing(true);
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(server::serve(
        daemon.clone(),
        listener,
        approver(Arc::default(), true),
    ));
    tokio::spawn(omnilinkd::theme::watch(daemon.clone()));

    // Every session starts with the theme.
    let mut phone = Phone::connect(addr).await;
    assert_eq!(phone.conn.theme.name, "matte-black");
    assert_eq!(phone.conn.theme.accent, "#e68e0d");

    // A theme switch reaches the connected phone, once.
    std::fs::write(current.join("theme/colors.toml"), colors("#7ce3b6")).unwrap();
    let theme: v1::DesktopTheme = phone.receive().await;
    assert_eq!(theme.accent, "#7ce3b6");
    tokio::time::sleep(poll * 4).await;
    phone.got_nothing(&daemon).await;

    // No theme left: the empty theme, which means "use your own".
    std::fs::remove_file(current.join("theme/colors.toml")).unwrap();
    let theme: v1::DesktopTheme = phone.receive().await;
    assert_eq!(theme, v1::DesktopTheme::default());
}

#[tokio::test]
async fn the_phone_gets_the_wallpaper_it_asks_for() {
    use tokio::io::AsyncReadExt;
    let current = temp_dir();
    let backgrounds = current.join("theme/backgrounds");
    std::fs::create_dir_all(backgrounds.join("loops")).unwrap();
    let (still, moving) = (bytes(300_000), bytes(700_001));
    std::fs::write(backgrounds.join("1-day.jpg"), &still).unwrap();
    std::fs::write(backgrounds.join("loops/1-day.mp4"), &moving).unwrap();
    std::fs::write(backgrounds.join("2-night.png"), b"night").unwrap();
    std::fs::write(current.join("theme.name"), "koi-pond\n").unwrap();
    let link = |name: &str| {
        let _ = std::fs::remove_file(current.join("background"));
        std::os::unix::fs::symlink(backgrounds.join(name), current.join("background")).unwrap();
    };
    link("1-day.jpg");
    let poll = Duration::from_millis(50);
    let dir = temp_dir();
    let daemon = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_desktop(Arc::new(FakeDesktop::default()))
        .with_theme(current.clone(), poll),
    );
    daemon.set_pairing(true);
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(server::serve(
        daemon.clone(),
        listener,
        approver(Arc::default(), true),
    ));
    let mut phone = Phone::connect(addr).await;
    let mut events = daemon.subscribe();

    // Off until asked for, and then nothing can be fetched either.
    let ask = |file: &v1::WallpaperFile| v1::WallpaperRequest {
        sha256: file.sha256.clone(),
    };
    phone
        .conn
        .send(&v1::WallpaperRequest {
            sha256: vec![0; 32],
        })
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);

    phone
        .conn
        .send(&v1::WallpaperSync { enabled: true })
        .await
        .unwrap();
    let wallpaper: v1::Wallpaper = phone.receive().await;
    assert_eq!(
        (wallpaper.theme.as_str(), wallpaper.name.as_str()),
        ("koi-pond", "1-day")
    );
    let looped = wallpaper.r#loop.clone().unwrap();
    assert_eq!(looped.size, moving.len() as u64);

    // The loop, over a data connection; the user is not told.
    phone.conn.send(&ask(&looped)).await.unwrap();
    let offer: v1::FileOffer = phone.receive().await;
    assert!(offer.wallpaper);
    assert_eq!(offer.sha256, looped.sha256);
    let accept = v1::FileResponse {
        transfer_id: offer.transfer_id.clone(),
        accepted: true,
        ..Default::default()
    };
    phone.conn.send(&accept).await.unwrap();
    // The daemon must have read the answer before the data connection opens.
    phone.got_nothing(&daemon).await;
    let mut stream = Connection::connect(&phone.identity, "phone", addr)
        .await
        .unwrap()
        .open_transfer(&offer.transfer_id, 0)
        .await
        .unwrap();
    let mut got = Vec::new();
    stream.read_to_end(&mut got).await.unwrap();
    assert_eq!(got, moving);
    let done = v1::FileDone {
        transfer_id: offer.transfer_id,
        ok: true,
        ..Default::default()
    };
    phone.conn.send(&done).await.unwrap();

    // A change is announced once, and the old files are no longer served.
    link("2-night.png");
    let night: v1::Wallpaper = phone.receive().await;
    assert_eq!(night.name, "2-night");
    assert!(night.r#loop.is_none());
    phone.conn.send(&ask(&looped)).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    tokio::time::sleep(poll * 4).await;
    phone.got_nothing(&daemon).await;
    while let Ok(event) = events.try_recv() {
        assert!(
            !matches!(
                event,
                Event::TransferProgress { .. } | Event::TransferEnded { .. }
            ),
            "a wallpaper was announced as a transfer"
        );
    }

    // Off: changes no longer come.
    phone
        .conn
        .send(&v1::WallpaperSync { enabled: false })
        .await
        .unwrap();
    phone.got_nothing(&daemon).await;
    link("1-day.jpg");
    tokio::time::sleep(poll * 4).await;
    phone.got_nothing(&daemon).await;
}

#[tokio::test]
async fn the_phones_screen_shows_in_a_window() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let fake = Arc::new(FakeDesktop::default());
    let (desktop, addr) = start_with(
        Some(approver(Arc::default(), true)),
        fake.clone(),
        presence::GRACE,
    )
    .await;
    let phone = Phone::connect(addr).await;
    let mut events = desktop.subscribe();
    let screen = v1::StreamOpen {
        kind: v1::StreamKind::Screen as i32,
        ..Default::default()
    };
    let mut stream = Connection::connect(&phone.identity, "phone", addr)
        .await
        .unwrap()
        .open_stream(&screen)
        .await
        .unwrap();
    stream.write_all(b"h264").await.unwrap();
    stream.flush().await.unwrap();
    let on = Event::ScreenActive(phone.id.clone(), true);
    while events.recv().await.unwrap() != on {}
    assert_eq!(*fake.screens.lock().unwrap(), ["phone · OmniLink"]);
    // Not the virtual camera: a phone can mirror its screen and be a webcam at once.
    assert!(fake.camera.lock().unwrap().is_none());
    let mut window = fake.screen.lock().unwrap().take().unwrap();
    let mut seen = [0u8; 4];
    window.read_exact(&mut seen).await.unwrap();
    assert_eq!(&seen, b"h264");

    // The user closes the window: the phone's stream is closed.
    drop(window);
    stream.write_all(b"more").await.unwrap();
    stream.flush().await.unwrap();
    let off = Event::ScreenActive(phone.id.clone(), false);
    while events.recv().await.unwrap() != off {}
    assert_eq!(stream.read(&mut [0u8; 1]).await.unwrap_or(0), 0);
    assert!(!desktop.captures.active(&phone.id, v1::StreamKind::Screen));
}

fn workspace_map(title: &str) -> v1::WorkspaceMap {
    v1::WorkspaceMap {
        unavailable: String::new(),
        monitors: vec![v1::Monitor {
            name: "eDP-1".into(),
            width: 2048,
            height: 1152,
            active_workspace: 1,
            focused: true,
            ..Default::default()
        }],
        workspaces: vec![v1::Workspace {
            id: 1,
            name: "1".into(),
            monitor: "eDP-1".into(),
        }],
        windows: vec![v1::Window {
            address: "0xabc".into(),
            workspace: 1,
            width: 800,
            height: 600,
            app: "foot".into(),
            title: title.into(),
            focused: true,
            ..Default::default()
        }],
    }
}

fn unavailable(reason: &str) -> v1::WorkspaceMap {
    v1::WorkspaceMap {
        unavailable: reason.into(),
        ..Default::default()
    }
}

fn workspace_command(action: v1::workspace_command::Action) -> v1::WorkspaceCommand {
    v1::WorkspaceCommand {
        action: Some(action),
    }
}

#[tokio::test]
async fn workspace_map_follows_the_desktop_while_remote_input_is_allowed() {
    use omnilinkd::workspaces::{Address, Command};
    use v1::workspace_command::Action;
    let (desktop, fake, addr) = clipboard_desktop().await;
    fake.set_workspaces(Some(workspace_map("vim")));
    let mut phone = Phone::connect(addr).await;
    let watch = |on| v1::WorkspaceMapWatch { on };

    // Remote input off: no map, and commands are refused.
    phone.conn.send(&watch(true)).await.unwrap();
    assert_eq!(
        phone.receive::<v1::WorkspaceMap>().await,
        unavailable("off")
    );
    phone
        .conn
        .send(&workspace_command(Action::FocusWorkspace(1)))
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    // The phone never sends a map.
    phone.conn.send(&workspace_map("x")).await.unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::UnsupportedMessage);

    // Allowed, on a new session, which starts unwatched.
    assert!(desktop.registry.set_remote_input(&phone.id, true).unwrap());
    phone.reconnect(addr).await;
    assert!(phone.conn.remote_input.allowed);
    fake.set_workspaces(Some(workspace_map("vim")));
    phone.got_nothing(&desktop).await;
    phone.conn.send(&watch(true)).await.unwrap();
    assert_eq!(
        phone.receive::<v1::WorkspaceMap>().await,
        workspace_map("vim")
    );

    // A change arrives; a burst of them is coalesced.
    fake.set_workspaces(Some(workspace_map("vim: saved")));
    assert_eq!(
        phone.receive::<v1::WorkspaceMap>().await,
        workspace_map("vim: saved")
    );
    for i in 0..10 {
        fake.set_workspaces(Some(workspace_map(&format!("frame {i}"))));
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    let mut maps = 0;
    loop {
        maps += 1;
        let map: v1::WorkspaceMap = phone.receive().await;
        if map == workspace_map("frame 9") {
            break;
        }
    }
    assert!(maps <= 2, "{maps} maps for a burst of 100 ms");
    // An event without a change sends nothing.
    fake.set_workspaces(Some(workspace_map("frame 9")));
    tokio::time::sleep(Duration::from_millis(400)).await;
    phone.got_nothing(&desktop).await;

    // Commands reach the desktop and show the phone is in control.
    let move_to = |window: &str, workspace| {
        workspace_command(Action::Move(v1::MoveWindow {
            window: window.into(),
            workspace,
        }))
    };
    phone.send(&move_to("0xabc", 3)).await;
    phone
        .send(&workspace_command(Action::FocusWorkspace(2)))
        .await;
    let window = Address::parse("0xabc").unwrap();
    assert_eq!(
        fake.workspace_commands(),
        [Command::Move(window, 3), Command::FocusWorkspace(2)]
    );
    assert!(desktop.input.controlling(&phone.id));
    // Lua in an address, a window not on the desktop, a workspace out of range.
    for bad in [
        move_to(r#"0xabc" }) os.execute("x") --"#, 3),
        move_to("0xdead", 3),
        move_to("0xabc", 101),
    ] {
        phone.conn.send(&bad).await.unwrap();
        let error: v1::Error = phone.receive().await;
        assert_eq!(error.code(), v1::ErrorCode::Invalid);
    }
    assert!(fake.workspace_commands().is_empty());

    // Locked: the titles go, once, and commands are refused.
    fake.lock(true);
    assert!(!phone.receive::<v1::RemoteInputState>().await.allowed);
    assert_eq!(
        phone.receive::<v1::WorkspaceMap>().await,
        unavailable("locked")
    );
    phone
        .conn
        .send(&workspace_command(Action::FocusWorkspace(1)))
        .await
        .unwrap();
    let error: v1::Error = phone.receive().await;
    assert_eq!(error.code(), v1::ErrorCode::Invalid);
    fake.lock(false);
    assert!(phone.receive::<v1::RemoteInputState>().await.allowed);
    assert_eq!(
        phone.receive::<v1::WorkspaceMap>().await,
        workspace_map("frame 9")
    );

    // Off a compositor with a map; and nothing after watching stops.
    fake.set_workspaces(None);
    assert_eq!(
        phone.receive::<v1::WorkspaceMap>().await,
        unavailable("unsupported")
    );
    phone.send(&watch(false)).await;
    fake.set_workspaces(Some(workspace_map("gone")));
    tokio::time::sleep(Duration::from_millis(400)).await;
    phone.got_nothing(&desktop).await;
    assert!(
        fake.workspaces_changed
            .lock()
            .unwrap()
            .as_ref()
            .unwrap()
            .is_closed()
    );
}

/// In place of `alerts::SETTLE`.
const SETTLE: Duration = Duration::from_millis(300);

/// A daemon following the Herdr sessions in the returned folder, in pairing
/// mode.
async fn alerting() -> (Arc<Daemon>, PathBuf, SocketAddr) {
    // Socket paths have a length limit; the target folder may be deep.
    let config = std::env::temp_dir().join(format!("ol-{}", hex(&wire::random::<4>())));
    let dir = temp_dir();
    let herdr = Herdr::in_dir(config.clone(), Duration::from_millis(50));
    let daemon = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_desktop(Arc::new(FakeDesktop::default()))
        .with_alerts(vec![Arc::new(herdr)], SETTLE),
    );
    daemon.set_pairing(true);
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let approve = approver(Arc::default(), true);
    tokio::spawn(server::serve(daemon.clone(), listener, approve));
    (daemon, config, addr)
}

impl Phone {
    async fn alerts(&mut self, enabled: bool) {
        let sync = v1::AgentAlertsSync { enabled };
        self.conn.send(&sync).await.unwrap();
    }

    /// Reads lists until one has these (project, state, has an alert).
    async fn agents(&mut self, expected: &[(&str, v1::AgentState, bool)]) -> v1::AgentStates {
        let mut last = v1::AgentStates::default();
        let wanted = async {
            loop {
                last = self.receive().await;
                let agents = last.agents.iter();
                let got: Vec<_> = agents
                    .map(|a| (a.project.as_str(), a.state(), !a.alert_id.is_empty()))
                    .collect();
                if got == expected {
                    break;
                }
            }
        };
        if timeout(Duration::from_secs(5), wanted).await.is_err() {
            panic!("expected {expected:?}, last got {last:?}");
        }
        last
    }
}

#[tokio::test]
async fn agent_alerts_block_resume_flap_and_finish() {
    use v1::AgentState::{Blocked, Done, Working};
    let (daemon, config, addr) = alerting().await;
    let herdr = FakeHerdr::new(&config.join("herdr.sock"));
    // Blocked before anyone looked: listed, not an alert.
    herdr.set("w1:p1", "omnilink", "blocked");
    let mut phone = Phone::connect(addr).await;
    tokio::time::sleep(SETTLE).await;
    phone.got_nothing(&daemon).await;
    assert_eq!(herdr.subscriptions(), 0, "watched before a phone asked");

    phone.alerts(true).await;
    phone.agents(&[("omnilink", Blocked, false)]).await;
    herdr.set("w1:p1", "omnilink", "working");
    phone.agents(&[("omnilink", Working, false)]).await;

    // Two at once, the second in a pane opened just now.
    herdr.set("w1:p2", "site", "working");
    phone
        .agents(&[("omnilink", Working, false), ("site", Working, false)])
        .await;
    herdr.set("w1:p1", "omnilink", "blocked");
    herdr.set("w1:p2", "site", "done");
    let both = [("omnilink", Blocked, true), ("site", Done, true)];
    let states = phone.agents(&both).await;
    let ids = [&states.agents[0], &states.agents[1]].map(|a| (a.id.clone(), a.alert_id.clone()));
    assert_ne!(ids[0], ids[1]);
    assert_eq!(states.agents[0].name, "Claude");
    // The first run was under way when we first looked, the second was not.
    assert_eq!(states.agents[0].ran_seconds, 0);
    assert!(states.agents[1].ran_seconds >= 1);
    // Names only.
    let sent = olp::Message::encode_to_vec(&states);
    for private in ["secret", "w1", "term_", "/"] {
        let found = sent.windows(private.len()).any(|w| w == private.as_bytes());
        assert!(!found, "{private} sent to the phone");
    }

    // Resumed: its alert is over, the other one stands.
    herdr.set("w1:p1", "omnilink", "working");
    let states = phone
        .agents(&[("omnilink", Working, false), ("site", Done, true)])
        .await;
    assert_eq!(states.agents[1].alert_id, ids[1].1);

    // Flapping faster than the wait: nothing at all.
    for status in ["blocked", "working", "done", "working", "idle", "working"] {
        herdr.set("w1:p1", "omnilink", status);
        tokio::time::sleep(SETTLE / 4).await;
    }
    tokio::time::sleep(SETTLE * 2).await;
    phone.got_nothing(&daemon).await;

    // A closed pane takes its alert along.
    herdr.close("w1:p2");
    phone.agents(&[("omnilink", Working, false)]).await;

    // Herdr dropping events costs nothing: what changed is still news.
    herdr.lose_events();
    herdr.set("w1:p1", "omnilink", "blocked");
    phone.agents(&[("omnilink", Blocked, true)]).await;

    // Off: silence, and Herdr is left alone. It was only ever read.
    phone.alerts(false).await;
    phone.got_nothing(&daemon).await;
    herdr.set("w1:p1", "omnilink", "working");
    let before = herdr.subscriptions();
    herdr.set("w1:p3", "late", "blocked");
    tokio::time::sleep(SETTLE * 2).await;
    phone.got_nothing(&daemon).await;
    assert_eq!(herdr.subscriptions(), before);
    assert_eq!(herdr.refused(), Vec::<String>::new());
    std::fs::remove_dir_all(config).unwrap();
}

#[tokio::test]
async fn agent_alerts_survive_herdr_coming_and_going() {
    use v1::AgentState::{Blocked, Working};
    // Not installed: an empty list, no complaint.
    let (daemon, config, addr) = alerting().await;
    let mut phone = Phone::connect(addr).await;
    phone.alerts(true).await;
    phone.agents(&[]).await;
    tokio::time::sleep(SETTLE).await;
    phone.got_nothing(&daemon).await;

    // It starts, with a named session.
    let mut herdr = FakeHerdr::new(&config.join("herdr.sock"));
    let named = FakeHerdr::new(&config.join("sessions/work/herdr.sock"));
    herdr.set("w1:p1", "omnilink", "working");
    named.set("w1:p1", "site", "working");
    phone
        .agents(&[("omnilink", Working, false), ("site", Working, false)])
        .await;
    herdr.set("w1:p1", "omnilink", "blocked");
    phone
        .agents(&[("omnilink", Blocked, true), ("site", Working, false)])
        .await;

    // It stops: its agents are gone, the other session's are not.
    herdr.stop().await;
    phone.agents(&[("site", Working, false)]).await;
    // Back, still blocked: that is where things stand, not news.
    herdr.start();
    phone
        .agents(&[("omnilink", Blocked, false), ("site", Working, false)])
        .await;
    tokio::time::sleep(SETTLE * 2).await;
    phone.got_nothing(&daemon).await;
    // And it is followed again.
    herdr.set("w1:p1", "omnilink", "working");
    herdr.set("w1:p1", "omnilink", "blocked");
    herdr.set("w1:p1", "omnilink", "working");
    phone
        .agents(&[("omnilink", Working, false), ("site", Working, false)])
        .await;
    std::fs::remove_dir_all(config).unwrap();
}

/// A crash leaves Herdr's socket behind, and the wait between tries grows;
/// the next Herdr is followed right away all the same.
#[tokio::test]
async fn a_herdr_started_after_a_crash_is_not_kept_waiting() {
    use v1::AgentState::Working;
    let (_daemon, config, addr) = alerting().await;
    let mut herdr = FakeHerdr::new(&config.join("herdr.sock"));
    herdr.set("w1:p1", "omnilink", "working");
    let mut phone = Phone::connect(addr).await;
    phone.alerts(true).await;
    phone.agents(&[("omnilink", Working, false)]).await;
    herdr.stop().await;
    phone.agents(&[]).await;
    tokio::time::sleep(Duration::from_secs(2)).await;
    herdr.start();
    let back = phone.agents(&[("omnilink", Working, false)]);
    let back = tokio::time::timeout(Duration::from_millis(500), back).await;
    back.expect("followed at once");
    std::fs::remove_dir_all(config).unwrap();
}

#[tokio::test]
async fn a_phone_that_was_away_gets_only_what_still_holds() {
    use v1::AgentState::{Done, Working};
    let (daemon, config, addr) = alerting().await;
    let herdr = FakeHerdr::new(&config.join("herdr.sock"));
    herdr.set("w1:p1", "omnilink", "working");
    herdr.set("w1:p2", "site", "working");
    let mut phone = Phone::connect(addr).await;
    phone.alerts(true).await;
    phone
        .agents(&[("omnilink", Working, false), ("site", Working, false)])
        .await;

    // Away: one is blocked and resumes, the other is blocked, then finishes.
    let mut events = daemon.subscribe();
    drop(phone.conn);
    assert_eq!(next_event(&mut events).await, Event::DevicesChanged);
    herdr.set("w1:p1", "omnilink", "blocked");
    herdr.set("w1:p2", "site", "blocked");
    tokio::time::sleep(SETTLE * 2).await;
    herdr.set("w1:p1", "omnilink", "working");
    herdr.set("w1:p2", "site", "working");
    tokio::time::sleep(SETTLE * 2).await;
    herdr.set("w1:p2", "site", "done");
    tokio::time::sleep(SETTLE * 2).await;

    // Back: nothing before it asks, then one list with the one alert left.
    phone.conn = Connection::connect(&phone.identity, "phone", addr)
        .await
        .unwrap();
    phone.conn.open_session(&phone.registry).await.unwrap();
    phone.got_nothing(&daemon).await;
    phone.alerts(true).await;
    let first: v1::AgentStates = phone.receive().await;
    let now = [("omnilink", Working, false), ("site", Done, true)];
    let got = |a: &v1::AgentStatus| (a.project.clone(), a.state(), !a.alert_id.is_empty());
    let got: Vec<_> = first.agents.iter().map(got).collect();
    assert_eq!(got, now.map(|(p, s, a)| (p.to_string(), s, a)));
    phone.got_nothing(&daemon).await;

    // A reconnect repeats the alert under its id, so it is not a new one.
    phone.reconnect(addr).await;
    phone.alerts(true).await;
    let again: v1::AgentStates = phone.receive().await;
    assert_eq!(again.agents[1].alert_id, first.agents[1].alert_id);

    // Unpaired: nobody is left to watch for.
    daemon.unpair(&phone.id).unwrap();
    tokio::time::sleep(SETTLE).await;
    let before = herdr.subscriptions();
    herdr.set("w1:p3", "late", "blocked");
    tokio::time::sleep(SETTLE * 2).await;
    assert_eq!(herdr.subscriptions(), before);
    std::fs::remove_dir_all(config).unwrap();
}

/// Against the installed Herdr, on scratch folders: the fake above can only
/// be as right as our reading of it. `cargo test -- --ignored real_herdr`.
#[tokio::test]
#[ignore = "needs herdr installed"]
async fn agent_alerts_from_a_real_herdr() {
    use serde_json::{Value, json};
    use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
    use v1::AgentState::{Blocked, Done, Working};
    let (_daemon, config, addr) = alerting().await;
    let project = config.join("omnilink");
    std::fs::create_dir_all(&project).unwrap();
    let socket = config.join("herdr.sock");
    let start = || {
        tokio::process::Command::new("herdr")
            .arg("server")
            .env("HOME", &config)
            .env("XDG_CONFIG_HOME", &config)
            .env("XDG_STATE_HOME", &config)
            .env("XDG_DATA_HOME", &config)
            .env("XDG_RUNTIME_DIR", &config)
            .env("HERDR_SOCKET_PATH", &socket)
            .env("SHELL", "/bin/sh")
            .kill_on_drop(true)
            .stdout(std::process::Stdio::null())
            .spawn()
            .unwrap()
    };
    let call = async |method: &str, params: Value| -> Value {
        let stream = loop {
            match tokio::net::UnixStream::connect(&socket).await {
                Ok(stream) => break stream,
                Err(_) => tokio::time::sleep(Duration::from_millis(50)).await,
            }
        };
        let mut stream = BufReader::new(stream);
        let request = json!({"id": "t", "method": method, "params": params});
        let request = format!("{request}\n");
        stream.write_all(request.as_bytes()).await.unwrap();
        let mut line = String::new();
        stream.read_line(&mut line).await.unwrap();
        let reply: Value = serde_json::from_str(&line).unwrap();
        assert!(reply.get("error").is_none(), "{method}: {reply}");
        reply["result"].clone()
    };
    let report = async |pane: &Value, state: &str| {
        let params = json!({"pane_id": pane, "source": "test", "agent": "claude", "state": state});
        call("pane.report_agent", params).await;
    };
    let mut herdr = start();
    let mut phone = Phone::connect(addr).await;
    phone.alerts(true).await;

    let params = json!({"cwd": project, "label": "x"});
    let first = call("workspace.create", params).await["root_pane"]["pane_id"].clone();
    report(&first, "working").await;
    phone.agents(&[("omnilink", Working, false)]).await;
    report(&first, "blocked").await;
    phone.agents(&[("omnilink", Blocked, true)]).await;
    report(&first, "working").await;
    phone.agents(&[("omnilink", Working, false)]).await;

    // A second agent in a pane opened meanwhile.
    let params = json!({"target_pane_id": first, "direction": "right", "cwd": project});
    let second = call("pane.split", params).await["pane"]["pane_id"].clone();
    report(&second, "blocked").await;
    let states = loop {
        let states: v1::AgentStates = phone.receive().await;
        if states.agents.iter().any(|a| !a.alert_id.is_empty()) {
            break states;
        }
    };
    assert_eq!(states.agents.len(), 2);
    call("pane.close", json!({"pane_id": second})).await;
    phone.agents(&[("omnilink", Working, false)]).await;

    // Herdr calls idle "done" until its user has looked.
    report(&first, "idle").await;
    let last = phone.receive::<v1::AgentStates>().await.agents.remove(0);
    assert!(!last.alert_id.is_empty());
    assert!(matches!(last.state(), Done | v1::AgentState::Idle));

    herdr.kill().await.unwrap();
    phone.agents(&[]).await;
    std::fs::remove_dir_all(config).unwrap();
}
