//! Pairing: a short authentication string with a commitment.
//!
//! Both devices show a 6-digit code derived from both certificates and two
//! fresh nonces. The initiator commits to its nonce before seeing the
//! responder's, so someone in the middle cannot search for values that make
//! the two codes agree; they get one guess in a million per attempt.

use crate::wire;
use anyhow::{Result, bail, ensure};
use olp::v1;
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncWrite};

const CODE_DOMAIN: &[u8] = b"OLP-PAIR-1";

pub fn commitment(nonce: &[u8]) -> Vec<u8> {
    Sha256::digest(nonce).to_vec()
}

/// The code both users compare. Inputs are the raw DER certificates each side
/// saw in the TLS handshake, so the code is bound to this exact connection.
pub fn code(
    initiator_cert: &[u8],
    responder_cert: &[u8],
    initiator_nonce: &[u8],
    responder_nonce: &[u8],
) -> String {
    let mut hasher = Sha256::new();
    hasher.update(CODE_DOMAIN);
    hasher.update(Sha256::digest(initiator_cert));
    hasher.update(Sha256::digest(responder_cert));
    hasher.update(initiator_nonce);
    hasher.update(responder_nonce);
    let digest = hasher.finalize();
    let number = u32::from_be_bytes([digest[0], digest[1], digest[2], digest[3]]) % 1_000_000;
    format!("{number:06}")
}

/// What the user is asked to approve.
#[derive(Clone, Debug)]
pub struct Prompt {
    pub device_id: String,
    pub device_name: String,
    pub code: String,
}

/// Exchanges confirmations. Returns true only if both users accepted.
async fn confirm<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    own_id: &str,
    accepted: bool,
) -> Result<bool> {
    wire::send(
        stream,
        own_id,
        "",
        &v1::PairingConfirm {
            confirmed: accepted,
        },
    )
    .await?;
    let theirs: v1::PairingConfirm = wire::unpack(&wire::read(stream).await?)?;
    Ok(accepted && theirs.confirmed)
}

/// Runs the initiating side. `approve` shows the code to the user.
pub async fn initiate<S, F, Fut>(
    stream: &mut S,
    own: &v1::DeviceInfo,
    own_cert: &[u8],
    peer_cert: &[u8],
    approve: F,
) -> Result<Option<v1::DeviceInfo>>
where
    S: AsyncRead + AsyncWrite + Unpin,
    F: FnOnce(Prompt) -> Fut,
    Fut: Future<Output = bool>,
{
    let nonce = wire::random::<32>();
    let request = v1::PairingRequest {
        device: Some(own.clone()),
        commitment: commitment(&nonce),
    };
    wire::send(stream, &own.device_id, "", &request).await?;

    let response: v1::PairingResponse = wire::unpack(&wire::read(stream).await?)?;
    ensure!(response.accepted, "peer is not accepting pairing requests");
    ensure!(response.nonce.len() == 32, "bad pairing nonce");
    let peer = response.device.unwrap_or_default();

    let reveal = v1::PairingReveal {
        nonce: nonce.to_vec(),
    };
    wire::send(stream, &own.device_id, "", &reveal).await?;

    let prompt = Prompt {
        device_id: crate::identity::fingerprint(peer_cert),
        device_name: peer.name.clone(),
        code: code(own_cert, peer_cert, &nonce, &response.nonce),
    };
    let accepted = approve(prompt).await;
    Ok(confirm(stream, &own.device_id, accepted)
        .await?
        .then_some(peer))
}

/// Runs the responding side, given the already-received PairingRequest.
pub async fn respond<S, F, Fut>(
    stream: &mut S,
    request: v1::PairingRequest,
    own: &v1::DeviceInfo,
    own_cert: &[u8],
    peer_cert: &[u8],
    approve: F,
) -> Result<Option<v1::DeviceInfo>>
where
    S: AsyncRead + AsyncWrite + Unpin,
    F: FnOnce(Prompt) -> Fut,
    Fut: Future<Output = bool>,
{
    ensure!(request.commitment.len() == 32, "bad pairing commitment");
    let peer = request.device.unwrap_or_default();
    let nonce = wire::random::<32>();
    let response = v1::PairingResponse {
        accepted: true,
        device: Some(own.clone()),
        nonce: nonce.to_vec(),
    };
    wire::send(stream, &own.device_id, "", &response).await?;

    let reveal: v1::PairingReveal = wire::unpack(&wire::read(stream).await?)?;
    if commitment(&reveal.nonce) != request.commitment {
        bail!("pairing nonce does not match its commitment");
    }

    let prompt = Prompt {
        device_id: crate::identity::fingerprint(peer_cert),
        device_name: peer.name.clone(),
        code: code(peer_cert, own_cert, &reveal.nonce, &nonce),
    };
    // The initiator sends its confirmation when its user answers and then
    // waits for ours, so keep reading while our user decides: a rejection or
    // a hang-up withdraws our prompt at once instead of leaving it up until
    // answered or timed out. (A select drops the losing branch's future, so
    // dropping `ours` cancels the prompt.)
    let (mut reader, mut writer) = tokio::io::split(&mut *stream);
    let mut ours = Box::pin(async {
        let accepted = approve(prompt).await;
        let confirm = v1::PairingConfirm {
            confirmed: accepted,
        };
        wire::send(&mut writer, &own.device_id, "", &confirm).await?;
        anyhow::Ok(accepted)
    });
    let theirs = tokio::select! {
        theirs = read_confirm(&mut reader) => theirs?,
        ours = &mut ours => return Ok((ours? && read_confirm(&mut reader).await?).then_some(peer)),
    };
    let paired = if theirs {
        tokio::select! {
            ours = &mut ours => ours?,
            _ = wire::read(&mut reader) => bail!("the device left before the pairing was confirmed"),
        }
    } else {
        // Still answer, so the initiator is not left waiting.
        drop(ours);
        let reject = v1::PairingConfirm { confirmed: false };
        wire::send(&mut writer, &own.device_id, "", &reject).await?;
        false
    };
    Ok(paired.then_some(peer))
}

async fn read_confirm<R: AsyncRead + Unpin>(reader: &mut R) -> Result<bool> {
    let theirs: v1::PairingConfirm = wire::unpack(&wire::read(reader).await?)?;
    Ok(theirs.confirmed)
}

/// What the pairing QR code holds: this computer's device id (the phone
/// checks the certificate it meets against it), its port and addresses.
/// The phone's `PairingInvite.parse` reads it.
pub fn invite_uri(id: &str, hosts: &[String], port: u16) -> String {
    format!(
        "omnilink://pair?id={id}&port={port}&hosts={}",
        hosts.join(",")
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The same string is parsed in PairingTest.kt and built in the app's tests.
    #[test]
    fn invite_uri_matches_the_phone() {
        let hosts = ["192.168.1.5".to_string(), "10.0.0.2".to_string()];
        assert_eq!(
            invite_uri("ab12", &hosts, 47821),
            "omnilink://pair?id=ab12&port=47821&hosts=192.168.1.5,10.0.0.2"
        );
    }

    /// The same vector is asserted in the Android tests (PairingTest.kt).
    #[test]
    fn code_matches_shared_vector() {
        let got = code(b"initiator-cert", b"responder-cert", &[1u8; 32], &[2u8; 32]);
        assert_eq!(got, SHARED_VECTOR);
        assert_ne!(
            got,
            code(b"responder-cert", b"initiator-cert", &[1u8; 32], &[2u8; 32])
        );
    }

    const SHARED_VECTOR: &str = "822509";
}
