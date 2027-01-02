# OmniLink user guide

OmniLink links your Android phone (Android 10 or newer) and your Linux computer over your own network: files, links, clipboard, notifications, media, find my phone, and the phone as a touchpad, webcam or microphone. No account, no cloud.

## 1. Install

**Computer.** On Arch or Omarchy, add OmniLink's pacman repository and install `omnilink-git` (the [README](../README.md#1-the-computer) has the commands; updates then come with `sudo pacman -Syu`), then run `omnilink-setup` as yourself. On other distributions, take `omnilink-linux-x86_64.tar.gz` from the [nightly release](../../../releases/tag/nightly):

```bash
mkdir -p ~/.local/share/omnilink
tar -xzf omnilink-linux-x86_64.tar.gz -C ~/.local/share/omnilink --strip-components=1
~/.local/share/omnilink/bin/install
```

This starts the background service, adds **OmniLink** and **Pair a phone (OmniLink)** to the app launcher and, on Omarchy, the bar widget, the Phone menu and the keybindings.

**Firewall.** If a firewall is on (Omarchy turns on `ufw`), the phone cannot pair or connect until you allow OmniLink's port: `sudo ufw allow 47821/tcp comment OmniLink` (firewalld: `sudo firewall-cmd --permanent --add-port=47821/tcp && sudo firewall-cmd --reload`).

**Phone.** Download `omnilink.apk` from the nightly release on the phone and open it; Android asks once to allow installing apps from your browser. The APK is signed with OmniLink's release key; its SHA-256 is in the [README](../README.md#3-the-phone).

## 2. Pair

1. On the computer, open **Pair a phone (OmniLink)** from the launcher (or the desktop app's Pair page, or `omnilinkd pair`). Pairing stays open for 2 minutes and shows a QR code.
2. On the phone, open OmniLink. The computer appears under **Nearby** as "ready to pair": tap **Pair**. If it does not appear (some networks block discovery), tap **Scan QR code**, or type one of the computer's addresses under **Connect by address**.
3. Both screens show a 6-digit code. Accept on both **only if the codes match**. A different code means something else answered: reject.

From then on they reconnect on their own whenever both are on the same network, with the app closed. Unpair from either side (the phone's computer page, the desktop app, or `omnilinkd unpair`).

## 3. What to turn on

Nothing that shares your data is on by default. On the phone, **Plugins** lists every feature; each has a switch per computer.

| Plugin | What it does | Where you use it |
| --- | --- | --- |
| Battery | The phone's battery on the computer | Omarchy bar, desktop app; a notification at 15% |
| Clipboard sync | Copy on one, paste on the other, text and images. Passwords from password managers are skipped; nothing moves while the computer is locked | Automatic. On the phone, Android allows reading the clipboard only from the foreground: use the notification's **Send clipboard** or the quick-settings tile |
| Screenshots to clipboard | Each screenshot you take on the phone lands on the computer's clipboard by itself, ready to paste. No copy button, no tap | One switch: the **Screenshots to clipboard** tile on the home screen (see below) |
| File transfer | Files both ways, resumable | Phone: share menu **Send to computer**. Computer: drop a file on the phone in the desktop app, the bar popup, or `omnilinkd send-file`. Received files land in Downloads (computer) and Download/OmniLink (phone) |
| Link sharing | Open a page on the other device | Phone: share menu **Open on computer**. Computer: the bar popup, Super+Ctrl+Alt+V, or `omnilinkd send-link` |
| Photos | New camera photos go to Pictures/OmniLink; the computer can browse your photos (allowed per computer) | Computer: desktop app, the phone's page, **Browse photos**. Phone: allow browsing per computer on the plugin page |
| Phone notifications | Your phone's notifications on the computer, with their buttons and replies. Exclude apps on the plugin page. Hidden while the computer is locked, the newest 10 shown in full once you unlock. What you missed while the computer was away follows when it is back, if it is still on the phone | Needs Android's notification access, which the switch asks for |
| Media control | Control what plays on the computer from the phone's media notification | |
| Pause media during calls | Pauses the computer's music when a call starts, resumes it after | |
| SMS | The computer can send SMS through the phone (allowed per computer) | Desktop app, the phone's page |
| Find my phone | Rings the phone at full volume, even on silent | Bar popup, Super+Ctrl+Alt+P, `omnilinkd ring` |
| Remote input | The phone as a touchpad or presentation remote. **Allow it on the computer** (desktop app, the phone's page); never while the computer is locked | Phone: the computer's page |
| Computer screens | See how many monitors the computer has and what each one shows, live. **Allow it on the computer** (desktop app, the phone's page: **Allow viewing screens**); never while the computer is locked. The bar shows when a phone is looking. Needs Hyprland and `grim` | Phone: Plugins, **Computer screens**, its quick action, or its home-screen widget (it looks for 30 seconds when you unlock the phone; tap ↻ to look again) |
| AI agents | Your computer's AI agent usage, and tasks for its agent. Agent tasks must be **allowed on the computer**, and each one waits for you to choose **Run** there: the agent then works without asking | Phone: share text to **Ask agent on computer**, or the plugin page |
| Agent alerts | A notification when a coding agent running in Herdr on your computer is blocked, or has finished a run of a minute or more. Finished means it stopped, not that it succeeded | Phone: Plugins, **Agent alerts**, turn it on for the computer; mute projects there |
| Webcam, Microphone, Screen mirroring | The phone's camera, microphone or screen on the computer. Started only on the phone, shown in a notification with Stop | The webcam needs the v4l2loopback module once ([README](../README.md#optional-the-phone-as-a-webcam)) |

On the phone's home screen, **quick actions** are tiles you arrange: tap **edit**, hold and drag to move, tap a tile to resize or remove it.

### Screenshots straight to the computer's clipboard

Take a screenshot on the phone, press Ctrl+V on the computer, and it is there. To set it up once:

1. Pair the phone and computer (section 2) and keep them connected.
2. On the phone's home screen, tap the **Screenshots to clipboard** tile. (Not there? Tap **edit** and add it, or open **Plugins**, **Clipboard sync** and turn the computer on under "screenshots go to the clipboard".)
3. Allow OmniLink to see your photos when Android asks. Choose **Allow all**: with only some photos selected, new screenshots stay hidden from it.

That is everything. The switch turns on clipboard sync for that computer too. You do not need the screenshot app's copy or share buttons: OmniLink notices each new screenshot as it is saved (Samsung, Pixel and most phones that save to a Screenshots folder) and sends it while the computer is connected. Only a screenshot from the last two minutes goes, so ones taken while the computer was away do not land on its clipboard later. Turn the tile off to stop.

The phone app takes the computer's Omarchy theme while connected (Settings, **Match the computer's theme**).

It can take the wallpaper too: turn on **Wallpaper** under Plugins (Home offers it once). The computer's wallpaper then shows behind the app, moving if the theme's does, and changes when you change it on the computer. **Set as this phone's wallpaper** puts it on Android's home and lock screen as well. Drag the preview to choose which part of a wide wallpaper shows, turn one seen from above **On its side** to fill the screen, or add **Drifting mist** to one that does not move. It comes over on Wi-Fi, or when the computer is on the phone's own hotspot, never over mobile data, and holds still in battery saver.

## 4. Troubleshooting

- **The computer is not under Nearby.** Both must be on the same network, and guest or office networks often block discovery: use **Scan QR code** or **Connect by address**. Most often it is the firewall: `sudo ufw allow 47821/tcp`.
- **"Not connected" after it worked.** Is the service running? `systemctl --user status omnilink`; its log: `journalctl --user -u omnilink`. If the computer changed networks, the phone finds it again within a minute.
- **A screenshot does not reach the computer's clipboard.** The tile must say **on** (not "no access": then allow access to all photos in Android's settings for OmniLink), the phone must be connected, and the computer's screen unlocked: nothing is put on a locked computer's clipboard.
- **The phone disconnects in the background.** Some phone makers stop background apps. In Android's settings, set OmniLink's battery use to **Unrestricted**.
- **Notifications do not arrive.** The plugin needs notification access (Android settings, Notifications, Device & app notifications, OmniLink), and the app may be in your exclusions.
- **Touchpad says "unsupported".** Remote input needs a wlroots compositor (Hyprland, Sway). GNOME and KDE are not supported yet.
- **After updating from a nightly older than 2026-12-10** the phone app will not install over the old one: uninstall it, install the new one, and pair again.

Bugs and ideas: open an issue. Security problems: see [SECURITY.md](../SECURITY.md).
