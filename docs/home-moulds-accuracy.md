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
