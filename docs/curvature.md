# Curvature: two lighter steps (3.0.17)

## Plain language
The Curvature setting bends the picture like an old CRT screen. The weakest bend (Light) was still more than some people wanted, so there are now two gentler steps below it: Faint and Very Light. The order is Off, Faint, Very Light, Light, Medium, Strong. Your old choice is kept.

## Engineer level
`Settings.curvature` is a small integer saved in the settings file; it picks a row in a table of shader amounts. The old values 1/2/3 (Light/Medium/Strong) must keep meaning the same thing, so the new steps got new numbers instead of renumbering: Very Light = 4 (0.35), Faint = 5 (0.2). The menu order is a separate explicit table, `Settings::CURVE_CYCLE = [0,5,4,1,2,3]`, so the stored number and the on-screen order are decoupled and stepping is a lookup, not modular arithmetic. Unknown saved values load as Off and `curve()` returns 0.0 for them. Trade-off: saved numbers are not in display order, which is why the table is named and tested.

## Deep technical
- `crates/slot-android/src/settings.rs`: `Settings::CURVE_AMOUNTS = [0.0, 0.5, 1.0, 1.6, 0.35, 0.2]` (indexed by saved value), `CURVE_CYCLE`, `curve_step(level, right)` (unknown level starts from Off), settings key 96 calls it; `load_for_device` resets `curvature >= 6` to 0.
- `crates/slot-android/src/runtime.rs`: `SETTING_VALUE_NAMES` grew from 193 to 195 by appending "FAINT" (193) and "VERY LIGHT" (194) so no existing index (CURVE_VALUE 145, CURVE_ROW 149, SCREEN_FIT_VALUE 148, later tables) moves; `curve_face(level)` maps a saved value to the face index and replaces the old inline match for key 96. The pause Screen page and Settings > Screen both show the face via `setting_face`, so both rows pick it up.
- Tests (`runtime/ui_feedback_tests.rs`): cycle order and wrap both ways, strictly increasing amounts, names for every level, old values keep names, a settings file with 1/2/3/4/5 and an out-of-range value, clamping.
- Unverified: how 0.2 and 0.35 look on device (the shader math is unchanged; only the amounts are new).
