# RESUME: menu unification and notices (slot AJ)

Follows `E:\Projects\_RESUME-STANDARD.md`. Last updated 2026-12-22.

## STATE

- 2026-12-22: rounds 1 to 4 are merged in `int/menu` and reviewed (`REVIEW-R2.md`, `REVIEW-R4.md`, independent: `REVIEW-FABLE.md`). The findings of `REVIEW-FABLE.md` are fixed, one commit each (see PROGRESS LOG). **Next: build test12 from the head of `int/menu`** (own build branch, as `test/menu-t10`; never merge it), then Andrew's device checklist (SPEC section 7 and the end of `REVIEW-FABLE.md`). Not device-tested. Not released.
- Docs at three levels: `docs/menus.md`. Changelog: "v3.1.0-test12".
- test10 (rounds 1 and 2) was built from ade901f6.
- Andrew, 2026-12-21: both conflict pages open on this device's card; Reset to Fresh Install opens on CANCEL (replaces RESET first of 2026-12-15).
- Andrew, 2026-12-22: launch questions (`SlotAsk`) keep their starting row, but ignore A for 600 ms. B and the D-pad count.
- Change from the spec: problem notices are kept until seen.
- The deliverables are `SPEC.md`, `TOASTS.md`, `mockups/`, `tools/toast_inventory.py`.

## HOW TO RESUME

- Repo: cloud `/home/claude/slot-for-kpa` (worktree `/home/claude/wt-menu-unify`), WSL `~/slot-for-kpa`, PC `E:\Projects\slot-for-kpa` = `/mnt/e/Projects/slot-for-kpa`.
- Work in `/home/claude/wt-int-menu` (branch `int/menu`), or `git fetch origin int/menu && git switch int/menu`.
- Read `REVIEW-R4.md`, `docs/menus.md`, then `SPEC.md` K2 "Rules for a page".
- Rust tests: `export PATH=$HOME/.cargo/bin:$PATH`; `RUSTFLAGS="-L /tmp/egllib" cargo +stable test --offline -p slot-android --features runtime-tests --lib`; `cargo +stable test --offline -p slot-ui --lib`. (`/tmp/egllib`: links named `libEGL.so`, `libGLESv2.so` to the system `.so.1` / `.so.2`. The pinned toolchain 1.96 cannot be downloaded here: use `+stable --offline`.)
- Kotlin without Android types (pages, notices, cloud engine, texts) also compiles and runs its tests locally: `kotlin-compiler-embeddable`, `kotlin-stdlib` and `junit` are in `/opt/gradle-8.14.3/lib`, scripts in the cloud workspace `/home/claude/fix12-kt/` (`run.sh` tests, `rekey.py` moves the toast annotations to new lines). `CloudUi`, `SaveUi` and `MainActivity` compile in the Checks workflow only. `git push origin <branch>`, `gh api -X POST repos/andrewjose/slot-for-kpa/actions/workflows/398811044/dispatches -f ref=<branch>`, `gh run list -R andrewjose/slot-for-kpa --workflow checks.yml --branch <branch> -L 1`.
- Toast tables: `python3 -I docs/menu-unify/tools/toast_inventory.py .` (rewrite), `... --check` (exit 1 on a call site with no entry). Needs `fontTools` for the size column. When a package moves lines, re-key the two `ann_*.txt` files (`ALIAS:line`).
- Mockups: `docs/menu-unify/mockups/README.md`.
- Deliver / release: none for a spec. Builds from later rounds follow the project rules (personal APK via `make-personal-apk.sh`, no release without Andrew's go, never push `build/test-apk-v2.2.2` from this work).

## RULES AND DECISIONS

- Scope: menus and notices only. Same-named ROMs, unified save states, fast-forward audio stretch and the koko parameter page are out of scope and come after.
- Commits: `git -c user.name=andrewjose -c user.email=9953619+andrewjose@users.noreply.github.com commit`, message ending `[skip ci]`.
- Never put a real server host, password or koko-derived file in the repo.
- A package that changes how a page is built does not change what the page does, except the changes listed in `SPEC.md` 4.5. Conflict and launch-question pages: no wording or order change.
- Each notice line is at most 48 characters (`TOASTS.md` 3.2).
- `MENU_TEXT` is addressed by index: append, never insert.
- Hot-file order: `runtime.rs` R2, N3, K3d; `MainActivity.kt` N1, N2a, K3d; `SlotModalDialog.kt` N1, K1, K2.
- Defaults in force until Andrew answers (`SPEC.md` section 9): rounds 1 to 4, no slot-drawn fork pages yet; Library in six rows with Saves and ROM Sync sub-pages; notices in a top plate; long explanations to a Y Help page; ROM Sync systems as value rows; small pages for a missing emulator and a failed launch; Server Library, Apps and the RA panel get the skin only.

## PROGRESS LOG

- 2026-12-21: read `docs/project-review/REVIEW.md` and `MENU-UNIFY-SPEC.md` (branch `review/project`, 516ca930); re-verified against `int/round-a`; found ten corrections (`SPEC.md` section 1).
- 2026-12-21: extracted every toast call site by script, resolved the indirect texts by hand, measured Android and Rust text widths from `label.ttf` and `text::fit`.
- 2026-12-21: rendered mockups with slot-ui's own faces (the example was built in `/home/claude/wp-int-target`, source kept under `docs/menu-unify/mockups/src/`, nothing left in `crates/`).
- 2026-12-21: wrote `TOASTS.md`, `SPEC.md`, this file; pushed `spec/menu-unify`.

- 2026-12-21/22: rounds 1 to 3 built and reviewed; test10 shipped; K3a to K3d merged (fb35f7d9), reviewed and fixed.

- 2026-12-22: `REVIEW-FABLE.md` fixed: 1 to 7, 9 to 11 and the closing loader and progress notices of 12; 8 as Andrew chose. Left from 12: the plate's wrapping over a heading (look on the device), local paths in this file.

## KNOWN ISSUES / DEAD ENDS

- The reviewer's scenario for finding 1 (both copies changed, the cloud's wins by itself) can't happen since 3.0.20: such a save is always asked about. What a background sync does replace is a save that only changed in the cloud, which was not told at all. That is what the new notice is about, so it also shows after ordinary play on another device.
- A cancelled `CloudSync.resolve` was not clean before test12: cut off while it looked, it answered "changed meanwhile" and dropped the question (no copy was lost; the next sync asked again).

- The Android "today" mockups are approximations drawn from layout constants, not screenshots.
- `SPEC.md` C6 (a page with six or more rows squeezes out its message) is arithmetic from the layout code; confirm on the Odin.
- How the Rust menus treat held keys was not traced; K1 matches the dialogs to what the device shows.
- Two toast sites (`MainActivity.kt:3438`, `:3540`) show a text that only the debug "Emulation Lab" build has (`android/app/src/debug/.../SlotBuildBehavior.kt:53`); release builds show nothing there. Left as is.
- An Android `Toast` cannot carry the notice (2 or 3.5 s only, no clean replace), which is why N1 uses an in-window banner.
- Upstream's build-time heading pictures (`Headings.kt`) cannot draw titles made at run time; `MenuNative.textFace` is used instead.

## CLAUDE-ONLY ITEMS

- Project tracker row and Change log line (`E:\Projects\_PROJECT-TRACKER.md` and the online sheet): "slot AJ: menu round 4 merged and reviewed on `int/menu`; next: test11 APK, then the device checklist".
- Context docs to update: `claude/slot-for-kpa-fork.md` (point to `docs/menu-unify/`), and note in `claude/slot-aj-next-release-decisions.md` that the menu work now comes before the remaining feature items.
- The repo's top-level `RESUME.md` was not edited (other branches edit it); add a pointer to this file when `spec/menu-unify` is merged.
