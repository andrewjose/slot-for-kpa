# Controls (3.0.13): upstream's swap model

Three levels: plain, engineer, deep. Kept in step with `crates/slot-android/src/controls.rs`, `runtime/controls_ui.rs` and the Kotlin `SlotKeys.kt`.

## 1. Plain

slot. now trusts the buttons your handheld sends. There is one switch for menus, **Settings > Controls > Swap Menu A/B**: when it is ON, the button that is B on the pad confirms and the one that is A goes back, in every menu (the shelf, Apps, slot.'s dialogs, the RetroAchievements panel), and the on-screen keycaps change to match. Games are not affected by it. If a handheld's A and B come out the wrong way round in a game, **Settings > Controls > Port 1 or 2 > Face Layout** swaps A/B and X/Y for that one controller only ("As Sent" is the normal choice).

What went away: the Face Buttons set-up screen and its pop-up, the "Handheld's Own" row and the separate key sets per controller mode, and the Rewind tab on the Thor's lower screen (hold-to-rewind still works; Buttons, Trackball and Light Gun stay). Settings from 3.0.3 to 3.0.13 are converted once when slot. starts: if you had Face Buttons set so that the bottom button confirmed, Swap Menu A/B is switched on so menus keep confirming with the same button.

## 2. Engineer

Background: a game controller sends numeric key codes; Android calls the bottom button of an Xbox-style pad "A" (code 96), while Nintendo-style pads send "A" for the right button. slot. has its own button names (A, B, X, Y...) mapped from codes per controller (`Pad.binds`; only differences from the defaults are stored).

Before 3.0.13 the fork had two places deciding what "A" meant: a per-pad `a_bottom` flag applied by the Rust shelf, and `menu_key` for the Android pages. Every new Android page needed the same care, and the Odin 3 Apps list (3.0.12) confirmed with the wrong button. Upstream (Baggio94/slot-for-android, issue #127) has one global bit applied by one function, so a page cannot get out of step with the shelf. The fork now uses that model word for word (`menu_swap_ab`, `menu_action`, `menu_keycap`).

Data flow: a key goes `pad_key` -> `Controls::slot_code(fp, code)` -> `menu_action(slot, !playing && menu_swap_ab)` -> sink. Android pages call `SlotKeys.menuCode` -> JNI `nativeMenuKey` -> `menu_key` -> the same `menu_action`. Legends: Rust hints use `menu_keycap`; the hint textures made at start-up are redrawn when the switch changes (`refresh_swap_hints`); Kotlin legends ask `SlotKeys.cap` (JNI `nativeMenuSwap`). The two destructive native AlertDialogs (Reset to Fresh Install, Redo All Labels) became `SlotModalDialog`, which reads keys through `menuCode`, so they obey the swap.

Trade-offs: a device needing both an in-menu swap and a game swap uses two independent switches by design. Dropped on purpose (Andrew, 2026-12-08), restorable from history if a regression shows up: the AYN/Odin/Thor/AYANEO name rule (9db54dd), built-in recognition after a mode switch re-lists the pad (b4d2cbb Kotlin part), Port 1 takeover when idle/gone and `auto_port1` (4c37cbd, 44ec223), `park_port1` (fc8c626). Symptoms they solved: Thor controls dead in game after sleep or a Controller-style switch; the Thor's pad landing on Port 2 or "(off)".

## 3. Deep

- `controls.rs`: `Controls.menu_swap_ab: bool` (serde default false; `reset_all` clears it). `pub fn menu_action(code, swap)`: 96<->97 only. `pub fn menu_keycap(key, swap)`: "A"<->"B". `Pad::face_swapped()` is true when A,B,X,Y are bound to 97,96,100,99; `set_face_swapped(on)` maps those four through `Pad::map` (a key already bound elsewhere swaps, so no key is on two buttons). `PortRow::Face` sits after Controller (port page 20 rows).
- Migration `controls::migrate_legacy(bytes)` runs in `Controls::load` before serde: any pad with `a_bottom: true` sets `menu_swap_ab`; if `pads["builtin"]` is missing the first non-default `pads["builtin#..."]` (non-empty binds or stick_off, alphabetical) becomes `builtin`; every `builtin#...` key is removed; binds are kept; `face_asked`, `own`, `not_own`, `a_bottom` are ignored by serde (no deny_unknown_fields). Test `old_controls_files_migrate_to_the_menu_swap`.
- `controls_ui.rs`: `menu_key` and `pad_key` apply `menu_action`; row "Swap Menu A/B" is row `PORTS + 1` of ControlsSettings (5 rows, Reset last); `publish_menu_keys` runs every frame and republishes on `controls_rev`; `menu_swap()` backs `SlotKeys.nativeMenuSwap`; Debug Log line "menu key: device .. code .. -> slot .. -> menu .." (Swap Menu A/B marker). `controls_hint` / `cached_hint` key the hint cache by the keycap actually drawn.
- Tests: `menu_swap_is_one_switch_for_every_menu`, `menu_key_agrees_with_the_shelf_for_builtin_and_external_pads`, `face_layout_moves_only_that_pads_keys`, `neogeo_diamond_is_a_bottom_b_right_c_left_d_top_on_every_pad` (Xbox case through Face Layout), migration fixtures.
- Removed rewind scrub: `rewind_strip.rs`, `scrub_log.rs`, `Rewind::scrub_to/scrub_commit`, `Msg::Scrub/Commit`, game.rs scrub/replay/strip code, `Input::ScrubTouch/RewindTo`, `settings.rewind_scrub` (Gameplay > Rewind Style row, key 97), JNI nativeRewind*/nativeLowerScreenShown; Kotlin `RewindStripView` and the Rewind tab (tabs are now Buttons / Trackball / Light Gun, saved tab mode ignored). A saved `rewind_scrub` JSON key is ignored (test `an_old_saved_rewind_style_is_ignored_without_error`). MENU_TEXT entries 152-154 were left in place so value indices do not shift.
- Unverified: all Kotlin (no Gradle here), all on-device behaviour.
