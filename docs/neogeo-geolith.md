# Neo Geo (Geolith)

Status: in progress on branch `feature/neogeo-geolith`. Items marked (unverified) have not been run on a device or built with the Android NDK yet. Sources: `RESUME.md`, `scripts/build-home-core-android.sh`, the CI workflows and a native Linux compile of the pinned source.

## 1. Plain language

slot. plays Neo Geo games with one emulator, Geolith. You put `.neo` game files in a Neo Geo folder and they show up on their own shelf, like the other systems. Each system keeps its own saves and its own ROM folder.

Neo Geo games need a BIOS file, which is not included and never will be. You supply `neogeo.zip` (arcade-style, MVS) or `aes.zip` (home console style, AES). Put it in the BIOS folder the app already uses. Settings → Systems → Neo Geo has System (Auto / AES / MVS / Universe) and Region (Auto / Japan / USA / Europe) rows. Auto prefers the Universe BIOS, then MVS, then AES; `aes.zip` alone also launches.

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
- System folder handed to Geolith (3.0.6): `CoreLinks/geolith-system/`, symlinks to the BIOS folder's `neogeo.zip`, `aes.zip` (or `neogeo.zip` again when it holds `000-lo.lo` plus `neo-epo.bin`, or `neo-po.bin` for Region Japan) and `irrmaze.zip` (The Irritating Maze's trackball BIOS). Universe is only picked when `neogeo.zip` names `uni-bios_4_0.rom`, the one file Geolith loads. MVS also needs the region's BIOS file in `neogeo.zip` (`sp-u2.sp1` USA/Auto, `japan-j3.bin`, `sp-s2.sp1` Europe); that is not checked up front, so a missing one shows as a core load failure.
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
- Geolith only writes at unload, so a process killed mid-session loses that
  session's NVRAM/card. On Save & Eject the core is unloaded before the export
  is queued, so the folder gets this session's files. There is no libretro call to force a flush; Save &
  Eject (a clean unload) is safe.
- Saves are named by the ROM's file stem, as for every core, so two `.neo`
  files with the same stem in different ROM folders share one `.nv`/`.mcr`
  (the same as RetroArch). Rename one of them to separate the saves.

## 3.0.7 summary
System (Auto/AES/MVS/Universe) and Region (Auto/Japan/USA/Europe) rows (keys 106/107; menu rows 157/158; value names 172–178). Auto prefers Universe (`uni-bios_4_0.rom` inside neogeo.zip), then MVS, then AES; `aes.zip` alone launches. The system folder `CoreLinks/geolith-system` links neogeo.zip, aes.zip and irrmaze.zip. `.nv`/`.mcr` sync with the chosen save folder (Kotlin, unverified on device). Run-ahead is off by default including per-game profiles; the pause menu has no Cheats row. Opus review fixes are in commits 52bb891..9a4d782.
