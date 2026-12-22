# Round 2 review (K1, N2a to N2d, N3, server window)

Reviewed 2026-12-21: `a1d5d829..9ba26643` on `int/menu`, against `SPEC.md` and `TOASTS.md`. Read in full: the Kotlin and Rust diffs, the notice queue, the two dialogs, the Windows server scripts. Nothing was run on a device, and the PowerShell was only read.

**Verdict: ready for a test APK.** Checks is green on 68554e59, the head that holds the fixes below.

## Fixed in this review

| # | Defect | Fix |
|---|---|---|
| 1 | A page that was closing passed every key to the screen under it, even with another page open below or opening next. A second A on a row could act on the shelf (or on the Server Library's buttons) behind the page the player saw. A confirmation over the RetroAchievements panel had the same hole. | `SlotKeys.afterClose`: keys go through only when no other page is open over that screen; repeats of a held key never do. |
| 2 | News about saves ("Cloud save restored", "Using the cloud save", "Autosave restored") was dropped after waiting 4 s. "Syncing cloud saves..." alone stays 5 s, so a quick result could vanish. | New wire kind `K`: a notice that waits its turn. Used by all cloud news and by the export result. It is logged if it can't be shown (queue full of problems, or slot away for over 10 s). |
| 3 | "Couldn't start <core>." had lost its reason, so a missing BIOS file looked like any other failure. | A second line: "Check its files in Library > BIOS Folder" when the cause names a BIOS, else "See Settings > Interface > Save Log". |
| 4 | N3 deleted three tests that had nothing to do with it (Debug Log rows; the two eject-with-state event tests). | Put back. |
| 5 | Three cloud log lines and the sync report were cleaned of passwords but not of the server's address. | Cleaned of both. |
| 6 | "ROM folder can't be read" was shown when the folder is readable but not writable. | "ROM folder is read-only". |

## The points asked about

1. **Problems kept until seen:** correct. Bounded (three waiting plus the one that was showing), identical texts collapse, the one dropped is logged. All queue methods are synchronized; drawing is on the main thread only. A problem can therefore show long after it happened; that is the approved rule.
2. **Dropped success news:** was a real loss; see fix 2.
3. **K1 keys:** a held key can't answer a confirmation: A and B act on a first press only, and up/down repeats only if this page saw the first press. The safe row is still first. Spec 4.2 and K1's device check contradicted each other; both now state the rule in fix 1.
4. **N3 deviations:** accepted. The multiplayer toast and the texts over 48 characters are upstream's or wait for K3d (the banner wraps them); the FDS flash is short but harmless; the damaged-settings text still shows as a problem. With three waiting in Kotlin, a burst of four or more problems loses the oldest from the screen, not from the log.
5. **EGL fixture:** test only (`test_egl` is built only with the `test-support` feature, which only `runtime-tests` turns on).
6. **Server scripts:** stop and status match `cmd.exe` by its command line, which is unchanged under `conhost --headless`, so by reading they still find the server. Not run on Windows here.

## Round 1

No written list of open items was found in the repo. What its commits left open and this round closes: hidden problems dropped after 10 s (85d59b87), the face cache limited by count (98c983bf), the shared EGL display in tests (4747a912).

## Still open

- Everything visual: face sharpness, bar, legend position, banner above pages. `SlotUi.NATIVE_SKIN = false` brings the old look back.
- SPEC C6: a page with six or more rows still has little room for its message (K2).
- A failed launch has no page yet, and SAVE FAILED does not say why the save failed; both causes are in the Debug Log (K3d).
- Two quick presses during the moment between two pages that load from a worker can still reach the shelf, as before this round.
- `server-control.ps1 start` does nothing while the restart loop is alive but the server is down (up to 10 s between tries); `restart` works. Older than this round.

## Tests

- Rust: 492 passed (`--lib`), 683 passed (`--features runtime-tests`), none failed.
- `toast_inventory.py --check`: every call site has an entry.
- Kotlin compile and JVM tests: Checks workflow, run 50986253471 on 68554e59, green.
