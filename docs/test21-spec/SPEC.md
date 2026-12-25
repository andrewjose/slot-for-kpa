# slot AJ 3.3.0-test21: implementation spec

Base: `int/round-b` at 887498ed. Kotlin root `K` = `android/app/src/main/java/fyi/slot/konkr`, tests `T` = `android/app/src/test/java/fyi/slot/konkr`, Rust `R` = `crates/slot-android/src`. Line numbers are of that commit. Written from reading the code; nothing here was compiled or run.

## 0. Rules for every package
- The client never sends DELETE or MOVE. No new method on `WebDavApi`.
- Every request goes through `RomRuntime.api(ctx)` (`WebDavClient`, which refuses `http://`). No second HTTP path.
- No real host, tailnet, user or device names in code, tests, docs or commit messages. Use `pc.example`, `odin3`.
- Commit author: the GitHub no-reply address. Docs-only commits carry `[skip ci]`. No push to `build/test-apk*` (it publishes a release).
- `versionName` is not changed on `int/round-b`; the lead sets it on the throwaway test branch, as for test16 to test20.
- Pure logic goes in files without Android imports, so that CI tests it. New pages must pass `PageContent.faults()` (label <= 28 characters, note <= 2 lines of 48, first selectable row not a danger row).

## 1. Work packages

| WP | Model | Owns (nobody else edits these) | Needs |
|---|---|---|---|
| 0 Contract | sonnet | `K/saves/cloud/android/CloudUi.kt`: add `hasUnsentSave` (2.4) only | - |
| A Delete ROM | **opus** (deletes files) | Rust: `R/runtime.rs`, `R/core_legend.rs`, `R/runtime/{cart_studio,jni_exports,ui_feedback_tests}.rs`. Kotlin: `MainActivity.kt`, new `roms/RomDelete.kt`, `roms/RomDeletePages.kt`, `roms/android/RomDeleteUi.kt`, new `T/roms/RomDeleteTest.kt`. `docs/controls.md`, `docs/select-screen-prompts.md` | 0 |
| B Server Library compact | sonnet | `roms/android/ServerLibraryActivity.kt`, new `roms/ServerLibraryLayout.kt`, `roms/ServerLibraryPages.kt`, new `T/roms/ServerLibraryCompactTest.kt` | - |
| C Report names, footer | sonnet | `saves/cloud/CloudPages.kt`, `ui/SlotSkin.kt`, `ui/SlotPageView.kt`, `T/saves/cloud/CloudPagesTest.kt`, `T/ui/SlotSkinTest.kt` (create if absent) | - |
| D Debug report, app | **opus** (privacy) | `roms/{RomRequests,RomSyncPrefs,RomPages,RomUiText}.kt`, `roms/android/{RomSyncCore,RomUi,RomSettingsPage}.kt`, `saves/cloud/CloudStatus.kt`, `CloudUi.kt` (after WP 0), new `roms/RemoteReport.kt`, `roms/android/RemoteReportSender.kt`; `T/roms/{RomRequestsTest,RomSyncPagesTest}.kt`, `T/saves/cloud/CloudStatusTest.kt`, new `T/roms/RemoteReportTest.kt`; `docs/debug-log.md` | 0 |
| E Debug report, PC | sonnet | `tools/save-server/{save_server.py,test_roms_server.py,README.md}`, `tools/slot-roms/{slot_roms.py,test_slot_roms.py}` and its README, `docs/rom-sync-spec/10-server.md` section 8 | wire format in 6.1 |
| F Integration | lead; review by a separate **opus** | `CHANGELOG.md`, `docs/rom-sync.md`, `docs/cloud-saves.md`, `docs/round-b-spec/{PLAYTEST.txt,RESUME.md}`, `docs/menu-unify/*` | all |

WP 0 lands first (minutes), then A to E in parallel on branches `wp/t21-a` ... `wp/t21-e`. Merge order E, C, B, D, A. Each WP hands its CHANGELOG and docs text to the lead in its report; only F edits the shared docs. F re-keys the toast annotations and runs `python3 -I docs/menu-unify/tools/toast_inventory.py . --check`.

## 2. Item 1: delete a ROM from the shelf (WP 0, WP A)

### 2.1 Rust
- `runtime.rs`: `DELETE_ROM_ACTION: i32 = 66` (65 is the last one used), `static DELETE_ROM_REQUEST: Mutex<Option<String>>`, modelled on `RESCRAPE_REQUEST`.
- `ShelfOverlay::Core` key match (~5225): `102 => self.request_rom_delete()`, on every shelf, launcher shelves included. It stores `{"uri","platform"}` as `request_label_rescrape` does, queues action 66, then `picker.press(Press::Back, now)` as Y does. Rust deletes nothing.
- `jni_exports.rs`: `nativePollDeleteRom`, a copy of `nativePollRescrape`.
- Hint: `picker_extra_hints` returns 4 faces and `core_legend_extra` becomes `[_; 4]`. Append `hint_face("L1", "Delete")` at **index 3**: index 1 must stay Y, because the launcher filter (~8613) hides it by index. Fix the `[x, _, _]` pattern in `refresh_picker_hints`.
- `core_legend::extra_row`: four hints would shrink inside the board's 372 px. Use the canvas centre +-266, limited to `out_w/2 - 10`. That is 532 px on 720 and 460 px on the square 480 canvas. The first row stays as it is.
- L1/R1 on the shelf itself (no overlay) still change the system.

### 2.2 Which files (`RomDelete.kt`, pure)
Seeds: the URI and the `discs` (library index) of each copy that was chosen. A copy is the cart, or a hidden identical one (`copy_of` == this cart), with its whole set (discs, sheets, tracks) in its own folder. Every other game in the index, and every copy that was not chosen, is protected with all its discs. When the shelf's own copy goes and another stays, the next scan puts that one on the shelf (`RomCopies` hands over its settings and favourite).

For each seed, list its own folder (not recursive; a playlist's discs in a hidden folder are seeds themselves), read the sheets there (`m3u cue gdi ccd mds`, <= 256 KiB) and take every `RomUnits.group` unit that holds a seed. Of a `discs` unit (names that look alike) only the seeds are taken. A playlist brings no file along (it may name other games); one that is not the cart goes only when it names nothing but this game's files. A `cue gdi ccd mds` with the seed sheet's own name is the same game's.

Guards; any "refuse" deletes nothing and says why:
- Never a folder. Check the MIME type: `DocumentsContract.deleteDocument` on a folder is recursive.
- Keep a file that a sheet of another game in that folder also names (two cues sharing one bin), and any file of another cart or of a copy that was not chosen.
- Never a file matched by `IgnoreRules.DEVICE_DEFAULTS` (saves, states, cards, patches), even if a sheet names it.
- A sheet that can't be read, or a folder that can't be listed: refuse. The same for a sheet that is not UTF-8 and names a file that is not found, when it could be one of the files to delete.
- The ROM folder has no write grant and no All files access: refuse with "slot. may only read this ROM folder. Choose it again in Library > ROM Folder."
- A game runs or a launch is pending: refuse. Check it again right before deleting.
- A transfer of one of the files is RUNNING: refuse ("It is being transferred. Cancel that first."). A running upload may be the only other copy.

### 2.3 Is there another copy (pure `ServerCopy`)
Off the UI thread, behind a busy page that B cancels. If ROM Sync is configured, use `core.fetchListing()`; if that fails, use the stored listing and mark it old. Map each file to its server path by scanning with `RomSyncCore.deviceFolders` + `RomLocal.scan`. A copy counts under another folder name of the same shelf too (`RomSystems.Twins`). Compare size, then `RomHash.contentHash`; without a server hash, or with a sampled (`samp1`) one for a file whose date changed since its last sync, the answer is "could not be checked".

| Result | Line in the dialog |
|---|---|
| every file there and equal | "Your server keeps its copy. Get it back with Library > ROM Sync > Server Library." |
| there, content differs | "**The server's copy is different.** This version is only on this device." |
| some files missing there | "**Only part of it is on your server.**" |
| not there, fresh and complete listing | "**This is the only copy slot. knows of.** It is not on your server." |
| old or incomplete listing, or unreachable | "**Your server could not be checked.** This may be the only copy." |
| no server set up | "**No server is set up.** This may be the only copy." |

An index entry with a base is not proof: the PC may have removed the file since. Only a listing is.

### 2.4 Dialog and deletion
**More than one copy** (Andrew, 2026-12-24): first `SlotPage.question("rom-delete-pick", "DELETE WHICH COPIES?")`, a tick list like the Server Library's. Rows: `CANCEL` (first, default; B too), `SELECT ALL` / `SELECT NONE`, one card per copy (`[ ]` folder, then file name, number of files and size; "On the shelf now" on the cart's), `DELETE (n)` as a danger row. Nothing is ticked at the start, and `DELETE (0)` is off; the note says why. A copy that may not be deleted is off with its reason. Row keys never change, so ticking does not move the cursor. Then the question below, for the ticked set; its Cancel goes back to the list. With one copy the list is skipped.

When a copy that was not ticked is really there (every disc and every file its sheets name found, not empty and not among the files that go; its own file with the size and date of the last scan; all asked again right before deleting), the question says "Another copy stays on this device: <folder>." instead of the server line, plus "It takes this one's place on the shelf." when the shelf's own goes; the button is `DELETE`. When every copy is ticked it says "All N copies on this device are deleted." with the server line; the button is `DELETE ALL COPIES` when the server has it, else `DELETE ANYWAY`.

`SlotPage.question("rom-delete", "DELETE FROM THIS DEVICE?")`. Body: title, number of files and size, the chosen folders when there is more than one copy, the line above, then "Saves and save states are kept." If `cloudUi.hasUnsentSave(uri)`: "Its newest save is not in the cloud yet. It stays on this device." Rows: `CANCEL` first, then `danger("DELETE")`, or `danger("DELETE ANYWAY")` for every bold line. B is Cancel.

WP 0, in `CloudUi`: `fun hasUnsentSave(uri: String): Boolean`. True when Cloud Saves is configured, the game is in `library`, is not paused, and its save is unsent or uncopied or its state is in `states.owed().unsent`. Never throws, no request.

On DELETE, on `romUi.runNet`, behind a page that can't be left (`host.busy = true`):
1. Work out the file set again. If the files, a size or a date differ from what was confirmed, stop: "The files changed. Nothing was deleted."
2. Drop waiting queue items of these paths (`RomRuntime.cancelItem`), and failed ones, which could be tried again by themselves.
3. **Before** deleting, `store.editRemoved` records every mapped server path plus its twins on the server, `how = "app"`. Twins matter: with `nes/X` and `famicom/X` on the server, Auto-sync would otherwise fetch the other one. Do this for systems that are Off too. A path not on the server is recorded as well, so a later upload from another device does not bring it back. Only for the chosen files; a path that a staying file has too is not recorded and keeps its index entry. A twin's record is harmless while a local file is there.
4. Delete with `RomLocal.delete`: tracks, then discs, then sheets, the copy's own file **last**; hidden copies before the shelf's own. A copy stops at its first failure (the others go on), so its cart is still there and can be tried again.
5. For files that are gone, remove the index entry (`store.editIndex`) and the Needs You entry (`prefs.decided`). For files that failed, forget the record from step 3, but only one that this run added.
6. Quiet rescan, then a notice: "Deleted. Saves are kept." or "N of M files could not be deleted."

A crash between 3 and 4 leaves a record for a file that still exists. The planner reads `removedHere` only when the local file is absent, so this is harmless.

Labels, favourites, per-game settings and the core choice stay, as when a ROM is removed by hand. Empty folders stay. Get in the Server Library brings the game back and forgets the record (`RomIndexRecorder`).

Known limits: a library over the scan bounds keeps old carts, so the cart may stay until the library is smaller. An unsent save shows under Waiting For You as "no game on the shelf uses it" until the ROM is back.

### 2.5 Data-loss risks
Wrong file set (guards in 2.2), a recursive folder delete (MIME check), a false "the server has it" (listing only, content compared), a file replaced while the dialog is open (step 1), a double press (Cancel first, `host.busy`).

### 2.6 Tests
- `RomDeleteTest`: single file; cue + 2 bins; gdi; ccd/img/sub; m3u with hidden discs; 4 discs without m3u; a bin shared by two cues is kept; a save named in a sheet is kept; a hidden copy is offered and a different version with the same name is not; only chosen copies go, each with its whole set; a staying copy must be there and unchanged; the record of a delete with a staying copy; unreadable sheet refuses; order puts the cart last; all six `ServerCopy` results, incomplete listing and twin included; record before delete; a failed file's record is taken back and an older record is not; `RomSyncPlan` afterwards gives REMOVED_HERE and no action in Auto-sync, for the twin too; an explicit Get still works.
- Pages: Cancel is the first row, every variant passes `faults()`; ticking keeps the cursor, DELETE needs a tick, a staying copy replaces the only-copy warnings.
- Rust: L1 sets the payload and action 66 and closes the menu, on a SNES and a PSP cart; L1 without the overlay still changes the shelf; four hints do not overlap and stay on the canvas for 480, 720 and 853.

## 3. Item 2: Server Library on a square screen (WP B)
`panelDensityOverride` makes every panel 427 dp high. The KONKR is about 640 dp wide; a square panel is only 427 dp, so two panes and six buttons do not fit.

- `ServerLibraryLayout.compact(widthPx, heightPx)`: true when `width * 10 < height * 11` (ratio under 1.1, portrait included). Everything else keeps today's view tree and keys unchanged: put the compact tree in its own function and leave `buildViews` as it is apart from the branch.
- Compact, top to bottom: title; one status line (`headerStatus`); system bar `< GBA (123) >`; search field only while searching or when a query is set; the list at full width (title 2 lines, marker below the title); one footer line "3 selected, 1.2 GB, 40 GB free"; one transfer line while something runs; legend `A SELECT  START MENU  B BACK`.
- Keys: up/down move in the list, L1/R1 and left/right change the system, A ticks, START opens the menu, X (all) and Y (search) work as on large screens. Tapping the system bar opens a system list page; tapping the footer opens the menu. START, L1 and R1 are handled only in compact mode.
- Menu (`ServerLibraryPages.menu`, `SlotPage.menu` in a `SlotPageHost`): GET (n), IGNORE, FETCH MISSING, SYNC THIS SYSTEM, CHOOSE SYSTEM, SELECT ALL / SELECT NONE, SEARCH, SHOW HIDDEN (toggle), REFRESH. While transfers are active also PAUSE / RESUME, CANCEL THIS FILE, `danger` CANCEL ALL. Rows that can't run are disabled and carry the reason (`LibButtons.note`, or "Tick a game first."). Each row closes the menu and calls the **existing** `onGet`, `onIgnore`, `onFetchMissing`, `onSync`, so planning, confirmations and the mobile-data gate stay the same.
- Edge cases: the poll must not rebuild the list or move the cursor; a system that disappears falls back to All; B leaves the search first, then the screen; confirmations (`SlotModalDialog`, 14 lines) must scroll on the small panel; rotation is `behind`, so decide once in `onCreate`.
- Data risk: none new. Two buttons used to be visible at the same time as the tick count; keep the count in the menu's GET label.
- Tests `ServerLibraryCompactTest`: the layout rule for 720x720, 640x960, 960x640, 1240x1080, 1920x1080 (the first two compact); menu rows and reasons for nothing ticked, All selected, system Off, transfers active; every state passes `faults()`; stepping systems wraps past All.

## 4. Item 3: names under LEFT ALONE (WP C)
- In `CloudPages.reportText`, after the "Failed" lines and before the clock: heading "Left alone, nothing was changed:", then one line for each of `report.skipped + states.skipped`, in that order. Up to 10 lines, then "... and N more." (`some` gets a `max`; the others stay at 5.) The page's body scrolls. Do not merge equal lines: the number must match the row.
- Pure `leftAlone(line)`: split at the first `": "`. Left side: file name only (`GBA/Zelda.srm` gives `Zelda.srm`). Right side by table; an unknown reason is shown as it is, never dropped. The sources in `CloudSync`, `CloudStates` and `CloudStateSlotSync` are not reworded (they are also log lines).

| Source contains | Shown |
|---|---|
| larger than 2 MiB on this device / on the server | too big to sync (over 2 MB) here / on the server |
| is a folder on the server | the server has a folder with this name |
| changed on the server during the sync | another device changed it just now; the next sync takes it |
| not the one this game started from; left for the eject | you are playing it; slot. asks when you eject |
| kept for the launch question | slot. asks when you start the game |
| the server account changed | the server account changed, so the sync stopped |
| state over N MiB / manual save state X over N MiB | its save state / a Polaroid is too big to sync |
| made with another version of this ROM / taken with another ROM | a cloud state is from another version of this ROM |
| the cloud state goes with another save; neither state goes with | the save state belongs to another save |
| changed during the sync / the download; the save changed | it changed during the sync; the next one takes it |
| no free slot | no free Polaroid slot here; see Cloud Copies |
| the server already holds N MiB | this game's space on the server is full |
| device's clock is off | this device's clock is off |

- Put specific rows before general ones ("changed on the server during the sync" before "changed during the sync"). `CloudUi` already scrubs the text at line 1380.
- Tests: update `CloudPagesTest.report` (it has `skipped.add("x: why")` and now expects "x: why"); one case for each table row using the literal source string; a title with `": "` in it; 12 entries give 10 plus "2 more"; saves only, states only, and none (still "").

## 5. Item 4: footer cut off while CANCEL SYNC shows (WP C)
Cause: `SlotPageView.bindLegend` places entries at natural width with a 36 px gap in a row that does not shrink. The square canvas is 480 wide, and four entries need more.
- Pure `SlotSkin.legendFit(widths, room): Pair<gap, scale>`: gap 36 when it fits, else down to 12, else gap 12 and `scale = min(1, (room - gaps) / sum)`. Room is the page width minus 8 px a side.
- `bindLegend`: measure each entry UNSPECIFIED, set explicit widths, heights and gaps. Scale the inner image's LayoutParams too (it is `FIT_XY` with fixed ones); for text hints scale the view. Fit again in `onSizeChanged`. Hint faces must not lose their ends.
- This fixes every page with a long legend, and changes nothing where the entries already fit.
- Tests: fits gives (36, 1); tight gives a smaller gap at scale 1; very tight never exceeds the room; one entry; none.

## 6. Item 5: remote status and Debug Log (WP D, WP E)

### 6.1 Wire format (fixed; D and E build against it)
- Request: `POST /slot-roms/_requests/<device>.json` with `{"op":"report","args":{"logs":true},"yes":false,"dry_run":false,"from":"...","note":""}`. `logs` is optional and defaults to true.
- Answer, in `slot-saves/_logs/<device>/` (`RomSyncPlan.sanitizeDevice`): `slot-log.txt`, `slot-log.1.txt`, then **`status.json` last**. Its `request_id` tells the PC that the answer is complete.
- Fixed names, replaced each time, so nothing piles up that the client could not remove. The server demands a precondition under `slot-saves/`: `stat`, then `PutCondition.IfMatch(etag)`, or `CreateOnly` when absent; on 412 stat once more, then give up until the next try. `mkdirs` first. Folders starting with `_` are already ignored by the save sync, setup and Cloud Activity.

`status.json`, version 1:
```
{version, request_id, device, generated (UTC), utc_offset_min, app_version, model, android_api,
 cloud:{known, mode, configured, icon, why, trouble, running, by_itself, unsent, not_sent, late,
        waiting:[{kind,game,why}], last_status, last_launch_check, notes[], paused, clock_skew_ms},
 roms:{configured, state, reason, wait, current, queue:{open,failed}, items:[{path,op,state,error}],
       needs_you:[{path,reason}], modes:{system:mode}, wifi_only, charging_only, last_check, last_fail, free_bytes},
 requests:[{id,state,summary}], logs:[{name,bytes}]}
```
Limits: 50 queue items, 20 failed, 100 needs_you, 100 waiting. Never the server address, user or password, nor full folder URIs.

### 6.2 App (WP D)
- **Opt-in:** `RomSyncPrefs.remoteReport`, key `remote_report`, default false. It lives in the `slot-roms` file, which Settings Backup does not carry, so each device is asked separately. Row in ROM Sync > Sync Settings below Only While Charging: toggle "Answer Debug Requests", note "Your PC can ask for status and the Debug Log. They go to your own server only."
- `RomRequest` gets `logs`. `handle()` takes `report` **before** the Wi-Fi/charging gate (at most about 1 MB) and before the unknown-op check. `RomRequestHost.report(requestId, logs): RomReportResult` has a default body, so the test fakes still compile.
  - Toggle off: FAILED, "debug requests are off on this device". Nothing else is sent.
  - Sent: DONE. Network failure or 5xx: WAITING without confirmation, which `refresh()` tries again. 401, 403, 413 or a client refusal: FAILED.
  - Several reports waiting: answer the newest, mark the others DONE "answered by a newer request".
- **When it is read:** at the existing triggers (start, return, network back, eject, the 6-hour job, and every 30 s on the ROM Sync pages). New in `RomUi`: while slot. is in front, no game runs and the toggle is on, one conditional read every 60 s (304 when nothing is new), 5 minutes after a failure. Stop it in `onBackground`. Nothing is read or sent during a game, and nothing with Cloud Saves Off.
- `RemoteReport.kt` (pure): builds the JSON and scrubs. `RemoteReportSender.kt`: collects, `SlotLog.flush()`, waits 200 ms, reads `SlotLog.files()`, uploads.
- `CloudStatusMachine.why(enabled)`: one line naming the rule that decided `indicator()`. Compute both from one private function so they cannot disagree. `CloudUi` offers the rest through a hook held weakly; in a cold process (the job) `cloud.known` is false and only the stored lines are given.
- **Redaction, again at upload,** on every log line and every JSON string: `Redact.logLine` with `CloudPrefs.logSecrets()`, the user name as a whole word, and any `*.ts.net` name. Lines written before the secrets were set, or with an older password, are the reason. Scrub values, then serialise. If scrubbing throws, send no log. Game file names do remain in the files; the docs say so.
- Notice when slot. is in front: "Debug report sent to your server."

### 6.3 PC side (WP E)
- `save_server.py`: add `"report"` to `REQUEST_OPS`, an own branch in `_clean_request` (`args.logs` boolean, default true, else 400) and the error text. Without its own branch it would fall into the `missing` one. **The server must be updated and restarted**: the running one answers 400.
- The small script is a new command of the existing tool, which already has the login, HTTPS check and config:
  `python slot_roms.py report <device> [--no-logs] [--wait 600] [--out DIR]`
  It posts, polls `status.json` every 5 s until `request_id` matches, saves the files to `DIR/<device>-<time>/` (default: current folder) and prints a short summary (version, icon and why, what waits, queue, modes). `--wait 0` only posts; `--last` fetches the last answer without posting.
- Messages: 400 "update save_server.py"; entry gone from the queue but no matching report: "The device answered without a report: Answer Debug Requests is off there, or its slot. is older than test21."; timeout: "Not answered yet. slot. answers while it is open on the shelf. Run again with --last."
- File names from the server are fixed constants, never taken from the answer. Escape control characters when printing.

### 6.4 Edge cases and risks
- Device renamed: it reads the queue of the new name only. Two devices with one name overwrite each other's report; `model` shows which one answered.
- Older app: an unknown op ends as FAILED, which is today's behaviour. Same request handled twice: same files, harmless.
- Data loss: none, it only writes in `_logs/`. Privacy: anyone with a login on the server can read the report.

### 6.5 Tests
- `RomRequestsTest`: off sends nothing and is FAILED; on sends and is DONE; Wi-Fi gate does not hold it; network failure waits and works next time; 403 fails; two waiting requests; cleared from the queue with If-Match.
- `RemoteReportTest`: status goes last; CreateOnly, then IfMatch; one retry on 412; password, URL-encoded password, host in another case, user, IP and a tailnet name are masked in both files; no address in the JSON; limits; cold process.
- `CloudStatusTest`: `why` names the right rule for every `CloudIndicator`. `RomSyncPagesTest`: the toggle row, default off, `faults()`.
- Python: `report` accepted, bad `logs` 400, `missing` unchanged; CLI post, wait, timeout, off, old server, `--last`. Both suites are in `checks.yml` already.

## 7. Docs (F)
CHANGELOG, under v3.3.0 (not released):
- **Shelf** (new heading): "**Delete a game from this device:** SELECT on a game, then L1. It asks first, starting on Cancel, and warns when no other copy is known. All discs go; saves and states stay. Your server keeps its copy, and ROM Sync does not download the game again until you use Get."
- **ROM Sync:** "**The Server Library fits small square screens:** one list, L1/R1 change the system, START opens the actions. Larger screens are unchanged." and "**Debug requests (off by default):** your PC can ask a device for its status and Debug Log. Needs the new save server."
- **Cloud Saves:** "The Sync Report names what was left alone, and why." and "Fixed: Help was cut off at the bottom of small screens during a sync."

Also: `docs/rom-sync.md` at its three levels (delete, compact layout, report), including the plain line "It never deletes anything on the PC", which stays true; `docs/debug-log.md` (remote part, what is masked and what is not); `docs/controls.md` and `docs/select-screen-prompts.md` (L1); `docs/cloud-saves.md` (report wording); save server README (update and restart); `RESUME.md`.

PLAYTEST.txt, new part:
1. Delete a single-file game, a cue/bin game and a multi-disc game that are on the server. Check Now: they do not come back. Get brings one back with its save.
2. Delete a game that is not on the server: the warning shows. Cancel leaves everything.
3. RG Rotate: Server Library, change system, tick, Get, search, menu, cancel a download. Then the KONKR or Odin: it looks as before.
4. Rotate: Sync Now, HELP is readable beside CANCEL SYNC. A report with LEFT ALONE gives names.
5. Toggle off: `report` says so. Toggle on: the files arrive within about a minute with slot. on the shelf. Search them for your password, user and server name: no hits.

## 8. Done when
`checks.yml` is green on the merged branch, the Opus review has looked at 2.2 to 2.5 and 6.2 line by line, the toast check passes, then a test21 APK. The device steps above stay open until Andrew has done them.

## 9. Decisions
Assumed unless Andrew says otherwise:
1. **Decided by Andrew (2026-12-24):** identical copies in other ROM folders are never deleted by themselves. He ticks which ones go (2.4). If one stays, it takes the deleted cart's place on the shelf.
2. The compact layout applies below a 1.1 aspect ratio, so a 1240x1080 screen keeps the two panes.

Needed from Andrew: update and restart the save server on the PC before `report` can work.
