# Port 1 and controller identities

## Plain
The Thor can show its own pad to Android under a different name (an "Xbox controller"), depending on its Controller style setting. slot. used to keep Port 1 on that remembered pad even when it was not there, so Controls said "Turn on the controller first." Now Port 1 goes back to the built-in controls when its controller is not connected. Face-button set-up is remembered separately for each identity; a new identity asks once.

## Engineer
Controllers are keyed by a fingerprint (the string "builtin" or the Android descriptor). Settings, binds and the face layout live per fingerprint. `Controls::park_port1(connected)` runs from `controllers_changed` (not while a game is on screen, so the existing disconnect-pause and reconnect behaviour stays): if Port 1's fingerprint is non-builtin and absent from the connected list, Port 1 becomes "builtin". The pad's entry in `pads` is untouched, Port 2 is unchanged. `candidates()` lists connected controllers plus the one already on that port; `cycle()` calls `park_port1` after a swap so Port 1 never ends on an offline pad.

Face layout is deliberately not copied between identities: the Controller style changes which key the bottom button sends, so the same physical pad has a different valid layout per style, and a new identity cannot be told apart from a style change. Each identity is asked once (`face_asked`) and its layout is recalled when that identity returns. Trade-off: one extra prompt per new identity, instead of a possibly wrong silent layout.

## Deep
- Code: `crates/slot-android/src/controls.rs` (`park_port1`, `candidates`, `cycle`), `runtime/controls_ui.rs` `controllers_changed`.
- Never parks if the owner is in `connected_fps()` (builtin counts as connected only if listed or is "builtin" owner, which is never parked).
- If builtin was on Port 2 it is cleared when Port 1 returns to it (no duplicate).
- Kotlin `pushControllers` logs `Controller id= name= vendor= product= isExternal= descriptor= builtIn=` at info level. `isBuiltIn` is unchanged: a real Bluetooth Xbox pad stays external.
- Tests: `port_one_goes_back_to_the_handheld_when_its_controller_is_off`, `offline_controllers_are_no_stop_except_the_one_on_the_port`, `face_layout_stays_with_the_identity_and_is_not_copied`.
- Open: once the device log shows the Xbox identity's vendor/product/name, `isBuiltIn` could match it narrowly.
