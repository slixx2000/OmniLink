use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::{collections::BTreeMap, fs, path::PathBuf, sync::Mutex};

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Device {
    pub name: String,
}

/// Paired devices, keyed by device id (certificate fingerprint).
///
/// Every call reads the file, so `omnilinkd unpair` in another process takes
/// effect in the running daemon without any IPC.
// ponytail: one small JSON file, re-read per lookup and guarded only by an
// in-process lock. Move to SQLite when transfer history needs a database.
pub struct Registry {
    path: PathBuf,
    write_lock: Mutex<()>,
}

impl Registry {
    pub fn new(path: PathBuf) -> Self {
        Self {
            path,
            write_lock: Mutex::new(()),
        }
    }

    pub fn list(&self) -> Result<BTreeMap<String, Device>> {
        match fs::read(&self.path) {
            Ok(bytes) => Ok(serde_json::from_slice(&bytes)?),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(BTreeMap::new()),
            Err(e) => Err(e.into()),
        }
    }

    /// An unreadable registry trusts no one.
    pub fn is_trusted(&self, device_id: &str) -> bool {
        self.list()
            .is_ok_and(|devices| devices.contains_key(device_id))
    }

    pub fn trust(&self, device_id: &str, name: &str) -> Result<()> {
        let _guard = self.write_lock.lock().unwrap();
        let mut devices = self.list()?;
        devices.insert(device_id.into(), Device { name: name.into() });
        self.save(&devices)
    }

    /// Returns whether the device was paired.
    pub fn revoke(&self, device_id: &str) -> Result<bool> {
        let _guard = self.write_lock.lock().unwrap();
        let mut devices = self.list()?;
        let removed = devices.remove(device_id).is_some();
        self.save(&devices)?;
        Ok(removed)
    }

    fn save(&self, devices: &BTreeMap<String, Device>) -> Result<()> {
        // Write then rename so a crash cannot leave a truncated registry.
        let tmp = self.path.with_extension("tmp");
        fs::write(&tmp, serde_json::to_vec_pretty(devices)?)?;
        fs::rename(tmp, &self.path)?;
        Ok(())
    }
}
