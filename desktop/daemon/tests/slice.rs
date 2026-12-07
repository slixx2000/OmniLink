//! The Phase 1 vertical slice end to end over loopback TLS:
//! pair, open a session, exchange a message, reconnect, revoke.
//! Then sessions carrying messages both ways, and the D-Bus API.

use olp::v1;
use omnilinkd::{
    battery::Reading,
    client::Connection,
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

/// Starts a daemon; `None` means pairing mode is off.
async fn start(approver: Option<Approver>) -> (Arc<Daemon>, SocketAddr) {
    let dir = temp_dir();
    let daemon = Arc::new(Daemon::new(
        Identity::load_or_create(&dir).unwrap(),
        Registry::new(dir.join("devices.json")),
        "desktop".into(),
    ));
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
    let desktop = Arc::new(Daemon::new(
        Identity::load_or_create(&dir).unwrap(),
        Registry::new(dir.join("devices.json")),
        "desktop".into(),
    ));
    let (_served, approver) = omnilinkd::dbus::serve(desktop.clone(), bus.connect())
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

    // Pairing mode is off until a client turns it on.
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
