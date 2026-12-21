# SV: save-sync findings 2a and 2b

Item 5 is not part of this change (awaiting the owner).

## Plain language

- A power cut or crash is now much less likely to leave slot.'s notes about your saves empty. Those notes are how it knows what has already synced.
- Import Saves with "Overwrite older only" (still the default) no longer trusts a date on its own. It replaces a save only when the file's copy is at least 2 minutes newer and does not look blank, much smaller or a different size. Anything doubtful is kept, and the dialog names it with both sizes and dates. "Overwrite all" still replaces it, after backing up the current save.

## Engineer level

- **2a.** Bookkeeping files (the save index with the three-way sync base, cloud marks, state journal, ROM identity cache, clean-up journal, autosave backup descriptions and aliases) were written to a temp file and renamed without `fsync`. A filesystem may persist the rename before the data, leaving an empty file. They now share `saves/AtomicText`: write, fsync the file, atomic rename, best-effort fsync of the folder. A failed write leaves the old file. Loading an empty index, marks or state journal logs a warning and behaves as before. Trade-off: one or two extra fsyncs per bookkeeping change.
- **2b.** A modification time comes from whichever device or copy tool touched the file, and SAF providers may report none. Import now needs two known times, a 2 minute margin and the same content checks cloud sync uses before it overwrites automatically. The new class "different" fails closed. Trade-off: games whose save size legitimately changes (some emulator switches) now need "Overwrite all".

## Deep technical

- `AtomicText.write(file, text|bytes, tmp)`: `FileOutputStream` + `fd.sync()`, `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)` with a non-atomic fallback on `AtomicMoveNotSupportedException`, then `FileChannel.force` on the directory. `RomAtomicFile` delegates to it. `AutosaveBackups` passes its own `.…part` temp names so `reclaim` still recognises leftovers. The non-atomic rewrite fallback in `RomIdentityCache` and the clean-up journal is gone. `AtomicText.warn` is pointed at `SlotLog` by `AndroidSaves`.
- `ImportPlanner.classify`: equal SHA-256 is SAME; both mtimes > 0 and destination - entry >= 120000 ms is OLDER; NEWER needs entry - destination >= 120000 ms and `contentProblem` empty; otherwise DIFFERENT, with `PlanItem.note` one of: date unknown, dates too close, too large to back up, file looks blank, file is much smaller, size differs.
- Guards: `BlankGuard.blanks` (>= 98 % one byte value), `ShrinkGuard.shrinks` (under 50 % of a save of at least 1 KiB, or tiny), `SizeGuard.changes` (`.srm` only).
- `SaveArchiveReader.inspect` now reads each save entry (capped at 2 MiB) into memory to fill `ArchiveContents.blank`; states are still streamed.
- Apply is unchanged: every write still goes through `SaveImporter.importGame`, which takes the "import" backup first and skips the game if that fails.
- Re-check at apply: `PlanItem.destSha` holds the destination's SHA-256 ("" when there was none). `SaveImporter.importGame` reads every destination it is about to write again (`existingSave(..., strict = true)`) before the backup. A file that appeared, vanished, has another hash or cannot be read skips the whole game as `SKIPPED_CHANGED`: no backup, no write, no marker. The import message counts these games and the Debug Log names them.
- Known limits: a change between the re-check and the write is not seen (the backup still runs in between); files of a game that the policy does not write are not re-checked; a destination too large to read (over 2 MiB) cannot be backed up, so it is never written, even under "Overwrite all"; the plan names it with that reason.
- An `.rtc` is not written beside an `.srm` that the plan keeps (OLDER or DIFFERENT): it becomes DIFFERENT, "the clock of a save that is kept".
- Verification: pure-JVM tests with kotlinc 2.0.21 (org.json replaced by a local stub). `AndroidSaves.kt` and `SaveUi.kt` compile only in CI.
