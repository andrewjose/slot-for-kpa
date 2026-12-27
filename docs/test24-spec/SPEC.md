# slot AJ 3.3.0-test24: implementation spec

Base: `int/round-b` at `8d9535d7` (test23). Spec only; nothing here is built or run.
Kotlin paths are under `android/app/src/main/java/fyi/slot/konkr/` (tests: `android/app/src/test/java/fyi/slot/konkr/`).
Evidence: the PC's `server.log` (13 Dec to 26 Dec) and the Debug Logs of the AYN Thor and RG Rotate. Both device logs
end on 25 Dec with **test22**; there is no test23 log yet. Host names and users are not in this file (use `example.ts.net`).

## Rules for every package

- No path may lose, overwrite or roll back a save or state. The old version is kept first (`_versions/`, `.a-<sha>.state`, backups).
- Every upload stays conditional: `If-Match` or `If-None-Match: *`. A listing never becomes a reason for an unconditional write.
- The client sends no `DELETE` and no `MOVE`. `http://` to `ts.net` stays refused. Credentials stay in the private prefs and out of logs.
- **No save-server change is needed.** Nothing in this spec changes `tools/save-server/` or the wire format.
- ROM Sync systems default to Off. Sync Now turns nothing on and starts no transfer the settings would hold back.
- Whatever fails and will not fix itself is listed in Cloud Saves > Didn't Sync.
- New notices: add them to `docs/menu-unify/TOASTS.md` and `docs/menu-unify/tools/ann_kt.txt`; run `python3 -I docs/menu-unify/tools/toast_inventory.py . --check` (it keys on line numbers of `RomUi.kt` and others).

---

## 1. Sync Now

### Now
- Cloud Saves > SYNC NOW: saves, then states. `saves/cloud/android/CloudUi.kt:1227` (`syncNow`), `1245` (`startSync`), `1290` (`syncAll`), cancel `1268`; row in `saves/cloud/CloudPages.kt:92-100`.
- ROM Sync > Sync Settings > CHECK NOW: request queue, then one pass. `roms/RomPages.kt:73`, `roms/android/RomUi.kt:463` (`checkNow`), `424` (`manualPass`). It runs with `manual = true`, so Wi-Fi Only and Only While Charging do not apply to that run (`roms/RomQueue.kt:495`, `roms/android/RomRuntime.kt:147`).
- Debug requests: read once a minute while slot is in front (`RomUi.kt:158`), and by CHECK NOW.
- ROM status can read "Everything is up to date" with no check possible: an automatic pass is skipped while paused, on mobile data with Wi-Fi Only, or off the charger (`RomUi.kt:231`), but `roms/RomNow.kt:51-60` does not know that.
- The shelf MENU has six rows, hard-coded: `crates/slot-android/src/runtime.rs:8311` (`[1, 2, 3, 48, 25, 31]`), `4950`, `6269`.

### Change

**Where.** MENU gets a seventh row, second from the top: Library, **Sync Now**, Cart Studio, RetroAchievements, Apps, Settings, About.
A closes the menu and opens the page SYNC NOW, which starts the run at once. The row is not offered in the pause menu.

**Rust (`runtime.rs`).**
- Append `"Sync Now"` to `MENU_TEXT` as index 191 (array length 192). Indices derived from `MENU_TEXT.len()` move by themselves; check every one.
- `const MAIN_MENU_ROWS: [usize; 7] = [1, 191, 2, 3, 48, 25, 31]`, used at 4950, 6269 and 8311 instead of the literals.
- `const SYNC_NOW_ACTION: i32 = 67;` Row 1 pushes it and sets `ShelfOverlay::None`, exactly as the Cloud Saves row does at 5024-5036.
- Row arms shift: 2 Cart Studio, 3 RetroAchievements, 4 Apps, 5 Settings, 6 About. Back targets: Settings to `Menu { row: 5 }` (5091), About to `Menu { row: 6 }` (5192), Cart Studio to `Menu { row: 2 }` (`runtime/cart_library.rs:259, 260, 324`).
- Seven rows scroll (six are visible, `controls.rs:559`). The update mark at 8312-8317 is drawn at About's row: draw it at `settings_row_top(6) + (6 - offset) as f32 * QUICK_PITCH + 0.5 * QUICK_PITCH` with `offset = controls::scroll_offset(row, 7)`, and only when `offset == 1`.
- Tests (`runtime/ui_feedback_tests.rs`): the seven row texts in order; A on row 1 queues action 67 and closes the menu; B from Settings and About returns to rows 5 and 6; the update mark is not drawn while About is scrolled off.

**Kotlin wiring.** `MainActivity.kt` (dispatch at 1120-1177): `67 -> syncNow.open()` in the same try/catch form. `syncNow` is a lazy `SyncNowUi(activity, cloudUi, romUi, uiHandler) { nativeIsPlaying() }`.

**New files.**
- `sync/SyncNow.kt` (pure, no Android): `SavesPart`, `RomPart`, `RequestPart`, `SyncNowState`, `SyncNowText`, `SyncNowPages`.
- `sync/android/SyncNowUi.kt`: the coordinator. One run at a time (`AtomicBoolean`). Order: saves and states, then ROMs, then the result. Each part ends on the UI thread before the next starts.

**The run.**
1. Checks before anything is sent, first match wins: a game is loaded; no server or user; Sync Mode Off; `CloudUiText.urlProblem(url) != null`; `!Reach.hasNetwork(networks)`. Each gives its line (table below) and starts nothing.
2. Saves and states: new `CloudUi.syncForAll(over: (SavesPart) -> Unit)`. It calls `startSync` with an `Asker` whose page is never the current one, so the first-sync plan and the Sync Report open in a window of their own, as they do for a run the player walked away from (`CloudUi.kt:1216-1224`). `Asker` gets a `var result: SavesPart?`, set in `syncAll` for every outcome; `over` receives it. Notices of that run are unchanged (the "save replaced" notice must stay).
3. If the saves part could not reach the server, the ROM part is not tried (same server).
4. ROMs: new `RomUi.syncNowPart(cancelled: () -> Boolean, then: (RomPart, RequestPart) -> Unit)` on `slot-rom-ui`: `core.refreshRequestsReport(start = false)`, then `core.pass(manual = false, start = false)`, then `follow(policy.ended(...))`, then `core.startTransfers(manual = false)` unless cancelled. It opens no page and asks nothing: first-push questions are counted, not asked.
5. New one-line `CloudUi.recount()` around the existing `auto.recount()`, so Didn't Sync is current, then the final line.

**Settings are honoured.** The ROM part uses `manual = false`: Wi-Fi Only, Only While Charging and Pause hold transfers back; the list is still read and the queue filled. The same now applies to the ROM Sync page's own row (`manualPass` passes `manual = false`). **Amended (test24):** ROM Sync's own SYNC NOW row keeps its override, for the files it queued and no others. Resume and Retry of one transfer (`RomSettingsPage.kt:281-282`) and the Server Library's Get keep `manual = true`: they are a choice about one game.
A PC request (`get` from the PC) is still acted on, as it is today every minute.

**Per-feature rows.**
- Cloud Saves > SYNC NOW stays as it is (saves and states; first-sync plan, Sync Report, X cancels). Help (Y) gains: "Sync Now in the menu also checks ROMs."
- ROM Sync > Sync Settings: the row is **SYNC NOW** (`SYNCING...` while it runs), ROMs and requests only, and it still shows ROM Sync's own pages and questions.
- While a Sync Now run is active, both rows show `Running` and do nothing (`SyncNowUi.running`, read in `CloudUi.mainView` and `RomSettingsPage`'s `checking()`). A run started from either row gives the menu's page `Saves were already syncing` for that part.

**The page** (`SyncNowPages.page`, id `sync-now`, title `SYNC NOW`). At most four rows, so it fits the RG Rotate:
- The page note is the status line. No row has a note of its own, so the line is always under the title (`ui/SlotPage.kt:151`).
- `busy("SYNCING")` while running.
- `action("SYNC AGAIN", value = "Running" while running, key = "sync")`: does nothing while running.
- `nav("DIDN'T SYNC", count = n)` only when `n > 0`: closes the page and opens the Didn't Sync list (new `CloudUi.showProblems()`; count from new `CloudUi.didntSyncCount()`).
- `action("CLOSE")`.
- `legend(PageKey.X, "Cancel Sync")` only while running. B leaves the page; the run goes on.
- The page is re-rendered once a second while running (as `CloudUi.watchRuns`, 836).
- If the page is not in front when the run ends: one notice, title `Sync Now`, hint = the line.

**The one status line.** `SyncNowText.line(state): String`, at most 96 characters and two lines of 48 (`PageContent.wrappedLines`).

| Case | Line |
|---|---|
| A game is loaded | `Save and Eject first, then Sync Now.` |
| No server or user | `Not set up yet: Library > Saves > Cloud Saves` |
| Sync Mode Off | `Sync Mode is Off: Cloud Saves > Options` |
| Address refused (`http://` to ts.net and the like) | `The server address isn't accepted: see Cloud Saves` |
| No network | `No network connection. Nothing was synced.` |
| Tailscale down | `Tailscale isn't connected. Nothing was synced.` |
| Server silent / other | `The server isn't answering. Nothing was synced.` / `The server can't be reached. Nothing was synced.` |
| Running | the board's line (`SyncActivity.current()`, `sync/SyncActivity.kt:53`), `Starting...` before the first |
| Cancel pressed | `Cancelling...` |
| Ended | `<saves>. <ROMs>.` plus ` <requests>.` when it fits in 96; else without it |

Saves phrase, first match: `First sync: answer its plan first` · `Saves were already syncing` · `Saves stopped: a game started` · `Saves cancelled, N left` · `Saves timed out, N left` · else `Saves up to date`, or `Saves: N synced` with `, K need your choice` and `, P didn't sync` added when not zero. Saves and states are counted together.

ROM phrase, first match: `ROMs not checked` (cancelled before it) · `ROM list not read` · `ROM Sync is Off` (every system Off) · open transfers: `ROMs: N paused` / `ROMs: N wait for Wi-Fi` / `ROMs: N wait for the charger` / `ROMs: N queued` · `ROMs: choose a ROM folder` · `ROMs: a folder can't be read` · `ROMs: not enough space` · `ROMs: N need you` · `ROMs: N questions in ROM Sync` · `ROM Sync is paused` · `ROMs up to date`.

Requests phrase (nothing when Answer Debug Requests is off and no request came): `Debug report sent` · `Debug report waits` · `N PC requests started` · `PC requests not read`.

`ui/MenuPathsTest.kt`: add `"Cloud Saves > Options"` to the known paths.

**Cancel.** X calls existing `cancelSync` (refused with the existing notice while an answer is being applied) and sets the run's `cancelled` flag. Parts not started are skipped. A ROM pass already reading the list finishes it (seconds) but starts no transfer. Transfers that were running before Sync Now are not touched; they have their own Cancel. Nothing is deleted or rolled back; what was queued stays queued.

**ROM status wording (review finding 9, low).** `RomNow.line` gets `wait: RomWait?` and `checkedRecently: Boolean` (last good list under 10 minutes old). New cases, after the open-transfer cases and before `checkFailed`:
- `userPaused` -> `ROM Sync is paused`
- `wait == WIFI && !checkedRecently` -> `Waiting for Wi-Fi`
- `wait == CHARGING && !checkedRecently` -> `Waiting for the charger`

Callers: `RomSettingsPage.kt:126`, `RomUi.kt:342`. `wait` is `RomRuntime.waitReason(ctx)` with `PLAYING` mapped to null.

**Wording: every "Check Now".**

| File | Old | New |
|---|---|---|
| `roms/RomPages.kt:73` | `CHECK NOW` / `CHECKING...` | `SYNC NOW` / `SYNCING...` |
| `roms/RomUiText.kt:166` | `Tap Check Now on the ROM Sync page.` | `Press Sync Now on the ROM Sync page.` |
| `roms/android/RomSyncCore.kt:705` | `No server list yet. Tap Check Now.` | `No server list yet. Press Sync Now.` |
| `roms/RomUiText.kt:92-93` | `Last check failed ...` / `Idle. Not checked yet.` / `Idle. Last check ... ago.` | `Last sync failed ...` / `Idle. Not synced yet.` / `Idle. Last sync ... ago.` |
| `roms/RomNow.kt:43, 45` | `The last check failed` / `Not checked yet` | `The last sync failed` / `Not synced yet` |
| Comments in `RomUi.kt:180, 421, 462`, `RomUiText.kt:266-298`, `RomDeviceRules.kt:13, 157, 190`, `RomSyncPrefs.kt:172` | Check Now | Sync Now |
| Tests `roms/RomSyncPagesTest.kt:73, 152`, `RomNowTest`, `RomUiTextTest` | | new words |
| `docs/rom-sync.md:80, 192`, `docs/turnkey-notices.md:25, 26, 31`, `docs/menu-unify/TOASTS.md:255-259`, `docs/menu-unify/tools/ann_kt.txt:81-85` | Check Now | Sync Now |
| `docs/menus.md`, `docs/cloud-saves.md` (section 1), `CHANGELOG.md` | | new: the menu row, its line, what Cancel does |

Left as they are: `Checking ROMs`, `Checking for newer saves` (progress words), `RemoteReport.kt:168` (status text read on the PC), and the old specs (`docs/onboarding/`, `docs/*-spec/`).

### Tests (JVM, fail before the change)
- `sync/SyncNowTextTest`: every row of the table; every phrase; all combinations of the longest phrases stay within 96 characters and two lines; the requests phrase is the one dropped.
- `sync/SyncNowPagesTest`: `PageContent.problems()` empty; cursor starts on SYNC AGAIN; A on it while running does nothing; X only while running; DIDN'T SYNC only with a count; at most four rows.
- `sync/SyncNowRunTest` (coordinator logic with fake parts): order; an unreachable saves part skips ROMs; cancel before the ROM part gives `ROMs not checked` and starts no transfer; a second `open()` while running starts nothing.
- `roms/RomNowTest`: paused, Wi-Fi and charger with an empty queue never give "Everything is up to date"; recently checked on mobile data does.
- `roms/RomSyncPagesTest`: labels. `RomUi` is Android glue with no JVM test: the reviewer checks that `manualPass` and `syncNowPart` pass `manual = false`.
- `ui/MenuPathsTest`, the toast inventory check, the Rust tests above.

### Risks
- The Rust menu is the riskiest edit: wrong back rows or a mark drawn over the wrong row. The tests above cover both; check on the Rotate.
- Behaviour change: ROM Sync's own Sync Now no longer downloads on mobile data with Wi-Fi Only on. Say it in the changelog.
- Two windows (the page and a first-sync plan or Sync Report over it) use the path that exists for background runs.

---

## 2. Sync performance

### Measured (server.log)
| Run | Requests | Listings of `_states/<Core>/` | Per-game `PROPFIND .state.auto` | `GET .meta` | Other `_states` reads | Saves part |
|---|---|---|---|---|---|---|
| Thor 25 Dec 13:23:23-31 (8 s) | 122 | 15 (4 are 404) | 75 (58 x 404, 17 x 207) | 17 | 4 (all `.slots`) | 8 listings, 3 others |
| Thor 25 Dec 12:52:12-24 (12 s) | 162 | 15 | 114 (99 + 15) | 15 | 4 | 8 listings |
| Rotate 25 Dec 13:11:14-36 (22 s) | 172 | 15 | 109 (81 + 28) | 28 | 7 | 8 listings |
| Rotate 25 Dec 13:05:42-13:06:06 (24 s) | 194 | 16 | 114 (81 + 33) | 32 | 9 | 8 listings |

- The whole log has 13,946 `PROPFIND .state.auto -> 404` (review). States are 90% of a full run. The cause: `runLocked` has the core's listing (`saves/cloud/CloudStates.kt:1767-1794`) but `syncOne` (1808) calls `lookAt`, which calls `remote()` (2688, 3064): one `PROPFIND` per game, and one `GET` of the sidecar per game that has a state.
- **Saves pass: no per-game pattern.** One `PROPFIND` per core folder; a game costs requests only when its save changed. No change.
- **Manual (Polaroid) pass: already listing-driven** (`CloudStateSlotSync.kt:424, 518, 647`; sidecars cached by ETag at 972). Left: one `GET .slots` per game that has a table (4 on the Thor). Not changed here: the plan needs the table's content.
- **Repeated full runs.** Every library change starts a full run at once (`saves/cloud/AutoSyncPolicy.kt:69`); the review saw one per ROM deleted on the Thor. Full runs seconds apart: 25 Dec 12:57:04 and 12:57:24, three between 13:03:29 and 13:06:06; 24 Dec 17:11:42, 17:12:12, 17:12:34. The log does not name the trigger of each.

### Expected after
- Full run, steady state: the per-game `PROPFIND` and the sidecar `GET` go; the rest stays. Thor about 30 requests (was 122 to 162), Rotate 35 to 48 (was 172 to 194).
- First full run after the update: one sidecar `GET` per cloud state (17 to 33), then cached.
- A game that sends, gets or asks keeps today's requests.
- Time is not measured; with about a quarter of the requests, expect 2 to 6 s instead of 8 to 34 s.

### Change A: the listing answers for games with nothing to do
`CloudStates.kt`:
1. `Work` (1736) and `pullFor` (2013-2051) carry the listing and the time it was taken. `syncOne(game, report, look, listed: Listed? = null)`, `lookAt(..., listed)`. `Listed(listing, takenMs)`; ignored when older than `LISTING_FRESH_MS = 60_000` (monotonic clock). Other callers (`pushAfterExit` 1938, `pushSnapshot` 1977, `prefetch` 2506) pass none and behave as today.
2. New `remoteFromListing(game, listing): Remote?` (null = ask the server):
   - no entry for `<stem>.state.auto`, a folder, or size 0 -> `Remote.Absent`;
   - no `.meta` entry, no ETag, no cached sidecar for that `.meta` ETag, or a cached one that does not describe the entry (same checks as `remote()` 3074-3078) -> null;
   - else `Remote.Found(entry, meta, metaEtag, true)`, and `lastRemote` is set as `remote()` does.
3. `remote()` stores a valid sidecar: `index.setSidecar(core, stem, StateLayout.fileName(stem), m.value.etag, meta)`. The existing `C` lines of the index hold it; `ManualLayout.belongsTo` (`CloudStateSlots.kt:111`) counts that name, so `keepSidecars` keeps it. No index format change; an older build ignores the entry.
4. In `lookAt`: `first = remoteFromListing(...) ?: remote(game, dav)`. After `decide`, **if the answer came from the listing and the action is anything but `NOTHING`, `SKIP_PAIRING`, `SKIP_UNPAIRED_LOCAL`, `UNDECIDED`, `SKIP_TOO_BIG`, `SKIP_SMALLER`, or `PUSH_NEW` with `Remote.Absent`, read `remote(game, dav)` and decide once more.** So `RECORD_BASE`, `PUSH`, `PULL`, `ASK`, every repair (`repairPending`, `describe`) and every `keepReplaced` work from a fresh stat, as today.
5. `PUSH_NEW` from an absent listing entry is safe without a stat: the upload is `If-None-Match: *` (`push`, 3134-3138), and a 412 goes through `overEmpty` or "changed during the sync".

### Change B: library changes are joined
`AutoSyncPolicy.on`: `LIBRARY_CHANGED` no longer answers `Now`. It answers `retry(LIBRARY_SETTLE_MS)` (5 s; `waiting = true`), re-armed by each further change, and `now()` once 20 s have passed since the first uncovered change (`libraryFirstMs`, cleared in `now()`). In the background nothing changes: the change stays owed and `RESUME` runs it. `CloudAuto.step` already handles `Next.In` (357-364). `wantAll()` (Sync Save States turned on) uses the same path.

### Tests
- `saves/cloud/CloudStatesRunTest` (StateFakeDav logs requests): a full run over N games with no cloud state sends only listings; with an up-to-date cloud state and a cached sidecar sends only listings; a changed sidecar ETag gives exactly one `GET`; `PUSH`, `PULL` and `ASK` each still stat before they act; a listing older than 60 s is not used; a state that appears after the listing makes the create-only upload fail with 412 and nothing is overwritten. Existing tests that count stats (for example line 362) change.
- A stale-listing test: the listing shows state X, the server has Y by the time of the game's turn, the device wants to push: the re-read sees Y, and Y is kept as `.a-<shaY>` or the question is asked; never an upload with X's ETag after a blind decision.
- `AutoSyncPolicyTest`: three changes in 2 s give `In(5000)` three times and one full `Now` on `TIMER`; changes for 25 s give a `Now` by 20 s; a change in the background runs at `RESUME`.
- `RealServerTest`: a full run against the real `save_server.py` through a counting wrapper of `WebDavClient`: no `PROPFIND` of a single `.state.auto` for idle games; the same files on disk as before.

### Risks
- A game is judged on data up to 60 s old. Only "nothing to do" and "left alone" outcomes use it; the next run (after every eject, every timer) sees the change. No write is decided on it.
- A wrong cached sidecar: it must match the listed state's ETag, size and core, or the server is asked.
- Coalescing delays the full run after a library change by 5 to 20 s. Launch checks and eject uploads do not wait for it.

---

## 3. Label scrape performance

### What the logs show (test22; no later log exists)
- **Thor, fresh install, 25 Dec.** Start 12:50:04, library ready 12:50:17, index 12:50:22. 151 labels in all; 69 in the first two minutes (12:50: 14 cart, 13 home, 13 disc; 12:51: 29 disc). The last arrived at 13:02:18. In between almost nothing: the passes were waiting.
- **The wait was GitHub.** `raw.githubusercontent.com` answered **503** to the No-Intro DATs (GB, GBC, GBA, MD, SNES, WS, NGP on both devices, on 24 and 25 Dec) and to disc covers (29 failed cover lines on the Thor, 9 on the Rotate; those read are 503). Without the DAT, hacks and translations cannot be matched: 342 `DAT_UNAVAILABLE` and 149 home `NETWORK_ERROR` results on the Thor. Then the retry waits (12 s, 40 s, 120 s, re-arm after 5 min) decided the pace.
- **The same DAT is downloaded twice.** `OfficialDatSource.kt` (GB, GBC, GBA; cache `slot-studio-dat`) and `ArtCatalogs.kt` (`fetched`, cache `slot-art-catalogs`) fetch the same URL separately. `OfficialDatSource` has no memory of a failure: it asked again in the passes at 12:50:27, 12:50:51, 12:51:43 and 12:52:53.
- **Passes with nothing to do.** "No pending official art" 369 times in 30 minutes; 149 in the minute 13:20. Every `onAvailable` and every validated `onCapabilitiesChanged` starts a pass (`MainActivity.kt:906, 915`), and each pass parses the library cache three times and runs `adoptMovedLabels`.
- **Repeated disc work.** After a failed cover the same disc is identified again in every pass (`DiscLabels.choose`, `DiscLabels.kt:217-257`, which reads the image for its product code): Perfect Dark six times, Radiant Silvergun five.
- **Re-hashing.** `HomeCartLabels` reads the whole ROM for its CRC at every attempt (`HomeCartLabels.kt:691-699, 916-922`); the cart pass caches its CRCs (`CartStudioCatalog.cached`).

### What the logs cannot show
- Whether test23's backoff (`LabelNet`, commit `4b14d1fc`) already removed the one-second loop. The code says yes; no log proves it.
- How long hashing, disc identification, one download or an idle pass take: there are no timings. **Whether more parallel downloads would help is not shown, and the 503s argue against more load on GitHub, so concurrency is not changed.**

### Change
1. **Timing lines** (new `LabelTiming.kt`, pure; tag `SlotLabelTiming`, through `SlotLog`). `LabelTiming.time(kind) { }` around: ROM hashing (cart, home), disc identification, own art set, catalog and DAT downloads, slot's index and art, ScreenScraper, covers, guesses. One line per engine pass that did work: `LABEL_STEP engine=cart|home|disc due= saved= not_found= retry= ms= hash=n/ms own=n/ms catalog=n/ms source=n/ms guess=n/ms fail=n`. One line per worker run: `LABEL_PASS reason= ms= adopt_ms= next_ms=`. Each catalog download: `CATALOG <key> code= ms= bytes= retry_after=`. **Kinds and counts only: no URL, no query string** (ScreenScraper's URL holds credentials).
2. **One DAT, one failure memory.** `OfficialDatSource.load` gets its bytes from a new `ArtCatalogs.datBytes(context, platform, shouldContinue)` (the body of `dat()` up to the parse), and falls back to its old cache file only to read a copy already there. One download per DAT instead of two, and the wait after a 503 is shared. Same URLs, same sources.
3. **No pass without a reason.** New pure `LabelPassGate`: `shouldStart(reason, nowMs)` with reasons `LIBRARY`, `GAME_ENDED`, `TIMER`, `RESCRAPE`, `REDO`, `FOREGROUND`, `NETWORK_BACK` (a loss was seen), `NETWORK_SEEN` (available or validated with no loss before). `NETWORK_SEEN` starts a pass only when the last one was put off for lack of a validated network, or the next due time has passed. Passes for `NETWORK_SEEN` and `FOREGROUND` are at least 3 s apart; a refused one is remembered and run once when the gap is over. `MainActivity.startAutoCartLabels(reason)` asks the gate; the worker reports `ended(nowMs, nextDueMs)`.
4. **A disc is identified once per run of the app.** `DiscLabels`: keep the chosen name per `uri|size|modified` in memory; `forgetOne` and `forgetTries` clear it.
5. **A home cart is hashed once per run of the app.** `HomeCartLabels`: keep `(whole, bare)` per `uri|size|modified` in memory, used in `prefetch` and `fill`. Not written to disk in this build.

Not changed: which sources are asked and in what order; ScreenScraper's pacing; what a public build contains (no koko art, no third-party art, no bundled DATs or scans; those stay in the personal APK script only).

### Tests
- `LabelPassGateTest`: 100 `NETWORK_SEEN` in a minute with nothing due start no pass; one after a deferred pass does; `LIBRARY`, `RESCRAPE`, `REDO` always start; the 3 s gap; a refused start runs once later.
- `LabelTimingTest`: counts and sums per kind; the line's format; a URL passed by mistake is not in the line.
- `ArtCatalogsDatTest` (file-based, fake download): two callers, one download; a 503 is asked again only after the wait, for both callers; a stale copy still answers offline.
- `DiscLabelsStateTest`, `HomeCartLabelsTest`: the memo is used for the same file and dropped when size or date changes.

### Risks
- The gate must never swallow the first pass after a new library, a rescrape or Redo All Labels: those reasons bypass it.
- Timing adds a few log lines per pass; the Debug Log is 512 KiB with one rotation.
- The real gain is unknown until a device log with these lines exists. The next build decides on parallel covers and a stored CRC cache from them.

---

## 4. Review findings 3 and 7, and the pause guard

### 4a. Finding 3: a cloud state with no description
**Now.** A device uploaded `<stem>.state.auto` and never wrote `.meta`. `remote()` returns `Found(meta = null)` unless this device, its last sync or the announcement can describe it (`CloudStates.kt:3094-3109`). `decide` gives `SKIP_REMOTE_UNKNOWN` (2835): every run skips. A device with a new state cannot send it either: `keepReplaced` refuses without a description (3227-3230). After 10 minutes the game is listed under States Left Alone (2722-2726). Only the uploading device can end it.

**Change.** A device with a state of its own to send may replace such a state once it is abandoned. All of these must hold:
1. The look is a normal run (`Look.RUN`); not a snapshot of a sleeping game, a prefetch or a pull for a downloaded game.
2. The server file's ETag carries its sha-256 (`CloudLayout.shaFromEtag`), and it is not this device's own pending upload (`repairPending` handles that) and no announcement describes it.
3. It is at least `NO_DESCRIPTION_MS` (10 min) old **by server time**: `clockSkewMs()` is known and the clock is not marked skewed. Unknown: not old.
4. This device's state is paired with the save that is here now (`localSide.pairedSave == save`) and differs from the last synced one (`localSide.sha != base?.sha`). A device with nothing new never replaces.
5. It is not much smaller than the cloud's (`ShrinkGuard.stateShrinks`), and the save is clean (`hold() == null`), both as for any push.

Pure rule: `StateDecide.replacesAbandoned(local, save, baseSha, remoteSize, etagSha, ageMs?)`. When true, `lookAt` treats the action as `PUSH` and passes the sha to `push(..., abandonedSha)`:
- `keepReplaced` gets a second path, `keepAbandoned`: read `.meta` once more; if it now describes the file, stop (`Ended.AGAIN`, the next run sees a normal state). Else `COPY` (Overwrite: F) to `StateLayout.kept(core, stem, sha)`; 412 means already kept; then one `PROPFIND` of the copy: it must be a file of the same size **and its ETag must carry the same sha**. Anything else: "not uploaded", reported. No sidecar is copied (there is none for it).
- Then today's upload unchanged: `If-Match` on the ETag just read, pending record, check, sidecar (`putMeta`: create-only, or `If-Match` on a stale one).
- Log: `<game>: the unfinished cloud state is kept as <name>`.

When it may not be replaced and a state here waits behind it (no sha in the ETag, or the clock is unknown), the report line changes from "is being written or has no description" to `<game>: the cloud state was never finished by its device; this device's state is not uploaded`. That text is neither in `QUIET` nor in `RETRYING` (`SyncProblems.kt:30-36`), so it is listed in Didn't Sync.

**What each party keeps.**
- The cloud's unfinished state: on the server as `<stem>.a-<sha>.state`. Cloud Copies lists it with no description; it cannot be pulled in the app (unchanged rule at `CloudStates.kt:3518`), only taken from the PC.
- The uploading device, when it comes back: `adoptPending` (2992-3003) finds its upload kept and takes it as its last synced state; the new cloud state is then judged by the usual pairing rules, and its own state goes to the autosave backups before any install.
- This device: nothing here is replaced.

**Risks (each needs a test).**
- A slow uploader finishes its sidecar while we replace: covered by the second read of `.meta`; if it still lands between, our sidecar upload fails its condition, the pending record stays and the next run repairs it (`repairPending`). The state itself is never unconditional.
- An older moment replacing a newer one: prevented by rule 4. The uploader's save went up before its state; had it gone up, this device's state would not be paired with the current save.
- A server whose ETags carry no sha (rclone and others): no replacement, listed in Didn't Sync.
- A copy under the kept name with other content: the sha check of the copy stops the upload.

**Tests.**
- `CloudStatesTest`: each of the five conditions, one failing at a time, gives no `COPY` and no `PUT`; all true gives `COPY`, stat, `PUT If-Match`, sidecar; the copy's ETag without sha or with another sha stops before the `PUT`; `.meta` appearing at the second read stops; 412 on the `PUT` leaves the server as it was; the uploader's next run adopts and loses nothing (two devices on one StateFakeDav).
- `StateDecideTest`: the pure rule's table.
- `SyncProblemsTest`: the new line is listed and not retrying; the old "being written" line still is retrying.
- `RealServerTest`: device A puts a state with `If-None-Match: *` and no sidecar; device B (clock 11 minutes on, skew 0) ejects with a paired, changed state. On disk afterwards: `.a-<shaA>.state` with A's bytes, `.state.auto` with B's, a `.meta` that describes B's. The server log holds no `DELETE` and no `MOVE`.

### 4b. Finding 7: a cancelled transfer leaves the PC's request "queued"
**Now.** Cancel of a waiting item removes it (`roms/android/RomRuntime.kt:125-137`), Cancel All clears the queue (140-144). `RomRequestProcessor.onQueue` skips a request with no items (`roms/RomRequests.kt:388`), so it stays queued on the device and on the server. A running item that is cancelled already ends as FAILED "Cancelled" and closes its request.
Related (test23 review 8): `RomQueue.add` returns an item that is already queued or done without the new request's id (`roms/RomQueue.kt:201-202`), but `enqueue` counts it (`roms/android/RomSyncCore.kt:423-429`), so that request also waits for ever.

**Change.**
- `RomReqEntry` gets `cancelled: Int = 0` (stored as `cancelled`; absent reads 0).
- New `RomRequestTracker.cancelled(items)`, next to `skipped` (138): per request id, add the count. `RomRuntime.cancelItem` calls it for the removed item; `cancelAll` for what `clearUnfinished` removed. `RomQueue.clearUnfinished` returns the removed items; `cancelAll` still returns their count. A game deleted from the device (`RomDeleteUi.kt:283`) goes through `cancelItem`, so its request closes the same way.
- `onQueue`: a request with `cancelled > 0` and no open item ends FAILED: `<label>: cancelled on the device` (with `, N of M files done` when some finished). This also applies when no item is left.
- `RomRequestProcessor.refresh()`, after handling: a request that was QUEUED or RUNNING before this refresh, expects files, is not waiting for Do It, and has no item in the queue in any state, ends FAILED `<label>: its transfers are no longer queued on this device`. It reads the queue through a new `RomRequestHost.queueItems()`, on the processor's own thread, after the enqueue.
- `enqueue`: use the id `queue.add` returns. An open item with no request id takes this request's id (`queue.update`); count an item only when it carries this request's id (or there is no request). A request whose files are all here or already queued for another request ends through the existing "nothing to fetch" branch.
- New `core.refreshRequestsReport(start): RomRefreshReport` (the body of `refreshRequests`, 568-575, which becomes a wrapper). Section 1 uses it.
- `clearFinished` then drops the entry from the server file with its conditional PUT, as for any finished request. No server change.

**Tests** (`roms/RomRequestsTest`, `RomQueueTest`): cancel one waiting item of a one-file request; Cancel All with two requests; cancel one of three (the other two finish): FAILED with "2 of 3 files done"; a request restored from disk with no items closes at the next refresh; a request handled in the same refresh is not closed by the orphan rule; an already-queued file adopts the request id and the request ends DONE when it finishes; an already-done file gives "nothing to fetch". `RomDavTest`: the finished entry leaves the server file by `If-Match`.

**Risks.** Closing a live request by mistake: the orphan rule looks only at requests that were open before the refresh and at a queue read after the enqueue. An ignore-rule drop keeps its own path (`skipped`).

### 4c. Pause between two queue runs without progress
**Now.** `roms/android/RomTransferService.kt:141-156`: after a run that ends IDLE with something runnable, the loop continues at once. On 20 Dec the Odin wrote its status about 47,500 times in three hours.
**Change.** Pure `RomRunPause.afterRun(before, after): Long` over a mark of the queue (id, state and stored offset of every item): 0 when the mark changed, 1,000 ms when it did not. The loop sleeps that long (`sleepQuietly`, then the `stopRequested` test) before `continue`. Same in the job's fallback runner if it loops.
**Tests.** `RomRunPauseTest`: same mark, 1,000; one item done or an offset moved, 0.

### 4d. test23 review 6 to 8
- Done here: 8 "skipped re-queue" (in 4b); 6: a test for the second trim in `RomSyncPlan.sanitizeDevice` (a 24th character that is a space), and the 10-minute rule gets its test in 4a.
- Not done: 7 (a name ending in dots shares a `_versions` folder on Windows) needs a rule for existing folders; 8 "wrong device names" needs a server change; the other items of 8.

---

## Work packages

Files do not overlap inside a column; where two packages share a file the order is given.

| WP | What | Files | Model | After |
|---|---|---|---|---|
| A | 2: listing for idle games, joined library changes | `saves/cloud/CloudStates.kt`, `saves/cloud/AutoSyncPolicy.kt`; tests `CloudStatesRunTest`, `CloudStatesTest`, `AutoSyncPolicyTest`, `RealServerTest` | Sonnet | |
| B | 4a: abandoned cloud state | `saves/cloud/CloudStates.kt`, `saves/cloud/SyncProblems.kt` (only if a word list must change); tests `CloudStatesTest`, new `StateDecideTest`, `SyncProblemsTest`, `RealServerTest` | **Opus** (it decides when a cloud state is replaced; Sonnet only with the five rules implemented exactly and a line-by-line review) | A |
| D | 4b, 4c, 4d | `roms/RomRequests.kt`, `roms/RomQueue.kt`, `roms/android/RomRuntime.kt`, `roms/android/RomSyncCore.kt`, `roms/android/RomTransferService.kt`, `roms/android/RomSyncJobService.kt`, new `roms/RomRunPause.kt`; tests `RomRequestsTest`, `RomQueueTest`, `RomDavTest`, new `RomRunPauseTest`, `RomSyncPlanTest` | Sonnet | |
| C | 1: Sync Now, wording, ROM status words | `crates/slot-android/src/runtime.rs`, `runtime/cart_library.rs`, `runtime/ui_feedback_tests.rs`, `MainActivity.kt` (dispatch and one field), new `sync/SyncNow.kt`, new `sync/android/SyncNowUi.kt`, `saves/cloud/android/CloudUi.kt`, `saves/cloud/CloudPages.kt` (help text), `saves/cloud/android/CloudUiLogic.kt` (help text), `roms/android/RomUi.kt`, `roms/android/RomSettingsPage.kt`, `roms/RomPages.kt`, `roms/RomUiText.kt`, `roms/RomNow.kt`, comments in `roms/RomDeviceRules.kt` and `roms/RomSyncPrefs.kt`; the tests and docs of section 1 | Sonnet (Rust menu part: run `cargo +stable test --offline -p slot-android --lib` before and after) | D |
| E | 3: labels | new `LabelTiming.kt`, new `LabelPassGate.kt`, `ArtCatalogs.kt`, `OfficialDatSource.kt`, `AutoCartLabels.kt`, `HomeCartLabels.kt`, `DiscLabels.kt`, `MainActivity.kt` (label worker and the three network callbacks only); tests of section 3 | Sonnet | C (for `MainActivity.kt`) |
| F | Changelog, `docs/cloud-states.md` (2 and 4a), `docs/rom-sync.md` (4b, 4c), `docs/art-sources.md` or `docs/late-labels.md` (3), three levels each | docs only | Sonnet | all |

A then B, and D then C then E, can run side by side. Review (Fable) after each package; B is reviewed before anything is built.
Checks before the build: `./gradlew testDebugUnitTest` in `android/`, the Rust tests, the toast inventory check, CI Checks green on `int/round-b`.

---

## Device playtest (test24)

**Both devices**
1. MENU: Sync Now is the second row; About is reached by scrolling; B from Settings and About returns to the right row.
2. MENU > Sync Now with everything in order: the line ends as `Saves up to date. ROMs up to date.` (or with counts).
3. Press A twice quickly on Sync Now: one run; the second press does not cancel it. X cancels; the line says so.
4. B during a run, then wait: one notice with the result.
5. Tailscale off, Sync Now: `Tailscale isn't connected. Nothing was synced.` Nothing spins on.
6. Sync Now while a game is loaded: `Save and Eject first, then Sync Now.`
7. Cloud icon after a sync: it finishes within a few seconds. Note the time from the press to the final line.
8. Delete three ROMs in a row: one sync follows, not three.

**AYN Thor**
9. Wi-Fi Only on, phone hotspot marked metered (or mobile data): Sync Now. The line says `ROMs: N wait for Wi-Fi` or `ROMs up to date`; nothing downloads. ROM Sync's page says `Waiting for Wi-Fi`, never "up to date", after ten minutes there.
10. ROM Sync > Sync Settings: the row reads SYNC NOW. PAUSE, then look at NOW: `ROM Sync is paused`.
11. From the PC, ask for a game (`slot-roms get`), and press Cancel on it in Transfers before it starts. On the PC the request shows failed, "cancelled on the device", not queued.
12. Every system still Off after Sync Now; nothing was turned on.

**RG Rotate**
13. The SYNC NOW page fits: title, the line (one or two lines), at most four rows, the X legend.
14. A game played on both devices, then Sync Now on the Rotate: the question page opens over the Sync Now page and can be answered.
15. Fresh label run (Library > Redo All Labels), then send the Debug Log: it has `LABEL_PASS`, `LABEL_STEP` and `CATALOG` lines.
16. Leave slot on the shelf for five minutes on Wi-Fi: no "Saving labels" that comes and goes.

**Finding 3 (needs the PC)**
17. On the PC, in `slot-saves/_states/<Core>/`, delete one game's `.state.auto.meta` (keep a copy). Wait ten minutes. Play that game on the Thor, eject. Expect: `<game>.a-<24 hex>.state` appears beside it, the Thor's state is the new `.state.auto` with a new `.meta`, and the Rotate gets it at its next sync. Nothing else in the folder changed.

## Not in this build
- Parallel label downloads and a stored CRC cache for home carts: decided from the new timing lines.
- Skipping the `.slots` read of an unchanged table.
- Names ending in dots on Windows; device-name checks in the server; log rotation; pruning on a schedule.
