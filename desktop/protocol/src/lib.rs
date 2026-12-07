//! OmniLink Protocol (OLP) messages.
//!
//! Generated at build time from `protocol/schemas/*.proto`, which are the
//! source of truth. Do not copy the generated code into the repository.

pub use prost::{Message, Name};

pub mod v1 {
    include!(concat!(env!("OUT_DIR"), "/olp.v1.rs"));
}

/// The protocol version this build speaks. Keep in step with
/// `PROTOCOL_VERSION` in the Android app; the golden test fails if they drift.
pub const PROTOCOL_VERSION: v1::ProtocolVersion = v1::ProtocolVersion {
    major: 0,
    minor: 1,
    patch: 0,
};

#[cfg(test)]
mod tests {
    use super::*;
    use std::{env, fs, path::Path};

    /// Must build exactly the same message as `EnvelopeGoldenTest.kt`.
    fn fixed_envelope() -> v1::Envelope {
        let device = v1::DeviceInfo {
            device_id: "device-a".into(),
            name: "Test Phone".into(),
            r#type: v1::DeviceType::Phone as i32,
            protocol_version: Some(PROTOCOL_VERSION),
            capabilities: vec!["transfer".into(), "clipboard".into()],
        };
        v1::Envelope {
            message_id: "msg-1".into(),
            request_id: "req-1".into(),
            protocol_version: Some(PROTOCOL_VERSION),
            message_type: "olp.v1.DeviceInfo".into(),
            sender_id: "device-a".into(),
            timestamp: 1_700_000_000_000,
            payload: device.encode_to_vec(),
        }
    }

    /// Rust and Kotlin must agree byte for byte on the wire format.
    /// Regenerate after an intended schema change with
    /// `OLP_UPDATE_GOLDEN=1 cargo test -p olp`, then re-run the Android tests.
    #[test]
    fn envelope_matches_golden() {
        let path =
            Path::new(env!("CARGO_MANIFEST_DIR")).join("../../protocol/testdata/envelope.bin");
        let encoded = fixed_envelope().encode_to_vec();
        if env::var_os("OLP_UPDATE_GOLDEN").is_some() {
            fs::write(&path, &encoded).unwrap();
        }
        let golden = fs::read(&path).unwrap();
        assert_eq!(encoded, golden, "encoding differs from golden file");

        let decoded = v1::Envelope::decode(golden.as_slice()).unwrap();
        assert_eq!(decoded, fixed_envelope());
        let device = v1::DeviceInfo::decode(decoded.payload.as_slice()).unwrap();
        assert_eq!(device.r#type(), v1::DeviceType::Phone);
    }
}
