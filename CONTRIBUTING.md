# Contributing

OmniLink is built by a small team. These rules keep two people (and their agents) from stepping on each other.

## Getting set up

1. Clone, then install the prerequisites from [docs/development.md](docs/development.md#prerequisites), which also covers building, running and testing from a checkout.
2. `bin/install` builds the daemon and the desktop app from your checkout and installs them for your user: `omnilinkd` and `omnilink` linked into `~/.local/bin`, the systemd user service started, launcher entries, icons, and the Omarchy bar widget. Run it again after pulling to rebuild and restart.
3. Build the phone app with `cd android && ./gradlew assembleDebug` and install `android/app/build/outputs/apk/debug/app-debug.apk` (or take `omnilink.apk` from the [nightly release](../../releases/tag/nightly)). Pair it with `omnilinkd pair`.
4. If you use Claude Code, it reads [CLAUDE.md](CLAUDE.md) on its own: that file is the project's shared memory (architecture, commands, invariants, test rules). Read it yourself once too.

## Picking work

- The backlog is [docs/project-plan.md](docs/project-plan.md), section 20. An item is built only once it is `picked`; new ideas go into the table as `candidate` in a PR of their own, or in an issue.
- Before starting, open a GitHub issue (or a draft PR) for the item and assign yourself, so we never build the same thing twice. Set its status in the plan to `building` in your branch.
- One feature at a time, finished to the gate in section 20.4 (protocol tests, a logic test on each side, a real-device run including the failure case, permission gating).

## Branches and pull requests

- `main` is always releasable: it is built into the [nightly release](../../releases/tag/nightly) once a day when it has changed, or on demand from Actions, Release, Run workflow. Never push to `main` directly; everything goes through a pull request.
- Branch from an up-to-date `main`, named by kind: `feat/3.4-find-my-phone`, `fix/clipboard-echo`, `docs/readme`, `chore/ci`.
- Keep a PR to one feature or fix. Rebase on `main` (`git pull --rebase origin main`) rather than merging `main` into your branch.
- Fill in the PR template. CI must be green before review.
- The other developer reviews and approves; the author merges with **Squash and merge**, so `main` has one commit per feature, and deletes the branch. If a PR is small and urgent and the other person is away for more than a day, say so in the PR and merge it; it can still be reviewed afterwards.
- Commit messages: a short imperative subject ("Ring the phone from the desktop"), a blank line, then what changed and why. No AI attribution lines (`Co-Authored-By: Claude`, "Generated with").

## Rules that are easy to break

- **Protocol.** `protocol/schemas/*.proto` is the source of truth. Never reuse or renumber a field. Any wire change updates `docs/protocol.md` in the same PR, and a new message needs a constant in `Types` (`android/.../net/Wire.kt`). Two PRs that both touch the same `.proto` must be merged one after the other, the second rebased.
- **Shared files.** `CLAUDE.md`, `README.md`, `docs/protocol.md` and the plan's status table are edited by most PRs. Keep your edits to the lines about your change, so rebases stay easy.
- **Tests never touch a real desktop.** A test that starts `omnilinkd` uses scratch `XDG_DATA_HOME`, `XDG_DOWNLOAD_DIR` and `XDG_RUNTIME_DIR`, no `WAYLAND_DISPLAY`, and a private or dead `DBUS_SESSION_BUS_ADDRESS` (see CLAUDE.md).
- **Security invariants** in CLAUDE.md are not up for a quick change: no unauthenticated remote command, pairing confirmed on both devices, opt-in for clipboard and notifications.
- **Personal setup stays out of the repo**: `.claude/settings.local.json`, `CLAUDE.local.md`, `android/local.properties`, keystores.

## Working with Claude Code

- Start each feature in a fresh session on its own branch. Point Claude at the backlog item and the plan's section 20.4; it will find the patterns (each existing feature is a worked example on both sides).
- Ask it to update `CLAUDE.md` when it adds a module or changes how something works: the next session (yours or the other developer's) depends on it.
- Claude can run the whole gate except the real-phone part unattended; the phone run needs your device (wireless adb works well).

## Design

The look of the phone app, the desktop app and the bar widget is open to change. Today's direction: dark first, monospace type, the mint chameleon mark, Omarchy's theme on the desktop. Propose bigger changes in an issue with a screenshot or mockup before building them.

## Releases

Pushing a tag `vX.Y.Z` on `main` builds a release with the same assets as nightly. The phone app's `versionName` (`android/app/build.gradle.kts`) and the workspace version (`desktop/Cargo.toml`) should match the tag.

## License

OmniLink is MIT licensed ([LICENSE](LICENSE)). By contributing you agree that your contribution is licensed the same way.
