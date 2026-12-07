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

The daemon accepts pairing requests only while pairing mode is on. Otherwise it answers `PairingResponse{accepted: false}`. Pairing mode is turned on over D-Bus (`SetPairing(true)`, which `omnilinkd pair` and the "Pair a phone (OmniLink)" launcher entry call) and then lasts until one device pairs successfully or 2 minutes pass, whichever comes first; a rejected or failed attempt does not end it. `SetPairing(false)` ends it early. With `--pair` (development) it is on from the start and stays on. A request already in progress when pairing mode ends runs to its end (at most 2 minutes).

On the desktop the user confirms the code in a desktop notification (`org.freedesktop.Notifications`, critical urgency, no expiry) titled "Pair with <name>?" with the code in the body and Accept and Reject buttons; closing it without choosing rejects. Local D-Bus clients get `PairingRequested` and may answer with `AnswerPairing` instead; whichever answer comes first counts and the notification is closed. The daemon keeps reading the connection while it waits for its user, so when the phone's `PairingConfirm{false}` arrives first, or the phone disconnects, the desktop prompt is withdrawn at once (the daemon still sends its own `PairingConfirm{false}` after a rejection). Every request then ends with a notification "Paired with <name>" or "Pairing with <name> was cancelled", and the D-Bus signal `PairingEnded(id, name, paired)`. Without a notification server pairing still works through D-Bus.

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

## Clipboard

Text only, opt-in per device, chosen on the phone (`clipboard.proto`). Both messages are unsolicited (empty `request_id`).

- **Enabling.** On every new session the daemon treats clipboard sync as off for that device until it receives `ClipboardSync{enabled: true}`; `ClipboardSync{enabled: false}` turns it off again. The phone sends `ClipboardSync` after every `Hello` and whenever its user changes the setting. The daemon never answers it.
- **Desktop → phone.** When the desktop clipboard changes, the daemon sends `ClipboardText` to every connected device that has sync on. It skips a change that is not plain text (it must be offered as `text/plain;charset=utf-8`, `text/plain`, `UTF8_STRING`, `STRING` or `TEXT`; images and offers that are only `text/html` or `text/uri-list` are ignored), files copied in a file manager (`x-special/gnome-copied-files`, `application/x-kde4-urilist` or `application/vnd.portal.files` offered), content a password manager marked as secret (`x-kde-passwordManagerHint`, used by KeePassXC, KDE apps and `wl-copy --sensitive`, or `org.nspasteboard.ConcealedType` offered), empty text, invalid UTF-8, and text over 256 KiB (262,144 bytes of UTF-8), which is dropped, not truncated. A device is not sent text equal to the last text exchanged with it in either direction.
- **Phone → desktop.** `ClipboardText` from a device with sync on replaces the desktop clipboard (as `text/plain;charset=utf-8`), and local D-Bus clients get `ClipboardReceived(id)`. From a device with sync off, or over 256 KiB, it gets `Error{INVALID}` (never `UNAUTHORIZED`, which would make the phone unpair) and the session stays open.
- **Echo.** Setting the clipboard from a phone makes the desktop clipboard change. That change is not sent back to the phone it came from, but it is forwarded to the other devices that have sync on, so text copied on one phone reaches all of them through the desktop.
- **Locked screen.** While the desktop's screen is locked the daemon neither sends nor applies clipboard text. Incoming text is dropped silently (no `Error`, so the phone learns nothing about the lock state and has nothing to retry), and changes made while locked are not sent later. The lock state is checked at the moment of sending or applying: `omarchy-shell lock isLocked` on Omarchy. If `omarchy-shell` is installed but does not answer, the screen counts as locked (Omarchy's lock does not set logind's flag). Where it is not installed, logind's `LockedHint` for the user's session (`loginctl show-session auto`) decides; if that does not answer either, the screen counts as locked.

Sync state and the last text exchanged are kept in memory only and forgotten when the device's session ends.

**On the phone.** The setting is stored per paired desktop and deleted on unpair. The phone sends `ClipboardSync` after every `Hello` (including `false`) and on every change. It applies `ClipboardText` only while its own setting for that desktop is on. It never watches its clipboard (Android 10+ forbids background reads); it sends only when the user asks: the notification's "Send clipboard" button or the "Send clipboard" quick settings tile (both open a transparent activity that reads the clipboard once it has window focus), or "Send to computer" in the share menu (which receives the text directly). It refuses to send text marked `android.content.extra.IS_SENSITIVE` (`ClipDescription.EXTRA_IS_SENSITIVE`), empty text, or text over 256 KiB, and logs any `Error` reply. Known gap: text sent while the desktop is locked is dropped silently, so the phone still reports it as sent.

## Links

`OpenUrl{url}` (`link.proto`) goes either way, unsolicited (empty `request_id`), only when a user asks: a share on the phone, `omnilinkd send-link` or D-Bus `SendLink` on the desktop.

- **Valid links.** An absolute `http://` or `https://` URL (scheme in any case) with a non-empty host, at most 8 KiB (8,192 bytes of UTF-8), with no whitespace or control characters (Unicode `White_Space` or `Cc`). Anything else is refused with `Error{INVALID}`, not truncated or repaired, and the session stays open. Requiring the scheme at the start means the desktop never hands `xdg-open` something it would read as an option (`-x`) or a local file (`file:`, a path).
- **Phone → desktop.** The daemon opens a valid link with `xdg-open` (the user's default browser; `omarchy-browser.desktop` on Omarchy) and local D-Bus clients get `LinkOpened(id)`, never the URL. While the screen is locked (the clipboard's lock check) it opens nothing and answers `Error{INVALID}` saying so. A failing `xdg-open` is also `Error{INVALID}`.
- **Desktop → phone.** D-Bus `SendLink(id, url)` validates the link the same way and sends `OpenUrl` to that device; an invalid link or a device that is not connected gets `InvalidArgs`. The phone never opens a link by itself: it posts a notification that opens it when tapped.

- **On the phone.** A received link becomes its own notification (channel "Links", default importance, auto-cancel) titled "Link from <desktop>"; tapping it opens the URL with `ACTION_VIEW` in the default browser. With notifications disabled the link is logged and dropped. The share menu's "Open on computer" sends the first valid http(s) URL found in the shared text (browsers share "Title https://…") to every connected paired desktop; trailing punctuation is trimmed, and a trailing `)` only when it is unbalanced.

There is no per-device opt-in, unlike the clipboard: pairing already authorizes the device, nothing is sent without a user acting, the phone opens a link only on a tap, and the desktop opens only http(s) links, so a paired device can at worst open a web page on an unlocked desktop. Nothing is stored.

## Interoperability test

Three checks keep the two implementations in step.

`protocol/testdata/envelope.bin` is the encoding of one fixed `Envelope` wrapping a `DeviceInfo`. The Rust test (`desktop/protocol/src/lib.rs`) and the Kotlin test (`android/app/src/test/kotlin/dev/omnilink/EnvelopeGoldenTest.kt`) each build that message, compare its bytes with the file, and decode the file back. A schema or version change on one side only makes a test fail.

The pairing code has a shared test vector asserted in `desktop/daemon/src/pairing.rs` and in `SliceTest.kt`.

`SliceTest.kt` runs the Kotlin client against the real `omnilinkd` binary over loopback TLS: pair, connect, reconnect after a daemon restart, revoke from either side, a battery report, clipboard text refused while sync is off, and invalid links refused. It never sends a valid link, because its daemon is the real binary and would run `xdg-open`. Its daemons run without a Wayland display so they never read the user's clipboard.

## Not yet defined

Capability negotiation beyond the version check, the file-transfer channel, and every feature message other than `BatteryStatus`, the clipboard messages and `OpenUrl` (notifications, and so on).
