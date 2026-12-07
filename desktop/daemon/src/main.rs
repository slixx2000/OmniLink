use anyhow::{Context, Result, bail};
use omnilinkd::{
    DEFAULT_PORT, clipboard, dbus, discovery,
    identity::Identity,
    link,
    pairing::Prompt,
    registry::Registry,
    server::{self, Approver, Daemon},
    status,
};
use std::{env, fs, path::PathBuf, sync::Arc};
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
      where clients turn pairing mode on and confirm codes. With --pair,
      pairing mode starts on and codes are confirmed on this terminal.
  omnilinkd id               Print this device's id.
  omnilinkd devices          List paired devices.
  omnilinkd unpair ID        Revoke a paired device (an id prefix is enough).
  omnilinkd status           Ask the running daemon for phone status, as one
                             JSON object for a status bar.
  omnilinkd send-link URL [ID]
                             Have the running daemon send an http(s) link to
                             a connected phone, which offers to open it. ID
                             (a prefix is enough) is needed only when more
                             than one phone is connected.
";

fn data_dir() -> Result<PathBuf> {
    let base = match env::var_os("XDG_DATA_HOME") {
        Some(dir) if !dir.is_empty() => PathBuf::from(dir),
        _ => PathBuf::from(env::var_os("HOME").context("HOME is not set")?).join(".local/share"),
    };
    Ok(base.join("omnilink"))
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

#[tokio::main]
async fn main() -> Result<()> {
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
                return Ok(());
            }
            "devices" => {
                for (id, device) in registry.list()? {
                    println!("{id}  {}", device.name);
                }
                return Ok(());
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
                return Ok(());
            }
            "status" => {
                let bus = zbus::Connection::session().await.ok();
                println!("{}", status::query(bus.as_ref()).await);
                return Ok(());
            }
            "send-link" => {
                let url = args.next().context("send-link needs a URL")?;
                let prefix = args.next();
                let bus = zbus::Connection::session()
                    .await
                    .context("no D-Bus session bus; is the daemon running?")?;
                let name = link::request(&bus, &url, prefix.as_deref()).await?;
                println!("Sent to {name}");
                return Ok(());
            }
            "-h" | "--help" => {
                print!("{USAGE}");
                return Ok(());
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

    let _advertisement = if mdns {
        Some(discovery::advertise(&identity.device_id, &name, port)?)
    } else {
        None
    };
    if pair {
        println!("Pairing mode: waiting for requests");
    }

    let daemon = Arc::new(Daemon::new(identity, registry, name));
    tokio::spawn(clipboard::watch(daemon.clone()));
    // Without a session bus (CI, a bare SSH login) the daemon still runs; it
    // just cannot pair unless started with --pair, which answers here instead.
    let dbus = match dbus::serve(daemon.clone(), zbus::connection::Builder::session()).await {
        Ok(served) => Some(served),
        Err(error) => {
            warn!("D-Bus API unavailable: {error}");
            None
        }
    };
    let approver = match &dbus {
        Some((_, approver)) if !pair => approver.clone(),
        _ => terminal_approver(),
    };
    daemon.set_pairing(pair);
    // Returning drops every task, which kills child processes (the
    // clipboard watcher) and withdraws the mDNS advertisement.
    let mut terminate = signal(SignalKind::terminate())?;
    tokio::select! {
        result = server::serve(daemon, listener, approver) => result,
        _ = tokio::signal::ctrl_c() => Ok(()),
        _ = terminate.recv() => Ok(()),
    }
}
