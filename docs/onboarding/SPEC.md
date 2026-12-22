# Turnkey sync: build spec

Written 2026-12-22 against `int/menu` 19b5a0ce. Spec only, no product code. `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `T/` = `android/app/src/test/java/fyi/slot/konkr/`. Line numbers are at that commit. "Verified" = read in the code; **nothing here was run on a device or on the owner's PC**. Kotlin is compiled only by the Checks workflow.

## 0. Theme and guarantees

Owner, 2026-12-22: *"I basically want everything as turnkey as possible all the time, so that when I boot up Slot or just like start Slot on any installed device, I always get the latest and greatest. Definitely for saves. ROM's a little less of a priority, but I still expect syncing to always work."*

What slot promises after this work:

1. **Saves.** Every start and every return to the front gets newer cloud saves without a button. In Automatic, no game starts on a possibly old save without slot saying so.
2. **ROMs.** Each start and return checks the server, continues an interrupted queue, retries network failures and shows what is wrong.
3. **Trouble is named.** No network, Tailscale off and server silent are three different messages. slot repairs what it can and retries by itself.

Never weakened: a save changed on both sides asks; nothing is overwritten unseen; the size, blank and fresh-start guards stay; no DELETE or MOVE on the server; no new dependency.

What "latest" means:

| Thing | Latest means |
|---|---|
| Save, Automatic | Pulled at start / return / network return, and checked again for the launched game |
| Save, Manual | Only two contacts slot makes on its own: G1 (save of a ROM just downloaded) and G2 (launch with no local save) |
| Eject and manual states | Same as saves (T7) |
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

`CloudUi`: `auto(trigger)` posts to `net`, at most one automatic run queued (AtomicBoolean). It replaces the body of `afterLibraryScan`. Save states: `states.afterSavesSync` after every run (T7).

**Races.** *Launch during a run:* `isPlaying()` is already true when a launch is queued, so the run stops between games. `LaunchBudget.lockWaitMs` goes from 15 % to 50 % of the budget, so the launch check normally outlasts the one request in flight. *Player's SYNC NOW:* existing lock; the automatic run reports BUSY and tries again in 5 s. *Mode changed while queued:* re-check `autoConfigured` in the task, as today.

### T6. The cloud icon tells the truth (owner, 2026-12-22 10:16)

*"Can we add some sort of save syncing status icon to reflect what's happening? That way when I go online, I know when it's done syncing saves."*

The icon exists (`CloudStatus.kt`: SYNCING, DONE, ERROR, UNREACHABLE, ATTENTION). Its DONE means "the last run worked", which is not enough. Belongs to WP6 (which also owns `saves/cloud/CloudStatus.kt` and `SlotStatusIndicators.kt`).

- **DONE (check) only when nothing is owed:** no run or push running, no retry scheduled, no *unsent* mark, no retryable `pull-wanted` entry, and the last run completed.
- While something is owed and a run is active or queued: SYNCING.
- While something is owed and the server or network is not there: UNREACHABLE, at once on network loss, never a stale check.
- At process start in Automatic: SYNCING from the first run, not hidden.
- After a run that follows UNREACHABLE (back online), one notice: `Saves are up to date`, plus the usual replaced-save and needs-choice notices. Not shown for ordinary starts and returns.
- With a game loaded the deferred run shows after eject.
- ROM downloads are not part of this icon.
- Pure rules with tests (`CloudStatusTest`): each state above, and a failed run never ends in DONE.

### T7. "Saves" means states too (owner, 2026-12-22 10:18)

*"When I say saves, I also mean states. Is that clear?"*

This section overrides any line in this spec that says otherwise. Correction: manual states (Polaroids) **already sync** since 3.0.19 (`docs/cloud-states.md` section 5: every one uploaded, newest 10 per game copied down). "Slots 1-9 stay by hand" and P6 were wrong.

With SYNC SAVE STATES on (default), every promise above covers both the resume state and manual states:

- **T1:** every automatic run that can have changed states runs the state sync too, not only full runs: start, return, network return, game ended, retry. A light run stays cheap (one listing per core; no local file read for unchanged games).
- **G1:** a downloaded game brings its resume state and manual states with its save. A game with states on the server and no save also counts.
- **G2:** `USE IT` brings the resume state made with that save; `START WITHOUT` takes none and uploads nothing over the cloud's.
- **T3:** a launch that could not check states is treated like an unchecked save.
- **T6:** the check needs no state upload or download owed either; held states (save question open) show ATTENTION, not DONE.
- **First run on a new device:** states come down without SYNC NOW.

Unchanged limits: nothing arrives during play; a resume state only goes with its own save and core; manual states need the same ROM; both sides changed asks; apps slot only launches (N64, Saturn, PS2, PSP, Dreamcast) have none; shared GBA saves skipped.

Owner of this work: WP6, which also owns `saves/cloud/CloudStates.kt`, `CloudStateSlotSync.kt` and `saves/cloud/android/CloudStates*Ui.kt` and their tests. Opus review.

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

Known effect: a patched ROM may not load an old eject state. The existing fallback applies (starts from the save, offers the previous state).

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

BUILD NOW: G1, G2, F1, F2, T1 to T5, B1 to B3, S1, S2. A1 is part of T2.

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

C2, C3 and C4 replace earlier defaults (first-sync plan prompt, wait OFF, D3 "nothing downloads until asked"). Update `01-decisions.md` and `saves-decisions.md` in WP9, quoting his message.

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

**`CloudKnownTest`, `PullWantedTest`**: round trip, damaged lines, failed listing keeps, 404 removes, account change clears, disc sets match, 7-day expiry.

**`CloudPrefsTest`, `CloudPagesTest`, `CloudUiLogicTest`**: defaults for fresh, untouched and explicit installs; preset; exact words, order, start row and B of the new pages.

**`LibraryGamesTest`**: disc set and launch give the same stem; m3u unchanged; a PS2 CHD is not a save game.

**`RomSystemsTest`**: equals `systems.json`; no name in two shelves; none in `RomLibrary.OTHER_SYSTEM_DIRECTORIES`; every disc-system name is recognised by its `Systems.is…Folder` (PSX: by none).

**`RomFolderBindingTest`**: exact wins over alias; alias used once; own folder with main and sub-folder; main kept when a sibling appears; new main only on a complete listing; no second server folder.

**`RomSyncPlanTest` additions**: all existing tests unchanged; the `ws` case gives no transfer in either direction; server rename gives no transfer; removed-here carried over; ELSEWHERE before removed-here; different content is NEEDS_YOU; On demand updates but does not download or rename; Off does nothing.

**`RomQueueTest` additions**: retry only network failures, at most 5; space pause lifted; player's pause kept; old queue file loads.

**Python**: `test_watchdog.py` (healthy on 401, hung, no loop, foreign program on the port, stopped flag, repair limit, dry run; process and clock faked); alias tests in `test_slot_roms.py` and `test_romsync_common.py`; the two `romsync_common.py` are identical.

**PowerShell** (new Checks step, `pwsh` on the runner): parse every `.ps1` in `tools/save-server` with `[System.Management.Automation.Language.Parser]::ParseFile`; run `check-server.ps1 -FixtureDir` on an all-good, an all-bad and a German fixture. `pwsh` is not installed in this workspace, so an agent must install it or rely on Checks, and say which.

**Rust**: no change expected. Run the existing suites once at the end.

## 8. Work packages

One branch and worktree each, from `int/menu`. Nobody edits a file another package owns in the same round. Save-critical packages get an Opus review before the next round.

| WP | Content | Owns | Round | Model |
|---|---|---|---|---|
| 1 | Save engine: A1, T1 engine part, `pullMissing`, `CloudKnown`, `PullWanted`, B2, lock wait | `saves/cloud/CloudSync.kt`, `CloudPrefs.kt`, `CloudGuards.kt`, new `CloudKnown.kt`, `PullWanted.kt`; their tests | 1 | Sonnet, **Opus review** |
| 2 | Policies and causes | new `AutoSyncPolicy.kt`, `RomAutoPolicy.kt`, `Reach.kt`; `WebDavApi.kt`, `WebDavClient.kt` (`unresolved` only); tests | 1 | Sonnet |
| 3 | Names, binding, planner (F1, T5) | new `RomSystems.kt`, `RomFolderBinding.kt`; `RomSyncPlan.kt`, `RomSyncState.kt`, `RomCleanUp.kt`; tests; `vectors/systems.json` | 1 | Sonnet, **Opus review** |
| 4 | Python names | both `romsync_common.py`, `slot_roms.py`, `check_vectors.py`; tests | 2 (needs 3's vector file) | Sonnet |
| 5 | Server scripts (S1, S2) | rest of `tools/save-server`, `checks.yml` | 1 | Sonnet |
| 6 | Cloud glue and pages: G1, G2, T1 to T3 | `saves/cloud/android/*`, `CloudPages.kt`, `SaveUi.kt`, new `net/TailscaleWake.kt`, `AndroidManifest.xml`; tests | 2 (needs 1, 2) | **Opus** |
| 7 | ROM glue and pages: F1 wiring, F2, T4 | `roms/android/*`, `RomQueue.kt`, `RomTransfer.kt`, `RomPages.kt`, `RomUiText.kt`, `RomSyncPrefs.kt`, `ServerLibraryModel.kt`; tests | 2 (needs 2, 3) | Sonnet |
| 8 | Wiring: B1, B3, triggers, `LaunchGo`, folder picker | `MainActivity.kt`, `AndroidSaves.kt`; `LibraryGamesTest` | 3 (needs 6, 7) | Sonnet, **Opus review** |
| 9 | Docs (three levels), decision pages, changelog, RESUME, toast inventory | `docs/**`, `CHANGELOG.md`, `RESUME.md`, server and CLI READMEs | 4 | Haiku, Opus check |

Every round must compile on its own: packages 1 to 3 add parameters with defaults and keep the old entry points (`hasCloudSave`, `refreshCloudFlags`, `romFolderFor`, `ROM_SLOT_SYSTEMS`) until package 6 or 7 stops using them.

Agreed between packages:

- `CloudUi`: `onForeground()`, `onBackground()`, `onNetwork()`, `onGameEnded()`, `onLibraryReady(changed)`, `beforeLaunch(...): LaunchGo`. All return at once except `beforeLaunch`.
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
- [ ] WP4 Python names
- [ ] WP6 cloud glue; [ ] reviewed
- [x] WP7 ROM glue (branch `onboard/wp7`; Android classes compiled by Checks only, nothing run on a device)
- [ ] Round 2 Checks green
- [ ] WP8 wiring; [ ] reviewed
- [ ] Round 3 Checks green
- [ ] WP9 docs
- [ ] Test APK built (owner's go), device list below done

## 10. Device playtest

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
