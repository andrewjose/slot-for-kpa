# Saves: Export / Import, Save Backups, the private mirror (slot AJ 3.0.17)

Three levels in one file, as the project rule asks: (1) plain language for someone who just plays games, (2) for software engineers who do not know ROM hacking, (3) deep technical. This describes what is built on branch `claude/3.0.17-docs` (all of task F merged), read from the code, not from the plan (`docs/plan-saves-3.0.17.md`); where the two differ, this file is right. Andrew's decisions are in `docs/saves-decisions.md`.

Cloud sync of these saves is in `docs/cloud-saves.md`. Backup reason `cloud` (taken before a download replaces a save) is written by it.

Status: **not verified on device.** The Kotlin is never compiled where it was written; CI compiles it and runs the JVM tests. The device checklist is at the end.

---

## 1. Plain-language overview

**What it is for.** Your game progress (the "save") lives in files next to your games. If you wipe or move the games folder, reinstall slot., or get a new handheld, those files can go with it. 3.0.17 gives you four safety nets.

**Export Saves / Import Saves** (Library > Saves). Export packs the saves of every game in your library into one zip file, `slot-saves-YYYYMMDD-HHMM.zip`, wherever you choose to put it. Import reads such a zip back.
- Save states (the big "freeze the game here" snapshots) are left out unless you switch INCLUDE STATES on. Export has no option to include backups.
- Import first shows you what it would do ("3 new, 1 newer (will overwrite), 0 older (skip), 2 same, 1 no matching game", plus "N different (kept...)" when there are any) and then asks how to treat saves you already have: **Overwrite older only** (the default: only replaces a save when the file's copy is at least 2 minutes newer and does not look blank, much smaller or a different size; anything doubtful is kept and listed), **Skip existing**, or **Overwrite all**.
- Import puts each save where that game's saves are *now*, even if you have since moved your saves folder. It never deletes anything, and before it touches a game it backs up that game's current save.
- It also picks up plain RetroArch saves sitting beside your ROMs: Import Saves > **FOUND BESIDE YOUR GAMES** looks for files like `Tetris.srm` next to `Tetris.gba` and runs them through the same plan. A save only counts for a game whose ROM is in the same folder; a name that fits a game in another folder, or several games, is left out and counted, never guessed.
- You cannot import while a game is running ("Save and Eject first").

**Save Backups** (per game). On the shelf, press Select to open the cart menu, then **Y**. In a game, open the pause menu and choose Save Backups. You can:
- **Back up now**: a backup you made on purpose. These are never removed automatically.
- See the list of backups, **Restore** one, **Rename** it, or **Delete** it. Restoring first backs up the save you have now, so a restore can be undone.
- slot. also makes backups by itself before anything overwrites a save: before an import, before a restore, and before Reset to Fresh Install. It keeps the newest 10 of these per game (and no more than 64 MB per game). When slot.'s own copy of a save differs from the one in your folder, both are kept in one backup step (shown as two rows, "slot.'s own copy" right under the other); they count as one of the 10. An optional **BACK UP ON EXIT** switch (off by default) also takes one every time you eject a game.
- While a game is running you can back up, rename and delete, but not restore ("Save and Eject first, then restore from the shelf").

**The private mirror.** After you eject a game, slot. keeps a copy of its latest save in slot.'s own private storage, separate from your games and saves folders. You never see it. It is what lets slot. help when your folders are gone.

**Restore on launch.** If you start a game and slot. finds no save for it anywhere on the device, but the mirror or a backup has one, it asks: "No save found for <game>. Use the copy from ...?" Choose **USE IT** or **START WITHOUT**. If you do not answer for two minutes it starts without restoring. Nothing is lost either way.

**Next to my games.** Library > Saves > Save Folder now has a button **NEXT TO MY GAMES**. It sets up a `saves` folder beside your ROM folder (your games stay where they are), copies the saves you already have into it, and uses it from then on. slot.'s own latest saves are copied too and win over an older copy beside your ROMs. If the copy beside your ROMs was changed outside slot. (Syncthing, another emulator) since slot. last saw it, both are kept: slot.'s save is used, and the other one goes into the new folder if there is room for it or into that game's Save Backups as "from your games folder, changed outside slot.". It needs one extra tap, USE THIS FOLDER, in Android's folder picker. It never moves or deletes your old saves, and it is not switched on for fresh installs; you choose it.

**Reset to Fresh Install** now offers **EXPORT SAVES FIRST** as its first button, and takes an automatic backup of every game's save before it resets.

**Uninstalling.** slot. now tells Android its data is valuable, so on uninstall Android offers to keep slot.'s data (this keeps the mirror and any backups stored privately).

**Before you wipe the games folder, do this:**
1. Library > Saves > Export Saves, and keep the zip somewhere other than the folder you are about to wipe.
2. Do not assume the saves folder is safe: if your saves are "with the ROMs" they go with the folder. A saves folder somewhere else, or **Next to my games** with the games folder wiped, is separate from the games.
3. After wiping and refilling, Import Saves, or just start the games and accept the restore offer.

Backups are stored in your saves folder (`_backups`) when you picked one folder for all systems; otherwise in slot.'s private storage, where they are lost if you uninstall without keeping data (the Save Backups screen says so).

---

## 2. Engineer level

You do not need ROM-hacking knowledge for this. The concepts, as ordinary software:

- **A save (SRAM).** A cartridge has a small battery-backed memory chip. The emulator exposes it as a byte blob and slot. stores it as `<game>.srm`. Think of it as the application's one data file. Some cores add siblings (`.rtc` real-time clock, Neo Geo `.nv`/`.mcr` memory cards, `.flash`, `.ngf`). A *save state* is different: a full process snapshot of the emulator (like a VM snapshot), big and tied to the core version. The feature handles saves only unless asked.
- **Working copy vs synced copy.** The core reads and writes a private file under the app's own storage (`filesDir/Saves/<Core>/<stem>.srm`). slot. copies it in before a launch and back out after each flush to the user-visible "save folder". That folder is like a replica on shared storage. The new features sit around this existing flow.
- **RetroArch layout.** RetroArch's "sort saves into folders by core" option stores `saves/<Core>/<game>.srm`. slot. uses the same layout, so a folder can be shared with RetroArch. A folder of plain `.srm` files beside the ROMs ("loose" saves) is the older RetroArch default; export and import understand it too.
- **SAF (Storage Access Framework).** Android's sandbox hides most of the filesystem. The user grants access to a *tree* through a picker; the app then talks to a content provider through document ids, not paths: no rename, listing is a query, and `createDocument` silently renames a collision to `name (1)`. All SAF code sits behind one interface (`SaveStore`: list, read, write, mkdirs, exists, `deleteTree`) so the logic runs the same on a real folder, an in-memory fake in tests, and a SAF tree.
- **Seams.** The design is ports and adapters. `SaveLocator` (where is this game's save *now*), `SaveStore`, `SaveSource` (a place a save can be fetched from: mirror, backup, later cloud), `BackupsApi`, and `SaveEvents` (hooks: game exited, restore done, import done, before launch) are interfaces. Mirror, exit snapshots and the launch decision are listeners on one composite event bus. A persistent `SaveIndex` records per-file hashes; the cloud sync (task G, `docs/cloud-saves.md`) uses it as its three-way merge base and plugs in as the last `SaveSource` and a `SaveEvents` listener. F itself contains no cloud code.
- **The adopt marker.** The launcher has a conflict rule: if the folder's save changed outside slot. and a resume state exists, it asks which to trust, and "resume" would silently bring back the old SRAM and undo a restore. A restore or import therefore drops a one-shot marker file (like a "dirty, reload from disk" flag) that says "the folder copy is intentional": the next launch takes it without asking and sets slot.'s resume state aside, then deletes the marker. The marker also lists which extra files (Neo Geo `.nv`/`.mcr`, `.flash`, `.ngf`) the restore or import actually wrote; only those replace slot.'s private copies at that launch, so a restore of a backup that holds only the `.srm` never swaps out a memory card.
- **Loose saves belong to their folder.** A loose `Game.srm` is matched by name, but only to a library game whose ROM document sits in that very folder (same tree, same directory), like resolving a relative path against its own directory instead of a global name table.
- **Private-copy backups.** Before a change, the backup takes the folder's save and, when slot.'s private working copy differs, that one too, as a pair with one timestamp. If only the second write fails the change still goes ahead (the copy it overwrites is safe) and the failure is logged.
- **Threading.** All storage I/O runs on the single `gameLoader` thread, as before, so exports, imports, backups and launches cannot interleave.
- **Never delete.** Import, restore, mirror and the sibling-folder copy do not delete. The one delete in the feature is `deleteTree`, which the store refuses unless the path is under `_backups/`.
- **Trade-offs.** Hashes plus mtimes decide "newer"; SAF mtimes are provider-dependent. A restore trusts a backup's recorded SHA-256. Backups are plain folders so you can inspect or copy them by hand.

---

## 3. Deep technical

Code: `android/app/src/main/java/fyi/slot/konkr/saves/` (pure logic, no `android.*`, JVM-tested) and `saves/android/` (glue, CI-compiled only). Rust side: `crates/slot-android/src/runtime.rs`.

### 3.1 Save files and keys
`SaveKey(core, stem, ext)`; `core` is the save folder name (`mGBA`, `Geolith`; `""` for a loose save). Saves are classified by the last extension: `srm rtc nv mcr flash ngf`. Per game: `srm`, `rtc`, plus extras by core (Geolith `nv mcr`, Beetle NeoPop `flash`, RACE `ngf`). Never saves: `.state*`, `.folder-*`, `.before-transfer-*`, `.slot-*`, `" (1)"` stems (SAF duplicates), `.sync-conflict*`, and dirs `_backups _replaced _versions backups logs states`. Cap `MAX_SAVE` = 2 MiB per file; empty files count as absent. A game's stem is its ROM stem, or `Stem [xxxxxxxx]` when `SaveNames.tsv` assigned a suffix. `.m3u` disc sets use the ROM stem (see gaps).

### 3.2 Export zip, manifest v1
Entries: `SaveNames.tsv` (copy of `filesDir/Saves/SaveNames.tsv`, information only, never merged on import), `<Core>/<file>`, optional `states/<Core>/<file>`, and `manifest.json` written **last** (it needs every size and hash). Default name `slot-saves-YYYYMMDD-HHMM.zip`, mime `application/zip`, via `ACTION_CREATE_DOCUMENT` (request 4760; import `ACTION_OPEN_DOCUMENT` 4761; sibling parent-tree picker 4762).

```
{ "format":"slot-saves", "version":1, "created":"ISO-8601", "app":"<versionName>",
  "device":"<name>", "states":false,
  "entries":[ { "path":"mGBA/Game.srm", "kind":"save|state", "core":"mGBA", "stem":"Game",
                "ext":"srm", "size":N, "sha256":"hex", "mtime":ms,
                "source":"folder|loose|private|state", "platform":"GBA", "rom":"Game.gba" } ] }
```
Per game and file the exporter takes, in order: the game's current location (core folder), a loose save beside the ROM, the private working copy. Loose saves are filed under the core the matching game uses (`source:"loose"`); a loose name that fits several games is left out and logged, never guessed. A loose file only matches games whose ROM sits in the same folder (`LooseFolder.romUris`, built by `AndroidSaves.looseFolders()` from `authority|treeId|dir` of each library ROM; `LibraryIndex.matchLoose(name, here)` tries save stems, then ROM stems, among that folder's games only). A name that fits only games in other folders is skipped. States (only with INCLUDE STATES): private `States/<Core>/` first, then a chosen states folder; `.state.auto`, `.state`, `.stateN`; per-state cap 64 MiB.

**Reader guards** (`SaveArchiveReader`): entry names refused if empty, containing `\`, `:`, NUL or control chars, a leading `/`, `..`, or an empty or `.` segment; the first segment must be a known core folder (case-insensitive; or `states/<Core>/`) and the file name a save (or state) name; layout exactly two (or three for states) segments. Limits: 20 000 entries, 512 MiB total, 2 MiB per save, 8 MiB for text entries; two `manifest.json` refuse; no or unparsable manifest refuses with "This zip has no manifest.json, so it is not a slot. saves archive"; wrong `format` or `version != 1` refuses. Entries whose sha256 or size differ from the manifest are rejected and listed; content is re-hashed again at apply time. Archive states are never imported (counted as ignored).

### 3.3 Import plan and policy
Match per entry: `(core, stem)` in the library; else the stem alone (case-insensitive, same core preferred), also back through the zip's `SaveNames.tsv` from `Game [xxxxxxxx]` to the plain stem; else the ROM name as RetroArch would name it. Several candidate games means *ambiguous*: flagged, skipped. The destination is the game's **current** `SaveLocation` and its current save stem. Classes: `NEW` (nothing there), `SAME` (equal sha256), `NEWER` (both times known, entry at least 2 minutes newer, content guards pass), `OLDER` (both known, entry at least 2 minutes older), `DIFFERENT` (any other difference: time unknown or within 2 minutes, or `BlankGuard`, `ShrinkGuard`, or `SizeGuard` on the `.srm` objects), `NO_GAME` (kept in the plan, never written). Policy writes: SKIP = NEW; OVERWRITE_OLDER (default, focused button) = NEW + NEWER; OVERWRITE_ALL = NEW + NEWER + OLDER + DIFFERENT. Apply, per game: `BackupsApi.before(game, IMPORT)` (a failed backup skips that game and reports it); write `.srm` first, then `.rtc`/extras; call the adopt marker; fire `SaveEvents.importDone` (the mirror updates). Blocked while `nativeIsPlaying()`.

**Re-check at apply.** The plan can sit in the dialog while a save changes underneath it (a sync tool, another app). So before a game's backup, apply reads each destination it is about to write again and compares it with the plan (`PlanItem.destSha`). If a file has appeared, disappeared, changed content or cannot be read, the whole game is left alone, so `.srm` and `.rtc` stay consistent: no backup, no write, status `SKIPPED_CHANGED`. Other games still import. The result message says how many games were left alone and asks you to import again, and the Debug Log names them.

When the manifest names an entry's `platform`, a candidate game must be on that system before any core or name match counts, the exact `(core, stem)` match included (mGBA runs GB and GBA; a GB `mGBA/Tetris.srm` never lands in GBA Tetris). Platforms with the same core set (GB and GBC, NES and FDS) count as one system. An entry with no platform matches as before.

**FOUND BESIDE YOUR GAMES** (`LooseSaves.scan`): each folder of `looseFolders()` is listed, save-named files are matched as above, and the matches go into an in-memory slot. archive (`source:"loose"`, under the game's own core and save stem) that the normal plan and apply read. Files matching several games (`ambiguous`) or only games in another folder (`otherFolder`) are left out and counted in the dialog; a second file for one game is reported. At most **16 MiB** of save data per scan (the files and the archive are both in memory); the rest is reported.

### 3.4 Backups
Layout under a store root (`_backups` is the first segment):
```
_backups/<Core>/<stem>/<yyyyMMdd-HHmmss>-<reason>/{<stem>.<ext>..., meta.json}
```
UTC timestamp; on a name clash the stamp advances by seconds. `reason` is `manual import restore reset exit cloud`; only `manual` is non-automatic. `meta.json`, written last (a folder without it is an unfinished backup and ignored): `{"version":1,"reason":..,"label":..,"createdMs":..,"files":[{"ext","size","sha256"}]}`. Rename edits only `label` (max 80 chars, control chars stripped); the folder name never changes. `read` verifies each file against its recorded sha256.

Retention, automatic backups only (manual never pruned): keep the newest **10** per game and no more than **64 MiB** in total per game; the backup just made always stays; an automatic backup identical (by per-extension sha) to the newest existing backup is skipped (`NothingToBackUp`). Optional exit snapshot (reason `exit`): preference toggled in the Save Backups screen (`BACK UP ON EXIT`, default off). Backup source of the current save: folder copy first, else private copy (`CurrentSave.read`).

Private-copy backups: when the private working copy differs from the folder's, `before` writes a second backup with `meta.json` `"copy":"private"` and label `slot.'s own copy, differed from the folder` (appended to a manual label). It shares the main backup's `createdMs` and is named `<main folder>-private` (or `<stamp>-<reason>-private` when the main one was skipped as identical); `list` sorts by `createdMs`, then by that shared name, main before private, so it never lists above its main backup. Retention counts a main backup and its `-private` partner as **one** unit against the 10 (their sizes add up against 64 MiB). If the private write fails while the main one stands, `before` returns `Created(id, warning)` (safe to continue; the warning goes to the import message, the restore result and the `SaveBackups.onWarning` log) and pruning still runs. Each kind is deduped against its own newest backup.

`BackupsApi.keep(game, files, reason, label)` stores files that did not come from the game's location (used by Next to my games for a ROM-folder copy changed outside slot.); automatic, pruned like the others.

Store location: when an all-systems save folder is set (not "with the ROMs") and slot. holds a write grant on it, `<save folder>/_backups/`; otherwise `filesDir/SaveBackups/` (private; lost on uninstall without keep-data). The Save Backups screen says which. The Settings backups the app already writes to `backups/` do not collide.

Restore (`SaveRestore`): fetch the candidate first (taking a backup may prune the one being restored), verify sha256 against the listing, `BackupsApi.before(game, RESTORE)` (failure aborts, nothing changed), write files (srm first), adopt marker, `restoreDone`. A marker failure is returned as a warning. Blocked while a game runs.

### 3.5 Mirror and SaveIndex
Mirror: `filesDir/SaveMirror/<Core>/<stem>.<ext>`, latest save per game. Updated by `MirrorEvents`: on game exit from the private working copy (authoritative bytes); after restore and import from the files just written. Unchanged content (per `SaveIndex.mirrorSha`) is not rewritten; empty or over-2 MiB files are never mirrored, so a broken save cannot replace a good one. The mirror never deletes. `SaveIndex` (`filesDir/SaveIndex/index.tsv`): header + `core, stem, ext, mirrorSha, mirroredAt, cloudBaseSha, cloudEtag, cloudSyncedAt`, atomic rewrite via temp file and rename, a bad line is skipped at load. The cloud columns are unused in F; G (`docs/cloud-saves.md`) fills `cloudBaseSha`/`cloudEtag`/`cloudSyncedAt` as the three-way base.

Game exit signal: the eject path in `runtime.rs` adds `"exited": true` to the save-flush JSON (pause-menu saves do not); `MainActivity.drainPendingSaveFlush` calls `saveUi.onGameExited` after `exportAfterSave`, which fires `SaveEvents.gameExited` (mirror, optional exit snapshot).

### 3.6 Restore-on-launch decision
`loadGameFromSaf` calls `saveUi.restoreOnLaunch(...)` on the game loader before the normal import, inside try/catch (it never blocks a launch). `LaunchRestore.decide`: if a folder save (non-empty) or the private working copy exists, proceed. Otherwise the first `SaveSource` with a candidate wins, in precedence **mirror, then backup** (then the cloud, see `docs/cloud-saves.md`): offer it. The dialog blocks the loader up to 120 s; no answer or START WITHOUT proceeds unrestored. USE IT runs `SaveRestore` (including the "restore" backup, which is a no-op here as there is no save) and toasts. Precedence is local, mirror, backup, cloud (the cloud is the last source, within Launch Check Wait). Since 3.1.0-test13 a game that was synced before is offered the cloud copy first, in MANUAL too ([turnkey-sync.md](turnkey-sync.md)). A consequence worth knowing: on one install with intact private data, a wiped games folder is repaired by the normal export-after-save path without any offer; the offer appears when the private working copy is gone too (fresh install, changed stem, new device). Shared GBA (Share Core Saves) is not special-cased in the decision (see gaps).

### 3.7 Adopt marker contract (`RetroArchStorage.kt`)
Restore and Import call `RetroArchStorage.adoptMarker(files, romUri, core)` = `filesDir/Saves/<sha256(romUri)>.<coreLower>.adopt-folder.once` (`romIdentity` is now a pure function of the URI). In `importBeforeLaunch`, when the marker exists: `adoptAction` turns `KEEP_SLOT_SAVE` into `ASK`, `adoptChoice` answers `ASK` as `USE_FOLDER`, and the "changed outside" stateOutside signal is ignored for that launch, so the resume point is set aside (new state generation) instead of the user being asked. `chooseGbaSource(..., adoptOwn)` makes the shared-GBA path take this core's own folder save. With no save folder (`PRIVATE_ONLY`) the restore writes the private copy directly and `markStateStale` is set when a resume point exists. The marker is deleted after the launch consumed it, with a log line.

Marker content (`adoptMarkerContent(folderSrm, extras)`), UTF-8, at most 256 bytes: line 1 is the SHA-256 hex of the `.srm` now in the folder, or `none` (an import of extras only); the launch adopts only while the folder still has that file (`adoptMarkerMatches`, line 1 only). Line 2, present only when extras were written: `exts=nv,mcr` (lower case, sorted, `srm` never listed). `AdoptMarker.mark(game, location, written)` gets exactly the keys that went in, so a part-failed import marks only what it wrote and a restore of a `.srm`-only backup lists no extras. At launch `adoptMarkerExtras` decides per extra file: only a listed extension replaces slot.'s private copy (kept in `FolderBackups/` first); an unlisted one is brought in only when there is no private copy. Parsing is tolerant: CRLF, spaces, unknown lines and bad entries are ignored; a one-line marker of an earlier build adopts no extras.

### 3.8 Next to my games (`SiblingSavesFolder`)
Library > Save Folder > NEXT TO MY GAMES (`SaveUi.startSiblingFlow`, opened from the Save Folder dialog, only for the saves folder, not states). Proposes one sibling folder per volume: `<parent of the ROM root>/saves`, or `_saves` when the ROM root itself is called `saves`; the volume holding most games is offered first; a ROM root at a volume root, or an unreadable id, is refused with a message. The player picks the parent in the folder picker (one extra tap, USE THIS FOLDER), slot. creates or reuses the folder, sets the save-folder preference to it, then copies `<system>/<Core>/<file>` (and `<Core>/` directly under a ROM root) to `saves/<Core>/<file>`. Per file: new = copy; same sha256 = leave; different in the destination = back up that game (`IMPORT`), then replace; different but newer in the destination, no library game, duplicate name or unreadable = left alone. Never deletes, never the default.

Sources: slot.'s private working copies (`filesDir/Saves/<Core>/`, `privateSources`, save names only) are planned first, then the ROM trees. A ROM-folder file identical to slot.'s copy is SAME. A different one is compared with the sync record (`RetroArchStorage.lastSynced(filesDir, <game's current save root>, core, file)`, passed in as `SyncRecords`; the setting still points at the old location while planning): still what slot. last synced = `SLOT_COPY_WINS` (slot.'s copy is newer, the ROM-folder file is left alone); changed since, or no record = `CHANGED_OUTSIDE`, a conflict where both are kept: apply copies it create-only into the new folder when nothing is there (slot.'s copy failed to land), otherwise keeps it with `BackupsApi.keep` (label `from your games folder, changed outside slot.`); with no library game it is only left in place. The ROM-folder file is only ever read. The report and the plan dialog count each case.

### 3.9 SAF store quirks (`SafSaveStore`)
Roots are a tree URI or a document URI inside a tree. On `ExternalStorageProvider` (internal volume `primary:` and SD `XXXX-XXXX:`) document ids are path-like, so files are addressed directly (`primary:Saves/mGBA/Game.srm`) instead of listing a big folder; other providers are listed. Every create is preceded by an exists-check and the returned name is verified (SAF renames to `name (1)`; a renamed leftover created by that call is removed). Writes use mode `wt` and are read back; SAF has no atomic rename, so a failed write can leave a short file (hence "back up first"). mtime comes from `COLUMN_LAST_MODIFIED` (0 if absent), `setMtime` returns false. Persisted write grants are cached 5 s. Local `FileSaveStore` writes temp file + rename.

### 3.10 UI and Rust wiring
Library rows `LIBRARY_ROWS = [6, 24, 7, 8, 79, 9, 150, 170, 171]`; `MENU_TEXT` 170 "Export Saves", 171 "Import Saves", 172 "Save Backups". UI actions 55 export, 56 import, 58 Save Backups (payload from `nativePollSaveMenu()`: `{uri, platform, core, file, playing}`). Shelf: the CorePicker (Select menu) Y; pause menu row `SaveBackups` in solo pause lists. Activity results 4760-4762 only are routed to `SaveUi`. Reset to Fresh Install: EXPORT SAVES FIRST (then asks the reset question again); the reset itself runs `backUpAllBeforeReset` (reason `reset`, 30 s budget) on the loader first. `android:hasFragileUserData="true"` on `<application>` (uninstall offers to keep data; fallback `adb uninstall -k`). No new dependencies: `java.util.zip`, `DocumentsContract`, `org.json`.

### 3.11 RetroArch interop of `saves/<Core>/`
The folder uses RetroArch's sort-saves-by-core layout and the same extensions, so pointing RetroArch's `savefile_directory` at it (with that sort option on) shares saves in both directions. slot. core names are folder names (`mGBA`, `Gambatte`...). Reservations: `_backups/` is slot.'s; RetroArch ignores it. The `(1)` and `.sync-conflict` files a sync tool may create are never treated as saves. Loose `.srm` files beside ROMs are import and export sources, not a place slot. writes to (except when the player chose "with the ROMs", where saves go to `<system folder>/<Core>/`).

### 3.12 Limits and known gaps
- No "include backups" option in Export (the plan had one; not built). Export covers current saves only.
- `.m3u` multi-disc sets use the ROM (playlist) stem; discs are not separate games.
- Shared GBA saves (mGBA and gpSP with Share Core Saves) are not special-cased by restore-on-launch, mirror, backups or export: they follow the game's own core folder; only the adopt marker knows about the shared path at launch.
- Loose-folder scanning works only where document ids are paths (internal storage and SD card); other providers get only the core folders.
- `SaveNames.tsv` is keyed by ROM URI, so it is information in the zip; import matches by stem (and the SaveNames-suffix mapping), not by URI.
- Copies of one ROM in several folders are one game with one save (3.3.0): `LibraryIndex.games` has one of them, `copies` all. An import matches that game.
- A folder reachable through two chosen ROM trees (All Systems plus a system's own) is scanned once per tree; a loose save there can be counted as "in another folder" by the tree whose games do not include it.
- The sync record is per core and file name and remembers one tree; a ROM-folder copy whose game's save root changed since the last sync has no matching record and is kept as a changed-outside copy (safe, maybe one extra backup).
- Archive states are never imported; a zip made with states still imports saves.
- A provider without mtimes classifies every differing save as different (the default policy then keeps it; use Overwrite all deliberately).
- SAF writes are not atomic; a crash mid-write can leave a short file (automatic backups are the guard).
- No cloud sync in F. Seams (`SaveIndex` cloud columns, `SaveSource`, `SaveEvents`) are prepared.
- Not verified on device; Kotlin uncompiled locally.

---

## 4. Device test checklist (Andrew)

Do these on the handheld with a few games that have real saves (one GBA, one with a core-specific extra if you have it).

1. **Export, wipe, Import.**
   - Library > Saves > Export Saves. Leave INCLUDE STATES off. Pick a place outside your games and saves folders. Expect a toast "Exported N saves." and a `slot-saves-YYYYMMDD-HHMM.zip`.
   - Move one game's `.srm` out of the saves folder (or wipe the saves folder). In slot. start a game: depending on private data it may still have its save; that is expected (see 3.6).
   - Library > Saves > Import Saves, pick the zip. Check the plan line looks right; choose OVERWRITE OLDER ONLY. Start the game: the save should be there, with no "folder save changed" question.
   - Try importing during a running game: expect "Save and Eject first, then import saves."
2. **Backup now and Restore with a resume state.**
   - Play a game, save in game, make a resume point (eject with the slot button). On the shelf press Select, then Y: Save Backups. BACK UP NOW. Open BACKUPS, confirm one entry.
   - Play more, save, eject. Then Restore the earlier backup from the shelf. Confirm the dialog; start the game: it should load the *restored* progress (the old resume point is set aside), without asking about the folder save.
   - Open Save Backups from the pause menu in a game: BACK UP NOW works ("as last saved"), RESTORE says to eject first. Rename and delete a backup.
3. **Restore on launch.** Eject a game once so the mirror has it. Then make the game have no save anywhere local: delete its `.srm` from the saves folder and clear slot.'s app data while keeping the mirror is not possible, so the practical way is Reset to Fresh Install (or uninstall with keep-data, test 5) and then deleting the game's `.srm` from the saves folder. Start the game: expect "NO SAVE FOUND ... Use the copy from ..."; USE IT restores, START WITHOUT starts new. Also let it sit two minutes once to see it start without restoring.
4. **Next to my games picker tap.** Library > Saves > Save Folder > NEXT TO MY GAMES. Expect the explanation of the extra tap; in Android's picker pick the folder next to your ROM folder and tap USE THIS FOLDER. Expect a plan ("USE IT AND COPY"), then a count toast. Check `saves/<Core>/` has your saves, and the old ones are still where they were.
5. **Uninstall keep-data.** Uninstall slot. from system settings or the launcher: Android should offer to keep app data. Keep it, reinstall, and check that the mirror still lets a game restore (test 3). Fallback: `adb uninstall -k fyi.slot.konkr` (check the package id in the manifest).
6. **Reset export-first.** Settings > Reset to Fresh Install: first button EXPORT SAVES FIRST (default). Export, then the reset question comes back. Cancel once to see nothing changed; once, accept and after the reset confirm each game's save has a `reset` backup (Save Backups list, or `_backups/` in the saves folder / `SaveBackups` privately).
7. **Retention spot check (optional).** Turn BACK UP ON EXIT on, play and eject a game 12 times with a changed save; the list should show 10 automatic ones plus any manual ones.

Report what failed with the toast text and, where available, the debug log lines tagged `SlotSaves`.

---

## 5. Dated copies at eject, and newer Neo Geo / Neo Geo Pocket saves (3.3.0)

Not tried on a device.

### Plain language

**A save that changes in your save folder while you play is kept.** When you eject, slot. writes its save to the
folder. If the file there is no longer what slot. last saw (a sync tool or another emulator changed it, or slot.
couldn't read it at launch), it is first kept next to it with the date in its name, for example
`Game.srm.folder-20261223-141500`. There is no question at eject.

**Neo Geo and Neo Geo Pocket saves from elsewhere are no longer written over.** These games save in other files
(`.nv`, `.mcr`, `.flash`, `.ngf`). If only the folder's file is newer and there is nothing to resume, it is used. If
you would resume where you left off, or both changed, slot. asks: use the folder's save, or resume. The one you do not
pick is kept. After the update it asks once for a game whose two files already differ.

The dated copies are not cleaned up by slot.

### For software engineers

This is optimistic concurrency. slot. records a hash of each file as it last saw it in the folder. At launch that
gives a three-way comparison (last seen, folder, slot.'s own copy), which tells which side changed without trusting
file dates (sync tools rewrite them). At eject the same hash acts as a precondition check: if the file changed
underneath, the old bytes are preserved before the write.

The cause of the Neo Geo bug: the main `.srm` had such a record, the extra save files did not. They were read only
when slot. had no private copy, and written back at every eject.

A save state contains the save memory it was made with, so taking the folder's file also sets the resume state aside;
loading it would put the old save back.

### Deep technical

All in `RetroArchStorage.kt`; no native change and no new file format.

| Folder's file | slot.'s own | Result |
|---|---|---|
| as last seen, missing, empty, or a cut-off start of slot.'s own | any | slot.'s own, written at eject |
| changed | as last seen, nothing to resume | folder's is used; own goes to `FolderBackups` |
| changed, with its own newer auto-state | as last seen | both of the folder's are used; own goes to `FolderBackups` |
| changed | as last seen, slot. has a state to resume | ask |
| changed | changed too | ask |
| different, never seen in this folder | any | ask |

- `extraUse(folder, own, last, resumes)` decides; `importBeforeLaunch` plans the extras before applying anything and
  throws `FolderSaveChanged` for the existing question. One answer covers all files of the game.
- `writeSaf` calls `changedSaveBackup(name, old, new, last)`: `<file>.folder-<yyyyMMdd-HHmmss>` for `.srm`, `.nv`,
  `.mcr`, `.flash`, `.ngf` when the old bytes are not the last print. Not for an empty file or the cut-off start of
  the new one. Otherwise the usual `.before-slot`, once.
- Prints: `FolderSync/<Core>/<stem>.<ext>.seen`, per core and save name.
- Restore, Import and cloud downloads still go in without a question (adopt marker).
- A failed write while applying the choice counts as "save folder unreadable": the game starts with slot.'s own files
  and nothing is exported.

**Not covered:** `.rtc` clock files and auto-states. **Dead end avoided:** taking the folder's file for an unknown
difference (as `.srm` does) could bring back an older save left by a copy that failed before the update, so extras ask.

Tests: `FolderSaveChangeTest`. Device checks: [round-b-spec/PLAYTEST.txt](round-b-spec/PLAYTEST.txt).

