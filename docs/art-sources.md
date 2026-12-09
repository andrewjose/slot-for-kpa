# Where shelf art comes from: boxes, cartridge labels, discs

Andrew's rule (2026-12-08): "If you have access to cartridge label art or disc
art, use that. Otherwise use the box."

## 1. Plain language

Every game on the shelf wears a picture. For the systems drawn as cartridges
(Nintendo 64, Neo Geo, Famicom Disk System) slot. now looks first for a photo of
the real cartridge's label and puts that on the cart; if no such photo exists
for a game, it uses the box cover exactly as before. For the systems drawn as
cases, it now does the same for PlayStation, PS2, Saturn and Dreamcast: a game
that has a printed disc picture shows as a round disc on the shelf, with that
picture on it, and a game with no disc picture keeps its case and box cover
exactly as before, so one shelf can mix both. PSP and TurboGrafx-CD games keep
their cases and boxes. In Cart Studio the Shape row has a new "Disc" choice for
any disc system's game (and the case shapes for a game that shows as a disc);
Automatic means the disc where there is disc art.

What you will notice, once the new art list is published and the app is
updated: N64 / Neo Geo / Disk System games that LaunchBox has a cart photo for
show the cart's label instead of a box. Games already labelled keep their label
(use Cart Studio to change one; Library > Redo All Labels looks again). Games
that found no art before are tried once more. A PlayStation, PS2, Saturn or
Dreamcast game that already has a box label keeps its case until its label is
redone and LaunchBox turns out to have its disc.

Neo Geo `.zip` files: a zip that holds a `.neo` file (for example `mslug3.zip`)
is recognised by its name like the `.neo` itself. A raw MAME set (the zip of
`.c1` / `.p1` chips) is not something Geolith can play, so it never reaches the
shelf.

## 2. Engineer level

Sources, in the order the shelf asks for a cartridge-shelf game
(`DiscLabels.fill`):

1. LaunchBox cart art ("Cart - Front") from the `art-index` list for the
   system (`LaunchBoxArt.fetch(..., Kind.MEDIA)`).
2. libretro-thumbnails box (`Named_Boxarts`), by name (`ArtCatalogs`).
3. LaunchBox box ("Box - Front"), as before.

Any failure of step 1 (list not published yet, offline, no cart art) falls
through to step 2 unchanged. libretro-thumbnails has only `Named_Boxarts`,
`Named_Snaps` and `Named_Titles` per system: no cartridge-label and no
disc-face folder, so it cannot supply either.

The index list (`tools/launchbox-index/build.py`) keeps its three columns and
gains an optional fourth, `Region=FileName;...`, the system's media art. Old
apps read three columns and ignore the rest; a game with media art but no box
has an empty third column (old apps skip that line). Per system the type
is "Cart - Front" (N64, Neo Geo AES and MVS, Disk System; the Disk System falls
back to "Disc") or "Disc" (PSP, PSX, PS2, TG-CD, Saturn, Dreamcast). These are
LaunchBox's exact `GameImage` `Type` strings; both are PNG with a transparent
background.

A "Cart - Front" picture is a render of the whole cartridge, and the shelf
already draws a cartridge around the label well, so `CartArt.keep` cuts out the
label: transparent corners mark a cut-out render, whose opaque outline is
found and a per-system window (`CartArt.WINDOWS`, fractions of the outline)
is taken; an opaque picture is a flat scan and is kept whole; a disc is only
trimmed to its outline. The result goes through the usual 720-px shrink and
is fitted to the well by `art::fit_label_rgba` (squeezes up to 1.45x one way,
then crops evenly). The wells are shaped for boxes (N64 1.369 landscape, Neo
Geo 0.79 portrait, Disk System 0.985); a cart label of another proportion
is squeezed or cropped to that, so the home-art moulds should move to label-shaped
wells if cart art is to show whole.

`<label>.kind` (next to the label PNG, content `cart` or `disc`) records that
the label is cart or disc art rather than a box; no file means a box. Rust
reads it with `home::label_is_disc` (as `borrowed_label` reads `.title`): a disc
system's game whose label file exists and whose kind is `disc` gets the
automatic shell `Outline::Disc`, i.e. `HomeMould::Disc`; every other game keeps
its case. The runtime applies it when the shelves are built (the label path is
attached) and when `nativeReloadCartLabel` brings a new label
(`refresh_disc_shell`: the cart changes shape and its texture is redrawn at the
new size). A shape Cart Studio saved always wins over the automatic disc.

`DiscLabels` state: the cart-shelf and disc-system misses recorded before this
change are dropped once (key `_cart_art_v2` in `disc-labels-v3.json`).

ScreenScraper (`HomeCartLabels`) only serves NES, SNES and Mega Drive: its
platform list, shell/region logic and CRC lookup are specific to them, and a
`.neo` or 64 MB N64 file's checksum would not match its database. It is not
extended. ScreenScraper does list disc and cart scans ("support-texture" flat
scan, "support-2D" front render) for N64, Neo Geo, Disk System and the disc
systems; using it for them needs a per-system id table (from memory N64 14,
Disk System 106, Neo Geo AES 142, PSX 57, PS2 58, Saturn 22, Dreamcast 23:
verify against its systemesListe), a name-based lookup, and the existing
developer credentials (`SCREENSCRAPER_DEV_ID`, `SCREENSCRAPER_DEV_PASSWORD`,
`SCREENSCRAPER_SOFTNAME` build secrets, absent in a fork's build).

Disc art (3.0.15: no longer looked up; `DISC_ON_SHELF` and `DISC_SYSTEMS` are
gone, `wantsMedia` is true only for the `CART_SHELVES`, and Saturn / Dreamcast
joined `BOX_ART_SYSTEMS`, so they show box art in their case; `_box_art_v3`
replaces their old disc labels once). Until 3.0.14 `CartArt.DISC_ON_SHELF = true` made PSX / PS2 /
Saturn / Dreamcast look up "Disc" art first (`.kind` = `disc`). The shelf item is
`HomeMould::Disc` (312 x 312, `tools/home-art/disc.py`); the disc scan is cut to
the circle with the hub hole punched out in Rust (`cart::disc_face_mask`,
applied in `label_art_from_rgba`, the shelf's label loader and `cart_face_with`),
so any square-ish scan fits; the case + box stay the fallback. PSP and TG-CD are
not in `DISC_SYSTEMS`: their art is not looked up, but Studio can still pick the
Disc shape for them. Cart Studio's Real Label and Picture choices work for
both (the saved label keeps `.kind`, so what Studio previewed is what the shelf
shows; pick a case shape to get the case back).

## 3. Deep technical

- Index: `tools/launchbox-index/build.py`, `MEDIA` table = type order per
  system; rows `name \t alt|alt \t R=file;R=file \t R=file;R=file`. Regions are
  LaunchBox's (`North America`, `Japan`, `Europe`, `World`, `Any`...); image
  URL `https://images.launchbox-app.com/<FileName>`. Test:
  `python3 -I -m unittest discover -s tools/launchbox-index` (synthetic
  Metadata.xml in `test_build.py`; CI runs it before building).
- CI (`.github/workflows/launchbox-index.yml`): the address check now reads the
  first non-empty column-3 value for PSP and column-4 value for N64 (the old
  `head -1 | cut -f3` breaks when the first sorted row has an empty box column).
  Republish: merge to `wip/next-release` or `build/test-apk-v2.2.2` (the push
  trigger covers `tools/launchbox-index/**` and the workflow), or run the
  workflow by hand (`workflow_dispatch`) from a branch that has these changes;
  it uploads `out/*.tsv` to the `art-index` release with `--clobber`.
- Kotlin: `LaunchBoxArt.Entry.media`, `Kind { BOX, MEDIA }`, `pick()` (pure) /
  `choose()` (logs), `fetch()`; only games that have art of the asked kind
  compete in ranking. `CartArt` (`keep`, `outline`, `isCutOut`, `labelPng`,
  `markKind`). `DiscLabels.recheckCartMisses`. `CartStudioCatalog.embeddedMatches`
  (the platform check of `identify`; N64 / Neo Geo / Disk System are accepted by
  their own extensions, a stale "GB" entry holding a `.z64` is refused as
  "Unexpected cartridge platform in ZIP"): `RomLibrary` has filed such files
  by `Systems.ownShelf` since 3.0.9, and `STUDIO_PLATFORMS` excludes them, so
  the label pass never calls `identify` for them. The 3.0.8 error came from the
  old "GB" filing, already fixed.
- Neo Geo sets: `NeoGeoSets.setIn` strips the final extension and a trailing
  `.neo`, so `mslug3.zip`, `mslug3.neo.zip` and `Title (set).zip` resolve like
  `.neo` files (`RomSource.useRom` already reads the `.neo` out of a zip and
  `RomLibrary` shelves it under its embedded extension).
- Unverified: the `CartArt.WINDOWS` fractions (estimated from the real carts;
  no LaunchBox image was available offline); the Kotlin unit tests and Android
  code were not compiled with Gradle here (no offline Gradle cache);
  `CartArt.keep` was compiled and exercised with the Kotlin compiler alone.
- Coverage (estimates, not measured; LaunchBox's DB could not be downloaded):
  "Disc" images are among the most uploaded types for PSX, PS2, Saturn and
  Dreamcast (most of the popular library); "Cart - Front" for N64 is common for
  North America / Japan / Europe releases of popular games and thinner for the
  rest; Neo Geo (AES carts, some MVS) and Disk System are patchy. The workflow
  log prints "with cart/disc art" counts per system on the first real run.

### Disc item (2026-12-08)

- Rust: `Outline::Disc` ("disc", slot-store `cart_shell.rs`), `HomeMould::Disc`
  (`home_art.rs`, art `disc_*`), `is_disc_platform`, `disc_shell`,
  `label_is_disc`, `disc_art_shell`, `refresh_disc_shell` (`home.rs`),
  `DISC_GROW` = 1.2 * 276 / 312 (the disc stands as tall as a jewel case on the
  shelf and in the slot), `shell_face` draws a disc without the rectangular
  well exemption (the colour reaches the rim and the clear ring stays clear),
  `shade_label_well` is skipped for a disc.
- `home_mould_of` accepts `Disc` for the six disc platforms (PSX, TGCD, PSP, PS2,
  Saturn, Dreamcast); other systems ignore it.
- Cart Studio: `auto` is the disc when the label is disc art
  (`disc_art_shell`); the Shape list gains "Disc" on the six disc platforms.
- Tests: `home::tests` (`the_disc_mould_...`, `the_label_kind_sidecar_...`,
  `a_shelf_mixes_...`, `a_shape_cart_studio_picked_...`), `cart::disc_tests`,
  `CartArtTest`, `DiscLabelsStateTest`. Preview:
  `HOME_PREVIEW_DISC=disc.png HOME_PREVIEW_COVER=box.png cargo run -p slot-ui
  --example home_preview -- OUT`.
- Not verified: the look on a device; real LaunchBox disc scans (their trimming
  and whether the hub hole is already transparent); `DiscLabels` Kotlin end to
  end (only `CartArt`'s pure parts compiled and ran off-device).


## 3.0.13: box art only for FDS, N64 and PS2
`CartArt.BOX_ART_SYSTEMS` = N64, FDS, PS2: `wantsMedia` is false for them, so `DiscLabels` asks libretro Named_Boxarts (then LaunchBox's box) and never the media column. `CART_SHELVES` is Neo Geo only and `DISC_SYSTEMS` is PSX, Saturn, Dreamcast. The `launchbox-*.tsv` lists keep their fourth column. Once per install (`_box_art_v1` in the miss state) `DiscLabels.dropStaleScans` deletes labels of these systems whose `.kind` sidecar says cart or disc (plus the sidecars and cached cover) and forgets their recorded misses, so the box is fetched without Redo All Labels; the shelf ignores such a scan until then (`slot_ui::stale_media_label`). The `_cart_art_v2` recheck is unchanged (it still serves Neo Geo, PlayStation, Saturn, Dreamcast).


## 3.0.13: Neo Geo asks slot.'s own art set first
Credit: the Neo Geo cart shape and its art set come from [Baggio94's slot. for Android](https://github.com/Baggio94/slot-for-android) (3.2.x), whose cart is drawn from Siham's kit and previews; the `assets/home/neogeo_*` files are copied from there under the same GPL-3.0 as this project.

### Plain language
A Neo Geo game's cart now gets its label from the same art collection the official slot. for Android uses (art.slot-android.app). If that collection has no label for the game, slot. falls back to LaunchBox's cart photo and then to the box cover, as before. Games that already had a Neo Geo label from 3.0.12 are asked again once (a label you picked in Cart Studio stays).

### Engineer level
`NeoGeoArt.fetch` (called first in `DiscLabels.fill` for the Neo Geo) works out the game's set name, looks it up in the art set's `NEOGEO.json` (an index of set name -> [type, region, file] entries; files are named by their SHA-1) through `SlotArtSet`, and uses a `support-texture` label scan, best region first. The key is the file's set (`mslug.neo`, `Title (set).neo`, `mslug3.zip`), else its parent in FinalBurn Neo's dat, else the longest known name it begins with (a clone), else a clone the set has, else (a `.neo` named nothing like a set) the title the library read from its header, matched to the dat. `CartArt.WINDOWS["NEOGEO"]` (used for a LaunchBox cart render) is the new well, x 84/312, y 1/226, w 145/312, h 97/226. Once per install (`_neogeo_art_v1` in the miss state) `NeoGeoArt.dropOldLabels` removes labels 3.0.12 saved by itself (a `.kind` sidecar or a cached cover) and forgets their misses.

### Deep technical
`SlotArtSet.platforms` gains `NEOGEO` (index `NEOGEO.json`); `entries()` tries the key upper-cased then lower-cased because the Neo Geo's are lower-case set names; `neoGeoSet`/`NeoGeoArt.parentSet` port upstream's `neoGeoSet`/`parentSet` (a name minus up to three trailing characters). `pick` ignores `support-2D` renders (no window known), prefers region by the file name ((Japan) only -> jp first; else eu, us, wor, ss, jp...), then any `support-texture`. The label is saved through `SlotArtSet.toPng` and `DiscLabels.shrink`, kind `cart`. Not verified: art.slot-android.app could not be reached from the build machine (egress blocked), so the index format is taken from upstream's code; `DiscLabels.fill` was not compiled (no Gradle here), only the pure parts (`NeoGeoArt`, `CartArt`) ran in the JVM harness.
