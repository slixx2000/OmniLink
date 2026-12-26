# Developing OmniLink

How to build OmniLink from source, run it from a checkout, and test it. Using OmniLink is in the [README](../README.md) and the [user guide](user-guide.md); how we work together (branches, pull requests, Claude Code) is in [CONTRIBUTING.md](../CONTRIBUTING.md); the protocol as implemented is [protocol.md](protocol.md); scope and the feature backlog are in [project-plan.md](project-plan.md) (section 20).

## Prerequisites

- Rust (stable, edition 2024), `protoc`, and a C compiler (for the TLS library's crypto backend)
- For the desktop app: Qt 6.6 or newer with Qt Quick (`qmake6`, `make`, a C++17 compiler)
- A JDK supported by Gradle 9.5 and the Android SDK with platform 37.1 (`ANDROID_HOME` set, or `android/local.properties`)

On Arch / Omarchy: `sudo pacman -S --needed base-devel rust protobuf qt6-base qt6-declarative jdk21-openjdk`, plus the Android SDK (Android Studio, or `android-sdk` from the AUR) for the phone app.

## Install from a checkout

Clone, install the prerequisites, then `bin/install`: it builds the daemon and the desktop app, links them into `~/.local/bin`, starts the systemd user service, and adds the launcher entries, icons and, on Omarchy, the bar widget, the Phone menu and the keybindings. Run it again after pulling to rebuild and restart; `bin/install --remove` undoes it. Build the phone app with `cd android && ./gradlew assembleDebug` and install `android/app/build/outputs/apk/debug/app-debug.apk`.

To build the Arch package from the committed `HEAD` instead: `cd packages/arch && makepkg -si`, then `omnilink-setup` as your user (it removes a checkout install's `~/.local` links). The nightly release, the AUR packages (`packages/aur/`) and the signed pacman repository (`gh-pages`, filled by the release workflow's `pacman` job through `packages/arch/repo`) are all built by `.github/workflows/release.yml`.

## Build and test

```bash
# Linux
cd desktop
cargo test
cargo run -p omnilinkd

# Android
cd android
./gradlew testDebugUnitTest assembleDebug lintDebug
```

The Android tests include `SliceTest`, which drives the real daemon binary; build the desktop side first or those tests skip themselves.

After an intended schema change, regenerate the golden file from the Rust side and re-run both test suites:

```bash
cd desktop && OLP_UPDATE_GOLDEN=1 cargo test -p olp
```

## Running from a checkout

The commands below use `cargo run` from `desktop/`; after `bin/install`, `omnilinkd` works the same way (the [README](../README.md#from-the-terminal) lists the commands).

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
cargo run -p omnilinkd -- ring                              # find my phone: ring it (--stop stops it)
```

`send-link` talks to the running daemon. With several phones connected, add the phone's id (a prefix from `devices` is enough) after the URL. Links shared from the phone open in the default browser, unless the screen is locked. Only `http` and `https` links up to 8 KiB are accepted either way.

`send-file` and `send-screenshot` take the same optional id and wait until the phone has the file. The screenshot is the newest file in `$OMASNAP_SCREENSHOT_DIR`, else `$OMARCHY_SCREENSHOT_DIR`, else `Screenshots` in your XDG pictures folder (`~/Pictures/Screenshots`, where Omarchy saves them). Files from a paired phone are accepted automatically into your download folder (`$XDG_DOWNLOAD_DIR`, else the one in `~/.config/user-dirs.dirs`, else `~/Downloads`), never overwriting a file, and announced in a notification with **Open** and **Show**.

### Run it as a service

The daemon is meant to run as a systemd user service tied to the graphical session (`packages/systemd/omnilink.service`). `bin/install` sets this up; by hand, for a development install that runs the binary from this checkout:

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

Open **Pair a phone (OmniLink)** from the app launcher, or run `omnilinkd pair`. Either turns pairing mode on in the running daemon until one phone pairs or 2 minutes pass, and shows a QR code for the phone to scan (with `qrencode` installed, as on Omarchy) and the computer's addresses for connecting by hand. When the phone asks, a notification "Pair with <phone>?" shows a 6-digit code: choose **Accept** only if the phone shows the same code (closing the notification rejects). "Paired with <phone>" confirms it. To add the launcher entry and OmniLink's icon (used by the entry and the notifications):

```bash
ln -s "$(git rev-parse --show-toplevel)/packages/desktop-entry/omnilink-pair.desktop" ~/.local/share/applications/
mkdir -p ~/.local/share/icons/hicolor/scalable/apps
ln -s "$(git rev-parse --show-toplevel)"/packages/icons/hicolor/scalable/apps/omnilink*.svg ~/.local/share/icons/hicolor/scalable/apps/
gtk-update-icon-cache -q ~/.local/share/icons/hicolor 2>/dev/null || true   # only matters if that theme directory has a cache
```

Other programs can drive pairing over D-Bus: `SetPairing`, the `PairingRequested` signal answered with `AnswerPairing`, and `PairingEnded`.

On the phone, install `android/app/build/outputs/apk/debug/app-debug.apk`, open OmniLink, and tap **Pair** next to the computer under "Nearby". If it is not listed (some networks block discovery), tap **Scan QR code** (or scan it with the camera app), or type the computer's IP address under "Connect by address". The daemon listens on TCP port 47821. With `ufw` (the default on Omarchy) allow it. Every connection is TLS and only paired phones get any service, so allowing it from any network is reasonable; restrict it to your LAN ranges if you prefer:

```bash
sudo ufw allow 47821/tcp comment OmniLink
```

## Desktop app

`desktop/app` is OmniLink's window (`omnilink`): your paired phones with their connection, battery and clipboard sync, updating live; a phone's id, sending it a link or a file (choose one, drop it on the phone's card or page, or send the last screenshot, with progress), and unpairing it; pairing a new phone (a 2-minute window with a countdown, a QR code to scan, the computer's addresses for connecting by hand, and the 6-digit code to compare, answerable here or in the notification); the built-in plugins; and this computer's name and id. It is only a view of the daemon over D-Bus: closing it changes nothing, and when the daemon is not running it says how to start it and picks it up once it does. On Omarchy it follows the current theme; elsewhere it uses OmniLink's own colours. The phone app takes the same theme from the computer it is connected to (Settings, "Match the computer's theme").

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

`desktop/integrations/omarchy` is an Omarchy shell plugin (`omnilink.phone`) that shows OmniLink's chameleon and the connected phone's battery in the bar, dims it while the phone is out of reach, and hides it when the daemon is not running or nothing is paired. A click opens a popup in Omarchy's style with the phone's state, battery and clipboard sync, and three actions: **Pair a phone**, **Send a link** (type or paste a link, Enter sends it to the phone) and **Send screenshot** (the newest one). Battery and transfer meters are drawn as the chameleon's tongue; the widget's `tongueMeters` setting (`"tongueMeters": false` in its `shell.json` entry) makes them plain bars, as the switches under Settings do in the desktop and phone apps. `omarchy-shell omnilink.phone toggle` opens it from a script or key binding. It runs `omnilinkd status`, so the binary must be on the shell's `PATH` (`~/.local/bin` is):

```bash
cd desktop && cargo build
ln -s "$PWD/target/debug/omnilinkd" ~/.local/bin/omnilinkd
ln -s "$PWD/integrations/omarchy" ~/.config/omarchy/plugins/omnilink.phone
omarchy-shell shell rescanPlugins
omarchy plugin enable omnilink.phone --section right --before omarchy.bluetooth
```

`omnilinkd status` prints the same information as JSON for other bars and scripts, e.g. `{"class":"charging","percentage":55,"text":"󰄜 55%󱐋","tooltip":"Pixel: 55%, charging","phones":[{"id":"…","name":"Pixel","connected":true,"percentage":55,"charging":true,"clipboard":true}]}`. After changing the plugin's QML, run `omarchy-restart-shell`: the shell does not notice edits behind the symlink. `omarchy plugin disable omnilink.phone` removes the widget.

## Keybindings

On Omarchy, `bin/install` adds four Hyprland bindings (`packages/hypr/omnilink.lua`, linked to `~/.config/hypr/omnilink.lua` and loaded by one line it appends to `~/.config/hypr/bindings.lua`):

| Keys | Does |
| --- | --- |
| Super + Ctrl + Alt + P | Ring the phone (find my phone) |
| Super + Ctrl + Alt + I | Send the last screenshot to the phone |
| Super + Ctrl + Alt + V | Send the copied link to the phone |
| Super + Ctrl + Alt + A | Pick a file and send it to the phone |

Each shows the result as a notification. To change a key, edit `~/.config/hypr/omnilink.lua` (or copy it and point the `require` line at your copy); to remove them all, delete the `pcall(require, "hypr.omnilink")` line from `bindings.lua`.

## Omarchy menu

On Omarchy, `bin/install` adds a **Phone** submenu to the Omarchy menu (Super+Space): Ring phone, Send screenshot, Send a file, Send copied link (shown while a phone is connected), Pair a phone and Open OmniLink. Typing in Super+Space finds them from the top level too ("ring", "screenshot"). The rows live in your `~/.config/omarchy/extensions/omarchy-menu.jsonc` between `>>> OmniLink` and `<<< OmniLink` markers, which `bin/install` replaces on every run; delete that block to remove them. Results show as notifications, like the keybindings.

## Layout

| Path | Contents |
| --- | --- |
| `protocol/schemas/` | OmniLink Protocol (OLP) `.proto` files, the source of truth |
| `protocol/testdata/` | Golden encodings shared by the Rust and Kotlin tests |
| `desktop/` | Rust workspace: `olp` (generated protocol crate), `omnilinkd` (daemon and its library) |
| `desktop/app/` | Desktop app (C++ and Qt Quick, a D-Bus client of the daemon) |
| `desktop/integrations/omarchy/` | Omarchy shell bar widget |
| `packages/` | systemd user service, launcher entries, icons, Hyprland keybindings |
| `bin/install` | Per-user install from a checkout or a release archive |
| `android/` | Android companion app (Kotlin, Jetpack Compose) |

## Ideas that would be cool (not picked yet)

- A phone keyboard for the desktop, and a presentation remote with a laser pointer.
- Desktop to desktop (two Omarchy machines sharing clipboard and files).
- "Find my phone" from the lock screen.
- Sandboxed third-party plugins (6.1).

Add yours to the plan's backlog as `candidate` in a PR, or open an issue.
