# Toasts and transient messages: inventory and plan

Written 2026-12-21 on `spec/menu-unify`, against `int/round-a` (78eeb111). Spec only, no product code changed. Companion to `SPEC.md` (the notice work is packages N1 to N4 there).

Owner's request: "review the toasts, they can be quite crowded and it's hard to catch the info and have them be more descriptive".

Conventions: `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`. "Verified" = read in the code at this commit or measured from it. Nothing here was seen on a device.

The two big tables (sections 6 and 7) are generated: `python3 -I docs/menu-unify/tools/toast_inventory.py .` finds every call site again and rewrites them; `--check` exits 1 when a call site has no entry (use it after any merge into the base).

---

## 1. Summary

<!-- GENERATED:COUNTS -->
Call sites found: Kotlin 208, Rust 111 (100 messages, 11 HUD toast sites). By kind: DROP 9, E 141, F 43, N 66, P 15, PAGE 15, ROW 4, U 26.
<!-- /GENERATED:COUNTS -->

- **323 call sites** show a transient message: 209 in Kotlin, 102 Rust messages, 12 Rust HUD-toast sites (which show one of 119 fixed texts: 49 named, 49 GB palettes, 11 sun levels, 10 sensitivity levels). Plus the three other transient surfaces in section 2.4.
- Why they are hard to catch (all verified, section 3): four different looks in three screen positions; every Kotlin helper shows for 3.5 s whatever the length (some texts run to 190 characters); all text is upper case with wide letter spacing; a toast taller than three lines is cut with no mark; Android shows toasts one after another, so two or three in a row arrive seconds late; a Rust message replaces an unread one; technical causes are pasted into the toast.
- Proposal in one line: **one notice with two short lines, one place, timed by length, queued by slot (not by Android), with progress shown as a state and multi-fact results on a page.**
- Of the 323 sites: 43 stay a one-line flash, 66 become a two-line notice, 141 a problem notice, 15 a progress state, 15 a result or question page, 4 a persistent status line, 11 are removed, 26 are upstream Link / RetroAchievements texts left as they are, 1 is a carrier (the message poll was the second; N1 replaced it).

---

## 2. The four systems today (verified)

### 2.1 Rust HUD toast (drawn by slot)

- `crates/slot-ui/src/toast.rs`: enum `Toast`, fixed texts only, each rasterised once at start-up (`R/runtime.rs:2283`).
- Box: `TOAST_W` 240 x `TOAST_H` 22 canvas pixels, one line, 16 px type that shrinks to 12 px to fit (`toast.rs:213-216`, `text::fit`), centred in a 40 px black plate at 72 % across the top (`hud.rs:13-14`, `toast_rect`).
- Time: `HUD_MS` 1500 ms including a 250 ms fade-out (`hud.rs:10-11`). One at a time: a new toast replaces the one showing (`Hud::toast`, `hud.rs:157`).
- Drawn only in a game, on the Multiplayer page and on the in-game Screen page (`R/runtime.rs:8928`, `:9340`). Not drawn over the shelf or the other menus.
- **Six texts do not fit at full size** (measured with the repo's own `text::fit`, `mockups/src/menu_unify_mockups.rs`): "Shader: Sharp Bilinear" (245 px, drawn at 15 px), "Shader: CRT Geom Deluxe" (264, 14 px), "Shader: Shimmerless CRT" (262, 14 px), "Shader: Dot Matrix Color" (278, 14 px), "Screen: Original Ratio" (243, 15 px), "Screen: Integer (No Crop)" (273, 14 px). This is why `toast::every_toast_is_set_at_full_size` fails and why `slot-ui` is kept out of the Checks workflow (`RESUME.md` "known failures").

### 2.2 Rust message, shown by Android (`set_message`)

- `set_message(String)` (`R/runtime.rs:585`) writes one `static MESSAGE: Mutex<Option<String>>` (`:312`). **It is a mailbox of one**: a second message before the next poll replaces the first, which is never shown.
- Kotlin polls it every 100 ms (`K/MainActivity.kt:1056`, pulse at `:1137`) and shows it as a `SlotToast`. Duration is guessed from the words: 3.5 s if the text contains one of `can't, cannot, couldn't, failed, unavailable, paused, mismatch, needs, check, retry`, else 2 s (`:1062-1067`). So "Custom: koko TV NTSC (3/18)" gets 2 s and any text with "check" in it gets 3.5 s.
- `set_error_message(sentence, cause)` (`:604`) appends the technical cause on a second line when it is 140 characters or less (`error_text`, `:617`), for example an I/O error string. That is the crowded kind: a sentence, then up to 140 characters of cause, in upper case.
- The previous spec called this "the Rust toast" and proposed sending Kotlin messages through it. It is the reverse: Rust messages already go to Android.

### 2.3 Android `SlotToast` (Kotlin)

- `K/SlotToast.kt`: a custom-view Android `Toast`: charcoal plate with a 1 dp rule, the app icon (32 dp), then the text. Text: `label.ttf`, 12.5 sp, **upper case**, letter spacing 0.09, `maxLines = 3`, no ellipsis (`:69-77`). Bottom centre, 60 dp up (`:88`), which is over the last menu row and just above the legend.
- Six helpers (`toast(text)` in `SaveUi`, `CloudUi`, `CloudStatesUi`, `RomUi`, `RomCleanUpPage`, `ServerLibraryActivity`) all use `LENGTH_LONG` = 3.5 s, for "Planning..." as for a 190-character report.
- Android owns the queue: toasts from one app show one after another, each for its full time. Nothing removes a toast that is out of date, and pressing a refused key five times queues the same text five times.
- `SlotToast.userMessage` rewrites a few raw texts (a `java.lang.` or `content://` text becomes "Something went wrong. Check your files.", `:98-115`).
- One site bypasses it: `K/LowerScreenPanel.kt:244` uses a plain Android toast.

### 2.4 Other transient surfaces (not toasts; listed so nothing is missed)

| Surface | Where | Keep? |
|---|---|---|
| RetroAchievements overlay (top left card with badge) | `K/RaAchievementOverlay.kt`, pushed at `K/MainActivity.kt:1081`, `:1122`; compact RA toast `SlotToast.makeRaText` | Keep as is (the owner does not use RetroAchievements). |
| HUD bars (volume, brightness, blue light, rewind) and the fast-forward / link badge | `crates/slot-ui/src/hud.rs` | Keep. Same plate as the HUD toast. |
| Dialog error line (red line inside a page) | `SlotModalDialog.setError`, 12 call sites | Keep; it becomes the page's note line in the page builder (SPEC package K2). |
| Inline busy text on a button ("CHECKING...") | `K/roms/android/RomSettingsPage.kt:105` | This is the pattern the progress kind (4.3) makes general. |
| Status-bar icons (cloud syncing / done / error / unreachable, ROM transfer) | `K/SlotStatusIndicators.kt` | Keep; several notices below become "icon only". |
| Transfer notification | `K/roms/android/RomTransferService.kt:197-233` | Keep (Android requires it). |
| Launch wait screen | cloud check before a launch | Gets the "Downloading save state" line (was a toast). |

---

## 3. Measured limits

### 3.1 Android toast (today)

Every Android page runs under a density override that gives each screen a short side of 426.67 dp (`SlotUi.panelDensityOverride`, `K/SlotUi.kt:71-78`), so the width in dp depends only on the screen shape. Text room = width - 80 dp (17 + 19 padding, 32 icon, 12 gap). Average upper-case glyph with its spacing at 12.5 sp, measured from `label.ttf`: 8.43 dp.

| Screen shape | Text room | Characters per line | Three lines hold |
|---|---|---|---|
| 1:1 (RG Rotate) | 347 dp | about 41 | about 123 |
| 4:3 | 489 dp | about 57 | about 173 |
| 3:2 (KONKR) | 560 dp | about 66 | about 199 |
| 16:9 (Odin 3) | 678 dp | about 80 | about 241 |

The "Size" column in section 6 gives, for each literal text, its length and the lines it takes at 16:9 / 1:1; **cut** marks a text that needs more than three lines on a 1:1 screen, where its end is not shown. Texts built at run time (game titles, reasons) are longer than the literal measured.

Reading time: 3.5 s is comfortable for roughly 50 to 60 characters. Many texts are 100 to 190.

### 3.2 Rust text (the proposal's limits)

Measured with `text::fit` / `line_width` (label font, tracking as the menus):

| Canvas width | Notice room (canvas - 64) | Characters at 16 px | At 13 px (smallest allowed) |
|---|---|---|---|
| 480 (1:1) | 416 px | about 37 | about 48 |
| 640 (4:3) | 576 px | about 51 | about 67 |
| 720 (3:2) | 656 px | about 58 | about 76 |
| 854 (16:9) | 790 px | about 70 | about 92 |

**Text rule for every proposed notice: each line at most 48 characters** (fits every screen: full size from 4:3 up, 13 px on a square screen). A line built with a game title cuts the title, never the sentence (`Using the cloud save` on line 1, the title on line 2).

Menu rows for comparison: a row label is 12.3 px per character at the 0.79 menu scale, so a bare row holds about 46 characters on 4:3 and 33 on 1:1 before it shrinks; with a value column the label gets what the value leaves (`R/runtime/controls_ui.rs:1157-1164`).

---

## 4. Proposed design

### 4.1 One notice, one place

A notice is one or two centred lines in a black plate across the top of the screen, the place and look of the in-game "State Saved" banner (mockup: `mockups/mockup-notice.png`). Line 1 says what happened; line 2, dimmer, says what to do or what it concerns. Upper case stays (it is the slot look); the fix for readability is brevity, not a different face.

### 4.2 Kinds

| Kind | Use | Lines | Time on screen |
|---|---|---|---|
| **F** flash | a confirmation of what the player just did | 1, at most 32 characters | 1.6 s |
| **N** notice | news that needs a sentence | up to 2 | 1.5 s + 55 ms per character, between 2.5 and 6 s |
| **E** problem | something failed or was refused | up to 2 | as N, at least 5 s |
| **P** progress | work has started and will end | 1, with a moving mark | until its result arrives (the result replaces it); 60 s safety limit |
| **PAGE** | several facts, counts, or a choice | a slot page with rows and OK | until closed |
| **ROW** | a state that stays true | a line or value on the page, or a status-bar icon | while true |
| **DROP** | says what the screen already shows | none | |

The sender names the kind. No keyword guessing.

### 4.3 Queue rules (slot's own queue, Android's is no longer used)

1. One notice on screen. A new one waits, at most three wait.
2. Each notice may carry a **topic** (for example `shader`, `sync`, `screen-size`). A new notice with the topic of the one showing replaces it at once; with the topic of a waiting one, it replaces that one. So cycling shaders shows only the last, and a result replaces its own progress line.
3. The same text as the one showing restarts its time and is not queued. (A refused key pressed five times shows one notice.)
4. A waiting F or N older than 4 s is dropped as stale, except news about saves (wire kind `K`: an N that is kept until its turn, and logged if it never gets one). An E is never dropped for an F or N.
5. When the queue is full, the oldest F or N goes first.
6. Nothing is shown while slot is not in front; an E that arrives then is written to the Debug Log and waits until slot is back (changed: see `SPEC.md`, deviation under N1).

### 4.4 Carrier

- **Step 1 (packages N1, N2):** an in-window banner view, `SlotNoticeBanner`, added to each app-owned window: `MainActivity` (which already hosts the RA overlay and the stats text), `SlotModalDialog`, `RaPanelDialog`, `AppsActivity`, `ServerLibraryActivity`. `SlotNotice` (pure Kotlin: kinds, queue, timing) drives whichever window is in front. A banner, not an Android `Toast`: a toast can only last 2 or 3.5 s, cannot be replaced cleanly, and custom toast views are deprecated in Android. `SlotToast` stays only as the fallback when no window is attached.
- **Step 2 (optional, with SPEC package H1):** when a page is drawn by slot itself, the same model is drawn by the Rust renderer in the HUD plate. Until then the banner covers both.
- The Rust HUD toast (2.1) stays for the in-game hotkey flashes. It is already the target look and position.

### 4.5 Rust side (package N3)

- `set_message(String)` becomes `notify(Notice { kind, topic, title, hint })`; `MESSAGE` becomes a queue of up to 8 (`VecDeque`), drained one per poll. Wire format: fields joined by `\u{1f}`; a text with no separator is treated as today (so N1 can ship before N3).
- `set_error_message(sentence, cause)`: sentence and a plain hint on screen; the cause goes to the Debug Log only (it is logged there already, `R/runtime.rs:606-608`).
- `TOAST_W` 240 to 300 so the six shrunk faces draw at 16 px ("Shader: Dot Matrix Color" needs 278); the smallest canvas is 480 wide. Then `every_toast_is_set_at_full_size` passes and `slot-ui` can join Checks (package R1).

### 4.6 Explanations that were toasts

Changing a setting used to explain itself in a toast ("Sync AUTOMATIC: also checks before a launch and uploads after an eject. Use SYNC NOW for the first sync."). In a slot page the value column shows the new value, and the page's one-line note under the heading shows the meaning of the **selected row's current value** (at most 48 characters x 2 lines), for example `Manual: only Sync Now talks to the server`. Longer help is on the Y Help page (SPEC 4.3). So these toasts are DROP, and nothing is lost.

### 4.7 Wrong menu path in texts

19 strings and comments say "Settings > Library > ..." (`grep -rn "Settings > Library" android/app/src/main/java`). Library is on the main menu, not under Settings (`R/runtime.rs:8132`: rows Library, Cart Studio, RetroAchievements, Apps, Settings, About). Every proposed text uses the real path, and after the Library regroup (SPEC package R2) the paths are `Library > ROM Folder`, `Library > Saves > Cloud Saves`, `Library > ROM Sync`.

---

## 5. What each group gets

| Group | Sites | Today | Proposed |
|---|---|---|---|
| In-game hotkey flashes (HUD) | 12 sites, 119 texts | 240 px, 1.5 s | Keep; widen to 300 px. |
| "Couldn't save / load X" (Rust) | 27 | sentence + raw cause, 3.5 s | E: sentence + plain hint; cause to the Debug Log. |
| Refused while playing ("Save and Eject first, ...") | 19 (Kotlin) | six different sentences | E, one text everywhere: `Eject the game first`. |
| Started ... ("Syncing...", "Planning...", "Checking the server...", "Loading previous versions...") | 15 | a 3.5 s toast, then a second toast with the result | P: a busy line or row where the work was started; the result replaces it. |
| Results with several counts (import, clean up ROMs, two folder copies, sync) | 5 | one long toast, up to five sentences | PAGE with one row per count. |
| A setting just changed | 7 | a sentence explaining the new value | DROP: the value column and the row note. |
| Emulator not installed | 5 | "Install X to play Y games." | PAGE with an Open Store Page row. |
| Game or core failed to start | 3 | sentence + cause | PAGE with the rows that fix it. |
| Launch-time cloud news | 11 | one sentence with the title inside | N: fact on line 1, title or consequence on line 2. |
| Needs your choice | 3 | a sentence per game | Status icon and the count on the Cloud Saves row; one N per sync run. |
| Multiplayer and RetroAchievements | 26 | short, upstream's own | U: left as they are; they only move to the new carrier. |

---

## 6. Inventory: Kotlin (209 call sites)

Columns: **Shown** = time on screen today. **Size** = characters of the longest literal, then lines at 16:9 / 1:1. **Kind** = section 4.2. In **Proposed**, `A / B` is line 1 / line 2; `;` separates the texts of one site; `$x` is a value.

<!-- GENERATED:KOTLIN -->
| Where | When | Current text (verbatim; `$x` and `${..}` are filled in at run time) | Shown | Size | Kind | Proposed |
|---|---|---|---|---|---|---|
| `AppsActivity.kt:503` | Apps: star toggle could not be written | `ShellNotices.starNotSaved()` | 3.5 s |  | E | Couldn't save the star / Storage may be full |
| `AppsActivity.kt:517` | Apps: A on an app that will not start | `ShellNotices.appNotOpened()` | 3.5 s |  | E | Couldn't open this app |
| `AppsActivity.kt:536` | Apps: Set Home when slot is already Home | `ShellNotices.alreadyHome()` | 3.5 s |  | F | slot is already the Home app |
| `AppsActivity.kt:546` | Apps: Set Home, no chooser on this Android | `ShellNotices.noHomeChooser()` | 3.5 s |  | E | No Home app chooser on this device / Set it in Android Settings > Apps |
| `LowerScreenPanel.kt:245` | Thor lower screen: Gun or Mouse tab on a game without one (plain Android toast, not SlotToast) | `if (index == MODE_GUN) ShellNotices.noLightGun() else ShellNotices.noMouse()` | 3.5 s |  | F | This game has no light gun (or: no mouse) |
| `MainActivity.kt:743` | Multiplayer: Share code | `ShellNotices.codeCopied()` | 3.5 s |  | N | Code copied / Paste it in a message to your friend |
| `MainActivity.kt:891` | A on a Saturn game, emulator missing | `"Install YabaSanshiro 2 to play Saturn games."` | 3.5 s | 44 ch, 1 / 2 lines | PAGE | Page "YABASANSHIRO 2 NEEDED": Saturn games open in YabaSanshiro 2. Rows: Open Store Page, Back |
| `MainActivity.kt:895` | A on a Dreamcast game, emulator missing | `"Install Flycast to play Dreamcast games."` | 3.5 s | 40 ch, 1 / 1 lines | PAGE | Same page for Flycast |
| `MainActivity.kt:899` | A on an N64 game, emulator missing | `"Install Joey64 to play N64 games."` | 3.5 s | 33 ch, 1 / 1 lines | PAGE | Same page for Joey64 |
| `MainActivity.kt:903` | A on a PS2 game, emulator missing | `"Install ARMSX2 to play PS2 games."` | 3.5 s | 33 ch, 1 / 1 lines | PAGE | Same page for ARMSX2 |
| `MainActivity.kt:906` | A on a PSP game, emulator missing | `"Install PPSSPP to play PSP games."` | 3.5 s | 33 ch, 1 / 1 lines | PAGE | Same page for PPSSPP |
| `MainActivity.kt:928` | Main menu: RetroAchievements row threw | `ShellNotices.raNotOpened()` | 3.5 s |  | E | Couldn't open RetroAchievements |
| `MainActivity.kt:952` | Main menu: Apps row threw | `ShellNotices.appsNotOpened()` | 3.5 s |  | E | Couldn't open Apps |
| `MainActivity.kt:1163` | After a save: copies to the save folders failed or were deferred | "Game saved. The copy for the other core will be made later." / "Game saved, but some copies to your save folders failed." | 3.5 s |  | N | "Game saved / The other core's copy is made later" ; failure: E "Game saved in slot / Some copies to your save folder failed" |
| `MainActivity.kt:1470` | Start-up: last RA sign-out did not finish | `"Last RA sign-out unfinished. Unlocks safe."` | 3.5 s | 42 ch, 1 / 1 lines | U | keep |
| `MainActivity.kt:2207` | Launch: save folder unreadable | `ShellNotices.saveFolderUnreadable()` | 3.5 s |  | E | Save folder can't be read / This game uses slot's own save for now |
| `MainActivity.kt:2947` | RA sign out while a game runs | `"Eject your game before signing out."` | 3.5 s | 35 ch, 1 / 1 lines | U | keep |
| `MainActivity.kt:2992` | RA sign out, unlocks pending | `"Unlocks still saving. Sign-out cancelled."` | 3.5 s | 41 ch, 1 / 1 lines | U | keep |
| `MainActivity.kt:3018` | RA sign out failed | `"Couldn't sign out. Restart slot. and try again."` | 3.5 s | 47 ch, 1 / 2 lines | U | keep |
| `MainActivity.kt:3037` | RA signed out | `"Signed out of RA. Unlocks kept."` | 3.5 s | 31 ch, 1 / 1 lines | U | keep |
| `MainActivity.kt:3040` | RA sign out unfinished | `"Sign-out unfinished. Unlocks kept."` | 3.5 s | 34 ch, 1 / 1 lines | U | keep |
| `MainActivity.kt:3112` | RA signed in | `"Signed in as " + result.username + ". Preparing achievements…"` | 3.5 s | 25 ch, 1 / 1 lines | U | keep |
| `MainActivity.kt:3163` | Library > Share Core Saves while a game is in | `ShellNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `MainActivity.kt:3169` | Share Core Saves could not be written | `ShellNotices.settingNotSaved()` | 3.5 s |  | E | Couldn't save this setting |
| `MainActivity.kt:3173` | Share Core Saves changed | `ShellNotices.shareCoreSaves(enabled)` | 3.5 s |  | N | "Share Core Saves: On / Cores that run the same game share its save" ; "Share Core Saves: Off / Each core keeps its own save" |
| `MainActivity.kt:3181` | Refresh Library with no ROM folder | `"${it.title}\n${it.hint}"` | 2 s | 23 ch, 1 / 1 lines | E | No ROM folder yet / Library > ROM Folder |
| `MainActivity.kt:3189` | Refresh Library, folder permission lost | `"${it.title}\n${it.hint}"` | 2 s | 23 ch, 1 / 1 lines | E | "$which" folder access expired / Choose it again in Library |
| `MainActivity.kt:3226` | ROM folder lookup failed while saves are With ROMs | `ShellNotices.romFolderReadOnly()` | 3.5 s |  | E | ROM folder is read-only / Saves stay in slot until you choose it again |
| `MainActivity.kt:3338` | REMOVE A FOLDER answered | `if (saved) ShellNotices.folderRemoved(romFolderName(folder) ?: "That folder") else ShellNotices.settingNotSaved()` | 3.5 s | 11 ch, 1 / 1 lines | N | "$folder removed / Its saves and states stay" ; failure E "Couldn't save this setting" |
| `MainActivity.kt:3376` | System ROM folder: Use All Systems | `if (saved) ShellNotices.usesAllSystems(system.label) else ShellNotices.settingNotSaved()` | 3.5 s |  | N | $system uses the All Systems folder |
| `MainActivity.kt:3404` | Save folder row in the debug "Emulation Lab" build only (release builds return no message) | "Emulation Lab: external saves/states disabled to protect Slot data." (android/app/src/debug/java/fyi/slot/konkr/SlotBuildBehavior.kt:53) | 3.5 s |  | E | keep: a developer-only text |
| `MainActivity.kt:3431` | Save / State folder: With ROMs chosen | `if (saved) ShellNotices.savesWithRoms(states) else ShellNotices.settingNotSaved()` | 3.5 s |  | N | "Saves go with the ROMs" (or States) / Each system's folder, by core |
| `MainActivity.kt:3489` | Console save folder: Use All Systems | `if (saved) ShellNotices.usesAllSystems(console.label) else ShellNotices.settingNotSaved()` | 3.5 s |  | N | $console uses the All Systems folder |
| `MainActivity.kt:3501` | same as 3438, from the picker | "Emulation Lab: external saves/states disabled to protect Slot data." | 3.5 s |  | E | keep |
| `MainActivity.kt:3513` | Folder picker could not open | `ShellNotices.noFolderPicker()` | 3.5 s |  | E | Couldn't open the folder picker |
| `MainActivity.kt:3528` | BIOS folder picker could not open | `ShellNotices.noFolderPicker()` | 3.5 s |  | E | Couldn't open the folder picker |
| `MainActivity.kt:3547` | BIOS folder imported | `ShellNotices.biosReady()` | 3.5 s |  | N | BIOS ready / Used from the next game you start |
| `MainActivity.kt:3565` | BIOS import failed | `ShellNotices.biosFailed()` | 3.5 s |  | E | Couldn't import BIOS files / Check the folder and try again |
| `MainActivity.kt:3602` | File picker could not open | `ShellNotices.noFilePicker()` | 3.5 s |  | E | Couldn't open the file picker |
| `MainActivity.kt:3621` | Interface > Save Log done | `ShellNotices.logSaved(romFolderName(folder!!) ?: "your save folder")` | 3.5 s | 16 ch, 1 / 1 lines | N | Log saved / $folder/logs |
| `MainActivity.kt:3622` | Save Log with no log | `ShellNotices.noDebugLog()` | 3.5 s |  | E | No Debug Log yet / Turn it on in Settings > Interface |
| `MainActivity.kt:3656` | Screenshot hotkey | `ShellNotices.screenshot(saved)` | 3.5 s |  | F | "Screenshot saved" ; failure E "Couldn't save the screenshot" |
| `MainActivity.kt:3674` | Delete Wallpaper failed | `ShellNotices.wallpaperNotRemoved()` | 3.5 s |  | E | Couldn't remove the wallpaper |
| `MainActivity.kt:3722` | Wallpaper / theme imported | `ShellNotices.wallpaperUpdated()` | 3.5 s |  | F | Wallpaper updated |
| `MainActivity.kt:3725` | Wallpaper import failed | `ShellNotices.fileNotImported( error.message?.takeIf { it.startsWith("Wallpaper must") })` | 3.5 s | 14 ch, 1 / 1 lines | E | "Couldn't import this file" ; a "Wallpaper must ..." reason goes on line 2 |
| `MainActivity.kt:3742` | Update: Android blocks installs from slot | `"Allow updates from slot. in Android settings."` | 3.5 s | 45 ch, 1 / 2 lines | PAGE | Page "ALLOW UPDATES": one line, row Open Android Settings, Back |
| `MainActivity.kt:3767` | Previous Versions opened | `"Loading previous versions..."` | 3.5 s | 28 ch, 1 / 1 lines | P | Busy line "Loading versions" on the page that opens, no toast |
| `MainActivity.kt:3811` | Roll back: settings backup failed | `ShellNotices.settingsBackupFailed()` | 3.5 s |  | E | Couldn't back up settings / Nothing was changed |
| `MainActivity.kt:3814` | Roll back: download started | `Notice.guess("Downloading ${entry.versionName}...").copy(topic = "rollback")` | 3.5 s | 35 ch, 1 / 1 lines | P | Busy row "Downloading $version" on the SWITCH TO page (with percent if cheap) |
| `MainActivity.kt:3818` | Roll back: download failed | `ShellNotices.downloadFailed(entry.versionName)` | 3.5 s |  | E | Couldn't download $version / Nothing was changed |
| `MainActivity.kt:3845` | Reset to Fresh Install: backup started | `"Backing up saves..."` | 3.5 s | 19 ch, 1 / 1 lines | P | Busy line on the reset page |
| `MainActivity.kt:3852` | Reset: backup done | `ShellNotices.resetBackups(made)` | 3.5 s |  | N | "Backed up $made saves" ; "No saves needed a backup" |
| `MainActivity.kt:3881` | Settings reset | `"Settings reset. Restart slot. to apply them."` | 3.5 s | 44 ch, 1 / 2 lines | PAGE | The reset page ends on "Settings reset. Restart slot to apply." with one row: Restart Now |
| `MainActivity.kt:3944` | Redo All Labels failed | `ShellNotices.labelsNotRedone()` | 3.5 s |  | E | Couldn't redo the labels |
| `MainActivity.kt:3949` | Redo All Labels started | `ShellNotices.redoingLabels(result.removed, result.kept)` | 3.5 s |  | N | Redoing $n labels / Keeping your $kept picks |
| `MainActivity.kt:3963` | SELECT menu R1 (rescrape one label): five texts via say() | "You picked this label yourself, so it was kept." / "This game's label can't be rescraped." / "No internet: the label can't be rescraped now." / "Rescraping label…" / "Couldn't rescrape this label." | 3.5 s |  | N | "Label kept: you picked it" ; "This label can't be rescraped" ; "No internet / The label can't be rescraped now" ; P "Rescraping label" ; "Couldn't rescrape this label" |
| `MainActivity.kt:3982` | Rescrape finished | `ShellNotices.labelRescraped(saved, removed)` | 3.5 s |  | N | "Label updated" ; "No label found / The old box art was removed" ; "No new label found / The label was not changed" |
| `MainActivity.kt:4071` | Cart Studio: picture picker failed | `ShellNotices.noPictures()` | 3.5 s |  | E | Couldn't open your pictures |
| `MainActivity.kt:4129` | Cart label picker with nothing selected | `ShellNotices.selectGameFirst()` | 3.5 s |  | E | Select a game first |
| `MainActivity.kt:4140` | Remove custom label failed | `ShellNotices.labelNotRemoved()` | 3.5 s |  | E | Couldn't remove this label |
| `MainActivity.kt:4146` | Custom label removed | `ShellNotices.labelRemoved()` | 3.5 s |  | F | Label removed |
| `MainActivity.kt:4194` | Custom label imported | `ShellNotices.labelUpdated()` | 3.5 s |  | F | Label updated |
| `MainActivity.kt:4197` | Custom label import failed | `ShellNotices.labelNotImported( error.message?.takeIf { it.startsWith("Labels must") })` | 3.5 s | 11 ch, 1 / 1 lines | E | "Couldn't import this label" ; a "Labels must ..." reason goes on line 2 |
| `MainActivity.kt:4263` | System ROM folder picked | `ShellNotices.folderGivesSystem(romSystem.label)` | 3.5 s |  | N | $system games come from this folder |
| `MainActivity.kt:4278` | Extra ROM folder already present | `ShellNotices.folderAlreadyInLibrary()` | 3.5 s |  | E | That folder is already in the library |
| `MainActivity.kt:4281` | Extra ROM folder added | `ShellNotices.folderAdded(romFolderName(folder) ?: "The folder")` | 3.5 s | 10 ch, 1 / 1 lines | N | $folder added / Its games join the shelves |
| `MainActivity.kt:4293` | Save / state folder picked, copy starts | `request.console?.let { "${it.label} ${kind.lowercase()} folder selected. Copying its $what there…" } ?: "$kind folder selected. Copying your $what there…"` | 3.5 s | 73 ch, 1 / 2 lines | P | Busy notice "Copying $what to the folder" until the result (4416) replaces it |
| `MainActivity.kt:4304` | Picked folder not usable | `ShellNotices.noFolderAccess()` | 3.5 s |  | E | Couldn't use this folder / Choose it again |
| `MainActivity.kt:4350` | Copy to the new save folder finished (up to four sentences) | `text` | 3.5 s |  | PAGE | Result page "SAVES COPIED": rows Copied n, Folder's old copies kept n (.before-transfer), Kept beside n (.slot), Failed n; OK. When nothing needed copying: N "Saves were already in the folder" |
| `MainActivity.kt:4498` | Library scan hit the ROM limit | `ShellNotices.libraryTooBig(count)` | 3.5 s |  | E | ROM folder too big / $count games ready, the rest were skipped |
| `MainActivity.kt:4500` | Library scan done | `ShellNotices.gamesReady(count)` | 3.5 s |  | F | $count games ready |
| `MainActivity.kt:4556` | Scan hit the limit (second path) | `ShellNotices.someGamesSkipped()` | 3.5 s |  | E | ROM folder too big / Some games were skipped |
| `MainActivity.kt:4568` | Refresh Library, nothing changed | `ShellNotices.libraryUpToDate()` | 3.5 s |  | F | Library is up to date |
| `roms/android/RomCleanUpPage.kt:59` | Clean Up ROMs opened | `"Checking the server..."` | 3.5 s | 22 ch, 1 / 1 lines | P | Busy line on the page that opens |
| `roms/android/RomCleanUpPage.kt:70` | Clean Up ROMs: check failed | `RomUiText.cleanUpCheckFailed()` | 3.5 s |  | E | Couldn't check the server / Nothing was removed |
| `roms/android/RomCleanUpPage.kt:186` | Clean Up ROMs: removal finished (1 to 3 sentences) | "Removed N file(s), freed X." / "Removed N file(s); M could not be deleted and stay listed." + " Kept K game(s) changed on this device since the list; their files were not deleted." | 3.5 s |  | PAGE | Result page: Removed n files, Freed n, Could not delete n, Kept (changed here) n; OK |
| `roms/android/RomCleanUpPage.kt:190` | Removal threw | `RomUiText.cleanUpRemoveFailed()` | 3.5 s |  | E | Something went wrong / Some files may not have been removed |
| `roms/android/RomSettingsPage.kt:35` | ROM Sync opened | `"Reading ROM folders..."` | 3.5 s | 22 ch, 1 / 1 lines | P | Busy line on the page that opens |
| `roms/android/RomSettingsPage.kt:68` | Tap on a server folder slot has no shelf for | `RomUiText.noShelf()` | 3.5 s |  | E | slot has no shelf for this folder |
| `roms/android/RomSettingsPage.kt:79` | ROM Sync: UNDO pressed | "<DIR> is <mode> again." | 3.5 s |  | DROP | The value column shows the mode; no notice |
| `roms/android/RomSettingsPage.kt:83` | ROM Sync: system mode changed | "<DIR>: <from> -> <to>. [Automatic passes skip it.] Tap UNDO below the systems to change it back." | 3.5 s |  | DROP | The value column shows the mode, left/right undoes it; no notice, no UNDO row |
| `roms/android/RomSettingsPage.kt:159` | Ignore rule saved but matches nothing | `RomUiText.ruleSavedNoMatch()` | 3.5 s |  | N | Rule saved / It matches no file yet |
| `roms/android/RomSettingsPage.kt:202` | Removed On This Device: Forget | `RomUiText.forgot(e.path.substringAfterLast('/'))` | 3.5 s |  | N | Forgot $file / It can download again |
| `roms/android/RomUi.kt:93` | ROM Sync core message: a conflict copy could not be moved aside | "Couldn't move <file> aside; it was left alone." (RomSyncCore.kt:368) | 3.5 s |  | E | Couldn't move $file aside / It was left alone |
| `roms/android/RomUi.kt:165` | Server Library missing from the build | `RomUiText.serverLibraryMissing()` | 3.5 s |  | E | Server Library is not in this build |
| `roms/android/RomUi.kt:168` | Server Library failed to open | `RomUiText.serverLibraryOpenFailed()` | 3.5 s |  | E | Couldn't open the Server Library |
| `roms/android/RomUi.kt:211` | Check Now: server unreachable | `RomUiText.serverUnreachable()` | 3.5 s |  | E | Server can't be reached |
| `roms/android/RomUi.kt:213` | Check Now: nothing to do / stale list | `RomUiText.automaticNothing(r.listingOk)` | 3.5 s |  | N | "Nothing to transfer" ; "Server list is out of date / Only safe downloads were planned" |
| `roms/android/ServerLibraryActivity.kt:329` | Server Library: Cancel on the running file | `RomUiText.cancelledFile()` | 3.5 s |  | N | File cancelled / Its part is kept 7 days and resumes |
| `roms/android/ServerLibraryActivity.kt:336` | Server Library: Cancel on a waiting file | `RomUiText.removedFromQueue(waiting.path.substringAfterLast('/'))` | 3.5 s |  | N | $file removed from the queue |
| `roms/android/ServerLibraryActivity.kt:338` | Cancel with nothing running | `RomUiText.nothingTransferring()` | 3.5 s |  | F | Nothing is transferring |
| `roms/android/ServerLibraryActivity.kt:345` | Clear queue | `RomUiText.queueCleared()` | 3.5 s |  | F | Transfer queue cleared |
| `roms/android/ServerLibraryActivity.kt:785` | Ignore: already ignored | `RomUiText.alreadyIgnored()` | 3.5 s |  | F | Already ignored on this device |
| `roms/android/ServerLibraryActivity.kt:798` | Ignore applied | `RomUiText.ignoredCount(games)` | 3.5 s |  | N | $n games ignored on this device |
| `roms/android/ServerLibraryActivity.kt:807` | Fetch Missing: nothing missing | `RomUiText.nothingMissing(sys.uppercase(Locale.ROOT))` | 3.5 s |  | F | Nothing is missing for $SYS |
| `roms/android/ServerLibraryActivity.kt:814` | Get: planning | `"Planning..."` | 3.5 s | 11 ch, 1 / 1 lines | P | Busy state on the button strip ("Planning") |
| `roms/android/ServerLibraryActivity.kt:821` | Get: no ROM folder for a system | `RomUiText.noRomFolder(noFolder.uppercase(Locale.ROOT))` | 3.5 s |  | E | No ROM folder for $SYS / Library > ROM Folder |
| `roms/android/ServerLibraryActivity.kt:833` | Get: nothing to do | `RomUiText.getNothing(plan.notes.firstOrNull())` | 3.5 s |  | N | plan note, else "Already on this device" |
| `roms/android/ServerLibraryActivity.kt:842` | Get: planning failed | `RomUiText.planFailed()` | 3.5 s |  | E | Couldn't plan that / Nothing was changed |
| `roms/android/ServerLibraryActivity.kt:855` | Sync folder: planning | `"Planning..."` | 3.5 s | 11 ch, 1 / 1 lines | P | Busy state on the button strip |
| `roms/android/ServerLibraryActivity.kt:859` | Sync folder: no ROM folder | `RomUiText.noRomFolder(sys.uppercase(Locale.ROOT))` | 3.5 s |  | E | No ROM folder for $SYS / Library > ROM Folder |
| `roms/android/ServerLibraryActivity.kt:869` | Sync folder: in step | `RomUiText.matchesServer(sys.uppercase(Locale.ROOT))` | 3.5 s |  | F | $SYS matches the server |
| `roms/android/ServerLibraryActivity.kt:875` | Sync folder: planning failed | `RomUiText.planFailed()` | 3.5 s |  | E | Couldn't plan that / Nothing was changed |
| `roms/android/ServerLibraryActivity.kt:928` | Run plan: conflict copies could not be renamed | `RomUiText.renameFailed(failedFrom.size)` | 3.5 s |  | E | $n files could not be renamed / They were left alone |
| `roms/android/ServerLibraryActivity.kt:960` | Run plan: nothing to do | `RomUiText.nothingToTransfer()` | 3.5 s |  | F | Nothing to transfer |
| `roms/android/ServerLibraryActivity.kt:962` | Run plan: queued | `RomUiText.filesQueued(items.size)` | 3.5 s |  | N | $n files added to the queue |
| `roms/android/ServerLibraryActivity.kt:973` | Run plan: start failed | `RomUiText.startFailed()` | 3.5 s |  | E | Couldn't start the transfers |
| `saves/android/SaveUi.kt:266` | Any save job threw (export, import, clean up, backups) | `SaveUiText.notice(NoticeKind.PROBLEM, "Something went wrong", "No save was deleted. See the Debug Log")` | 3.5 s | 38 ch, 1 / 1 lines | E | Something went wrong / No save was deleted. See the Debug Log |
| `saves/android/SaveUi.kt:351` | Export: file picker failed | `NoticeKind.PROBLEM, "Couldn't open the file picker"` | 3.5 s | 29 ch, 1 / 1 lines | E | Couldn't open the file picker |
| `saves/android/SaveUi.kt:364` | Export: zip write failed | `NoticeKind.PROBLEM, "Couldn't write the zip", e.message ?: "error"` | 3.5 s | 22 ch, 1 / 1 lines | E | Couldn't write the zip / (reason, one line) |
| `saves/android/SaveUi.kt:370` | Export finished | `SaveUiText.exportNotice(result.saves, result.states, result.warnings.size + result.ambiguousLoose.size)` | 3.5 s |  | N | "Exported $n saves and $m states" ; "No saves were found to export" (notes: line 2 "See the Debug Log for $k notes") |
| `saves/android/SaveUi.kt:384` | Import while a game is in | `SaveUiText.EJECT_FIRST` | 3.5 s |  | E | Eject the game first |
| `saves/android/SaveUi.kt:516` | Import: file picker failed | `NoticeKind.PROBLEM, "Couldn't open the file picker"` | 3.5 s | 29 ch, 1 / 1 lines | E | Couldn't open the file picker |
| `saves/android/SaveUi.kt:528` | Import from beside the games: none usable | `SaveUiText.looseNoneNotice(scan.ambiguous.size, scan.otherFolder.size)` | 3.5 s |  | N | "No saves found beside your games" ; with reasons: PAGE with one row per reason |
| `saves/android/SaveUi.kt:544` | Import: not a slot saves zip | `NoticeKind.PROBLEM, "Not a slot saves zip"` | 3.5 s | 20 ch, 1 / 1 lines | E | Not a slot saves zip |
| `saves/android/SaveUi.kt:548` | Import: file unreadable | `NoticeKind.PROBLEM, "Couldn't read that file"` | 3.5 s | 23 ch, 1 / 1 lines | E | Couldn't read that file |
| `saves/android/SaveUi.kt:552` | Import: zip has no saves | `NoticeKind.PROBLEM, "No saves in that file"` | 3.5 s | 21 ch, 1 / 1 lines | E | No saves in that file |
| `saves/android/SaveUi.kt:586` | Apply import while a game is in | `SaveUiText.EJECT_FIRST` | 3.5 s |  | E | Eject the game first |
| `saves/android/SaveUi.kt:593` | Apply import: zip unreadable the second time | `NoticeKind.PROBLEM, "Couldn't read the zip again", "Nothing was changed"` | 3.5 s | 27 ch, 1 / 1 lines | E | Couldn't read the zip again / Nothing was changed |
| `saves/android/SaveUi.kt:599` | Import finished (up to five sentences; lengthened on int/round-a) | importDone(): "Imported N save file(s) for M game(s)." + " K game(s) skipped (no backup or no save folder)." + " F failed part-way; slot. kept a backup first." + " C game(s) changed since the list was shown and was/were left alone. Import again to see it/them." | 3.5 s |  | PAGE | Result page "IMPORT DONE": rows Imported n files for m games, Skipped n, Failed n (backup kept), Changed since the list n; OK |
| `saves/android/SaveUi.kt:641` | Save Backups on a game slot keeps no saves for | `"slot. keeps no saves for this game."` | 3.5 s | 35 ch, 1 / 1 lines | E | No saves kept for this game |
| `saves/android/SaveUi.kt:734` | Back Up Now | `when (outcome) { is BackupOutcome.Created -> if (view.playing) "Backed up the save as last saved." else "Backup saved." BackupOutcome.NothingToBackUp -> "There is no save to back up yet." is BackupOutcome.Failed -> "Couldn't back up: ${outcome.message}" },` | 3.5 s | 36 ch, 1 / 1 lines | N | "Backup saved" ; while playing: "Backup saved / From the last in-game save" ; "No save to back up yet" ; E "Couldn't back up / (reason)" |
| `saves/android/SaveUi.kt:769` | Restore while playing | `SaveUiText.BLOCKED_RESTORE` | 3.5 s |  | E | Eject the game first / Then Select, Y on the shelf |
| `saves/android/SaveUi.kt:808` | Restore while playing (second check) | `SaveUiText.BLOCKED_RESTORE` | 3.5 s |  | E | same as 739 |
| `saves/android/SaveUi.kt:814` | Backup has no main save file | `"This backup has no main save file to restore."` | 3.5 s | 45 ch, 1 / 2 lines | E | This backup has no save file |
| `saves/android/SaveUi.kt:818` | Restore finished | `describeRestore(saves.restore.restore(view.game, candidate, saves.backupSource))` | 3.5 s |  | N | "Backup restored / The game uses it from the next start" ; E "Couldn't restore / (reason)" |
| `saves/android/SaveUi.kt:837` | Rename backup failed | `"Couldn't rename that backup."` | 3.5 s | 28 ch, 1 / 1 lines | E | Couldn't rename that backup |
| `saves/android/SaveUi.kt:854` | Delete backup failed | `"Couldn't delete that backup."` | 3.5 s | 28 ch, 1 / 1 lines | E | Couldn't delete that backup |
| `saves/android/SaveUi.kt:908` | Launch: missing save restored from slot's mirror | `"Restored your save for ${game.title}."` | 3.5 s | 37 ch, 1 / 1 lines | N | Save restored for $game |
| `saves/android/SaveUi.kt:912` | Launch: mirror restore failed | `"Couldn't restore a save: ${result.message}"` | 3.5 s | 42 ch, 1 / 1 lines | E | Couldn't restore a save / (reason) |
| `saves/android/SaveUi.kt:1017` | Saves Next To My Games while playing | `SaveUiText.EJECT_FIRST` | 3.5 s |  | E | Eject the game first |
| `saves/android/SaveUi.kt:1073` | Folder picker failed | `NoticeKind.PROBLEM, "Couldn't open the folder picker"` | 3.5 s | 31 ch, 1 / 1 lines | E | Couldn't open the folder picker |
| `saves/android/SaveUi.kt:1080` | Saves Next To My Games while playing (later step) | `SaveUiText.EJECT_FIRST` | 3.5 s |  | E | Eject the game first |
| `saves/android/SaveUi.kt:1087` | Could not create the saves folder | `NoticeKind.PROBLEM, "Couldn't create the \"$name\" folder"` | 3.5 s | 36 ch, 1 / 1 lines | E | Couldn't create the "$name" folder |
| `saves/android/SaveUi.kt:1092` | Could not open the saves folder | `NoticeKind.PROBLEM, "Couldn't open the \"$name\" folder"` | 3.5 s | 34 ch, 1 / 1 lines | E | Couldn't open the "$name" folder |
| `saves/android/SaveUi.kt:1138` | Apply while playing | `SaveUiText.EJECT_FIRST` | 3.5 s |  | E | Eject the game first |
| `saves/android/SaveUi.kt:1147` | Saves folder set up and copied (report.summary(), several counts) | SiblingSavesFolder report.summary() | 3.5 s |  | PAGE | Result page with one row per count; OK |
| `saves/android/SaveUi.kt:1182` | Picked folder not usable | `NoticeKind.PROBLEM, "Couldn't use that folder", "Choose it again"` | 3.5 s | 24 ch, 1 / 1 lines | E | Couldn't use that folder / Choose it again |
| `saves/cloud/android/CloudStatesUi.kt:593` | Sync Now: no time left for the states | `CloudNotices.problem("States not synced: time cap reached", "Press Sync Now to continue")` | 3.5 s | 35 ch, 1 / 1 lines | N | States not synced: time cap reached / Press Sync Now to continue |
| `saves/cloud/android/CloudStatesUi.kt:712` | Launch: cloud state accepted, download starts | `"Downloading the save state..."` | 3.5 s | 29 ch, 1 / 1 lines | P | The launch wait screen says "Downloading save state" |
| `saves/cloud/android/CloudStatesUi.kt:713` | Launch: resuming from the cloud state | `CloudNotices.news("Resuming from the cloud state")` | 3.5 s | 29 ch, 1 / 1 lines | N | Resuming from the cloud state |
| `saves/cloud/android/CloudStatesUi.kt:714` | Launch: cloud state download failed | `CloudNotices.problem("Couldn't get the cloud state", "Starting as usual")` | 3.5 s | 28 ch, 1 / 1 lines | E | Couldn't get the cloud state / Starting as usual |
| `saves/cloud/android/CloudStatesUi.kt:746` | After launch: the cloud state did not load (28 words) | `CloudNotices.problem("Cloud state didn't load", "Started from the save. Eject to undo")` | 3.5 s | 36 ch, 1 / 1 lines | N | Cloud state didn't load / Started from the save. Eject to undo |
| `saves/cloud/android/CloudStatesUi.kt:797` | Options: Undo with nothing to undo | `CloudNotices.flash("No cloud state to undo")` | 3.5 s | 22 ch, 1 / 1 lines | F | No cloud state to undo |
| `saves/cloud/android/CloudStatesUi.kt:806` | Undo while playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudStatesUi.kt:814` | Previous state put back | `CloudNotices.news("Previous state is back", CloudNotices.fit(game.title))` | 3.5 s | 22 ch, 1 / 1 lines | N | Previous state is back / $game |
| `saves/cloud/android/CloudStatesUi.kt:817` | Put back failed | `CloudNotices.problem("Couldn't put the state back", failureText(e))` | 3.5 s | 27 ch, 1 / 1 lines | E | Couldn't put the state back / (reason) |
| `saves/cloud/android/CloudStatesUi.kt:885` | Sync found a new state question | "The save state of <game> changed here and in the cloud: choose one (Settings > Library > Cloud Saves > CHOOSE SAVES)." | 3.5 s |  | ROW | Status icon plus the Choose Saves count; one N per run: "$n games need your choice / Library > Saves > Cloud Saves" |
| `saves/cloud/android/CloudStatesUi.kt:983` | Restore Autosave while playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudStatesUi.kt:1017` | Autosave restored | `CloudNotices.news( "Autosave restored", CloudNotices.fit(game.title, suffix = ", ${autosaveTime(e.madeMs)}"))` | 3.5 s | 27 ch, 1 / 1 lines | N | Autosave restored / $game, $time |
| `saves/cloud/android/CloudStatesUi.kt:1021` | Autosave restore failed | `CloudNotices.problem("Couldn't restore the autosave", failureText(x))` | 3.5 s | 29 ch, 1 / 1 lines | E | Couldn't restore the autosave / (reason) |
| `saves/cloud/android/CloudStatesUi.kt:1049` | States-only sync finished (report.summary()) | `CloudNotices.statesSummary(report)` | 3.5 s |  | N | States: $up up, $down down (zero parts left out) |
| `saves/cloud/android/CloudUi.kt:196` | Save Backups: Cloud Sync row, save name cannot be stored | `CloudNotices.problem("Can't pause this game", "Its save name can't be stored")` | 3.5 s | 29 ch, 1 / 1 lines | E | Can't pause this game |
| `saves/cloud/android/CloudUi.kt:199` | Save Backups: Cloud Sync paused / on | "Cloud sync PAUSED for <game>: nothing is uploaded or downloaded for it (saves and states) until you turn it back on." / "Cloud sync ON for <game> again: the next sync compares it as usual." | 3.5 s |  | DROP | The row's value shows PAUSED / ON; the explanation moves to the page note |
| `saves/cloud/android/CloudUi.kt:619` | Options: Sync Mode changed | "Sync OFF: nothing talks to the server, not even SYNC NOW." / "Sync MANUAL: only SYNC NOW talks to the server." / "Sync AUTOMATIC: also checks before a launch and uploads after an eject. Use SYNC NOW for the first sync." | 3.5 s |  | DROP | Value column shows the mode; the one-line meaning becomes the selected row's note (see 4.6) |
| `saves/cloud/android/CloudUi.kt:630` | Options: Launch Check Budget changed | "With Wait for cloud check on, a launch now waits up to <t> for the cloud." | 3.5 s |  | DROP | Value column; row note "How long a launch waits for the cloud" |
| `saves/cloud/android/CloudUi.kt:636` | Options: Sync Timeout changed | "A sync may now run as long as it needs." / "A sync run stops after <t> and carries on at the next SYNC NOW." | 3.5 s |  | DROP | Value column; row note "A sync run stops after this long" |
| `saves/cloud/android/CloudUi.kt:652` | Test Connection started | `"Testing the server..."` | 3.5 s | 21 ch, 1 / 1 lines | P | Busy line on the Cloud Saves page ("Testing $host"); the result page follows |
| `saves/cloud/android/CloudUi.kt:700` | Sync Now while playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudUi.kt:701` | Sync Now with mode OFF | `CloudNotices.problem("Sync mode is Off", "Change it in Options")` | 3.5 s | 20 ch, 1 / 1 lines | E | Sync mode is Off / Change it in Options |
| `saves/cloud/android/CloudUi.kt:702` | Sync Now without a server | `CloudNotices.problem("Set the server and login first")` | 3.5 s | 30 ch, 1 / 1 lines | E | Set the server and login first |
| `saves/cloud/android/CloudUi.kt:705` | Sync Now started | `"Syncing cloud saves... (Cloud Saves page: CANCEL SYNC stops it)"` | 3.5 s | 63 ch, 1 / 2 lines | P | Status row on the page: "Syncing: n of m" with the Cancel Sync row; status-bar icon elsewhere |
| `saves/cloud/android/CloudUi.kt:721` | Cancel Sync | `if (n > 0) CloudNotices.news("Cancelling the sync") else CloudNotices.flash("No sync is running")` | 3.5 s | 19 ch, 1 / 1 lines | N | "Cancelling the sync" ; F "No sync is running" |
| `saves/cloud/android/CloudUi.kt:737` | Sync stopped before it listed the server | "Timed out after <t>: press SYNC NOW to continue." / "Cancelled: press SYNC NOW to continue." | 3.5 s |  | N | "Sync cancelled" or "Sync timed out after $t" / Nothing was changed |
| `saves/cloud/android/CloudUi.kt:759` | Sync refused: playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudUi.kt:760` | Sync refused: one is running | `CloudNotices.alreadyRunning()` | 3.5 s |  | F | A sync is already running |
| `saves/cloud/android/CloudUi.kt:764` | Sync failed | `CloudNotices.syncFailed(outcome.failure)` | 3.5 s |  | E | Couldn't sync / (cause, one line; full cause in Sync Report) |
| `saves/cloud/android/CloudUi.kt:780` | Once per session: server storage warning | StorageCheck.warning() | 3.5 s |  | ROW | Line on the Cloud Saves page only (already stored in prefs.storageWarning); no notice |
| `saves/cloud/android/CloudUi.kt:795` | Background sync: clock warning, once per session | ClockCheck.warning() | 3.5 s |  | ROW | Line on the Cloud Saves page plus the status-bar mark; no notice |
| `saves/cloud/android/CloudUi.kt:800` | Sync finished (syncToast: up to four parts joined) | "Cloud saves: <summary>." + states summary + first notice + "N need(s) your choice ..." | 3.5 s |  | PAGE | Sync Now opened by the player ends on the SYNC REPORT page (exists); a background sync shows at most one N: "Cloud saves: $up up, $down down" or "$n saves need your choice" |
| `saves/cloud/android/CloudUi.kt:801` | Sync Now: clock warning (second toast right after the result) | ClockCheck.warning() | 3.5 s |  | ROW | Row on the Sync Report page |
| `saves/cloud/android/CloudUi.kt:839` | Restore Previous while playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudUi.kt:854` | Restore Previous: nothing to restore | `CloudNotices.redacted(CloudUiText.restorePreviousResult(PreviousSave.Result.NoPrevious, game.title), ::scrub)` | 3.5 s |  | N | No earlier save to put back / $game |
| `saves/cloud/android/CloudUi.kt:882` | Restore Previous done / failed | `CloudNotices.redacted(CloudUiText.restorePreviousResult(result, game.title), ::scrub)` | 3.5 s |  | N | "Previous save restored / $game" ; E "Couldn't restore the previous save / (reason)" |
| `saves/cloud/android/CloudUi.kt:890` | First sync started | `"Syncing cloud saves..."` | 3.5 s | 22 ch, 1 / 1 lines | P | Status row, as 703 |
| `saves/cloud/android/CloudUi.kt:929` | Sync This Game started | `"Syncing ${game.title}... (Cloud Saves page: CANCEL SYNC stops it)"` | 3.5 s | 65 ch, 1 / 2 lines | P | Busy row on the page it was started from |
| `saves/cloud/android/CloudUi.kt:934` | Sync This Game before the first sync | `CloudNotices.firstSyncFirst()` | 3.5 s |  | E | Do the first sync first / Cloud Saves > Sync Now |
| `saves/cloud/android/CloudUi.kt:953` | Sync This Game refused: playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudUi.kt:954` | refused: running | `CloudNotices.alreadyRunning()` | 3.5 s |  | F | A sync is already running |
| `saves/cloud/android/CloudUi.kt:955` | refused: first sync pending | `CloudNotices.firstSyncFirst()` | 3.5 s |  | E | Do the first sync first / Cloud Saves > Sync Now |
| `saves/cloud/android/CloudUi.kt:956` | failed | `CloudNotices.syncFailed(outcome.failure)` | 3.5 s |  | E | Couldn't sync / (cause, one line) |
| `saves/cloud/android/CloudUi.kt:957` | refused: first sync pending (other path) | `CloudNotices.firstSyncFirst()` | 3.5 s |  | E | as 950 |
| `saves/cloud/android/CloudUi.kt:973` | Cloud Copies opened | `"Looking at the cloud copies of ${game.title}..."` | 3.5 s | 47 ch, 1 / 2 lines | P | Busy line on the page that opens |
| `saves/cloud/android/CloudUi.kt:996` | Cloud Copies unreadable | `CloudNotices.copiesUnreadable(s)` | 3.5 s |  | E | Couldn't read the cloud copies / (cause, one line) |
| `saves/cloud/android/CloudUi.kt:1013` | Cloud Copies: A on this device's own card | `"This is the save on this device."` | 3.5 s | 32 ch, 1 / 1 lines | DROP | The card is an info row (not selectable); no notice |
| `saves/cloud/android/CloudUi.kt:1042` | Pull copy while playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudUi.kt:1054` | Copy pulled | `CloudNotices.news("Cloud copy is on this device", "Undo: Save Backups > Restore Previous")` | 3.5 s | 37 ch, 1 / 1 lines | N | Cloud copy is on this device / Undo: Save Backups > Restore Previous |
| `saves/cloud/android/CloudUi.kt:1059` | Pull failed | `CloudNotices.redacted(CloudNotices.pullFailed(r.message), ::scrub)` | 3.5 s |  | E | Couldn't pull it / (reason) |
| `saves/cloud/android/CloudUi.kt:1074` | Pull state while playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudUi.kt:1085` | State pulled / failed | `if (slot != null) CloudNotices.stateInSlot(CloudUiText.slotName(slot), game.title) else CloudNotices.redacted(CloudNotices.pullFailed(why), ::scrub),` | 3.5 s |  | N | "State is in slot $n / $game" ; E "Couldn't pull it / (reason)" |
| `saves/cloud/android/CloudUi.kt:1115` | Choose A Save: cloud card with no cloud copy | `"The cloud has no copy of this save."` | 3.5 s | 35 ch, 1 / 1 lines | DROP | The card is drawn dim and not selectable |
| `saves/cloud/android/CloudUi.kt:1248` | Answer a state question while playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudUi.kt:1252` | Answer while Clean Up Save Names runs | `CloudNotices.cleanUpRunning()` | 3.5 s |  | E | Clean Up Save Names is running / Answer again when it has finished |
| `saves/cloud/android/CloudUi.kt:1259` | State question answered | `CloudNotices.redacted(CloudUiText.stateResolved(r, game.title), ::scrub)` | 3.5 s |  | N | "Done / $game's save state" ; "It changed meanwhile / The next sync looks again" ; E "Couldn't apply the choice / (reason)" |
| `saves/cloud/android/CloudUi.kt:1290` | Answer a save question while playing | `CloudNotices.ejectFirst()` | 3.5 s |  | E | Eject the game first |
| `saves/cloud/android/CloudUi.kt:1295` | Answer while Clean Up runs | `CloudNotices.cleanUpRunning()` | 3.5 s |  | E | as 1241 |
| `saves/cloud/android/CloudUi.kt:1302` | Answer with cloud sync off | `CloudNotices.problem("Cloud sync is off or not set up")` | 3.5 s | 31 ch, 1 / 1 lines | E | Cloud sync is off or not set up |
| `saves/cloud/android/CloudUi.kt:1309` | Save question answered | `CloudNotices.redacted(CloudUiText.resolved(r, c.game.title), ::scrub)` | 3.5 s |  | N | "Done / $game" ; "It changed meanwhile / The next sync asks again" ; E "Couldn't apply the choice / (reason)" |
| `saves/cloud/android/CloudUi.kt:1381` | Launch: missing save restored from the cloud | `CloudNotices.restored(game.title)` | 3.5 s |  | N | Cloud save restored / $game |
| `saves/cloud/android/CloudUi.kt:1387` | Launch: cloud restore failed | `CloudNotices.redacted(CloudNotices.restoreFailed(missing.message), ::scrub)` | 3.5 s |  | E | Couldn't restore the cloud save / (reason) |
| `saves/cloud/android/CloudUi.kt:1404` | Launch check: server silent | `CloudUiText.notCheckedToast(NotCheckedWhy.UNREACHABLE, prefs.launchBudgetMs)` | 3.5 s |  | N | Cloud check skipped: no answer in $t / Your save is compared when you exit |
| `saves/cloud/android/CloudUi.kt:1415` | Launch check not done (five causes) | "Cloud check skipped (<cause>); your save is compared when you exit." causes: "server did not answer in <t>", "another sync was running", "the check failed", "sync mode is Manual", "Wait for cloud check is off" | 3.5 s |  | N | Cloud check skipped: $cause / Your save is compared when you exit |
| `saves/cloud/android/CloudUi.kt:1420` | Launch: newer cloud save used | `CloudNotices.news("Using the cloud save", "It changed on another device")` | 3.5 s | 28 ch, 1 / 1 lines | N | Using the cloud save / It changed on another device |
| `saves/cloud/android/CloudUi.kt:1429` | Launch: cloud save needs a choice | "The cloud save for <game> was not used: it needs your choice (Settings > Library > Cloud Saves > CHOOSE SAVES)." | 3.5 s |  | N | Cloud save not used: needs your choice / Library > Saves > Cloud Saves |
| `saves/cloud/android/CloudUi.kt:1503` | Launch: synced save restored | `CloudNotices.restored(game.title)` | 3.5 s |  | N | Cloud save restored / $game |
| `saves/cloud/android/CloudUi.kt:1540` | Launch: cloud save used after the ask | `CloudNotices.using(game.title)` | 3.5 s |  | N | Using the cloud save / $game |
| `saves/cloud/android/CloudUi.kt:1543` | Launch: cloud save download failed (two sentences joined) | `CloudNotices.problem("Couldn't get the cloud save", CloudNotices.COMPARED_AT_EXIT)` | 3.5 s | 27 ch, 1 / 1 lines | E | Couldn't get the cloud save / Your save is compared when you exit |
| `saves/cloud/android/CloudUi.kt:1548` | Launch: needs a choice (second path) | `CloudUiText.needsChoiceToast()` | 3.5 s |  | N | as 1418 |
<!-- /GENERATED:KOTLIN -->

Not in the table: the six `toast(text)` helpers themselves (`SaveUi.kt:228`, `CloudUi.kt:331`, `CloudStatesUi.kt:546`, `RomUi.kt:132`, `RomCleanUpPage.kt:53`, `ServerLibraryActivity.kt:148`), which become calls into `SlotNotice`.

## 7. Inventory: Rust (102 messages, 12 HUD sites)

Rust messages are shown by Android for 3.5 s when the text has one of the ten keywords (2.2), else 2 s; the table works that out per text. `set_error_message` sites show the sentence plus the cause line.

<!-- GENERATED:RUST -->
| Where | When | Current text (verbatim; `$x` and `${..}` are filled in at run time) | Shown | Size | Kind | Proposed |
|---|---|---|---|---|---|---|
| `runtime.rs:1945` | Start-up: settings.json or controls.json was damaged | "<what> couldn't be read in full: kept a copy, <detail>" (settings.rs:607) | 2 s |  | PAGE | Page "SETTINGS REPAIRED": "Settings couldn't be read in full. A copy was kept." Row OK |
| `runtime.rs:2736` | Slot button during a link that must relaunch | `Notice::note("Press A to eject, then reinsert to play solo.")` | 2 s | 45 ch, 1 / 2 lines | U | keep |
| `runtime.rs:2939` | Shader hotkey lands on Custom (koko) | `Notice::flash(format!("Custom: {}", cut(&title, notify::LINE - 8))).topic("shader")` | 2 s | 10 ch, 1 / 1 lines | F | Custom: $title |
| `runtime.rs:2943` | Shader hotkey: HUD toast "Shader: <name>" (37 fixed faces) | `toast` | HUD, 1.5 s | 1 line, 240 px | F | keep; six shrink today (section 3) |
| `runtime.rs:2950` | Colour-correction hotkey with a shader that already corrects | `text::color_in_shader()` | 2 s |  | N | Color correction is part of this shader |
| `runtime.rs:2964` | Colour-correction hotkey: HUD toast | `if self.game_settings().colour_for(platform) { Toast::ColourOn } else { Toast::ColourOff }` | HUD, 1.5 s | 1 line, 240 px | F | keep ("Color Correction On" / "Off") |
| `runtime.rs:2971` | Load-state hotkey: HUD toast | `Toast::StateLoaded` | HUD, 1.5 s | 1 line, 240 px | F | keep ("State Loaded") |
| `runtime.rs:2972` | Load-state hotkey failed | `text::load_state(), &err` | 3.5 s |  | E | Couldn't load this save state |
| `runtime.rs:2980` | Save-state hotkey: HUD toast | `Toast::StateSaved` | HUD, 1.5 s | 1 line, 240 px | F | keep ("State Saved") |
| `runtime.rs:2990` | State saved but the copy to the state folder failed | `text::state_not_copied(), &err` | 3.5 s |  | E | State saved in slot / Not copied to your state folder |
| `runtime.rs:3004` | Run-Ahead hotkey: HUD toast | `match after { 1 => Toast::RunAhead1, 2 => Toast::RunAhead2, _ => Toast::RunAheadOff, }` | HUD, 1.5 s | 1 line, 240 px | F | keep |
| `runtime.rs:3032` | GB palette hotkey: HUD toast (palette name) | `Toast::Palette(palette)` | HUD, 1.5 s | 1 line, 240 px | F | keep |
| `runtime.rs:3194` | Multiplayer: WAN chosen before the relay is ready | `Notice::problem("WAN link isn't ready yet. L1 for LAN.")` | 2 s | 37 ch, 1 / 1 lines | U | keep |
| `runtime.rs:3200` | Multiplayer: WAN in a build without a relay | `Notice::problem("WAN Multiplayer isn't set up in this build.")` | 2 s | 43 ch, 1 / 1 lines | U | keep |
| `runtime.rs:3265` | Multiplayer menu after a link ended | `Notice::problem("Eject and reinsert the cartridge to link again.")` | 2 s | 47 ch, 1 / 2 lines | U | keep |
| `runtime.rs:3269` | Multiplayer: no cartridge identity | `Notice::problem("Multiplayer needs a valid cartridge.")` | 3.5 s | 36 ch, 1 / 1 lines | U | keep |
| `runtime.rs:3275` | Multiplayer: SNES on bsnes | `Notice::problem("Multiplayer needs the Snes9x core.")` | 3.5 s | 34 ch, 1 / 1 lines | U | keep |
| `runtime.rs:3285` | Multiplayer: gpSP, wireless game | `Notice::problem("No Multiplayer with gpSP. Try mGBA.")` | 2 s | 35 ch, 1 / 1 lines | U | keep |
| `runtime.rs:3293` | Multiplayer: gpSP, unsupported protocol | `Notice::problem("gpSP can't link this game yet. Try mGBA.")` | 3.5 s | 40 ch, 1 / 1 lines | U | keep |
| `runtime.rs:3300` | Multiplayer: gpSP, unsupported mode | `Notice::problem("gpSP can't link this game. Try mGBA on both.")` | 3.5 s | 44 ch, 1 / 2 lines | U | keep |
| `runtime.rs:3392` | Multiplayer: link serial error with no game | (error string from ensure_gpsp_link_serial) | 2 s |  | U | keep |
| `runtime.rs:3445` | Multiplayer failed: the reason string, also shown on the Multiplayer page | (reason passed to fail_multiplayer; SlotToast shortens a "Multiplayer:" text over 90 characters to "Multiplayer failed. Check both consoles.") | 2 s | 11 ch, 1 / 1 lines | DROP | The Multiplayer page already shows the failure; drop the second copy as a toast |
| `runtime.rs:3808` | Link recovery failed | `Notice::problem(message), &reason` | 3.5 s |  | U | keep |
| `runtime.rs:3828` | Link dropped in game: HUD toast | `link_fault_toast(fault)` | HUD, 1.5 s | 1 line, 240 px | U | keep ("The other player left" / "BIOS doesn't match") |
| `runtime.rs:4076` | Eject while Run-Ahead rollback is unsafe | `text::unsafe_eject_again()` | 2 s |  | E | Paused to protect your save / Eject again to quit without saving |
| `runtime.rs:4088` | Save and Eject: the state had no in-game save yet | `Notice::note("In-game save kept").hint("This state has none yet")` | 2 s | 23 ch, 1 / 1 lines | N | In-game save kept / This state has none yet |
| `runtime.rs:4207` | Android could not prepare the game (three sentences by cause) | "Couldn't read this game file. Refresh the library, or choose your ROM folder again." / "Couldn't read your save folder. Choose it again in Library." / "Couldn't open this game. Check the ROM and core." (+ cause line) | 3.5 s |  | PAGE | Page "COULDN'T OPEN THIS GAME": line by cause, rows Refresh Library / Choose ROM Folder / Back |
| `runtime.rs:4457` | Save States ring: load failed | `text::load_state(), &err` | 3.5 s |  | E | Couldn't load this save state |
| `runtime.rs:4473` | Save States ring: Undo refused | "Run-Ahead state unsafe; restart from disk" / "Undo unavailable during Multiplayer" / "Nothing to undo" / "Undo expired (30 seconds)" (game.rs:2987-2992) | 2 s |  | N | "Nothing to undo" ; "Undo expired (30 seconds)" ; "No undo during Multiplayer" ; E "Run-Ahead state unsafe / Restart the game" |
| `runtime.rs:4550` | Game menu during a link that must relaunch | `Notice::problem("Eject the cartridge to play solo.")` | 2 s | 33 ch, 1 / 1 lines | U | keep |
| `runtime.rs:5101` | Core picker: core file missing | `text::core_missing(core.text())` | 2 s |  | E | $core isn't installed |
| `runtime.rs:5114` | Core picker: choice not saved | `text::core_choice(), &err` | 3.5 s |  | E | Couldn't save the core choice |
| `runtime.rs:5625` | Game start with cheats on | `Notice::flash(if cheats_on == 1 { "1 cheat on".into() } else { format!("{cheats_on} cheats on") })` | 2 s | 21 ch, 1 / 1 lines | F | "1 cheat on" / "$n cheats on" (keep) |
| `runtime.rs:5636` | Core failed to start | `text::core_not_started(core.text(), &error.to_string()), &error` | 3.5 s |  | PAGE | Page "COULDN'T START <CORE>": one plain line, rows Try The Other Core (when one exists) / Back; cause to the Debug Log |
| `runtime.rs:5643` | A on a game with no ROM folder | `text::no_rom_folder()` | 2 s |  | E | No ROM folder yet / Library > ROM Folder |
| `runtime.rs:5750` | Screen-size hotkey: not saved | `text::screen_size(), &err` | 3.5 s |  | E | Couldn't save the screen size |
| `runtime.rs:5854` | Custom shader chosen, none installed (once per session) | `text::no_custom_shaders()` | 2 s |  | E | No Custom shaders in this build |
| `runtime.rs:5868` | Cycle Custom preset, none installed | `text::no_custom_shaders()` | 2 s |  | E | same as 5875 |
| `runtime.rs:5882` | Cycle Custom preset | `Notice::flash(format!("Custom: {title}{tail}")).topic("shader")` | 2 s | 21 ch, 1 / 1 lines | F | Custom: $title ($i/$n) |
| `runtime.rs:5889` | Set default Custom preset, none installed | `text::no_custom_shaders()` | 2 s |  | E | same as 5875 |
| `runtime.rs:5896` | Y on the Custom row: default preset set | `Notice::note("Default Custom preset").hint(cut(&title, notify::LINE)) .topic("shader")` | 2 s | 21 ch, 1 / 1 lines | N | Default Custom preset / $title |
| `runtime.rs:5920` | Custom preset failed to load | `text::preset_failed(title)` | 2 s |  | E | Couldn't load $title / Showing the plain picture |
| `runtime.rs:6060` | LCD Effect / shader page reset | `Notice::flash(if pages == &LcdPage::LCD[..] { "LCD Effect reset" } else { "Shader settings reset" })` | 2 s | 21 ch, 1 / 1 lines | F | "LCD Effect reset" ; "Shader settings reset" |
| `runtime.rs:6120` | LCD Effect forces Integer: HUD toast | `toast` | HUD, 1.5 s | 1 line, 240 px | F | keep ("Screen: Integer (LCD)") |
| `runtime.rs:6200` | Screen-size hotkey: HUD toast | `self.video_mode_toast()` | HUD, 1.5 s | 1 line, 240 px | F | keep; two shrink today (section 3) |
| `runtime.rs:6225` | Screen size hides the bezel | `Notice::note(message).topic("screen-size")` | 2 s | 11 ch, 1 / 1 lines | N | "No bezel in Stretch" ; "The slot bezel needs Integer" |
| `runtime.rs:6589` | Systems > Screen Size not saved | `text::screen_size(), &err` | 3.5 s |  | E | Couldn't save the screen size |
| `runtime.rs:6601` | Default Core: core file missing | `text::core_missing(core.text())` | 2 s |  | E | $core isn't installed |
| `runtime.rs:6606` | Default Core not saved | `text::default_core(), &err` | 3.5 s |  | E | Couldn't save the default core |
| `runtime.rs:6689` | FDS: disk side / disk change started | `Notice::flash(action.message().trim_end_matches('.')).topic("disc")` | 2 s | 4 ch, 1 / 1 lines | P | "Changing disk side" / "Changing disk" (no dots; replaced when the swap ends) |
| `runtime.rs:6692` | FDS change failed | `text::change_disk()` | 2 s |  | E | Couldn't change the disk |
| `runtime.rs:6700` | PS1 disc changed | `Notice::flash(format!("Disc {disc} of {of}")).topic("disc")` | 2 s | 19 ch, 1 / 1 lines | F | Disc $n of $m |
| `runtime.rs:6703` | PS1 disc change failed | `text::change_disc()` | 2 s |  | E | Couldn't change the disc |
| `runtime.rs:6818` | Pause > Screen: Color Correction on a correcting shader | `text::color_in_shader()` | 2 s |  | N | as 2972 |
| `runtime.rs:6826` | Pause menu row not allowed while linked | `text::not_during_multiplayer()` | 2 s |  | U | keep ("Not available during Multiplayer.") |
| `runtime.rs:6847` | Per-game setting not saved | `text::game_settings(), &error` | 3.5 s |  | E | Couldn't save this game's settings |
| `runtime.rs:6884` | Pause > Emulation while linked | `text::not_during_multiplayer()` | 2 s |  | U | keep |
| `runtime.rs:6889` | Run-Ahead blocked (SMA4) | `Notice::note("Run-Ahead is off for this game").hint("It protects the save")` | 2 s | 30 ch, 1 / 1 lines | N | Run-Ahead is off for this game / It protects the save |
| `runtime.rs:6894` | Run-Ahead blocked (mGBA flash) | `Notice::note("Run-Ahead is off with mGBA here").hint("It protects the save")` | 2 s | 31 ch, 1 / 1 lines | N | Run-Ahead is off with mGBA here / It protects the save |
| `runtime.rs:6899` | Run-Ahead unsupported | `Notice::note("No Run-Ahead for this game")` | 2 s | 26 ch, 1 / 1 lines | N | No Run-Ahead for this game |
| `runtime.rs:6912` | Per-game emulation not saved | `text::game_settings(), &error` | 3.5 s |  | E | Couldn't save this game's settings |
| `runtime.rs:6931` | Sun hotkey while linked | `text::not_during_multiplayer()` | 2 s |  | U | keep |
| `runtime.rs:6953` | Sun hotkey: HUD toast | `match profile.sun(light_sensor(), self.sun_top()) { crate::emulation::SUN_SENSOR => Toast::SunSensor, crate::emulation::SUN_AUTO => Toast::SunAuto, sun => Toast::Sun(sun), }` | HUD, 1.5 s | 1 line, 240 px | F | keep |
| `runtime.rs:6972` | Frame pacing not saved | `text::game_settings(), &error` | 3.5 s |  | E | Couldn't save this game's settings |
| `runtime.rs:6995` | Sensitivity hotkey: HUD toast | `Toast::Motion(profile.motion())` | HUD, 1.5 s | 1 line, 240 px | F | keep |
| `runtime.rs:7001` | Sensitivity not saved | `text::game_settings(), &error` | 3.5 s |  | E | Couldn't save this game's settings |
| `runtime.rs:7011` | Sun not saved | `text::game_settings(), &error` | 3.5 s |  | E | Couldn't save this game's settings |
| `runtime.rs:7022` | Reset to global while linked | `text::not_during_multiplayer()` | 2 s |  | U | keep |
| `runtime.rs:7029` | Reset to global failed | `text::reset_game_settings(), &error` | 3.5 s |  | E | Couldn't reset this game's settings |
| `runtime.rs:7064` | Reset to Fresh Install failed | `text::reset_settings(), &error` | 3.5 s |  | E | Couldn't reset the settings |
| `runtime.rs:7072` | Any settings change not saved | `text::settings(), &error` | 3.5 s |  | E | Couldn't save settings / Storage may be full |
| `runtime.rs:7147` | Favorite star not saved | `text::favorite(), &error` | 3.5 s |  | E | Couldn't save this favorite |
| `runtime.rs:7303` | Interface > Clear Log | `Notice::flash("Debug Log cleared")` | 2 s | 17 ch, 1 / 1 lines | F | Debug Log cleared |
| `runtime.rs:7532` | Settings: Color Correction on a correcting shader | `text::color_in_shader()` | 2 s |  | N | as 2972 |
| `runtime.rs:8516` | Save States ring: delete failed | `text::delete_state(), &err` | 3.5 s |  | E | Couldn't delete this save state |
| `runtime.rs:8555` | Save States with none | `text::no_save_states( &self.controls.hotkeys.label(crate::controls::Action::SaveState))` | 2 s |  | N | No save states yet / SELECT + R1 saves one (name the keys from the Hotkeys page: they can be remapped on int/round-a) |
| `runtime.rs:9045` | Thor lower screen: pointer device taken / released | `Notice::flash(match &change.device { Some(name) => format!("Port {port}: {}", cut(name, notify::LINE - 8)), None => format!("Port {port}: pad"), }).topic("pointer")` | 2 s | 16 ch, 1 / 1 lines | F | "Port $n: $device" ; "Port $n: pad" |
| `runtime.rs:9312` | Back from sleep with an unsafe Run-Ahead state | `text::unsafe_eject_twice()` | 2 s |  | E | Paused to protect your save / Eject twice to quit without saving |
| `runtime/cart_library.rs:150` | Cart Library with no games | `Notice::problem("No games yet")` | 2 s | 12 ch, 1 / 1 lines | E | No games yet |
| `runtime/cart_library.rs:235` | Cart Library drafts saved | `Notice::flash(if saved == 1 { "1 cartridge saved".into() } else { format!("{saved} cartridges saved") })` | 2 s | 24 ch, 1 / 1 lines | F | $n cartridges saved |
| `runtime/cart_studio.rs:902` | Cart Studio saved | `Notice::flash("Cartridge saved")` | 2 s | 15 ch, 1 / 1 lines | F | Cartridge saved |
| `runtime/cart_studio.rs:909` | Cart Studio: no storage root | `text::cartridge()` | 2 s |  | E | Couldn't save the cartridge |
| `runtime/cart_studio.rs:916` | Label not saved | `text::label(), &error` | 3.5 s |  | E | Couldn't save the label |
| `runtime/cart_studio.rs:931` | File name band not saved | `text::file_name_setting(), &error` | 3.5 s |  | E | Couldn't save the file name setting |
| `runtime/cart_studio.rs:948` | Shell not saved | `text::shell(), &error` | 3.5 s |  | E | Couldn't save the shell |
| `runtime/cart_studio.rs:963` | X on a cart with no label | `Notice::problem("This cartridge has no label")` | 2 s | 27 ch, 1 / 1 lines | E | This cartridge has no label |
| `runtime/cart_studio.rs:969` | File name band not saved | `text::file_name_setting(), &error` | 3.5 s |  | E | Couldn't save the file name setting |
| `runtime/cart_studio.rs:974` | X on a cart: file name band toggled | `Notice::flash(if on { "File name: Shown" } else { "File name: Hidden" }) .topic("file-name")` | 2 s | 17 ch, 1 / 1 lines | F | keep ("File name: Shown" / "Hidden") |
| `runtime/cheats_ui.rs:28` | Cheats while linked | `Notice::problem("Cheats are off during Multiplayer.")` | 2 s | 34 ch, 1 / 1 lines | U | keep |
| `runtime/cheats_ui.rs:34` | Cheats on a disc system | `Notice::note(format!("No cheats for {} games yet", cut(platform.name(), notify::LINE - 24)))` | 2 s | 26 ch, 1 / 1 lines | N | No cheats for $system games yet |
| `runtime/cheats_ui.rs:69` | Cheat change refused by the core | `text::cheats(), &error` | 3.5 s |  | E | Couldn't change the cheats |
| `runtime/cheats_ui.rs:100` | Y on Cheats | `Notice::flash("All cheats off")` | 2 s | 14 ch, 1 / 1 lines | F | All cheats off |
| `runtime/controls_ui.rs:88` | Controls not saved | `text::controls(), &error` | 3.5 s |  | E | Couldn't save controls |
| `runtime/controls_ui.rs:426` | External pad claims Port 2 | `Notice::note("Controller 2") .hint(cut(&self.pad_name(Some(fp.as_str())), notify::LINE))` | 2 s | 12 ch, 1 / 1 lines | N | Controller 2 / $pad |
| `runtime/controls_ui.rs:462` | Port 2 pad pressed during a link | `Notice::problem("Controller 2 is off during Multiplayer.")` | 2 s | 39 ch, 1 / 1 lines | U | keep |
| `runtime/controls_ui.rs:512` | Map: key needed by the menus | `Notice::problem(format!("Menus need this key for {holder}")) .hint(format!("Move {holder} first"))` | 2 s | 32 ch, 1 / 1 lines | E | Menus need this key for $button / Move $button first |
| `runtime/controls_ui.rs:528` | Map: SLOT key to a game button | `Notice::problem("This button can't be used in games")` | 3.5 s | 34 ch, 1 / 1 lines | E | This button can't be used in games |
| `runtime/controls_ui.rs:545` | Hotkey Button: key not allowed | `Notice::problem(format!("{} can't be the Hotkey Button", controls::hotkey_key_name(slot)))` | 3.5 s | 29 ch, 1 / 1 lines | E | $key can't be the Hotkey Button |
| `runtime/controls_ui.rs:568` | Hotkey: key belongs to a fixed action | `Notice::problem(format!("{} belongs to {}", controls::hotkey_key_name(slot), owner.label()))` | 2 s | 16 ch, 1 / 1 lines | E | $key belongs to $action |
| `runtime/controls_ui.rs:572` | Hotkey: another action lost its key | `Notice::note(format!("{} now has no key", lost.label()))` | 2 s | 17 ch, 1 / 1 lines | N | $action now has no key |
| `runtime/controls_ui.rs:574` | Hotkey: L3/R3 with the modifier | `Notice::note(format!("In Boktai, {button} + {} sets the sun", controls::hotkey_key_name(slot)))` | 2 s | 37 ch, 1 / 1 lines | N | In Boktai, $button + $key sets the sun |
| `runtime/controls_ui.rs:635` | Controller disconnected in game (game pauses) | `Notice::problem(format!("Controller {} disconnected", port + 1)) .hint("Game paused")` | 3.5 s | 26 ch, 1 / 1 lines | E | Controller $n disconnected / Game paused |
| `runtime/controls_ui.rs:666` | Controls: reset | `Notice::flash("Controls reset")` | 2 s | 14 ch, 1 / 1 lines | F | Controls reset |
| `runtime/controls_ui.rs:698` | Port page: Map with the pad off | `Notice::problem("Turn on the controller first")` | 2 s | 28 ch, 1 / 1 lines | E | Turn on the controller first |
| `runtime/controls_ui.rs:704` | Port page: clearing a key the menus need | `Notice::problem(format!("Menus need {}", controls::BUTTONS[button].0)) .hint("Map it to another key")` | 2 s | 21 ch, 1 / 1 lines | E | Menus need $button / Map it to another key |
| `runtime/controls_ui.rs:722` | Port reset | `Notice::flash(format!("Port {} reset", port + 1))` | 2 s | 13 ch, 1 / 1 lines | F | Port $n reset |
| `runtime/controls_ui.rs:747` | Layout reset | `Notice::flash("Controls reset")` | 2 s | 14 ch, 1 / 1 lines | F | Controls reset |
| `runtime/controls_ui.rs:769` | Layout port without a controller | `Notice::problem(format!("Choose Port {}'s controller first", port + 1))` | 2 s | 33 ch, 1 / 1 lines | E | Choose Port $n's controller first |
| `runtime/controls_ui.rs:790` | Layout port reset | `Notice::flash(format!("Port {} reset", port + 1))` | 2 s | 13 ch, 1 / 1 lines | F | Port $n reset |
| `runtime/controls_ui.rs:815` | Hotkeys: A on a fixed action | `Notice::note(format!("{} is always {}", action.label(), self.controls.hotkeys.label(action)))` | 2 s | 15 ch, 1 / 1 lines | N | $action is always $keys |
| `runtime/controls_ui.rs:829` | Hotkeys reset | `Notice::flash("Hotkeys reset")` | 2 s | 13 ch, 1 / 1 lines | F | Hotkeys reset |
<!-- /GENERATED:RUST -->

### 7.1 HUD toast texts (`crates/slot-ui/src/toast.rs:155-211`)

All 1.5 s, one line, 240 px. Keep every text; the six marked draw smaller than the rest today.

| Texts | Count | Note |
|---|---|---|
| "State Saved", "State Loaded" | 2 | keep |
| "Use gpSP to link", "Can't link this game", "Link ended", "The other player left", "BIOS doesn't match" | 5 | upstream Link, keep |
| "Color Correction On" / "Off" | 2 | keep |
| "Shader: Off", "LCD3x", "Grid", "Dot", "Simpletex" (twice), "LCD Grid V2", "Grid V2 + GBA", "zfast LCD", "LCD1x", "AGB-001", "AGS-001", "Sharp Bilinear"\*, "zfast-crt", "GDV Trinitron", "CRT Geom Deluxe"\*, "crt-pi", "fakelottes", "crt-aperture", "Dot Matrix", "crt-easymode", "crt-hyllian", "SABR", "Super Eagle", "xBR-lv2", "Shimmerless CRT"\*, "crt-1tap", "crt-2tap", "Dot Matrix Color"\* | 29 | \* shrunk today; fixed by the 300 px box |
| "Screen: Integer", "Original Ratio"\*, "Stretch", "Integer (No Crop)"\*, "4:3", "Integer (LCD)" | 6 | \* shrunk today |
| GB palette names (`GbPalette::label`, `crates/slot-store/src/gb_palette.rs:5`) | 49 | keep; none shrinks |
| "Sun: 0" to "Sun: 10", "Sun: Sensor", "Sun: Auto" | 13 | keep |
| "Sensitivity: 1" to "10" | 10 | keep |
| "Run-Ahead: Off", "1 Frame", "2 Frames" | 3 | keep |

---

## 8. Tests that run without a device

- `SlotNoticeTest` (JVM, pure): timing per kind and length; queue rules 1 to 6 with a fake clock; topic replace; duplicate restart; stale drop; an E survives a full queue; wire-format parse (with and without separators).
- `NoticeTextTest` (JVM): every text constant that is a notice has lines of at most 48 characters (a table of the `*Text` objects' notice functions with sample arguments).
- Rust: `notify` queue keeps order and caps at 8; `error_text` never returns the cause; `every_toast_is_set_at_full_size` passes; one test per PAGE replacement that the old message is no longer sent.
- `python3 -I docs/menu-unify/tools/toast_inventory.py . --check` in Checks while the work is in progress: a new toast call site without an entry fails the run.
- Not checkable off a device: the banner's place and size in each window, that it shows above a dialog and above the two Activities, timing by eye, and the banner together with the HUD toast in a game.

## 9. On-device checks (Odin 3; KONKR and a square screen where owned)

1. In a game: save state, change shader, change screen size: one line at full size, same place as before.
2. Library > Saves > Cloud Saves > Sync Now with the server off: one problem notice for at least 5 s, no second toast after it.
3. Press Sync Now three times quickly: one notice.
4. Hold the shader hotkey: only the last shader is named.
5. Import saves from a zip: a result page, no toast.
6. Change Sync Mode: no notice; the note under the heading changes.
7. Start a game with the cloud unreachable: one two-line notice, readable before it goes.
8. Each window (shelf, a page, Apps, Server Library, RetroAchievements panel): a notice appears at the top in the same look.
9. A square or 4:3 screen: no line is cut.

## 10. Risks

- **A banner view per window** is new lifecycle code (five windows). A notice sent while a window closes must move to the next window or be dropped, never crash. Mitigation: the model is pure and tested; the view code is small; `SlotToast` stays as the fallback.
- **Wording changes in 300 places** can lose a fact. Mitigation: the tables above keep the old text beside the new; DROP and PAGE items land with the page they depend on, not before (SPEC order).
- **Kotlin compiles only in CI.** Each package goes through the Checks workflow before review.
- Upstream Link / RetroAchievements texts are untouched, so their tests and behaviour stay as upstream's.
