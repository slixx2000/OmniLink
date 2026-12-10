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
- The **device id** is the lower-case hex SHA-256 of the DER certificate. On the desktop, local D-Bus clients read it and the computer's name as the read-only properties `Id` and `Name`.
- TLS never decides trust. Both sides accept any certificate in the handshake (which still proves the peer holds its key) and then look the peer's device id up in their list of paired devices.
- An unpaired peer can do exactly one thing: send a `PairingRequest`. Anything else gets `Error{UNAUTHORIZED}` and the connection is closed.

## Discovery

The daemon advertises `_omnilink._tcp` over mDNS/DNS-SD with TXT records `id` (device id), `name`, `v` (protocol version) and, while its pairing mode is on, `pairing=1` (re-announced when the mode turns on or off, so a phone can list the computer as ready to pair; it says only that a pairing window is open, and the codes are still compared). Discovery only locates a device; it grants nothing. When multicast is blocked, the user types the computer's address; the default port is 47821.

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

**Pairing by QR code.** For networks that block mDNS, `omnilinkd pair` (through `qrencode`, when installed) and the desktop app's pairing page show a QR code holding `omnilink://pair?id=<device id>&port=<port>&hosts=<IPv4>,<IPv4>`. Nothing in it is secret: it says only where the computer is and which certificate it holds. The phone reads it with its own scanner or, through an `omnilink://pair` link, from the camera app; a link asks the user to tap Connect first, since any web page could open one. It tries the hosts in order (3 s each when there are several), and refuses to go on if the certificate it meets is not `id`. Pairing then runs exactly as above, codes included; the QR code replaces discovery, not the comparison. No message changes.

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

The daemon posts a desktop notification when a phone that is not charging reports 15% or less (feature 3.9), and not again until it has reported charging or more than 20%; a reconnect does not repeat it.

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

## Phone notifications

Features 3.1 and 3.2 (`notifications.proto`), all unsolicited (empty `request_id`) except `NotificationReplied`. The phone has the setting, per paired desktop and off by default, with its own per-app exclusions; it sends `PhoneNotification` and `NotificationDismissed` only while that is on. The daemon has no switch of its own and keeps nothing on disk.

- **Posting.** `PhoneNotification` becomes a desktop notification (`org.freedesktop.Notifications`): app name "<app_name> · <phone name>" (`app_id` when `app_name` is empty; the phone name is the one from `Hello`), summary `title` (the app name when empty), body `text` escaped as body markup (`&`, `<`, `>`), normal urgency, the server's default expiry, no `desktop-entry` hint and no default action. Each action becomes a button with action key `a<index>` (the phone's `NotificationAction.index`); actions with an empty title are skipped. `icon_png` is written to `$XDG_RUNTIME_DIR/omnilink/icons/<sha256>.png` and passed in the `image-path` hint. A `key` the daemon already has a notification for replaces it (`replaces_id`).
- **Limits.** Title and text are cut to 4 KiB (4,096 bytes of UTF-8) and the app name and action titles to 256 bytes, on a character boundary and ending in "…"; buttons after the third are left out; an icon over 64 KiB, or one that does not start with the PNG signature, is left out and the notification posted without it. These are cut rather than refused because the notification is still worth showing. A missing `key`, or one over 1 KiB, gets `Error{INVALID}` and the session stays open, as does a notification the desktop cannot post (no notification server). A device sending more than 20 notifications in one second has the rest of that second dropped, with a warning in the daemon's log.
- **Locked screen.** While the screen is locked (the clipboard's lock check) the notification is posted without its content: summary "<app_name>: new notification", no body, no actions. It is not reposted with its content after unlocking; a later update of the same key, made while unlocked, replaces it with the real one. Dismissing such a card on the desktop does not dismiss the notification on the phone.
- **Desktop → phone.** When the user dismisses one of these notifications (`NotificationClosed` reason 2), the daemon sends `NotificationDismissed{key}`. Expiry (reason 1), the daemon closing it (reason 3) and other reasons send nothing. A reason 2 that comes less than a second after the notification was posted or replaced is not passed on: that is the server taking it straight off, not the user (Omarchy's Do Not Disturb files a notification in its history and reports it as dismissed within milliseconds). Pressing a button (`ActionInvoked` with `a<index>`) sends `NotificationActionInvoked{key, index}`; the server's close that follows an action is not a dismissal.
- **Replying.** A notification that takes typed text comes with `reply`, apart from `actions`, so an older daemon shows no button that could not work. The daemon makes it the first button (action key `r<index>`) if the desktop can ask for text: `omarchy-menu-input` (Omarchy's notifications have no inline reply), else `zenity`. Pressing it asks "Reply to <title>"; cancelling sends nothing. The text goes out as `NotificationReply{key, index, text}`, at most 4,096 UTF-16 code units. The phone answers `NotificationReplied` once the app has it, or `Error`. On an Error, a lost connection or no answer within 10 seconds the daemon posts "Reply to <title> may not have been sent" with the reason and, unless the screen is locked, the text. It never retries: a message sent twice is worse than one the user sends again.
- **Phone → desktop.** `NotificationDismissed{key}` closes the desktop notification (`CloseNotification`). An unknown key is ignored; an empty one gets `Error{INVALID}`. Omarchy keeps a closed notification on screen, without its buttons, until it would have expired anyway (8 seconds for normal urgency); the daemon does not force it off, because Omarchy can only dismiss cards by summary text, which could hit unrelated ones.
- **Session end.** When the device's session ends (or it is unpaired) the daemon closes all its notifications and forgets them: their buttons and dismissals could no longer reach the phone. A newer connection replacing the session keeps them.
- **Do Not Disturb** is the desktop's to decide: the daemon posts the same way, and on Omarchy the notifications go to its history without showing. A text Omarchy reads as a verification code shows through Do Not Disturb, as its own rule says.

Local D-Bus clients get nothing about phone notifications.

On the phone (`Notifications.kt`, the listener `NotificationRelay`):

- **Opt-in.** A "Phone notifications" switch per paired desktop, off by default, stored with the pairing and removed on unpair, plus notification access granted in Android's settings. One list of excluded apps applies to every desktop. With the switch off the phone sends that desktop nothing and ignores its `NotificationDismissed` and `NotificationActionInvoked`. Nothing already showing is sent, neither at connect nor when the switch is turned on.
- **What is sent.** Calls (category `call`, incoming or ongoing, ringing or VoIP: feature 5.3, so the desktop shows the dialer's Answer and Decline), and clearable notifications that are not ongoing, foreground-service, group summaries, media-style or `VISIBILITY_SECRET`, not OmniLink's own, not Android's low battery warning (System UI's channel `BAT`, or `LOWBAT` on Samsung phones; the daemon shows its own), not from an excluded app, not one the user has just answered (a MessagingStyle notification whose last message has no sender, or without MessagingStyle one with a remote input history: apps post these after a reply), and with a title or text. Title: `EXTRA_TITLE`, else the conversation title; text: a MessagingStyle notification's last message, else `EXTRA_BIG_TEXT`, else `EXTRA_TEXT`, each cut to 4,096 characters. Actions: those with a title and no `RemoteInput`, at most three, with their index in `Notification.actions`; the first with a title and a free-form `RemoteInput` goes in `reply`. Icon: the app's launcher icon as a 96 px PNG, left out if over 64 KiB. An identical update of a key within a second is dropped. A sent notification that is updated into one that no longer qualifies is dismissed on the desktops that got it.
- **Removal.** When a notification goes away on the phone, `NotificationDismissed` goes to the desktops it was sent to.
- **From the desktop.** A desktop may act only on keys it was sent, and on action indexes it was sent; anything else is ignored without an error. `NotificationDismissed` cancels the notification; `NotificationActionInvoked` sends that action's `PendingIntent`. On Android 14 and later an action that opens an activity may be blocked from the background; broadcast actions such as "Mark as read" are not. `NotificationReply` fills the action's free-form `RemoteInput` and sends its `PendingIntent`, as if typed in the notification shade; unlike the other two, one that cannot be obeyed (notification gone, not sent to this desktop, setting off, text blank or too long) gets `Error{INVALID}`, so the user hears of it.

## File transfer

Features 2.3 and 2.4 (`files.proto`), both directions between paired devices. Control messages travel on the session; file contents never do. They go over a separate data connection that the phone opens whichever way the file goes, since the phone is always the TLS client.

**Flow.**

1. The sender sends `FileOffer{transfer_id, name, size, sha256, mime_type, photo}` on the session (unsolicited). `photo` is set by the phone on a photo its camera just took (feature 5.4) and only changes where the desktop saves it. `transfer_id` is random text chosen by the sender (a UUID), at most 128 bytes without control characters; transfer ids are only unique per device. `sha256` is the SHA-256 of the whole file, 32 bytes.
2. The receiver answers `FileResponse{transfer_id, accepted, offset, reason}` with `request_id` = the offer's `message_id`. `accepted = false` ends the transfer, with `reason` for the user.
3. The phone opens a new mutually authenticated TLS connection to the daemon's usual port. Its first frame is an `Envelope` carrying `TransferOpen{transfer_id, offset}` in place of `Hello` or `PairingRequest`. The daemon serves it only if the certificate belongs to a paired device, and only for an accepted transfer with that device that is not running or finished, at exactly the accepted offset. Anything else is closed at once without a reply (the other end may be expecting raw bytes, so not even an `Error`).
4. After `TransferOpen` the connection carries raw bytes, no framing: exactly `size - offset` bytes of the file from `offset`, written by the sender (the phone for phone → desktop, the daemon for desktop → phone), then the writer closes the connection. The daemon reads or writes in chunks of 256 KiB, never holding the file in memory. A data connection silent for 30 seconds counts as broken.
5. The receiver checks the length and SHA-256 of the whole file and sends `FileDone{transfer_id, ok, error}` on the session. Only then is the file moved into place.

Either side may send `FileCancel{transfer_id}` at any time before `FileDone`; the receiver then deletes its partial file and the data connection is closed. Timers on the daemon: an accepted transfer whose data connection has not opened within 60 seconds expires as if cancelled (the daemon sends `FileCancel`); so does an offer of the daemon's that the phone has not answered within 60 seconds, and a sent file whose `FileDone` has not come 60 seconds after the last byte (that one without a `FileCancel`). The daemon sends no TLS session tickets, on any connection: nothing is resumed, and an unread ticket would make a phone that writes and then closes send a TCP reset, which can discard its last bytes before the daemon reads them.

**Answers to bad or late control messages.** A `FileOffer` without a valid id or with a `sha256` that is not 32 bytes, a `FileOffer` reusing an id for a different file, a `FileResponse` for a transfer that is not an offer of the daemon's awaiting an answer (or with an offset past the end), a `FileDone` for an unknown transfer or for one the daemon is receiving, and a `FileCancel` for a transfer the daemon never knew get `Error{INVALID}`; the session stays open. A `FileCancel` or `FileDone` for a transfer that has already ended is ignored (it crossed the end). A repeated `FileOffer` of a transfer that ended is answered with its `FileDone` again, so a phone that lost the session before the result learns it. An `Error` answering one of the daemon's offers (by `request_id`) ends that transfer: `UNSUPPORTED_MESSAGE` means the phone has no file transfer, and `omnilinkd send-file` says so. The daemon never answers an `Error`.

**Phone → desktop.**

- **Accepted automatically** from every paired device: pairing already authorizes it, and nothing is opened or run, only saved. Refused only with `reason` "not enough space" when the free space on the download folder's file system, minus 100 MiB, is less than the file, or when the folder cannot be written.
- **Where.** The download folder: `$XDG_DOWNLOAD_DIR` if set (an absolute path), else `XDG_DOWNLOAD_DIR` from `${XDG_CONFIG_HOME:-~/.config}/user-dirs.dirs`, else `~/Downloads`; created if missing. An offer with `photo` goes to `OmniLink` in the pictures folder instead (`XDG_PICTURES_DIR` the same way, else `~/Pictures`).
- **Name.** The offered name's last path component (after `/` or `\`), without control characters (NUL among them), surrounding spaces or leading dots, cut to 200 bytes keeping a short extension; "file" if nothing is left. A name already taken, by a file or another transfer's partial file, gets " (1)", " (2)" and so on before the extension. Nothing is ever overwritten: the final step is a hard link that fails on an existing name (then the next name is tried), or a rename where the file system has no hard links.
- **Partial file.** Accepting creates `.<name>.omnilink-partial`, empty, in the same folder. The bytes go there and are hashed as they arrive; after the last byte the file is synced, the SHA-256 compared, and only on a match linked into place. A mismatch deletes it and answers `FileDone{ok: false, error: "checksum mismatch"}`; a write error (`"disk full"`) likewise.
- **Resume.** A data connection that breaks keeps the partial file for 10 minutes. The phone resumes by sending the same `FileOffer` again (same `transfer_id`, size and SHA-256), on any session: the daemon answers `FileResponse{accepted: true, offset}` with the partial file's length, then expects `TransferOpen` at that offset; the part already there counts toward the checksum. A repeated offer while the old data connection still looks open here stops that connection first and answers the same way. After 10 minutes without a resume the partial file is deleted and the phone gets `FileCancel`. Resuming works only while the daemon keeps running: a partial file left by a daemon restart stays as a hidden file in the download folder.
- **Notification.** "Received <name> from <phone>", with "Open" (the file, through `xdg-open`) and "Show" (its folder). While the screen is locked the file is still accepted and saved, but the notification reads "Received a file from <phone>", leaving out the name, as with phone notifications; the buttons stay, because they act only on this desktop, after unlocking.

**Desktop → phone.** D-Bus `SendFile(id, path)` (an absolute path to a readable regular file, a connected device; otherwise `InvalidArgs`) returns the transfer id at once; the daemon hashes the file, offers it (empty `mime_type`), and streams it after `TransferOpen`. `SendScreenshot(id)` sends the newest visible file in the screenshot folder: `$OMASNAP_SCREENSHOT_DIR`, else `$OMARCHY_SCREENSHOT_DIR` (both as Omarchy's screenshot command reads them), else `Screenshots` in the XDG pictures folder (from `user-dirs.dirs`, else `~/Pictures`), where omasnap saves by default. The daemon does not resume a send: a broken data connection ends the transfer (`FileCancel` to the phone), and the user sends again. It first waits 2 seconds for a `FileCancel` or `FileDone` that explains the break, as a phone that cancels or cannot save the file closes the connection before saying so. `CancelTransfer(transfer_id)` cancels either direction and tells the phone.

**Progress.** Both directions emit the D-Bus signals `TransferProgress(transfer_id, id, done, total)`, about four a second per transfer plus once at the start and at the end, and `TransferEnded(transfer_id, id, ok, error)`. For a send, `done` counts bytes written to the connection, so it can reach `total` before the phone has read them all; the transfer is done at the phone's `FileDone`. Unpairing a device over D-Bus ends its transfers at once; unpairing it with `omnilinkd unpair` in another process ends a running one within a quarter of a second while bytes are moving, and the others when their timers run out.

**On the phone** (`net/Transfers.kt`, `Files.kt`).

- **Sending.** From the share sheet ("Send to computer", files of any type; it sends to every connected computer), the Home quick action and the Files plugin page (both pick with the system file picker; Home sends to the computer chosen there). The phone opens a fresh data connection for each attempt, checks the certificate is the paired desktop's, sends `TransferOpen`, then the bytes. It matches `FileResponse` and `FileDone` by `transfer_id`, waits up to 120 seconds for each, offers the same transfer again after a dropped connection (up to 3 attempts, resuming at the daemon's offset) and sends `FileCancel` when it gives up after an offer.
- **Receiving.** Accepted automatically from paired desktops, refused with a reason when storage is short. An offer needs a `transfer_id` of 1 to 64 characters and a 32-byte `sha256`; otherwise, and for file messages about an unknown transfer, `Error{INVALID}`. The file is written straight into a pending MediaStore Downloads entry under `Download/OmniLink` (MediaStore picks a free name; leftovers expire on their own) and published only after the SHA-256 matches. A mismatch or storage failure deletes it and answers `FileDone{ok: false}`; a short connection keeps it for a resume, which works only while the app's process lives. Names are cleaned like the daemon's: last path component, no control characters or leading dots, at most 200 bytes keeping the extension, "file" if empty.
- **Notifications.** Progress with Cancel in both directions (`FileCancel`), at most twice a second; "Received <name> from <computer>" opens the file, with a preview for images.
- **Limit.** A daemon refusing a data connection closes it without a reply, which the phone cannot tell apart from an interrupted transfer.

## Media control

Feature 3.3 (`media.proto`): the phone controls the desktop's media player. Opt-in per device, chosen on the phone; all messages are unsolicited (empty `request_id`).

- **Enabling.** Control is off for every new session until the daemon receives `MediaControl{enabled: true}`, which it answers by sending the current `MediaState` at once (also when control was already on, so the phone's resend after every `Hello` always gets a state). `MediaControl{enabled: false}` turns it off. It is off again when the session ends or the device is unpaired.
- **State.** The daemon follows every MPRIS player on the session bus (`org.mpris.MediaPlayer2.*`, re-reading a player's properties on each of its `PropertiesChanged`, 2 s timeout per read; a player that does not answer is left out until it next reports a change). The current player is the one playing that started most recently; else the one whose playback started or stopped most recently; players that have not played since the daemon started rank below those, by bus name. `player` is the MPRIS `Identity` (the bus-name suffix when empty), `artist` is `xesam:artist` joined with ", ", `playing` means `PlaybackStatus` is `Playing`, and with `CanControl` false every `can_*` is false. `active` is false only when there is no player at all. Whenever the current state changes it goes to every device with control on, never the same state twice in a row to one device.
- **Commands.** `MediaCommand` with control off, or with `MEDIA_ACTION_UNSPECIFIED`, gets `Error{INVALID}` and the session stays open. Otherwise the daemon calls `PlayPause`, `Play`, `Pause`, `Next` or `Previous` on the current player (2 s timeout, in the background) if it can (`CanPlay`/`CanPause` for play-pause by its current state, the matching `Can*` for the others). No player, a capability it lacks or a failing call is ignored without an error. The lock screen is not consulted: media keys work on a locked desktop too.

Nothing is stored and local D-Bus clients get nothing about media.

**On the phone** (`Media.kt`). A "Media control" switch per paired desktop, off by default, stored with the pairing and removed on unpair; the phone sends `MediaControl` after every `Hello` (including `false`) and on every change, and ignores `MediaState` while its switch is off. While a desktop reports an active player, the phone shows a media notification (channel "Media", low importance, visible on the lock screen) backed by a framework `MediaSession` with the title, artist, album and playing state, so the system's media controls appear in the shade and on the lock screen; it plays nothing and never takes audio focus. Previous, play/pause and next are offered only as the `can_*` flags allow, and play/pause sends `PLAY` or `PAUSE` by the current state (never `PLAY_PAUSE`). The notification and session go away when the player becomes inactive, the switch is turned off, the session ends or the desktop is unpaired. The Media control plugin page shows the same controls.

## Pausing media during calls

Feature 3.7: `CallState{in_call}` (`media.proto`) from the phone, unsolicited. The phone has the setting ("Pause media during calls", per paired desktop, off by default, stored with the pairing) and sends `CallState` only while it is on: once after every `Hello`, then on each change. When the user turns it off right after sending `true`, the phone sends one `CallState{false}` first so the desktop resumes. The phone counts as in a call while Android's audio mode is `MODE_RINGTONE`, `MODE_IN_CALL`, `MODE_IN_COMMUNICATION` or `MODE_CALL_SCREENING` (`AudioManager.addOnModeChangedListener`, Android 12 and later; on 10 and 11 the switch is disabled), so cellular and VoIP calls both count, no phone permission is needed and nothing about the call is sent.

The daemon has no switch of its own, and media control (3.3) need not be on. Only a change acts: when a device's `in_call` turns true it calls `Pause` on every player that is `Playing` and `CanPause` and remembers them (bus name and owner) for that device; when it turns false it calls `Play` on each remembered player that still exists under the same owner and is still `Paused`, so a player the user stopped, resumed or restarted meanwhile is left alone. Each device has its own list. When the device's session ends or it is unpaired, its call and list are forgotten without resuming; a newer connection replacing the session keeps them, and the phone's `CallState` after `Hello` settles it. A call that ends before a player has reported `Paused` does not resume it.

## Find my phone

Feature 3.4 (`find.proto`): `RingPhone{ring}` from the desktop, unsolicited, only when a user asks: D-Bus `Ring(id)` / `StopRinging(id)` (InvalidArgs when the device is not connected), `omnilinkd ring [--stop] [ID]`, the desktop app's phone page or the bar popup. The phone never sends it; if it does, it gets `Error{UNSUPPORTED_MESSAGE}` like any other message the daemon does not take, and the session stays open. Nothing is stored and there is no ringing state on D-Bus (the phone reports none).

**On the phone** (`Find.kt`). `ring: true` plays the default alarm sound (else the ringtone, else the notification sound, else vibration only) looping with alarm usage, so it sounds in silent mode and through Do Not Disturb when that lets alarms through; the alarm volume goes to maximum and back to the user's level afterwards; it takes transient audio focus and vibrates (0.8 s on, 0.6 s off). A high-importance notification "Ringing from <computer>" on the "Find my phone" channel, shown on the lock screen, stops it when tapped, swiped away or by its Stop button. It also stops after two minutes, on `ring: false` from the computer that started it, and when that computer is unpaired. A `ring: true` while it already rings changes nothing, from any computer. No full-screen intent: since Android 14 it is reserved for calling and alarm-clock apps, and the sound is what finds the phone.

There is no opt-in: pairing already authorizes the computer, ringing exposes nothing, and the phone stops it with one tap.

## Remote input

Feature 3.8 (`input.proto`): a remote touchpad and presentation remote. The phone moves the desktop's pointer and presses four keys, so the desktop authorizes it: a per-phone setting "Allow remote input", off by default, stored with the pairing (`remote_input` in the registry), set over D-Bus (`RemoteInput(id) -> b`, `SetRemoteInput(id, on)`, InvalidArgs for a device that is not paired), on the desktop app's phone page, and listed by `omnilinkd status`. The phone has no switch of its own.

- **State.** `RemoteInputState{allowed, reason}` goes to the phone right after every `Hello`, before anything else, and whenever it changes. Reasons, checked in this order: `off` (setting off), `locked` (the screen is locked; re-checked every 2 s while a phone with the setting on is connected), `unsupported` (the desktop cannot inject input).
- **Input.** `RemoteInput` (motion, button, scroll or presentation key) is applied only if the last state sent said allowed; otherwise it gets `Error{INVALID}`, at most once a second per device (further refusals in that second are silent). A missing event, an unspecified button or key, or a non-finite number also gets `Error{INVALID}`. A held button is released when the session ends or is replaced, when the device is unpaired, and when input stops being allowed.
- **Injection** uses the Wayland virtual pointer (`zwlr_virtual_pointer_manager_v1`: relative motion, buttons, scroll as continuous axis values, positive down/right) and virtual keyboard (`zwp_virtual_keyboard_manager_v1`, with a small XKB keymap: next = Right, previous = Left, start = F5, end = Escape) protocols, from a Wayland client on its own thread: no `/dev/uinput`, no root. Hyprland, Sway and other wlroots compositors have them; GNOME and KDE do not, so there the state is `unsupported`.
- **Indicator.** A phone is "controlling" from its first input until 10 s after its last, or until its session ends. Local clients learn it from the D-Bus signal `RemoteInputActive(id, active)` and `Controlling(id) -> b` (and `controlling` in `omnilinkd status`): the Omarchy bar widget draws the phone's mark and battery in the bar's active colour, with the tooltip "<phone> is controlling this computer", and the desktop app says so on the phone's page. Since a notification can be held back by Do Not Disturb, it is only the fallback for desktops without the bar widget: "<phone> is controlling this computer" (low urgency, no sound, no expiry), withdrawn when control ends.

**On the phone** (`RemoteInput.kt`, `RemoteScreens.kt`). The Remote input plugin shows each computer's state and opens a touchpad or a presentation screen; both keep the screen on and send nothing unless the computer said allowed. Touchpad: one finger moves the pointer (relative, accelerated), tap = left click, two-finger tap = right click, two-finger drag = scroll, double-tap-and-hold then move = drag, plus left and right buttons; motion and scroll are summed and sent every 16 ms, clicks at once. Presentation: next, previous, start and end buttons; while it is in front and allowed, volume down = next and volume up = previous.

## AI agent usage

Feature 4.6 (`agents.proto`): the desktop's AI agent limits and balances on the phone. Opt-in per desktop, chosen on the phone ("AI agents"), like media control: the phone sends `AgentUsageSync{enabled}` after every Hello and on change; the desktop sends nothing before `enabled: true` on the current session.

- **Source.** The desktop reads Omarchy's agent usage records, `${XDG_STATE_HOME:-~/.local/state}/omarchy/agents/usage/<id>.json`, which the Omarchy shell refreshes itself (`omarchy-agent-usage-update`). A missing directory gives an empty list; a bad file is skipped. Elsewhere there are no records yet, so the list is empty.
- **What goes over.** Only the fields in `Agent`: id, name, plan, limits (label, used fraction, reset time, window length read from labels like "(5-hour)", "(7-day)", "720h window"), a prepaid balance, today's prompts and tokens, when it was refreshed, and whether the limits are stale. Agents with neither limits nor a balance are left out. Account names, emails, sign-in help, prompts and per-model usage never leave the desktop.
- **When.** `AgentUsage` once on enable, then whenever the list differs from the last one sent to that device, checked every 30 s (and Omarchy's refresh changes `updated_at`, so roughly on each refresh). `AgentUsage` from the phone gets `Error{UNSUPPORTED_MESSAGE}`.

**On the phone** (`Agents.kt`). The AI agents plugin lists each computer's agents: a meter per limit with the used percentage, the time to reset and the pace (used against the time elapsed in the window: ahead of, on or behind pace, within 5 points), the balance for prepaid ones, today's prompts and tokens, and how old the numbers are. The last numbers are kept while the computer is away and dropped when the setting is turned off or the computer unpaired. A home-screen widget shows up to four agents' highest limit or balance and opens the plugin.

## Agent tasks

Feature 4.7 (`agents.proto`, second part): start a task for the desktop's default AI agent from the phone. The desktop authorizes it per phone ("Allow agent tasks", off by default; D-Bus `AgentTasks(id) -> b`, `SetAgentTasks(id, on)`, InvalidArgs if not paired; the desktop app's phone page; `agent_tasks` in `omnilinkd status`).

- **State.** `AgentTaskState{allowed, reason}` right after every Hello, after remote input's `RemoteInputState`, and on change. Reasons in order: `off`, `locked` (re-checked every 2 s, with remote input's), `unsupported` (no `omarchy-agent-prompt`), `no-agent` (no default agent chosen: `omarchy default agent <name>`).
- **Start.** `StartAgentTask{prompt}` is a request. The prompt must be non-blank, at most 16 KiB, with no control characters but newline and tab; the state is checked afresh (a changed state is sent before the refusal); one start per phone per 5 s. A refusal is `Error{INVALID}` answering the request. Otherwise the desktop runs `omarchy-agent-prompt <prompt>` (one argument, no shell, from `$HOME`, in its own systemd scope so it outlives the daemon), which opens the default agent in a terminal window, and answers `AgentTaskStarted{task_id}`. The agent's own permission settings apply, as for a prompt typed at the computer; Omarchy starts Claude Code in auto mode.
- **End.** When the launcher (by then the terminal) exits, `AgentTaskEnded{task_id, ok}` goes to the phone if its session is the same; `ok` is false only when it exited non-zero within 3 s (the agent never opened), since closing the window kills the agent and the terminal exits non-zero. A session that ends forgets its tasks; the window stays.
- **Indicator.** While a phone's task runs: D-Bus signal `AgentTaskActive(id, active)`, `AgentTaskRunning(id) -> b`, `agent_task` in status; the Omarchy bar draws the mark in the active colour (tooltip "<phone> started an agent task"); the desktop app says so; a low-urgency notification with the prompt's start is the fallback.

**On the phone** (`AgentTasks.kt`). The AI agents plugin has a "start a task" card per computer: the computer's state, and when allowed a prompt field and "start on <computer>", then this phone's last tasks (starting, running, finished, failed, refused with the reason, connection lost). No answer in 15 s marks a start failed. A finished task posts a notification. The share target "Ask agent on computer" starts shared text on the first connected computer that allows it.

## New photos

Feature 5.4, opt-in per computer on the phone (Plugins, Photos, asking for read access to all photos). No message of its own: each new photo is an ordinary file transfer phone → desktop with `FileOffer.photo` set, so it lands in `~/Pictures/OmniLink`. The phone watches MediaStore and sends finished images under `DCIM/Camera/` (where camera apps save; not screenshots, downloads or other apps' pictures) newer than the last one it sent that computer, starting from the newest image when the setting is turned on; photos taken while the computer is away go when it next connects. A photo counts as sent when its transfer starts.

## Browsing photos

Feature 5.5 (`photos.proto`): the desktop browses the phone's images and fetches the ones the user picks. The phone allows it per computer (Plugins, Photos, "can browse your photos", off by default, asking for read access to all photos).

- **A page.** The desktop sends `PhotoListRequest{before_id, limit}`; the phone answers `PhotoList{photos}` (request_id = the request's id) with its images newest first (MediaStore id descending), older than `before_id` (0: from the newest). Each `PhotoEntry` has `id`, `name`, `taken_ms` (date taken, else date added), `size` and `thumbnail`, a JPEG of about 256 pixels on its shorter side, as Android makes it (empty if none could be made). The phone sends at most 60, and stops early so the thumbnails stay under 900 KiB, within one 1 MiB frame; an empty list is the end. Thumbnails ride in the message as a notification's icon does; the photos themselves never do.
- **A photo.** `PhotoRequest{id}` makes the phone offer that image as an ordinary file transfer phone → desktop with `FileOffer.photo` set, so it lands in `~/Pictures/OmniLink` like a new photo (5.4).
- **Refusals.** Either request is answered with `Error{INVALID}` and a reason when browsing is off for that computer, the app has no photo access, or (for `PhotoRequest`) there is no such image. Not `UNAUTHORIZED`: on both sides that means the pairing is gone.
- **On the desktop.** D-Bus `Photos(s id, x before, u limit) -> a(xsxts)` (id, name, taken ms, size, thumbnail path) waits up to 20 seconds for the page and writes each thumbnail to `$XDG_RUNTIME_DIR/omnilink/photos/<first 8 of the device id>/<photo id>.jpg` (named by id only, never by the phone's name), so they stay in memory and go at logout; `InvalidArgs` when not connected, `Failed` with the phone's reason when refused or unanswered. `FetchPhoto(s id, x photo)` sends the request; the transfer then shows as any other (`TransferProgress`, `TransferEnded`). The desktop app's phone page has "Browse photos", a page of thumbnails, 30 at a time, where clicking one fetches it.

## Microphone, camera and screen

Features 5.2 and 5.1 (`capture.proto`): the phone's microphone and camera as a microphone and a camera on the desktop; 5.6: its screen in a window there. Only the phone starts it, from its app in the foreground (Android records for nothing else), so there is no per-device setting: starting it is the user's choice each time.

- **Stream.** The phone opens a data connection, like a file transfer's, whose first frame is `StreamOpen{kind: MICROPHONE, sample_rate, channels}` in place of `Hello`, then sends raw signed 16-bit little-endian PCM (48 kHz mono from the app; the daemon accepts 8,000 to 48,000 Hz and 1 or 2 channels) until either side closes it. The desktop sends nothing back. Anything else (an unpaired device, another kind, other audio, a second stream from the same device while one runs) is closed without a word.
- **On the desktop.** The daemon makes a PipeWire (or PulseAudio) pipe source named `omnilink_<first 8 of the device id>`, shown as "<phone> (OmniLink)", through `pactl load-module module-pipe-source`, and removes it when the stream ends: the phone closes it, sends nothing for 5 seconds, or is unpaired (checked once a second). It never becomes the default source by itself. While it runs, D-Bus `Microphone(id) -> b` is true, the signal `MicrophoneActive(id, active)` marks start and end, `omnilinkd status` lists `microphone`, the bar widget draws its mark in the active colour, and a low-urgency notification "<phone>'s microphone is on" stays until it ends.
- **Camera.** `StreamOpen{kind: CAMERA, rotation}` is followed by an H.264 Annex B byte stream, SPS and PPS first, as Android's encoder makes it: 1280×720 at 30 frames a second, 4 Mbit/s, a key frame each second, no B-frames, in the sensor's orientation (landscape on most phones), each frame followed by an access unit delimiter so the decoder need not wait for the next one. `rotation` (0, 90, 180 or 270, else closed) is how far to turn each frame clockwise to stand upright as the phone was held when it started; the daemon turns it with ffmpeg's `transpose`, so an upright phone gives a 720×1280 camera. Camera capture to encoded frame takes about 115 ms on a Galaxy S21, all of it the camera and encoder. The daemon runs `ffmpeg` (minimal probing) to decode it into the v4l2loopback device whose card label is `OmniLink`, which the user sets up once with root (README). There is one such device, so one camera stream runs at a time across all phones; another is closed. The same timeouts, unpair check and indicators apply (`Camera`, `CameraActive`, `camera` in `omnilinkd status`, "<phone>'s camera is on"). The phone ends a stream whose encoder gives nothing for 5 seconds (another app took the camera).
- **Screen** (feature 5.6). `StreamOpen{kind: SCREEN}` (rotation 0) is followed by H.264 as for the camera, from Android's MediaProjection: the whole screen at its own shape, the long side at most 1920 (smaller if the encoder needs), both sides multiples of 16 (864×1920 on a Galaxy S21), 30 frames a second, 8 Mbit/s. The phone draws nothing while the screen is still: the encoder repeats the last frame after 100 ms, and until the first frame (which only comes once something changes) the phone sends an access unit delimiter each second, so the 5-second timeouts do not end a still stream. The daemon shows it in an `ffplay` window titled "<phone> · OmniLink" (Wayland app id `omnilink-mirror`), with no buffering; that window is the indicator, so there is no notification. Closing it ends the stream, which the phone reports as "Stopped by the computer, or the connection dropped". One screen stream per phone; it does not use the virtual camera, so a phone can be a webcam and mirror at once. D-Bus `Screen(id) -> b` and the signal `ScreenActive(id, active)`. From a tap on the phone to the window changing takes 250 to 450 ms on a Galaxy S21 over Wi-Fi. Nothing goes back to the phone: it cannot be controlled from the window.
- **On the phone** (`Microphone.kt`, `Camera.kt`, `Capture.kt`). Plugins, Microphone: Use next to a connected computer, one at a time; the first use asks for RECORD_AUDIO. Plugins, Webcam works the same, with a front-or-back switch, asking for CAMERA. Plugins, Screen mirroring: Share, then Android's own dialog every time (the whole screen or one app); it shows its casting indicator, and stopping there ends the stream too (`Screen.kt`). `MicrophoneService`, `CameraService` and `ScreenService` are foreground services (types microphone, camera and mediaProjection) with a Stop button; the microphone records with `AudioRecord` from the voice communication source (the phone's echo and noise cancelling) in 20 ms chunks until stopped or the connection fails.

## SMS

Feature 5.3 (`telephony.proto`): the desktop has the phone send an SMS. Incoming calls need no message of their own: the dialer's call notification is forwarded like any other (see Phone notifications), and its buttons answer or decline on the phone. Receiving and replying to SMS is the messages app's notification and its reply action.

- **Desktop → phone.** `SendSms{number, text}`, sent only when a user asks: D-Bus `SendSms(id, number, text)` (returns once the phone confirmed; InvalidArgs for a number or text the phone would refuse; Failed with the reason when the phone refuses or fails, is not connected, or does not answer within 40 seconds), `omnilinkd send-sms NUMBER TEXT [ID]` and the desktop app's phone page. A number is digits, optionally after a `+`, with spaces, dashes, dots and brackets between them, at most 32 characters; the text is not blank and at most 1,600 UTF-16 code units.
- **Phone → desktop.** `SmsSent{}` (request_id: the `SendSms`) once the radio reported every part sent, or `Error{INVALID, reason}`: not allowed for this computer, no SEND_SMS permission, an invalid number or text, more than 5 SMS in the last minute (from all computers together), a radio failure, or no answer from the radio within 30 seconds.
- **On the phone** (`Sms.kt`). A switch per paired computer under Plugins, SMS, off by default, stored with the pairing; turning the first one on asks for Android's SEND_SMS permission. The phone sends through the default SIM with `SmsManager`, split into parts as needed; Android files it under Sent in the messages app, since OmniLink is not the default SMS app. Nothing about it is stored.

## Desktop theme

Feature 4.10 (`theme.proto`): the phone app takes the computer's desktop theme.

- **Desktop → phone.** `DesktopTheme{name, background, foreground, accent, red}` right after every Hello, after `AgentTaskState`, and to every connected phone when the theme changes (re-read every 2 seconds). Colours are `#rrggbb` in lower case, from Omarchy's `$XDG_STATE_HOME/omarchy/current/theme/colors.toml` (the desktop app reads the same file); `name` is `theme.name` next to it. Without a valid background, foreground and accent every field is empty, which means the computer has no theme to share. Colours are not sensitive, so the desktop has no setting for it. The phone never sends it; if it does, it gets `Error{UNSUPPORTED_MESSAGE}`.
- **On the phone** (`ui/Theme.kt`, `OmniLinkApp.desktopTheme`). "Match the computer's theme" in Settings, on by default. The last theme received is kept, so the app opens in it; with several computers the most recently connected one wins. `Palette.from` makes the app's palette: background and text as they are, cards and lines mixed between them, and the accent, the red and the secondary text moved toward the text colour until they read on every surface (4.5:1). Light themes get dark system bar icons. An empty theme or the switch off is OmniLink's own palette.

## Interoperability test

Three checks keep the two implementations in step.

`protocol/testdata/envelope.bin` is the encoding of one fixed `Envelope` wrapping a `DeviceInfo`. The Rust test (`desktop/protocol/src/lib.rs`) and the Kotlin test (`android/app/src/test/kotlin/dev/omnilink/EnvelopeGoldenTest.kt`) each build that message, compare its bytes with the file, and decode the file back. A schema or version change on one side only makes a test fail.

The pairing code has a shared test vector asserted in `desktop/daemon/src/pairing.rs` and in `SliceTest.kt`.

`SliceTest.kt` runs the Kotlin client against the real `omnilinkd` binary over loopback TLS: pair, connect, reconnect after a daemon restart, revoke from either side, a battery report, clipboard text refused while sync is off, invalid links refused, a phone notification and dismissal accepted (no `UNSUPPORTED_MESSAGE`; its daemon has no notification server, so `INVALID` is allowed), a file sent to the daemon's scratch `XDG_DOWNLOAD_DIR`, an interrupted send resumed at the daemon's offset, and a file sent to the phone with `omnilinkd send-file` on a private `dbus-daemon` (skipped if that is missing). It never sends a valid link, because its daemon is the real binary and would run `xdg-open`. Its daemons run without a Wayland display so they never read the user's clipboard.

## Not yet defined

Capability negotiation beyond the version check, and every feature message other than `BatteryStatus`, the clipboard messages, `OpenUrl`, the notification messages, the file-transfer messages, the media messages and `CallState`.
