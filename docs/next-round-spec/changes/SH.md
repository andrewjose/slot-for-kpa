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
