//! Features 5.2 and 5.1: the phone's microphone and camera as a microphone
//! and a camera on this computer; 5.6: the phone's screen in a window here.
//!
//! The phone opens a data connection whose first frame is `StreamOpen`
//! (`server::handle` passes it here) and sends raw PCM or H.264 until it
//! stops. The daemon feeds it to a virtual source (`Desktop::microphone`: a
//! PipeWire pipe source through `pactl`; `Desktop::camera`: ffmpeg into the
//! v4l2loopback device), which apps pick like any other, and says it is in
//! use: `Event::MicrophoneActive`/`CameraActive` (D-Bus signals of the same
//! names, `Microphone`/`Camera`, the bar widget) and a notification until it
//! ends. The screen goes to a viewer window (`Desktop::screen`: ffplay),
//! which is its own indicator; closing it ends the stream
//! (`Event::ScreenActive`).

use crate::{
    notify,
    server::{Daemon, Event},
};
use anyhow::{Context, Result, ensure};
use olp::v1::{self, StreamKind as Kind};
use std::{
    collections::HashSet,
    path::PathBuf,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    process::Command,
    time::timeout,
};
use tracing::{info, warn};

/// A phone that stops sending without closing has gone.
const READ_TIMEOUT: Duration = Duration::from_secs(5);
/// How long a write may wait for room in the pipe before the audio is dropped.
const FULL_WAIT: Duration = Duration::from_millis(5);

/// A virtual microphone or camera, written to until dropped.
pub struct Source {
    pub writer: Box<dyn AsyncWrite + Send + Unpin>,
    cleanup: Option<Box<dyn FnOnce() + Send>>,
}

impl Source {
    pub fn new(
        writer: Box<dyn AsyncWrite + Send + Unpin>,
        cleanup: Box<dyn FnOnce() + Send>,
    ) -> Self {
        Self {
            writer,
            cleanup: Some(cleanup),
        }
    }
}

impl Drop for Source {
    fn drop(&mut self) {
        if let Some(cleanup) = self.cleanup.take() {
            cleanup();
        }
    }
}

/// Live captures running here, by device and kind.
#[derive(Default)]
pub struct Captures {
    active: Mutex<HashSet<(String, Kind)>>,
}

impl Captures {
    /// D-Bus `Microphone` and `Camera`.
    pub fn active(&self, device_id: &str, kind: Kind) -> bool {
        self.active
            .lock()
            .unwrap()
            .contains(&(device_id.to_string(), kind))
    }
}

fn shown(device: &str, kind: Kind, on: bool) -> Event {
    match kind {
        Kind::Camera => Event::CameraActive(device.into(), on),
        Kind::Screen => Event::ScreenActive(device.into(), on),
        _ => Event::MicrophoneActive(device.into(), on),
    }
}

/// Serves one `StreamOpen` data connection from paired device `device`.
pub async fn serve<S>(daemon: &Arc<Daemon>, device: &str, open: v1::StreamOpen, stream: S)
where
    S: AsyncRead + Unpin,
{
    if let Err(error) = check(&open) {
        return warn!(peer = %device, "stream refused: {error:#}");
    }
    let kind = open.kind();
    {
        let mut active = daemon.captures.active.lock().unwrap();
        // ponytail: one of each kind per phone, and one camera in all (there is one virtual camera).
        // A second waits for the first to time out (READ_TIMEOUT) after a dropped connection.
        let camera_busy = kind == Kind::Camera && active.iter().any(|(_, k)| *k == Kind::Camera);
        if camera_busy || !active.insert((device.into(), kind)) {
            return warn!(peer = %device, ?kind, "already streaming; closed");
        }
    }
    let name = daemon
        .connected()
        .remove(device)
        .unwrap_or_else(|| "Phone".into());
    let started = match kind {
        Kind::Camera => daemon.desktop.camera(open.rotation).await,
        Kind::Screen => daemon.desktop.screen(&format!("{name} · OmniLink")).await,
        _ => {
            let source_name = format!("omnilink_{}", &device[..device.len().min(8)]);
            let label = format!("{} (OmniLink)", printable(&name));
            let desktop = &daemon.desktop;
            desktop
                .microphone(&source_name, &label, open.sample_rate, open.channels)
                .await
        }
    };
    let what = match kind {
        Kind::Camera => "camera",
        Kind::Screen => "screen",
        _ => "microphone",
    };
    match started {
        Ok(source) => {
            daemon.emit(shown(device, kind, true));
            info!(peer = %device, "{what} on");
            let bus = daemon.notifications.bus().cloned();
            let notice = match &bus {
                // The window shows it.
                Some(_) if kind == Kind::Screen => None,
                Some(bus) => {
                    let summary = format!("{name}'s {what} is on");
                    let body = format!(
                        "Apps here can use it as a {what} until it is stopped on the phone."
                    );
                    notify::indicator(bus, &summary, &body).await.ok()
                }
                None => None,
            };
            // Audio may be dropped in whole frames; video only goes to ffmpeg, which never stalls.
            let frame = (kind == Kind::Microphone).then(|| 2 * open.channels as usize);
            let ended = pump(daemon, device, stream, source, frame, what).await;
            info!(peer = %device, "{what} off: {ended}");
            if let (Some(bus), Some(id)) = (bus, notice) {
                let _ = notify::close(&bus, id).await;
            }
        }
        Err(error) => warn!(peer = %device, "no virtual {what}: {error:#}"),
    }
    daemon
        .captures
        .active
        .lock()
        .unwrap()
        .remove(&(device.to_string(), kind));
    daemon.emit(shown(device, kind, false));
}

fn check(open: &v1::StreamOpen) -> Result<()> {
    match open.kind() {
        Kind::Camera | Kind::Screen => {
            ensure!([0, 90, 180, 270].contains(&open.rotation), "bad rotation");
            Ok(())
        }
        Kind::Microphone => {
            ensure!(
                (8_000..=48_000).contains(&open.sample_rate),
                "bad sample rate"
            );
            ensure!((1..=2).contains(&open.channels), "bad channel count");
            Ok(())
        }
        Kind::Unspecified => anyhow::bail!("unknown kind"),
    }
}

/// Copies media until the phone stops, goes quiet or is unpaired; says why.
/// Audio (`frame` = its frame size) that does not fit is dropped.
async fn pump<S: AsyncRead + Unpin>(
    daemon: &Daemon,
    device: &str,
    mut stream: S,
    mut source: Source,
    frame: Option<usize>,
    what: &str,
) -> String {
    let mut buffer = vec![0u8; 16 * 1024];
    // Bytes of a frame not yet complete: audio is dropped only in whole frames.
    let mut partial = Vec::new();
    let mut checked = Instant::now();
    loop {
        let read = match timeout(READ_TIMEOUT, stream.read(&mut buffer)).await {
            Err(_) => return "the phone went quiet".into(),
            // The phone's Stop closes the connection under TLS (see Capture.kt): no close_notify.
            Ok(Err(error)) if error.kind() == std::io::ErrorKind::UnexpectedEof => {
                return "stopped on the phone".into();
            }
            Ok(Err(error)) => return format!("{error}"),
            Ok(Ok(0)) => return "stopped on the phone".into(),
            Ok(Ok(read)) => read,
        };
        let Some(frame) = frame else {
            if let Err(error) = source.writer.write_all(&buffer[..read]).await {
                return format!("the {what}'s output went away: {error}");
            }
            continue;
        };
        partial.extend_from_slice(&buffer[..read]);
        let whole = partial.len() - partial.len() % frame;
        // While nothing records from it, PipeWire stops reading the pipe. Waiting for it would stall
        // the phone, so what does not fit now is dropped. A pipe write of at most 4096 bytes
        // (PIPE_BUF, a whole number of frames) is all or nothing. It waits a little, not at all:
        // tokio only knows a new pipe is writable after its first try.
        for chunk in partial[..whole].chunks(4096) {
            match timeout(FULL_WAIT, source.writer.write(chunk)).await {
                Err(_) => break,
                Ok(Err(error)) => return format!("the virtual microphone went away: {error}"),
                Ok(Ok(_)) => {}
            }
        }
        partial.drain(..whole);
        // The registry is a file: look at it once a second, not per chunk.
        if checked.elapsed() >= Duration::from_secs(1) {
            checked = Instant::now();
            if !daemon.registry.is_trusted(device) {
                return "unpaired".into();
            }
        }
    }
}

/// A phone's name, safe inside `pactl`'s module arguments.
fn printable(name: &str) -> String {
    name.chars()
        .filter(|c| c.is_alphanumeric() || " -_.".contains(*c))
        .take(40)
        .collect()
}

/// `Desktop::microphone` on PipeWire (or PulseAudio): a pipe source named
/// `name`, removed when the returned [`Source`] drops. Needs `pactl`.
pub async fn pipe_source(name: &str, label: &str, rate: u32, channels: u32) -> Result<Source> {
    let runtime = std::env::var_os("XDG_RUNTIME_DIR").context("no XDG_RUNTIME_DIR")?;
    let dir = PathBuf::from(runtime).join("omnilink");
    std::fs::create_dir_all(&dir)?;
    let fifo = dir.join(format!("{name}.fifo"));
    // Left by a daemon that died while a phone was streaming.
    unload(name).await;
    let _ = std::fs::remove_file(&fifo);
    let output = Command::new("pactl")
        .arg("load-module")
        .arg("module-pipe-source")
        .arg(format!("source_name={name}"))
        .arg(format!("file={}", fifo.display()))
        .args([
            "format=s16le",
            &format!("rate={rate}"),
            &format!("channels={channels}"),
        ])
        .arg(format!("source_properties=device.description=\"{label}\""))
        .output()
        .await
        .context("pactl is not installed")?;
    ensure!(
        output.status.success(),
        "pactl load-module failed: {}",
        String::from_utf8_lossy(&output.stderr).trim()
    );
    let module = String::from_utf8_lossy(&output.stdout).trim().to_string();
    let writer = tokio::net::unix::pipe::OpenOptions::new().open_sender(&fifo);
    let cleanup = Box::new(move || {
        let _ = std::process::Command::new("pactl")
            .args(["unload-module", &module])
            .status();
        let _ = std::fs::remove_file(&fifo);
    });
    // Built first so a failed open still unloads the module.
    let mut source = Source::new(Box::new(tokio::io::empty()), cleanup);
    source.writer = Box::new(writer.context("could not open the source's pipe")?);
    Ok(source)
}

/// The v4l2loopback device whose card label is this, made at boot by
/// `/etc/modprobe.d` (loading a module needs root).
const CAMERA_LABEL: &str = "OmniLink";

/// `Desktop::camera`: ffmpeg decoding the phone's H.264 into the
/// v4l2loopback device labelled [`CAMERA_LABEL`], stopped when the returned
/// [`Source`] drops. Needs ffmpeg and the v4l2loopback module.
pub async fn v4l2_camera(rotation: u32) -> Result<Source> {
    let device = std::fs::read_dir("/sys/class/video4linux")
        .context("no video devices (is v4l2loopback loaded?)")?
        .flatten()
        .find(|entry| {
            std::fs::read_to_string(entry.path().join("name"))
                .is_ok_and(|name| name.trim() == CAMERA_LABEL)
        })
        .map(|entry| PathBuf::from("/dev").join(entry.file_name()))
        .with_context(|| format!("no v4l2loopback camera labelled {CAMERA_LABEL}"))?;
    let mut child = Command::new("ffmpeg")
        .args(["-hide_banner", "-loglevel", "error", "-nostdin"])
        // Start on the first frame rather than look ahead (seconds of it by default). Not
        // `-fflags nobuffer` or `-flags low_delay`: with either, a test stream decoded to nothing.
        .args(["-probesize", "32", "-analyzeduration", "0"])
        .args([
            "-f",
            "h264",
            "-i",
            "pipe:0",
            "-vf",
            &filter(rotation),
            "-f",
            "v4l2",
        ])
        .arg(&device)
        .stdin(std::process::Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .context("ffmpeg is not installed")?;
    let stdin = child.stdin.take().context("no ffmpeg stdin")?;
    Ok(Source::new(Box::new(stdin), Box::new(move || drop(child))))
}

/// `Desktop::screen`: an ffplay window titled `title` showing the phone's
/// H.264, closed when the returned [`Source`] drops; the user closing it
/// ends the stream. `command` is ffplay with the desktop's environment.
pub fn ffplay_window(mut command: Command, title: &str) -> Result<Source> {
    let mut child = command
        .args(["-hide_banner", "-loglevel", "error", "-autoexit"])
        // Show each frame as it comes: no lookahead, no buffering, no pacing
        // by timestamps (a raw stream has none worth following).
        .args(["-probesize", "32", "-analyzeduration", "0"])
        .args(["-fflags", "nobuffer", "-flags", "low_delay", "-framedrop"])
        .args(["-vf", "setpts=0", "-window_title", title])
        .args(["-f", "h264", "-i", "pipe:0"])
        .stdin(std::process::Stdio::piped())
        .spawn()
        .context("ffplay (part of ffmpeg) is not installed")?;
    let stdin = child.stdin.take().context("no ffplay stdin")?;
    Ok(Source::new(Box::new(stdin), Box::new(move || drop(child))))
}

/// ffmpeg's video filter: the turn, then the pixel format every app reads.
fn filter(rotation: u32) -> String {
    let turn = match rotation {
        90 => "transpose=clock,",
        180 => "hflip,vflip,",
        270 => "transpose=cclock,",
        _ => "",
    };
    format!("{turn}format=yuv420p")
}

/// Unloads any module whose arguments name source `name`.
async fn unload(name: &str) {
    let Ok(output) = Command::new("pactl")
        .args(["list", "short", "modules"])
        .output()
        .await
    else {
        return;
    };
    let needle = format!("source_name={name} ");
    for line in String::from_utf8_lossy(&output.stdout).lines() {
        if line.contains(&needle)
            && let Some(module) = line.split_whitespace().next()
        {
            let _ = Command::new("pactl")
                .args(["unload-module", module])
                .status()
                .await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checks_the_stream() {
        let open = |kind, sample_rate, channels| v1::StreamOpen {
            kind: kind as i32,
            sample_rate,
            channels,
            rotation: 0,
        };
        assert!(check(&open(v1::StreamKind::Microphone, 48_000, 1)).is_ok());
        assert!(check(&open(v1::StreamKind::Unspecified, 48_000, 1)).is_err());
        assert!(check(&open(v1::StreamKind::Microphone, 96_000, 1)).is_err());
        assert!(check(&open(v1::StreamKind::Microphone, 48_000, 3)).is_err());
        assert!(check(&open(v1::StreamKind::Camera, 0, 0)).is_ok());
        let turned = |rotation| v1::StreamOpen {
            rotation,
            ..open(v1::StreamKind::Camera, 0, 0)
        };
        assert!(check(&turned(270)).is_ok());
        assert!(check(&turned(45)).is_err());
        assert_eq!(filter(90), "transpose=clock,format=yuv420p");
        assert_eq!(filter(0), "format=yuv420p");
        assert_eq!(printable("Ann's \"S21\"; rm"), "Anns S21 rm");
    }
}
