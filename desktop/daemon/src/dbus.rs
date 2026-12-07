//! The daemon's local API on the D-Bus session bus: interface
//! `dev.omnilink.Daemon1` at `/dev/omnilink/Daemon`, name `dev.omnilink.Daemon`.
//!
//! A feature extends it in place: a method or property on `Api`, and, when
//! daemon state changes on its own (a phone reports its battery), a
//! `server::Event` variant turned into a signal in `forward`.

use crate::{
    battery::Reading,
    identity::hex,
    link,
    pairing::Prompt,
    server::{Approver, Daemon, Event},
    wire,
};
use anyhow::Result;
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
};
use tokio::sync::{broadcast::error::RecvError, oneshot};
use tracing::warn;
use zbus::{connection, fdo, interface, object_server::SignalEmitter};

pub const NAME: &str = "dev.omnilink.Daemon";
pub const PATH: &str = "/dev/omnilink/Daemon";
/// For clients; `#[interface]` below needs the literal.
pub const INTERFACE: &str = "dev.omnilink.Daemon1";

/// Pairing prompts waiting for `AnswerPairing`, by request id.
type Pending = Arc<Mutex<HashMap<String, oneshot::Sender<bool>>>>;

struct Api {
    daemon: Arc<Daemon>,
    pending: Pending,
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
        match self.daemon.unpair(id) {
            Ok(true) => Ok(()),
            Ok(false) => Err(fdo::Error::InvalidArgs(format!("no paired device {id}"))),
            Err(error) => Err(failed(error)),
        }
    }

    /// Pairing requests are declined unless pairing mode is on.
    #[zbus(property)]
    fn pairing(&self) -> bool {
        self.daemon.pairing()
    }

    async fn set_pairing(
        &self,
        enabled: bool,
        #[zbus(signal_emitter)] emitter: SignalEmitter<'_>,
    ) -> fdo::Result<()> {
        self.daemon.set_pairing(enabled);
        Ok(self.pairing_changed(&emitter).await?)
    }

    /// Answers a `PairingRequested` signal: does the code match?
    fn answer_pairing(&self, request_id: &str, accept: bool) -> fdo::Result<()> {
        let waiting = self.pending.lock().unwrap().remove(request_id);
        match waiting.map(|answer| answer.send(accept)) {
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

    /// Sends `url` to a connected device, which offers to open it. Refused
    /// (InvalidArgs) unless it is an http(s) link of at most 8 KiB with no
    /// whitespace, and the device is connected.
    async fn send_link(&self, id: &str, url: &str) -> fdo::Result<()> {
        link::send(&self.daemon, id, url)
            .await
            .map_err(|error| fdo::Error::InvalidArgs(format!("{error:#}")))
    }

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

    /// A link from the device was opened in the browser. The URL itself
    /// never goes over D-Bus.
    #[zbus(signal)]
    async fn link_opened(emitter: &SignalEmitter<'_>, id: &str) -> zbus::Result<()>;
}

fn battery_args(reading: Option<Reading>) -> (bool, u32, bool) {
    reading.map_or((false, 0, false), |r| (true, r.percent, r.charging))
}

fn failed(error: anyhow::Error) -> fdo::Error {
    fdo::Error::Failed(format!("{error:#}"))
}

/// Serves the API on the bus `builder` connects to (`Builder::session()` in
/// the daemon). Keep the returned connection alive; the approver asks D-Bus
/// clients to confirm pairing codes.
pub async fn serve(
    daemon: Arc<Daemon>,
    builder: connection::Builder<'_>,
) -> Result<(zbus::Connection, Approver)> {
    let pending = Pending::default();
    let api = Api {
        daemon: daemon.clone(),
        pending: pending.clone(),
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
    tokio::spawn(forward(daemon, emitter.clone()));

    let approver: Approver = Arc::new(move |prompt: Prompt| {
        let (pending, emitter) = (pending.clone(), emitter.clone());
        Box::pin(async move {
            let request_id = hex(&wire::random::<8>());
            let (answer, answered) = oneshot::channel();
            {
                let mut pending = pending.lock().unwrap();
                // Requests whose pairing timed out are no longer awaited.
                pending.retain(|_, waiting| !waiting.is_closed());
                pending.insert(request_id.clone(), answer);
            }
            let asked =
                Api::pairing_requested(&emitter, &request_id, &prompt.device_name, &prompt.code);
            if let Err(error) = asked.await {
                warn!("could not ask for pairing approval: {error}");
                return false;
            }
            answered.await.unwrap_or(false)
        })
    });
    Ok((connection, approver))
}

/// Turns daemon events into signals.
async fn forward(daemon: Arc<Daemon>, emitter: SignalEmitter<'static>) {
    let mut events = daemon.subscribe();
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
            Err(RecvError::Closed) => return,
        };
        if let Err(error) = sent {
            warn!("D-Bus signal failed: {error}");
        }
    }
}
