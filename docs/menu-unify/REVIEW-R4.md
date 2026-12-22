# Round 4 review (K3a to K3d)

Reviewed 2026-12-21/22 on `int/menu`: `a819772b..fb35f7d9` (the four merges) against the dialogs as they were at `a819772b`, `SPEC.md` and `TOASTS.md`. Read: all page descriptions, `SaveUi`, `CloudUi`, `CloudStatesUi`, `RomSettingsPage`, `RomCleanUpPage`, the `MainActivity` and `runtime.rs` diffs, and the page session and host. **Nothing was run on a device.**

**Verdict: ready for a test APK.** Not for a release: the save pages need the device checklist first (SPEC section 8).

## Owner decisions

| Decision | State |
|---|---|
| CHOOSE A SAVE and CHOOSE A SAVE STATE open on this device's card (2026-12-21) | Holds; LATER when the cloud has no copy. Two tests still expected KEEP CLOUD and failed on the merge; corrected. |
| Reset to Fresh Install opens on CANCEL (2026-12-21, "It can open on cancel") | Holds, as K3d built it. It replaces RESET first (2026-12-15). RESET first was put back for a moment in a4cec63e and taken out again in d09e1637. Recorded in SPEC 4.5 and in the code. |

## Fixed

| # | Found | Fix |
|---|---|---|
| 1 | Opening Sync This Game, Cloud Copies or Restore Autosave closed Save Backups, which came back only after reading files. A press in between reached the paused game or the shelf. Older than round 4. | Save Backups stays under the cloud window, deaf to keys, until it has been read again. |
| 2 | A sync's report or question could open over a game or a launch if the player had left the page and started playing. | `Asker.canShow`: then it is a notice; the questions stay under Choose Saves. |
| 3 | The server's host name was in the log line for a saved account, and could be in exception messages and three other lines. Older than round 4. | `CloudPrefs.logSecrets()`: `SlotLog` masks the host as it does the password. |
| 4 | The Cloud Sync row of Save Backups had lost its explanation (the toast went in K3c). | The row's note is `CloudUiText.pauseNote`. |
| 5 | Unused: `SaveUiText.statesLabel` / `exitLabel`, `CloudUiText.NOT_CHECKED`, and in `SlotModalDialog` cards, busy, error line, first focus and the two RetroAchievements layouts. | Removed. `addButton` stays for the Server Library's confirmations, `addInput` for `SlotPrompt`. |
| 6 | 49 notice sites had gone or changed and all others had moved. | Annotations re-keyed, `TOASTS.md` regenerated, `--check` passes. |

## Paths checked against a819772b

- **Conflicts:** same texts, order and actions. A conflict that is being answered can't be answered again, and a stale one is refused by `CloudSync.resolve`. LATER goes back for a save and to the next question for a state, as before.
- **Launch questions:** same texts and first rows. B, two minutes without an answer and a closing app give the answer that changes nothing. The folder transfer question still waits five minutes, and an interrupt still copies nothing.
- **Restore, delete, pull, first sync, import:** the starting row is now the one that changes nothing (table in `docs/menus.md`).
- **Double A:** each row that writes makes its page busy or replaces it first. Folder pickers open once a second at most.
- **Pages closed by the system while busy:** the work finishes and its notice shows; nothing opens on a closed screen.
- **Export before reset:** the export window is gone before the reset question returns, on CANCEL, also after a failed or cancelled export. The backup of every save still runs before the reset.
- **SAVE FAILED menu:** Rust, not touched by round 4.
- **Password:** never read into a form, dots while typed, cleared when the prompt closes, masked in the log.

## Left as is

- The confirmation after a card, and KEEP BOTH, start on a row that answers, as before. The other copy is kept each time.
- SAVE FOLDER at launch starts on USE THE FOLDER'S SAVE, as before.
- Cancel All on the Transfers page acts at once, as before.
- After B on "Downloading version", the download goes on and the installer still opens, as before.
- A host name of three letters or fewer is not masked in the log.
- `SlotUi.NATIVE_SKIN = false` only brings back the old lettering, not the old pages.

## Tests

- Kotlin on the JVM here: 1027 passed (all but the Android classes and `RomUnitsTest`, which only CI can build).
- Rust: 492 passed (`--lib`), 684 passed (`--features runtime-tests`).
- Checks: run 51005794995 on f551ad0f, green. The run on the plain merge (51004324617) failed. Later commits: see `RESUME.md`.
