# Changelog

OmniLink follows [semantic versioning](https://semver.org/). Between releases, every change on `main` ships in the daily `nightly` pre-release.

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
