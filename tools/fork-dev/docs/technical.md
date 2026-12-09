# slot. fork: technical reference

This document covers the internals of the work in test runs 9–12 and, in the
3.0.12 section, slot AJ 3.0.12. Paths are
relative to the repository root. Kotlin files live in
`android/app/src/main/java/fyi/slot/konkr/`.

## 3.0.13
Box mould: `tools/home-art/box.py`, 312x262, well 12,12,288,238, `HomeMould::Box` (`Outline::Box`, "box"). `default_for`: Fds, N64 -> Box, Ps2 -> Dvd. `disc_shell` is None for Ps2 (`is_box_art_platform`). `CartArt`: CART_SHELVES {NEOGEO}, DISC_SYSTEMS {PSX, SATURN, DREAMCAST}, BOX_ART_SYSTEMS {N64, FDS, PS2}, WINDOWS NEOGEO only. Stale state: `_box_art_v1` key in the disc-label state, `slot_ui::stale_media_label`, and `cart_disk_cache` `hd4` -> `hd5`. A label picked in Cart Studio already drops the `.kind` sidecar (`save_picked_label`), so it is never taken for a stale scan. Neo Geo, PSX, Saturn, Dreamcast: unchanged. Not verified on device.

## 3.0.12 (newest round)

Everything here is in slot AJ 3.0.12 (branch `feature/neogeo-geolith`). The
numbered sections below it are the earlier test runs 9 to 12. Longer per-topic
write-ups live in `docs/band-colour-and-n64-cart.md`, `docs/art-sources.md`,
`docs/home-moulds-accuracy.md`, `docs/previous-versions.md` and the review in
`docs/review-3012.md`.

### 3.0.12-a. Band Colour Custom (hex keypad)
- `crates/slot-android/src/settings.rs`: `BandColour::Custom` appended (`ALL`
  is 11 long; `step` wraps Black, Custom, Default; `rgb()` is None for
  Custom). `Settings.band_hex: Option<[u8;3]>`, `#[serde(default,
  skip_serializing_if = "Option::is_none")]`. `Settings::band_rgb()` is the
  single resolver (`Custom` gives `band_hex`, else `band_colour.rgb()`), used
  by the startup upload and `apply_band_colour`.
  `parse_hex_colour(&str) -> Result<[u8;3], &'static str>` trims, accepts an
  optional `#`, then 3 or 6 ASCII hex digits (shorthand digit d becomes
  d*17). `format_hex_colour` writes `#RRGGBB` in upper case.
- Value faces: `SETTING_VALUE_NAMES` has 180 entries; `BAND_CUSTOM_VALUE =
  179` ("CUSTOM") so the Neo Geo values (172..178) did not move. When Custom
  is picked and a hex exists, `value_face(108)` shows `Engine.band_hex_face`
  (`#RRGGBB`, refreshed by `refresh_band_hex_face`).
- Flow: `cycle_general_row` arm 156. A on Custom calls `open_hex_entry(row,
  previous)`; stepping onto Custom with `band_hex == None` opens the page,
  otherwise applies at once. The page is `ShelfOverlay::HexEntry`
  (menu_cursor kind 32) with state in `Engine.hex_entry:
  Option<HexEntry>`. `runtime/hex_entry.rs` holds `HexEntry` (digits, key,
  error, return row, previous colour), `key()` (19/20/21/22 move over a
  6-column grid of `0-9 A-F DEL OK`; 96 A press; 99 or 67 delete; 97/108
  cancel; 66/160 confirm; 7..16 digits; 29..34 A-F), the faces
  (`prepare_hex_entry`, next to `prepare_cart_studio`) and the drawing. OK
  on a valid entry sets `band_hex` and `band_colour = Custom`, refreshes the
  face, runs `apply_band_colour`, persists and returns to `GeneralSettings {
  row }`. Cancel restores `previous` and calls `apply_band_colour()` when it
  differs (fixed after review: it used to set Default without redrawing).
  `keyboard_repeats` in `cart_studio.rs` also answers for HexEntry.
- Tests: `settings::tests` (`hex_colours_parse_in_every_accepted_spelling`,
  `bad_hex_colours_are_refused_with_a_message`,
  `custom_band_colour_round_trips_and_default_files_are_unchanged`,
  `band_colour_steps_round_and_old_settings_load_with_the_default`),
  `runtime::hex_entry::tests`, `band_colour_row_is_in_interface_and_names_every_colour`,
  `slot_ui::band_tint::tests::any_custom_colour_tints_and_the_extremes_stay_sane`.
- Old builds (3.0.2 to 3.0.11) read settings with `lenient_from_slice`:
  `"custom"` drops only that field (back to Default), an unknown `band_hex` is
  ignored.

### 3.0.12-b. Cartridge and disc art (LaunchBox) with box fallback
- Index: `tools/launchbox-index/build.py`. The `MEDIA` table gives the media
  type order per system: "Cart - Front" (N64, Neo Geo AES and MVS, Disk
  System, which falls back to "Disc") or "Disc" (PSP, PSX, PS2, TG-CD, Saturn,
  Dreamcast). Row format: `name \t alt|alt \t R=file;R=file \t R=file;R=file`
  (column 4 is the new media column; a game with media art but no box has an
  empty column 3, which older apps skip). Image URL
  `https://images.launchbox-app.com/<FileName>`. Test:
  `python3 -I -m unittest discover -s tools/launchbox-index`.
  `.github/workflows/launchbox-index.yml` republishes `out/*.tsv` to the
  `art-index` release with `--clobber` on a push touching
  `tools/launchbox-index/**`; its address check reads the first non-empty
  column 3 (PSP) or column 4 (N64) value.
- `LaunchBoxArt.kt`: `Entry.media`, `Kind { BOX, MEDIA }`, `pick()` (pure),
  `choose()` (logs), `pickRegion`, `fetch()`; only games with art of the
  asked kind compete in ranking. A cached 3-column list (fresh for 7 days) is
  refetched once.
- `DiscLabels.kt`: `fill` order is MEDIA, libretro `Named_Boxarts`
  (`ArtCatalogs`), LaunchBox BOX. `recheckCartMisses(state, all, mediaSeen)`
  drops the recorded misses once, key `CART_ART_KEY = "_cart_art_v2"` in
  `disc-labels-v3.json`, and only when `mediaSeen` (a list with at least one
  media entry was parsed); it returns false otherwise and keeps the key unset.
- `CartArt.kt`: `keep(platform, w, h, alpha)` finds the opaque outline of a
  render with transparent corners (`isCutOut`), then crops to
  `WINDOWS[platform]` (fractions of the outline; estimates). An opaque
  picture is a flat scan and kept whole; discs (`DISC_SYSTEMS`) are only
  trimmed to the outline. `labelPng`, `markKind(label, kind)`, `wantsMedia`
  (`CART_SHELVES`, or `DISC_ON_SHELF && DISC_SYSTEMS`). `DISC_ON_SHELF = true`.
  The result goes through the 720 px shrink and `art::fit_label_rgba`
  (squeeze up to 1.45x one way, then crop).
- Sidecar: `<label>.kind` holds `cart` or `disc`; no file means a box.
  `home::label_is_disc` reads it. `commit_cart`
  (`runtime/cart_studio.rs`) removes `Labels/<key>.kind` when a label is saved
  (NotFound ignored).
- Neo Geo sets: `NeoGeoSets.setIn(sets, filename)` strips the final extension
  and a trailing `.neo`, so `mslug3.zip`, `mslug3.neo.zip` and
  `Title (set).zip` resolve like `.neo` files (`RomSource.useRom` already
  reads the `.neo` out of a zip).
- ScreenScraper is not extended (`HomeCartLabels` is NES/SNES/Mega Drive
  only; a `.neo` or 64 MB N64 checksum would not match its database).
- Dead end: libretro-thumbnails has only `Named_Boxarts`, `Named_Snaps` and
  `Named_Titles`, so no cart or disc folder exists there.

### 3.0.12-c. Redrawn moulds, TG-CD case, round disc
- Generators: `tools/home-art/{neogeo,n64,dvdcase,tgcd,disc}.py` with shared
  `shape.py` (mask at 6x, shrink, rim, inner line). Outputs in `assets/home/`
  (`<mould>_neutral.png`, `_board.png`, `_board_battery.png`, `_shell.svg`,
  `_chip.svg`). All moulds are 312 logical px wide; PNGs are at 3x.

| Mould | Size | Label well (x,y,w,h) |
|---|---|---|
| neogeo | 312x224 | 84,18,164,86 |
| n64 | 312x236 | 75,28,163,189 |
| dvd | 312x439 | 14,16,288,406 |
| tgcd | 312x248 | 54,8,250,232 |
| disc | 312x312 | 6,6,300,300 |

- Rust: `HomeMould::{N64, TgCd, Disc}` in `crates/slot-ui/src/home_art.rs`;
  `Outline::{TgCd ("tgcd"), Disc ("disc")}` in
  `crates/slot-store/src/cart_shell.rs` (`Outline::NAMES` 22, `HomeMould::ALL`
  and `ARTS` 19). Older builds drop unknown outline names rather than crash.
  `DVD_GROW` is 1.2*276/439; `NEOGEO_GROW` is gone.
- Disc: `DISC_HUB_HOLE = 19.25 / 150` in `home_art.rs` (keep equal to
  `disc.py` `HOLE / 150`); `cart::disc_face_mask(w, h)` (crates/slot-ui/src/cart.rs)
  cuts the scan to the circle and hub hole with a 1 px antialiased edge, idempotent;
  `DISC_GROW = 1.2 * 276 / 312`; `shell_face` skips the label-well exemption
  for the disc and `shade_label_well` is skipped. Selection in `home.rs`:
  `label_is_disc`, `disc_art_shell`, `refresh_disc_shell`, applied when the
  shelves are built and in `reload_cart_label`, which also refreshes the
  shelf's cached body (`Shelf::shells`) so side carts do not draw the old
  mould's shadow. A shape saved in Cart Studio wins; "Disc" is a Shape choice
  on the six disc platforms (PSX, TGCD, PSP, PS2, Saturn, Dreamcast), but since
  3.0.15 no system looks up disc art: `is_box_art_platform` covers FDS, N64, PS2,
  PSX, Saturn and Dreamcast (so `disc_shell` is None for them and a `.kind` =
  disc label is stale, `stale_media_label`); `CartArt.BOX_ART_SYSTEMS` matches,
  `DISC_SYSTEMS`/`DISC_ON_SHELF` are removed and the disc-label state key is
  `_box_art_v3`. Only a Cart Studio Disc shape draws the disc for them.
- Cart face disk cache: `crates/slot-android/src/cart_disk_cache.rs` key
  `KONKR-cart-r102-v8-hd4:{cart:?}` plus theme and ROM/label length and
  mtime. It was `hd3`; the redraw changed sizes without changing the `Cart`
  Debug text, so old faces would have been stretched (review P0-3).
- A TG-CD game with a stored `jewelcase <hex> <finish>` shell keeps the
  PlayStation jewel case (explicit pick respected).
- Tests: `home::tests` (the mould, `.kind` and mixed-shelf cases),
  `every_mould_decodes_at_its_size`, `every_home_cart_stands_inside_the_screen`,
  `cart::disc_tests`, `CartArtTest`, `DiscLabelsStateTest`. Preview:
  `HOME_PREVIEW_DISC=disc.png HOME_PREVIEW_COVER=box.png cargo run -p slot-ui
  --example home_preview -- OUT`.

### 3.0.12-d. Previous Versions
- Versioning: `android/app/build.gradle.kts` sets `versionCode = 3000000 +
  run * 1000` in CI (3000000 without a run). Each release leaves 999 codes
  for rollbacks. Earlier builds used `3000000 + run`; the new scheme is above
  all of them.
- CI: `tools/fork-dev/rollback/build_rollbacks.py` (`select_releases`,
  `assign_codes`, `stamped_name`, `MIN_STAMPABLE = (3, 0, 12)`),
  `restamp_apk.py`, `run-ci.sh`, `test_rollback.py`. The `rollbacks` job of
  `.github/workflows/test-apk.yml` runs after a published release;
  `.github/workflows/rollback-apk.yml` is `workflow_dispatch` (with force), and
  only appears in the Actions list when the file is on the default branch,
  which it is not. Output is the prerelease `rollbacks` (not latest) with the
  APKs and `rollbacks.json`.
- Codes: `base = max(latest release code, highest code of the previous index)
  + 1`; with N previous releases the re-stamped latest gets `base + N` and
  previous release k (1 = newest) gets `base + N - k`. Names look like
  `3.0.12 (rollback from 3.0.14)`; APK names `slot-aj-<ver>-rb<code>.apk`.
- Re-stamp: binary manifest `versionCode` is overwritten in place;
  `versionName` is appended to the string pool and the attribute repointed
  (UTF-8 and UTF-16 pools, chunk sizes rewritten, 4-byte padding). Then
  `zipalign -f -P 16 4` and `apksigner sign` with the committed test
  keystore (`.github/test-signing/debug.keystore`, v2 and v3, no v1). Checks:
  release APK SHA-256 against `SHA256SUMS.txt`, no `assets/bios` or
  `assets/personal` in the source, the new signer equals the original's,
  `aapt dump badging` package/code/name.
- Index schema 1 (`rollbacks.json`): `entries[]` with `versionName`,
  `originalTag`, `stampedName`, `versionCode`, `latest`, `apk`, `sha256`,
  `size`, `date`, `note`. `PreviousVersions.parseIndex` accepts an entry only
  when the tag is a fork tag equal to `v<versionName>`, the APK name matches
  exactly, the hash is 64 hex, the size is 1 KiB to 150 MiB and the code fits
  an int; at most 12 entries, body at most 64 KiB. The download URL is built in
  the app (`releases/download/rollbacks/<apk>`).
- App: `PreviousVersions.kt` (pure helpers: `parseIndex`, `stampOf`,
  `updateChoice`, `isPersonalBuild`), `SlotUpdater.kt` (`previousVersions`,
  `indexEntries(refresh)` with a 7-day cache in prefs `pv-index`/`pv-at`,
  `downloadRollback`, `fetchVerified` which checks SHA-256, package, signers
  and that the code is higher than installed and equals the index's),
  `SettingsBackup.run` (copies `slot-konkr-settings.json` and
  `slot-konkr-controls.json` to `files/backups/<yyyyMMdd-HHmmss>-<name>`, keeps
  20, and to the save folder's `backups/`; a failed private copy aborts),
  dialogs in `MainActivity` (`showPreviousVersions`, `SlotModalDialog`, UI_ACTION
  54). Settings, Interface row "Previous Versions" (MENU_TEXT 164).
- Ratchet and updates: the list shows only codes above the installed one.
  `updateChoice(entries, version, installedCode)` swaps a release for its
  re-stamp when that has the higher code; on a miss the index is refetched
  once; if the index is older than the release the release's own APK is used;
  with no index the check reports failed.
- Personal builds: `SlotUpdater.isPersonalBuild()` (assets `bios/*` or
  `personal/*`, like `BiosLibrary.hasBundled`) skips the background check
  (`if (!manual && isPersonalBuild()) return`) and warns before installing the
  public APK.
- Dead ends: rebuilding old tags (about 40 minutes and a NDK build each,
  toolchain drift); offering pre-3.0.12 releases (their `SlotUpdatePolicy.parse`
  returns null on the stamped name, so they never update again).
- Tests: `PreviousVersionsTest.kt`, `SlotUpdatePolicyTest.kt`,
  `tools/fork-dev/rollback/test_rollback.py` (7), the runtime row test.

### 3.0.12-e. Review and known issues
- `docs/review-3012.md` (Opus, read-only, `981a6ff..7d97a89`): P0-1 versionName,
  P0-2 rollbacks to pre-3.0.12 apps, P0-3 cache key; P1-1 stale 3-column
  recheck, P1-2 `.kind` on save, P1-3 latest re-stamp code, P1-4 stale index;
  fixed in `6746584`, `5f5d390`, `0987da0`, `8473b46`, `1605650`, `32d4ba9`.
- Still open: `run-ci.sh` `yes | sdkmanager` under `pipefail` exits 141 when
  build-tools are missing on the runner; `previousVersions` shares the
  `running` flag with check and download (shows "could not be loaded" while a
  check runs); a rollback APK deleted by a newer run fails with "Couldn't
  download or verify" until the list is refreshed; `make-personal-apk.sh` has
  no restamp step, so after a rollback a personal build of the current release
  cannot be installed over it; the launchbox-index "weekly" schedule never runs
  because `main` lacks the workflow (it refreshes on pushes only).
- Known pre-existing test failures: `toast::tests::every_toast_is_set_at_full_size`
  (slot-ui), slot-store `platform.rs:39` (psx `.cue`), 13 GL-environment tests
  without `--features runtime-tests`.

### 3.0.12-f. Not verified on device yet
- Keypad page drawing, other densities, touch; tint of arbitrary colours on a
  real GPU.
- `CartArt.WINDOWS` crops on real LaunchBox renders; whether the hub hole is
  already transparent in real disc scans; the art-index counts per system.
- All Kotlin was checked by static read and CI compile, not exercised on a
  device (LaunchBoxArt, DiscLabels end to end).
- The new moulds and the disc at 2x/3x density; Neo Geo `.zip` titles.
- A re-stamped APK accepted by Android's installer; the dialogs; the update
  offer after a rollback; `rollbacks` job against real GitHub.
- Older builds (3.0.7 to 3.0.9) reading a 3.0.10+ controls file after going
  back.

## 0. Build, test and release mechanics
- **CI.** `.github/workflows/test-apk.yml` on `build/test-apk-v2.2.2`. Every
  push builds the debug variant (`applicationIdSuffix ".diag"`, package
  `fyi.slot.konkr.diag`). It is signed with `.github/test-signing/debug.keystore`
  (store password `android`, alias `androiddebugkey`, cert SHA-256
  `d14befdc8b72…bd2c`). The build is published as the prerelease
  `test-v2.2.2-mac-lab-357-run<N>`.
- **Downloading builds.** Asset downloads need
  `gh api -H "Accept: application/octet-stream" repos/andrewjose/slot-for-kpa/releases/assets/<id>`.
  The Azure artifact links and GraphQL are blocked from the cloud workspace.
- **Personal APK.** Built with `tooling/personal-apk/`:
  1. `add_bios.py` copies every entry into a new zip, which drops the v2
     signing block because it isn't a zip entry. It then adds
     `assets/bios/<lowercase name>`, deflated.
  2. `repro-apk zipalign -P 16 4` aligns entries: 4 bytes in general, and
     16 KiB pages for `.so` files.
  3. `v2sign.py` signs it with APK Signature Scheme v2. It computes 1 MiB
     chunk SHA-256 digests over [entries | central directory | EOCD, with the
     CD offset pointing at the signing block], builds the signed-data
     structure (digests, certificate chain, no additional attributes), and
     signs it with RSA PKCS#1 v1.5 / SHA-256 (algorithm id 0x0103). The block
     is inserted before the central directory and the EOCD offset is patched.
     No v1 signature is needed because minSdk ≥ 24.
  4. `apksigtool verify` checks the result.
- **BIOS seeding.** `BiosLibrary.seedBundled(context)` runs on the gameLoader
  thread at startup. It copies each `assets/bios/*` file to the BIOS folder
  only when the destination is missing, so files the user placed are never
  overwritten.
- **Runtime tests.** `crates/slot-android/src/runtime*` is `cfg`'d to Android
  unless `--features runtime-tests` is set, and that feature links `libEGL`.
  Run: `RUSTFLAGS="-L <dir>" cargo +stable test -p slot-android --features runtime-tests --lib`.
  Result: 438 passed on the final code. Two pre-existing test files needed
  updating:
  - `game_runahead_tests.rs` was given the new `disc_memory` field.
  - `ui_feedback_tests.rs` expected the old PSX/TG Screen page rows, before
    rows 90/72/75 were added.

## 1. Watomsk overlays (`pr/tgcd`)
- **Export.** `tools/watomsk-overlays/export.py` maps Watomsk's source
  folders to `VARIANTS`. PSX uses `PSX`; the TurboGrafx and PC Engine variants
  come from `Turbografx16`. A missing folder is skipped rather than treated as
  fatal. The output is `assets/watomsk/{psx,turbografx,pcengine}-{3x2,16x9}.png`.
- **Catalogue.** `slot-ui/src/watomsk.rs` gains `Design::Psx`, `Turbografx`
  and `PcEngine`. Each has the opaque-window rectangle that `video_mode.rs`
  fits the picture into.
- **Settings.** New `Bezel` variants, plus `Bezel::PSX` and `Bezel::TGCD`
  lists. They are stored in `bezel_psx` (settings key 72) and `bezel_tgcd`
  (key 75). Value-name strings are 116–118. Scoped per-game keys are
  registered in `emulation.rs`.
- **Layout.** In `video_mode.rs`, PSX and TGCD take the NES path: the
  picture is fitted into the frame's window. The overlay preview test
  includes their panels.
- **Licence.** `licenses/watomsk-overlays.txt`.

## 2. Label guessing (`pr/smart-labels`)
**Pipeline.** `AutoCartLabels.guessScan` and `HomeCartLabels.guessLabel`. The
second also works with no ScreenScraper credentials.
1. **Clues.**
   - The filename.
   - Header titles from `CartGuess.headerTitle`: GB/GBC `0x134..0x143`, GBA
     `0xA0..0xAC`. The 4-character GBA code comes from `0xAC..0xAF`
     (`gameCode`); hacks almost never change it.
   - For PS1 discs, a serial from `DiscId.serialFromFd`. This is JNI into
     `disc_serial.rs::serial(file, ext)`:
     - A CHD goes through the `chd` crate (0.4, `default-features = false`,
       `features = ["std"]`; frames are 2448 bytes, 2352 of sector plus 96 of
       subcode). ISO9660 is walked to the root `SYSTEM.CNF` and
       `BOOT = cdrom:\SLUS_001.13;1` is normalised to `SLUS-00113`.
     - A PBP has `DISC_ID` read from its PARAM.SFO.
     - Otherwise the serial is taken from a code in the filename.
2. **Known titles.** `ArtCatalogs` caches libretro-database clrmamepro DATs
   (`metadat/no-intro/*`, `metadat/redump/Sony - PlayStation.dat`) and the
   libretro-thumbnails `Named_Boxarts` name lists. The lists come from the
   GitHub git-trees API; symlink entries are resolved through their target
   text. Everything refreshes after 7 days. `parseDat` keeps
   `name`, the first ROM's `crc` and `serial`.
3. **Scoring.** `ArtGuess.rank`.
   - `titleKey` normalises names: lowercase, accents folded, tags and
     version marks dropped.
   - `titleScore` takes the best of four scores:
     - 1.0 for an exact match.
     - Prefix: the official words start the file's words, minus hack words
       (`0.8 + 0.15·|official|/|file|`).
     - Shorter: the file's words start the official title
       (`0.7 + 0.25·|file|/|official|`).
     - Word cover: `0.62·cover + 0.28·own-word hit rate`.
     - `0.85 ×` string similarity.
   - Header titles are weighted ×0.95, and the filename leads.
   - A serial or GBA-code hit (`serialScore`) raises the score to at least
     0.5, then adds 0.6 for an exact code or 0.25 for a GBA code that differs
     only in its region letter.
   - Candidates below `FLOOR = 0.42` are dropped. The rest get a `preference`
     bonus for region and disc number.
   - The best names are tried against the fork's own art set by that game's
     CRC, then slot.'s set (GB family); for discs, libretro-thumbnails
     Named_Boxarts.
4. **Art name.** `thumbnailName` applies libretro's file-name rules
   (`&*/:\`<>?\\|"` → `_`). `DiscLabels` turns the Named_Boxarts image into the
   disc "cover" label (`studioCover`) and records the publisher through
   `studio()`.
5. **Display.** The art comes from the matched name. The cart title stays the
   user's filename.

**Undo.** Cart Studio, slot.'s existing per-cart editor. The label can be
switched off, or replaced with *Search game…*, which lists the system's
official names (carts) or box art names (discs) to pick from.
`DiscLabels.studioCover` serves the chosen cover as the Real Label.
ScreenScraper credentials are optional: without them (any fork build), NES,
SNES and MD carts still get labels from the fork's own set and from
guesses.

**Tests.** `ArtGuessTest` covers about 65 cases from Andrew's library,
including Japanese-to-English base titles, `[T-En]` and Rev tags, and multi-disc
sets.

## 3. Multi-disc PS1 (`pr/multi-disc`)
- **Grouping.** `DiscGroups`.
  - `discNumber` recognises `(Disc N)`, `[Disk N]`, `(CD N)` and `(Disc N of M)`.
  - `gameName` removes the disc tag, replacing it with a single space, then
    tidies whitespace. This fixed the "Xenogears[Retranslated]" bug.
  - `parseM3u` resolves relative entries.
  - In `RomLibrary`, a pre-pass groups sibling files by
    `(folder, gameName, extension class)`. It emits one entry with JSON
    `discs: [uri…]` and `disc_names`, and hides discs that an `.m3u` already
    names.
  - `m3u` is in `DISC_EXT` and `TGCD_EXT`.
- **Launch.**
  - `DiscSource.linkSet` opens each disc (CHD or PBP only) as a
    `ParcelFileDescriptor` and writes an `.m3u` into `cacheDir/discs/` whose
    lines are `/proc/self/fd/<n>` paths. The core opens images by path, and
    the extension tells PCSX ReARMed CHD from PBP. The descriptors stay open
    until the next game is linked, so a Run-Ahead copy can reopen them.
  - The scanned file name is `"$title.m3u"`, so saves and states use the set
    name.
- **Libretro side** (`slot-retro`).
  - The host implements `RETRO_ENVIRONMENT_SET_DISK_CONTROL_INTERFACE` (13)
    and `GET_DISK_CONTROL_INTERFACE_VERSION` (57, returns 1), and stores the
    `SET_DISK_CONTROL_EXT_INTERFACE` (58) callbacks.
  - Before `retro_load_game`, `set_initial_disc(index, path)` calls
    `set_initial_image`, so the game resumes on the disc it was last on.
  - `set_disc` ejects the tray, sets the index (re-closing the tray if that
    fails), then holds the tray open for 30 `retro_run` frames
    (`disc_tray`). PCSX ReARMed needs to see the lid open.
- **Runtime.**
  - `game.rs` holds `disc_memory` (the last index, saved alongside the game's
    state) and `next_disc()`.
  - The pause Settings row *Change Disc* (string 137) is listed only for
    multi-disc games. It calls `change_disc()`, which moves to the next disc
    and wraps around to the first.
  - The run-ahead secondary instance copies the change through
    `remembered_disc`, so the two cores never disagree on the inserted disc.
- **Saves.** One memory card, named after the set. `adoptDiscSave(save, discNames)`
  runs when the set's `.srm` doesn't exist. It copies the most recently
  modified non-empty per-disc `.srm` without overwriting anything. Nothing is
  deleted.
- **Tests.** `DiscGroupsTest`: tags, m3u parsing, groups across mixed
  folders, and the adopt order.

## 4. CRT on 480-line PS1 modes (`pr/crt-interlace`)
`GAME_FRAG` now has a global `vec2 crt_src;`. `main()` sets
`crt_src = u_src.y > 300.0 ? vec2(u_src.x, u_src.y*0.5) : u_src;`, and every
CRT mode that derives scanline phase or pitch from the source size reads
`crt_src` instead of `u_src`: zfast, crt-pi, aperture, fakelottes, hyllian,
GDV and easymode. Texture sampling still uses the real `u_src`, so the
480-line image detail is kept and only the beam spacing follows the 240-line
field rate. crt-geom is unchanged because it already has its own interlace
detection. All 26 `u_mode` values compile under GLSL ES 1.00 on Mesa.
`render.py` shows the 240-line and 480-line columns matching.

## 5. Black Frame Insertion (`pr/bfi`, stacked on multi-disc)
- **Settings** (`settings.rs`).
  - `bfi_systems: u16` holds one bit per `Platform`, all off by default.
  - `bfi_boost` takes `BFI_BOOSTS` = 100..200 in steps of 10 (%).
  - `bfi_dark` takes `BFI_DARKS` = 0..50 in steps of 10 (%).
  - `bfi_frames`: 0 = auto, otherwise 1–3.
  - Keys: 80 = on/off for the running system, 81 = boost, 82 = dark,
    83 = frames.
  - `bfi_plan(n) -> (lit_gain, dark_gain, dark_frames)`. Auto means n−1 dark
    frames; a fixed count is clamped to n−1.
- **Display.**
  - In `MainActivity`, `fastestDisplayMode()` picks the highest-refresh
    `Display.Mode` at the current resolution.
  - `updateRefreshPreference()` polls `nativeHighRefreshWanted()` (true when
    a game is playing with BFI on) and sets `preferredDisplayModeId` to that
    mode, or back to 0.
  - `publishDisplayRefresh` reports both the current refresh
    (`DISPLAY_REFRESH_MILLIHZ`) and the maximum (`nativeSetMaxRefresh` →
    `MAX_REFRESH_MILLIHZ`).
- **Clocking.**
  - `bfi_refreshes(display_hz, fps)` returns `n = round(hz/fps)` when n is
    between 2 and 8 and `ra_sync::display_can_clock_core(hz/n, fps)`
    accepts it.
  - In the clocked loop, `self.bfi_phase` counts refreshes. The number of
    core frames to run is the number of n-boundaries crossed. The last frame
    is re-presented on the in-between refreshes.
  - `self.bfi_gain` is `boost` while `phase % n < n − darks` and `dark` after
    that, so each game frame is lit first and then dark.
  - The phase resets only when BFI turns off. It used to reset whenever the
    gain was 1.0, which broke BFI at 100% boost.
- **Rendering.** `pipeline.rs` gains `gain` and `set_gain`, and the shader
  uniform becomes `u_bright = screen_brightness(power) * gain`. Dark frames
  therefore still go through the selected shader; they are not a glClear.
  `fbo.rs` gains `set_picture_gain` for the FBO path. Gain above 1.0 clips,
  which is the boost's intended trade-off.
- **Menu.**
  - The `PauseBfiSettings` overlay (id 42) has rows
    `BFI_ROWS = [138,140,141,142]` (strings), `BFI_KEYS = [80,81,82,83]` and
    heading 139.
  - The entry row 138 is listed in every `pause_settings_rows` variant, but
    `bfi_offered()` hides it unless `MAX_REFRESH_MILLIHZ / fps ≥ 2`.
- **Test.** `black_frame_insertion_needs_twice_the_games_rate`:
  - 60 Hz gives None.
  - 120 Hz with 60 fps gives 2.
  - 240 Hz gives 4.
  - 120 Hz with 50 fps gives None.

## 6. Known gaps and risks
- Nothing in runs 9–12 has been checked on a device: the v2-signed install
  over run 11, the refresh switch, PCSX ReARMed's swap timing, or how the
  `/proc/self/fd` m3u behaves on Android 13/14.
- BFI depends on the panel's mode list. If a device reports 120 Hz but won't
  switch to it while running full-screen GL, BFI stays hidden.
- Label guessing can pick the wrong game in a series (numbered sequels). That
  is why Clear and Search exist.
- `gexpress.pce` is not bundled because slot. requires 256 KiB System Cards.

- 3.0.13 Neo Geo: well (84,1,145,97) on 312x226, `CartArt.WINDOWS["NEOGEO"]` = (84/312, 1/226, 145/312, 97/226); `SlotArtSet.platforms += NEOGEO`, `entries()` falls back to the lower-case key, `NeoGeoArt.keyIn/pick/dropOldLabels`; art-set index unreachable from the VM (format from upstream's code), `DiscLabels.fill` not compiled off-device.

## 3.0.14
`tools/home-art/box.py` builds `box` (312x230, well 12,12,288,206 = 1.398, sticker 81,98, title 91,38) and `boxfds` (312x319, well 12,12,288,295 = 0.976, sticker 81,160, title 91,60). `HomeMould::BoxFds`/`Outline::BoxFds` ("boxfds", platform Fds), `HomeSystem::BoxFds`; arrays ALL 21, ARTS 21, Outline::NAMES 24. `default_for`: N64 -> Box, Fds -> BoxFds, Psx -> JewelCase. `is_box_art_platform` adds Psx (so `disc_shell(Psx)` is None and a `.kind` disc/cart sidecar is stale); `CartArt.BOX_ART_SYSTEMS` {N64, FDS, PS2, PSX}, `DISC_SYSTEMS` {SATURN, DREAMCAST}; `_box_art_v2`. Measured libretro Named_Boxarts w/h: N64 1.369/1.434, FDS 0.887-1.034 (median 0.978), PSX 1.000, PS2 0.70-0.707, Saturn USA 0.593-0.602, Dreamcast 0.988-1.039, PSP 0.58, TG-CD 0.83-1.0 (n=4, well 1.078 left). Unverified on device.
