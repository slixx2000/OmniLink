//! Framing: each Envelope is sent as a 4-byte big-endian length followed by
//! the encoded Envelope.

use anyhow::{Result, bail, ensure};
use olp::{Message, Name, PROTOCOL_VERSION, v1};
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

/// Control messages are small. File contents never travel in an Envelope.
pub const MAX_FRAME: usize = 1024 * 1024;

pub fn random<const N: usize>() -> [u8; N] {
    let mut bytes = [0u8; N];
    getrandom::fill(&mut bytes).expect("operating system random source");
    bytes
}

/// Wraps `message` in an Envelope. `request_id` is the message being answered,
/// or empty.
pub fn pack<M: Message + Name>(sender_id: &str, request_id: &str, message: &M) -> v1::Envelope {
    v1::Envelope {
        message_id: crate::identity::hex(&random::<16>()),
        request_id: request_id.into(),
        protocol_version: Some(PROTOCOL_VERSION),
        message_type: M::full_name(),
        sender_id: sender_id.into(),
        timestamp: SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_millis() as i64),
        payload: message.encode_to_vec(),
    }
}

/// Decodes the payload as `M`, failing if the envelope carries something else.
pub fn unpack<M: Message + Name + Default>(envelope: &v1::Envelope) -> Result<M> {
    if envelope.message_type == v1::Error::full_name() && M::full_name() != v1::Error::full_name() {
        let error = v1::Error::decode(envelope.payload.as_slice())?;
        bail!("peer reported {:?}: {}", error.code(), error.message);
    }
    ensure!(
        envelope.message_type == M::full_name(),
        "expected {}, got {}",
        M::full_name(),
        envelope.message_type
    );
    Ok(M::decode(envelope.payload.as_slice())?)
}

pub async fn write<W: AsyncWrite + Unpin>(stream: &mut W, envelope: &v1::Envelope) -> Result<()> {
    let body = envelope.encode_to_vec();
    ensure!(body.len() <= MAX_FRAME, "frame too large");
    stream.write_all(&(body.len() as u32).to_be_bytes()).await?;
    stream.write_all(&body).await?;
    stream.flush().await?;
    Ok(())
}

pub async fn read<R: AsyncRead + Unpin>(stream: &mut R) -> Result<v1::Envelope> {
    let len = stream.read_u32().await? as usize;
    ensure!(len <= MAX_FRAME, "frame too large: {len} bytes");
    let mut body = vec![0u8; len];
    stream.read_exact(&mut body).await?;
    Ok(v1::Envelope::decode(body.as_slice())?)
}

/// Sends `message` and returns the id it was sent with.
pub async fn send<W, M>(
    stream: &mut W,
    sender_id: &str,
    request_id: &str,
    message: &M,
) -> Result<String>
where
    W: AsyncWrite + Unpin,
    M: Message + Name,
{
    let envelope = pack(sender_id, request_id, message);
    write(stream, &envelope).await?;
    Ok(envelope.message_id)
}

pub async fn send_error<W: AsyncWrite + Unpin>(
    stream: &mut W,
    sender_id: &str,
    request_id: &str,
    code: v1::ErrorCode,
    message: &str,
) -> Result<()> {
    let error = v1::Error {
        code: code as i32,
        message: message.into(),
    };
    send(stream, sender_id, request_id, &error).await.map(drop)
}

/// A peer speaking a different major version cannot be understood.
pub fn check_version(envelope: &v1::Envelope) -> Result<()> {
    let theirs = envelope.protocol_version.unwrap_or_default();
    ensure!(
        theirs.major == PROTOCOL_VERSION.major,
        "unsupported protocol version {}.{}.{}",
        theirs.major,
        theirs.minor,
        theirs.patch
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn frame_round_trip_and_size_limit() {
        let sent = pack("a", "", &v1::Ping {});
        let mut buffer = Vec::new();
        write(&mut buffer, &sent).await.unwrap();
        assert_eq!(read(&mut buffer.as_slice()).await.unwrap(), sent);
        assert!(unpack::<v1::Pong>(&sent).is_err());

        let oversized = ((MAX_FRAME + 1) as u32).to_be_bytes();
        assert!(read(&mut oversized.as_slice()).await.is_err());
    }
}
