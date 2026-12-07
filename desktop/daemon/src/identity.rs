use anyhow::{Context, Result};
use sha2::{Digest, Sha256};
use std::{fs, io::Write, os::unix::fs::OpenOptionsExt, path::Path};

/// This device's persistent cryptographic identity.
pub struct Identity {
    pub cert_der: Vec<u8>,
    /// PKCS#8 private key.
    pub key_der: Vec<u8>,
    /// Lower-case hex SHA-256 of `cert_der`.
    pub device_id: String,
}

/// The device id belonging to a certificate.
pub fn fingerprint(cert_der: &[u8]) -> String {
    hex(&Sha256::digest(cert_der))
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

impl Identity {
    /// Loads the identity from `dir`, creating it on first run.
    // ponytail: key is a 0600 file. Move it to the Secret Service (libsecret)
    // when the desktop UI lands and a keyring is guaranteed to be unlocked.
    pub fn load_or_create(dir: &Path) -> Result<Self> {
        let cert_path = dir.join("identity.cert.der");
        let key_path = dir.join("identity.key.der");
        if !key_path.exists() {
            fs::create_dir_all(dir)?;
            let generated = rcgen::generate_simple_self_signed(vec!["omnilink".to_string()])?;
            let mut key_file = fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(&key_path)?;
            key_file.write_all(&generated.signing_key.serialize_der())?;
            fs::write(&cert_path, generated.cert.der())?;
        }
        let cert_der = fs::read(&cert_path).context("reading identity certificate")?;
        let key_der = fs::read(&key_path).context("reading identity key")?;
        let device_id = fingerprint(&cert_der);
        Ok(Self {
            cert_der,
            key_der,
            device_id,
        })
    }
}
