# Security

## Reporting a vulnerability

Please report privately through GitHub: the repository's **Security** tab, **Report a vulnerability**. Do not open a public issue for a security problem. Say what an attacker needs (a device on the same network, a paired phone, an app on the phone, a program on the computer), what they get, and how to reproduce it. We aim to answer within a week.

OmniLink is pre-release software maintained by two people; only the latest nightly is supported.

## What OmniLink protects, and from whom

OmniLink connects one person's phone and computer over their local network. No account, cloud service or internet connection is involved.

| Who | What they can do |
| --- | --- |
| Anyone on the network | See that a computer runs OmniLink (its name, device id and, while pairing mode is on, that it is ready to pair: mDNS). Open a TLS connection and send a pairing request while pairing mode is on. Nothing else: every service needs a paired device. |
| A device you are pairing | Becomes trusted only after you compare the same 6-digit code on both screens and accept on both. The code is a commit-then-reveal short authentication string over both certificates, so a device in the middle has one chance in a million per attempt. |
| A paired phone | Whatever you turned on for it. Features that act on the computer are off by default and allowed per phone on the computer (remote input, agent tasks); an agent task also waits for you to choose **Run** on the computer. Clipboard, notifications and media are opt-in on the phone. Files it sends are saved in Downloads without asking. Links it shares open in the browser unless the screen is locked. |
| A paired computer | Whatever you allowed for it on the phone (SMS, photo browsing, clipboard, notifications, media). It cannot start the camera, microphone or screen sharing: those start only on the phone, with a visible notification. |
| Another app on the phone | Can offer something to OmniLink's share targets; OmniLink asks before anything leaves the phone. |
| A program running as you on the computer | Everything the daemon's D-Bus API offers, including turning pairing mode on and accepting a request. That is the same trust as your own account: such a program could already read your files. |

Revoking a device (on either side) ends its live connections, transfers and streams at once, and it is refused afterwards.

## How

- Every device has a self-signed certificate; its id is the SHA-256 of that certificate. Connections are TLS 1.3 only, with both sides authenticated (rustls on the computer, Conscrypt on Android). TLS accepts any certificate, and trust is decided right after by looking the peer's id up in the paired list. Unpaired peers get only the pairing exchange.
- The phone's key lives in the AndroidKeyStore and cannot be exported. The computer's key is a file in `~/.local/share/omnilink` readable only by you.
- The daemon never runs as root and starts other programs with argument lists, never through a shell.
- Limits on unpaired connections, message size, pairing requests, rates and disk space keep a hostile device from taking the daemon down.

The protocol is described in [docs/protocol.md](docs/protocol.md).
