# Turnkey sync (slot AJ 3.2.0)

slot syncs by itself: saves and save states when it starts, comes back or regains a network, and ROMs on the same occasions. This page has three levels, **Plain**, **Engineer** and **Deep**. The build spec is [onboarding/SPEC.md](onboarding/SPEC.md); the new and changed messages are listed in [turnkey-notices.md](turnkey-notices.md).

**Status.** Released as 3.2.0 after the owner played the 3.1.0-test15 build and approved it; which playtest steps were covered is not recorded. The server PC scripts have not been run on Windows. The pure parts have JVM, Python and cargo tests. The Android classes are compiled by CI (the Checks workflow) only. test14 has the fixes for the independent review in [onboarding/REVIEW-turnkey.md](onboarding/REVIEW-turnkey.md) (7 high, 11 medium). A two-device trace (eject on A, launch on B, eject on B, launch on A) with the real save-folder, save and state code on a fake folder and server ran without a question for a save folder, Share GBA Saves and private storage, also right after an update from test13 data. test15 has the fixes for the 16 short LOW items of that review, and a review of those fixes (`fix/low-review`). The server scripts were tried under PowerShell 7 and Python on Linux, not on Windows. The playtest list is section 10 of the spec, with a step by step version in [onboarding/PLAYTEST.txt](onboarding/PLAYTEST.txt).

---

# Level 1: Plain

## What changed
You should not have to press Sync Now any more.

- **Saves and save states come to you.** slot gets newer ones when it starts, when you return to it and when the network comes back. It sends yours when you eject, and also when you put the handheld to sleep in the middle of a game.
- **Eject here, carry on there.** The goal is that pressing A on a second device puts you at the exact moment you left the first one. When slot knows there is a newer moment that it cannot give you, it says so before the game starts.
- **New setups sync by themselves.** If you already use Manual, slot asks once: **KEEP SAVES IN SYNC?** Either answer is kept.
- **A failed copy to your save folder does not roll you back.** If a save or the eject state never reached the folder (card full or out, access lost, or Android closed slot first), slot keeps its own newer one the next time. If the folder's file changed in the meantime too, the **SAVE FOLDER** page asks which to use.
- **A downloaded game brings its save** with it.
- **ROM Sync keeps going.** It checks when slot starts or comes back, carries on an interrupted download, and retries after network trouble or when space frees up. A system set to **On demand** now updates the games you already have; new games still wait for you.
- **Other folder names work.** A server folder called `genesis` or a device folder called `megadrive` is understood as the Mega Drive, and so on for other systems. Nothing on the PC is renamed.

## What you notice
- **The cloud icon tells you where things stand.** Dots mean something is moving or about to. A check means nothing is owed. A slash means the server can't be reached, a cross that something failed, an exclamation mark that something waits for you, a plain cloud that something is not sent. The ROM arrow also shows while ROM Sync is checking.
- **A NOW line** on the Cloud Saves and ROM Sync pages says what is being sent or fetched.
- **WAITING FOR YOU** on the Cloud Saves page lists what slot can't settle alone, each with its reason.
- **One silent notification** while slot finishes sending after you leave it. No sound, no vibration, no pop-up. On Android 13 or newer, Android asks once whether slot may show notifications; this comes on the shelf, never during a game. Uploads are still attempted if you say no.
- **Three different messages for trouble:** no network, Tailscale not connected, and server not answering. For Tailscale, slot asks the Tailscale app to connect.
- **Some new questions at launch,** only when something is at stake: the cloud has a save and this device has none, a newer moment has not arrived, both devices moved on, or the state was made with another version of the ROM. If the save itself has two versions, slot says so before the game starts; you can go back and choose, or start anyway.
- **An older copy never replaces a newer cloud save by itself.** If a save is missing from your save folder and slot only has its own, possibly older, copy, it asks. The same when the file there is only half written.
- **A copy is kept of what is set aside.** RESUME WHERE YOU LEFT OFF leaves the folder's save beside yours with `.folder-` and the date in its name. If another emulator played on and its save and state are used, slot keeps its own older save in its private storage.
- **A game that left the shelf still counts.** If its last save was never sent (you changed the core, or moved the ROM), WAITING FOR YOU says so.
- **CANCEL SYNC stays cancelled.** slot does not start again by itself a minute later. The icon is the plain cloud while something is unsent. A new eject, a network change, coming back to slot, or leaving it sends it.
- **The check mark is stricter.** After a sync that failed, one game's upload working does not bring the check back; a whole sync does.
- **With Sync Save States off,** slot asks before a newer cloud save replaces play that only exists in this device's save state (you played on without saving inside the game). It does not ask when you only opened the game and ejected it within a minute.
- **A states folder slot has not used for a game before** (a newly chosen one) asks once if its state is another one than slot's and nothing says which is newer.
- **A game's clock** (Pokémon Gold, Silver, Crystal) is no longer set back when its copy to the save folder had failed.

## What does not change
slot still asks when a save changed on both sides. It never deletes or renames anything on the server. The guards against blank, tiny and fresh-start saves stay.

## Limits
- **Nothing is device-tested.**
- **A device with no connection after you eject can't tell the others.** They cannot know a newer moment exists. When it is back online, its upload asks if both sides changed.
- **If Android closes slot completely before it has sent,** the upload waits until you next open slot on that device. Sending from the background after that is not built.
- A crash or power loss in the middle of a game, without sleep, loses that moment.
- Android or the handheld's firmware may stop slot at screen off. This has not been tested on KONKR, AYN or Retroid devices.
- Asking Tailscale to connect is best effort. slot cannot sign in for you or approve the VPN the first time.
- PSP, PS2, N64, Saturn and Dreamcast games run in other apps, so slot does not sync their saves. Link sessions and shared GBA saves have no synced state.
- On a second device that uses the other emulator core for a system (mGBA or gpSP, for example), the save and state are not found. slot tells you when it sees a state for the other core.

## On your PC
The server folder has a **watchdog** that restarts a frozen or missing server, and `check-server.ps1`, which only reads your PC's settings and prints what to fix. Neither does anything until you install or run it. Compare with the files in your live server folder before copying, and back up `slot-saves` first (`snapshot.bat`). See [tools/save-server/README.md](../tools/save-server/README.md).

---

# Level 2: Engineer

## Words
- A **save** (`.srm` and sometimes extra files) is what the game itself writes to cartridge memory.
- A **save state** is a snapshot of the whole emulated machine. It contains the save memory, so loading one over a different save rolls that save back. A state is therefore only taken together with the save it was made with.
- The **eject state** is the state slot writes when you leave a game. **Polaroids** are the states you take by hand.
- The **base** is the content hash both sides had at the last successful sync. Comparing local, remote and base is a three-way merge: one side changed means copy it across, both changed means ask.

## Shape
Deciding *when* to run is separated from doing the work.

| Layer | What | Android classes |
|---|---|---|
| Policy | `AutoSyncPolicy`, `RomAutoPolicy`: events in, "run now" or "run in N ms" out | none |
| Scheduling | `CloudAuto`: owns the one timer and the background hold | none |
| Facts to UI | `CloudOwed`, `CloudStatusMachine`, `SyncActivity`: what is owed, which icon, which line | none |
| Engines | `CloudSync` (saves), `CloudStates` (states), `RomSyncCore` (ROMs) | ROM core only |
| Glue | `CloudUi`, `CloudStatesUi`, `RomUi`, `MainActivity`, services | yes |

The same facts feed the icon, the NOW line, WAITING FOR YOU and the background uploads, so they cannot disagree.

## Saves
- **Light and full runs.** A full run reads every game. A light run lists each core folder on the server once and reads only games whose listing differs from the base, or that are marked *unsent*. The first good run of a process, a changed library and every 6 hours are full.
- **Retry** is a back-off (5, 15, 30, 60, 120, then 300 s) while slot is in front. A network return restarts it. With no network there is no timer.
- **Unsent marks** survive a restart, like a tiny outbox that records *which* game, not a copy of the data.
- **Time-of-check to time-of-use.** A download is planned, then the local file is read again right before writing. If it changed, the pull fails instead of overwriting.
- **A private mirror that was never uploaded** blocks an automatic pull; the launch asks.
- **CANCEL SYNC is a result of its own.** It sets no retry timer and no later look. The next event (eject, sleep, network change, return, leaving slot) starts over. Leaving slot always sends what is unsent, whether the cancelled run had ended by then or not.
- **One screen, one scheduler.** If Android makes the screen again inside the same process (a language change), the new one retires the old scheduler and engines, like an account change does: the old ones record nothing more, and a request of theirs that is under way stops at its next step. What they had not sent is still marked unsent on disk, and the new screen's first run sends it.

## The save folder is a copy
slot plays on a private working copy and copies it to your save and states folders afterwards, like a write-back cache. That copy can fail, or never run. The folder then holds an older file, which must not be taken for the newest one.

- slot already keeps a small *print* (a content hash) of what it last saw in the folder. No new record was added: a private file modified after its print was never copied.
- Folder file still as slot last saw it (or half written): slot's own is kept. Folder file changed too: **SAVE FOLDER** asks.
- A copy that breaks off puts the older file back.
- If a folder can't be read at launch, the game starts on slot's own files. Cloud Saves is told at eject and sleep that the save was not copied, so it is not synced until a copy works.
- The game's clock file (`.rtc`) follows the same rule.
- A states folder slot has not seen the game in (first use, another folder chosen) has no print. If its state is another one than slot's, and nothing says which is newer, **SAVE FOLDER** asks once for that game.

## States: the hand-over between two devices
1. At eject or sleep, device A first records "a state is owed", then writes a small announcement file (`.next`) on the server: "a state with this hash is coming".
2. It uploads the save, then the state. A state is never uploaded ahead of its save.
3. Device B, at launch, compares the server's state, the announcement and its own. It takes a newer one that goes with its save, or says that one exists and is not here yet. "Not checked" is its own answer and is never reported as "up to date".
4. If only state play happened on one side and the other side's save would replace it, the save is treated as changed on both sides and slot asks.
5. With **Sync Save States off** nothing of a state goes to the server, but rule 4 still holds for this device: each eject notes locally whether its state came with a new save. If not, and the game was open for a minute or more, a newer cloud save asks first.
6. A device recognises its own announcement after slot was installed again by a hashed install tag in the announcement, so it does not wait for a state that it can never send.

Ordering matters because Android can stop a background app between any two requests.

## Staying alive after leaving
Android may freeze a backgrounded app's threads. slot starts a foreground service from `onPause` (the only moment an app targeting 31 or newer may), which requires a notification. It does no work itself; it keeps the process and Wi-Fi awake, for at most 10 minutes. What is left is handed to a one-shot `JobScheduler` job, which can only send while slot's process is still alive.

## Unreachable server
`Reach` sorts "no answer" into three causes: no Wi-Fi, cellular or Ethernet; a `ts.net`, `100.64.0.0/10` or `fd7a:115c:a1e0::/48` address with no VPN up or a name that does not resolve, or a one-word name (MagicDNS, like `gaming-pc`) that does not resolve (Tailscale); or a silent server. This only chooses the words and whether Tailscale is asked to connect; it allows nothing: plain http stays refused except to the device itself. An HTTP answer such as 401 or 500 is none of these and keeps its own text. For Tailscale, slot sends the app's `CONNECT_VPN` broadcast, which Tailscale does not document for other apps.

## ROMs
- Same policy shape as saves: a pass at start, at return after 10 minutes, at network return when there is a reason, and 1, 5, 15, 30 minute retries.
- A listing from cache no longer counts as "checked", so a server outage does not postpone the next check by 6 hours.
- A check that was due but not allowed (Wi-Fi Only, Only While Charging, Pause) stays due for the next return, network change or eject.
- A request from the PC (get these games) plans with the stored listing only if it is at most 5 minutes old; otherwise it fetches one. That is at most one extra listing per 5 minutes.
- Files that failed on the network go back into the queue, at most 5 times. Space pauses lift when room appears. A pause you chose stays.
- **Aliases.** Several folder names map to one *shelf*. The server's folder name remains the file's identity, so nothing is migrated. The planner looks for the same file in sibling folders before downloading or uploading, which stops duplicates.

## Trade-offs
- A light run can miss a change made outside slot until the next full run.
- Announcements are advisory: they can be lost, and they can only say what a device managed to send.
- Taking a newer state without asking (when it goes with the save) is faster, and the replaced one is kept.

---

# Level 3: Deep

Paths below are under `android/app/src/main/java/fyi/slot/konkr/` unless written otherwise. "ST", "T", "G", "B", "F", "E" numbers are the spec's.

## 3.1 Files and classes

| File | Holds |
|---|---|
| `saves/cloud/AutoSyncPolicy.kt` | `Trigger`, `Result`, `Next`; constants `RESUME_GAP_MS` 30 s, `FULL_AGE_MS` 6 h, `BUSY_MS` 5 s, back-off 5/15/30/60/120/300 s |
| `saves/cloud/android/CloudAuto.kt` | scheduling, `BACK_MS` 5 s, background retries 5 s and 15 s, `NUDGE_MS` 60 s, later looks 60, 120, then 300 s, `AFTER_GAME_MS` 1.5 s |
| `saves/cloud/CloudSync.kt` | `syncChanged`, `pullMissing`, `pushSnapshot`, `noteUnsent`, `stateHold`, `CloudMarks`, mirror hold, stored first-sync flag |
| `saves/cloud/CloudStates.kt`, `CloudStateSlotSync.kt` | state engine, `StateMeta`, `StateLaunch`, `StateNeed`, `StateOwed`, index |
| `saves/cloud/CloudOwed.kt` | `CloudOwed.of(facts)`, `WaitItem`, `AutoResults`; `ANNOUNCED_MS` 10 min |
| `saves/cloud/CloudStatus.kt`, `CloudActivity.kt` | `CloudStatusMachine.indicator`, `CloudNow.line`, transfer names |
| `saves/cloud/CloudKnown.kt`, `PullWanted.kt`, `Reach.kt` | games known to have a cloud save; downloaded games waiting for one; causes |
| `saves/cloud/CloudPrefs.kt` | `firstSyncDone`, `autoAsked`, `startTailscale`, `resetPending`, `uncopiedGames`; Wait for Cloud Check now defaults to on |
| `FolderCopies.kt` | whether a private save or auto-state ever reached its folder (`writtenSince`, `StateUse` FOLDER / OWN / ASK) |
| `net/TailscaleWake.kt` | `CONNECT_VPN` broadcast, `AutomationActivity` (only after a row press), `TailscaleLimit` |
| `roms/RomSystems.kt`, `RomFolderBinding.kt`, `RomAutoPolicy.kt`, `RomNow.kt` | alias table, server-to-device folder binding, ROM policy, NOW line |
| `sync/SyncActivity.kt`, `sync/android/*` | one line of 48 characters; `SyncNotifier`, `SyncKeepAliveService`, `SyncUploadJob` |
| `tools/save-server/watchdog.py`, `check-server.ps1`, `make-watchdog-task.ps1` | server side |

## 3.2 Formats

**Server.** New file only:
```
slot-saves/_states/<Core>/<stem>.state.auto.next   StateMeta text with etag=-  (announcement; test23: conditional PUT, If-Match or If-None-Match: *, the server answers 428 to anything else)
```
The announcement ends with `install=<24 hex>` (`DeviceTag`): a SHA-256 of `ANDROID_ID` and the package name, cut to 24 digits. `ANDROID_ID` needs no permission, is per device, Android user and signing key, and stays the same when slot is installed again; only the hash leaves the device, to the player's own server. A build signed with another key, or a device after a factory reset, has another tag and is treated as another device, as before. Two devices that report the same `ANDROID_ID` (cloned firmware) would take each other's announcements for their own: the launch then does not wait for the announced state, and takes or asks about it once it is on the server. An announcement with this device's own tag is never "another device's". Without a tag (an older build) it counts as another's, as before. A withdrawn announcement holds `slot-state-next none`, which parses as none. Old builds and `prune_versions.py` ignore the name. Sidecar `slot-state-meta 1` gains an optional `disc=<n>` (from 0); `rom=` is now written for eject states too, from the identity cache only.

**State index** (`filesDir/SaveCloud/states/index.tsv`), tab-separated, new record types beside the old `B P H U N D Q M`: `S` unsent eject state, `V` unsent manual states, `R` newer state known on the server, `O` own announcement, `W` started without a state, `Z` own sleep snapshot, `A` left alone (LEAVE IT), `K` disc, `C` cached sidecar, `G` slot-file hash, `T` (only with Sync Save States off) the state that came with its save. Lines of a type a build does not know are skipped.

**Other private files.** `filesDir/SaveCloud/pull-wanted.tsv` (`shelf, lower-case file name, added ms`, kept 7 days while unmatched), `filesDir/SaveCloud/known.tsv` (`core, stem`), and a `P` line for *unsent* in the save engine's mark file.

**ROM.** `auto_retries` on a queue item; prefs `last_fail_ms`, `last_fail_cause`, `own_dir_<shelf>`; `docs/rom-sync-spec/vectors/systems.json` binds the Kotlin and Python alias tables.

**Suspend event** (`crates/slot-android/src/runtime.rs`): `"suspended": true` and `"state": <eject_save>`, not for a Link session.

## 3.3 Triggers and hooks

| From `MainActivity` | Saves and states | ROMs |
|---|---|---|
| `onResume` | `cloudUi.onForeground()` | `romUi.onForeground()` once started |
| `onPause`, after the suspend export is queued | `cloudUi.onBackground(leaving)` (holds the service, also while the export of an eject or sleep still runs) | `romUi.onBackground()`; `RomTransferGate.gameLoaded = nativeIsPlaying()` |
| save-flush drain, `"exited": true` | `cloudUi.onGameEjected(uri, core, stateWritten, saveCopied)` | gate cleared |
| save-flush drain, `"suspended": true` | `cloudUi.onGameSuspended(...)` | |
| game gone | `cloudUi.onGameEnded()` | `romUi.onGameEnded()` |
| launch ends before its game (BACK, cancelled question, error), on the game loader | `cloudUi.onLaunchStopped()`: drops `pendingMeter`, `launchFlags` and the launch notes, gives waiting triggers their turn | `romUi.onGameEnded()` |
| launch that has not reached PLAYING when the 60 s window ends (`LaunchWindow.busy`) | `cloudUi.onGameEnded()` | `romUi.onGameEnded()` |
| scan finished (`libraryReady`, B1) | `cloudUi.onLibraryReady(changed)` | |
| network and VPN callbacks | `onNetwork()`, `onNetworkLost()` | `romUi.onNetwork()` |
| folder picker | | `romUi.onFoldersChanged()` |
| idle shelf | `cloudUi.onShelfIdle()` (asks KEEP SAVES IN SYNC?, then creates the channel) | |
| launch | `restoreOnLaunch`, `cloudUi.beforeLaunch`, `cloudUi.states.beforeLaunch`; `LaunchGo.BACK` stops the launch | |

A check or question before a launch counts as "launching" for as long as it runs or is open (`launchStep`), past the 60 s window. So does a core that is still being started: the engine starts it inside a frame, the GL thread notes when it entered the frame (`frameSince`), and a frame that began within the window and has run 2 s or more (`LONG_FRAME_MS`) keeps the window open until it returns. A slow frame that begins after the window (a stall on the shelf after a launch that never reached PLAYING) does not.

The VPN callback watches `TRANSPORT_VPN` with other apps' networks included, because Tailscale can leave slot out of its tunnel.

**CANCEL SYNC.** `AutoSyncPolicy.Result.CANCELLED` gives `Next.None` from `ended` and `exitPushEnded`. `CloudAuto.halt()` sets `cancelled` and drops the retry timer and the later look; `lookAgain` and `sendOwed` do nothing while it is set. It is cleared by `start`, `ejectBegan`, `slept`, `changed`, `handRunEnded` and `onBackground`. It is only set while slot is in front: a cancelled run, eject upload or SYNC NOW whose end arrives after `onBackground` does not stop the send of what slot left behind. A run started in the background that ends CANCELLED gets no quick retry and no upload job. `OwedFacts.cancelled` shows no dots and `notSent` (the plain cloud) for what is unsent.

**One screen (`CloudUi.supersede`).** `CloudUi.init` retires the `CloudUi` made before it in the same process: `CloudAuto.retire()` (timers cancelled, pacer shut down, hold released, every entry point a no-op), `CloudSync.retire()` and `CloudStates.retire()` (ST11: no base, mark, install or PUT after it returns; a PUT already on the wire can still land, and the next run of the new engine finds the same content there and records it), and no engine of the old one is made again. `CloudAuto.close()` (onDestroy) cancels its timers and the pending background send and shuts the pacer down: the game loader is gone by then, so no run could start. Marks on disk are untouched in both cases.

**Sleep (ST9):** `CloudAuto.onBackground` holds the service at once, sends after `BACK_MS`, and cancels if slot returns first. While the copy of an eject or sleep still runs (`leaving`, asked every second), nothing is decided: a slow card can take longer than `BACK_MS`, and the hold and the job must cover the uploads that follow.

**Modes.** AUTOMATIC: everything. MANUAL: Sync Now, G1 (save and eject state of a game just downloaded) and G2 (launch with no local save); ejects only record *unsent*. OFF: no requests; a failed copy to the save folder is still remembered.

## 3.4 State rules ST1 to ST12

| Rule | What it does |
|---|---|
| **ST1** | An owed state is remembered (`S`) on the game loader at every eject or suspend that wrote one, with the pair (state sha, save sha), before any mode, lock or playing check. Every run looks at marked games. |
| **ST2** | A state goes up only with its save: `CloudSync.stateHold` holds it while the game is *unsent*, or a pairing file (`.srm` and extras, not `.rtc`) is not at its cloud base or is missing here while the server is known to have one. It covers START NEW ANYWAY, failed save uploads and unanswered questions. |
| **ST3** | States follow every run: `CloudStates.syncChanged(library, touched)`, one listing of `_states/<Core>` per core. A game is read only if its ETag differs, it is marked, an upload is pending, its save just moved, or an unknown manual state is listed. Eject states first, newest first. |
| **ST4** | Save and state count as one thing: `sides(game, askServer)` gives `localAhead` and `cloudAhead`. A pull over state-only play, or a push over the cloud's, asks `ConflictReason.STATE_AHEAD`. With no save here and state play here, nothing is pulled and the launch decides. `cloudAhead` unknown lets the save go, and the cloud state is kept as `.a-` before replacement. |
| **ST5** | The launch check returns a `StateLaunch`: `UpToDate`, `Newer` (taken without a question, C12), `NotHere` (`ANNOUNCED`, `UPLOADING`, `NOT_DOWNLOADED`), `Both`, `OtherRom`, `NotChecked`. It waits up to 5 s for the lock, has at least 2 s of its own, and up to 15 s to download. B and a timeout decline nothing. |
| **ST6** | G1 and G2 bring the eject state in every mode but OFF, also while the first sync is open (`pullFor`). USE IT takes the paired state without a second question; START WITHOUT takes none. |
| **ST7** | In AUTOMATIC, an eject or sleep announces the state first (`.next`). It is settled by the sidecar's sha or a newer state file by server time, and ignored after 14 days. An announcement newer than 10 minutes counts as *owed*; older, it is a line in Help. |
| **ST8** | The sidecar records disc and ROM. Installing also writes `Saves/<rom id>.disc`. A state from another ROM version is not taken by itself. |
| **ST9** | Sleep or Home without an eject uploads save and state after 5 s (`pushSnapshot`, upload only, allowed with a game loaded). This install's own snapshot is replaced without a `.a-` copy. Back in the game, slot. looks at the save and the state and asks when another device moved on (3.3.0: `cloud-saves.md`, section 12, S1). |
| **ST10** | A failed copy to the save folder or states folder is reported (`ExportResult`, `saveCopied` / `stateCopied`); no pairing. A save that was not copied also leaves the game out of every sync (`uncopiedGames`) until a later copy works. A game started without its folders (`folderlessGames`) reports eject and sleep with no state, and `saveCopied = false`; it is `true` when there is no save folder and only the states folder failed. |
| **ST11** | `CloudStates.retire()` on account change: no base, mark or install afterwards; `incoming/` is tied to the account. |
| **ST12** | Manual states run with light and full runs; sidecars and slot hashes are cached. Discs without a ROM identity upload but are not taken by themselves (GET IT ANYWAY in Cloud Copies). |

With SYNC SAVE STATES off there is no state request, owed mark or announcement. An eject or sleep only notes on this device whether its state came with a new save (`noteWithSave`, `T`). When it did not, the game was played on from a state alone, and a newer cloud save asks `STATE_AHEAD` before it replaces the save here. A state that came with its save does not ask, although it may hold play after the last in-game save: asking then would mean a question at every hand-over. States from before this note do not ask either, until the next eject.

A game that was only opened and ejected is not "played on": `CloudStatesUi.beforeLaunch` calls `CloudStates.noteLaunch` after the save check (states off only), which keeps in memory when the sitting began (`System.nanoTime`, which stands still while the device sleeps) and whether the state was already ahead (`localAhead(off)`). At the eject or sleep, a sitting under `StateLimits.BRIEF_SITTING_MS` (60 s) that began from a state that was not ahead writes `T` with the new state, as if it had come with its save. Anything else is as above: a sitting whose launch this engine did not see (slot restarted, the account changed), one that began ahead, or one of 60 s or more. What can be set aside without a question this way is under a minute of play; the state from before the launch is in the autosave backups (`keepAutosave(game, "launch")`). Cost: with states off, each save pull or push of a game now stats its state and reads its save files once (`sides`); the state itself is hashed only when it is not the one last hashed. A state that can't be read then holds the pull back with an error, as with states on.

## 3.4a Folder copies that never arrived
`importBeforeLaunch` with `FolderCopies`:

- **Test.** `writtenSince(own, print)`: both files exist, and `own` is not the file the print names. Line 3 of a print is `own=<mtime ms> <size> <name>` (`FolderCopies.mark`), taken before the private file is read for the copy, or after the folder's file replaced it. Compared for equality, so a device clock that was set back, or an eject that ends during the copy of the one before, hides nothing. `own=kept`: the player chose RESUME WHERE YOU LEFT OFF and slot's own is still to be copied (it always counts as newer, also with Share GBA Saves). A new `.gen-` export counts as newer than a print of another file. Prints from earlier versions have no line 3: then `own.lastModified() > print.lastModified()`, as before.
- **Prints.** For states `syncPrint(...)` of `.state.auto`; without a states folder `<stem>.state.auto.slot` next to it, while the file in slot's own folder is still the one it describes (after a cloud state was put there the times decide). The import for the native side has `<rom id>.import`. `own` is the active export.
- **Auto-state.** `stateUse(same, unchanged, readable)`: the folder has that very state: FOLDER. It has what slot last saw, or is not a whole state: OWN (the older import file is deleted, so the native side resumes slot's own). Otherwise: ASK.
- **A folder not seen before.** Without a print for this states folder, `unseenStateUse` decides: the very same state, or one the player chose in the folder question (print `<name>.chosen`), a restore or the cloud put there: FOLDER. A copy of one slot knows (its own older one from `States/<Core>/`, or what the folder before this one had): by `writtenSince`. Half a state: OWN. Anything else, or slot's own was never copied anywhere: ASK. No question when no state would resume anyway.
- **Clock.** `.rtc` has a print too (written by `writeSaf` and by the import; none before test15: then the folder's clock is used as before, once). slot's own is kept, and copied again at the launch, when the folder still has the one slot last saw and the save in use is slot's. Otherwise the clock goes with the save, and an uncopied one is kept in `FolderBackups/`.
- **Save.** `saveUncopied` = there is a print, the private save differs from it and was written after it (with Share GBA Saves it must also differ in RAM from the shared journal). `folderSaveAction(..., uncopied)` then gives KEEP_SLOT_SAVE if the folder is unchanged, also with shared saves, and ASK if it changed. KEEP_SLOT_SAVE also keeps the private `.rtc`.
- **Question.** The existing SAVE FOLDER page, also when only the auto-state is in doubt. USE THE FOLDER'S SAVE first stages slot's own state as `Saves/RetroArchBackups/<rom id>.<core>.<ms>.slot.state.auto`. RESUME WHERE YOU LEFT OFF backs up the folder's state there, and a changed folder save stays beside as `.folder-<stamp>`. This also holds when slot's save did arrive and only the state did not: whenever slot's own state resumes or may resume (`stateUse` is not FOLDER), a changed folder save is asked about (`bringsItsSave`), and USE THE FOLDER'S SAVE keeps slot's in `FolderBackups/`. A folder state that is only half there is never the reason to take the folder's save without asking. When both changed outside slot after a good copy, they are used without a question, and slot's older save goes to `Saves/FolderBackups/<core>/<stem>.<ms>.srm` first.
- **Adopt markers** (restore, import, cloud download) do not skip the question while `saveUncopied` or the state is not FOLDER.
- **Writes.** An empty folder `.srm` or `.state.auto` is ignored. A folder `.srm` that is only the beginning of slot's own save (`FolderCopies.cutOff`: slot was ended during the copy) is not offered either: slot's is used and copied again at that launch, unless the adopt marker says that a restore or a download put exactly this file there (a real save can be shorter); with Share GBA Saves a cut-off mirror no longer stops the mirroring. A `.state.auto` that is damaged (`RetroArchCompression.isDamaged`: truncated, zeros, or an RZIP v1 chunk that does not unpack) no longer stops every later copy: it is kept as `Saves/RetroArchBackups/<core>/<file>.<ms>.damaged` and replaced. A format slot does not know is still never replaced. An empty `.rtc` no longer stops the import. A save over the size limit is a reported failure, not a silent skip. A write that throws or fails verification puts the old bytes back, or deletes the new file.
- **Unreadable folder.** `dropOlderImport` removes an earlier import when slot wrote its own state since (by the import's print).

## 3.4b States: fixes from the review (REVIEW-turnkey.md)

- **H2, a state is never tied to a save by its file time.** RESTORE AUTOSAVE and UNDO CLOUD STATE make an old moment look new. It was sent as "made with the save of now", and another device took it without a question. The save of a state is now only what an eject, a sleep or a taken cloud state noted (`CloudStates.side`). A state without a note stays on its device: it is not uploaded, and when the cloud has another one that goes with the save, slot asks (TWO SAVE STATES, Choose Saves). KEEP THIS DEVICE then keeps it here without sending it, and the confirmation says so (`sendable`). RESTORE AUTOSAVE is noted in the same step on the game loader (`noteRestored`).
  - *First start after the update:* states whose eject was noted (every eject since 3.0.18 with cloud sync and Sync Save States on) behave as before. Others (from before the sync was set up, made with Sync Save States off, renamed by Clean Up, after switching to another account and back) are no longer sent by the first sync; the next eject of that game sends its state. Where the cloud has a different one, slot asks.
  - *Limit:* a wrong pair that an older build already put on the server cannot be told from a right one.
- **M2, an undo is noted at once, for exactly the state it put back.** `forgetUndone` waited behind a running sync and then marked whatever state was there; after undo, play, eject that was the new one, which was then never sent. `noteUndone(game, sha)` runs on the game loader in the same step as the undo, without the engine's lock.
- **M5, a state that is replaced in a SAF folder survives being killed half way** (`StateReplace`, `CloudStateReplace.kt`). SAF has no atomic replace. A note (`SaveCloud/states/replacing/<rom id>.<core>.replacing`: new sha, its save, the copy of the state from before, the disc) is stored first, the file is written and synced, read back, then marker and undo record follow and the note goes. The next look at that game's state (`AndroidLocalStates.stat`: a run, or first of all at a launch) finds an open note: new state whole: finish; cut off: put the state from before back (the half file is kept as `.damaged`); another whole state there: leave it. The same for UNDO CLOUD STATE and RESTORE AUTOSAVE.
- **M6, a Polaroid slot is only reused when its state is on the server now.** The list of contents once seen there was enough before, so after you removed old ones from `_states/<core>/` (which slot asks for when the game's share is full) the only copy left could be replaced. Eviction now looks at the current listing (`onServer`), for a sync and for Cloud Copies; without an answer only a free slot is used.
- **M11, only the eject itself ties its state to a save.** When the eject could not read the save or the state, the upload that follows it tied the state to whatever save was there by then, which could be another device's. `noteEject` now tries the read twice; when it still fails the state stays owed without a save (`pushAfterExit` sends nothing), it shows as not sent under WAITING FOR YOU instead of as done, and the next eject settles it.

## 3.5 Owed and icon
`CloudStatusMachine.indicator`, first match: HIDDEN (off or no server), SYNCING (something runs), ATTENTION (`pending > 0`; the page still names a server that is away, `trouble()`), UNREACHABLE (offline or no answer), SYNCING (process start in AUTOMATIC), ERROR (also a bad certificate), SYNCING (`byItself > 0`), NOT_SENT (`notSent`, an unfinished run, or a whole run failed and none has worked since: `savesLeft`, `statesLeft`), DONE, else HIDDEN. Before ATTENTION: ERROR while `blocked` (an account change whose old records could not be cleared; status line `New account: old sync records not cleared, not syncing`). ERROR also while the last look for the saves of downloaded games failed (`wantedFailed`). `tracked` and `trackedStates` end the run on any `Throwable`, an OutOfMemoryError included.

`CloudOwed.of` sorts into *by itself* (unsent, newer, downloaded, wanted, announced under 10 min, scheduled retry), *waiting* (`SaveQuestion`, `StateQuestion`, `Held`, `Uncopied`, `Stuck`, `Need`) and, in MANUAL or after CANCEL SYNC, `notSent`. In MANUAL, downloaded games that wait for their saves are dots only while a run is queued for them. `HeldGames.after`: a run that was stopped, met a game or lost the server keeps what was held before, minus what it settled. LEAVE IT stores one content sha (`A`). `Gone` (review H5) is an unsent mark whose `(core, stem)` no library game has; its LEAVE IT is an `L` line in `marks.tsv`, dropped at the next eject.

**A stopped run (review H4, M9).** A request cut off by CANCEL or the time limit is counted in `problems` but not listed. `runAll` looks at `CancelScope.stopped()` after each game with a new problem and once after the last one, and `syncGame`/`pushSnapshot` do the same, so `report.stopped` is always set and the result is PARTIAL or CANCELLED, never OK. States that got no time make an OK run PARTIAL.

## 3.5a Old private copies and two versions (review H1, H6, H7)
- A download writes the save folder only; `Saves/<Core>/` follows at the next launch. `CloudSync.oldCopy`: the local save is not the base and is either that private copy standing in for a missing or empty folder file, or a folder file equal to it while the mirror still has the base (a newly chosen folder filled from private storage). With the unsent mark and a mirror equal to it, it is the latest and goes up. Otherwise every upload of it becomes `ConflictReason.OLD_COPY`, and a launch from it sets the FRESH_START mark. A folder file that is only the beginning of the private copy, and neither the base nor the mirror's, was cut off (`CloudSync.cutOff`): it is never sent, and the private copy stands in for it under the same rule.
- Share Core Saves: an eject puts its save into the other core's private copy too. `MirrorEvents.gameExited` notes it in that core's mirror when it is the same save, so a later core switch does not take it for an old copy.
- Saves with the ROMs and no grant at all for the ROM tree: `resolveRoot` throws, the game is an error. It used to turn into `PRIVATE_ONLY`.
- `launchCheck` returns `Asks` when both sides changed, when two never-synced copies differ, or for an old copy; the question is pending at once. Not when the game is started again while the upload of its own eject is just ending: the server's ETag then names this very save, although the base is not noted yet. On a server without content ETags that case is `NotChecked(BUSY)`. An open question gives the page `TWO VERSIONS OF THIS SAVE` in every mode, also offline. B is BACK. After START the same cloud save gives a notice instead of the page until slot is restarted.
- `SafSaveStore.writeTo` and `FileSaveStore.write` fsync before they return, so the base is never durable before the save. EINVAL, ENOTSUP and EROFS (a provider that hands out a pipe) are accepted.

## 3.6 First sync, G1, G2, repair
- **A1:** `firstSyncDone` is stored. Null (older install) falls back to "any base exists". It is set false before a G1 or G2 record and before a new account address. In AUTOMATIC the first sync shows no plan; differing files become questions.
- **B2:** `pull` re-reads each planned key before the backup and fails with "this device's save changed meanwhile". A main save whose private mirror differs from both base and cloud is held for the launch.
- **B3:** disc sets use the set's title for the save name, as the launch does; entries without a slot core are not save games.
- **G1:** `pullMissing` pulls only when every key of the core is absent here.
- **G2:** `NO SAVE FOUND`, with B and no answer going back to the shelf. With the server silent and a save known: `CLOUD SAVE NOT REACHED`.
- **Launch lock wait** is 50 % of the budget for saves.
- **Tailscale:** broadcast at most once per foreground session and once in 5 minutes, only when the cause is Tailscale (`Reach.cause`) and there is a network. Needs `<package android:name="com.tailscale.ipn" />` in `<queries>`. Option START TAILSCALE, default on.

## 3.7 Notification and keep-alive (T8)
Channel `sync`, `IMPORTANCE_LOW`, no sound, vibration or badge; id `0x534c53`, shared by `SyncKeepAliveService` and `RomTransferService` (the last owner removes it). `FOREGROUND_SERVICE_DEFERRED`, at most one update a second, old channel `rom_sync` deleted. Hold count with a 10 minute limit, wake and Wi-Fi locks. Job `0x534c5255`: any network, not persisted. The channel is created on the idle shelf, not from the keep-alive path; `SyncNotifier.foreground` creates it if missing, because `startForeground` without one ends the app.

## 3.8 ROM side (F1, F2, T4, T5)
- Aliases: `md` = genesis, megadrive, megadrivejp; `psx` = ps1, playstation; `tgcd` = tg-cd, pcenginecd, pcengine-cd, pce-cd, pcecd, turbografx-cd, turbografxcd; also famicom, sfc/snesna, sgb, saturnjp/segasaturn, segadreamcast/dc, ngpc, wonderswan/wonderswancolor/wsc. Not aliases: `pcengine`, `tg16`, `segacd`, `sega32x`, `neogeocd`.
- `RomFolderBinding`: exact name, else an alias not otherwise claimed, else a new folder under the server's name. A system's own folder has one *main* server folder and sub-folders for others. A second device folder of a shelf is not uploaded once the server has one.
- Planner: same size and hash in a sibling folder is `ELSEWHERE` (no transfer, no removal record); different content is `NEEDS_YOU`; unreadable hash counts as different.
- T5: `allowUpdate` for On demand, so `UPDATED_ON_SERVER` applies; nothing new is fetched or renamed. `update` items wait while a game is loaded.
- Retry: items whose error starts "Network problem" up to `MAX_AUTO_RETRIES` 5; space pause lifts at `size - offset + 256 MiB`.
- F2: NO ROM FOLDER, ROM FOLDER NOT AVAILABLE and Not enough space replace "Nothing to transfer".
- CLI: `slot_roms.py` resolves another name when exactly one server folder matches (exit 4 otherwise).

## 3.9 Server side (S1, S2)
The watchdog and `check-server.ps1` are described at three levels in [tools/save-server/README.md](../tools/save-server/README.md). `server-control.ps1 stop` writes `config\stopped`; `setup_server.py` removes the boot task's run limit and lets it run on battery. The 72-hour default limit of `schtasks` tasks is a suspected cause of the server disappearing, **not confirmed** on the PC.

## 3.10 Tests
`AutoSyncPolicyTest`, `RomAutoPolicyTest`, `ReachTest`, `CloudSyncTest`, `CloudStatesRunTest`, `CloudStatesTraceTest` (E1 to E21 with two devices on one fake server), `CloudKnownTest`, `PullWantedTest`, `RomSystemsTest`, `RomFolderBindingTest`, `RomSyncPlanTest`, `SyncActivityTest`, `NotifierOwnersTest`, `CloudAutoTest`, `FolderCopiesTest`, `FolderSaveChangeTest`; `test_watchdog.py`, `test_setup_server.py`, `test_powershell.ps1`; cargo tests for the suspend event. No test covers the Android glue.

## 3.11 Dead ends and first attempts that were wrong
- First draft of T7: states following only "runs that can have changed states" (a state changes without the save, so it has to be every run); a light state run assumed to exist (the old one cost at least two requests per game); G1 and G2 assumed to work through hooks that refuse in MANUAL and before the first sync.
- "Slots 1 to 9 stay by hand" was wrong: Polaroids have synced since 3.0.19.
- `IMPORTANCE_MIN` for the notification: not meant for foreground services.
- Wake-on-LAN to start the PC: does not work through Tailscale.
- Relying on the default-network callback for Tailscale: it does not report a VPN slot is left out of.
- Android 12+ may hold a foreground notification back for 10 s, so most uploads never show one (intended).

## 3.12 Known issues (from the spec's "As built" notes and P list)
- If the server's ETags are opaque, or there is no announcement, a state uploaded without its sidecar stays `UPLOADING` until its own device returns.
- A game with a `.srm` here whose extra file (`.nv`, `.mcr`) is only in the cloud, with newer state play here, stays held until the core writes that file; the launch question does not cover it.
- Side-by-side disc sets get no Clean Up Save Names offer.
- A `[hash]` save name (after choosing another ROM folder) is a name no other device has; Clean Up Save Names repairs it by hand (P16).
- When a folder could not be read at launch there is no export: what was played stays in slot until a later launch and eject copy it.
- The SAVE FOLDER page speaks of a "game save" also when only the auto-state differs.
- A core that never starts gets no `onLaunchStopped`; the next launch's `beforeLaunch` takes its flags.
- UNDO CLOUD STATE does not restore the disc number of the state it puts back.
- A cancelled run waits for the next trigger.
- When Android destroys the screen (not just hides it) within 5 s of leaving slot, the send of what was left behind does not start; it is sent at the next start.
- With Sync Save States off, play after the last in-game save of a sitting that did save, and a sitting under a minute, are not asked about when a newer cloud save arrives.
- Not built: sending from a new process when Android has closed slot (P14, needs an outbox with private copies); pulling saves while slot is closed (P11); looking in the other core's save folder (P4).
