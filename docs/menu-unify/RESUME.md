# RESUME: menu unification and notices (slot AJ)

Follows `E:\Projects\_RESUME-STANDARD.md`. Last updated 2026-12-21.

## STATE

- **Spec finished, nothing built.** Branch `spec/menu-unify` (pushed), base `origin/int/round-a` 78eeb111. Docs only; no product code changed.
- Deliverables, all in `docs/menu-unify/`:
  - `SPEC.md`: corrections to the earlier menu spec (section 1), inventory (30 slot-drawn overlays, about 87 Android page call sites with about 62 titles), shared components, 16 work packages in 4 rounds plus one optional, tests, device checks, risks, and seven decisions for Andrew with defaults.
  - `TOASTS.md`: every toast and transient message (323 call sites: 209 Kotlin, 102 Rust messages, 12 Rust HUD sites showing 119 fixed texts), measured width limits, the notice design, proposed text and kind per site.
  - `mockups/`: three before / after sheets, the renderer source and how to rebuild them.
  - `tools/toast_inventory.py` with `ann_kt.txt` / `ann_rs.txt`: regenerates and checks the `TOASTS.md` tables.
- Waiting on: Andrew's answers to `SPEC.md` section 9. Work may start on the defaults.
- Not verified anywhere: everything on a device. Kotlin was not compiled (CI only).

## HOW TO RESUME

- Repo: cloud `/home/claude/slot-for-kpa` (worktree `/home/claude/wt-menu-unify`), WSL `~/slot-for-kpa`, PC `E:\Projects\slot-for-kpa` = `/mnt/e/Projects/slot-for-kpa`.
- `git fetch origin spec/menu-unify int/round-a && git switch spec/menu-unify` (the clone's refspec may be narrow: fetch the branch by name).
- Read `SPEC.md` sections 1, 4, 5, then `TOASTS.md` section 4.
- Start round 1: four packages, each on its own branch off `origin/int/round-a` and its own worktree, no file in common: `menu/r1` (R1, haiku), `menu/r2` (R2, sonnet), `menu/m1` (M1, sonnet), `menu/n1` (N1, sonnet). Integration branch: `int/menu-unify` off `int/round-a`. An Opus reviewer checks the round before round 2.
- Rust tests: `export PATH=$HOME/.cargo/bin:$PATH`; `RUSTFLAGS="-L /tmp/egllib" cargo +stable test --offline -p slot-android --features runtime-tests --lib`; `cargo +stable test --offline -p slot-ui --lib`. (`/tmp/egllib`: links named `libEGL.so`, `libGLESv2.so` to the system `.so.1` / `.so.2`. The pinned toolchain 1.96 cannot be downloaded here: use `+stable --offline`.)
- Kotlin: Checks workflow only. `git push origin <branch>`, `gh api -X POST repos/andrewjose/slot-for-kpa/actions/workflows/398811044/dispatches -f ref=<branch>`, `gh run list -R andrewjose/slot-for-kpa --workflow checks.yml --branch <branch> -L 1`.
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

## KNOWN ISSUES / DEAD ENDS

- The Android "today" mockups are approximations drawn from layout constants, not screenshots.
- `SPEC.md` C6 (a page with six or more rows squeezes out its message) is arithmetic from the layout code; confirm on the Odin.
- How the Rust menus treat held keys was not traced; K1 matches the dialogs to what the device shows.
- The text of `SlotBuildBehavior.externalFolderRestrictionMessage` (two toast sites, `MainActivity.kt:3438`, `:3540`) was not found under `K/` by that file name; the implementer of N2a should locate it and apply the 48-character rule.
- An Android `Toast` cannot carry the notice (2 or 3.5 s only, no clean replace), which is why N1 uses an in-window banner.
- Upstream's build-time heading pictures (`Headings.kt`) cannot draw titles made at run time; `MenuNative.textFace` is used instead.

## CLAUDE-ONLY ITEMS

- Project tracker row and Change log line (`E:\Projects\_PROJECT-TRACKER.md` and the online sheet): "slot AJ: menu unification and notices spec written (branch `spec/menu-unify`); next: Andrew's seven decisions, then round 1".
- Context docs to update: `claude/slot-for-kpa-fork.md` (point to `docs/menu-unify/`), and note in `claude/slot-aj-next-release-decisions.md` that the menu work now comes before the remaining feature items.
- The repo's top-level `RESUME.md` was not edited (other branches edit it); add a pointer to this file when `spec/menu-unify` is merged.
