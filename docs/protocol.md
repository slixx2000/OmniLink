# OmniLink Protocol (OLP)

This describes what is implemented. The schemas in `protocol/schemas/` are authoritative; where this document and a schema disagree, the schema wins.

## Schemas

- Proto3, package `olp.v1`. The package changes only with a breaking (major) protocol change.
- Rust code is generated at build time by `desktop/protocol/build.rs` (prost). Kotlin/Java code is generated at build time by the protobuf Gradle plugin in `android/app`. No generated code is committed.
- Adding a `.proto` file to `protocol/schemas/` is enough for both builds to pick it up.

## Envelope

Every message is carried in an `Envelope` (`common.proto`):

| Field | Meaning |
| --- | --- |
| `message_id` | Unique per message; used for duplicate detection |
| `request_id` | On a response or `Ack`, the `message_id` being answered; otherwise empty |
| `protocol_version` | Sender's `ProtocolVersion` |
| `message_type` | Fully-qualified proto name of the payload, e.g. `olp.v1.DeviceInfo` |
| `sender_id` | Device id of the sender |
| `timestamp` | Unix time in milliseconds |
| `payload` | The encoded message named by `message_type` |

`Ack` and `Error` refer to a message through the envelope's `request_id`.

## Versioning

`ProtocolVersion` is semantic: major for breaking changes, minor for backward-compatible capabilities, patch for corrections. The current version is `0.1.0`, defined as `PROTOCOL_VERSION` in `desktop/protocol/src/lib.rs` and `android/app/src/main/kotlin/dev/omnilink/net/Wire.kt`. Both must change together.

Compatibility rules for schema changes:

- Never reuse or renumber a field; add new fields with new numbers.
- A receiver ignores capability identifiers and message types it does not know rather than dropping the connection.

## Identity and trust

- Each device has one self-signed certificate (ECDSA P-256), created on first run. On Linux the key is a `0600` file in the data directory; on Android it lives in the AndroidKeyStore and cannot be exported.
- The **device id** is the lower-case hex SHA-256 of the DER certificate.
- TLS never decides trust. Both sides accept any certificate in the handshake (which still proves the peer holds its key) and then look the peer's device id up in their list of paired devices.
- An unpaired peer can do exactly one thing: send a `PairingRequest`. Anything else gets `Error{UNAUTHORIZED}` and the connection is closed.

## Discovery

The daemon advertises `_omnilink._tcp` over mDNS/DNS-SD with TXT records `id` (device id), `name` and `v` (protocol version). Discovery only locates a device; it grants nothing. When multicast is blocked, the user types the computer's address; the default port is 47821.

## Transport and framing

- TCP, TLS 1.3 only, both sides present their certificate. The phone connects; the daemon listens.
- Each message is a 4-byte big-endian length followed by an encoded `Envelope`. Frames over 1 MiB are rejected.
- A peer whose `protocol_version.major` differs gets `Error{UNSUPPORTED_VERSION}`.
- An unknown `message_type` inside a session gets `Error{UNSUPPORTED_MESSAGE}`; the connection stays open.

## Pairing

Pairing proves to both users that nobody sits between the two devices, using a short authentication string with a commitment:

1. Initiator → `PairingRequest{device, commitment}` where `commitment = SHA-256(nonce_i)` and `nonce_i` is 32 random bytes.
2. Responder → `PairingResponse{accepted, device, nonce_r}`. `accepted = false` means the responder is not in pairing mode.
3. Initiator → `PairingReveal{nonce_i}`. The responder checks it against the commitment.
4. Both compute the code and show it:
   `SHA-256("OLP-PAIR-1" || SHA-256(cert_i) || SHA-256(cert_r) || nonce_i || nonce_r)`, first four bytes as a big-endian unsigned integer, modulo 1,000,000, printed as six digits. The certificates are the ones seen in this TLS handshake.
5. Each user confirms or rejects; each side sends `PairingConfirm{confirmed}`. Both store the other's device id only if both confirmed.

Because the initiator commits before seeing the responder's nonce, an attacker relaying between the devices cannot search for values that make the two codes match; each attempt succeeds with probability one in a million and is visible to the users as a mismatch.

The daemon accepts pairing requests only while pairing mode is on: turned on over D-Bus (`SetPairing`), or from the start with `--pair`. Otherwise it answers `PairingResponse{accepted: false}`.

## Session

After pairing, or on any later connection between paired devices:

1. Client → `Hello{device}`; server → `Hello{device}`. Each side checks that `device.device_id` equals the fingerprint of the certificate from the handshake.
2. The client sends `Ping` every 10 seconds; the server answers `Pong`. The server drops a connection that is silent for 30 seconds. The client reconnects with backoff from 1 to 30 seconds.
3. After `Hello`, either side may send a message at any time, not only in answer to one. A client must therefore expect unsolicited messages between its request and the reply; replies carry the request's `message_id` in `request_id`, unsolicited messages have an empty `request_id`.

A device has at most one session with the daemon: a newer connection from the same device replaces the older one, which the daemon closes.

## Revocation

Removing a device from the paired list revokes it. The daemon checks the list on every message, so a live connection is cut within one ping interval: the revoked peer receives `Revoke`, and on later attempts `Error{UNAUTHORIZED}`. Unpairing through the daemon itself (D-Bus `Unpair`) sends `Revoke` at once. Either answer makes the peer delete its side of the pairing. A device that unpairs sends `Revoke` to the other if it can reach it.

## Battery

`olp.v1.BatteryStatus{percent, charging}` (`device.proto`) goes from the phone to the daemon, unsolicited (empty `request_id`): once right after `Hello`, then whenever `percent` or `charging` changes. The daemon never asks for it and does not answer it, except that a `percent` above 100 gets `Error{INVALID}`; the session stays open and the previous reading stands.

The daemon keeps only the latest reading per device, in memory, and forgets it when that device's session ends. Local clients read it over D-Bus (`Battery`, signal `BatteryChanged`).

## Interoperability test

Three checks keep the two implementations in step.

`protocol/testdata/envelope.bin` is the encoding of one fixed `Envelope` wrapping a `DeviceInfo`. The Rust test (`desktop/protocol/src/lib.rs`) and the Kotlin test (`android/app/src/test/kotlin/dev/omnilink/EnvelopeGoldenTest.kt`) each build that message, compare its bytes with the file, and decode the file back. A schema or version change on one side only makes a test fail.

The pairing code has a shared test vector asserted in `desktop/daemon/src/pairing.rs` and in `SliceTest.kt`.

`SliceTest.kt` runs the Kotlin client against the real `omnilinkd` binary over loopback TLS: pair, connect, reconnect after a daemon restart, and revoke from either side.

## Not yet defined

Capability negotiation beyond the version check, the file-transfer channel, and every feature message other than `BatteryStatus` (clipboard, notifications, and so on).
