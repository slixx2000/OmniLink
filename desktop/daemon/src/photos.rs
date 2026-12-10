//! Feature 5.5: browsing the phone's photos from the desktop. D-Bus `Photos`
//! asks the phone for a page (`PhotoListRequest`, answered by `PhotoList`)
//! and writes the thumbnails under `$XDG_RUNTIME_DIR/omnilink/photos`, so
//! they live in memory and go at logout; `FetchPhoto` asks for one photo,
//! which the phone then sends as a file transfer marked as a photo
//! (`files`, into `Desktop::photo_dir`). The phone decides, per computer,
//! whether it may browse.

use crate::{server::Daemon, wire};
use anyhow::{Result, ensure};
use olp::v1;
use std::{path::PathBuf, time::Duration};

/// Thumbnails take the phone a moment.
const WAIT: Duration = Duration::from_secs(20);
/// The most asked for at once; the phone may send fewer.
pub const MAX_PAGE: u32 = 60;

/// One photo as D-Bus `Photos` lists it.
pub type Listed = (i64, String, i64, u64, String);

/// A page of `device`'s photos older than `before` (0: the newest), as (id,
/// name, taken ms, size, thumbnail path or "").
pub async fn list(daemon: &Daemon, device: &str, before: i64, limit: u32) -> Result<Vec<Listed>> {
    let request = v1::PhotoListRequest {
        before_id: before,
        limit: limit.clamp(1, MAX_PAGE),
    };
    let envelope = wire::pack(&daemon.identity.device_id, "", &request);
    let answer = daemon.request(device, envelope, WAIT).await?;
    let page: v1::PhotoList = wire::unpack(&answer)?;

    let dir = thumbnail_dir(daemon, device);
    let mut listed = Vec::with_capacity(page.photos.len());
    for photo in page.photos {
        let mut path = String::new();
        if let Some(dir) = &dir
            && !photo.thumbnail.is_empty()
        {
            // Named by id only: the phone's names are not trusted as paths.
            let file = dir.join(format!("{}.jpg", photo.id));
            if std::fs::create_dir_all(dir).is_ok()
                && std::fs::write(&file, &photo.thumbnail).is_ok()
            {
                path = file.to_string_lossy().into_owned();
            }
        }
        listed.push((photo.id, photo.name, photo.taken_ms, photo.size, path));
    }
    Ok(listed)
}

/// Asks `device` to send photo `id`; it arrives as a file transfer.
pub async fn fetch(daemon: &Daemon, device: &str, id: i64) -> Result<()> {
    ensure!(id > 0, "no such photo");
    daemon.send_to(device, &v1::PhotoRequest { id }).await
}

/// `$XDG_RUNTIME_DIR/omnilink/photos/<first 8 of the device id>`, next to
/// the notification icons; none where those have no place either.
fn thumbnail_dir(daemon: &Daemon, device: &str) -> Option<PathBuf> {
    let icons = daemon.desktop.icon_dir()?;
    Some(
        icons
            .with_file_name("photos")
            .join(&device[..device.len().min(8)]),
    )
}
