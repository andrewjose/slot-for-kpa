# Spec: save names follow the file name (slot AJ 3.3.0)

Status: spec only, no code changed. Written from reading `int/round-b` at `f3f5b050`; nothing here was run or tried on a device. The two points marked **check** were traced in step 1 (by reading only): see "Step 1 results" at the end. The sections below are already adjusted to them.

Short paths: `R/` = `crates/slot-android/src/`, `K/` = `android/app/src/main/java/fyi/slot/konkr/`.

## 0. Changed by the owner on 2026-12-23, after step 1

This replaces 1.4, 1.5, D5 and the `SaveHomes` parts of sections 3, 4 and 6 below.

- **Identical copies show once.** Same file name (without extension), same shelf, same bytes: one cart, that of the first ROM folder in the list; inside one folder the less deep one, then by address. Never by when it was found. ROM files are not touched. When the shown one is gone, the next one shows, with the same save, states, favorite and settings.
- **Other content with the same name** (a revision) shows as its own cart, with its folder's name on the label. They still share one save and one set of states.
- Compared by size, then by hash, off the UI thread, and the hash is kept. Images above 64 MiB by samples. A cue or GDI sheet and a multi-disc set are compared with all their files. Not readable or not sure: both show.
- **The save folder** ("with the ROMs") of a name is that of its first copy, by the same order. Nothing is stored: `Saves/SaveHomes.tsv` is not made.
- A save that differs in another copy's folder is not ignored: it goes to Save Backups once, and the player is told.

## 1. The rule

**The save name of a game is its ROM's file name without the extension. Where the file is does not matter.**

- Same name and same system, in any folder, any ROM folder, on any device: one save name. Battery save, `.rtc`, `.nv`/`.mcr`/`.flash`/`.ngf`, auto and manual states, state pictures, Polaroids, resume point, autosave backups and cloud names are all shared.
- The extension does not count (decision D1): `Game.sfc`, `Game.smc` and `Game.zip` of one system are one game, as in RetroArch.
- No new ` [8 hex]` name is ever made. `save_names::suffix` goes.

### 1.1 Different systems in one save folder

Only two save families hold more than one system (`Systems.coresFor`, `save_names::family`):

| Family | Systems | Shared folders |
|---|---|---|
| `handheld` | **GB** (`.gb` and `.gbc` count as one), **GBA** | `mGBA` (also `Gambatte`, `gpSP` through Share Core Saves) |
| `nes` | **NES**, **FDS** | `FCEUmm`, `Nestopia` |

Every other family has one system, so its answer is always the plain name and nothing is stored for it.

In those two families the first system to launch a name keeps the plain name. A different system with the same name gets a fixed tag from its system, not from its address: `Tetris [GBA]`, `Tetris [GB]`, `Zelda [FDS]`, `Zelda [NES]` (cut to 200 characters like today). Every device that sees the clash makes the same tag.

Stored in a new small table `Saves/SaveSystems.tsv`: `family <TAB> system <TAB> stem <TAB> assigned`, one row per (family, system, stem), written only by a real launch, atomically, as today.

`Saves/SaveNames.tsv` is not written by launches any more. It stays on disk, 4 columns, readable by 3.2.0 (rollback), and is read for two things only: step 1 and step 4 below.

### 1.2 `decide`, in order (replaces today's `decide`)

Input: both tables, family, system, uri, stem.

1. **Old answer stands.** `SaveNames.tsv` has a row for this (uri, stem): its `assigned`, plain or coded. A game that has a coded name today keeps using it until Clean Up (section 3).
2. Family has one system: `stem`.
3. `SaveSystems.tsv` has a row for (family, system, stem, without case): its `assigned`.
4. The plain name belongs to another system when either holds: a `SaveSystems.tsv` row of another system in the family has `assigned` equal to `stem` (without case); or a `SaveNames.tsv` row of another uri in the family (or the old no-family format) has `assigned` equal to `stem` and its uri ends in an extension of another system of this family. Then: `stem [SYSTEM]`.
5. Else `stem`.

`resolve` writes the (family, system, stem) row when it answered through 4 or 5, and also after step 1 answered the plain name in a two-system family (so the claim no longer depends on the old table). `peek` never writes. Both gain one argument, the system (the platform name, `Systems.GBA` = `Platform::dir_name()`), from `runtime.rs:5677` and from Kotlin (`MainActivity.kt:2287`, `AndroidSaves`).

Known limits, accepted:
- Who keeps the plain name is first-come per device. Two devices that launched `Tetris.gb` and `Tetris.gba` in opposite order disagree; with cloud sync the first sync of `mGBA/Tetris.srm` asks (no base on one side), it does not merge.
- A device that has only one of the two uses the plain name for it, as today and as RetroArch does.
- An old plain row whose uri has no readable extension (a `.zip`) is not seen as another system by step 4.
- A tag stays after the other system's ROM is deleted. Not cleaned in 3.3.0.

### 1.3 The private files follow the name too

Today slot's own files are named by `sha256(uri)` (`RetroArchStorage.romIdentity`, `moved_files::rom_id`; the engine takes it from the ROM cache file name, `R/game.rs:860`): resume states and their generations, the guards (`state-stale.once`, `skip-resume.once`, `adopt-folder.once`, `cloud-state.once`), `ManualLinks/ManualImports/ManualExports/SharedGBA`, `FolderSync/*/<id>.*`, and the Polaroids in `States/<system>/<core>/<id>/`.

With shared names this must change, or two copies of one game would share a battery save while each keeps its own resume state and guards, and the copy played less recently would resume an old state and write an old save back (the hazard `MOVE.md` describes).

New id, same shape (64 hex), so every file pattern and `moved_files::Index` keep working:

`private_id = sha256("slot-save-name\n" + family + "\n" + save stem)`

One Rust function, `save_names::private_id(core, save_stem)`, exported by one JNI call; Kotlin does not reimplement it. `R/game.rs:860` computes it from `which` and `rom_stem` instead of the cache file name. The ROM cache file itself stays named by the uri (two different files must not share a cache entry). Checked in step 1: every use of `id` in `game.rs` is a private-file name, none is a cache key. `MainActivity.kt` uses one `digest` for both jobs and must be split (R1.3).

`last_gba_core_<id>` moves to the private id too (R1.3). Not changed, still per ROM address: the per-game core choice (`core_selection::key`), per-game options, `rom-identity.tsv`, the ROM and disc caches. Two copies set to different cores have different save files unless Share Core Saves is on.

### 1.4 One save name, one save folder (added by step 1)

With saves or states "with the ROMs", two copies can have two different system folders. One name with two folders does not work (sequences in R2). So a save name has one **home**: the system folder that "with the ROMs" means for every copy of that name, for saves and for states.

`home(family, save stem)`; candidates are the writable `romFolderRoot`s of all library copies with that family and save stem, plus the copy being launched:

1. One candidate: that one. Nothing is stored or read. This is every game without a second copy in another system folder, and it behaves as in 3.2.0.
2. A row in `Saves/SaveHomes.tsv` (`family <TAB> stem <TAB> root`, Kotlin-owned, `AtomicText`) that names a candidate: that one.
3. Otherwise, the folder named in the newest `FolderSync/<Core>/<stem>.srm.seen` of the family's cores (where slot. last saved it), if it is a candidate; else the only candidate that holds a save of that name; else the launching copy's own. A launch writes the row; every other caller only looks.

A chosen save or states folder is not affected: it is one folder already.

- When a launch first writes the row and another candidate holds a **different** plain save, slot. asks once which one to use (existing two-way question, both sides with time). The one not used stays in its folder, untouched and unread.
- When the home is no longer a candidate (card removed, that copy deleted), step 3 picks a new one. The private copy goes along. If the new folder has a different save, slot. must ask even without a resume point: `importBeforeLaunch` treats "a print exists, but for another folder, and the folder's save differs from slot.'s own" as ASK. Today it silently takes the folder's file.
- `romFolderRoot` exists twice (`MainActivity.kt:3390`, `AndroidSaves.kt:228`). Both become one function that takes the save name. In `loadGameFromSaf` the save stem must then be resolved before the folders.

Accepted limits: the second copy's saves are not beside that ROM; a save that RetroArch or a sync puts into the folder that is not the home is not noticed after the first question.

### 1.5 The library must keep both copies (added by step 1)

`LibraryCache.parse` drops the second entry with the same (core, save stem). Today that hardly happens; with shared names it happens for every second copy, **with any save location**. `LibraryIndex.byUri` must find every copy (parse all, keep an alias table); `games` stays one entry per save for the cloud and backup loops. The rekey, `home` and the Clean Up planner get all copies.

## 2. What a normal update does (no coded names on the device)

Nothing visible. Save names are what they were. One quiet step:

**Rekey.** `save_names::rekey(storage, library)` (library = `[{core, system, uri, stem}]`), using `moved_files::Index::carry` changed to take two ids instead of two uris. For each library game: `old = sha256(uri)`, `new = private_id(core, peek(...))`. If `old` has files and `new` has none: carry (rename, journaled by `<new>.moved-from`, finished by the next run if cut off, as today). If several library ROMs map to one `new`: the one with the newest file wins, the others stay on disk under their old id. Nothing is deleted.

- Runs where the moved-ROM hook runs today (`MainActivity.scanLibrary` on the scanner thread before `libraryReady` starts a sync, and `publishPendingLibraryIfIdle`), never while a game runs. It needs none of today's Android facts or gates.
- `resolve` also carries for its own game when `new` is empty, so a launch before the first complete scan is safe.

After this a moved ROM needs no handling at all: its name and its private id do not depend on where it is.

## 3. Migration of coded names (`Name [1a2b3c4d]`)

Rules: no coded file is deleted, renamed or overwritten, on the device or in the cloud. A game that uses a coded name keeps using it (step 1) until the owner runs **Library > Saves > Clean Up Save Names**. Nothing switches saves silently.

After the first complete scan on 3.3.0, if the plan below is not empty, one notice: "N games still use an old save name. Library > Saves > Clean Up Save Names." (once per version).

### 3.1 Plan (`save_names::plan`, simpler than today)

A fix is offered for:
- every library game whose own `SaveNames.tsv` row is coded; today's condition "every holder of the plain name is gone from the library" is dropped, because a second copy of the same game is now the same game;
- every coded row whose uri is no longer in the library, when a library game of the same family, stem and system (system from the uri's extension; a single-system family needs none) exists. Under the new rule that old save belongs to that game.

The target name is what `decide` answers without step 1 (the plain name, or the system tag).

### 3.2 Screens (reused as they are)

`SaveNameCleanup.preview/classify/execute/choose`, `SavePages.cleanUp`, the three choices, the journal, the exclusive cloud gate and the "a game is running" refusal stay.

- **Ready**: nothing exists under the target name in any place (save folder, private `Saves/`, `States/`, states folder, the family's other cores), **and the target's private id has no files** (new check; a game with no battery save has only those). Coded files are copied to the target name, create-only, then the row is switched.
- **Needs your choice**: anything exists there. Typical case: copy A has `Game`, copy B has `Game [hash]`. The existing screen shows both sides with size and time:
  - USE THE CODE-NAME SAVE: each plain file is first kept aside as `<name>.kept-<time>`, read back, then replaced.
  - KEEP THE PLAIN SAVE: plain files stay; only missing ones are copied.
  - KEEP BOTH: plain stays, the coded files are also copied to `<plain> (code xxxx)`.
- Saves "with the ROMs" and the two copies in different system folders: the choice also sets the home (1.4). USE THE CODE-NAME SAVE makes the coded game's folder the home. KEEP THE PLAIN SAVE and KEEP BOTH make the plain save's folder the home **and copy nothing to a plain name in the coded game's folder**. Without this, KEEP THE PLAIN SAVE creates the coded save under the plain name in the second folder, and that copy's next launch can load it (R2, sequence 8).
- Two coded saves for one target: one is handled per run; the next preview shows the other as a choice.

### 3.3 Apply (`save_names::apply`)

Under the registry lock: the row `(uri, stem, coded)` gets `assigned = target`. The removal of "stale holder" rows goes. Then the private files: when the coded side won (Ready, or USE THE CODE-NAME SAVE), `carry(private_id(coded), private_id(target))`, falling back to `sha256(row uri)` as the source for a row that was never rekeyed; what was under the target id is set aside in `Saves/RetroArchBackups/moved-<nanos>/` by `carry`, as today. When the plain side won, the coded side's private files stay where they are.

### 3.4 Cloud, sync bases, states

Already done by `SaveBackupsCloud.nameCleaned` (`K/saves/cloud/android/CloudUi.kt:344`), kept as is: for every core of the family it clears the cloud base of the target name and marks it stale, so the next sync **asks** (KEEP CLOUD / KEEP THIS DEVICE / keep both) instead of taking the newer time; it moves the unsent and "uncopied" marks, renames the autosave backups, and forgets the cloud state keys of both names (states are offered again, guarded by the ROM id in their sidecar, `StateMeta.otherRom`).

- Cloud objects under the coded name (`<Core>/Name [hash].srm`, `_versions`, `_states/...`) stay on the server untouched. They stop being synced once no device uses that name.
- **First sync when two devices differ**: device 1 always had `Game`; device 2 cleaned `Game [hash]` into `Game`. Device 2 has no base, so it asks; the losing copy goes to `_versions` / `_replaced` as for any conflict. A device that has not run Clean Up keeps syncing its coded name as in 3.2.0.

## 4. What goes, what changes

| Item | Change |
|---|---|
| `R/save_names.rs` | `decide` per 1.2; `plan`/`apply` per 3; new `private_id`, `rekey`. **Delete** `suffix`, `Move`, `moves`, `planned_moves`, `retarget_all`, `retargetable` and their tests. Module comment rewritten. |
| `R/moved_files.rs` | Stays, as the rekey tool: `carry(old_id, new_id)`, `finish(new_id)`. Comment rewritten (no "moved ROM"). |
| `R/runtime/jni_exports.rs` | `nativeSaveStem`/`nativeSaveStemPeek` gain `system`. `nativeSaveNamesMoved` + `nativeSaveNamesRetarget` replaced by one `nativeSaveNamesRekey`. New `nativeSavePrivateId`. Plan/Apply keep their names. |
| Moved-ROM fix (`changes/MOVE.md`) | **Dead.** Delete `K/saves/SaveNameMoves.kt` (95 lines), `K/saves/android/AndroidSaveNameMoves.kt` (131), `SaveNameMovesTest.kt` (100), and `MainActivity.moveSaveNames` with its plan/accept plumbing (`MainActivity.kt` near 4611, 4699, 4736). The two call sites stay and call the rekey. |
| `RetroArchStorage.target` | `saveStem` callback unchanged in shape. `romIdentity(rawUri)` (line 91) becomes the private id from (core, save stem); `adoptMarker` and the `state-stale` staging (lines 186, 275) take that id instead of a uri. `romIdentity(uri)` stays only where a ROM address is really meant. |
| Other id users | `CloudStatesUi.kt:105,116`, `CloudManualStatesUi.kt:69`, `CloudStateSlotSync` use `romIdentity(game.uri)`; they have `game.core` and `game.saveStem`, so they switch to the private id. **These files are being changed on `wp/rb-b3`: do this step after that branch is merged.** |
| `peek` / `resolve` | Both stay. `resolve` writes only in the two-system families, so most launches write nothing. `AndroidSaves` must also watch `SaveSystems.tsv` for its library cache (`AndroidSaves.kt:435`). |
| Save home (1.4) | New `SaveHomes` (table and choice), one shared `romFolderRoot`, `MainActivity.loadGameFromSaf` (stem before folders), `AndroidSaveLocator.resolveRoot`, `siblingPlaces`, one more ASK case in `importBeforeLaunch`. |
| Library (1.5) | `LibraryCache.parse` / `LibraryIndex`: every copy found by uri, one per save in `games`. |
| `MainActivity` `digest` | Split: uri digest for caches, private id for `Saves/` files and `last_gba_core_` (R1.3). |
| ROM Sync | No code change. A ROM pulled into another folder layout now has the same save name on both devices. One line in `docs/rom-sync.md`. |
| Share Core Saves / Share GBA Saves | No naming change: they pair by save stem across the family's folders (`gb_core_switch`), and a tag is part of the stem. `Saves/SharedGBA/<id>.*` follows the rekey. |
| Export / Import | `SaveNamesTsv` (read-only Kotlin copy) and `ImportPlan` stay. A tagged name in an archive matches only on a device that has the same tag; otherwise it is listed as unmatched, not guessed. |
| Docs | `docs/cloud-saves.md` section at line 391 ("Clean Up Save Names", through line 414) rewritten to the new rule and the new plan conditions; `SPEC.md` section A and `RESUME.md` line 16 marked replaced; `MOVE.md` marked superseded; new `changes/NAMES.md` with the three levels at implementation time. |

Size, estimated from the files read: about 330 Kotlin lines and 300 Rust lines (with tests) deleted, about 250 added, about 40 call sites touched. Net smaller.

## 5. Risks

1. **A hack or another revision with the same file name as the original** shares the battery save, resume state and Polaroids. A state made by other ROM content can crash or corrupt on load. Cloud states already refuse another ROM (`StateMeta.otherRom`); local ones do not. Accepted by the owner's request; see D4.
2. **Saves "with the ROMs"** with copies in two system folders: traced in step 1, and not safe without a change. The existing prints and questions do **not** protect it. Fixed by 1.4 and 1.5; both must ship together with the shared names.
3. **Rollback to 3.2.0** after the rekey: battery saves and by-name states are found; resume states, guards and Polaroids are under the new id and are not seen (still on disk). `SaveNames.tsv` is still valid for 3.2.0.
4. **Rekey picks the wrong copy** when two ROMs with private files map to one id (only possible for names that were already shared before the registry existed, or a `.zip` beside the plain file). Newest wins; the other stays on disk.
5. **Cross-system first-come** differs between devices (1.2 limits).
6. **Owner does not run Clean Up**: coded games keep working as in 3.2.0 and keep not matching other devices. If such a ROM is moved, it loses its old row and uses the plain name; its coded save is then offered by Clean Up (3.1, second bullet), not lost.
7. A sync already running when the rekey renames a guard can write one under the old id (same limit as `MOVE.md`).

## 6. Tests to add

Rust (`save_names`, `moved_files`):
- same stem, two uris, one system: both plain, no row written in a single-system family;
- `.gb` then `.gba`: plain and `[GBA]`; other order: plain and `[GB]`; `.gb` and `.gbc` share; NES/FDS the same; tag cut at 200 characters; stable across launches; `peek` writes nothing;
- old coded row: the game keeps its coded name; old plain row of a `.gb` uri makes a new `.gba` take `[GBA]`; a new copy of the same system at another uri takes the plain name; 3-column rows; unreadable table answers the stem;
- `private_id`: equal for two uris of one name, different for plain vs coded vs tag and across families; equal for mGBA and gpSP;
- `rekey`: carries once, idempotent, resumes after a cut-off journal, two uris to one id (newest wins, nothing deleted), target id not empty (nothing moved);
- `plan`: coded game with a live plain holder is offered; orphan coded row is offered to the same-named game and not to another system; target is the tag when another system holds the plain name;
- `apply`: row switched, 4 columns kept, private files carried only when the coded side won, old target files set aside.

Kotlin:
- `SaveNameCleanup`: target private id not empty makes "needs your choice"; each of the three choices with a live second copy; two coded saves for one target over two runs; existing tests updated for the dropped stale-holder condition;
- cloud (`CloudSyncTest`): after a clean-up the first sync of the plain name asks and never auto-pulls or auto-pushes; coded cloud objects are not deleted;
- `SaveHomes`: one candidate writes no row; the row wins; print, then only holder, then own folder; home gone picks a new one; saves and states get the same folder; `MainActivity` and `AndroidSaveLocator` answer the same;
- play copy A, then B, then A: A continues B's progress with no question (with and without a resume point, with Share GBA Saves, and for a `.flash` / `.nv` game);
- a different save in the second folder: asked once, neither file changed by the question;
- print of another folder and a different save, no resume point: ASK;
- library: `byUri` finds both copies, `games` has one; an eject of the second copy updates the mirror and is sent;
- cloud: after playing the second copy, a full sync does not upload the first folder's older save;
- Clean Up with two folders: each choice sets the home; KEEP THE PLAIN SAVE creates no plain file in the coded folder;
- one test that `Target.romIdentity` is equal for two uris of one name.

Device (owner playtest, cannot be done headless): update over 3.2.0 with a resume state and Polaroids present; a moved ROM; Clean Up with two copies; two devices' first sync.

## 7. Steps and who implements

| # | Step | Model |
|---|---|---|
| 1 | Confirm the **check** items (game.rs `id` uses; saves with the ROMs) and adjust this spec. **Done**, see "Step 1 results" | Opus |
| 2 | `save_names`: `decide`, `SaveSystems.tsv`, `private_id`, deletions, tests | Sonnet |
| 3 | `moved_files` by id, `rekey`, lazy carry in `resolve`, tests | Opus |
| 4 | JNI changes; `runtime.rs` and Kotlin callers pass the system | Sonnet |
| 5 | Private id through `game.rs` and `RetroArchStorage` (guards, adopt marker, Share GBA journal) | Opus |
| 5b | Save home (1.4) and the library with every copy (1.5), with tests. Before 7 and 8; not to be released without it | Opus |
| 6 | Delete the moved-ROM Kotlin and hook plumbing; call the rekey at the two sites | Sonnet |
| 7 | Clean Up: new `plan`/`apply`, private-id check in `classify`, private carry on the winning side, notice | Opus |
| 8 | Cloud id users (after `wp/rb-b3` is merged) and cloud tests | Sonnet |
| 9 | Docs (three levels), `changes/NAMES.md`, cloud-saves.md, SPEC/RESUME/MOVE notes | Sonnet |
| 10 | Review: build, all tests, diff against this spec, the risk list | Opus (separate reviewer) |

## 8. Decisions for the owner

| # | Question | Recommended default |
|---|---|---|
| D1 | Does the extension count? | **No.** Same name and same system is one game (`.sfc`/`.smc`/`.zip`). Simplest, and what RetroArch does. |
| D2 | Two systems with one name in one folder | **First to launch keeps the plain name, the other gets a system tag (`Tetris [GBA]`).** The alternative that is the same on every device without exception is to always tag one system (for example every GB game under mGBA), which renames every existing save of that system; not recommended. |
| D3 | Games that have a coded name today | **Keep using it until you run Clean Up Save Names**, with a one-time notice. The alternative (switch to the plain name at once) would show another copy's progress without asking. |
| D4 | A hack with the same file name as the original | **Share everything, as RetroArch does**; rename the hack's file if you want it separate. Optional extra, not in this spec: refuse to resume a local state made by different ROM content. |
| D5 | Saves "with the ROMs" and the same game in two system folders | **One folder holds the save for both copies: the one where slot. last saved it** (1.4). The alternative is to write every save into both folders; more writes, and a card that is removed or a failed write leaves the two different again. |

## Step 1 results

Traced by reading `int/round-b` at `ff8d6280`. Nothing was built, run or tried on a device. No code changed.

### R1. Uses of `id`

**Answer: in `game.rs` every use is a private-file name; none is a cache key.** No use there needs to stay per address. In Kotlin, one variable (`digest` in `MainActivity.loadGameFromSaf`) is both, and one preference key is neither.

#### R1.1 `R/game.rs` (all follow the save name)

| Line | Use |
|---|---|
| 860 | where `id` is read from the ROM cache file name; becomes `private_id(which, rom_stem)`. The hex check on the file name can go |
| 876 | Link session folder `Saves/Multiplayer/<core>/<id>/<role>/sessions/` |
| 900, 215, 289 | `<id>.<core>.state-generation.active` and the export name it leads to |
| 924, 925, 931 | `<id>.<core>.state`, `.retroarch-export.state.auto`, `.retroarch-import.state.auto` |
| 929, 930 | `.state-generation.active`, `.state-export-protected` |
| 934 | `ManualExports/<id>.<core>.<stamp>` |
| 935-937 | `StateRing`: the folder `States/<system>/<core>/<id>/` (Polaroids) |
| 940 | `ManualImports/<id>.<core>/` |
| 1162 | `<id>.disc` (disc in the drive) |
| 1215, 1218 | very old battery saves `<id>.<core>.srm`, `<id>.srm`, read only when there is no named save |
| 1227, 1285, 1288 | `.skip-resume.once`, `.state-stale.once` |
| 1298, 1316 | new and current state generation |
| 1341, 1351 | old `<id>.state` (mGBA), and the test for "a generation is in use" |
| 1375, 278 | `.resume-failed.once` |

Not using `id` at all: rewind (`RewindThread::spawn` takes only a size), Run-Ahead's copy (gets the ROM path and the `.disc` path), RetroAchievements (`wrap_for_console` gets no id), cheats (by system and save stem), `named_rom_alias` (by save stem, made again at each launch), link fingerprints (hash of the ROM content).

#### R1.2 Kotlin, private-file names (follow the save name)

- `RetroArchStorage.kt`: 91 (source of `Target.romIdentity`), 101-103, 123, 130-133, 186 (`adoptMarker`), 275 (`markStateStale`, defined at 274; called at 667, 679, 809 and `AndroidSaves.kt:407`), 307 (`FolderSync/<Core>/<id>.import.seen`), 332, 380-389, 418 (`.cloud-state.once`), 584 and 974 (`RetroArchBackups/<id>...`), 617, 760-764, 783, 919, 960-962, 1025-1026 and 1121 (`SharedGBA/<id>.srm`, `.loaded.srm`), 1152 (`SharedGBA/Conflicts/<id>/`), 1206, 1321, 1522 (`ManualLinks`), 1533 (`ManualImports`). All but 186 and 275 go through `Target.romIdentity`, so they change in one place.
- `CloudStatesUi.kt`: 105 (`id(game)`: `.cloud-state.once` 107, `.resume-failed.once` 109, guards 111, the `StateReplace` record key in `install`), 116 (`.disc`).
- `CloudManualStatesUi.kt:69` (`ManualLinks`).
- `AndroidSaves.kt:402` (adopt marker).
- `CloudStateSlotSync.kt:523, 1112` call a different `romIdentity(game)`: the hash of the ROM **content**. It must not become the private id.

#### R1.3 Must stay per address, or needs a decision

| Call site | What it is | Do |
|---|---|---|
| `MainActivity.kt:2210-2224, 2231` | `rom-cache/<digest>.<ext>`, its `.tmp`, `DiscSource.link` / `linkSet` names | stay per uri (cache) |
| `RomWarmCache.kt:41-49` | the same cache file, filled in advance | stay per uri; must equal the line above |
| `MainActivity.kt:2419, 2422, 2431, 2438, 2447` | `Saves/<digest>...` guards and generation, **same variable** | switch to `shared.romIdentity`. If missed, "existing state" / "in-game save" after a core switch edits files the engine no longer reads |
| `MainActivity.kt:2390, 2472` | preference `last_gba_core_<digest>` | not a file, but it says which core wrote this save last, so it belongs to the save: use the private id, read the old key once as fallback. Per address, copy B can be told "core switched" although copy A already played on the right core, and with no state found slot. then starts without resuming |
| `activeTargets`, `folderlessGames` (`MainActivity.kt:329, 342`) | in-memory, by raw uri | stay per uri |
| `core_selection::key`, `GameEmulation/`, labels, `rom-identity.tsv` | other hashes of the uri | stay per uri |

Small points for steps 3 and 5: `moved_files::Index` does not carry `Multiplayer/<core>/<id>/`, `RetroArchBackups/<id>...` and `SharedGBA/Conflicts/<id>/`. These are history that nothing reads back, so leaving them is fine. A `.gb` and a `.gbc` copy share the private id, but the Polaroid folder also has the system in its path, so their Polaroids stay apart while `ManualLinks` is shared; a RetroArch slot already linked by one copy is then not shown in the other. Accepted, or put the GB folder in the path for both.

### R2. Two copies, one name, saves "with the ROMs"

When it applies: the copies have **different system folders** (`SaveFolders.romFolderId`). That is two ROM folders, and also one ROM folder with `gb/Game.gb` and `gbc/Game.gbc`. Copies in subfolders of one system folder (`gba/Game.gba`, `gba/hacks/Game.gba`) share one save file already and have no folder problem, but they do have problem 5.

Why the existing protection fails: slot. keeps one print per (core, file name), `FolderSync/<Core>/<stem>.srm.seen`, and it names one folder. After copy B is played, the print is B's. At copy A's launch `lastSynced` finds nothing for A's folder, so slot. can no longer tell "A's file is my own older copy" from "someone changed A's file". The tests that depend on the print (`KEEP_SLOT_SAVE`, `uncopied`) are off.

A = `ROMs1/gba/Game.gba`, B = `ROMs2/gba/Game.gba`; "private" = `Saves/<Core>/Game.srm`.

1. **The normal case fails, with no outside change.** Play A: A's folder = s1. Play B: its folder is empty, so B continues from s1 (good) and writes s2 to B's folder. Play A again: A's folder has s1, private has s2, no print for A. With a resume point slot. asks "folder's save or resume", though nothing changed outside; "use the folder's save" goes back to s1. **Without a resume point (eject without a state, or the state set aside) it takes s1 without asking.** s2 survives in B's folder and `Saves/FolderBackups/`. The next eject of A makes s1' and the two folders have parted for good. With both copies played in turn this repeats every time.
2. **A failed copy is forgotten.** Play A to s2, but the copy to A's folder fails (card full). At A's next launch the print would have saved it. Launch B first, whose folder has an older save: the print no longer applies, so without a resume point B's older save is taken; s2 is then only in `FolderBackups`.
3. **Newer flash, NVRAM and memory card files are overwritten.** For `.flash`, `.ngf`, `.nv`, `.mcr` the folder's file is read only when there is no private one. If B's folder has a newer `Game.flash` (RetroArch, a sync), launching B ignores it and the eject writes over it. `.before-slot` keeps only the first file ever replaced. For Neo Geo Pocket games this file is the save. (Today the same can happen in one folder; shared names add the second folder to it.)
4. **The cloud can go backwards.** The sync reads one copy's folder. Library order A, B. Play B: s2 is uploaded and becomes the base. The next full sync reads A's folder: s1 differs from the base, the cloud equals the base, so `CloudDecide` answers PUSH and the older s1 replaces s2 with no question (s2 stays in `_versions`). The size, blank, old-copy and save-state checks do not catch a normal s1 when A's folder has a save of the same size and no newer state is involved. The other device then downloads s1. In today's code sequence 5 comes first and hides this one: B is never uploaded. Fixing 5 alone would expose it.
5. **The second copy drops out of the library (any save location).** `LibraryCache.parse` keeps one entry per (core, stem), so `byUri(B)` is null and `gameForExit(B)` is null. After an eject of B: no mirror, no exit backup, no upload, no "not sent" mark, and nothing says so.
6. **A restore or a download can miss.** Restore (or a cloud pull) writes to A's folder and leaves the adopt marker, which is now shared. Launch B first: the marker does not match B's folder, so it is deleted and ignored, and B plays on from the save before the restore.
7. **Share GBA Saves, Polaroids, clock.** Shared journal: as sequence 1; both of A's core files agree on s1, so the newer journal is not used. `ManualLinks`: launching B drops the links to A's RetroArch slots; at A's next launch they are imported again, a deleted Polaroid returns, and two folders with up to 10 slots each compete for 10 places. `.rtc`: without a print the folder's clock replaces the private one, with no copy kept.
8. **Clean Up, KEEP THE PLAIN SAVE.** Private and A's folder have `Game`, B's folder has only `Game [hash]`. A's folder is a check-only place, and in B's folder the plain name is free, so the coded save is copied there as `Game.srm`. B's next launch then finds the save the owner rejected, and loads it (asked or not, as in sequence 1).

What is already safe: a `RESUME` answer keeps the folder's save as `.folder-<time>`; the private save is copied to `FolderBackups` before a folder save replaces it; an auto-state in a folder slot. has not seen is asked about when slot. has one of its own. So the `.srm` cases lose no bytes; they load the wrong save. Sequence 3 can lose bytes.

### R3. Fix

One home folder per save name (1.4) and a library that knows every copy (1.5). With one folder there is one file, one print, one cloud side, one set of links and one marker target, so sequences 1, 2, 4, 6 and 7 become the case that works today with a chosen save folder. Sequence 5 is 1.5, sequence 8 is the addition to 3.2. Sequence 3 keeps the exposure it has today in a single folder; asking about a changed extra file there would be a separate change.

Considered and not chosen:
- **One print per folder.** Fixes 1 and 2 for `.srm`, but `.flash`/`.nv`, the shared GBA journal, `ManualLinks`, the adopt marker and the cloud would each need their own second-folder rule.
- **Write to every copy's folder at eject.** More writes, and one failed write brings all of it back.
- **Keep a code for the second folder.** That is what this spec removes.

Order: 1.4 and 1.5 are step 5b. Shared names must not be released without them.

Left open: whether an upload of a cloud save state for a name with two **different** ROM contents is labelled with the right copy's content hash (`CloudStates.knownRom` uses the library entry that stands for the save). It matters only for D4; check it in step 8.
