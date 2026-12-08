# Band Colour (key 108) and the N64 cartridge (3.0.7)

## 1. Plain language
Settings → Interface → **Band Colour** changes the colour of the bar at the bottom of the home screen, the one the cartridge slides into and that shows the clock and battery. It used to be grey only. You can pick Default, Blue, Teal, Green, Gold, Orange, Red, Pink, Purple or Black. N64 games now sit in their own N64-shaped cartridge instead of a stand-in. Its label area is wide (landscape).

## 2. Engineer level
- The bar is not a stylesheet colour. It is a bitmap drawn once at startup and uploaded to the GPU as a texture (a "sprite"). There are 46 of them (4 official dark/light, plus 3 themes x 7 families x back/front).
- Recolouring means rewriting the pixels of those 46 textures, not setting a CSS variable. `slot_ui::tint_band(rgba, rgb)` keeps each pixel's brightness (so shading, edges and shadows survive) and scales its colour toward the chosen one; alpha is untouched. Choosing a colour re-renders the 46 images, tints them and re-uploads them (`apply_band_colour`); at startup the same tint is applied before upload.
- Trade-off: tinting a finished image is cheap and keeps every theme's art, but cannot reproduce a hand-drawn colour variant. `Default` skips the tint, so default installs are byte-identical to before.
- The N64 cart is a "mould": an outline shape plus a board drawing, registered the same way as Neo Geo's (`HomeMould::N64`, `Outline::N64`, `HomeSystem::N64`, slot family 3). The label well rectangle is a constant in `tools/home-art/n64.py` (33,34,246,180 on a 312x288 canvas).

## 3. Deep technical
- Settings: `Settings.band_colour: BandColour` (`#[serde(default)]`, old files load as Default). Key 108 in `settings.rs change()`; menu row 156 "Band Colour" (MENU_TEXT index 156) is added in `general_rows` after row 85 and mapped 156 → key 108. Values are SETTING_VALUE_NAMES 162–171 (`BAND_VALUE=162`). `cycle_band_colour` steps the enum and calls `apply_band_colour`.
- Tint: for each opaque pixel, k = luma/0.5; each channel = c·k, eased toward white when k > 1. Tests `band_tint.rs` (2) and `band_colour_row_is_in_interface_and_names_every_colour`, `the_first_start_pictures_are_the_console_bars` (guards the "first 46 textures are the bars" ordering, `BAND_PICTURES = 4 + 3*7*2`). Cached start pictures live under `root/Cache/start-pictures`.
- Not verified: the tint on a real GPU. Test the 10 colours on each theme.
- N64: `tools/home-art/n64.py` → `assets/home/n64_{neutral,board,board_battery}.png` + `_shell.svg`, `_chip.svg`; footprints at y=108, title (91,52,130,30), colour [0x7a,0x7c,0x80]. Test `n64_games_wear_their_own_cartridge_with_a_landscape_well`. The well is 246 x 180 (1.367), sized from a real libretro N64 box front (512 x 374, 1.369, sample supplied 2026-12-08); other boxes vary slightly, so check a few and change `WELL` if covers look cropped.
- Art fallback: LaunchBox box art for N64 and PS2 (`LaunchBoxArt.kt` `launchbox-n64.tsv`, `launchbox-ps2.tsv`; `tools/launchbox-index/build.py` SYSTEMS "Nintendo 64", "Sony Playstation 2").

## Custom colour (open)
Andrew liked the idea of a custom hex colour. Not built in 3.0.7: needs a hex entry field (the app has an on-screen keyboard) plus a `band_hex: Option<[u8;3]>` setting; `tint_band` already takes any RGB.
