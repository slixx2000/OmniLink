use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::{collections::BTreeMap, fs, path::PathBuf, sync::Mutex};

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
pub struct Device {
    pub name: String,
    /// Feature 3.8: the device may move the pointer and press keys here.
    /// Absent in files written before it existed.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub remote_input: bool,
    /// Feature 4.7: the device may start the desktop's AI agent with a
    /// prompt.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub agent_tasks: bool,
    /// Feature 7.7: the device may see what this computer's screens show.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub screen_view: bool,
    /// Feature 3.6: lock this computer when the device leaves.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub presence_lock: bool,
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

    /// Pairs a device, or renames one paired already (keeping its settings).
    pub fn trust(&self, device_id: &str, name: &str) -> Result<()> {
        let _guard = self.write_lock.lock().unwrap();
        let mut devices = self.list()?;
        devices.entry(device_id.into()).or_default().name = name.into();
        self.save(&devices)
    }

    fn device(&self, device_id: &str) -> Option<Device> {
        self.list().ok()?.remove(device_id)
    }

    /// The device's remote input setting; `None` when it is not paired.
    pub fn remote_input(&self, device_id: &str) -> Option<bool> {
        Some(self.device(device_id)?.remote_input)
    }

    /// The device's agent task setting; `None` when it is not paired.
    pub fn agent_tasks(&self, device_id: &str) -> Option<bool> {
        Some(self.device(device_id)?.agent_tasks)
    }

    /// Returns whether the device is paired (nothing changes if not).
    pub fn set_remote_input(&self, device_id: &str, on: bool) -> Result<bool> {
        self.update(device_id, |device| device.remote_input = on)
    }

    /// Returns whether the device is paired (nothing changes if not).
    pub fn set_agent_tasks(&self, device_id: &str, on: bool) -> Result<bool> {
        self.update(device_id, |device| device.agent_tasks = on)
    }

    /// The device's screen viewing setting; `None` when it is not paired.
    pub fn screen_view(&self, device_id: &str) -> Option<bool> {
        Some(self.device(device_id)?.screen_view)
    }

    /// Returns whether the device is paired (nothing changes if not).
    pub fn set_screen_view(&self, device_id: &str, on: bool) -> Result<bool> {
        self.update(device_id, |device| device.screen_view = on)
    }

    /// The device's presence lock setting; `None` when it is not paired.
    pub fn presence_lock(&self, device_id: &str) -> Option<bool> {
        Some(self.device(device_id)?.presence_lock)
    }

    /// Returns whether the device is paired (nothing changes if not).
    pub fn set_presence_lock(&self, device_id: &str, on: bool) -> Result<bool> {
        self.update(device_id, |device| device.presence_lock = on)
    }

    fn update(&self, device_id: &str, change: impl FnOnce(&mut Device)) -> Result<bool> {
        let _guard = self.write_lock.lock().unwrap();
        let mut devices = self.list()?;
        let Some(device) = devices.get_mut(device_id) else {
            return Ok(false);
        };
        change(device);
        self.save(&devices)?;
        Ok(true)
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
