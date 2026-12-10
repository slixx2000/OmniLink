use anyhow::Result;
use mdns_sd::{ServiceDaemon, ServiceInfo};

pub const SERVICE_TYPE: &str = "_omnilink._tcp.local.";

/// This device's advertisement on the local network, withdrawn when dropped.
/// Only non-sensitive information is published, and being discovered grants
/// nothing: trust comes from pairing alone.
pub struct Advertisement {
    mdns: ServiceDaemon,
    device_id: String,
    name: String,
    port: u16,
}

pub fn advertise(device_id: &str, name: &str, port: u16, pairing: bool) -> Result<Advertisement> {
    let advertisement = Advertisement {
        mdns: ServiceDaemon::new()?,
        device_id: device_id.to_string(),
        name: name.to_string(),
        port,
    };
    advertisement.set_pairing(pairing)?;
    Ok(advertisement)
}

impl Advertisement {
    /// Re-announces with `pairing=1` while pairing mode is on, so a phone can
    /// list this computer as ready. It says only that a pairing window is open;
    /// the codes are still compared on both screens.
    pub fn set_pairing(&self, pairing: bool) -> Result<()> {
        self.mdns
            .register(service(&self.device_id, &self.name, self.port, pairing)?)?;
        Ok(())
    }
}

fn service(device_id: &str, name: &str, port: u16, pairing: bool) -> Result<ServiceInfo> {
    let version = olp::PROTOCOL_VERSION;
    let version = format!("{}.{}.{}", version.major, version.minor, version.patch);
    let mut properties = vec![("id", device_id), ("name", name), ("v", version.as_str())];
    if pairing {
        properties.push(("pairing", "1"));
    }
    let host = format!("omnilink-{}.local.", &device_id[..12]);
    Ok(ServiceInfo::new(SERVICE_TYPE, name, &host, "", port, &properties[..])?.enable_addr_auto())
}
