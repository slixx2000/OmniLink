//! Feature 2.5: link sharing, both directions, as `OpenUrl`.
//!
//! Phone → desktop: a valid link is opened in the default browser unless the
//! screen is locked; anything else is refused with `Error{INVALID}`. D-Bus
//! signals `LinkOpened(id)`, never the URL. Desktop → phone: D-Bus
//! `SendLink(id, url)`, which `omnilinkd send-link` calls (`request`).
//!
//! No opt-in: pairing authorizes it, the phone opens a link only when its
//! user taps it, and the desktop only opens http(s), never a file or an
//! argument `xdg-open` could read as an option.

use crate::{
    dbus,
    server::{Daemon, Event},
};
use anyhow::{Context, Result, bail, ensure};
use olp::v1;
use std::io::BufRead;
use tracing::info;

/// Longer links are refused, not truncated.
pub const MAX_URL: usize = 8 * 1024;

/// An absolute http or https URL with a host, at most `MAX_URL` bytes, with
/// no whitespace or control characters. Starting with the scheme means
/// `xdg-open` never sees an option (`-x`) or a file path.
pub fn validate(url: &str) -> Result<()> {
    ensure!(!url.is_empty(), "the link is empty");
    ensure!(url.len() <= MAX_URL, "the link is over {MAX_URL} bytes");
    ensure!(
        !url.chars().any(|c| c.is_whitespace() || c.is_control()),
        "the link contains whitespace or control characters"
    );
    let scheme = |prefix: &str| {
        url.get(..prefix.len())
            .filter(|head| head.eq_ignore_ascii_case(prefix))
            .map(|_| &url[prefix.len()..])
    };
    let Some(rest) = scheme("https://").or_else(|| scheme("http://")) else {
        bail!("only http and https links are supported");
    };
    let host = rest.split(['/', '?', '#']).next().unwrap_or_default();
    ensure!(!host.is_empty(), "the link has no host");
    Ok(())
}

/// `OpenUrl` from a connected device. Refused (as `Error{INVALID}`) when
/// invalid or while the screen is locked.
pub async fn received(daemon: &Daemon, device_id: &str, message: v1::OpenUrl) -> Result<()> {
    let url = message.url;
    validate(&url).context("invalid link")?;
    ensure!(
        !daemon.desktop.locked().await,
        "the screen is locked; the link was not opened"
    );
    daemon
        .desktop
        .open_url(&url)
        .await
        .context("could not open the link")?;
    info!(peer = %device_id, "opened a link");
    daemon.emit(Event::LinkOpened(device_id.into()));
    Ok(())
}

/// Sends `url` to a connected device as `OpenUrl`.
pub async fn send(daemon: &Daemon, device_id: &str, url: &str) -> Result<()> {
    validate(url).context("invalid link")?;
    let message = v1::OpenUrl { url: url.into() };
    daemon.send_to(device_id, &message).await
}

/// The link for `omnilinkd send-link`: `arg`, or for `-` the first line of
/// `input`. Other processes can read a program's arguments, and a link can
/// carry a private token, so whatever starts the command uses `-`.
pub fn from_arg(arg: String, input: impl BufRead) -> Result<String> {
    if arg != "-" {
        return Ok(arg);
    }
    let mut line = String::new();
    // Room for a line end, and for one byte too many to be refused.
    input
        .take(MAX_URL as u64 + 3)
        .read_line(&mut line)
        .context("could not read the link")?;
    Ok(line.trim_end_matches(['\r', '\n']).into())
}

/// `omnilinkd send-link`: asks the running daemon on `bus` to send `url` to
/// the connected device whose id starts with `prefix`, or to the only
/// connected device. Returns that device's name.
pub async fn request(bus: &zbus::Connection, url: &str, prefix: Option<&str>) -> Result<String> {
    validate(url).context("invalid link")?;
    let (id, name) = pick_device(bus, prefix).await?;
    let (dest, path, iface) = (Some(dbus::NAME), dbus::PATH, Some(dbus::INTERFACE));
    bus.call_method(dest, path, iface, "SendLink", &(&id, url))
        .await
        .with_context(|| format!("could not send the link to {name}"))?;
    Ok(name)
}

/// For the CLI clients: (id, name) of the connected device whose id starts
/// with `prefix`, or of the only connected device, asking the running daemon
/// on `bus`.
pub async fn pick_device(bus: &zbus::Connection, prefix: Option<&str>) -> Result<(String, String)> {
    let (dest, path, iface) = (Some(dbus::NAME), dbus::PATH, Some(dbus::INTERFACE));
    let reply = bus
        .call_method(dest, path, iface, "Devices", &())
        .await
        .context("the OmniLink daemon is not running")?;
    let devices: Vec<(String, String, bool)> = reply.body().deserialize()?;
    let connected: Vec<_> = devices
        .into_iter()
        .filter(|(id, _, online)| *online && id.starts_with(prefix.unwrap_or_default()))
        .collect();
    match connected.as_slice() {
        [(id, name, _)] => Ok((id.clone(), name.clone())),
        [] => match prefix {
            Some(prefix) => bail!("no connected device matches {prefix}"),
            None => bail!("no device is connected"),
        },
        several => {
            let list: Vec<_> = several
                .iter()
                .map(|(id, name, _)| format!("  {id}  {name}"))
                .collect();
            bail!(
                "several devices are connected; add an id prefix:\n{}",
                list.join("\n")
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_the_link_from_input() {
        let read = |input: &str| from_arg("-".into(), input.as_bytes()).unwrap();
        assert_eq!(
            read("https://e.com/?token=x\nmore"),
            "https://e.com/?token=x"
        );
        assert_eq!(read("https://e.com\r\n"), "https://e.com");
        assert_eq!(read("https://e.com"), "https://e.com");
        assert!(validate(&read("")).is_err());
        let max = format!("https://e.com/{}", "x".repeat(MAX_URL - 14));
        assert!(validate(&read(&format!("{max}\r\n"))).is_ok());
        // Refused, not cut to a link that passes.
        assert!(validate(&read(&format!("{max}x"))).is_err());
        let given = from_arg("https://e.com".into(), "other".as_bytes()).unwrap();
        assert_eq!(given, "https://e.com");
    }

    #[test]
    fn validates_links() {
        for good in [
            "https://example.com",
            "http://example.com/a?b=c#d",
            "HTTPS://Example.com/",
            "hTtP://[::1]:8080/x",
            "https://de.wikipedia.org/wiki/Straße",
        ] {
            assert!(validate(good).is_ok(), "{good}");
        }
        let long = format!("https://example.com/{}", "x".repeat(MAX_URL));
        for bad in [
            "",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "/etc/passwd",
            "-x",
            "--help",
            "example.com",
            "ftp://example.com",
            "https:example.com",
            "https://",
            "https:///path",
            "https://?q",
            " https://example.com",
            "https://example.com/a b",
            "https://example.com/\n",
            "https://example.com/\t",
            "https://example.com/\u{7f}",
            "https://example.com/\u{a0}",
            &long,
        ] {
            assert!(validate(bad).is_err(), "{bad:?}");
        }
        let max = format!("https://e.com/{}", "x".repeat(MAX_URL - 14));
        assert_eq!(max.len(), MAX_URL);
        assert!(validate(&max).is_ok());
    }
}
