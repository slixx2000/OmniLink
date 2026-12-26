## What and why

<!-- One feature or fix per PR. Name the backlog item (e.g. 3.4) if there is one. -->

## How it was checked

<!-- Commands run, and what you did on a real phone and desktop (which phone, Android version). -->

## Checklist

- [ ] CI is green (`cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test`, `./gradlew testDebugUnitTest assembleDebug lintDebug`, `desktop/app/bin/test`)
- [ ] Wire change: `.proto` updated (no reused or renumbered fields), `docs/protocol.md` updated, `Types` constant added in `Wire.kt`
- [ ] Feature: a logic test on each side it touches, run end to end on a real phone including its failure case, behind a per-device switch where section 5 of the plan asks for one
- [ ] `docs/project-plan.md` status column, `README.md` and `CLAUDE.md` updated where they describe what changed
- [ ] Tests that start a daemon keep it off the real desktop (scratch `XDG_*` dirs, no Wayland, private or dead D-Bus)
