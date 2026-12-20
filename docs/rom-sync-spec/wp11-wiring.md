# WP-11 wiring notes (for WP-12 / WP-13)

Transfer side of ROM Sync. Pure (JVM-tested) code in `roms/`, thin Android glue in `roms/android/`.

## Pieces
| File | What |
|---|---|
| `roms/RomQueue.kt` | `RomQueue` (queue.json, atomic, merge duplicates, trim 50, `recover()`), `RomWaitPolicy`, `RomTransferGate.playing` (MainActivity sets it on launch/exit) |
| `roms/RomTransfer.kt` | `RomTransferEngine`: one file at a time, Range/If-Range resume from the part's real size, verify, `.slot-old` repair, backoff 30 s/2 min/10 min, 401 stops, 404 drops, space check, uploads via `uploadOffset`/`uploadChunk` |
| `roms/LocalSink.kt` | `LocalSink`, `FileLocalSink`, `RomFiles`, `RomTargets` (target string forms) |
| `roms/RomRequests.kt` | `RomRequestProcessor` + `RomRequestTracker` (handled once), `RomRequestHost` (implemented by RomUi) |
| `roms/RomStatus.kt` | status snapshot + JSON (40-app 9) + `RomStatusWriter` (10 s throttle) |
| `roms/RomLive.kt` | `RomLiveState` (what the status icon / page read), notification text, `RomIndexRecorder` (sync index base after each file) |
| `roms/android/*` | `RomTransferService`, `RomSyncJobService` + `RomSyncJobs`, `SafLocalSink`/`AndroidRomFiles` (`LocalSink.kt`), `RomRuntime` (singletons, prefs gates), `RomSyncHooks` |

## What WP-12 must do
- Call `RomSyncJobs.schedule(ctx)` at app start; set `RomSyncHooks.batchFinished` (through a weak reference). Since FIX-KOTLIN the planning side is `RomSyncCore` (`RomRuntime.core(ctx)`, application context only): the job and the service build it themselves in a cold process, and the queue run is `RomQueueRunner` (shared by the service worker and the job's fallback when Android 12+ refuses a foreground service from the background).
- `RomSyncPrefs` must use SharedPreferences file `slot-roms` with keys `wifi_only` (default true) and `charging_only` (default false) (`RomRuntime.K_*`).
- `MainActivity`: `RomTransferGate.playing = true/false` on launch/exit.
- Build queue items from a `RomPlan`: `RomQueueItem(id="", op=action.op.wire, path, unit, size, etag, hash, target)`; add with `RomRuntime.queue(ctx).add(item)`, then `RomTransferService.start(ctx, manual = true)` for Andrew's own Get/Fetch/Sync.
- Targets: plain path = `RomTargets.file(absPath)`; SAF = `RomTargets.saf(treeUri, "<sub/dirs>/<file name>")`. Use the File form when `MANAGE_EXTERNAL_STORAGE` is granted and the folder is a real path.
- A push item's `target` is the local source file (File path or SAF target of an existing document); the engine reads it through `LocalSink.openRead`.
- Conflict handling: the planner's `moves` (local renames) happen before enqueueing the `conflict` download and the renamed copy's `push`.
- Read progress for the status icon from `RomRuntime.live.get()` (`RomLive`); `failedSinceOpened` is set on a failure and is the cross; clear it when the Transfers page opens.
- Pause/Resume/Cancel buttons: `RomRuntime.userPaused` + `RomTransferService.send(ctx, ACTION_PAUSE|RESUME|CANCEL|CANCEL_ALL)`.
