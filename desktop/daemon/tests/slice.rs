//! The Phase 1 vertical slice end to end over loopback TLS:
//! pair, open a session, exchange a message, reconnect, revoke.
//! Then sessions carrying messages both ways, and the D-Bus API.

use olp::v1;
use omnilinkd::{
    battery::Reading,
    client::Connection,
    clipboard::{self, Desktop},
    identity::{Identity, hex},
    pairing::Prompt,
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

/// Stands in for the desktop clipboard, lock screen and browser.
#[derive(Default)]
struct FakeDesktop {
    clipboard: Mutex<Vec<String>>,
    locked: std::sync::atomic::AtomicBool,
    opened: Mutex<Vec<String>>,
    icons: Option<PathBuf>,
}

impl FakeDesktop {
    fn set(&self) -> Vec<String> {
        self.clipboard.lock().unwrap().clone()
    }

    fn opened(&self) -> Vec<String> {
        self.opened.lock().unwrap().clone()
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

    fn locked(&self) -> Pending<'_, bool> {
        let locked = self.locked.load(std::sync::atomic::Ordering::Relaxed);
        Box::pin(async move { locked })
    }

    fn open_url<'a>(&'a self, url: &'a str) -> Pending<'a, anyhow::Result<()>> {
        self.opened.lock().unwrap().push(url.into());
        Box::pin(async { Ok(()) })
    }

    fn icon_dir(&self) -> Option<PathBuf> {
        self.icons.clone()
    }
}

/// Starts a daemon; `None` means pairing mode is off.
async fn start(approver: Option<Approver>) -> (Arc<Daemon>, SocketAddr) {
    start_with(approver, Arc::new(FakeDesktop::default())).await
}

async fn start_with(
    approver: Option<Approver>,
    desktop: Arc<FakeDesktop>,
) -> (Arc<Daemon>, SocketAddr) {
    let dir = temp_dir();
    let daemon = Arc::new(
        Daemon::new(
            Identity::load_or_create(&dir).unwrap(),
            Registry::new(dir.join("devices.json")),
            "desktop".into(),
        )
        .with_desktop(desktop),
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
    let (desktop, addr) = start_with(Some(approver(Arc::default(), true)), fake.clone()).await;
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
        #[zbus(signal_emitter)] emitter: zbus::object_server::SignalEmitter<'_>,
    ) -> zbus::fdo::Result<()> {
        self.calls.send(Call::Close(id)).unwrap();
        Ok(Self::notification_closed(&emitter, id, 3).await?)
    }

    #[zbus(signal)]
    async fn notification_closed(
        emitter: &zbus::object_server::SignalEmitter<'_>,
        id: u32,
        reason: u32,
    ) -> zbus::Result<()>;

    #[zbus(signal)]
    async fn action_invoked(
        emitter: &zbus::object_server::SignalEmitter<'_>,
        id: u32,
        action: &str,
    ) -> zbus::Result<()>;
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
            .with_desktop(screen),
        );
        let (served, approver) = omnilinkd::dbus::serve(desktop.clone(), bus.connect(), window)
            .await
            .unwrap();
        omnilinkd::notifications::attach(&desktop, served.clone());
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
