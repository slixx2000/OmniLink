# OmniLink

Your Android phone and your Linux computer, linked over your own network: files, links, clipboard, notifications, media control, find my phone, and the phone as a touchpad, webcam or microphone. No account, no cloud, nothing leaves your network. Omarchy and Arch Linux come first; other Linux desktops work too.

The phone and the computer find each other, pair once by comparing a 6-digit code, and stay connected over mutually authenticated TLS 1.3, with the phone app closed.

**Using it:** the [user guide](docs/user-guide.md). **Building it or working on it:** [docs/development.md](docs/development.md). **Security:** [SECURITY.md](SECURITY.md). **What changed:** [CHANGELOG.md](CHANGELOG.md).

## What works today

| Feature | Phone | Desktop |
| --- | --- | --- |
| Discovery, pairing, reconnect, unpairing | mDNS, QR code or IP address, 6-digit code | `omnilinkd pair`, notification, desktop app |
| Phone battery and connection | sent while connected | Omarchy bar widget, desktop app, `omnilinkd status` |
| Low phone battery | | a notification at 15%, once until the phone charges |
| Clipboard sync, both ways (opt-in) | text and images; send from notification, tile or share menu | follows the clipboard, skips passwords, pauses while locked |
| Screenshots to the clipboard (opt-in, one tile) | each new screenshot goes by itself, no tap | lands on the clipboard, ready to paste |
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
| Agent replies on the phone (4.14) | ask by typing, speaking or sharing, pick the AI, and the answer (or the file you asked for) comes back to the phone | any program named `omnilink-reply-agent` on the computer |
| Agent alerts on the phone (opt-in) | a notification when a coding agent on the computer is blocked or has finished, and a list of the agents | from [Herdr](https://herdr.dev); name, project, state and time only, and the phone can only look |
| The computer's wallpaper on the phone (opt-in) | moving if it moves there, behind the app and as Android's live wallpaper; changes with the computer's | Omarchy |
| Computer status on the phone (opt-in) | battery, charging and lock state, plus a home-screen widget | any Linux computer; no battery shows as such |
| Phone as a microphone | started on the phone, Stop in its notification | a PipeWire source "<phone> (OmniLink)"; the bar shows it is on |
| Phone as a webcam | started on the phone, front or back camera, upright or sideways | the v4l2loopback camera "OmniLink" (set up once, below); the bar shows it is on |
| Phone screen mirroring | started on the phone, Android asks each time; watch only | a window with the phone's screen (`ffplay`, part of ffmpeg); closing it stops sharing |
| Presence lock (opt-in, desktop app) | | locks the computer a minute after the connection to the phone is lost (up to two and a half after it goes out of range); never unlocks |
| Omarchy menu and launcher | | a Phone submenu in Super+Space: ring, send, pair, open the app |
| Keybindings (Omarchy) | | Super+Ctrl+Alt+P ring, +I last screenshot, +V copied link, +A pick a file |

The full backlog with statuses is section 20 of [docs/project-plan.md](docs/project-plan.md). Ideas for after the first release, open to volunteers, are in [docs/future-features.md](docs/future-features.md).

## Install

You need three things: OmniLink on the computer, the port open in the firewall, and the app on the phone.

### 1. The computer

**Arch and Omarchy: the pacman repository** (recommended; updates come with `pacman -Syu`). Once:

```bash
curl -fsSL https://slixx2000.github.io/OmniLink/omnilink.asc -o /tmp/omnilink.asc
gpg --show-keys /tmp/omnilink.asc       # must show 70E8054A1878C2A4E85E44C5435D2010A3A2CD05
sudo pacman-key --add /tmp/omnilink.asc
sudo pacman-key --lsign-key 70E8054A1878C2A4E85E44C5435D2010A3A2CD05
sudo tee -a /etc/pacman.conf <<'EOF'

[omnilink]
SigLevel = Required DatabaseRequired
Server = https://slixx2000.github.io/OmniLink/$arch
EOF
sudo pacman -Syu omnilink-git
omnilink-setup                          # as yourself, not root
```

`omnilink-setup` starts OmniLink's background service and, on Omarchy, adds the bar widget, the Phone menu and the keybindings. After each update (`sudo pacman -Syu`), `systemctl --user restart omnilink`. The repository keeps the last five builds, so `sudo pacman -U https://slixx2000.github.io/OmniLink/x86_64/<file>` goes back one.

**AUR** (once published): `yay -S omnilink-bin`, then `omnilink-setup`.

**Other distributions:** take `omnilink-linux-x86_64.tar.gz` from the [nightly release](../../releases/tag/nightly) (built on Arch, so it needs Qt 6.6 or newer):

```bash
mkdir -p ~/.local/share/omnilink
tar -xzf omnilink-linux-x86_64.tar.gz -C ~/.local/share/omnilink --strip-components=1
~/.local/share/omnilink/bin/install
```

### 2. The firewall

**Most "the phone can't find or reach my computer" problems are this.** OmniLink listens on **TCP port 47821**, and a firewall that blocks incoming connections (Omarchy turns on `ufw`) stops the phone from pairing or connecting. Allow it once:

```bash
sudo ufw allow 47821/tcp comment OmniLink                                          # ufw (Omarchy, Ubuntu)
sudo firewall-cmd --permanent --add-port=47821/tcp && sudo firewall-cmd --reload  # firewalld (Fedora)
```

Every connection is encrypted and only paired phones get any service, so allowing it from any network is reasonable; restrict it to your home network's range if you prefer. Finding the computer automatically also needs mDNS (UDP 5353), which `ufw` allows by default; on a network or firewall that blocks it, connect by QR code or address instead (below).

### 3. The phone

On the phone, download `omnilink.apk` from the [nightly release](../../releases/tag/nightly) and open it (Android asks once to allow installing apps from your browser). Android 10 or newer. The APK is signed with OmniLink's release key, SHA-256 `80:6E:C9:99:0A:8E:79:4E:5B:1E:AE:61:AF:7B:4B:BB:AE:B6:84:FA:FD:6F:1A:A3:F0:3F:A4:70:F0:30:4E:6A`. A nightly from before 2026-12-10 was signed differently: uninstall it once and pair again.

### 4. Pair

1. On the computer, open **Pair a phone (OmniLink)** from the app launcher, or run `omnilinkd pair`. Pairing stays open for 2 minutes and shows a QR code and the computer's addresses.
2. On the phone, open OmniLink and tap **Pair** next to the computer under **Nearby**. Not listed? Tap **Scan QR code**, or type an address under **Connect by address**.
3. Both show a 6-digit code. Accept on both **only if the codes match**.

From then on they reconnect by themselves whenever both are on the same network. The [user guide](docs/user-guide.md) says what each plugin does and how to turn it on.

## Optional: the phone as a webcam

The phone's camera appears through the v4l2loopback kernel module, which needs root once. On Omarchy:

```bash
sudo pacman -S linux-omarchy-v4l2loopback ffmpeg   # elsewhere: v4l2loopback-dkms
echo 'options v4l2loopback exclusive_caps=1 card_label=OmniLink' | sudo tee /etc/modprobe.d/omnilink.conf
echo v4l2loopback | sudo tee /etc/modules-load.d/omnilink.conf
sudo modprobe v4l2loopback
```

Apps then list the camera "OmniLink" while a phone streams to it. Screen mirroring needs `ffmpeg` too.

## On Omarchy

- **Bar:** the chameleon shows the phone's battery; click it for ring, pair, send a link and send a screenshot.
- **Menu:** Super+Space, **Phone** (or type "ring", "screenshot"): ring, send a screenshot, a file or the copied link, pair, open the app.
- **Keys:** Super+Ctrl+Alt+**P** rings the phone, **I** sends the last screenshot, **V** the copied link, **A** a file you pick. To change them, edit `~/.config/hypr/omnilink.lua`.

Everywhere else, the **OmniLink** desktop app (in the launcher) shows your phones and does the same.

## From the terminal

```bash
omnilinkd pair                     # pair a new phone
omnilinkd devices                  # list paired phones
omnilinkd unpair ID                # unpair one (the start of its id is enough)
omnilinkd status                   # connection and battery, as JSON
omnilinkd ring [--stop]            # find my phone
omnilinkd send-link URL            # open a link on the phone
omnilinkd send-file PATH           # send a file (Ctrl-C cancels)
omnilinkd send-screenshot          # send the newest screenshot
omnilinkd send-sms NUMBER TEXT     # send an SMS through the phone, if it allows it
```

With several phones connected, add the phone's id at the end. Files from the phone land in your Downloads folder.

## Problems

- **The phone can't find or connect to the computer:** the firewall (above) first. Then both must be on the same network; guest and office networks often block devices from seeing each other.
- **Is it running?** `systemctl --user status omnilink`, and its log: `journalctl --user -u omnilink`.
- More in the [user guide's troubleshooting](docs/user-guide.md#4-troubleshooting). Bugs and ideas: open an issue.

## Uninstall

`omnilink-setup --remove` (or `~/.local/share/omnilink/bin/install --remove`), then `sudo pacman -R omnilink-git` if you installed the package. With the pacman repository, also delete the `[omnilink]` block from `/etc/pacman.conf` and run `sudo pacman-key --delete 70E8054A1878C2A4E85E44C5435D2010A3A2CD05`. Paired phones stay in `~/.local/share/omnilink` until you delete it.

## License

MIT, see [LICENSE](LICENSE).
