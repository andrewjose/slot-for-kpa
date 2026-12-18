# koko-aio: status after the first device test, and the parked work

Status 2026-12-16: koko Mode S works on the AYN Odin 3 (Adreno 830, GLES 3.2) in personal
build 3.0.21-koko2. Andrew: "this is fine for now for koko, document and park the rest."
Nothing below is scheduled. Pick it up only when Andrew says go.

## 1. Plain language

The CRT shader pack koko-aio now runs inside slot. Set the Shader row to Custom and press
L1/R1 to step through 9 looks (monitor, slot mask, Lottes, TV NTSC...). It draws inside
slot's normal picture area, so slot's own frame, Screen Size and power-on animation stay.
What is not done yet: koko's own bezel and background art (it needs a "full screen" mode),
a page to tweak koko settings, the Game Boy / NGP / WonderSwan systems, and mixing shaders.

## 2. For software engineers

- First device run (Odin 3) found one driver difference: the Adreno linker refuses a
  uniform struct whose members are `highp` in one shader stage and unqualified in the other
  (Mesa accepts it). The offline converter now writes `highp` on every Push/UBO member in
  both stages (bundle conv3, `slang2gles.py::_highp_blocks`).
- Measured cost, SNES 256x224 into a 1440x1080 view: heaviest preset (TV NTSC MD) is about
  6.2 ms GPU per frame (p95 6.3 ms), most of it the final pass (4.2 ms). crt-pi in the same
  spot is 0.2-0.5 ms. All 9 presets build in under 0.2 s on device (compile 82 ms once,
  then 0 ms from the driver cache). A 60 fps frame is 16.7 ms, so there is headroom on this
  GPU; weaker GPUs (KONKR, Retroid Pocket Classic, Thor) are not measured yet.
- Mode S forces koko's DO_BEZEL, DO_BG_IMAGE, DO_AMBILIGHT, DO_BACKDROP, DO_GLOBAL_SHZO,
  DO_GAME_GEOM_OVERRIDE, DO_TILT to 0 and ASPECT_X to -9 (manifest `mode_s.force`): koko
  only owns the picture rectangle, so its bezel would only shrink the picture.

## 3. Deep technical: parked items, with what each needs

| Item | What it needs | Risk |
|---|---|---|
| Parameter page | In-game page listing a curated subset of the 277 parameters (DO_CURVATURE, GEOM_WARP_X/Y, DO_VIGNETTE, V_SIZE, DO_SPOT, S_POWER, PIXELGRID mask, HALO/BLOOM power, GAMMA_OUT, TEMPERATURE, SATURATION, NTSC_MIX); value precedence stays pragma default -> preset -> user -> force; per-system + per-game storage next to `Settings.koko_custom` / `screen_custom`. | Low. Mostly UI + settings plumbing. |
| Mode K (koko full screen, its own bezel/background) | Runner draws the whole viewport, not the picture rect; slot's bezel, Screen Size and power-on animation step aside; lift the Mode S forces; real LUT/background images (needs a PNG decoder in Rust, today all 6 LUTs are 1x1 blanks); check pause menu, toasts, rewind, BFI on top; Duimon art (CC BY-NC-ND) personal APK only, injected like the BIOS files, never in git or the public APK. | Low for the rest of the app (opt-in with plain-picture fallback). Medium for speed: feedback passes at full screen. Medium effort. Measure timings on the weaker devices first. |
| GB/GBC/NGP/WS in Custom | Enable Custom for handhelds; check aspect and integer scaling with ASPECT_X forced. | Low. |
| Generic loader stages 1-4, the 18 libretro picks, stacking, Recommended Stacks | See `docs/shader-loader-spec.md` Part 1. | Medium, large. |
| Program-binary cache | `GL_PROGRAM_BINARY` cache keyed by bundle id + driver string. Driver cache already makes re-entry 0 ms on Adreno. | Low value now. |
| Cost rule (spec Q1) | Default: auto-revert only if device ratio > 10x crt-pi AND > 4 ms. On the Odin 3 TV NTSC MD is ~6 ms vs crt-pi ~0.4 ms (>10x and >4 ms), so the rule as written WOULD revert it although it runs fine at 60 fps. Rethink before enabling (e.g. absolute budget vs frame time). | Decision for Andrew. |

Device data still wanted (Debug Log `koko` lines): KONKR, Retroid Pocket Classic, AYN Thor.

Files: runner `crates/slot-gfx/src/koko/`, converter `tools/fork-dev/shaders/slang/`, bundle
injection `tools/fork-dev/personal-apk/add_koko.py`, Mode S docs `docs/koko-mode-s.md`,
plan `docs/koko-runner-plan.md`, spec `docs/shader-loader-spec.md`.

## Parked for 3.0.22: WonderSwan / Neo Geo Pocket labels (2026-12-16)
- Cause: `ArtCatalogs.dats` has no NGP/WS (or Color) entries, so `cartCatalog` is null, `guessUnavailable` is logged as NETWORK_ERROR and retried forever. The art set (art.slot-android.app) has no WS/NGP index either, and ScreenScraper only runs in builds with dev keys (not public/fork CI builds).
- Evidence: slot-log 2026-12-16 11:34, ART_SUMMARY network_error=60 = WS 52 + NGP 8.
- Plan: add libretro no-intro DATs ("Bandai - WonderSwan", "... Color", "SNK - Neo Geo Pocket", "... Color"; all four return HTTP 200 on libretro-database master), map Color tags back to WS/NGP, use libretro-thumbnails (WS Color boxart verified; plain WS, NGP and NGPC paths 404'd on my probe, so verify repo and file names) as the image source, and report a missing DAT as NOT_FOUND, not NETWORK_ERROR. Note the image is box art, not the cart sticker.

## Parked: fast-forward audio time-stretcher (2026-12-16)
- Why: when Android refuses `PlaybackParams.setSpeed` with pitch 1.0 (Odin 3: "arguments out of range"), or the low-latency track is used, FF audio falls back to a raised-pitch `setPlaybackRate`. See MainActivity.kt ~2470-2500.
- Idea: own WSOLA/overlap-add stretcher in Rust before `enqueue_pcm_bounded` (runtime.rs ~8982), only when fast and stretch is unsupported; play at 1x. Medium effort (~150-200 lines + tests); touches the audio queue and rate control; quality drops above ~3-4x; needs an on-device listen.
- Interim: 3.0.22 fresh installs default Fast Forward sound to Off.
- Also parked: a global default koko preset, and the preset name on the Shader row.

## Done for 3.0.22: Curvature row for Custom (2026-12-16)
Pause > Screen shows a Curvature row when the shader is Custom: Preset (the preset's own), Off, Faint, Very Light, Light, Medium, Strong. It sets koko `DO_CURVATURE` and `GEOM_WARP_X/Y` (0.28 and 0.32 times 0.2/0.35/0.5/1.0/1.6) through `KokoSpec.params`. Setting `koko_curve`, key 160 (`KOKO_CURVE_KEY`). Global, not per system. The full parameter page is still parked. Needs an Odin 3 look.

## Deferred (2026-12-18): lighter NTSC look for the KPA
Idea: a single-pass crt-pi + cheap NTSC (chroma smear, mild dot crawl, composite/S-video setting), roughly 2-3x crt-pi (unmeasured). GDV-Mini (guest.r, GLSL, one pass, composite/S-video modes) is the fallback port candidate. Needs a slot log from the KPA first (GL_RENDERER and the `shader` timing lines); the KPA's GPU is not recorded in the repo (spec guesses weak Mali). Maister ntsc 2-phase presets are heavier; GTU v50 and ntsc-adaptive are not candidates.
