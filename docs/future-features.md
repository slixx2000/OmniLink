# Future features

Ideas for after the first release, open to anyone who wants to build one.
None of them is planned or promised. Before starting, open an issue (or
comment on an existing one) so two people do not build the same thing, and
read `CONTRIBUTING.md` and `docs/project-plan.md` section 20.4: a feature is
done when its messages are in `protocol/schemas/`, both sides have a logic
test, and it has run end to end on a real phone and desktop, including its
failure case.

Every idea has to fit the invariants in `CLAUDE.md`: local only, per-device
opt-in for anything that reads or controls a device, no Google Play
Services, no elevated privileges on the desktop.

## SMS conversations on the desktop

Read text threads from the desktop, not only send (5.3 sends; incoming SMS
arrive today as forwarded notifications). Needs READ_SMS on the phone, which
Google Play restricts to default SMS apps, so it may only work in builds
outside Play. A per-computer switch, off by default, and paging like photo
browsing (5.5).

## Remote keyboard: type on the computer into the phone

The reverse of the remote touchpad (3.8): keystrokes from the desktop typed
into whatever field has focus on the phone. On Android that means an input
method (OmniLink as a keyboard the user switches to) or an accessibility
service; an input method is the less invasive one. Needs a visible "typing
from <computer>" indicator.

## Browse the phone's files

Like photo browsing (5.5) but for shared storage: list folders, fetch files
over the existing file transfer. Read-only first. Android's storage access
framework (the user picks a folder to share) avoids broad storage
permissions.

## Control the phone from the mirrored screen

Clicks and keys in the screen mirroring window (5.6) sent back to the phone.
Android allows this only through an accessibility service, which the user
enables by hand in system settings; it needs the same explicit
authorization and indicator as the remote touchpad (3.8).

## The computer's battery and status on the phone

A home-screen widget (next to the AI agent usage widget, 4.6) with the
laptop's battery, charging state and whether it is locked. The desktop side
can read UPower over D-Bus.

## Commands you define, run from the phone

Buttons on the phone for commands set up on the computer (for example "lock
the screen", "suspend", a script). Only commands the user wrote in a config
file on the computer can run, each with a name; the phone sends the name,
never a command line. Per-phone authorization like agent tasks (4.7).

## Flick from anywhere on the phone

Flick to send (plan item 7.5) opens from its own tile or the share sheet.
These would make it reachable from the gallery and other apps. Android does
not let an app watch or add gestures inside another app (that would take an
accessibility service reading the screen, which is too invasive), so each
works through a door Android does offer:

- **Direct Share shortcut.** "Flick to <computer>" with the chameleon in the
  top row of every share sheet (sharing shortcuts through `ShortcutManager`),
  one per connected computer. Gallery: Share, the chameleon, flick. No new
  permission. The smallest of these.
- **"Flick latest" Quick Settings tile.** From any app, pull down the shade
  and tap it: the flick screen opens with the newest photos, ready to fling.
  Reading them needs READ_MEDIA_IMAGES, which photo sync (5.4) already asks
  for when it is turned on; without it the tile could fall back to the photo
  picker.
- **Drop zone at the top edge.** Long-press a photo in the gallery and drag
  it: a glowing chameleon target slides down from the top edge; drop it there
  and it flies to the computer. Android passes drags between apps
  (`DragEvent`, `requestDragAndDropPermissions`), but the gallery must let a
  photo be dragged out (Samsung's Gallery does in split screen and pop-up
  view), and the target is an overlay window, so it needs "Display over other
  apps", granted once by the user. Try it on real phones before promising it.
- **After taking a photo.** A quiet notification with the thumbnail and a
  "Flick to <computer>" action. Not a gesture, but the shortest way from the
  shutter to the computer. It must not collide with photo sync (5.4), which
  already sends new photos when it is on.

## Third-party plugins

Plan item 6.1: a sandboxed runtime (possibly WebAssembly), per-plugin
permissions granted per device, a plugin SDK and a way to publish and
install plugins. The biggest of these, and only once the core is stable.

## Desktop-to-desktop

Two computers linked the way a phone and a computer are (`client.rs`
already holds the connecting side). File transfer and clipboard sync are the
obvious first features.
