# Custom shader (koko-aio), Mode S

Status: built and tested on a desktop (Mesa llvmpipe), **not device verified**. Personal APK only. Plan: `docs/koko-runner-plan.md`; per-task notes: `docs/koko-progress/`.

## 1. Plain language

slot. has its own screen looks (Pixel AA, CRT-Pi, and so on). This adds one more entry, **Custom**, at the end of the Shader row for the home consoles (NES/Famicom Disk, SNES, Mega Drive, PlayStation, TurboGrafx-CD, Neo Geo). It plays the game through koko-aio, a detailed CRT simulation (phosphor masks, glow, blur, scanlines, NTSC colour smear).

- It only changes the picture inside the area where the game is drawn. The bezels, borders, Screen Size and the power-on animation are slot.'s, as before.
- Press L1/R1 on the Shader row while Custom is selected to flip between 9 koko looks. slot. remembers the look per system. Y on that row makes the shown look the default for every system you have not picked one for.
- It is heavy. This build exists mainly to measure how heavy, on the Thor, KONKR and Retroid Pocket Classic. The Debug Log records the numbers.
- If it cannot run (the phone is too old, the shader fails to compile, the result is black), you keep seeing the plain picture and the Debug Log says why. You should never get a black screen.
- Only the personal test APK has the shaders. A public build has no Custom entry at all, because the shaders are GPL-3.0 and are not part of the repository.

## 2. For software engineers

Background: a "shader" is a small GPU program run for every pixel. koko-aio is a chain of 17 of them: each renders into an off-screen texture that later ones read, like a pipeline of image filters. A few passes also read their own previous-frame output ("feedback"), so some state lives on the GPU between frames.

- **Source format.** koko is written in the "slang" shader dialect (RetroArch). A Python converter (`tools/fork-dev/shaders/slang/`) runs glslang and SPIRV-Cross to produce OpenGL ES 3.00 GLSL, then writes a `manifest.json` that describes everything the renderer needs: passes, texture formats and scales, which texture each sampler binds, the uniform-buffer layout, 277 tunable parameters, and 9 presets. The Rust renderer (`crates/slot-gfx/src/koko/`) is a generic interpreter of that manifest; nothing koko-specific is compiled into it.
- **Where the output goes.** The game frame is uploaded as a texture as before. The chain runs on it and writes a canvas-sized texture that slot.'s existing presenter draws inside the picture rectangle (the same path the built-in looks use). Hence "Mode S": koko inside slot.'s picture. koko's own bezel, background, ambilight and backdrop parameters are forced off by the manifest (`mode_s.force`), and its image textures are replaced by 1x1 blanks, so no image decoder is needed.
- **Never black.** A new chain is built next to the old one and swapped in only after it compiles, links, passes layout checks, survives a 32-run warm-up and produces a non-black picture. Any failure deletes the new GL objects and keeps the previous look (or the plain picture), and sends a `Failed` event to the Debug Log. GL context loss rebuilds the chain.
- **Frame pacing.** The chain advances (`FrameCount`, feedback ping-pong) only when a new emulator frame arrives, not on every display refresh.
- **Distribution.** The converted GLSL and its slang source ship together with koko's LICENSE and a NOTICE inside `assets/shaders/koko/` of the personal APK only (`add_koko.py`, `add_bios.py --koko`, `make-personal-apk.sh`). `ShaderLibrary.kt` copies them to `filesDir/Shaders/koko/` once per bundle hash and tells Rust the path via `nativeSetShaderRoot`; if that JNI call throws, startup continues without Custom. CI checks use a fresh bundle built from the pinned koko commit; nothing koko-derived is committed or uploaded as an artifact.
- **Tests.** The Rust runner is compared against a Python reference renderer (same manifest, same test frame) by image signatures for 3 presets; the CI job regenerates both sides on the same Mesa so there is no cross-driver drift.
- **Trade-offs.** No program-binary cache yet (compile time is logged to decide whether to add one); RGBA16F render targets cost bandwidth, so `slotmask-nofb` exists to test the cost of the last feedback pass; the parameter page is section 4; no stacking with other shaders, no Game Boy family (parked).

## 3. Deep technical

Versions: koko-aio-slang `c175a679525d59c30685b0543ebf888c11367b8a`; bundle `koko-c175a679-conv3`; glslangValidator 15.1.0, SPIRV-Cross 2021.01.15 (Ubuntu 24.04 packages). conv2 differed from conv1 only in `requires.texture_units` (14 to 15); conv3 puts `highp` on every Push and UBO member in both stages (an Adreno link fix).

**Bundle and manifest (schema 1).** `glsl/std/` and `glsl/nolastfb/` (17 vert+frag pairs each, the second with `#define DISABLE_LAST_FEEDBACK_PASS`), `src/` (35 files), `LICENSE`, `NOTICE.txt`, `manifest.json`. `files[]` lists the 68 GLSL files with sha256 and size; the top-level `sha256` is SHA-256 over the lines `path\0sha256\n` sorted by path. LICENSE, NOTICE and src are not in `files[]`; `add_koko.py` ships them regardless (a sandbox run produces 106 APK entries: 68 GLSL, 35 src, 3 top-level). `requires = {es_major: 3, float_targets: true, texture_units: 15}`: `final_pass` binds 15 samplers; the converter takes the maximum over the union of both sets' bindings, and the runner also takes the maximum of the real binding count and the hint.

**UBO.** All 34 stages declare a byte-identical `layout(std140) uniform UBO` of 1204 bytes (262 members; SPIRV-Cross `--flatten-ubo` fails because the block mixes `uint` and `float`). The runner reads member offsets and types from GL (`GetActiveUniformsiv`), checks them against the manifest, keeps one buffer for the chain at binding 0, and updates only the dirty range per run (`FrameTimeDelta` normally). Mesa reports a block data size of 1216, so sizes from `size` to round16(`size`) are accepted and the GL size allocated. Push members are the plain `struct Push` uniform (`params.X`), set once per program.

**Passes.** 17 passes; feedback targets: 0, 7, 14, 15, 16 (two textures, parity alternates once per new frame, cleared on resize). Formats RGBA16F or RGBA8; scales `source|viewport|absolute`; sampler state (filter, wrap, mip) is resolved by the converter per binding (PassOutput N uses pass N+1's settings, as in RetroArch) and applied through sampler objects, all unbound afterwards (`BindSampler(u, 0)`, tested with `SAMPLER_BINDING` = 0 on units 0..15). Chain budget: refuses above 256 MiB of targets. Output is upright (row 0 = top), so no flip at present.

**Build sequence.** caps check (ES >= 3, float targets, texture units, required entry points) then compile and link 17 programs with `Position`=0, `TexCoord`=1, uniform enumeration (unknown uniform, wrong offset or type => `Layout`/`UnknownUniform`), targets, samplers, UBO, blank LUT, 32 warm-up runs, `GetError`, black check (blit to 8x8, mean < 2/255 while the input is not black => `BlackOutput`), swap. A preset switch within the same GLSL set reuses the compiled programs.

**Timing.** With `EXT_disjoint_timer_query`: every 30th run is wrapped in a `TIME_ELAPSED` query, a per-pass breakdown every 10 s, and a baseline draw of the built-in CRT-Pi at the same size. Log tag `shader`: `koko applied|failed|timing|passes|baseline|resized`. Without the extension only CPU submit time is logged. The manifest carries llvmpipe cost ratios vs CRT-Pi (e.g. light 4.5x, slotmask 6.6x, tv-ntsc 7.4x at 1920x1080) as a rough guide only.

**Goldens.** `crates/slot-gfx/tests/koko_golden.rs`: presets `light`, `slotmask`, `tv-ntsc`; ES fixture 960x640, `Fit::Stretch`, 256x224 test frame, 32 warm-up + 8 uploads; compared to `render_ref.py --mode-s --vp 960 640` signatures with tolerances block 2/255, profiles 3/255, mean 1/255 (observed max diff under 0.001/255). Skips with `SKIP` unless `KOKO_BUNDLE` and `KOKO_SIGS` are set. In CI the job "koko bundle and goldens" (in `checks.yml`) builds the bundle from a depth-1 fetch of the pinned commit, runs `compile_check.py` (34 programs), the converter tests, renders the three signatures with the runner's own Mesa, then runs the golden test with `LIBGL_ALWAYS_SOFTWARE=1`. Converter tools: `tools/fork-dev/shaders/slang/TOOLS.md`.

**Settings.** `Shader::Custom` is last in `Shader::HOME`; `KOKO_AVAILABLE` (set by `nativeSetShaderRoot` when the bundle lists at least one preset) hides it otherwise. Per-system preset ids live in `Settings.koko_presets`; a per-game profile stores `screen_custom` and older builds read it as the built-in shader. L1/R1 on a Custom Shader row (pause Screen page, Settings > Systems > <system>) cycle presets; Y there stores `Settings.koko_default` ("Use for all systems"), the fallback for systems with no pick (order: own pick, default, TV NTSC, first); elsewhere they keep their meaning. SELECT shortcut on Custom shows a message instead of a toast.

**Known gaps / not verified.** Everything above is desktop software-GL (Mesa llvmpipe) only: no real GPU, no ES driver quirks, no timings on the Thor/KONKR/RPC, no thermal behaviour, no Kotlin/APK run on a device. The pause Screen page L1/R1 arm needs a live game session and is untested. koko's frames 0-12 are erratic after a cold start (hidden by the warm-up). The runner deviates from RetroArch by using a fixed `FrameTimeDelta` of 1e6/fps.

## 4. Shader Settings (the parameter page)

### Plain language
With the Shader set to Custom, a **Shader Settings** entry lets you adjust a few things about the look: vignette, spotlight, mask strength, halo, bloom, gamma, colour temperature, saturation and NTSC artifacts. Each starts as **Preset**, meaning whatever the preset chose. Left and right change it; stepping back to the preset's number shows Preset again. **Reset to Preset** puts the whole page back (it asks first). In a paused game (Screen, below Curvature) you change that game only; under Settings > Systems (the last row) you change the whole system. Hold Y in a game to see the picture while you adjust. Public builds have no Custom shader, so they have no such page. Some entries only show an effect when the preset has that feature on (halo strength does nothing in "koko Light", which has the halo off).

### For software engineers
A shader "parameter" is a number the GPU program reads each frame, like a config value with a default, a range and a step, all declared by the bundle's `manifest.json`. The value used is the first of these that exists, from the top: forced by Mode S, chosen by the player, set by the preset, the parameter's default. The page only writes the "chosen by the player" layer, as a sparse map, so "Preset" is simply "no entry". A game's profile is a second sparse map over the system's, with a third state (explicitly the preset's value) so a game can undo a system-wide change. Values are stored by parameter id, so a newer bundle that drops one ignores it.

### Deep technical
| Row | koko id |
|---|---|
| Vignette, Vignette Size | `DO_VIGNETTE`, `V_SIZE` |
| Spotlight, Spotlight Power | `DO_SPOT`, `S_POWER` |
| Mask Strength | `DO_PIXELGRID_W` (the horizontal RGB mask; `PIXELGRID_Y_MASK`, the slot mask, is not on the page) |
| Halo, Bloom | `HALO_POWER`, `BLOOM_POWER` (not `BLOOM_MIX`) |
| Gamma, Temperature, Saturation | `GAMMA_OUT`, `TEMPERATURE`, `SATURATION` |
| NTSC Artifacts | `NTSC_MIX` |

Ids read from `koko-c175a679-conv3`; `KOKO_BUNDLE=<dir> cargo test -p slot-android --lib the_page_names` checks them against a bundle. A row is shown only if the installed bundle has its id. `HALO_POWER` goes down to -50 in the manifest; koko reads negative values as ten times finer.

- Accessors: `slot_gfx::koko_params`, `koko_preset_params` (manifest only). Page: `crates/slot-android/src/runtime/koko_page.rs`. Stepping: `settings::koko_step`, on a grid of `step` around the preset's value, clamped to `min..max`.
- Storage: `Settings.koko_params[koko_key][id]`; per game `EmulationProfile.koko_params` (id to number, `null` = the preset's own), both left out of the files while empty.
- Order handed to the runner: Curvature's values, then the page's. Curvature ids are not on the page.
- A change goes through `apply_koko`: the programs are reused, the chain (targets, warm-up, black check) is rebuilt. Not timed on a device; a held arrow could stutter.
- Rollback to 3.2.0: its `Settings` and `EmulationProfile` accept unknown keys and drop them at their next save (no `deny_unknown_fields`), so the page's values are lost after that save and nothing else is.

Not verified: the look and speed on a device.
