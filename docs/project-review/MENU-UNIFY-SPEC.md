# Menu unification spec: one look, one way to navigate

Written 2026-12-21 on `review/project` (base 42b4cd8f). Spec only, no code changed. Companion to `REVIEW.md` (section 2.7, action 9, decision D1).

Goal, in the owner's words: the fork's own screens (ROM Sync, Server Library, Cloud Saves, Clean Up, sign-in, conflict pages) should look, feel and navigate like the slot menus. Judged by robustness, ease of use and straightforwardness.

Conventions: `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`. "Verified" = read in the code at this commit. Nothing here was run on a device.

Overlap with planned work (`docs/next-round-spec/SPEC.md`): item 2c adds a card and two buttons to the cloud conflict page (`CloudUi.kt`, `CloudUiLogic.kt`); item 3a adds a warning screen to Clean Up ROMs; item 6 (unified manual states) touches the state pages; items 8 to 10 add Rust menu rows (koko parameter page, default preset, preset name). Those land first as they are specified. This spec changes how pages are *built*, so it starts after those merge, and its step 1 converts whatever they added.

---

## 1. Inventory

### 1.1 Drawn by the slot renderer (Rust, GL): the reference look

All are variants of `ShelfOverlay` (`R/runtime.rs:688-730`), drawn by `draw_menu_rows` (`:7718`) and `draw_values` (`:7481`), keys handled in `Engine::handle` (`:3769`).

| Screen | Where |
|---|---|
| Main menu (Library, Cart Studio, RetroAchievements, Apps, Settings, ...) | `ShelfOverlay::Menu` |
| Library (14 rows) | `Library`, rows `:1112` |
| Settings root; Interface; Systems and each system's page; Gameplay; Emulation; Status Bar | `Settings`, `InterfaceSettings`, `ScreenSettings`, `ScreenSystemSettings`, `GameplaySettings`, `EmulationSettings`, `GeneralSettings` |
| Controls, Port 1 / Port 2, Hotkeys, per-system and per-game layouts | `ControlsSettings`, `ControlsPort`, `Hotkeys`, `LayoutPorts`, `LayoutPort` (`R/runtime/controls_ui.rs`) |
| About and Software Update | `About` |
| Game (pause) menu and its Settings, Screen, Gameplay, Emulation, Black Frames pages | `GameMenu`, `Pause*Settings`, `PauseBfiSettings` |
| LCD Effect parameter pages | `LcdEffect` |
| Save States ring; Cheats; Multiplayer; core picker | `States`, `Cheats` (`R/runtime/cheats_ui.rs`), `Multiplayer`, `Core` |
| Cart Studio; Cart Library grid; hex colour keypad | `CartStudio`, `CartLibrary`, `HexEntry` (`R/runtime/hex_entry.rs`) |
| Shelf prompts (SELECT screen hints), toasts, status bar clock/battery | `slot_ui::toast`, `set_message`, footer code |

What defines the look (verified in `draw_menu_rows`): a 720 x 480 logical canvas; heading at (32, 33) drawn by `quick_value_face` at scale 0.79 and alpha 0.68; rows start at x = 37 on a 52 px pitch (`QUICK_PITCH`); six rows visible, the selected row kept third while scrolling (`R/controls.rs:546-552`); a full-width selection bar that glides (`menu_cursor_y`); the page fades in over 160 ms; values right-aligned, changed with left/right; a keycap legend drawn by `hint_face`; colours from `slot_ui::slot_chrome::opening()` / `edge()`, which follow Theme (Dark, Light, Original); A/B follow Settings > Controls > Swap Menu A/B.

### 1.2 Drawn by Android views

**(a) `SlotModalDialog` pages** (`K/SlotModalDialog.kt`, 364 lines; a full-screen `Dialog` with a heading, a message, a column of rows, optional cards and text fields, and an "A SELECT / B BACK" legend). Every fork page below is one of these; the title is the string passed to it.

| Owner | Pages |
|---|---|
| `K/MainActivity.kt` | ROM FOLDER, REMOVE A FOLDER, CHOOSE A SYSTEM, `<system> ROM FOLDER`, SAVE FOLDER / SAVE STATE FOLDER, `<system> SAVE FOLDER`, `... ALREADY IN THIS FOLDER`, ALLOW DISCS (`:3262-3500`); SAVE CONFLICT (two forms), SAVE FOLDER, SAVE STATE (launch-time questions, `:1913-2008`); LINK: SHARE CARTRIDGE and MULTIPLAYER: DIRECT JOIN; RETROACHIEVEMENTS sign-in and SIGN OUT (`:2967`, `:3093`); PERSONAL BUILD, PREVIOUS VERSIONS, SWITCH TO `<version>` (`:3780-3832`); RESET TO FRESH INSTALL (`:3865`); REDO ALL LABELS (`:3955`) |
| `K/saves/android/SaveUi.kt` | IMPORT SAVES (plan and result), export result, SAVE BACKUPS, BACKUP, RENAME BACKUP, CLEAN UP SAVE NAMES (eight screens), SAVES NEXT TO MY GAMES, SAVES FOLDER |
| `K/saves/cloud/android/CloudUi.kt` | CLOUD SAVES main page (`:474`), SERVER AND LOGIN form (`:496`), CLOUD SAVE OPTIONS (`:606`), TEST CONNECTION result, FIRST CLOUD SYNC plan, SYNC REPORT, NEEDS YOUR CHOICE / CHOOSE A SAVE (conflict cards with two pictures, `:1092-1150`), CHOOSE A SAVE STATE, SYNC THIS GAME, CLOUD COPIES, PULL THIS SAVE / PULL THIS STATE, the blocking yes/no asked at launch (`askBlocking`, `:405`) |
| `K/saves/cloud/android/CloudStatesUi.kt`, `CloudManualStatesUi.kt` | CLOUD AND AUTOSAVES, RESTORE AUTOSAVE, PUT BACK THE PREVIOUS STATE?, the manual-state lists |
| `K/roms/android/RomSettingsPage.kt` | ROM SYNC (11 rows, `:86-123`), IGNORE RULES, REMOVE RULE, BUILT-IN RULES, SERVER IGNORE LIST, REMOVED ON THIS DEVICE, KEPT ON THIS DEVICE ONLY, TRANSFERS |
| `K/roms/android/RomCleanUpPage.kt` | CLEAN UP ROMS, NO LONGER ON THE SERVER, REMOVE FROM THIS DEVICE |
| `K/roms/android/RomUi.kt` | "Cloud Saves is not set up" notice, UPLOAD NEW ROMS?, REQUEST FROM ANOTHER MACHINE |

About 60 distinct pages. All are opened from a Rust menu row through a numbered UI action (`K/MainActivity.kt:917-1026`).

**(b) Own Activities:** `AppsActivity` (app grid, 618 lines), `roms/android/ServerLibraryActivity` (two panes with ListViews, a search field, a button row and a progress strip, 1,020 lines).

**(c) Other Android surfaces:** `RaPanelDialog` (RetroAchievements status, its own Dialog class), `SlotToast` (Android toast in slot colours), `RaAchievementOverlay`, `SlotStatusIndicators` (status icons drawn as views over the shelf), `LowerScreenPanel` (the Thor's second screen).

**(d) Owned by Android itself:** folder picker (`ACTION_OPEN_DOCUMENT_TREE`), file pickers (`ACTION_OPEN_DOCUMENT`, `ACTION_CREATE_DOCUMENT`), All files access settings page, share sheet, package installer and the install-permission screen, the browser (release notes), the on-screen keyboard, the transfer notification.

### 1.3 Why the Android pages look and feel different (verified)

`SlotModalDialog` was built to imitate the Rust menus and gets the grid right (heading at 32/33 menu pixels, 52-pixel rows, selection fill). What differs:

| # | Difference | Evidence |
|---|---|---|
| D1 | **One fixed dark palette.** Theme Light or Original changes the Rust menus, never these pages. | `K/SlotUi.kt:26-35` (constants); Rust: `slot_chrome::opening()/edge()` |
| D2 | **Text is Android text**, not slot's rasterised faces: `TextView` with `label.ttf`, 16 sp, letter spacing 0.09. Weight, size and spacing differ from the Rust rows at the same position. | `SlotUi.kt:91-103`, `SlotModalDialog.kt:218-232` |
| D3 | **Only seven titles have a slot-drawn heading** (pre-rendered PNGs made at build time); every other title, which is nearly all fork pages, is a `TextView`. | `SlotUi.kt:117-146`, `crates/slot-ui/examples/export_apps_legend.rs:31-48` |
| D4 | **No value column.** A setting is a button whose text contains its value ("WI-FI ONLY: ON", "SYNC MODE: MANUAL"); only A changes it, left/right do nothing. | `CloudUi.kt:613-636`, `RomSettingsPage.kt:109-121` |
| D5 | **No motion.** The page appears at once, the selection jumps; Rust menus fade in 160 ms and the bar glides. Each page is a new Android window, and going to a sub-page dismisses one dialog and shows another. | `SlotModalDialog.kt:306-340`; callers `d.dismiss(); ignorePage()` |
| D6 | **The legend never changes** (A SELECT, B BACK), whatever the page offers; the Rust pages show X/Y/L1/R1 actions where they exist. | `SlotModalDialog.kt:174-178` |
| D7 | **Long explanatory messages** (up to 5 lines, more on request) above the rows; Rust pages have none. | `SlotModalDialog.kt:33-38` |
| D8 | **No status bar** (clock, battery, sync icon) and no scroll bar. | whole-window dialog |
| D9 | **Two separate full Activities** with their own cursor code, written twice because list focus "swallows the KONKR pad". | `ServerLibraryActivity.kt:63-66`, `AppsActivity.kt` |
| D10 | Cursor position is not kept when a page is rebuilt after a sub-page (**hypothesis**: each return builds a new dialog; no row index is passed). | `CloudUi.kt:606-609` `onExit = { showPage() }` |

Upstream had the same gap and has been closing it from both sides: theme-following Android pages (`SlotUi.updateMenuPalette`, `rowBackground`, `menuHeader` on `upstream/main`), every Android title drawn by slot (`Headings.kt`, commit `e3636e1c`), a key fix for dialogs (`f9fcb30c`), and in 3.4.0 the Apps page moved into the Rust renderer (`runtime/apps_page.rs`: Kotlin sends the list as JSON and the icons as RGBA, the page sends back command strings).

---

## 2. Approach options

### Option A: keep Android views, make the skin exact

Fix D1 to D8 inside `SlotUi` / `SlotModalDialog`: colours from the Rust palette, every piece of text rasterised by slot's own code, value rows with left/right, fade and glide, per-page legends.

- For: small, low risk, every page improves at once, text entry and lists keep working, no change to `runtime.rs`.
- Against: still two renderers to keep in step for ever; window switches remain (D5 partly); the two Activities stay separate; "identical" is approached, never guaranteed.

### Option B: draw every page in the slot renderer

One generic Rust overlay draws a page that Kotlin describes as data; Kotlin keeps all logic (network, files, decisions) and receives key events back. The Android view code is deleted.

- For: one renderer, so the look, motion, themes, Swap A/B, scrolling and status bar are identical by construction; no window switches; one input path; about 2,500 lines of view code go away over time.
- Against: a new Rust component and JNI surface in the file that is already too big (`runtime.rs`, see REVIEW X2); text entry cannot be done there; pictures, progress and very long lists each need support; a bug in the generic page affects every screen at once; it must be proven on a device before save-critical pages move.

### Option C (recommended): A first, then B page by page behind one builder

1. Do Option A's cheap parity fixes at once (steps 0 to 2 below). Every page gets better in one release.
2. Put every page behind one Kotlin builder (`SlotPage`), which describes a page as data. Its first renderer is the existing dialog.
3. Add the Rust renderer as a second back end of the same builder and move pages one feature at a time, simplest and least dangerous first. Any page can fall back to the view renderer with a one-line switch.
4. Stop when the remaining pages are not worth it (the Server Library and Apps are the likely stopping point: decision D1 in REVIEW).

Why C: the owner's first criterion is robustness. A alone never reaches "one look"; B alone is a big-bang rewrite of 60 pages that have never been device-tested as they are. C ships visible improvement in the first step, and each later step is small, reversible and testable.

---

## 3. Shared components

### 3.1 `SlotPage`: one description of a page (Kotlin, pure, JVM-testable)

New file `K/ui/SlotPage.kt`. No Android imports in the model.

```
SlotPage(id: String, title: String) {
    note(text)                                 // at most 2 lines, optional (replaces the long messages)
    action(label) { ... }                      // A runs it
    nav(label, value = null) { ... }           // opens a sub-page; shows ">" and an optional count
    toggle(label, get, set)                    // value column ON / OFF; A, left, right
    choice(label, values, get, set)            // value column; left/right step, A next
    danger(label) { ... }                      // confirm row, never first
    info(label, value)                         // not selectable
    card(lines, picture = null) { ... }        // conflict cards
    text(label, get, secret = false, set)      // value column; A opens the keyboard prompt
    progress(label, fraction)                  // live row
    legend(key, word) { ... }                  // extra keys: X, Y, L1, R1, START
    onBack { ... }
}
```

Rules built into the builder, so every page obeys them: the first row is never destructive; a page remembers its selected row by `id` when shown again; `update()` changes labels, values, progress and enabled state without losing the cursor; B always goes back one level; rows have short labels (the builder logs a row over 28 characters in debug builds).

The model serialises to JSON (`toJson()`), which is the wire format for the Rust renderer and the golden format for tests.

### 3.2 Renderer 1: `ViewRenderer` (today's `SlotModalDialog`, improved)

- **Palette from Rust.** New JNI `nativeMenuPalette(): LongArray` (ground, bar, ink, muted, accent, error as packed ARGB) read when a page opens and when Theme changes; `SlotUi`'s colour constants become properties. Reference: upstream `SlotUi.updateMenuPalette`.
- **Text from slot's rasteriser.** New JNI `nativeTextFace(text: String, kind: Int, density: Float): ByteArray` (kind: heading, row, value, legend) returning width, height and RGBA, implemented with the existing CPU functions `slot_ui::quick_value_face` (`crates/slot-ui/src/quick_menu.rs:225`) and `hint_face` / `arrows_hint_face` (`crates/slot-ui/src/plate.rs:84`, `:313`). Kotlin keeps an `LruCache` of bitmaps by (text, kind, ink). This replaces the seven pre-built PNGs and the `TextView` fallback, so **every** title, including built ones like "SNES ROM FOLDER", is slot text. Long user text (file names, messages) may stay `TextView`.
- **Value rows**: label left, value right, carets on the selected row, left/right handled in `dispatchKeyEvent` next to up/down (`SlotModalDialog.kt:71-98`).
- **Motion**: 160 ms fade on show; the selection fill is one view that animates its `translationY` (same ease as `slot_ui::ease`).
- **One window per flow**: `SlotPage.show()` on an open dialog swaps the content instead of dismiss + show.
- Port upstream `f9fcb30c` (keys during the fade-out reach slot).

### 3.3 Renderer 2: `HostRenderer` (the slot renderer draws the page)

Rust, in a **new file** `R/runtime/host_page.rs` (nothing but the enum variant, one `match` arm in key handling and one in drawing is added to `runtime.rs`):

- `ShelfOverlay::HostPage` plus a `HostPage` model parsed from the builder's JSON (serde; unknown fields ignored; caps: 2,000 rows, 200 characters per string, 8 cards; a page over the caps is refused and Kotlin falls back to the view renderer).
- Drawing reuses the existing primitives: `draw_menu_ground`, the selection bar, `QUICK_PITCH`, `scroll_offset`, the legend. Dynamic strings go through a small texture cache (64 entries, keyed by text and kind). The Cheats and Controls pages already draw rows whose text is not in `MENU_TEXT`; how they hold their textures was not traced for this spec, so the implementer should read `R/runtime/cheats_ui.rs` and `controls_ui.rs` first and reuse that path.
- From a paused game the page draws over the game scrim, as the pause Settings pages do (`screen_panel()`), so Save Backups in the pause menu keeps the game in view.
- JNI, modelled on upstream's Apps page: `nativeHostPageShow(json)`, `nativeHostPageUpdate(json)` (same `id` keeps the cursor), `nativeHostPageClose(id)`, `nativeHostPagePicture(id, card, rgba, w, h)`; events come back as one UI action plus `nativePollHostEvent(): String?` giving `id`, row index and what happened (select, left, right, back, or a legend key). Calls from the UI thread land in a `Mutex` and are taken by the GL thread at the next frame; no JNI call draws.
- Kotlin side: `HostRenderer` keeps the open page's callbacks by row index and runs them on the UI thread when an event arrives; a page closed by slot (game launch, app pause) calls `onBack` once.

### 3.4 Things both renderers share

- `SlotPrompt.text(title, initial, secret)`: the **one** native text-entry surface, a single field with the system keyboard, slot-styled heading, B closes the keyboard first then the prompt (today's behaviour at `SlotModalDialog.kt:60-70`). A `text(...)` row shows the current value (dots for a secret) and opens this prompt on A. Forms such as SERVER AND LOGIN become four ordinary rows.
- `SlotConfirm(title, note, safeLabel, dangerLabel)`: the one confirmation page; safe row first and selected.
- One toast path: while slot is in front, Kotlin messages go through the Rust toast (`set_message`); `SlotToast` remains only for messages shown while another app is in front.
- A number for every UI action in one place (REVIEW action 6), including the new host-page event.

---

## 4. What stays native

| Surface | Why |
|---|---|
| The single-field text prompt and the system keyboard | Text entry on Android is the IME; an on-screen keypad like `HexEntry` is fine for six hex digits, not for a server address or password |
| Folder and file pickers, All files access, install permission, package installer, share sheet, browser | Owned by Android; cannot be drawn by an app |
| Transfer notification (`RomTransferService`) | Required for a foreground service |
| `LowerScreenPanel` (Thor second screen) | A second display with touch; different job |
| `RaAchievementOverlay`, `SlotStatusIndicators` | In-game or shelf overlays, not menus; leave |
| Server Library (until step 7), Apps (until step 8) | Two-pane list with live search and thousands of rows; grid with icons. They get the step 0 skin now and move last, or never |

For each system picker the rule is: slot page before (one line saying what to pick), system picker, then back to the **same row** of the page that opened it.

---

## 5. Migration order (each step is one small release)

| Step | What ships | Size | Model |
|---|---|---|---|
| 0 | **Skin parity for all existing pages**: palette from Rust (D1), `nativeTextFace` for headings, legends and row labels (D2, D3), fade and gliding bar (D5), upstream key fix. No page code changes. | S-M | sonnet |
| 1 | **`SlotPage` builder + `ViewRenderer`**, with value rows (D4), per-page legends (D6), cursor memory (D10), one window per flow. Convert `RomSettingsPage`, `RomCleanUpPage`, `RomUi` and the `MainActivity` confirmations; `CloudUi.screen {}` and `SaveUi` become thin wrappers. Long messages cut to a two-line note, the rest moved to a "?" legend key (D7). | M | sonnet |
| 2 | **Library regrouped** in the Rust menu tables (`R/runtime.rs:1112`): Refresh Library; Folders > (ROM, BIOS, Save, Save State, Share Core Saves); Saves > (Cloud Saves, Export, Import, Clean Up Save Names); ROM Sync > (settings, Server Library, Clean Up ROMs); Redo All Labels last. Six rows, no scrolling. Row order inside each group as today. | S | sonnet |
| 3 | **`HostRenderer`** with action, nav, toggle, choice, info, danger rows; hidden switch Settings > Interface > Debug Log page: "slot-drawn pages ON/OFF" (default OFF). Move only the confirmations (REDO ALL LABELS, RESET TO FRESH INSTALL, REMOVE RULE, REMOVE FROM THIS DEVICE). | M | sonnet, opus review of the JNI and threading |
| 4 | Switch default ON; move the plain list pages one feature per release: ROM Sync pages, Clean Up ROMs, folder flows, then Cloud Saves main and options, Save Backups, Clean Up Save Names. | M | sonnet |
| 5 | Cards with pictures and live rows: conflict pages (CHOOSE A SAVE / STATE), SYNC REPORT, TRANSFERS, sync-in-progress. **Save-critical: only after step 4 has been on the device for a release.** | M | opus |
| 6 | `text` rows with `SlotPrompt`: SERVER AND LOGIN, RetroAchievements sign-in, ignore rule entry, RENAME BACKUP. `RaPanelDialog` becomes a `SlotPage`. | S-M | sonnet |
| 7 | Optional: Server Library as a slot page (two lists as two columns, search through `SlotPrompt`, rows sent once as JSON, textures only for visible rows). | L | opus plans, sonnet builds |
| 8 | Optional: Apps page, adapting upstream's `runtime/apps_page.rs`. Then delete the unused parts of `SlotModalDialog`. | M | sonnet |

Steps 0 to 2 are worth doing even if nothing else is: they fix most of what the eye notices, and they need no new Rust page. Stop after any step; nothing is left half-converted because a page is either on one renderer or the other.

Per-step rule: a page moves renderers without any change to its rows or wording in the same release, so a behaviour change is never hidden inside a look change.

---

## 6. Tests (no device)

- **Kotlin, pure JVM**
  - `SlotPageTest`: builder to JSON goldens for each row kind; first row never `danger`; cursor memory by id; `update()` keeps the cursor; row label length warning.
  - One content test per converted page (for example `RomSyncPagesTest`, `CloudPagesTest`): build the page with fake prefs and state, assert rows, values, enabled flags and legend. Because both renderers consume the same model, this pins the content for both.
  - `HostEventsTest`: an event string runs the right callback once; an event for a closed page is ignored; `onBack` runs once when slot closes the page.
  - `MenuPaletteTest`: unpacks a palette vector shared with the Rust test (one text file with the three themes).
- **Rust**
  - `host_page` parse tests: valid page, unknown field ignored, over-cap page refused, malformed JSON refused, bad UTF-8 refused.
  - Key tests in the style of `R/runtime/ui_feedback_tests.rs`: up/down with wrap rule as other menus, scroll offset equals `controls::scroll_offset`, left/right on a choice row emits one event, B emits back, Swap Menu A/B respected, held-key repeat as other menus.
  - Draw-list tests: heading at (32, 33), rows at x = 37 on a 52 px pitch, bar full width, six rows at most, value right-aligned, same colours as `Library` for each theme (compare the `Draw` list of a `HostPage` with the `Library` page built from the same labels).
  - `nativeTextFace`: size and non-empty pixels for each kind; equals `quick_value_face` output byte for byte.
  - Texture cache: bounded at its cap, reused across frames.
- **CI**: these run in Checks; this needs `slot-ui` back in Checks (REVIEW action 3).
- A reference picture: one `slot-ui`/`slot-gfx` headless test (the crate already has `headless.rs` and golden tests for koko) that renders a sample `HostPage` and the `Library` page and compares the heading and first row regions.

## 7. On-device checks (per step, on the Odin 3; KONKR, Thor and RG Rotate where owned)

1. Themes Dark, Light, Original: open Library, then a fork page; ground, bar and ink match by eye and in two screenshots laid side by side.
2. Swap Menu A/B off and on: the confirming button and the legend agree on every converted page.
3. Built-in pad and an external pad; D-pad and left stick; held-key repeat speed equals the Settings page.
4. Screen shapes: 16:9 (Odin), 3:2 or 4:3 (KONKR), 1:1 (RG Rotate): no clipped row, long titles shrink then scroll as Rust rows do.
5. A 200-row list (Clean Up Save Names on the full library): scroll top to bottom, no stutter, selection stays third.
6. From a paused game: Save Backups opens over the game, B returns to the pause menu on the same row, the game resumes.
7. Each system picker: cancel and confirm both return to the row that opened it.
8. Text prompt: keyboard opens, B closes the keyboard then the prompt, the value row updates, a password shows dots.
9. Live pages: start a ROM transfer and a cloud sync, watch the progress rows update, press B mid-way, reopen: state is current.
10. Interruptions with a page open: screen off/on, Home and back, a game launched from the shelf by another path, a controller disconnect. No stuck page, no lost key focus, no crash.
11. With the debug switch OFF (step 3): every page still works on the view renderer.

## 8. Risks

- **A generic page is a single point of failure.** Mitigation: the fallback switch stays until step 6 has shipped; save-critical pages move last; REVIEW action 2 (frame panic guard) lands before step 3.
- **`runtime.rs` grows again.** Mitigation: all new Rust code in `runtime/host_page.rs`; if the REVIEW action 11 split happens first, the page goes in beside `menu_draw.rs`.
- **Threading**: JNI calls arrive on the UI thread, drawing is on the GL thread. Only `Mutex`-guarded queues cross, as in upstream's Apps page; no callback runs on the GL thread.
- **Kotlin is compiled only by CI.** Each step must go through the Checks workflow and one personal build on the device before it is called done.
- **Wording changes** (two-line notes instead of paragraphs) lose explanations some pages need. Mitigation: the "?" legend key shows the full text on a plain info page; nothing is deleted from the strings in step 1.

## 9. Decisions for the owner

1. Approach: C as recommended, or stop after steps 0 to 2 (skin and grouping only).
2. Library grouping in step 2: the three sub-pages proposed, or keep Refresh Library and the folder rows at the top level and group only Saves and ROM Sync.
3. Whether the Server Library should ever move (step 7) or stay a native page with the slot skin.
4. Whether long explanations may be cut to a two-line note plus a "?" page.
