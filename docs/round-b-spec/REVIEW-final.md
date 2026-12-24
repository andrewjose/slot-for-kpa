# slot AJ 3.3.0: final review before the playtest build

Reviewed: `int/round-b` at `794cc3b3` against 3.2.0 (`1ef512f2`). Review only, no product code changed.
Short paths: `R/` = `crates/slot-android/src/`, `K/` = `android/app/src/main/java/fyi/slot/konkr/`.

## Verdict

> Status 2026-12-23, after the fixes: F1, F2, F3, F4, F6, F8 (the loop) and F9 (docs) are done; F5 and F7 stay as known issues. See the status line under each finding, and the section on Clean Up and ROM removal.

**Not ready for the playtest build yet: one must-fix (F1), one that should go in with it (F2), and PLAYTEST.txt needs three additions (F3).**
The save-name and takeover code is careful: every file that is replaced is copied first, and I found no path that deletes or silently overwrites a battery save, in the engine or in the launch import. What I found is about slot.'s own files (resume point, Polaroids, links) being left behind under their old id after the update, and about which of two saves goes on.

## What was run

| Check | Result |
|---|---|
| Rust `cargo +stable test -p slot-android --lib --offline` at HEAD | 528 passed, 2 ignored |
| JVM tests (copy of `/home/claude/rbn-kt/run.sh`, own output folder) at HEAD | 1623 passed |
| Off-device launch/eject harness (copy of `/home/claude/rbt-saf`, real `RetroArchStorage` over a fake SAF tree) | 3056 checks, all ok |
| Throwaway Rust tests of `save_names` / `takeover` / `moved_files` (scratch crate outside the repo) | F1, F2, F6 below reproduced; empty device clean |
| HEAD's `test_a_device_ignore_list_under_devices_is_read_only_and_never_content` against the server files of `538813ce` | passes |

"Confirmed" below means reproduced by a test or traced end to end in the code. "Plausible" means traced, but it depends on timing or on Android behaviour that cannot be run here.

## Findings, ranked

### F1. MUST FIX. A cloud sync at the first start can get ahead of the save-name pass and leave a game's Polaroids and resume point behind

> Status 2026-12-23: **FIXED** in `867fdb42` (engine) and `49ae8e0c` (gate). `RunControl.holdForNames` / `namesDone`: automatic runs and the setup sync answer BUSY / not reached and come again, Sync Now and the uploads after an eject wait and can be cancelled, Clean Up is refused. The gate opens after the pass of the first scan, without ROM folders or access (the pass then runs over the stored index), after a failed or incomplete scan, in a `finally`, and after 10 minutes. Later passes exclude cloud runs. Files a sync wrote first are joined, not taken for the game's own. Tests: 3 in `CloudCancelTest`, 2 in `save_names`. The calls in `MainActivity` are compiled, not run.

**Where.** `K/saves/cloud/android/CloudAuto.kt:133-143` (`onForeground` -> `step(START)`), `K/saves/cloud/AutoSyncPolicy.kt:69` (START is due at once), `K/saves/cloud/android/CloudUi.kt:2184-2243` (`oneRun` takes `libraryNow()` from the stored cache and goes on to `states.follow`). Writers under the new id: `K/saves/cloud/android/CloudStatesUi.kt:393` (`cloud-state.once`), `K/saves/cloud/android/CloudManualStatesUi.kt:207` (`setLinks`, `ManualLinks/<id>.<core>.links`), `K/saves/android/AndroidSaves.kt:441-453` (adopt marker / stale guard after a download). The rule that then skips the game: `R/save_names.rs:366-367` (`!files.is_empty(&new)` -> left alone) and `R/save_names.rs:290-295` (the launch settles the id without bringing anything).

The comment at `K/MainActivity.kt:4703` says "a sync must not write under a new id first", but only `libraryReady` waits for the scan. The automatic sync of the first `onResume` does not.

**Sequence.**
1. Device B has 3.2.0, Cloud Saves on Automatic, Sync Save States on. Game G has a resume point and Polaroids, all under `sha256(uri)`.
2. Device A played G or made a Polaroid since B last synced (PLAYTEST step 12 sets this up on purpose).
3. B is updated and opened. The scan starts; the START sync starts too and uses the stored library.
4. The sync pulls a state of G before the scan reaches `followSaveNames`. It writes `ManualLinks/<new id>.mgba.links` or `<new id>.mgba.cloud-state.once`.
5. The scan's `rekey` finds files under the new id and leaves G alone. G's first launch marks the id as settled.
6. G has no Polaroids and no resume point of its own. They are still on disk under the old id, and nothing in 3.3.0 brings them back.

**Status.** Engine side confirmed by a throwaway test: one file under the new id (`links`, `cloud-state.once` or `adopt-folder.once`) and neither `rekey` nor the launch brings the old resume state or the Polaroid folder along. The Kotlin triggers are traced; who wins the race on a device is plausible, more so with a large library on an SD card.

A second, smaller effect of the same gap: `stateFacts` (`CloudStatesUi.kt:218`) looks for `state-stale.once` under the new id before the rekey, so a resume state that is marked as older than its save counts as good for that run.

**Fix.** Hold every cloud run until the save-name pass of this start is over: a flag set at the end of `followSaveNames` (and on the paths that skip it: no ROM folders, scan failed, incomplete listing kept), read in `CloudUi.oneRun`, the manual SYNC NOW, the setup sync and the eject push queue; answer BUSY until then so the policy tries again. Hold it again while a later `followSaveNames` runs. This also closes the small window between a takeover replacing `Saves/<core>/Game.srm` and `settleTakenOver` clearing the cloud base. As a second line in the engine: when the new id is not settled and its files do not collide with the old id's, move the old ones in beside them instead of skipping.

### F2. SHOULD FIX with F1. A "Game (folder)" game whose copies were not compared in the first scan goes on with the older save

> Status 2026-12-23: **FIXED** in `f97310b4`. The scan marks such copies (`copy_uncompared`), Rust leaves them and their name alone (`uncompared`) until a scan has compared them or one is launched. The old-names notice waits as well. Tests: 2 in `save_names`, 3 in `RomCopiesTest` / `SaveNameCleanupTest`. Left: a pair that can never be compared (`.ccd`, `.mds`, lone `.m3u`, unreadable) waits for its launch.

**Where.** `K/MainActivity.kt:4674` and `:4704` (the takeover runs in the same scan that may not have compared the copies; `RomContent` reads for 8 s per scan, `K/RomCopies.kt:216-219`), `R/save_names.rs:377-411` (`take_over_all` treats copies without `copy_of` as two versions), `R/save_names/takeover.rs:71-76` (`target`).

**Sequence.** Two All Systems folders with the same ROMs (the layout that made "Game (folder)" names). Both copies of a game were played under 3.2.0, the second folder's last. After the update the first scan runs out of its 8 seconds before this pair is hashed. Both carts show, so the first folder's copy takes "Game" with its own, older save, and the second keeps "Game [code]". The next scan finds them identical and hides the second. The one cart now starts the older save; the latest one is under the coded name until Clean Up. Nothing is lost, and the old-names notice comes, but PLAYTEST step 1b ("the same spot") fails for such a game.

**Status.** Confirmed by a throwaway test (not compared: "a's older" goes on and one fix is left for Clean Up; compared in time: "b's latest" goes on). NAMES.md lists it under known limits; with a mirrored library it is the usual case, not the rare one.

**Fix.** Mark the entries of a same-name group whose comparison returned "not known" in the JSON for `nativeSaveNamesRekey`, and let `take_over_all` leave such a game waiting (as it does for the running game). A launch before that still takes the started copy alone, which is right for a launch.

### F3. MUST DO before handing the build over (docs only). PLAYTEST.txt misses the riskiest new paths

> Status 2026-12-23: **DONE.** PLAYTEST.txt: step 1 with the cloud on Automatic and a state of the other device, 1a, 1b with both copies played, 4b, 10 with an extra file, 12b, and part 4B (ignore rules, 8 steps).

- **Per-device ignore rules have no step at all.** The feature was merged after the checklist was written. Add the eight steps of `changes/DEVRULES.md` ("Device checklist"), above all 4 (nothing on the handheld is removed) and 6 (queued downloads leave the queue).
- **Step 1 does not say how Cloud Saves is set.** Add: do step 1 once with Cloud Saves on Automatic and Sync Save States on, with a state on the other device that this one has not pulled yet, and check the Polaroids of that very game (F1).
- **Step 1b does not say which copy was played last.** Add a game where both copies were played and the second folder's was last (F2).
- Smaller: a game started right after the update, before the scan ends; `Tetris.gb` beside `Tetris.gba` (NAMES.md check 4 is not in the list); an extra save file (`.flash`, `.mcr`) replaced while the game runs (step 10 has only `.srm`); one device on 3.3.0 and the other still on 3.2.0 for a day (step 12 updates both at once).

### F4. Low. One game whose private files cannot be renamed stops the rename for every game after it, at every scan

> Status 2026-12-23: **FIXED** in `8801f9d0`. Logged, and the next game is done. Test: `a_game_that_cannot_be_renamed_does_not_stop_the_others`.

**Where.** `R/save_names.rs:369` (`files.carry(old, &new)?` inside the loop), `R/save_names.rs:352` and `:348`.
**Sequence.** A rename fails for one game (a Polaroid folder that already exists under the new id, an unreadable entry). `rekey` returns the error, `followSaveNames` logs "-1", and the games that sort after it are never renamed by a scan. Their first launch still brings their own files, so the effect is the gap of F1 staying open longer.
**Status.** Confirmed by reading; not reproduced.
**Fix.** Log and go on to the next game; return the count and the first error.

### F5. Low. A takeover that keeps failing makes the game unstartable, and the message always blames disk space

> Status 2026-12-23: **OPEN, known issue** (as agreed; in `docs/save-names.md`).

**Where.** `R/save_names.rs:284-288`, `R/runtime/jni_exports.rs:735-738`, `K/MainActivity.kt:2274-2277`.
**Sequence.** Any I/O error in `take_over` (not only a full disk) returns the empty name; the launch stops with "free some space and try again", at every launch, with no way round.
**Status.** Plausible (the files are in the app's own storage, so errors are rare).
**Fix.** Put the error's kind in the message and the Debug Log line on screen; after a failure that is not `StorageFull`, offer Library > Saves > Save Backups in the text.

### F6. Low. Neo Geo Pocket: the resume point and Polaroids made with the core that is not selected are left behind

> Status 2026-12-23: **FIXED** in `af54ab1f`. The files of the core that is not selected go to its own name first (`split_cores`). Tests: 2 in `save_names`.

**Where.** `R/save_names.rs:73-75` (Beetle NeoPop and RACE are two families, so two private ids), `R/moved_files.rs:132-149` (`carry` moves the files of every core under the old id to one new id).
**Sequence.** A game played with both cores under 3.2.0. The rename goes to the id of the selected core's family. Switching to the other core later finds nothing: its state and Polaroid folder are under the first core's id.
**Status.** Confirmed by a throwaway test. NGP is the only shelf whose two cores are in different families.
**Fix.** In `carry`, when the families of a file's core and of the target differ, move that file to its own family's id; or put RACE in NeoPop's family for the id only.

### F7. Low, known limit worded too kindly. The same file name on GB and GBA (or NES and FDS) is one save until one of them is started

> Status 2026-12-23: **OPEN, known issue** (as agreed; in NAMES.md and `docs/save-names.md`).

**Where.** `R/save_names.rs:138-152` (`by_rule` answers the plain name for both while there is no claim), `K/saves/LibraryGames.kt:75-78` (`copiesOf`), `K/saves/android/AndroidSaves.kt:262-270` (`copies`, `home`).
**Sequence.** A fresh device after Set Up From Server has both `Monopoly (USA).gb` and `Monopoly (USA).gba`. The cloud save `mGBA/Monopoly (USA).srm` of one of them is pulled, with a base. The other system's game is started first, takes the plain name and loads that save; what it writes is then pushed as the newer one. `NAMES-SPEC.md:55` says the first sync asks; it does not when the save was pulled before the launch. The server's `_versions` and the device's backup still have the old one.
**Status.** Traced, not run. Needs two games with exactly the same file name on the two systems.
**Fix (later).** Let `peek` answer the tag for the system that does not own an existing save of that name, or fix one system as the tagged one. For now: say it in the known limits.

### F8. Low. With copies on a provider that gives no file dates, the library can rescan every few seconds without end

> Status 2026-12-23: **FIXED (the loop)** in `f97310b4`: files without a date no longer ask for another scan. Such pairs are still compared again at each scan. Test in `RomCopiesTest`.

**Where.** `K/RomCopies.kt:212` (a hash is kept only when `modified > 0`), `K/MainActivity.kt:4709-4712` (another scan after 5 s while `unfinished && compared > 0`).
**Sequence.** Many same-named pairs of equal size on a document provider without a last-modified column: every scan hashes for 8 s, keeps nothing, and asks for another scan.
**Status.** Plausible. Android's own storage provider gives dates, so the owner's devices should not see it.
**Fix.** Keep the hash by address and size when there is no date, or stop asking for another scan when the last one kept nothing new.

### F9. Low, docs. After a takeover with a save folder, the cloud question may not come

> Status 2026-12-23: **FIXED (docs).** NAMES.md says when the question does not come. The behaviour is unchanged: no save is lost.

**Where.** `K/saves/TakenOver.kt:36-39`, `K/saves/android/AndroidSaves.kt:535-542`, `NAMES.md` line 62 ("in both save-folder settings").
**Sequence.** The cloud base is cleared at the takeover, but with a save folder the sync reads the folder's file, which is still the old copy until the game's first launch. A sync in between finds folder and cloud equal and records the base again. The first launch then replaces the folder's copy (kept as `.folder-<date>`), and the eject pushes the taken-over save without a question.
**Status.** Traced, not run. No save is lost: the replaced one is the device's own older copy, and it is kept in the folder, in Save Backups and on the server.
**Fix.** Correct the sentence in NAMES.md, or clear the base again when the launch drops the `.taken-over` note.

## Traced after the review: Clean Up Save Names, and ROM removal with the ignore rules

**Library > Clean Up Save Names** against the takeover, hidden copies and the cloud. In order: the base of the plain name is cleared, so a cloud save that differs is a question and never a silent upload; one coded save per target name in each run; an uncompared or waiting game can be cleaned by hand; the exclusive side of the run lock keeps syncs out. Found and fixed:

- **C1 (was a wrong save going on).** Where the coded save won, the save folder can still hold another save than slot.'s own storage: the plain one when the coded save was only in slot., or an older coded one when an eject had not reached the folder. All "last seen" prints were dropped, so with no resume point the next launch took the folder's older save, and the eject sent it on. Now that launch asks (`RetroArchStorage.nameTaken`). Reproduced in the harness first (9 checks failed), 48 new checks pass.
- **C2.** KEEP THE PLAIN COPY / KEEP BOTH with the plain save only in the save folder: the coded save was copied to slot.'s own storage under the plain name, and its resume point went along as if it had won. Now nothing that the plain name has is brought in. Test: `thePlainSideKeepsItsSaveAlsoWhereOnlyTheCodedOneHasAFile`.
- **C3.** A game paused under its coded name was synced again under the plain one. It stays paused.
- **C4, Share GBA Saves (also after a takeover).** After RESUME at the folder question, every eject refused with "changed outside Slot", so slot.'s save never reached the folder. The save that was passed over is now replaced (it is kept as `.folder-<date>`). Found by the new harness checks.
- **Open, low.** Coded and plain save in two ROM folders, the coded one downloaded and not started since: USE THE CODE-NAME COPY goes on with slot.'s own copy of it, the downloaded one goes to Save Backups with the notice. No loss.

**ROM Sync removal and Clean Up ROMs** against the device's list on the PC. In order: a rule never deletes; an ignored file is never read as removed or gone; with the list unknown there is no listing, so nothing is offered; removal touches ROM files only, never saves. Found and fixed:

- **R1.** A game with one file that a rule skips (one disc, one track) was offered without that file; removing it left half a game. Such a game is now left whole. Test: `aGameWithAFileThatARuleSkipsIsNotOfferedInPart`.
- **R2.** Saves with the ROMs: when the first copy's ROM is removed or moved, the game saves in another folder. A save that a sync had just put in the first one stayed behind, and a launch without a connection went on from slot.'s older one, whose next upload could replace the newer one on the server (kept in `_versions`). The noted save now comes along (`saves/DownloadedSave.kt`, 5 tests; its Android side is compiled, not run).

## Checked and found in order

- **Server of `538813ce`.** The only new request is `GET slot-roms/_devices/<name>/.slotignore`; HEAD's test for it passes against that server's files. The slot table uses conditional PUT (`If-None-Match: *`, `If-Match`), which that server already checks. The newer server's refusal of unconditional save PUTs (428) is not needed by the client. No real host, user or password is in this file or in what I added.
- **Takeover (`R/save_names/takeover.rs`).** Order of work and repeat after a cut-off; a replaced plain save is copied to `FolderBackups` before `put`; a state-only winner leaves the plain save in place; blank saves; identical copies with the last played one winning; two versions each keeping their own. The first launch after it with a save folder: all 157 harness checks pass.
- **Engine and app agree on the name.** `family()` maps every core key and folder name of `Systems.FOLDERS` to the same family, so `PrivateId` is the same on both sides. `prepare_game_core` has one call site, so `launched` is asked once per launch.
- **Empty device.** `rekey`, `plan` and `launch` on a files folder with nothing in it: no error. With no ROM folder there is no scan and no `followSaveNames`. The welcome page shows only in a build with a server preset.
- **Systems that slot. hands to another emulator** (PSP, N64, PS2, Saturn, Dreamcast) do not pass through the private id.
- **Background jobs** (`SyncUploadJob`, `RomSyncJobService`) do not reach `PrivateId` without the activity, so the JNI call cannot be made before the library is loaded.
- **Eject backups** (`RetroArchStorage.writeSaf`, `changedSaveBackup`): a dated copy only when the folder's file is not the last print; the harness's "no outside change, no new files" cases pass.

## Not reviewed in depth

The stretcher's DSP (`R/audio_stretch.rs`), the koko parameter page, the slot planner of B1 to B3 beyond where it meets the save names (it had three reviews), and the setup pages beyond the calls they make on the UI thread. `MainActivity`'s glue was read, not run: nothing in 3.3.0 has run on a device.
