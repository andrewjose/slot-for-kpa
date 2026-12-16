# Shader loader, stacking and koko-aio: implementation spec (Part 1 engine/UI, Part 2 koko-aio)

Status: SPEC ONLY, nothing implemented. Wait for Andrew's "go". Date 2026-12-15.
Open decision for Andrew: Q1 (cost rule; section I.2). Part 2 shows koko presets measure 3.9-8.8x crt-pi (under the 10x line, in the warn band).

---

# PART 1

# slot. AJ: libretro GLSL shader presets + shader stacking — implementation spec

Status: implementation-ready spec (Opus design agent, 2026-12-15). Read-only pass, nothing in the repo was changed.
Repo: worktree `/home/claude/wt-320`, branch `claude/3.0.21` at e9e66dd (versionName in `android/app/build.gradle.kts:28` is still "3.0.20"; CHANGELOG has `## v3.0.21 (unreleased)`). Target: the release after 3.0.21 (*assumed* 3.0.22).
Inputs: `docs/shader-presets-design.md` (sections 1-7, 2026-12-08), `RESUME.md:378-387` (Andrew's decisions), `tooling/shader-survey/*`, the code. The koko-aio research is Part 2 of this file (stage 9 consumes it).
Do not start any stage until Andrew says go (`RESUME.md:387`).

Conventions: `G:` = crates/slot-gfx/src, `A:` = crates/slot-android/src, `K:` = android/app/src/main/java/fyi/slot/konkr. "Measured" = run in this session (Mesa 25.2.8, OpenGL ES 3.2 llvmpipe). *Assumption* = not verified in code or on a device.

---

## A. Scope, non-goals, what the player sees

Scope (v1, the next version):
- A RetroArch GLSL preset loader (`.glslp` + `.glsl`) in slot-gfx: multipass, scale types, filters, wrap modes, float/sRGB FBOs, `#pragma parameter`, PNG LUTs, frame history, aliases, `frame_count_mod`, `#reference`. Ships in both builds.
- Shader stacking: three optional slots per system/game, Pre → Scaler → Screen, with per-slot parameters, a summed cost guard and a "Recommended Stacks" list.
- Personal build only: Andrew's 18 picks injected as APK assets (`add_bios.py`-style). Public CI APK has no libretro shader files.
- User presets from a `Shaders` folder (save folder by default, own folder setting).
- ES 3 context with ES 2 fallback; GL info logged at start.

Non-goals (v1): slang (phase 2, stage 9: koko-aio only), Mega Bezel (skipped), "Update shaders" (dropped), JPEG LUTs, `#include` (RetroArch GLSL has none either), Feedback uniforms (0 of 623 presets use them), async/parallel compile, "Save as preset", stacks on save-state thumbnails, Pre slot on handhelds.

For the player (plain language):
1. Every system's Shader list gets one more choice at the end: **Custom**.
2. On Custom, A opens a small page with three slots: **Pre** (TV signal: composite / S-Video blur and colour bleed), **Scaler** (sharp pixel scaling) and **Screen** (the CRT look).
3. Each slot picks from Andrew's 18 bundled shaders (personal build), from shaders he drops into the `Shaders` folder, or from slot.'s own built-in shaders (Screen only).
4. **Recommended Stacks** fills the slots with tested combinations in one press (e.g. "Composite + zfast-crt").
5. **Parameters** lists every slider of the chosen shaders (prefixed Pre / Scaler / Screen) to fine-tune them; changes show live behind the menu.
6. Each game can have its own stack (pause menu), or follow the system's.
7. A **Cost** line says how heavy the stack is compared with crt-pi. A stack that turns out far too heavy on the handheld is switched back automatically, with a message.
8. A broken shader never gives a black screen: the previous look stays, a message says it failed, the Debug Log has the details.
9. Curvature and LCD Effect rows hide while Custom is on (the shaders own the look).
10. The public build lists only user shaders and says how to add them.

---

## B. Current-state facts (verified 2026-12-15) and divergences from the design doc

### B.1 Facts the implementation builds on
| Fact | Where |
|---|---|
| GLSurfaceView asks for ES 2 | `K:SlotPresenter.kt:10` `setEGLContextClientVersion(2)` |
| Linux fbdev asks for client version 2 | `G:fbdev.rs:202` |
| ES detected from GL_VERSION string, not logged | `G:gl.rs:7-15` |
| Slot shaders: GLSL ES 1.00 on ES, preamble only `#define FRAG_COLOR gl_FragColor` | `G:shaders.rs:3-17` |
| `gl::program` binds only `a_pos` before link | `G:gl.rs:47-` |
| Test fixture is desktop GL 3.3 (`eglBindAPI(0x30a2)`, ctx 3.3) | `G:test_egl.rs:39,64` |
| `ScreenEffect` 29 variants (None..Crt2tap); `LcdEffect` Off/PixelTransparency/SunlightShimmer | `G:lcd3x.rs:13-65` |
| One uber program per (effect, lcd), 29×3 lazily, failure keeps previous effect | `G:pipeline.rs:113-124 (EFFECTS)`, `:276-298` |
| Upload: NEAREST/CLAMP texture, realloc on size change, Android XRGB→RGBA staging | `G:pipeline.rs:369-429` |
| `GamePass::draw(&self)`, `draw_still(&self)`, `draw_source` sets all uniforms then `quad.draw()` | `G:pipeline.rs:431-495` |
| Home consoles: full-canvas quad + `fit_window`; GB family: 240x160 texture + `src`/`pic`/`area` rects | `G:pipeline.rs:113-141, 431-446` |
| Canvas FBO bound + viewport set in `begin_frame`; `fit` reallocates canvas | `G:fbo.rs:393-404, 294-321` |
| `draw_list(&mut self)` calls `game.draw(&quad)` / `draw_still` | `G:fbo.rs:201-221` |
| Context loss: `restore_after_context_loss` builds a fresh Compositor, `GamePass::restore_settings_into` | `G:fbo.rs:156-178`, `G:pipeline.rs:191-213` |
| Power animation: `screen_rect_in(area,t)`, brightness `screen_brightness(t)*gain` | `G:power.rs:27-33`, `G:pipeline.rs:455-459` |
| `Settings` derives `Clone, Debug, PartialEq, **Eq**, Serialize, Deserialize`, `#[serde(default)]` | `A:settings.rs:764-766` |
| `Shader` enum (Copy, serde lowercase), lists GBA/GB/GBC/DMG/HOME/LCD, `effect`, `bends`, `has_settings`, `includes_gba_color`, `step` | `A:settings.rs:613-744` |
| Per-system fields `shader_gba … shader_ws` (11 systems) | `A:settings.rs:768-783` |
| Load-time normalization: any shader not in its list → default | `A:settings.rs:1145-1156` |
| Lenient top-level field merge | `A:settings.rs:598-611` |
| `shader_for`/`set_shader_for`/`home_shader_key` (47,48,49,70,73,103,112,113) | `A:settings.rs:1273-1320` |
| `Settings::change(key,right)` | `A:settings.rs:1483` |
| `EmulationProfile` is **Copy**; `screen_shader: Option<Shader>`; `apply_visual_and_gameplay`; `change_visual_and_gameplay` | `A:emulation.rs:7-19, 139-170, 173-210` |
| Per-game file `GameEmulation/<key>.<core>.json`, `load` uses **strict** `serde_json::from_value` | `A:emulation.rs:288-322` |
| `game_settings()` = global + profile view (a Settings clone) | `A:runtime.rs:5440` |
| `game_shader`, `apply_game_look`, `game_effect` | `A:runtime.rs:5470-5530` |
| ScreenEffect::None is Pixel AA (sharp-shimmerless) | `A:video_mode.rs:126-133` |
| Colour correction is done by the core (GPU flag forced false) | `A:runtime.rs:1820`, `core_colour` `A:settings.rs:731` |
| Upload only when `stepped > 0`; Frame Blending/Dither before upload | `A:runtime.rs:8792-8812` |
| Paused-game redraw **re-uploads** the frame | `A:runtime.rs:6307-6322` (`redraw_paused_game`) |
| Draw every refresh | `A:runtime.rs:8815-8860` |
| SELECT shortcut cycles the Shader key, then a fixed `Toast` per shader | `A:runtime.rs:2719-2765` |
| Free-text HUD message: `set_message(String)`, `set_error_message` (+Debug Log) | `A:runtime.rs:496, 515-521` |
| Debug Log: `debug_log::log(Level, tag, msg)` | `A:debug_log.rs:82` |
| `MENU_TEXT: [&str; 175]`, `LCD_TEXT = MENU_TEXT.len()`, `lcd_texts()`, `SCAN_HEADING` | `A:runtime.rs:673, 879-892` |
| `SETTING_VALUE_NAMES: [&str; 195]`, index 26 = "Custom" already | `A:runtime.rs:938` |
| `LIBRARY_ROWS: [usize; 11]` | `A:runtime.rs:1037` |
| `SETTINGS_ROWS: [usize; 7]` | `A:runtime.rs:1356` |
| Systems page rows/keys, pause Screen rows, Curvature row only when `shader_bends()` | `A:runtime.rs:5860-6080` |
| `adjust_key` (A on a row opens a parameter list), `open_lcd`, `lcd_menu_key` incl. Y-hold preview | `A:runtime.rs:5565-5600` |
| `menu_cursor` ids in use: 1-6, 8-10, 12-26, 30-32, 40, 42, 49, 50-56. **60+ free** | `A:runtime.rs:5684-5722`, `A:runtime/controls_ui.rs:1058-1081` |
| Dynamic-text list pages: `controls_lines()` → (heading, `Vec<ControlsLine>`, row, hints), faces cached by `controls_face` (≤400), `scroll_offset`, `VISIBLE_ROWS = 6` | `A:runtime/controls_ui.rs:795-950, 952-968`; `A:controls.rs:535-541` |
| UI actions to Kotlin: highest used 59; dispatcher `when` | `A:runtime.rs:147-152, 862-867`; `K:MainActivity.kt:943-973` |
| Bundled BIOS seeding on `gameLoader` | `K:MainActivity.kt:1452-1462`, `K:BiosLibrary.kt:178-209` |
| `nativeConfigure(filesDir…)` | `K:MainActivity.kt:1217` |
| Save-folder model, `WITH_ROMS = "with-roms"` default | `K:SaveFolders.kt:16-90` |
| SAF→filesDir mirroring precedent | `K:SlotLog.kt:225` (`mirror`) |
| Request codes in use 4701-4712, 4720-4762 | `K:MainActivity.kt:89-96,1157-1159`, `K:SaveFolders.kt:22-25`, RomFolders |
| `add_bios.py [--cloud-json F] in out bios...`; `make-personal-apk.sh <tag> <bios dir> <out> [cloud.json]` | `tools/fork-dev/personal-apk/` |
| CI runs slot-gfx GL tests by name only | `.github/workflows/checks.yml:35` (`--test context_recovery --test lcd_effect`) |
| CI runs slot-android runtime tests `--features runtime-tests --lib` | `checks.yml:39` |
| Known failures: 13 GL-environment runtime tests, slot-ui `every_toast_is_set_at_full_size` | `RESUME.md:391` |
| Workspace has `png = "0.17"`; slot-gfx has no png dep and no serde | `Cargo.toml:12`, `crates/slot-gfx/Cargo.toml` |
| Survey harness works here: `render.py` rendered zfast-crt and ntsc-cgwg-tm (Mesa 25.2.8 ES 3.2) | measured |

### B.2 Divergences from `docs/shader-presets-design.md` (fix the doc in stage 0)
1. Line numbers in doc §1 are stale (Shader enum 461→615, lists 489→643, fields 608→768, shader_for 1053→1273, change 1234→1483, lenient 443→598, upload 8670→8792, apply_game_look 5397→5476, seedBundled 1396→1452, nativeConfigure 1164→1217). NGP/WS (shader keys 112/113, `Shader::LCD` list) are missing from the doc.
2. **`Settings` derives `Eq`**: doc §5.4 `BTreeMap<String,f32>` does not compile. Use `ParamValue` (F.1).
3. **Per-game downgrade is not safe** as the doc says: `EmulationProfile::load` is strict (`emulation.rs:316`), so an older build reading `"screen_shader":"custom"` drops the *whole* per-game profile. Fix: never write `Custom` into `screen_shader`; add `screen_custom: Option<bool>` (F.3).
4. Free-text messages exist in Rust (`set_message`), so no new `Toast` variant is needed (doc §5.2/5.5 said Kotlin only).
5. `make-personal-apk.sh`'s 4th positional argument is now `cloud.json`; the doc's "4th arg = shader zip" collides. Use `--shaders` (F.6).
6. `redraw_paused_game` re-uploads; the doc's "history advances on upload" would advance history/FrameCount on every paused redraw. Needs a redraw-upload variant (E.4).
7. RetroArch looks up every parameter by name in the preset; a `parameters =` line is optional (`crt/crt-geom-mini.glslp` has only `g_in = 2.2`). `render.py:96-100` already does this. Doc §2 lists `parameters` as if required.
8. `render.py` renders the last pass at the viewport even when it has an explicit scale (`render.py:126-131`), unlike RetroArch (FBO at its own size, then a stretch). Its "sizes" list is right; its pixels for ntsc-cgwg-tm / ntsc-mini / ntsc-adaptive are not RetroArch's. `render.py:4` hardcodes `/tmp/survey` for `gles.py`. Both fixed in stage 0 (`render_ref.py`).
9. Cost vs Andrew's rule: on the llvmpipe proxy three of his picks exceed 10× crt-pi: crt-geom 13.2×, crt-lottes 18.4×, crt-royale 18.0× (`tooling/shader-survey/rel.json`). See D.6 and I.2 Q1.
10. `rel.json` value format is `[rendered_ok, cost_ratio_vs_crt_pi, passes]`; `final.json` is `{preset: "ok" | fixup tier}`.

---

## C. Preset model (RetroArch GLSL subset)

### C.1 The 18 picks (bundle; data from `out.json`, `rel.json`, `r_all.jsonl`, preset files)
| id (`bundled:` + path) | passes | cost× | params | needs | slot |
|---|---|---|---|---|---|
| crt/zfast-crt.glslp | 1 | 0.60 | 6 | — | Screen |
| crt/zfast_crt_geo.glslp | 1 | 0.76 | 2 | clamp_to_border, linear | Screen |
| crt/crt-geom-mini.glslp | 2 | 1.09 | 7 | preset param override `g_in` | Screen |
| crt/crt-gdv-mini.glslp | 1 | 2.08 | 16 | — | Screen |
| crt/crt-easymode.glslp | 1 | 2.31 | 17 | — | Screen |
| crt/yeetron.glslp | 1 | 0.49 | 0 | — | Screen |
| crt/crt-consumer.glslp | 5 | 3.90 | 48 | PassPrevN, linear | Screen |
| crt/crt-lottes-fast.glslp | 1 | 4.13 | 8 | — | Screen |
| crt/crt-geom.glslp | 1 | 13.22 | 18 | fwidth (fixup) | Screen |
| crt/crt-lottes.glslp | 1 | 18.41 | 13 | — | Screen |
| crt/crt-royale.glslp | 12 | 18.00 | 44 | 6 PNG LUTs, 7 aliases, absolute+viewport scales, sRGB FBO, PassPrevN, dFdx, textureLod, **ES3** | Screen |
| ntsc/ntsc-simple.glslp | 4 | 1.33 | 8 | source scale x4/x0.5, last pass implicit viewport | Pre |
| ntsc/ntsc-cgwg-tm.glslp | 3 | 1.14 | 1 | absolute x=640, ends at source scale | Pre |
| ntsc/ntsc-mini.glslp | 3 | 1.98 | 11 | ends at source scale | Pre |
| ntsc/ntsc-svideo.glslp | 4 | 3.72 | 2 | float FBO, frame_count_mod 2, y viewport, last implicit viewport, **ES3** | Pre |
| ntsc/ntsc-adaptive.glslp | 2 | 9.30 | 9 | float FBO, mirrored_repeat, Orig*, **ES3** | Pre |
| interpolation/sharp-bilinear.glslp | 1 | 0.72 | 2 | linear | Scaler (final) |
| interpolation/sharp-bilinear-scanlines.glslp | 1 | 0.66 | 3 | linear | Scaler (final) |
Closure: 67 files, 3.16 MB raw, 1.13 MB deflated (the 6 royale LUT PNGs are 0.56 MB of it). No history (Prev*), no JPEG, no `#include` (royale's are commented-out and pre-expanded), all `FrameCount` declared `int`/`uniform int` (still set by real type). Licence heuristic over the 43 `.glsl`: GPL-2.0+ 20, no notice 15, public domain 4, MIT 3, GPL unversioned 1; no CC/NC.

### C.2 Parser (`G:preset/parse.rs`, no GL)
- Line format: `key = value`, value quoted or bare, `#` starts a comment outside quotes, blank lines ignored. Keys are case-sensitive.
- `#reference "path"`: recursive, relative to the containing file, depth ≤ 16, loop → `PresetError::ReferenceLoop`. Later keys override earlier (the referencing file wins over the referenced).
- Integers written as floats are accepted (`shaders = "2.0"`): parse as f64, require integral.
- Keys read: `shaders`; per pass N: `shaderN`, `filter_linearN`, `wrap_modeN` (`clamp_to_border|clamp_to_edge|edge|repeat|mirrored_repeat`), `mipmap_inputN`, `aliasN`, `scale_typeN`, `scale_type_xN`, `scale_type_yN` (`source|viewport|absolute`), `scaleN`, `scale_xN`, `scale_yN`, `float_framebufferN`, `srgb_framebufferN`, `frame_count_modN`; `textures` (`;`-separated) and `<name>`, `<name>_linear`, `<name>_wrap_mode`, `<name>_mipmap`; every other `key = number` is kept in `overrides` (param lookup by name, B.2 #7). Ignored with a debug-log note: `feedback_pass`, `parameters`, unknown keys.
- Bools: `true|false|1|0`. Defaults: filter Unspecified (→ NEAREST), wrap `clamp_to_border`, mipmap false, float/srgb false, frame_count_mod 0.
- Scale per axis: explicit `scale_type_x` > `scale_type` > Unspecified. Unspecified on a non-last pass = Source(1.0) (scale value applies if given, e.g. ntsc-simple pass2 `scale_x2 = 0.5` with `scale_type_x2 = source`). Unspecified on the last pass = Viewport(1.0). Scale factor: `scale_x` > `scale` > 1.0; absolute → integer pixels.
- Validation: `shaders` 1..=32, every `shaderN` present, every LUT path present, alias names `[A-Za-z_][A-Za-z0-9_]*` and unique.

```rust
pub struct PresetId(pub String);              // "bundled:crt/zfast-crt.glslp" | "user:my/foo.glslp"
pub struct Preset { pub id: PresetId, pub passes: Vec<PassDesc>, pub luts: Vec<LutDesc>,
                    pub overrides: BTreeMap<String, f32> }
pub struct PassDesc { pub shader: VPath, pub alias: Option<String>, pub filter: Filter, pub wrap: Wrap,
    pub mipmap_input: bool, pub scale: [Scale; 2], pub float_fbo: bool, pub srgb_fbo: bool, pub frame_count_mod: u32 }
pub enum Filter { Unspecified, Nearest, Linear }
pub enum Wrap { ClampToBorder, ClampToEdge, Repeat, MirroredRepeat }
pub enum Scale { Source(f32), Viewport(f32), Absolute(u32) }   // resolved at parse (C.2 rules)
pub struct LutDesc { pub name: String, pub path: VPath, pub linear: bool, pub wrap: Wrap, pub mipmap: bool }
pub struct ParamDef { pub name: String, pub desc: String, pub default: f32, pub min: f32, pub max: f32, pub step: f32 }
pub fn parse_preset(fs: &dyn ShaderFs, id: &PresetId) -> Result<Preset, PresetError>;
```
`VPath` = (root, normalized relative path); `..` that escapes the root → `PresetError::PathEscapesRoot`. `ShaderFs` trait: `fn read(&self, p: &VPath) -> io::Result<Vec<u8>>`; impls `DirFs { roots: Vec<(String, PathBuf)> }` and `MemFs(HashMap<VPath, Vec<u8>>)` (tests). Read limits: text file ≤ 2 MB, PNG ≤ 8 MB, total per preset ≤ 32 MB.

### C.3 Source preparation (`G:preset/source.rs`, no GL; mirrors RetroArch `gl_glsl_compile_shader` HAVE_OPENGLES + slot fixups)
For each pass and stage (`VERTEX`, `FRAGMENT`):
1. Find the first `#version N` line. On ES: N < 130 → `#version 100`; N ≥ 130 → `#version 300 es` (needs ES ≥ 3.0, else `PresetError::NeedsEs3`). Drop the file text from start through that line (in memory only). No `#version` → no version line (ES 1.00). Presets are compiled on ES only; a desktop-GL context (the old `TestEgl::new()`, macOS host) returns `PresetError::DesktopGl` and keeps the builtin look. Tests use the ES fixture (E.8).
2. Prepend in order: version line; fragment stage of ES 1.00 only: `#extension GL_OES_standard_derivatives : enable`; fragment stage: `precision highp float;` (only if `GL_FRAGMENT_PRECISION_HIGH`, else `mediump`); `#define VERTEX` or `#define FRAGMENT`; `#define PARAMETER_UNIFORM`; `#define <ALIAS>_ALIAS` for every alias **of the same preset** (slot-scoped, D.3).
3. Reject an active (non-comment) `#include` → `PresetError::Include`.
4. `#pragma parameter NAME "desc" default min max [step]`: extracted from each pass source (first definition wins across passes of one preset). Missing step → `(max-min)/100`, step ≤ 0 → same. Values clamped so min ≤ default ≤ max.
5. Fallback (once per pass): if compile fails and the log matches a non-constant global initializer (`/initializer|constant expression|global/i`), retry without `PARAMETER_UNIFORM`; mark `params_fixed = true` (UI shows the parameters greyed "fixed").
6. Attributes bound before link: `VertexCoord`=0, `TexCoord`=1, `Color`=2, `LUTTexCoord`=3. VBO: quad (0,0)-(1,1) as vec4, TexCoord = same 0..1 (InputSize == TextureSize, exact-size FBOs), Color = 1.
```rust
pub struct PreparedPass { pub vertex: String, pub fragment: String, pub params_fixed: bool }
pub fn prepare(src: &str, aliases: &[String], es: GlslTarget) -> Result<(PreparedPass, Vec<ParamDef>), PresetError>;
pub enum GlslTarget { Es2, Es3 }
```

### C.4 Uniforms per pass (set by real type from `glGetActiveUniform`; cache locations once after link)
`MVPMatrix` (ortho 0..1→clip), `FrameCount` (u32 core frames, `% frame_count_mod` when >0), `FrameDirection` (−1 while rewinding, else 1), `InputSize`/`TextureSize` (input), `OutputSize`, `Texture` (input), `OrigTexture`/`OrigInputSize`/`OrigTextureSize`/`OrigTexCoord` (slot Original, D.3), `PassNTexture/InputSize/TextureSize/TexCoord` (output of pass N-1 of this preset), `PassPrevNTexture…` (output of pass i−N; **PassPrev(i+1) = slot Original**), `<ALIAS>Texture/InputSize/TextureSize/TexCoord`, `PrevTexture`, `Prev1..Prev6Texture` (+sizes) from the slot history ring, `<LUT>` sampler + `<LUT>Size`, each parameter as `float`. A type mismatch (e.g. `FrameCount` as float) uses `glUniform1f`; int/uint use `glUniform1i`; vec2 sizes `glUniform2f`. Unknown/absent uniforms (location −1) are skipped. Texture units: input 0, then Orig, Pass*, alias, Prev*, LUTs in order, max `GL_MAX_TEXTURE_IMAGE_UNITS` (else `PresetError::TooManyTextures`).

### C.5 FBOs and GL capability mapping
- Format: RGBA8; `float_framebuffer` → RGBA16F (needs ES3 + `GL_EXT_color_buffer_half_float` or `_float`; else fall back to RGBA8 + log `Warn`); `srgb_framebuffer` → SRGB8_ALPHA8 (ES3 core; ES2 → RGBA8 + log). Last pass of the **final** slot ignores float/srgb (measured: crt-1tap/2tap/Cyclon black otherwise).
- `clamp_to_border`: ES 3.2 core or `GL_EXT/OES_texture_border_clamp`, border (0,0,0,0); else CLAMP_TO_EDGE + log once.
- `mipmap_input`: `glGenerateMipmap` on the input each frame the chain runs; sampler min filter `LINEAR_MIPMAP_LINEAR`.
- Size cap per FBO: min(4096, `GL_MAX_TEXTURE_SIZE`); total stack FBO bytes ≤ 256 MiB (RGBA8 4 B/px, RGBA16F 8 B/px) else `PresetError::TooMuchMemory`.
- PNG LUTs: decode with `png` (workspace dep, add to slot-gfx), expand to RGBA8, flip to bottom-up; 16-bit → 8-bit. JPEG → `PresetError::UnsupportedImage("jpeg")`.
- History: per slot ring of `max_prev + 1` textures where `max_prev` = highest `Prev[N]Texture` referenced by any linked program of that slot (0 → no ring).

---

## D. Stacking semantics

### D.1 Slots
`SlotKind = Pre | Scaler | Screen`, fixed order. Content:
- Pre: `None | Preset`. Offered only on home systems (NES/FDS, SNES, MD, PSX, TG-CD, Neo Geo).
- Scaler: `None | Preset`. All systems.
- Screen: `Builtin(Shader) | Preset`. `Builtin(Off)` = Pixel AA (sharp-shimmerless, `ScreenEffect::None`). Builtins offered = the system's own builtin list (`Shader::GBA/GB/GBC/DMG/HOME/LCD`) minus `Custom`.

The **final slot** = Screen if it is a Preset or a Builtin other than Off; else the last non-empty of Scaler, Pre. A stack with all slots empty and Screen=Builtin(Off) is equivalent to the builtin `Off` and takes the builtin path (no chain).

### D.2 Slot classification (manifest `slot` and `final`)
- Pre (`final:false`): ntsc-simple, ntsc-cgwg-tm, ntsc-mini, ntsc-svideo, ntsc-adaptive.
- Scaler (`final:true`): sharp-bilinear, sharp-bilinear-scanlines.
- Screen (`final:true`): the 11 crt-*/zfast*/yeetron picks.
Rules:
1. A bundled preset may only go in its manifest slot; the picker lists only those.
2. A `final:true` preset must be in the final slot. If the player puts a Screen preset (or a Builtin other than Off) after a final Scaler, the Scaler slot is cleared and `set_message("sharp-bilinear has to be last: Scaler cleared.")` (exact text uses the cleared preset's title). Putting a final Scaler while Screen is not Builtin(Off) clears Screen to Builtin(Off) with the mirrored message. The newest pick always wins.
3. User presets (no manifest entry) are allowed in every slot, `final` unknown; they get no rule-2 enforcement, and the stack page shows "Untested stack" in the Cost row's value while any user preset is in a non-final slot.

### D.3 Concatenation (exact definitions)
For slot k (in order Pre, Scaler, Screen; empty slots skipped):
- **Slot input** I_k = Original texture of the frame for the first active slot (core frame, GB family cropped to the picture, E.3), else the output texture of the previous active slot (its last pass FBO, at its own size).
- **Original** (`Orig*`, `PassPrev(i+1)`) inside slot k = I_k. Each preset therefore behaves as if the previous slot's output were the game frame (RetroArch's append-preset keeps the core frame as Original; slot deliberately does not, because Pre outputs a 2× wide picture and RetroArch-style Original would skip the Pre look in presets that sample Original).
- **Source** for pass 0 of slot k = I_k; for pass j>0 = output of pass j−1 of the same slot.
- **PassN / PassPrevN / aliases**: indices and names are local to the slot's preset. `#define X_ALIAS` only for the slot's own aliases.
- **History** (`Prev*`): ring of the slot's own inputs I_k, pushed once per new core frame (E.4). Pre's ring holds core frames; Screen's ring after a Pre holds Pre outputs.
- **FrameCount / FrameDirection**: one global counter for the stack; per pass `frame_count_mod`.
- **Viewport** for slot k: if k is final → the picture's output size V (E.3). If not final → virtual viewport VV_k = (2·w(I_k), h(I_k)) for Pre, (2·w(I_k), 2·h(I_k)) for Scaler. With this, ntsc-simple / ntsc-svideo (implicit-viewport last pass) yield 2×-wide, original-height outputs as Pre, matching ntsc-mini/ntsc-adaptive (2×) and ntsc-cgwg-tm (640 absolute) — measured sizes: ntsc-mini [512,224], ntsc-adaptive [512,224], cgwg-tm [640,224] from 256×224.
- **Scale resolution**: Source(s) = s × previous-pass size within the slot (pass 0: I_k size), Viewport(s) = s × slot viewport, Absolute(n) = n. Round to nearest, min 1, cap C.5.
- **Final present**: if the final slot is a Preset → its output is drawn into the canvas by the present program (E.3): if output size == V: NEAREST 1:1; else (ntsc-mini alone, explicit-scale last pass) through Pixel AA (`ScreenEffect::None` uber program) with u_src = output size. If the final slot is a Builtin → the builtin uber program samples the last preset output (or Original) as its game texture.
- Example (SNES 256×224 on Thor, V = 1440×1080): ntsc-mini (Pre) 512×224 → zfast-crt (Screen) input 512×224, scanlines from InputSize.y = 224, output 1440×1080 → present 1:1.

### D.4 Parameters: namespacing and storage
Each slot is compiled separately, so identical names in two slots are two different uniforms; no rename of shader text. Storage is per slot (`SlotPreset.params`, F.1) holding only values that differ from the preset's effective default (pragma default, then preset `overrides`). Precedence per value: slot params → preset override → pragma default. UI label = `"<Pre|Scaler|Screen> · <desc>"` (F/G).

### D.5 Legal content per system and illegal combos
- Handhelds (GBA, GBC, GB, NGP, WS): Pre row not shown; Scaler and Screen allowed.
- `NeedsEs3` presets on an ES 2 context: listed dim with value "NEEDS ES 3", not selectable.
- Presets that failed to compile on this device (per-device cache, E.6) dim with value "FAILED"; A on them shows the cached first error line via `set_message`.
- A missing preset file (deleted, or a personal-build id on a public build): the slot is treated as empty for rendering, the setting is kept, one message per launch: "Shader <title> is missing: showing the rest of the stack."

### D.6 Cost guard
Metric = cost ratio vs crt-pi at the same picture size.
- **Static** (before applying): `Σ cost(slot)`; preset cost from the manifest (`rel.json` llvmpipe ratio); user presets = "unknown" (treated as 2.0 in the sum, shown with "?"); builtins from `BUILTIN_COST` (G:preset/cost.rs; filled in stage 5 by timing each builtin through the ES test harness at 1440×1080 against builtin CrtPi; until then 0.5 for LCD/sharp effects, 1.0 for CRT effects). Pre presets count their standalone ratio (an overestimate: their passes run at source size).
- **Measured** (after applying, when `GL_EXT_disjoint_timer_query` exists): `glBeginQuery(GL_TIME_ELAPSED_EXT 0x88BF)` around the chain + present, every 30th chain run, ignore samples when `GL_GPU_DISJOINT_EXT (0x8FBB)` is set; average of 8 samples. Baseline: builtin CrtPi drawn into a scratch FBO of size V, 8 timed samples, once per (GL_RENDERER, V) and cached in `filesDir/Shaders/cost.json`. Ratio = stack_ms / crtpi_ms.
- Tiers (value text on the Cost row): ≤3 "LIGHT", ≤6 "MEDIUM", ≤10 "HEAVY", >10 "TOO HEAVY"; format `"LIGHT 2.6×"`, measured values add `" (measured)"`.
- **Warn** (Andrew: "warning below"): applying a stack whose static or measured ratio > 6 shows `set_message("Heavy shader stack (8.1× crt-pi): some handhelds may slow down.")`.
- **Auto-revert** (Andrew: ">~10× crt-pi"): proposed default rule, flagged Q1: revert when the measured ratio > 10 **and** measured stack time > 4.0 ms, or (no timer extension) when static ratio > 10 and more than 10% of core frames needed catch-up (`perf_catchup` growth, `A:runtime.rs:8789`) over the first 3 s at 1× speed. Revert = previous look restored for this session (setting kept), message "Too heavy for this handheld: switched back. (13.2× crt-pi)", Debug Log `Warn` line with both numbers. Not re-tried until the stack or the game changes.

### D.7 Recommended Stacks (home systems; costs = static sums)
| Name (exact) | Pre | Scaler | Screen | cost | systems |
|---|---|---|---|---|---|
| Composite + zfast-crt | ntsc-mini | — | zfast-crt | 2.6 | all home |
| Composite Sharp | ntsc-simple | sharp-bilinear-scanlines | Builtin(Off) | 2.0 | all home |
| Mega Drive Composite | ntsc-cgwg-tm | — | zfast_crt_geo | 1.9 | md, neogeo |
| RF Consumer TV | ntsc-cgwg-tm | — | crt-consumer | 5.0 | nes, snes, md |
| S-Video + Geom Mini | ntsc-svideo | — | crt-geom-mini | 4.8 | all home |
| S-Video Trinitron | ntsc-svideo | — | crt-gdv-mini | 5.8 | snes, psx, tgcd |
| Composite + Easymode | ntsc-mini | — | crt-easymode | 4.3 | all home |
Shown in this order, filtered by system; a recommended stack whose presets are missing (public build) is hidden. Choosing one replaces all three slots and clears their params. Static list in `A:shader_stacks.rs` (`RECOMMENDED: &[RecommendedStack]`), not in the manifest.

### D.8 Interactions
| Feature | Behaviour with Custom |
|---|---|
| Hand-ported builtins | Untouched path when the row is a builtin. Under Custom only as Screen=Builtin(x). |
| Curvature | Row hidden under Custom (Andrew), except Screen=Builtin(x) with `x.bends()`: row shown and applied (`shader_bends()` returns `x.bends()`). |
| LCD Effect (Pixel Transparency / Sunlight) | Row hidden; GPU `set_lcd_effect(Off)` while Custom; saved value kept; tilt sensor off. |
| Color Correction | Unchanged (core-side, `core_colour`; `Custom.includes_gba_color() == false`). |
| Dot Matrix palette / paper | Only if Screen=Builtin(DotMatrix*/Simpletex*) (apply_game_look keeps loading them by effect). |
| Run-Ahead / preemptive / catch-up | Only the shown frame is uploaded (`stepped > 0`): history and FrameCount advance once per shown frame. |
| Frame Blending / MD Dither Blending | CPU, before upload: presets see the blended frame. |
| Rewind | `FrameDirection = −1` while `rewind_held`. |
| Fast forward | Chain runs per shown frame; cost guard ignores samples while FF. |
| BFI / power-on / top / Overscale crop | In the present step (`u_bright`, `screen_rect_in`, window); chain sizes don't change during the 220 ms animation. |
| Bezels | Unchanged (blended in `end_frame`). |
| Screen Size modes | V from E.3; changing the mode resizes FBOs (dirty). |
| Pixel AA | Builtin(Off) is Pixel AA; also the present for non-V-sized final outputs. |
| Save-state thumbnails (`Draw::Shot`) | Drawn with Builtin(Off) under Custom (no chain). |
| SELECT shortcut | Cycles builtins then Custom; Custom is skipped when the system/game has no non-empty stack. Message `"Custom: <stack label>"` via `set_message`. |
| Multiplayer link screens | Unchanged; each instance's own settings. |

Precedence: per-game sidecar (when `EmulationProfile.screen_custom == Some(true)`) > per-game `screen_shader` builtin > system `shader_<sys>` (Custom → `shader_stacks[sys]`).

---

## E. Rust architecture

### E.1 New files
```
crates/slot-gfx/src/preset/mod.rs        pub API, PresetError, ShaderEvent, GlInfo
crates/slot-gfx/src/preset/fs.rs         VPath, ShaderFs, DirFs, MemFs
crates/slot-gfx/src/preset/parse.rs      C.2
crates/slot-gfx/src/preset/source.rs     C.3
crates/slot-gfx/src/preset/chain.rs      GlChain: programs, uniform tables, FBOs, history, LUTs
crates/slot-gfx/src/preset/stack.rs      ShaderStack (CPU spec + GlChains), D.3 sizing, present
crates/slot-gfx/src/preset/cost.rs       BUILTIN_COST, GpuTimer, tiers
crates/slot-gfx/src/preset/binary_cache.rs  glProgramBinary cache
crates/slot-gfx/tests/preset_parse.rs, preset_render.rs, preset_stack.rs, preset_recovery.rs
crates/slot-gfx/tests/golden/<id-with-__>.sig.json
crates/slot-android/src/shader_stacks.rs settings types (F.1), RECOMMENDED, stack_key()
crates/slot-android/src/shader_library.rs  index of presets (roots scan, manifest merge, failure cache)
crates/slot-android/src/runtime/shader_ui.rs  overlays G.2-G.5
android/app/src/main/java/fyi/slot/konkr/ShaderLibrary.kt
tools/fork-dev/personal-apk/add_shaders.py (+ add_bios.py change), tools/fork-dev/shaders/{bundle-18.txt,manifest-a350698.json}
tooling/shader-survey/render_ref.py
```

### E.2 Public slot-gfx API
```rust
pub struct StackSpec { pub pre: Option<SlotSpec>, pub scaler: Option<SlotSpec>, pub screen: ScreenSpec }
pub struct SlotSpec { pub id: PresetId, pub params: Vec<(String, f32)> }
pub enum ScreenSpec { Builtin(ScreenEffect), Preset(SlotSpec) }
pub enum SlotKind { Pre, Scaler, Screen }
pub struct StackInfo { pub slots: Vec<(SlotKind, PresetId, Vec<ParamDef>, bool /*params_fixed*/)>,
                       pub fbo_bytes: usize, pub compile_ms: u32 }
pub enum ShaderEvent { Applied(StackInfo), Failed { slot: SlotKind, id: PresetId, error: PresetError },
    Reverted { reason: RevertReason, ratio: f32, ms: f32 }, Measured { ms: f32, crtpi_ms: f32 } }
pub enum PresetError { Io{path,msg}, Parse{path,line,msg}, ReferenceLoop(String), PathEscapesRoot(String),
    Include{path}, NeedsEs3, DesktopGl, Compile{pass,stage,log}, Link{pass,log}, Fbo{pass,status},
    TooManyTextures, TooMuchMemory(usize), UnsupportedImage(String), Lut{name,msg}, GlError(u32), BlackOutput }
impl Compositor {
    pub fn set_shader_stack(&mut self, spec: Option<&StackSpec>, fs: &dyn ShaderFs) -> Result<StackInfo, PresetError>;
    pub fn set_stack_params(&mut self, slot: SlotKind, params: &[(String, f32)]); // uniforms only, marks dirty
    pub fn set_frame_direction(&mut self, dir: i32);
    pub fn upload_game_sized_redraw(&mut self, xrgb8888: &[u8], size: (u32, u32)); // E.4
    pub fn upload_game_redraw(&mut self, xrgb8888: &[u8]);
    pub fn take_shader_events(&mut self) -> Vec<ShaderEvent>;
    pub fn gl_info(&self) -> &GlInfo;  // version, glsl, renderer, vendor, es_major, exts_of_interest: Vec<String>
    pub fn set_cost_guard(&mut self, enabled: bool, catchup_hint: bool);
}
```
`set_shader_stack(None)` returns to the builtin path. `GamePass` gains `stack: Option<ShaderStack>`, `frame_count: u32`, `direction: i32`, `dirty: bool`. `GamePass::draw` and `Compositor::draw_list` call path change `draw(&self)` → `draw(&mut self)` (`draw_list` already `&mut self`; `draw_game` too).

### E.3 Frame path with a stack
1. Upload (unchanged texture) + if a stack is active: copy the picture into the stack's **Original** texture at its exact size: home consoles = the frame; GB family = the `src` rect of the 240×160 texture via `glBlitFramebuffer`-free draw (one NEAREST quad into an FBO of the cropped size; ES2-safe). Push history, `frame_count += 1`, `dirty = true`.
2. Draw: if `dirty` or size/params/stack changed → run active slots in order into their FBOs (save/restore the canvas FBO binding and viewport; `glDisable(GL_BLEND)` during the chain, restore after). Then present every refresh.
3. V (final viewport, FBO pixels): home consoles = `(canvas_w*fbo_scale.x / window[2], canvas_h*fbo_scale.y / window[3])` from `fit_window` (uncropped for Overscale, i.e. the full picture size the window implies); Stretch/Canvas = `area.zw * fbo_scale` (GB family: `pic` rect inside area × fbo_scale). Recomputed when fit, area, fbo_scale or the frame size changes.
4. Present program (`PRESENT_FRAG`, new in `G:shaders.rs`): RECT_VERT + sample with `u_uv` window, black outside 0..1, `u_bright`, `top`, quad = `screen_rect_in(area, power)` exactly as `draw_source` does. NEAREST when output size == V, else Pixel AA program path.
5. Builtin as Screen: call `draw_source(stack_out_tex, quad, window_from_original_size, stack_out_size, pic, area)` with the uber program; `fit_window` keeps using the **original** frame size so geometry is identical to no stack.

### E.4 History, FrameCount, redraws
- New frame (`upload_game`, `upload_game_sized`): push. `upload_game*_redraw` (used by `redraw_paused_game`, `A:runtime.rs:6316/6321`, and the context-recovery re-upload `A:runtime/jni_exports.rs:21`): replace the newest history entry and Original, no FrameCount bump, dirty = true.
- Ring textures are allocated at I_k size; a size change clears the ring to the current frame.

### E.5 Lifecycle, context loss, "never a black screen"
- CPU state kept in `ShaderStack`: `StackSpec`, parsed `Preset`s, `PreparedPass` sources, `ParamDef`s, decoded LUT RGBA bytes (counted in `recovery_bytes`).
- Build a complete new `GlChain` set (compile, link, uniform tables, LUT textures, FBOs, `glCheckFramebufferStatus`, one test render from the current Original, `glGetError() == 0`, black check) **before** swapping; on any error delete the new names and keep the previous look; return `Err` and queue `ShaderEvent::Failed`.
- Black check: read 8×8 samples (`glReadPixels` on 64 points spread over the final output) on the test render and the first two live frames; all channels < 2/255 while Original's mean > 8/255 → `BlackOutput`, revert.
- Runtime: `GL_OUT_OF_MEMORY` or incomplete FBO on resize → revert to builtin of the system's last non-Custom choice (or Off) + event.
- Context loss: `abandon_context()` marks `GlChain`s lost (no deletes). `restore_settings_into` rebuilds from CPU state; failure → builtin path + `Failed` event; the `context_recovery` test is extended (H stage 4).
- `Drop`: delete programs, FBOs, textures unless `context_lost`.

### E.6 Compile cache and failure cache
- Program binaries (ES3 core `glGetProgramBinary`/`glProgramBinary`): `filesDir/Shaders/progcache/<sha256(vertex+fragment+GL_RENDERER+GL_VERSION)>.bin`, LRU cap 32 MiB; a binary that fails to load is deleted and the program recompiled. Root passed via `set_shader_cache_dir(path)`.
- Per-device failure cache in slot-android `shader_library.rs`: `filesDir/Shaders/status.json` `{ "<renderer>|<version>": { "<preset id>@<mtime>": {"ok":false,"error":"first line"} } }`.
- Compile is synchronous on the GL thread (v1); the old look stays on screen until the swap; compile time logged (`Info`, tag `shader`).

### E.7 Threading and budgets
- GL only on the GL thread (ENGINE thread-local, `A:runtime.rs:599`). Directory scans, preset parse and file reads for the picker index run on a `std::thread` spawned by `shader_library::rescan()`, results over an `mpsc` channel polled each frame. `set_shader_stack` parses on the GL thread (≤ 18 small files; royale ~3 MB, measured parse < 50 ms *assumed*).
- Per frame CPU: no allocation, no `glGetUniformLocation`, ≤ 0.3 ms for a 12-pass chain; skip the chain on refreshes with no new frame and nothing dirty.
- GPU budget (design §5.3): ≤ 6 ms chain at 1440×1080 on 60 Hz games; the guard D.6 enforces the hard limit.
- Logging (tag `shader`): GL info at start; every apply (`Applied <ids> in <ms> ms, FBO <MiB> MiB`), every failure (full driver log, redacted paths), every revert, measured cost at apply + 5 s.

### E.8 GL info + ES3 context (stage 0)
- `G:gl.rs`: `pub fn info() -> GlInfo` (GL_VERSION, GL_SHADING_LANGUAGE_VERSION, GL_RENDERER, GL_VENDOR, presence of: EXT_color_buffer_half_float, EXT_color_buffer_float, EXT_texture_border_clamp, OES_texture_border_clamp, EXT_disjoint_timer_query, OES_standard_derivatives, EXT_shader_texture_lod, KHR_parallel_shader_compile, OES_get_program_binary). Extensions via `glGetStringi` on ES3, `glGetString(GL_EXTENSIONS)` on ES2. Logged by runtime after `Compositor::new` (`A:runtime.rs:1803`) as one `Info` line `GL: …`.
- `K:SlotPresenter.kt`: replace `setEGLContextClientVersion(2)` with `setEGLConfigChooser(SlotEglConfig)` (RGBA8888, no depth; first try `EGL_RENDERABLE_TYPE` = `EGL_OPENGL_ES3_BIT_KHR (0x40)`, else ES2 bit 4) and `setEGLContextFactory(SlotEglContext)` (try `EGL_CONTEXT_CLIENT_VERSION 3`, on `EGL_NO_CONTEXT` try 2; `destroyContext` as default). Keep `preserveEGLContextOnPause = true`. Log `"EGL context ES <n>"` via `Log.i`. fbdev (`G:fbdev.rs:202`): try 3 then 2.
- `G:test_egl.rs`: add `TestEgl::new_es()`: `eglBindAPI(EGL_OPENGL_ES_API 0x30A0)`, context `[0x3098, 3, 0x3038]` with `EGL_NO_CONFIG_KHR` (measured: config selection fails for ES on surfaceless Mesa), `eglMakeCurrent(display, NO_SURFACE, NO_SURFACE, ctx)` (surfaceless), `window_size()` 960×640; `Compositor` draws into its own FBOs so no default framebuffer is needed (tests read `read_frame`). Keep `new()` for old tests.

---

## F. Settings, schema, migration, files

### F.1 Types (`A:shader_stacks.rs`)
```rust
#[derive(Clone, Copy, Debug, Serialize, Deserialize)] #[serde(transparent)]
pub struct ParamValue(pub f32);
impl PartialEq for ParamValue { fn eq(&self, o:&Self)->bool { self.0.to_bits()==o.0.to_bits() } } impl Eq for ParamValue {}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize, Default)] #[serde(default)]
pub struct SlotPreset { pub id: String, pub params: BTreeMap<String, ParamValue> }
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)] #[serde(rename_all = "lowercase")]
pub enum ScreenSlot { Builtin(Shader), Preset(SlotPreset) }   // default Builtin(Shader::Off)
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize, Default)] #[serde(default)]
pub struct ShaderStack { pub pre: Option<SlotPreset>, pub scaler: Option<SlotPreset>, pub screen: ScreenSlot }
pub fn stack_key(p: Platform) -> Option<&'static str>; // gba gbc gb nes(=fds) snes md psx tgcd neogeo ngp ws
pub struct RecommendedStack { pub name: &'static str, pub pre: Option<&'static str>, pub scaler: Option<&'static str>,
                              pub screen: Result<&'static str, Shader>, pub systems: &'static [Platform] }
impl ShaderStack { pub fn is_empty(&self)->bool; pub fn to_spec(&self, effect_of: impl Fn(Shader)->ScreenEffect)->StackSpec;
                   pub fn label(&self, titles: &dyn Fn(&str)->String) -> String; /* "ntsc-mini + zfast-crt" */ }
```
Param values are clamped to [min,max] and snapped to the step when applied; non-finite → dropped.

### F.2 `Settings` changes (`A:settings.rs`)
- `Shader::Custom` appended **last** in the enum (serde `"custom"`; existing indices unchanged). Appended last to GBA, GB, GBC, DMG, HOME, LCD lists. `effect()` → `ScreenEffect::None` (only used if someone bypasses the stack). `bends/has_settings/includes_gba_color` false (`has_settings` stays false; Custom's A is routed separately, G.1).
- New field: `#[serde(default, deserialize_with = "lenient_stacks")] pub shader_stacks: BTreeMap<String, ShaderStack>`. `lenient_stacks` deserializes a JSON object entry by entry, dropping (and returning in the load warning) any entry that fails (e.g. a builtin shader name from a newer build), so one bad entry never drops the whole map.
- Accessors: `stack_for(platform) -> Option<&ShaderStack>`, `set_stack_for(platform, ShaderStack)`, `stack_for_mut`.
- Normalization at load (`:1145-1156` block): no change needed (Custom is in every list). Empty stacks are kept (Custom with empty stack = Pixel AA).
- Example `Settings.json` excerpt:
```json
"shader_md": "custom",
"shader_stacks": {
  "md": { "pre": { "id": "bundled:ntsc/ntsc-cgwg-tm.glslp", "params": {} },
          "scaler": null,
          "screen": { "preset": { "id": "bundled:crt/zfast_crt_geo.glslp", "params": { "SCANLINE_WEIGHT": 6.5 } } } },
  "snes": { "pre": null, "scaler": null, "screen": { "builtin": "zfastcrt" } }
}
```
- Upgrade: old files load with an empty map. Downgrade: older builds drop `"custom"` per field (lenient merge keeps their default) and ignore `shader_stacks`. Settings tests in F.7.

### F.3 Per-game (`A:emulation.rs`)
- `EmulationProfile` (stays Copy) gains `pub screen_custom: Option<bool>`. Invariant enforced in `sanitize()`: `screen_shader != Some(Shader::Custom)`; picking Custom in game sets `screen_custom = Some(true)` and leaves `screen_shader` at the previous builtin (or None); picking a builtin sets `screen_custom = Some(false)`.
- `change_visual_and_gameplay` (`:173-210`): for shader keys (0 GBA, 1/21 GB/GBC, 47-49, 70, 73, 103, 112, 113), when the new view value is `Custom` → `screen_custom = Some(true)` instead of `screen_shader = Some(Custom)`.
- `apply_visual_and_gameplay`: if `screen_custom == Some(true)` → `settings.set_shader_for(platform, Custom)` and the caller loads the sidecar into `settings.shader_stacks[key]` (runtime does this once at game start and on edits: `Engine.game_stack: Option<ShaderStack>`; `game_settings()` overlays it so Copy-ness is kept).
- Sidecar path: `GameEmulation/<core_selection::key(uri)>.<core.as_str()>.shader.json` (next to `path()`, `:291`). Format:
```json
{ "version": 1,
  "stack": { "pre": { "id": "bundled:ntsc/ntsc-mini.glslp", "params": {} }, "scaler": null,
             "screen": { "preset": { "id": "bundled:crt/crt-easymode.glslp", "params": { "SHARPNESS_H": 0.6 } } } } }
```
  `pub fn load_stack(root,&uri,core)->Option<ShaderStack>`, `save_stack(...)` (atomic_write), deleted by `EmulationProfile::clear` (also when the legacy marker path is used). Unknown `version` > 1 → ignored with a log line.
- Downgrade: older builds ignore `screen_custom` (serde default, no `deny_unknown_fields`) and the sidecar, and use `screen_shader`.

### F.4 Shader roots, folders, Kotlin → Rust
- Rust reads plain files only: `filesDir/Shaders/bundled/` (personal), `filesDir/Shaders/user/` (mirror), plus `progcache/`, `index.json`, `status.json`, `cost.json`.
- `K:ShaderLibrary.kt` (new):
  - `seedBundled(context): Boolean` — `assets.list("shaders")`; none → return false (public build). Read `assets/shaders/MANIFEST.json`; if its `sha256` equals `filesDir/Shaders/bundled/.manifest-sha` → done. Else copy every `files[]` entry to `filesDir/Shaders/.bundled.tmp/<path>`, fsync, rename old `bundled/` to `.bundled.old/`, rename tmp → `bundled/`, write `.manifest-sha`, delete old. Log count, bytes, ms (`SlotShaders` tag).
  - `mirrorUser(context, treeUri: String?)` — DocumentFile walk depth ≤ 6, extensions `.glslp .glsl .png .txt`, total ≤ 32 MiB (stop + log beyond), copy when size or lastModified changed, delete mirrored files that disappeared, write `filesDir/Shaders/user/.source` with the tree URI; different URI → wipe `user/` first.
  - Called on `gameLoader` right after `BiosLibrary.seedBundled` (`K:MainActivity.kt:1452`), on save-folder change, on Shaders Folder change, on UI action `SHADER_RESCAN_ACTION`.
  - Then `nativeSetShaderRoots(bundled: String?, user: String?)` (null when absent). Rust stores roots and calls `shader_library::rescan()`.
- User folder: SharedPreferences key `shaders_root_uri`. Unset → if the all-systems save root (`saves_root_uri`) is a tree URI, use its child `Shaders` (created on first rescan if missing; read+write permission already held). If the save root is `WITH_ROMS`/unset → no user folder until chosen (Library > Shaders Folder, G.6). Picker request code `SHADERS_REQUEST = 4790` (grep shows 4790 unused; re-check before use). The public build behaves the same.
- JNI (`A:runtime/jni_exports.rs`): `Java_fyi_slot_konkr_MainActivity_nativeSetShaderRoots(env, this, bundled: jstring, user: jstring)`; Kotlin `external fun nativeSetShaderRoots(bundled: String?, user: String?)`. UI actions: `SHADER_RESCAN_ACTION = 60`, `SHADER_FOLDER_ACTION = 61` (handled in the `when` at `K:MainActivity.kt:943`).

### F.5 Index (`A:shader_library.rs`)
`pub struct PresetEntry { id, title, category, slot: Option<SlotKind>, final_: Option<bool>, cost: Option<f32>, passes, params, es3: bool, systems: Vec<String>, source: Root, mtime }`. Bundled entries from `MANIFEST.json`; user entries from parsing (title = file stem, cost None, `es3` = any pass `#version ≥ 130`). Cached in `index.json` keyed by path+mtime. `fn list(slot, platform, es3_ok) -> Vec<&PresetEntry>` ordered: Recommended-for-system (manifest `recommended`), then bundled by category/title, then user by path.

### F.6 Bundled assets and injection
- APK layout: `assets/shaders/MANIFEST.json`, `assets/shaders/NOTICE.txt`, `assets/shaders/glsl/<snapshot-relative path>` (e.g. `glsl/crt/zfast-crt.glslp`, `glsl/stock.glsl`, `glsl/blurs/shaders/royale/blur9fast-vertical.glsl`). Ids use the part after `glsl/`. PNG `ZIP_STORED`, text `ZIP_DEFLATED` level 9.
- MANIFEST.json:
```json
{ "source": "libretro/glsl-shaders", "commit": "a350698", "generated": "2026-12-..Z", "sha256": "<over sorted files>",
  "presets": [ { "id": "crt/zfast-crt.glslp", "title": "zfast-crt", "category": "crt", "slot": "screen", "final": true,
                 "passes": 1, "cost": 0.60, "params": 6, "es3": false,
                 "systems": ["nes","snes","md","psx","tgcd","neogeo"], "recommended": ["nes","snes","md"] } ],
  "files": [ { "path": "crt/zfast-crt.glslp", "bytes": 67, "sha256": "…", "licence": "GPL-2.0+" } ] }
```
  `systems`: CRT and NTSC → the 6 home keys; sharp-bilinear(-scanlines) → all 11. `recommended`: zfast-crt, crt-easymode, crt-geom-mini, crt-gdv-mini → all home; crt-consumer → nes, snes, md; zfast_crt_geo → md, neogeo; crt-royale → psx (heavy); sharp-bilinear → all.
- `tools/fork-dev/shaders/bundle-18.txt` (the 18 ids, one per line) and `manifest-a350698.json` (the per-preset fields above, generated once by `tools/fork-dev/shaders/make_manifest.py` from `tooling/shader-survey/{out,rel}.json` + the slot table in C.1). Committed: lists, manifest, scripts only; no shader files.
- `tools/fork-dev/personal-apk/add_shaders.py`:
  `python3 add_shaders.py <in.apk> <out.apk> --snapshot <zip|dir> --list bundle-18.txt --manifest manifest-a350698.json`
  Drops existing `assets/shaders/*`, resolves each listed preset's closure (`#reference`, `shaderN`, LUT keys; same resolver as C.2 in Python), writes files + MANIFEST (with sha256) + NOTICE.txt (snapshot URL+commit, licence summary, per-file licence class, "Personal build only, not for distribution"), asserts no duplicate names, prints counts and bytes; exit ≠ 0 on a missing file. Importable `inject(zin, zout, …)` so `add_bios.py` can call it in the same rewrite.
- `add_bios.py`: new options `--shaders-snapshot <zip|dir> --shaders-list <txt> --shaders-manifest <json>` (all three or none); calls `add_shaders.inject` while copying, so the APK is rewritten once. Existing positional usage unchanged.
- `make-personal-apk.sh`: new env/option `SHADERS_SNAPSHOT` (default: first existing of `/mnt/e/Projects/slot-for-kpa/libretro-shaders/libretro-glsl-shaders-a350698-2026-11-12.zip`, `E:/Projects/...` same path); when found, passes the three options with `tools/fork-dev/shaders/bundle-18.txt` and the manifest; prints "Shaders: none" otherwise. Final check adds `unzip -Z -1 "$out" | grep -c '^assets/shaders/'` and expects 67 + 2 = 69.
- Size budget: ≤ 1.5 MB added to the APK; `filesDir/Shaders/bundled` 3.2 MB.

### F.7 Settings/schema tests (names)
`settings::tests::custom_shader_round_trips_and_is_last_in_every_list`, `…::stacks_round_trip_with_params`, `…::an_older_settings_file_loads_with_no_stacks`, `…::one_bad_stack_entry_drops_only_itself`, `…::param_values_compare_by_bits`, `emulation::tests::custom_in_game_sets_screen_custom_not_screen_shader`, `…::an_older_build_reads_a_custom_profile_as_its_builtin` (deserialize with a copy of the 3.0.21 struct shape: `screen_custom` ignored, `screen_shader` builtin kept), `…::sidecar_round_trip_and_clear_removes_it`, `…::sidecar_with_unknown_version_is_ignored`.

---

## G. UI spec

### G.1 Shader rows (existing)
- Rows unchanged: GBA Shader (MENU_TEXT 34, key 0), GBC Shader (88, key 21), GB Shader (89, key 1), Shader (124; keys 47, 48, 49, 70, 73, 103, 112, 113), in Settings > Systems > <system> and the pause Screen page.
- L/R cycles the builtin list then `Custom` (value face `SETTING_VALUE_NAMES[26]` "Custom"). `setting_face` (`A:runtime.rs` ~1070) maps `Shader::Custom => 26`.
- A on a Shader row whose value is Custom → `ShelfOverlay::ShaderStack { from, row: 0 }`. `adjust_key` extended: shader row key and value Custom → true. `ShaderFrom::{Systems{platform,row}, Pause{row}}` mirrors `LcdFrom`.
- Under Custom: Curvature row only per D.8; LCD Effect row (`look_rows`) omitted (both `system_page_rows/keys` and `pause_screen_page_rows/key`, so keys and rows stay paired).
- `game_look_key` unchanged (keys already listed).

### G.2 SHADER STACK page (dynamic text, `controls_lines` pattern; cursor id 60)
Heading `"SHADER STACK · <SYSTEM NAME UPPERCASE>"` (pause: `"SHADER STACK · THIS GAME"`). Rows (label → value):
1. `Pre` → title | `None` (home systems only)
2. `Scaler` → title | `None`
3. `Screen` → title | builtin value name (e.g. `zfast-crt`, from SETTING_VALUE_NAMES) | `Pixel AA` for Builtin(Off)
4. `Parameters` → `"<n>"` total params, `"none"` when 0
5. `Recommended Stacks` → `""` (home systems only)
6. `Cost` → `"LIGHT 2.6×"` / `"…(measured)"` / `"Untested stack"`; info row, A does nothing
7. `Reset Stack` → `""`; A empties Pre/Scaler and sets Screen=Builtin(Off)
Keys: Up/Down move (wrap, `move_menu_row`); L/R on rows 1-3 step through that slot's picker list (same order as G.3, skipping dim rows) and apply; A on 1-3 opens the picker, on 4 Parameters, on 5 Recommended, on 7 reset; X on 1-3 clears the slot (Screen → Builtin(Off)); Y held = preview (in game, as `lcd_preview`); B back to the Shader row; SLOT (108) closes on the shelf. Hints: `[("A","Choose"),("X","Clear"),("B","Back")]`, plus `("Y","Preview")` in game.
Every change applies at once (game running: to the paused game; Systems: to the system, applied when a game of it runs) and persists (Systems: `persist_settings`; pause: sidecar + profile save, debounced 700 ms like `tick_lcd_params`).

### G.3 Preset picker (cursor id 61)
Heading `"PRE"`, `"SCALER"`, `"SCREEN"`. Lines: `None` (Pre/Scaler) or the builtins (Screen: `Pixel AA`, then the system's builtin list order), then entries from `shader_library::list(slot, platform, es3)`: section order Recommended, Bundled, User; line label = title (`short_name`, 44 chars), value = cost `"0.6×"`, `"?"` for unknown, or `"FAILED"` / `"NEEDS ES 3"` dim. Section changes are marked by a dim non-selectable line `"— Recommended —"`, `"— Bundled —"`, `"— Your Shaders —"` (cursor skips them). Empty user section on a public build: dim line `"Put .glslp presets in the Shaders folder"`; with no folder: `"Choose a Shaders Folder in Library"`.
Keys: Up/Down 1 row (skip headers), L1/R1 (102/103) 6 rows (a page), A = apply + back to the stack page (row of that slot), Y held preview applies temporarily and reverts on release unless A, B = back without change. Scrolling via `controls::scroll_offset`/`VISIBLE_ROWS`. No text search (no keyboard on these handhelds).

### G.4 Parameters (cursor id 62)
Heading `"PARAMETERS"`. One section per filled slot in order: dim header line `"Pre · ntsc-mini"` etc., then one line per `ParamDef`: label `"<desc>"` (desc from the pragma, `short_name`), value formatted with the step's decimals (0-3, from the step's decimal string in the source), dim with value `"fixed"` when `params_fixed`. Last line `"Reset All Parameters"`.
Value mapping: `v' = snap(clamp(v ± step))`, `snap(v) = min + round((v−min)/step)·step`; Right at max wraps to min and Left at min wraps to max (Andrew: every option row wraps, `A:lcd_params.rs:425-440`); L1/R1 = ±10 steps (clamped, no wrap); hold repeats with the existing menu key repeat; Y = reset this parameter; A on Reset All = clear this stack's `params` for all slots. Stored only when ≠ default (D.4). Live: `set_stack_params` (no recompile). Persist debounced 700 ms.

### G.5 Recommended Stacks (cursor id 63)
Heading `"RECOMMENDED STACKS"`; one line per visible D.7 entry: label = name, value = `"2.6×"`. A applies (replaces all slots, clears params), back to the stack page; Y held preview; B back.

### G.6 Library rows (only new MENU_TEXT entries)
- `MENU_TEXT` grows to `[&str; 177]`: 175 `"Shaders Folder"`, 176 `"Rescan Shaders"`. Appended at the end, so no existing index moves; `LCD_TEXT = MENU_TEXT.len()` shifts the LCD texts automatically (they are computed, not hard-coded).
- `LIBRARY_ROWS: [usize; 13] = [6, 24, 7, 8, 79, 9, 150, 170, 171, 173, 174, 175, 176]`; A on 175 pushes `SHADER_FOLDER_ACTION` (61), on 176 `SHADER_RESCAN_ACTION` (60). Row value text: none (as Export Saves).
- Constants: `const SHADERS_FOLDER_TEXT: usize = 175; const RESCAN_SHADERS_TEXT: usize = 176;`
- Kotlin 61: open `ACTION_OPEN_DOCUMENT_TREE` with request 4790, persist permission, save `shaders_root_uri`, `mirrorUser`, `nativeSetShaderRoots`, toast "Shaders folder: <short name>". Kotlin 60: `mirrorUser` + roots + toast "Shaders rescanned: <n> presets".

### G.7 Messages (exact strings; `set_message` unless noted)
- Failed apply: `"Couldn't load <title>: kept the last look. Details in the Debug Log."` (+ `debug_log` Error with `PresetError` Display incl. driver log)
- Missing: `"Shader <title> is missing: showing the rest of the stack."`
- Heavy warn / revert: D.6 strings.
- Rule-2 clears: D.2 strings.
- SELECT on Custom: `"Custom: <label>"`; empty stack: Custom skipped.
- Public build with no user presets, first time the Screen picker opens: no message (the dim picker line says it).

### G.8 Index-table discipline (must be updated together; each has a guard)
| Table / constant | File | Change | Guard test that must stay green / be extended |
|---|---|---|---|
| `MENU_TEXT [&str;175]` | `A:runtime.rs:673` | → 177, append 175/176 | `ui_feedback_tests.rs:706` (`menu_textures.len() == MENU_TEXT.len() + lcd_texts().count()`); new `shader_library_rows_have_their_texts` asserting `MENU_TEXT[SHADERS_FOLDER_TEXT] == "Shaders Folder"`, `[RESCAN_SHADERS_TEXT] == "Rescan Shaders"` |
| `LIBRARY_ROWS [usize;11]` | `A:runtime.rs:1037` | → 13 | `library_save_rows_push_their_actions_and_older_rows_keep_theirs` (`ui_feedback_tests.rs:1290`): extend for 60/61, assert older rows keep their actions |
| `SETTING_VALUE_NAMES [&str;195]` | `A:runtime.rs:938` | unchanged (reuse 26) | new `custom_shader_shows_custom` asserting `SETTING_VALUE_NAMES[setting_face(Custom)] == "Custom"` |
| `setting_face` Shader arm | `A:runtime.rs` ~1072 | add `Shader::Custom => 26` | exhaustive match (compile) |
| Toast match in `shortcut` | `A:runtime.rs:2734-2762` | add `Custom` arm → no toast, `set_message` | exhaustive match (compile) |
| `Shader::GBA/GB/GBC/DMG/HOME/LCD` | `A:settings.rs:643-680` | append Custom (array lengths +1) | `lcd3x.rs gba_preset_tests` unaffected; new F.7 test |
| `ShaderEffect` / `EFFECTS` | `G:pipeline.rs:122` | unchanged | `each_effect_gets_its_own_constant_mode`, `every_effect_compiles` |
| `menu_cursor` ids | `A:runtime.rs:5684`, `controls_ui.rs:1058` | add 60-63 via `controls_cursor` | `every_parameter_list_and_page_counts_the_rows_it_draws` extended: ids unique, counts = drawn rows |
| Overlay lists that name `ShelfOverlay::Cheats` | `A:runtime.rs:2591, 4282, 4876, 5699, 7846, 8414` | add the 4 shader overlays in the same `|` arms | new `shader_pages_close_and_pause_like_cheats` |
| `system_page_rows/keys`, `pause_screen_page_rows/key` | `A:runtime.rs:5935-5975` | drop LCD Effect under Custom, keep pairs aligned | new `custom_hides_lcd_effect_and_keeps_rows_and_keys_paired` (rows.len()==keys.len() for every system × {builtin, Custom}) |
| `adjust_key` | `A:runtime.rs:5571` | Custom opens the stack page | new `a_on_custom_opens_the_shader_stack` (mirrors `shader_settings_open_from_a_home_consoles_shader_row`) |
Rule for implementers: never insert into the middle of MENU_TEXT / SETTING_VALUE_NAMES; never reuse cursor ids; run `cargo test -p slot-android --features runtime-tests --lib ui_feedback` after every UI edit.

---

## H. Staged plan

Common to all stages: branch `feature/shader-presets` off the then-current release branch; every stage ends with (1) `cargo test --locked -p slot-gfx --no-default-features --features test-support` for the stage's test files, `cargo test --locked -p slot-android --features runtime-tests --lib` (expect only the 13 known GL failures), (2) RESUME.md + `docs/shader-presets-design.md` status line updated, (3) commit with the GitHub no-reply email, (4) an independent Opus review (gate) before the next stage. CI: add each new slot-gfx test file to `checks.yml:35`'s `--test` list in the stage that creates it. Toolchain note: the pinned toolchain may not download in the sandbox; `cargo +stable` with `CARGO_TARGET_DIR=/tmp/slotgfx-target` worked (design §1).
Golden signatures (stages 1-4): `tooling/shader-survey/render_ref.py` renders the reference (Mesa ES 3.2) from `test_frame()` 256×224, viewport 640×480, 3 frames (FrameCount 0..2), and writes `<id>.sig.json` = { size, 32×24 block RGB means, per-row mean luma (center 50% columns), per-column mean luma (center 50% rows), mean }. Rust test renders the same and compares: block means |Δ| ≤ 2.0/255, row/column profiles |Δ| ≤ 3.0/255 each, overall mean |Δ| ≤ 1.0/255. Full PNGs go to `E:\Projects\slot-for-kpa\shader-goldens\` (not the repo) for visual review.

**Stage 0 — prep (Sonnet, ~250 lines, no player change)**
Status: tasks 1-3 DONE (code on branch `shader-s0`: glinfo.rs, TestEgl::new_es, SlotPresenter.kt ES3, fbdev 3->2, checks.yml). Tasks 4-6 (render_ref.py, B.2 doc fixes, docs/shader-stacking-spec.md copy) not part of this pass.
Tasks: 1. `GlInfo` + log line (E.8). 2. `TestEgl::new_es()` + smoke test `es_fixture_makes_a_gles3_context` (`tests/preset_parse.rs` or `tests/es_fixture.rs`). 3. ES3 config chooser/context factory in `SlotPresenter.kt`, fbdev 3→2. 4. `render_ref.py`: copy of `render.py` with `sys.path` = script dir, RetroArch-correct last-pass explicit scale (render to its own size, dump that), `--sig` output, `FrameDirection`/history args. 5. Fix doc divergences B.2 in `docs/shader-presets-design.md` (pointer to this spec). 6. Copy this spec into `docs/shader-stacking-spec.md`.
Tests: `es_fixture_makes_a_gles3_context` (GL_VERSION starts with "OpenGL ES 3"); all existing slot-gfx tests green on the old fixture; Kotlin compile in CI job 2.
Gate: reviewer checks the EGL fallback path by reading code (ES2-only devices), the log line in a Debug Log sample, render_ref.py reproduces `r_all.jsonl` sizes for the 18.
Personal APK after stage: optional (only the GL log line + ES3 context; worth one device run to confirm "OpenGL ES 3.2" on Thor/KONKR/RPC).

**Stage 1 — single-pass loader + present (Opus, ~900 lines)**
Files: `G:preset/{mod,fs,parse,source,chain,stack}.rs`, `G:pipeline.rs`, `G:fbo.rs`, `G:shaders.rs` (PRESENT_FRAG), `G:lib.rs`, `crates/slot-gfx/Cargo.toml` (png), tests.
Tasks: 1. fs/VPath/MemFs/DirFs. 2. parser C.2 complete (all keys, even those used later). 3. source prep C.3 + params extraction. 4. `GlChain` for 1 pass: program, typed uniform table, attrib bindings, VBO. 5. Original texture + GB crop (E.3.1). 6. final viewport V (E.3.3) + present (E.3.4, both NEAREST and Pixel AA paths). 7. `set_shader_stack` with Screen=Preset only; build-then-swap; black check; events. 8. `draw(&mut self)` change. 9. dirty-skip.
Tests (`preset_parse.rs`, no GL): `parses_quoted_bare_and_commented_values`, `integers_written_as_floats_parse`, `reference_chains_and_detects_loops`, `missing_scale_is_source_except_last_is_viewport`, `params_override_by_name_without_parameters_line` (crt-geom-mini `g_in`), `path_escape_is_rejected`, `version_mapping_and_defines` (100/300 es/none, alias defines, precision+derivatives fixups), `active_include_is_rejected`. GL (`preset_render.rs`, ES fixture): golden `zfast_crt`, `yeetron`, `crt_easymode`, `sharp_bilinear`; `a_broken_preset_keeps_the_previous_look` (frame not black, event Failed); `power_animation_keeps_output_size` (FBO size constant across t∈{0.1,0.5,1}); `gb_family_original_is_the_cropped_picture`; `no_new_frame_skips_the_chain` (draw call count via a debug counter).
Gate: reviewer diff-reads `source.rs` vs C.3 and `render_ref.py`, runs goldens, checks no per-frame allocation (inspect), checks builtin path untouched (`curvature`, `lcd_effect`, `pipeline` tests green).

**Stage 2 — multipass (Opus, ~700 lines)**
Tasks: 1. scale resolution + FBO allocation per pass (C.5 formats, caps, budget). 2. filter/wrap/mipmap per pass; border-clamp fallback. 3. Pass*/PassPrev*/alias/Orig binding incl. PassPrev(i+1)=Original. 4. frame_count_mod, typed FrameCount. 5. float/srgb FBOs with fallbacks. 6. resize on V change only.
Tests: goldens `crt_geom_mini`, `crt_consumer` (PassPrevN), `ntsc_simple`, `ntsc_cgwg_tm` (absolute + explicit last-pass scale → Pixel AA present), `ntsc_svideo` (float FBO, frame_count_mod), `ntsc_adaptive` (mirrored_repeat, Orig), `crt_geom` (fwidth fixup), `crt_lottes`, `crt_lottes_fast`, `crt_gdv_mini`, `zfast_crt_geo` (border clamp); `sizes_match_the_survey_for_the_18` (compare against `r_all.jsonl` sizes, with the B.2 #8 last-pass correction); `overscale_viewport_is_uncropped`.
Gate: sizes table, goldens, FBO budget refusal test `a_chain_over_256_mib_is_refused`.

**Stage 3 — parameters (Sonnet, ~300 lines)**
Tasks: 1. pragma defs into `StackInfo`. 2. effective defaults (pragma → overrides). 3. `set_stack_params` uniform-only update + dirty. 4. constants fallback + `params_fixed`.
Tests: `override_changes_output` (zfast-crt `SCANLINE_DARK`, mean luma changes), `params_clamp_and_snap`, `unknown_param_keys_are_ignored`, `constants_fallback_compiles_and_flags_fixed` (synthetic MemFs shader with `float x = PARAM*2.0;` at global scope), `set_params_does_not_recompile` (program ids unchanged).
Gate: reviewer checks ParamDef extraction against the 18 (counts in C.1).

**Stage 4 — LUTs, history, direction, recovery, interim selector (Opus, ~650 lines)**
Tasks: 1. PNG LUT decode/upload (linear/wrap/mipmap). 2. history ring sized by usage; push on upload; redraw variants (E.4) and wire `redraw_paused_game` + recovery re-upload to them. 3. FrameDirection from `rewind_held`. 4. context-loss rebuild (E.5). 5. program binary cache (E.6). 6. Interim selector for the stage-4 personal build: `Shader::Custom` enum value + list entry (F.2 subset) and, while Custom, L1/R1 on the Shader row cycles the Screen slot through `shader_library` bundled presets (stage 7a must have landed), message `"Custom: <title>"`; no stack page yet. Mark the interim code `// INTERIM(stage 6)`.
Tests: golden `crt_royale` (12 passes, 6 LUTs, sRGB), `history_advances_on_upload_only` (synthetic preset sampling Prev1; frames A,B; a redraw upload must not change output; a new upload must), `frame_direction_is_negative_while_rewinding`, `preset_recovery.rs::real_context_loss_rebuilds_the_chain` (extend the `context_recovery` pattern: lose, restore, output equals pre-loss within golden tolerance), `program_binary_cache_round_trip` (skips if `GL_NUM_PROGRAM_BINARY_FORMATS == 0`).
Gate: reviewer runs all goldens + recovery; reads the interim selector for removability.
**Personal test APK after this stage (Andrew's decision)**: requires stage 7a. Checklist for Andrew: pick Custom on SNES/MD, cycle the 18 with L1/R1, power-on animation, Overscale/Integer/Stretch, BFI on, rewind, background/resume, Debug Log `shader` lines, the GL line, crt-royale/crt-lottes/crt-geom smoothness on Thor vs KONKR vs RPC (data for Q1).

**Stage 5 — stacking (Sonnet, ~600 lines)**
Tasks: 1. multi-slot `ShaderStack` (D.3: inputs, Original-per-slot, virtual viewports, per-slot history and aliases). 2. Screen=Builtin path (E.3.5). 3. final-slot determination + D.2 rule-2 checks as a pure fn `normalize_stack(&mut StackSpec, &dyn Fn(&PresetId)->Option<bool /*final*/>) -> Vec<Cleared>`. 4. cost: static sum, `BUILTIN_COST` table measured with the ES harness (task: `cargo test … --test preset_stack -- --ignored measure_builtin_costs` prints the table to paste), GPU timer + baseline + cost.json, revert logic (D.6) behind `set_cost_guard`.
Tests: `a_single_slot_stack_equals_the_preset_alone` (pixel-identical), `pre_output_is_two_times_wide` (ntsc-simple/-svideo/-mini/-adaptive/-cgwg-tm sizes as Pre: 512×224 ×4, 640×224), `pre_plus_screen_matches_manual_composition` (render ntsc-mini then feed its readback as the frame into zfast-crt alone: equal within tolerance), `stack_with_builtin_screen_keeps_fit_geometry` (picture rect identical to no-stack via black-border columns), `final_scaler_then_screen_clears_scaler` (normalize fn), `cost_sum_and_tiers`, `revert_needs_ratio_and_time` (fake timer samples), `slot_aliases_do_not_leak` (two slots both defining alias `X`).
Gate: reviewer checks D.3 against code line by line; recommended stacks render non-black (golden sig for "Composite + zfast-crt" and "Composite Sharp").

**Stage 6 — settings + UI (Sonnet, ~1100 lines)**
Files: `A:shader_stacks.rs`, `A:settings.rs`, `A:emulation.rs`, `A:runtime.rs`, `A:runtime/shader_ui.rs`, `A:runtime/controls_ui.rs`, `A:runtime/ui_feedback_tests.rs`, `A:shader_library.rs`, `A:runtime/jni_exports.rs`, `docs`.
Tasks: 1. F.1-F.3 types and persistence. 2. `apply_game_look` → builds `StackSpec` when Custom (`to_spec`), calls `set_shader_stack`, handles events each frame (log + messages), forces LCD Effect Off, Curvature per D.8. 3. G.1-G.7 pages (replace INTERIM code). 4. G.8 tables. 5. SELECT cycle. 6. `game_stack` load/save at game start/edit; sidecar. 7. missing-preset handling.
Tests: all F.7 tests; G.8 tests; `stack_page_rows_follow_the_system` (no Pre on handhelds, no Recommended on handhelds), `picker_skips_headers_and_pages_with_l1_r1`, `parameter_steps_wrap_and_snap`, `a_game_stack_overrides_the_system_and_clears_with_reset`, `select_cycle_skips_an_empty_custom`, `custom_keeps_core_colour_correction`.
Gate: reviewer walks every G.8 row; runs the full runtime-tests lib; inspects that `EmulationProfile` remains Copy and the 24 `game_emulation` reads still compile unchanged.

**Stage 7 — bundle + injection + Kotlin (Sonnet; 7a can start after stage 1 and run in parallel)**
7a: `ShaderLibrary.kt` seedBundled + `nativeSetShaderRoots` + `shader_library.rs` minimal (bundled list from MANIFEST), `add_shaders.py`, `add_bios.py` options, `make-personal-apk.sh`, `make_manifest.py`, `bundle-18.txt`. 7b (after 6): `mirrorUser`, Shaders Folder/Rescan rows + actions 60/61, request 4790, index cache, failure cache.
Tests: `tools/fork-dev/personal-apk/test_add_shaders.py` (pytest-free `unittest`): closure of the 18 = 67 files, no duplicates, PNGs stored, MANIFEST sha matches, NOTICE lists every file, missing file → exit 1; Kotlin JVM test `ShaderLibraryTest` for the copy decision (same sha → no copy; changed → swap) and mirror delta logic (pure functions taking file lists); CI job 2 compiles Kotlin.
Gate: reviewer builds a personal APK in the sandbox with a fake CI APK (zip with `classes.dex` placeholder) and checks entry list/count 69; confirms the public CI path never references the snapshot.

**Stage 8 — contact sheet, goldens, docs, bookkeeping (Haiku, ~0 Rust lines)**
Tasks: 1. contact sheet of the 18 + 7 stacks (render_ref.py, 480×360 tiles) to `E:\Projects\slot-for-kpa\shader-goldens\contact-sheet.png`. 2. regenerate/commit all `.sig.json`. 3. three-level docs (I.4). 4. CHANGELOG, RESUME, tracker, sheet (I.5). 5. `licenses/shaders.txt` note that the personal build carries `assets/shaders/NOTICE.txt`.
Gate: Opus final review of the whole feature: full test suite, CI green on the push branch, personal APK md5 recorded, device checklist (H stage-4 list + stack page, parameters, recommended, per-game override, public APK picker messages).

**Stage 9 — phase 2 slang / koko-aio (separate gate; Opus plan, Sonnet build)**
Input: Part 2 below (MEASURED on llvmpipe; conversion proven for all 17 passes). Build order: converter + manifest, ShaderChain slang binding mode, parser fixes (§6.1), Mode S/K selection (§5.3), then the device timing run. The 'zero runtime change' preference in the next sentence is NOT achievable: koko needs feedback, vec4 sizes, FinalViewportSize and RGBA16F, so a slang binding mode is required; ES2 fallback is impossible (ES3 + EXT_color_buffer_(half_)float only). Gate questions it must answer before building: offline conversion route (glslang → SPIR-V → SPIRV-Cross `--es --version 300`), how slang semantics map onto C.4 (`Source`, `Original`, `OriginalHistoryN`, `PassOutputN`, `PassFeedbackN`, `*Size` as vec4, push-constant/UBO flattening to plain uniforms, `#pragma format`), whether converted output is shipped as GLSL presets the v1 loader already runs (preferred: zero runtime change), koko-aio pass count/cost on llvmpipe vs crt-pi, its bezel graphics (personal-only assets) and whether slot's `bezel.rs` can draw them instead. Deliverable of the gate: a conversion script under `tools/fork-dev/shaders/slang/`, a list of converted presets with sizes/costs, and the loader gaps (expected: Feedback passes, `OriginalHistory` naming), each with a test. No code before Andrew OKs the gate.

---

## I. Risks, open questions, performance, licences, docs, bookkeeping

### I.1 Risks
1. Mesa vs Adreno/Mali compiler differences (`##`, implicit int→float). Mitigation: on-device compile at selection, failure cache, Debug Log driver text; Andrew's 18 are all compile-clean on Mesa ES 3.2 *(device unverified)*.
2. ES3 context: some older Mali drivers return ES3 but have buggy ES3 configs. Mitigation: ES2 fallback in the factory; GL line in the log.
3. Heavy picks vs the 10× rule (Q1).
4. Compile hitch on first selection (royale: 2.1 s first frame on llvmpipe; hundreds of ms on device *assumed*). Mitigation: binary cache; message is shown after the swap.
5. Memory: royale at 1440×1080 ≈ 5 viewport RGBA8 FBOs ≈ 31 MiB + LUTs; fine under 256 MiB.
6. Index-shift hazards in UI tables: minimized by using dynamic-text pages and append-only MENU_TEXT (G.8).
7. `game_settings()` clones `Settings` (now with a map) on every call (`A:runtime.rs:5440`); called from several per-frame paths *(count not measured)*. Mitigation: keep `game_stack` outside `Settings` and pass it alongside; benchmark in stage 6 review.
8. CI Mesa version differs from the sandbox's 25.2.8: signatures are tolerant; if a CI mismatch appears, regenerate in CI and compare the two before loosening tolerances.

### I.2 Open questions (each has a default so nothing blocks)
- Q1 Cost rule vs picks: crt-geom 13.2×, crt-lottes 18.4×, crt-royale 18.0× on llvmpipe. **Default:** auto-revert only on measured device ratio > 10 AND > 4 ms (or missed frames without a timer); llvmpipe numbers only label/warn. Ask Andrew after the stage-4 device run.
- Q2 Original per slot (D.3) differs from RetroArch's append semantics. **Default:** per-slot Original as specified.
- Q3 Pre virtual viewport factor 2× wide. **Default:** 2× (matches the NTSC picks' own outputs).
- Q4 Curvature shown for Screen=Builtin bending shaders under Custom. **Default:** shown (D.8).
- Q5 Exact manifest titles: **Default:** RetroArch file stems as Andrew named them.
- Q6 Recommended stack list (D.7). **Default:** the 7 listed; Andrew can rename/drop after playtest.

### I.3 Performance plan (Adreno, 1080p; design §5.3 refined)
Picture 1440×1080 = 1.56 MP. Budget ≤ 6 ms GPU for the stack. Pre passes run at ≤ 4× source width × source height (≤ 0.23 MP each, negligible); the Screen preset dominates. Measure in the stage-4 personal build: Debug Log `shader` lines with measured ms and crt-pi baseline per device (Thor, KONKR, RPC); record in RESUME. Skip the chain on refreshes without a new frame (120 Hz panels, menus). No glFinish anywhere.

### I.4 Licences and docs
- Public APK: no libretro files; nothing new in `licenses/`. Personal APK: `assets/shaders/NOTICE.txt` generated per F.6; files never edited (the `#version` strip is in memory). The 18's closure has no CC/NC files (C.1).
- Docs (three levels, linked from README): `docs/shader-presets.md` — 1. plain-language: what Custom and the three slots do, the 18 shaders, Recommended Stacks, per-game, Shaders folder, cost messages; 2. engineer level: multipass rendering as a pipeline of render targets, scale types, uniforms as a parameter API, why per-slot Original, cost measurement, build-then-swap; 3. deep technical: file/struct map, exact uniform table, sizing rules with the SNES example, settings JSON, sidecar, manifest, injection commands, test list, known issues/dead ends (render.py last-pass bug, `parameters` key). Plus `docs/shader-stacking-spec.md` (this file) and the updated design doc.

### I.5 Bookkeeping (each stage that changes state)
- `CHANGELOG.md`: entry under the next version heading ("Custom shaders: RetroArch GLSL presets and 3-slot stacking …").
- `RESUME.md` (repo + `E:\Projects\slot-for-kpa\RESUME.md` per the resume standard): STATE, stage progress, exact test commands, next step, known issues.
- Project tracker `E:\Projects\_PROJECT-TRACKER.md` slot-for-kpa row + dated Change log line; online sheet row (or a FOR CLAUDE / ANDREW block when unreachable).
- `_NEEDS-PLAYTEST`: add the personal build after stage 4 and after stage 8 (`python3 make_needs_playtest.py --apply`).
- Personal APK delivery folder `E:\Projects\slot-for-kpa\slot AJ <version> - shader presets (personal)\`, previous build to `archived\`.
- Memory/project status doc in Context (`claude/slot-for-kpa-fork.md`): offer an update at the end of each session.


---

# PART 2: koko-aio

# koko-aio + Duimon koko-aio presets for slot.: phase-2 research (slang to GLES, offline)

Status: research only (Opus subagent, 2026-12-15). Nothing in the repo (`/home/claude/wt-320`, branch `claude/3.0.21`) was changed.
Builds on: `docs/shader-presets-design.md` (GLSL loader design, stages 1-8) and RESUME.md lines 378-390 (Andrew's decisions: ES3 context with ES2 fallback, personal-build-only bundling, koko-aio + Duimon presets as phase 2, Mega Bezel skipped, bezel art onto slot's bezel system where possible).

Labels used below:
- **MEASURED**: run in this cloud session. GPU numbers come from **Mesa llvmpipe (CPU rasteriser), OpenGL ES 3.2, Mesa 25.2.8**. They are **not device numbers**.
- **ESTIMATED**: arithmetic or reasoning, not run.
- **SOURCE**: read in the named file or line.

Work products are in the cloud workspace only (see section 8). Copy them to the PC or repo before this session ends.

---

## 0. Summary

1. **Repos and licences.** Upstream is `kokoko3k/koko-aio-slang` (GPL-3.0). RetroArch ships a synced copy in `libretro/slang-shaders/bezel/koko-aio`. The Duimon presets are `Duimon/Duimon-koko-aio`, licensed **CC BY-NC-ND 4.0**. Under that licence, a personal build is fine, but any resized, cropped or recomposed Duimon art must never be shared, and it must never be committed to the public `andrewjose/slot-for-kpa` repo.
2. **One shader chain.** All 188 koko-aio presets that have passes (and all 908 Duimon presets) resolve to **the same 17-pass chain** (`koko-aio-ng.slangp`). They differ only in parameters, LUT image paths and one scale factor (`scale1` = 2.0, or 1.0 in `Presets_HiresGames_Fast`). The offline conversion is therefore **17 vertex/fragment pairs, done once**.
3. **Conversion works (MEASURED).** The route is glslang (Vulkan GLSL to SPIR-V), then SPIRV-Cross (`--es --version 300`), then two text fix-ups. **17/17 passes compile and link on GLES 3.2 with `#version 300 es`.** A prototype multipass renderer (feedback, aliases, LUTs, UBO by std140 offsets, push-constant struct) rendered koko-aio and Duimon presets correctly, with bezel, background, masks and curvature.
4. **ES2 fallback is impossible (MEASURED).** SPIRV-Cross refuses legacy targets because koko uses `uint`. koko-aio therefore needs ES 3.0 plus a float colour-buffer extension.
5. **Cost (MEASURED on llvmpipe, relative to crt-pi at the same resolution).** Full CRT presets are 5.3-8.8x crt-pi. Light settings are 3.9-4.9x. Handheld overlay presets are 2.1-3.2x. All are under the design's ~10x auto-revert line but inside the "warn" band. The final pass is about 65% of the time.
6. **Memory (ESTIMATED).** On the device the bigger risk is memory: bezel PNGs are 2927x2190 (34 MB of VRAM each when mipmapped) and Duimon backgrounds are 3840x2160 (33 MB).
7. **Bezels.** koko draws the bezel, background and ambilight *inside the shader* (final pass). Duimon's CRT systems need that mode ("koko owns the panel"), which replaces slot's Bezel row and Screen Size rows for that preset. slot's own overlays can still be used with koko when the shader's bezel, background and ambilight are off ("screen-only" mode).

---

## 1. Repositories, versions, licences

| Repo | URL | HEAD (clone) | Licence (SOURCE) |
|---|---|---|---|
| koko-aio (canonical) | https://github.com/kokoko3k/koko-aio-slang | `c175a67` 2026-12-07 | `LICENSE` = full GNU GPL **v3** text |
| RetroArch-bundled copy | https://github.com/libretro/slang-shaders, `bezel/koko-aio/` | `3f4b8a3` 2026-12-13 | same LICENSE. Slightly behind upstream: `final_pass.slang`, `halo.slang`, `ambi_temporal_pass.slang`, `config*.inc`, `functions.include.slang` differ, plus an extra `functions.include_new.slang` |
| Duimon presets | https://github.com/Duimon/Duimon-koko-aio | `86b9f83` 2025-04-21 (only branch `main`; the GitHub search listing showed a last push of 2026-11-25) | `LICENSE.md` = **CC BY-NC-ND 4.0**. Every params/preset file carries the header "RELEASED UNDER CC BY NC ND LICENSE" |
| Extra/third-party presets | https://github.com/kokoko3k/koko-aio-slang-presets-and-overlays | `a3570e6` 2026-03-14 | **No LICENSE file.** `Duimon_additional_presets/` (299 MB) is kokoko3k's older adaptation of Duimon's legacy "Retroarch-Overlays" (credits in `00-readme.credits.txt`). Superseded by Duimon-koko-aio |
| (not relevant) | github.com/kokoko3k/koko-aio | 2021 | GLSL for FS-UAE, not RetroArch |

Access notes: `git clone` over HTTPS worked through the proxy. `gh api repos/...` returned HTTP 403 ("GitHub access to this repository is not enabled for this session"), so the metadata above comes from the clones plus `gh search repos`.

koko-aio overlay images with their own licences (SOURCE: `textures/overlays/*.LICENSE.txt`):
- `gbp.jpg`: CC BY-SA 3.0 (fezz)
- `lynx.jpg`: public domain (Etan Amos, adapted by Antonio Orefice)
- `psp-e1000.jpg`: CC BY 3.0 (Tokyoship)
- `gamegear.jpg`, `gba.jpg`, `gbc.jpg`, `gbm.jpg`: no separate licence file. Assume the repo's GPL-3.0; unverified.

**What this means for bundling:**
- **Personal APK, never distributed:** neither the GPL's nor CC's distribution conditions are triggered. Good practice still applies: ship `LICENSE` (GPLv3), the overlay `*.LICENSE.txt` files and Duimon's `LICENSE.md` with its header lines unchanged, and put the snapshot URLs and commits in `assets/shaders/NOTICE.txt` (same pattern as design section 4).
- **If the APK is ever given to anyone:**
  - koko (GPL-3.0): the converted GLSL is a derived "object" form. Ship the original `.slang` sources and the converter script next to it, plus the GPL text. This is cheap, so ship the sources anyway (0.41 MB).
  - Duimon (BY-NC-ND): verbatim copies may be shared non-commercially with attribution. **Adapted material may not be shared at all.** That covers downscaled PNG/JPG, art cut to slot's `OverlayArt`, and alpha-cut screen windows. Keep any Duimon-derived art personal-build only, and **never commit Duimon files or derivatives to `andrewjose/slot-for-kpa` (public)**. The injection script may *download* them at build time.
- **Public CI APK:** must not contain any koko or Duimon file. This matches the 2026-12-08 15:20 correction.

---

## 2. Inventory (MEASURED from the clones)

### 2.1 Presets

| Set | .slangp | Notes |
|---|---|---|
| `koko-aio-ng.slangp` (root) | 1 | The 17-pass chain and LUT list. Every other preset `#reference`s it |
| `koko-aio-ng-DMG.slangp` | 1 | Same chain |
| `Presets-ng/` | 36 | Monitor-*, `TV/Tv-NTSC-*` (4), `VGA/*` (5), `VectorGFX/*` (2), `Base.slangp` |
| `Presets_HiresGames_Fast/` | 77 (74 with passes) | Mirrors Presets-ng, Presets-4.1 and Handhelds with **`scale1 = 1.0`** (no internal 2x). Meant for PS2/DC/upscaled PSX |
| `Presets-4.1/` | 32 | Older look presets, same chain |
| `Presets_Handhelds-ng/` | 30 | GB/GBP/GBC/GBA/GG/Lynx/PSP/VirtualBoy/Dots, `*-Overlay*` use `textures/overlays/*.jpg` |
| `_Presets_dontuse/` | 14 | Upstream says do not use |
| `refs/` (x2) | 6 | Parameter fragments, 0 passes |
| `_standalone-shaders/` | 3 | Separate 3- and 4-pass chains (gameboy-mono, ambi); not in scope |
| **Duimon** `Presets/` | **908** in 142 system folders | All `#reference "../../zzz_global_params/Base_Shader/CRT*.slangp"`, which point to `../../../shaders_slang/bezel/koko-aio/Presets-ng/Monitor-Screen_Hmask-Screen_SlotMask.slangp` (RetroArch's bundled path), or for handhelds straight to `Presets_Handhelds-ng/*-Overlay.slangp` |

Resolver result (MEASURED, `kscripts/resolve.py`): **188/188 koko presets with passes use the identical 17-pass list.** The only per-preset difference in pass metadata is `scale1` (2.0 versus 1.0). Everything else is parameters and LUT paths.

### 2.2 The 17 passes (`koko-aio-ng.slangp`; sizes MEASURED for a 256x224 input and a 1920x1080 viewport)

| # | shader / alias | scale | target | filter / wrap | feedback read | notes |
|---|---|---|---|---|---|---|
| 0 | colortools_and_ntsc_pass | src x1 | RGBA16F 256x224 | lin / mirrored_repeat | own Feedback, avglum_passFeedback | phosphor persistence, NTSC |
| 1 | fxaa / upscale_pass | src **x2** (x1 in HiresFast) | RGBA16F 512x448 | lin / mirrored_repeat, **mipmap_input1** | colortools Feedback | |
| 2 | shift_and_bleed | src x1 | RGBA16F 512x448 | lin / mirrored | | |
| 3 | in_glow_x | src x1 | RGBA16F 512x448 | lin / edge | colortools Feedback | |
| 4 | in_glow_y / in_glow_pass | src x1 | RGBA16F 512x448 | lin / border | colortools Feedback | |
| 5 | halo_pre_gamma | src x1 | RGBA16F 512x448 | lin / border | | |
| 6 | halo | src x1 | RGBA16F 512x448 | lin / border | | |
| 7 | avglum_pass | src x0.5 | RGBA16F 256x224 | lin / border | own Feedback | textureLod on mipmapped colortools |
| 8 | reflection_blur_pre | src x1 | RGBA8 256x224 | lin / border | | |
| 9 | reflection_blur | src x1 | RGBA16F 256x224 | lin / mirrored | colortools Feedback | |
| 10 | bloom_pass_1 | src x1 | RGBA8 256x224 | lin / mirrored | | |
| 11 | bloom_pass_2 | src x0.5 | RGBA8 128x112 | lin / edge | | |
| 12 | bloom_pass_3 | src x1 | RGBA8 128x112 | lin / edge | | |
| 13 | bloom_pass_4 / bloom_pass_final | src x1 | RGBA16F 128x112 | lin / mirrored | | textureLod halation |
| 14 | ambi_temporal_pass | **absolute 96x64** | RGBA16F | lin / border | own Feedback | ambilight |
| 15 | helper_pass | **absolute 128x128** | RGBA16F | lin / mirrored | own Feedback | noise, vignette |
| 16 | final_pass | **viewport x1** | RGBA8 (default) | lin / edge | **final_passFeedback** (unless `DISABLE_LAST_FEEDBACK_PASS`) | scanlines, masks, bezel, background, everything |

Counts:
- Passes: min, typical and max are all **17**.
- Render targets: **11 float (RGBA16F)**, 5 RGBA8, 1 viewport.
- No `srgb_framebuffer`.
- `mipmap_input` on pass 1 only, but koko reads mip levels of `colortools_and_ntsc_pass` from passes 7, 13 and 14 too.
- Feedback in 5 passes (`colortools_and_ntsc_passFeedback` 19 refs, `avglum_passFeedback` 16, `helper_passFeedback`, `ambi_temporal_passFeedback`, `final_passFeedback`).
- **No OriginalHistory, no PassOutputN.**
- `#pragma format`: none active (one commented `R32G32B32A32_SFLOAT`).
- `frame_count_mod`: none.

### 2.3 Parameters, includes, semantics
- **279** `#pragma parameter` lines in `shaders-ng/config.inc`. The final pass sees 277, including `LABELxxxx` section headers with min = max (the UI must show these as headers, not sliders).
- Optional plugin parameters (`config/plugins/disabled/*.txt`: led1-3, adaptive_strobe, lcd_antighosting) are pulled in by `#pragma include_optional`.
- Includes:
  - `#include "config.inc"` → `../config/config-static.inc`, `config.globals.inc` (976 lines of `#define NAME global.NAME`)
  - `includes/{functions,blooms,pixel_glows,pack_unpack}.include.slang`
- RetroArch extensions used: `#pragma include_optional "../config/config-user-optional.txt"` (RA 1.17+) and `##` token pasting (`final_pass##Feedback`, `config.inc:715`). Both are resolved offline by the converter and glslang, so nothing reaches the device.
- Source size: 10,483 lines of slang. Converted GLSL ES is 20,573 lines, 612 KB (141 KB gzipped) for 34 files.
- UBO (`std140`, `set=0,binding=0`) is **1204 bytes**: `MVP`, `FinalViewportSize`, alias `...Size` vec4s, `OriginalFPS`, `CurrentSubFrame`, `TotalSubFrames`, `FrameTimeDelta`, `OriginalAspectRotated` and about 250 parameters.
- Push constant block `Push params` (`config.inc:8-29`, exactly 128 bytes): `SourceSize`, `OriginalSize`, `OutputSize`, `avglum_passFeedbackSize`, `FrameCount` (uint), `Rotation` (uint) and 14 hot parameters.
- RA feature defines that koko tests: `_HAS_FRAMETIME_UNIFORMS`, `_HAS_ORIGINALASPECT_UNIFORMS` (emitted by RA, `glslang_util.c:339-342`) and `_HAS_ROTATION_UNIFORM` (koko defines it itself, `config-static.inc:14`).
- Compile-time switches live in `config/config-user-optional.txt` (`#define`s): `DISABLE_LAST_FEEDBACK_PASS`, `DELTA_RENDER`, `HALVE_BORDER_UPDATE`, `FPS_HALVER`, `ANTIBURN_*`, `FEEDBACK_SAMPLING_WORKAROUND` (the template mentions a Retroid Pocket 5 Qualcomm Vulkan quirk), `D3D_WORKAROUND`, `SUBFRAMES_OPTIMIZATIONS` and others. **Every combination is a separate offline conversion.**

### 2.4 Per-pass GLSL features after conversion (MEASURED by grep on the `.frag.es300.glsl` outputs)

| pass | lines | texture() | textureLod | textureSize | fwidth/dFdx | discard | gl_FragCoord | loops | samplers | varyings |
|---|---|---|---|---|---|---|---|---|---|---|
| final_pass | 1432 | 17 | 3 | 2 | 1 (`fwidth`, src line 1478) | 0 | 0 | 0 | **14** | 21 (32 comps, ≥8 vec4 rows) |
| fxaa | 1545 | 5 | 23 | 0 | 1 | 0 | 0 | 1 | 3 | 11 |
| colortools_and_ntsc | 962 | 31 | 0 | 0 | 0 | 0 | 0 | 1 | 3 | 8 |
| ambi_temporal | 735 | 3 | 3 | 0 | 0 | 0 | 0 | 4 | 6 | 12 |
| in_glow_y | 696 | 10 | 5 | 0 | 0 | 0 | 0 | 0 | 5 | 18 |
| avglum | 625 | 6 | 10 | 0 | 0 | 0 | 0 | 5 | 3 | 9 |
| others | 336-606 | 0-11 | 0-8 | 0 | 0 | 0 | 0 | 0-2 | 1-4 | 2-10 |

**GLES 3.0 issues found:**
1. `noperspective` qualifiers (100 in the sources) make SPIRV-Cross emit `#extension GL_NV_shader_noperspective_interpolation : require` (34 times). This extension's availability on Adreno and Mali is unverified.
   - **Fix:** strip the extension line and the qualifier. Every pass draws a full-screen quad with w = 1, so noperspective and smooth interpolation are identical.
   - MEASURED: compiles 17/17 after the fix and renders correctly.
2. The SPIRV-Cross 2021 CLI emits `precision mediump float;`. RetroArch sets `SPVC_COMPILER_OPTION_GLSL_ES_DEFAULT_FLOAT_PRECISION_HIGHP` (`shader_gl3.c:301-306`).
   - **Fix:** rewrite to `highp`. On Adreno and Mali, mediump is real fp16 and would band.
3. `uint` and bitwise ops are used (`frame_is_even`: `int(FrameCount) & 1`, `functions.include.slang:124`). They are core in ES 3.0 and **impossible in ES 2**. MEASURED errors:
   - `spirv-cross --es --version 100`: "Unsigned integers are not supported on legacy targets"
   - with `--flatten-ubo`: "All basic types in a flattened block must be the same"
4. **11 RGBA16F render targets.** ES 3.0 does not guarantee float renderability; this needs `GL_EXT_color_buffer_half_float` or `GL_EXT_color_buffer_float`. Without them, refuse koko. Do not fall back to RGBA8: koko stores negative values and values above 1.0 (`koko-aio-ng.slangp` comments at passes 0, 1, 3 and 9).
5. 14 samplers in the final pass, against the ES 3.0 minimum `GL_MAX_TEXTURE_IMAGE_UNITS` of 16: OK, but no headroom for plugins.
6. 32 varying components in the final pass, under the ES 3.0 minimum of 15 vec4 rows: OK.
7. UBO 1204 bytes, under the 16 KB minimum: OK.
8. Not used: compute, SSBO, textureGather, texelFetch, 3D textures, texture arrays, `discard`, `gl_FragCoord`.

### 2.5 LUT and art assets (MEASURED file sizes and dimensions)

koko `textures/` (13 files in use, 8.04 MB on disk):

| File | Dimensions | Size | Notes |
|---|---|---|---|
| `monitor_body_curved.png` | 2931x2190 | 357 KB | **mipmapped** |
| `monitor_body_straight.png` | 2931x2190 | 272 KB | **mipmapped** |
| `background_under.png` | 1920x1080 | 1.86 MB | |
| `background_over.png` | 1920x1080 | 2.08 MB | |
| `backdrop.jpg` | | 86 KB | |
| `side_shade-helper*.png` | 320x320 | 4 KB | |
| `overlays/*.jpg` | | 0.38-0.51 MB each (7) | handheld device photos |

Duimon `Graphics/`: 593 files, **462 MB** (464 JPG = 321.5 MB, 129 PNG = 140.3 MB).
- System backgrounds are **3840x2160 JPG**, 0.27-1.54 MB each (NDS PNGs up to 5.8 MB). Day and Night variants.
- `_bezel/` holds 20 PNGs totalling 27.8 MB, for example:
  - `bezel_curved.png` 2927x2190, 1.87 MB
  - `bezel_straight.png` 1.45 MB
  - `dual_bezel_*` 2994x2246
  - `bezel2_*` 3087x2315
  - `*_nf` (no-frame) variants
  - `_90` / `_270` rotated variants
  - `PVM20_bezel.png`, `TM20_bezel.png`

Bundle sizes (MEASURED file closure: presets, every `#reference`, all slang sources, effective LUT files; `kscripts/closure.py`):

| Set | Presets | LUT files | Raw MB |
|---|---|---|---|
| Recommended koko 10 (section 6) | 10 | 9 | **6.64** (6.17 of it textures) |
| All koko presets (excluding dontuse and standalone) | 174 | 13 | 8.61 |
| Duimon, slot systems, day `[Bezel]` and handheld only | 18 | 27 | **21.25** |
| Duimon, slot systems, every variant (Bezel/002/003, Night, Alt) | 106 | 59 | 42.54 |
| **koko 10 + Duimon 18** | 28 | 30 | **24.14** |
| Converted GLSL (17 pairs) | | | +0.61 (0.14 gzipped) |

GPU memory (ESTIMATED arithmetic: RGBA8 = 4 B/px, mip chain x1.33):
- Each monitor body (koko 2931x2190 or Duimon 2927x2190) is 25.6 MB, or **34 MB mipmapped**. RetroArch loads both curved and straight bodies, about **68 MB**.
- Duimon background 3840x2160 is **33 MB**.
- koko `background_over` 1920x1080 is 8.3 MB.
- FBOs:
  - MEASURED allocation in the prototype, which ping-pongs *every* pass: 43.1 MB at 1920x1080 (SNES input), 47.2 MB at 2400x1080, 24.2 MB for HiresFast.
  - ESTIMATED with feedback buffers only for the 5 feedback passes: about 21.5 MB plus 9.4 MB, so about 31 MB at 1920x1080.
- Total for a Duimon CRT preset: **about 140-150 MB of GPU memory** (ESTIMATED). Section 6 lists ways to cut it (load only the body actually used, downscale privately).

---

## 3. Conversion route (offline, at build time)

### 3.1 What RetroArch itself does (SOURCE: RetroArch `677d663`)
- **Preprocess** (`gfx/drivers_shader/glslang_util.c`):
  - the root file's first line must be `#version`
  - after it, insert `#extension GL_GOOGLE_cpp_style_line_directive : require`, the four feature defines (`:339-343`) and `#line` directives
  - recursively inline `#include "..."` and `#pragma include_optional "..."` (`:897-928`; missing optional files are skipped)
- **Per stage** (`:1240-1297`): keep lines while the current `#pragma stage` matches, drop `#pragma name` and `#pragma format`, keep other pragmas.
- **Compile** to SPIR-V with glslang (`glslang.cpp:170-178`: Vulkan client, version 100 semantics).
- **Reflect** the SPIR-V (`slang_process.c`):
  - only **active buffer ranges** are mapped
  - an active UBO/push member that is neither a known semantic nor a parameter is a hard error ("Unknown semantic found", `:3167`)
  - unused members (for example `V_POWER`, `DOT_M_*` and the LED/ADPT plugin parameters when plugins are off) are ignored
- **GL core / GLES3 path** (`shader_gl3.c:268-470`), with SPIRV-Cross C API options:
  - `GLSL_ES = HAVE_OPENGLES3`, version from `gl3_get_cross_compiler_target_version()`
  - default float and int precision **highp**
  - no 420pack
- **Renames** in the same path:
  - vertex inputs → `RARCH_ATTRIBUTE_<loc>`
  - varyings → `RARCH_VARYING_<loc>`
  - push block → `RARCH_PUSH_{VERTEX,FRAGMENT}` / `_INSTANCE`
  - UBO → `RARCH_UBO_{VERTEX,FRAGMENT}` / `_INSTANCE`
  - samplers → `RARCH_TEXTURE_<binding>`
- **Binding at runtime:**
  - the UBO is either a real uniform block (`glGetUniformBlockIndex`, `:511`) or flattened
  - push members via `glGetUniformLocation("RARCH_PUSH_FRAGMENT_INSTANCE.<name>")` (`:1795-1840`)
- **GLES3 wrap modes:** `clamp_to_border` is mapped to **clamp_to_edge** (`shader_gl3.c:120-125`). On RetroArch Android, koko already runs with edge clamping, so parity means edge.
- **Newer RA:** `video_gl_direct_spirv` (`settings_def_video_gl_direct_spirv.h`) hands SPIR-V straight to drivers with `GL_ARB_gl_spirv`. That extension does not exist on GLES, so it is irrelevant here.

### 3.2 What was run here (MEASURED)
- **Tools:**
  - `pip` has no glslang. `apt-get install glslang-tools spirv-cross` worked (Ubuntu noble: glslang 15.1.0, SPIRV-Cross 2021.01.15).
  - `static.rust-lang.org` is refused by the proxy (HTTP 403), so no rustup or cargo toolchain downloads.
- **Converter `kscripts/slang2gles.py`** mirrors 3.1 with these differences:
  - no `#line` directives
  - attribute names kept (`Position`, `TexCoord`)
  - varyings renamed by location with `spirv-cross --rename-interface-variable in|out <loc> RARCH_VARYING_<loc>`
  - fix-ups: `mediump` → `highp`; strip the noperspective extension and qualifier
- **Command chain per pass and stage:**
  ```
  glslangValidator -V --target-env vulkan1.0 -o X.frag.spv X.frag
  spirv-cross X.frag.spv --es --version 300 --output X.frag.es300.glsl [--rename-interface-variable ...]
  ```
- **Results:**

| Step | Result |
|---|---|
| glslang to SPIR-V | 17/17 vertex + 17/17 fragment OK |
| SPIRV-Cross ES 300 | 17/17 OK |
| SPIRV-Cross ES 100 | 0/17 (uint / flatten errors above) |
| GLES compile + link (`compile_check.py`, Mesa ES 3.2 context, `#version 300 es`) | **17/17 OK** (282-295 active uniforms, 1 uniform block each) |
| Same with `#define DISABLE_LAST_FEEDBACK_PASS` (separate conversion) | 17/17 OK |
| Every active UBO/push member is a known semantic or a `#pragma parameter` | yes (checked against the converted text) |

- **Render (`kscripts/slang_render.py`, prototype ShaderChain in Python/ctypes):**
  - ping-pong feedback
  - alias samplers use the *next* pass's filter, wrap and mipmap (koko's note 0 in `koko-aio-ng.slangp`)
  - Feedback samplers use the pass's own settings
  - mipmaps generated after pass 0
  - LUTs bound by name
  - UBO filled at the GL-reported std140 offsets
  - push struct via `params.<name>`
  - Results: non-black, correct images for the root preset, `Monitor-Balanced`, `Monitor-Screen_Hmask-Screen_SlotMask`, TV-NTSC, Lottes, Ambilight, GBA/GBC overlays, Duimon SNES `[Bezel]` / `[Bezel_003]`, Duimon Genesis and Duimon GBA. PNGs are in `/home/claude/kout/png/`.
- **Orientation (MEASURED):** slang assumes the Vulkan convention (texture row 0 = top, TexCoord (0,0) = top-left).
  - Upload Original and LUTs **top row first, without flipping**, and render every FBO as-is.
  - Only the present to the window flips Y, as RetroArch's glcore does.
  - Flipping input or LUTs gave an upside-down, wrongly cropped image in the first run.
- **Start-up transient (MEASURED):** from a cold start, frames 0-12 are erratic (mean luma 0 to 90, some black frames). The output converges by about frame 25 (mean 72.2 from frame 33 on).
  - Cause: feedback textures start at zero, so koko's resolution-switch detector (`RESSWITCH_*`, `config-static.inc:153-155`) fires.
  - slot needs to clear feedback textures to 0 and expect about 0.4 s to settle on preset load and on core resolution changes. This is upstream behaviour, not a bug.

### 3.3 Semantic mapping: slang vs RetroArch GLSL (.glslp) names

| slang semantic (koko block) | type | RetroArch GLSL uniform | Note |
|---|---|---|---|
| `MVP` (UBO) | mat4 | `MVPMatrix` | ortho 0..1 → clip. Position is a vec4 in 0..1 |
| `SourceSize` (push) | vec4 (w,h,1/w,1/h) | `InputSize` / `TextureSize` (vec2) | input of this pass |
| `OriginalSize` | vec4 | `OrigInputSize` / `OrigTextureSize` | |
| `OutputSize` | vec4 | `OutputSize` (vec2) | |
| `FinalViewportSize` | vec4 | **none** | the full viewport (panel); used for bezel and background placement |
| `<alias>Size`, e.g. `upscale_passSize` | vec4 | `<alias>InputSize` / `TextureSize` | |
| `<alias>FeedbackSize` | vec4 | **none** | |
| `FrameCount` (push) | **uint** | `FrameCount` (int or float) | advance on upload, not on redraw (design 1) |
| `FrameDirection` | int | `FrameDirection` | not used by koko |
| `Rotation` (push) | uint | **none** | 0..3; slot: core rotation, else 0 |
| `CurrentSubFrame`, `TotalSubFrames` | uint | **none** | 1 and 1 (no sub-frames in slot) |
| `OriginalFPS` | float | **none** | core fps (e.g. 59.73 / 60.1 / 50) |
| `FrameTimeDelta` | uint | **none** | µs since last frame |
| `OriginalAspect`, `OriginalAspectRotated` | float | **none** | core aspect |
| sampler `Source` | | `Texture` | |
| `Original` | | `OrigTexture` | |
| `OriginalHistoryN` | | `PrevNTexture` | not used by koko |
| `PassOutputN` | | `Pass(N+1)Texture` | not used by koko |
| `<alias>` | | `<alias>Texture` | |
| `<alias>Feedback` / `PassFeedbackN` | | **none in practice** (0 of 623 GLSL presets use Feedback, design 2) | |
| LUT `<name>` / `<name>Size` (vec4) | | `<name>` / `<name>Size` (vec2) | |

**Conclusion:** koko cannot be re-expressed as a `.glslp`. It needs Feedback, vec4 sizes, `FinalViewportSize`, Rotation and the frametime semantics. slot's `ShaderChain` needs a **"slang-converted" binding mode** alongside the GLSL mode:
- one `std140` block `UBO`, filled from offsets (query `GL_UNIFORM_OFFSET` once after link, or read a converter manifest)
- a struct uniform `params.<member>` set with `glUniform*`
- samplers by slang name
- types taken from `glGetActiveUniform` (uint versus float, as design section 2 already requires)
- a per-pass list of *active* members recorded by the converter (SPIRV-Cross `get_active_buffer_ranges`), so that a missing semantic is a load error, as in RetroArch

**Parameters, slang vs glslp.** The syntax is identical in both formats:
- `#pragma parameter NAME "desc" default min max step` in the shader
- `NAME = "value"` overrides in the preset, including inherited `#reference` chains

The only difference is storage: GLSL makes them `uniform float NAME` (`PARAMETER_UNIFORM`), slang makes them UBO or push members. koko's `config.globals.inc` maps `NAME` → `global.NAME`; after conversion they are members of the unnamed `UBO` block (GL name `NAME`) or of `params` (GL name `params.NAME`). The design's parser, override merging and SHADER SETTINGS page can be reused unchanged; only the uniform setter differs.

Preset-parser additions needed for koko and Duimon:
1. **Path wildcards** `$VID-DRV$`, `$CORE$`, `$CORE-REQ-ROT$`, `$VID-DRV-PRESET-EXT$`, `$VID-DRV-SHADER-EXT$` (RA `video_shader_parse.c:151-246`). If the substituted file is missing, RA **falls back to the literal path** (`:399-409`). Duimon ships literal `$VID-DRV$_$CORE$.params` files, which are empty, so the fallback just works. slot can pass `glcore`, or the literal tokens.
2. **Missing `#reference` = warning and skip, not an error** (RA `video_shader_parse.c:538-541`). Duimon's `zzz_global_params/Graphics/bezel_003.params:28` has `#reference "/params/b3scale.params"`, an absolute path that is missing on Android/Linux. All `[Bezel_003]` presets hit this; MEASURED that they render once the reference is skipped.
3. Texture-path overrides in `.params` files (`monitor_body_curved = "../../Graphics/_bezel/..."`) resolve **relative to the file that sets them**.
4. Tolerate `MONITOR.slangp`'s stray trailing quote (`...slangp""`).

---

## 4. Cost

### 4.1 MEASURED on llvmpipe (Mesa ES 3.2). Not device numbers
- Method: 30 frames; mean of frames 18-29 with the min and max dropped. Input 256x224 unless noted.
- Reference: crt-pi measured here with the design's `render.py`: **10.8 ms @1440x1080, 14.4 ms @1920x1080, 17.7 ms @2400x1080** (zfast-crt 6.5 / 8.6 / 10.5).

| Preset (overrides) | Viewport | ms | x crt-pi (same res) | FBO alloc MB |
|---|---|---|---|---|
| `koko-aio-ng.slangp` (everything off) | 1920x1080 | 47.8 | 3.3 | 43.1 |
| Presets-ng `Monitor-Screen_Hmask-Screen_SlotMask` (Duimon's base) | 1920x1080 | 96.6 | 6.7 | 43.1 |
| same, HiresGames_Fast (`scale1 = 1`) | 1920x1080 | 77.8 | 5.4 | 24.2 |
| same + DO_BLOOM/HALO/AMBILIGHT/BEZEL/BG_IMAGE/IN_GLOW = 0 | 1920x1080 | 64.3 | 4.5 | 43.1 |
| HiresFast + the same zeroes ("light") | 1920x1080 | **55.9** | **3.9** | 24.2 |
| `Monitor-Balanced` | 1440 / 1920 / 2400 x1080 | 87.5 / 97.9 / 102.4 | 8.1 / 6.8 / 5.8 | 39.0 / 43.1 / 47.2 |
| `Monitor-Balanced`, 320x240 input | 1920x1080 | 105.6 | 7.3 | 52.0 |
| `Monitor-Lottes-ShadowMask` | 1920x1080 | 94.1 | 6.5 | 43.1 |
| `Monitor-Ambilight-immersive` | 1920x1080 | 91.4 | 6.3 | 43.1 |
| `TV/Tv-NTSC-Generic` | 1920x1080 | 111.9 | 7.8 | 43.1 |
| `TV/Tv-NTSC-Megadrive-Genesis` (320x224) | 1920x1080 | 126.0 | **8.8** | 49.6 |
| Handheld `GameboyAdvance-Overlay` (240x160) | 1920x1080 | 40.5 | 2.8 | 34.5 |
| Handheld `GameboyColor-Overlay` (160x144) | 1920x1080 | 30.9 | 2.1 | 27.5 |
| Duimon `Nintendo_SNES-[Bezel]` | 1920 / 2400 x1080 | 87.3 / 93.7 | 6.1 / 5.3 | 43.1 / 47.2 |
| Duimon SNES `[Bezel_003]` | 1920x1080 | 87.0 | 6.0 | 43.1 |
| Duimon SNES `[Bezel]` + BLOOM/HALO/IN_GLOW/SHIFT_RGB = 0 | 1920x1080 | 70.4 | 4.9 | 43.1 |
| Duimon `SEGA_Genesis-[Bezel]` (320x224) | 1920x1080 | 96.4 | 6.7 | 49.6 |
| Duimon `Nintendo_GBA` (240x160) | 1920x1080 | 46.1 | 3.2 | 34.5 |
| SlotMask with `DISABLE_LAST_FEEDBACK_PASS` | 1920x1080 | 97.3 | 6.8 | n/a |

The last row shows no gain on llvmpipe, which has no bandwidth bottleneck; the upstream "huge boost" claim concerns RetroArch's extra viewport-size feedback copy.

Per-pass split (MEASURED, glFinish after each pass), `Monitor-Balanced` @1920x1080:
- **final_pass 63.9 ms of 97.2** (66%)
- in_glow_x 5.0, in_glow_y 4.4, bloom_pass_1 3.4, fxaa 3.4, shift_and_bleed 2.5, halo 2.2 + 2.2
- the remaining 8 passes 0.5-1.6 ms each
- With everything off, final_pass is 26.8 of 45.5 ms. On llvmpipe each pass has a floor of about 0.3-0.5 ms (sync plus Python), so the small passes are over-counted relative to a GPU.

### 4.2 Work per frame (ESTIMATED arithmetic)
- Pre-passes for 256x224 input with 2x: 6 x 512x448 (1.38 MP) + 5 x 256x224 (0.29 MP) + small ones, about **1.7 MP**. With HiresFast: about 0.6 MP.
- Final pass: 2.07 MP @1920x1080, 2.59 MP @2400x1080. crt-pi is one pass over the same 2.07/2.59 MP.
- Overall about 1.8-2x crt-pi's pixel count, with a far heavier final pass (1432 GLSL lines). Its feature branches are on uniforms, so they are dynamically uniform and cheap when disabled.
- Texture fetches per output pixel in the final pass:
  - about 6-10 (in_glow, halo, bloom, reflection, ambi, helper; the bezel body uses textureLod with a mip bias; the background images)
  - versus 2-4 for crt-pi
  - the static count is 17 texture() + 3 textureLod, mostly behind feature branches
- FBO bandwidth: about 22 MB written per frame at 1920x1080 (11 RGBA16F targets + final) plus reads about 2-3x that. At 60 fps that is about 4-6 GB/s.

### 4.3 Plausibility on devices (ESTIMATED, must be measured with the stage-5.3 timer query)
- **Adreno 740 (Snapdragon 8 Gen 2, Odin 3 / Thor class).**
  - crt-pi at 1080p should be well under 1 ms on this GPU. Scaling by the llvmpipe ratios (4-9x) gives an estimated **2-5 ms** for full koko presets: inside the design's 6 ms chain budget.
  - Watch bandwidth (16F targets plus 4-6 GB/s) and bezel memory (section 2.5). koko's README also targets "Haswell+ iGPUs", which have similar or less compute.
- **KONKR-class / weaker Mali (its SoC is not recorded in the repo; read `GL_RENDERER` from the stage-0 log line).**
  - If the GPU is 5-10x weaker than Adreno 740, full presets come to an estimated 10-50 ms: too heavy.
  - The handheld overlay presets (2-3x) and the "light" HiresFast set (3.9x) are the only realistic ones. Also try bloom off (it removes the `bloom_*` work, though the passes still run, see 6.3).
- **Guard:** all measured presets are below the design's auto-revert line (>~10x crt-pi) but inside the warn band. `Tv-NTSC-Megadrive-Genesis` is 8.8x. For koko, base the decision on the **measured GPU time** (`GL_EXT_disjoint_timer_query`), not on the offline llvmpipe tier.

Cheaper parameters, in order of effect:
1. Use the `Presets_HiresGames_Fast` twin (`scale1 = 1`): MEASURED -19% here. It halves pre-pass resolution, and the upstream readme says quality is similar.
2. `DO_BLOOM=0`, `DO_HALO=0`, `DO_IN_GLOW=0` (the biggest pre-pass costs), and `DO_AMBILIGHT=0` (stops the temporal mip sampling).
3. `DO_BEZEL=0`, `DO_BG_IMAGE=0` (saves the big LUT fetches).
4. Compile-time options (each needs a separate conversion):
   - `DISABLE_LAST_FEEDBACK_PASS`: no final-pass feedback, so no 8.3 MB viewport copy per frame. It disables delta render, FPS halver, antighosting and adaptive strobe.
   - `HALVE_BORDER_UPDATE`.
   - `DELTA_RENDER`: renders only changed areas; needs the final feedback.

---

## 5. Bezels and overlays: how koko and Duimon do it, and how it maps onto slot

### 5.1 koko and Duimon (SOURCE + MEASURED renders)
- **Everything is shader-drawn in `final_pass`.** Nothing is a RetroArch overlay. The final pass composes, in this order:
  - content placement (`DO_GLOBAL_SHZO` / `GLOBAL_ZOOM` / `GLOBAL_OFFX/Y`, `ASPECT_X/Y`, `DO_GAME_GEOM_OVERRIDE` / `GAME_GEOM_INT_SCALE` / `GAME_GEOM_ASPECT`)
  - curvature and corners
  - the CRT emulation
  - the **monitor body** (`monitor_body_curved` / `_straight`, picked by `BEZEL_USE_STRAIGHT`, `final_pass.slang:1175-1187`, sampled with textureLod)
  - **bg_under / bg_over** (`DO_BG_IMAGE`, `BG_IMAGE_OVER`, `BG_IMAGE_WRAP_MODE`, `final_pass.slang:1635-1655`)
  - backdrop, ambilight LEDs, vignette and spot
- Monitor body PNG channel layout (`koko-aio-ng.slangp` header):
  - **R** = luminance
  - **G** = highlights
  - **A** (inner frame) = where the game is drawn
  - **B** = where the content's reflection goes
- The body is **tinted in-shader**: `BEZEL_R/G/B/CON` from `res/color/<system>/day.params`, for example SNES R -0.136 G -0.219 B +0.071 gives purple. So one grey PNG serves every system.
- **Duimon CRT systems** (NES, SNES, Genesis, PSX, TG-CD, Neo Geo, N64, Saturn, DC, PS2):
  - `bg_under` = `Graphics/<sys>/<sys>.jpg` (3840x2160, a console-themed wallpaper with **no screen hole**; the monitor covers the middle)
  - the monitor body = Duimon's `_bezel/bezel_*.png`, `dual_bezel_*` (Bezel_003) or `bezel2_*` (Bezel_002), tinted per system
  - placement through `res/base/bezel*.params` (`BEZEL_FRAME_ZOOM` 0.178/0.212, `GLOBAL_ZOOM` 0.839/0.791, `DO_AMBILIGHT=0`)
- **Duimon and koko handhelds** (GB/GBC/GBA/NGPC/WSC/PSP):
  - `bg_under` (koko: also `bg_over`) = a device photo with a **black screen area** (3840x2160 Duimon; koko `overlays/*.jpg`)
  - no monitor body
  - the game is placed into the screen area with `GLOBAL_ZOOM/OFFX/OFFY`, for example Duimon GBA: `res/base/Nintendo_GBA/base.params` ZOOM 0.58, `ASPECT_X/Y` 253/169
- **Aspect (MEASURED renders):**
  - 16:9 (1920x1080): full art
  - 20:9 (2400x1080): the 16:9 background is pillarboxed in **black** at the sides (`BG_IMAGE_WRAP_MODE=1`)
  - 3:2 (1440x960) and 4:3 (1440x1080): the monitor fills most of the panel and the side art is cropped
- RA-specific flip handling: `res/base/_flip*/<driver>_<core>.params` (e.g. `glcore_Beetle PSX HW.params`: `BG_IMAGE_ROTATION=-8`, bezel PNG swaps) exists for RA's HW-rendered cores whose framebuffer is bottom-up. slot normalises Original to top-first (3.2), so the literal no-op file is right. Do not port the flip files.

### 5.2 slot today (SOURCE)
- `crates/slot-gfx/src/bezel.rs` (21 lines) only decides whether the *legacy* 4:3-panel framing applies: `framed()`, `screen_rect()`, `lifted_rect()`. `fbo.rs:518-532` blends that bezel texture over the window in `end_frame_inner`.
- Per-system overlays:
  - `settings::Bezel` (`settings.rs:326-371`: Default (slot.), Watomsk Gb/Pocket/Color/Gba*/Nes*/Snes*/Genesis*/MegaDrive/Psx/Turbografx/PcEngine/NeoGeo, own Ngp*/Ws*)
  - `runtime.rs:5783 game_bezel()` builds a **panel-sized RGBA overlay with a transparent window**, using `slot_ui::fit_overlay::fit_overlay`, `fit_band` or `own_overlay::draw`, and draws it over the canvas
  - `video_mode::bezel_fits` (`video_mode.rs:103`): none in Stretch; the slot. bezel only at Integer
  - Screen Size rows (`video_mode.rs:63-70`): Integer (No Crop) / Integer / Original Ratio / 4:3 / Stretch
  - the GLSL design draws presets into the *picture rect* and composites slot's overlay on top (design 5.1)

### 5.3 Mapping plan
Two modes, chosen automatically from the preset's effective parameters.

**Mode S, "screen only" (koko as a pure CRT shader; slot's bezel system unchanged).**
- Used when `DO_BEZEL=0` and `DO_BG_IMAGE=0` and `DO_AMBILIGHT=0`, or when slot forces those to 0 when the user picks a slot Bezel other than None. Also force `DO_GLOBAL_SHZO=0`, `DO_GAME_GEOM_OVERRIDE=0`, `DO_TILT=0`, `DO_BACKDROP=0`.
- Viewport = the **picture rect**, exactly as in the GLSL design. slot's Fit, Screen Size rows, Watomsk/own overlays, power animation, BFI and `top` all work unchanged. `DO_CURVATURE` may stay, since corners are rounded inside the picture.
- Bind 1x1 transparent textures for `monitor_body_*`, `bg_*` and `backdrop`, so nothing large is loaded.
- This is the "map onto bezel.rs" path for **koko-aio presets**. It is also the cheapest (no bezel or background fetches).

**Mode K, "koko owns the panel" (Duimon presets and any koko preset with bezel, background or ambilight on).**
- Viewport, `OutputSize` and `FinalViewportSize` = the **whole canvas FBO**.
- Picture placement is the shader's. slot uses `Fit::Canvas` with no `fit_window` letterbox, and no Overscale crop or `top` pin.
- Replace and hide the following while a Mode-K preset is active:
  - **Bezel row → None and hidden**, the same way PSP shows only None (`settings.rs:384`). A slot overlay would cover koko's bezel.
  - **Screen Size rows → mapped to koko parameters:**
    - Original Ratio = preset default (ASPECT_X/Y from the preset, or slot's core aspect pushed into `ASPECT_X/Y`; `config.inc:663-664`)
    - Integer = `DO_GAME_GEOM_OVERRIDE=1, GAME_GEOM_INT_SCALE=1`. Only offer it with `DO_BEZEL=0`: integer scaling ignores `GLOBAL_ZOOM` (`config.inc:589`) and misaligns the monitor frame (`BEZEL_FRAME_ZOOM`).
    - Stretch = not offered. Integer (No Crop) and 4:3 = not offered.
    - Message text, like the existing ones: "This shader draws its own bezel."
  - **Curvature / LCD Effect rows:** already hidden for Custom (design 5.4).
  - **Power-on animation and BFI:** apply them in slot's present step to the whole output, or turn them off. The present step must not crop, and it flips Y (3.2).
- Duimon's 16:9 art on 20:9 panels shows black pillarbox bars (MEASURED). Options: accept them, or set `BG_IMAGE_WRAP_MODE` to edge or mirrored-repeat for the side fill (wrap mode 2 or 3; not measured).

**Optional Mode D (later, personal-only): Duimon *handheld* photos as slot overlays.**
- The GB/GBC/GBA/NGPC/WSC/PSP JPGs have a black screen window, which can become `OverlayArt` (`fit_overlay.rs:11-20`): window rect measured once, window alpha = 0, `plain` side strips for wider panels. Then koko runs in Mode S inside slot's picture rect, with Integer scaling available.
- This is **adapted material under CC BY-NC-ND**: generate it on the PC or in the personal-build script and never commit or share it.
- It is not possible for the CRT systems: their JPG is a wallpaper, and the monitor frame only exists as koko's shader-tinted PNG.

---

## 6. Recommended phase-2 deliverable

### 6.1 Converter and loader work (on top of design stages 1-8)
1. Add `tools/fork-dev/shaders/slang2gles.py`, based on `kscripts/slang2gles.py`. It should:
   - write `<pass>.vert.es300.glsl` / `.frag.es300.glsl`
   - write `<pass>.json` with: active UBO and push members (name, offset, type, from SPIRV-Cross reflection), samplers, `#pragma parameter` list, `#pragma format`
   - write the preset JSON closure
   - pin glslang 15.1.0 and SPIRV-Cross (2021.01.15 here; prefer a recent SPIRV-Cross so `--es-default-float-precision-highp`-equivalent options exist, otherwise keep the text fix-up)
   - run on the PC under WSL (`apt install glslang-tools spirv-cross`) or in CI (ubuntu-24.04 has both packages)
   - also emit a "perf" variant with `config-user-optional.txt` = `#define DISABLE_LAST_FEEDBACK_PASS`
2. `ShaderChain` slang mode, as in 3.3:
   - feedback textures (ping-pong only for the passes whose `<alias>Feedback` is sampled, cleared to 0)
   - vec4 size semantics, `FinalViewportSize`, Rotation, `OriginalFPS` / `FrameTimeDelta` / sub-frames
   - alias sampler state taken from the *next* pass
   - `mipmap_input` mipmaps generated right after the producing pass
   - `clamp_to_border` → edge (RetroArch GLES3 parity)
   - require `EXT_color_buffer_(half_)float`, otherwise "needs float render targets"
3. Parser additions from 3.3: wildcards with literal fallback, skip missing `#reference`, path resolution relative to the defining file.
4. Mode S / Mode K selection and the row changes (5.3), plus lazy LUTs: load only the monitor body the preset uses (`BEZEL_USE_STRAIGHT`), and 1x1 textures for unused ones.

### 6.2 koko-aio presets to bundle (10; 6.64 MB with LUTs, MEASURED closure)

| # | Preset | llvmpipe x crt-pi | Use / recommended settings |
|---|---|---|---|
| 1 | `Presets-ng/Monitor-Screen_Hmask-Screen_SlotMask.slangp` | 6.7 | Default CRT, and Duimon's base. Mode S on slot systems (bezel off) |
| 2 | `Presets-ng/Monitor-Balanced.slangp` | 6.8 | Brighter general CRT |
| 3 | `Presets-ng/Monitor-Lottes-ShadowMask.slangp` | 6.5 | Shadow-mask look |
| 4 | `Presets-ng/TV/Tv-NTSC-Generic.slangp` | 7.8 | Composite look (NES/SNES/PSX) |
| 5 | `Presets-ng/TV/Tv-NTSC-Megadrive-Genesis.slangp` | 8.8 | MD dither blending. Heaviest; Adreno 740 class only |
| 6 | `Presets_HiresGames_Fast/Presets-ng/Monitor-Screen_Hmask-Screen_SlotMask.slangp` + light parameter overrides | **3.9** | **"koko light"**: ship as a small `.slangp` that `#reference`s it and sets `DO_BLOOM=0 DO_HALO=0 DO_IN_GLOW=0 DO_AMBILIGHT=0 DO_BEZEL=0 DO_BG_IMAGE=0`. Also the PSX/PS2/DC/N64 pick |
| 7 | `Presets_Handhelds-ng/GameboyAdvance-Overlay.slangp` | 2.8 | GBA, Mode K (device photo) |
| 8 | `Presets_Handhelds-ng/GameboyColor-Overlay.slangp` | 2.1 | GBC, Mode K |
| 9 | `Presets_Handhelds-ng/GameboyPocket-Overlay.slangp` | (not run, same class) | GB. `gbp.jpg` is CC BY-SA 3.0: keep its LICENSE file |
| 10 | `Presets_Handhelds-ng/Generic-Handheld-RGB.slangp` | (not run) | LCD grid without a photo, Mode S for any handheld |

### 6.3 Duimon presets to bundle (18 day presets for slot systems; 21.25 MB, MEASURED closure)
Day presets for the slot systems; [Bezel] versions for the CRT systems:
- `Nintendo_NES-[Bezel]`, `Nintendo_SNES-[Bezel]`, `SEGA_Genesis-[Bezel]`, `SONY_Playstation-[Bezel]`, `NEC_TurboGrafx_CD-[Bezel]`, `NEC_PC_Engine_CD-[Bezel]`, `Neo_Geo_AES-[Bezel]`
- `Nintendo_N64-[Bezel]`, `SEGA_Saturn-[Bezel]`, `SEGA_Dreamcast-[Bezel]`, `SONY_Playstation_2-[Bezel]`, if those systems ever get shaders
- `Nintendo_Game_Boy`, `Nintendo_Game_Boy_DMG`, `Nintendo_Game_Boy_Color`, `Nintendo_GBA`, `Neo_Geo_Pocket_Color`, `Bandai_WonderSwan_Color`, `SONY_PSP`

Options and gotchas:
- **Optional extras:** `-Night` variants and `[Bezel_002]` / `[Bezel_003]`. All variants for these systems total 42.5 MB.
- **Bezel_003:** carries Duimon's broken absolute `#reference "/params/b3scale.params"`, so the loader must skip it (3.3).
- **Settings:** all Mode K. Keep `DO_AMBILIGHT=0` as Duimon ships it.
  - On weaker GPUs add `DO_BLOOM=0 DO_HALO=0 DO_IN_GLOW=0` (MEASURED -19% on SNES).
  - Or re-base onto the HiresFast twin by changing `zzz_global_params/Base_Shader/CRT*.slangp`. That edit is a Duimon file: keep it as a slot-side override `.slangp`, do not edit theirs.
- **GPU memory (private):** pre-scale Duimon backgrounds 3840x2160 → 1920x1080 and bezel bodies 2927x2190 → about 1464x1095 in the personal-build script. ESTIMATED saving: about 25 MB per background and about 25 MB per body when mipmapped.
- Ship the LICENSE and NOTICE files listed in section 1.

**Expected size of the personal-build addition:** about **25 MB raw** (koko 10 + Duimon 18 + 0.6 MB converted GLSL + 0.4 MB slang sources). That is about 4-5 MB less if Duimon JPGs are left as they are and the PNG bodies are downscaled privately. Store JPG/PNG uncompressed in the zip (design 3).

### 6.4 Known gotchas (checklist)
- ES 3.0 is mandatory: no ES2 fallback for koko (MEASURED). Float colour buffers are mandatory.
- Strip `noperspective` and force `highp` (MEASURED necessary for portable compiles).
- No Y flips on input or LUTs; flip only at present (MEASURED).
- About 25 frames of start-up transient, and the koko RESSWITCH effect on core resolution changes: by design.
- `FrameCount` is uint and must advance on upload only. koko alternates interlace and mask phase on even and odd frames (`frame_is_even`), so redrawing without a new frame must not bump it.
- Feedback buffers must persist across "no new frame" refreshes, and must be reallocated *and cleared* on viewport or input size change.
- Viewport = panel in Mode K: rotation of the panel and Android insets change `FinalViewportSize`, so the chain must be rebuilt then.
- Duimon art is 16:9: black bars on 20:9 panels; cropped sides on 3:2 and 4:3.
- Parameters total 277: the SHADER SETTINGS page needs headers (`LABEL*`, min = max) and probably a "show only ★ toggles" filter (the `★ ... enable?` entries).
- All Duimon-derived art (resized, cut or recomposed) is personal-only and never goes in the public repo (CC BY-NC-ND).
- `Rotation` (uint) and the `*_90` / `*_270` bezel variants matter only for vertical arcade games (not a slot system now).

---

## 7. Open items needing the device or the PC
1. The stage-0 `GL_VERSION` / `GL_RENDERER` / `GL_EXTENSIONS` log line on the Odin 3/Thor and the KONKR. Check `EXT_color_buffer_half_float`, `EXT_disjoint_timer_query`, `GL_NV_shader_noperspective_interpolation` (no longer needed after stripping) and `GL_MAX_TEXTURE_SIZE` (the 2931x2190 and 3840x2160 LUTs need at least 4096).
2. Real GPU timings for the 10 + 18 presets with the timer query, to replace the llvmpipe ratios in 4.1.
3. A side-by-side with RetroArch Android (glcore) on one device for colour and gamma parity (same 16F/edge-clamp behaviour expected).

---

## 8. Files produced in this session (cloud workspace, not persisted)
Scripts:
- `tooling/shader-survey/slang/slang2gles.py`: converter (RetroArch-style preprocess, glslang, SPIRV-Cross ES 300, fix-ups)
- `tooling/shader-survey/slang/convert_all.py`: runs it over a pass list at ES 300 and ES 100
- `tooling/shader-survey/slang/compile_check.py`: GLES compile and link check (reuses `tooling/shader-survey/gles.py`)
- `tooling/shader-survey/slang/slang_render.py`: prototype slang-mode ShaderChain renderer and timer (env `DBG`, `DBGF`, `PERPASS`)
- `tooling/shader-survey/slang/resolve.py`, `closure.py`, `crtpi_vp.py`: preset resolver, bundle-size closure, crt-pi timing at 3 resolutions

Outputs:
- `/home/claude/kout/es300/` (34 converted GLSL files + reflection JSON)
- `/home/claude/kout/convert-summary.json`, `/home/claude/kout/compile-es300.json`
- `/home/claude/kout_perf/` (the `DISABLE_LAST_FEEDBACK_PASS` variant)
- `/home/claude/kout/png/*.png` (renders of every preset in 4.1)

Clones: `/home/claude/ext/{koko-aio-slang, Duimon-koko-aio, koko-aio-slang-presets-and-overlays, slang-shaders (sparse bezel/koko-aio), RetroArch (sparse gfx/drivers_shader + video_shader_parse.c), glsl-shaders (sparse crt-pi/zfast)}`. `/home/claude/ext/shaders_slang/bezel/koko-aio` is a symlink so that Duimon's relative paths resolve.

Suggested home in the repo, if Andrew approves: `tooling/shader-survey/slang/` (scripts and JSON only, no koko or Duimon files).
