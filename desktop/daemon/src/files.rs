//! Features 2.3 and 2.4: file transfer both ways between paired devices, and
//! sending the newest screenshot.
//!
//! Control messages (`FileOffer`, `FileResponse`, `FileDone`, `FileCancel`)
//! travel on the session. Contents travel on a data connection the phone
//! opens whichever way the file goes: its first frame is `TransferOpen`
//! (`server::handle` hands the connection to `serve`), then raw bytes,
//! streamed in `CHUNK`s and never held whole in memory.
//!
//! Phone → desktop: accepted automatically from any paired device, into the
//! download folder (`Desktop::download_dir`). The bytes go to a hidden
//! partial file next to where the file will go; once length and SHA-256
//! match it is synced and linked into place under a name that overwrites
//! nothing. A broken data connection keeps the partial for `RESUME_WINDOW`:
//! the phone resumes by offering the same transfer again and gets the
//! partial's length as the offset. Then "Received <name> from <phone>" is
//! posted with Open and Show.
//!
//! A photo to make the theme from (`FileOffer.theme`, feature 7.4) is
//! refused unless remote input is allowed for the phone and the desktop has
//! themes; it goes to `Desktop::photo_theme_dir`, becomes the theme
//! (`photo_theme`, `Desktop::apply_photo_theme`) before `FileDone`, and is
//! deleted.
//!
//! The phone also asks for the wallpaper's files (`send_wallpaper`, feature
//! 8.1); nothing announces those.
//!
//! Desktop → phone: D-Bus `SendFile` and `SendScreenshot` (`send`). Both
//! directions emit `Event::TransferProgress` (about 4 a second) and
//! `Event::TransferEnded`.
//!
//! Ownership rule: whoever removes a transfer from `active` (`end`)
//! announces its result. A data connection's own task checks its `token` so
//! it never touches a transfer that moved on without it.

use crate::{
    clipboard, dbus, input, link, notify, photo_theme,
    server::{Daemon, Event, IDLE_TIMEOUT},
    wire,
};
use anyhow::{Context, Result, bail, ensure};
use futures_util::StreamExt;
use olp::v1;
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    env,
    fs::{self, File, OpenOptions},
    io::{self, Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    sync::oneshot,
    time::{sleep, timeout},
};
use tracing::{debug, info, warn};

/// An accepted transfer whose data connection has not opened by then
/// expires as if cancelled (the contract in `files.proto`). The same wait
/// applies to an offer the phone does not answer and to the phone's
/// `FileDone` after the last byte.
pub const OPEN_TIMEOUT: Duration = Duration::from_secs(60);
/// How long the partial file of an interrupted transfer waits for a resume.
pub const RESUME_WINDOW: Duration = Duration::from_secs(10 * 60);
/// How long a send whose data connection broke waits for the phone to say
/// why: a phone that cancels or fails closes the connection first. The phone
/// waits as long for the daemon's (`CANCEL_GRACE_MS`).
const CANCEL_GRACE: Duration = Duration::from_secs(2);
/// The largest photo a theme is made from (feature 7.4).
pub const MAX_THEME_PHOTO: u64 = 20 * 1024 * 1024;
/// Free space a received file must leave on the disk.
pub const RESERVE: u64 = 100 * 1024 * 1024;
const CHUNK: usize = 256 * 1024;
const PROGRESS_EVERY: Duration = Duration::from_millis(250);
const MAX_ID: usize = 128;
/// Longer names are cut (the file system allows 255 bytes, and the partial
/// file's name adds to it).
const MAX_NAME: usize = 200;
const PARTIAL_SUFFIX: &str = ".omnilink-partial";
const OPEN: &str = "open";
const SHOW: &str = "show";

/// What a data connection's task is asked to do.
enum Stop {
    /// The transfer ended elsewhere; just close.
    Close,
    /// The phone offered it again: stop, keep the partial file, and answer
    /// this `FileOffer` (by message id) with the new offset.
    Resume(String),
}

enum Stage {
    /// Outgoing: being hashed; nothing sent to the phone yet. The hashing
    /// stops at its next chunk once the transfer is no longer here.
    Hashing,
    /// Outgoing: `FileOffer` sent with this message id, not answered yet.
    Offered(String),
    /// Waiting for `TransferOpen` at this offset.
    Accepted(u64),
    /// The data connection runs. Dropping the sender also closes it.
    Open(Option<oneshot::Sender<Stop>>),
    /// Incoming whose data connection broke; the partial waits for a resume.
    Interrupted,
    /// Outgoing: every byte written, waiting for the phone's `FileDone`.
    Sent,
}

struct Transfer {
    incoming: bool,
    /// Incoming: the safe name it is saved under (made unique at the end);
    /// outgoing: the file's name.
    name: String,
    /// Incoming: the partial file; outgoing: the file sent.
    path: PathBuf,
    size: u64,
    sha256: Vec<u8>,
    /// Incoming photo to make the theme from (feature 7.4): its colours.
    theme: Option<Vec<String>>,
    /// Outgoing wallpaper the phone asked for (feature 8.1): not a transfer
    /// of the user's, so no events announce it.
    wallpaper: bool,
    /// An image for the clipboard (feature 2.2 images), with its MIME type:
    /// incoming, put on the clipboard instead of placed; outgoing, offered
    /// with `clipboard`.
    clipboard: Option<String>,
    stage: Stage,
    /// New with every stage, so a timer or task from an earlier one does
    /// nothing.
    token: u64,
}

/// (device id, transfer id): transfer ids are the sender's choice, so they
/// are only unique per device.
type Key = (String, String);

#[derive(Default)]
pub struct Transfers {
    active: Mutex<HashMap<Key, Transfer>>,
    /// Results of ended transfers, for an offer or cancel that comes late.
    // ponytail: never pruned, a few bytes per transfer for the daemon's
    // lifetime. Age them out if a daemon ever runs for millions of them.
    ended: Mutex<HashMap<Key, (bool, String)>>,
    tokens: AtomicU64,
    /// The notification server's bus, once `attach`ed.
    bus: OnceLock<zbus::Connection>,
    /// "Received …" notifications on screen → the file.
    cards: Mutex<HashMap<u32, PathBuf>>,
}

impl Transfers {
    fn token(&self) -> u64 {
        self.tokens.fetch_add(1, Ordering::Relaxed) + 1
    }
}

/// Posts "Received …" notifications on `bus` and follows their Open and
/// Show buttons. Once; later calls do nothing.
pub fn attach(daemon: &Arc<Daemon>, bus: zbus::Connection) {
    if daemon.files.bus.set(bus.clone()).is_ok() {
        tokio::spawn(follow(daemon.clone(), bus));
    }
}

// ---------- Control messages from the phone ----------

/// `FileOffer` from a connected device (message id `request_id`): accepted
/// unless the disk is too full, or resumed if it repeats an unfinished one.
pub async fn offered(
    daemon: &Arc<Daemon>,
    device: &str,
    request_id: &str,
    offer: v1::FileOffer,
) -> Result<()> {
    let id = offer.transfer_id.clone();
    ensure!(
        !id.is_empty() && id.len() <= MAX_ID && !id.chars().any(char::is_control),
        "the transfer id must be 1 to {MAX_ID} bytes without control characters"
    );
    ensure!(offer.sha256.len() == 32, "sha256 must be 32 bytes");
    let key: Key = (device.into(), id.clone());

    // The same offer again after it ended (the FileDone was lost with the
    // session): the result again.
    let ended = daemon.files.ended.lock().unwrap().get(&key).cloned();
    if let Some((ok, error)) = ended {
        let done = v1::FileDone {
            transfer_id: id,
            ok,
            error,
        };
        return daemon.reply_to(device, request_id, &done).await;
    }

    let resumable = {
        let mut active = daemon.files.active.lock().unwrap();
        match active.get_mut(&key) {
            None => false,
            Some(t) if !t.incoming || t.size != offer.size || t.sha256 != offer.sha256 => {
                bail!("transfer id {id} is already in use")
            }
            Some(t) => match &mut t.stage {
                // The phone gave up on a connection that is still open here:
                // its task stops and answers.
                Stage::Open(stop) => {
                    if let Some(stop) = stop.take() {
                        let _ = stop.send(Stop::Resume(request_id.into()));
                    }
                    return Ok(());
                }
                _ => true,
            },
        }
    };
    if resumable {
        return resume(daemon, &key, request_id).await;
    }

    let theme = offer.theme.map(|theme| theme.colors);
    let image = if offer.clipboard {
        match clipboard::image_offer(daemon, device, &offer.mime_type, offer.size).await {
            Ok(()) => Some(offer.mime_type.clone()),
            Err(reason) => return refuse(daemon, device, request_id, id, reason.into()).await,
        }
    } else {
        None
    };
    let (dir, name) = match &theme {
        _ if image.is_some() => (
            daemon.desktop.clipboard_dir(),
            format!("pasted.{}", clipboard::extension(&offer.mime_type)),
        ),
        Some(colors) => match theme_dir(daemon, device, colors, offer.size).await {
            Ok(dir) => (dir, "photo.jpg".to_string()),
            Err(reason) => return refuse(daemon, device, request_id, id, reason.into()).await,
        },
        None if offer.photo => (daemon.desktop.photo_dir(), offer.name.clone()),
        None => (daemon.desktop.download_dir(), offer.name.clone()),
    };
    // Files arriving at once share the free space: count the others' too.
    // ponytail: counts their whole size, also what is already written; track
    // bytes done if that ever refuses a file that would have fit.
    let size = offer.size.saturating_add(
        daemon
            .files
            .active
            .lock()
            .unwrap()
            .values()
            .filter(|t| t.incoming)
            .fold(0u64, |sum, t| sum.saturating_add(t.size)),
    );
    let prepared = tokio::task::spawn_blocking(move || prepare(&dir, &name, size)).await?;
    let (name, partial) = match prepared {
        Ok(prepared) => prepared,
        Err(reason) => return refuse(daemon, device, request_id, id, reason).await,
    };
    info!(peer = %device, transfer = %id, size, "receiving a file");
    let token = daemon.files.token();
    let transfer = Transfer {
        incoming: true,
        name,
        path: partial,
        size: offer.size,
        sha256: offer.sha256,
        theme,
        wallpaper: false,
        clipboard: image,
        stage: Stage::Accepted(0),
        token,
    };
    daemon
        .files
        .active
        .lock()
        .unwrap()
        .insert(key.clone(), transfer);
    expire_after(daemon, key, token, OPEN_TIMEOUT);
    let response = v1::FileResponse {
        transfer_id: id,
        accepted: true,
        offset: 0,
        reason: String::new(),
    };
    daemon.reply_to(device, request_id, &response).await
}

/// Answers a `FileOffer` with a refusal.
async fn refuse(
    daemon: &Daemon,
    device: &str,
    request_id: &str,
    id: String,
    reason: String,
) -> Result<()> {
    info!(peer = %device, transfer = %id, "file refused: {reason}");
    daemon.emit(Event::TransferEnded {
        transfer_id: id.clone(),
        device_id: device.into(),
        ok: false,
        error: reason.clone(),
    });
    let response = v1::FileResponse {
        transfer_id: id,
        accepted: false,
        offset: 0,
        reason,
    };
    daemon.reply_to(device, request_id, &response).await
}

/// Where a photo to make the theme from is received, or why it is refused:
/// changing the theme is control of the desktop, so remote input must be
/// allowed for the phone ("off", "locked"), the desktop must have themes
/// ("unsupported"), and the colours and size must be sane.
async fn theme_dir(
    daemon: &Daemon,
    device: &str,
    colors: &[String],
    size: u64,
) -> Result<PathBuf, &'static str> {
    let dir = daemon.desktop.photo_theme_dir();
    let setting = daemon.registry.remote_input(device);
    let supported = std::future::ready(dir.is_some());
    if let Some(reason) = input::refusal(daemon, setting, supported).await {
        return Err(reason);
    }
    if !photo_theme::valid(colors) {
        return Err("invalid colours");
    }
    if size > MAX_THEME_PHOTO {
        return Err("the photo is too large");
    }
    dir.ok_or(input::UNSUPPORTED)
}

/// A received photo becomes the theme (feature 7.4); the file is deleted
/// whatever happens.
async fn apply_theme(daemon: &Daemon, photo: &Path, colors: &[String]) -> Result<(), String> {
    let applied = async {
        let mut magic = [0u8; 3];
        File::open(photo)
            .and_then(|mut file| file.read_exact(&mut magic))
            .map_err(|error| describe(&error))?;
        if magic != [0xff, 0xd8, 0xff] {
            return Err("the photo is not a JPEG".to_string());
        }
        let toml = photo_theme::colors_toml(colors);
        let applied = daemon.desktop.apply_photo_theme(&toml, photo).await;
        applied.map_err(|error| format!("{error:#}"))
    };
    let result = applied
        .await
        .map_err(|error| format!("theme not applied: {error}"));
    let _ = fs::remove_file(photo);
    match &result {
        Ok(()) => info!("theme made from a photo"),
        Err(error) => warn!("{error}"),
    }
    result
}

/// `FileResponse` from a connected device, to one of our offers.
pub fn answered(daemon: &Arc<Daemon>, device: &str, response: v1::FileResponse) -> Result<()> {
    let key: Key = (device.into(), response.transfer_id.clone());
    {
        let mut active = daemon.files.active.lock().unwrap();
        let Some(t) = active.get_mut(&key) else {
            bail!("unknown transfer {}", key.1);
        };
        ensure!(
            !t.incoming && matches!(t.stage, Stage::Offered(_)),
            "transfer {} is not waiting for an answer",
            key.1
        );
        if response.accepted {
            ensure!(
                response.offset <= t.size,
                "the offset is beyond the end of the file"
            );
            t.stage = Stage::Accepted(response.offset);
            t.token = daemon.files.token();
            expire_after(daemon, key, t.token, OPEN_TIMEOUT);
            return Ok(());
        }
    }
    let reason = match response.reason.is_empty() {
        true => "the phone refused the file".to_string(),
        false => response.reason,
    };
    end(daemon, &key, None, false, &reason);
    Ok(())
}

/// `FileDone` from a connected device: the result of one of our transfers.
pub fn done(daemon: &Daemon, device: &str, done: v1::FileDone) -> Result<()> {
    let key: Key = (device.into(), done.transfer_id);
    let incoming = daemon
        .files
        .active
        .lock()
        .unwrap()
        .get(&key)
        .map(|t| t.incoming);
    match incoming {
        Some(false) => {
            end(daemon, &key, None, done.ok, &done.error);
            Ok(())
        }
        Some(true) => bail!("FileDone comes from the receiver, which is this computer"),
        None if daemon.files.ended.lock().unwrap().contains_key(&key) => Ok(()),
        None => bail!("unknown transfer {}", key.1),
    }
}

/// `FileCancel` from a connected device, either direction. One that crosses
/// the transfer's end is ignored.
pub fn cancelled(daemon: &Daemon, device: &str, cancel: v1::FileCancel) -> Result<()> {
    let key: Key = (device.into(), cancel.transfer_id);
    if end(daemon, &key, None, false, "cancelled on the phone") {
        return Ok(());
    }
    ensure!(
        daemon.files.ended.lock().unwrap().contains_key(&key),
        "unknown transfer {}",
        key.1
    );
    Ok(())
}

/// An `Error` from a connected device. One answering a `FileOffer` of ours
/// ends that transfer (a phone without file transfer answers
/// `UNSUPPORTED_MESSAGE`); others are logged. An Error is never answered.
pub fn error(daemon: &Daemon, device: &str, envelope: &v1::Envelope) {
    let Ok(error) = wire::unpack::<v1::Error>(envelope) else {
        return;
    };
    let offered = daemon
        .files
        .active
        .lock()
        .unwrap()
        .iter()
        .find(|(key, t)| {
            key.0 == device && matches!(&t.stage, Stage::Offered(id) if *id == envelope.request_id)
        })
        .map(|(key, _)| key.clone());
    let Some(key) = offered else {
        return info!(peer = %device, "the device reported {:?}: {}", error.code(), error.message);
    };
    let reason = match error.code() {
        v1::ErrorCode::UnsupportedMessage => {
            "the phone does not support file transfer; update OmniLink on it".to_string()
        }
        code => format!("the phone refused the offer ({code:?}: {})", error.message),
    };
    end(daemon, &key, None, false, &reason);
}

/// `CancelTransfer` over D-Bus: ends a transfer with any device and tells
/// that device. False if there is no such transfer.
pub async fn cancel(daemon: &Daemon, transfer_id: &str) -> bool {
    let key = daemon
        .files
        .active
        .lock()
        .unwrap()
        .keys()
        .find(|key| key.1 == transfer_id)
        .cloned();
    let Some(key) = key else { return false };
    // Still hashing: the phone has heard nothing of it.
    let offered = daemon
        .files
        .active
        .lock()
        .unwrap()
        .get(&key)
        .is_some_and(|t| !matches!(t.stage, Stage::Hashing));
    if !end(daemon, &key, None, false, "cancelled") {
        return false;
    }
    if offered {
        tell_cancelled(daemon, &key).await;
    }
    true
}

/// The device was unpaired: its transfers end, and their data connections
/// close.
pub fn forget(daemon: &Daemon, device: &str) {
    let keys: Vec<Key> = daemon
        .files
        .active
        .lock()
        .unwrap()
        .keys()
        .filter(|key| key.0 == device)
        .cloned()
        .collect();
    for key in keys {
        end(daemon, &key, None, false, "the device was unpaired");
    }
}

// ---------- Ending ----------

/// Ends an unfinished transfer (only while its token is `token`, if given):
/// closes its data connection, deletes the partial file of a failed incoming
/// one, and announces the result. False if there was nothing to end.
fn end(daemon: &Daemon, key: &Key, token: Option<u64>, ok: bool, error: &str) -> bool {
    let transfer = {
        let mut active = daemon.files.active.lock().unwrap();
        match active.get(key) {
            Some(t) if token.is_none_or(|token| token == t.token) => active.remove(key),
            _ => None,
        }
    };
    let Some(transfer) = transfer else {
        return false;
    };
    // Dropping the stage's sender closes a running data connection.
    drop(transfer.stage);
    if transfer.incoming && !ok {
        let _ = fs::remove_file(&transfer.path);
    }
    daemon
        .files
        .ended
        .lock()
        .unwrap()
        .insert(key.clone(), (ok, error.into()));
    match ok {
        true => info!(peer = %key.0, transfer = %key.1, "transfer done"),
        false => info!(peer = %key.0, transfer = %key.1, "transfer failed: {error}"),
    }
    if !transfer.wallpaper {
        daemon.emit(Event::TransferEnded {
            transfer_id: key.1.clone(),
            device_id: key.0.clone(),
            ok,
            error: error.into(),
        });
    }
    true
}

async fn tell_cancelled(daemon: &Daemon, key: &Key) {
    let cancel = v1::FileCancel {
        transfer_id: key.1.clone(),
    };
    if let Err(error) = daemon.send_to(&key.0, &cancel).await {
        debug!(peer = %key.0, "FileCancel not sent: {error:#}");
    }
}

/// Ends the transfer if it is still at stage `token` after `after`.
fn expire_after(daemon: &Arc<Daemon>, key: Key, token: u64, after: Duration) {
    let weak = Arc::downgrade(daemon);
    tokio::spawn(async move {
        sleep(after).await;
        let Some(daemon) = weak.upgrade() else { return };
        // (why, whether the phone still needs telling)
        let (reason, tell) = match daemon.files.active.lock().unwrap().get(&key) {
            Some(t) if t.token == token => match t.stage {
                Stage::Offered(_) => ("the phone did not answer the offer", true),
                Stage::Accepted(_) => ("the phone did not start the transfer", true),
                Stage::Interrupted => ("the connection was lost", true),
                Stage::Sent => ("the phone did not confirm the file", false),
                Stage::Open(_) | Stage::Hashing => return,
            },
            _ => return,
        };
        if end(&daemon, &key, Some(token), false, reason) && tell {
            tell_cancelled(&daemon, &key).await;
        }
    });
}

/// Moves the transfer, if still at `token`, to `stage` for at most `after`.
fn advance(daemon: &Arc<Daemon>, key: &Key, token: u64, stage: Stage, after: Duration) -> bool {
    let mut active = daemon.files.active.lock().unwrap();
    let Some(t) = active.get_mut(key).filter(|t| t.token == token) else {
        return false;
    };
    t.stage = stage;
    t.token = daemon.files.token();
    expire_after(daemon, key.clone(), t.token, after);
    true
}

/// Answers a repeated offer of an unfinished incoming transfer with the
/// length of its partial file.
async fn resume(daemon: &Arc<Daemon>, key: &Key, request_id: &str) -> Result<()> {
    let offset = {
        let mut active = daemon.files.active.lock().unwrap();
        let Some(t) = active.get_mut(key) else {
            bail!("transfer {} ended", key.1);
        };
        let have = fs::metadata(&t.path).map(|m| m.len());
        let offset = match have {
            Ok(len) if len <= t.size => len,
            // Gone or too long: start again.
            _ => {
                File::create(&t.path).context("could not recreate the partial file")?;
                0
            }
        };
        t.stage = Stage::Accepted(offset);
        t.token = daemon.files.token();
        expire_after(daemon, key.clone(), t.token, OPEN_TIMEOUT);
        offset
    };
    info!(peer = %key.0, transfer = %key.1, offset, "resuming");
    let response = v1::FileResponse {
        transfer_id: key.1.clone(),
        accepted: true,
        offset,
        reason: String::new(),
    };
    daemon.reply_to(&key.0, request_id, &response).await
}

// ---------- The data connection ----------

/// A data connection whose first frame was `open`, from paired `device`.
/// Serves it if it names an accepted transfer of that device at the
/// accepted offset; otherwise closes it without a word (raw bytes may be
/// expected on it, so not even an Error).
pub async fn serve<S>(daemon: &Arc<Daemon>, device: &str, open: v1::TransferOpen, mut stream: S)
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let key: Key = (device.into(), open.transfer_id);
    let (stop, stopped) = oneshot::channel();
    let started = {
        let mut active = daemon.files.active.lock().unwrap();
        match active.get_mut(&key) {
            Some(t) if matches!(t.stage, Stage::Accepted(offset) if offset == open.offset) => {
                t.stage = Stage::Open(Some(stop));
                t.token = daemon.files.token();
                Some((
                    t.incoming,
                    t.path.clone(),
                    t.size,
                    t.sha256.clone(),
                    t.token,
                    t.wallpaper,
                ))
            }
            _ => None,
        }
    };
    let Some((incoming, path, size, sha256, token, quiet)) = started else {
        return warn!(peer = %device, transfer = %key.1, "data connection for no accepted transfer; closed");
    };
    debug!(peer = %device, transfer = %key.1, offset = open.offset, "data connection open");
    let run = Run {
        daemon,
        key: &key,
        token,
        size,
        quiet,
    };
    if incoming {
        let outcome = run.receive(&path, open.offset, &mut stream, stopped).await;
        run.received(outcome, &path, &sha256).await;
    } else {
        let outcome = run.send(&path, open.offset, &mut stream, stopped).await;
        run.sent(outcome).await;
    }
}

enum Outcome {
    /// Every byte moved; for a received file, its SHA-256.
    Done(Vec<u8>),
    /// The connection broke or stalled.
    Broken(String),
    Stopped(Stop),
    /// A local file error.
    Failed(String),
}

/// One running data connection.
struct Run<'a> {
    daemon: &'a Arc<Daemon>,
    key: &'a Key,
    token: u64,
    size: u64,
    /// No progress events; see `Transfer::wallpaper`.
    quiet: bool,
}

impl Run<'_> {
    async fn receive<S: AsyncRead + Unpin>(
        &self,
        partial: &Path,
        offset: u64,
        stream: &mut S,
        mut stop: oneshot::Receiver<Stop>,
    ) -> Outcome {
        let opened = OpenOptions::new().read(true).write(true).open(partial);
        let mut file = match opened {
            Ok(file) => file,
            Err(error) => return Outcome::Failed(describe(&error)),
        };
        // The part already there counts toward the checksum.
        let mut hasher = Sha256::new();
        if let Err(error) = hash_prefix(&mut file, offset, &mut hasher) {
            return Outcome::Failed(describe(&error));
        }
        let mut progress = Progress::new(self, offset);
        let mut buffer = vec![0; CHUNK];
        let mut done = offset;
        // ponytail: blocking writes of one chunk on the async runtime (fast on
        // a local disk); spawn_blocking per chunk if a slow disk ever stalls
        // the daemon.
        while done < self.size {
            let want = (self.size - done).min(CHUNK as u64) as usize;
            let read = tokio::select! {
                stop = &mut stop => return Outcome::Stopped(stop.unwrap_or(Stop::Close)),
                read = timeout(IDLE_TIMEOUT, stream.read(&mut buffer[..want])) => read,
            };
            let n = match read {
                Err(_) => return Outcome::Broken("the connection stalled".into()),
                Ok(Err(error)) => return Outcome::Broken(error.to_string()),
                Ok(Ok(0)) => return Outcome::Broken("the connection closed early".into()),
                Ok(Ok(n)) => n,
            };
            if let Err(error) = file.write_all(&buffer[..n]) {
                return Outcome::Failed(describe(&error));
            }
            hasher.update(&buffer[..n]);
            done += n as u64;
            if !progress.report(done) {
                return Outcome::Stopped(Stop::Close);
            }
        }
        if let Err(error) = file.sync_all() {
            return Outcome::Failed(describe(&error));
        }
        Outcome::Done(hasher.finalize().to_vec())
    }

    async fn received(&self, outcome: Outcome, partial: &Path, sha256: &[u8]) {
        let (daemon, key) = (self.daemon, self.key);
        let result = match outcome {
            Outcome::Done(hash) if hash != sha256 => Err("checksum mismatch".to_string()),
            Outcome::Done(_) => {
                let found = daemon
                    .files
                    .active
                    .lock()
                    .unwrap()
                    .get(key)
                    .map(|t| (t.name.clone(), t.theme.clone(), t.clipboard.clone()));
                let Some((name, theme, image)) = found else {
                    return;
                };
                if let Some(mime) = image {
                    let applied = clipboard::apply_image(daemon, &key.0, partial, &mime).await;
                    let _ = fs::remove_file(partial);
                    applied.map(|()| None)
                } else if let Some(colors) = theme {
                    apply_theme(daemon, partial, &colors).await.map(|()| None)
                } else {
                    let partial = partial.to_path_buf();
                    tokio::task::spawn_blocking(move || place(&partial, &name))
                        .await
                        .map_err(|error| error.to_string())
                        .and_then(|placed| placed.map(Some).map_err(|error| describe(&error)))
                }
            }
            Outcome::Failed(error) => Err(error),
            Outcome::Broken(why) => {
                if advance(daemon, key, self.token, Stage::Interrupted, RESUME_WINDOW) {
                    info!(peer = %key.0, transfer = %key.1, "interrupted ({why}); kept for a resume");
                }
                return;
            }
            Outcome::Stopped(Stop::Resume(request_id)) => {
                if advance(daemon, key, self.token, Stage::Interrupted, RESUME_WINDOW)
                    && let Err(error) = resume(daemon, key, &request_id).await
                {
                    warn!(peer = %key.0, "could not resume: {error:#}");
                }
                return;
            }
            Outcome::Stopped(Stop::Close) => return,
        };
        let (ok, error) = match &result {
            Ok(_) => (true, String::new()),
            Err(error) => (false, error.clone()),
        };
        if !end(daemon, key, Some(self.token), ok, &error) {
            return;
        }
        let done = v1::FileDone {
            transfer_id: key.1.clone(),
            ok,
            error,
        };
        if let Err(error) = daemon.send_to(&key.0, &done).await {
            debug!(peer = %key.0, "FileDone not sent: {error:#}");
        }
        if let Ok(Some(path)) = result {
            daemon.emit(Event::FileReceived(key.0.clone()));
            announce(daemon, &key.0, &path).await;
        }
    }

    async fn send<S: AsyncWrite + Unpin>(
        &self,
        path: &Path,
        offset: u64,
        stream: &mut S,
        mut stop: oneshot::Receiver<Stop>,
    ) -> Outcome {
        let mut file = match File::open(path) {
            Ok(file) => file,
            Err(error) => return Outcome::Failed(describe(&error)),
        };
        if let Err(error) = file.seek(SeekFrom::Start(offset)) {
            return Outcome::Failed(describe(&error));
        }
        let mut progress = Progress::new(self, offset);
        let mut buffer = vec![0; CHUNK];
        let mut done = offset;
        while done < self.size {
            let want = (self.size - done).min(CHUNK as u64) as usize;
            let n = match file.read(&mut buffer[..want]) {
                Ok(0) => return Outcome::Failed("the file got shorter while sending".into()),
                Ok(n) => n,
                Err(error) => return Outcome::Failed(describe(&error)),
            };
            let written = tokio::select! {
                stop = &mut stop => return Outcome::Stopped(stop.unwrap_or(Stop::Close)),
                written = timeout(IDLE_TIMEOUT, stream.write_all(&buffer[..n])) => written,
            };
            match written {
                Err(_) => return Outcome::Broken("the connection stalled".into()),
                Ok(Err(error)) => return Outcome::Broken(error.to_string()),
                Ok(Ok(())) => {}
            }
            done += n as u64;
            if !progress.report(done) {
                return Outcome::Stopped(Stop::Close);
            }
        }
        match timeout(IDLE_TIMEOUT, stream.shutdown()).await {
            Ok(Ok(())) => Outcome::Done(Vec::new()),
            Ok(Err(error)) => Outcome::Broken(error.to_string()),
            Err(_) => Outcome::Broken("the connection stalled".into()),
        }
    }

    async fn sent(&self, outcome: Outcome) {
        let (daemon, key) = (self.daemon, self.key);
        let error = match outcome {
            Outcome::Done(_) => {
                advance(daemon, key, self.token, Stage::Sent, OPEN_TIMEOUT);
                return;
            }
            Outcome::Stopped(_) => return,
            Outcome::Broken(why) => {
                // The phone's FileCancel or FileDone ends it meanwhile.
                sleep(CANCEL_GRACE).await;
                format!("the connection was lost ({why})")
            }
            Outcome::Failed(error) => error,
        };
        // ponytail: no resume from this side; the phone would need a second
        // FileResponse with its offset. The user sends the file again.
        if end(daemon, key, Some(self.token), false, &error) {
            tell_cancelled(daemon, key).await;
        }
    }
}

/// Throttled `TransferProgress` events. Also where a data connection learns
/// that its device was unpaired, even from another process.
struct Progress<'a> {
    run: &'a Run<'a>,
    last: Option<Instant>,
}

impl<'a> Progress<'a> {
    fn new(run: &'a Run<'a>, done: u64) -> Self {
        let mut progress = Self { run, last: None };
        progress.report(done);
        progress
    }

    /// False when the transfer must stop.
    fn report(&mut self, done: u64) -> bool {
        let total = self.run.size;
        if done < total
            && self
                .last
                .is_some_and(|last| last.elapsed() < PROGRESS_EVERY)
        {
            return true;
        }
        self.last = Some(Instant::now());
        let (daemon, key) = (self.run.daemon, self.run.key);
        if !daemon.registry.is_trusted(&key.0) {
            end(daemon, key, None, false, "the device was unpaired");
            return false;
        }
        if self.run.quiet {
            return true;
        }
        daemon.emit(Event::TransferProgress {
            transfer_id: key.1.clone(),
            device_id: key.0.clone(),
            done,
            total,
        });
        true
    }
}

/// Feeds the first `len` bytes of `file` to `hasher`, drops anything after
/// them, and leaves the file positioned at `len`.
fn hash_prefix(file: &mut File, len: u64, hasher: &mut Sha256) -> io::Result<()> {
    file.seek(SeekFrom::Start(0))?;
    let copied = io::copy(&mut (&mut *file).take(len), &mut HashWriter(hasher))?;
    if copied != len {
        return Err(io::Error::new(
            io::ErrorKind::UnexpectedEof,
            "the partial file is shorter than its offset",
        ));
    }
    file.set_len(len)?;
    file.seek(SeekFrom::Start(len))?;
    Ok(())
}

pub(crate) struct HashWriter<'a>(pub(crate) &'a mut Sha256);

impl Write for HashWriter<'_> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0.update(bytes);
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn describe(error: &io::Error) -> String {
    match error.kind() {
        io::ErrorKind::StorageFull => "disk full".into(),
        _ => error.to_string(),
    }
}

// ---------- Names and folders ----------

/// The name a received file may have: its base name only, without control
/// characters (NUL among them), leading dots or surrounding spaces, cut to
/// `MAX_NAME` bytes; "file" if nothing is left.
pub fn safe_name(name: &str) -> String {
    let base = name.rsplit(['/', '\\']).next().unwrap_or_default();
    let clean: String = base
        .chars()
        .filter(|c| !c.is_control() && !is_direction_mark(*c))
        .collect();
    let clean = clean.trim().trim_start_matches('.').trim_start();
    if clean.is_empty() {
        return "file".into();
    }
    if clean.len() <= MAX_NAME {
        return clean.into();
    }
    // Cut the stem, keep a short extension.
    let (stem, extension) = split(clean);
    let extension = if extension.len() <= 16 { extension } else { "" };
    let mut end = MAX_NAME - extension.len();
    while !stem.is_char_boundary(end) {
        end -= 1;
    }
    format!("{}{extension}", &stem[..end])
}

/// Bidirectional formatting characters: "x\u{202e}gpj.exe" shows as
/// "xexe.jpg".
pub(crate) fn is_direction_mark(c: char) -> bool {
    matches!(c, '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
}

/// "photo.jpg" → ("photo", ".jpg"); no extension → (name, "").
fn split(name: &str) -> (&str, &str) {
    match name.rfind('.') {
        Some(dot) if dot > 0 => name.split_at(dot),
        _ => (name, ""),
    }
}

/// `name`, then "stem (1).ext", "stem (2).ext", ….
pub fn candidate(name: &str, n: u32) -> String {
    if n == 0 {
        return name.into();
    }
    let (stem, extension) = split(name);
    format!("{stem} ({n}){extension}")
}

fn partial_path(dir: &Path, name: &str) -> PathBuf {
    dir.join(format!(".{name}{PARTIAL_SUFFIX}"))
}

const MAX_CANDIDATES: u32 = 10_000;

/// For a new incoming file: checks the free space and creates its empty
/// partial file under the first name that has neither a file nor a partial
/// file yet. Returns (safe name, partial file), or why the file is refused.
fn prepare(dir: &Path, offered: &str, size: u64) -> Result<(String, PathBuf), String> {
    fs::create_dir_all(dir).map_err(|e| format!("cannot use the download folder: {e}"))?;
    match available(dir) {
        Ok(free) if free.saturating_sub(RESERVE) < size => return Err("not enough space".into()),
        Ok(_) => {}
        Err(error) => warn!("cannot tell the free space in {}: {error}", dir.display()),
    }
    let base = safe_name(offered);
    for n in 0..MAX_CANDIDATES {
        let name = candidate(&base, n);
        if dir.join(&name).symlink_metadata().is_ok() {
            continue;
        }
        let partial = partial_path(dir, &name);
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&partial)
        {
            Ok(_) => return Ok((base, partial)),
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(error) => return Err(format!("cannot write to the download folder: {error}")),
        }
    }
    Err("too many files with that name".into())
}

/// Moves a complete partial file into place under the first name of `base`
/// that has no file and no other transfer's partial, never overwriting.
fn place(partial: &Path, base: &str) -> io::Result<PathBuf> {
    let dir = partial.parent().unwrap_or(Path::new("."));
    for n in 0..MAX_CANDIDATES {
        let name = candidate(base, n);
        let target = dir.join(&name);
        let other = partial_path(dir, &name);
        if target.symlink_metadata().is_ok() || (other != partial && other.exists()) {
            continue;
        }
        // A hard link fails rather than replace an existing file.
        match fs::hard_link(partial, &target) {
            Ok(()) => {
                fs::remove_file(partial)?;
                return Ok(target);
            }
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
            // A file system without hard links: checked just above.
            Err(_) => {
                fs::rename(partial, &target)?;
                return Ok(target);
            }
        }
    }
    Err(io::Error::other("too many files with that name"))
}

/// Free bytes for an unprivileged user on the file system holding `dir`.
fn available(dir: &Path) -> io::Result<u64> {
    use std::os::unix::ffi::OsStrExt;
    let path = std::ffi::CString::new(dir.as_os_str().as_bytes())?;
    // SAFETY: statvfs fills the zeroed struct and reads only the C string.
    let mut stat: libc::statvfs = unsafe { std::mem::zeroed() };
    if unsafe { libc::statvfs(path.as_ptr(), &mut stat) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(stat.f_bavail as u64 * stat.f_frsize as u64)
}

pub fn home() -> PathBuf {
    env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/"))
}

/// An XDG base directory: `$var` if set, else `fallback` under the home
/// directory (`xdg("XDG_STATE_HOME", ".local/state")`).
pub fn xdg(var: &str, fallback: &str) -> PathBuf {
    match env::var_os(var) {
        Some(dir) if !dir.is_empty() => PathBuf::from(dir),
        _ => home().join(fallback),
    }
}

/// `KEY="$HOME/dir"` or `KEY="/dir"` from a `user-dirs.dirs` file.
fn parse_user_dir(contents: &str, key: &str, home: &Path) -> Option<PathBuf> {
    contents.lines().find_map(|line| {
        let value = line
            .trim()
            .strip_prefix(key)?
            .trim_start()
            .strip_prefix('=')?;
        let value = value.trim().strip_prefix('"')?.strip_suffix('"')?;
        match value.strip_prefix("$HOME") {
            Some(rest) if rest.is_empty() || rest.starts_with('/') => {
                Some(home.join(rest.trim_start_matches('/')))
            }
            Some(_) => None,
            None => value.starts_with('/').then(|| PathBuf::from(value)),
        }
    })
}

/// An XDG user directory: `$KEY` if absolute, else the entry in
/// `${XDG_CONFIG_HOME:-~/.config}/user-dirs.dirs`.
fn user_dir(key: &str) -> Option<PathBuf> {
    let absolute = |var: &str| {
        env::var_os(var)
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
    };
    if let Some(dir) = absolute(key) {
        return Some(dir);
    }
    let config = absolute("XDG_CONFIG_HOME").unwrap_or_else(|| home().join(".config"));
    let contents = fs::read_to_string(config.join("user-dirs.dirs")).ok()?;
    parse_user_dir(&contents, key, &home())
}

/// Where received files go: `$XDG_DOWNLOAD_DIR`, else `XDG_DOWNLOAD_DIR`
/// from `user-dirs.dirs`, else `~/Downloads`.
pub fn download_dir() -> PathBuf {
    user_dir("XDG_DOWNLOAD_DIR").unwrap_or_else(|| home().join("Downloads"))
}

/// Where photos the phone takes go (feature 5.4): `OmniLink` in the XDG
/// pictures folder.
/// Where clipboard images (feature 2.2 images) wait while they travel:
/// `omnilink/clipboard` in the XDG cache folder.
pub fn clipboard_dir() -> PathBuf {
    env::var_os("XDG_CACHE_HOME")
        .map(PathBuf::from)
        .filter(|dir| dir.is_absolute())
        .unwrap_or_else(|| home().join(".cache"))
        .join("omnilink/clipboard")
}

pub fn photo_dir() -> PathBuf {
    user_dir("XDG_PICTURES_DIR")
        .unwrap_or_else(|| home().join("Pictures"))
        .join("OmniLink")
}

/// Where screenshots are saved: `$OMASNAP_SCREENSHOT_DIR`, else
/// `$OMARCHY_SCREENSHOT_DIR` (both as Omarchy's screenshot command reads
/// them), else `Screenshots` in the XDG pictures folder (omasnap's default).
pub fn screenshot_dir() -> PathBuf {
    for var in ["OMASNAP_SCREENSHOT_DIR", "OMARCHY_SCREENSHOT_DIR"] {
        if let Some(dir) = env::var_os(var)
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
        {
            return dir;
        }
    }
    user_dir("XDG_PICTURES_DIR")
        .unwrap_or_else(|| home().join("Pictures"))
        .join("Screenshots")
}

/// The most recently modified visible file in `dir`.
fn newest(dir: &Path) -> Result<PathBuf> {
    let entries = fs::read_dir(dir)
        .with_context(|| format!("cannot read the screenshot folder {}", dir.display()))?;
    entries
        .filter_map(Result::ok)
        .filter(|entry| !entry.file_name().to_string_lossy().starts_with('.'))
        .filter_map(|entry| {
            let meta = entry.metadata().ok()?;
            meta.is_file()
                .then_some((meta.modified().ok()?, entry.path()))
        })
        .max()
        .map(|(_, path)| path)
        .with_context(|| format!("no screenshot in {}", dir.display()))
}

// ---------- Sending ----------

/// A random UUID (version 4) as text.
pub(crate) fn uuid() -> String {
    let mut bytes = wire::random::<16>();
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    let hex = crate::identity::hex(&bytes);
    format!(
        "{}-{}-{}-{}-{}",
        &hex[..8],
        &hex[8..12],
        &hex[12..16],
        &hex[16..20],
        &hex[20..]
    )
}

/// Sends the file at `path` (absolute) to a connected device. Returns the
/// transfer id at once; the file is hashed, offered, and sent in the
/// background, and the result comes as `Event::TransferEnded`.
pub async fn send(daemon: &Arc<Daemon>, device: &str, path: &Path) -> Result<String> {
    start(daemon, device, path, false, None)
}

/// Sends an image the desktop copied to a device's clipboard (feature 2.2
/// images); see `send`.
pub fn send_clipboard(
    daemon: &Arc<Daemon>,
    device: &str,
    path: &Path,
    mime: &str,
) -> Result<String> {
    start(daemon, device, path, false, Some(mime.into()))
}

/// Sends a wallpaper file the phone asked for (feature 8.1), in place of an
/// earlier send of the same file that may be stuck on a lost connection.
pub fn send_wallpaper(daemon: &Arc<Daemon>, device: &str, path: &Path) -> Result<()> {
    let earlier: Vec<Key> = daemon
        .files
        .active
        .lock()
        .unwrap()
        .iter()
        .filter(|(key, t)| key.0 == device && t.wallpaper && t.path == path)
        .map(|(key, _)| key.clone())
        .collect();
    for key in earlier {
        end(daemon, &key, None, false, "asked for again");
    }
    start(daemon, device, path, true, None).map(drop)
}

fn start(
    daemon: &Arc<Daemon>,
    device: &str,
    path: &Path,
    wallpaper: bool,
    clipboard: Option<String>,
) -> Result<String> {
    ensure!(
        daemon.connected().contains_key(device),
        "device {device} is not connected"
    );
    ensure!(path.is_absolute(), "the path must be absolute");
    let file = File::open(path).with_context(|| format!("cannot read {}", path.display()))?;
    ensure!(
        file.metadata()?.is_file(),
        "{} is not a regular file",
        path.display()
    );
    let name = path
        .file_name()
        .context("the path has no file name")?
        .to_string_lossy()
        .into_owned();
    let key: Key = (device.into(), uuid());
    let transfer_id = key.1.clone();
    // Recorded before the id is returned, so `CancelTransfer` (or an unpair)
    // during the hashing finds it and stops it.
    let token = daemon.files.token();
    let transfer = Transfer {
        incoming: false,
        name,
        path: path.to_path_buf(),
        size: 0,
        sha256: Vec::new(),
        theme: None,
        wallpaper,
        clipboard,
        stage: Stage::Hashing,
        token,
    };
    daemon
        .files
        .active
        .lock()
        .unwrap()
        .insert(key.clone(), transfer);
    tokio::spawn(offer(daemon.clone(), key, token, file));
    Ok(transfer_id)
}

/// Sends the newest file in the screenshot folder; see `send`.
pub async fn send_screenshot(daemon: &Arc<Daemon>, device: &str) -> Result<String> {
    let path = newest(&daemon.desktop.screenshot_dir())?;
    send(daemon, device, &path).await
}

async fn offer(daemon: Arc<Daemon>, key: Key, token: u64, file: File) {
    let hashing = (daemon.clone(), key.clone());
    let hashed = tokio::task::spawn_blocking(move || {
        let (daemon, key) = hashing;
        let current = || {
            daemon
                .files
                .active
                .lock()
                .unwrap()
                .get(&key)
                .is_some_and(|t| t.token == token)
        };
        hash_file(file, current)
    })
    .await;
    let (size, sha256) = match hashed {
        Ok(Ok(Some(hashed))) => hashed,
        // Cancelled (or the device unpaired): `end` has announced it.
        Ok(Ok(None)) => return,
        Ok(Err(error)) => {
            let error = format!("could not read the file: {}", describe(&error));
            end(&daemon, &key, Some(token), false, &error);
            return;
        }
        Err(error) => {
            end(&daemon, &key, Some(token), false, &error.to_string());
            return;
        }
    };
    let envelope = {
        let mut active = daemon.files.active.lock().unwrap();
        let Some(t) = active.get_mut(&key).filter(|t| t.token == token) else {
            return;
        };
        let offer = v1::FileOffer {
            transfer_id: key.1.clone(),
            name: t.name.clone(),
            size,
            sha256: sha256.clone(),
            // ponytail: none; the phone guesses from the name. Add a guess if
            // a phone ever needs it.
            mime_type: t.clipboard.clone().unwrap_or_default(),
            photo: false,
            theme: None,
            wallpaper: t.wallpaper,
            clipboard: t.clipboard.is_some(),
        };
        let envelope = wire::pack(&daemon.identity.device_id, "", &offer);
        // Offered before it is queued, so even an instant answer finds it.
        t.size = size;
        t.sha256 = sha256;
        t.stage = Stage::Offered(envelope.message_id.clone());
        t.token = daemon.files.token();
        expire_after(&daemon, key.clone(), t.token, OPEN_TIMEOUT);
        envelope
    };
    info!(peer = %key.0, transfer = %key.1, size, "offering a file");
    if daemon.queue(&key.0, envelope).await.is_err() {
        end(&daemon, &key, None, false, "the device is not connected");
    }
}

/// (length, SHA-256), reading in 1 MiB chunks; None as soon as `current`
/// says the transfer was cancelled.
fn hash_file(mut file: File, current: impl Fn() -> bool) -> io::Result<Option<(u64, Vec<u8>)>> {
    let mut hasher = Sha256::new();
    let mut buffer = vec![0; 1024 * 1024];
    let mut size = 0;
    loop {
        if !current() {
            return Ok(None);
        }
        let n = match file.read(&mut buffer) {
            Ok(0) => break,
            Ok(n) => n,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        };
        hasher.update(&buffer[..n]);
        size += n as u64;
    }
    Ok(Some((size, hasher.finalize().to_vec())))
}

// ---------- Notifications ----------

/// "Received <name> from <phone>", with Open and Show. While the screen is
/// locked the name is left out ("Received a file from <phone>"); the
/// buttons stay, since they act only on this desktop, after unlocking.
async fn announce(daemon: &Daemon, device: &str, path: &Path) {
    let Some(bus) = daemon.files.bus.get() else {
        return;
    };
    let phone = daemon
        .connected()
        .remove(device)
        .or_else(|| daemon.registry.list().ok()?.remove(device).map(|d| d.name))
        .unwrap_or_else(|| "your phone".into());
    let summary = match daemon.desktop.locked().await {
        true => format!("Received a file from {phone}"),
        false => {
            let name = path.file_name().unwrap_or_default().to_string_lossy();
            format!("Received {name} from {phone}")
        }
    };
    let actions = [OPEN, "Open", SHOW, "Show"];
    match notify::file_received(bus, &summary, &actions).await {
        Ok(id) => {
            daemon.files.cards.lock().unwrap().insert(id, path.into());
        }
        Err(error) => warn!("could not post the received-file notification: {error}"),
    }
}

/// Open opens the file the way the user picks (`Desktop::open_received`),
/// Show its folder in the default app.
async fn follow(daemon: Arc<Daemon>, bus: zbus::Connection) {
    let mut replies = match notify::replies(&bus).await {
        Ok(replies) => Box::pin(replies),
        Err(error) => return warn!("cannot follow received-file notifications: {error}"),
    };
    while let Some(reply) = replies.next().await {
        let (id, action) = match reply {
            notify::Reply::Action(id, action) => (id, action),
            notify::Reply::Closed(id, _) => {
                daemon.files.cards.lock().unwrap().remove(&id);
                continue;
            }
        };
        let Some(path) = daemon.files.cards.lock().unwrap().get(&id).cloned() else {
            continue;
        };
        let opened = match action.as_str() {
            OPEN => daemon.desktop.open_received(&path).await,
            SHOW => {
                let folder = path.parent().unwrap_or(&path);
                daemon.desktop.open_path(folder).await
            }
            _ => continue,
        };
        if let Err(error) = opened {
            warn!("could not open {} ({action}): {error:#}", path.display());
        }
    }
}

// ---------- The CLI ----------

/// What `omnilinkd send-file` and `send-screenshot` send.
pub enum What {
    File(PathBuf),
    Screenshot,
}

/// `omnilinkd send-file PATH` / `send-screenshot`: asks the running daemon
/// on `bus` to send to the connected device whose id starts with `prefix`
/// (or the only one), reports `progress(done, total)`, and waits for the
/// result. `stop` finishing cancels the transfer. Returns the device's name.
pub async fn request(
    bus: &zbus::Connection,
    what: What,
    prefix: Option<&str>,
    mut progress: impl FnMut(u64, u64),
    stop: impl Future<Output = ()>,
) -> Result<String> {
    let (id, name) = link::pick_device(bus, prefix).await?;
    let (dest, path, iface) = (Some(dbus::NAME), dbus::PATH, Some(dbus::INTERFACE));
    // Subscribed before asking, so no signal is missed.
    let rule = format!(
        "type='signal',interface='{}',path='{path}'",
        dbus::INTERFACE
    );
    let mut signals = zbus::MessageStream::for_match_rule(rule.as_str(), bus, None).await?;
    let reply = match what {
        What::File(file) => {
            let file = std::path::absolute(&file)?;
            let file = file.to_str().context("the path is not valid UTF-8")?;
            bus.call_method(dest, path, iface, "SendFile", &(id.as_str(), file))
                .await
        }
        What::Screenshot => {
            bus.call_method(dest, path, iface, "SendScreenshot", &id.as_str())
                .await
        }
    };
    let reply = reply.map_err(|error| refusal(error, &format!("could not send to {name}")))?;
    let transfer: String = reply.body().deserialize()?;
    tokio::pin!(stop);
    loop {
        let next = tokio::select! {
            next = timeout(Duration::from_secs(5), signals.next()) => next,
            () = &mut stop => {
                let cancelled = bus.call_method(dest, path, iface, "CancelTransfer", &transfer).await;
                match cancelled {
                    Ok(_) => bail!("cancelled"),
                    Err(error) => {
                        return Err(refusal(error, "could not cancel the transfer"))
                            .context("could not cancel the transfer");
                    }
                }
            }
        };
        let Ok(next) = next else {
            // Quiet for a while (the phone has not answered yet): is the
            // daemon still there? It ends every transfer within a minute.
            bus.call_method(dest, path, iface, "Devices", &())
                .await
                .context("the daemon went away")?;
            continue;
        };
        let message = next.context("lost the D-Bus connection")??;
        let body = message.body();
        match message.header().member().map(|m| m.as_str()) {
            Some("TransferProgress") => {
                let (t, _, done, total): (String, String, u64, u64) = body.deserialize()?;
                if t == transfer {
                    progress(done, total);
                }
            }
            Some("TransferEnded") => {
                let (t, _, ok, error): (String, String, bool, String) = body.deserialize()?;
                if t == transfer {
                    ensure!(ok, "{error}");
                    return Ok(name);
                }
            }
            _ => {}
        }
    }
}

/// A D-Bus error from the daemon: its `InvalidArgs` message says it all
/// ("cannot read …"); anything else gets `context`.
fn refusal(error: zbus::Error, context: &str) -> anyhow::Error {
    match error {
        zbus::Error::FDO(error) => match *error {
            zbus::fdo::Error::InvalidArgs(message) => anyhow::anyhow!(message),
            error => anyhow::Error::from(error).context(context.to_string()),
        },
        error => anyhow::Error::from(error).context(context.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn safe_names() {
        for (offered, safe) in [
            ("photo.jpg", "photo.jpg"),
            ("../../etc/passwd", "passwd"),
            ("..", "file"),
            ("", "file"),
            ("/", "file"),
            ("a\\b\\c.txt", "c.txt"),
            (".bashrc", "bashrc"),
            ("...  x", "x"),
            ("nul\0in\nname.txt", "nulinname.txt"),
            ("a..b.txt", "a..b.txt"),
            ("  spaced  ", "spaced"),
            ("x\u{202e}gpj.exe", "xgpj.exe"),
        ] {
            assert_eq!(safe_name(offered), safe, "{offered:?}");
        }
        let long = format!("{}.jpeg", "ü".repeat(300));
        let cut = safe_name(&long);
        assert!(cut.len() <= MAX_NAME && cut.ends_with(".jpeg"), "{cut}");
    }

    #[test]
    fn candidates() {
        assert_eq!(candidate("a.txt", 0), "a.txt");
        assert_eq!(candidate("a.txt", 2), "a (2).txt");
        assert_eq!(candidate("archive.tar.gz", 1), "archive.tar (1).gz");
        assert_eq!(candidate("README", 1), "README (1)");
    }

    #[test]
    fn user_dirs() {
        let home = Path::new("/home/u");
        let file = "# comment\nXDG_DESKTOP_DIR=\"$HOME/\"\nXDG_DOWNLOAD_DIRX=\"/no\"\n\
                    XDG_DOWNLOAD_DIR=\"$HOME/Downloads\"\nXDG_PICTURES_DIR=\"/data/pics\"\n";
        let get = |key| parse_user_dir(file, key, home);
        assert_eq!(
            get("XDG_DOWNLOAD_DIR"),
            Some(PathBuf::from("/home/u/Downloads"))
        );
        assert_eq!(get("XDG_PICTURES_DIR"), Some(PathBuf::from("/data/pics")));
        assert_eq!(get("XDG_DESKTOP_DIR"), Some(PathBuf::from("/home/u/")));
        assert_eq!(get("XDG_MUSIC_DIR"), None);
        assert_eq!(parse_user_dir("XDG_A=\"$HOMEx\"", "XDG_A", home), None);
        assert_eq!(parse_user_dir("XDG_A=\"rel\"", "XDG_A", home), None);
    }

    #[test]
    fn prepares_unique_partials_and_places_without_overwriting() {
        let dir = env::temp_dir().join(format!(
            "omnilink-test-{}",
            crate::identity::hex(&wire::random::<8>())
        ));
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("a.txt"), "old").unwrap();
        let (base, first) = prepare(&dir, "a.txt", 1).unwrap();
        assert_eq!(base, "a.txt");
        assert_eq!(first, dir.join(".a (1).txt.omnilink-partial"));
        // A second transfer of the same name gets the next one.
        let (_, second) = prepare(&dir, "../a.txt", 1).unwrap();
        assert_eq!(second, dir.join(".a (2).txt.omnilink-partial"));
        assert_eq!(
            prepare(&dir, "a.txt", u64::MAX / 2).unwrap_err(),
            "not enough space"
        );
        // The second finishes first and still takes its own name.
        fs::write(&second, "two").unwrap();
        assert_eq!(place(&second, &base).unwrap(), dir.join("a (2).txt"));
        fs::write(&first, "one").unwrap();
        assert_eq!(place(&first, &base).unwrap(), dir.join("a (1).txt"));
        assert_eq!(fs::read_to_string(dir.join("a.txt")).unwrap(), "old");
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 3);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn uuids() {
        let id = uuid();
        assert_eq!(id.len(), 36);
        assert_eq!(&id[14..15], "4");
        assert_ne!(id, uuid());
    }
}
