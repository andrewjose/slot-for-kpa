# 40. The Android app

New Kotlin lives in `fyi.slot.konkr.roms` (pure, JVM-testable) and `fyi.slot.konkr.roms.android` (Android glue), mirroring `saves.cloud` / `saves.cloud.android`. It reuses the Cloud Saves account (`CloudPrefs`: server address, user, password, device name) and `MiniHttp` / `WebDavApi`; ROM Sync has no account of its own. No new dependencies (D14). Kotlin is compiled only by CI.

## 1. Menu rows and UI actions (Rust)
`crates/slot-android/src/runtime.rs`:
- `MENU_TEXT` grows from 175 to 178 entries: `"ROM Sync"` (175, Library), `"Server Library"` (176, Library), `"Clean Up ROMs"` (177, Library).
- `LIBRARY_ROWS` becomes `[6, 24, 7, 8, 79, 9, 150, 170, 171, 173, 174, 175, 176, 177]` (14 rows); the row -> action match gains `11 => ROM_SYNC_ACTION` (61), `12 => SERVER_LIBRARY_ACTION` (62), `13 => CLEAN_UP_ROMS_ACTION` (63).
- `MainActivity`'s action switch gains `61 -> romUi.showSettings()`, `62 -> romUi.showServerLibrary()`, `63 -> romUi.showCleanUp()`, each in the same `try { } catch` shape as 57-60.
- Rust tests: the existing menu tests that count `MENU_TEXT` and `LIBRARY_ROWS` are updated; a new test checks rows 175-177 map to 61-63.

## 2. `RomUi` (wiring)
`roms/android/RomUi.kt`, created in `MainActivity` next to `cloudUi`, with the same constructor shape (`activity`, `gameLoader`, `uiHandler`, `isPlaying`, `cloudUi.prefs`). It owns:
- `RomSyncPrefs` (own SharedPreferences file `slot-roms`, excluded from `SettingsBackup` like `slot-cloud`): per-system mode, device ignore rules text, Wi-Fi-only, charging-only, first-push answers per system.
- The state folder `files/rom-sync/`: `index.json` (local sync index, `30-operations.md` 5), `removed-here.json` (30, 8.1), `local-only.json` (30, 7.3), `queue.json` (section 6.3), `server-index.json` (last fetched `index.json` with its ETag, for offline browsing and conditional GETs).
- Hooks, all logged and swallowed on failure like `CloudUi`:
  - app start -> `RomSyncJobs.schedule()` and a quick request check (section 7);
  - after a library scan -> nothing heavy (local index entries are refreshed lazily);
  - game launch -> pause transfers (`isPlaying()`), game exit -> resume.

Not configured (no Cloud Saves server): every ROM page shows "Set up Cloud Saves first; ROM Sync uses the same server." with a button that opens the Cloud Saves page (action 57).

## 2a. Status icon
`SlotStatusIndicators` gains a `roms` `StatusGlyph` beside `cloud`, fed by a `RomStatusHub` (same pattern as `CloudStatusHub`, written by the transfer thread): hidden when idle, a down arrow with a filling bar while downloading, an up arrow while uploading, a pause bar when paused (by Andrew, for a game, or waiting for Wi-Fi or charging), a cross after a failure until the Transfers page is opened. It follows the same dark-ink rule as the other glyphs. New glyph drawings go in `StatusGlyph` (no new image assets).

## 3. Settings > Library > ROM Sync (action 61)
A `SlotModalDialog` page, like Cloud Saves:
1. **Status line**: "Idle. Last check 5 min ago." / "Downloading Fear Effect (Disc 2), 312 of 584 MiB" / "Waiting for Wi-Fi" / "Paused while you play". A **Pause** / **Resume** button and **Check Now** (runs an automatic pass now, ignoring Wi-Fi-only and charging-only once).
2. **Systems**: one card per slot system that has a local ROM folder or exists on the server, showing `PSX: On demand · 212 on server · 180 here · 3 new here`. Tapping cycles **Auto-sync -> On demand -> Off**. Default for a new device: On demand (D3). Unknown server folders are listed greyed ("slot has no shelf for this folder").
   - *Auto-sync*: automatic passes download MISSING, apply updates, and push NEW_HERE (30 section 2.2). A game that differs here is listed under **Needs You** (3.3.0; a row above the systems, only when there are any).
   - *On demand*: nothing downloads until asked (Server Library, requests); NEW_HERE files are still pushed by automatic passes (D4).
   - *Off*: the system is skipped by automatic passes and by queued `missing`/`sync`; a direct Get still works.
3. **Ignore Rules**: opens a text editor dialog for the device rules (one rule per line, `20-ignore.md` syntax), a **Test a Path** line (type a path, see "Ignored by server rule 3: `*.sav`" or "Not ignored"), and below it the server's `.slotignore` (read-only) and the built-in list (read-only). Device rules apply on top of the server rules (A4); the server list itself is edited on the PC only (`10-server.md` 2). Invalid lines are shown with their reason and kept (they match nothing).
4. **Wi-Fi Only** ON/OFF (default ON) and **Only While Charging** ON/OFF (default OFF) (D10). They gate automatic passes and queued requests, not a transfer Andrew started from the Server Library (which asks "You're on mobile data; download anyway?" when Wi-Fi-only is on and the network is metered).
5. **Removed on This Device**: count, opens the list (path, size, when) with **Forget** per row (30, 8.1).
6. **Kept on This Device Only**: count, opens the list with **Allow Upload** per row (30, 7.3).
7. **Transfers**: opens the queue (section 6.4).

## 4. Server Library (action 62)
A full-screen `ServerLibraryActivity` (manual D-pad selection like `AppsActivity`, because list focus swallows the KONKR pad; B/Back closes; touch works).
### 4.1 Data
- Opens with the cached `server-index.json` immediately, then refreshes with `GET /roms/index.json?units=1` (If-None-Match). Offline: shows the cache with "Offline, list from <time>".
- Local presence per unit from the local index plus a quick scan of the system's local roots (names and sizes; hashes only when sizes match and the hash is not cached). Shown markers (one short tag per row, right-aligned):
  - `ON DEVICE` (all files SAME or SAME_UNVERIFIED), `PARTIAL` (some missing), `UPDATE` (UPDATED_ON_SERVER), `CONFLICT`, `REMOVED HERE`, `HIDDEN` (ignored, shown only with "Show hidden" on; the row's detail line names the rule), `INCOMPLETE` (server unit missing members).
### 4.2 Layout
- Left column: systems (server folders) with counts; top entry **All**. Right column: units of the selected system, sorted by title (articles moved), each row `Title · 584 MiB · 2 discs` plus its marker.
- **Search** (Y button, or the search field at the top): matches with `30-operations.md` section 3 against the loaded index; results across all systems unless a system is selected. Typing updates the list live (local, no network).
- **Select** (A on a row toggles; X selects all shown). The footer always shows `3 selected · 1.7 GiB · 22.4 GiB free on this device`, with free space read from the target folders' volume.
- Footer buttons: **Get** (selected units), **Fetch Missing** (this system, 30 section 9), **Sync This System** (this system), **Show Hidden** ON/OFF, **Refresh**.
- Each opens the plan as a confirmation (the 30 section 2.4 lines and totals). Get of a single unit with nothing unusual (no conflict, enough space) starts at once without a confirmation; everything else confirms. Not enough space: the confirmation names it and **Get** is disabled; Andrew can deselect.
- A system in Off mode: Get works (explicit); Fetch Missing and Sync This System are disabled with "ROM Sync is off for PSX on this device. Turn it on in Settings > Library > ROM Sync."
### 4.3 Progress
While transfers run, the screen shows a progress strip at the bottom: current file, bytes, speed, files left; **Pause**, **Resume**, **Cancel** (cancel current file: its part file is kept for 7 days so a later Get resumes; cancel all: clears the queue). The same controls are on the notification (section 6.2) and the Transfers page.

## 5. Library > Clean Up ROMs (action 63)
A `SlotModalDialog` page with the **No Longer on the Server** list (30, 8.2): units grouped by system, each with size and the date it was last synced, a checkbox, and **Remove Selected** (asks once: "Remove 4 games (6.2 GiB) from this device? The server no longer has them.") and **Keep All**. Removing deletes the local files (SAF `DocumentsContract.deleteDocument` or `File.delete`) and their index entries, then triggers a library rescan. An empty list says "Everything on this device that came from the server is still on the server." The list is built from the last complete server listing; if the last listing is older than 24 h it refreshes first, and with no server reachable it says so and shows nothing to remove (never remove on stale data).

## 6. Transfers
### 6.1 Scheduling (`RomSyncJobs`)
- `JobScheduler` job id `0x534c5254` (`"SLRT"`), periodic every 6 h with 1 h flex, required network `NETWORK_TYPE_UNMETERED` when Wi-Fi-only else `NETWORK_TYPE_ANY`, `setRequiresCharging` when charging-only. Not persisted across reboots (no `RECEIVE_BOOT_COMPLETED`); re-scheduled at every app start.
- The job (`RomSyncJobService`) runs an **automatic pass**: fetch the server index, check requests (section 7), plan every non-off system, enqueue its downloads/uploads, then hands the queue to the service (6.2) and finishes its job immediately (`jobFinished(false)`).
- Also triggered by: app start (requests only, plus a pass if the last pass is older than the period), Check Now, and any Get / Fetch Missing / Sync from the Server Library.
### 6.2 Service (`RomTransferService`)
- A plain foreground `Service` (targetSdk 32: no foreground-service type needed; add `android.permission.FOREGROUND_SERVICE` to the manifest, a normal permission) with a low-importance notification channel `rom_sync`: "Downloading 3 of 12 · Fear Effect (Disc 2) · 54%", actions Pause / Cancel.
- Holds a `WifiManager.WifiLock` (high-perf) and a partial `WakeLock` (both already-granted permissions: `WAKE_LOCK`, `ACCESS_NETWORK_STATE`; Wi-Fi lock needs `ACCESS_WIFI_STATE`, a normal permission to add) only while a transfer is running; releases them when paused or idle. Stops itself when the queue is empty.
- One worker thread ("slot-rom-sync", `MIN_PRIORITY`); network and file I/O on it; never on the game loader. It checks `isPlaying()` (exposed through a static flag `RomTransferGate`, set by `MainActivity` on launch/exit) between chunks of 1 MiB and pauses ("Paused while you play").
- Survives backgrounding (foreground service). If Android kills it anyway, the queue and part files remain; the next app start or job resumes.
### 6.3 Queue (`files/rom-sync/queue.json`)
```json
{"version": 1, "items": [
 {"id": "q-20261218-171000-1", "op": "get|update|conflict|push", "path": "psx/Fear Effect (USA) (Disc 2).chd",
  "unit": "1f3a9c2b44d0", "size": 612345678, "etag": "\"samp1-…\"", "hash": "samp1:…",
  "target": "content://…", "upload_id": null, "offset": 0, "request_id": null,
  "state": "queued|running|paused|failed|done", "error": null, "added": "2026-12-18T17:10:00Z"}]}
```
- Written atomically after every state change and every 16 MiB of progress (resume points). A restart resumes `running` items from their part file's real size (part size wins over `offset`).
- Duplicate adds (same path and op) are merged. `done` items are trimmed to the last 50, `failed` to the last 50.
### 6.4 Transfers page
List of queue items with state and progress; per item **Pause** / **Resume** / **Cancel** / **Retry** (failed); **Clear Finished**. Errors are short sentences ("Not enough space on the SD card", "Server copy changed while downloading; starting over", "Sign-in failed. Check Settings > Library > Cloud Saves").
### 6.5 Writing files (`LocalSink`)
Two backends behind one interface (`openAppend(partName)`, `size(partName)`, `finish(partName, finalName, replace)`, `delete(name)`, `freeBytes()`):
- **File** when the target folder is a real path and `MANAGE_EXTERNAL_STORAGE` is granted (the app already requests it): `FileOutputStream(append = true)`, `renameTo`, `StatFs` for free space.
- **SAF** otherwise: create the hidden part document in the target folder (`DocumentsContract.createDocument`), open with mode `"wa"` to append, `DocumentsContract.renameDocument` to finish (replace = rename old to `.slot-old` first, as 30 section 10), free space from `StatFs` on the resolved volume path when known, else from `StorageManager.getAllocatableBytes` of the volume UUID, else unknown (the plan then shows "free space unknown" and asks).
- Folders that do not exist yet (new system folder, subfolders in the server path) are created on demand.
- After a batch finishes, `RomLibrary` gets a rescan of the touched systems (the existing scan entry point, not a full rescan).
### 6.6 Reading files (uploads, hashing)
SAF `openInputStream` or `FileInputStream`; `samp1` needs random access: `ParcelFileDescriptor` + `FileChannel.position` for SAF, `RandomAccessFile` for File.

## 7. Requests from other machines
- Checked at app start, at every automatic pass, when the Server Library opens, and every 30 s while the ROM Sync page or Server Library is open: `GET /slot-roms/_requests/<device>.json` with If-None-Match.
- `get` requests: matched (30 section 3) and enqueued without asking (D9), even in on-demand mode. Wi-Fi-only and charging-only still gate them: the request waits and its state says `waiting` ("waiting for Wi-Fi"). Ambiguous or not found: the request is marked failed with the candidates in its summary.
- `missing` / `sync` requests: run without asking when posted with `yes: true`; otherwise the next time slot is in front the app shows the plan as a confirmation ("Andrew's PC asked: fetch missing PSX games (14, 7.9 GiB)"), and the request stays until answered (Do It / Dismiss).
- When a request's work is done (or failed or dismissed), the device removes it from its queue file with the conditional PUT (`10-server.md` 8) and records the outcome in `roms-status.json` (`requests`).
- `<device>` is `CloudPrefs.deviceName` sanitised as 30 section 6.

## 8. Device rules and the server list
Device rules stay on the device; there is no client write to `.slotignore` (`10-server.md` 2). To make a device rule apply everywhere, Andrew copies it into `slot-roms/.slotignore` on the PC (the ROM Sync page shows the server file's path, and `slot-roms ignore test` on the PC checks it). See `70-open-choices.md` for an "add to server" button as an option.

## 9. `_devices/<device>/roms-status.json`
Written as `10-server.md` 9 says (unconditional PUT at every state change and at most every 10 s while transferring):
```json
{"version": 1, "device": "odin3", "updated": "2026-12-18T17:12:04Z", "app_version": "3.0.22",
 "state": "running", "reason": null,
 "current": {"path": "psx/Fear Effect (USA) (Disc 2).chd", "op": "get", "bytes_done": 327155712, "bytes_total": 612345678, "request_id": "r-7f2c"},
 "queued": [{"path": "…", "op": "get", "size": 0}],
 "done":   [{"path": "…", "op": "get", "size": 0, "at": "…"}],
 "failed": [{"path": "…", "op": "push", "error": "…", "at": "…"}],
 "requests": [{"id": "r-7f2c", "state": "queued|running|done|failed|waiting", "summary": "get Fear Effect: 2 files"}],
 "free_bytes": 24055279616,
 "systems": {"PSX": {"mode": "on-demand", "on_server": 212, "here": 180, "new_here": 3, "removed_here": 1}}}
```
- `state`: `running`, `idle`, `paused` (by Andrew), `playing` (paused for a game), `waiting-wifi`, `waiting-charge`, `offline`, `waiting-server` (409 busy, a retry is coming; test4), `error` (with `reason`, e.g. "sign-in failed").
- `queued` lists at most 100 items; `done` and `failed` the last 50.

## 10. Tests (JVM, no Android)
Listed per WP in `60-work-packages.md`: `IgnoreRulesTest`, `RomHashTest`, `RomNamesTest`, `RomUnitsTest` (all vector-driven), `RomSyncPlanTest`, `RomSyncStateTest` (index/removed-here/local-only/queue round trips and corrupt-file recovery), `RomQueueTest`, `RomRequestsTest`, `RomStatusTest`, `WebDavRangeTest` and `WebDavUploadTest` (against `MiniHttp` fakes), `LocalSinkTest` (File backend on a temp dir).
