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

**Settings > Controls > Follow the controller I use** is ON by default. Use a controller in an ordinary menu and it becomes Player 1, so the same controller works when you start the game; you no longer have to assign it first. The controller that was Player 1 moves to Player 2 if that port is empty. If somebody already occupies Player 2, the old Player 1 controller becomes unassigned instead of displacing that choice; it can still use the menus. Pressing the handheld's own controls in a menu takes Player 1 back in the same way.

Nothing takes Player 1 during gameplay, during Multiplayer, while a Map/Detect prompt is listening, or from an analog-stick direction. A pad already on Player 1 changes nothing. Turn the setting OFF for the 3.0.15 behaviour: a never-seen controller can still claim an empty Port 2 once, and a controller you deliberately set aside stays off it. This is not the old in-game Port 1 takeover that was removed in 3.0.13.

### 2. Engineer

The switch is `Controls.follow_menu_pad`, stored in `slot-konkr-controls.json` beside `menu_swap_ab`. It is the last serialized field; no numeric setting IDs or value faces were added or renumbered. `#[serde(default)]` plus `Controls::default()` makes a missing key in a 3.0.15 file load as ON, while an explicit `false` round-trips. Reset to Default restores ON and does not move either port.

`runtime/controls_ui.rs::pad_key` computes the moment once. `controls::follow_menu_button` admits only a non-stick button while `!moment.playing`, outside controls-listen mode, and outside both the Multiplayer overlay and an active linked session. `Controls::follow_menu_pad(fp, connected)` then runs **before** the legacy no-built-in fallback and `claim_free_port`. A successful follow remembers/persists the pad and skips both old claims. If Follow is OFF or the press is ineligible, the original 3.0.15 branch runs unchanged, including `the_first_pad_pressed_plays_when_android_lists_no_built_in_controls`.

The port update uses `Controls::assign(0, fp)`, remembers the previous owner, and puts that owner on Port 2 only if Port 2 was empty before the press. An unassigned old owner still reaches menus through the existing `sink(None, ..)` rule. `sink`, `assign`, `controllers_changed`, and the dropped idle/gone/auto-return mechanisms were not changed.

### 3. Deep technical

`follow_menu_pad` rejects OFF, an empty/disconnected fingerprint, and a pad already on Port 1. It snapshots `previous = ports[0]`, `port2_was_empty`, and whether the pressed pad came from Port 2. After `assign(0, fp)`:

- empty Port 2 + previously unassigned `fp`: assign the previous Port 1 owner to Port 2 (including `BUILTIN`);
- occupied Port 2 + previously unassigned `fp`: leave Port 2 untouched and the old owner unassigned;
- pressed pad came from Port 2: `assign` would swap the old owner into Port 2, so clear that slot instead. Follow is a takeover, not a swap, and never overwrites the deliberate Port 2 choice;
- pressed pad already on Port 1: return `false` before any assignment.

Unit tests in `controls.rs` cover the ordering and regressions without EGL: `menu_follow_runs_before_claim_free_port_and_moves_the_handheld_to_port_two`, `menu_follow_off_keeps_claim_free_port_exactly_as_3_0_15`, `a_mid_game_listen_multiplayer_or_stick_press_never_follows_the_menu`, `menu_follow_never_displaces_a_deliberate_port_two_choice`, `a_port_two_pad_takes_port_one_without_swapping_the_old_owner_back`, `the_handhelds_menu_press_takes_port_one_back`, and `follow_the_controller_i_use_is_append_only_and_defaults_on_when_loading`. The Settings page and its cursor both have six rows; the new toggle is row `PORTS + 2`, immediately before Reset to Default.

Not verified on a device: real Bluetooth reconnects, Thor controller-style changes, Multiplayer overlays, and the visual layout of the longer row. Kotlin is unchanged by this feature.
