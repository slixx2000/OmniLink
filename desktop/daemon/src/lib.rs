//! OmniLink daemon library: identity, transport, pairing and sessions.
//!
//! Trust model: every device has a self-signed certificate and its device id
//! is the SHA-256 fingerprint of that certificate. TLS 1.3 with mutual
//! certificates encrypts every connection; TLS itself accepts any certificate
//! and the application decides what the peer may do by looking its
//! fingerprint up in the registry of paired devices.

pub mod agents;
pub mod alerts;
pub mod battery;
pub mod capture;
pub mod client;
pub mod clipboard;
pub mod computer;
pub mod dbus;
pub mod discovery;
pub mod files;
pub mod find;
pub mod gestures;
pub mod herdr;
pub mod identity;
pub mod input;
pub mod link;
pub mod media;
pub mod notifications;
pub mod notify;
pub mod pairing;
pub mod photo_theme;
pub mod photos;
pub mod presence;
pub mod registry;
pub mod screens;
pub mod server;
pub mod sms;
pub mod status;
pub mod tasks;
pub mod theme;
pub mod tls;
pub mod wallpaper;
pub mod wire;
pub mod workspaces;

use olp::v1;

/// Default TCP port. Discovery advertises the real one; this is what a user
/// types for a manual connection.
pub const DEFAULT_PORT: u16 = 47821;

pub fn device_info(id: &str, name: &str) -> v1::DeviceInfo {
    v1::DeviceInfo {
        device_id: id.into(),
        name: name.into(),
        r#type: v1::DeviceType::Desktop as i32,
        protocol_version: Some(olp::PROTOCOL_VERSION),
        capabilities: vec![],
    }
}
