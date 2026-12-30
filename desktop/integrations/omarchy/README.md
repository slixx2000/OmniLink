# OmniLink for Omarchy

Your Android phone in the Omarchy bar: whether it is connected, its battery, and what you do with it most, in a popup that follows your theme.

![The OmniLink widget and its popup](preview.png)

- **In the bar:** OmniLink's chameleon and the phone's battery, dimmed while the phone is away. When a file arrives from the phone, the chameleon catches it.
- **In the popup:** pair a phone, send it a link or your last screenshot, ring it when it is lost, and follow file transfers.
- It lights up in the bar's active colour while the phone is this computer's touchpad, webcam or microphone, or runs an agent task here.

This is the bar widget of [OmniLink](https://github.com/slixx2000/OmniLink), which links a phone and a Linux computer over your own network: files, clipboard, notifications, media control, remote touchpad, webcam, and the computer's theme and moving wallpaper on the phone. No account and no cloud.

## Install

1. Add the widget:

   ```bash
   omarchy plugin add https://github.com/slixx2000/omarchy-omnilink --enable
   ```

2. Install OmniLink itself, on the computer and the phone: [the steps](https://github.com/slixx2000/OmniLink#install). Until then the widget only offers you that link.

3. Click the chameleon, choose **Pair a phone**, and compare the 6-digit code.

If you already ran `omnilink-setup`, you have this widget and need nothing from here.

`omarchy-shell omnilink.phone toggle` opens the popup from a key binding.

## Dependencies

- `omnilinkd`, OmniLink's background service, from the link above. The widget only runs its commands (`status`, `pair`, `send-link`, `send-screenshot`, `ring`) and opens no network connection itself. **Send a link** needs a version newer than 0.3.0.
- `gdbus` (part of `glib2`, already on Omarchy), to notice changes at once.

## Settings

`tongueMeters` draws battery and transfers as the chameleon's tongue; turn it off for plain bars.

## Remove

```bash
omarchy plugin remove omnilink.phone
```

That removes only the widget. To remove OmniLink too, run `omnilink-setup --remove`, then `sudo pacman -Rns omnilink-git`.

## Source

This repository is a copy of `desktop/integrations/omarchy` in [OmniLink](https://github.com/slixx2000/OmniLink), where issues and pull requests belong. MIT licensed. The preview's background is [Koi Pond](https://github.com/ricardopera/omarchy-koi-pond-theme) by Ricardo Pereira, also MIT.
