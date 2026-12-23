# A moved ROM keeps its save name (round B, section A)

> **Superseded** by `NAMES.md` (2026-12-23). This code is gone; kept for the reasoning. Its changelog line is not to be used.

## Changelog lines
- A ROM you move to another folder, or reach through another ROM folder, keeps its save name instead of getting a "Name [1a2b3c4d]" save.

## Plain
If you tidy your ROM folders, slot now recognises that the game is the same one and keeps using its saves. It does this only when it is sure the old file is gone. A renamed file counts as a different game, as before. Saves already named "Name [...]" stay as they are; Library > Saves > Clean Up Save Names is still the way to fix those. No save is copied or deleted. The game's Polaroids and the place it resumes from come along.

## Engineer
Save files are named by the ROM's file name, and a small table (`Saves/SaveNames.tsv`: family, ROM address, name, save name) records who holds which name so that two same-named ROMs do not share one. The "ROM address" is Android's document URI, which changes when the file moves. The moved file looked like a second ROM with the same name.

After a complete library scan, the row of the vanished address is re-pointed at the new one. It is a primary-key update: the save name does not change, so save files, sync state and backups (all keyed by core and save name) need nothing.

Slot also keeps private files per ROM address (a hash of it): Polaroids, its own resume states, and guards such as "the resume state is older than the save". These are renamed to the new address in the same step. Without the guard, a game that was saved in-game and ejected without a state would, after the move, resume its older state and write that old save back.

The trade-off is caution over coverage: a wrong move would hand one game another game's save, a missed move only gives the old `[hash]` behaviour. So every doubt means no move.

## Deep technical
| Step | Where |
|---|---|
| Row plan (pure) | `save_names::moves`: the entry has no row for (uri, plain stem); exactly one library URI of its family has the stem (case-insensitive); exactly one row of (family, stem) has a URI outside the library. A family-less first-format row wanted by two families goes to neither. |
| Gates (pure) | `SaveNameMoves.accept`: see below |
| Facts | `AndroidSaveNameMoves.plan`: truncated scan, every root (persisted read grant and a queryable root document), `StorageVolume` state, `rom-identity.tsv` |
| Write | `save_names::retarget_all` under the registry lock, one `atomic_write` for the whole batch (it can run on the UI thread); refused if the new URI has a row, or a third row of the family holds the assigned name |
| Private files | `moved_files::Index::carry`, before the row is written: `Saves/<id>.*`, `Saves/{ManualLinks,ManualImports,ManualExports,SharedGBA}/<id>.*`, `FolderSync/*/<id>.*`, `States/<system>/<core>/<id>/`. Renames; `state-generation.active` is rewritten because it names the id. Older files under the new id go to `Saves/RetroArchBackups/moved-<nanos>/`. `Saves/<new id>.moved-from` marks a carry in progress, so one that was cut off is ended by the next scan. |
| Hook | `MainActivity.scanLibrary` plans on the scanner thread after every complete scan (quiet boot scan included). Unchanged library: applied there, before `libraryReady` starts the sync. Changed library: applied in `publishPendingLibraryIfIdle`, in the same UI message as `nativeSetLibrary`, so never while a game runs and before any launch of a new entry. |

Gates, in order: old URI not in the library; same SAF document through another tree: only to that entry; same file name (ignoring case; skipped for ids that do not end in a file name); old volume mounted; old document not openable in a still-chosen tree; if `rom-identity.tsv` has an identity for the old URI, the new ROM's must equal it (unreadable: wait for the next scan). With an id that has no file name, a cached identity is required.

The file-name gate is what keeps `Game.gba` and `Game.zip`, or `.gb` and `.gba`, apart.

A scan that fails throws before the hook, so nothing moves.

### Not handled
- A ROM launched at its new place before a scan could move its row (or moved before this fix and already launched): it has a `[hash]` row. Clean Up Save Names repairs it.
- Two or more gone rows for one stem, or two library ROMs with the stem: nothing moves.
- Renamed files, and disc sets whose set title changed.
- Saves kept with the ROMs (`<system folder>/<Core>/`): the name is kept, the files are not moved. If the ROM's system folder or ROM folder changed, they are where you left them unless you moved them too.
- A ROM folder removed from the library while its files stay: its ROMs count as gone. A same-named, same-file-name copy elsewhere takes the row, unless a cached identity differs.
- A row written by the first registry format has no family, so a game of another system with the same file name could take it (the file-name gate makes that need the same extension).
- A sync that was already running when the row moved can still write a guard (`adopt-folder`, `state-stale`) under the old id; it is then not seen.
- `SaveCloud/states/replacing` (a cloud state write that was cut off) keeps the old id. Per-game options and `last_gba_core` are per address too, as before.
- An SD card that was replaced by another one: the old card is "not mounted" for good, so nothing moves and its games get `[hash]` names, as in 3.2.0.

### Tests
Rust: `save_names` tests (`a_moved_rom_*`, `no_move_*`, `retarget_is_refused_and_changes_nothing`, `a_batch_*`), `moved_files` tests. Kotlin: `saves/SaveNameMovesTest.kt`. The Android facts and the hook in `MainActivity` are compile-checked by CI only; not run on a device.
