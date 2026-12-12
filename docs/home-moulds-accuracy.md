# Accurate Neo Geo, N64, PS2 and TurboGrafx-CD shelf shapes

## 1. Plain language
The Neo Geo, Nintendo 64, PlayStation 2 and TurboGrafx-CD games on the shelf now look like the real things. The Neo Geo cart is a wide, low black cartridge with a small label, ribs low on the face and the metal connector edge at the bottom. The N64 cart is grey with raised side blocks and curved shoulders. The PS2 case is a tall black DVD case whose cover fills the whole front. TurboGrafx-CD games get their own jewel case with the wide black spine on the left. Covers are fitted to the real label or cover area, so a Neo Geo cover no longer fills the whole cart.

## 2. Engineer level
- A "mould" is a PNG outline plus numbers: its size, the label rectangle and where the chips on the opened board sit. The outline's transparent edge is the cart's silhouette (the app builds the hit mask from it). All moulds are 312 logical px wide, so a mould's height encodes its aspect ratio.
- Each shape was measured from a photo of the real item and rebuilt by script (`tools/home-art/*.py`, shared helper `shape.py`): draw the shape as a mask at 6x, shrink for smooth edges, add the light rim and dark inner line, then add the details.
- Trade-off: a small label well means a portrait box cover is squeezed or cropped to fit (the art loader accepts up to 1.45x squeeze, then crops). The shelf prefers real cartridge-label scans for these systems, which already have the label's shape.
- TgCd is a new mould (new `HomeMould::TgCd` and `Outline::TgCd` "tgcd"), because the photographed case differs from the PlayStation jewel case (spine 17% vs 6%, 1.26 vs 1.13). Any disc can still sit in any disc case in Cart Studio.

## 3. Deep technical
Measured from the reference photos (pixel profiles), logical px, canvas 312 wide, PNGs at 3x:

| Mould | Size | Aspect | Label well (x,y,w,h) | Well aspect | Footprints / title |
|---|---|---|---|---|---|
| neogeo | 312x224 | 1.393 | 84,18,164,86 | 1.907 landscape | feet (36,70),(166,70) 110x56; title 91,24,130x30 |
| n64 | 312x236 | 1.322 | 75,28,163,189 | 0.862 portrait | feet (36,76),(166,76); title 91,30 |
| dvd | 312x439 | 0.711 (135x190 mm) | 14,16,288,406 | 0.709 | sticker 81,260 150x34; disc centre (156,224) r104 |
| tgcd | 312x248 | 1.258 | 54,8,250,232 | 1.078 | sticker 104,180; title 114,36; disc (179,124) r112; spine 48 wide |

- Neo Geo: body rounded rect r6 to y=206 plus a narrower PCB-edge strip x10..302, y198..224; ribs at y=140..190 step 10 with a divider at x=156; label about half the width (photo: 395 of ~750 px), 1.9:1, left edge at 27% of the width.
- N64: centre block x54..258 top y=2 r9; side blocks 56 wide, tops sweep in from an r28 outer corner to y=26, concave r12 fillet into the centre block; lower outer corners stepped in at y=184..196; bottom notches 10 px wide. The photographed label (Super Mario 64 JP) was 528x610, i.e. portrait 0.86; the old well was the box-art shape (1.367) and is replaced.
- DVD: the old well 268x377 sat in a 312x420 case; case is now 0.711, hinge a thin 6 px edge at x3..9, well is 85% of the front. `DVD_GROW` is now 1.2*276/439. `NEOGEO_GROW` is removed (the cart is short now; the default 1.2 grow applies).
- Tests: `home::tests` (neo_geo_..._small_landscape_label, n64_..._portrait_label_bay, ps2_..._dvd_case..., tg_cd_games_...), `every_mould_decodes_at_its_size`, `every_home_cart_stands_inside_the_screen`.
- Not verified: the look on a real device or at 2x/3x density; the preview was rendered on the host with `home_preview`.

## Bare disc (disc systems with disc art)

### 1. Plain language
**Update, 3.0.15:** PlayStation (3.0.14), PS2 (3.0.13), Saturn and Dreamcast (3.0.15) now show their box art in their case; the automatic disc below is no longer used for any system (no disc art is fetched, and an old disc scan is replaced by the box art once). The disc is still a Shape choice in Cart Studio, and it is the mould a PSP or TurboGrafx-CD game would get from a disc label. What follows is how the disc mould works.

A game that has a printed disc picture and is not one of those systems shows on the shelf as a round silver disc with that picture on it, a hole in the middle and a clear ring around the hole, like a real disc. Games without a disc picture keep their case and box cover, so a shelf can hold both.

### 2. Engineer level
- The disc is one more mould, `HomeMould::Disc`: 312 x 312, a silver rim, a hub hole (transparent, 12.5% of the radius) and a clear stacking ring (half opaque, to 28%). Its well is the printed face (300 x 300). The scan is cut to the circle and the hub hole by `disc_face_mask` before it is drawn, so a scan trimmed to any square-ish size fits; it never adds coverage, so applying it twice is harmless.
- Which mould a game uses is decided from the label: Android writes `<label>.kind` = `disc` beside a label made from a disc scan; `refresh_disc_shell` turns that into the automatic shell `Outline::Disc`. A shape picked in Cart Studio always wins; "Disc" is one of its Shape choices on every disc system.
- The disc is drawn as tall as a jewel case on the shelf (`DISC_GROW`), so mixed rows stay level.

### 3. Deep technical
| Mould | Size | Well (x,y,w,h) | Hole r | Clear ring r | Sticker / title |
|---|---|---|---|---|---|
| disc | 312x312 | 6,6,300,300 | 19.25 (0.125 of 154; 0.1283 of the face's 150) | 43.6 (0.283 R) | sticker 81,206 150x34; title 91,76 130x30 |

- Real disc: 120 mm, hole 15 mm, clear ring about 34 mm; scaled so R = 154 px (2 px margin). `tools/home-art/disc.py` draws the neutral (grey 128, tinted by the Overlay blend like the other moulds, plain colour 196,200,208), the data-side board and the svgs, via `shape.mask` / `shape.shell` at 6x.
- `shell_face` skips the label-box exemption for the disc (it would paint a grey square under the scan) and `shade_label_well` is skipped; `clip_to_silhouette` keeps the hole and corners clear and the clear ring at alpha 128, and the hit mask is the circle.
- `DISC_HUB_HOLE = 19.25 / 150` in `home_art.rs` is the face mask's hole; keep it equal to the script's `HOLE / 150`. The mask is anti-aliased by 1 px at the outer edge and at the hole.
- Selection: `label_is_disc` (label file must exist, `.kind` trimmed == `disc`), `disc_art_shell`, `refresh_disc_shell` (leaves any shell that is not the automatic disc). Applied at shelf build (runtime.rs, where the label path is attached) and in `reload_cart_label`, where the texture is redrawn at the new size.
- Not verified: the look on a real device and at 2x/3x density (only rendered on the host from a synthetic scan), and real LaunchBox discs.


## 3.0.13: box art in a box for FDS, N64 and PS2
After playtesting 3.0.12 the drawn N64 cartridge and FDS disk did not look right, so these systems show their BOX ART in a box-shaped case.

### 1. Plain language
FDS and N64 games now look like a game box with its cover on it, and PS2 games stay in the tall DVD case. No cartridge, disk or round disc is drawn for these three. (Neo Geo was unchanged at this step; see the Neo Geo section below.)

### 2. Engineer level
`HomeMould::default_for` maps `Fds` and `N64` to the new `HomeMould::Box` (outline name `box`, drawn by `tools/home-art/box.py`) and keeps `Ps2` on `Dvd`. The cartridge and disk-card moulds stay in the code and Cart Studio's Shape list, but are no one's default. `is_box_art_platform` (Fds, N64, Ps2) also stops the automatic bare disc for PS2 (`disc_shell`), and `stale_media_label` makes the face code skip a label whose `.kind` sidecar says `cart` or `disc` (a 3.0.12 scan).

### 3. Deep technical
| Mould | Size | Well (x,y,w,h) | Sticker / title |
|---|---|---|---|
| box | 312x262 | 12,12,288,238 (1.21) | sticker 81,130 150x34; title 91,50 130x30 |

Labels are letterboxed whole (`art::fit_label`), so a landscape N64 box (about 1.3) and a squarish FDS one (about 0.98) fit with small margins; the aspect is a compromise, not measured on libretro files. `HomeMould::platform` of Box is N64 and `Outline::platform` of Box is N64; an FDS cart whose shell names Box falls through to the default, which is Box as well. `body_foot_y` stands the old N64, Fds and NeoGeo moulds on their own height, since their system default is now the shorter box. Cart disk cache key `hd4` -> `hd5`. Not verified on device.

## 3.0.14: box shapes measured against the real box art

### 1. Plain language
N64 and Famicom Disk System games sat in one shared box that was the wrong shape for both, so their covers looked stretched or had empty margins. Each now has a box shaped like its own covers: wide for the N64, nearly square for the Disk System. PlayStation games show their box in the jewel case again instead of a round disc.

### 2. Engineer level
The cover is fitted into the box's "well" (the picture area); if the well's shape differs from the cover's, the picture is squeezed or cropped. So the well must match the shape of the covers the app downloads. I sampled the real files (the PNG header holds the width and height, so a 32-byte range request per file is enough) in libretro's thumbnail repos and set each mould's well to the median. PlayStation moved from the disc list to the box-art list (`CartArt.BOX_ART_SYSTEMS`), which is a Kotlin set that decides which art is fetched; the Rust side (`is_box_art_platform`) mirrors it.

### 3. Deep technical
Measured 2026-12-08 (width/height of Named_Boxarts PNGs, all 512 px wide; n = files sampled, titles in /tmp/ratios*.py of that session):

| System | n | Range | Median | Mould well | Fit |
|---|---|---|---|---|---|
| N64 | 18 | 1.369 (512x374) and 1.434 (512x357) | 1.434 | box 288x206 = 1.398 | within 3% |
| FDS | 8 | 0.887-1.034 | 0.978 | boxfds 288x295 = 0.976 | within 9% at the extremes (Zelda 0.887) |
| PSX | 11 | 1.000 (512x512), Tekken 3 1.026; two JP 1.17 | 1.000 | jewelcase 260x260 = 1.0 | ok |
| PS2 | 10 | 0.697-0.707 | 0.705 | dvd 288x406 = 0.709 | ok |
| Saturn (USA) | 8 | 0.593-0.602 (512x852..860) | 0.597 | saturn 240x405 = 0.593 | ok; Japanese jewel covers are 1.0 or 0.71 |
| Dreamcast | 16 | 0.988-1.039 | 1.004 | dreamcast 250x248 = 1.008 | ok |
| PSP | 4 | 0.579-0.580 | 0.58 | umd 280x496 = 0.565 | within 3% |
| TG-CD | 4 | 0.834, 0.850, 0.998, 1.000 | n/a (small sample) | tgcd 250x232 = 1.078 | about 8% squeeze on the square covers; not changed |

- `tools/home-art/box.py` now builds `box` (312x230, well 12,12,288,206, sticker 81,98, title 91,38) and `boxfds` (312x319, well 12,12,288,295, sticker 81,160, title 91,60). New `HomeMould::BoxFds` / `Outline::BoxFds` ("boxfds", platform Fds), `HomeSystem::BoxFds`; `HomeMould::default_for(Fds)` = BoxFds, N64 = Box; ALL/ARTS/NAMES arrays are 21/21/24; `bitmaps::home_slot_family` and `shelf::body_foot_y` list the new mould.
- PlayStation: `is_box_art_platform` now includes Psx, so `disc_shell` is None for it and `stale_media_label` treats a `.kind` = disc/cart sidecar as stale; `DiscLabels.BOX_ART_KEY` = `_box_art_v2` re-runs `dropStaleScans` once.
- Not changed, found: TG-CD well 1.078 vs covers about 1.0; Saturn Japan jewel covers (1.0) in the tall case.
- Tests: `box_art_systems_wear_a_box_shaped_case` now asserts each well against the measured ratio; `the_label_kind_sidecar_...` no longer treats Psx as a disc system. Not verified on device.

## 3.0.13: the Neo Geo cart is upstream slot.'s

### 1. Plain language
The Neo Geo cart on the shelf is now the one from the official slot. for Android (Baggio94's): a wide cart with the label at the top and vents along the bottom, drawn from a real AES cartridge. The label is landscape and about half the width of the cart. The cart we drew ourselves in 3.0.12 looked wrong on device and is gone.

### 2. Engineer level
`art!("neogeo", ...)` in `slot-ui/src/home_art.rs` now carries upstream's numbers and two extra optional layers, `silhouette` (the outline, used for the shelf mask and shadow instead of the shell's own alpha, so the vent bevels do not leak into it) and `opacity` (how opaque a clear Cart Studio shell is, texel by texel instead of a flat 80%). `HomeMould::NeoGeo`, `Outline::NeoGeo` ("neogeo") and the saved shell files are unchanged, so a saved shell loads as before. The art (`assets/home/neogeo_*`) is copied from upstream's repository (credit in the table below and in `docs/art-sources.md`).

### 3. Deep technical
Credit: upstream comment "from Siham's kit and previews". Source: Baggio94/slot-for-android 3.3.1, `home_art.rs`.

| Mould | Size | Well (x,y,w,h) | Footprints | Title chip |
|---|---|---|---|---|
| neogeo | 312x226 | 84,1,145,97 (1.495) | (52.1,89.2),(164.5,89.2) 103.6x55.9 | 153.2,28.6 108.6x33.3 |

Shell colour [19,19,20]. PNGs are 936x678 (3x): neutral, board, board_battery, silhouette, opacity; shell/chip SVGs as upstream. `MouldArt` gained `silhouette`/`opacity` (a fourth `art!` arm); `home::mask`/`dense_mask` read the silhouette, `home::dense_opacity` feeds `cart.rs shell_face` for clear shells. Not ported: upstream's `lid`/`single_core` (no mould here uses them) and `home_material`. `body_foot_y` and the Neo Geo grow are untouched. Test: `home::tests::neo_geo_carts_wear_slots_own_aes_mould_with_the_label_at_the_top`. Cart disk cache key `hd5` -> `hd6`. `tools/home-art/neogeo.py` is superseded (it would overwrite these assets). Rendered with `examples/home_preview.rs` and a landscape sample label. Not verified on device.

## 3.0.16: Japan N64/Saturn shapes and a square TG-CD cover well

### 1. Plain language

Japanese Nintendo 64 boxes are portrait, not landscape like US/European ones, and Japanese Saturn cases are square rather than the tall US case. A game whose file name says **(Japan)** now gets the matching shape: `boxjp` for N64 and `boxsq` for Saturn. USA, Europe, World and untagged games keep their old shapes. Choosing **Box (Japan)** or **Case (Japan)** yourself in Cart Studio always wins over the automatic choice.

TurboGrafx-CD keeps its wide black spine and case, but its cover area is now square, so a square Japanese cover is no longer squeezed by about 8%. PS2, PlayStation and Dreamcast shapes are unchanged. The dark title strip over box art is unchanged too.

### 2. Engineer level

`tools/home-art/box.py` generates two new moulds alongside `box` and `boxfds`: `boxjp` is 312 x 425 with well `(12,12,288,401)` = 0.718, and `boxsq` is 312 x 312 with well `(12,12,288,288)` = 1.0. Their five assets each live in `assets/home/`. The supplied art was regenerated with Pillow: every PNG matched the source pixel-for-pixel and every SVG drawing matched after removing transfer-only C2PA metadata; the clean generated files are committed.

`HomeSystem`, `HomeMould`, `HomeMould::ALL`, `ARTS`, `Outline` and `Outline::NAMES` grow in matching order (26 moulds/arts, 29 outline names). `home.rs`, `home_art.rs`, `bitmaps.rs`, `shelf.rs`, slot-store's `cart_shell.rs` and Cart Studio all know the new shapes. `BoxJp.platform()` is N64 and `BoxSq.platform()` is Saturn, so `home_mould_of` accepts their own platform's automatic or Studio choice and rejects a cross-platform one. The platform defaults stay `Box` and `Saturn`; `home_shell` returns an explicit regional `ShellChoice` instead.

`home_pick` uses the shared region rule: an explicit name tag first (Japan-only means `j && !u && !e`), then a fan-translation tag counts as Japan, then the ROM header where the platform supplies one. An explicit region outside J/U/E, such as Korea, is never overwritten by translation detection. N64 maps Japan to `BoxJp`, Saturn to `BoxSq`; USA/Europe/World and ordinary untagged names keep the base mould. Their launcher scans do not currently produce `home_region`, so these two automatic mould picks are filename/translation-based in production; that is not a claim of N64/Saturn header extraction. `slot-android/src/library.rs` routes N64 and Saturn through this automatic picker, and a Studio colour/finish-only edit preserves the regional outline. A deliberate shape choice still wins. See `translation-region.md` for the full precedence and its limits.

`tools/home-art/tgcd.py` and the `tgcd` `art!` entry change only the well from `(54,8,250,232)` to `(63,8,232,232)`, centred on the same tray/disc at x=179. The case remains 312 x 248 and the 48 px spine stays. `BOXJP_GROW` scales the portrait box to the same shelf height as a jewel case; without it, the fit test caught its top 44 px off-screen.

### 3. Deep technical

Measured region-by-system aspect ratios (width/height of libretro-thumbnails `Named_Boxarts`, measured 2026-12-11 unless noted):

| System | Region | Real cover ratio | 3.0.16 mould well | Result |
|---|---|---:|---:|---|
| Nintendo 64 | USA / Europe | 1.369; 3.0.14 sample 1.37-1.43 | `box` 288x206 = 1.398 | Unchanged |
| Nintendo 64 | Japan | 0.719 (512x712) | `boxjp` 288x401 = 0.718 | New portrait mould |
| Saturn | USA | 0.593 (512x864) | `saturn` 240x405 = 0.593 | Unchanged |
| Saturn | Japan | 1.000 (512x512) | `boxsq` 288x288 = 1.000 | New square mould |
| TurboGrafx-CD | Japan | 1.000 (512x512) | `tgcd` 232x232 = 1.000 | Was 250x232 = 1.078 |
| PlayStation 2 | All | 0.70-0.715 | `dvd` 288x406 = 0.709 | Unchanged |
| PlayStation | All | 1.0-1.012 | `jewelcase` 260x260 = 1.0 | Unchanged |
| Dreamcast | All | 1.0 | `dreamcast` 250x248 = 1.008 | Unchanged |

Tests cover `boxjp` 0.72 and `boxsq`/`tgcd` 1.0 within 1%, Japan/USA/untagged region picks, N64/Saturn library auto-shells, Studio choices and platform filters, `Outline::parse` round trips, all mould PNG sizes, every shelf item staying on-screen, and direct `ARTS`/`ALL` length plus index/pointer consistency. Regeneration commands from the repo root are `python3 tools/home-art/box.py` and `python3 tools/home-art/tgcd.py` (Pillow required). No title-strip code, PSP/FDS/PSX/PS2/Dreamcast shape, or late-label publishing path changed. Visual results on Android/device densities remain unverified.
