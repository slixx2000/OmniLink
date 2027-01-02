//! Feature 2.2: text clipboard sync, opt-in per device from the phone.
//!
//! A device is disabled on every new session until it sends
//! `ClipboardSync{enabled: true}`. While enabled, every desktop clipboard
//! change that is plain text, not marked by a password manager and at most
//! `MAX_TEXT` bytes goes to it as `ClipboardText`, and its `ClipboardText` is
//! put on the desktop clipboard. Nothing is sent or applied while the screen
//! is locked. D-Bus exposes `Clipboard(id)` and `ClipboardReceived(id)`,
//! never the content.
//!
//! The desktop side sits behind `Desktop` so tests use a fake clipboard and
//! lock; `Wayland` is the real one (wl-clipboard, omarchy-shell, logind).
//! `watch` turns `wl-paste --watch` output into `changed` calls.

use crate::{
    gestures::Action,
    input::{Injector, Input},
    server::{Daemon, Event},
    workspaces,
};
use anyhow::{Context, Result, ensure};
use olp::v1;
use std::{
    collections::HashMap,
    env,
    ffi::OsStr,
    future::Future,
    path::{Path, PathBuf},
    pin::Pin,
    process::Stdio,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    process::{Child, Command},
    time::{sleep, timeout},
};
use tracing::{debug, info, warn};

/// Larger text is dropped, not truncated, in both directions.
pub const MAX_TEXT: usize = 256 * 1024;
/// Images on the clipboard (feature 2.2 images) go as file transfers with
/// `FileOffer.clipboard`; larger ones are not sent or accepted.
pub const MAX_IMAGE: u64 = 32 * 1024 * 1024;
/// Image types sent and accepted, in order of preference.
pub const IMAGE_TYPES: [&str; 4] = ["image/png", "image/jpeg", "image/webp", "image/gif"];
/// Offered types that mark content as a secret. wl-clipboard (`--sensitive`),
/// KeePassXC and KDE apps use the first; the second is the macOS
/// convention, which some cross-platform apps offer everywhere.
const SECRET_TYPES: [&str; 2] = [
    "x-kde-passwordManagerHint",
    "org.nspasteboard.ConcealedType",
];
/// A selection is text only if it is offered as one of these. Images and
/// rich-text-only offers (`text/html`, `text/uri-list` alone) are ignored.
const TEXT_TYPES: [&str; 5] = [
    "text/plain;charset=utf-8",
    "text/plain",
    "UTF8_STRING",
    "STRING",
    "TEXT",
];
/// Offered by file managers (Nautilus/Thunar/Nemo, Dolphin, the portal)
/// for copied files, next to the file paths as plain text. Not sent.
const FILE_TYPES: [&str; 3] = [
    "x-special/gnome-copied-files",
    "application/x-kde4-urilist",
    "application/vnd.portal.files",
];
const UTF8_TEXT: &str = "text/plain;charset=utf-8";
/// Asks how to open a received file (`packages/bin/omnilink-open`).
const OPEN_WITH: &str = "omnilink-open";
const COMMAND_TIMEOUT: Duration = Duration::from_secs(3);
/// Omarchy's: opens the default agent in a terminal with a prompt.
const AGENT_LAUNCHER: &str = "omarchy-agent-prompt";
/// Feature 4.14: any program by this name answers phone prompts without a
/// window. `omnilink-reply-agent [--agent NAME] -- PROMPT` writes its answer
/// to stdout; `omnilink-reply-agent --list-agents` prints the AI choices
/// it offers, one per line, the default first (or nothing).
const REPLY_AGENT: &str = "omnilink-reply-agent";
/// Omarchy's: switches to a theme by name.
const THEME_SET: &str = "omarchy-theme-set";
/// Omarchy's: takes a screenshot (`fullscreen`: no selection).
const SCREENSHOT: &str = "omarchy-capture-screenshot";
/// Omarchy's: asks for a line of text in its menu and prints it.
const ASK: &str = "omarchy-menu-input";
/// A question left unanswered this long is withdrawn.
const ASK_TIMEOUT: Duration = Duration::from_secs(600);

type Pending<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// The desktop's clipboard, lock state, browser, notification icons and
/// folders: the seam tests replace.
/// Shared by the features that touch the desktop (`Daemon::with_desktop`).
pub trait Desktop: Send + Sync {
    /// Replaces the clipboard with `text`.
    fn set_clipboard<'a>(&'a self, text: &'a str) -> Pending<'a, Result<()>>;
    /// Whether the screen is locked right now.
    fn locked(&self) -> Pending<'_, bool>;
    /// The clipboard's content as `mime`, at most `MAX_IMAGE` + 1 bytes.
    fn clipboard_image<'a>(&'a self, _mime: &'a str) -> Pending<'a, Result<Vec<u8>>> {
        Box::pin(async { anyhow::bail!("no image clipboard here") })
    }
    /// Replaces the clipboard with the image in the file at `path`.
    fn set_clipboard_image<'a>(
        &'a self,
        _mime: &'a str,
        _path: &'a Path,
    ) -> Pending<'a, Result<()>> {
        Box::pin(async { anyhow::bail!("no image clipboard here") })
    }
    /// Where clipboard images are kept while they travel.
    fn clipboard_dir(&self) -> PathBuf {
        crate::files::clipboard_dir()
    }
    /// Opens `url`, already checked by `link::validate`, in the default
    /// browser.
    fn open_url<'a>(&'a self, url: &'a str) -> Pending<'a, Result<()>>;
    /// Opens an absolute path (a received file, or its folder) in its
    /// default application.
    fn open_path<'a>(&'a self, path: &'a Path) -> Pending<'a, Result<()>>;
    /// Opens a received file the way the user picks (its default app, a
    /// coding agent), where the desktop can ask; else in its default app.
    fn open_received<'a>(&'a self, path: &'a Path) -> Pending<'a, Result<()>> {
        self.open_path(path)
    }
    /// Locks the screen (feature 3.6); never unlocks.
    fn lock_screen(&self) -> Pending<'_, Result<()>>;
    /// Where received files are saved (`files::download_dir` for real).
    fn download_dir(&self) -> PathBuf;
    /// Where screenshots are saved (`files::screenshot_dir` for real).
    fn screenshot_dir(&self) -> PathBuf;
    /// Where photos from the phone are saved (`files::photo_dir` for real).
    fn photo_dir(&self) -> PathBuf;
    /// Where a photo to make the theme from is received (feature 7.4), a
    /// private folder; None where the desktop has no themes (the default).
    fn photo_theme_dir(&self) -> Option<PathBuf> {
        None
    }
    /// Makes the theme from `colors` (a whole `colors.toml`) with the JPEG
    /// at `photo` as its wallpaper, and switches to it.
    fn apply_photo_theme<'a>(
        &'a self,
        _colors: &'a str,
        _photo: &'a Path,
    ) -> Pending<'a, Result<()>> {
        Box::pin(async { anyhow::bail!("this desktop has no themes") })
    }
    /// Takes a notification we closed off the screen where closing is not
    /// enough (`Wayland` on Omarchy). Nothing by default.
    fn dismiss_notification<'a>(&'a self, _summary: &'a str) -> Pending<'a, ()> {
        Box::pin(async {})
    }
    /// Where phone notification icons are saved for the notification server
    /// to read. None: notifications go without icons.
    fn icon_dir(&self) -> Option<PathBuf> {
        None
    }
    /// Whether `ask` can work here (feature 3.2). No by default.
    fn can_ask(&self) -> bool {
        false
    }
    /// Asks the user for a line of text. None when they cancel or leave it
    /// blank.
    fn ask<'a>(&'a self, _question: &'a str) -> Pending<'a, Result<Option<String>>> {
        Box::pin(async { anyhow::bail!("there is no text prompt here") })
    }
    /// Whether `input` can work here (feature 3.8). No by default.
    fn input_supported(&self) -> Pending<'_, bool> {
        Box::pin(async { false })
    }
    /// Injects remote input without waiting for it to take effect.
    fn input(&self, _input: Input) -> Result<()> {
        anyhow::bail!("remote input is not supported here")
    }
    /// Whether `start_agent` can work here (feature 4.7). No by default.
    fn agent_supported(&self) -> Pending<'_, bool> {
        Box::pin(async { false })
    }
    /// Whether a default agent is chosen for `start_agent` to open. Yes by
    /// default.
    fn agent_chosen(&self) -> Pending<'_, bool> {
        Box::pin(async { true })
    }
    /// Starts the desktop's default AI agent with `prompt` (checked by
    /// `tasks::validate`) in a window of its own. The child exits when that
    /// window closes; dropping it leaves the agent running.
    fn start_agent(&self, _prompt: &str) -> Result<Child> {
        anyhow::bail!("there is no agent launcher here")
    }
    /// Whether `start_reply_agent` can work here (feature 4.14). No by
    /// default.
    fn reply_supported(&self) -> Pending<'_, bool> {
        Box::pin(async { false })
    }
    /// The AI choices the reply agent offers, its default first. None by
    /// default.
    fn reply_agents(&self) -> Pending<'_, Vec<String>> {
        Box::pin(async { Vec::new() })
    }
    /// Starts the reply agent with `prompt` (checked by `tasks::validate`)
    /// and `agent` (empty, or one of `reply_agents`), with no window: its
    /// stdout is piped for the phone, and it leads a process group of its
    /// own, so what it starts can be stopped with it.
    fn start_reply_agent(&self, _prompt: &str, _agent: &str) -> Result<Child> {
        anyhow::bail!("there is no reply agent here")
    }
    /// Asks the user Run or Reject in a notification (`body` is markup).
    /// False when rejected, dismissed or there is no one to ask.
    fn confirm<'a>(&'a self, _summary: &'a str, _body: &'a str) -> Pending<'a, bool> {
        Box::pin(async { false })
    }

    /// Whether `gesture` can do `action` here (feature 7.3). No by default.
    fn can_gesture(&self, _action: &Action) -> bool {
        false
    }
    /// Does a gesture's action, other than the media ones (`media::run`).
    fn gesture<'a>(&'a self, _action: &'a Action) -> Pending<'a, Result<()>> {
        Box::pin(async { anyhow::bail!("gestures do nothing here") })
    }

    /// A virtual microphone named `name`, shown as `label`, fed with
    /// 16-bit PCM (feature 5.2).
    fn microphone<'a>(
        &'a self,
        _name: &'a str,
        _label: &'a str,
        _rate: u32,
        _channels: u32,
    ) -> Pending<'a, Result<crate::capture::Source>> {
        Box::pin(async { anyhow::bail!("there is no virtual microphone here") })
    }

    /// The virtual camera, fed with H.264 whose frames are turned `rotation`
    /// degrees clockwise (feature 5.1).
    fn camera(&self, _rotation: u32) -> Pending<'_, Result<crate::capture::Source>> {
        Box::pin(async { anyhow::bail!("there is no virtual camera here") })
    }

    /// A window titled `title` showing the phone's screen as H.264 (feature
    /// 5.6); the stream ends when the user closes it.
    fn screen<'a>(&'a self, _title: &'a str) -> Pending<'a, Result<crate::capture::Source>> {
        Box::pin(async { anyhow::bail!("there is no screen to show it on") })
    }

    /// The monitors, workspaces and windows now (feature 7.2). None: this
    /// compositor has no map (the default); an error: it did not answer.
    fn workspaces(&self) -> Pending<'_, Result<Option<v1::WorkspaceMap>>> {
        Box::pin(async { Ok(None) })
    }

    /// Something that yields whenever the map may have changed, for as long
    /// as it is held. None by default.
    fn watch_workspaces(&self) -> Option<tokio::sync::mpsc::Receiver<()>> {
        None
    }

    /// Runs a checked workspace command.
    fn workspace_command<'a>(
        &'a self,
        _command: &'a workspaces::Command,
    ) -> Pending<'a, Result<()>> {
        Box::pin(async { anyhow::bail!("there is no workspace map here") })
    }
}

#[derive(Default)]
pub struct Clipboard {
    /// Enabled devices → the last text exchanged with each, either way. A
    /// desktop change equal to it is not sent: that is the echo of text the
    /// device itself sent, or a repeat it already has.
    // ponytail: the same text copied again on the desktop after the phone's
    // own clipboard moved on is not resent. Track phone-side changes if that
    // matters (the phone would have to report them).
    enabled: Mutex<HashMap<String, Option<String>>>,
}

impl Clipboard {
    /// Whether the device has clipboard sync on for its current session.
    pub fn enabled(&self, device_id: &str) -> bool {
        self.enabled.lock().unwrap().contains_key(device_id)
    }
}

/// `ClipboardSync` from a connected device.
pub fn sync(daemon: &Daemon, device_id: &str, message: v1::ClipboardSync) {
    let mut enabled = daemon.clipboard.enabled.lock().unwrap();
    if message.enabled {
        enabled.entry(device_id.into()).or_default();
    } else {
        enabled.remove(device_id);
    }
    info!(peer = %device_id, enabled = message.enabled, "clipboard sync");
}

/// `ClipboardText` from a connected device. Refused (as `Error{INVALID}`)
/// unless the device enabled sync, or when over `MAX_TEXT`. Dropped without
/// an answer while the screen is locked.
pub async fn received(daemon: &Daemon, device_id: &str, message: v1::ClipboardText) -> Result<()> {
    let clipboard = &daemon.clipboard;
    ensure!(
        clipboard.enabled(device_id),
        "clipboard sync is off for this device; send ClipboardSync first"
    );
    let text = message.text;
    ensure!(
        text.len() <= MAX_TEXT,
        "clipboard text is over {MAX_TEXT} bytes"
    );
    if daemon.desktop.locked().await {
        info!(peer = %device_id, "screen locked: clipboard text dropped");
        return Ok(());
    }
    // Recorded before the clipboard changes, so the watcher sees it as this
    // device's echo however quickly it fires.
    if let Some(last) = clipboard.enabled.lock().unwrap().get_mut(device_id) {
        *last = Some(text.clone());
    }
    daemon
        .desktop
        .set_clipboard(&text)
        .await
        .context("could not set the desktop clipboard")?;
    daemon.emit(Event::ClipboardReceived(device_id.into()));
    Ok(())
}

/// The desktop clipboard changed to `data`, offered as `types`. Sends it to
/// every enabled device that does not already have it, including other
/// devices when the change came from one of them.
pub async fn changed(daemon: &Arc<Daemon>, types: &[String], data: &[u8]) {
    let offered = |list: &[&str]| types.iter().any(|t| list.contains(&t.as_str()));
    if offered(&SECRET_TYPES) {
        debug!("clipboard: skipped content marked as secret");
        return;
    }
    if offered(&FILE_TYPES) {
        return;
    }
    if !offered(&TEXT_TYPES) {
        if let Some(mime) = IMAGE_TYPES.into_iter().find(|m| offered(&[m])) {
            image_changed(daemon, mime).await;
        }
        return;
    }
    let Ok(text) = std::str::from_utf8(data) else {
        return;
    };
    if text.is_empty() || text.len() > MAX_TEXT {
        return;
    }
    let clipboard = &daemon.clipboard;
    let wanted = |last: &Option<String>| last.as_deref() != Some(text);
    // Nobody to send to: no need to ask for the lock state.
    if !clipboard.enabled.lock().unwrap().values().any(wanted) {
        return;
    }
    if daemon.desktop.locked().await {
        info!("screen locked: clipboard change not sent");
        return;
    }
    let targets: Vec<String> = clipboard
        .enabled
        .lock()
        .unwrap()
        .iter_mut()
        .filter(|(_, last)| wanted(last))
        .map(|(id, last)| {
            *last = Some(text.into());
            id.clone()
        })
        .collect();
    let message = v1::ClipboardText { text: text.into() };
    for id in targets {
        if let Err(error) = daemon.send_to(&id, &message).await {
            debug!(peer = %id, "clipboard not sent: {error:#}");
        }
    }
}

/// The file extension for an image type in `IMAGE_TYPES`.
pub fn extension(mime: &str) -> &'static str {
    match mime {
        "image/jpeg" => "jpg",
        "image/webp" => "webp",
        "image/gif" => "gif",
        _ => "png",
    }
}

/// What the device's last exchanged clipboard is set to for an image, so
/// its echo and repeats are not sent again (a NUL never starts real text).
fn image_mark(data: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    let hash = Sha256::digest(data);
    let hex: String = hash.iter().map(|b| format!("{b:02x}")).collect();
    format!("\0image:{hex}")
}

/// Whether a device's `FileOffer` with `clipboard` may be received, or why
/// not: clipboard sync must be on for it, the image a supported type within
/// `MAX_IMAGE`, and the screen unlocked.
pub async fn image_offer(
    daemon: &Daemon,
    device_id: &str,
    mime: &str,
    size: u64,
) -> Result<(), &'static str> {
    if !daemon.clipboard.enabled(device_id) {
        return Err("clipboard sync is off for this device");
    }
    if !IMAGE_TYPES.contains(&mime) {
        return Err("not an image type for the clipboard");
    }
    if size == 0 || size > MAX_IMAGE {
        return Err("the image is over 32 MiB");
    }
    if daemon.desktop.locked().await {
        return Err("locked");
    }
    Ok(())
}

/// A clipboard image from a device has fully arrived at `path`: it goes on
/// the desktop clipboard (the caller deletes the file).
pub async fn apply_image(
    daemon: &Daemon,
    device_id: &str,
    path: &Path,
    mime: &str,
) -> Result<(), String> {
    if !daemon.clipboard.enabled(device_id) {
        return Err("clipboard sync is off for this device".into());
    }
    if daemon.desktop.locked().await {
        return Err("locked".into());
    }
    let file = path.to_path_buf();
    let data = tokio::task::spawn_blocking(move || std::fs::read(file))
        .await
        .map_err(|e| e.to_string())?
        .map_err(|e| e.to_string())?;
    // Recorded first, so the watcher sees the change as this device's echo.
    if let Some(last) = daemon.clipboard.enabled.lock().unwrap().get_mut(device_id) {
        *last = Some(image_mark(&data));
    }
    daemon
        .desktop
        .set_clipboard_image(mime, path)
        .await
        .map_err(|e| format!("could not set the clipboard: {e:#}"))?;
    info!(peer = %device_id, "clipboard image applied");
    daemon.emit(Event::ClipboardReceived(device_id.into()));
    Ok(())
}

/// The desktop copied an image offered as `mime`: sends it to every enabled
/// device that does not already have it, as a clipboard file transfer.
async fn image_changed(daemon: &Arc<Daemon>, mime: &str) {
    let clipboard = &daemon.clipboard;
    if clipboard.enabled.lock().unwrap().is_empty() {
        return;
    }
    if daemon.desktop.locked().await {
        info!("screen locked: clipboard image not sent");
        return;
    }
    let data = match daemon.desktop.clipboard_image(mime).await {
        Ok(data) => data,
        Err(error) => return debug!("clipboard image not read: {error:#}"),
    };
    if data.is_empty() || data.len() as u64 > MAX_IMAGE {
        return;
    }
    let mark = image_mark(&data);
    let targets: Vec<String> = clipboard
        .enabled
        .lock()
        .unwrap()
        .iter_mut()
        .filter(|(_, last)| last.as_deref() != Some(mark.as_str()))
        .map(|(id, last)| {
            *last = Some(mark.clone());
            id.clone()
        })
        .collect();
    if targets.is_empty() {
        return;
    }
    let dir = daemon.desktop.clipboard_dir();
    let path = dir.join(format!("copied-{}.{}", &mark[7..23], extension(mime)));
    let target = path.clone();
    let written = tokio::task::spawn_blocking(move || write_private(&dir, &target, &data)).await;
    if !matches!(written, Ok(Ok(()))) {
        return warn!("clipboard image not stored: {written:?}");
    }
    for id in targets {
        if let Err(error) = crate::files::send_clipboard(daemon, &id, &path, mime) {
            debug!(peer = %id, "clipboard image not sent: {error:#}");
        }
    }
}

/// Writes `data` to `path` in `dir` (mode 700) readable only by this user,
/// first removing copies from earlier than 10 minutes ago.
fn write_private(dir: &Path, path: &Path, data: &[u8]) -> std::io::Result<()> {
    use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
    std::fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(dir)?;
    for entry in std::fs::read_dir(dir)?.flatten() {
        let old = entry
            .metadata()
            .and_then(|m| m.modified())
            .is_ok_and(|t| t.elapsed().unwrap_or_default() > Duration::from_secs(600));
        if old && entry.file_name().to_string_lossy().starts_with("copied-") {
            let _ = std::fs::remove_file(entry.path());
        }
    }
    let mut file = std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(path)?;
    std::io::Write::write_all(&mut file, data)
}

/// The device's session ended or a new one began: sync is off again.
pub fn forget(daemon: &Daemon, device_id: &str) {
    daemon.clipboard.enabled.lock().unwrap().remove(device_id);
}

/// The Wayland display the clipboard tools talk to: `WAYLAND_DISPLAY`, or
/// else the first socket in `XDG_RUNTIME_DIR` (a daemon started outside the
/// graphical session may not inherit the variable).
pub fn wayland_display() -> Option<String> {
    if let Some(display) = env::var("WAYLAND_DISPLAY").ok().filter(|d| !d.is_empty()) {
        return Some(display);
    }
    let dir = env::var_os("XDG_RUNTIME_DIR")?;
    let mut sockets: Vec<String> = std::fs::read_dir(dir)
        .ok()?
        .filter_map(|entry| entry.ok()?.file_name().into_string().ok())
        .filter(|name| name.starts_with("wayland-") && !name.ends_with(".lock"))
        .collect();
    sockets.sort();
    sockets.into_iter().next()
}

/// The real desktop: wl-clipboard for the clipboard; the Omarchy shell for
/// the lock state, or logind's `LockedHint` where that shell is missing or
/// does not answer; `xdg-open` for links; virtual input devices for remote
/// input.
pub struct Wayland {
    display: Option<String>,
    injector: Injector,
}

impl Wayland {
    pub fn from_env() -> Self {
        let display = wayland_display();
        Self {
            injector: Injector::new(display.clone()),
            display,
        }
    }

    fn command(&self, program: &str) -> Command {
        let mut command = Command::new(program);
        if let Some(display) = &self.display {
            command.env("WAYLAND_DISPLAY", display);
        }
        command
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true);
        command
    }

    /// Trimmed stdout of a command that succeeded in time.
    async fn output(&self, program: &str, args: &[&str]) -> Option<String> {
        let output = self.command(program).args(args).output();
        let output = timeout(COMMAND_TIMEOUT, output).await.ok()?.ok()?;
        let stdout = String::from_utf8_lossy(&output.stdout);
        output.status.success().then(|| stdout.trim().to_string())
    }

    /// `command` for a program that starts an app which must outlive this
    /// daemon, and is not killed when its child is dropped. Under systemd
    /// (INVOCATION_ID is set for every unit) an app started here would join
    /// this service and die when it stops or restarts, so it gets a scope of
    /// its own. `systemd-run --scope` execs the program, so the child still
    /// is the program and its exit status is the program's.
    fn detached(&self, program: &str) -> Command {
        let mut command = if std::env::var_os("INVOCATION_ID").is_some() {
            let mut command = self.command("systemd-run");
            let args = ["--user", "--scope", "--quiet", "--collect", "--"];
            command.args(args).arg(program);
            command
        } else {
            self.command(program)
        };
        command.kill_on_drop(false);
        command
    }

    /// `xdg-open arg`. `arg` is an http(s) URL or an absolute path, so never
    /// read as an option.
    async fn xdg_open(&self, arg: &OsStr) -> Result<()> {
        self.launch("xdg-open", arg).await
    }

    async fn launch(&self, program: &'static str, arg: &OsStr) -> Result<()> {
        // It may stay until the app it started exits; then it is left
        // running (tokio reaps it) and the target counts as opened.
        let mut child = self.detached(program).arg(arg).spawn().context(program)?;
        if let Ok(status) = timeout(COMMAND_TIMEOUT, child.wait()).await {
            let status = status?;
            ensure!(status.success(), "{program} failed: {status}");
        }
        Ok(())
    }
}

impl Desktop for Wayland {
    fn set_clipboard<'a>(&'a self, text: &'a str) -> Pending<'a, Result<()>> {
        Box::pin(async move {
            // wl-copy reads its input, forks a child that serves the
            // selection until something replaces it, and exits. The child
            // inherits stdout and stderr, so they are not pipes to wait on.
            let mut child = self
                .command("wl-copy")
                .args(["--type", UTF8_TEXT])
                .stdin(Stdio::piped())
                .spawn()
                .context("wl-copy")?;
            let mut stdin = child.stdin.take().context("wl-copy stdin")?;
            stdin.write_all(text.as_bytes()).await?;
            drop(stdin);
            let status = timeout(COMMAND_TIMEOUT, child.wait())
                .await
                .context("wl-copy timed out")??;
            ensure!(status.success(), "wl-copy failed: {status}");
            Ok(())
        })
    }

    fn clipboard_image<'a>(&'a self, mime: &'a str) -> Pending<'a, Result<Vec<u8>>> {
        Box::pin(async move {
            use tokio::io::AsyncReadExt;
            let mut child = self
                .command("wl-paste")
                .args(["--no-newline", "--type", mime])
                .stdout(Stdio::piped())
                .spawn()
                .context("wl-paste")?;
            let stdout = child.stdout.take().context("wl-paste stdout")?;
            let mut data = Vec::new();
            let mut limited = stdout.take(MAX_IMAGE + 1);
            timeout(Duration::from_secs(10), limited.read_to_end(&mut data))
                .await
                .context("wl-paste timed out")??;
            Ok(data)
        })
    }

    fn set_clipboard_image<'a>(&'a self, mime: &'a str, path: &'a Path) -> Pending<'a, Result<()>> {
        Box::pin(async move {
            let file = std::fs::File::open(path).context("the received image")?;
            let mut child = self
                .command("wl-copy")
                .args(["--type", mime])
                .stdin(Stdio::from(file))
                .spawn()
                .context("wl-copy")?;
            let status = timeout(Duration::from_secs(10), child.wait())
                .await
                .context("wl-copy timed out")??;
            ensure!(status.success(), "wl-copy failed: {status}");
            Ok(())
        })
    }

    fn open_url<'a>(&'a self, url: &'a str) -> Pending<'a, Result<()>> {
        Box::pin(self.xdg_open(OsStr::new(url)))
    }

    fn open_path<'a>(&'a self, path: &'a Path) -> Pending<'a, Result<()>> {
        Box::pin(async move {
            ensure!(path.is_absolute(), "not an absolute path");
            self.xdg_open(path.as_os_str()).await
        })
    }

    /// `omnilink-open` asks with Omarchy's menu, and stays until answered.
    fn open_received<'a>(&'a self, path: &'a Path) -> Pending<'a, Result<()>> {
        if !on_path(OPEN_WITH) {
            return self.open_path(path);
        }
        Box::pin(async move {
            ensure!(path.is_absolute(), "not an absolute path");
            self.launch(OPEN_WITH, path.as_os_str()).await
        })
    }

    /// Omarchy's own lock (also locks 1Password, stops the screensaver)
    /// where installed, else logind's.
    fn lock_screen(&self) -> Pending<'_, Result<()>> {
        Box::pin(async move {
            let (program, args): (&str, &[&str]) = match on_path("omarchy-system-lock") {
                true => ("omarchy-system-lock", &[]),
                false => ("loginctl", &["lock-session", "auto"]),
            };
            let status = self
                .command(program)
                .args(args)
                .kill_on_drop(false)
                .status();
            let status = timeout(Duration::from_secs(10), status)
                .await
                .with_context(|| format!("{program} timed out"))??;
            ensure!(status.success(), "{program} failed: {status}");
            Ok(())
        })
    }

    fn download_dir(&self) -> PathBuf {
        crate::files::download_dir()
    }

    fn screenshot_dir(&self) -> PathBuf {
        crate::files::screenshot_dir()
    }

    fn photo_dir(&self) -> PathBuf {
        crate::files::photo_dir()
    }

    /// Only Omarchy has themes to switch.
    fn photo_theme_dir(&self) -> Option<PathBuf> {
        let cache = crate::files::xdg("XDG_CACHE_HOME", ".cache");
        on_path(THEME_SET).then(|| cache.join("omnilink/photo-theme"))
    }

    /// Writes the theme where `omarchy-theme-set` looks for the user's own
    /// (`$HOME/.config/omarchy/themes`, not XDG) and runs it, in a scope of
    /// its own since it restarts apps. Its output goes to a file next to the
    /// photo, not a pipe: it leaves background work running that could hold
    /// a pipe open.
    fn apply_photo_theme<'a>(
        &'a self,
        colors: &'a str,
        photo: &'a Path,
    ) -> Pending<'a, Result<()>> {
        Box::pin(async move {
            // Two phones at once would share the staging folder.
            static APPLYING: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
            let _applying = APPLYING.lock().await;
            let home = env::var_os("HOME").filter(|home| !home.is_empty());
            let omarchy = PathBuf::from(home.context("no home folder")?).join(".config/omarchy");
            let (colors, source) = (colors.to_string(), photo.to_path_buf());
            tokio::task::spawn_blocking(move || {
                crate::photo_theme::install(&omarchy, &colors, &source)
            })
            .await?
            .context("could not write the theme")?;
            let log_path = photo.with_file_name("theme-set.log");
            let log = std::fs::File::create(&log_path)?;
            let mut child = self
                .detached(THEME_SET)
                .arg(crate::photo_theme::NAME)
                .stdout(log.try_clone()?)
                .stderr(log)
                .spawn()
                .context(THEME_SET)?;
            let status = timeout(Duration::from_secs(60), child.wait())
                .await
                .context("omarchy-theme-set timed out")??;
            let output = std::fs::read_to_string(&log_path).unwrap_or_default();
            let _ = std::fs::remove_file(&log_path);
            if !status.success() {
                let last = output.lines().rev().find(|line| !line.trim().is_empty());
                anyhow::bail!(
                    "{}",
                    last.map_or_else(|| status.to_string(), str::to_string)
                );
            }
            Ok(())
        })
    }

    /// Omarchy's notification server leaves a card on screen when its sender
    /// closes it, without its buttons, and a critical one never expires.
    fn dismiss_notification<'a>(&'a self, summary: &'a str) -> Pending<'a, ()> {
        Box::pin(async move {
            let args = ["-q", "notifications", "dismiss", summary];
            if on_path("omarchy-shell") {
                self.output("omarchy-shell", &args).await;
            }
        })
    }

    fn microphone<'a>(
        &'a self,
        name: &'a str,
        label: &'a str,
        rate: u32,
        channels: u32,
    ) -> Pending<'a, Result<crate::capture::Source>> {
        Box::pin(crate::capture::pipe_source(name, label, rate, channels))
    }

    fn camera(&self, rotation: u32) -> Pending<'_, Result<crate::capture::Source>> {
        Box::pin(crate::capture::v4l2_camera(rotation))
    }

    fn screen<'a>(&'a self, title: &'a str) -> Pending<'a, Result<crate::capture::Source>> {
        let mut command = self.command("ffplay");
        // SDL picks X11 when it can; the service has no DISPLAY anyway. The
        // app id lets window rules find it.
        command.env("SDL_VIDEODRIVER", "wayland");
        command.env("SDL_VIDEO_WAYLAND_WMCLASS", "omnilink-mirror");
        Box::pin(async move {
            anyhow::ensure!(self.display.is_some(), "no Wayland display to show it on");
            crate::capture::ffplay_window(command, title)
        })
    }

    fn icon_dir(&self) -> Option<PathBuf> {
        let runtime = env::var_os("XDG_RUNTIME_DIR").filter(|dir| !dir.is_empty())?;
        Some(PathBuf::from(runtime).join("omnilink/icons"))
    }

    fn can_ask(&self) -> bool {
        on_path(ASK) || on_path("zenity")
    }

    /// Omarchy's menu prompt, else zenity's. Both exit with an error when
    /// cancelled.
    fn ask<'a>(&'a self, question: &'a str) -> Pending<'a, Result<Option<String>>> {
        Box::pin(async move {
            let mut command = if on_path(ASK) {
                let mut command = self.command(ASK);
                command.arg(question);
                command
            } else {
                let mut command = self.command("zenity");
                // --text is markup.
                let text = crate::notifications::escape(question);
                command.args(["--entry", "--title=OmniLink"]);
                command.arg(format!("--text={text}"));
                command
            };
            let output = timeout(ASK_TIMEOUT, command.output())
                .await
                .context("nothing was typed in time")??;
            let text = String::from_utf8_lossy(&output.stdout).trim().to_string();
            Ok((output.status.success() && !text.is_empty()).then_some(text))
        })
    }

    fn input_supported(&self) -> Pending<'_, bool> {
        Box::pin(self.injector.ready())
    }

    fn input(&self, input: Input) -> Result<()> {
        self.injector.send(input)
    }

    fn agent_supported(&self) -> Pending<'_, bool> {
        Box::pin(async { on_path(AGENT_LAUNCHER) })
    }

    fn agent_chosen(&self) -> Pending<'_, bool> {
        // Without one, Omarchy's launcher only prints how to choose it.
        Box::pin(async {
            let agent = self.output("omarchy-default-agent", &[]).await;
            agent.is_some_and(|agent| !agent.is_empty())
        })
    }

    /// The prompt is one argument, never through a shell. The agent starts
    /// in the home directory, as from Omarchy's own keybinding.
    fn start_agent(&self, prompt: &str) -> Result<Child> {
        let mut command = self.detached(AGENT_LAUNCHER);
        command.arg(prompt);
        if let Some(home) = env::var_os("HOME").filter(|home| !home.is_empty()) {
            command.current_dir(home);
        }
        command.spawn().context(AGENT_LAUNCHER)
    }

    fn reply_supported(&self) -> Pending<'_, bool> {
        Box::pin(async { on_path(REPLY_AGENT) })
    }

    fn reply_agents(&self) -> Pending<'_, Vec<String>> {
        Box::pin(async {
            let listed = self.output(REPLY_AGENT, &["--list-agents"]).await;
            crate::tasks::agent_names(&listed.unwrap_or_default())
        })
    }

    /// Arguments, never a shell; `--` so the prompt is never read as an
    /// option. Starts in the home directory, like `start_agent`.
    fn start_reply_agent(&self, prompt: &str, agent: &str) -> Result<Child> {
        let mut command = self.command(REPLY_AGENT);
        if !agent.is_empty() {
            command.args(["--agent", agent]);
        }
        command.arg("--").arg(prompt).stdout(Stdio::piped());
        command.process_group(0);
        if let Some(home) = env::var_os("HOME").filter(|home| !home.is_empty()) {
            command.current_dir(home);
        }
        command.spawn().context(REPLY_AGENT)
    }

    /// `notify-send --wait` prints the chosen action. Arguments, no shell;
    /// `--` so neither text is read as an option.
    fn confirm<'a>(&'a self, summary: &'a str, body: &'a str) -> Pending<'a, bool> {
        Box::pin(async move {
            let args = [
                "--app-name=OmniLink",
                "--icon=omnilink",
                "--urgency=critical",
                "--action=run=Run",
                "--action=reject=Reject",
                "--wait",
                "--",
                summary,
                body,
            ];
            let mut command = self.command("notify-send");
            command.args(args).stdout(Stdio::piped());
            command
                .output()
                .await
                .is_ok_and(|output| output.stdout.trim_ascii() == b"run")
        })
    }

    /// Hyprland's actions need Hyprland; the rest work anywhere, the
    /// screenshot where Omarchy's tool is.
    fn can_gesture(&self, action: &Action) -> bool {
        match action {
            Action::WorkspaceNext
            | Action::WorkspacePrevious
            | Action::WindowToNextWorkspace
            | Action::WindowToPreviousWorkspace
            | Action::Fullscreen => {
                hyprland_socket(".socket.sock").is_some_and(|socket| socket.exists())
            }
            Action::Screenshot => on_path(SCREENSHOT),
            _ => true,
        }
    }

    fn gesture<'a>(&'a self, action: &'a Action) -> Pending<'a, Result<()>> {
        Box::pin(async move {
            let lua = match action {
                Action::Lock => return self.lock_screen().await,
                Action::Screenshot => {
                    self.detached(SCREENSHOT).arg("fullscreen").spawn()?;
                    return Ok(());
                }
                Action::Exec(command) => {
                    self.detached("sh").args(["-c", command]).spawn()?;
                    return Ok(());
                }
                Action::WorkspaceNext => r#"hl.dsp.focus({ workspace = "r+1" })"#,
                Action::WorkspacePrevious => r#"hl.dsp.focus({ workspace = "r-1" })"#,
                Action::WindowToNextWorkspace => r#"hl.dsp.window.move({ workspace = "r+1" })"#,
                Action::WindowToPreviousWorkspace => r#"hl.dsp.window.move({ workspace = "r-1" })"#,
                Action::Fullscreen => {
                    r#"hl.dsp.window.fullscreen({ mode = "fullscreen", action = "toggle" })"#
                }
                Action::PlayPause | Action::NextTrack | Action::PreviousTrack => {
                    anyhow::bail!("media actions go through media::run")
                }
            };
            let socket = hyprland_socket(".socket.sock").context("not on Hyprland")?;
            let reply = hyprctl(&socket, &format!("dispatch {lua}")).await;
            let reply = reply.context("Hyprland did not answer")?;
            ensure!(reply.trim() == "ok", "Hyprland: {}", reply.trim());
            Ok(())
        })
    }

    fn locked(&self) -> Pending<'_, bool> {
        Box::pin(async move {
            // Polled every 2 s while a phone may use input or agent tasks.
            // Hyprland's own socket answers in microseconds and starts no
            // process; omarchy-shell costs about 240 ms of CPU a call.
            if let Some(locked) = hyprland_locked().await {
                return locked;
            }
            match self.output("omarchy-shell", &["lock", "isLocked"]).await {
                Some(answer) if answer == "true" => return true,
                Some(answer) if answer == "false" => return false,
                // Omarchy's lock does not set logind's LockedHint, so on
                // Omarchy the fallback below would always say "unlocked".
                _ if on_path("omarchy-shell") => {
                    warn!("omarchy-shell did not say whether the screen is locked; assuming it is");
                    return true;
                }
                _ => {}
            }
            let args = ["show-session", "auto", "--property=LockedHint", "--value"];
            match self.output("loginctl", &args).await.as_deref() {
                Some("no") => false,
                Some("yes") => true,
                other => {
                    warn!("cannot tell whether the screen is locked ({other:?}); assuming it is");
                    true
                }
            }
        })
    }

    fn workspaces(&self) -> Pending<'_, Result<Option<v1::WorkspaceMap>>> {
        Box::pin(async {
            let Some(socket) = hyprland_socket(".socket.sock") else {
                return Ok(None);
            };
            let mut answers = Vec::new();
            for request in ["j/monitors", "j/workspaces", "j/clients", "j/activewindow"] {
                let answer = hyprctl(&socket, request).await;
                answers.push(answer.with_context(|| format!("Hyprland did not answer {request}"))?);
            }
            workspaces::hyprland_map(&answers[0], &answers[1], &answers[2], &answers[3]).map(Some)
        })
    }

    fn watch_workspaces(&self) -> Option<tokio::sync::mpsc::Receiver<()>> {
        let socket = hyprland_socket(".socket2.sock")?;
        let (changed, changes) = tokio::sync::mpsc::channel(1);
        tokio::spawn(async move {
            let mut backoff = Duration::from_secs(1);
            loop {
                let started = Instant::now();
                let follow = async {
                    let stream = tokio::net::UnixStream::connect(&socket).await?;
                    // Events may have been missed while disconnected.
                    let _ = changed.try_send(());
                    let mut lines = BufReader::new(stream).split(b'\n');
                    while lines.next_segment().await?.is_some() {
                        // A full channel already holds a change.
                        let _ = changed.try_send(());
                    }
                    anyhow::Ok(())
                };
                tokio::select! {
                    _ = changed.closed() => return,
                    ended = follow => debug!("Hyprland's event socket closed: {ended:?}"),
                }
                if started.elapsed() > Duration::from_secs(60) {
                    backoff = Duration::from_secs(1);
                }
                tokio::select! {
                    _ = changed.closed() => return,
                    _ = sleep(backoff) => {}
                }
                backoff = (backoff * 2).min(Duration::from_secs(30));
            }
        });
        Some(changes)
    }

    fn workspace_command<'a>(
        &'a self,
        command: &'a workspaces::Command,
    ) -> Pending<'a, Result<()>> {
        Box::pin(async move {
            let socket = hyprland_socket(".socket.sock").context("not on Hyprland")?;
            let request = format!("dispatch {}", workspaces::lua(command));
            let answer = hyprctl(&socket, &request).await;
            match answer.context("Hyprland did not answer")?.trim() {
                "ok" => Ok(()),
                other => anyhow::bail!("Hyprland: {other}"),
            }
        })
    }
}

/// Whether a lock screen holds the session, from Hyprland's control socket
/// (`hyprctl locked`; Omarchy's lock is a session lock). None off Hyprland,
/// or for any answer but "true"/"false", and then the slower ways are asked.
async fn hyprland_locked() -> Option<bool> {
    let socket = hyprland_socket(".socket.sock")?;
    match hyprctl(&socket, "locked").await?.trim() {
        "true" => Some(true),
        "false" => Some(false),
        _ => None,
    }
}

/// One of Hyprland's sockets: `.socket.sock` (requests) or
/// `.socket2.sock` (events). None off Hyprland.
fn hyprland_socket(name: &str) -> Option<PathBuf> {
    let runtime = env::var_os("XDG_RUNTIME_DIR").filter(|dir| !dir.is_empty())?;
    let instance = env::var_os("HYPRLAND_INSTANCE_SIGNATURE")?;
    Some(Path::new(&runtime).join("hypr").join(instance).join(name))
}

/// One request on Hyprland's control socket: it answers and closes.
async fn hyprctl(socket: &Path, request: &str) -> Option<String> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let call = async {
        let mut stream = tokio::net::UnixStream::connect(socket).await.ok()?;
        stream.write_all(request.as_bytes()).await.ok()?;
        let mut reply = String::new();
        stream.take(4 << 20).read_to_string(&mut reply).await.ok()?;
        Some(reply)
    };
    tokio::time::timeout(Duration::from_secs(1), call)
        .await
        .ok()?
}

/// Run by `wl-paste --watch` for each new selection; prints one line,
/// `<offered types>\t<content in hex>`. The watch has no `--type`: with one,
/// wl-paste runs the script only for selections offering that type, so an
/// image copied on its own never reached the daemon. wl-paste then pipes the
/// selection in a type of its choosing (a text type when one is offered); the
/// content is printed only when a text type is offered, and otherwise (an
/// image) the line carries the types alone and `image_changed` reads the
/// image itself. wl-paste sets `CLIPBOARD_STATE` to
/// `sensitive` for a selection offering `x-kde-passwordManagerHint`, and to
/// `nil` for an empty one; then nothing is printed and the content is never
/// read. The content and `CLIPBOARD_STATE` belong to the same selection; the
/// type list is read separately, and if a newer selection slipped in, that
/// one gets a line of its own next. A wl-paste orphaned by a daemon that was
/// killed outright is ended by the trap at the next clipboard change.
fn on_change_script() -> String {
    format!(
        r#"trap 'kill $PPID' PIPE
[ "$CLIPBOARD_STATE" = data ] || exit 0
types=$(wl-paste --list-types | tr '\n' ' ')
printf '%s\t' "$types"
case " $types" in
*" text/plain"*|*" UTF8_STRING "*|*" STRING "*|*" TEXT "*) head -c {} | od -An -v -tx1 | tr -d ' \n' ;;
*) cat >/dev/null ;;
esac
echo"#,
        MAX_TEXT + 1
    )
}

/// Feeds desktop clipboard changes to `changed` until the daemon exits,
/// restarting `wl-paste` with backoff if it dies. Without a Wayland display
/// or wl-paste it logs once and returns: clipboard sync stays inactive.
pub async fn watch(daemon: Arc<Daemon>) {
    let Some(display) = wayland_display() else {
        warn!(
            "no Wayland display (WAYLAND_DISPLAY unset, no socket in XDG_RUNTIME_DIR): clipboard sync inactive"
        );
        return;
    };
    let mut backoff = Duration::from_secs(1);
    loop {
        let started = Instant::now();
        match watch_once(&daemon, &display).await {
            Err(error)
                if error
                    .downcast_ref::<std::io::Error>()
                    .is_some_and(|e| e.kind() == std::io::ErrorKind::NotFound) =>
            {
                warn!("wl-paste (wl-clipboard) not found: clipboard sync inactive");
                return;
            }
            Err(error) => warn!("clipboard watcher failed: {error:#}"),
            Ok(()) => warn!("clipboard watcher exited"),
        }
        if started.elapsed() > Duration::from_secs(60) {
            backoff = Duration::from_secs(1);
        }
        sleep(backoff).await;
        backoff = (backoff * 2).min(Duration::from_secs(60));
    }
}

async fn watch_once(daemon: &Arc<Daemon>, wayland: &str) -> Result<()> {
    let mut child = Command::new("wl-paste")
        .env("WAYLAND_DISPLAY", wayland)
        .args(["--watch", "sh", "-c"])
        .arg(on_change_script())
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    info!("watching the clipboard on {wayland}");
    let mut lines = BufReader::new(child.stdout.take().context("wl-paste stdout")?).lines();
    while let Some(line) = lines.next_line().await? {
        let Some((types, hex)) = line.split_once('\t') else {
            continue;
        };
        let types: Vec<String> = types.split_whitespace().map(Into::into).collect();
        match unhex(hex) {
            Some(data) => changed(daemon, &types, &data).await,
            None => warn!("clipboard watcher printed something unexpected"),
        }
    }
    child.wait().await?;
    Ok(())
}

fn unhex(hex: &str) -> Option<Vec<u8>> {
    (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(hex.get(i..i + 2)?, 16).ok())
        .collect()
}

/// Whether `program` is an executable file in a `PATH` directory.
fn on_path(program: &str) -> bool {
    use std::os::unix::fs::PermissionsExt;
    std::env::var_os("PATH").is_some_and(|path| {
        std::env::split_paths(&path).any(|dir| {
            std::fs::metadata(dir.join(program))
                .is_ok_and(|meta| meta.is_file() && meta.permissions().mode() & 0o111 != 0)
        })
    })
}

#[cfg(test)]
mod tests {

    /// Runs the watch script as wl-paste would, with a fake `wl-paste` that
    /// lists `types`, and returns the line it prints.
    fn run_watch_script(types: &str, content: &[u8]) -> String {
        use std::io::Write;
        let dir = std::env::temp_dir().join(format!(
            "omnilink-watch-{}-{}",
            std::process::id(),
            types.len()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let fake = dir.join("wl-paste");
        std::fs::write(
            &fake,
            format!("#!/bin/sh\nprintf '{}\\n'\n", types.replace(' ', "\\n")),
        )
        .unwrap();
        std::fs::set_permissions(&fake, std::os::unix::fs::PermissionsExt::from_mode(0o755))
            .unwrap();
        let mut child = std::process::Command::new("sh")
            .arg("-c")
            .arg(super::on_change_script())
            .env(
                "PATH",
                format!(
                    "{}:{}",
                    dir.display(),
                    std::env::var("PATH").unwrap_or_default()
                ),
            )
            .env("CLIPBOARD_STATE", "data")
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::piped())
            .spawn()
            .unwrap();
        child.stdin.take().unwrap().write_all(content).unwrap();
        let out = child.wait_with_output().unwrap();
        std::fs::remove_dir_all(&dir).ok();
        String::from_utf8(out.stdout).unwrap()
    }

    // An image copied on its own must reach the daemon (the watch once had
    // `--type text/plain;charset=utf-8`, so wl-paste never ran the script for
    // it), with its types and no content; text still comes with its content.
    #[test]
    fn watch_script_reports_images_and_text() {
        let image = run_watch_script("image/png image/bmp", b"\x89PNG\r\n");
        assert_eq!(image, "image/png image/bmp \t\n");
        let text = run_watch_script("text/plain;charset=utf-8 TEXT", b"hi");
        assert_eq!(text, "text/plain;charset=utf-8 TEXT \t6869\n");
        let plain = run_watch_script("UTF8_STRING", b"ok");
        assert_eq!(plain, "UTF8_STRING \t6f6b\n");
    }
    #[tokio::test]
    async fn hyprlands_socket_answers_a_request() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let dir = std::env::temp_dir().join(format!("omnilink-hypr-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let socket = dir.join(".socket.sock");
        assert_eq!(super::hyprctl(&socket, "locked").await, None);
        let listener = tokio::net::UnixListener::bind(&socket).unwrap();
        tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            let mut request = [0u8; 16];
            let read = stream.read(&mut request).await.unwrap();
            assert_eq!(&request[..read], b"locked");
            stream.write_all(b"true").await.unwrap();
        });
        let answer = super::hyprctl(&socket, "locked").await;
        std::fs::remove_dir_all(&dir).unwrap();
        assert_eq!(answer.as_deref(), Some("true"));
    }

    #[test]
    fn unhex() {
        assert_eq!(super::unhex("00ff41"), Some(vec![0, 255, b'A']));
        assert_eq!(super::unhex(""), Some(vec![]));
        assert_eq!(super::unhex("abc"), None);
        assert_eq!(super::unhex("zz"), None);
    }
}
