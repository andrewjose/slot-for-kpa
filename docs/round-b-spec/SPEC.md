# slot AJ round B and guided setup: build spec

Written 2026-12-23 on `spec/round-b`, base `1ef512f2` (release 3.2.0). Spec only: no product code is changed by this document. Proposed version: **3.3.0** (owner decides).

Scope, in the owner's words "have Fable spec items 1 and 2":

1. Round B, decided earlier: **(A)** ROMs with the same file name in different folders no longer share saves; **(B)** unified manual save states; **(C)** audio time-stretching for fast-forward, default Off; **(D)** a koko shader parameter page.
2. **(G)** Guided setup from the server on a fresh device.

Conventions
- `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `KT/` = `android/app/src/test/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`, `G/` = `crates/slot-gfx/src/koko/`.
- "Verified" = read in the code at `1ef512f2`; line numbers are at that commit. "Not verified" = said so. Nothing here was run on a device.
- Tests without a device: Rust `cargo +stable test -p slot-android --lib --offline` (with `--features runtime-tests` and `RUSTFLAGS="-L /tmp/egllib"` for the runtime tests); Python `python3 -m unittest` in `tools/save-server`; Kotlin pure-JVM tests are compiled and run only by the CI Checks workflow (`.github/workflows/checks.yml`).
- Built on, not repeated: `docs/next-round-spec/SPEC.md` (items 2c, 6, 7, 8; referred to as "NR"), `docs/onboarding/SPEC.md` (turnkey rules, P1, P2, P7, P8, P16), `docs/turnkey-sync.md`, `docs/rom-sync.md`, `docs/menus.md`.
- Owner decisions already taken (PC handoff file, "Decisions 2026-12-21 14:10 PT"): **D3** same-named ROMs ask SAME GAME / DIFFERENT GAME; **D7** unified states show both with KEEP BOTH, deletes do not propagate. D8 and D9 of NR were never answered; they are questions Q5 and Q6 below.

## 0. Guarantees this round must keep

| # | Guarantee | Where it binds |
|---|---|---|
| I1 | A save or state is never lost and never silently rolled back. Anything replaced by slot is first on the server or in Save Backups. | A, B, G |
| I2 | The player can always force a new game: every launch question keeps a row that starts the game (`START WITHOUT`, `START NEW ANYWAY`), and the new name question has one too (A, section A6). | A, G |
| I3 | The client never sends DELETE or MOVE. The server keeps answering 405 (`docs/rom-sync.md` D2). New server files are created with `If-None-Match: *` and changed only with `If-Match` (a bare PUT under `slot-saves/` answers 428: `tools/save-server/save_server.py:1186-1192`). | A, B |
| I4 | Cleartext http stays refused except to the device itself (`CloudPreset.urlAllowed`, `K/saves/cloud/CloudPreset.kt:43`, `WebDavClient.checkUrl`). | G |
| I5 | No real host name, user name or password in the repo, in tests, fixtures or docs. Examples use `https://name.example.ts.net`. | all |
| I6 | koko-derived files are never committed and never in the public CI APK. Tests use the existing fixture manifest or the `KOKO_BUNDLE` environment variable. | D |
| I7 | Credentials stay in the private preferences file (`CloudPrefs.FILE`, opened `MODE_PRIVATE` at `K/saves/cloud/android/CloudUi.kt:164`). They are never written to an export, a settings backup, a log or a server file. `SettingsBackup` copies two settings files only (`K/SettingsBackup.kt:25`). | G |
| I8 | Turnkey: no new step is added to an install that already works. New questions appear only where slot cannot know the answer. | all |

---

## A. ROMs with the same file name no longer share saves

### A1. What happens today (verified)

- Save, state and extra files are named by a **save stem** inside a core folder: `slot-saves/<Core>/<stem>.<ext>` (`CloudLayout.file`, `K/saves/cloud/CloudSync.kt:73`). The stem comes from the registry `Saves/SaveNames.tsv` (`R/save_names.rs`): the first ROM launched with a stem keeps the plain name; a later ROM with the same stem in the same save family gets ` [8 hex]` of the SHA-256 of **its document URI** (`suffix`, `:63-67`; `decide`, `:71-88`). Rows are `family, uri, stem, assigned`; a line with any other field count is dropped (`parse`, `:92-106`).
- A row is written only by a launch (`resolve`, `:123-155`; called from `K/MainActivity.kt:2255` and `R/runtime.rs:5632`). The save library asks `peek` (`:161-174`), which for a ROM with no row answers "what a launch would give now".
- The sync engine works per `(core, save stem)` and drops a second library game with the same pair: `syncableGames(...).distinctBy { it.core to it.saveStem }` (`CloudSync.kt:2050-2051`).
- Saves carry no ROM identity. States do: `StateMeta.rom` (`K/saves/cloud/CloudStates.kt:148-154`), written for manual and, since 3.2.0, eject states.

Four defects follow. All are read from the code; none was reproduced on a device.

| # | Defect | Effect |
|---|---|---|
| A-1 | The suffix is a hash of a device's URI. | The second of two same-named ROMs has a different cloud name on every device. Its saves never meet (NR 2c i). |
| A-2 | "First launched wins" is per device. | Device 1's `Game.srm` is ROM X, device 2's is ROM Y. The three-way merge then puts X's save over Y's when only one side changed (NR 2c ii). Only the size and blank guards stand in the way. |
| A-3 | On a device where neither ROM was launched (a fresh device after a first sync), both peek to the plain name, the engine keeps one of them, and the pulled save goes to **whichever is launched first**. | A wrong save is loaded without a question. This is the fresh-device case of item 2. |
| A-4 | A ROM whose URI changed (another ROM folder chosen) is a new ROM to the registry while the old row still holds the plain name (`docs/onboarding/SPEC.md` P16). | The same game gets a `[hash]` name no other device has. Clean Up Save Names repairs it by hand (`K/saves/SaveNameCleanup.kt`). |

### A2. Design in one paragraph

A save name gets an **owner record** on the server that lists the content identities of the ROM files it belongs to. Before slot moves any file of a name by itself, it checks that this device's ROM is listed. A ROM that is listed under some name **takes that name** on every device, so the same file gets the same save everywhere. A ROM that is not listed is never synced into that name by itself: slot decides alone where the facts allow it and otherwise asks **SAME GAME / DIFFERENT GAME** (D3). New names for a second ROM use the ROM's content identity instead of the URI, so they are equal on all devices. Nothing on the server is renamed or moved; the layout only gains one folder.

### A3. Formats

**ROM id.** `RomIdentity.identify` (`K/saves/cloud/CloudStateSlots.kt:243`), 64 hex, cached by URI + size + mtime in `filesDir/SaveCloud/states/rom-identity.tsv` (`RomIdentityCache`, `:299`). It is null for `.cue`, `.m3u`, `.gdi` and for images above 64 MiB that are not CHD (`:248-250`). **A game with no id keeps today's behaviour in every rule below** (URI suffix, no record, no check). This is a stated limit, mostly PlayStation and TurboGrafx CD sets; see A9.

**Server, new folder `slot-saves/_ids/`:**
```
slot-saves/_ids/<Core>/<stem>.id
    slot-save-owner 1
    rom<TAB><64 hex><TAB><device><TAB><yyyyMMdd-HHmmss UTC><TAB><why>
    ...
```
- One file per save name, same `<Core>` and `<stem>` as the save. `why` is `first`, `backfill`, `state`, `same` or `replaced`.
- Created with `If-None-Match: *`; a line is added with `If-Match` (412: read again, decide again, once). At most 16 `rom` lines; the oldest line that is not `first` goes when a 17th is added. Lines slot does not know are kept as they are. Cap 8 KiB.
- A record that does not parse counts as absent for reading and is never written over (one Debug Log line).
- `_ids` is invisible to 3.2.0: it only syncs core folders of library games and skips any core name that starts with `_` (`CloudLayout.syncable`, `CloudSync.kt:113-114`); the root listing is used as a set of names only (`:2926-2931`). `prune_versions.py` walks `_versions` and `_states` only (`:64`, `:87`, `:117`). `snapshot.py` walks the whole data folder and skips only `slot-roms` (`tools/save-server/snapshot.py:46-53`), so `_ids/` is in every snapshot; WP-A3 adds a test that holds this.

**Device, new file `filesDir/SaveCloud/owners.tsv`** (written with `AtomicText`), header `#slot-owners 1`:

| Line | Fields | Meaning | On account change |
|---|---|---|---|
| `R` | core, stem, etag, ids (comma) | cached owner record | cleared |
| `U` | uri, core, stem, id | this URI was accepted under this name with this id | kept |
| `H` | core, stem, id, uri | open question: nothing of this name syncs for this ROM | cleared |
| `D` | core, stem, id | answered DIFFERENT GAME | cleared |
| `B` | `done` | the first full pass of this account ran | cleared |

It is a file of its own on purpose: `CloudMarks.persist` rewrites its file from memory and would drop lines it does not know (`CloudSync.kt:678-693`), so nothing new goes into the marks file.

**`Saves/SaveNames.tsv` keeps its four columns.** A fifth column would be dropped by 3.2.0's parser and then lost at its next rewrite, which would hand the plain name to a second ROM after a rollback. Content-based names are ordinary `assigned` values.

**Device status file** `slot-saves/_devices/<device>.json` (`writeDeviceFile`, `CloudSync.kt:2900-2918`) gains `"app": "<versionName>"` and `"owners": 1`. Old builds overwrite only their own file.

### A4. Rust: `R/save_names.rs`

All under the existing `LOCK`, all through `slot_store::atomic_write`, all keeping the four-column file.

| Function | Does |
|---|---|
| `row(storage, core, uri, stem) -> Option<String>` | The assigned name if this URI has a row. No write. |
| `resolve_with(storage, core, uri, stem, id: Option<&str>)` | As `resolve`, but a **new** collision row gets ` [first 8 hex of id]` when `id` is given, else the URI suffix as today. If that name is held by another URI of the family, 12 hex. `resolve` becomes `resolve_with(.., None)`. Existing rows are never changed. |
| `claim(storage, core, uri, stem, assigned) -> Result<(), Taken>` | Adds a row with a given name for a URI that has none. Refused when another URI of the family holds `assigned` (compared without case) or the name is longer than 200 characters. |
| `rebind(storage, core, uri, stem, from, to) -> Result<(), Taken>` | Changes this URI's row from `from` to `to`. Same refusals. |
| `retarget(storage, core, old_uri, new_uri, stem) -> Result<(), Taken>` | Moves a row to another URI that has no row of its own. |

JNI in `R/runtime/jni_exports.rs` next to `nativeSaveStem` (`:719-756`): `nativeSaveStemRow`, `nativeSaveStemWithId`, `nativeSaveNameClaim`, `nativeSaveNameRebind`, `nativeSaveNameRetarget`. The runtime's own call (`R/runtime.rs:5632`) stays `resolve`: Kotlin has always resolved the row first (`MainActivity.kt:2255`).

Tests (Rust): content suffix equal for two URIs with one id; old rows untouched by every new function; `claim` refused when held, accepted otherwise, idempotent; `rebind` and `retarget` round trips; 200-character stems; a file written by the new functions is read identically by the 3.2.0 `parse` (keep a copy of that parser in the test); unwritable storage changes nothing.

### A5. Kotlin, pure: `K/saves/cloud/SaveOwners.kt` (new)

Record parse/format, the `owners.tsv` store, and one decision function. No Android types, no network.

`check(input) -> Verdict` with input: `id` (or null), `record` (ids or absent), `hint` (the `rom=` of the name's eject-state sidecar from the state engine's sidecar cache, or null), `ownRow` (this URI has a registry row for this name), `prevId` (the `U` line of this URI and name), `base` (this device has a cloud base for the name's primary file), `rivals` (other library ROMs of the save family whose plain stem is the same and whose id differs), `rivalListed` (one of them is in the record, or equals the hint), `data` (the name has a file here or on the server).

| # | Condition | Verdict |
|---|---|---|
| 1 | `id` is null | `LEGACY`: go on as today, write no record |
| 2 | record lists `id` | `OK` (write `U`) |
| 3 | record absent, `hint == id` | `ADOPT(state)`: create the record, go on |
| 4 | record absent, `hint` set and different | as a record that lists only the hint: rows 7 to 10 |
| 5 | record absent, no hint, (`ownRow` or no `rivals`) | `GO_AND_RECORD`: go on; after the first push, pull or recorded base of this run, create the record with `first` (`backfill` when `base` was already set) |
| 6 | record absent, no hint, no `ownRow`, `rivals` > 0, `data` | `ASK` |
| 7 | record lists others, `ownRow`, `prevId` in record | `APPEND(replaced)`: the file was replaced in place (a ROM Sync update, a new patch at the same path) |
| 8 | record lists others, no `ownRow`, `rivalListed` | `DIFFERENT`: silent; the ROM gets its own name (A6), nothing to copy |
| 9 | record lists others, a `D` line exists | `DIFFERENT` (already answered) |
| 10 | record lists others, anything else | `ASK` |

`nameFor(game, records, rows, facts) -> Claim?` (used before a ROM has a row): a record of the game's core that lists its id names its save name; with several, the plain one wins, then the shortest, then alphabetical order. No such record: none (the registry decides as today, with the content suffix).

Tests (`KT/saves/cloud/SaveOwnersTest.kt`): every table row; parse, format, cap, unknown lines kept, malformed file; `owners.tsv` round trip and account clear; `nameFor` order.

### A6. Engine wiring

**Where the check runs.** One gate at the top of `CloudSync.planGame` (`CloudSync.kt:2135`), after the save location is known and before any file is read: every automatic path that reaches a file goes through it (`syncAll` `:1093`, `syncChanged` `:1139`, `syncGame` `:1166`, `pushSnapshot` `:1199`, `pullMissing` `:1749`, `resolve` `:1372`). **WP-A3 must confirm each of these reaches `planGame`** and add the gate separately where one does not. The launch offer path (`launchCheck` `:1523`, `askBeforeLaunch` `:1594`) gets the same gate. `pullCopy` (`:1297`, the player's own pick in Cloud Copies) is not gated; its page gains one sentence when the copy's name is held.

**Records.** The first game of a core that needs a look in a run triggers one `PROPFIND slot-saves/_ids/<Core>` depth 1; records whose ETag differs from the `R` line are fetched. A light run that looks at no game makes no extra request. A failed listing leaves the cache as it is; a game whose record state is unknown in a run that needs it is skipped for that run (counted as "not checked", never as up to date).

**Ids.** Hashing runs on the run's network thread, as for states, and stops with the run's token. A light run hashes for at most 20 s in total; a full run has no cap and shows `Checking ROM files 12 of 140` on the NOW line. A game whose record exists and whose id is not known yet is skipped for that run. A game with no record is not delayed by hashing.

**Verdicts.**
- `OK`, `LEGACY`, `GO_AND_RECORD`, `ADOPT`, `APPEND`: the normal three-way decision runs, unchanged. Record writes happen after the game's files succeeded; a failed record write is retried by the next run and never fails the save.
- `DIFFERENT` without a row: `nativeSaveNameClaim` with ` [id8]`, the library is rebuilt (its cache key already includes `SaveNames.tsv`: `K/saves/android/AndroidSaves.kt:431-434`), and the game is planned under its new name in the same run.
- `DIFFERENT` with a row (the ROM was played under the name here): **rebind**, A7.
- `ASK`: an `H` line is written; the game is left out of every automatic action; `SyncReport` lists it; `CloudOwed` gets `WaitItem.OtherRom(game)` (`K/saves/cloud/CloudOwed.kt:12`), so it shows under WAITING FOR YOU and the icon is the exclamation mark. `CloudSync.stateHold` (`:1009`) returns a reason for a held game, which already stops eject and manual states of that game (ST2). The game can be played; its local save is used; nothing of it is sent.

**Before a ROM has a row (first launch on this device, and before the first sync of a fresh device).** After the records of a core are refreshed, and before any game of that core is planned, each library game of the core **without a row** whose `nameFor` gives a claim, or whose peeked name is contested (`rivals` > 0), is settled: claim the record's name, or run `check`. Rows are therefore written before the first pull, which closes A-3. The same step runs at launch from the cache, with no request: a new hook in `MainActivity.loadGameFromSaf` **before** `RetroArchStorage.target` (`K/MainActivity.kt:2247-2255`) calls `cloudUi.nameBeforeLaunch(uri, core, plainStem)`; it returns the name to use (`nativeSaveStemWithId` with the cached id), or asks, or `LaunchGo.BACK`. It never hashes a ROM above 8 MiB on the launch path; without a cached id it falls back to today's `nativeSaveStem`.

**A record seen first at the launch check.** If the launch check finds the name held or `DIFFERENT` after the row was already resolved, the answer changes the row and the launch is run once more from the start (`LaunchGo.AGAIN`, new; guarded to one repeat). **Not verified** that `loadGameFromSaf` can be re-entered cleanly from a launch step: if WP-A5 finds it cannot, the fallback is `LaunchGo.BACK` with the notice `Save name changed` / `Start the game again`.

**The question** (data in `K/saves/cloud/CloudPages.kt`, asked through `SlotAsk.blocking` at launch and from WAITING FOR YOU; opens on its first row, A ignored for 600 ms at launch):

> **IS THIS THE SAME GAME?**
> The cloud save `Game` was made with another ROM file of this name (last: `odin3`, 2026-12-20). The file on this device is different.
> `SAME GAME` &nbsp; an updated or patched ROM: keep one save
> `DIFFERENT GAME` &nbsp; keep them apart; this game gets its own save
> `LATER`

- `SAME GAME`: append the id (`same`), drop `H`, write `U`, then the normal decision (which may itself ask when both sides changed).
- `DIFFERENT GAME`: write `D`, drop `H`, then claim or rebind. For a ROM that has no save of its own this is the **force a new game** row (I2); the note says so.
- `LATER`, B, no answer: nothing changes. At a launch the game starts on its local save when it has a row; a ROM without a row goes back to the shelf.
- For row 6 (two unlaunched ROMs, one legacy save) the body reads: "Two games on this device are called `Game`. Does the save from 2026-12-20 belong to this one (`gba/Game.gba`)?" with the same three rows.

Notices (kind N, one per run, `docs/turnkey-notices.md` style): `Save name set` / `Game (hacks) now saves as Game [1a2b3c4d]`.

### A7. Rebind: giving a played ROM its own name (`K/saves/SaveRebind.kt`, new)

Used by `DIFFERENT` when the ROM has a row. Runs on the game loader, never while a game runs, under the sync lock.

1. Copy every file of the old name to the new name, create-only, in every place `SaveNameCleanup` knows (save folder, private `Saves/`, states folder, private `States/`, pictures, for the core and its family: `K/saves/SaveNameCleanup.kt:18-30`, `AndroidSaves.kt:571-593`). Reuse its `Place` and copy code and its journal; do not copy the code.
2. Verify each copy by sha-256. A target that exists with other bytes stops the rebind: nothing changes, the `H` line stays, WAITING FOR YOU says "`Game [1a2b3c4d]` already has files: Library > Saves > Clean Up Save Names".
3. `nativeSaveNameRebind`.
4. Take a Save Backups entry of the old-name save under the **new** name's game (origin `renamed`), then remove the old-name files **on this device only**. This is the one place slot removes local files in this round. It is needed: a file left under the old name would be loaded by the other ROM at its first launch here. The removed bytes exist under the new name and in Save Backups.
5. Bookkeeping as Clean Up does after a rename (`SaveUi.nameCleaned`, `K/saves/android/SaveUi.kt:311`): clear the cloud base of the old name, `CloudMarks.markStale`, `CloudStatesUi.forgetKey` (`:668`), and move the unsent mark (`CloudSync.moveUnsent`, `CloudSync.kt:970`).

A crash between two steps is safe in every order: before 3 the game still uses the old name and the copies are recognised as ours next time; after 3 and before 4 the leftover old files are found by the next run ("old name has files, no row, and they equal the new name's": finish step 4).

Tests (`KT/saves/SaveRebindTest.kt`, fake stores): happy path; target exists identical; target exists different; copy fails half way; kill after each step and run again; a game is running; save folder unreadable; states and pictures move with the save; Share GBA Saves family.

### A8. A moved ROM keeps its name (fixes P16 for content-identified ROMs)

When a library game has no row and a row of its family and stem belongs to a URI that is **no longer in the library**:
- its `U` line has the same id, **or** a cached record of that row's name lists this game's id: `nativeSaveNameRetarget` (the row follows the file). No file is copied.
- otherwise: as today (suffix), and Clean Up Save Names still offers the repair.

When a ROM id is listed in the record of one name while this device has the ROM bound to another name with files ("one game, two names", possible after a mixed-version period): nothing moves by itself. WAITING FOR YOU shows `Game: saves under two names` and Clean Up Save Names lists it as "needs your choice". Merging two names automatically is out of scope.

Tests: retarget by `U`; retarget by record; old URI still in the library (two copies of one file) keeps both rows, as today; no id.

### A9. Migration, mixed versions, rollback

**Migration (no step for the owner; nothing renamed anywhere).**

| Thing | What happens |
|---|---|
| Saves and states on each device | Stay where they are, under the names they have. Only a `DIFFERENT` answer or verdict moves files, on that device only (A7). |
| `SaveNames.tsv` | Unchanged format. Existing rows are never rewritten except by `rebind` and `retarget`. Existing `[uri hash]` names stay valid. |
| Cloud saves, `_versions`, `_states` | Untouched. Old `[uri hash]` names stay on the server. |
| Cloud records | Appear lazily. The first full run of an updated device looks at every library game that has a save here or there: a game this device has launched and synced gets its record (`backfill`); a name whose eject-state sidecar names a ROM gets it from there (`state`). After each device has synced once, every name in use has a record, including the old `[uri hash]` names, which other devices can then take over by content (A6). |
| A name that two devices used for two different ROMs (A-2 already happened) | The first device to sync creates the record. The second finds its ROM not listed and asks once. Both saves are still there: one as the cloud copy, the other on the second device, and earlier versions in `_versions/`. |
| Server | No script, no new option. `_ids/` is created by the first record (`MKCOL` as for other folders). Take a snapshot first (`snapshot.bat`), as before every update. |

**Mixed versions: a device still on 3.2.0 against the same server.**

| 3.2.0 device does | Effect | Handling |
|---|---|---|
| Ignores `_ids/` | None. | Verified above. |
| Keeps naming by URI hash and "first launched" | Its second same-named ROM still has a name of its own; that game does not follow to other devices until the device is updated. No loss. | As today. |
| Pushes a save of ROM Y into a name whose record lists only X | **The gap that remains.** An updated device with X sees a normal cloud change and pulls it (size and blank guards still apply; the replaced save is in Save Backups and `_versions/`). | Only updating closes it. Each full run reads `_devices/*.json`; a device file without `"owners"` that synced in the last 30 days gives one line on the Cloud Saves page and in Help: "`thor` has not been updated: two games with the same file name can still mix their saves there." No blocking. |
| Never writes a record | Names it alone uses have no record until an updated device adopts them (rows 3, 5). | Lazy. |
| Sees ` [id8]` names from updated devices | Just names. It only syncs them if its own registry happens to give that name, which it does not. | None needed. |

**Rollback (new build back to 3.2.0 on a device, through Previous Versions).**
- `SaveNames.tsv` written by the new build is read correctly by 3.2.0: four columns, and a row's `assigned` is returned as it is (`R/save_names.rs:72-75`). A test holds this.
- `owners.tsv`, the new state-index line type (B) and the new settings keys (C, D) are unknown to 3.2.0. The state index skips unknown lines (`CloudStates.kt:907-945`); 3.2.0 may drop them at its next rewrite, which costs only a new first look after updating again. Settings use `#[serde(default)]`; **WP-RT must check** how 3.2.0 treats unknown settings keys on save and say so in the docs (a settings backup is taken before every version switch: `K/SettingsBackup.kt`).
- `_ids/` and `.slots` files stay on the server and are ignored.
- After a rollback the device behaves as in the mixed-version table.

### A10. Tests across the engine (`KT/saves/cloud/CloudSyncOwnersTest.kt`, fake WebDAV)

Two-device scenarios, each asserting **no save is replaced without a question** and no DELETE, MOVE or bare PUT is sent: X/Y swap (A-2) asks on the second device and replaces nothing; SAME GAME appends and then syncs; DIFFERENT GAME on a played ROM rebinds, pushes under the new name and leaves the cloud's old name alone; fresh device with X and Y unlaunched and both records present pulls each save to its own ROM with no question (A-3); fresh device with one legacy save and two rivals asks once; in-place ROM update appends silently; the record race (two devices create: the loser re-reads and re-decides); record listing fails (games skipped, not "up to date"); no id (legacy path, no record written); a 3.2.0 fake client pushing into a recorded name (documented gap, pulled with guards); held game holds its eject and manual states; G1 `pullMissing` of a just-downloaded ROM claims its name first; account change clears `R`, `H`, `D`, `B`; light run with nothing changed makes no `_ids` request. Python: the server accepts `_ids/<Core>/x.id` with create-only and `If-Match`, answers 428 to a bare PUT, and `snapshot.py` includes the folder.

### A11. On-device checks
Two devices and two different ROMs with one file name (a translation and its original in two folders): each keeps its own save on both devices; a third, fresh device gets both right. Replace a translated ROM in place through ROM Sync: no question. Copy a patched ROM by hand to one device under the old name: one question, once; other devices with the same new file do not ask. Choose another ROM folder with the same files: no `[hash]` names appear. One device left on 3.2.0: the Cloud Saves page names it.

---

## B. Unified manual save states

Design: NR section 6, agreed as D7. It stands with the changes below, which come from the 3.2.0 code.

**Changes to NR 6.**
1. **Index letter.** NR 6 used `S` for the slot base; `S` is now "unsent eject state" (`CloudStates.kt:928`). Use **`X`**: `X <TAB> core <TAB> stem <TAB> slot <TAB> sha`. Letters in use: `B P H N U D Q S V R O W Z T A K C G M` (`:907-945`).
2. **Words.** The player sees Polaroids, a ring of 10 ordered by time (`crates/slot-store/src/ring.rs:7`); RetroArch's slot files are behind them (`K/ManualStateLinks.kt`). "Slot" is therefore shown only in Cloud Copies ("Slot 1" to "Slot 10" for `.state`, `.state1` to `.state9`). The conflict page keeps the title CHOOSE A SAVE STATE and its cards (`CloudPages.stateQuestion`, `K/saves/cloud/CloudPages.kt:358`), and opens on this device's card (`docs/menus.md`, starting rows).
3. **No extra local backup.** NR 6 asked for a device backup before a same-slot pull. The rule that already exists is stronger and stays the precondition: a slot is replaced only when it is unchanged since it was linked **and** its content is on the server now (`ManualSlotPick.pick`, `CloudStateSlots.kt:399-409`; 3.1.0-test14 "A Polaroid is only replaced when its state is on the server now"). A slot that fails it is not pulled into; it is reported as waiting.
4. **Taking the 11th Polaroid** replaces the slot of the oldest one on the device (`ManualStateLinks.slotFor`, `:52-56`). In table terms that is "local changed, head = base": push, then compare-and-swap the head. The replaced content becomes that slot's history.
5. **ROM guard.** A head whose sidecar names another ROM is never taken (`StateMeta.otherRom`, `CloudStates.kt:154`). A game held by A6 syncs no manual state. Games with no ROM id push but do not pull, as today (ST12).
6. **Marks kept.** `V` (unsent manual states), the ring guard (`ManualDecide.pullEvictsUnsent`, `CloudStateSlots.kt:191`), the 64 MiB per-game cap, "never during play", the clock rule and MANUAL mode are unchanged and each keeps its test.
7. **Old clients and pruning.** 3.2.0 recognises manual objects by exact shape (`ManualLayout.shaPrefixOf`, `belongsTo`, `:89-110`), so `<stem>.slots` is ignored by it. `prune_versions.py --states` prunes only `.a-` eject states and `.p-` pictures (`:6-12`), never `.m-` objects, so table-named objects are safe; add the test NR 6 asked for and change nothing else. A 3.2.0 device keeps doing the set union: its uploads are objects no table names, shown as "Other states" and placed by the first updated device that has or pulls them.

**Table file** (NR 6.1): `slot-saves/_states/<Core>/<stem>.slots`, header `slot-state-slots 1`, lines `slot, sha24, made, device, set-at`, newest first per slot, at most 10 per slot, create-only then `If-Match`.

**Decision** (NR 6.2, pure `SlotDecide.decide(local, base, head)`), unchanged: equal: record; local = base and head differs: same-slot pull (subject to change 3); local differs and head = base: push object, swap head; both differ: ASK with the cards, `KEEP CLOUD` / `KEEP THIS DEVICE` / `KEEP BOTH` (only when a slot is free on both sides) / `LATER`; deleted here: nothing, never propagated; new here: push and swap; new there: pull into the same slot.

**First unified sync of a game** (NR 6.5): no table: this device creates it from its slots. Table and no bases here: match by content first (same sha in the same slot is the base; same sha in another slot moves this device's slot file to the cloud's number when that number is free here). Nothing is asked while a free slot exists.

**Cloud Copies** (NR 6.3, 6.4): manual states grouped by slot from the table (head, then history, with the pictures that are already uploaded); objects in no table under "Other states". Restoring a copy asks for the destination (default: its own slot; rows show each slot's picture time or "empty"; a slot that fails change 3 is marked "not sent yet" and cannot be chosen). The restored slot is a local change and becomes the head by the normal rule.

**Files.** `K/saves/cloud/CloudStateSlots.kt` (table, `SlotDecide`, plan), `CloudStateSlotSync.kt` (engine), `CloudStates.kt` (`X` records, report, question queue), `CloudCopies.kt`, `K/saves/cloud/android/CloudManualStatesUi.kt` (slot move), `CloudStatesUi.kt`, `CloudUi.kt` + `CloudUiLogic.kt` + `CloudPages.kt` (Cloud Copies page, picker), `K/ManualStateLinks.kt` (a link follows a moved slot), `tools/save-server/test_prune_versions.py`, fixtures, `docs/cloud-states.md` (new section, three levels). No Rust change.

**Tests** (JVM, fake WebDAV): NR 6 list, plus: `X` round trip and an index with `X` lines read by a copy of the 3.2.0 parser; the 11th Polaroid; a slot that is not on the server is never pulled into; a head from another ROM; a held game; a 3.2.0 fake client uploading objects beside the table; `.slots` torn or oversized (ignored, never overwritten); the compare-and-swap race; restore into a chosen slot.

**On-device checks.** NR 6 list.

**Risk: high.** For the first time a Polaroid's slot can be replaced by itself. Opus builds the engine; a second Opus reviews it before any UI work.

---

## C. Fast-forward audio time-stretching, default Off

Design: NR section 7. Line numbers at this commit:

- While fast-forwarding, PCM is queued only when Fast Forward Sound is on and Kotlin reported support (`R/runtime.rs:9305-9308`), into the bounded FIFO (`:9330`, limit 96 000 shorts when fast).
- Kotlin plays it faster: Android's stretch with pitch 1.0 (`K/MainActivity.kt:2633-2640`); when the device refuses, a raised sample rate, which raises the pitch (`:2649-2656`); when that is refused too, silence (`:2657-2661`). A low-latency track takes no playback parameters (`:2625`).
- Fast Forward Sound is **off on a fresh install** (`R/settings.rs:1128-1130`) and on for settings files from before that field (`:1037`); the personal defaults also write it off (`K/PersonalDefaults.kt:38-39`).

**Build.**
1. New `R/audio_stretch.rs`: streaming WSOLA for interleaved stereo `i16`, as NR 7.1 (window about 20 ms, 50 % overlap, search of 5 ms either way on a mono, 4x decimated copy, speed 1.25 to 6.0, fixed buffers, `process`, `reset`).
2. `nativeFastAudioMode(mode)` replaces the boolean (`R/runtime/jni_exports.rs:1118-1123`; keep the old export as a wrapper): 0 muted, 1 Android stretch, 2 raised pitch, 3 slot stretch.
3. Kotlin: when Android refuses the stretch (`stretchUnsupported`), choose mode 3 and leave the track at 1x. Mode 2 only if mode 3 reports an overrun twice in a second. Mode 1 is unchanged where Android's stretch works.
4. Runtime: in mode 3 the committed PCM goes through the stretcher before `enqueue_pcm_bounded` at `:9330`, with the speed from `AUDIO_SPEED_PERMILLE`; `reset()` when fast-forward ends. Speculative Run-Ahead audio stays excluded, as the comment at `:9310-9312` requires.
5. **Default Off means:** no new row, and Fast Forward Sound keeps its defaults. The stretcher is what "On" does on a device that cannot stretch. Nobody who has it off hears a change.

**Files.** `R/audio_stretch.rs` (new), `R/lib.rs`, `R/runtime.rs` (the block at `:9300-9340` only), `R/runtime/jni_exports.rs` (the audio export only), `K/MainActivity.kt` (the block at `:2620-2662` and one `external fun`), `docs/ff-audio-stretch.md` (new, three levels), changelog fragment.

**Tests** (Rust): NR 7 list (length, pitch of a 440 Hz sine within 1 %, no clicks, stereo alignment, chunking invariance, silence, speed change, reset), plus: no allocation after the first call (capacity asserted), and mode 3 never queues more than the FIFO limit.

**On-device.** Odin 3 at 2x, 3x, 4x, 6x in a GBA and a SNES game: normal pitch, no crackle, no growing delay after 60 s; Debug Log `FF audio: speed=..., slot stretch`. A device where Android stretches: unchanged.

**Risk: medium** (real-time audio; nothing persistent). Sonnet builds, Opus reviews.

---

## D. koko parameter page

Design: NR section 8 and `docs/koko-parked.md` ("Parameter page"). Items 9 and 10 of NR are already in 3.2.0 (`Settings.koko_default`, `R/settings.rs:1021`; `setting_value_text`, `R/runtime.rs:5884`), so this page is the last koko item of that list.

**Verified.**
- Values resolve as pragma default, preset, user, forced (`G/manifest.rs:699-712`). The user list is `KokoSpec.params` (`G/mod.rs:43-48`); its only source today is the Curvature row (`Settings::koko_curve_params`, `R/settings.rs:256`; handed over at `R/runtime.rs:5923`).
- The manifest has each parameter's `id`, `label`, `default`, `min`, `max`, `step` (`G/manifest.rs:157-169`), but `Param` is `pub(crate)`: the UI cannot read it yet.
- The pause menu is drawn by the Rust renderer (`docs/menus.md`, Level 2). The SlotPage pattern is for the Android pages and does not apply here; the page follows the existing Rust menu rows (value on the right, left and right change it and change it back, the line under the title explains the row).

**Build.**
1. `slot-gfx`: `pub fn koko_params(root) -> Result<Vec<KokoParamInfo>, KokoError>` (id, label, default, min, max, step) and `pub fn koko_preset_params(root, preset) -> Vec<(String, f32)>`, both reading the manifest only, like `koko_presets` (`G/mod.rs:58`).
2. Pause > Screen, shader Custom: a row **Shader Settings** under Curvature opens the page. Rows, each shown only if the installed bundle has the id: `DO_VIGNETTE`, `V_SIZE`, `DO_SPOT`, `S_POWER`, the PIXELGRID mask strength, HALO power, BLOOM power, `GAMMA_OUT`, `TEMPERATURE`, `SATURATION`, `NTSC_MIX` (the exact ids of the three described ones are read from the bundle manifest by WP-RT and written into the docs, not guessed here). Row labels are slot's own short names, not koko's label text.
3. A row shows `Preset` (no override) or a number. Left and right step by the manifest step inside min..max, starting from the preset's own value; stepping back onto the preset's value shows `Preset` again and removes the entry. Last row **Reset to Preset** clears the page (asks once, opens on CANCEL).
4. Storage: `Settings.koko_params: BTreeMap<koko key, BTreeMap<param id, f32>>` (`#[serde(default)]`, left out of the file when empty), and a per-game override beside `screen_custom` (`R/emulation.rs:24`). In a game the page edits the game's values, as the other Screen rows do; Settings > Systems edits the system's.
5. Order handed to the runner in `apply_koko` (`R/runtime.rs:5912-5924`): Curvature row values, then the page's. Curvature ids are not on the page, so they never overlap.
6. Changes apply live through `apply_koko`. Unknown ids are skipped by `resolve_values` already, so a newer bundle that drops an id needs no migration.
7. No bundle (the public APK): the row does not exist.

**Files.** `G/mod.rs`, `G/manifest.rs` (accessors only), `R/settings.rs`, `R/emulation.rs`, `R/runtime.rs`, new `R/runtime/koko_page.rs`, `R/runtime/ui_feedback_tests.rs`, `docs/koko-mode-s.md`, changelog fragment.

**Tests** (Rust, fixture manifest): NR 8 list, plus the two accessors, "stepping back to the preset value removes the entry", and "no bundle: no row".

**On-device.** NR 8 list. **Risk: low** (personal builds only). Sonnet.

---

## G. Guided setup from the server on a fresh device

### G1. Today (verified)
- A fresh install shows the hint "PRESS START, THEN SELECT LIBRARY TO ADD GAMES" (`R/runtime.rs:2157-2161`, drawn at `:9688-9699` while every shelf is empty and the status is `shelfNone`, `K/MainActivity.kt:1710-1711`).
- The pieces of a setup exist on three pages: SERVER AND LOGIN with its test (`CloudPages.account`, `K/saves/cloud/CloudPages.kt:197`; `CloudUi.saveAccount` `:786`, `testConnection` `:911`), the ROM folder picker (`MainActivity.chooseRomFolder`, `:3428`), and ROM Sync's system rows and Server Library (`K/roms/RomPages.kt:42`).
- A personal build fills address, user and optional password once from `assets/personal/cloud.json` (`CloudUi.applyPersonalPreset`, `:279-294`; `CloudPrefs.applyPreset`, `K/saves/cloud/CloudPrefs.kt:333`). The public APK has no such file.
- A new setup is Automatic (`prefs.startAutomatic()`, `CloudUi.kt:803`), its first sync shows no plan (`docs/onboarding/SPEC.md` T2), a downloaded game brings its save (G1 there) and a launch with no local save asks the cloud (G2 there).
- ROM Sync creates a system's folder inside the chosen tree when none exists (`RomFolderBinding.bindAll`, `K/roms/RomFolderBinding.kt:116-150`; `K/roms/android/LocalSink.kt:76`). Every system starts On demand (`RomUiText.defaultMode`, `K/roms/RomUiText.kt:54`).
- The shelf shows downloaded games only when the whole queue has ended (`docs/onboarding/SPEC.md` P8).

So a fresh device needs, by hand: START, Library, Saves, Cloud Saves, the form, back, ROM Folder, the picker, ROM Sync, a mode or a pick per system, and a wait. Guided setup is that path as one page that does the next step by itself.

### G2. Behaviour

**When it shows.** Once, on the idle shelf (the hook `CloudUi.onShelfIdle`, `:736`, is the model), when no ROM folder is chosen, no setup was finished or declined, and a server address is known (a preset) or the build is asked to offer it (Q3). Always reachable as **Library > Set Up From Server**, also on a device that is already set up: it shows what is done and does only what is missing.

> **SET UP THIS DEVICE**
> Get your games and saves from your server.
> `SET UP FROM MY SERVER`
> `CHOOSE A ROM FOLDER ONLY`
> `NOT NOW`

`NOT NOW` and B are remembered (`setup_declined`); the Library row stays.

**Steps.** One window (`SlotPageHost`), one page per step, B goes back one step, a finished step shows a check and is skipped. Each step looks at the real state, not at a counter, so a closed app or a second run carries on where things stand.

| # | Step | Done when | What it uses |
|---|---|---|---|
| 1 | **SERVER** address, user, password, device name. Prefilled from the preset; a stored password is never shown or put into the form (`docs/menus.md`, Privacy). | address and user are stored | `CloudPages.account`, `saveAccount` |
| 2 | **CHECK** connects and signs in. A failure names its cause with its own rows: no network (`RETRY`), Tailscale (`OPEN TAILSCALE`, `RETRY`), server silent (`RETRY`), wrong login (`EDIT`), certificate (`EDIT`), plain http (`EDIT`; refused, I4). | a probe passed in this run of the page | `CloudProbe.run`, `Reach`, `TailscaleWake` |
| 2b | **DEVICE NAME** only when `slot-saves/_devices/<name>.json` already exists and this install has never synced: "A device called `odin3` already syncs here." `THIS IS THAT DEVICE` / `USE odin3-2`. (P7: two devices under one name share a request queue and a status file.) | answered | one stat |
| 3 | **ROM FOLDER** opens Android's picker with one line of help ("Choose or make a folder for your games, for example ROMs"). | an All Systems folder is readable | `openRomFolderPicker` |
| 4 | **WHAT TO GET** reads the server's list and this device's free space. Rows: `GAMES I HAVE SAVES FOR  37 games, 1.2 GB` / `EVERYTHING  1,204 games, 96 GB (41 GB free)` / `LET ME CHOOSE` (one row per system: Off, On demand, Auto-sync, with its size) / `NOTHING NOW`. A row that does not fit is shown with "not enough room" and cannot be chosen. Wi-Fi Only stays on; on a metered network the page says downloads wait for Wi-Fi. | a choice is stored | `RomUi.fetchListing`, `RomSyncPrefs.setMode`, the queue |
| 5 | **GO** shows the work: `Server` check, `ROM folder` check, `Games 3 of 37` with the ROM NOW line, `Saves 12 restored`, `Waiting for you 1`. "You can leave this page. slot carries on." B closes; the status icons and the silent notification carry on as in 3.2.0. | queue empty and a sync ended | `RomNow`, `CloudNow`, `CloudOwed` |

When all is done: notice `Set up from your server` / `37 games, 31 saves`.

**"Games I have saves for"** (pure `SetupPick.withSaves`): list `slot-saves/` once and each core folder once; for every `<Core>/<stem>.srm` (and the cores' other save extensions) find the units of the server's ROM index whose file stem equals the save stem without its ` [8 hex]` suffix, compared without case, in a system that this core can run. A save with several matching ROMs takes all of them (A then gives each its own save). Saves with no ROM on the server are counted and named on the page ("4 saves have no game on the server"). The systems themselves stay On demand, so later games still wait to be asked for; games already here keep updating (C4 of the onboarding spec).

**What saves do during setup.** Nothing new: the account is Automatic, the first sync runs without a plan, every finished download is put in `PullWanted` and its save and eject state are pulled once it is on the shelf, and with part A each downloaded ROM is identified and given its name before its save is pulled. A game started before its save arrived gets the existing NO SAVE FOUND question, whose `START WITHOUT` row is the forced new game (I2). No save is written for a game that is not on the device.

**Games appear while the queue runs (P8).** While a queue is running and the shelf is idle, the library is rescanned after every 10 finished games or 10 minutes, whichever comes first, and once at the end as today. Not while a game is loaded.

**Not part of this.** Settings, per-game options, labels and Cart Studio picks do not come from the server (nothing uploads them). BIOS files come with the personal build or the BIOS Folder row. Standalone emulators and their saves are outside slot.

### G3. Design

- `K/setup/SetupFlow.kt` (new, pure): `SetupFacts` (address set, probe result and age, device-name clash, folder readable, listing, free bytes, choice, queue counts, sync result) in, `SetupStep` and the page's rows out. `SetupPick` (pure): the save-to-ROM match and the sizes.
- `K/setup/SetupPages.kt` (new): the pages as data, following the ten page rules (`docs/menu-unify/SPEC.md` K2): no cursor on a danger row, labels at most 28 characters, notes at most 2 x 48, `faults()` empty.
- `K/setup/android/SetupUi.kt` (new): the host, the picker result, calls into `CloudUi` and `RomUi`. It owns no engine and stores nothing but `setup_declined`, `setup_done` and the step-4 choice, in the app's own preferences. Credentials go only through `saveAccount` into `CloudPrefs` (I7).
- `CloudUi` gains two small entry points instead of the page reaching into it: `setupProbe(callback)` (the body of `testConnection` without its page) and `accountForm()`; `RomUi` gains `setupListing(callback)` and `setupQueue(choice)`. No engine rule changes.
- Rust: one Library row "Set Up From Server" (`MENU_TEXT`, `LIBRARY_ROWS` at `R/runtime.rs:1175`, the next free UI action after 64, `K/MainActivity.kt:1028`), and the row test in `R/runtime/ui_feedback_tests.rs:1316`.
- P8: `RomQueueRunner` counts finished items and asks `MainActivity` for a quiet rescan through the existing refresh path.

### G4. Tests
- `KT/setup/SetupFlowTest`: every step from every state; kill and reopen at each step; a preset with and without a password; probe failure of each cause; name clash; folder lost after step 3; listing fails; not enough room; metered network; all done.
- `KT/setup/SetupPickTest`: stems with and without suffix, case, two ROMs for one save, a save with no ROM, a core that runs two systems (mGBA: GB, GBC, GBA), disc sets by title.
- `KT/setup/SetupPagesTest`: words, order, starting rows, `faults()` empty; **no page or log line contains the password**; the example address in tests is `https://name.example.ts.net`.
- `ui/MenuPathsTest` picks up "Library > Set Up From Server". `toast_inventory.py --check` gets the two new notices.
- Rust: the Library rows test.
- P8: `RomQueueRunner` rescan rule (10 games, 10 minutes, not while playing, once at the end).

### G5. On-device checks
Factory-fresh or freshly installed device with the personal build: start slot, press A three times and choose one folder; the first game with a save is playable with that save while others download. Same with Tailscale off (the page says so and recovers). Same in the public APK by typing the address. Leave the page at step 5 and come back through Library. A second device of the same model. Start a game before its save arrived: the question appears; START WITHOUT starts fresh and the cloud save is still there afterwards.

**Risk: medium.** New pages over existing engines; the save rules are not touched. Sonnet.

---

## Work packages

Rules for every package: its own branch off `spec/round-b` (or the integration branch `int/round-b` once it exists); only the files it owns; the tests of its section; a changelog fragment `docs/round-b-spec/changes/<WP>.md` (the lead merges fragments into `CHANGELOG.md`, so no package edits it); commit author `andrewjose`, the GitHub no-reply address; no release, no `versionName` change. `K/MainActivity.kt`, `K/saves/cloud/android/CloudUi.kt` and `R/runtime.rs` are touched by several packages: each may edit only the block named, and the lead merges in the order given.

| WP | Section | Owns | Depends on | Model | Risk |
|---|---|---|---|---|---|
| **A1** | A4 | `R/save_names.rs`, the save-name exports in `R/runtime/jni_exports.rs`, the five `external fun` lines in `MainActivity.kt` | none | sonnet | medium |
| **A2** | A3, A5 | new `K/saves/cloud/SaveOwners.kt`, `KT/saves/cloud/SaveOwnersTest.kt` | none | opus | medium |
| **A3** | A6 (engine), A9 status file | `K/saves/cloud/CloudSync.kt`, `CloudOwed.kt`, `CloudStatus.kt`, `CloudStates.kt` (the hint accessor and the hold only), `KT/saves/cloud/CloudSyncOwnersTest.kt`, `tools/save-server/test_save_server.py`, `test_snapshot.py` | A2 | **opus** | **high** |
| **A4** | A7 | new `K/saves/SaveRebind.kt`, `K/saves/SaveNameCleanup.kt` (extracting shared copy code, no behaviour change), `KT/saves/SaveRebindTest.kt` | A1 | sonnet, **Opus review** | **high** |
| **A5** | A6 (launch, question, notices) | `K/saves/cloud/CloudPages.kt` (the new question and wait item text), `CloudUi.kt` + `CloudUiLogic.kt` (name step, question, `LaunchGo.AGAIN`), `MainActivity.kt` (the launch hook before `target`), `KT/saves/cloud/CloudPagesTest.kt` | A3, A4 | sonnet | medium |
| **A6** | A8 | `K/saves/android/AndroidSaves.kt`, `SaveUi.kt` (Clean Up list), the takeover call in the name step | A1, A2, A5 | sonnet | medium; can be left out of the release without touching A1 to A5 |
| **B1** | B (table, decision, plan) | `K/saves/cloud/CloudStateSlots.kt`, its tests | none | **opus** | medium |
| **B2** | B (engine) | `K/saves/cloud/CloudStateSlotSync.kt`, `CloudStates.kt`, `K/saves/cloud/android/CloudManualStatesUi.kt`, `K/ManualStateLinks.kt`, `tools/save-server/test_prune_versions.py` | B1, **A3 merged** (shares `CloudStates.kt` and needs the hold) | **opus** | **high** |
| **B3** | B (pages) | `CloudCopies.kt`, `CloudStatesUi.kt`, `CloudUi.kt` + `CloudUiLogic.kt` + `CloudPages.kt` (Cloud Copies and picker blocks) | B2 reviewed, A5 merged | sonnet | medium |
| **RT** | C, then D, then the Library row of G | `R/audio_stretch.rs`, `R/lib.rs`, `R/runtime.rs`, `R/runtime/koko_page.rs`, `R/runtime/ui_feedback_tests.rs`, the audio export in `jni_exports.rs`, `R/settings.rs`, `R/emulation.rs`, `G/mod.rs`, `G/manifest.rs`, `MainActivity.kt` (the FF audio block only) | none | sonnet, **Opus review of C** | medium |
| **G1** | G3 pure | new `K/setup/SetupFlow.kt`, `SetupPages.kt`, `KT/setup/*` | none | sonnet | low |
| **G2** | G3 glue | new `K/setup/android/SetupUi.kt`, the four entry points in `CloudUi.kt` and `K/roms/android/RomUi.kt`, `MainActivity.kt` (idle hook and UI action), `K/roms/android/RomQueueRunner.kt` (P8) | G1, RT's Library row, A5 merged (shares `CloudUi.kt`) | sonnet | medium |
| **DOC** | all | `docs/` (three levels per part: `docs/save-names.md` new, `cloud-states.md`, `ff-audio-stretch.md` new, `koko-mode-s.md`, `guided-setup.md` new, `turnkey-notices.md`), `docs/round-b-spec/PLAYTEST.txt`, the merged `CHANGELOG.md`, `RESUME.md` | each part as it lands | sonnet | low |

**Order and what runs in parallel.**

| Round | Packages (parallel inside a round) | Gate before the next round |
|---|---|---|
| 1 | A1, A2, B1, RT (starts with C), G1 | host tests green; Opus review of A2 and B1 (pure code, cheap to review now) |
| 2 | A3, A4, RT (D) | Opus review of A3 and of A4; Checks green on the merge |
| 3 | A5, B2, RT (Library row) | Opus review of B2; Checks green |
| 4 | A6, B3, G2 | Checks green |
| 5 | DOC, then one review of the merged result (Fable or Opus: diff against this spec, the guarantees of section 0, mixed-version and rollback tests present and green) | personal test APK only after this, on the owner's go |

**Flagged as risky** (an implementer must not improvise here; stop and report instead):
- **A3**: every automatic path must pass the gate; a missed path is defect A-2 again. The test list in A10 is the minimum, not a suggestion.
- **A4**: the only local file removal of the round. The order of steps and the crash cases are fixed in A7.
- **B2**: automatic replacement of a Polaroid's slot. The precondition of change 3 is not negotiable.
- **A1** is small but every device's save names pass through it: the 3.2.0 parser test must exist before anything else is written.

**Cannot be checked without a device:** everything Android-side beyond pure JVM tests; audio quality (C); the look of the koko page (D); Android's folder picker and Tailscale in the setup (G); two-device behaviour of A and B.

---

## Questions for the owner

Only the ones that change what is built. Each has the default this spec builds on if there is no answer.

| # | Question | Recommended default |
|---|---|---|
| Q1 | **Same file name, different ROM, and slot can tell which is which without you** (the other ROM is on this device too, or the ROM was replaced in place): decide silently, or ask every time? | Silently, with one notice ("now saves as ..."). Ask only when slot cannot know (D3 stays for that case). |
| Q2 | **"Different game" on a ROM you already played here:** its save and states move to the new name on this device (copied, checked, a Save Backups entry kept, then the old-name files removed from the device so the other ROM cannot load them). Is removing those local files acceptable? The alternative leaves them and makes the other ROM ask at its first launch. | Yes, remove after the checked copy and backup. |
| Q3 | **Guided setup in the public APK:** show the "Set up this device" page on a fresh install there too, or only in builds that come with a server address (yours), with the Library row for everyone? | Only with a preset; Library row for everyone. |
| Q4 | **What setup downloads first:** open on "Games I have saves for" (small, fast, you can play in minutes; other games stay On demand), or on "Everything"? | Games I have saves for. |
| Q5 | **Fast-forward sound (NR D8):** slot's own stretch is used only where Android's is refused (your Odin 3), and Fast Forward Sound stays Off by default. Or use slot's stretch on every device so all sound the same? | Only where Android's is refused; default stays Off. |
| Q6 | **Shader Settings rows (NR D9):** the eleven listed, Curvature stays its own row, values per system with a per-game override. | As listed. |
| Q7 | **A moved ROM keeps its save name by itself (A8)** when its content is the same: include it in this version, or keep it for later and leave Clean Up Save Names as the repair? | Include it: it removes the `[hash]` names you met on the Thor. |

## Sources not available to this spec
- Project docs `claude/slot-aj-next-release-decisions.md`, its addendum and `claude/slot-aj-save-sync.md` could not be read in this session (no Projects tool). A local copy of the addendum (items 6 and 7 of the 3.0.16 list) says nothing about this scope. The decisions used here come from the repo docs and the PC handoff file (D3 and D7, 2026-12-21). If those Project docs say more about same-named ROMs or unified states, they win over this spec.
- Not verified, and named where they matter: that every sync path reaches `planGame` (A6); that a launch can be run again from a launch step (A6); how 3.2.0 treats unknown settings keys on save (A9); the exact koko ids of the mask, halo and bloom strength (D).

## State and how to resume
- 2026-12-23: this spec is complete on `spec/round-b` (worktree `/home/claude/wt-specb` in the cloud session; the branch is on GitHub). No code written, no package started.
- Next: owner answers Q1 to Q7 (defaults stand otherwise); then round 1 of the work packages. Progress is to be recorded in `docs/round-b-spec/RESUME.md` (STATE, HOW TO RESUME, PROGRESS LOG per the project's resume standard), created by the first package that lands.
- Not done here: PC handoff file, project tracker and online sheet (the coordinating session owns those).
