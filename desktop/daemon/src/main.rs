use anyhow::{Context, Result, bail};
use omnilinkd::{
    DEFAULT_PORT, clipboard, dbus, discovery,
    files::{self, What},
    find,
    identity::Identity,
    link, media, notifications,
    pairing::{self, Prompt},
    registry::Registry,
    server::{self, Approver, Daemon, PAIRING_WINDOW},
    sms, status,
};
use std::{
    env, fs,
    io::{IsTerminal, Write},
    path::PathBuf,
    process::ExitCode,
    sync::Arc,
};
use tokio::{
    io::{AsyncBufReadExt, BufReader},
    net::TcpListener,
    signal::unix::{SignalKind, signal},
    sync::Mutex,
};
use tracing::{info, warn};

const USAGE: &str = "\
omnilinkd — OmniLink daemon

Usage:
  omnilinkd [--pair] [--port N] [--name NAME] [--no-mdns]
      Run the daemon. It serves dev.omnilink.Daemon on the D-Bus session bus,
      where clients turn pairing mode on; codes are confirmed in a desktop
      notification or over D-Bus. With --pair, pairing mode starts on, stays
      on, and codes are confirmed on this terminal.
  omnilinkd pair             Have the running daemon accept one new phone for
                             up to 2 minutes. Prints how to connect and waits;
                             confirm the code in the notification that appears.
  omnilinkd id               Print this device's id.
  omnilinkd devices          List paired devices.
  omnilinkd unpair ID        Revoke a paired device (an id prefix is enough).
  omnilinkd status           Ask the running daemon for phone status, as one
                             JSON object for a status bar.
  omnilinkd send-link URL [ID]
                             Have the running daemon send an http(s) link to
                             a connected phone, which offers to open it. ID
                             (a prefix is enough) is needed only when more
                             than one phone is connected. With - for URL it
                             is read from standard input, where other
                             programs cannot see it.
  omnilinkd ring [--stop] [ID]
                             Have the running daemon ring a connected phone,
                             even on silent, until it is stopped there or 2
                             minutes pass; --stop stops it. ID as for
                             send-link.
  omnilinkd send-sms NUMBER TEXT [ID]
                             Have a connected phone send an SMS, once its
                             user allowed this computer in the phone app
                             (SMS plugin). Waits until it went out.
  omnilinkd send-file PATH [ID]
                             Have the running daemon send a file to a
                             connected phone; shows progress and waits for
                             the result. Ctrl-C cancels it.
  omnilinkd send-screenshot [ID]
                             The same with the newest screenshot
                             ($OMASNAP_SCREENSHOT_DIR, else ~/Pictures/Screenshots).
";

fn data_dir() -> Result<PathBuf> {
    Ok(omnilinkd::files::xdg("XDG_DATA_HOME", ".local/share").join("omnilink"))
}

/// `omnilinkd send-file` and `send-screenshot`.
async fn send_cli(what: What, prefix: Option<String>) -> Result<ExitCode> {
    let bus = zbus::Connection::session()
        .await
        .context("no D-Bus session bus; is the daemon running?")?;
    let terminal = std::io::stderr().is_terminal();
    let mb = |bytes: u64| bytes as f64 / 1_000_000.0;
    let progress = |done: u64, total: u64| {
        if terminal {
            let percent = (done * 100).checked_div(total).unwrap_or(100);
            eprint!("\r\x1b[K{:.1} / {:.1} MB ({percent}%)", mb(done), mb(total));
            let _ = std::io::stderr().flush();
        }
    };
    let stop = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    let result = files::request(&bus, what, prefix.as_deref(), progress, stop).await;
    if terminal {
        eprint!("\r\x1b[K");
    }
    println!("Sent to {}", result?);
    Ok(ExitCode::SUCCESS)
}

fn hostname() -> String {
    fs::read_to_string("/proc/sys/kernel/hostname")
        .map(|name| name.trim().to_string())
        .unwrap_or_else(|_| "Linux".into())
}

/// Asks on the terminal. Requests are serialized so prompts cannot interleave.
/// For development and the Android tests; D-Bus is the normal way.
fn terminal_approver() -> Approver {
    let stdin = Arc::new(Mutex::new(BufReader::new(tokio::io::stdin()).lines()));
    Arc::new(move |prompt: Prompt| {
        let stdin = stdin.clone();
        Box::pin(async move {
            let mut lines = stdin.lock().await;
            println!("Pairing request from \"{}\"", prompt.device_name);
            println!("Code: {}", prompt.code);
            println!("Does the other device show the same code? [y/N]");
            matches!(lines.next_line().await, Ok(Some(answer)) if answer.trim().eq_ignore_ascii_case("y"))
        })
    })
}

/// The global IPv4 addresses of this computer and their interfaces, from
/// `ip` (iproute2). Empty if it is not installed.
fn ipv4_addresses() -> Vec<(String, String)> {
    let output = std::process::Command::new("ip")
        .args(["-o", "-4", "addr", "show", "scope", "global"])
        .output();
    let Ok(output) = output else {
        return Vec::new();
    };
    // "2: wlan0    inet 192.168.1.5/24 brd ... scope global dynamic wlan0 ..."
    String::from_utf8_lossy(&output.stdout)
        .lines()
        .filter_map(|line| {
            let mut words = line.split_whitespace().skip(1);
            let interface = words.next()?;
            let address = words.skip_while(|w| *w != "inet").nth(1)?;
            let address = address.split('/').next()?;
            Some((address.to_string(), interface.to_string()))
        })
        .collect()
}

/// `omnilinkd pair`: exit 0 once a phone paired, 1 when pairing mode ended
/// without one.
async fn pair_cli(port: u16) -> Result<ExitCode> {
    let bus = zbus::Connection::session()
        .await
        .context("no D-Bus session bus; is the daemon running?")?;
    let id: String = dbus::property(&bus, "Id")
        .await
        .context("is the daemon running?")?;
    let started = || {
        let minutes = PAIRING_WINDOW.as_secs() / 60;
        println!("Pairing mode is on for {minutes} minutes, or until a phone pairs.");
        let addresses = ipv4_addresses();
        let hosts: Vec<String> = addresses.iter().map(|(a, _)| a.clone()).collect();
        // Black on white whatever the terminal's colours; nothing if qrencode is missing.
        let qr = std::process::Command::new("qrencode")
            .args(["-t", "ANSIUTF8", "-m", "2"])
            .arg(pairing::invite_uri(&id, &hosts, port))
            .output();
        match qr {
            Ok(qr) if qr.status.success() && !hosts.is_empty() => {
                println!("On the phone, open OmniLink, tap Scan QR code and scan this:");
                print!("{}", String::from_utf8_lossy(&qr.stdout));
                println!("Or tap Pair next to this computer under Nearby.");
            }
            _ => println!("On the phone, open OmniLink and tap Pair next to this computer."),
        }
        if !addresses.is_empty() {
            println!("If it is not listed, connect by address (port {port}):");
            for (address, interface) in addresses {
                println!("  {address} ({interface})");
            }
        }
        println!("Then confirm the code in the notification on this computer.");
    };
    let mut hangup = signal(SignalKind::hangup())?;
    let outcome = tokio::select! {
        outcome = dbus::pair(&bus, started) => outcome?,
        // Closing the terminal or Ctrl-C ends pairing mode too.
        _ = tokio::signal::ctrl_c() => None,
        _ = hangup.recv() => None,
    };
    match outcome {
        Some(name) => {
            println!("Paired with {name}");
            Ok(ExitCode::SUCCESS)
        }
        None => {
            let (dest, path, iface) = (Some(dbus::NAME), dbus::PATH, Some(dbus::INTERFACE));
            // Already off unless interrupted; turning it off again is harmless.
            let _ = bus
                .call_method(dest, path, iface, "SetPairing", &false)
                .await;
            println!("Pairing mode ended");
            Ok(ExitCode::FAILURE)
        }
    }
}

#[tokio::main]
async fn main() -> Result<ExitCode> {
    tracing_subscriber::fmt()
        .with_writer(std::io::stderr)
        .init();

    let dir = data_dir()?;
    let registry = Registry::new(dir.join("devices.json"));

    let mut pair = false;
    let mut mdns = true;
    let mut port = DEFAULT_PORT;
    let mut name = hostname();
    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--pair" => pair = true,
            "--no-mdns" => mdns = false,
            "--port" => port = args.next().context("--port needs a number")?.parse()?,
            "--name" => name = args.next().context("--name needs a value")?,
            "id" => {
                println!("{}", Identity::load_or_create(&dir)?.device_id);
                return Ok(ExitCode::SUCCESS);
            }
            "devices" => {
                for (id, device) in registry.list()? {
                    println!("{id}  {}", device.name);
                }
                return Ok(ExitCode::SUCCESS);
            }
            "unpair" => {
                let prefix = args.next().context("unpair needs a device id")?;
                let devices = registry.list()?;
                let matches: Vec<_> = devices
                    .keys()
                    .filter(|id| id.starts_with(&prefix))
                    .collect();
                match matches.as_slice() {
                    [id] => {
                        registry.revoke(id)?;
                        println!("Unpaired {} ({id})", devices[*id].name);
                    }
                    [] => bail!("no paired device matches {prefix}"),
                    _ => bail!("{prefix} matches more than one device"),
                }
                return Ok(ExitCode::SUCCESS);
            }
            "status" => {
                let bus = zbus::Connection::session().await.ok();
                println!("{}", status::query(bus.as_ref()).await);
                return Ok(ExitCode::SUCCESS);
            }
            "send-link" => {
                let url = args
                    .next()
                    .context("send-link needs a URL, or - to read it")?;
                let url = link::from_arg(url, std::io::stdin().lock())?;
                let prefix = args.next();
                let bus = zbus::Connection::session()
                    .await
                    .context("no D-Bus session bus; is the daemon running?")?;
                let name = link::request(&bus, &url, prefix.as_deref()).await?;
                println!("Sent to {name}");
                return Ok(ExitCode::SUCCESS);
            }
            "send-sms" => {
                let number = args.next().context("send-sms needs a number")?;
                let text = args.next().context("send-sms needs the text")?;
                let prefix = args.next();
                let bus = zbus::Connection::session()
                    .await
                    .context("no D-Bus session bus; is the daemon running?")?;
                let name = sms::request(&bus, &number, &text, prefix.as_deref()).await?;
                println!("Sent from {name}");
                return Ok(ExitCode::SUCCESS);
            }
            "ring" => {
                let mut next = args.next();
                let stop = next.as_deref() == Some("--stop");
                if stop {
                    next = args.next();
                }
                let bus = zbus::Connection::session()
                    .await
                    .context("no D-Bus session bus; is the daemon running?")?;
                let name = find::request(&bus, !stop, next.as_deref()).await?;
                match stop {
                    true => println!("Stopped ringing {name}"),
                    false => println!("Ringing {name}"),
                }
                return Ok(ExitCode::SUCCESS);
            }
            "send-file" => {
                let path = args.next().context("send-file needs a file")?;
                return send_cli(What::File(path.into()), args.next()).await;
            }
            "send-screenshot" => return send_cli(What::Screenshot, args.next()).await,
            "pair" => return pair_cli(port).await,
            "-h" | "--help" => {
                print!("{USAGE}");
                return Ok(ExitCode::SUCCESS);
            }
            other => bail!("unknown argument {other}\n\n{USAGE}"),
        }
    }

    let identity = Identity::load_or_create(&dir)?;
    // "::" accepts IPv4 as well on Linux; discovery may hand a phone either family.
    let listener = TcpListener::bind(("::", port)).await?;
    let port = listener.local_addr()?.port();
    info!(id = %identity.device_id, %name, "omnilinkd {}", env!("CARGO_PKG_VERSION"));
    // Stable line for scripts and tests.
    println!("Listening on port {port}");

    let advertisement = if mdns {
        Some(discovery::advertise(
            &identity.device_id,
            &name,
            port,
            pair,
        )?)
    } else {
        None
    };
    if pair {
        println!("Pairing mode: waiting for requests");
    }

    let daemon = Arc::new(Daemon::new(identity, registry, name));
    tokio::spawn(clipboard::watch(daemon.clone()));
    if let Some(advertisement) = advertisement {
        // Pairing mode shows in the advertisement (`pairing=1`) while it is on.
        let mut events = daemon.subscribe();
        tokio::spawn(async move {
            loop {
                match events.recv().await {
                    Ok(server::Event::Pairing(on)) if !pair => {
                        if let Err(error) = advertisement.set_pairing(on) {
                            warn!("could not update the advertisement: {error}");
                        }
                    }
                    Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                    _ => {}
                }
            }
        });
    }
    tokio::spawn(omnilinkd::theme::watch(daemon.clone()));
    // Without a session bus (CI, a bare SSH login) the daemon still runs; it
    // just cannot pair unless started with --pair, which answers here instead.
    let session = zbus::connection::Builder::session();
    let dbus = match dbus::serve(daemon.clone(), session, PAIRING_WINDOW).await {
        Ok(served) => Some(served),
        Err(error) => {
            warn!("D-Bus API unavailable: {error}");
            None
        }
    };
    // OMNILINK_NOTIFY_BUS_ADDRESS (development): show phone notifications on
    // another bus, such as the real desktop's for a daemon on a private bus.
    let notify_bus = match env::var("OMNILINK_NOTIFY_BUS_ADDRESS") {
        Ok(address) => {
            let bus = zbus::connection::Builder::address(address.as_str());
            Some(bus.build().await.context("OMNILINK_NOTIFY_BUS_ADDRESS")?)
        }
        Err(_) => dbus.as_ref().map(|(bus, _)| bus.clone()),
    };
    if let Some((bus, _)) = &dbus {
        media::attach(&daemon, bus.clone());
    }
    if let Some(bus) = notify_bus {
        files::attach(&daemon, bus.clone());
        notifications::attach(&daemon, bus);
    }
    let approver = match &dbus {
        Some((_, approver)) if !pair => approver.clone(),
        _ => terminal_approver(),
    };
    daemon.set_pairing(pair);
    // Returning drops every task, which kills child processes (the
    // clipboard watcher) and withdraws the mDNS advertisement.
    let mut terminate = signal(SignalKind::terminate())?;
    tokio::select! {
        result = server::serve(daemon, listener, approver) => result?,
        _ = tokio::signal::ctrl_c() => {}
        _ = terminate.recv() => {}
    }
    Ok(ExitCode::SUCCESS)
}
