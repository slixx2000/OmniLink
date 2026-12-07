# OmniLink

Secure, local-first integration between a Linux computer and an Android phone: discovery, pairing, file sharing, synchronization and remote control, with no account or cloud service. Omarchy / Arch Linux is the first-class desktop target.

**Status:** Phase 2 (first useful features). A phone and a computer find each other, pair by comparing a 6-digit code and stay connected over an encrypted link, with the app closed. Built on that: the phone's battery in the Omarchy bar, opt-in clipboard sync in both directions, and sending links either way. See [docs/project-plan.md](docs/project-plan.md) for the plan and feature backlog, and [docs/protocol.md](docs/protocol.md) for the protocol as implemented.

## Try it

On the computer:

```bash
cd desktop
cargo run -p omnilinkd -- --pair      # prints a code when a phone asks to pair; answer y if it matches
cargo run -p omnilinkd                # normal run, no new pairings accepted
cargo run -p omnilinkd -- devices     # list paired devices
cargo run -p omnilinkd -- unpair ID   # revoke one (an id prefix is enough)
cargo run -p omnilinkd -- status      # phone connection and battery, as JSON
cargo run -p omnilinkd -- send-link https://example.com/   # offer a link on the connected phone
```

`send-link` talks to the running daemon. With several phones connected, add the phone's id (a prefix from `devices` is enough) after the URL. Links shared from the phone open in the default browser, unless the screen is locked. Only `http` and `https` links up to 8 KiB are accepted either way.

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

After rebuilding, `systemctl --user restart omnilink`. Logs: `journalctl --user -u omnilink`. To pair a new phone while the service runs, there is no desktop UI yet: either stop the service and run `omnilinkd --pair` in a terminal, or use D-Bus (`busctl --user call dev.omnilink.Daemon /dev/omnilink/Daemon dev.omnilink.Daemon1 SetPairing b true`, then answer the `PairingRequested` signal with `AnswerPairing`).

On the phone, install `android/app/build/outputs/apk/debug/app-debug.apk`, open OmniLink, and tap **Pair** next to the computer under "Nearby". If it is not listed (some networks block discovery), type the computer's IP address under "Connect by address". The daemon listens on TCP port 47821. With `ufw` (the default on Omarchy) allow it from your local network; discovery often hands the phone an IPv6 link-local address, so both rules are needed:

```bash
sudo ufw allow from 192.168.0.0/24 to any port 47821 proto tcp   # use your own subnet
sudo ufw allow from fe80::/10 to any port 47821 proto tcp
```

## Phone status in the Omarchy bar

`desktop/integrations/omarchy` is an Omarchy shell plugin (`omnilink.phone`) that shows the connected phone and its battery in the bar, dims it while the phone is out of reach, and hides it when the daemon is not running or nothing is paired. It runs `omnilinkd status`, so the binary must be on the shell's `PATH` (`~/.local/bin` is):

```bash
cd desktop && cargo build
ln -s "$PWD/target/debug/omnilinkd" ~/.local/bin/omnilinkd
ln -s "$PWD/integrations/omarchy" ~/.config/omarchy/plugins/omnilink.phone
omarchy-shell shell rescanPlugins
omarchy plugin enable omnilink.phone --section right --before omarchy.bluetooth
```

`omnilinkd status` prints the same information as JSON for other bars and scripts, e.g. `{"class":"charging","percentage":55,"text":"󰄜 55%󱐋","tooltip":"Pixel: 55%, charging"}`. `omarchy plugin disable omnilink.phone` removes the widget.

## Layout

| Path | Contents |
| --- | --- |
| `protocol/schemas/` | OmniLink Protocol (OLP) `.proto` files, the source of truth |
| `protocol/testdata/` | Golden encodings shared by the Rust and Kotlin tests |
| `desktop/` | Rust workspace: `olp` (generated protocol crate), `omnilinkd` (daemon and its library) |
| `desktop/integrations/omarchy/` | Omarchy shell bar widget |
| `android/` | Android companion app (Kotlin, Jetpack Compose) |

## Prerequisites

- Rust (stable, edition 2024), `protoc`, and a C compiler (for the TLS library's crypto backend)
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
