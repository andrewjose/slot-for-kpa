# Menu unification: build spec

Written 2026-12-21 on `spec/menu-unify`, against `int/round-a` (78eeb111). Spec only: no product code changed. It replaces `docs/project-review/MENU-UNIFY-SPEC.md` (branch `review/project`, written against 42b4cd8f), re-verified and corrected, and split into work packages. The toast half is in `TOASTS.md`; pictures are in `mockups/`.

Goal, in the owner's words: "Unify our menus more with the slot menus as far as look and feel", judged by "robustness and ease of use and straightforwardness". This work comes before the remaining feature items (same-named ROMs, unified save states, fast-forward audio stretch, koko parameter page), which are out of scope here.

Conventions: `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`. "Verified" = read in the code at 78eeb111, or computed from it. **Nothing here was run on a device.** Kotlin cannot be compiled in the cloud workspace or in WSL; only the GitHub Checks workflow compiles it and runs the JVM tests.

---

## 1. What the earlier spec got wrong or missed (all verified)

| # | Earlier claim | What the code says | Effect on the plan |
|---|---|---|---|
| C1 | "Theme Light or Original changes the Rust menus, never the Android pages." | Theme (`Appearance`, `R/settings.rs:72`) changes the shelf's bars and footer ink only. The menu ground and bar are `slot_chrome::opening()` / `edge()` = `Config/theme.txt`, default `#050508` and `#4d4d57` (`crates/slot-store/src/theme.rs:14-22`). No menu row imports a theme file any more (UI actions 7 and 9 exist in Kotlin, nothing in Rust sends them). | The palette gap is two constants that are close but not equal: Android ground (8,8,11) and bar (68,66,77) (`K/SlotUi.kt:28-30`) against (5,5,8) and (77,77,87). Small fix, still done through one native call so a leftover `theme.txt` is honoured. |
| C2 | "The page appears at once" (no motion). | Dialogs fade and rise over 160 ms with slot's easing (`res/anim/slot_enter.xml`). What is missing is the gliding selection bar, and going to a sub-page closes one window and opens another (two animations). | Motion work shrinks to the bar and to keeping one window per flow. |
| C3 | "How Cheats and Controls hold their textures was not traced." | They share a data-driven page: `ControlsView { heading, lines { label, value, lit, cycles }, selected, offset, hints }` drawn by `draw_controls` (`R/runtime/controls_ui.rs:21-27`, `:1133-1187`), with a text-face cache (`controls_face`, `:1007-1021`, 400 entries, textures reused). Controls, Hotkeys and Cheats already use it. | A slot-drawn page for Kotlin content (package H1) is a generalisation of existing code, not a new renderer. |
| C4 | "One toast path: Kotlin messages go through the Rust toast (`set_message`)." | `set_message` is a one-slot mailbox that Kotlin polls and shows as an Android toast (`R/runtime.rs:585`, `K/MainActivity.kt:1056`). | The toast plan is rewritten: `TOASTS.md`. |
| C5 | Android unselected rows match. | Android rows are grey (`muted`) until focused and the bar is inset 32 px each side (`K/SlotModalDialog.kt:111-115`, `:231-246`); Rust rows are all full ink and the bar is full width (`R/runtime.rs:7914-7918`). Dialogs also ignore held keys (`repeatCount == 0`, `:60`, `:75`) and treat left/right as up/down (`:80-88`). | Added to the skin package (K1). |
| C6 | (missed) | **A page with six or more rows has no room for its message.** `SlotModalDialog` gives the message what is left after the heading (84 px), the rows (52 px each), the legend (53 px) and the padding: 333 - 52 x rows, in 480. Six rows leave 21 px. CLOUD SAVE OPTIONS has six or seven rows and a five-line help text; CLOUD SAVES has up to six rows and its status text. Computed from the layout constants; **to confirm on the device** (`mockups/mockup-cloud-options.png` is drawn from the same numbers). | The page builder (K2) gives every page a fixed note line and scrolls rows, so this cannot happen. |
| C7 | (missed) | Library's legend shows the "change" keys on the wrong row since Refresh Library moved to the top: `selected == 4` at `R/runtime.rs:7954`, but Share Core Saves is row 5 (`LIBRARY_SHARE_ROW`, `:1143`). | One-line fix, inside package R2. |
| C8 | (missed) | 19 texts and comments say "Settings > Library > ..."; Library is on the main menu (`R/runtime.rs:8132`). | Fixed with the text pass (N2) and again after the regroup. |
| C9 | Line numbers and counts | `ShelfOverlay` is at `R/runtime.rs:709-753` (30 variants, new: `EjectFailed`), `MENU_TEXT` has 182 entries (`:764`), `LIBRARY_ROWS` `:1141`, `Engine::handle` `:3836`, `draw_values` `:7656`, `draw_menu_rows` `:7897`. `runtime.rs` is 10,419 lines, `MainActivity.kt` 4,942. | Used below. |
| C10 | ROM Sync page "11 buttons" | It is now a status card, request cards, one card per system (a tap cycles Auto-sync / On demand / Off and shows an UNDO row), then seven rows (`K/roms/android/RomSettingsPage.kt:47-123`). | See decision 5. |

Still true from the earlier spec: one fixed Android look built from `TextView`s; only seven titles are slot-drawn pictures (`K/SlotUi.kt:117-146`); settings are buttons with the value inside the label; the legend is always A SELECT / B BACK; no status bar; two separate Activities; `slot-ui` is not in the Checks workflow.

New on `int/round-a` and covered here: the SAVE FAILED menu (`ShelfOverlay::EjectFailed`, a plain three-row slot page: the model for a slot-drawn question), the Hotkeys page with the remappable Hotkey Button, the default Custom preset message, the longer save-import result toast, and the ROM Sync dialogs (CHECK THE SERVER, UPLOAD `<SYSTEM>`?, REQUEST FROM ANOTHER MACHINE, the Server Library's Get / Sync confirmations).

---

## 2. Inventory

### 2.1 Drawn by slot (Rust): 30 overlays, the reference look

| Group | Overlays (`ShelfOverlay::`) | Drawn by |
|---|---|---|
| Plain row pages | `Menu`, `Library` (14 rows), `Settings` (7), `ScreenSettings` (system list), `PauseSettings`, `GameMenu`, `EjectFailed`, `LcdEffect { page: None }` | `draw_menu_rows` |
| Value pages (label left, value right, carets on the selected row) | `InterfaceSettings`, `GeneralSettings`, `EmulationSettings`, `GameplaySettings`, `ScreenSystemSettings`, `PauseScreenSettings`, `PauseGameplaySettings`, `PauseEmulationSettings`, `PauseBfiSettings` | `draw_menu_rows` + `draw_values` |
| Data-driven pages (texts made at run time) | `ControlsSettings`, `ControlsPort`, `LayoutPorts`, `LayoutPort`, `Hotkeys`, `Cheats` | `draw_controls` |
| Own layouts | `About` (and Software Update), `Core`, `Multiplayer`, `States`, `CartStudio`, `CartLibrary`, `HexEntry`, `LcdEffect { page: Some }` | their own functions |

The look, from `draw_menu_rows` and `draw_controls`: canvas 480 high, width by screen shape (720 on 3:2, 854 on 16:9, never under 480; `crates/slot-gfx/src/surface.rs:19-27`); heading at (32, 33), scale 0.79, 68 % ink; rows at x = 37 on a 52 px pitch, six visible, the list scrolls (`R/controls.rs:559-563`); selection bar full width, 44 px high, colour `edge()`, gliding; ground `opening()`; values right-aligned at width - 34, 62 % ink unless selected; keycap legend centred at y = 427; pages fade in over 160 ms; up/down wrap; A and B follow Settings > Controls > Swap Menu A/B.

### 2.2 Drawn by Android views

**(a) `SlotModalDialog` pages** (`K/SlotModalDialog.kt`, 364 lines): about 87 places open one, about 62 different titles.

| Owner (file) | Places | Pages |
|---|---|---|
| `K/MainActivity.kt` | 21 | LINK: SHARE CARTRIDGE; SAVE CONFLICT (two forms), SAVE FOLDER, SAVE STATE (asked at launch, `:1916-2011`); SIGN OUT, RETROACHIEVEMENTS sign-in (`:2982`, `:3108`); ALLOW DISCS; ROM FOLDER, REMOVE A FOLDER, CHOOSE A SYSTEM (twice), `<system>` ROM FOLDER, SAVE FOLDER / SAVE STATE FOLDER, `<console>` SAVE FOLDER (`:3279-3515`); PERSONAL BUILD, PREVIOUS VERSIONS, SWITCH TO `<version>` (`:3797-3846`); RESET TO FRESH INSTALL (`:3882`); REDO ALL LABELS (`:3972`); `<SAVES>` ALREADY IN THIS FOLDER (`:4430`) |
| `K/saves/android/SaveUi.kt` | 23 (through `screen {}`, `:274`) | EXPORT SAVES, IMPORT SAVES (sources, plan, result), CLEAN UP SAVE NAMES (nine screens) and NEEDS YOUR CHOICE, SAVE BACKUPS, CLOUD AND AUTOSAVES, BACKUPS, BACKUP, RESTORE BACKUP, RENAME BACKUP (text field), DELETE BACKUP, SAVES FOLDER, SAVES NEXT TO MY GAMES (two) |
| `K/saves/cloud/android/CloudUi.kt` | 21 (through `screen {}`, `:388`, and `askBlocking`, `:406`) | CLOUD SAVES, SERVER AND LOGIN (four text fields), CLOUD SAVE OPTIONS, TEST CONNECTION result, SYNC REPORT, RESTORE PREVIOUS, FIRST CLOUD SYNC, SYNC THIS GAME (two), CLOUD COPIES (cards), PULL THIS SAVE, PULL THIS STATE, CHOOSE A SAVE (cards with pictures, then confirm), CHOOSE A SAVE STATE (cards, then confirm), KEEP BOTH; asked at launch: YOUR SYNCED SAVE, NO SAVE FOUND, CLOUD SAVE CHANGED |
| `K/saves/cloud/android/CloudStatesUi.kt` | 4 | NEWER SAVE STATE (at launch), PUT BACK THE PREVIOUS STATE?, RESTORE AUTOSAVE (list, confirm) |
| `K/roms/android/RomSettingsPage.kt` | 8 | ROM SYNC, message page, IGNORE RULES, REMOVE RULE, REMOVED ON THIS DEVICE, KEPT ON THIS DEVICE ONLY, TRANSFERS, one transfer's actions |
| `K/roms/android/RomCleanUpPage.kt` | 4 | CHECK THE SERVER, message page, NO LONGER ON THE SERVER (tick list), REMOVE FROM THIS DEVICE |
| `K/roms/android/RomUi.kt` | 3 | "Cloud Saves is not set up", UPLOAD NEW ROMS?, REQUEST FROM ANOTHER MACHINE |
| `K/roms/android/ServerLibraryActivity.kt` | 3 | Get / Sync confirmation (`confirm`, `:739`), UPLOAD `<SYSTEM>`? |

**(b) Other Android windows:** `AppsActivity` (app grid, 618 lines), `roms/android/ServerLibraryActivity` (two lists, search, button strip, 1,021 lines), `RaPanelDialog` (RetroAchievements account, 261 lines).

**(c) Android overlays that are not menus:** `SlotToast` (see `TOASTS.md`), `RaAchievementOverlay`, `SlotStatusIndicators`, `LowerScreenPanel` (Thor second screen).

**(d) Owned by Android itself, stay as they are:** folder and file pickers, All files access, install permission and installer, share sheet, browser, on-screen keyboard, the transfer notification.

---

## 3. Approach

Three layers, each useful alone, in this order:

1. **Notices** (`TOASTS.md`): one notice model with slot's own queue. Independent of the menu work and the most visible fix.
2. **Android pages that look and behave like slot pages**: exact colours, slot-drawn text (headings, rows, values, legends through one native text call), full-width gliding bar, key repeat, and one page builder (`SlotPage`) so every page has the same anatomy: heading, one note line, rows with a value column, legend. All fork pages are rebuilt on it.
3. **Optional, not in the default scope:** the same page descriptions drawn by slot's renderer (`HostPage`, a generalised `ControlsView`). Decided after layer 2 has been seen on the Odin (decision 1).

Why not go straight to slot-drawn pages: text entry, pictures, live progress and very long lists each need new renderer support, a bug there would break every page at once, and none of the 87 page call sites has a device test today. Layer 2 reaches the same look with the Android pieces that already work, and its page descriptions are exactly what layer 3 would consume.

Rule kept from the earlier spec: a package that changes how a page is built does not change what the page does, except where this spec lists the change (value rows, notes, the listed notice changes).

---

## 4. Shared components

### 4.1 `MenuNative`: slot's colours and text for Android views (package M1)

New Kotlin `K/ui/MenuNative.kt` (an `object` with `@JvmStatic external` functions) and new Rust `R/menu_native.rs` (one `mod` line in `R/lib.rs`; nothing in `runtime.rs` or `MainActivity.kt`):

- `palette(): IntArray` = ground, bar, ink, dim ink, as ARGB, from `slot_ui::opening()`, `edge()`, `MENU_INK`, `DIM_INK`.
- `textFace(text: String, kind: Int, scale: Float): ByteArray?` = width, height (two little-endian u32) then RGBA. Kinds: 0 heading / row / value (`slot_ui::quick_value_face(text, true)`), 1 dim value (`quick_value_face(text, false)`), 2 legend keycap + word (`hint_face(key, label)`, text given as `key\u{1f}label`), 3 legend arrows (`arrows_hint_face`), 4 caret left, 5 caret right (`quick_caret_face`). CPU only; safe from the UI thread (the font is a `OnceLock`).
- Kotlin keeps an `LruCache` of bitmaps keyed by (text, kind). Caps: text at most 200 characters, 256 bitmaps.
- The swapped A/B keycap comes from the same call (`controls::menu_keycap`), which removes the `TextView` fallback in `SlotUi.nativeHint` (`K/SlotUi.kt:185-188`).

This replaces the seven pre-built heading pictures and upstream's build-time approach (`Headings.kt`, one PNG per known title), which cannot draw titles made at run time ("SNES ROM FOLDER", a file name).

### 4.2 Skin parity in the existing dialog (package K1)

In `K/SlotUi.kt`, `K/SlotModalDialog.kt`, `K/RaPanelDialog.kt` only:

- Colours from `MenuNative.palette()` (read when a page opens).
- Heading, row labels and legend drawn with `MenuNative.textFace` at slot's positions: heading at (32, 33) scale 0.79, 68 %; rows at x = 37; **all rows full ink** (not grey); long file names and messages stay Android text.
- Selection bar: one view, full width, 44 px in a 52 px row, colour `edge`, moved with a 90 ms translation (measure the Rust glide in `R/runtime.rs:8758-8765` and match it).
- Held up/down repeats (accept `repeatCount > 0` for D-pad, at the rate Android sends); left/right no longer move the selection.
- Port upstream `f9fcb30c` (keys pressed while a dialog fades out reach slot; 11 lines each in `SlotModalDialog.kt` and `RaPanelDialog.kt`). Only when no other page is open over the same screen: with a page below or a next page opening, the key is dropped (`SlotKeys.afterClose`, round 2 review).

### 4.3 `SlotPage`: one description of a page (package K2)

New `K/ui/SlotPage.kt` (pure Kotlin, no Android imports, JVM-tested) and `K/ui/SlotPageView.kt` (draws it with the K1 pieces inside `SlotModalDialog`'s window).

```
SlotPage(id, title) {
    note { text }                              // one line under the heading, at most 2 x 48 characters;
                                               // a row may give its own note, shown while it is selected
    action(label) { ... }                      // A
    nav(label, count = null) { ... }           // A opens a sub-page; optional count on the right
    toggle(label, get, set)                    // value ON / OFF; A, left, right
    choice(label, values, get, set, note)      // value column; left / right step, A = next
    danger(label) { ... }                      // never the first row
    info(label, value)                         // not selectable
    card(lines, picture = null) { ... }        // conflict cards
    tick(label, get, set)                      // tick lists (Clean Up ROMs)
    text(label, get, secret = false, set)      // value shows the text (dots for a secret); A opens SlotPrompt
    busy(label)                                // a progress line (TOASTS.md kind P)
    help(text)                                 // adds "Y Help": a plain page with the long explanation
    legend(key, word) { ... }                  // extra keys: X, Y, L1, R1, START
    onBack { ... }
}
```

Built-in rules: the first row is never `danger`; rows scroll six at a time exactly as `controls::scroll_offset`; a page shown again under the same `id` keeps its selected row; `update()` changes labels, values and enabled state in place; sub-pages replace the content of the **same window** (no close and reopen); B goes back one level; the legend is built from the selected row's kind (A Select / arrows Change / B Back, plus the page's extra keys) with `MenuNative` keycaps; a row label over 28 characters is logged in debug builds.

Also in K2: `SlotPrompt.text(title, initial, secret)`, the one text-entry surface (a single field with the system keyboard; B closes the keyboard, then the prompt), so forms such as SERVER AND LOGIN become four ordinary `text` rows; and `SlotPage.toJson()` (golden format for tests, and the wire format layer 3 would use).

### 4.4 Library regrouped (package R2; decision 2; `mockups/mockup-library.png`)

| Page | Rows (UI action unchanged unless noted) |
|---|---|
| LIBRARY | Refresh Library (2), ROM Folder (1), BIOS Folder (4), Saves >, ROM Sync >, Redo All Labels (50) |
| SAVES | Cloud Saves (57), Export Saves (55), Import Saves (56), Save Folder (5), Save State Folder (6), Share Core Saves (toggle, 17), Clean Up Save Names (59) |
| ROM SYNC | Sync Settings (61), Server Library (62), Clean Up ROMs (63) |

Rust only: two new overlays (`LibrarySaves`, `LibraryRomSync`), new `MENU_TEXT` entries appended (the table is addressed by index; never insert), the C7 legend fix, B returns to the Library row it came from. Kotlin is untouched because the action numbers do not change. "Choose" is dropped from the folder rows.

### 4.5 Per-page changes when a page moves to `SlotPage` (packages K3a to K3d)

| Page | Change |
|---|---|
| CLOUD SAVE OPTIONS | Five `choice` / `toggle` rows with values (`mockups/mockup-cloud-options.png`); the help text moves to Y Help; each row's note says what its current value means; the three explanation toasts go (TOASTS 4.6). "Launch Check Budget" is renamed "Launch Check Wait". |
| CLOUD SAVES | Status as `info` rows (server, last sync, warnings) instead of a five-line message; `busy` row while a sync runs, with Cancel Sync; Choose Saves as `nav` with its count. |
| SERVER AND LOGIN, RA sign-in, RENAME BACKUP, ignore-rule entry | `text` rows with `SlotPrompt`. |
| ROM SYNC | System cards become `choice` rows (Auto-sync / On demand / Off); UNDO row and its two toasts go (left/right undoes); Wi-Fi Only and Only While Charging become `toggle`; Removed / Kept counts become `nav` counts (decision 5). |
| Result toasts (import, clean up ROMs, folder copies) | Result pages of `info` rows (TOASTS kind PAGE). |
| Confirmations (REDO ALL LABELS, REMOVE ..., DELETE BACKUP, RESTORE ...) | One shape: note, safe row first, `danger` row second. |
| RESET TO FRESH INSTALL | **The exception (Andrew, 2026-12-15): RESET first and selected, then EXPORT SAVES FIRST, then CANCEL.** Every save is backed up before the reset runs. RESET is an `action`, not a `danger`, because a page never starts on a danger row. |
| Conflict pages (CHOOSE A SAVE / STATE, KEEP BOTH, the launch questions) | Same rows and cards, new anatomy only. **No wording or order change** (save-critical). One default change, asked for by Andrew on 2026-12-21: CHOOSE A SAVE and CHOOSE A SAVE STATE open on this device's card, not on KEEP CLOUD. With no cloud copy, CHOOSE A SAVE still opens on LATER. |
| Missing emulator, game or core failed to start | New small pages (TOASTS kind PAGE; decision 6). |

### 4.6 What stays as it is

`AppsActivity`, `ServerLibraryActivity` and `RaPanelDialog` get the K1 skin (colours, slot-drawn heading and legend, notices) and nothing else (decision 7). System pickers stay Android's; the rule for each is: slot page before, picker, back to the same row.

---

## 5. Work packages

Each package is one branch off `spec/menu-unify`'s base (`int/round-a`), one worktree, one agent. Packages in the same round touch no file in common, so they can run at the same time. A separate Opus reviewer checks each round (diff, tests, the Checks run, this spec) before the next starts.

| ID | Package | Round | Model | Depends on | Risk |
|---|---|---|---|---|---|
| R1 | HUD toast box 240 to 300 px; `slot-ui` into Checks | 1 | haiku | | low |
| R2 | Library regrouped, legend fix | 1 | sonnet | | low |
| M1 | `MenuNative` (palette and text faces over JNI) | 1 | sonnet | | low to medium |
| N1 | Notice model, banner, carrier | 1 | sonnet, Opus review | | medium |
| K1 | Skin parity in the dialog | 2 | sonnet | M1, N1 | medium |
| N2a | Notice texts: `MainActivity`, Apps, lower screen | 2 | sonnet | N1 | low |
| N2b | Notice texts: saves | 2 | haiku | N1 | low |
| N2c | Notice texts: cloud saves | 2 | sonnet | N1 | medium |
| N2d | Notice texts: ROM sync | 2 | haiku | N1 | low |
| N3 | Rust `notify` queue and texts | 2 | sonnet | R2, N1 | medium |
| K2 | `SlotPage` builder, view, `SlotPrompt`, pilot pages | 3 | sonnet, Opus review of the builder API | K1 | medium |
| K3a | ROM Sync and Clean Up ROMs pages | 4 | sonnet | K2, N2d | medium |
| K3b | Saves pages | 4 | sonnet | K2, N2b | medium |
| K3c | Cloud Saves pages | 4 | opus | K2, N2c | high (save-critical) |
| K3d | `MainActivity` pages, new small pages | 4 | sonnet | K2, N2a, N3 | medium |
| D1 | Docs (three levels), changelog, device checklist | after each round | haiku, Opus review | | low |
| H1 | Optional: slot-drawn pages (`HostPage`) | 5 | opus | K3a-d on device | high |

### R1. HUD toast box and Checks (haiku)

- Files: `crates/slot-ui/src/toast.rs` (`TOAST_W` 240 to 300), `.github/workflows/checks.yml` (add `cargo test --locked -p slot-ui --lib`), `.github/workflows/test-apk.yml:115-119` (drop the note that explains the exclusion).
- Tests: `cargo +stable test --offline -p slot-ui --lib` with `every_toast_is_set_at_full_size` passing. Other known `slot-ui` failures are in `tests/` (integration), not `--lib`; if a `--lib` test still fails, report it, do not disable it.
- Device: shader and screen-size hotkeys in a game: text the same size as "State Saved", nothing clipped on a square screen.

### R2. Library regrouped (sonnet)

- Files: `R/runtime.rs` (`MENU_TEXT`, `LIBRARY_ROWS`, `ShelfOverlay`, the Library arm of `handle` at `:4877-4912`, `menu_cursor` `:6103`, `draw` `:8141`, `draw_library_share_value` `:7567`, the legend line `:7954`), `R/runtime/ui_feedback_tests.rs`.
- Tests (Rust, no device): each row sends its old UI action; B from SAVES and ROM SYNC returns to the row that opened it; up/down wrap; Share Core Saves toggles in place on the SAVES page and shows the change legend there only; `MENU_TEXT` old indices unchanged (a test that pins entries 0 to 181).
- Device: every row opens what it opened before; cursor memory; Swap Menu A/B.
- Risk: `runtime.rs` is the hot file; N3 follows it, nothing else in round 1 touches it.

### M1. `MenuNative` (sonnet)

- Files: new `R/menu_native.rs`, `R/lib.rs` (one line), new `K/ui/MenuNative.kt`, new `android/app/src/test/.../MenuNativeFormatTest.kt` (header parse on fixed bytes).
- Tests (Rust): each kind returns a non-empty face; kind 0 equals `quick_value_face` byte for byte; over-long text is refused; bad `key\u{1f}label` is refused; palette equals `opening()` / `edge()` for the default and for a parsed `theme.txt`.
- Off-device limit: the JNI symbol names and the Kotlin side are only proven by the Checks job that links the Android library and compiles Kotlin; the call itself only on a device.
- Risk: density. The faces must be rasterised at the panel density the engine set (`slot_ui::density::scale()`), and Kotlin must scale by `SlotUi.canvasScale`, or text is soft. First thing to look at on the device.

### N1. Notice model, banner, carrier (sonnet, Opus review)

- Spec: `TOASTS.md` 4.1 to 4.4.
- Files: new `K/ui/SlotNotice.kt` (pure), new `K/ui/SlotNoticeBanner.kt`, `K/SlotToast.kt` (fallback only, and `userMessage` kept), `K/MainActivity.kt` (the poll at `:1056-1068` and the attach call; no other hunk), `K/AppsActivity.kt`, `K/roms/android/ServerLibraryActivity.kt`, `K/SlotModalDialog.kt` and `K/RaPanelDialog.kt` (attach / detach lines only), the six `toast(text)` helpers (body only: they call `SlotNotice.show(text)` with the old text, kind guessed as today, so nothing else changes yet).
- Tests (JVM): `SlotNoticeTest` as `TOASTS.md` section 8.
- Device: `TOASTS.md` section 9, items 3, 8, 9.
- Risk: window lifecycle. The model is pure; the banner never throws into its window.

**Deviation from `TOASTS.md` 4.3 rule 6 (owner approved, 2026-12-21).** A problem notice (kind E) is kept until it has been seen. It is still written to the Debug Log when it arrives out of sight, but it is no longer dropped after 10 s hidden: it shows when slot is in front again. The queue stays bounded (three waiting, plus the one that was on screen when slot left), identical texts collapse into one, a newer notice of the same topic still replaces it, and the oldest one the bound drops is logged. F, N and texts with no kind keep the old rules.

### K1. Skin parity (sonnet)

- Spec: 4.2. Files: `K/SlotUi.kt`, `K/SlotModalDialog.kt`, `K/RaPanelDialog.kt`. (Round 2 because N1 adds lines to two of these files.)
- Tests (JVM): legend selection (`SlotKeys.cap` with swap), bitmap cache key and cap. Layout itself cannot be tested off a device.
- Device: a fork page beside Settings: same ground, bar, text weight and positions (two screenshots laid side by side); held D-pad scrolls; A pressed while the last page closes acts on the screen the player returns to; A pressed twice on a row that opens another page does nothing behind that page.
- Risk: every page changes at once. Keep the old `TextView` path behind one constant for the first build so a bad face call can be switched off.

### N2a to N2d. Notice texts (sonnet / haiku)

- Spec: the "Proposed" column of `TOASTS.md` sections 6 and 7 for kinds F, N, E and U **only**. Kinds P, PAGE, ROW and DROP keep their old text here and change in K3 with their page.
- Files: N2a `K/MainActivity.kt`, `K/AppsActivity.kt`, `K/LowerScreenPanel.kt`. N2b `K/saves/android/SaveUi.kt`, `K/saves/*.kt` text objects and their tests. N2c `K/saves/cloud/android/*.kt`, `K/saves/cloud/CloudCancel.kt`, their tests (`CloudUiLogicTest`). N2d `K/roms/android/*.kt` except `ServerLibraryActivity.kt`'s N1 lines, `K/roms/RomUiText.kt`, `RomUiTextTest`.
- Tests: `NoticeTextTest` (48-character lines); existing text tests updated in the same commit; `toast_inventory.py --check` after re-keying the annotations to the new line numbers.
- Risk: N2a and N1 both edit `MainActivity.kt`; N2a starts from N1's merge.

### N3. Rust `notify` (sonnet)

- Spec: `TOASTS.md` 4.5 and section 7. Files: `R/runtime.rs` and `R/runtime/*.rs` (the 102 call sites), `R/runtime/jni_exports.rs:1220`, `R/runtime/ui_feedback_tests.rs:1436-1442`.
- Tests (Rust): queue order and cap; `error_text` never shows the cause; one assertion per kind-E site family that the sentence is the table's.
- Device: `TOASTS.md` section 9, items 1, 4.
- Risk: mechanical but wide; starts from R2's merge.

### K2. `SlotPage` (sonnet, Opus review of the API before pages are converted)

- Spec: 4.3. Files: new `K/ui/SlotPage.kt`, `K/ui/SlotPageView.kt`, `K/ui/SlotPrompt.kt`; `K/SlotModalDialog.kt` (hosts the view; the old `addButton` / `addCard` / `addInput` API stays for pages not yet moved); pilot conversion of `K/roms/android/RomUi.kt`'s three pages.
- Tests (JVM): `SlotPageTest` (JSON goldens per row kind; first row never `danger`; cursor memory by id; `update()` keeps the cursor; scroll offset equals the Rust rule for 1 to 40 rows; legend by row kind; note at most 2 x 48); `RomUiPagesTest` (the three pilot pages' rows).
- Device: the three pilot pages; a 40-row list scrolls without stutter and the bar stays on the third row; text prompt with the keyboard.

**As built (K2).** `ui/SlotPage.kt` (model), `ui/SlotPageSession.kt` (cursor, levels, keys), `ui/SlotPageView.kt`, `ui/SlotPageHost.kt`, `ui/SlotPrompt.kt`; pilot pages in `roms/RomPages.kt`. Differences from 4.3: a page is made with `SlotPage.menu` or `SlotPage.question` (only a menu remembers its row, so an answer to one question never preselects the next; the cursor never starts on a danger row); `body(text)` is a paragraph that scrolls with the rows, for wording that must stay whole; "never danger first" (Reset to Fresh Install has no danger row, 4.5) and the label and note limits are `PageContent.faults()`, asserted by tests and logged by debug builds, not thrown.

**K2 review (2026-12-21), what changed in the API.** Added: `isCurrent(page)` (a worker asks it before it uses its result), `problem(text)` (the old `setError`, in the note's place), `value` on `action` and `nav`, `hint` on `text`, `onClosed` beside `onBackedOut`, and `ui/SlotAsk.kt` for the questions a worker waits for. Changed: `busy` belongs to the page showing and ends with it; a press within 200 ms of a new page, or of another row taking the cursor, does nothing (B and the D-pad always count); a page that was loading takes its remembered row or `start()` once it has rows; `replace()` with a page that can't be built keeps the one showing; calls from another thread are moved to the UI thread; the window and its text entry close with the Activity, and `onClosed` / `onBackedOut` run then too; text above or below the rows of a page with a body or cards is reached with up / down, and A never acts on a row scrolled out of sight; Enter and Escape are A and B; rows out of view are not drawn. **Not seen on a device.**

**Rules for a page (K3).**

1. One window per flow: `open` a sub-page, `replace` a progress page by its result, `back()` to leave. `close()` only for a finished flow or for handing over to another surface. A system picker opens over the page: leave it up and `update()` when the result comes.
2. A row's action leaves the page up, unlike the old `go(...)`: before handing work to a thread, `busy = true` (nothing may be pressed), `replace(progress page)`, or `close()`. Otherwise a second A runs it twice.
3. A worker posts to the UI thread, checks `host.isCurrent(page)`, then `update()` or `replace()`. `busy = false` goes in a `finally`. The save or sync result itself is applied and noticed whether or not the page is still up.
4. The block of a page runs on the UI thread at every key that changes something and every timer tick: only reads of memory, no file, no network, no save index.
5. `menu` for lists and settings, `question` for anything asked or reported. The id names the kind of page (`cloud-copies`); a page about one game that can open another of its kind needs the game in the id.
6. Give `key` to a row whose label changes or may repeat (file names, dates, cards). Labels stay as they were on conflict and launch pages.
7. A question's safe row is first, or named by `start()`. `danger` only for what destroys; a "keep" row of a conflict is an `action`.
8. The note is two lines. Text that must be read whole is `body` (above the rows) or `help` (Y). A report with nothing to choose has no rows: it opens at its top and scrolls.
9. A question a worker waits for uses `SlotAsk.blocking` with the `none` its old helper returned on B and on time-out. It opens its own window; never `open` it in a page's host.
10. `onClosed` returns control (the pause menu, `then()`), once, however the window went; it also runs while the Activity is destroyed, so it checks `alive()` first.

### K3a to K3d. Pages (sonnet; K3c opus)

- Spec: 4.5 and the P / PAGE / ROW / DROP rows of `TOASTS.md`.
- Files: K3a `K/roms/android/RomSettingsPage.kt`, `RomCleanUpPage.kt`. K3b `K/saves/android/SaveUi.kt`. K3c `K/saves/cloud/android/CloudUi.kt`, `CloudStatesUi.kt`, `CloudManualStatesUi.kt`. K3d `K/MainActivity.kt` (the 21 places), the missing-emulator and failed-launch pages (with `R/runtime.rs:4209`, `:5604` sending a UI action instead of a message).
- Page descriptions go in pure files, one per package, so they are tested on the JVM and nobody shares one: K3a `K/roms/RomPages.kt` (exists), K3b `K/saves/SavePages.kt`, K3c `K/saves/cloud/CloudPages.kt`, K3d `K/ui/ShellPages.kt`, each with its own test file. Texts: K3a `RomUiText`, K3b `SaveUiText` and `SaveNameCleanupText`, K3c `CloudUiText` and `CloudNotices` (`CloudUiLogic.kt`), K3d `ShellNotices`.
- Nobody edits `ui/SlotPage*.kt`, `SlotAsk.kt`, `SlotPrompt.kt`, `SlotModalDialog.kt`, `SlotUi.kt` or this file: a gap is reported, not patched. The old `addButton` / `addCard` / `addInput` API goes only after all four are merged. `TOASTS.md` and `tools/ann_kt.txt` are re-keyed once, at the merge.
- `SaveBackupsCloud` (in `SaveUi.kt`, implemented in `CloudUi.kt`) keeps its signatures: CloudUi closes its own window and then calls `back()`; SaveUi's `back` reloads and opens its page again, which works whether its window is still up or not.
- Tests (JVM): one content test per page family: build the page with fake state, assert rows, values, enabled flags, note, legend. For K3c additionally: the conflict pages' row order and texts are byte-equal to before (golden taken first, from the old strings).
- Device: per family, the round's checklist (section 7).
- K3c is opus because a wrong default row on a conflict page loses a save.

### H1. Optional: slot-drawn pages (opus; not in the default scope)

Generalise `ControlsView` into `R/runtime/host_page.rs` (`ShelfOverlay::HostPage`), fed by `SlotPage.toJson()` over JNI, events back through one UI action and a poll; a debug switch chooses the renderer per page; confirmations move first, save-critical pages last. Needs pictures, live rows and the prompt bridged. Only worth starting once layer 2 has been used on the device for a release.

---

## 6. Tests that run without a device

| Suite | Command (cloud workspace or WSL) |
|---|---|
| Rust engine | `RUSTFLAGS="-L /tmp/egllib" cargo +stable test --offline -p slot-android --features runtime-tests --lib` (`/tmp/egllib` = links to the system `libEGL.so.1` / `libGLESv2.so.2`) |
| Rust UI faces | `cargo +stable test --offline -p slot-ui --lib` |
| Toast inventory | `python3 -I docs/menu-unify/tools/toast_inventory.py . --check` |
| Mockups and width measurements | `docs/menu-unify/mockups/README.md` |
| Kotlin compile, JVM tests, Android link of the Rust library | **GitHub Checks only**: push the branch, `gh api -X POST repos/andrewjose/slot-for-kpa/actions/workflows/398811044/dispatches -f ref=<branch>`, then `gh run list --workflow checks.yml --branch <branch> -L 1` |

Cannot be verified off a device: anything about how an Android view looks or animates, the banner above dialogs and other Activities, key repeat, text sharpness of `MenuNative` faces, the row budget in C6, cursor return after a system picker, and behaviour on screen shapes other than the one the tester owns.

## 7. On-device checks (Odin 3 with the built-in pad and the Xbox pad; KONKR and RG Rotate where convenient)

After round 1: the three Library pages (every row opens what it did); `TOASTS.md` section 9 items 3, 8, 9; HUD toasts at full size.

After round 2: any fork page beside Settings (same colours, text, bar); hold down on a long page; Swap Menu A/B off and on (the legend names the key that confirms); `TOASTS.md` section 9 items 1, 2, 4, 7.

After round 3: the three pilot pages; text prompt (keyboard opens, B closes the keyboard then the prompt, a password shows dots).

After round 4, per family:
1. Cloud Save Options: left/right changes each value, the note follows the selected row, Y Help opens and closes, B returns to Cloud Saves on the Options row.
2. Cloud Saves: Sync Now shows the busy row and Cancel Sync; with the server off, one problem notice; a conflict opens CHOOSE A SAVE with the same rows and order as before.
3. Launch with a newer cloud save, with the server off, and with a conflict pending: the questions and their defaults are unchanged.
4. ROM Sync: change a system with left/right; Wi-Fi Only toggles; Removed / Kept counts open their lists.
5. Import saves from a zip: plan page, then the result page.
6. Save Backups from a paused game: opens, restores are refused while playing with one notice, B returns to the pause menu.
7. Reset to Fresh Install: RESET is first and selected (the exception in 4.5), then Export Saves First, then Cancel. Redo All Labels: Cancel is first and selected.
8. Each system picker (ROM folder, save folder, zip): cancel and confirm both return to the row that opened it.
9. Interruptions with a page open: screen off and on, Home and back, controller disconnect. No stuck page, no lost keys.
10. A 4:3 or square screen: no clipped row, long titles shrink.

## 8. Risks

- **Every Android page changes in round 2, and is rebuilt in round 4.** Mitigation: the old drawing path stays behind one constant until round 4 is accepted; conversions are per family, each reversible by reverting one file.
- **Save-critical pages** (conflicts, launch questions, restores). Mitigation: no wording or order change there, golden tests taken from the old strings first, opus for K3c, and REVIEW decision D7 (no release of save changes before the device checklist) applies.
- **Hot files.** `runtime.rs`: R2 then N3 then K3d's two message sites, never in the same round. `MainActivity.kt`: N1 then N2a then K3d. `SlotModalDialog.kt`: N1 then K1 then K2.
- **Kotlin is compiled only by CI**, so each package needs a Checks run before review, and a personal build on the Odin before the round is called done.
- **Rewording** can lose a fact. Mitigation: `TOASTS.md` keeps old and new side by side; long explanations move to Y Help, they are not deleted.
- **Not verified here:** how the Rust menus treat held keys (the dialogs' behaviour is matched to whatever the device shows), and C6.

---

## 9. Decisions for Andrew

Work proceeds on the recommended default unless you say otherwise.

1. **How far this version goes.** Default: rounds 1 to 4. Notices, Library regrouped, Android pages made exact and rebuilt on one page builder with value columns. Pages stay Android-drawn. Slot-drawn fork pages (H1) are decided after you have used this on the Odin. Alternatives: stop after round 2 (look, notices and Library only, no page rebuild), or include H1 now (bigger and riskier).
2. **Library layout.** Default: six rows (Refresh Library, ROM Folder, BIOS Folder, Saves >, ROM Sync >, Redo All Labels), with Saves and ROM Sync as sub-pages (4.4), and "Choose" dropped from the folder rows. Alternative: keep today's names, or keep the folder rows under one Folders page as the earlier spec proposed.
3. **Where notices appear.** Default: a plate across the top, the place and look of "State Saved" in a game. Alternative: bottom, where Android toasts are today (it covers the last row and sits on the legend).
4. **Explanations.** Default: each page gets one short note line; the long text moves to a Y Help page; the toast that explained a setting you just changed is removed, because the value column and the note say it. Alternative: keep the long messages on the pages.
5. **ROM Sync system rows.** Default: each system is a row with Auto-sync / On demand / Off changed by left/right, and the UNDO row goes. Alternative: keep the tap-to-cycle cards and UNDO as built in test4.
6. **Missing emulator and failed launch.** Default: a small page naming the emulator with an Open Store Page row where a store page is known (else just Back), and a "couldn't open this game" page with Refresh Library / ROM Folder rows. Alternative: keep them as notices.
7. **Server Library, Apps and the RetroAchievements panel.** Default: they keep their layouts and get the colours, slot-drawn heading and legend, and notices only. Alternative: rebuild the Server Library too (large, a later version).
