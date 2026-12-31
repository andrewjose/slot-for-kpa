# Controls (3.0.13 and 3.0.16): swap model and menu-following controller

Three levels: plain, engineer, deep. Kept in step with `crates/slot-android/src/controls.rs`, `runtime/controls_ui.rs` and the Kotlin `SlotKeys.kt`.

## 1. Plain

slot. now trusts the buttons your handheld sends. There is one switch for menus, **Settings > Controls > Swap Menu A/B**: when it is ON, the button that is B on the pad confirms and the one that is A goes back, in every menu (the shelf, Apps, slot.'s dialogs, the RetroAchievements panel), and the on-screen keycaps change to match. Swap Menu A/B flips A and B in menus on top of whatever the pad sends; games are not affected by it. If a handheld's A and B come out the wrong way round, **Settings > Controls > Port 1 or 2 > Face Layout** swaps A/B and X/Y for that one controller everywhere, menus included ("As Sent" is the normal choice). Odin 3 (games use button positions, the bottom button confirms): Face Layout = Swap, and Swap Menu A/B = ON. That is what an Odin file with Face Buttons set becomes when slot. converts it. The old X/Y swap in menus is gone: the Clear/Delete shortcut that sat on the printed Y is now on the other top/left button.

What went away: the Face Buttons set-up screen and its pop-up, the "Handheld's Own" row and the separate key sets per controller mode, and the Rewind tab on the Thor's lower screen (hold-to-rewind still works; Buttons, Trackball and Light Gun stay). Settings from 3.0.3 to 3.0.13 are converted once when slot. starts: if you had Face Buttons set so that the bottom button confirmed, Swap Menu A/B is switched on so menus keep confirming with the same button.

## 2. Engineer

Background: a game controller sends numeric key codes; Android calls the bottom button of an Xbox-style pad "A" (code 96), while Nintendo-style pads send "A" for the right button. slot. has its own button names (A, B, X, Y...) mapped from codes per controller (`Pad.binds`; only differences from the defaults are stored).

Before 3.0.13 the fork had two places deciding what "A" meant: a per-pad `a_bottom` flag applied by the Rust shelf, and `menu_key` for the Android pages. Every new Android page needed the same care, and the Odin 3 Apps list (3.0.12) confirmed with the wrong button. Upstream (Baggio94/slot-for-android, issue #127) has one global bit applied by one function, so a page cannot get out of step with the shelf. The fork now uses that model word for word (`menu_swap_ab`, `menu_action`, `menu_keycap`).

Data flow: a key goes `pad_key` -> `Controls::slot_code(fp, code)` -> `menu_action(slot, !playing && menu_swap_ab)` -> sink. Android pages call `SlotKeys.menuCode` -> JNI `nativeMenuKey` -> `menu_key` -> the same `menu_action`. Legends: Rust hints use `menu_keycap`; the hint textures made at start-up are redrawn when the switch changes (`refresh_swap_hints`); Kotlin legends ask `SlotKeys.cap` (JNI `nativeMenuSwap`). The two destructive native AlertDialogs (Reset to Fresh Install, Redo All Labels) became `SlotModalDialog`, which reads keys through `menuCode`, so they obey the swap.

Migration caveat: an external pad's legacy `a_bottom` answer is not carried forward (the global swap comes only from the handheld's own pad); if an external pad confirms with the wrong button after upgrading, set that pad's Face Layout row instead of the global swap.

Trade-offs: Face Layout is per pad and edits that pad's key map, which is applied before the menu swap, so it moves menus as well as games (a Thor in Xbox mode with Face Layout Swap confirms with the right button); Swap Menu A/B is the one global flip on top. A device that wants positional games but a bottom-button confirm uses both. Dropped on purpose (Andrew, 2026-12-08), restorable from history if a regression shows up: the AYN/Odin/Thor/AYANEO name rule (9db54dd), built-in recognition after a mode switch re-lists the pad (b4d2cbb Kotlin part), Port 1 takeover when idle/gone and `auto_port1` (4c37cbd, 44ec223), `park_port1` (fc8c626). Symptoms they solved: Thor controls dead in game after sleep or a Controller-style switch; the Thor's pad landing on Port 2 or "(off)".

## 3. Deep

- `controls.rs`: `Controls.menu_swap_ab: bool` (serde default false; `reset_all` clears it). `pub fn menu_action(code, swap)`: 96<->97 only. `pub fn menu_keycap(key, swap)`: "A"<->"B". `Pad::face_swapped()` is true when A,B,X,Y are bound to 97,96,100,99; `set_face_swapped(on)` maps those four through `Pad::map` (a key already bound elsewhere swaps, so no key is on two buttons). `PortRow::Face` sits after Controller (port page 20 rows).
- Migration `controls::migrate_legacy(bytes)` runs in `Controls::load` before serde: the handheld's `a_bottom: true` (from `pads["builtin"]`, else the `builtin#..` entry chosen as builtin, else any mode, else Port 1's pad; never an external pad's) sets `menu_swap_ab`; if `pads["builtin"]` is missing the first non-default `pads["builtin#..."]` (non-empty binds or stick_off, alphabetical) becomes `builtin`; every `builtin#<d>` key is removed, after renaming it to `<d>` when `pads[<d>]` does not exist (a Thor/Odin pad Android lists as external keeps its keys and Face Layout); binds are kept; `face_asked`, `own`, `not_own`, `a_bottom` are ignored by serde (no deny_unknown_fields). Test `old_controls_files_migrate_to_the_menu_swap`.
- `controls_ui.rs`: `menu_key` and `pad_key` apply `menu_action`; row "Swap Menu A/B" is row `PORTS + 1` of ControlsSettings (5 rows, Reset last); `publish_menu_keys` runs every frame and republishes on `controls_rev`; `menu_swap()` backs `SlotKeys.nativeMenuSwap`; Debug Log line "menu key: device .. code .. -> slot .. -> menu .." (Swap Menu A/B marker). `controls_hint` / `cached_hint` key the hint cache by the keycap actually drawn.
- Tests: `menu_swap_is_one_switch_for_every_menu`, `menu_key_agrees_with_the_shelf_for_builtin_and_external_pads`, `face_layout_moves_only_that_pads_keys`, `neogeo_diamond_is_a_bottom_b_right_c_left_d_top_on_every_pad` (Xbox case through Face Layout), migration fixtures (external-only `a_bottom` leaves the swap off).
- Removed rewind scrub: `rewind_strip.rs`, `scrub_log.rs`, `Rewind::scrub_to/scrub_commit`, `Msg::Scrub/Commit`, game.rs scrub/replay/strip code, `Input::ScrubTouch/RewindTo`, `settings.rewind_scrub` (Gameplay > Rewind Style row, key 97), JNI nativeRewind*/nativeLowerScreenShown; Kotlin `RewindStripView` and the Rewind tab (tabs are now Buttons / Trackball / Light Gun, saved tab mode ignored). A saved `rewind_scrub` JSON key is ignored (test `an_old_saved_rewind_style_is_ignored_without_error`). MENU_TEXT entries 152-154 were left in place so value indices do not shift.
- Unverified: all Kotlin (no Gradle here), all on-device behaviour.

## 3.0.16: Follow the controller I use

### 1. Plain

**Settings > Controls > Follow the controller I use** is ON by default. Press a button on a controller in the home screen's menus (no game loaded) and it becomes Player 1, so the same controller works when you start the game; you no longer have to assign it first. The two controllers swap: the one that was Player 1 becomes Player 2, so nobody is left without a port. Only when a third controller is already Player 2 does the old Player 1 controller stay unassigned (it still works in the menus) rather than push that choice off. Pressing the handheld's own controls in a menu takes Player 1 back in the same way, even on handhelds whose own controls Android does not list.

Player 1 never moves while a game is loaded (playing or on its pause menu, where Player 2 presses too), on the Settings > Controls pages (so you can set up Player 2 from the Player 2 controller), during Multiplayer, while a Map/Detect prompt is listening, or from an analog-stick direction. A game that is still going in (the cartridge-insert animation) already counts as loaded. The slot. button never moves Player 1: on the Thor it comes from the handheld's own keys even when its pad is in Xbox mode, so pressing it must not hand Player 1 back to the built-in controls. After Player 1's controller presses a menu button, it keeps Player 1 for 3 seconds: a handheld that Android sees as two controllers cannot flip Player 1 back and forth with every press. A pad already on Player 1 changes nothing. Turn the setting OFF for the 3.0.15 behaviour: a never-seen controller can still claim an empty Port 2 once, and a controller you deliberately set aside stays off it. This is not the old in-game Port 1 takeover that was removed in 3.0.13.

### 2. Engineer

The switch is `Controls.follow_menu_pad`, stored in `slot-konkr-controls.json` beside `menu_swap_ab`. It is the last serialized field; no numeric setting IDs or value faces were added or renumbered. `#[serde(default)]` plus `Controls::default()` makes a missing key in a 3.0.15 file load as ON, while an explicit `false` round-trips. Reset to Default restores ON and does not move either port.

`runtime/controls_ui.rs::pad_key` decides whether a press may follow. Think of it as a guard clause in front of a state change: the key must be one of slot.'s buttons for that controller (`slot_code` is `Some`) other than the slot. button (`MODE`, 110), which never follows because the Thor sends it from the gpio keys (an unlisted device, so the built-in identity) while its Xbox-mode pad holds Port 1, and the pure gate `controls::follow_menu_button` must pass: not playing, **no game session loaded or being inserted** (`game_loaded = game.is_some() || pending_game.is_some() || inserted || awaiting_game`, so a pause overlay or the cartridge-insert hold is not a menu here), **not a Controls page** (`controls_page(overlay)`: ControlsSettings, ControlsPort, Hotkeys, LayoutPorts, LayoutPort), not listening for Map/Detect, not Multiplayer, not a stick direction. Then `Controls::follow_menu_pad(fp, connected, now)` runs **before** the legacy no-built-in fallback and `claim_free_port`. A successful follow remembers/persists the pad and skips both old claims. If Follow is OFF or the press is ineligible, the original 3.0.15 branch runs unchanged, including `the_first_pad_pressed_plays_when_android_lists_no_built_in_controls`. Controller-list changes (`controllers_changed`) never follow.

The port update is `Controls::assign(0, fp)`, which swaps when the pad came from Port 2; when it came from no port, the previous owner goes to Port 2 only if Port 2 was empty. Debounce: `Controls.menu_presses` remembers each controller's last menu press on the engine's monotonic clock (`controls_now()`, ms since the engine was created, never wall-clock). Following is refused while the current Port 1 owner pressed within `FOLLOW_COOLDOWN_MS` (3000). That field is runtime state, like an in-memory cache: `#[serde(skip)]` and excluded from `Controls` equality.

### 3. Deep technical

`follow_menu_pad(fp, connected, now)`: an empty `fp` returns `false`. Otherwise it computes `owner_busy = on_port(0) != fp && now - menu_presses[on_port(0)] < FOLLOW_COOLDOWN_MS`, then records `menu_presses[fp] = now` (on every call, so the owner's own presses refresh its hold). It returns `false` when the setting is OFF, `owner_busy`, `fp` is already on Port 1, or `fp` is neither `BUILTIN` nor in `connected` (`BUILTIN` is always present: `device_fp` maps any device Android did not list to it). Then, with `previous = ports[0]` and `port2_was_empty` snapshotted, `assign(0, fp)`:

- `fp` was on Port 2: `assign` swaps, `previous` ends on Port 2 (3.0.16 final review fix: clearing Port 2 here left the old owner, often `BUILTIN`, on no port, the 4c37cbd symptom);
- `fp` on no port + empty Port 2: `assign(1, previous)` (including `BUILTIN`);
- `fp` on no port + occupied Port 2: Port 2 untouched, `previous` unassigned (menus still reach it via `sink(None, ..)`);
- `fp` already on Port 1: `false` before any assignment.

Gate: `follow_menu_button(moment, game_loaded, controls_page, listening, multiplayer, stick)` = `!playing && !game_loaded && !controls_page && !listening && !multiplayer && !stick`; `pad_key` additionally requires `slot_code(fp, code, stick).is_some()` so non-button keys (e.g. volume, unmapped `BUTTON_C`) never follow.

Tests in `controls.rs` (no EGL): `menu_follow_runs_before_claim_free_port_and_moves_the_handheld_to_port_two`, `menu_follow_off_keeps_claim_free_port_exactly_as_3_0_15`, `a_game_pause_controls_page_listen_multiplayer_or_stick_press_never_follows`, `menu_follow_never_displaces_a_deliberate_port_two_choice`, `a_port_two_pad_takes_port_one_and_the_old_owner_swaps_to_port_two`, `the_handhelds_controls_keep_a_port_when_a_port_two_pad_takes_port_one`, `the_handhelds_menu_press_takes_port_one_back`, `the_handhelds_own_controls_take_port_one_back_even_when_android_does_not_list_them`, `port_one_stays_put_while_its_controller_pressed_a_menu_button_in_the_last_3_s`, and `follow_the_controller_i_use_is_append_only_and_defaults_on_when_loading`. Engine tests in `runtime/ui_feedback_tests.rs`: `a_pad_pressed_on_the_shelf_follows_but_not_on_the_controls_pages` and `the_slot_button_from_an_unlisted_device_never_takes_port_one`, `a_port_two_press_during_the_cartridge_insert_hold_does_not_take_port_one` and `one_handheld_listed_twice_does_not_swap_port_one_on_every_menu_press` (fake clock: `engine.born` moved back by 3 s + 1 ms; also checks `controls_rev` is unchanged, i.e. nothing persisted, while the presses alternate). The Settings page and its cursor both have six rows; the toggle is row `PORTS + 2`, immediately before Reset to Default.

Not verified on a device: real Bluetooth reconnects, the Thor's two-identity behaviour (which keys arrive from which identity), Multiplayer overlays, and the visual layout of the longer row. No engine test loads a real game; the game-loaded/pause gate is covered by the pure `follow_menu_button` test. Kotlin is unchanged by this feature.

Thor device checklist (Follow ON):
- Xbox-mode pad on Port 1, wait more than 3 s, press the slot. key (it arrives from the gpio identity): Port 1 must stay on the Xbox pad, not go to the built-in controls.
- Start a game from the Port 2 pad and press a Port 2 button while the cartridge goes in: Port 1 must not change.

## 3.0.21: the SELECT screen's button hints

On a cart in the shelf, SELECT opens the board / core picker. Its keys (names are the physical positions; with "swap A/B" A and B trade places):

| Key | Does | Hint on screen |
|---|---|---|
| B (or SELECT) | close | Cancel |
| Left / Right | move the chip between the two cores | Swap |
| A | keep the chosen core | Choose |
| X | file name band on/off for this cart | Names: On / Off |
| Y | this game's Save Backups (not on launcher shelves) | Backups |
| R1 | rescrape this game's label (new in 3.0.21; not Redo All Labels) | Rescrape |
| L1 | delete this game from this device, after a question (3.3.0; every shelf) | Delete |

L1 only asks here: on the shelf itself L1 / R1 still change the system. The second row of hints (X, Y, R1) is new; X and Y worked before but nothing said so. R1 was unused in this screen. Details and layout: `docs/select-screen-prompts.md`.

## 3.3.1-test2: the Apps shelf and hidden shelves

| Where | Button | Action |
|---|---|---|
| Apps | X | put the selected app on the shelf's APPS rack, or take it off (footer: X SHELF) |
| Shelf, on an app | A | open the app |
| Shelf, on an app | X, Y, SELECT | nothing: the case shakes (they are for games) |
| Settings > Interface > Shelves | Left, Right or A | show or hide that system |

On a narrow screen the Apps footer closes up, then drops the arrows hint, then shrinks. Details: [hide-systems-app-shelf.md](hide-systems-app-shelf.md).

## 3.3.1: six-button pads (C and Z)

### 1. Plain
On a pad with six face buttons, Mega Drive games use all six as labelled. On SNES, GBA and PlayStation the two extra buttons are a second set of shoulder buttons: Z (top row) is the heavy punch, C (bottom row) the heavy kick. Nothing needs setting up, except that the built-in pad has to press C or Z once before the Mega Drive layout changes.

### 2. Engineer
These are defaults computed when the layout is resolved, not saved settings, so anything chosen on a Controls page wins. Android can report buttons a pad does not physically have; because a wrong Mega Drive default would leave C unplayable, the built-in pad must actually send C or Z once. The shoulder aliases only add inputs, so they need no such check. The face buttons are unchanged: top row plays the game's punches and bottom row its kicks, in the order medium, light on SNES and PlayStation; swap X/Y and A/B in Game Controls for light, medium, heavy.

### 3. Deep technical
- `Controls::default_bind` (md): pad bits A, B, C, X, Y, Z (keys 96-101); explicit binds win, and a fallback is never another untouched button's key.
- `Controls.six` (per port, not saved) from `Engine::refresh_six`; `builtin_cz` (saved) is set by the first C or Z key from the built-in controls.
- `ShoulderRole::Triggers`: SNES/GBA add pairs Z->L, C->R. PlayStation cannot: slot's C/Z bits are L3/R3 there, so `Engine::port_mask` turns keys 101/98 into R1/R2 as they arrive; R1/R2 remaps therefore move Z/C too, and releasing Z while the real R1 is held releases R1.
- Known and older: PlayStation L3/R3 are dropped by the Controls layouts (no console button plays them).
