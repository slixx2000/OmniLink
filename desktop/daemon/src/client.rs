//! The connecting side of OLP. Phones are the usual clients; this Rust client
//! exists for desktop-to-desktop links and for the integration tests.

use crate::{
    device_info,
    identity::{Identity, fingerprint},
    pairing::{self, Prompt},
    registry::Registry,
    tls, wire,
};
use anyhow::{Context, Result, bail, ensure};
use olp::{Message, Name, v1};
use rustls::pki_types::ServerName;
use std::{
    future::Future,
    net::SocketAddr,
    time::{Duration, Instant},
};
use tokio::{net::TcpStream, time::timeout};
use tokio_rustls::{TlsConnector, client::TlsStream};

pub const PING_INTERVAL: Duration = Duration::from_secs(10);
const REPLY_TIMEOUT: Duration = Duration::from_secs(10);

pub struct Connection {
    stream: TlsStream<TcpStream>,
    own: v1::DeviceInfo,
    own_cert: Vec<u8>,
    peer_cert: Vec<u8>,
    /// Fingerprint of the certificate the peer proved it holds.
    pub peer_id: String,
    /// What the daemon said about remote input right after its Hello.
    pub remote_input: v1::RemoteInputState,
    /// What the daemon said about agent tasks right after that.
    pub agent_tasks: v1::AgentTaskState,
    pub theme: v1::DesktopTheme,
}

impl Connection {
    pub async fn connect(identity: &Identity, name: &str, addr: SocketAddr) -> Result<Self> {
        let connector = TlsConnector::from(tls::client_config(identity)?);
        let tcp = timeout(REPLY_TIMEOUT, TcpStream::connect(addr)).await??;
        tcp.set_nodelay(true)?;
        // The name is not used for verification; trust comes from the fingerprint.
        let server_name = ServerName::try_from("omnilink")?;
        let stream = timeout(REPLY_TIMEOUT, connector.connect(server_name, tcp)).await??;
        let peer_cert = stream
            .get_ref()
            .1
            .peer_certificates()
            .and_then(|certs| certs.first())
            .context("peer sent no certificate")?
            .to_vec();
        Ok(Self {
            stream,
            own: device_info(&identity.device_id, name),
            own_cert: identity.cert_der.clone(),
            peer_id: fingerprint(&peer_cert),
            peer_cert,
            remote_input: Default::default(),
            agent_tasks: Default::default(),
            theme: Default::default(),
        })
    }

    /// Pairs with the peer, recording it in `registry` if both users accept.
    pub async fn pair<F, Fut>(&mut self, registry: &Registry, approve: F) -> Result<bool>
    where
        F: FnOnce(Prompt) -> Fut,
        Fut: Future<Output = bool>,
    {
        let peer = pairing::initiate(
            &mut self.stream,
            &self.own,
            &self.own_cert,
            &self.peer_cert,
            approve,
        )
        .await?;
        if let Some(peer) = &peer {
            registry.trust(&self.peer_id, &peer.name)?;
        }
        Ok(peer.is_some())
    }

    /// Starts a session with an already-paired peer. The daemon follows its
    /// Hello with `RemoteInputState`, `AgentTaskState` and `DesktopTheme`,
    /// kept in `remote_input`, `agent_tasks` and `theme`.
    pub async fn open_session(&mut self, registry: &Registry) -> Result<v1::DeviceInfo> {
        ensure!(registry.is_trusted(&self.peer_id), "peer is not paired");
        let hello = v1::Hello {
            device: Some(self.own.clone()),
        };
        wire::send(&mut self.stream, &self.own.device_id, "", &hello).await?;
        let reply: v1::Hello = self.receive(registry).await?;
        let peer = reply.device.unwrap_or_default();
        ensure!(
            peer.device_id == self.peer_id,
            "device id does not match certificate"
        );
        self.remote_input = self.receive(registry).await?;
        self.agent_tasks = self.receive(registry).await?;
        self.theme = self.receive(registry).await?;
        Ok(peer)
    }

    /// Turns this fresh connection into the data connection of an accepted
    /// file transfer, as the phone does: `TransferOpen` as the first frame,
    /// then raw bytes either way on the returned stream.
    pub async fn open_transfer(
        self,
        transfer_id: &str,
        offset: u64,
    ) -> Result<TlsStream<TcpStream>> {
        let open = v1::TransferOpen {
            transfer_id: transfer_id.into(),
            offset,
        };
        self.open_stream(&open).await
    }

    /// Turns this fresh connection into a data connection whose first frame
    /// is `first` (`TransferOpen`, `StreamOpen`), as the phone does.
    pub async fn open_stream<M: Message + Name>(
        mut self,
        first: &M,
    ) -> Result<TlsStream<TcpStream>> {
        wire::send(&mut self.stream, &self.own.device_id, "", first).await?;
        Ok(self.stream)
    }

    /// Sends a Ping and returns the round-trip time.
    pub async fn ping(&mut self, registry: &Registry) -> Result<Duration> {
        let started = Instant::now();
        wire::send(&mut self.stream, &self.own.device_id, "", &v1::Ping {}).await?;
        let _: v1::Pong = self.receive(registry).await?;
        Ok(started.elapsed())
    }

    /// Sends a message that is not a reply; returns its message id.
    pub async fn send<M: Message + Name>(&mut self, message: &M) -> Result<String> {
        wire::send(&mut self.stream, &self.own.device_id, "", message).await
    }

    /// Sends a message answering the one with id `request_id`.
    pub async fn reply<M: Message + Name>(&mut self, request_id: &str, message: &M) -> Result<()> {
        wire::send(&mut self.stream, &self.own.device_id, request_id, message)
            .await
            .map(drop)
    }

    /// Reads the next message, a reply or one the peer sent unprompted,
    /// dropping our trust in the peer if it says we are no longer paired.
    pub async fn receive<M: Message + Name + Default>(&mut self, registry: &Registry) -> Result<M> {
        let envelope = self.receive_envelope(registry).await?;
        wire::unpack(&envelope)
    }

    /// `receive`, keeping the envelope (to answer it with `reply`).
    pub async fn receive_envelope(&mut self, registry: &Registry) -> Result<v1::Envelope> {
        let envelope = timeout(REPLY_TIMEOUT, wire::read(&mut self.stream)).await??;
        wire::check_version(&envelope)?;
        let unauthorized = envelope.message_type == v1::Error::full_name()
            && v1::Error::decode(envelope.payload.as_slice())?.code()
                == v1::ErrorCode::Unauthorized;
        if unauthorized || envelope.message_type == v1::Revoke::full_name() {
            registry.revoke(&self.peer_id)?;
            bail!("peer revoked the pairing");
        }
        Ok(envelope)
    }
}
