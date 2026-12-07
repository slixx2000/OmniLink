# OmniLink

Secure, local-first integration between a Linux computer and an Android phone: discovery, pairing, file sharing, synchronization and remote control, with no account or cloud service. Omarchy / Arch Linux is the first-class desktop target.

**Status:** Phase 2 (first useful features). A phone and a computer find each other, pair by comparing a 6-digit code and stay connected over an encrypted link, with the app closed. Built on that: the phone's battery in the Omarchy bar, opt-in clipboard sync in both directions, sending links either way, file transfer both ways (being built; the phone side is in progress), and opt-in phone notifications on the desktop (dismissing and buttons work both ways). A desktop app shows it all. See [docs/project-plan.md](docs/project-plan.md) for the plan and feature backlog, and [docs/protocol.md](docs/protocol.md) for the protocol as implemented.

## Try it

On the computer:

```bash
cd desktop
cargo run -p omnilinkd                # run the daemon
cargo run -p omnilinkd -- pair        # in another terminal: accept one new phone for 2 minutes
cargo run -p omnilinkd -- --pair      # development: pairing stays on, codes confirmed on this terminal
cargo run -p omnilinkd -- devices     # list paired devices
cargo run -p omnilinkd -- unpair ID   # revoke one (an id prefix is enough)
cargo run -p omnilinkd -- status      # phone connection and battery, as JSON
cargo run -p omnilinkd -- send-link https://example.com/   # offer a link on the connected phone
cargo run -p omnilinkd -- send-file ~/notes.pdf             # send a file; shows progress, Ctrl-C cancels
cargo run -p omnilinkd -- send-screenshot                   # send the newest screenshot
```

`send-link` talks to the running daemon. With several phones connected, add the phone's id (a prefix from `devices` is enough) after the URL. Links shared from the phone open in the default browser, unless the screen is locked. Only `http` and `https` links up to 8 KiB are accepted either way.

`send-file` and `send-screenshot` take the same optional id and wait until the phone has the file. The screenshot is the newest file in `$OMASNAP_SCREENSHOT_DIR`, else `$OMARCHY_SCREENSHOT_DIR`, else `Screenshots` in your XDG pictures folder (`~/Pictures/Screenshots`, where Omarchy saves them). Files from a paired phone are accepted automatically into your download folder (`$XDG_DOWNLOAD_DIR`, else the one in `~/.config/user-dirs.dirs`, else `~/Downloads`), never overwriting a file, and announced in a notification with **Open** and **Show**.

### Run it as a service

The daemon is meant to run as a systemd user service tied to the graphical session (`packages/systemd/omnilink.service`). For a development install that runs the binary from this checkout:

```bash
cd desktop && cargo build
ln -sf "$PWD/target/debug/omnilinkd" ~/.local/bin/omnilinkd
systemctl --user link "$(git rev-parse --show-toplevel)/packages/systemd/omnilink.service"
mkdir -p ~/.config/systemd/user/omnilink.service.d
printf '[Service]\nExecStart=\nExecStart=%%h/.local/bin/omnilinkd\n' > ~/.config/systemd/user/omnilink.service.d/dev.conf
systemctl --user daemon-reload
systemctl --user enable --now omnilink.service
```

After rebuilding, `systemctl --user restart omnilink`. Logs: `journalctl --user -u omnilink`.

### Pair a phone

Open **Pair a phone (OmniLink)** from the app launcher, or run `omnilinkd pair`. Either turns pairing mode on in the running daemon until one phone pairs or 2 minutes pass, and shows the computer's addresses for connecting by hand. When the phone asks, a notification "Pair with <phone>?" shows a 6-digit code: choose **Accept** only if the phone shows the same code (closing the notification rejects). "Paired with <phone>" confirms it. To add the launcher entry and OmniLink's icon (used by the entry and the notifications):

```bash
ln -s "$(git rev-parse --show-toplevel)/packages/desktop-entry/omnilink-pair.desktop" ~/.local/share/applications/
mkdir -p ~/.local/share/icons/hicolor/scalable/apps
ln -s "$(git rev-parse --show-toplevel)"/packages/icons/hicolor/scalable/apps/omnilink*.svg ~/.local/share/icons/hicolor/scalable/apps/
gtk-update-icon-cache -q ~/.local/share/icons/hicolor 2>/dev/null || true   # only matters if that theme directory has a cache
```

Other programs can drive pairing over D-Bus: `SetPairing`, the `PairingRequested` signal answered with `AnswerPairing`, and `PairingEnded`.

On the phone, install `android/app/build/outputs/apk/debug/app-debug.apk`, open OmniLink, and tap **Pair** next to the computer under "Nearby". If it is not listed (some networks block discovery), type the computer's IP address under "Connect by address". The daemon listens on TCP port 47821. With `ufw` (the default on Omarchy) allow it. Every connection is TLS and only paired phones get any service, so allowing it from any network is reasonable; restrict it to your LAN ranges if you prefer:

```bash
sudo ufw allow 47821/tcp comment OmniLink
```

## Desktop app

`desktop/app` is OmniLink's window (`omnilink`): your paired phones with their connection, battery and clipboard sync, updating live; a phone's id, sending it a link or a file (choose one, drop it on the phone's card or page, or send the last screenshot, with progress), and unpairing it; pairing a new phone (a 2-minute window with a countdown, the computer's addresses for connecting by hand, and the 6-digit code to compare, answerable here or in the notification); the built-in plugins; and this computer's name and id. It is only a view of the daemon over D-Bus: closing it changes nothing, and when the daemon is not running it says how to start it and picks it up once it does. On Omarchy it follows the current theme; elsewhere it uses OmniLink's own colours.

It is C++ and Qt Quick, built with `qmake6` (Arch: `qt6-base qt6-declarative`; Ubuntu: `qmake6 qt6-base-dev qt6-declarative-dev`):

```bash
cd desktop/app
bin/build            # -> build/omnilink
bin/test             # tests, on a private D-Bus session bus
build/omnilink
```

To install it for development, so it shows up in the app launcher (the icon is the one from [Pair a phone](#pair-a-phone)):

```bash
ln -s "$PWD/build/omnilink" ~/.local/bin/omnilink
ln -s "$(git rev-parse --show-toplevel)/packages/desktop-entry/omnilink.desktop" ~/.local/share/applications/
```

Keys: `1`–`5` switch pages, `Esc` goes back (and rejects a pairing prompt), `?` lists the shortcuts, `Q` closes the window.

## Phone status in the Omarchy bar

`desktop/integrations/omarchy` is an Omarchy shell plugin (`omnilink.phone`) that shows OmniLink's chameleon and the connected phone's battery in the bar, dims it while the phone is out of reach, and hides it when the daemon is not running or nothing is paired. A click opens a popup in Omarchy's style with the phone's state, battery and clipboard sync, and three actions: **Pair a phone**, **Send a link** (type or paste a link, Enter sends it to the phone) and **Send screenshot** (the newest one). `omarchy-shell omnilink.phone toggle` opens it from a script or key binding. It runs `omnilinkd status`, so the binary must be on the shell's `PATH` (`~/.local/bin` is):

```bash
cd desktop && cargo build
ln -s "$PWD/target/debug/omnilinkd" ~/.local/bin/omnilinkd
ln -s "$PWD/integrations/omarchy" ~/.config/omarchy/plugins/omnilink.phone
omarchy-shell shell rescanPlugins
omarchy plugin enable omnilink.phone --section right --before omarchy.bluetooth
```

`omnilinkd status` prints the same information as JSON for other bars and scripts, e.g. `{"class":"charging","percentage":55,"text":"󰄜 55%󱐋","tooltip":"Pixel: 55%, charging","phones":[{"id":"…","name":"Pixel","connected":true,"percentage":55,"charging":true,"clipboard":true}]}`. After changing the plugin's QML, run `omarchy-restart-shell`: the shell does not notice edits behind the symlink. `omarchy plugin disable omnilink.phone` removes the widget.

## Layout

| Path | Contents |
| --- | --- |
| `protocol/schemas/` | OmniLink Protocol (OLP) `.proto` files, the source of truth |
| `protocol/testdata/` | Golden encodings shared by the Rust and Kotlin tests |
| `desktop/` | Rust workspace: `olp` (generated protocol crate), `omnilinkd` (daemon and its library) |
| `desktop/app/` | Desktop app (C++ and Qt Quick, a D-Bus client of the daemon) |
| `desktop/integrations/omarchy/` | Omarchy shell bar widget |
| `packages/` | systemd user service, launcher entries and icons |
| `android/` | Android companion app (Kotlin, Jetpack Compose) |

## Prerequisites

- Rust (stable, edition 2024), `protoc`, and a C compiler (for the TLS library's crypto backend)
- For the desktop app: Qt 6.6 or newer with Qt Quick (`qmake6`, `make`, a C++17 compiler)
- A JDK supported by Gradle 9.5 and the Android SDK with platform 37.1 (`ANDROID_HOME` set, or `android/local.properties`)

## Build and test

```bash
# Linux
cd desktop
cargo test
cargo run -p omnilinkd

# Android
cd android
./gradlew testDebugUnitTest assembleDebug
```

The Android tests include `SliceTest`, which drives the real daemon binary; build the desktop side first or those tests skip themselves.

After an intended schema change, regenerate the golden file from the Rust side and re-run both test suites:

```bash
cd desktop && OLP_UPDATE_GOLDEN=1 cargo test -p olp
```
