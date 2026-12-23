# Turnkey sync: build spec

Written 2026-12-22 against `int/menu` 19b5a0ce. Spec only, no product code. `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `T/` = `android/app/src/test/java/fyi/slot/konkr/`. Line numbers are at that commit. "Verified" = read in the code; **nothing here was run on a device or on the owner's PC**. Kotlin is compiled only by the Checks workflow.

## 0. Theme and guarantees

Owner, 2026-12-22: *"I basically want everything as turnkey as possible all the time, so that when I boot up Slot or just like start Slot on any installed device, I always get the latest and greatest. Definitely for saves. ROM's a little less of a priority, but I still expect syncing to always work."*

What slot promises after this work:

1. **Saves and save states.** Every start and every return to the front gets newer ones without a button. In Automatic, no game starts on a possibly old save or an older moment without slot saying so. Leaving a game, by eject or by sleep, sends both.
2. **ROMs.** Each start and return checks the server, continues an interrupted queue, retries network failures and shows what is wrong.
3. **Trouble is named.** No network, Tailscale off and server silent are three different messages. slot repairs what it can and retries by itself.

Never weakened: a save changed on both sides asks; nothing is overwritten unseen; the size, blank and fresh-start guards stay; no DELETE or MOVE on the server; no new dependency.

What "latest" means:

| Thing | Latest means |
|---|---|
| Save, Automatic | Pulled at start / return / network return, and checked again for the launched game |
| Save, Manual | Only two contacts slot makes on its own: G1 (save of a ROM just downloaded) and G2 (launch with no local save) |
| Eject state, manual states | Same as saves, and the eject state always together with its save (T7) |
| ROM, Auto-sync | Missing games downloaded, changed games updated |
| ROM, On demand | Games **already here** are updated when the server copy changed (T5). New games still wait to be asked for |
| ROM, Off | Nothing |

## 1. Problems found in today's code (verified)

| # | Finding | Where | Fixed by |
|---|---|---|---|
| V1 | The cloud sync after a scan reads the **old** library. It is queued on `scanner` right behind the scan, but a changed index is stored later (UI thread, then `scanner` again). ROMs just downloaded are not in `saves.library()`, so their saves wait for the next scan. | `K/MainActivity.kt:4387`, `:4496`; `AndroidSaves.library()` | B1 |
| V2 | Saves sync only after a library scan and after an eject. Return to the front (`onResume`, `:4714`) and network return (`:805`) do nothing for saves or ROMs. | `K/MainActivity.kt` | T1, T4 |
| V3 | A new setup is MANUAL and Wait for Cloud Check is OFF. | `K/saves/cloud/CloudPrefs.kt:101`, `:123` | T2 |
| V4 | Until the player presses SYNC NOW once, Automatic does nothing: the scan sync stops at `isFirstSync()`, exit pushes return `NotStarted`. | `CloudUi.afterLibraryScan` `:1660`, `CloudSync.syncGame` `:908` | T2 |
| V5 | The first sync is "over" as soon as any file has a base. A pull that records a base before the first sync would silently skip the Manual plan. | `CloudSync.isFirstSync` `:861`; `CloudMissingSave.run(recordBase)` | A1 |
| V6 | Between planning a download and writing it, the local file is not looked at again. A slow GET with a short play session in between could put the cloud copy over a new save (it is backed up, but unseen). | `CloudSync.pull` `:1901` | B2 |
| V7 | `restoreDone` feeds the private mirror, so a cloud pull into a game with no save replaces a mirror copy that was never uploaded. | `SaveRestore.restore`, `SaveMirror.update` | B2 |
| V8 | "Side by side" multi-disc games: the launch uses the card `Game.srm`, but the library entry is named after disc 1, so sync looks for `Game (Disc 1).srm`. Their saves are not synced after an eject or by SYNC NOW. An `.m3u` game is fine. | `K/RomLibrary.kt:385`, `MainActivity.loadGameFromSaf` (`discSet.title`), `LibraryCache.parse` | B3 |
| V9 | "Has a cloud save" lives in memory only, and only Automatic asks. | `CloudSync.flags`, `CloudUi.beforeLaunch` `:1420` | G2 |
| V10 | ROM check at start only when the last one is over 6 h old, and an interrupted queue is resumed only as part of it. Nothing resumes a queue that stopped for Wi-Fi. | `RomUi.start` `:101` | T4 |
| V11 | A pass that used an old listing (server down) still stamps "last check", so no retry for 6 h. | `RomSyncCore.pass` `:408-414` | T4 |
| V12 | After the back-off a file is FAILED for good; NO_SPACE leaves it PAUSED for good. On-demand files are never tried again. | `RomTransfer.kt:258`, `:293` | T4 |
| V13 | No ROM folder, unreadable folder and "does not fit" all end in "Nothing to transfer". | `RomUi.automaticPass` `:208`; `RomPlan.blocked` unused by `pass` | F2 |
| V14 | A PS2 / PSP / Saturn CHD gets the PlayStation core folder, because the core is chosen by extension only. A same-named PlayStation save could be pulled for it. | `Systems.coreFolder`, `LibraryCache.parse` | B3 |

Checked and already fine: Sync This System and Fetch Missing are disabled with a reason while a system is Off (`ServerLibraryModel.buttons`); a queue file survives a restart; Clean Up refuses a listing that looks unplugged.

---

## 2. Saves

### T1. Sync by itself: start, return, network, retry

**Behaviour (Automatic only).**

- *Start:* at once from the cached library, then again after the scan if the library changed.
- *Return to the front:* when the last good run is over 30 s old. With a game loaded it waits until the game is ejected, after that game's upload.
- *Network return:* at once.
- *Failure:* retried after 5, 15, 30, 60, 120, then every 300 s while slot is in front. Network return restarts the sequence. With no network there is no timer, only the callback.
- Silent when nothing changed. Notices as today for replaced saves; "needs your choice" only when a question is new since the last notice, not at every return.

**Design.**

New pure `K/saves/cloud/AutoSyncPolicy.kt`:

```
enum Trigger { START, RESUME, NETWORK, GAME_ENDED, LIBRARY_CHANGED, TIMER }
enum Result  { OK, PARTIAL, UNREACHABLE_NO_NET, UNREACHABLE, BUSY, FAILED }
sealed Next { Now(full: Boolean); In(ms); None }
class AutoSyncPolicy(clock) {
  fun on(t: Trigger, playing: Boolean, hasNetwork: Boolean): Next
  fun ended(r: Result, full: Boolean): Next
  fun background()          // onPause: forget the timer
}
```

- `full` is true for the first good run of the process, LIBRARY_CHANGED, and when the last full run is over 6 h old. Else a light run.
- PARTIAL (Sync Timeout hit with progress) runs again at once; without progress it counts as FAILED.
- A trigger while playing is remembered and answered by GAME_ENDED.

`CloudSync`: `syncChanged(library)` = `runAll` with `changedOnly = true`. It lists each core folder once and skips a game unless a listed file has no base or no longer matches it (`remoteMatchesBase`), or the game carries the new *unsent* mark. No local file of a skipped game is read, so a return costs one PROPFIND per core.

`CloudMarks`: new line type `P` (unsent): set when an exit push is queued, cleared when that game syncs with no problem; survives a restart; included in `clearAll()`. Old builds skip unknown lines.

`CloudUi`: `auto(trigger)` posts to `net`, at most one automatic run queued (AtomicBoolean). It replaces the body of `afterLibraryScan`. Save states follow every run, light or full (T7, ST3); the policy hears one result for both.

**Races.** *Launch during a run:* `isPlaying()` is already true when a launch is queued, so the run stops between games. `LaunchBudget.lockWaitMs` goes from 15 % to 50 % of the budget, so the launch check normally outlasts the one request in flight. *Player's SYNC NOW:* existing lock; the automatic run reports BUSY and tries again in 5 s. *Mode changed while queued:* re-check `autoConfigured` in the task, as today.

### T6. The status icons show the work that is happening (owner, 2026-12-22 10:16 and 10:20)

*"... some sort of save syncing status icon to reflect what's happening? That way when I go online, I know when it's done syncing saves."* and *"The new status icon, or maybe the old status icon, whatever it is, should always reflect the current work that's happening."*

Two icons stay, side by side: the **cloud** (saves, eject states, manual states) and the **ROM arrow** (ROM Sync). One icon for both would hide "saves are done" for hours behind a ROM queue. Together they always show what runs now. Today the cloud's check means only "the last run worked", a state part that did not run changes nothing (`trackedPart`: skipped = abort), and a ROM check shows nothing at all.

**What is owed.** New pure `K/saves/cloud/CloudOwed.kt`: `CloudOwed.of(facts): Owed`, computed after every run, eject, answer and network change. Three kinds:

| Kind | Entries |
|---|---|
| **By itself** (slot will do it) | *unsent* save or state mark; pull-wanted entry; state seen on the server but not here; downloaded state not put in place; another device's announced state (T7, ST7) younger than 10 minutes; retry scheduled |
| **Needs you** | question in CHOOSE SAVES (save or state); state held behind such a question; save held for the launch question (`report.held`); manual state over the 64 MiB game cap; state over 64 MiB; manual state with no free slot; manual state whose ROM is not the same or could not be verified; state not taken because it is tiny; this device's clock is off |
| **Not owed** | cloud state of another save when the save is in sync (`SKIP_PAIRING`, `UNDECIDED`, stale local state); manual states outside the newest 10; states deleted here; paused games; shared GBA saves; everything of states while Sync Save States is off |

**Cloud icon**, first match wins:

| Shown | When | Goes away when |
|---|---|---|
| Hidden | Off, or no server | |
| SYNCING (dots) | A save or state run, push or launch check runs or is queued; at process start in Automatic until the first run ends | the run ends |
| ATTENTION (!) | Something in *needs you* (review M7: before the two below, which slot retries by itself; the page's NOW line and TRY AGAIN still name them) | answered, or `LEAVE IT` (below) |
| UNREACHABLE (slash) | No network, or the last try got no answer. At once on network loss, owed or not: offline, slot cannot know what is newest | the next run that works; T1 retries |
| ERROR (cross) | The server answered and something failed, or its certificate is not good (review M8) | the retry works (T1), or the login is fixed |
| SYNCING | Something *by itself* is owed and none of the above | it is done, or becomes one of the above |
| NOT SENT (plain cloud, new `CLOUD_PLAIN`) | Manual only: something changed here since the last Sync Now | Sync Now |
| DONE (check) | Nothing owed and the last run completed | |

**Never stuck.** Each *needs you* entry is a line on the Cloud Saves page under new row `WAITING FOR YOU (n)`, with its reason and one action. Those without a question get `LEAVE IT`: it stores the content's sha (state index line `A core stem kind sha`), so exactly that item stops counting; new content counts again. An announced state older than 10 minutes becomes a page line ("`<Device>` has not sent its save state of `<Game>` yet"), not an icon. An answer LATER keeps the `!`: that is true.

**ROM icon**, first match wins: transfer arrow (running) > new CHECKING (arrow without bar, dots as in the cloud) while a pass or listing runs > cross > pause bar > hidden. `RomIndicator.CHECKING` is driven by `RomStatusHub.checking` (volatile).

**Words.** New pure `K/sync/SyncActivity.kt` makes the one line used by both pages and the notification (T8), at most 48 characters, game name cut first:

| Work | Line |
|---|---|
| Upload | `Sending <Game> (save)` / `(save state)` |
| Download | `Getting <Game> (save)` / `(save state)` |
| Listing | `Checking for newer saves` |
| ROM check / transfer | `Checking ROMs` / `Downloading 3 of 12 · <Game>` (`RomLiveText`) |
| Waiting | `Waiting for a connection` / `Waiting until you eject` |
| Nothing | `Everything is up to date` / Manual `Not sent yet: press Sync Now` |

New first row `NOW` on Cloud Saves and on ROM Sync, each with its own line, updated twice a second while the page is open. After a run that follows UNREACHABLE: one notice `Saves are up to date`, only when nothing at all is owed (states included); else `<n> need your choice`.

Ownership: WP6 has `CloudStatus.kt`, `CloudOwed.kt`, `SlotStatusIndicators.kt`, `RomStatusHub.kt`; WP10 has `SyncActivity.kt`; WP7b sets `checking` and adds the ROM page row.

### T7. States are covered like saves, the eject state first (owner, 2026-12-22 10:18)

*"When I say saves, I also mean states."* and *"especially the auto state."*

Overrides any other line in this spec. **Goal: eject on device A, press A on device B, and be at that exact moment.** If that is not possible, slot says so before the game starts; it never quietly starts from the save or an older moment.

Correction: manual states (Polaroids) already sync since 3.0.19. "Slots 1-9 stay by hand" and P6 were wrong. The first version of T7 was also wrong in three places: states were to follow "runs that can have changed states" (a state changes without the save, so it must be every run), a light state run was said to exist (today's costs at least two requests per game), and G1/G2 were said to work through hooks that refuse to run in Manual and before the first sync.

#### Trace of the eject state, in today's code

"Silent" = B starts from the save or an older state and says nothing.

| # | Scenario | Today | Fixed by |
|---|---|---|---|
| E1 | A sleeps or goes Home **without an eject** | Suspend writes save and state on A, but its event has no `exited`: nothing is uploaded. **B silent.** The most common way to put a handheld away | ST9 |
| E2 | A ejects, then sleeps at once | Uploads run on plain threads; Android may stop them. The state goes after the save, so it is cut first. **B silent** | T8, ST7 |
| E3 | A ejects and starts another game at once | `pushAfterExit` stops at `isPlaying` before it even pairs the state; nothing remembers it is owed | ST1, ST2 |
| E4 | Launch on B while the start run is busy | `launchCheck` uses `tryLock()` and returns null. **Silent**, exactly "right after opening slot" | ST5 |
| E5 | The save check used up Launch Check Wait, or the request fails | Under 200 ms left or any failure: null. **Silent**; worse when the new save was just pulled, since the old state is then set aside | ST5 |
| E6 | A is still uploading | The sidecar does not match yet: null. **Silent** | ST5, ST7 |
| E7 | Wait for Cloud Check off | No request; the state arrives during play and is offered next time, when B has its own state: a question | ST5, C3 |
| E8 | Newer state found at launch | Asks USE / KEEP. B, no answer or a timeout means KEEP **and declines that state for good** | ST5 |
| E9 | Only the state changed, save the same (no in-game save) | The light run skips the game | ST3 |
| E10 | Both states changed, same save | Launch says nothing, B's own older line resumes; the question waits in Choose Saves. **Silent** | ST5 |
| E11 | B offline for days playing by states only; A saved in-game | B's save looks one-sided, so it is replaced; then "only the cloud's state goes with the save" replaces **B's days of play** (only in the local backups). Mirrored on A when B uploads | **ST4** |
| E12 | Fresh device, G1 | The save is pulled; the state engine refuses in Manual and before the first sync | ST6 |
| E13 | G2, `USE IT` | Then a second question for the state, or none in Manual | ST6 |
| E14 | `START WITHOUT` / `START NEW ANYWAY`, eject before any in-game save | No base, so no fresh mark; the new state pairs with "no save" and **replaces the cloud's resume state**. Then the next run pulls the cloud save and drops the new state | ST2, ST4 |
| E15 | Save upload fails, state upload works | The hold looks only at questions and marks: the cloud gets a state whose save it does not have. Other devices skip it, a fresh one gets no state | ST2 |
| E16 | Killed with uploads pending | The save comes back by the *unsent* mark (WP1). The state has no mark | ST1 |
| E17 | State copy to the chosen folder failed at eject | The hook still says "state written": the **old** file is paired with the **new** save and may be uploaded | ST10 |
| E18 | Multi-disc game left on disc 2 | The disc is remembered in `Saves/<rom id>.disc` on A only: B loads a disc 2 state with disc 1 in the drive | ST8 |
| E19 | Side-by-side discs | Same wrong name as for saves (V8): no state found at the eject | B3 |
| E20 | B runs the game with the other core (mGBA / gpSP) | Another folder: neither save nor state is found. **Silent** | ST5 notice, P4 |
| E21 | Account changed during a run | The state engine is never retired; `incoming/` files are not tied to an account | ST11 |

**F1 (folder names):** state paths are core folder + save name; the ROM folder is not in them, so `genesis/` and `md/` match. Two exceptions, both the same for saves: a same-named ROM in a second folder gets a `[hash]` save name that no other device has (`save_names.rs`), and so does a ROM whose document address changed while the old row still holds the plain name (another ROM folder chosen). F1 keeps files where they are, so it does not cause this by itself. See P16.

#### Rules

**ST1. A state that is owed is remembered.** The state index gets line `S core stem` (unsent), set on the game loader at every eject or suspend that wrote a state, together with the pair (state sha, save sha), **before** any mode, lock or playing check. Cleared when that state is on the server, or the game was looked at and its local state is stale. Every light run looks at marked games. Survives a restart.

**ST2. A state goes up only with its save.** `CloudSync.stateHold` also holds when
- the game is marked *unsent*, or
- any pairing file (`.srm` and the core's extras, not `.rtc`) is not exactly its cloud base, or is absent here while the server is known to have one.

It stops waiting when a game starts. This one rule covers `START NEW ANYWAY`, failed save uploads, restarts and unanswered questions.

**ST3. States follow every automatic run.** New `CloudStates.syncChanged(library, touched)`, after every save run, light or full, that reached the server. One listing of `_states/<Core>` per core, shared by eject and manual states. A game is looked at only when: its listed eject state's ETag is not the base's; it is marked (ST1); it has a pending upload record; its save was pulled or pushed in this run (`touched`); or the listing shows a manual state that is neither known nor already refused. Otherwise no local file is read and no sidecar is fetched. A game that was looked at and rightly left alone is remembered (ETag + save) for the process. Full runs stay as they are and catch changes made outside slot.
Order: all eject states first, newest on the server first, then manual states. The game played last elsewhere arrives first.
A run that stops for a game, a held lock or Sync Timeout is BUSY or PARTIAL, not "did not run". `AutoSyncPolicy.ended` gets the worse of the save and the state result, once, after both. `StateReport.failure` is typed (`DavFailure?`).
Like WP1's `launchWaits`: no job is queued for the game loader once a launch is waiting.

**ST4. Save and state are one thing when deciding who changed.** `CloudStates.sides(game): StateSides(localAhead, cloudAhead: Boolean?)`: local ahead = the state here goes with the save here and is not the state base; cloud ahead = the server's state is not the state base. `CloudSync` takes `stateSides` (default: neither):
- save would be **pulled** and local ahead: ask, new `ConflictReason.STATE_AHEAD` ("You played on here from a save state since the last sync.");
- save would **replace** the cloud's and cloud ahead: ask, same reason, other wording ("Another device played on from a save state since.");
- **no save here**, one in the cloud and local ahead: not pulled, `report.held`; the launch question decides;
- `cloudAhead` unknown (listing failed): the save goes on as today; the cloud's state is kept as `.a-` before it is replaced.

`sides` is asked only when a save is about to move: one local look (cached hash) and one stat of the server's state file. Applies to runs, exit pushes and the launch check. One question, one answer: KEEP CLOUD brings the state too, KEEP THIS DEVICE sends it too. `StateDecide` does not change: its "only one goes with the save" branches are now reached only after an answer.

**ST5. The launch says what it knows.** `CloudStates.launchCheck` returns one of these instead of null. It waits up to 5 s for the lock and has at least 2 s of its own, whatever the save check used.

| Result | What happens |
|---|---|
| Up to date, or nothing to take | Starts |
| **Newer, goes with the save** | Taken without a question (C12): download up to 15 s with a progress notice, then `Resuming from <Device>` / `<time>`. The state here is kept (undo, autosave backups) |
| Announced (ST7), or still being uploaded | Page **SAVE STATE NOT HERE YET**: "`<Device>` has a newer moment of `<Game>` (`<time>`). It hasn't arrived on the server yet." |
| Known newer, but not downloaded | Same page: "...It couldn't be downloaded." plus the cause sentence (T3) |
| Both changed | Page **TWO SAVE STATES**: `USE <DEVICE>'S (<time>)`, `RESUME THIS ONE (<time>)`, `BACK`. RESUME leaves the question open |
| Made with another version of this ROM (ST8) | Page **SAVE STATE FROM ANOTHER ROM VERSION**: `START FROM THE SAVE`, `TRY THE STATE`, `BACK` |
| Not checked | T3's "Not checked" page or offline notice, worded "save or save state". When only the lock was busy: "slot is still syncing another game." |

Rows of NOT HERE YET: `TRY AGAIN`, `START WITHOUT IT`, `BACK`; opens on TRY AGAIN; B and no answer = BACK; A ignored for 600 ms. START WITHOUT IT remembers that state's sha, so the page does not return for it; a later eject asks (ST4). Only an explicit KEEP or LEAVE declines a state, never B or a timeout.
Wait for Cloud Check off: no request for the unknown, but what the last listing already showed as newer is still acted on (index line `R core stem etag`). A state found during play gives one notice, `<Device> played on since` / `Eject to choose`.
Known state under another core of the shelf: notice `Save state is for <core>` / `This device uses <core>`.

**ST6. G1 and G2 bring the state, in every mode but Off.** `CloudStates.pullFor(games)` works in Manual and with the first sync open: eject state only when there is none here, manual states by the usual rules. G1 calls it after `pullMissing` for the same games; a `pull-wanted` entry goes only when both settled, so a game with states and no save counts. `USE IT` takes the paired state without a second question. `START WITHOUT` takes none.

**ST7. A device announces its state before sending it.** At an eject or suspend in Automatic, first of all: `_states/<Core>/<stem>.state.auto.next`, a `StateMeta` text with `etag=-`, unconditional PUT (advisory, a few hundred bytes). Settled when the state's sidecar names the same sha, or the state file is newer than it by **server** times. Ignored after 14 days. When a device's own announced state is dropped (KEEP CLOUD, undo), it announces the state that counts now. Old builds and `prune_versions.py` ignore the name. This is what lets B tell E2, E6 and a held state from "nothing new".

**ST8. The sidecar says disc and ROM.** New line `disc=<n>` (from 0) for multi-disc games: installing the state also writes `Saves/<rom id>.disc`. `rom=` is now also written for eject states, from the identity cache only (an upload never waits for hashing). Both known and different: not taken by itself (ST5). Unknown: taken as today. Old builds ignore both.

**ST9. Sleep without an eject sends the moment too.** The native suspend event gets `"suspended": true` and `"state": <the game's eject_save option>`. After the export, and 5 s in the background: `CloudSync.pushSnapshot` and `CloudStates.pushSnapshot` upload the exported files. Upload only, allowed while a game is loaded; anything but a one-sided change here is left for the eject. Coming back within 5 s cancels it. A snapshot this install uploaded itself is replaced without a kept `.a-` copy, so the server does not fill up. Coming back with the game still loaded: one stat; if another device moved on, the notice of ST5. The eject then asks.

**ST10. Never pair the wrong file.** `exportAfterSave` reports a failed state copy separately; the hook then passes `state = false`. The same for a failed save copy: no pair, and the *unsent* marks stay.

**ST11. Account change.** `CloudStates.retire()` like the save engine's: no base, no mark, no install afterwards. `incoming/`, marks and the process memory of ST3 are cleared; `incoming/` files carry the account key.

**ST12. Manual states.** Same runs, light and full. Sidecars already seen (same ETag) are not fetched again; slot hashes are kept in the index (today: memory only). Never pulled during play, never over an unsent one, never by a sample: unchanged. Discs as BIN/CUE, M3U, or ISO/PBP over 64 MiB have no ROM identity, so their manual states go up but never come down by themselves: *needs you*, with `GET IT ANYWAY` (Cloud Copies' existing path).

Sync Save States off: no state request, mark or announcement; `stateSides` says neither. Turning it on asks for a full run.

**What cannot be fixed on B:** A never had a connection after the eject. B starts from what it has; A's upload later asks if both changed. Also unchanged: a hard kill during play without a pause loses that moment on A itself; Link sessions, shared GBA saves and games of other apps have no synced state; a state the core refuses starts from the save, with a notice.

### T8. One silent notification, and uploads that survive sleep (owner, 2026-12-22: *"like a silent one so I don't get interrupted"*)

**Why a foreground service.** Uploads run on ordinary threads. Once slot is in the background Android may freeze or stop them, which is E2. A foreground service keeps them going, and Android requires a notification for it.

**Behaviour.** One notification for all of slot's sync work. No sound, no vibration, no badge, no pop-up. It updates in place and goes away when the work ends. Android 12+ may hold back such a notification for 10 s, so most uploads never show one. Text from `SyncActivity`: title `slot. sync`, one line. When several things run: upload after an eject or sleep > save download > state download > ROM transfer > ROM check. ROM Pause and Cancel buttons only while the line is about ROMs. No notification for questions, errors or "done": those stay inside slot.

**Design.**
- `K/sync/android/SyncNotifier.kt`: channel `sync` ("Sync"), `IMPORTANCE_LOW`, `setSound(null, null)`, no vibration, no badge; one id; `setOnlyAlertOnce`, `setOngoing`, `FOREGROUND_SERVICE_DEFERRED`; at most one update a second. The old channel `rom_sync` is deleted. (Not `IMPORTANCE_MIN`: not meant for foreground services.)
- `K/sync/android/SyncKeepAliveService.kt`: not exported, `START_NOT_STICKY`, wake lock and Wi-Fi lock while held. It does no work itself: `SyncKeepAlive.hold(reason)` / `release()`, counted. Ends at zero, and after 10 minutes at the latest.
- `RomTransferService` (WP7b) uses the same notifier and id. The one that ends last removes the notification, the other detaches (pure `NotifierOwners`).
- **When held:** only from `onPause`, after the suspend save, when Automatic is on, there is a network and something is owed or running. Never started in the foreground, so never over a running game. In the background: the run, two quick retries (5 s, 15 s), then release.
- **Left over:** `SyncUploadJob` (JobScheduler, one-shot, any network, not persisted) is set when work is still owed. It runs the uploads if slot's process is alive; in a new process it does nothing and the marks wait for the next start (P14).

**Android rules checked** (developer.android.com, 2026-12-22): apps targeting 31+ may not start a foreground service from the background, except when just leaving a visible activity: hence `onPause`; `ForegroundServiceStartNotAllowedException` is caught, and the upload runs unprotected. A service type is needed only from target 34; slot targets 32, so the manifest needs only `<service>`, and `FOREGROUND_SERVICE` is already there. On Android 13+ with target 32, **creating the first channel makes Android show its notification permission dialog** at that moment or the next activity start. So the channel is created only on the idle shelf, once a server is set and after KEEP SAVES IN SYNC, never with a game loaded and never from the service. After "Don't allow" the service still works; it is listed only in Android's Task Manager. slot does not ask again. Not checked on a device: whether KONKR, AYN and Retroid firmware stops the service at screen off.

### T2. Automatic by default

- **New setup:** saving SERVER AND LOGIN for the first time (address was empty, no stored mode) stores AUTOMATIC. The personal preset does the same when it fills the address. An explicit stored mode is never changed.
- **Installs on Manual with a server set:** asked once, when the shelf is idle after start.

  > **KEEP SAVES IN SYNC?**
  > slot can get your newest saves whenever it starts or comes back, and upload them when you eject. A save that changed on two devices still asks you first. Now it syncs only when you press Sync Now.
  > `SYNC AUTOMATICALLY` / `KEEP MANUAL`

  Opens on the first row, A ignored for 600 ms. Either answer is final (`autoAsked`); B asks again at the next start. Installs on Off are not asked.
- **Wait for Cloud Check** defaults to ON where it was never stored. A stored OFF stays. It no longer costs time offline (T3: no network means no request).
- **First sync:** in Automatic it runs without the plan page. It only restores saves missing here, uploads saves missing there and records identical ones; every file that differs becomes a question in CHOOSE SAVES. Notice once: `Cloud Saves is set up` / `12 down, 3 up, 1 needs your choice`. In Manual the plan page stays.
- New Automatic note: "Automatic: syncs when slot starts or comes back, and after an eject." Remove "First sync pending: Sync Now shows its plan" in Automatic (`CloudUiText.modeNote`, `pageNote`, `page`).

**A1, first-sync flag.** `CloudPrefs.firstSyncDone: Boolean?` (absent = unknown). `CloudSync` takes `firstSyncDone: () -> Boolean?` and `onFirstSync: (Boolean) -> Unit`; defaults keep today's behaviour for existing tests.

- `isFirstSync()` = flag absent ? no base anywhere : `!flag`.
- Engine creation with flag absent and some base: store true (existing installs).
- Before G1 or G2 records a base while the first sync is still open: store false first. So Manual still shows its plan.
- Store true after a run that the player or Automatic confirmed, unless it was stopped before the first core folder was handled.
- Account change: store the flag as false (not absent) before the new address, then clear bases, `CloudKnown` and marks before the new engine may run. Absent plus a leftover base would read as "over".
- `CloudMissingSave` then always records the base, which removes a needless "never synced" question later.

### G1. A downloaded game brings its save

**Behaviour.** After ROM Sync downloads a game, and once it is on the shelf, slot gets its cloud save if this device has none. All modes except Off; also with the first sync still open. Notice: `Cloud save restored` / `<Game>`, or `Cloud saves restored` / `<n> games`. Nothing is said when there is none.

**Design.**

- New `K/saves/cloud/PullWanted.kt` (pure, file `filesDir/SaveCloud/pull-wanted.tsv`: platform, lower-case file name). `RomQueueRunner.onItemDone` adds an entry for each finished `get`, `update` or `conflict` download. It works in a cold process; the entry waits for the next start.
- After the new library is stored (B1), `CloudUi.pullWanted()` matches entries to library games: same shelf (`RomSystems.platformOf`; GB and GBC count as one, since a cart's header picks between them) and same file name, or, for a disc set, the lead disc or any `disc_names` entry. Entries with no matching game stay for 7 days, then go.
- `CloudSync.pullMissing(games): PullMissingReport`: under the sync lock, one listing per core. A game is taken only when **every** key of its core is absent here (folder and private copy); then `planGame` and `execute` with only `PULL_NEW` allowed. Skipped: paused games, Share GBA Saves with a `.gba`, an unreadable save folder, a held mirror (B2).
- An entry goes when the game has a save, the server has none, or the pull worked. It stays on a network failure and is retried by T1's triggers in every mode except Off. In Manual only this list is retried.

**Races.** *Game launched before the pull:* the pull refuses (`isPlaying`), G2 asks at the launch. *Pull running when A is pressed:* the write goes through the game loader, so it is before the launch (the launch finds the save) or refused. *Eject before the retry:* a local save exists, the entry is dropped; the normal sync asks.

### G2. No save here, one in the cloud

**Behaviour, all modes except Off.** Only for a launch with no local save:

1. slot's own mirror or backup is offered as today. A game that was synced before gets the cloud copy offered first, now in Manual too (`cloudFirstAtLaunch`: `configured` instead of `autoConfigured`).
2. The server is asked, whatever Wait for Cloud Check says. Cloud save found:

   > **NO SAVE FOUND**
   > No save for `<Game>` on this device. Use the cloud save of 2026-12-20 18:04 UTC?
   > `USE IT` / `START WITHOUT`

   (existing page and words). **B and no answer now go back to the shelf** instead of starting a new game.
3. Server not reached and slot knows of a cloud save: the T3 page "no save" form.
4. Server not reached and none known: starts, with the T3 notice.

Every other launch is unchanged in Manual: no request, no wait.

The resume state follows the answer (T7, ST6). When this device has a newer resume state but no save, the page adds: "Your place here is kept in the autosave backups."

**Design.**

- New `K/saves/cloud/CloudKnown.kt` (pure, `filesDir/SaveCloud/known.tsv`: core, stem). Replaces the in-memory `flags`. A core's set is replaced by each successful listing; a push, pull or successful stat adds; a stat answering 404 removes. A failed listing changes nothing. Cleared on account change, never written by a retired engine. `knowsCloudSave(game)` = in the set, or `cloudBaseSha != null`.
- `CloudUi.beforeLaunch` returns `LaunchGo.START` or `BACK`; `MainActivity` answers BACK with `stopLaunch("Save choice cancelled")`. An exception still means START.
- The missing-save questions become three-valued (`USE`, `WITHOUT`, `BACK`; `none = BACK`). `CloudMissingSave.run` gets a `Cancelled` result.
- In Manual, `beforeLaunch` stops after the missing-save step, but still calls `noteLaunchStart`: a declined or missing synced save marks the game fresh, so SYNC NOW asks instead of replacing the cloud copy.
- Time: one stat within Launch Check Wait. With no network, or a failure less than 60 s ago with nothing known, no request is made.

### T3. Why the server can't be reached, and what slot does

**Causes.** New pure `K/saves/cloud/Reach.kt`: `Reach.cause(ReachFacts): ReachCause`.

| Cause | Rule | Sentence on pages |
|---|---|---|
| `NO_NETWORK` | No network with Wi-Fi, cellular or Ethernet transport | This device has no network connection. |
| `TAILSCALE_DOWN` | Tailnet host (`*.ts.net` or 100.64.0.0/10) and no network has `TRANSPORT_VPN`, or a VPN is up but the name does not resolve | Tailscale isn't connected on this device. |
| `SERVER_SILENT` | Anything else without an HTTP answer | The server isn't answering. The PC may be off, asleep or restarting. |

A server that answers with 401, 403 or 5xx, and a TLS failure, are not in this table; they keep today's texts. `DavFailure.Network` gets `unresolved: Boolean = false`, set in `WebDavClient` for `UnknownHostException` and unresolved addresses. The VPN test looks at **all** networks: slot may be left out of the tunnel by Tailscale's app split tunnelling, and Android does not say which VPN it is, so another VPN with an unresolved ts.net name still counts as Tailscale down.

Notices (each line at most 48 characters):

| Cause | Line 1 | Line 2 |
|---|---|---|
| No network | Offline: cloud not checked | slot syncs when you're connected |
| Tailscale | Tailscale isn't connected | Trying to start it |
| Server | The server isn't answering | slot keeps trying |

Shown once per foreground session and cause; the status icon carries it after that. The Cloud Saves and ROM Sync pages show the sentence, with rows `TRY AGAIN` and, for Tailscale, `OPEN TAILSCALE`.

**Launch page.** Only when something is at stake:

| Form | When | Body after the cause sentence | Rows |
|---|---|---|---|
| No save | No local save, cloud save known; any cause | `<Game>` has a save in the cloud and none on this device. Starting now begins a new game. Your cloud save stays, and slot asks before anything replaces it. | `TRY AGAIN`, `BACK`, `START NEW ANYWAY` |
| Not checked | Automatic, wait ON, game was synced before; Tailscale or server cause | slot can't tell whether another device has a newer save for `<Game>`. If both changed, slot asks which to keep. | `TRY AGAIN`, `START ANYWAY`, `BACK` |

The second form also covers a save that was checked while its state was not. The pages for a state that is known but not here are in T7 (ST5).

Titles: **CLOUD SAVE NOT REACHED** and **CLOUD NOT CHECKED**. Tailscale adds `OPEN TAILSCALE` as the last row. Both open on TRY AGAIN; B and no answer = BACK; A ignored for 600 ms. TRY AGAIN runs the check with a fresh budget and loops. `START ANYWAY` on the second form silences that form until slot next comes to the front. **Plain offline never shows the second form**: playing on the bus is normal, so it is a notice. The game is still marked, so a later clash asks.

**Repair, on the device.**

| Cause | What slot does |
|---|---|
| No network | Waits for the callback, then syncs. An app at targetSdk 32 cannot switch Wi-Fi on. |
| Tailscale | Asks Tailscale to connect, rechecks every second for up to 8 s, then syncs or shows the page. |
| Server | Retries (T1). Repair is on the PC: section 4. |

New `K/net/TailscaleWake.kt` (Android glue):

1. Installed? Needs `<package android:name="com.tailscale.ipn" />` in the manifest's `<queries>`; without it the broadcast is dropped silently.
2. Explicit broadcast: action `com.tailscale.ipn.CONNECT_VPN`, component `com.tailscale.ipn/com.tailscale.ipn.IPNReceiver`. Tailscale's current source has this exported receiver; it queues a worker that starts the VPN.
3. If the VPN is not up after 8 s **and the player pressed a row**: start `com.tailscale.ipn/.AutomationActivity` with the same action. Tailscale's manifest says this one wakes a stopped app more reliably. It is newer, so catch `ActivityNotFoundException`. Never automatic: it takes the front for a moment, and slot's own `onResume` would trigger again.
4. Else `OPEN TAILSCALE` starts its launcher activity.

Automatic use: at most once per foreground session and once in 5 minutes, only with a tailnet address and a network. New option row `START TAILSCALE` (ON / OFF, default ON): "On: slot asks Tailscale to connect when the server needs it." Best effort: this is not a documented interface, it cannot sign in, and it cannot approve the VPN the first time.

### B1. Sync the library that was just scanned

Move the cloud hook out of `scanLibrary`'s second `scanner.execute`. One private `libraryReady(changed: Boolean)` in `MainActivity` is called on `scanner`:

- after `storeCachedLibrary` in `publishPendingLibraryIfIdle` (changed = true);
- on the "unchanged", "incomplete, kept" and failed-scan paths (changed = false).

It checks the scan serial, then calls `cloudUi.onLibraryReady(changed)`, which does G1's list and T1's trigger. A publish that waits for a game to end delays the hook with it, which is right.

### B2. Never over a save slot has not seen

In `CloudSync.pull`, inside the `localIo` block and before the backup: read each planned key again. If its hash (or absence) is not what the plan saw, return `Failed("this device's save changed meanwhile")`, count a problem, mark nothing. Applies to every pull, SYNC NOW included.

Mirror hold: a `PULL_NEW` of the main save is not run when the index has a `mirrorSha` that is neither the base nor the cloud's hash. The game is reported as "kept for the launch question". At the launch the player chooses, as today.

### B3. The right save name

- `LibraryCache.parse` uses the disc-set title for an entry with `discs`, exactly as the launch does (`discSet.title`, then the same registry call). `AndroidSaves.gameFromMenu`, `gameForExit` and `refreshed` go through the same helper.
- `LibraryCache.parse` skips an entry whose `platform` has no core in slot (`Systems.coreFoldersFor` empty), whatever its extension.
- Existing `_states` or bases under a `(Disc 1)` name are left alone.
- The state hooks use the same helper: `gameForExit` must give the name the export wrote, or the eject state is not found (E19).

---

## 3. ROMs

### T4. ROM Sync that always runs

**Behaviour.** A pass at every start; at return when the last good check is over 10 minutes old; at network return when the last check failed or the queue has work. In front, a failed check retries after 1, 5, 15, then every 30 minutes. The 6 h job stays. Wi-Fi Only, Only While Charging, Pause and "not while playing" apply as today.

**Design.**

- New pure `K/roms/RomAutoPolicy.kt`, same shape as `AutoSyncPolicy`.
- `RomSyncCore.pass`: stamp `lastCheckMs` only when the listing was fresh. New prefs `last_fail_ms`, `last_fail_cause`. `RomPassResult` gets `cause`, `noFolder`, `unreadable`, `blocked`.
- `RomUi.kick(trigger)`: (1) if the queue has work and `waitReason == null`, start transfers, pass due or not; (2) requests; (3) the pass when due.
- `RomQueueItem.autoRetries` (default 0, absent in old files). At each trigger with the server reachable, FAILED items whose error starts with "Network problem" go back to QUEUED, at most 5 times; a finished item resets it. "Cancelled", hash, sign-in and file errors are never retried by slot.
- NO_SPACE: a PAUSED item with the space error goes back to QUEUED when `size - offset + 256 MiB` is free. A pause by the player has no error text and stays.
- **Visible:** status line `Last check failed 5 min ago: Tailscale isn't connected`. The cross stays until Transfers is opened. Check Now names the cause.
- `RomTransferGate.gameLoaded`: set in `onPause` from `nativeIsPlaying()`. While it is set, `update` items wait even with slot in the background: a disc is read in place.

### T5. On demand keeps what you have up to date

In `RomSyncPlan.planSystem`, `UPDATED_ON_SERVER` uses `allowUpdate = allowDown || mode == ON_DEMAND`. That class already means "synced before, unchanged here since, changed on the server". `MISSING`, `CONFLICT` and `CHANGED_HERE` keep `allowDown`, so an automatic pass renames nothing for an On demand system. Mode note: "On demand: games you have stay up to date; new ones wait until you get them." The CLI does not change.

Known effect: an eject state made with the old ROM may misbehave with the patched one even if it loads. States from another device made with another ROM version are therefore not taken by themselves (T7, ST8); this device's own is resumed as today.

### F1. Other folder names for a system

**Names.** New pure `K/roms/RomSystems.kt`, one table; the first name is slot's own.

| Shelf | Folder names |
|---|---|
| md | md, genesis, megadrive, megadrivejp |
| ngp | ngp, ngpc |
| ws | ws, wonderswan, wonderswancolor, wsc |
| nes / snes / gb | nes, famicom / snes, sfc, snesna / gb, sgb |
| psx | psx, ps1, playstation |
| tgcd | tgcd, tg-cd, pcenginecd, pcengine-cd, pce-cd, pcecd, turbografx-cd, turbografxcd |
| saturn | saturn, saturnjp, segasaturn |
| dreamcast | dreamcast, segadreamcast, dc |
| gba, gbc, n64, ps2, psp, neogeo, fds | own name only |

Not aliases: `pcengine`, `tg16` (HuCards), `segacd`, `sega32x`, `neogeocd`: slot does not play them. `ROM_SLOT_SYSTEMS` stays as the set of first names; "known" becomes `RomSystems.platformOf(dir) != null`. Rows keep the server's folder name (`GENESIS`), with the shelf in the note when it differs: `Mega Drive shelf · 212 on server · 180 here`.

**The one rule: the server's folder name is the identity.** Index, removed-here, local-only, queue and ignore rules keep using server paths (`genesis/Sonic.md`). Nothing is renamed on the server or migrated in the index. Only "which device folder is this server folder" changes.

**Binding** (new pure `RomFolderBinding.bind(...)`, used by `RomLocal.folders`; replaces `romFolderFor`). Server folders of a shelf are handled in table order.

*All Systems folder:*
1. A device folder with the same name (any case). This is today's rule, so existing installs do not change.
2. Else a device folder with another name of the same shelf, if no server folder has that exact name and it is not taken. (Server `genesis`, device `md`: the `md` folder is used.)
3. Else a new folder with the server's name.

*System's own folder:* one server folder is **main** and uses the folder itself; the others use a sub-folder named after them, which the main one's scan leaves out. The main one is remembered (`own_dir_<shelf>`). First choice: slot's name, else table order. It is chosen again only when a fresh, complete listing no longer has it and has another folder of that shelf.

*Device folder with no server folder:*
- the shelf has none on the server: it uploads under its own name if that is in the table, else slot's name;
- the shelf has one: the folder is left out, with the note `<name> on this device is not synced; the server uses <dir>`. No second server folder is ever started.

**No duplicates across names.** Before the removed-here, missing, gone and new-here branches, the planner looks for the same file name in the other folders of the same shelf:

| Found | Same size and hash | Different |
|---|---|---|
| Server file missing here, but in a sibling folder here | New class `ELSEWHERE`: no download, no removal recorded | `NEEDS_YOU`: "another copy is in `<dir>`" |
| Device file not on the server, but in a sibling folder there | `ELSEWHERE`: no upload, not "gone" | `NEEDS_YOU` |

Review additions (WP3):

- "Different" does not apply when the other copy is a file of its own on both sides: `nes/X` here and on the server, and another `famicom/X` on the server. Those are two games and both sync. An unreadable hash still asks.
- While the listing is stale or incomplete (a new root is being hashed), "different" is DEFERRED, not `NEEDS_YOU`.
- A sub-folder named like the shelf that the server really has (`nes/Famicom/`) holds files of its own; it is not another copy of `nes/`.
- `siblings` must also hold the scan of `RomBinding.unsynced`: device folders of the shelf that are left out. Without it, an empty `genesis` folder made next to a full `md` folder would download everything again.
- A file synced under the folder's former name that the server no longer has is GONE_FROM_SERVER, not new here, so a rename or an unplugged drive never uploads it again.

This makes the hard case safe: device `ws/` with both kinds, server with `wonderswan` and `wonderswancolor`. `ws` binds to `wonderswan`; colour games in it are ELSEWHERE for `wonderswancolor`. The planner input gets `siblings` (scan of the shelf's other bound folders, Off ones included), and hashes only on equal name and size. An unreadable hash counts as different. Explicit Get says "Already here as ws/`<name>`".

**When a binding changes** (server folder renamed `md` to `genesis`): files are found identical and get a base without a transfer. Removed-here and local-only entries of a folder that is gone from a complete listing also count for its successor of the same shelf (`RomRemovedHere.hasFor(path, formerDirs)`, read-only). `prefs.mode(dir)` = own value, else the value of slot's name, else On demand. The first-upload question is asked again for a new name.

**Clean Up** must not offer a file whose name is in a sibling server folder.

**Python.** The server does not change: it never looks at system names. `romsync_common.py` (both copies, byte-identical) gets `SYSTEM_ALIASES` and `platform_of()`. `slot_roms.resolve_system`: exact name first; else, when exactly one server folder is of the same shelf, that one (`sync md` finds `genesis`); several: exit 4 with the names. Requests are posted with the resolved server name. New `docs/rom-sync-spec/vectors/systems.json` binds the Python and Kotlin tables; `check_vectors.py` reads it.

### F2. Say what is missing

Check Now, first match wins:

| Case | What shows |
|---|---|
| No ROM folder for a system that is Auto-sync and has games on the server | Page **NO ROM FOLDER**: "Auto-sync needs a folder on this device to download into. slot makes one folder per system inside it." `CHOOSE ROM FOLDER` / `CLOSE` |
| ROM folder unreadable | Page **ROM FOLDER NOT AVAILABLE**: "slot can't read the ROM folder for `<systems>`. The card may be out, or access was lost." `CHOOSE ROM FOLDER` / `CLOSE` |
| Nothing fits | Problem notice `Not enough space` / `<size> needed, <size> free` |
| First-upload question | As today |
| Nothing queued | `Nothing to transfer` |

With no folder and no Auto-sync system: notice `No ROM folder yet` / `Library > ROM Folder`. The ROM Sync page's note line says "No ROM folder: choose one in Library > ROM Folder" while there is none. Automatic passes never open a page.

`RomUi` gets `chooseRomFolder: () -> Unit` (`openRomFolderPicker()`). `rescanRomFolders()` ends with `romUi.onFoldersChanged()`; if the picker came from this page, it runs Check Now again once the scan is stored. A cancelled picker does nothing.

---

## 4. Server side (`tools/save-server`)

Scripts only. **Nothing changes on the owner's PC until he runs them.** The live folder is `D:\slot-save-server`; its `run-at-boot.bat` and `server-control.ps1` may differ from the repo, so every script reads what it finds, and the delivery note asks to compare before copying.

Likely cause to check first: `setup_server.py` registers the boot task with `schtasks /Create`. Tasks made that way normally get Windows' default 72 h run limit and "stop on battery". The restart loop is itself the task, so it would end after three days. Not confirmed on his PC; S2 reports the real values.

### S1. Watchdog

`watchdog.py` (stdlib, one check per run) and `make-watchdog-task.ps1` (asks y/n; task `slot Save Server - Watchdog`, SYSTEM, every 5 minutes, 4-minute limit).

1. `config\stopped` exists: the owner stopped the server; exit.
2. `OPTIONS http://127.0.0.1:<port>/`, 10 s limit, up to 3 tries 10 s apart. **Any** HTTP answer, 401 included, is healthy.
3. No answer: find the process listening on the port. Command line has `save_server.py`: end that process only; the loop restarts it. Another program: log it, touch nothing. No listener: end a leftover `save_server.py` whose parent is `run-at-boot.bat`, if any.
4. After 40 s check again. Still nothing and no loop running: `schtasks /Run /TN "slot Save Server"`.
5. At most 3 repairs an hour, then only log. State `logs\watchdog.json`, log `logs\watchdog.log` (1 MB, one old copy).

It never touches `data\` or the ROM folder. An upload cut by a restart continues from its part file. `--dry-run` prints the decision.

Also: `server-control.ps1 stop` writes `config\stopped`, start and restart remove it, `run-at-boot.bat` removes it at boot (stop has always meant "until the next boot"). `setup_server.py` sets the boot task to no time limit and to run on battery (`Set-ScheduledTask`), and offers the watchdog task.

### S2. `check-server.ps1`: read-only check

Offline, Windows PowerShell 5.1 and 7. One line per item, OK / PROBLEM / UNKNOWN, and under a problem the exact fix command. It runs none of them.

| Item | How | Fix shown |
|---|---|---|
| Boot task there, enabled, no time limit, runs on battery | `Get-ScheduledTask` | `setup_server.py`, or the `Set-ScheduledTask` line |
| Watchdog task | same | `make-watchdog-task.ps1` |
| Server answering | OPTIONS on 127.0.0.1, expects 401 | `server-control.ps1 restart` |
| Tailscale service running, automatic | `Get-Service Tailscale` | `Set-Service` / `Start-Service` |
| Serve entry to the port | `tailscale serve status` | `tailscale serve --bg --https=443 http://127.0.0.1:8080` |
| HTTPS answer through the ts.net name | OPTIONS, expects 401 | the item above that failed |
| Unattended mode | `tailscale debug prefs`, `ForceDaemon` | `tailscale set --unattended` (check with `tailscale set --help`) |
| Key expiry | `tailscale status --json`, `Self.KeyExpiry`; PROBLEM under 30 days | Admin console > Machines > Disable key expiry |
| Sleep and hibernate on AC | `powercfg /query SCHEME_CURRENT SUB_SLEEP`, by GUID | `powercfg /change standby-timeout-ac 0`, `hibernate-timeout-ac 0` |

Anything it cannot read is UNKNOWN, never OK. Read numbers and GUIDs only: `powercfg` output is translated. `-FixtureDir <dir>` reads saved command output, so CI can run it on Linux.

---

## 5. BUILD NOW and choices made for the owner

BUILD NOW: G1, G2, F1, F2, T1 to T8, B1 to B3, S1, S2. A1 is part of T2.

Choices he can reverse; each is one constant or one branch:

| # | Choice | To reverse |
|---|---|---|
| C1 | New setups are Automatic; Manual installs are asked once | `saveAccount`, `applyPreset`; drop the question |
| C2 | In Automatic the first sync shows no plan | pass `confirmed = false` |
| C3 | Wait for Cloud Check defaults to ON | `CloudPrefs.waitBeforeLaunch` default |
| C4 | On demand updates games already here | `allowUpdate` |
| C5 | On demand stays the default for ROM systems | `RomUiText.defaultMode` |
| C6 | "Cloud not checked" page for Tailscale / server trouble, not for plain offline; once per session | T3 table |
| C7 | slot starts Tailscale by itself, even if he switched it off by hand | option row, default ON |
| C8 | B on "No save found" goes back instead of starting a new game | `none` value |
| C9 | A cloud save is not pulled over a differing private mirror; the launch asks | B2 |
| C10 | Return resyncs after 30 s (saves) and 10 min (ROMs) | the two policies |
| C11 | A second device folder of a shelf is not uploaded when the server already has one | F1 binding |
| C12 | A newer state that goes with the save is taken at the launch without USE / KEEP; the old one is kept | ST5, one branch |
| C13 | A save is not replaced by itself when only save-state play happened since on the other side: one more kind of question | ST4, `stateSides` default |
| C14 | Sleep or Home without an eject uploads save and state after 5 s | ST9, one constant |
| C15 | Two icons (cloud, ROM arrow), not one | T6 |
| C16 | The notification never reports errors or questions | T8 |

C12 replaces the launch question of 3.0.18 (`docs/cloud-states.md` 1 and 7). C2, C3 and C4 replace earlier defaults (first-sync plan prompt, wait OFF, D3 "nothing downloads until asked"). Update `01-decisions.md` and `saves-decisions.md` in WP9, quoting his message.

## 6. PROPOSE (needs his decision)

| # | Idea | Checked in the code | Recommendation |
|---|---|---|---|
| P1 | **"Set up from my server"** on the empty shelf: login, test, ROM folder, pick systems, download, saves | Pieces exist on three pages; an empty shelf only offers the folder picker (`MainActivity:1558`) | **Yes, next.** After this round it is mostly page order |
| P2 | One row for all systems, and "`<n>` new games on the server" for On demand | Modes are per folder (`RomSyncPrefs.mode`); new games show only in Server Library | Yes, with P1. Show total size before "all Auto-sync" |
| P3 | Same game under two names (`Sonic (U).md`, `Sonic (USA).md`) | The planner matches by path only; the save name follows the file name, so saves differ too | List them in Clean Up; never skip or rename by itself |
| P4 | Save made with the shelf's other core (Genesis Plus GX / PicoDrive, FCEUmm / Nestopia) | Cloud path has the core folder (`CloudLayout.file`); G2 looks in one | Yes: offer "a save from `<core>`" at the no-save question. Needs a format check per pair |
| P5 | PSP, PS2, N64, Saturn, Dreamcast saves | Other apps play them; `coresFor` is empty | Not in slot. Syncthing on their save folders; one line in the docs |
| P6 | (withdrawn: manual states already sync, see T7) | | |
| P7 | Two devices of one model share a name | Default is `Build.MODEL` (`CloudUi:123`); request queue and status file are keyed by it | Yes, small: warn at login when the name is already used by another device |
| P8 | Games appear during a long queue | Rescan only when the whole run ends (`RomQueueRunner`) | Yes: every 10 finished games or 10 minutes, shelf idle |
| P9 | New server ROM root | Same names and content: no transfers. `--roms-adopt` and the unplugged guard exist | Documentation only |
| P10 | Low space: let small games pass a big one | The plan stops at the first that does not fit; NO_SPACE ends the run | Later. F2 and T4 make it visible and self-healing |
| P11 | Pull saves while slot is closed | The 6 h job does ROMs only; save writes need the Activity's game loader | Not now: start and launch checks cover it |
| P12 | Wake the PC from the device | Wake-on-LAN works only on the home network, not through Tailscale | No. Keep the PC awake (S2), or move the server to the planned Unraid box |
| P13 | Share GBA Saves games in G1 and G2 | Skipped (`LaunchRestore.skipForSharedGba`) | Later, with its own spec: two cores write one save |
| P14 | Send what is owed when slot's process is gone | The engines need the Activity's game loader and native names; a job in a new process has neither. Would need an outbox: at each eject a private copy of save, state and base, sent by the job | Yes, after this round, if E2 still shows up in the playtest. Until then the next start of slot on that device sends it, and other devices see the announcement if that got out |
| P15 | Kept eject states (`.a-`) in Cloud Copies | On the server, never listed by the app | Yes, small |
| P16 | A `[hash]` save name after another ROM folder was chosen | `save_names.rs` keeps the plain name for the old address; saves and states then sync under a name no other device has. Clean Up Save Names repairs it by hand | Yes: a notice that points there; moving names by itself needs its own spec |

---

## 7. Tests

Pure JVM unless noted. Names are the minimum set.

**`AutoSyncPolicyTest`, `RomAutoPolicyTest`**: start is full; return within the gap is none; back-off sequence; network return restarts it; no timer without a network; trigger while playing waits for game end; background drops the timer; partial with and without progress.

**`ReachTest`**: each table row; VPN-only network is no network; slot outside the tunnel; other VPN with an unresolved name; IP in and just outside 100.64/10; non-tailnet host; 401 is never a cause. Every notice line at most 48 characters.

**`CloudSyncTest` additions**
- light run reads no local file of an unchanged game; a new remote, a changed remote and an unsent game are looked at;
- first sync: the flag's life across G1 pull, Manual plan, Automatic run, account change, upgrade with bases;
- automatic first sync with a differing file: nothing transferred, one question;
- `pullMissing`: pulls when absent; refuses with only an `.rtc` here; skips paused; keeps the entry on failure;
- a save appearing between plan and write is not overwritten (all pull kinds);
- mirror hold: differs from base and cloud, equals base, equals cloud;
- Manual, declined cloud save, then SYNC NOW: asks.

**`CloudSyncTest`, WP1b**
- hold: unsent; save not at its base; an extra file not at its base; no save here and one known there; none on both sides lets the state go; a starting game ends the wait;
- `STATE_AHEAD`: pull with local ahead, replace with cloud ahead, at a run, an exit push and a launch check; neither ahead is unchanged; unknown goes on; no save here is held; both answers clear it;
- `pushSnapshot`: uploads a one-sided change with a game loaded; never pulls, never asks, writes nothing here;
- `AutoSyncPolicy`: a failed exit push is retried; a good one does not count as a good run.

**`CloudStatesTest`, WP11.** One test per row E1 to E18 and E21 with two devices on one fake server, named after the row, asserting that B ends at A's sha or gets a result that is shown. Also:
- light run: request count for 300 unchanged games is one per core, no local read; state-only change is found; refused states are not looked at again;
- eject states before manual ones, newest first; a launch between two games ends the run as BUSY and leaves the marks;
- launch: lock held, 0 ms left, 5xx, no answer, sidecar mismatch, announced, both changed, other ROM: each its own result, none "up to date"; B or a timeout declines nothing;
- announcement: settled by sha and by server time, 14 days, wrong device clocks, never listed as a state, ignored by the size cap;
- snapshot: no `.a-` over an own snapshot, one over anything else;
- disc and ROM lines: round trip, old sidecars, old parser;
- retire during a download: nothing written; `incoming/` of another account is not used;
- old index files load; new lines survive a restart.

**`CloudOwedTest`, `CloudStatusTest`**: every row of the three owed kinds and of the icon table; a failed, stopped or refused state part never ends in DONE; LEAVE IT counts out one sha only; Manual shows NOT SENT; states off counts no state.

**`SyncActivityTest`, `NotifierOwnersTest`**: every line at most 48 characters with a long name; precedence; the last owner removes; hold count, 10 minute limit.

**`CloudKnownTest`, `PullWantedTest`**: round trip, damaged lines, failed listing keeps, 404 removes, account change clears, disc sets match, 7-day expiry.

**`CloudPrefsTest`, `CloudPagesTest`, `CloudUiLogicTest`**: defaults for fresh, untouched and explicit installs; preset; exact words, order, start row and B of the new pages.

**`LibraryGamesTest`**: disc set and launch give the same stem; m3u unchanged; a PS2 CHD is not a save game.

**`RomSystemsTest`**: equals `systems.json`; no name in two shelves; none in `RomLibrary.OTHER_SYSTEM_DIRECTORIES`; every disc-system name is recognised by its `Systems.is…Folder` (PSX: by none).

**`RomFolderBindingTest`**: exact wins over alias; alias used once; own folder with main and sub-folder; main kept when a sibling appears; new main only on a complete listing; no second server folder.

**`RomSyncPlanTest` additions**: all existing tests unchanged; the `ws` case gives no transfer in either direction; server rename gives no transfer; removed-here carried over; ELSEWHERE before removed-here; different content is NEEDS_YOU; On demand updates but does not download or rename; Off does nothing.

**`RomQueueTest` additions**: retry only network failures, at most 5; space pause lifted; player's pause kept; old queue file loads.

**Python**: `test_watchdog.py` (healthy on 401, hung, no loop, foreign program on the port, stopped flag, repair limit, dry run; process and clock faked); alias tests in `test_slot_roms.py` and `test_romsync_common.py`; the two `romsync_common.py` are identical.

**PowerShell** (new Checks step, `pwsh` on the runner): parse every `.ps1` in `tools/save-server` with `[System.Management.Automation.Language.Parser]::ParseFile`; run `check-server.ps1 -FixtureDir` on an all-good, an all-bad and a German fixture. `pwsh` is not installed in this workspace, so an agent must install it or rely on Checks, and say which.

**Rust** (WP8): the suspend event carries `suspended` and `state`; `state` is false with `eject_save` off; none for a Link session. Run the existing suites once at the end.

## 8. Work packages

One branch and worktree each, from `int/menu`. Nobody edits a file another package owns in the same round. Save-critical packages get an Opus review before the next round.

| WP | Content | Owns | Round | Model |
|---|---|---|---|---|
| 1 | Save engine: A1, T1 engine part, `pullMissing`, `CloudKnown`, `PullWanted`, B2, lock wait | `saves/cloud/CloudSync.kt`, `CloudPrefs.kt`, `CloudGuards.kt`, new `CloudKnown.kt`, `PullWanted.kt`; their tests | 1 | Sonnet, **Opus review** |
| 2 | Policies and causes | new `AutoSyncPolicy.kt`, `RomAutoPolicy.kt`, `Reach.kt`; `WebDavApi.kt`, `WebDavClient.kt` (`unresolved` only); tests | 1 | Sonnet |
| 3 | Names, binding, planner (F1, T5) | new `RomSystems.kt`, `RomFolderBinding.kt`; `RomSyncPlan.kt`, `RomSyncState.kt`, `RomCleanUp.kt`; tests; `vectors/systems.json` | 1 | Sonnet, **Opus review** |
| 4 | Python names | both `romsync_common.py`, `slot_roms.py`, `check_vectors.py`; tests | 2 (needs 3's vector file) | Sonnet |
| 5 | Server scripts (S1, S2) | rest of `tools/save-server`, `checks.yml` | 1 | Sonnet |
| 1b | Save engine for states: ST2, ST4, `pushSnapshot` (ST9), `noteUnsent(game)` for Manual, `CloudEvents` reports each push's outcome, `SyncReport.touched` and typed `failure`; `AutoSyncPolicy.exitPushEnded` | `CloudSync.kt`, `CloudGuards.kt`, `AutoSyncPolicy.kt`; tests; only the `STATE_AHEAD` branches in `CloudUiLogic.kt` | 2a | **Opus, Opus review** |
| 10 | T8: `SyncActivity`, `NotifierOwners`, notifier, keep-alive service, upload job | new `K/sync/**`; `AndroidManifest.xml` (its services); tests | 2a (needs nothing) | Sonnet |
| 11 | State engine: ST1, ST3, ST5 to ST9, ST11, ST12 | `CloudStates.kt`, `CloudStateSlots.kt`, `CloudStateSlotSync.kt`, `CloudCopies.kt`; tests | 2b (needs 1b) | **Opus, Opus review** |
| 6 | Cloud glue and pages: G1, G2, T1 to T3, T6, pages and Android side of T7, holds of T8 | `saves/cloud/android/*`, `CloudPages.kt`, `CloudStatus.kt`, new `CloudOwed.kt`, `SlotStatusIndicators.kt`, `RomStatusHub.kt`, `SaveUi.kt`, new `net/TailscaleWake.kt`, `AndroidManifest.xml` (query, after 10); tests | 2c (needs 1, 2, 1b, 10, 11) | **Opus, Opus review** |
| 7b | ROM side of T6 and T8: `checking`, `NOW` row, shared notifier | `RomTransferService.kt`, `RomSyncCore.kt`, `RomUi.kt`, `RomPages.kt`, `RomUiText.kt`; tests | 2d (needs 10, 6) | Sonnet |
| 7 | ROM glue and pages: F1 wiring, F2, T4 | `roms/android/*`, `RomQueue.kt`, `RomTransfer.kt`, `RomPages.kt`, `RomUiText.kt`, `RomSyncPrefs.kt`, `ServerLibraryModel.kt`; tests | 2 (needs 2, 3) | Sonnet |
| 8 | Wiring: B1, B3, triggers, `LaunchGo`, folder picker; suspend event (ST9), ST10, `onPause` hold | `MainActivity.kt`, `AndroidSaves.kt`, `RetroArchStorage.kt`, `crates/slot-android/src/runtime.rs` (suspend event only); `LibraryGamesTest` | 3 (needs 6, 7b) | Sonnet, **Opus review** |
| 9 | Docs (three levels), decision pages, changelog, RESUME, toast inventory | `docs/**`, `CHANGELOG.md`, `RESUME.md`, server and CLI READMEs | 4 | Haiku, Opus check |

Status when this was written: 1 to 5 and 7 are finished on their branches, 6 and 8 have not started. Everything new goes into 1b, 7b, 10 and 11; finished packages are not reopened.

Every round must compile on its own: packages 1 to 3 add parameters with defaults and keep the old entry points (`hasCloudSave`, `refreshCloudFlags`, `romFolderFor`, `ROM_SLOT_SYSTEMS`) until package 6 or 7 stops using them.

Agreed between packages:

- `CloudUi`: `onForeground()`, `onBackground()`, `onNetwork()`, `onGameEnded()`, `onLibraryReady(changed)`, `beforeLaunch(...): LaunchGo`. All return at once except `beforeLaunch`.
- `CloudUi.onBackground()` is called in `onPause` after the suspend export is queued; it decides about the hold. `onGameSuspended(uri, core, stateWritten)` comes from the save-flush drain, like the exit hooks.
- `states.beforeLaunch` returns `LaunchGo` like the save check; BACK stops the launch.
- `CloudStates` never calls `CloudSync` except through `saveHold`; `CloudSync` never calls `CloudStates` except through `stateSides`. `sides` and `stateHold` take no engine lock, so the two can never wait for each other.
- As built in WP1b, for 11 and 6:
  - `CloudSync(stateSides = { game, askServer -> StateSides })`. `askServer` false: only `localAhead` is used (a download), make no request. `localAhead = null` (unreadable) is an error and replaces nothing here; `cloudAhead = null` goes on. A cloud state the player declined must count as not ahead, or every later upload asks.
  - A first upload (no save in the cloud) asks too when `cloudAhead`; the page then has no cloud copy to keep (`remoteMissing`).
  - One question per game: the answer also moves its other one-sided files (`.rtc`, `.nv`, `.mcr`). The first-sync plan does not know about `STATE_AHEAD`; the run after it does.
  - Snapshot order: `CloudSync.pushSnapshot(game)`, then the state, held by `stateHold(game, gameLoaded = true)`.
  - Added by the WP1b review, for 11: `sides` must not call this device's own state "cloud ahead": when the server's state is the local one or the one of the pending upload record (a PUT whose answer was lost), `cloudAhead` is false. Nor one this device looked at and left for good (declined, other ROM version, too big). `sides` runs on the game loader at a launch, so its local work goes through the re-entrant `localIo`.
  - For 6: after KEEP THIS DEVICE on a `STATE_AHEAD` question with `stateAhead = CLOUD`, run the state engine for the game at once; `CloudSync` cannot. It does not ask again for the same state only because WP11's `sides` counts a server state just when it goes with the server's save; keep that rule. A question open in memory is kept when `cloudAhead` is unknown; after a restart it is not, and the upload goes on (old copies in `_versions` and `.a-`).
  - For 6: `isUnsent` counts only for games in the library that are not paused (a mark of a removed game stays). A snapshot "left for the eject" is not a failure to retry. When the save copy to the folder failed (ST10), no push and no snapshot: they would read the old file and clear the mark. A game with a `.srm` here whose missing extra file (`.nv`, `.mcr`) is only in the cloud, and with newer state play here, stays in `report.held` until the core writes that file: the launch question does not cover it.
- As built in WP11, for 6 and 8:
  - Constructor: `snapshotHold = { sync.stateHold(it, gameLoaded = true) }`, `otherCores = { cores of the shelf }`; `CloudSync(stateSides = { g, ask -> states.sides(g, ask) })`. `LocalStates` has three new members with defaults that must be implemented: `disc`, `setDisc` (`Saves/<rom id>.disc`; `disc` is 0, not null, for a multi-disc game without the file) and `knownRomIdentity` (cache only).
  - Eject and sleep, on the game loader first: `states.noteEject(game, stateWritten)`, whatever the mode. Then on the network thread `announce(game)`, the save's push, `pushAfterExit` or `pushSnapshot`. Back with the game loaded: `movedOn(game)`. `stateWritten` is false when a copy to the folder failed (ST10).
  - Runs: `syncChanged(library, saveReport.touched)` after a light save run, `syncAll` after a full one; `report.result(hasNetwork)` for `AutoSyncPolicy`. `pullFor(games)` after `pullMissing`: a wanted entry goes when the game is in `settled`.
  - Launch: `checkLaunch(...)` gives a `StateLaunch`; `takeNewer(offer)` for `Newer` without a question, for USE and for TRY THE STATE; `startWithout(page)` for START WITHOUT IT (then go on with `page.otherwise`) and START FROM THE SAVE. `anyMode = true` after USE IT. Without a connection an open question is shown as NOT HERE YET.
  - T6: `owed()`, `needs()`, `leave(need)`. A `HELD` need waits for the player only while the save has a question. Both may name games that left the library or are paused: filter.
  - Account change: `states.retire()` before the engine for the new account is made.
  - UNDO CLOUD STATE does not know the disc of the state it puts back: keep it with the undo record.
- Changed by the WP11 review (no signature changed), for 6 and 8:
  - A state on the server without its sidecar (its device fell asleep between the two uploads) is described by the announcement when the ETag is the content's sha: the launch then gives `Newer`, not `UPLOADING`, and the next run of any device writes the missing sidecar. With opaque ETags, or without an announcement, it stays `UPLOADING` until its own device comes back, and this game's states of other devices stay owed until then.
  - After **every** answer to a save question (KEEP CLOUD too, and any restore of a save outside a launch) call `syncChanged(library, setOf(game))`. Never `pushAfterExit(game, true)` or `noteEject` for that: only an eject or a sleep may pair a state with a save. `touched` is remembered when that run is BUSY or stops.
  - LEAVE IT on `OTHER_ROM` and `TINY` also ends the launch page for that content.
  - `owed().downloaded` leaves out games with an open question, like `unsent` and `newer`.
- As built in WP6, for 8 and 7b. `CloudAuto.kt` (pure, new) decides when things run; `CloudOwed.kt` what is owed; `CloudActivity.kt` (new) names every transfer on `SyncActivity`. WP8 calls, all on `cloudUi` (CU) or `cloudUi.states`:
  - **Launch** (`loadGameFromSaf`, game loader): `saveUi.restoreOnLaunch(...)`, `CU.beforeLaunch(...)`, `states.beforeLaunch(...)` with today's arguments now return `LaunchGo` (`saves.cloud.android.LaunchGo`). On `BACK` from any of them: `stopLaunch("Save choice cancelled")` and return, the later ones not called. An exception means START.
  - **Eject** (`drainPendingSaveFlush`, `"exited": true`, game loader, after `saveUi.onGameExited`): `CU.onGameEjected(uri, coreKey, stateWritten, saveCopied)`. It does ST1, ST7, both uploads and their retry, in every mode. `stateWritten` = the payload's `state` and both folder copies worked; `saveCopied` = the save's copy worked, or there is no save folder. Delete the calls of `CU.onGameExited` (empty now) and `states.onGameExited` (forwards to it), then both functions.
  - **Sleep** (`"suspended": true`, game loader): `CU.onGameSuspended(uri, coreKey, stateWritten, saveCopied)`, same meaning. Not for a Link session.
  - `onResume`: `CU.onForeground()`. `onPause`, main thread, after the suspend export is queued: `CU.onBackground()` (it holds the service). `onDestroy`: `CU.close()`.
  - **Game over**, however it ended (crash, failed launch after BACK excluded): `CU.onGameEnded()` when `nativeIsPlaying()` falls to false. Before or after the eject hook, both work.
  - **Library** (B1): `CU.onLibraryReady(changed)`; delete `afterLibraryScan`.
  - **Network** callback: `CU.onNetwork()` from `onAvailable` and from every `onCapabilitiesChanged` (it ignores what did not change), `CU.onNetworkLost()` from `onLost`. The default-network callback alone does not report a VPN that slot is left out of: register one for `TRANSPORT_VPN` too.
  - **Idle shelf**, UI thread, from the pulse: `CU.onShelfIdle()` when `mayShowPage()` holds, no page or settings screen is open and the start screen is gone. Cheap; asks KEEP SAVES IN SYNC? once per start, then makes the notification channel. Without this call there is no channel, so no keep-alive.
  - `RomTransferGate.gameLoaded` stays WP8's own.
  - For 7b: the ROM icon reads `RomRuntime.checking` and `RomRuntime.work(ctx)` itself, so nothing has to set `RomStatusHub.checking`; put `SyncWork.RomCheck` and `SyncWork.rom(live)` on `SyncActivity` for the NOW row and the notification.
  - Choices made here: a cancelled run waits for the next trigger; a game whose save could not be copied (ST10) is left out of every sync until a later copy works (`CloudPrefs.isUncopied`) and is a line of WAITING FOR YOU; a mode chosen in Options starts 2 s after the last step; what a whole good run left unsent becomes a line instead of endless dots; while something is still expected, another look after 60, 120, then every 300 s; a stopped run shows the plain cloud.
- Changed by the WP6 review (the calls for WP8 are the same), for 8 and 7b:
  - `saveCopied` and `stateWritten` must be the truth: false leaves the game out of every sync, true lets the file in the save folder go up as the newest. Call `onGameEjected` and `onGameSuspended` also when the mode is Off or no server is set: the mark of a failed copy is kept in every mode.
  - `onGameSuspended` may come later than 5 s after `onPause` (a slow card): it then starts the upload itself, without the service.
  - `onNetwork` may be called for every `onCapabilitiesChanged`: the same networks start at most one try a minute, and only while the server is away.
  - Any `SyncActivity` work of source CLOUD makes the cloud icon show dots, so end every token in a `finally`.
- As built in WP8, for the owner of `saves/cloud` and WP9:
  - `RomUi` also gets `onForeground` (once `start` has run), `onBackground`, `onNetwork` and `onGameEnded`. The VPN callback needs `setIncludeOtherUidNetworks(true)`.
  - `exportAfterSave` returns `ExportResult(failures, saveCopied, stateCopied)`. 
  - Open: `SaveNameCleanup.libraryJson` still takes the plain name from the file name, so a side-by-side disc set is offered no name cleanup (same as before).
- Changed by the final review (branch `onboard/final`):
  - The three old hooks are gone. `CloudUi.onLaunchStopped()` (game loader) after every launch that ends before its game: clears `pendingMeter`, `launchFlags` and the launch notes, and gives waiting triggers their turn. A core that never starts does the same after 60 s.
  - `onBackground(leaving)`: an eject or a sleep whose export still runs holds the service too (E2: power button right after the eject).
  - A game started without its folders (one was unreadable) reports its eject and sleep with `saveCopied = false` (true when only the states folder failed), so nothing of it is synced until a copy works.
  - `FolderCopies`: a private save or auto-state written after the folder's print was never copied. `importBeforeLaunch` keeps it over the older folder file, and asks (SAVE FOLDER) when the folder's changed as well. Before, the folder's older auto-state was resumed without a word, and with Share GBA Saves the older save too.
  - A copy that breaks off puts the older file back.
  - A question before a launch counts as "launching" for as long as it is open, not only 60 s.
- WP10 offers `SyncKeepAlive.hold/release`, `SyncNotifier.refresh()` and `SyncUploads.run: (() -> Boolean)?`; WP6 sets the last one.
- `RomUi`: `onForeground()`, `onNetwork()`, `onFoldersChanged()`, constructor argument `chooseRomFolder`.
- `RomTransferGate.gameLoaded` is added by WP7 and set by WP8.
- WP7 writes to `PullWanted` only through `add(platform, fileName)`.
- WP8 calls the network hooks from `raConnectivityCallback.onAvailable` and when a VPN appears in `onCapabilitiesChanged`; `startRaNetworkWatch` is called from `onCreate` (`:1512`); it first confirms that nothing skips it without a RetroAchievements account.

Rules for every agent: commit after each step with the no-reply address and `[skip ci]`; tick section 9; read Kotlin as a compiler would; run Checks by `workflow_dispatch` at the end of each round. Never push `build/test-apk-v2.2.2`, no release, no `versionName`.

## 9. Progress

- [x] Spec
- [x] WP1 save engine; [x] reviewed
- [x] WP2 policies and causes
- [x] WP3 names, binding, planner; [x] reviewed
- [x] WP5 server scripts (branch `onboard/wp5`; tested under pwsh 7 and Python on Linux, not on Windows)
- [ ] Round 1 Checks green
- [x] WP4 Python names (branch `onboard/wp4`)
- [x] WP6 cloud glue (branch `onboard/wp6`; `CloudAuto`, `CloudOwed`, pages and texts have JVM tests, the Android classes are compiled by Checks only; nothing run on a device); [x] reviewed (branch `onboard/wp6r`)
- [x] WP7 ROM glue (branch `onboard/wp7`; Android classes compiled by Checks only, nothing run on a device)
- [ ] Round 2 Checks green
- [x] WP8 wiring (branch `onboard/wp8`; pure parts have JVM and cargo tests, the Android wiring is compiled by Checks only, nothing run on a device); [x] reviewed (branch `onboard/final`)
- [ ] Round 3 Checks green
- [ ] WP9 docs
- [ ] Test APK built (owner's go), device list below done

Added by the states review (2026-12-22, after WP1 to WP5 and WP7 were finished):

- [x] WP1b save engine for states (branch `onboard/wp1b`); [x] reviewed
- [x] WP10 notification and keep-alive (branch `onboard/wp10`; JVM tests in Checks, not run on a device)
- [x] WP11 state engine (branch `onboard/wp11`; JVM tests, the trace with two devices in `CloudStatesTraceTest`; nothing run on a device); [x] reviewed (branch `onboard/wp11r`)
- [x] WP7b ROM side of T6 and T8 (branch `onboard/wp7b`; `RomNow` has JVM tests, the service, runner and page glue are compiled by Checks only; nothing run on a device)

## 10. Device playtest

A plain step by step version is in `PLAYTEST.txt`.

Back up the server's `slot-saves` first (`snapshot.bat`).

**New device**
1. Enter the server and login, choose an empty ROM folder, set Genesis to Auto-sync, Check Now. Games land in `genesis/` and appear on the Mega Drive shelf; their saves are there without Sync Now.
2. Check Now without a ROM folder: the page appears, and choosing a folder continues.
3. Launch a game the moment its download ends: it has its save, or the question comes.

**Latest saves**
4. Play and eject on A. Bring slot to the front on B: the save arrives, no button.
5. The same, but launch on B at once after opening slot.
6. Change one save on both devices: CHOOSE SAVES asks, nothing is replaced.
7. A two-disc PlayStation game without an m3u: eject on A, play on B.
8. Existing Manual install: asked once, not again.

**The exact moment** (two devices, note the time shown on screen in the game each time)
- a. Eject on A, wait for the check, start on B: same moment, no question, `Resuming from <A>`.
- b. Eject on A and press the power button at once. After a minute start on B: same moment, or the page says it is not here yet. Never an older moment without a word.
- c. Press the power button on A **in the game**, no eject. Start on B: same moment. Then wake A: it says B played on.
- d. Open slot on B and start the game within two seconds.
- e. Move on without an in-game save on A, eject: B still gets it.
- f. B in airplane mode: play and eject there twice; play and save in-game on A. B back online: it asks, nothing is replaced.
- g. New device: get a ROM, start it: save and moment are there. Another one: START WITHOUT, eject at once: A still resumes at its own moment.
- h. Two-disc game left on disc 2.
- i. Take a Polaroid on A: it is on B after the next return and launch.
- j. Icon: dots while something moves, slash in airplane mode at once, `!` with an open question, check only at the end. ROM arrow during a check.
- k. Notification: silent, no pop-up, gone after the upload; none over a game. On Android 13+ the permission question comes on the shelf, not in a game. Repeat b with "Don't allow".

**Trouble**
9. Airplane mode: synced game starts with a notice; a game with only a cloud save shows the page; B returns to the shelf.
10. Tailscale off: it connects by itself, or the page offers Open Tailscale. Try after Force Stop of Tailscale too.
11. Stop the server: page and texts name the server. Start it: slot syncs by itself within 5 minutes.
12. Turn Wi-Fi off during a big download, then on: it continues.

**ROMs**
13. Existing devices: Check Now after the update transfers nothing new.
14. `ws` folder on the device, `wonderswan` and `wonderswancolor` on the server: no duplicates either way.
15. Replace a ROM on the PC that an On demand system has: it updates. A new one does not download.

**PC**
16. `check-server.ps1`: compare each line with what you know.
17. Watchdog: end the Python process; suspend it (Resource Monitor); use the Stop shortcut. It comes back in the first two cases and stays off in the third.
