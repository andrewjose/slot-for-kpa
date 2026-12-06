# slot AJ (andrewjose/slot-for-kpa): rules for OpenCode

slot AJ is Andrew's hard fork of slot. (KONKR Pocket Advance / Android retro frontend,
Rust core in crates/, Kotlin app in android/). Forked from upstream slot. 2.2.2
(Baggio94/slot-for-android, remote "upstream"); our versions are 3.0.x.

Read first, every session:
1. `/mnt/e/Projects/slot-for-kpa/HANDOFF.md`: its top "STATE" and "HOW TO RESUME" sections give the
   current version, what is waiting on Andrew, the queue and the known failures. It is the source
   of truth; the rest of the file is history and reference.
2. This file (rules, commands, release steps).
3. The house standard for any project: `/mnt/e/Projects/_RESUME-STANDARD.md`.

Status at last update (2026-12-06): 3.0.3 is released and waiting for Andrew's playtest. Nothing is
in progress. Do not start a build or a release unless he asks.

## Where things are
- Code: `~/slot-for-kpa` (this clone). Work branch `wip/next-release`. Build branch
  `build/test-apk-v2.2.2`.
- Project folder on the PC: `/mnt/e/Projects/slot-for-kpa/` (HANDOFF.md, builds, `archived/`,
  `tooling/`).
- Personal APK tools: `/mnt/e/Projects/slot-for-kpa/tooling/personal-apk/`.
- BIOS for the personal APK: `/mnt/f/Curated ROMS/bios/`.
- Tracker: `/mnt/e/Projects/_PROJECT-TRACKER.md` (slot row starts `| slot. for KONKR`; cells split
  by ` | `, cell 3 = version, cell 4 = next step) + a dated Change log line (24 h local time).
  The online sheet (claude.ai artifact XgRuxDoLEkJsAfeDExdBr4, Projects row 23) can't be edited
  from OpenCode: list what changed at the end so Andrew can paste it or have Claude do it.
- Playtest folder: `/mnt/e/Projects/_NEEDS-PLAYTEST/`, drop-in `/mnt/e/Projects/_SLOT-DROPIN(.zip)`.

## Hard rules
- **No build until Andrew says so** ("build it", "go ahead with the build"). Code goes to
  `wip/next-release` only.
- A push to `build/test-apk-v2.2.2` whose head commit lacks `[skip ci]` BUILDS AND PUBLISHES a
  release that the in-app updater offers to everyone on the fork. Only on Andrew's OK.
- The personal APK contains Andrew's BIOS and a Disney/Square Enix wallpaper: NEVER commit,
  upload or publish it, or `assets/bios/` / `assets/personal/`. CI refuses such APKs.
- Bump `versionName` in `android/app/build.gradle.kts` before every build (CI fails on an existing
  tag). versionCode = 3000000 + CI run number (automatic). Latest release: 3.0.3; the next one is 3.0.4.
- Package id and signing key never change (updates over the air depend on them). Releases carry the
  APK twice: `slot-aj-<ver>-arm64.apk` and `slot-for-android-<ver>-arm64.apk` (old updaters).
- Commits: `git -c user.name=andrewjose -c user.email=9953619+andrewjose@users.noreply.github.com
  commit`. Non-app commits (docs, HANDOFF) end the subject with `[skip ci]`.
- Don't work around blocks, don't force-push, ask before deleting anything on the PC (move to
  `/mnt/e/Projects/_to_delete/` instead).
- Test scripts for syntax (`bash -n`, `python3 -m py_compile`) before giving them to Andrew.
- Two tests fail before and after any change and CI does not run them (slot-ui
  `every_toast_is_set_at_full_size`, slot-store `each_platform_takes_only_its_own_extensions`): not yours.
- Things only Claude's cloud chat can do: the online sheet, Claude project docs, Claude memory,
  scheduled tasks. End every session with a block headed `FOR CLAUDE / ANDREW:` listing exactly what
  changed (version, status, next step, the Change log line) so they can be applied.
- Resumability: after every finished step, add a dated line to HANDOFF.md (PC copy) and commit
  code. Copy HANDOFF.md to `tools/fork-dev/HANDOFF.md` in the repo with `[skip ci]`.

## Commands
- Rust tests (must pass before any commit touching Rust):
  `cargo +stable test -q -p slot-android --features runtime-tests --lib` (498 tests at 3.0.3),
  `cargo +stable test -q -p slot-retro -p slot-achievements -p slot-store --lib`.
  `cargo check` without `--features runtime-tests --tests` skips the runtime code.
- Kotlin only compiles in CI (no Android SDK locally). Read changes carefully; CI type-checks
  before building, so a Kotlin error fails the build, not the device.
- Gambatte audio harness (headless libretro, PCM capture): `/mnt/e/Projects/slot-for-kpa/tooling/gb-audio/`.
- Start a build when OK'd: `git push origin wip/next-release:build/test-apk-v2.2.2`. If the head
  commit says `[skip ci]`, dispatch instead:
  `gh api -X POST repos/andrewjose/slot-for-kpa/actions/workflows/413060610/dispatches -f ref=build/test-apk-v2.2.2`.
  Watch: `gh run list -R andrewjose/slot-for-kpa -b build/test-apk-v2.2.2 -L 1`.

## After a build succeeds (release steps, in order)
1. Personal APK: `bash /mnt/e/Projects/slot-for-kpa/tooling/personal-apk/make_personal_apk.sh <ver> "<main change>"`
   (needs `gh auth login`). Write `What's new.txt` next to it in plain language: what changed,
   a short "Please test" checklist, "Everything from <prev> is still in this build".
2. Move the previous `slot AJ <prev> ... (personal)` folder into `archived/`.
3. In `/mnt/e/Projects/_NEEDS-PLAYTEST`: move the old `android/slot-aj-*-personal.apk` to
   `/mnt/e/Projects/_to_delete/`, update the slot entry's `note=` in `make_needs_playtest.py`, run
   `python3 make_needs_playtest.py --projects /mnt/e/Projects --dest /mnt/e/Projects/_NEEDS-PLAYTEST --only slot --apply`,
   then `python3 make_slot_dropin.py --apply --no-zip`, then from `/mnt/e/Projects` run
   `python3 _NEEDS-PLAYTEST/zipupdate.py _SLOT-DROPIN _SLOT-DROPIN.zip` until it prints "up to date".
4. HANDOFF.md (PC + repo copy), tracker row + Change log line; list the online-sheet changes.

## Working style for OpenCode Go models
Small steps, one change at a time, run the tests after each. Copy commands exactly from this file;
do not guess paths or flags. If something here looks stale, check `git log` and HANDOFF.md before
acting, and say what you found. Never invent state: if a fact is not in a file or the repo, ask Andrew.

## How Andrew wants answers
Lead with what changed and where the files are; plain language; short. Ask one question when a
choice is really his; otherwise make the sensible call and say so.
