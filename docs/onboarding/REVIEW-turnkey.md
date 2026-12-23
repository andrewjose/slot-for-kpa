# Turnkey sync review: int/onboard 6693f84f

Independent review of andrewjose/slot-for-kpa, diff 19b5a0ce...6693f84f, against docs/onboarding/SPEC.md and docs/turnkey-sync.md. Report only: nothing in the repo was changed, pushed, merged or released. Nothing was built or run (no Android SDK here, no device, no server). Every finding comes from reading the code. The critical and high ones were re-read end to end by the main reviewer. Paths are under `android/app/src/main/java/fyi/slot/konkr/` (K/). Line numbers are at 6693f84f.

**Verdict: 0 critical, 7 high, 11 medium. Not safe yet for your real saves without copies.** None of the high findings deletes a file outright: the server keeps `_versions`, and slot keeps backups. But four of them can replace a save or roll it back with no question asked, which is the thing you asked about. Test on copies of your saves, with `snapshot.bat` taken on the server first.

## What was checked and holds

- **Merge rule:** `CloudSync.decide` never uses file times. Both sides changed always asks.
- **Pull re-reads before writing:** a save that changed between plan and write fails the pull instead of being overwritten (B2).
- **Unsent marks, save index, state index:** temp file, fsync, atomic rename. Marks are cleared only after a clean sync with no newer eject.
- **Process death between COPY, PUT, verify and base:** the next run sees RECORD_BASE. Nothing is pushed twice or lost.
- **Account change:** `retire()` guards hold. Bases, marks and known games are cleared before a new engine starts. Downloads in flight re-check `retired` before they are put in place.
- **Two devices ejecting close together:** If-Match and create-only writes make the second one ask.
- **Sleep snapshot (ST9):** only uploaded when the server still has the base, with If-Match. The `.a-` copy is skipped only for this install's own snapshot.
- **SD card unmounted:** the folder reads as unreadable, not as empty, so it does not trigger the save fallback in H1. (One helper thought otherwise; `DocumentsProvider.query` swallows the FileNotFoundException and `SafSaveStore.children` then throws.)
- **Force a new game:** always reachable. START WITHOUT, START NEW ANYWAY, START WITHOUT IT and a long A press all hold, and no later run undoes them. The one gap: a plainly newer cloud state (C12) is taken without a page, so there is no "start without it" at that moment. The replaced state is kept and UNDO CLOUD STATE works.
- **Launch questions:** B and the timeout go back to the shelf in every new page. Nothing is declined by silence.
- **Retry policy:** back-off, no timer without a network, BUSY, and triggers that arrive while playing all recover. TailscaleWake broadcasts only in front, at most once per foreground session and per 5 minutes.
- **Keep-alive service:** every hold is released, with a 10 minute cap. `startForeground` always runs before a stop.

---

## HIGH

### H1. A missing folder save makes sync push slot's old private copy over a newer cloud save
**Where:** `saves/cloud/CloudSync.kt:1965-1996` (`readLocal`), `saves/android/AndroidSaves.kt:217-232, 270-285` (`romFolderRoot`, `locationStrict`), `saves/SaveRestore.kt:69-77`.
**Age:** the fallback is older (it was at line 1467 at 19b5a0ce). The exposure is new: full runs now happen at every start and every 6 hours, and pulls happen in the background all day.

`readLocal` reads the save folder's file. When that file is not listed, is 0 bytes, or the location has become `PRIVATE_ONLY`, it reads `filesDir/Saves/<Core>/<stem>.srm`, the private working copy, as "this device's save". But a cloud pull only writes the folder, never the private copy. The private copy catches up only at that game's next launch. So for every game pulled but not played on that device, the private copy is older than the base.

1. Devices A and B both have save S1. B plays and ejects S2.
2. A's start run pulls S2 into A's save folder. A's base is now S2; A's private copy is still S1.
3. On A, either: the ROM folder's grant is lost with saves next to ROMs (the default) so the location silently becomes `PRIVATE_ONLY` (AndroidSaves.kt:221, :275); or you point the save folder at a new or empty folder; or a failed write left the folder's file at 0 bytes.
4. A's next full run reads S1 from the private copy. Local S1 differs from base S2 and the cloud equals the base, so `decide` says PUSH (CloudSync.kt:188-189). S1 goes up with no question. S2 goes to `_versions`.
5. B's next run pulls S1 silently. B's progress is rolled back on both devices.

**Fix idea:** for FOLDER and WITH_ROMS locations, never PUSH a copy that came from the private fallback without asking, unless FolderCopies says the private copy is newer than the folder's print. Treat a lost ROM-folder grant as unreadable, not as "use private storage".

### H2. After RESTORE AUTOSAVE or UNDO CLOUD STATE, an old state is paired with the current save by file time, uploaded, and taken by other devices without asking
**Where:** `saves/cloud/android/CloudStatesUi.kt:226-242` (`restoreAutosave`), `:285-305` (`stateMatchesSave`: `state.mtime + 5_000L >= newest`), `saves/cloud/CloudStates.kt:2614-2619` (`side`), `:1897-1901` (`judge` returns Newer), CloudStatesUi.kt:928 (take, toast only).
**Age:** the pairing by file time is older; taking a Newer state without a question (C12) is new, which turns it into a silent rollback.

1. A and B both have save S and state C.
2. On A you use RESTORE AUTOSAVE to bring back an older autosave R0. R0 was made with an older save S0, but the file now has a fresh time. Nothing records that R0 does not go with S.
3. A full run on A finds no pairing for R0 and infers "goes with S" from the time. Local differs from base, cloud equals base: PUSH. The sidecar says "made with save S".
4. B launches the game. The cloud state names B's own save, so it is Newer and taken with only a toast.
5. B resumes R0. Its memory holds S0, so the next in-game save on B overwrites S with S0.

The same happens after UNDO CLOUD STATE when the `forgetUndone` record is still queued behind a run on the single `net` thread (CloudStatesUi.kt:1057-1059), when the app is killed before it runs, or through the eject fallback at CloudStates.kt:1649 (`noteEject` re-pairs whatever state is there with the current save). The UNDONE record also lives only in `index.tsv`, which is wiped when you switch to another account and back (CloudStates.kt:841).

**Fix idea:** write the "not paired" record synchronously inside `restoreAutosave` and `undo`. Do not let the `pushAfterExit` fallback pair a state the eject did not note. Consider dropping the file-time pairing for any state not written by an eject.

### H3. RESUME WHERE YOU LEFT OFF on the SAVE FOLDER page drops the folder's changed save without the promised `.folder-<stamp>` copy
**Where:** `RetroArchStorage.kt:477-486` (second `folderSaveAction` pass), `:322-342` (returns NONE when `stateOutside`), `:491-509` (RESUME sets `stateUse = OWN`), `:536-545` (the `.folder-` copy, only when the save action is ASK), `:565` (folder save staged).
**Age:** new in this diff.

1. A sleep or eject on a nearly full card copies the small `.srm` but not the big `.state.auto` (`saveCopied = true`, `stateCopied = false`).
2. The same game is then played in standalone RetroArch with auto-save-state on, or Syncthing brings another device's files. The folder's `.srm` and `.state.auto` both change.
3. Next launch in slot: the state check says ASK; the save check says NONE (folder changed, but its state is "outside"), so the SAVE FOLDER page opens for the state only.
4. You pick RESUME WHERE YOU LEFT OFF. slot's own state resumes; the folder's save is staged as the private save with no `.folder-` copy. The resumed state's memory replaces that save in the emulator.
5. At the next eject slot's save is written over the folder's `.srm`. The other emulator's progress survives only inside a private `RetroArchBackups/…state.auto` you can't normally see. `writeSaf` keeps `.before-slot` only the first time it ever overwrites that file (:1844-1846).

docs/turnkey-sync.md 3.4a promises the `.folder-<stamp>` copy. **Fix idea:** when `stateUse == ASK` and RESUME is chosen, also do the RESUME save handling (`.folder-` copy plus `keepSlotSave`).

### H4. A run cut off during its last request shows a check mark, and the save states are never looked at
**Where:** `saves/cloud/CloudSync.kt:2796-2846` (`runAll` checks `CancelScope.stopped()` only at the top of each core and game, then returns `Done`), `:1894-1902` (`Run.error` drops the error while stopped), `saves/cloud/CloudOwed.kt:136-154` (`AutoResults.of`: Done with no errors is OK), `saves/cloud/CloudStatus.kt:73-80` (`good()` sets DONE), `saves/cloud/android/CloudUi.kt:1890-1906` (`statesFollow` false).
**Age:** the loop is older; the meaning for the icon and the retry policy is new.

1. AUTOMATIC, default 2 minute sync timeout, slow Wi-Fi. Another device has a newer save for game Z, the last game of the last core.
2. A full run reaches Z. The time limit passes during Z's GET; the request is cut.
3. The error is counted but not listed, the loop ends, and the run returns `Done` with no `stopped` and no errors.
4. The icon shows a check and the NOW line says everything is up to date. The policy hears OK and stops retrying. The states part is skipped.
5. If the cut request was an upload, the unsent mark stays but now shows as "Stuck: trying again won't change it", and nothing retries until the next trigger. CANCEL SYNC at that moment also shows DONE.

**Fix idea:** after the loop, set `report.stopped` when `CancelScope.stopped() != null`.

### H5. Unsent saves and states of a game no longer in the library are dropped from the count: check mark, never sent
**Where:** `saves/cloud/CloudOwed.kt:82-103` (`here(ids)` keeps only ids in the library), `saves/cloud/android/CloudUi.kt:1802` (the library is built from the current core choice and leaves out paused games).
**Age:** new in this diff.

1. Play GBA game X on gpSP while offline and eject. The upload fails; the unsent mark is `gpsp/X`.
2. You switch GBA to mGBA, or the ROM is moved or deleted and the library rescanned.
3. Back online, a run goes OK. Nothing visits `gpsp/X`, and the owed list ignores it because the library entry is now `mgba/X`.
4. The icon shows a check. X's save never reaches the server, and the other device carries on from the older one.

**Fix idea:** count unsent and owed-state marks that match no library game, at least as a WAITING FOR YOU line.

### H6. A launch where both sides changed starts with no word, even with a CHOOSE SAVES question open
**Where:** `saves/cloud/CloudSync.kt:1504-1508` (`launchCheck`: local differs from base and the cloud changed: `markStale`, `Proceed`), `saves/cloud/android/CloudUi.kt:2378` (Proceed treated as checked), `saves/cloud/CloudStates.kt:1911-1914` (the state check defers to the save check).
**Age:** older engine code; it now breaks the spec's new promise that no game starts on a possibly old save without slot saying so.

1. A plays offline and ejects; its save is marked unsent.
2. B plays and ejects, uploading.
3. A comes online; its run asks (the "!" shows).
4. You launch the game on A. It starts on A's save with no page; the state check says up to date.
5. At the next eject you have to throw away one of two sessions that both moved on.

**Fix idea:** return a launch page when both sides changed or a question is already pending for that game.

### H7. The base is made durable before the pulled save is
**Where:** `saves/android/SafSaveStore.kt:205-213` (`writeTo`: `openOutputStream(uri, "wt")`, write, flush, read back; no fsync), `saves/SaveImporter.kt:28-60` (overwrites in place), `saves/cloud/CloudSync.kt:2571` (`recordBase` is fsynced and renamed).
**Age:** older code; turnkey makes background pulls frequent. The power-loss window is inferred, not tested.

1. A pulls S2. The folder file is written but still in the page cache; the base S2 is fsynced.
2. The battery dies or the handheld hard-resets.
3. On reboot the folder file is the old S1 or 0 bytes. S1 is pushed over S2 (local differs from base, cloud equals base); 0 bytes falls to the private copy as in H1.

**Fix idea:** `openFileDescriptor(uri, "rwt")` and `FileDescriptor.sync()` before `recordBase`.

---

## MEDIUM

**M1. An eject or sleep export slower than 5 seconds loses the keep-alive and the background job.** `saves/cloud/android/CloudAuto.kt:370-395`: `sendInBack` waits on `busy()` (`running > 0 || ejects > 0`) but not on MainActivity's `leavingExports` (`MainActivity.kt:1303-1345`, `:4818`). With a slow card and a big state, at 5 s nothing is `sendable` yet, so `over()` cancels the job and releases the service. The uploads then start at about 7 s with no foreground service and are never handed to the job if they fail. Nothing is lost, but "eject here, carry on there" fails in exactly the slow-card case. The test `aSlowCopyThatEndsAfterTheFiveSecondsIsStillSent` never checks `held()`. New.

**M2. UNDO and then a quick replay marks the new eject state as "undone", so it is never synced.** `saves/cloud/CloudStates.kt:2152-2165` (`forgetUndone` reads whatever state is there when it finally runs). If `net` is busy when you UNDO, you then play and eject, `forgetUndone` runs after the new eject and records the new state as UNDONE. The eject push then skips it, clears the owed mark and withdraws the announcement. The status reads OK. New exposure.

**M3. An eject upload that throws counts as OK.** `saves/cloud/android/CloudUi.kt:2052-2059`, `saves/cloud/CloudSync.kt:3024-3036`: an exception in `syncGame` leaves `outcome` null, which maps to OK and `machine.abort()`. No cross, no retry; the icon shows dots with nothing scheduled until the next return or network change. New.

**M4. Half-written folder files.** (a) A cut-off folder `.srm` that is not empty is offered on the SAVE FOLDER page as "the folder's save" (`RetroArchStorage.kt:336`, only empty files are ignored at :405-408). (b) A cut-off folder `.state.auto` makes every later state copy fail on `requireSupportedContainer` (:1838-1841), so the eject state is never paired or uploaded for that game until you delete the file by hand; the only sign is a toast. (a) is new, (b) is older.

**M5. A cloud state install through SAF is not atomic.** `saves/cloud/android/CloudStatesUi.kt:349-356` writes straight over `.state.auto` with "wt"; the private path uses `.partial` and rename. A kill mid-write leaves a partial state with no undo record (`recordUndo` runs after). Other devices refuse the damaged file, and the previous state survives in `replaced/`. Older.

**M6. A Polaroid slot is overwritten when its only server copy was deleted.** `saves/cloud/CloudStateSlots.kt:195`, `saves/cloud/android/CloudManualStatesUi.kt:109`: eviction trusts the "known" list, not the current listing. slot itself tells you to remove old ones from `_states/<core>/` when the server cap is reached (`CloudStateSlotSync.kt:206-210`). After that, a new Polaroid from B is pulled into A's oldest slot, whose only copy was now on A. Older.

**M7. ERROR and UNREACHABLE hide the "!" for saves that need you.** `saves/cloud/CloudStatus.kt:203-206` checks unreachable and error before `pending > 0`. A save that was not copied to the folder, or one held for the launch, never shows "!" while the server is down or refuses the login, though answering needs no server. Follows the spec's order, but goes against your priority. New.

**M8. TLS failures are reported as Tailscale off or the PC off.** `saves/cloud/CloudSync.kt:480, 1535-1537`, `saves/cloud/android/CloudUi.kt:2383, 2442`, `saves/cloud/CloudStatus.kt:214-215`: `LaunchCheck.NotChecked` carries no failure, so `askUnchecked` builds a fake network failure. An expired `tailscale serve` certificate shows "Tailscale isn't connected" or "The PC may be off" and fires the Tailscale wake. The DNS-not-resolved clue is lost the same way. New.

**M9. Save states skipped with less than 1 second of the time limit left still count as a good run.** `saves/cloud/android/CloudUi.kt:1904-1906` and `:1036-1037`: the policy hears OK and the icon shows DONE; unsent states become "Stuck" and are not retried. On SYNC NOW there is no "States not synced" notice. New.

**M10. The device clock moving backwards hides a save or state that never reached the folder.** `RetroArchStorage.kt:290-293` stamps the print with `System.currentTimeMillis()`; `FolderCopies.writtenSince` compares file times. Set the date back (common for Pokémon time events), play, have the export fail, and the next launch takes the folder's older state and save. A related window: the print is stamped "now" when an earlier export finishes, after a second export began, so a failed second export looks copied (:290-293, game.rs:2858). Stamping the print with the source file's own time fixes both. New.

**M11. The eject fallback can pair the eject state with another device's save (suspected).** `saves/cloud/CloudStates.kt:1366-1374, 1649`: if `noteEject`'s read fails and the save's exit push then pulls B's save, the fallback pairs A's eject state with B's save and pushes it; B takes it as Newer and its save rolls back to A's. Needs both devices played close together.

---

## LOW (short)

- `CloudAuto.close()` does not stop already-scheduled tasks or retire the engines (`CloudAuto.kt:272-275`, `CloudUi.kt:1718-1721`); an Activity recreated in the same process (a locale change) can run an old timer with an old engine and its own lock. No write path found.
- With SYNC SAVE STATES off, play from a state alone is set aside without the STATE_AHEAD question when a newer cloud save is pulled (`CloudStates.kt:2003-2006`).
- A failed `.rtc` copy is rolled back at the next launch (`RetroArchStorage.kt:590-598`, older): Pokémon Gold, Silver, Crystal clock progress.
- `uncopiedGames` is stored with `apply()` (`CloudUi.kt:107-118`), so a kill within milliseconds of an eject can lose it.
- A stuck account reset hides the cloud icon (HIDDEN) instead of an error (`CloudUi.kt:1798-1825`).
- CANCEL SYNC restarts itself after 60 s (`CloudOwed.kt:134`, `CloudAuto.kt:340, 353-365`), against turnkey-sync.md 3.12.
- MANUAL shows dots for a failed G1 download with nothing scheduled, and `pullMissing` errors never reach the icon (`CloudOwed.kt:104, 122`, `CloudUi.kt:1987-1991`).
- UNREACHABLE flips to DONE after one eject upload or launch check (`CloudStatus.kt:95-114`).
- An OutOfMemoryError in a tracked run leaves SYNCING on until the process dies (`CloudStatus.kt:165-184` catch only `Exception`).
- Held items vanish from WAITING FOR YOU after a BUSY or stopped light run (`CloudUi.kt:1901`).
- `Reach.isTailnetHost` misses MagicDNS short names and Tailscale IPv6 `fd7a:115c:a1e0::/48` (`Reach.kt:49-59`): called "server silent", Tailscale never woken.
- A ROM check skipped for Wi-Fi Only or charging is not remembered (`RomUi.kt:180`); `RomSyncCore.recentListing` treats a listing up to about 48 h old as fresh (`RomSyncCore.kt:204-208`, older; `-` where `+` was meant).
- A core that takes over 60 s to start ends the launch window early (`MainActivity.kt:957-962`).
- Backup pruning for "Super Mario Bros" also matches "Super Mario Bros. 3" (`CloudStatesUi.kt:395-397`, older).
- Your own announcement after a reinstall counts as another device's (`CloudStates.kt:1601-1615`): a NOT HERE YET page until START WITHOUT IT or 14 days.
- With the private-folder fallback, a folder never printed before (first use, re-picked states folder) still lets an older folder state resume without asking (`RetroArchStorage.kt:456-457, 675-686`, documented trade-off).

## Not verified

- Nothing ran: no build, no JVM tests (no Android SDK here), no device, no server. Kotlin was read only.
- Android behaviours assumed from the docs: the cached-app freezer after the service stops (M1), page-cache loss on power cut (H7), mtime on a SAF write (H2).
- The native "state older than the battery" guard on the device that restored the autosave (H2) was not read.
- Server side (watchdog, check-server.ps1) was outside this pass.

## FOR ANDREW: project tracker

Not applied (this session can't reach E:\Projects, and the online sheet was not touched). If you want the slot row updated:
- Row, next step: "Fix turnkey sync review H1 to H7 (int/onboard 6693f84f) before testing on real saves"
- Change log: "2026-12-23: slot AJ turnkey sync (int/onboard 6693f84f) reviewed: 0 critical, 7 high, 11 medium; not yet safe for real saves. Report: slot-aj/turnkey-sync-review-2026-12-23.md"
