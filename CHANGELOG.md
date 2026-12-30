# Changelog

OmniLink follows [semantic versioning](https://semver.org/). Between releases, every change on `main` ships in the daily `nightly` pre-release.

## 0.4.0 (2026-12-30)

Works with phones and computers on 0.1.0 to 0.3.0: the protocol version is unchanged. Update both sides for images on the clipboard: an older one saves a copied image with its downloads instead.

### New
- Images on the clipboard, both ways: copy an image on the computer and paste it on the phone, or send the one on the phone's clipboard with Send clipboard (PNG, JPEG, WebP and GIF up to 32 MiB). It comes with clipboard sync, so if that is on, images you copy on the computer now go to the phone too. By @kaps10000.
- Screenshots to clipboard: with this tile on, each screenshot you take on the phone goes straight to the computer's clipboard while it is connected. Opt-in per computer. By @kaps10000.

### Fixed
- The Omarchy bar widget no longer waits forever for a stuck `omnilinkd`, or fills the shell's memory with its output.
- Links sent to the phone from the bar popup, the Omarchy menu and the key binding no longer show in the process list, where other programs could read a private token in them. `omnilinkd send-link -` reads the link from standard input.

## 0.3.0 (2026-12-28)

Works with phones and computers on 0.1.0 and 0.2.0: the protocol version is unchanged, and each side turns off what the other does not have yet.

### New
- Living wallpaper: the computer's Omarchy wallpaper on the phone, moving if it moves there, behind the app and as Android's live wallpaper for the home and lock screen. It changes with the computer's. Opt-in per computer, over Wi-Fi only.
- Agent alerts: the phone tells you when a coding agent running in [Herdr](https://herdr.dev) is blocked or has finished, and lists the agents. Opt-in per computer; choose which alerts, the shortest run and the projects to mute.
- Phone notifications the computer missed while the phone was away are sent when it is back, and those that arrived behind a locked screen show in full after unlocking.

### Fixed
- The connection no longer drops every time the phone sleeps. A phone that goes out of range is noticed up to a minute later than before, so the presence lock can lock that much later too.
- Turning on Photos could send photos taken before it was on.
- Away from home the phone no longer wakes its mobile radio to look for the computer.
- Forwarding a chat notification on Android 10 could fail.

## 0.2.0 (2026-12-21)

Works with phones and computers on 0.1.0: the protocol version is unchanged, and each side turns off what the other does not have yet.

### New
- Workspace map: the computer's Hyprland workspaces and windows on the phone, to focus, move, float, fullscreen or close them (rides on remote input).
- Gesture shortcuts: three- and four-finger swipes, pinches and drawn shapes on the touchpad run actions on the computer, set in `~/.config/omnilink/gestures.conf`.
- Theme from a photo: take or pick a photo on the phone and it becomes the computer's Omarchy theme and wallpaper.
- Flick to send: fling a file off the phone; the bar's chameleon catches it.
- Dictation: speak to the phone and the words are typed where the computer's cursor is, recognized on the phone itself.
- The computer's battery and lock state on the phone, with a home-screen widget.
- Search for features from the phone's home screen.
- The desktop app has a terminal look and a chat-style SMS pane.

### Fixed
- Dictation: every phrase after the first no longer comes out as gibberish on Hyprland; the phone says when the microphone is blocked and offers its settings; stopping is felt on more phones.

### Install
- A signed pacman repository, `[omnilink]` at https://slixx2000.github.io/OmniLink/, so Arch and Omarchy update OmniLink with `pacman -Syu` (see the README).
- The README is now the user's guide to installing, with the firewall as its own step (TCP 47821, which `ufw` blocks); building and developing moved to `docs/development.md`.

## 0.1.0 (2026-12-10)

First public version: a Linux computer and an Android phone (10 or newer) on the same network.

### Connection
- Discovery over mDNS, with computers ready to pair listed first; QR code and address as fallbacks.
- Pairing by comparing a 6-digit code on both screens; mutually authenticated TLS 1.3; automatic reconnect, also after a network change; unpairing from either side.

### Features
- Phone battery on the computer, and a low battery notification.
- Clipboard sync both ways, skipping passwords and pausing while the computer is locked.
- Files both ways (resumable), the last screenshot, new camera photos, and browsing the phone's photos from the computer.
- Links both ways.
- Phone notifications on the computer, with dismissing, buttons and typed replies; incoming calls; sending SMS from the computer.
- Media control from the phone, and media paused during calls.
- Find my phone.
- Remote touchpad and presentation remote (wlroots compositors).
- Presence lock: the computer locks a minute after the phone leaves.
- AI agent usage on the phone, and agent tasks from the phone (confirmed on the computer).
- The phone as a microphone, a webcam, and screen mirroring.

### Desktop
- The `omnilinkd` service with a D-Bus API and command line; a Qt Quick desktop app; on Omarchy, a bar widget, a Phone menu, keybindings, and the phone app following the computer's theme.
- Arch package and AUR packages (`omnilink-bin`, `omnilink-git`).

### Security
- Hardening from the pre-release review: limits on unpaired connections and pairing requests, revocation ending streams and transfers, shares from other phone apps confirmed, agent tasks confirmed. See [SECURITY.md](SECURITY.md).

### Upgrading
- The phone app is now signed with the release key. An install from a nightly before 2026-12-10 must be uninstalled once, then paired again.
