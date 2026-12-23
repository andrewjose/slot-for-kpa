# Spec: save names follow the file name (slot AJ 3.3.0)

Status: spec only, no code changed. Written from reading `int/round-b` at `f3f5b050`; nothing here was run or tried on a device. Points marked **check** were not traced to the end and the implementer must confirm them first.

Short paths: `R/` = `crates/slot-android/src/`, `K/` = `android/app/src/main/java/fyi/slot/konkr/`.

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

One Rust function, `save_names::private_id(core, save_stem)`, exported by one JNI call; Kotlin does not reimplement it. `R/game.rs:860` computes it from `which` and `rom_stem` instead of the cache file name. The ROM cache file itself stays named by the uri (two different files must not share a cache entry). **check**: every other use of `id` in `game.rs` (state ring, rewind, link, RetroAchievements) is a private-file name and not a cache key.

Not changed, still per ROM address: the per-game core choice (`core_selection::key`), per-game options, `last_gba_core`, `rom-identity.tsv`. Two copies set to different cores have different save files unless Share Core Saves is on.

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
| ROM Sync | No code change. A ROM pulled into another folder layout now has the same save name on both devices. One line in `docs/rom-sync.md`. |
| Share Core Saves / Share GBA Saves | No naming change: they pair by save stem across the family's folders (`gb_core_switch`), and a tag is part of the stem. `Saves/SharedGBA/<id>.*` follows the rekey. |
| Export / Import | `SaveNamesTsv` (read-only Kotlin copy) and `ImportPlan` stay. A tagged name in an archive matches only on a device that has the same tag; otherwise it is listed as unmatched, not guessed. |
| Docs | `docs/cloud-saves.md` section at line 391 ("Clean Up Save Names", through line 414) rewritten to the new rule and the new plan conditions; `SPEC.md` section A and `RESUME.md` line 16 marked replaced; `MOVE.md` marked superseded; new `changes/NAMES.md` with the three levels at implementation time. |

Size, estimated from the files read: about 330 Kotlin lines and 300 Rust lines (with tests) deleted, about 250 added, about 40 call sites touched. Net smaller.

## 5. Risks

1. **A hack or another revision with the same file name as the original** shares the battery save, resume state and Polaroids. A state made by other ROM content can crash or corrupt on load. Cloud states already refuse another ROM (`StateMeta.otherRom`); local ones do not. Accepted by the owner's request; see D4.
2. **Saves "with the ROMs"** (`SaveFolders.WITH_ROMS`): the save file lives in each ROM folder, so two copies in two ROM folders have two files with one name, one private mirror (`Saves/<Core>/<stem>.srm`) and one cloud key. **check** that the launch import/export (`RetroArchStorage` folder prints, `FolderSync/<Core>/<id>.import.seen`, `SaveConflict`) asks rather than copies the mirror over the other folder's newer file. This is the least understood part of the change.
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
- launch with saves "with the ROMs" and two copies (risk 2);
- one test that `Target.romIdentity` is equal for two uris of one name.

Device (owner playtest, cannot be done headless): update over 3.2.0 with a resume state and Polaroids present; a moved ROM; Clean Up with two copies; two devices' first sync.

## 7. Steps and who implements

| # | Step | Model |
|---|---|---|
| 1 | Confirm the **check** items (game.rs `id` uses; saves with the ROMs) and adjust this spec | Opus |
| 2 | `save_names`: `decide`, `SaveSystems.tsv`, `private_id`, deletions, tests | Sonnet |
| 3 | `moved_files` by id, `rekey`, lazy carry in `resolve`, tests | Opus |
| 4 | JNI changes; `runtime.rs` and Kotlin callers pass the system | Sonnet |
| 5 | Private id through `game.rs` and `RetroArchStorage` (guards, adopt marker, Share GBA journal) | Opus |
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
