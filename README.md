# OmniLink

Secure, local-first integration between a Linux computer and an Android phone: discovery, pairing, file sharing, synchronization and remote control, with no account or cloud service. Omarchy / Arch Linux is the first-class desktop target.

A phone and a computer on the same network find each other, pair by comparing a 6-digit code, and stay connected over mutually authenticated TLS 1.3 with the phone app closed. Nothing leaves your network.

**Using it:** the [user guide](docs/user-guide.md). **What changed:** [CHANGELOG.md](CHANGELOG.md). **Security model and reporting:** [SECURITY.md](SECURITY.md).

## What works today

| Feature | Phone | Desktop |
| --- | --- | --- |
| Discovery, pairing, reconnect, unpairing | mDNS, QR code or IP address, 6-digit code | `omnilinkd pair`, notification, desktop app |
| Phone battery and connection | sent while connected | Omarchy bar widget, desktop app, `omnilinkd status` |
| Low phone battery | | a notification at 15%, once until the phone charges |
| Clipboard sync, both ways (opt-in) | send from notification, tile or share menu | follows the clipboard, skips passwords, pauses while locked |
| Links, both ways | "Open on computer" in the share menu | `omnilinkd send-link`, bar popup |
| Files, both ways, resumable | share menu, Files page, progress with Cancel | drag and drop, `send-file`, lands in Downloads, progress in the Omarchy bar |
| New photos as you take them (opt-in) | camera photos only, catches up after being away | saved in Pictures/OmniLink |
| Browse the phone's photos (allowed per computer on the phone) | newest first, as small previews | desktop app: a page of thumbnails; click one to save it in Pictures/OmniLink |
| Send the last screenshot | lands in Download/OmniLink | bar popup, desktop app, `send-screenshot` |
| Phone notifications on the desktop (opt-in) | per-app exclusions | dismiss, press buttons and type replies; hidden while locked |
| Calls and SMS | incoming calls with Answer and Decline (through phone notifications); sending SMS allowed per computer, off by default | desktop app, `omnilinkd send-sms NUMBER TEXT` |
| Media control (opt-in) | media notification and lock-screen controls | any MPRIS player |
| Media paused during calls (opt-in) | phone or VoIP calls, Android 12+, no permission | pauses what plays, resumes it after |
| Find my phone | rings at full alarm volume, even on silent, Stop on the lock screen | bar popup, desktop app, `omnilinkd ring` |
| Remote touchpad and presentation remote (allowed per phone on the desktop) | touchpad gestures, slides with buttons or volume keys | wlroots compositors (Hyprland, Sway); the bar shows when a phone is in control |
| AI agent usage on the phone (opt-in) | limits, reset times, pace and balances of the computer's AI agents, plus a home-screen widget | from Omarchy's agents panel; numbers only, never account details |
| AI agent tasks from the phone (allowed per phone on the desktop) | type a prompt, or share text, and it opens in your default agent on the computer | Omarchy (`omarchy agent prompt`); the bar shows while a task from the phone runs |
| Computer status on the phone (opt-in) | battery, charging and lock state, plus a home-screen widget | any Linux computer; no battery shows as such |
| Phone as a microphone | started on the phone, Stop in its notification | a PipeWire source "<phone> (OmniLink)"; the bar shows it is on |
| Phone as a webcam | started on the phone, front or back camera, upright or sideways | the v4l2loopback camera "OmniLink" (set up once, below); the bar shows it is on |
| Phone screen mirroring | started on the phone, Android asks each time; watch only | a window with the phone's screen (`ffplay`, part of ffmpeg); closing it stops sharing |
| Presence lock (opt-in, desktop app) | | locks the computer a minute after the phone leaves; never unlocks |
| Omarchy menu and launcher | | a Phone submenu in Super+Space: ring, send, pair, open the app |
| Keybindings (Omarchy) | | Super+Ctrl+Alt+P ring, +I last screenshot, +V copied link, +A pick a file |

The full backlog with statuses is section 20 of [docs/project-plan.md](docs/project-plan.md). Ideas for after the first release, open to volunteers, are in [docs/future-features.md](docs/future-features.md).

### Ideas that would be cool (not picked yet)

- A phone keyboard for the desktop, and a presentation remote with a laser pointer.
- Desktop to desktop (two Omarchy machines sharing clipboard and files).
- "Find my phone" from the lock screen.
- Sandboxed third-party plugins (6.1).

Add yours to the plan's backlog as `candidate` in a PR, or open an issue.

## Install

**pacman repository** (Arch, Omarchy). OmniLink's own signed repository `[omnilink]` gets a new `omnilink-git` with every nightly and every release. Set it up once:

```bash
curl -fsSL https://slixx2000.github.io/OmniLink/omnilink.asc -o /tmp/omnilink.asc
sudo pacman-key --add /tmp/omnilink.asc
sudo pacman-key --lsign-key 70E8054A1878C2A4E85E44C5435D2010A3A2CD05   # OmniLink's packaging key
sudo tee -a /etc/pacman.conf <<'EOF'

[omnilink]
SigLevel = Required DatabaseRequired
Server = https://slixx2000.github.io/OmniLink/$arch
EOF
sudo pacman -Syu omnilink-git
omnilink-setup
```

Before adding the key, `gpg --show-keys /tmp/omnilink.asc` should show the fingerprint `70E8054A1878C2A4E85E44C5435D2010A3A2CD05`, the same as in this README. Updates then come with every `sudo pacman -Syu`; restart the daemon afterwards with `systemctl --user restart omnilink`. The five newest packages stay in the repository, so `sudo pacman -U https://slixx2000.github.io/OmniLink/x86_64/<file>` can go back one. To remove it all: `omnilink-setup --remove`, `sudo pacman -R omnilink-git`, delete the `[omnilink]` block from `/etc/pacman.conf`, and `sudo pacman-key --delete 70E8054A1878C2A4E85E44C5435D2010A3A2CD05`.

**AUR** (once published): `yay -S omnilink-bin` (the nightly, prebuilt) or `yay -S omnilink-git` (builds `main`), then `omnilink-setup` as below.

**Arch package.** The nightly release also has `omnilink-git-*.pkg.tar.zst`, or build it from a checkout with `cd packages/arch && makepkg -si` (it builds the committed `HEAD`). Then, as your user, `omnilink-setup`: it starts the daemon (the systemd user service) and, on Omarchy, adds the bar widget, the Phone menu and the keybindings. To uninstall, run `omnilink-setup --remove` first, then `sudo pacman -R omnilink-git`; paired phones stay in `~/.local/share/omnilink` until you delete it.

**From a release.** The [nightly release](../../releases/tag/nightly) is rebuilt from `main` once a day when it has changed: `omnilink.apk` for the phone (signed with OmniLink's release key, SHA-256 `80:6E:C9:99:0A:8E:79:4E:5B:1E:AE:61:AF:7B:4B:BB:AE:B6:84:FA:FD:6F:1A:A3:F0:3F:A4:70:F0:30:4E:6A`; a nightly from before 2026-12-10 was debug-signed, so uninstall it once and pair again) and `omnilink-linux-x86_64.tar.gz` (built on Arch) for the computer:

```bash
mkdir -p ~/.local/share/omnilink
tar -xzf omnilink-linux-x86_64.tar.gz -C ~/.local/share/omnilink --strip-components=1
~/.local/share/omnilink/bin/install
```

**From source**, for development: clone, install the [prerequisites](#prerequisites), then `bin/install` (builds the daemon and the desktop app, links them into `~/.local/bin`, starts the systemd user service, adds the launcher entries, icons and the Omarchy bar widget). Build the phone app with `cd android && ./gradlew assembleDebug`.

`bin/install --remove` undoes either of those for your user.

**Webcam (optional).** The phone's camera appears through the v4l2loopback kernel module, which needs root once. On Omarchy:

```bash
sudo pacman -S linux-omarchy-v4l2loopback   # elsewhere: v4l2loopback-dkms
echo 'options v4l2loopback exclusive_caps=1 card_label=OmniLink' | sudo tee /etc/modprobe.d/omnilink.conf
echo v4l2loopback | sudo tee /etc/modules-load.d/omnilink.conf
sudo modprobe v4l2loopback
```

With `exclusive_caps=1`, apps list the camera only while a phone streams to it. The daemon also needs `ffmpeg`.

Either way, then open **Pair a phone (OmniLink)** from the launcher, or run `omnilinkd pair`, and pair from the phone app. With `ufw` on, allow the port: `sudo ufw allow 47821/tcp comment OmniLink`.

Working on OmniLink? Read [CONTRIBUTING.md](CONTRIBUTING.md): branches, pull requests, and working with Claude Code.

See [docs/protocol.md](docs/protocol.md) for the protocol as implemented.

## Using it from the terminal

The commands below use `cargo run` from `desktop/`; after `bin/install`, `omnilinkd` works the same way.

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

## Prerequisites

- Rust (stable, edition 2024), `protoc`, and a C compiler (for the TLS library's crypto backend)
- For the desktop app: Qt 6.6 or newer with Qt Quick (`qmake6`, `make`, a C++17 compiler)
- A JDK supported by Gradle 9.5 and the Android SDK with platform 37.1 (`ANDROID_HOME` set, or `android/local.properties`)

On Arch / Omarchy: `sudo pacman -S --needed base-devel rust protobuf qt6-base qt6-declarative jdk21-openjdk`, plus the Android SDK (Android Studio, or `android-sdk` from the AUR) for the phone app.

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

## License

MIT, see [LICENSE](LICENSE).
