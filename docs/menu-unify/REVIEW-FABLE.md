# Independent review of the menu unification and notice rework (test11)

Reviewed 2026-12-22: `git diff origin/int/round-a..origin/int/menu` at 6626f50c, against `SPEC.md` and `TOASTS.md`. Report only: no product code was changed.

Conventions: `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`.

## Verdict

**test11 is safe to playtest with real saves.** I found no path in this diff that loses, overwrites or silently skips a save or a save state. Every row that replaces a save still backs the old one up first, and every destructive question now starts on the row that changes nothing.

It is not ready for a release. The open items are about how save news is told to the player (findings 1 to 3), not about the saves themselves.

## How it was checked

- **Read in full:** the page model, session, host, view, `SlotAsk`, `SlotPrompt`, `SlotModalDialog`, the notice queue and banner, `CloudUi`, `CloudPages`, `SaveUi`, `SavePages`, `ShellPages`, `notify.rs`, and the `MainActivity`, `CloudStatesUi` and `runtime.rs` diffs. Old and new were compared for the launch questions, the conflict pages, reset and the folder transfer question.
- **Run:** the pure Kotlin model (`SlotPage.kt`, `SlotPageSession.kt`, `SlotNotice.kt`) was compiled here and driven with small probes. Findings marked "run" were reproduced that way.
- **Checks:** run 51007561481 on 6626f50c is green. `toast_inventory.py --check` passes.
- **Not checked:** nothing was seen on a device. `AppsActivity`, `RaPanelDialog`, `ServerLibraryActivity`, the ROM Sync pages and `SlotBarLayout` were only skimmed. The sync engine (`CloudSync`, `CloudStates`) is outside the diff and was read only where a page calls it.

## Findings, by severity

No critical or high finding.

### Medium

**1. "A save was replaced" is told in a banner that is crowded, short-lived and can be lost.**
- Where: `K/saves/cloud/android/CloudUiLogic.kt:165-172` (`backgroundSync`), `K/saves/cloud/android/CloudUi.kt:852`, `K/ui/SlotNotice.kt:196-201`, `K/ui/SlotNoticeBanner.kt:196`; the texts come from `K/saves/cloud/CloudSync.kt:1712` and `:1747`.
- Scenario (run): a background sync downloads over this device's save. The notice is `Cloud saves: 0 up, 1 down` with the hint `Pokemon Emerald: the cloud save replaced this device's; this device's copy is kept in _replaced/gba/mGBA/...`. That hint is 124 characters, in upper case, wrapped over several lines, for 6 s. It is the crowded kind of toast this work set out to remove.
- It can also vanish. If the screen is off or another app is in front for more than 10 s, it is dropped and only logged. If the same sync also has a question, `backgroundSync` shows only "1 save needs your choice", and after a time-out only the time-out.
- No save is lost: the replaced copy is in `_replaced` and in Save Backups. The player just may never learn it happened.
- Confidence: high (queue behaviour run; wording read).
- Fix: a short problem-kind notice that waits until seen, for example `Cloud save replaced this device's` / `<game>. Undo in Save Backups`. Keep the full sentence for the Cloud Saves Help text. Show it together with the "needs your choice" notice, not instead of it.

**2. A cancelled launch says the game is broken.**
- Where: `R/runtime.rs:596-604` (`game_error_text`), `:608-611`; senders at `K/MainActivity.kt:2131`, `:2142`, `:2174`, `:2198`. Pinned by a test at `R/runtime.rs:10457`.
- Scenario: the player presses CANCEL (or B) on SAVE CONFLICT, SAVE FOLDER or SAVE STATE at launch. The notice is `Couldn't open this game. Check the ROM and core.` for 5 s. Before this work the second line gave the cause ("Save choice cancelled"); the cause no longer reaches the screen, so the sentence is now simply wrong.
- Confidence: high.
- Fix: for the four "cancelled" messages send a flash such as `Launch cancelled` / `Nothing was changed`, or nothing at all.

**3. A second notice can be dropped unseen while the first is still showing.**
- Where: `K/ui/SlotNotice.kt:219` and `:231` (`STALE_MS` 4 s) against `:33` (a notice shows for up to 6 s).
- Scenario (run): `Share Core Saves: On / Cores that run the same game share its save` shows for 4.8 s. `Game saved / The other core's copy is made later` arrives 0.3 s later, waits over 4 s, and is dropped. It is not logged either, because it is neither a problem nor "kept" news.
- This is rule 4 of `TOASTS.md` 4.3 working as written, but it cannot hold together with a 6 s display time. Round 2 fixed it for cloud news only (kind `K`). The plain notices of `K/ui/ShellNotices.kt` (line 49 is about a save) are still exposed.
- Confidence: high.
- Fix: count a waiting notice's age from when the one before it ends, or make save news in `ShellNotices` "kept" as the cloud news is.

### Low

**4. The Save Backups notices were not rewritten.**
- Where: `K/saves/android/SaveUi.kt:800`, `:904-910`, `:955`, `:958-967`, `:974`, `:982`, `:1033`, `:1037`.
- `TOASTS.md` lines 282 to 291 give a new two-line text for each. The code still sends the old sentences with no kind, so the words are guessed: "This backup has no main save file to restore." is shown as plain news, not as a refusal. `Couldn't back up: <message>` and `Couldn't restore: <message>` put a raw reason on the banner.
- Confidence: high. Fix: apply the table's texts through `SaveUiText.notice(kind, title, hint)`.

**5. Wrong menu paths remain in player-facing text.**
- Where: `K/roms/ServerLibraryModel.kt:65`, `K/roms/RomTransfer.kt:253` and `:691`, `K/roms/android/ServerLibraryActivity.kt:541` and `:790`, `K/roms/android/RomSyncCore.kt:490`, `K/saves/SaveNameCleanup.kt:786` and `:808`, `K/saves/android/SaveUi.kt:1125`, `K/saves/cloud/android/CloudUiLogic.kt:351`.
- They still say "Settings > Library > ...", "Library > Choose ROM Folder" or "Library > Clean Up Save Names". SPEC C8 and `TOASTS.md` 4.7 promised the real paths (`Library > Saves > Cloud Saves`, `Library > ROM Sync`, `Library > ROM Folder`).
- `K/saves/cloud/android/CloudUi.kt:1154` says `Undo: Save Backups > Restore Previous`. Save Backups has no such row; the way back is Save Backups > Backups.
- Confidence: high.

**6. A busy page can freeze if its result page cannot be built.**
- Where: `K/ui/SlotPageSession.kt:175-182` (`replace`), `:257` (every key ignored while busy).
- Scenario (run): a progress page is busy; the worker ends and calls `replace(result)`; the result page's block throws. The progress page stays, busy, and B and Back do nothing. The player must close the app. The work itself has already finished, so nothing is lost.
- Likelihood is small (the page blocks are simple), so confidence that it happens in practice is low.
- Fix: when `replace` fails on a busy page, clear busy and close the window.

**7. The applied answer to a conflict is reported as "Done".**
- Where: `K/saves/cloud/android/CloudUiLogic.kt:556` and `:689`.
- After KEEP CLOUD or KEEP THIS DEVICE the notice is `Done` / `<game>`. It does not say which copy was kept. Fix: `Kept the cloud save` / `Kept this device's save`, with the game on line 2.

**8. Launch questions that replace something still start on the row that does it.**
- Where: `K/saves/cloud/CloudPages.kt:267-298`, `K/ui/ShellPages.kt:63-68`, `K/ui/SlotPageSession.kt:339` (200 ms).
- CLOUD SAVE CHANGED and NEWER SAVE STATE start on USE CLOUD, and SAVE FOLDER on USE THE FOLDER'S SAVE. This is unchanged from before, and the other copy is kept each time. But the question appears a second or two after the A that started the game, and a second, impatient A after 200 ms answers it.
- Confidence: medium (timing needs a device). This is the owner's call, as it was for the conflict pages. Options: start on the "keep" row, or ignore A for about 600 ms on pages opened by `SlotAsk`.

**9. The log still shows the server in two cases.**
- Where: `K/saves/cloud/CloudPrefs.kt:232-236`, `K/saves/cloud/Redact.kt:31`.
- The host is masked by exact, case-sensitive match. A host typed with capitals appears in lower case in exception messages and is not masked. The server's IP address (as in `failed to connect to host/100.x.y.z`) is never masked in the log, though the banner's `CloudNotices.reason` does remove it.
- Confidence: medium. Fix: lower-case the host before storing the secret and match without case; pass log lines through the same IP pattern.
- No password, user or host was found in the repo, the docs or the mockups. The Cloud Saves page and Test Connection show the host and user on screen by design (`K/saves/cloud/android/CloudUi.kt:516`, `:642`, `:680`); a screenshot of that page shows them.

**10. SYNC NOW and CANCEL SYNC share one row.**
- Where: `K/saves/cloud/CloudPages.kt:66-71`.
- Scenario (run): A on SYNC NOW, then a second A 300 ms later, cancels the sync that just started ("Cancelling the sync"). Harmless, but confusing. Fix: put Cancel on X as the progress pages do, or ignore the row for a second after it changes.

**11. "Cancel Sync" is offered where no sync is running.**
- Where: `K/saves/cloud/CloudPages.kt:152`, used by `K/saves/cloud/android/CloudUi.kt:1139`, `:1169`, `:1336`.
- APPLYING YOUR CHOICE and the two pull pages show `X Cancel Sync`. It cancels every cloud run, the choice being applied included. Whether a conflict answer stopped half-way is left clean is decided inside `CloudSync.resolve`, which is outside this diff and was not reviewed. Fix: label it `Cancel`, and confirm on a device that a cancelled answer leaves the question open and both copies intact.

**12. Small items.**
- `K/saves/android/SaveUi.kt:358`: `work` does not catch a refused task. After the loader has shut down (slot is closing) a row press would throw on the UI thread. Only reachable during exit.
- `K/ui/SlotNoticeBanner.kt:173` and `:196`: the plate sits over the page heading and note, and each of its two lines may wrap to six. With finding 1 fixed the long texts go away; check the overlap on the device.
- `K/saves/cloud/android/CloudStatesUi.kt:705` ("Downloading the save state...") and `K/roms/android/ServerLibraryActivity.kt:814`, `:855` ("Planning...") are still notices. `TOASTS.md` makes them a line on the launch screen and a busy state.
- `docs/menu-unify/RESUME.md` holds local paths (`E:\Projects\...`), and code comments name the owner. Harmless in a private fork; worth a look if the fork is public.

## What holds (checked, no finding)

- **Conflict pages:** same rows, order and words as the old dialogs. Both open on this device's card, which asks once more; LATER when the cloud has no copy. An answer puts a progress page in the question's place, so a second A cannot answer it twice (run), and the next question opens on its card.
- **Launch questions:** same words and first rows. B, two minutes without an answer, a page that cannot be shown and a destroyed Activity all give the answer that changes nothing. The folder transfer question still waits five minutes and still copies nothing when interrupted.
- **Restore, delete, pull, first sync, reset, redo labels, put back state:** each starts on the safe row. Import starts on SKIP EXISTING whenever "older only" would replace a save.
- **Busy pages:** every `busy = true` I traced is cleared in a `finally`, by the page being replaced, or by the picker's result (cancel included). Save Backups stays deaf under the cloud window until it has been read again.
- **Held keys and double presses:** A and B act on the first press only; a held D-pad repeats only if this page saw the first press; presses within 200 ms of a new page are ignored.
- **Activity destruction and screen off:** the page window goes with its Activity, workers finish, their notices still post, nothing opens on a dead screen. A problem notice waits until slot is in front again.
- **Threads:** no UI-thread wait on the game loader was found; the notice queue is synchronized; the JNI text call catches panics.
- **SAVE FAILED:** the menu opens in place of the old notice (`R/runtime.rs:4118-4129`); the cause goes to the Debug Log, which is on by default.
- **Passwords:** never read into a form, masked while typed, cleared when the prompt closes.

## Against the spec and the owner's goals

| Goal | State |
|---|---|
| Robustness | Met for saves. Findings 6 and 12 are edge cases. |
| Menus that feel like slot's | Built as specified (one page builder, value columns, Y Help, regrouped Library). Only a device can confirm the look. |
| Toasts not crowded, readable, descriptive | Largely met: two short lines, one place, timed by length, causes moved to the log. Not met for the most important save news (finding 1), the cancelled launch (2), Save Backups (4) and "Done" (7). |
| Straightforwardness | Wrong paths (5) and the mislabelled Cancel (11) work against it. |

Missing from the spec as delivered: the Save Backups texts (4), the path corrections (5), the two progress states in finding 12.

## What was not in the earlier reviews

`REVIEW-R2.md` and `REVIEW-R4.md` cover the conflict order, launch defaults, double A, key pass-through, host masking and the kept-news fix; I agree with those conclusions. Findings 1 to 7, 10 and 11 above are not in either. Finding 8 is listed there as "left as is"; I raise it again only because of the 200 ms window. Finding 9 extends R4's fix 3.

## Playtest: what to watch with real saves

1. Sync on two devices so the cloud replaces a save here; turn the screen off for a minute during it. Was the replacement told when you came back?
2. Press CANCEL on a launch question. Read the notice.
3. Answer a conflict with KEEP CLOUD, then press X on APPLYING YOUR CHOICE. The question must still be open under Choose Saves and both copies intact.
4. At launch with a changed cloud save, press A twice quickly. Did the second press answer the question?
5. Save Backups: back up, restore, rename, delete. Note any notice that is long or unclear.

## Second review: the fixes (test12)

Reviewed 2026-12-22: `git diff 1defa36c..1a361999`, by a reviewer who did not write the fixes. **Verdict: good to build for a playtest with real saves.** No path was found that loses or overwrites a save without a kept copy.

- **Answers to a save question (`CloudSync.resolve`).** The new check is right: a look cut short used to be called "it changed meanwhile" and closed the question. The test that came with it does fail without the check. It covered only requests that never arrive, so `anAnswerCutAtAnyStepKeepsBothCopiesAndTheQuestion` was added: every answer, with both kinds of ETag and with no cloud copy, cut at every step by a failed request, a reply lost after the server did the work, or slot being killed (also before each local write and the adopt marker). Both copies exist after every cut, the question is open or is asked again after a restart, and answering again ends where the player wanted.
- **Fixed in aa2574f4.** If a sync asked again about a newer cloud copy while the old question's page was open, the old answer changed nothing (right) but also closed the newer question until the next sync. Now only the question that was answered is closed (`forgetStale`).
- **Open questions live in memory** and are asked again by the first sync after a restart: nothing records the two sides as synced before an answer has been applied. Save state questions are stored on disk; a failed request never closes one. That path was read, not cut step by step in a test.
- **Read, no finding:** the replaced-save notice (one per sync, the same text never twice, at most three waiting, dropped last and then logged; the last six sentences are in Help), the host and address masks (bounded patterns; a failure gives `***`, never the raw text), the 600 ms rule (B and the D-pad count from the start), the page that closes when its result can't be built, the menu paths, and `tools/save-server` (two texts only).
- **Known and left:** a dotted number of four parts in a log line (a version such as 1.2.3.4) is masked as an address. An IPv6 address with neither brackets nor a slash before it is not masked; no such line was found. While an answer waits behind a running sync, that sync can't be cancelled; the Sync Timeout still ends it.
- **Not checked:** nothing was seen on a device.
