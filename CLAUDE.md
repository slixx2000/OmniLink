# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Current state

Phase 1 (connection) is built: discovery, pairing, mutually authenticated TLS sessions, reconnect and revocation work between the Rust daemon and the Android app. Phase 2 foundations on the desktop: sessions carry messages both ways and the daemon has a D-Bus API. Features 2.1 (phone battery in the Omarchy bar), 2.2 (clipboard sync), 2.5 (link sharing) and 3.1 (phone notifications on the desktop) are done, as is 3.2 apart from replying (dismissing and buttons work both ways); no other feature (files) exists yet. The Qt Quick desktop app (`desktop/app`, a D-Bus client of the daemon) shows paired phones, pairing, plugins and settings. `docs/project-plan.md` is the source of truth for scope and roadmap; `docs/protocol.md` describes the protocol as implemented and must be updated with any wire change. Stack choices in the plan that are not yet in the code are still *proposed*.

## Commands

`cargo` lives in `~/.cargo/bin`, which may not be on `PATH` in non-interactive shells.

On this machine the user's real daemon runs as the systemd user service `omnilink.service` (`packages/systemd/omnilink.service`, linked into `~/.config/systemd/user/`, with a drop-in running `~/.local/bin/omnilinkd`, a symlink to `desktop/target/debug/omnilinkd`). After rebuilding, `systemctl --user restart omnilink`; logs with `journalctl --user -u omnilink`. Do not start a second daemon on port 47821 with `nohup`, and use `systemctl --user stop omnilink` rather than `pkill` (a clean exit is not restarted, but systemd's state then disagrees with reality). Under systemd the daemon launches `xdg-open` through `systemd-run --user --scope` so a browser it starts is not part of the service.

`````
# desktop/ (Rust workspace: crates `olp` and `omnilinkd`)
cargo test                                  # all tests
cargo test -p olp envelope_matches_golden   # a single test
cargo fmt --check && cargo clippy --all-targets -- -D warnings
cargo run -p omnilinkd
OLP_UPDATE_GOLDEN=1 cargo test -p olp       # rewrite protocol/testdata/envelope.bin after an intended schema change

cargo run -p omnilinkd -- --pair            # also: devices | unpair ID | id; flags --port N --name X --no-mdns
cargo run -p omnilinkd -- pair              # turn pairing mode on in the running daemon (2 min or one phone); approve in the notification
cargo run -p omnilinkd -- status            # the running daemon's phone status as bar JSON (over D-Bus)
cargo run -p omnilinkd -- send-link URL [ID] # have the running daemon send a link to a connected phone (ID prefix if several)
busctl --user call dev.omnilink.Daemon /dev/omnilink/Daemon dev.omnilink.Daemon1 Devices   # talk to a running daemon

# desktop/app/ (Qt Quick app, qmake6 + make; needs qt6-base, qt6-declarative)
bin/build                                   # -> build/omnilink
bin/test                                    # Qt Test binary on a private session bus (dbus-run-session), offscreen

# android/
./gradlew testDebugUnitTest assembleDebug
./gradlew testDebugUnitTest --tests 'dev.omnilink.SliceTest'   # a single test class
`````

`SliceTest` spawns `desktop/target/debug/omnilinkd` and silently skips its daemon tests if that binary is missing, so run `cargo build` in `desktop/` before the Android tests. The daemon honours `XDG_DATA_HOME`; always point it at a scratch directory when running it for a test, never at the user's real data.

The JVM tests cannot exercise the AndroidKeyStore identity or NSD discovery. To check the real app, boot the `Pixel_9` AVD (`~/Android/Sdk/emulator/emulator -avd Pixel_9 -no-window`), install the debug APK, run the daemon with `--pair`, and connect to `10.0.2.2` (the host as seen from the emulator). The emulator cannot see mDNS, so discovery itself needs a real phone.

CI (`.github/workflows/ci.yml`) runs the same Rust and Android commands.

## Protocol code generation

- `protocol/schemas/*.proto` (package `olp.v1`) is the source of truth. Both builds pick up every `.proto` file in that directory; nothing generated is committed.
- Rust: `desktop/protocol/build.rs` runs prost-build; the code is exposed as `olp::v1`. Needs `protoc` installed.
- Android: the protobuf Gradle plugin in `android/app/build.gradle.kts` generates Java-lite plus Kotlin DSL builders into package `dev.omnilink.protocol.v1`.
- `PROTOCOL_VERSION` is defined twice (`desktop/protocol/src/lib.rs` and `android/app/src/main/kotlin/dev/omnilink/net/Wire.kt`) and must change together.
- Adding a message means: the `.proto`, a constant in `Types` (`Wire.kt`; Kotlin has no generated type names), and handling on both sides. Rust gets the name from `Message::full_name()`.
- `protocol/testdata/envelope.bin` is a golden encoding checked by a Rust test and a Kotlin test that build the same fixed message. When a schema or the fixed message changes, update both tests and regenerate the file from the Rust side.
- Never reuse or renumber proto fields.

## What OmniLink is

A local-first Linux–Android device-integration ecosystem (discovery, pairing, file transfer, clipboard/notification sync, remote control). No account, cloud service or internet connection may be required. Omarchy / Arch is the first-class desktop target, but the core must have no Omarchy-only dependencies.

## Architecture

Data flow: Android ⇄ (OLP over mutually authenticated TLS 1.3 on TCP) ⇄ Linux daemon. The phone is always the TLS client; the daemon listens (default port 47821) and advertises `_omnilink._tcp` over mDNS.

**Trust model (read this before touching networking).** Every device has a self-signed certificate; its device id is the SHA-256 fingerprint of that certificate. TLS accepts any certificate on both sides — the "accept anything" verifiers in `desktop/daemon/src/tls.rs` and `android/.../net/Identity.kt` are deliberate, not a bug. Trust is decided after the handshake by looking the peer's fingerprint up in the paired-device list. Pairing puts a device on that list after both users confirm a 6-digit code (commit-then-reveal short authentication string; `pairing.rs` and `Pairing.kt` must compute it identically). An unpaired peer may only send `PairingRequest`.

**Daemon** (`desktop/daemon`, library + `omnilinkd` binary):

- `server.rs` — per-connection state machine: optional pairing, then `Hello`, then the session. A session is a reader loop plus a writer task fed by an mpsc queue; `Daemon` keeps live sessions by device id (`connected()`, `send_to(id, &msg)`, `unpair(id)`), one per device, newest wins. Incoming feature messages go to `server::dispatch`, one statically wired arm per feature. The loop re-checks the registry on every message so revocation cuts live connections. State changes are broadcast as `server::Event`s.
- `dbus.rs` — `dev.omnilink.Daemon1` at `/dev/omnilink/Daemon` on the session bus (name `dev.omnilink.Daemon`, never taken over from a running daemon): `Devices`, `Unpair`, read-only properties `Name` and `Id` (this computer), `SetPairing`/`Pairing` (on = `Daemon::open_pairing`: until one device pairs or `server::PAIRING_WINDOW` passes; `PropertiesChanged` when it ends), `AnswerPairing`, `Battery(s id) -> (b known, u percent, b charging)`, `Clipboard(s id) -> b` (sync on for that device's session), `SendLink(s id, s url)` (InvalidArgs if invalid or not connected), signals `DevicesChanged`, `PairingRequested`, `PairingEnded(s id, s name, b paired)`, `BatteryChanged(s id, b known, u percent, b charging)`, `ClipboardReceived(s id)` and `LinkOpened(s id)` (never the content or URL). A feature adds its method/property to `Api` and, if needed, an `Event` forwarded as a signal. Without a session bus the daemon runs anyway, logging a warning. It also holds pairing approval: the D-Bus approver announces a request as `PairingRequested` and as a notification, keeps it in `Pending` (request id → answer sender, notification id) until `Event::PairingEnded`, takes the first answer from `AnswerPairing` or the notification's `ActionInvoked`/`NotificationClosed`, closes the notification when the request ends another way, and posts the result. `pair` is the `omnilinkd pair` client (`SetPairing(true)`, then waits for `PairingEnded`/`PropertiesChanged`).
- `notify.rs` — the desktop-notification client (`org.freedesktop.Notifications` on the same bus): `relay` for phone notifications (`notifications.rs`), the pairing request (critical, no expiry, Accept/Reject, app name `OmniLink`, app icon `omnilink`, `desktop-entry` hint `omnilink-pair`), the result, `close`, and the `ActionInvoked`/`NotificationClosed` (with reason) stream. Omarchy's notification server keeps a visible card on screen after its sender closes it, so `withdraw` also calls `Desktop::dismiss_notification` (`omarchy-shell -q notifications dismiss <summary>` on Omarchy, nothing elsewhere). The word "code" in the body is what lets Omarchy show the request through Do Not Disturb (its verification-code rule); the result is silenced by DND like any notification. Tests run a fake notification server on the private bus (`FakeNotifications` in `tests/slice.rs`).
- `battery.rs` — feature 2.1: the latest `BatteryStatus` per connected device, forgotten when its session ends (`server::unregister`/`unpair` call `battery::forget`).
- `clipboard.rs` — feature 2.2: per-session opt-in set (`ClipboardSync`), `received` (phone → desktop) and `changed` (desktop → phone, with the password-manager, text-only, 256 KiB, echo and lock rules). The desktop sits behind the `clipboard::Desktop` trait (`set_clipboard`, `locked`, `open_url`, `dismiss_notification`, `icon_dir`), held as `Daemon::desktop` for every feature and swapped in with `Daemon::with_desktop`; tests use a fake and call `clipboard::changed` directly, so they never touch the real clipboard or browser. The real `Wayland` impl uses `wl-copy`, `xdg-open` and `omarchy-shell lock isLocked`, falling back to `loginctl` `LockedHint`. `clipboard::watch` (started in `main.rs`) runs `wl-paste --watch` with a small `sh` script that prints one line per change (offered types, content in hex, nothing when `CLIPBOARD_STATE=sensitive`), restarting it with backoff.
- `notifications.rs` — features 3.1/3.2: `PhoneNotification` → a desktop notification (app "<app> · <phone>", escaped body, actions `a<index>`, icon as an `image-path` PNG under `$XDG_RUNTIME_DIR/omnilink/icons`, cut not refused when oversized, content-free while locked, 20/s per device), replaced by key; the phone's `NotificationDismissed` → `CloseNotification`; `follow` turns `NotificationClosed` reason 2 (not within `UNSEEN` of posting: Omarchy's DND reports that) into `NotificationDismissed` and `ActionInvoked` into `NotificationActionInvoked`. Cards by notification id, in memory; `forget` closes a device's cards when its session ends. `attach(daemon, bus)` is called from `main.rs` with the D-Bus connection (or `OMNILINK_NOTIFY_BUS_ADDRESS`, a development knob to show a scratch daemon's notifications on the real desktop) and by the tests with the private bus.
- `link.rs` — feature 2.5: `validate` (absolute http(s) with a host, at most 8 KiB, no whitespace/control characters), `received` (phone → desktop: refused while locked, else `Desktop::open_url` and `Event::LinkOpened`), `send` (desktop → phone, behind D-Bus `SendLink`) and `request` (the `omnilinkd send-link` D-Bus client). No opt-in; the reasoning is in `docs/protocol.md`.
- `status.rs` — `omnilinkd status`: asks the running daemon over D-Bus and prints one Waybar-style JSON object (`text`, `tooltip`, `class` = `stopped|unpaired|disconnected|connected|charging`, `percentage`), plus `phones` (every paired phone: `id`, `name`, `connected`, `percentage`, `charging`, `clipboard`) for the Omarchy popup.
- `client.rs` — the connecting side, used by the integration tests and later for desktop-to-desktop.
- `registry.rs` — paired devices as a JSON file, re-read on every lookup so `omnilinkd unpair` in another process takes effect without IPC.
- `server::Approver` is the seam where the user confirms a pairing code: the D-Bus approver (notification, signal + `AnswerPairing`) normally, the terminal prompt in `main.rs` with `--pair` (development, Android `SliceTest`; pairing mode then stays on). `pairing::respond` keeps reading the connection while the approver runs, so the phone's rejection or disconnect cancels the prompt (dropping the approver future). `server::handle` emits `Event::PairingEnded` for every request it let in, then ends a one-device pairing mode on success.
- `tests/slice.rs` runs server and client in-process over loopback; its D-Bus tests spawn a private `dbus-daemon` and skip if that binary is missing.

**Omarchy integration** (`desktop/integrations/omarchy`): the shell plugin `omnilink.phone`, a bar widget (`manifest.json` + `Phone.qml`) built like Omarchy's own popup widgets (`/usr/share/omarchy/shell/plugins/panels/power` and `dropbox` are the models): a `Panel` with a `KeyboardPanel` popup (`PanelHero`, info rows, `PanelSeparator`, bordered `Button`s), colours and sizes only from the bar and `Style`/`Color`, so it follows the Omarchy theme. The bar shows the chameleon mark (`Mark`, a `Shape` of the logo's paths in the bar foreground) at the icon height, not through `BarIconButton.iconComponent`, which fits an icon's longer side and leaves the wide mark unreadable. The popup shows the phone (first connected), its state, battery and clipboard sync, other paired phones, and two actions: "Pair a phone" (`omarchy-launch-tui omnilinkd pair`) and "Send a link" (a text field, then `omnilinkd send-link URL ID`). Notification sync has no D-Bus status, so it is not shown. `omarchy-shell omnilink.phone toggle` opens it. Quickshell has no general D-Bus client, so it runs `gdbus monitor --dest dev.omnilink.Daemon` and re-reads `omnilinkd status` (which must be on the shell's PATH) on every line, plus a 60 s poll and on opening. Installed by symlinking the directory to `~/.config/omarchy/plugins/omnilink.phone`. The shell's plugin watcher (`inotifywait -r`) does not follow that symlink and its rescan keeps the cached component, so after editing the QML run `omarchy-restart-shell`. Shell logs: `/run/user/$UID/quickshell/by-pid/<pid>/log.log`.

**Android** (`android/app`, single module):

- `net/` is pure JVM (no Android imports) so it can be unit-tested against the real daemon: `OlpConnection` (one TLS connection: pairing, then `openSession()`), `Session` (one reader loop dispatching Pong/Revoke/Error and feature messages to handlers, a Mutex-guarded send path, the 10 s ping), `Link` (keeps a session alive with reconnect and backoff; features use `link.send(type, msg)` and `link.on(type) { envelope -> }`), `Identity`, `Wire`, `Pairing`. Keep it Android-free. `SessionTest` tests dispatch with channels in place of the socket.
- `Platform.kt` holds the Android implementations: AndroidKeyStore identity, `PrefsTrustStore`, NSD discovery.
- `LinkService` is a `connectedDevice` foreground service that runs one `Link` per paired device while any is paired, with a low-importance "Connected to …" notification. It is started from `MainActivity.onStart`, after pairing, and by `BootReceiver` (boot and app update), and stops itself when the last device is unpaired. Starting it from the background is not allowed, so `OmniLinkApp.ensureService()` is only called from those places.
- Features that push state per session register on the link with `Link.whileConnected { … }`: the task starts after every `Hello` and is cancelled when the session ends, so a reconnect always resends. `Battery.kt` is the pattern (a `StateFlow` of readings collected inside `whileConnected`, sent with `link.send`), wired in `LinkService.reconcile`. Features that receive use `link.on(type) { … }`; handlers run on the reader loop, so launch slow work elsewhere. A handler that throws gets the desktop an `Error{INVALID}` and the session stays up.
- `Clipboard.kt` is the pattern for a feature that both sends and receives: owned by `OmniLinkApp` (so activities can reach it), attached per link in `LinkService.reconcile`, with its per-device setting in the `PrefsTrustStore` JSON. Reading the clipboard needs window focus, hence `SendClipboardActivity` (translucent, read in `onWindowFocusChanged`) behind the notification action and `ClipboardTile`; `ShareActivity` takes shared text directly. `LinkService` holds the session's single `Types.ERROR` handler, which logs.
- `Links.kt` follows the same pattern: `app.links`, attached in `reconcile`; received links become notifications (channel "Links"), and `ShareLinkActivity` is the "Open on computer" share target next to `ShareActivity` ("Send to computer"). Toasts go through `OmniLinkApp.toast`.
- `Notifications.kt` follows it too: `app.notifications`, attached in `reconcile`; the listener service `NotificationRelay` reaches the links through `app.notifications`. Its decisions (`forwardable`, `Relayed`, the dismiss/action receivers) are pure functions over a `Posted` data class so `NotificationsTest` can run them without Android. Exclusions live in their own SharedPreferences file (`notifications`), because every key in `paired-devices` is a device id.
- `LinkService` runs NSD discovery while any paired device is not connected (restarted on each new default network) and saves a newly found address with `setAddress`, then `retryNow()`; that is how the phone follows the desktop to another network with the app closed. `Link.send` returns the message id.
- Any test that starts a real daemon must keep it off the user's desktop: scratch `XDG_DATA_HOME`, no `WAYLAND_DISPLAY` **and** a scratch `XDG_RUNTIME_DIR` (the daemon falls back to the first `wayland-*` socket there, so unsetting `WAYLAND_DISPLAY` alone still lets the clipboard watcher read the real clipboard and `xdg-open` open real tabs), and a dead or private `DBUS_SESSION_BUS_ADDRESS`. `SliceTest` does all of these.
- `OmniLinkApp` holds the shared state as `StateFlow`s (paired devices, link states, pairing prompt) and does pairing and unpairing; `MainActivity` is the Compose UI over that state: a `ModalNavigationDrawer` (Computers, Pair a computer, Plugins, Settings, About) with navigation as one saved route string and `BackHandler` (drawer, then up a level, then Home); `PluginScreens.kt` presents the built-in features as plugins with per-computer switches. The identity lives in `ui/`: `Theme.kt` (dark palette, mint `#7ce3b6`, violet `#8b6cff` only for plugin glyphs and the selected drawer item, JetBrains Mono from `res/font`, OFL text in `assets/licenses/`), `Mark.kt` (the "wire walker" chameleon, `res/drawable/ic_mark.xml`, also the adaptive launcher icon) and `Components.kt`.
- The AndroidKeyStore key must allow `DIGEST_NONE`, or TLS client authentication fails with an unhelpful "I/O error during system call".

Comments starting `ponytail:` mark deliberate shortcuts with their upgrade path (JSON registry → SQLite, SharedPreferences → Room, key file → Secret Service). Follow that convention.

**Launcher entry**: `packages/desktop-entry/omnilink-pair.desktop` ("Pair a phone (OmniLink)", runs `omnilinkd pair` with `Terminal=true`: Omarchy's launcher runs it through `omarchy-launch-tui`, so the user sees how to connect, including the computer's addresses; a non-terminal entry would get only Omarchy's "Launching…" OSD for 15 s, as it opens no window). Installed by symlinking into `~/.local/share/applications/`; the Quickshell launcher picks it up without a rescan.

**Icon**: `packages/icons/hicolor/scalable/apps/omnilink.svg` (the "wire walker" chameleon, mint `#7ce3b6` on a dark `#0d1110` tile, for launchers, the desktop entry and OmniLink's own notifications) and `omnilink-symbolic.svg` (one colour, for desktops that recolour symbolic icons). Same paths as the Android `ic_mark.xml` on a 108-unit canvas; the bar widget's `Mark` repeats them. Installed by symlinking both into `~/.local/share/icons/hicolor/scalable/apps/` (that directory has no icon cache, so nothing to update).

**Desktop app** (`desktop/app`, binary `omnilink`): C++ and Qt Quick, built with `qmake6` and `make` into one binary (QML compiled in through `src/resources.qrc`), the way Omarchy's own apps are built (the `omarchy-app` skill). It owns no network connection: `src/daemon.{h,cpp}` (`Daemon`, the QML `daemon`) is a QtDBus client of `dev.omnilink.Daemon1` (blocking calls with a 2 s timeout; signals subscribed by service name so they survive daemon restarts; a `QDBusServiceWatcher` drives `running`, and the window shows `StoppedPage.qml` until the name appears; phones are re-read every 15 s because clipboard sync has no signal). It also lists the computer's IPv4 addresses (`QNetworkInterface`, what `omnilinkd pair` prints) and keeps the pairing countdown locally from when it saw `Pairing` turn on (unknown if it was already on). `src/theme.{h,cpp}` follows the Omarchy theme live (`~/.local/state/omarchy/current/theme/colors.toml`: background, foreground, accent, red, mode; Hyprland rounding via `hyprctl`) and falls back to OmniLink's own palette (the phone app's) elsewhere. QML: `Main.qml` (sidebar, page loader, shortcuts 1–5 / Esc / ? / Q), one `*Page.qml` per screen, `PairingPrompt.qml` (the in-app code prompt, alongside the notification), and small components (`Mono`, `Body`, `Card`, `Field`, `Section`, `Header`, `CommandButton`, `Mark`). Hierarchy rules: one filled (`primary`) button per screen, state before actions, the accent only for things the user turned on, dim secondary text. Strings are wrapped in `qsTr` but no translations ship yet. `tests/omnilink_tests.cpp` runs `Daemon` against a fake `Daemon1` on a private bus and checks the theme. Launcher entry `packages/desktop-entry/omnilink.desktop`; no Arch package yet (item 4.5). To look at it, run it in the `desktop` skill's nested-sway sandbox; there, `wtype` loses the first key of each invocation and focus clears when it exits, so prime with a throwaway key and send whole sequences in one `wtype` call.

Not built yet, per the plan: the rest of `desktop/integrations/` (menu entries, Hyprland, PipeWire, V4L2), feature plugins beyond the `dispatch` seam, and the split of Android into feature modules. Create directories when they hold code, not ahead of time.

## Invariants

These come from the plan and constrain every design decision:

- The UI must not own network connections. Closing the UI must not stop the daemon or in-flight operations.
- mDNS/DNS-SD discovery only finds devices; it is never proof of trust. Advertise only non-sensitive information. QR and manual connection are the fallback when multicast is blocked.
- Pairing requires explicit approval on both devices. Every connection authenticates the remote device. Unpaired devices get no access to device services, and no unauthenticated remote-command interface may exist.
- Use established crypto (Rustls, TLS 1.3). No custom cryptographic algorithms.
- Permissions are per device and per capability. Clipboard and notification sync are opt-in with exclusions. Camera and microphone use needs explicit activation and a visible indicator.
- File contents go over a separate streaming channel, not inside ordinary messages.
- Every message uses the common envelope: `message_id`, `request_id`, `protocol_version`, `message_type`, `sender_id`, `timestamp`, `payload`. Messages support acks, timeouts, safe retries and duplicate detection.
- OLP uses semver and every connection negotiates compatibility. An unsupported capability is disabled gracefully; it must not fail the whole connection.
- No arbitrary third-party native plugin code in the first release. A sandboxed (possibly WebAssembly) model is deferred until the core is stable.
- Android must not need Google Play Services for core local-network functionality. Design around background-execution limits and foreground-service types. Minimum Android version (Android 10 proposed) is not finalized.
- Use real XDG paths for config, data and cache.
- Normal operation never requires elevated privileges.

## Build order

Start with one vertical slice before any feature work or elaborate UI: discover a device → pair securely → establish an encrypted connection → exchange a test message → reconnect after a network interruption. File transfers and sync come only after that works.

Milestones run M0 (foundation, CI, schemas generating Rust and Kotlin) → M1 (communication) → M2 (files, clipboard, battery, links) → M3 (notifications, media, actions) → M4 (Omarchy integration, Arch package) → M5 (webcam, microphone) → M6 (public release). Webcam and microphone are deliberately out of the 0.1 beta.

## Feature workflow

`docs/project-plan.md` section 20 is the feature backlog. Entries are candidates until the user picks them; do not build an unpicked candidate. Build one feature at a time and finish its gate (schema + Rust/Kotlin protocol tests, a logic test on each side, an end-to-end run on real devices including its failure case, permission gating) before starting the next. Update the status column when a feature changes state.

## Omarchy integration

Omarchy (checked at 4.5.0) no longer uses Waybar, Walker or Mako. Its desktop is a Quickshell "Omarchy shell" with a plugin system; third-party plugins live in `~/.config/omarchy/plugins/<id>/`. OmniLink's bar widget, menu entry and launcher actions are a shell plugin talking to the daemon over D-Bus. The shell docs are not installed with Omarchy; read `docs/omarchy-shell.md` in a checkout of https://github.com/omacom/omarchy (there is one at `~/Projects/omarchy`, possibly stale) and treat the installed code in `/usr/share/omarchy/shell/` as the truth. `~/.config/omarchy/plugins/local.omen-mode/` is a working example of a user bar widget.

Check integration points against the current https://github.com/omacom/omarchy repository and maintainer conventions before writing adapters. Do not imply official Omarchy endorsement or use its branding as OmniLink's identity.

Do not add Co-Authored-By or other Claude attribution to commits or PRs.
