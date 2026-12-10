# Changelog

OmniLink follows [semantic versioning](https://semver.org/). Until 0.1.0 is tagged, every change ships in the daily `nightly` pre-release.

## Unreleased (0.1.0)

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
