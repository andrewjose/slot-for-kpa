# Menus and notices (slot AJ 3.2.0)

What changed when this fork's own pages were made to look and work like slot's menus, and its messages were made readable. Three levels: **Plain** (what you see), **Engineer** (how it works, for software engineers who do not make games) and **Deep** (files, rules, numbers). The build spec is `docs/menu-unify/SPEC.md`, the message inventory `docs/menu-unify/TOASTS.md`, the reviews `docs/menu-unify/REVIEW-R2.md`, `REVIEW-R4.md` and `REVIEW-FABLE.md` (test12 has its fixes).

**Status.** The page rules and texts are tested without a device; the Android code is compiled by CI. The pages described here have **not been seen on a device** yet.

---

# Level 1: Plain

## Why
slot draws its own menus. The things this fork added (Cloud Saves, Save Backups, ROM Sync and so on) used plainer pages with buttons, their messages were long, in capitals, at the bottom of the screen, and gone before you had read them.

## What you notice
- **One look.** Every page has slot's lettering, colours and sliding bar. The line under the title explains the row you are on.
- **Settings show their value on the right.** Left and right change it, and also change it back. **Y** opens a longer explanation where there is one.
- **Keep Screen On is on the MENU** (above Settings). The screen stays on, whatever Screen Timeout says, until you put the device to sleep, or pick Let Screen Sleep.
- **Sync Now is on the MENU,** second from the top. It syncs saves and save states, then ROMs, on one page with one line that says how it went. **X** cancels: what has not started is skipped, and nothing is deleted or undone. Unlike ROM Sync's own SYNC NOW, it keeps to Wi-Fi Only, Only While Charging and Pause. It says "up to date" only when everything was looked at and nothing failed. More: [cloud-saves.md](cloud-saves.md), section 14.
- **Library is shorter.** Save things are under **Library > Saves**, ROM things under **Library > ROM Sync**.
- **Messages are short, at the top of the screen.** A problem waits until you have seen it.
- **If a sync replaced a save on this device, you are told,** with the game's name. The old save is in that game's Save Backups > Backups; the whole story is in Help (Y) on the Cloud Saves page.
- **Long jobs show on the page that started them** ("Syncing cloud saves", "Importing saves") and end on a page with the results.
- **When something doesn't start, you get a page, not a flash:** a missing emulator has a row to its store page, a game that can't be opened has rows to refresh the library or choose its folder again.
- **B goes back one page,** and you return to the row you came from, also after Android's folder picker.

## What is safer
- **CHOOSE A SAVE** and **CHOOSE A SAVE STATE** open on this device's card. Pressing A there asks once more. They used to open on KEEP CLOUD, which answered at once. If the cloud has no copy of the save, the page opens on LATER.
- **Reset to Fresh Install opens on CANCEL.** The other rows are RESET and EXPORT SAVES FIRST. Your saves are backed up before a reset either way.
- **Restoring or deleting a backup starts on CANCEL.** An import that would replace a save starts on SKIP EXISTING.
- **Pressing A twice by accident** does not answer the question the first press opened. A question that comes up while a game starts ignores A for 0.6 seconds.
- **Cancel Sync is on X,** so pressing A twice on SYNC NOW does not stop the sync. While your choice between two saves is being applied there is no Cancel.

The wording and order of the save questions, and what each answer does, are the same as before.

---

# Level 2: Engineer

## The starting point
slot's menus are drawn by a Rust renderer straight to the screen, like a game. The fork's pages are ordinary Android windows (a `Dialog` with views in it). There were about 87 places that each built their own window, with their own idea of what B does, what happens on a double press and when a background job may touch the screen. Two of those ideas are dangerous when the page is about save files.

## The approach
We kept Android windows and moved everything that can go wrong into plain code:

- **A page is a function, not a widget tree.** It returns a title, a note, rows and which row to start on, from the current state. It is run again after each change, much as a React component re-renders. The page has no Android types, so a normal unit test can build it, press keys and read the result.
- **One window per task.** Sub-pages replace the content of the same window and form a stack; B pops it. This is a small in-app router.
- **Pages about saves are data in one file per feature,** so a test can hold their exact words, order and starting row. A changed default fails a test.
- **Text comes from slot's renderer.** Android asks the Rust side for a picture of each line in slot's own font, and caches it. That is why the letters match without copying the font logic.

## Races that had to be closed
- **Double press.** Two presses arrive before the second page is on screen. Presses in the first 200 ms of a page, or of a new row under the cursor, do nothing. B and the D-pad always count. A launch question appears a second or two after the press that started the game, so it waits 600 ms.
- **Late results.** A network answer comes back after the player left. The result is applied and announced, but the page changes only if that exact page is still showing.
- **Work that must not start twice.** A page that writes save files is replaced by a progress page, or ignores keys, before the work is handed to a thread.
- **Cancelling an answer.** Cancel stops every cloud run, so it would also stop a save answer between the server and this device. Tests cut an answer off at every request: no copy is ever lost, but the player would be told it failed when the upload was done. So it is not offered there. The Sync Timeout can still end an answer; the question then stays open.
- **A result page that can't be built.** The progress page it should replace ignores every key, so the window closes instead.
- **A worker waiting for an answer** (a launch asks "use the cloud save?"). It blocks for at most two minutes. No answer, B, a page that can't be shown and a closing app all give the answer that changes nothing.
- **The gap between two windows.** Going from Cloud Copies back to Save Backups reads files first. Save Backups now stays open underneath, ignoring keys, so a press in that moment can't reach the paused game.

## Notices
Android's toasts can't be replaced, timed by length or kept until seen. slot has its own queue: one message on screen, three waiting, a newer message about the same topic replaces the older one, and problems wait until slot is in front. A waiting confirmation gets old only once nothing is showing before it. News that a save was replaced is a problem that is dropped last, and it is posted beside the other news of the same sync, not in its place. Each sender says what kind of message it is; nothing is guessed from the words any more, except for texts that come from upstream.

## Trade-offs
- The pages are still Android views, not drawn by slot. Drawing them in Rust stays possible: a page can be written out as JSON.
- The Server Library, Apps and the RetroAchievements panel only got the look.
- Kotlin is compiled in CI only, so each step costs a CI run of about ten minutes.

---

# Level 3: Deep

`K/` = `android/app/src/main/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`.

## Files

| File | Holds |
|---|---|
| `K/ui/SlotPage.kt` | `SlotPage.menu` / `.question`, `SlotPageBuilder`, `PageRow`, `PageContent` (legend, note, `faults()`, `toJson()`), `PageNav` |
| `K/ui/SlotPageSession.kt` | levels, cursor, `SlotPageMemory`, keys, the 200 ms rule (`QUIET_MS`; `ASK_QUIET_MS`, 600 ms, for `SlotAsk`), `OneAnswer` |
| `K/ui/SlotPageHost.kt`, `SlotPageView.kt` | the window and the drawing; the host closes with its Activity |
| `K/ui/SlotAsk.kt` | `blocking(activity, none, timeoutMs)`: 120 s, 300 s for the folder transfer question |
| `K/ui/SlotPrompt.kt`, `K/SlotModalDialog.kt` | the text entry; the window class, which also draws the Server Library's confirmations |
| `K/ui/SlotNotice.kt`, `SlotNoticeBanner.kt` | the notice model and queue; the plate at the top of the front window |
| `K/sync/SyncNow.kt`, `K/sync/android/SyncNowUi.kt` | MENU > Sync Now: the line, the page and the run (pure), and its Android side |
| `K/sync/SyncDetails.kt` | Sync Now > DETAILS: now, queued and recent log lines; a page of text with no rows |
| `K/ui/MenuNative.kt`, `R/menu_native.rs` | `palette()` and `textFace(text, kind, scale)` over JNI |
| `K/roms/RomPages.kt`, `K/saves/SavePages.kt`, `K/saves/cloud/CloudPages.kt`, `K/ui/ShellPages.kt` | the pages, with a test file each |

## Rules a page follows
`SPEC.md` K2 lists ten. The ones that protect saves:
- The cursor never starts on, or falls back to, a `danger` row. `PageContent.faults()` reports a danger row in first place, a label over 28 characters, a note over 2 x 48, and duplicate keys; tests assert it is empty.
- Only a `menu` remembers its row. A `question` starts at `start()` or its first row every time.
- `isCurrent(page)` compares the object, not the id.
- `busy` belongs to the page showing. Opening another page clears it.
- `onClosed` runs once per window, also when the Activity is destroyed.

## Starting rows of the save pages

| Page | Starts on | Before |
|---|---|---|
| CHOOSE A SAVE | this device's card; LATER when the cloud has no copy | KEEP CLOUD; LATER |
| CHOOSE A SAVE STATE | this device's card | KEEP CLOUD |
| confirmation of a card, KEEP BOTH | first row (the copy chosen; USE THE CLOUD COPY) | same |
| launch questions (YOUR SYNCED SAVE, NO SAVE FOUND, CLOUD SAVE CHANGED, SAVE FOLDER) | first row | same |
| turnkey launch pages (CLOUD SAVE NOT REACHED, CLOUD NOT CHECKED, SAVE STATE NOT HERE YET, TWO SAVE STATES, other ROM version; [turnkey-notices.md](turnkey-notices.md)) | first row | new in test13 |
| SAVE CONFLICT, SAVE STATE at launch | CANCEL | same |
| PULL THIS SAVE / STATE | BACK | PULL |
| FIRST CLOUD SYNC, SYNC THIS GAME (paused) | NOT NOW, CANCEL | SYNC, SYNC ONCE |
| PUT BACK THE PREVIOUS STATE? | NOT NOW | PUT IT BACK |
| RESTORE BACKUP / PREVIOUS / AUTOSAVE | CANCEL | RESTORE |
| IMPORT plan | OVERWRITE OLDER ONLY, or SKIP EXISTING when that would replace a save | OVERWRITE OLDER ONLY |
| RESET TO FRESH INSTALL | CANCEL (Andrew, 2026-12-21) | RESET (Andrew, 2026-12-15) |

## Rust to Kotlin
- UI action 64: `show_shell_page(&[..])` queues fields joined by U+001F; `nativePollShellPage` takes the oldest. Kinds: `game` + step (`rom`, `saves`, `core`), `core` + name + `bios` or empty, `settings` + file. A launch the player refused is the flash "Launch cancelled" (`game_stopped_notice`).
- Notices: `kind, topic, title, hint` joined by U+001F. Kinds F, N, E, P, K (an N that is kept until shown) and EK (an E that the full queue drops last: a replaced save).
- `CloudNotices.backgroundSync` / `.syncDone` return a list. `SyncReport.replaced` (every download over an existing save) gives the EK notice; `CloudPrefs.syncNotes` keeps the last six whole sentences for Help. `FileAction.REMOTE_WINS` is never planned since 3.0.20, so its sentence is never made.

## Privacy
`SlotLog` masks `CloudPrefs.logSecrets()`: the password and the server's host name, in any case, and every IP address (`Redact.logLine`), in every line and exception. The host is still shown on the Cloud Saves pages. A host name of three letters or fewer is not masked. A stored password is never put in a form; what is being typed shows as dots.

## Tests and tools
- JVM: `ui/SlotPageTest`, `ui/ShellPagesTest`, `saves/SavePagesTest`, `saves/cloud/CloudPagesTest`, `roms/RomSyncPagesTest`, `roms/RomUiPagesTest`, `ui/SlotNoticeTest`, and `ui/MenuPathsTest`, which reads every "Library > ..." in the sources and compares it with the menus.
- `python3 -I docs/menu-unify/tools/toast_inventory.py . --check` fails when a message site has no entry.
- Rust: `cargo +stable test --offline -p slot-android --lib`, and with `--features runtime-tests` and `RUSTFLAGS="-L /tmp/egllib"`.

## Dead ends
- An Android `Toast` for notices: it lasts 2 or 3.5 s only and can't be replaced.
- Pre-built heading pictures: they can't draw a title made at run time, such as a file name.
- Closing one window before opening the next: it left a moment with no window, and keys went to the shelf or the game.

## Known limits
- Presses on Android's own pickers and the keyboard follow Android, not slot.
- `SlotUi.NATIVE_SKIN = false` brings the old lettering back if a face fails on a device; the pages stay.
- The confirmation after a card and KEEP BOTH start on a row that answers. The copy not chosen is kept in every case.
