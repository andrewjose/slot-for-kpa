# RS: ROM Sync gaps (app side): 3a, 3b, 3d, 3e

## Plain-language overview
- **Unplugged ROM drive:** if the server suddenly lists almost none of a system's games, Clean Up ROMs now warns you first
  (BACK or SHOW ANYWAY) before it offers anything to remove.
- **Big games stuck as "kept":** some very large games that had no file date on record could never be treated as unchanged
  again. They now record the date the next time they are checked and found identical.
- **"Not now":** Check Now no longer repeats the upload question right away. It waits 24 hours, or until the new files
  change. Sync This System in the Server Library still asks every time.
- **Cancel:** Cancel now works while ROM Sync is waiting to retry after a network problem.

## Engineer level
- **3a.** Clean Up compares the server's file list with the app's record of synced files. An unmounted share can look like a
  valid, nearly empty list. The app now counts games per system and warns when a system has at least 20 synced games and
  more than half are missing. This is a second line of defence; the server-side check is a separate change.
- **3b.** Files over 64 MiB are identified by hashing sample blocks, so size and modification time must also match the
  record. A record with time 0 ("unknown") could never match. It now adopts the first observed time, only for the same
  size and the same sampled hash. Trade-off: an edit outside the samples made before that observation is not detected.
- **3d.** A snooze per system: an expiry time plus a fingerprint of the file list asked about. It filters what the
  automatic and Check Now passes report; the planner itself is unchanged, so explicit actions still ask.
- **3e.** The retry back-off (30 s, 2 min, 10 min) was one blocking sleep and the engine had no "current item" during it,
  so Cancel found nothing. The engine now publishes the waiting item and sleeps in 500 ms steps.

## Deep technical
- **3a.** `RomCleanUp.looksUnplugged(synced, gone)` = `synced >= 20 && gone * 2 > synced`. `load` groups all candidates
  (index entries with base and local) into units; a unit is gone when any file is in the `gone` set (ignored paths and
  files synced after the listing are not). Unreadable roots are skipped. Result: `Ready.suspect` (lower-case systems),
  shown by `RomCleanUpPage.warn` (title CHECK THE SERVER). An empty listing is still `Unavailable`, as before.
- **3b.** `romApplyHashNote`: `firstDate = cur.mtime <= 0 && n.size == cur.size` bypasses the keep-old-mtime rule. The note
  is produced by `Planner.lhash` when sizes are equal (the cached hash is skipped because 0 != the real mtime). A local
  file that reports mtime 0 is unchanged behaviour (stays kept; SPEC asks for this in `docs/rom-sync.md` D11, which is
  outside this package: merge it there). A server copy that already changed still plans as a conflict.
- **3d.** `RomPushSnooze(until, files)`, `files` = SHA-256 of the sorted paths joined by `\n`; prefs key
  `push_snooze_<system>` = `<until>:<hex>` in `slot-roms`. `holds` also requires `until - now <= 24 h` (clock set back).
  `RomSyncCore.pass` returns `prefs.dueAsks(...)`; NOT NOW is recorded in `RomSyncCore.answerFirstPush` (ROM Sync page)
  and in `ServerLibraryActivity.askFirstPush`. This also stops the old immediate re-ask when the ROM Sync page re-ran the
  pass after the last answer.
- **3e.** `RomTransferEngine.waitingId` is set before `currentId` clears. `waitOrCancel(id, ms)` ends on the engine's own
  cancel flag, `cancelRequested(id)`, the item leaving the queue (Cancel All, per-item cancel) or a stop (item stays
  QUEUED). A cancel ends the item FAILED "Cancelled", part file kept. `RomRuntime.cancelCurrent` only flags a waiting item,
  so it is not removed from the queue. New constructor parameter `waitStepMs` (default 500; older tests pass
  `Long.MAX_VALUE` to keep counting whole back-offs).

## Tests
`RomTest7Test` (new, 3a/3b/3d/3e). Not testable off-device: the warning dialog, the notification Cancel, and whether
Check Now and Sync This System list identical paths on a real card (the 3d fingerprint depends on the plan's paths).
