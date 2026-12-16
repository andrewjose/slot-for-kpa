# koko-aio chain runner (Mode S, interim Custom entry): implementation plan

Status: PLAN ONLY (Opus planner, 2026-12-15, read-only). Repo worktree `/home/claude/wt-sh-run`, branch `shader-koko` (= `claude/3.0.21` 7c92e66 + spec).
Andrew's scope (2026-12-15): skip generic libretro loader stages 1-4. Build (0) ES3 context + GL info (branch `shader-s0`, another agent) and (1) a KOKO-ONLY manifest-driven chain runner, **Mode S** (koko inside slot's picture rect; slot bezels, Screen Size rows, power animation unchanged), an interim **Custom** entry on the Shader row (L1/R1 cycles bundled koko presets), converted GLSL + manifest injected into the PERSONAL APK only. Parked: Duimon, Mode K, the 18 GLSL picks, stacking, parameter page, GB family.
Goal: personal test APK with first real GPU timings on Thor / KONKR / RPC.

Conventions: `G:` = crates/slot-gfx/src, `A:` = crates/slot-android/src, `K:` = android/app/src/main/java/fyi/slot/konkr, `SPEC` = docs/shader-loader-spec.md. *Verified* = checked in code/outputs this session. *Unverified* = assumption.

---

## 0. Facts this plan rests on (verified this session)

1. All 34 converted stages (`/home/claude/kout/es300/*.es300.glsl`) declare a **byte-identical** `layout(std140) uniform UBO {...} global;` (1204 bytes) and an identical `struct Push {...}; uniform Push params;`. So: **one UBO buffer for the whole chain**, written once per chain run; push members are plain struct uniforms (`params.<name>`), GL state per program.
2. The UBO is NOT flattened. `spirv-cross --flatten-ubo` fails on koko ("All basic types in a flattened block must be the same": the block mixes `uint` and `float`). The prototype `slang_render.py` keeps the real uniform block, fills a byte image at the GL-reported std140 offsets (`glGetActiveUniformsiv(GL_UNIFORM_OFFSET)`), `glBufferData` + `glBindBufferBase(GL_UNIFORM_BUFFER,0)`, `glUniformBlockBinding(prog, idx, 0)`; push members via `glGetUniformLocation("params.X")`. ES 3.0 core has UBOs; koko needs ES3 anyway. **Keep that design.**
3. Non-parameter UBO members (std140 offsets computed from the declaration, match the reflection size 1204): `MVP mat4 @0`, `FinalViewportSize vec4 @64`, `final_passFeedbackSize @80`, `in_glow_passSize @96`, `placeholder @112` (filler: constant 0), `avglum_passSize @128`, `upscale_passSize @144`, `colortools_and_ntsc_passSize @160`, `colortools_and_ntsc_passFeedbackSize @176`, `OriginalFPS float @192`, `CurrentSubFrame uint @196`, `TotalSubFrames uint @200`, `OriginalAspectRotated float @1016`, `FrameTimeDelta uint @1028`, `LedDriveState float @1104` (constant 0). The other ~247 floats are `#pragma parameter`s (e.g. `GAMMA_OUT @252`, `DO_FXAA @616`).
4. Push members: `SourceSize, OriginalSize, OutputSize, avglum_passFeedbackSize` (vec4), `FrameCount, Rotation` (uint), then 14 params `DO_TILT DO_CURVATURE GEOM_WARP_X GEOM_WARP_Y DO_GAME_GEOM_OVERRIDE GAME_GEOM_INT_SCALE DO_PIXELGRID DO_BEZEL DO_BG_IMAGE BG_IMAGE_OVER DO_AMBILIGHT DO_BACKDROP BACKDROP_JUST_TUBE DO_BLOOM`.
5. Vertex inputs: `layout(location=0) in vec4 Position; layout(location=1) in vec2 TexCoord;`; `gl_Position = global.MVP * Position`. Varyings `RARCH_VARYING_<loc>` (some `flat`). Fragments start `precision highp float; precision highp int;` (fix-up done). No `noperspective` left.
6. Top-level samplers per pass (feedback readers): p0 `Source avglum_passFeedback colortools_and_ntsc_passFeedback`; p7 `colortools_and_ntsc_pass avglum_passFeedback colortools_and_ntsc_passFeedback`; p14 `avglum_pass colortools_and_ntsc_pass backdrop colortools_and_ntsc_passFeedback ambi_temporal_passFeedback avglum_passFeedback`; p15 `colortools_and_ntsc_pass colortools_and_ntsc_passFeedback helper_passFeedback monitor_body_curved`; p16 (14) `in_glow_pass in_glow_pass_x halo_pass bloom_pass_final monitor_body_curved monitor_body_straight reflected_blurred_pass avglum_pass final_passFeedback backdrop helper_pass ambi_temporal_pass bg_under bg_over`. `sideshade` is read by p9 only. **No pass samples `Original`, `OriginalHistoryN` or `PassOutputN`.** Feedback-sampled passes: 0, 7, 14, 15, 16.
7. LUTs in `koko-aio-ng.slangp`: `monitor_body_curved, monitor_body_straight, bg_under, bg_over, backdrop, sideshade`. In Mode S all six become a 1x1 RGBA (0,0,0,0) texture: **no images are shipped in this step, no PNG/JPEG decoder in Rust.**
8. `koko-aio-slang` clone HEAD = `c175a679525d59c30685b0543ebf888c11367b8a` (2026-12-07). Tools in the sandbox: glslang-tools `15.1.0-2~ubuntu0.24.04.2`, spirv-cross `2021.01.15+1.3.239.0-1build1` (Ubuntu noble apt).
9. Prototype scripts are already committed in `tooling/shader-survey/slang/` (slang2gles.py, convert_all.py, compile_check.py, slang_render.py, resolve.py, closure.py, crtpi_vp.py); `tooling/shader-survey/gles.py` is the ctypes GLES loader they use.
10. `shader-s0` (worktree `/home/claude/wt-sh-s0`, HEAD 0014c59) already provides `slot_gfx::{gl_info, GlInfo{version,renderer,vendor,glsl,extensions,max_texture_size,..}, GlInfo::has()}`, the `gl:` Debug Log line, `TestEgl::new_es()` (`G:test_egl.rs:86`) and `tests/es_fixture.rs`. **Not yet done there:** SlotPresenter.kt ES3 chooser/factory, fbdev 3→2, checks.yml `--test es_fixture`. The koko APK needs that ES3 context: hard dependency.
11. **cargo is available locally**: `/root/.cargo/bin/cargo`, `cargo +stable` = 1.97.0 (pinned 1.96 does not download). s0's PROGRESS.md: `CARGO_TARGET_DIR=/tmp/slotgfx-target cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --test es_fixture --test context_recovery --test lcd_effect --lib` works. `serde 1.0.229`, `serde_json 1.0.152`, `jni 0.21.1` are in the local registry cache. `cargo metadata --offline` fails on `android-activity` (target-only dep); slot-android host tests offline: *unverified* (try; fall back to CI).
12. CI: `checks.yml` runs on PRs + `workflow_dispatch`; route used before (tools/fork-dev/HANDOFF.md:14): `git push origin HEAD:refs/heads/wip/<name>` then `gh api -X POST repos/andrewjose/slot-for-kpa/actions/workflows/checks.yml/dispatches -f ref=wip/<name>` (GraphQL is blocked; use REST). **`test-apk.yml` has `workflow_dispatch` but no publish gate**: a dispatch would run the `v<versionName>` tag check, publish a release and run `rollbacks`. A non-publishing dispatch input is needed (T3b). The APK is also uploaded as artifact `slot-test-debug-apk` before publishing.
13. `make-personal-apk.sh <release tag> <bios dir> <out> [cloud.json]` downloads the APK from a *release*; it cannot take an artifact yet (T3b).
14. Home consoles: the game texture is reallocated to the exact frame size (`G:pipeline.rs:369-383`), uploaded top row first; `RECT_VERT` maps `a_pos=(0,0)` to the rect's top-left and samples `v_uv=(0,0)` = texel row 0. koko renders Vulkan-style (FBO row 0 = image top). So **the game texture is koko's Original as is (no copy), and slot's existing present samples the koko output upright with no extra flip.**

---

## 1. Manifest schema (JSON, `manifest.json` at the bundle root)

### 1.1 Bundle layout (APK `assets/shaders/koko/`, device `filesDir/Shaders/koko/`, PC `E:\Projects\slot-for-kpa\koko-bundle\<bundle id>\`)
```
manifest.json
glsl/std/<pass>.vert.glsl, <pass>.frag.glsl          17 pairs, default config
glsl/nolastfb/<pass>.vert.glsl, .frag.glsl           17 pairs, #define DISABLE_LAST_FEEDBACK_PASS
src/  (koko slang sources actually compiled: shaders-ng/*.slang, includes/*, config/*.inc, koko-aio-ng.slangp, the referenced preset files)
LICENSE (koko GPL-3.0 verbatim)   NOTICE.txt
```
Bundle id: `koko-<8 of koko sha>-conv<N>` (e.g. `koko-c175a679-conv1`). No images (Mode S).

### 1.2 Top level
```json
{ "schema": 1,
  "bundle_id": "koko-c175a679-conv1",
  "source": { "repo": "https://github.com/kokoko3k/koko-aio-slang", "commit": "c175a679525d59c30685b0543ebf888c11367b8a", "licence": "GPL-3.0" },
  "generator": { "script": "tools/fork-dev/shaders/slang/build_koko_bundle.py", "slot_commit": "<sha>", "glslang": "15.1.0", "spirv_cross": "2021.01.15" },
  "glsl_version": "300 es",
  "requires": { "es_major": 3, "float_targets": true, "texture_units": 14 },
  "glsl_sets": { "std": { "defines": [] }, "nolastfb": { "defines": ["DISABLE_LAST_FEEDBACK_PASS"] } },
  "ubo": { "block": "UBO", "size": 1204, "binding": 0, "members": [ MEMBER... ] },
  "push": { "gl_prefix": "params.", "members": [ MEMBER... ] },
  "parameters": [ PARAM... ],
  "luts": [ LUT... ],
  "passes": [ PASS... ],                 // exactly in chain order, index == position
  "mode_s": { "force": { "DO_BEZEL": 0, "DO_BG_IMAGE": 0, "DO_AMBILIGHT": 0, "DO_BACKDROP": 0,
                         "DO_GLOBAL_SHZO": 0, "DO_GAME_GEOM_OVERRIDE": 0, "DO_TILT": 0 },
              "lut_policy": "blank" },
  "presets": [ PRESET... ],
  "files": [ { "path": "glsl/std/fxaa.frag.glsl", "bytes": 61234, "sha256": "…" } ],
  "sha256": "<sha256 over the sorted 'path\0sha256\n' lines of files[]>" }
```
### 1.3 MEMBER (UBO and push; one shared table, every declared member listed, in declaration order)
`{ "name": "FinalViewportSize", "type": "vec4", "offset": 64, "src": SRC }` (`offset` only for UBO; types `float|uint|int|vec4|mat4`).
SRC is exactly one of:
- `{ "semantic": S }` with S ∈ `MVP, SourceSize, OriginalSize, OutputSize, FinalViewportSize, FrameCount, FrameDirection, Rotation, OriginalFPS, FrameTimeDelta, CurrentSubFrame, TotalSubFrames, OriginalAspect, OriginalAspectRotated`
- `{ "semantic": "AliasSize", "pass": N }`, `{ "semantic": "FeedbackSize", "pass": N }` (converter resolves `<alias>Size` / `<alias>FeedbackSize` / `PassOutputSizeN` / `PassFeedbackSizeN` to a pass index)
- `{ "semantic": "LutSize", "lut": "backdrop" }`
- `{ "param": "GAMMA_OUT" }`
- `{ "constant": [0,0,0,0] }` (used for `placeholder`, `LedDriveState`; the converter lists them in a top-level `"unmapped_constants"` array so reviewers see them)
`OriginalHistorySize*` → converter error (unsupported in v1). Every vec4 size is `(w, h, 1/w, 1/h)`.

### 1.4 PARAM
`{ "id": "DO_FXAA", "label": "★ Antialiasing enable? (fxaa,ddt-xbr-lv1,xbrz) ==>", "default": 0.0, "min": 0.0, "max": 3.0, "step": 1.0, "header": false }`. From the 279 `#pragma parameter` lines of `shaders-ng/config.inc` (first definition wins). `header: true` when `min == max` (the `LABEL*` rows). Missing/≤0 step → `(max-min)/100`. Default clamped into [min,max].

### 1.5 LUT
`{ "name": "monitor_body_curved", "file": null, "upstream": "textures/monitor_body_curved.png", "filter": "linear", "wrap": "clamp_to_edge", "mipmap": true }`. `file: null` = not shipped; Mode S binds the 1x1 blank. `wrap` values only `clamp_to_edge | repeat | mirrored_repeat` (converter maps `clamp_to_border → clamp_to_edge`, RetroArch GLES3 parity, `shader_gl3.c:120-125`).

### 1.6 PASS
```
{ "index": 1, "name": "fxaa", "alias": "upscale_pass",
  "vert": "fxaa.vert.glsl", "frag": "fxaa.frag.glsl",                  // relative to glsl/<set>/
  "scale": { "x": { "type": "source", "factor": 2.0 }, "y": { "type": "source", "factor": 2.0 } },   // type source|viewport|absolute; absolute factor = integer px
  "format": "RGBA16F",                                                 // RGBA8 | RGBA16F  (koko has no sRGB)
  "feedback": false,                                                   // true if any pass samples this pass's Feedback
  "mip_levels_output": false,                                          // true if any binding samples this pass's output with mipmap:true
  "samplers": [ BIND... ] }
```
BIND = `{ "name": "<GLSL sampler name>", "src": TSRC, "filter": "linear|nearest", "wrap": "...", "mipmap": bool }` where TSRC ∈ `{"kind":"Source"}` | `{"kind":"Original"}` | `{"kind":"PassOutput","pass":N}` | `{"kind":"PassFeedback","pass":N}` | `{"kind":"OriginalHistory","n":N}` (converter error in v1) | `{"kind":"Lut","lut":"backdrop"}`.
Sampler-state rules (resolved by the converter, the runtime only obeys the fields; matches the working prototype and koko's note 0):
- `Source` in pass i: `filter_linear i`, `wrap_mode i`, `mipmap_input i`.
- `PassOutput N` (alias or `PassOutputN`) read anywhere: the settings of pass **N+1** (`filter_linear N+1`, `wrap_mode N+1`, `mipmap_input N+1`); N = last pass → linear/edge/no mip.
- `PassFeedback N`: pass N's own `filter_linear N` / `wrap_mode N`, mipmap false.
- `Lut`: the preset's `<name>_linear/_wrap_mode/_mipmap`.
- `Original`: `filter_linear 0` / `wrap_mode 0` (unused by koko).
The converter validates every top-level `uniform sampler2D` of the frag (and vert) has exactly one BIND.

### 1.7 PRESET
```
{ "id": "slotmask", "title": "koko SlotMask",
  "upstream": "Presets-ng/Monitor-Screen_Hmask-Screen_SlotMask.slangp",
  "glsl_set": "std",
  "pass_overrides": { "1": { "scale": { "x": {"type":"source","factor":2.0}, "y": {"type":"source","factor":2.0} } } },
  "params": { "DO_CURVATURE": 1.0, "GEOM_WARP_X": 0.3, ... },          // resolved #reference chain, only values != pragma default
  "llvmpipe_x_crtpi_mode_s": 6.1 }                                     // measured by render_ref --time at 1920x1080 (T1)
```
Converter resolves the preset with RetroArch rules (SPEC Part 2 §3.3): `#reference` relative to the file, missing reference = warning + skip, `$VID-DRV$`-style wildcards fall back to the literal path, tolerate a stray trailing quote, later keys override, texture paths relative to the defining file. It asserts the resolved pass list equals the root 17-pass list (only `scale1` may differ: stored in `pass_overrides`).
**Value precedence at runtime:** pragma default → `preset.params` → `KokoSpec.params` (user, empty in the interim) → `mode_s.force` (always last in Mode S).

Interim preset list (`tools/fork-dev/shaders/slang/koko-presets.json`, manifest order = L1/R1 order):
| id | title | upstream | set | extra params | why |
|---|---|---|---|---|---|
| light | koko Light | Presets_HiresGames_Fast/Presets-ng/Monitor-Screen_Hmask-Screen_SlotMask.slangp | std | DO_BLOOM=0 DO_HALO=0 DO_IN_GLOW=0 | default; weak GPUs |
| bare | koko Bare | koko-aio-ng.slangp | std | — | floor cost (everything off) |
| slotmask | koko SlotMask | Presets-ng/Monitor-Screen_Hmask-Screen_SlotMask.slangp | std | — | default CRT |
| slotmask-fast | koko SlotMask Fast | Presets_HiresGames_Fast/…/Monitor-Screen_Hmask-Screen_SlotMask.slangp | std | — | scale1=1 |
| slotmask-nofb | koko SlotMask (no last feedback) | same as slotmask | nolastfb | — | bandwidth test on device |
| balanced | koko Balanced | Presets-ng/Monitor-Balanced.slangp | std | — | |
| lottes | koko Lottes | Presets-ng/Monitor-Lottes-ShadowMask.slangp | std | — | |
| tv-ntsc | koko TV NTSC | Presets-ng/TV/Tv-NTSC-Generic.slangp | std | — | |
| tv-ntsc-md | koko TV NTSC MD | Presets-ng/TV/Tv-NTSC-Megadrive-Genesis.slangp | std | — | heaviest (8.8x llvmpipe, bezel on) |

### 1.8 Worked example: pass 1 (`fxaa` / `upscale_pass`), SNES 256x224, V = 1240x1080
Preset lines: `shader1 = shaders-ng/fxaa.slang, alias1 = "upscale_pass", scale_type1 = source, scale1 = 2.0, mipmap_input1 = "true", wrap_mode1 = "mirrored_repeat", float_framebuffer1 = "true", filter_linear1 = "true"`; pass 2 `filter_linear2 = true, wrap_mode2 = "mirrored_repeat"`; pass 0 `filter_linear0 = "true", wrap_mode0 = "mirrored_repeat"`; pass 7 avglum `filter_linear7 = true, wrap_mode7 = clamp_to_border`.
```json
{ "index": 1, "name": "fxaa", "alias": "upscale_pass",
  "vert": "fxaa.vert.glsl", "frag": "fxaa.frag.glsl",
  "scale": { "x": {"type":"source","factor":2.0}, "y": {"type":"source","factor":2.0} },
  "format": "RGBA16F", "feedback": false, "mip_levels_output": false,
  "samplers": [
    { "name": "colortools_and_ntsc_pass", "src": {"kind":"PassOutput","pass":0}, "filter":"linear", "wrap":"mirrored_repeat", "mipmap": true },
    { "name": "colortools_and_ntsc_passFeedback", "src": {"kind":"PassFeedback","pass":0}, "filter":"linear", "wrap":"mirrored_repeat", "mipmap": false },
    { "name": "avglum_passFeedback", "src": {"kind":"PassFeedback","pass":7}, "filter":"linear", "wrap":"clamp_to_edge", "mipmap": false } ] }
```
Consequences the runtime derives: pass 0's two targets are allocated with full mip chains (`mip_levels_output: true` on pass 0 because this binding has `mipmap: true`); `glGenerateMipmap` on pass 0's current texture right after pass 0 draws. Target 1 = RGBA16F 512x448 (source x2 of pass 0's 256x224). Uniforms this pass actually uses (grep of the converted frag): `params.SourceSize` (=(256,224,1/256,1/224)), `params.OutputSize` (=(512,448,…)), `global.DO_FXAA @616`, `global.DO_RF_NOISE`, `global.DO_WTFL`, `global.OriginalFPS @192`, `global.PIXELGRID_INTR_FLICK_POWR`, `global.RF_NOISE_SPARK`, `global.RF_NOISE_STRENGTH`; vertex: `params.FrameCount` (flicker, `% 3u`, `mod(…,120)`), `global.MVP @0` = column-major `[2,0,0,0, 0,2,0,0, 0,0,1,0, -1,-1,0,1]`. Units at link: colortools_and_ntsc_pass→0, colortools_and_ntsc_passFeedback→1, avglum_passFeedback→2. Per frame for this pass the runtime does: bind FBO 1, viewport 512x448, `UseProgram`, `Uniform1ui(FrameCount)`, 3× (`ActiveTexture`, `BindTexture`, `BindSampler`), draw. Everything else was set at build.

---

## 2. Rust design (`G:koko/`)

### 2.1 Files and public API
```
G:koko/mod.rs        pub types, re-exports, MODE_S_REQUIRED, KokoRunner (state machine, build-then-swap)
G:koko/manifest.rs   serde structs (1.x), load(root)->Manifest, validate(), resolve_values(), scale math  (no GL)
G:koko/library.rs    KokoLibrary { manifest, root, glsl: HashMap<(set, pass), (String, String)>, bytes }   (file IO, no GL)
G:koko/caps.rs       KokoCaps::check(&GlInfo) -> Result<KokoCaps, KokoError>
G:koko/program.rs    ProgramSet: compile/link 17 passes, UBO offset check, push locations, sampler units
G:koko/targets.rs    Target, alloc/clear/resize, byte accounting
G:koko/samplers.rs   SamplerCache: GL sampler objects keyed (filter, wrap, mipmap)
G:koko/ubo.rs        UboImage: Vec<u8> image + GL buffer, typed writers
G:koko/chain.rs      KokoChain: run(), warm-up, black check, readback (test-support)
G:koko/timer.rs      GpuTimer (EXT_disjoint_timer_query), CPU submit time, crt-pi baseline helper
G:koko/error.rs      KokoError + Display
```
```rust
pub struct KokoSpec { pub root: PathBuf, pub preset: String, pub params: Vec<(String, f32)>, pub original_fps: f32 }
pub struct KokoPresetInfo { pub id: String, pub title: String, pub cost_hint: Option<f32> }
pub fn koko_presets(root: &Path) -> Result<Vec<KokoPresetInfo>, KokoError>;      // reads manifest only; runtime uses it for L1/R1 + titles
pub enum KokoEvent {
    Applied { preset: String, compile_ms: u32, build_ms: u32, warm_ms: u32, fbo_bytes: usize, input: (u32,u32), v: (u32,u32) },
    Failed { preset: String, error: KokoError },
    Timing { preset: String, v: (u32,u32), input: (u32,u32), gpu_ms_avg: f32, gpu_ms_p95: f32, samples: u32, cpu_submit_us: u32 },
    PassTiming { preset: String, v: (u32,u32), ms: Vec<f32> },                  // every 10 s, 17 values
    Baseline { v: (u32,u32), crtpi_ms: f32 },
    NoTimer,                                                                   // once: EXT_disjoint_timer_query absent
    Resized { input: (u32,u32), v: (u32,u32), fbo_bytes: usize } }
pub enum KokoError { Io{path:String,msg:String}, Manifest(String), UnknownPreset(String), NeedsEs3, NoFloatTargets,
    MissingGlFunction(&'static str), TooFewTextureUnits{need:u32,have:i32}, Compile{pass:String,stage:&'static str,log:String},
    Link{pass:String,log:String}, Layout{pass:String,member:String,msg:String}, UnknownUniform{pass:String,name:String},
    Fbo{pass:String,status:u32}, TooBig{w:u32,h:u32,max:u32}, TooMuchMemory(usize), GlError(u32), BlackOutput }
impl std::fmt::Display for KokoError   // one line; Compile/Link carry the full driver log after ": "
impl Compositor {
    pub fn set_koko(&mut self, spec: Option<KokoSpec>);       // IO now (manifest+GLSL, cached by root+mtime), GL at next draw with a frame
    pub fn take_koko_events(&mut self) -> Vec<KokoEvent>;     // mem::take; empty Vec does not allocate
    pub fn koko_active(&self) -> bool;
    pub fn upload_game_redraw(&mut self, xrgb8888: &[u8]);                    // no FrameCount bump (E.4)
    pub fn upload_game_sized_redraw(&mut self, xrgb8888: &[u8], size: (u32, u32));
    #[cfg(feature = "test-support")] pub fn koko_output(&self) -> Option<(u32, u32, Vec<u8>)>;   // final pass RGBA8, top row first
    #[cfg(feature = "test-support")] pub fn koko_stats(&self) -> KokoStats;  // { chain_runs, programs_compiled, program_ids: Vec<u32>, parity }
    #[cfg(feature = "test-support")] pub fn koko_force_caps(&mut self, float_targets: bool);
}
```
`lib.rs`: `mod koko; pub use koko::{KokoSpec, KokoEvent, KokoError, KokoPresetInfo, koko_presets};` (+ `KokoStats` under test-support).
`crates/slot-gfx/Cargo.toml`: add `serde = { version = "1", features = ["derive"] }`, `serde_json = "1"` (both already in Cargo.lock: no version change, `--locked` stays green).

### 2.2 Internal structs
```rust
pub(crate) struct KokoRunner { lib: Option<Arc<KokoLibrary>>, spec: Option<KokoSpec>, state: State,
    programs: Option<(String /*glsl_set*/, ProgramSet)>, chain: Option<KokoChain>, caps: Option<KokoCaps>,
    events: Vec<KokoEvent>, frame_count: u32, dirty: bool, context_lost: bool }
enum State { Off, Pending /* spec set, not built */, Active, Failed /* until spec changes */ }
struct ProgramSet { passes: Vec<PassProgram>, compile_ms: u32 }
struct PassProgram { prog: GLuint, frame_count_loc: GLint, frame_dir_loc: GLint,
    binds: Vec<SamplerBind>, push: Vec<PushSlot> /* (loc, gl_type, src) for statics */ }
struct SamplerBind { unit: u32, src: TexSrc, sampler: GLuint }
#[derive(Clone, Copy)] enum TexSrc { Source, Original, Output(u8), Feedback(u8), Lut(u8) }
struct Target { tex: [GLuint; 2], fbo: [GLuint; 2], size: (u32, u32), half: bool, levels: i32, feedback: bool }
struct UboImage { bytes: Vec<u8> /*1204*/, buf: GLuint, writes: Vec<UboSlot> /* (offset, ty, src) */, frame_time_at: Option<usize> }
pub(crate) struct KokoChain { targets: Vec<Target>, luts: [GLuint; 1] /* the shared 1x1 blank */, lut_index: Vec<u8>,
    samplers: SamplerCache, ubo: UboImage, vbo: GLuint, parity: usize, input: (u32, u32), v: (u32, u32),
    fbo_bytes: usize, timer: GpuTimer }
```

### 2.3 Plug-in into `G:pipeline.rs` / `G:fbo.rs` (exact changes)
`G:pipeline.rs`:
1. `GamePass` gains `koko: crate::koko::KokoRunner`, `canvas_fbo: GLuint`, `canvas_size: (u32, u32)`; `new()` sets `KokoRunner::default()`, `0`, `(out_w(), OUT_H)`.
2. `pub(crate) fn set_canvas_target(&mut self, fbo: GLuint, size: (u32,u32))` (called from `Compositor::begin_frame`).
3. `upload_sized(&mut self, px, size)` → `upload_sized_inner(px, size, new_frame: true)`; new `upload_sized_redraw` → `new_frame: false`. After `TexSubImage2D`: `self.koko.on_upload(new_frame)` (new frame: `frame_count = frame_count.wrapping_add(1)`, `dirty = true`; redraw: `dirty = true` only). `upload`/`upload_redraw` likewise.
4. `pub fn draw(&self, quad)` → `pub fn draw(&mut self, quad)`. At the top: `if self.fit != Fit::Canvas && self.koko.wants_draw() { if self.draw_koko(quad) { return } }` (GB family `Fit::Canvas` never enters: interim excludes it; `wants_draw()` is false there and the runtime does not offer Custom on handhelds).
5. `fn draw_koko(&mut self, quad) -> bool`: `canvas = [0,0,out_w(),OUT_H]`, `out = canvas.zw * fbo_scale`, `window = fit_window(self.fit, self.size, out)` (`top` → `window[1] = 0`), **V = (round(out.0 / window[2]), round(out.1 / window[3]))**, clamped to `[1, min(4096, max_texture_size)]` (else `TooBig` → fail). Then `self.koko.prepare_and_run(self.game, self.size, V, aspect, self.canvas_fbo, self.canvas_size)` (build/resize/run as needed, restores GL state, returns `Some(out_tex)` or `None` on failure/off). On `Some(tex)`: `self.build(ScreenEffect::None, LcdEffect::Off)` once (kept), then the existing uniform-setting body of `draw_source` with that program: `draw_source_with(program_slot(None, Off), tex, quad, window, V, WHOLE_TEXTURE, canvas)`. That gives Pixel AA at 1:1 (or with Overscale crop), power animation (`screen_rect_in(area, power)`), BFI gain, `top` exactly as the builtin path. Refactor: `draw_source` becomes `draw_source_with(slot: usize, …)` and the old name calls it with `program_slot(self.effect, self.lcd)`.
6. `aspect` for `OriginalAspect(Rotated)`: `match fit { Aspect(a)|Integer(a)|Overscale(a) if a > 0 => a, _ => w/h }`.
7. `abandon_context()` → also `self.koko.abandon()`; `restore_settings_into(&self, t)` → `t.koko.restore_from(&self.koko)` (copies `spec`, `lib: Arc`, `frame_count`; state → Pending; no GL); `recovery_bytes()` += `self.koko.cpu_bytes()`; `Drop`: `KokoRunner` has its own `Drop` that deletes names unless `context_lost`.
8. `draw_still` unchanged (save-state thumbnails get Pixel AA under Custom).

`G:fbo.rs`: `begin_frame` → `self.game.set_canvas_target(self.fbo, self.size)`; add the 5 `Compositor` methods of 2.1 delegating to `self.game`; `draw_game`/`draw_list` unchanged in text (`self.game.draw(&self.quad)` now takes `&mut self.game`, disjoint field borrow, compiles).
No change: `shaders.rs`, `power.rs`, `bezel.rs`, `lcd3x.rs`, `EFFECTS`.

### 2.4 Sizes, targets, formats
- Pass size: `source`: factor × previous pass size (pass 0: input = game frame size); `viewport`: factor × V; `absolute`: factor px. Round to nearest, min 1. Interim pass sizes (256x224, V 1240x1080): p0 256x224, p1-6 512x448, p7 128x112… exactly as SPEC 2.2 (p14 96x64, p15 128x128, p16 = V).
- Allocation: `glTexStorage2D(GL_TEXTURE_2D, levels, RGBA16F|RGBA8, w, h)` (immutable); `levels = floor(log2(max(w,h)))+1` iff `mip_levels_output`, else 1. FBO per texture, `glCheckFramebufferStatus` → `Fbo{status}`. Feedback passes get two textures/FBOs, others one (index 0 always).
- Clear every new texture to 0 (`glClearBufferfv(GL_COLOR, 0, [0;4])` on its FBO) at allocation and on any resize.
- Budget: Σ w·h·(8 if half else 4)·(2 if feedback else 1)·(4/3 if mips) ≤ 256 MiB else `TooMuchMemory`. Expected ≈ 31 MB at 1920x1080 SNES (SPEC 2.5).
- **RGBA16F policy:** `caps.float_targets = es_major ≥ 3 && (has("EXT_color_buffer_half_float") || has("EXT_color_buffer_float"))`. False → `NoFloatTargets`, never RGBA8 fallback (koko stores negatives and >1).
- Resize triggers: input size change or V change → re-allocate all targets (programs kept), clear, recompute static push sizes + UBO size members, `Resized` event. No warm-up on resize (koko's own RESSWITCH transient ~0.4 s, upstream behaviour). Preset change with the same glsl_set → keep programs, reapply static uniforms, reallocate only if a pass size changed, warm-up.

### 2.5 Per-frame run (`KokoChain::run`), zero allocation
Pre: `gl::Disable(BLEND)` (remember `IsEnabled(BLEND)`), bind the chain VBO: attrib 0 `(2, FLOAT)` + attrib 1 `(2, FLOAT)` from the same 0..1 quad buffer (Position gets z=0,w=1 by default), `BindBufferBase(UNIFORM_BUFFER, 0, ubo.buf)`.
UBO: `frame_time_at` ← `FrameTimeDelta = round(1e6 / original_fps)` (deterministic; RetroArch passes the measured delta: deliberate deviation, see 7); write once per run with `BufferSubData` of the dirty range only (normally 4 bytes; full 1204 after build/resize/param change).
For pass i in 0..17: `cur = parity` for feedback targets (0 otherwise); bind `fbo[cur]`, viewport target size; `UseProgram`; `Uniform1ui(frame_count_loc, frame_count)` (skip −1); for each bind: `ActiveTexture(unit)`, `BindTexture(tex_of(src))`, `BindSampler(unit, sampler)` where `Source` = input (i=0: game texture; else output i−1 at its index), `Output(n)` = `targets[n].tex[cur_n]` (cur of the *same* run), `Feedback(n)` = `targets[n].tex[1 - parity]`, `Lut` = blank. `DrawArrays(TRIANGLE_STRIP, 0, 4)`. If `targets[i].levels > 1`: `BindTexture(out); GenerateMipmap`.
Post: `parity ^= 1` (only feedback targets alternate), `BindSampler(u, 0)` for every unit used (else slot's own programs would sample with koko's sampler state), `ActiveTexture(TEXTURE0)`, `DisableVertexAttribArray(1)`, `BindBufferBase(UNIFORM_BUFFER, 0, 0)`, rebind `canvas_fbo`, `Viewport(0,0,canvas_size)`, restore BLEND.
Output = final pass texture of the run just made (`tex[cur]` if feedback). Present every refresh; run the chain only when `dirty` (new frame, redraw upload, build, resize, params). Static per-program uniforms (`params.SourceSize/OriginalSize/OutputSize/avglum_passFeedbackSize`, `Rotation=0`, the 14 push params, sampler units) are set once at build/resize/param change: GL program state persists.
Per-frame CPU: 17 × (FBO bind, viewport, program, 1 uniform, ≤14 tex+sampler binds, draw) + 1 small BufferSubData; no `glGetUniformLocation`, no `glGet*` except one `IsEnabled(BLEND)`.

### 2.6 Build-then-swap and "never a black screen"
`prepare_and_run` when `state == Pending` and a frame exists:
1. `KokoCaps::check(&gl_info())` (cached per context): ES major ≥ 3 (from `GlInfo.version` "OpenGL ES 3.x"), float targets, `MAX_TEXTURE_IMAGE_UNITS ≥ requires.texture_units`, and `is_loaded()` for `GenSamplers BindSampler SamplerParameteri BindBufferBase GetUniformBlockIndex UniformBlockBinding GetActiveUniformsiv Uniform1ui TexStorage2D GenerateMipmap ClearBufferfv BlitFramebuffer GenQueries BeginQuery EndQuery GetQueryObjectuiv` → else `MissingGlFunction(name)`. Desktop GL (old `TestEgl::new()`, macOS host) → `NeedsEs3`.
2. Programs: if `programs` is absent or its set ≠ preset's `glsl_set`: compile + link all 17 (`program.rs`), bind attribs `Position`=0 `TexCoord`=1 before link (harmless with explicit layouts), `GetUniformBlockIndex("UBO")` → `UniformBlockBinding(…, 0)`; enumerate active uniforms (`GetProgramiv(ACTIVE_UNIFORMS)`, `GetActiveUniform`, `GetActiveUniformsiv(UNIFORM_BLOCK_INDEX, UNIFORM_OFFSET)`): block members (GL names `UBO.X` or `X`, strip through the last '.' only for block members) must exist in `manifest.ubo.members` with the same offset and GL type (`FLOAT 0x1406, UNSIGNED_INT 0x1405, INT 0x1404, FLOAT_VEC4 0x8B52, FLOAT_MAT4 0x8B5C`) → else `Layout`; `params.X` → push member (must exist, type match) → location cached; `sampler2D` (0x8B5E) → must have a BIND in the pass → unit assigned once with `Uniform1i`; anything else → `UnknownUniform`. Compile log + per-program ms kept for the Debug Log.
3. Targets + samplers + UBO image + blank LUT + VBO + timer queries (new names; the old chain stays intact until step 6).
4. Warm-up: run the chain `WARMUP_RUNS = 32` times on the current frame with `frame_count` advancing (hides koko's cold-start transient: frames 0-12 erratic, measured on llvmpipe).
5. Checks: `GetError() == NO_ERROR` else `GlError`; black check: `BlitFramebuffer` final output → 8x8 RGBA8 scratch FBO (LINEAR), one `ReadPixels` of 256 bytes; if every channel < 2/255 while the game texture is not black (same 8x8 blit of the input, mean > 8/255) → `BlackOutput`.
6. Swap: drop the old `KokoChain` (and old `ProgramSet` if replaced), state Active, `Applied` event with times and bytes. On any error: delete every new name, keep the previous chain if one was Active (preset switch keeps the last koko look), else state Failed → `GamePass` uses the builtin path (Custom's effect = `ScreenEffect::None` = Pixel AA), `Failed` event. Failed is retried only when `set_koko` gets a different spec.
- Runtime GL error during a run (`OUT_OF_MEMORY` checked once per 300 runs and on resize): drop chain, Failed event, builtin path.
- **Context loss:** `abandon()` marks all names lost (no deletes); after `restore_after_context_loss` the copied runner is Pending and rebuilds (incl. programs) on the first draw after the recovery re-upload. Failure → builtin + Failed event.
- No compile cache (program binaries) in the interim: compile ms are logged per program so we learn whether a cache is needed.

### 2.7 Timing (`timer.rs`), the point of this APK
- If `GlInfo.has("EXT_disjoint_timer_query")`: ring of 4 query objects; every 30th chain run wrap the whole chain in `BeginQuery(GL_TIME_ELAPSED_EXT 0x88BF)`/`EndQuery`; poll `GetQueryObjectuiv(QUERY_RESULT_AVAILABLE)` on later frames (never block), read `QUERY_RESULT` (u32 ns: fine below 4.29 s); discard when `GetIntegerv(GL_GPU_DISJOINT_EXT 0x8FBB)` is set. Every 5 s of samples → `Timing` (avg, p95 over a fixed `[f32; 64]` ring). Every 10 s one run is timed pass by pass (17 sequential queries, collected over the next frames) → `PassTiming`. Absent extension → one `NoTimer` event; CPU submit time (Instant around `run`) is still reported in `Timing` with `gpu_ms_* = NaN`.
- Baseline: after each Applied/Resized with the timer, `GamePass` draws the builtin **CrtPi** uber program (`program_slot(CrtPi, Off)`) from the game texture into a scratch RGBA8 FBO of size V, 8 timed draws, deleted after → `Baseline { v, crtpi_ms }`. Ratio = koko avg / crtpi (Q1 data).
- Runtime log format (tag `shader`, Info): `koko applied preset=slotmask set=std in=256x224 V=1240x1080 compile_ms=… build_ms=… warm_ms=… fbo_mib=31.2`; `koko timing preset=slotmask V=1240x1080 in=256x224 gpu_ms avg=3.41 p95=3.90 n=10 crtpi_ms=0.52 ratio=6.6 cpu_submit_us=180`; `koko passes preset=… ms=[0.21,0.40,…]`. Renderer is already on the `gl:` line.

---

## 3. Settings / UI (interim, minimal; `A:`)

### 3.1 Types
- `settings.rs`: append `Shader::Custom` **last** in the enum (serde `"custom"`). Append to `Shader::HOME` only (`[Self; 16]`); GBA/GB/GBC/DMG/LCD unchanged in the interim (GB family / NGP / WS koko = parked task T8). `effect()`: `Custom => ScreenEffect::None`; `bends/has_settings/includes_gba_color`: false (fall-through `matches!` already false).
- `pub static KOKO_AVAILABLE: AtomicBool` (false by default) in `settings.rs`; `Settings::change` for keys 47, 48, 49, 70, 73, 103: after `step`, if the result is `Custom` and `!KOKO_AVAILABLE` step once more in the same direction (public build / no bundle: Custom never appears). Load-time normalization (`:1145-1156`) needs no change (Custom ∈ HOME); a stored `"custom"` on a build without koko renders Pixel AA and shows "Custom" (acceptable, only personal builds write it).
- New field `#[serde(default)] pub koko_presets: BTreeMap<String, String>` (system key → preset id; `String`s keep `Eq`). Keys from `fn koko_key(p: Platform) -> Option<&'static str>`: nes (=fds), snes, md, psx, tgcd, neogeo. Accessors `koko_preset_for(p) -> Option<&str>`, `set_koko_preset_for(p, id)`. Missing/unknown id → first manifest preset (`light`).
- `emulation.rs` (SPEC F.3 subset): `EmulationProfile` (stays `Copy`) gains `pub screen_custom: Option<bool>`; `sanitize()` enforces `screen_shader != Some(Custom)` (moves it into `screen_custom = Some(true)`); `change_visual_and_gameplay` shader keys: new view value Custom → `screen_custom = Some(true)` (leave `screen_shader`), builtin → `screen_shader = Some(v), screen_custom = Some(false)`; `apply_visual_and_gameplay`: `Some(true)` → `set_shader_for(p, Custom)`; `Some(false)` with system Custom and `screen_shader` None → `set_shader_for(p, Shader::HOME[0..15]` default for that system). Per-game koko preset: none (the game uses its system's `koko_presets` entry; L1/R1 in game changes the system's preset; documented interim behaviour).

### 3.2 Runtime (`A:runtime.rs`)
- `static KOKO_ROOT: Mutex<Option<PathBuf>>`; JNI `nativeSetShaderRoot(path: String?)` (T3a in `A:runtime/jni_exports.rs`) stores it and sets `KOKO_AVAILABLE = koko_presets(&root).is_ok_and(|p| !p.is_empty())`.
- `apply_game_look()`: if `self.game_shader() == Shader::Custom` → `self.apply_koko()`, else `self.gpu.set_koko(None)`. `apply_koko()`: root from `KOKO_ROOT` (None → `set_koko(None)` + one message per launch "Custom shaders aren't installed in this build."), preset = `settings.koko_preset_for(platform)` validated against `koko_presets(root)` (cached `Vec<KokoPresetInfo>` in `Engine.koko_list`, refreshed when the root changes), `original_fps` from the session's AV info (60.0 if none), `params: vec![]`; also force `self.gpu.set_lcd_effect(Off)`.
- Event pump: once per refresh after the game draw (next to the existing per-frame draw at `A:runtime.rs:8815-8860`): `for e in self.gpu.take_koko_events()` → `debug_log::log(Info|Error, "shader", line)`; `Failed` also `set_message(format!("Couldn't load {title}: showing the plain picture. Details in the Debug Log."))`; `Applied` after an L1/R1 press → `set_message(format!("Custom: {title} ({i}/{n})"))`.
- **L1/R1 cycling** (`fn cycle_koko(&mut self, platform, next: bool)`: step through `koko_list` with wrap, `set_koko_preset_for`, `persist_settings()`, `apply_game_look()`, `redraw_paused_game()` if a game runs, message `"Custom: koko SlotMask (3/9)"`):
  - `ShelfOverlay::PauseScreenSettings { row }` (`:4403`): insert **before** the existing `102 | 103 => if self.screen_page_sizes()` arm: `102 | 103 if self.pause_screen_page_key(row).is_some_and(is_home_shader_key) && self.game_shader() == Shader::Custom => self.cycle_koko(platform, code == 103)`.
  - `ShelfOverlay::ScreenSystemSettings { platform, row }` (`:4757`): add `102 | 103 if Self::system_page_keys(platform).get(row).copied().is_some_and(is_home_shader_key) && self.settings.shader_for(platform) == Shader::Custom => self.cycle_koko(platform, code == 103)`.
  - Everywhere else L1/R1 keep their meaning (screen size step etc.).
- SELECT shortcut (`shortcut`, `:2733`): add `Shader::Custom =>` arm that skips `hud.toast` and calls `set_message(format!("Custom: {title}"))` (restructure: compute `Option<Toast>`).
- `setting_face` (`:1073`): `Shader::Custom => 26` (`SETTING_VALUE_NAMES[26] == "Custom"`, existing).
- `redraw_paused_game` (`:6307`) → `upload_game_redraw` / `upload_game_sized_redraw`; recovery re-upload (`A:runtime/jni_exports.rs:21`) → `upload_game_redraw`.
- Mode S parameter forcing lives in the manifest (`mode_s.force`) and is applied in slot-gfx; slot-gfx asserts at load that `force` contains `MODE_S_REQUIRED = ["DO_BEZEL","DO_BG_IMAGE","DO_AMBILIGHT"]` = 0 (else `Manifest` error). 1x1 blank textures for all LUTs are slot-gfx's job (`lut_policy: "blank"`). No parameter page.
- Curvature row: hidden automatically (`Custom.bends() == false`). Home systems have no LCD Effect row. Bezel and Screen Size rows: unchanged (Mode S).

### 3.3 Index tables that must change together (SPEC G.8 subset)
| Table | File | Change | Guard |
|---|---|---|---|
| `Shader` enum | `A:settings.rs:615` | `Custom` appended last | serde round-trip test |
| `Shader::HOME` | `A:settings.rs:665` | `[Self;16]`, Custom last | update `settings.rs:2249` (`HOME.len() == 15` → 16) and the loop at `:2241` |
| `Shader::effect` | `A:settings.rs:681` | `Custom => None` | exhaustive match |
| `setting_face` shader closure | `A:runtime.rs:1073-1087` | `Custom => 26` | exhaustive match + `custom_shader_shows_custom` |
| toast match in `shortcut` | `A:runtime.rs:2733-2762` | Custom arm, no toast | exhaustive match |
| `SETTING_VALUE_NAMES` / `MENU_TEXT` / `LIBRARY_ROWS` / cursor ids | — | **unchanged** | `ui_feedback_tests.rs:706` stays green |
Rule: run `cargo test -p slot-android --features runtime-tests --lib ui_feedback` after every UI edit.

---

## 4. Android / Kotlin + injection (personal APK only)

### 4.1 Kotlin (`K:`)
- New `K:ShaderLibrary.kt`:
  - `fun seedKoko(context: Context): File?` — `assets.list("shaders/koko")` empty → log `"Bundled koko shaders: none"`, return null (public build). Read `assets/shaders/koko/manifest.json`, take its `"sha256"`; if `filesDir/Shaders/koko/.manifest-sha` equals it → return the dir. Else copy every `files[]` path (+ manifest.json, LICENSE, NOTICE.txt) to `filesDir/Shaders/.koko.tmp/`, rename old `koko/` → `.koko.old/`, tmp → `koko/`, write `.manifest-sha`, delete old; log count, bytes, ms (tag `SlotShaders`). Return the dir or null on error (logged).
  - Pure helper `internal fun needsCopy(assetSha: String?, installedSha: String?): Boolean` (JVM-testable).
- `K:MainActivity.kt`: `external fun nativeSetShaderRoot(path: String?)`; in the `gameLoader.execute { … }` block at `:1452` right after the BIOS seeding: `nativeSetShaderRoot(ShaderLibrary.seedKoko(this)?.absolutePath)` inside the same try (a koko failure must not hide the BIOS log).
- JVM test `android/app/src/test/java/fyi/slot/konkr/ShaderLibraryTest.kt`: `same_sha_needs_no_copy`, `changed_or_missing_sha_copies`, `null_asset_sha_never_copies`.

### 4.2 Injection (`tools/fork-dev/personal-apk/`)
- New `add_koko.py`: `python3 add_koko.py <in.apk> <out.apk> <bundle dir>` and importable `inject(zout, names: set, bundle_dir) -> (count, bytes)`. Validates: `manifest.json` parses, `schema == 1`, every `files[]` exists with matching sha256, recomputed top `sha256` matches, no path contains `Duimon` / `..` / absolute; writes `assets/shaders/koko/<path>` (text `ZIP_DEFLATED` level 9), plus manifest.json, LICENSE, NOTICE.txt, `src/**`; asserts no duplicate names; exits ≠ 0 on any failure.
- `add_bios.py`: new `--koko DIR` option: drops existing `assets/shaders/koko/*` while copying and calls `add_koko.inject` (one rewrite). Existing usage unchanged.
- `make-personal-apk.sh`: (a) `KOKO_BUNDLE` env, default first existing of `/mnt/e/Projects/slot-for-kpa/koko-bundle/current` and `E:/Projects/slot-for-kpa/koko-bundle/current` (a copy, not a symlink, on Windows); prints `"koko: <bundle_id>"` or `"koko: none"`; passes `--koko`. (b) Tag argument `run:<run id>` → `gh run download <id> -R andrewjose/slot-for-kpa -n slot-test-debug-apk -D "$work/art"` and use `$work/art/app-debug.apk` instead of a release asset. (c) Final check lists `assets/shaders/koko/manifest.json`. CI never sees the bundle.
- `.github/workflows/test-apk.yml`: `workflow_dispatch: inputs: publish: { type: boolean, default: false }`; the "tag v$name already exists" check, the "Publish the fork release" step and the `rollbacks` job run only `if: github.event_name == 'push' || inputs.publish`. Push behaviour unchanged. The artifact upload stays unconditional.
- Test `tools/fork-dev/personal-apk/test_add_koko.py` (unittest, builds a fake APK zip + a tiny fake bundle): `test_injects_all_files_once`, `test_bad_sha_exits_nonzero`, `test_duimon_path_refused`, `test_reinject_replaces_old_koko`.

### 4.3 Licence
`NOTICE.txt` (generated by `build_koko_bundle.py`): koko-aio-slang URL + full commit + "GPL-3.0, see LICENSE", converter path + slot commit, tool versions, "the GLSL in glsl/ is converted from the slang sources in src/ by tools/fork-dev/shaders/slang/build_koko_bundle.py", "Personal build only, not for distribution". Ship `LICENSE` verbatim and `src/` (corresponding source, ≈0.41 MB). Nothing koko-derived is committed to the public repo; the repo holds only scripts, `koko-presets.json` and our own mini fixture (GPL-3.0-or-later). Size budget: ≈1.3 MB GLSL (two sets) + 0.4 MB src, ≈0.4 MB deflated in the APK.

---

## 5. Converter in the repo (`tools/fork-dev/shaders/slang/`)
| File | From | Job |
|---|---|---|
| `slang2gles.py` | `tooling/shader-survey/slang/slang2gles.py` | preprocess (RA `glslang_util.c` rules), glslang → SPIR-V, SPIRV-Cross `--es --version 300`, varying renames, fix-ups (`mediump→highp`, strip noperspective ext + qualifier); NEW: `optional_text` argument replacing `config/config-user-optional.txt` (glsl sets), `spirv-cross --reflect` member tables with offsets |
| `koko_manifest.py` | `resolve.py` + parse in `slang_render.py` | RA preset resolution (3.3 rules), pass metadata, sampler-state rules (1.6), semantic map (1.3), parameters (1.4), presets (1.7), validation |
| `build_koko_bundle.py` | new | `--koko <clone> --out <dir> [--expect-commit c175a679…] [--presets koko-presets.json]`: refuse if the clone HEAD ≠ expected or dirty; convert both sets; assert the UBO/push declarations are byte-identical across all 34 stages; write manifest, files, sha256, LICENSE, NOTICE, src |
| `koko-presets.json` | new | the 9 rows of 1.7 |
| `render_ref.py` | `slang_render.py` | manifest-driven reference renderer: `--bundle D --preset ID --mode-s --vp W H --in 256 224 --warmup 32 --frames 8 --png P --sig S [--time]`; also `--from-slangp` = the old prototype path for cross-checking; uses the same `FrameTimeDelta = round(1e6/60)`, 1x1 blank LUTs, same test frame (5.1) |
| `sig.py` | new | signature: `{size, blocks 32x24 RGB means, row luma means (centre 50% cols), col luma means (centre 50% rows), mean}` (SPEC H format) |
| `compile_check.py` | prototype | ES3 compile/link of a bundle on Mesa |
| `TOOLS.md` | new | pinned: `apt-get install glslang-tools=15.1.0-2~ubuntu0.24.04.2 spirv-cross=2021.01.15+1.3.239.0-1build1 python3-numpy python3-pil libegl1 libgles2 libgl1-mesa-dri` (Ubuntu 24.04 / WSL Ubuntu 24.04); the script checks `glslangValidator --version` and records versions |
| `test_koko_bundle.py` | new | unittest (5.2) |
`tooling/shader-survey/slang/` stays as the historical prototype (README line pointing to the new folder). `gles.py`: import from `tooling/shader-survey/gles.py` via a path relative to the script (no `/home/claude` paths anywhere; fix `slang_render.py`'s hard-coded `/home/claude/...` and `pragma_defaults` path in the copy).

### 5.1 Test frame (Python and Rust identical)
256x224 RGB, black; 8 bars `y 8..56`, `x 8+30k..8+30k+26`, colours `(0,0,0) (255,255,255) (228,0,88) (0,120,248) (0,184,0) (248,184,0) (104,68,252) (252,160,68)`; `y 64..96` horizontal gradient `linspace(0,255,256)` grey; `y 104..160 step 2, x 8..120` white lines; `y 104..160, x 136..248` 4x4 checker (`((y//4 + x//4) % 2) * 255`). Rust helper `tests/support/koko_frame.rs::test_frame_xrgb() -> Vec<u8>` (B,G,R,X byte order for `upload_game_sized`).

### 5.2 Converter tests (`test_koko_bundle.py`, need the koko clone via `KOKO_SRC`, skip otherwise)
`test_seventeen_passes_five_feedback`, `test_ubo_and_push_identical_in_all_stages`, `test_every_ubo_member_has_a_source`, `test_unmapped_constants_are_only_placeholder_and_leddrivestate`, `test_every_sampler_has_one_binding`, `test_alias_reads_use_next_pass_state`, `test_border_maps_to_edge`, `test_pass0_output_needs_mips`, `test_preset_params_are_known_ids`, `test_presets_differ_only_in_scale1_and_params`, `test_mode_s_force_has_required`, `test_no_mediump_no_noperspective`, `test_sha256_matches_files`, `test_manifest_render_matches_slangp_render` (needs EGL; 3 presets; sigs equal within 0.5/255), `test_mini_fixture_sigs_match_committed` (renders `crates/slot-gfx/tests/fixtures/koko-mini` and compares to its committed `.sig.json`).

---

## 6. Work breakdown

Branch base: `shader-koko` (7c92e66). GL tests need `TestEgl::new_es()` / `gl_info()` from `shader-s0`: **T2 branches from `shader-s0`** (afe6ad1 or later) and the integrator merges s0 first. Each agent: checkpoint after every step to `RESUME.md`-style notes in its worktree AND copy to `E:\Projects\slot-for-kpa\koko-plan\progress-<task>.md` (`/mnt/e/...`) when reachable; commit with `git -c user.name=andrewjose -c user.email=9953619+andrewjose@users.noreply.github.com commit`; never push `build/test-apk*`.

### Wave 0 (blocking, short)
**T0 — API skeleton (Sonnet, ~1 h).** Branch `koko-api` off `shader-s0`. Owns: `G:koko/mod.rs` (types + `KokoRunner` stub whose `prepare_and_run` returns None and queues `Failed(Manifest("not built yet"))` once), `G:koko/error.rs`, `G:lib.rs`, `crates/slot-gfx/Cargo.toml`, the 5 `Compositor` methods in `G:fbo.rs` + the `GamePass` fields/`draw(&mut self)`/upload split in `G:pipeline.rs` (2.3 items 1-4, 7). Acceptance: `cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --lib --test context_recovery --test lcd_effect --test es_fixture` green; `koko_presets()` parses `tests/fixtures/koko-mini/manifest.json` (unit test `koko_presets_lists_fixture_in_order`). T2 and T3a start from this commit.

### Wave 1 (parallel, disjoint files)
**T1 — Converter, manifest, bundle, Python reference (Sonnet build, Opus review).** Branch `koko-conv` off `shader-koko`. Owns `tools/fork-dev/shaders/slang/**` only. Inputs: `/home/claude/ext/koko-aio-slang` (c175a679), prototype scripts, `/home/claude/kout`. Steps: port scripts (5) → manifest generator → bundle `koko-c175a679-conv1` at `/home/claude/kbundle/koko-c175a679-conv1/` and a copy at `E:\Projects\slot-for-kpa\koko-bundle\koko-c175a679-conv1\` + `…\koko-bundle\current\` → render_ref Mode S PNG/sig for `light`, `slotmask`, `tv-ntsc` at 960x640 (CI golden size) and 1240x1080 → `--time` Mode-S llvmpipe ratios into the manifest → unit tests. Acceptance: all 5.2 tests pass locally; `compile_check.py` 34/34 on Mesa ES 3.2; Mode-S PNGs visually sane (no bezel, picture fills V, upright) in `E:\Projects\slot-for-kpa\shader-goldens\koko\`; the mini fixture sigs (from T2's fixture) committed under `crates/slot-gfx/tests/fixtures/koko-mini/expected/` **by T1 as a file hand-off** (T1 writes them to `/home/claude/kbundle/mini-sigs/`, T2 commits them).

**T2 — Rust runner core (Opus).** Branch `koko-core` off `koko-api`. Owns `G:koko/**`, `G:pipeline.rs`, `G:fbo.rs`, `crates/slot-gfx/tests/koko_*.rs`, `crates/slot-gfx/tests/support/koko_frame.rs`, `crates/slot-gfx/tests/fixtures/koko-mini/**`. First step: write the mini fixture (3 passes, hand-written GLSL ES 300 in the exact SPIRV-Cross shape: `layout(std140) uniform UBO { mat4 MVP; vec4 FinalViewportSize; vec4 p0Size; vec4 p0FeedbackSize; uint FrameTimeDelta; float PARAM_A; } global; struct Push { vec4 SourceSize; vec4 OriginalSize; vec4 OutputSize; uint FrameCount; float PARAM_B; }; uniform Push params;`; p0 RGBA16F feedback (writes `mix(Source, p0Feedback, 0.5) * 1.5`, i.e. values > 1), p1 source x2 linear mirrored with `mipmap_input`, reads `p0` via `textureLod(…, 1.0)`, p2 viewport RGBA8 reads Source, `p0`, `lut1`, uses `FinalViewportSize` and `FrameCount & 1u`) + its manifest; hand the fixture path to T1 for sigs. Then 2.2-2.7. Acceptance tests (ES fixture, `tests/koko_runner.rs`): `refuses_desktop_gl`, `refuses_without_float_targets` (`koko_force_caps(false)`), `mini_chain_matches_python_sig`, `feedback_targets_alternate_per_run`, `feedback_is_cleared_on_resize`, `frame_count_advances_on_new_frames_only`, `no_new_frame_skips_the_chain`, `broken_glsl_keeps_the_builtin_look` (MemFs-free: a fixture copy with a syntax error; canvas not black, `Failed` event), `black_output_is_refused`, `preset_switch_reuses_programs` (program ids unchanged), `real_context_loss_rebuilds_the_chain` (pattern of `tests/context_recovery.rs`), `present_is_upright` (top bars red-ish row above grey gradient in the canvas), `picture_geometry_matches_builtin` (canvas black-border columns/rows identical to builtin `Off` for `Fit::Aspect(8/7)`, `Integer`, `Overscale`, `Stretch`), `power_animation_keeps_target_sizes`, `samplers_and_blend_are_restored` (`GetIntegerv(SAMPLER_BINDING)` = 0 on units 0..15, BLEND as before), `timer_absent_is_graceful`. Unit (no GL, `koko::manifest::tests`): `parses_mini_fixture`, `rejects_schema_2`, `rejects_unknown_semantic`, `scale_source_viewport_absolute`, `value_precedence_default_preset_user_force`, `mode_s_required_forces_checked`, `budget_refuses_over_256_mib`. Golden (`tests/koko_golden.rs`, skip with a printed `SKIP` unless `KOKO_BUNDLE` and `KOKO_SIGS` are set): `golden_light_mode_s`, `golden_slotmask_mode_s`, `golden_tv_ntsc_mode_s` (Fit::Stretch on the 960x640 ES fixture → V = canvas; warm-up 32 + 8 uploads of the test frame; compare `koko_output()` sig, tolerances block 2/255, profiles 3/255, mean 1/255; on mismatch write PNG to `$KOKO_SIGS/../rust-out/`). Command: `CARGO_TARGET_DIR=/tmp/slotgfx-target cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --lib --test koko_runner --test koko_golden --test context_recovery --test lcd_effect --test es_fixture` (+ `KOKO_BUNDLE=/home/claude/kbundle/koko-c175a679-conv1 KOKO_SIGS=/home/claude/kbundle/sigs`).

**T3a — slot-android settings/UI/JNI (Sonnet).** Branch `koko-ui` off `koko-api`. Owns `A:settings.rs`, `A:emulation.rs`, `A:runtime.rs` (only: `KOKO_ROOT`, `apply_game_look`, `apply_koko`, `cycle_koko`, event pump, the two L1/R1 arms, `shortcut` Custom arm, `setting_face`, `redraw_paused_game` upload calls), `A:runtime/jni_exports.rs` (`nativeSetShaderRoot` + recovery redraw upload), `A:runtime/ui_feedback_tests.rs`. Uses only the T0 API. Tests: `settings::tests::custom_is_last_in_home_and_round_trips`, `…::custom_is_skipped_without_koko`, `…::koko_presets_round_trip`, `…::an_older_settings_file_loads_without_koko_presets`, `emulation::tests::custom_in_game_sets_screen_custom_not_screen_shader`, `…::an_older_build_reads_a_custom_profile_as_its_builtin`, `ui_feedback_tests::custom_shader_shows_custom`, `…::l1_r1_on_a_custom_shader_row_cycles_koko_presets` (fixture root = `crates/slot-gfx/tests/fixtures/koko-mini` via `KOKO_ROOT`), `…::l1_r1_elsewhere_still_steps_screen_size`, `…::select_shortcut_on_custom_sets_a_message_not_a_toast`. Command: `cargo +stable test --locked --offline -p slot-android --features runtime-tests --lib` (if offline resolution fails → CI dispatch, 6 CI). Expect only the 13 known GL failures + `every_toast_is_set_at_full_size`.

**T3b — Kotlin, injection, test-apk dispatch (Sonnet; Haiku can do the unittest file).** Branch `koko-apk` off `shader-koko`. Owns `K:ShaderLibrary.kt`, `K:MainActivity.kt` (the 2 hunks of 4.1), `android/app/src/test/java/fyi/slot/konkr/ShaderLibraryTest.kt`, `tools/fork-dev/personal-apk/{add_koko.py,add_bios.py,make-personal-apk.sh,test_add_koko.py}`, `.github/workflows/test-apk.yml`. Acceptance: `python3 -m unittest tools/fork-dev/personal-apk/test_add_koko.py -v`; `bash -n make-personal-apk.sh`; YAML parses (`python3 -c "import yaml…"`) and a reviewer reads the `if:` gates; Kotlin JVM test via the HANDOFF kotlinc route (`/tmp/kc/…` scripts, adapt paths) or CI job 2; sandbox dry run: `add_bios.py --koko /home/claude/kbundle/koko-c175a679-conv1 fake.apk out.apk` lists `assets/shaders/koko/manifest.json` + 68 GLSL.

Parallelism: T1 ∥ T2 ∥ T3a ∥ T3b after T0. File ownership is disjoint (T2 owns all of slot-gfx; T3a all slot-android; T3b Kotlin/tools/test-apk.yml; T1 tools/fork-dev/shaders). Only hand-offs: mini fixture (T2 → T1, path), its sigs (T1 → T2, files), bundle path (T1 → T2/T3b/T4).

### Wave 2
**T4 — Integrate + CI + APK (Sonnet).** Branch `shader-koko`: merge `shader-s0` (needs its SlotPresenter ES3 task done), `koko-core`, `koko-ui`, `koko-apk`, `koko-conv`. Owns `.github/workflows/checks.yml`, `CHANGELOG.md`, `RESUME.md`, `docs/koko-mode-s.md`, `tools/fork-dev/docs/*` sections. checks.yml: add `--test koko_runner --test es_fixture` to the slot-gfx step; new step "koko bundle and goldens": `sudo apt-get install -y glslang-tools spirv-cross python3-numpy python3-pil`, fetch koko at the pinned SHA (`git init k && git -C k fetch --depth 1 https://github.com/kokoko3k/koko-aio-slang c175a679525d59c30685b0543ebf888c11367b8a && git -C k checkout FETCH_HEAD`), `build_koko_bundle.py`, `test_koko_bundle.py`, `render_ref.py` sigs for 3 presets into `$RUNNER_TEMP/sigs`, then `KOKO_BUNDLE=… KOKO_SIGS=… LIBGL_ALWAYS_SOFTWARE=1 cargo test --locked -p slot-gfx --no-default-features --features test-support --test koko_golden` (references made on the same runner Mesa: no cross-Mesa drift); add `python3 -m unittest discover -s tools/fork-dev/personal-apk -p 'test_*.py'`.
CI route: `git push origin HEAD:refs/heads/wip/koko-s` → `gh api -X POST repos/andrewjose/slot-for-kpa/actions/workflows/checks.yml/dispatches -f ref=wip/koko-s` → `gh run list -R andrewjose/slot-for-kpa --workflow checks.yml --branch wip/koko-s -L 1`. APK: `gh api -X POST repos/andrewjose/slot-for-kpa/actions/workflows/test-apk.yml/dispatches -f ref=wip/koko-s -f 'inputs[publish]=false'` → run id → `tools/fork-dev/personal-apk/make-personal-apk.sh run:<id> "<bios dir>" "/mnt/e/Projects/slot-for-kpa/slot AJ 3.0.21 - koko Mode S test (personal)/slot-aj-koko-s1-personal.apk"` (KOKO_BUNDLE default `…/koko-bundle/current`); record md5; previous personal build → `archived\`; `_NEEDS-PLAYTEST` entry via `python3 make_needs_playtest.py --apply`.
Acceptance: checks.yml green except the known failures; APK contains `assets/shaders/koko/manifest.json`; `apksigtool` cert matches; no koko files in the CI artifact (`unzip -Z -1 | grep -c assets/shaders/` = 0).

**T5 — Review gate (Opus, separate agent).** Diff-reads: 2.5 per-frame path for allocations/GL gets; sampler unbind + state restore; FrameCount only on new frames; build-then-swap deletes names on every error path; manifest validation vs 1.x; L1/R1 arms do not shadow screen-size steps on other rows; test-apk.yml gates; nothing koko-derived committed (`git grep -l "koko-aio" -- ':!tools' ':!docs' ':!crates/slot-gfx/src/koko'` and no `*.glsl` from koko in git). Runs every acceptance command above. Only after PASS is the APK reported to Andrew.

**T6 — Bookkeeping (Haiku).** `E:\Projects\_PROJECT-TRACKER.md` slot-for-kpa row + dated Change log line, online sheet row (or FOR CLAUDE / ANDREW block), `E:\Projects\slot-for-kpa\RESUME.md`, project status doc offer, three-level docs stubs filled from T4's notes.

**T7 — Device run (Andrew).** Checklist: (1) Debug Log `gl:` line on Thor, KONKR, RPC: `version` says "OpenGL ES 3.x", `EXT_color_buffer_half_float=1` or `_float=1`, `EXT_disjoint_timer_query`. (2) SNES and MD game, Shader row → Custom, L1/R1 through the 9 presets: picture inside the normal frame, slot bezel still drawn, upright, no black screen. (3) Original Ratio / Integer / Overscale / Stretch, power-on animation, BFI, rewind, pause menu over the game, background/resume (context loss). (4) PSX game switching resolution (menu ↔ gameplay): a short settle, no crash. (5) Leave each preset ≥ 15 s; then export the Debug Log: the `koko timing` / `koko passes` / `crtpi_ms` lines are the deliverable. (6) Note felt slowdowns per device and preset.

### Parked (not in this APK)
T8 GB family / NGP / WS (Original = cropped `src` rect via one NEAREST draw into an Original FBO; Custom in their lists), parameter page, program-binary cache, Mode K + Duimon art, the 18 GLSL picks, stacking.

---

## 7. Risks and what I could NOT verify (honest)
1. **No device data at all.** Every cost number is llvmpipe. KONKR's GPU is unknown; koko may be unusable there even at `light`. The APK exists to measure this.
2. **ES3 entry points on Android via `eglGetProcAddress`** (`A:runtime.rs:85`): relied on for ES2 already; returning ES3 core functions (samplers, UBO, TexStorage) is *unverified*. Mitigation: `is_loaded()` checks → `MissingGlFunction` message instead of a panic (gl 0.14 panics on an unloaded call).
3. **ES3 context depends on `shader-s0` task 3** (SlotPresenter chooser/factory), not done at planning time. Without it every device reports ES 2 and koko refuses (`NeedsEs3`).
4. **Mode S fill not proven.** The prototype renders were 16:9 viewports with koko's own geometry; I did not render a Mode-S picture-shaped V (e.g. 1240x1080 for 8:7) with the forced zeros and 1x1 LUTs. That koko fills V edge to edge with `DO_GLOBAL_SHZO=0`, `ASPECT_X=0` is *expected, unverified* → T1's first PNGs are the check. `DO_DYNZOOM` (default 0.02, "breathing") is not forced; it may shrink the picture slightly inside V on bright scenes (Q-K1: force 0 if Andrew dislikes it). Whether `helper_pass`/`reflection_blur` read the blank `monitor_body_curved`/`sideshade` in a way that changes the image with DO_BEZEL=0 is unverified (the golden compares Python and Rust with the same blanks, so it would not catch a "wrong but consistent" look; visual review will).
5. **`FrameTimeDelta` nominal, not measured** (deliberate, deterministic goldens). If koko's strobe/persistence depends on real deltas, on-device look may differ slightly from RetroArch.
6. **Mesa vs Adreno/Mali compilers**: 1432-line final pass, `fwidth`, `uint` ops, `flat` varyings, 14 samplers (ES3 min 16). Compile time on device unknown (could be seconds; no binary cache in the interim). Warm-up of 32 runs adds ≈ 32 × chain time at selection (≈0.1-1 s).
7. **Black check vs koko content**: a legitimately very dark preset/scene could trip `BlackOutput` only if every channel < 2/255 while the input mean > 8/255; judged safe, unmeasured on real games.
8. **Pixel AA present at 1:1** may soften by a fraction of a pixel when the picture rect sits on a half-pixel; a NEAREST present program is the fallback if Andrew sees softness.
9. **Golden reliability**: references and Rust renders run on the same CI Mesa, so drift is avoided, but a shared misreading of the manifest would pass both; `test_manifest_render_matches_slangp_render` (manifest path vs original prototype path) is the guard. CI's ability to create the surfaceless ES context (`TestEgl::new_es`) is *unverified* until s0's checks.yml step runs.
10. **ES fixture + BGRA upload**: off Android `GamePass` uploads `GL_BGRA`; on the ES fixture this needs `EXT_texture_format_BGRA8888` (Mesa has it; *unverified* that s0's ES tests construct a full `Compositor`). If not, T2 adds a test-support RGBA upload path.
11. **slot-android offline build** not tried (only slot-gfx is known to work offline). Fallback = CI dispatch.
12. **test-apk.yml dispatch** never used for an unpublished build; the gate change must be reviewed carefully: a wrong `if:` would publish a public release or re-stamp rollbacks. `versionName` stays "3.0.20" in gradle (SPEC A note); the personal koko build may be offered an update by the in-app updater; tell Andrew to ignore it.
13. **Recovery re-upload quirk** (`A:runtime/jni_exports.rs:21` calls `upload_game` = 240x160 path even for home consoles): pre-existing; with koko it forces one input-size reallocation after recovery. Not fixed here.
14. **Memory**: Mode S ≈ 31 MB targets at 1920x1080 (estimate); fine, but two chains coexist briefly during a preset switch (build-then-swap): peak ≈ 2×.
15. **Licence**: personal-only use assumed; if the APK is ever shared, GPL-3.0 corresponding source is in `assets/shaders/koko/src` + the converter is in the public repo, which should satisfy it (not legal advice).
