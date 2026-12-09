# Neo Geo (Geolith)

Status: in progress on branch `feature/neogeo-geolith`. Items marked (unverified) have not been run on a device or built with the Android NDK yet. Sources: `RESUME.md`, `scripts/build-home-core-android.sh`, the CI workflows and a native Linux compile of the pinned source.

## 1. Plain language

slot. plays Neo Geo games with one emulator, Geolith. You put `.neo` game files in a Neo Geo folder and they show up on their own shelf, like the other systems. Each system keeps its own saves and its own ROM folder.

Neo Geo games need a BIOS file, which is not included and never will be. You supply `neogeo.zip` (arcade-style, MVS) or `aes.zip` (home console style, AES). Put it in the BIOS folder the app already uses. Settings → Systems → Neo Geo has System (Auto / AES / MVS / Universe) and Region (Auto / Japan / USA / Europe) rows. Auto prefers the Universe BIOS, then MVS (when `neogeo.zip` has the region's MVS BIOS file), then AES; `aes.zip` alone also launches.

The game cartridge on the shelf has its own mould and shell swatches (see Cart art). Only `.neo` files are supported, not `.zip` sets.

## 2. Engineer level

- An emulator here is a library, a "libretro core": a shared object with a fixed C API (`retro_run`, `retro_serialize`, `retro_load_game`, ...). The app (Rust) loads it and calls it once per frame. Geolith is one such library. Every other system in the app uses the same mechanism.
- The library is not vendored. `scripts/build-home-core-android.sh geolith` fetches one pinned upstream commit, runs the core's own `jni/Android.mk` through the NDK and copies the result into `jniLibs/arm64-v8a/libgeolith_libretro.so`. CI then checks that file is in the APK and that the build record (`assets/core-build-geolith.json`) names the pinned commit. Pinning makes builds reproducible.
- The app finds the library by name: `lib<core>_libretro.so`, where `<core>` is the core's short name (`geolith`). Adding a core therefore means one build row, one CI list entry and one enum value, not a registry of paths. No Gradle list needs editing (see section 3).
- Two things Geolith needs from the host: the BIOS files in the "system directory" (the app passes its `BIOS` folder), and answers to its core options. Geolith's colour palette option must be set or the picture is black; the app sets it before the game loads.
- Trade-off: Geolith emulates the CPUs in lockstep (cycle-exact style). It costs roughly ten times the CPU of FinalBurn Neo (an alternative core). We chose accuracy and a single core, so older phones may struggle (unverified on device).
- Compiled with `-O3` through ndk-build's `APP_CFLAGS`, because the Android recipe sets no optimisation level of its own.

## 3. Deep technical

Build and packaging
- Core repo: `libretro/geolith-libretro`, pin `f91bfdee1e821c4078cea68187f72d7ee0f59d1b` ("z80: Update to latest jgz80 and code fixes"). Same pin as upstream slot (Baggio94/slot-for-android).
- Row in `scripts/build-home-core-android.sh`: `JNI=libretro/jni`, `LICENCE=LICENSE`, `EXTRA_CFLAGS='-O3'`. The script gained the `EXTRA_CFLAGS` default and the `${EXTRA_CFLAGS:+APP_CFLAGS="$EXTRA_CFLAGS"}` argument on the `ndk-build` call, copied from upstream's script. Other rows are unaffected (empty value adds no argument).
- Module name in `libretro/jni/Android.mk` is `retro`; the script copies `libretro.so` to `libgeolith_libretro.so`. The script's checks (`retro_run`, `retro_serialize`, `retro_unserialize`, `retro_get_system_av_info` exported; no `libc++_shared.so`) apply unchanged.
- `Android.mk` links only `-lz`; it defines `-DANDROID -D__LIBRETRO__ -DZ7_ST`. It does not pass the `-DHAVE_ZLIB -DHAVE_CHDR ...` flags the desktop Makefile uses, so CD (Neo Geo CD) support in this build is not expected (unverified; only `.neo` is in scope).
- Workflows: `geolith` added to the core build loop and `geolith_libretro` to both APK verification loops in `test-apk.yml` and `konkr-production.yml`; `"geolith": "f91bfdee..."` added to the pinned-revision check in `konkr-production.yml` (the only workflow that has one). No tag, version or publish step was touched.
- Gradle: `android/app/build.gradle.kts` has no core list. It sets `packaging { jniLibs { useLegacyPackaging = true } }` and the default `src/main/jniLibs` is used, so the new `.so` is packaged like the others. Runtime loads `lib{core.as_str()}_libretro.so` (`crates/slot-android/src/runtime.rs`), so `Core::Geolith.as_str()` must be `"geolith"`.
- Licence: BSD-3-Clause, Copyright (c) 2022-2024 Rupert Carmichael. The build script copies `LICENSE` to `assets/licenses/geolith-LICENSE.txt`, the same mechanism as pcsx_rearmed (`COPYING`). The fork keeps no per-core licence file under `licenses/` for these cores, so none is added.
- Native smoke test (Linux, gcc, 2026-12-07): the pinned source builds with its own `libretro/Makefile` (`make`, about 20 s, default `-O2 -flto`); the result exports the four symbols above; `-O3` is accepted by gcc on `src/geo_m68k.c`. This is not the NDK build.

Runtime contract (from the plan, implemented by other packages)
- Platform `NEOGEO`, extension `.neo` only, picture 320x224, core `geolith`, save folder `Geolith`.
- Core options set by the host: `geolith_system_type` from the System row (3.0.6), `geolith_palette=resnet` (without a palette answer every colour stays 0).
- System folder handed to Geolith (3.0.6): `CoreLinks/geolith-system/`, symlinks to the BIOS folder's `neogeo.zip`, `aes.zip` (or `neogeo.zip` again when it holds `000-lo.lo` plus `neo-epo.bin`, or `neo-po.bin` for Region Japan) and `irrmaze.zip` (The Irritating Maze's trackball BIOS). Universe is only picked when `neogeo.zip` names `uni-bios_4_0.rom`, the one file Geolith loads. MVS also needs the region's BIOS file in `neogeo.zip` (`sp-u2.sp1` USA/Auto, `japan-j3.bin`, `sp-s2.sp1` Europe); this is checked before launch (`check_mvs_region_bios` in `game.rs`, Geolith `geo.c` `geo_bios_load`): a missing file stops the launch with a message naming the file and `neogeo.zip` (Auto/USA need `sp-u2.sp1`; Asia's `sp-45.sp1` is not offered). AES and Universe read other files and are not checked. Geolith also needs `000-lo.lo`, `sfix.sfix` and `sm1.sm1` in the zip for MVS/Universe; those are not pre-checked.
- BIOS in the system dir (`BIOS` folder): `neogeo.zip` (MVS, Universe BIOS), `aes.zip` (AES); lower-case names, ZIP only, up to 16 MiB. Andrew has `neogeo.zip` only. BIOS files are never committed; the personal-APK flow can bundle them.
- Known risks: CPU cost (about 10x FinalBurn Neo); Saves: Geolith exposes no libretro save RAM for a cart (`retro_get_memory_size(SAVE_RAM)` is 0), so slot.'s `.srm` flow writes nothing. Geolith itself writes `<game>.nv` (MVS NVRAM) and `<game>.mcr` (memory card) into the save directory, `Saves/Geolith/`, when the game unloads (`retro_unload_game`); the app names the cart after the game (`RomNames`, as for bsnes) so the files are named after it. From 3.0.6 they are synced to the chosen save folder like `.rtc` (see "Saves in the chosen save folder"), and a killed process loses the session's progress (unverified on device); thumbnail names for `.neo` files named by MAME short name are unverified.

## Cart art (added after 3.0.4)

Neo Geo carts have their own mould instead of the SNES placeholder. It is original art drawn by `tools/home-art/neogeo.py` (`assets/home/neogeo_*`): a tall cart whose label well is portrait (264 x 334, 0.79), the shape of the libretro `SNK_-_Neo_Geo/Named_Boxarts` images (AES box fronts), so a cover shows whole instead of being cropped. Opened, it shows a board with the edge connector, the title chip and two big-chip footprints. It is registered as `HomeMould::NeoGeo` / `Outline::NeoGeo` ("neogeo") with its own `HomeSystem::NeoGeo`, sits in the wide shelf slot and is scaled like the UMD case so it stands as tall as a jewel case. The 0.79 ratio was read off one libretro thumbnail (2020 Super Baseball); check a few more if covers look cropped.

## Bezel (added after 3.0.5)

Watomsk's Neo Geo overlay (NEOGEO.zip in github.com/Watomsk/Overlays, black variant only like the other systems) is exported by `tools/watomsk-overlays/export.py` (4:3 window, 16:9 and 3:2 side frames) and `bands.py` (the vertical NEO-GEO logo turned into a band for narrower screens) into `assets/watomsk/neogeo-*.png`. `Design::NeoGeo` / `Bezel::NeoGeo` ("NEO GEO"), setting key 105 (`bezel_neogeo`), on by default on a fresh install like PSX/TG-CD, offered under the same rule as the other 4:3 home consoles (`video_mode::bezel_offered`).

## Saves in the chosen save folder

Geolith keeps no libretro save RAM; it writes the MVS NVRAM (`<game>.nv`: high
scores, DIP/operator settings) and the memory card (`<game>.mcr`) itself into
`Saves/Geolith/` when the game unloads. As of 3.0.6 `RetroArchStorage` treats
them like `.rtc`: at launch they are brought in from the chosen save folder
when this device has no copy yet (the private copy is the live one), and when
the game closes they are written back to the folder (and show in a folder
transfer, `transferKind`).

Limits, plainly:
- Geolith itself only writes at unload (`retro_unload_game`, libretro.c), and
  gives the host no flush call. Evidence in the pinned source: `libretro/link.T`
  exports only `retro_*` (`local: *;`), so `geo_savedata_save` cannot be
  reached with dlsym; `retro_get_memory_data/size(RETRO_MEMORY_SAVE_RAM)`
  return NULL/0 for a cartridge (only the CD backup RAM is exposed); no core
  option or command saves. Two read-only routes do exist: `retro_load_game`
  publishes `RETRO_ENVIRONMENT_SET_MEMORY_MAPS` with a SAVE_RAM descriptor
  pointing at the live 64 KiB NVRAM (0xd00000), and `retro_serialize` embeds
  NVRAM (state offset 35) followed by the 2 KiB memory card (offset 65571)
  (`geo_state_save_raw`; the pinned f91bfde writes format 'GEO\x02', newer
  upstream 'GEO\x03' with the same header).
- So the app now copies those bytes itself (`RetroCore::extra_saves`,
  `geolith_battery_files` in `slot-retro`): every 30 s with the periodic
  battery checkpoint, and at each mandatory checkpoint (Save & Eject, suspend),
  it writes `<game>.nv` / `<game>.mcr` into the private `Saves/Geolith` folder
  next to where the core reads them at launch, so a killed process loses at most
  about 30 s. The memory card comes from the state, so the state's NVRAM copy
  must equal the mapped NVRAM and the header must be 'GEO\x02' or 'GEO\x03', else nothing is
  written (a different core build). AES keeps no `.nv` (as `geo_savedata_save`).
  The cartridge SRAM (`.srm`, only a few games) is not mirrored.
- The export to the chosen save folder still happens only when the game closes
  (after the core unload, which rewrites both files itself); the pause menu
  itself does not trigger an export. Unverified on a device.
- Saves are named by the ROM's file stem, as for every core. Same-stem
  collisions (two `.neo` files with one stem in different ROM folders, or
  `Game.gb` and `Game.gba`, which both save into `Saves/mGBA`): from this
  change (`save_names.rs`) the first game launched with a stem keeps the
  plain name, so existing saves are not renamed; a later game with the same
  stem (compared without case) in the same save family is saved as
  `<stem> [xxxxxxxx]` (8 hex of its URI's SHA-256): `.srm`, `.rtc`, `.nv`,
  `.mcr` and states alike. Save families are the cores that share folders or
  carry saves between them (mGBA/gpSP/Gambatte, FCEUmm/Nestopia,
  Snes9x/bsnes, Genesis Plus GX/PicoDrive, PCSX ReARMed, Beetle PCE Fast,
  Geolith), so `Tetris.gb` and `Tetris.nes` both keep their names. The choice
  is remembered in `Saves/SaveNames.tsv`
  (`family<TAB>uri<TAB>stem<TAB>save stem`, rewritten atomically; first-format
  rows without the family column count against every family), so it does not
  depend on library order or later additions. Kotlin (`RetroArchStorage.target`,
  via `nativeSaveStem`) and the runtime both ask `save_names::resolve`.
  Limits: games that already shared one save before this change still share
  it for whichever launches first (the other starts fresh under its suffixed
  name; copy the plain files to the suffixed name to split them by hand);
  a renamed or removed ROM keeps its claim on the old stem; the suffix shows
  in the save folder and in the Link room-share text; no on-screen warning
  names the colliding file; the Kotlin side is uncompiled and untested on a
  device. Only ROM-stem-named files change: per-URI state ids already differ.

## 3.0.7 summary
System (Auto/AES/MVS/Universe) and Region (Auto/Japan/USA/Europe) rows (keys 106/107; menu rows 157/158; value names 172–178). Auto prefers Universe (`uni-bios_4_0.rom` inside neogeo.zip), then MVS, then AES; `aes.zip` alone launches. The system folder `CoreLinks/geolith-system` links neogeo.zip, aes.zip and irrmaze.zip. `.nv`/`.mcr` sync with the chosen save folder (Kotlin, unverified on device). Run-ahead is off by default including per-game profiles; the pause menu has no Cheats row. Opus review fixes are in commits 52bb891..9a4d782.

## Face-button layout (diamond preset)

Plain: the four Neo Geo buttons sit on the pad like the AES controller's diamond: A at the bottom, B on the right, C on the left, D on top. START is Start; SELECT is Coin (on an AES BIOS it is the pad's Select button). On an Xbox-style pad whose bottom button sends Android's A, Face Layout (Swap A-B X-Y) on that port gives the same diamond. No new setting.

Engineer: slot. reads the key codes a pad sends (3.0.13 removed the Face Buttons step). With default codes slot. `A` is the key Android calls A (the right button on a Nintendo-style pad), `B` the key called B. The Neo Geo table (`NEOGEO` in `crates/slot-android/src/controls.rs`) is the default table, so the preset is not a special case; Face Layout on a pad swaps A/B and X/Y for that pad. See docs/controls.md.

Deep:
- Geolith (`libretro/libretro.c`, `bindmap_js`): `JOYPAD_B`=0x10 (A), `JOYPAD_A`=0x20 (B), `JOYPAD_Y`=0x40 (C), `JOYPAD_X`=0x80 (D); `L`=C+D, `R`=A+B, `L2`=B+C, `R2`=A+B+C (macro buttons); `L3` Test, `R3` Service.
- slot. `NEOGEO`: A from `bit::B` (bottom), B from `bit::A` (right), C from `bit::Y` (left), D from `bit::X` (top), Coin from `bit::SELECT`, START from `bit::START`. Same as RetroArch's mapping of the libretro descriptors. L1/R1 are not passed to the core (`spare_shoulders`).
- Select/Coin: `geo_input_poll_stat_a` reads SELECT as coin for ports 0/1 only when `systype == SYSTEM_MVS`; `geo_input_poll_stat_b` reads SELECT as P1/P2 Select only when not MVS (on the Universe BIOS in arcade mode it also inserts a coin). Start is read on every system type.
- Test: `neogeo_diamond_is_a_bottom_b_right_c_left_d_top_on_every_pad` in `controls.rs` runs a default pad and an Xbox-style pad through Face Layout (`set_face_swapped`) and checks physical position -> Neo Geo name. `untouched_systems_play_exactly_as_before` still pins every system's default.
- Unverified: the diamond feel on real hardware; whether a given game wants the staggered AES layout (real AES A/B sit lower than C/D) is a matter of taste.

## Game titles on the shelf (3.0.9)

Plain: a Neo Geo file is named after its arcade set, like `garou.neo` or `kof98.neo`. The shelf now shows the real game name instead ("Garou: Mark of the Wolves", "The King of Fighters '98: The Slugfest"). Your saves are not touched: they keep the old file-name-based names.

Engineer: the file name is the set's short code in the MAME/FinalBurn Neo databases, so slot. needs a lookup table, like mapping a package id to a display name. `neogeo_titles.tsv` holds 279 set names and their English titles; variants (region, revision, "h" and "a" suffixes) share their parent's title, prototypes and bootlegs say so. A file not in the table can name itself: the `.neo` container has a NAME field, which the library scan (Kotlin) reads once and stores as `home_title`. Last resort is the file name. `Cart::display()` (slot-store) is the one place that picks between `title` (real name, Neo Geo only) and `stem` (file name); the shelf label, name band, sort order, letter jumps, Recents and Favorites use it, while saves, states, video mode and label files stay keyed by `stem`. Order is table first because the header's NAME is only 33 bytes and tools truncate or decorate it; the header serves homebrew and renamed files.

Deep:
- `.neo` header (Geolith `geo_neo.c`): bytes 0-3 `NEO\x01`; u32le sizes P/S/M1/V1/V2/C at 4..24; year @28, genre @32, screenshot @36, NGH @40; NAME 33 bytes @44; MANUFACTURER 17 bytes @77; ROM data at 4096. The reader accepts only printable ASCII up to the first NUL, trimmed; anything else counts as no name.
- Rust: `crates/slot-android/src/neogeo_titles.rs` (`table_title`, `header_name`, `display_title`); table generated from Geolith's `rename-neo.sh` list (278 sets) plus `vlinero`, titles hand-curated. A stem also matches when it ends with a known set in brackets ("Stakes Winner 2 (stakwin2)").
- Kotlin: `Systems.neoName`, `RomLibrary` writes `home_title` for NEOGEO and re-reads `.neo` entries of older indexes once. Box art already matched by FinalBurn Neo's dat title (`NeoGeoSets`, `DiscLabels`), unchanged.
- Tests: table is lowercase/unique/non-empty and has well-known titles; clones; header parsing; `library.rs` shelf test (order, stems kept, Recents). `vlinero` is mapped to "V-Liner" (MAME clone of `vliner`; the exact set subtitle was not checked).
- Not verified: Kotlin compile, a real device, real `.neo` headers from the wild.
