# slot AJ project review

Written 2026-12-21 on branch `review/project` (base 42b4cd8f: 3.1.0 + pocket title match + controller fix + next-round spec). Read-only review: no code is changed by this document. Nothing was built or run; every claim marked **verified** was read in the code or in git at this commit, **hypothesis** means consistent with the code but not observed.

Yardstick, from the owner: **robustness, ease of use, straightforwardness.**

Conventions: `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`. "Planned" = already in `docs/next-round-spec/SPEC.md`; such items are only cross-referenced here, not re-specified.

---

## 1. Upstream comparison

### 1.1 Where the two trees stand (verified)

- `git fetch upstream` worked on 2026-12-21. `upstream/main` = `a8835a16` (2026-12-14, release 3.4.0 + label tooling). Upstream's live work is on `upstream/work/3.5.0-frontend` = `b5bb86fe` (2026-12-21, 72 commits past main: Sega 32X, Nintendo 64 cores, "games from frontends", gpSP fixes).
- Merge base: `f8ddd545` (2026-11-10, upstream 2.2.2 era). Since then the fork has **769** commits (+130,615 / -1,337 lines over 777 files) and upstream main has **217** (+118,089 / -23,814 over 947 files).
- 175 files were changed by both sides, including every central one: `R/runtime.rs` (fork 2,622 changed lines, upstream 8,138), `K/MainActivity.kt` (1,894 / 3,439), `R/settings.rs` (1,461 / 2,467), `R/game.rs` (1,059 / 2,314), `K/RetroArchStorage.kt` (545 / 1,182).
- Upstream's release commits are squashes: 3.2.0 `8e28b9ec` (261 files, +22k), 3.3.0 `cc39d0d6` (174 files, +23k), 3.4.0 `28ef5b04` (349 files, +31k / -30k). 3.4.0 contains a **code overhaul**: `MainActivity.kt` went from 3,435 lines at the merge base to 1,942 (split into `MainSaves.kt`, `MainLibrary.kt`, `MainInput.kt`, ...), `runtime.rs` from 8,157 to 4,631 (split into `runtime/bridge/*`, `runtime/events.rs`, `runtime/keys.rs`, `runtime/menu_draw.rs`, ...). The fork went the other way: `MainActivity.kt` is 4,923 lines, `runtime.rs` 10,235.

**Consequence.** A `git merge` or `git rebase` is not realistic any more, and `git cherry-pick` works only for the small commits before 3.2.0 and for drop-in files (core patches, tools). Everything else is a port by reading. The fork is a hard fork that borrows; every verdict below is written with that in mind. **PULL** = take the files or the commit nearly as is; **ADAPT** = re-implement the idea on the fork's code, using upstream's as the reference; **SKIP** = leave.

Already ported by the fork (verified by grep, so not listed again): RZIP v2 zstd states (`f091385c`), the #116 save-folder print (`d97402fe`), lenient settings (`a30ddf30`, as `lenient_from_slice`), ROM scan bounds 10,000 (#122), Swap Menu A/B (#127), `SlotKeys.menuCode` for Android pages (#123), state-generation key fix (#133), WS/NGP systems and their overlays, Neo Geo AES cart art, alphabetical jumps by displayed title (the fork's `Shelf` uses `display()`; upstream's `6b37229e` solves the same thing), `LaunchBoost`, Geolith.

### 1.2 Upstream open issues and PRs

`gh api repos/Baggio94/slot-for-android/issues` was **refused** ("GitHub access to this repository is not enabled for this session"). Not checked. Issue numbers below come from upstream's commit messages and changelog only.

### 1.3 Ranked list: bug fixes and robustness

| # | What | Upstream | What it does | Conflict risk for the fork | Verdict |
|---|---|---|---|---|---|
| U1 | **Long cheat codes crash the core** | 3.4.0 (`28ef5b04`): `cores/snes9x/0001-cheats-of-any-length.patch`, `cores/nestopia/0001-cheats-of-any-length.patch`, `cores/picodrive/0001-cheats-of-any-length-ram-left-alone.patch`, `cores/genesis_plus_gx/0002-cheats-of-any-length-at-most-150.patch` | Snes9x copies a cheat line with `strcpy` into `char codeCopy[256]`; upstream notes its SNES pack has a 602-character cheat. Same class of bug in the other three cores. | **Low.** Patches are drop-in files applied by `scripts/build-home-core-android.sh:53-61`, which the fork has. The fork ships the same kind of packs (`R/cheats.rs:30-35`: gb, gbc, gba, nes, snes, md) and passes codes unmodified (`crates/slot-retro/src/libretro.rs:1309-1319`). Nestopia and PicoDrive pins are identical to upstream's; the fork's Snes9x (`fae2fea0` vs `204ea1c0`) and Genesis Plus GX (`f27655b5` vs `b9c23164`) pins differ, so those two patches must be test-applied in CI. | **PULL** (first). A stack overflow from a menu toggle is the worst kind of bug for robustness. That a specific cheat in the fork's pack is over 255 characters is a hypothesis; the unpatched code path is verified. |
| U2 | **mGBA cheat fixes** | 3.4.0: `cores/mgba/zzz-cheat-reset-puts-rom-back.patch`, `cores/mgba/zzz-cheat-rom-patch-keeps-its-bank.patch` | Changing cheats no longer freezes mGBA; Game Boy Game Genie codes stay in their bank. | Low: the fork has the same `cores/mgba/` patch folder with every earlier upstream patch. Its build script names each patch (`scripts/build-mgba-android.sh:41-45`), so the two files must be added to that list too. | **PULL** with U1. |
| U3 | **A panic in a frame saves the game first** | 3.3.0, now `runtime/bridge/frame.rs:169-198` on `upstream/main` | `nativeDrawFrame` runs inside `catch_unwind`; on a panic it logs the message, tries `session.save(false)` inside a second `catch_unwind`, then aborts. | Low, about 25 lines. The fork's `R/runtime/jni_exports.rs:305-310` enters `ENGINE.with` with no guard, and there are 10,000 lines of `runtime.rs` behind it; any `unwrap`/index panic there ends the app with the game unsaved (a panic leaving an `extern "system"` function aborts). | **ADAPT** (wrap the fork's function the same way; also write the message to the fork's Debug Log). |
| U4 | **SAVE FAILED menu at Save and Eject** | `1662f89c` (2026-12-21, on `work/3.5.0-frontend`, 62 lines) | When the eject checkpoint cannot be written the player gets RETRY / CANCEL / EJECT WITHOUT SAVING instead of a toast. | Medium: upstream's diff is against the split files (`events.rs`, `keys.rs`, `menu_draw.rs`); the fork's equivalent is `R/runtime.rs:3986-4025` (toast "Couldn't save. Try Save and Eject again." at `:4020`, back to the game menu). Needs four `MENU_TEXT` rows and one `ShelfOverlay` variant. | **ADAPT.** Today a player with a full or pulled SD card can only retry or kill the app; an explicit discard is the straightforward way out. |
| U5 | **Hotkey keys left held** (#138, #139) | 3.2.0 / 3.2.1; now `runtime/events.rs:132`, `:351-357`, `runtime/keys.rs:32`, tests in `runtime/hotkey_eject_tests.rs` | With changed hotkeys, a SELECT or Hotkey Button released while a menu was open stayed held into the game or the next game. | Medium. The fork clears `hk_mod_down`/`hk_releases` in one place only (`R/runtime.rs:3900-3901`), not on eject as upstream does. Whether the fork shows the symptom is a **hypothesis** (its hotkey code was rebuilt in 3.0.13 on upstream's model, before these fixes). | **ADAPT**, and port the two upstream tests first: they tell whether the bug exists here. |
| U6 | **Hotkey Button remap + C/Z six-button pads** | `14e9a9e9`, `63c38b7f` (#158, PR #160), `587f8b07` | Any allowed button as the Hotkey Button; C and Z rows for six-button pads. | Medium: `R/controls.rs` was changed on both sides by about the same amount (737 / 750 lines). Small, well-scoped commits. | **ADAPT.** Already on the fork's docket (`RESUME.md`, controls rebuild section). Do it right after U5 since they touch the same code. |
| U7 | **gpSP fixes** | `4568f2f6` (cartridge clock follows the device clock), `3d8e4771` (Wireless Adapter: clean disconnects, checked packets), `051cc8c2` (GB sound note lengths); files `cores/gpsp/nx-00{1,2,6,7}-*.patch` | Correctness fixes for a core the fork ships. | Low (drop-in patches), but they exist only on the unreleased 3.5.0 branch, and the fork builds gpSP with its own script and Python patchers (`scripts/build-gpsp-android.sh`, `scripts/patch-gpsp-*.py`). | **PULL when upstream releases 3.5.0**; test-apply in CI. |
| U8 | **Large save states copied off the game threads** | 3.4.0 | Eject and the next launch no longer wait for a big state copy. | High: lives in the save path the fork rewrote (`K/saves/**`, `K/RetroArchStorage.kt`). | **SKIP as code, keep as a check**: time the fork's eject on a 60 MiB PS1 state (overlaps the planned "unified manual states" work). |
| U9 | **ROM card out** | `6b7af3d5`, `47ff631a`, 3.3.0 "Insert the SD card" | Carts grey out while the SD card is out, insertion is refused with a message, no BIOS read without its card. | Medium (`MainActivity.kt`, `runtime.rs`, one JNI call). The fork has no such state (grep for the message and the JNI name finds nothing); ROM Sync already had to add its own "refuses to list a ROM folder it cannot read". | **ADAPT** (small): one "library storage present" flag shared by the shelf, ROM Sync and Clean Up. |
| U10 | **RetroAchievements fixes** | `d6ec37e9` (#117: GB set on colourised DX hacks), 3.1.0 #134 (Smart Cache quota never blocks awards), 3.3.0 offline unlocks sent later, `27428a69` (User-Agent names the core) | Correctness of unlocks. | Low for `d6ec37e9` (42 lines in `crates/slot-achievements`, which the fork barely touched); the rest unknown until diffed. | **PULL** `d6ec37e9`; **ADAPT** the others only if the owner uses RA regularly (decision D5). |
| U11 | **Label search asked again once after an update** | `270f7a7b`, 3.3.1 "misses recorded before an update are searched again" | A label miss recorded by an older build is retried once. | High: `K/HomeCartLabels.kt` and `K/AutoCartLabels.kt` diverged, and the fork has its own retry queue (`LabelPublishQueue`, `LabelRescrape`). | **SKIP.** The planned NGP art fix and path-independent label cache cover the same ground. |
| U12 | **Off-GL-thread writes and cold-start work** | `3ffc9df3`, `5aea7e51`, `ecf813cb`, `96b3d4f1` (2.5.0) | Settings and selection written by a worker (`later_write.rs`, 59 lines); pictures decoded off the GL thread. | Medium to high (`runtime.rs`). | **ADAPT `later_write.rs` only**, and only if a menu stutter is measured on the Odin; otherwise SKIP. |
| U13 | **Android Lint in Checks** | 3.4.0, `upstream/main:.github/workflows/checks.yml:120-126` | `gradle :app:lintDebug` as a report (does not fail the run). | None (CI only). | **PULL.** Kotlin is never compiled locally in this project, so every static check in CI is cheap insurance. |
| U14 | **Dialog key fix** | `f9fcb30c` | Keys pressed while a slot. dialog fades out reach slot. | Low (11 lines in `K/SlotModalDialog.kt`, same in `RaPanelDialog.kt`). | **PULL** as part of the menu work (MENU-UNIFY-SPEC.md). |

### 1.4 Ranked list: features

| # | What | Upstream | Conflict risk | Verdict |
|---|---|---|---|---|
| F1 | **Menu look: theme-following Android pages, every title drawn by slot.** | `e3636e1c` (`Headings.kt`), 2.4.0 redesign, `SlotUi.updateMenuPalette`, `rowBackground`, `menuHeader` on `upstream/main`; 3.4.0 "APPS page drawn by slot." (`runtime/apps_page.rs`) | Medium. The fork's `K/SlotUi.kt:25-35` still has one hard-coded dark palette and `menuHeading` knows 7 titles (`:118-126`), everything else falls back to a plain `TextView`. | **ADAPT**; this is the base of MENU-UNIFY-SPEC.md. |
| F2 | **Library page grouping** | 2.5.0: Library has `Saves & States >` as a sub-page | Low (menu tables). The fork's Library page is one flat list of 14 rows (`R/runtime.rs:1112`). | **ADAPT** (see 2.7 and the menu spec). |
| F3 | **Fast Forward sound at 3x and above** | 3.2.1 (`8170f720`): the audio track is sized for the speed so Android's time-stretch is not refused | Medium (`MainActivity.kt` audio code, `runtime.rs`). | **Overlaps the planned "FF audio time-stretching"**: the implementer of that item should read upstream 3.2.1's `MainActivity.kt` audio-track sizing first. Not re-specified here. |
| F4 | **Shader program cache on disk** | 3.2.1 (`slot-gfx/src/program_cache.rs`) | Medium. | **SKIP.** The fork already measured this for koko (`docs/koko-parked.md`: "compile 82 ms once, then 0 ms from the driver cache" on the Odin 3; "Low value now"). Revisit only if a weaker handheld shows slow shader starts. |
| F5 | **Rumble levels** (#131), **Volume hotkeys** (#157), **status bar parts OFF** (#154) | 3.1.0, 3.3.0 | Low to medium, each small. | **ADAPT on request** only (decision D5). None serves robustness. |
| F6 | **Custom cheats from a folder** + cheat catch-up | `6267496c`, 3.2.2 | Medium; already on the fork's docket (cheat catch-up before PSX/TG-CD packs). | **ADAPT** after U1/U2. |
| F7 | **Games started from ES-DE / Daijisho / Beacon / Cocoon** | `41b98bb1`, `51ad824e` (2026-12-21, 3.5.0 branch) | Medium; new intent entry in `MainActivity`. | **WAIT** (unreleased, still changing). Worth a look once 3.5.0 ships. |
| F8 | **Nintendo 64 as real cores** (Mupen64Plus-Next, ParaLLEl, Joey64's core), **Sega 32X** | 3.5.0 branch (`3bbc376b`, `ec673e21` hardware rendering on slot.'s GL context, `b2132afb`) | High: needs upstream's hardware-render path in `slot-retro`/`slot-gfx`, which the fork's koko pipeline also changed. | **SKIP for now** (decision D3). The fork hands N64 to the Joey64 app, which works today with 48 lines. |
| F9 | **Android games as a system, Back to slot. service, slot. as Home** | 3.4.0 (`AndroidGames.kt`, `SlotModeService.kt`, `SlotHome.kt`) | High (it is most of 3.4.0). | **SKIP**, but note it is upstream's answer to the same need as the fork's five emulator hand-offs: games in another app that return to slot. See 2.6. |
| F10 | slot. folder, RomM (saves, states, library, BIOS), Collections and Visibility, Cart Share, PICO-8, PokeDaisy core, Master System / Game Gear / Lynx / Pokemon mini, PC Engine HuCards, FinalBurn Neo, RG Rotate lid scenes, touch on the carousel, wallpaper mosaics, themes as files, netplay rollback | 2.5.0 to 3.4.0 | High each. | **SKIP.** The fork has its own answers for sync (Cloud Saves, ROM Sync, save export/import) and deliberately left these out (`RESUME.md`: "nothing of upstream's SMS/GG/Lynx/Pokemon mini", RG Rotate parked). Adding a second sync system (RomM or slot. folder) beside the fork's would hurt straightforwardness. |

### 1.5 Upstream's code overhaul as a model

Not a pull, but the most useful thing upstream did for robustness: `MainActivity` and `runtime.rs` split by subject, plus a test that the Kotlin and Rust native names agree (3.4.0 changelog; the test itself was not located on `upstream/main`, so "by a test" is upstream's claim). The fork's two files are now 2.5 times the size of upstream's. Section 2 and the action list come back to this. A cheap first step is verified to be clean today: all 104 Kotlin `external fun native*` declarations have a Rust export; four Rust exports have no Kotlin caller (`nativeGraphicsContextLost`, `nativeGraphicsReady`, `nativePresentationResume`, `nativeRendererShutdown` in `R/runtime/jni_exports.rs`; the same is true upstream).

### 1.6 Recommendation on the relationship with upstream

Keep the hard fork, and make borrowing routine instead of occasional:
1. A one-page `docs/upstream-watch.md` with the last upstream commit reviewed (today: `a8835a16` main, `b5bb86fe` 3.5.0) and the PULL/ADAPT/SKIP table above, updated at each fork release.
2. Core patches and tools are the cheap channel: `cores/*/*.patch`, `tools/home-art`, CI steps. Check them at every upstream release.
3. Stop tracking upstream features that duplicate a fork feature (RomM, slot. folder) unless the owner decides to switch (decision D2).

---

## 2. How well the fork's own features are built

Overall: the individual pieces are careful (atomic writes with fsync in ROM Sync, content-hash ETags, create-only and If-Match uploads, TLS host checks spelled out, 1,203 Kotlin `@Test`s and 1,480 Rust `#[test]`s, shared test vectors between Python and Kotlin). The weaknesses are not sloppy code. They are **volume, verification and shape**: a lot was added in six weeks, most of it has never run on a device, and it was added to two files and three integer tables that were already too big.

### 2.0 Cross-cutting findings (these matter more than any single feature)

| # | Finding | Evidence | Why it hurts |
|---|---|---|---|
| X1 | **Shipped without device verification.** | `CHANGELOG.md` v3.1.0: "Kotlin is built by CI only ... **Not verified on a device:** the ROM Sync fixes below beyond those checks, and Neo Geo Pocket labels"; `docs/cloud-saves.md:5` "Status: **not verified on device**"; `K/roms/android/ServerLibraryActivity.kt:68` "CI-unverified: not compiled or run locally"; the 3.0.22 and 3.0.23 entries say "not verified on a device" too. | Robustness. The two user-visible bugs the owner reported this round (NGP art, ROM Sync gaps) are both in code that was released unverified. Releases are outrunning playtests. |
| X2 | **Two monolith files, still growing.** | `K/MainActivity.kt` 4,923 lines (3,435 at the merge base; upstream is now 1,942). `R/runtime.rs` 10,235 lines; `Engine::handle` is one function of about 1,390 lines (`:3769-5160`), `Engine::draw` about 1,100 (`:8385-9486`). | Every feature and every parallel agent edits these two files: merge conflicts, and no reviewer can hold `handle` in their head. Upstream's split (section 1.5) shows it can be done mechanically. |
| X3 | **Bare integers as the Kotlin/Rust contract.** | UI actions are pushed as literals (`R/runtime.rs:1832` `push_back(40)`, `:3181` 23, `:3339` 16, `:3637` 18, `:4756` 15, `:4935` 22, `:6854` 52) and read by a `when` of literals (`K/MainActivity.kt:917-1026`, about 40 branches, numbers not in order). `MENU_TEXT` is a 178-entry array addressed by index with 17 retired holes (`R/runtime.rs:741-920`); row lists are index arrays (`:1112`, `:1439-1449`); settings rows are "keys" 106 to 160 scattered through docs. | One wrong number opens the wrong page or draws the wrong word, and nothing checks it. Straightforwardness for whoever (human or agent) adds the next row. |
| X4 | **Tests that fail are parked, and two crates are not in Checks.** | `checks.yml` runs `slot-android`, `slot-gfx`, `slot-retro`, `slot-achievements` and the Python suites, not `slot-ui` or `slot-store`; `test-apk.yml:116-119` says why (the toast test, a slot-store test). `RESUME.md` lists the same "known failures, not ours" in four sections (`every_toast_is_set_at_full_size`, `each_platform_takes_only_its_own_extensions`, `tests/cart.rs`, `insert_neighbour_motion.rs`). | `slot-ui` draws every menu and cart; `slot-store` scans the library. A known-red test hides the next real failure in the same crate. |
| X5 | **No panic guard at the frame entry.** | `R/runtime/jni_exports.rs:305-310`; see U3. | A single `unwrap` on an unusual library or label file ends the app with the running game unsaved. |
| X6 | **The release switch is a branch push.** | `test-apk.yml:22`: a push to `build/test-apk-v2.2.2` (a name from five weeks and 20 releases ago) builds and publishes unless the message has `[skip ci]`; `RESUME.md`: "a push without `[skip ci]` publishes". | One forgotten tag in a commit message is a public release. Agents commit to this repo all day. |
| X7 | **Two builds, one tested.** | The personal APK is the public APK re-packed after CI with BIOS, the koko bundle, label scans and a cloud preset with the password (`tools/fork-dev/personal-apk/`, `K/saves/cloud/android/CloudUi.kt:165-176`). Only the personal build is ever on a device. | The public build's branches (no koko: `R/settings.rs:783`; no label bundle; no preset) are exercised by unit tests only. Also: a personal APK must never be shared, it carries the server password. |
| X8 | **Handoff notes are archaeology.** | `RESUME.md` is 443 lines, its title is still "RESUME: Neo Geo (Geolith libretro core only)", and it stacks seven past rounds newest-first; `docs/` has 36 files, 5,354 lines, several superseded (`plan-saves-3.0.17.md`, `rom-sync-plan.md` next to `rom-sync-spec/`). | The owner's own resumability rule needs a short current-state file; a new session must read stale sections to find the live one. |
| X9 | **Hand-made threading everywhere.** | 85 `Thread`/`Executors` sites in main Kotlin (17 in `MainActivity.kt`, 15 in `CloudUi.kt`, 8 in `CloudStatesUi.kt`); each UI class re-implements `alive()` and `ui {}` (`CloudUi.kt:324-330`, `RomSettingsPage.kt`, `ServerLibraryActivity.kt`). | Lifecycle bugs (a callback into a dead Activity, two workers on one file) are the usual result. Hypothesis: none observed, but none could be, see X1. |

### 2.1 ROM Sync (3.1.0)

Size: 8,603 lines of Kotlin in `K/roms/**`, a 2,104-line PC tool (`tools/slot-roms/slot_roms.py`) and about 900 lines in the server.

- **Same rules written three times.** Ignore rules, hashing, units and name matching exist in Kotlin (`IgnoreRules.kt` 446, `RomHash.kt`, `RomUnits.kt`, `RomNames.kt`), in Python (`romsync_common.py`, 934 lines) and again as a reference (`docs/rom-sync-spec/reference/romsync_ref.py`, 471 lines), held together by shared vectors. The vectors are the right tool; the third copy is not needed once the first two pass. *Simplify:* delete or freeze `romsync_ref.py`, keep the vectors.
- **A module copied byte for byte.** `tools/slot-roms/romsync_common.py` is a copy of `tools/save-server/romsync_common.py` (verified identical; `tools/slot-roms/README.md:16-18` tells the maintainer to `cp` after each change). The changelog adds "copy it together with `save_server.py` when updating a running server". *Fragile for the one person who runs the server.* Fix: ship the server as one file (fold the module in at release, or a zipapp) and let `slot-roms` import from one place.
- **Three Library rows for one feature** (ROM Sync, Server Library, Clean Up ROMs: `R/runtime.rs:1112`), and the ROM Sync page is a column of 11 buttons, two of them counters ("REMOVED ON THIS DEVICE (n)", "KEPT ON THIS DEVICE ONLY (n)": `K/roms/android/RomSettingsPage.kt:86-123`). On/off settings are buttons whose text carries the value. See the menu spec.
- **Server Library is a separate Activity** with its own ListViews, cursor and button row (`ServerLibraryActivity.kt`, 1,020 lines, no test file; decisions are in the tested `ServerLibraryModel.kt`, 269 lines). It is the page that looks least like slot.
- **A feature that may be more than is needed:** the per-device request queue ("REQUEST FROM ANOTHER MACHINE", `RomRequests.kt` 370 lines, `slot-roms request`, the server queue). It lets the PC ask a handheld to fetch a game. Useful, but it is a second control path into the transfer engine. Decision D4.
- Known gaps (empty mount point, `samp1` date 0, 8.3 short name, "Not now" asked again, slow cancel, hashing during a listing) are **planned** (SPEC section 3); not repeated.
- Missing tests: nothing drives `RomSyncCore`/`RomTransferService`/`RomSyncJobService` (the Android glue, 553 + service files); the JVM tests stop at the planner and queue.

### 2.2 Cloud Saves and states

Size: 18,946 lines in `K/saves/**` (`CloudSync.kt` 2,329, `CloudStates.kt` 1,808, `CloudUi.kt` 1,574, `SaveUi.kt` 1,162, `CloudStatesUi.kt` 1,093). With ROM Sync this is about 27,500 lines: **sync is now the largest subsystem in the app.**

- **Two servers documented, one supported.** `tools/save-server/README.md` still calls Docker + `rclone serve webdav` "preferred", while `docs/cloud-saves.md:228` says "rclone ETag/precondition behaviour is unverified" and ROM Sync only exists in `save_server.py`. *Remove the rclone path from the docs* (keep one sentence that any WebDAV server holds saves, without promises). One server, one test matrix.
- **Own HTTP client.** `MiniHttp.kt` (705 lines) + `WebDavClient.kt` (975) implement HTTP/1.1 over raw sockets because `HttpURLConnection` refuses WebDAV verbs and OkHttp is not a dependency (`MiniHttp.kt:24-37`). It is carefully written and tested (`MiniHttpTest.kt` 542, `WebDavClientTest.kt` 952). Cost: one connection per request, `Connection: close` (`:27-28`), so every request over the tailnet pays a TLS handshake (effect on sync time is a hypothesis: measure a 200-game sync). Verdict: **keep**, do not grow it; if keep-alive or HTTP/2 is ever wanted, switch to OkHttp instead of extending it.
- **A state machine made of marker files, split across two languages.** `skip-resume.once`, `state-stale.once`, `state-export-protected`, `resume-failed.once`, `cloud-state.once`, `adopt-folder.once`, `prefer-solo-after-link.once`, `state-generation.active`: written and read in `R/game.rs`, `K/RetroArchStorage.kt:275-476`, `K/saves/SaveRestore.kt`, `K/saves/cloud/android/CloudStatesUi.kt:155-291`. Each one is a past bug fix. There is no single table saying who writes each marker, who clears it and what a stale one does. *This is the most fragile area of the app for save safety.* Fix: one doc table plus one Kotlin object and one Rust module that own the names; no string literals elsewhere.
- **Tuning knobs on the options page.** WAIT FOR CLOUD CHECK, launch budget and sync timeout are user rows (`CloudUi.kt:613-631`). A player cannot know good values. *Simplify:* keep Sync Mode and Cloud States; move the three under one "Advanced" row or drop them for fixed defaults.
- **Too many save concepts on one page.** Library lists Choose Save Folder, Choose Save State Folder, Share Core Saves, Export Saves, Import Saves, Cloud Saves, Clean Up Save Names (`R/runtime.rs:1112`), plus Save Backups in the pause menu and "SAVES NEXT TO MY GAMES" (`SiblingSavesFolder.kt`, 542 lines). Each is defensible; together a new user cannot tell which one protects them. Group under one "Saves" sub-page with a first line that states where saves live now (menu spec, step 2).
- Credentials: server password in the app's private preferences in clear (`CloudUi.kt:103`), server side `{SHA}` htpasswd lines (unsalted SHA-1, `save_server.py:76-98`). Acceptable **only** because the server is tailnet-only; say so in the README in one line.
- The six open review findings (fsync, import by file time, same-named ROMs, unconditional PUT, Windows replace, prune order) are **planned** (SPEC section 2); "unified manual states" is **planned** (item 6).

### 2.3 Labels and art

- Spread over `HomeCartLabels.kt` (999), `AutoCartLabels.kt` (648), `DiscLabels.kt` (477), `PersonalLabels.kt`, `LabelRescrape.kt`, `ArtGuess`, plus the Rust face cache (`R/cart_render.rs`, `R/cart_disk_cache.rs`). A label's life crosses five files and two languages; the NGP bug analysis in the SPEC needed five separate defects to explain one symptom. That is the sign of a pipeline with no single owner.
- The region rule (file-name tag, fan translation, header) is implemented three times: Kotlin `HomeCartLabels`, `NeoGeoArt`, Rust `home_pick` (`RESUME.md`, 3.0.16 Task C: "Kotlin/Rust combined ... parity hardening"). Parity is kept by hand.
- `AutoCartLabels.kt` and the pass orchestration in `MainActivity.kt` have no test file of their own.
- Public and personal builds label differently (bundled scans only in the personal APK), see X7.
- NGP art and the path-independent label cache are **planned** (items 1 and 4). Suggestion for the implementer of item 4: make it the moment to put "label state for one cart" behind one Kotlin class with one log line per decision; SPEC item 1.6 already asks for the log line.

### 2.4 Controls

- `R/controls.rs` (2,170) + `R/runtime/controls_ui.rs` (1,221) + Kotlin `isBuiltIn` in `MainActivity.kt`. Rebuilt on upstream's model in 3.0.13, which was the right call.
- Device rules were dropped on purpose with "restore from history if he reports a regression" (`RESUME.md`, controls rebuild: AYN/Odin/Thor name rule, re-listed built-in pad, 9db54dd / b4d2cbb). The newest commit on the branch is again a controller repair (`f71412b4`: "keep the controller list across a library rebuild; repair swapped ports once"). **Hypothesis:** controller identity across sleep, mode switch and library rebuild is still the least settled part of controls; it has no device-matrix test and cannot have one without a device.
- Upstream's later hotkey fixes are not in (U5), and the docket items (U6) are open.
- Ease of use: "Follow the controller I use" (default ON) plus manual Port 1/Port 2 pages plus per-pad Face Layout plus Swap Menu A/B. Fine for the owner; consider hiding the port pages while Follow is ON.

### 2.5 Shaders and koko

- Runner `crates/slot-gfx/src/koko/` (3,136 lines) with golden and runner tests in Checks: the best-tested fork feature.
- koko exists only in the personal build (bundle injected by `add_koko.py`); the public build skips Custom (`R/settings.rs:783`). Fine, but it means every koko path is a personal-build path (X7).
- Discoverability: presets are stepped with L1/R1 on a row that does not show the preset's name; **planned** (preset name on the Shader row, global default preset, parameter page).
- The screen-effect vocabulary is wide: Shader (per system), LCD Effect with parameter pages, Curvature, Dither Blending, Frame Blending, Black Frames (its own page), Bezel, Color Correction, and Custom presets with their own Curvature row. Not a bug. When the koko parameter page lands, it should replace rows where it overlaps (Curvature for Custom already duplicates `DO_CURVATURE`), not add to them.
- Parked "cost rule" would auto-revert a preset that runs fine (`docs/koko-parked.md`); keep it parked or delete the idea.

### 2.6 Hand-offs to other emulators (PSP, N64, PS2, Saturn, Dreamcast)

- Five objects with the same shape (`PspHandoff.kt`, `Joey64Handoff.kt`, `Armsx2Handoff.kt`, `YabaSanshiroHandoff.kt`, `FlycastHandoff.kt`; 323 lines, no tests) and a five-branch `if` chain in the frame loop (`K/MainActivity.kt:879-908`). *Simplify:* one table (system, package names in order, activity, MIME type, extras) and one `launch`; a JVM test for the table and the intent fields.
- Package ids are hard-coded in two places that must agree (the object and the manifest `<queries>` block, `AndroidManifest.xml:31-44`). A new emulator build with a new package id fails silently into the "Install ARMSX2" toast. One id looks like a typo but may be real: `come.nanodata.armsx2` (`Armsx2Handoff.kt:23`, manifest `:38`). **Hypothesis: verify against the store listing.**
- When the emulator is missing the player gets a toast (`:887-907`). A slot page with the emulator's name and an OPEN STORE row would be the straightforward version.
- There is no way back: slot does not know the game ended. Upstream solved the same need generally in 3.4.0 (F9). Not worth porting now; worth knowing before adding a sixth hand-off.

### 2.7 Settings and menus

- **Library is a flat list of 14 rows** with six visible at a time (`R/runtime.rs:1112`, `R/controls.rs:546`): Refresh Library, three folder rows, two save-folder rows, Share Core Saves, Redo All Labels, Export, Import, Cloud Saves, Clean Up Save Names, ROM Sync, Server Library, Clean Up ROMs. A destructive-sounding maintenance row (Redo All Labels) sits between folder choices and saves.
- Half of what those rows open is drawn by Android views that only approximate the slot look (one fixed dark palette in `K/SlotUi.kt:26-35` while the Rust menus follow Dark / Light / Original; seven pre-drawn headings, every other title a plain `TextView`: `SlotUi.kt:117-146`; no value column, no left/right to change a value). Full inventory and plan: `MENU-UNIFY-SPEC.md`.
- Two toast systems (Rust `slot_ui::toast` through `set_message`, Android `SlotToast`).
- `R/settings.rs` is 2,982 lines, a third of it migrations and tests of migrations for formats older than the fork. Leave it; do not add to it: new fork settings groups (ROM Sync, Cloud) already live in Kotlin preferences, which is a second settings store. Document which store owns what in one table.

### 2.8 What to simplify or remove (summary)

| Candidate | Action | Risk |
|---|---|---|
| Docker / rclone server path | Remove from docs as a supported setup | none |
| `romsync_ref.py` third implementation | Freeze or delete; vectors stay | none |
| Byte-copied `romsync_common.py` | Single source, one-file server | low |
| Cloud options: launch budget, sync timeout, wait toggle | Fixed defaults or one Advanced row | low |
| ROM request queue | Owner decides (D4) | medium if removed (server + CLI + app) |
| Five hand-off objects | One table | low |
| Known-red tests | Fix or delete, then put both crates in Checks | low |
| koko cost rule idea | Drop | none |
| Stale `RESUME.md` sections and superseded docs | Move to `docs/archive/`, keep a one-page RESUME | none |

---

## 3. Prioritized action list

Order is by robustness gained per unit of work. Sizes: S = under a day, M = a few days, L = a week or more. Every item gets a separate Opus review before it is reported done (subagent standard); the model named is the implementer. None of these overlaps the ten planned items except where noted.

| # | Action | Size | Model |
|---|---|---|---|
| 1 | **Core cheat patches** (U1, U2): add upstream's six patch files, add the two mGBA names to `build-mgba-android.sh`, let CI test-apply against the fork's Snes9x and Genesis Plus GX pins. | S | sonnet |
| 2 | **Frame panic guard** (U3): `catch_unwind` around `nativeDrawFrame`, save the game, log to Debug Log, abort. One Rust test with an injected panic. | S | sonnet |
| 3 | **Make Checks whole** (X4, U13): fix or delete the parked tests, run `slot-ui` and `slot-store` in `checks.yml`, add the Android Lint report step. | S-M | sonnet |
| 4 | **Safer release switch** (X6): publish only from `workflow_dispatch` with `publish=true` (or a tag), never from a branch push; rename the build branch. | S | haiku |
| 5 | **SAVE FAILED menu** (U4): Retry / Cancel / Eject without saving. | S | sonnet |
| 6 | **Name the integers** (X3): one Rust enum for UI actions, Kotlin constants generated or checked from it by a test that fails on a missing or duplicate number. No behaviour change. | S | sonnet |
| 7 | **Device verification pass** (X1): one `docs/device-checklist.md` collecting every "not verified on a device" item since 3.0.17, grouped into a 30-minute Odin session; a release note may not say "not verified" for save or sync code. | M | haiku compiles the list; the owner runs it |
| 8 | **Hotkey fixes** (U5) by porting upstream's two tests first, then **Hotkey Button remap and C/Z** (U6). | M | sonnet |
| 9 | **Menu unification steps 0 to 3** (`MENU-UNIFY-SPEC.md`): palette and headings parity, Library regrouped, one page builder. | M | sonnet |
| 10 | **Save markers under one owner** (2.2) and trim the Cloud options page. Do it together with the planned save-sync findings, same files. | M | opus |
| 11 | **Split `MainActivity.kt` and `runtime.rs` by subject** (X2), mechanical moves only, file names as upstream's. Only in a quiet window: after the next-round worktrees have merged, with no other agent on those files. | L | sonnet moves, opus plans the cut and reviews |
| 12 | **Small clean-ups in one pass:** hand-off table with tests (2.6), one-file server and rclone path removed from docs (2.1, 2.2), `RESUME.md` cut to one page with old rounds archived (X8), `docs/upstream-watch.md` (1.6). | S-M | haiku |

### Decisions for the owner

- **D1. Menu approach.** Recommended: the hybrid in `MENU-UNIFY-SPEC.md` (keep Android views for forms and the Server Library, make them pixel-true and theme-true first; move plain list and confirm pages into the slot renderer afterwards). The alternative is to stop after the first half.
- **D2. Upstream relationship.** Recommended: stay a hard fork, borrow fixes and patches, do **not** adopt RomM or the slot. folder beside Cloud Saves and ROM Sync.
- **D3. Nintendo 64.** Keep the Joey64 hand-off (recommended for now), or plan to port upstream's N64 cores after 3.5.0 is released.
- **D4. ROM Sync request queue** ("REQUEST FROM ANOTHER MACHINE", `slot-roms request`): keep, or remove to shrink the feature.
- **D5. Optional upstream features:** RetroAchievements fixes (U10), rumble levels, volume hotkeys, status-bar parts OFF (F5), custom cheats and the cheat catch-up (F6). Each is small; none is needed for robustness. Say which are wanted.
- **D6. Refactor window** for action 11: it needs about a week in which no other branch touches `MainActivity.kt` or `runtime.rs`.
- **D7. Release rule:** agree that save and sync changes are not released until the device checklist for them has been run (action 7).
