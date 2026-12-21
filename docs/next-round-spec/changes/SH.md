# SH: Custom shader row

## Item 9: default Custom preset (D10)

**Plain.** On a Shader row that shows Custom, press Y ("Use for All") to make
the look shown there the default. It is used by every system you haven't picked
a look for. Systems with their own pick don't change.

**Engineer.** New optional setting `koko_default` (a preset id). It is a
fallback only: nothing is written into the per-system map, so L1 / R1 behave as
before. Left out of the file while unset; older settings files load unchanged,
and older builds ignore the field.

**Deep.** `Settings.koko_default: Option<String>` (`serde(default,
skip_serializing_if)`). `Engine::koko_index`: `koko_presets[koko_key]` ->
`koko_default` -> `KOKO_DEFAULT_PRESET` ("tv-ntsc") -> 0; an id missing from the
bundle falls through. Key 100 on a row where `custom_shader_row(key)` is Some
(`ScreenSystemSettings`, `PauseScreenSettings`) calls `set_koko_default`, which
stores the row's resolved preset, persists and posts "Default Custom preset:
<title>". The legend swaps to `koko_row_hints`, or `koko_panel_hint` beside the
slot (where it replaces the L1+R1 Size / Change hint).

## Item 10: preset name on the Shader row

**Plain.** The Shader row now says which Custom look is selected, for example
"Custom: TV NTSC", not only "Custom". Long names are cut with "…".

**Engineer.** The row's value was an index into a fixed string table. A Shader
row showing Custom now uses a face drawn from the preset's title, made once per
preset and remade when the bundle or screen width changes.

**Deep.** `Engine::setting_value_text(key)` = "Custom: " + title without "koko ",
upper-cased, then `fit_value_text` shortens it to `koko_value_room` (the width
beside the "Shader" label at 0.79). `prepare_koko_faces` (called from `draw`)
caches one face per preset in `koko_faces`; `value_face` picks it before the
static table. `slot_ui` is unchanged (`quick_value_face` already takes `&str`).

## Tests and open checks
`slot-android --lib`: 478 passed, 2 ignored. `--features runtime-tests --lib
runtime::` (the menu code; needs libEGL): 110 passed. Not checked on a device:
row and legend ("Use for All") fit on the 551 px Retroid Pocket Classic and the
KONKR, including beside the slot on the in-game Screen page.
