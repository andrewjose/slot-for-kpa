# Where shelf art comes from: boxes, cartridge labels, discs

Andrew's rule (2026-12-08): "If you have access to cartridge label art or disc
art, use that. Otherwise use the box."

## 1. Plain language

Every game on the shelf wears a picture. For the systems drawn as cartridges
(Nintendo 64, Neo Geo, Famicom Disk System) slot. now looks first for a photo of
the real cartridge's label and puts that on the cart; if no such photo exists
for a game, it uses the box cover exactly as before. For the systems drawn as
cases (PlayStation, PS2, Saturn, Dreamcast, PSP) nothing changes yet: they keep
their box covers. Slot. can already find the printed disc face for the four disc
systems, but it is switched off until the shelf can show a round disc instead
of a case.

What you will notice, once the new art list is published and the app is
updated: N64 / Neo Geo / Disk System games that LaunchBox has a cart photo for
show the cart's label instead of a box. Games already labelled keep their label
(use Cart Studio to change one). Games that found no art before are tried once
more.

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
the label is cart or disc art rather than a box; no file means a box. Nothing
reads it yet (Rust `borrowed_label` reads `.title` the same way).

`DiscLabels` state: the cart-shelf misses recorded before this change are
dropped once (key `_cart_art_v1` in `disc-labels-v3.json`).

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

Disc art for case systems: `CartArt.DISC_ON_SHELF = false`. Set it true to
make PSX / PS2 / Saturn / Dreamcast look up "Disc" art first (the same path,
`.kind` = `disc`); do that only together with a disc-shaped shelf item
(needs: a round mould in `crates/slot-ui` and `tools/home-art`; art fitted to
a circle with the hub hole punched out and the label ring kept; a platform
setting choosing disc or case per game from `.kind`; the case + box as the
fallback when a game has no disc art; Cart Studio's Real Label and Picture
choices kept working for both).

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
