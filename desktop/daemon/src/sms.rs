//! Feature 5.3: sending an SMS from the phone. The phone decides: its user
//! allows each computer, and it checks the number, the text and the rate
//! again. Incoming calls need nothing here; they arrive as the dialer's
//! notification (`notifications.rs`).

use crate::{dbus, link, notifications, server::Daemon, wire};
use anyhow::{Context, Result, bail, ensure};
use olp::v1;
use std::time::Duration;

/// Sending takes the radio a few seconds; the phone gives up after 30.
const SEND_TIMEOUT: Duration = Duration::from_secs(40);
pub const MAX_TEXT: usize = 1600;
const MAX_NUMBER: usize = 32;

/// The phone's rules (`Sms.kt`), checked here too so a mistake shows at once.
pub fn validate(number: &str, text: &str) -> Result<()> {
    let digits = number.strip_prefix('+').unwrap_or(number);
    ensure!(
        number.len() <= MAX_NUMBER
            && digits.chars().any(|c| c.is_ascii_digit())
            && digits
                .chars()
                .all(|c| c.is_ascii_digit() || " -.()".contains(c)),
        "not a phone number"
    );
    ensure!(!text.trim().is_empty(), "the message is empty");
    ensure!(
        text.encode_utf16().count() <= MAX_TEXT,
        "the message is over {MAX_TEXT} characters"
    );
    Ok(())
}

/// Has connected device `id` send the SMS; returns once its radio has.
pub async fn send(daemon: &Daemon, id: &str, number: &str, text: &str) -> Result<()> {
    validate(number, text)?;
    let message = v1::SendSms {
        number: number.into(),
        text: text.into(),
    };
    let envelope = wire::pack(&daemon.identity.device_id, "", &message);
    notifications::confirmed(daemon, id, envelope, SEND_TIMEOUT).await
}

/// `omnilinkd send-sms`: asks the running daemon on `bus`; returns the
/// phone's name.
pub async fn request(
    bus: &zbus::Connection,
    number: &str,
    text: &str,
    prefix: Option<&str>,
) -> Result<String> {
    validate(number, text)?;
    let (id, name) = link::pick_device(bus, prefix).await?;
    let (dest, path, iface) = (Some(dbus::NAME), dbus::PATH, Some(dbus::INTERFACE));
    let sent = bus
        .call_method(dest, path, iface, "SendSms", &(&id, number, text))
        .await;
    match sent {
        Ok(_) => Ok(name),
        Err(zbus::Error::FDO(error)) => match *error {
            // The phone's own words ("The phone refused it: …").
            zbus::fdo::Error::Failed(reason) => bail!("{reason}"),
            error => Err(error).with_context(|| format!("could not send it from {name}")),
        },
        Err(error) => Err(error).with_context(|| format!("could not send it from {name}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn numbers_and_texts() {
        assert!(validate("+1 (555) 010-9999", "hi").is_ok());
        assert!(validate("0712.345.678", "hi").is_ok());
        for number in ["", "+", "abc", "555;1", "1".repeat(33).as_str(), "+-"] {
            assert!(validate(number, "hi").is_err(), "{number}");
        }
        assert!(validate("555", " \n").is_err());
        assert!(validate("555", &"é".repeat(MAX_TEXT)).is_ok());
        assert!(validate("555", &"😀".repeat(MAX_TEXT / 2 + 1)).is_err());
    }
}
