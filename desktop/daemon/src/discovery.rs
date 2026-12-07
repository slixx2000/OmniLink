use anyhow::Result;
use mdns_sd::{ServiceDaemon, ServiceInfo};

pub const SERVICE_TYPE: &str = "_omnilink._tcp.local.";

/// Advertises this device on the local network until the returned handle is
/// dropped. Only non-sensitive information is published, and being discovered
/// grants nothing: trust comes from pairing alone.
pub fn advertise(device_id: &str, name: &str, port: u16) -> Result<ServiceDaemon> {
    let mdns = ServiceDaemon::new()?;
    let version = olp::PROTOCOL_VERSION;
    let version = format!("{}.{}.{}", version.major, version.minor, version.patch);
    let properties = [("id", device_id), ("name", name), ("v", version.as_str())];
    let host = format!("omnilink-{}.local.", &device_id[..12]);
    let service =
        ServiceInfo::new(SERVICE_TYPE, name, &host, "", port, &properties[..])?.enable_addr_auto();
    mdns.register(service)?;
    Ok(mdns)
}
