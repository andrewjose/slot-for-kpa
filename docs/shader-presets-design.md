# slot. — libretro GLSL shader presets: design

Status: design for review (Opus, 2026-12-08). Repo state read: `feature/neogeo-geolith` at 5125bba (includes 3.0.11). Shader snapshot: libretro/glsl-shaders a350698 (2026-11-12).
Scope (Andrew, corrected 2026-12-08 15:20): the loader ships in **both** builds; the libretro shader **pack is injected into the personal build only** (like `add_bios.py`), never the public CI APK. Users can also drop presets into a `Shaders` folder. "Update shaders" and slang (phase 2) come later.

**Superseded for implementation by `docs/shader-loader-spec.md` (2026-12-15; includes stacking and koko-aio). Divergences are listed in its section B.2.**

Everything below marked *measured* was run in this session: a Python/ctypes harness on a surfaceless Mesa EGL context (OpenGL ES 3.2, llvmpipe) that compiles every pass exactly as RetroArch's GLSL driver does on GLES, and a prototype multipass renderer that ran all compile-clean presets at 1440x1080 from a 256x224 test frame. Scripts: `/tmp/survey/{gles.py,survey.py,fixups.py,render.py}`, outputs `/tmp/survey/{out.json,final.json,r_all.jsonl,r_retry.jsonl,rel.json,bundle-list.txt,fail-list.txt}`, 480x360 captures of every rendered preset in `/tmp/survey/png/`. **These are in the cloud workspace only; copy them to the PC/repo (suggested `tools/shaders/`) before this session ends.**

---

## 1. What slot-gfx does today

### Context and GL version
- Android: `GLSurfaceView` with `setEGLContextClientVersion(2)` (`android/app/src/main/java/fyi/slot/konkr/SlotPresenter.kt:10`); the manifest requires ES 2.0 (`AndroidManifest.xml:3`). Linux fbdev: client version 2 (`crates/slot-gfx/src/fbdev.rs:202`).
- Adreno and Mali drivers return the highest compatible context (ES 3.2) when 2 is asked for. Mesa does the same: asking for 2.0 here gave "OpenGL ES 3.2" (*measured*). Nothing in slot logs `GL_VERSION` today, so this is an assumption on the devices until the log line in stage 0 is added.
- `crate::gl::load` (`gl.rs:7-16`) detects ES from the version string. All slot shaders are GLSL ES 1.00 on ES (no `#version`; `shaders.rs:3-17` adds only `#define FRAG_COLOR gl_FragColor`) and `#version 330 core` on desktop.
- The test fixture `TestEgl` (`test_egl.rs:39,64`) makes a **desktop GL 3.3** context (`eglBindAPI(0x30a2)`), so the ES path that the devices use has never been tested headlessly. The same Mesa can make a surfaceless **ES 3.2** context with `EGL_NO_CONFIG` (*measured*: config selection fails for ES on surfaceless, the no-config context works).
- Headless run here: `cargo +stable test --offline -p slot-gfx --features test-support --test curvature -- --test-threads=1` passes in 31 s with `CARGO_TARGET_DIR=/tmp/slotgfx-target`. The pinned 1.96 toolchain can't be downloaded in this sandbox; stable 1.97 works.

### Frame path
1. **Upload**: `GamePass::upload_sized` (`pipeline.rs:389`) puts the core frame (XRGB8888, converted to RGBA on Android into a reused buffer) into the game texture. NEAREST, CLAMP_TO_EDGE. It is reallocated when the frame size changes (`resize`, ~`pipeline.rs:370`). The Game Boy family keeps a fixed 240x160 texture and picks the picture with a source rect (`video_mode.rs:351 picture_source`, `:370 source_rect`). Home consoles get a texture of the frame's own size.
2. **Canvas FBO**: `Compositor` (`fbo.rs:62`) owns one RGBA8 FBO the size of the panel's blit rect (`canvas_size`, `fbo.rs:553`; resized in `fit`, `fbo.rs:294`). `begin_frame` (`fbo.rs:393`) binds and clears it and passes the canvas-to-FBO scale to GamePass (`u_fbo`).
3. **Game draw**: `draw_list` (`fbo.rs:201`) runs `GamePass::draw` (`pipeline.rs:431`) for `Draw::Game`, `draw_still` for `Draw::Shot` (save-state thumbnails, fixed 240x160 size). **One draw call, one program**: `GAME_FRAG` (`shaders.rs:48`, ~1170 lines) is an uber-shader. `game_frag` (`pipeline.rs:73`) turns `u_mode` into a constant and prepends `#define LCD_FX n`. Programs are compiled lazily, one per (ScreenEffect × LcdEffect), 29×3 slots (`build`, `pipeline.rs:289`). A compile failure keeps the previous effect (`set_effect`, `pipeline.rs:276`): the "never black" rule already exists for the hand ports.
4. **Fit**: home consoles draw a full-canvas quad and map texture coordinates through `fit_window` (`pipeline.rs:113`). Outside 0..1 is drawn black by the shader. `Fit::{Canvas, Integer, Aspect, Overscale, Stretch}`; Overscale crops the edges. `top` pins the picture to the top (Watomsk logo band).
5. **Power-on / BFI**: `screen_rect_in(area, power)` (`power.rs:29`) shrinks the quad during the 220 ms CRT power animation; `u_bright = screen_brightness(power) * gain` handles power fade and Black Frame Insertion (`draw_source`, `pipeline.rs:452`).
6. **Present**: `end_frame_inner` (`fbo.rs:441`) blits the canvas to the window (blue-light gain, frame split, shake), then blends the bezel PNG over it.
7. **Filtering/effects inside the shader**: every hand port samples the NEAREST game texture and does its own filtering. Existing multi-pass looks (CRT-Geom Deluxe, GDV, crt-Ntap and so on) were folded into single-pass approximations (`licenses/shaders.txt`: "approximations until pixel parity is validated").
8. **Context loss**: `restore_after_context_loss` (`fbo.rs:156`) rebuilds everything from CPU-side copies (`restore_settings_into`, `recovery_bytes`).

### Run-ahead / preemptive frames / pacing
- `runtime.rs:8670-8690`: the frame is uploaded only when the loop stepped at least one core frame (`stepped > 0`). Run-ahead/preemptive frames run inside the session and only the shown frame is uploaded. The draw (`runtime.rs:8703-8740`) runs on **every** display refresh, including refreshes with no new frame (120 Hz panels, catch-up, pause, menus).
- Frame Blending and MD Dither Blending are CPU passes before upload (`runtime.rs:8682-8685`), so a preset sees the blended frame, as RetroArch shaders do after core-side blending.
- Consequence for presets: **FrameCount and history must advance on upload, not on draw.** A redraw without a new frame must not shift `Prev*` or bump `FrameCount`.

### Settings plumbing
- `settings::Shader` (`settings.rs:461`), a Copy serde enum; per-system lists `GBA/GB/GBC/DMG/HOME` (`:489-520`); `effect()` maps to `ScreenEffect` (`:521`); `bends()`/`has_settings()` (`:558-565`). Per-system fields `shader_gba…shader_neogeo` (`:608-618`), `shader_for`/`set_shader_for` (`:1053/:1068`), row keys via `home_shader_key` (`:1084`: 47 NES/FDS, 48 SNES, 49 MD, 70 PSX, 73 TGCD, 103 Neo Geo), `change()` (`:1234`, e.g. `:1271`).
- Loading is lenient: a field that doesn't parse (an unknown shader from a newer build) keeps the base value (`lenient_from_slice`, `settings.rs:443`).
- Per game: `EmulationProfile` (`emulation.rs:9`, **Copy**) has `screen_shader: Option<Shader>`; `change_visual_and_gameplay` (`:173`) routes keys 47..49/70/73/103; files are `filesDir/GameEmulation/<key>.<core>.json` (`:284-288`). `runtime.rs` reads `self.game_emulation` in 24 places, relying on Copy.
- Runtime: `apply_game_look` (`runtime.rs:5397`) sets the effect, paper/dot textures, LCD effect, curvature. The SELECT shortcut cycles shaders and shows a fixed-text `Toast` per shader (`runtime.rs:2612-2640`). The "SHADER SETTINGS" page exists for three shaders (`runtime.rs:822`, `Shader::has_settings`).
- Logging: `debug_log::log(Level, tag, msg)` (`debug_log.rs:82`). HUD toasts are an enum of pre-rendered texts (`slot-ui/src/toast.rs:11`); free-text toasts exist only in Kotlin (`SlotToast.makeText`).
- Storage: Rust sees `filesDir` (`nativeConfigure(filesDir…)`, `MainActivity.kt:1164`). The user's save folder is a SAF `content://` tree (`SaveFolders.kt:16-58`) that Rust can't open; `SlotLog.mirror` (`SlotLog.kt:183`) is the existing pattern for copying files between the SAF tree and filesDir.
- Personal build: `tools/fork-dev/personal-apk/make-personal-apk.sh` downloads the CI APK, `add_bios.py` rewrites the zip with `assets/bios/*`, then zipalign and v2 signing. Kotlin discovers the assets with `assets.list("bios")` (`BiosLibrary.kt:168-200`), called on the game-loader worker at start (`MainActivity.kt:1396`).

---

## 2. RetroArch GLSL subset to support

Correction to the brief: `#pragma stage vertex/fragment` is a **slang** feature. RetroArch's GLSL format is one `.glsl` file compiled twice, with `#define VERTEX` or `#define FRAGMENT`, and `#if defined(VERTEX)` / `#elif defined(FRAGMENT)` inside it. Most files in this repo are slang conversions with `COMPAT_*` macros.

### Source preparation (mirror `gl_glsl_compile_shader`, HAVE_OPENGLES)
1. Find `#version N`. On ES: N < 130 becomes `#version 100`, N ≥ 130 becomes `#version 300 es`. The text from the start to the end of that line is dropped (licence comments above `#version` are dropped from the compiled string only, never from the file on disk). No `#version` means GLSL ES 1.00.
2. Prepend: version line, `#define VERTEX|FRAGMENT`, `#define PARAMETER_UNIFORM`, then `#define <ALIAS>_ALIAS` for every pass alias.
3. **slot fixups** (not in RetroArch, *measured* to fix 31 presets that fail as-is). Fragment stage only, right after the version line: `#extension GL_OES_standard_derivatives : enable` when the shader is ES 1.00, then `precision highp float;`. An explicit precision in the shader still overrides this.
4. **Fallback** (*measured* +2 presets): if compiling fails with a non-constant global initializer, retry without `PARAMETER_UNIFORM`. Parameters then become their `#define` defaults; mark the preset "parameters fixed" in the UI.
5. Attributes: bind `VertexCoord`=0, `TexCoord`=1, `Color`=2, `LUTTexCoord`=3 before linking. `VertexCoord` is a vec4 quad in 0..1, `TexCoord` 0..1 (InputSize == TextureSize, see below), `Color` = 1, `MVPMatrix` = ortho 0..1 → clip.

### Uniforms per pass (RetroArch names)
| Uniform | Value in slot |
|---|---|
| `MVPMatrix` | ortho 0..1 |
| `FrameCount` | presented core frames (optionally `% frame_count_modN`) |
| `FrameDirection` | -1 while rewinding, else 1 |
| `InputSize`, `TextureSize`, `OutputSize` | input picture, input texture (equal: exact-size FBOs), this pass's output |
| `Texture` | the previous pass (Original for pass 0) |
| `OrigTexture`, `OrigInputSize`, `OrigTextureSize`, `OrigTexCoord` | the core frame |
| `PassNTexture`/`…Size`/`…TexCoord` | output of pass N-1 (Pass1 = first shader) |
| `PassPrevNTexture` | output of pass i-N; **PassPrev(i+1) = Original** (*measured*: scalefx pass 4 uses `PassPrev5Texture` = Original, and renders near-black without it) |
| `<alias>Texture/InputSize/TextureSize/TexCoord` | aliased pass outputs |
| `PrevTexture`, `Prev1..Prev6Texture` (+ sizes, TexCoord) | history: the last 7 core frames (all 7 indices are used in the bundle set) |
| `<LUT name>` sampler + `<LUT name>Size` | LUT textures |
| `#pragma parameter NAME "desc" default min max step` | `uniform float NAME` |

- **Set uniforms by their real type** (`glGetActiveUniform`). Some shaders declare `FrameCount` as float. A blind `glUniform1i` then gives `GL_INVALID_OPERATION` (*measured* in 9 presets in the first prototype run; all render once typed).
- `Feedback` uniforms: used by none of the 623 presets (*measured*), so not needed.

### Preset keys (.glslp)
`shaders`, `shaderN`, `filter_linearN`, `wrap_modeN` (clamp_to_border / clamp_to_edge / edge / repeat / mirrored_repeat), `mipmap_inputN`, `aliasN`, `scale_typeN` / `scale_type_xN` / `scale_type_yN` (source / viewport / absolute), `scaleN` / `scale_xN` / `scale_yN`, `float_framebufferN`, `srgb_framebufferN`, `frame_count_modN`, `textures` + `<name>`, `<name>_linear`, `<name>_wrap_mode`, `<name>_mipmap`, `parameters` + `<param> = value` overrides, `#reference "path"` (recursive; relative paths resolve against the file that contains them).

Parsing rules learned:
- Values may be quoted or not, with `#` comments.
- Integers may be written as floats (`shaders = "2.0"` in crt-faker): parse them leniently.
- A missing `scale_type` means source ×1, except on the last pass, where it means the viewport.
- If the last pass has an explicit scale, render it to an FBO and stretch that to the viewport (RetroArch does this with a stock pass; in slot the "present" step below does it anyway).
- The last pass ignores `float_framebuffer`/`srgb_framebuffer` when it renders to the viewport (*measured*: crt-1tap/crt-2tap/crt-Cyclon came out black or gave GL errors until this was done).

### GLES capability notes
- `clamp_to_border` (used by 107 presets, mostly by default): core in ES 3.2, otherwise `GL_EXT/OES_texture_border_clamp`. Fall back to clamp_to_edge and log it.
- `float_framebuffer` (81): RGBA16F with `GL_EXT_color_buffer_half_float`/`_float` (Adreno and Mali have them on ES 3.2). Fall back to RGBA8 and log.
- `srgb_framebuffer` (38): SRGB8_ALPHA8, core ES 3.0.
- `mipmap_input` (20): `glGenerateMipmap` each frame on the input.
- Derivatives/`textureLod` in ES 1.00 shaders need extensions (the fixup handles derivatives; `texture2DLodEXT` needs `GL_EXT_shader_texture_lod`).

---

## 3. Survey of the 623 presets (*measured*)

Pipeline: parse all presets (with `#reference`) → compile each distinct (pass, alias set) on GLES 3.2 RetroArch-style → apply slot fixups to failures → render every compile-clean preset (563) with the prototype multipass renderer at 1440x1080 from a 256x224 frame, 3 frames, timed with `glFinish`.

| Result | Presets |
|---|---|
| Parse and compile on GLES as RetroArch would (as-is) | **527** |
| + slot fixups (default precision, derivatives extension) | +31 → 558 |
| + parameters-as-constants fallback | +2 → 560 |
| + ES 1.00 → 300 es promotion (compat macros) | +3 → 563 (not in v1; marginal) |
| Broken upstream (missing files, `shaders` empty) | 3 (`cel/presets/MMJ_Cel_Shader_3dfx`, `crt/crt-royale-pal-r57shell`, `dithering/simple_dither`) |
| Still failing to compile | 57 (12 of them procedural) |
| Rendered non-black in the prototype | **554** of the 563 compile-clean presets |
| Not rendered (need the constants-fallback/promotion modes the prototype lacks) | 5 (`cel/advcartoon`, `misc/natural-vision`, `denoisers/fast-bilateral-super-xbr-natural-vision`, `ntsc/ntsc-blastem`, `presets/crt-royale-kurozumi`) |
| Rendered black or near-black | 4 (`misc/flicker`: frame-dependent; `misc/grade`, `misc/grade-no-LUT`, `windowed/kaizer`: not investigated) |

Shader versions across all passes: none 1274, 130: 540, 120: 80, 110: 61, 330: 26, 150: 7, 140: 3, 430: 2. Distinct (glsl, aliases) programs: 633. 88 fail on ES 3.x as-is; 207 fail with ES 2 only (`#version 100`).

**Compile blockers (first error per failing program)**: missing precision 29, `fwidth` without the extension in ES 1.00 18 (both fixed by the fixups); implicit int→float 16; `##` token pasting (Mesa rejects it in GLES; **Adreno untested**) 11; non-constant global initializers that use parameters or uniforms (`iGlobalTime`, `delta_u`, `is_rotated`, …) ~25; `texture()` in an ES 1.00 shader 6; array constructors in ES 1.00 4; arrays of arrays 2.
Notable failures: `crt/crt-hyllian` (array constructors) and `xbr/xbr-lv2` (global initializer). slot already has hand ports of both. Also `pal/pal`, `scalefx+rAA`, `sharpen/adaptive-sharpen-multipass`, `mame_hlsl`, `uborder` bezels, 11 of the 15 MMJ cel presets.
A source transform that moves non-constant global initializers into a `slot_init()` called at the top of `main()` would recover most of the initializer group. That is optional stage 8, not v1.

**Features used, all 623 presets** (presets that use the feature at least once):
scale:source 383, param overrides 243, scale:viewport 242, LUT 204, Orig* 188, >4 passes 156, clamp_to_border 107, history (PrevN) 100, float_framebuffer 81, PassPrevN 78, scale:absolute 65, frame_count_mod 48, alias refs 40, srgb_framebuffer 38, >8 passes 36, derivatives 33, textureLod/Grad 24, mipmap_input 20, .jpg LUTs 9, PassN 6, LUT mipmap 5, uint/bitwise 3, texelFetch/textureSize 2, mirrored_repeat 2, Feedback 0.
→ **No runtime feature is a real blocker.** The whole RetroArch GLSL spec is implementable on ES 3.0+. The only real blockers are the compile issues above.

**Cost** (llvmpipe ms per frame at 1440x1080, relative to crt-pi = 10.2 ms = 1.0x; a proxy for ALU and texture load, not an Adreno number). Median preset 2.2x. Examples:
zfast-crt 0.6, crt-potato 0.5-0.9, fakelottes-geom 1.3, crt-sines 1.6, crt-guest-dr-venom-fast 2.6, crt-consumer 3.9, crt-easymode-halation 5.4, crt-lottes-multipass 7.8, crt-guest-dr-venom 9.3, crt-geom 13.2, crt-royale 18.0 (12 passes), crt-royale-ntsc 21-22, **crt-aperture 22.9** (slot ships a hand-port of it as a "light" shader: worth checking against slot's own port), blargg 26, crt-mattias 101, slow-bilateral 51, nnedi3 up to 141.
Scalers: xbrz-freescale-multipass 0.8, scalefx 1.1, omniscale 1.2, hq4x 0.8, mmpx 1.2, sabr 2.1, super-xbr-3p-smoother 4.8, xsoft+scalefx-level2aa 6.5.
Handheld: lcd-grid-v2 3.6, gameboy 4.5, gb-dot-matrix 3.0, sameboy-lcd 0.8, authentic_gbc_fast 1.8, simpletex_lcd+gba-color 1.5, agb001 1.0.

### Proposed bundle (personal build only)
Rule: rendered OK in the prototype, **minus** the directories `procedural` (none compile; some CC BY-NC-SA), `stereoscopic-3d`, `windowed`, `blurs`, `motionblur`, `borders` (decorative, 1.1 MB), `reshade`, `film`, `vhs`, `bezel` (uborder fails), `cel`, `cut`, `gpu`, `nes_raw_palette` (needs a raw-palette core option slot doesn't expose), and `handheld/console-border/` (75 presets, **8.9 MB** of 4x border PNGs that duplicate slot's own bezels).

| Set | Presets | Files | Raw | Deflated |
|---|---|---|---|---|
| Everything that renders | 554 | — | 21.8 MB | 16.0 MB |
| **Proposed trimmed bundle** | **397** | 858 | 13.6 MB | **8.4 MB** |
| Trimmed, no presets >12x crt-pi | 376 | 812 | 11.5 MB | 7.9 MB |
| (.glsl/.glslp text only, trimmed) | | | | 1.75 MB |

The full list is in `/tmp/survey/bundle-list.txt` (397 lines); failures are in `/tmp/survey/fail-list.txt` (69).
LUT PNGs are 6.6 of the 8.4 MB. The biggest are `crt-yo6/KV-M1420B.png` 2.2 MB, `simpletex_lcd/png/4k/textured_paper.png` 1.1 MB and `gameboy/resources/sample-bgs/dmg-bg.png` 1.25 MB. Store PNG/JPG uncompressed in the zip and deflate the text.
Stage coverage of the 397: single-pass stage 119, + multipass stage 192 (311 total), + LUT/history/mipmap 86 (397).
In the bundle: parameters per preset median 5, max 54, 77 with none; passes up to 14 (21 presets have more than 8).

**Recommended picks** (shown first in the list, per system; cost in brackets):
- NES / SNES / MD / TGCD / Neo Geo / PSX CRT: crt-guest-dr-venom-fast (2.6), crt-easymode-halation (5.4), crt-consumer (3.9), crt-lottes-multipass (7.8), crt-guest-dr-venom (9.3), crt-royale (18, Thor/Odin only), gtuv50 (5.3), crt-sines (1.6), fakelottes-geom (1.3), crt-potato-BVM (0.9), zfast_crt_geo (0.8), gizmo-crt-megadrive / -snes (2.7 / 1.5), crt-yo6-KV-M1420B (5.2), metacrt (8.6).
- Composite/NTSC: ntsc-320px-svideo-gauss-scanline (4.6), tvout+ntsc-256px-composite (2.2), fakelottes-ntsc-composite (1.3), crt-guest-dr-venom-ntsc-composite (10.2), ntsc-adaptive (9.3), mdapt (2.7, MD dithering), gdapt (0.9), nes-color-decoder+pixellate (1.5).
- GB / GBC / GBA LCD: gameboy (4.5), gb-dot-matrix-DMG/-pocket (3.0), lcd-grid-v2-gba-color / -gbc-color (4.4 / 5.2), sameboy-lcd (0.8), sameboy-*-response-time (0.7, history), authentic_gbc_fast (1.8), simpletex_lcd+gba-color(-4k) (1.5), agb001 / ags001 (1.0 / 1.5), retro-v2+gba-color (2.1), the six pixel_transparency presets (2.3-4.4).
- Scalers (all systems): scalefx (1.1), scalefx-hybrid (1.8), xbrz-freescale-multipass (0.8), omniscale (1.2), mmpx (1.2), hq4x (0.8), sabr (2.1), super-xbr-3p-smoother (4.8), xsoft+scalefx-level2aa (6.5), 4xScaleHQ (1.2), sharp-bilinear-2x-prescale (0.5), aann (3.4), fsr (4.1, PSX 3D).

### Trimming approach
1. One-off per snapshot, in a dev environment with Mesa (cloud or WSL): `survey.py` + `render.py` produce `bundle-list-<sha>.txt`, `manifest-<sha>.json` (id, title, category, passes, cost tier, parameter count, systems tag, licence class) and reference PNGs. Commit only the list, manifest and the generator scripts (no shader files) under `tools/fork-dev/shaders/`.
2. The injection script copies the closure of the listed presets (presets, `#reference` targets, `.glsl`, LUTs) from the snapshot zip, with the relative layout unchanged so relative paths keep working.

---

## 4. Licences (revised for personal-only bundling)

- **Public CI APK**: contains only slot's own loader code (GPL-3.0, `LICENSE`) and the existing hand ports, already credited in `licenses/shaders.txt`. **No libretro shader files, so no new notice burden.** Its UI must say "no shaders bundled: put presets in Shaders/" rather than show an empty list.
- **Personal APK**: Andrew's private build; nothing is distributed, so the GPL's distribution obligations don't apply. Even so:
  - Never strip or edit files. The `#version` handling only changes the in-memory compile string, so every file keeps its licence header.
  - Add `assets/shaders/NOTICE.txt` (generated): snapshot URL and commit, a licence-class summary and the per-file classes.
  - Licence classes in the snapshot (*measured* over the 686 .glsl): no notice 254, GPL-2.0-or-later 129, MIT 87, public domain 68, GPL-3.0 43, CC (procedural, some NC) 40, GPL with no version 27, BSD-style 19, copyright with no licence text 19. The bundle excludes all CC/NC files (procedural, plus the `borders/resources/*.glsl` that mention commercial terms).
  - The repository has no top-level licence file, which is one more reason to keep the pack out of the public APK.
- Users' own `Shaders/` folder and a future "Update shaders" download (fetched by the user from libretro's GitHub on the device) are not redistribution by slot.
- Compatibility, if public bundling is ever reconsidered: GPL-3 (slot) combines with GPL-2+, MIT, BSD and PD. The "no notice" files and CC-NC files would need per-file review first.

---

## 5. Architecture

### 5.1 New module: `crates/slot-gfx/src/preset/`
- `parse.rs`: `.glslp` → `Preset { passes: Vec<PassDesc>, luts: Vec<LutDesc>, params: Vec<ParamDef>, overrides: BTreeMap<String,f32> }`. Pure Rust, no GL, `#reference` with a depth limit (16) and loop detection, lenient ints. Paths are virtual (`ShaderFs` trait: bundled root, user root) so tests run from strings.
- `source.rs`: RetroArch-style preparation + slot fixups (section 2), the parameters-as-constants fallback, `#pragma parameter` extraction (first definition wins; preset overrides).
- `chain.rs`: `ShaderChain`, the GL object:
  - per pass: program, typed uniform-location table (cached once after link), FBO + texture sized from scale rules, filter/wrap/mipmap;
  - an exact-size **Original** texture; for the GB family the upload crops to the picture (the Android upload loop already touches every pixel, so the crop is free);
  - a history ring of `max_prev_used + 1` textures (from uniform names found at link; 0 if unused);
  - LUT textures decoded from PNG/JPG (`png` and `zune-jpeg` or `image` with only png/jpeg; check what the workspace already depends on);
  - `frame_count`, `direction`, `dirty`.
- `GamePass` gets `look: Look` with `Look::Builtin(ScreenEffect, LcdEffect)` (today's path, untouched) or `Look::Preset(ShaderChain)`. `draw()`: if Preset → `chain.render(viewport)` into the chain's own **output texture** at the picture's full output size, then draw that texture into the canvas through a small **present program** (RECT_VERT + sampling with `u_uv` window, `u_bright`, power rect, `top`, Overscale crop, black outside 0..1).
  - Why a present step instead of rendering the last pass straight into the canvas: `OutputSize` stays stable during the 220 ms power animation (no FBO reallocations each frame), Overscale cropping and `top` keep working, BFI gain and power fade apply unchanged. Cost: one extra 1.5 MP read+write at 1080p (well under 0.3 ms on Adreno).
  - It also allows **skipping the chain on refreshes with no new frame**: `dirty` is set by upload, parameter change, resize or preset change. At 120 Hz half the frames re-present the cached output.
- **Viewport** for `scale_type = viewport` is the picture's output rect in FBO pixels (`fit_window` inverted × `fbo_scale`); for Overscale, the uncropped size. Recompute sizes when it changes (`fit`, video mode, panel). Cap any FBO at `GL_MAX_TEXTURE_SIZE` and at 4096; refuse a preset whose chain would need more than ~256 MB of FBOs.
- `Draw::Shot` (thumbnail stills): run the chain with the still as Original, history = Original, FrameCount 0. If it fails, use the builtin path.
- Context loss: `ShaderChain` keeps its `Preset` (CPU) and LUT bytes; `restore_settings_into` recompiles it. If that fails, fall back to `None` and report.

### 5.2 Errors: never a black screen
- Build a chain **completely before swapping it in** (compile, link, FBO completeness, LUT decode, a first render into its own targets, `glGetError` clean). Only then replace the current look. On any failure keep the previous look (builtin or preset).
- Return `Err(PresetError { preset, pass, stage, log })`. Runtime writes the full driver log to the Debug Log (`debug_log::log(Error, "shader", …)`) and shows a toast. Add one generic HUD toast variant "Shader couldn't load, kept the last one"; the details go to the Debug Log, because HUD toasts are fixed pre-rendered texts.
- Runtime guards:
  - a `GL_OUT_OF_MEMORY` or an incomplete FBO during resize → revert to the previous look;
  - an **all-black watchdog**: on the first 2 frames after a switch, read back a 16x16 mip/sample of the output (a few µs). If all is black while Original isn't → revert, toast and log;
  - the GPU-time guard (5.3).
- A persisted preset that is missing (public build, file deleted) → the system's default builtin shader; one toast at launch, setting kept so it comes back when the file returns.

### 5.3 Performance on Adreno at 1080p
- Picture rect on the Thor (1920x1080, 4:3) is 1440x1080 = 1.56 MP; 2-4 passes at viewport scale is 3-6 MP of fragment work per frame. Budget the chain at ≤ 6 ms GPU on a 60 Hz game (slot's UI and blit share the frame).
- Measure, don't guess: use `GL_EXT_disjoint_timer_query` (Adreno and Mali have it). Time the chain every 30th frame, log a rolling average to the Debug Log at switch + 5 s, and keep a per-(device, preset) cost cache (`filesDir/Shaders/cost.json`). If the average exceeds the budget over 3 s at full speed and frames are being missed → toast "Too heavy for this handheld" and revert. Show the cost class in the list (offline tier from the manifest, replaced by the measured class once known).
- Keep the CPU light: no per-frame `glGetUniformLocation` (cache once), and FBOs reallocate only on size change.
- Compile cost: crt-royale (12 passes) took 2.1 s for its first frame on llvmpipe. On Adreno expect hundreds of ms. Use (a) `glGetProgramBinary`/`glProgramBinary` (ES 3.0 core) cached in `cacheDir/shaders/<sha256(prepared source + GL_RENDERER + GL_VERSION)>.bin`, dropped if it fails to load; (b) `GL_KHR_parallel_shader_compile` when present, so the old look keeps drawing while the new one compiles; (c) "Compiling…" on the toast plate if it takes more than 300 ms.

### 5.4 Settings schema and migration
- `settings::Shader` gains **`Custom`** (serde `"custom"`, appended last so the existing order and indices stay put). It is added to `GBA/GB/GBC/DMG/HOME` as the last entry. `effect()` returns `None` (unused). `bends()`, `has_settings()` and `includes_gba_color()` are false. Curvature and LCD Effect rows hide while Custom is chosen (the preset owns the look).
- New Settings field `shader_presets: BTreeMap<String /*system key: gba, gb, gbc, nes, snes, md, psx, tgcd, neogeo*/, PresetChoice>`, `#[serde(default)]`.
  `PresetChoice { id: String /* "bundled:crt/crt-royale.glslp" | "user:my/foo.glslp" */, params: BTreeMap<String, f32> }`.
- Per game: `EmulationProfile` stays **Copy**. `screen_shader: Some(Shader::Custom)` means "look up the sidecar", which is `GameEmulation/<key>.<core>.shader.json` holding a `PresetChoice` (load/save next to `EmulationProfile::load/save`, `emulation.rs:293/319`). Changing a game's preset or parameters writes only the sidecar.
- Downgrade safety: an older build reading `"custom"` fails that one field, and `lenient_from_slice` keeps its default (already the documented behaviour). It ignores the unknown `shader_presets` map and sidecars. No data loss on downgrade.
- Upgrade: no migration needed (new fields default to empty).

### 5.5 UI
- Shader row (keys 0/21/1-equivalents for the GB family, 47/48/49/70/73/103 for home systems): Left/Right cycles the builtins and then **Custom**. A on Custom opens a **preset picker**:
  1. Recommended for this system (manifest tags)
  2. Folders (bundled categories, then User)
  3. Recent

  Rows show name, pass count and cost class; disabled rows say why ("didn't compile here", "needs ES 3"). Picking applies immediately to the running game (in-game menu) or the system (Settings > Systems).
- A on a Custom row with a preset → **SHADER SETTINGS** page (reuse the page at `runtime.rs:822`): one row per `#pragma parameter` (description, value, L/R by step, hold for fast), "Reset to preset", "Save as preset…" (writes a RetroArch-compatible `.glslp` with `#reference` and the overrides into the user Shaders folder: shareable with RetroArch), "Reload from disk".
- The SELECT shortcut cycle: builtins, then the system's chosen Custom preset (just one, not the whole list). The toast names it: a new `Toast::ShaderCustom` with text "Custom shader" (or a dynamic toast if one is added later).

### 5.6 Folders and how Kotlin hands files to Rust
- Rust reads only plain files under `filesDir`:
  - `filesDir/Shaders/bundled/` (extracted from APK assets; personal build),
  - `filesDir/Shaders/user/` (mirrored from the save folder),
  - `filesDir/Shaders/updated/<sha>/` (later, "Update shaders").
- **Bundled**: at start, on the same `gameLoader` worker as `BiosLibrary.seedBundled` (`MainActivity.kt:1396`), a new `ShaderLibrary.seedBundled(context)`:
  - `assets.list("shaders")`; if absent → public build, nothing to do;
  - read `assets/shaders/MANIFEST.json`; if its `sha256` differs from `filesDir/Shaders/bundled/.manifest-sha` → copy all listed files into `filesDir/Shaders/.bundled.tmp/`, fsync, rename over `bundled/` (atomic swap), write the sha;
  - ~13.6 MB written once per new pack, about 1-2 s on UFS (log the time).

  Extraction beats reading through `AAssetManager` from Rust: no NDK asset bindings, and LUT/`#reference` relative paths keep working as ordinary paths.
- **User folder**: `<save folder>/Shaders/` (SAF). `ShaderLibrary.mirrorUser(context)` walks it with DocumentFile (depth ≤ 6, `.glslp/.glsl/.png/.jpg/.jpeg/.txt` only, ≤ 32 MB in total) into `filesDir/Shaders/user/`, copying only when the size or lastModified changed and removing files that are gone.
  Runs at start, when the save folder changes, when the preset picker opens and from a "Rescan shaders" row.
  Open question (Q4): where this folder lives when the save folder is "with ROMs".
- JNI: `nativeSetShaderRoots(bundled: String?, user: String, updated: String?)` once the copies finish. Rust scans the roots lazily when the picker opens (parse only, no compile) and caches the index (`Shaders/index.json`, keyed by path + mtime).
- Manifest (`assets/shaders/MANIFEST.json`): `{ "source": "libretro/glsl-shaders", "commit": "a350698", "generated": "...", "sha256": "...", "presets": [{ "id": "crt/crt-royale.glslp", "title": "CRT Royale", "category": "crt", "passes": 12, "cost": "heavy", "systems": ["nes", "snes", "md", "psx", "tgcd", "neogeo"], "params": 47, "recommended": ["snes", "md"] }], "files": [...] }`. User presets get the same fields computed at scan time (cost "unknown").

### 5.7 Personal-build injection
- New `tools/fork-dev/personal-apk/add_shaders.py <in.apk> <out.apk> <snapshot.zip|dir> <bundle-list.txt>`, modelled on `add_bios.py`:
  - drop existing `assets/shaders/*` entries;
  - resolve each listed preset's closure (`#reference`, `shaderN`, LUT keys) from the snapshot;
  - write `assets/shaders/<relative path>` (PNG/JPG `ZIP_STORED`, text `ZIP_DEFLATED` level 9), then `MANIFEST.json` (from `manifest-<sha>.json` + sha256 over the files) and `NOTICE.txt`;
  - assert no duplicate names; print counts and size.
- Better as one pass: extend `add_bios.py` into `add_assets.py --bios <dir> --shaders <zip> <list>`, so the 100 MB+ APK is rewritten once, then zipalign/sign as today.
- `make-personal-apk.sh`: new optional 4th argument `<shader snapshot zip>`. Step 3 calls the injector with `tools/fork-dev/shaders/bundle-list-a350698.txt`. The final check adds `unzip -Z -1 "$out" | grep -c assets/shaders/` (expect 858 + 2).
- The snapshot zip already sits at `E:\Projects\slot-for-kpa\libretro-shaders\libretro-glsl-shaders-a350698-2026-11-12.zip` (from RESUME).

---

## 6. Staged plan and tests

Every stage: slot-gfx tests on a **new `TestEgl::new_es()`** (EGL_OPENGL_ES_API, client version 3, `EGL_NO_CONFIG_KHR` context + 960x640 pbuffer or FBO-only), so tests use the device's ES path. Keep the existing desktop fixture for the old tests.
Golden images: the Python reference renderer (`render.py`, same Mesa driver) produces PNGs; Rust output is compared with a per-channel tolerance (≤ 2/255 mean, ≤ 8 max) for a fixed list of about 20 presets. Same driver and inputs → near-identical output, so this tests the Rust loader's *semantics* (uniforms, sizes, bindings), not the driver.

| Stage | Contents | Tests |
|---|---|---|
| 0 | Log `GL_VERSION`, `GL_SHADING_LANGUAGE_VERSION`, `GL_RENDERER`, extensions of interest at start. Ask for client version 3 with a fallback EGLContextFactory (or keep 2 if the log shows 3.2 everywhere). `TestEgl::new_es()`. Commit the survey scripts under `tools/fork-dev/shaders/`. | ES fixture smoke test; existing suite still green. |
| 1 | `preset::parse` + `source` (no GL); single-pass chain; Original crop for the GB family; present step; error path + revert; Debug Log + toast. | Parser unit tests (quotes, comments, `#reference` loops, `"2.0"` ints, missing files); source prep snapshot tests (version mapping, defines, alias defines, fixups); GL: crt-pi / zfast-crt / lcd3x golden; a broken preset keeps the previous look (frame not black); power-animation frames keep OutputSize constant. |
| 2 | Multipass: scale types, FBO allocation, filter/wrap, aliases, Orig, PassN, PassPrevN (with PassPrev(i+1) = Original), float/srgb FBOs, frame_count_mod, typed uniforms, viewport from the fit modes incl. Overscale/top, dirty-skip. | Goldens: scalefx, xbrz-freescale-multipass, ntsc-320px-svideo-gauss-scanline, crt-guest-dr-venom-fast, crt-easymode-halation, crt-1tap (float last pass), dual_filter_4_pass (FrameCount float). Size table test against the prototype's `sizes` for 30 presets. |
| 3 | Parameters: `#pragma parameter`, preset overrides, `parameters=`, the constants fallback. | Override changes output (crt-pi MASK_BRIGHTNESS); a fallback preset compiles and is flagged; unknown param keys ignored. |
| 4 | LUTs (PNG/JPG, linear/wrap/mipmap), history ring advancing on upload only, FrameDirection on rewind, Draw::Shot path, context-loss restore. | Goldens: gameboy (LUT), lcd-grid-v2-gba-color, crt-royale, sameboy-dmg-response-time (history: feed frames A,B; check blend; redraw without upload must not change it); context-recovery test extended. |
| 5 | Settings `Shader::Custom`, `shader_presets`, per-game sidecar, picker UI, SHADER SETTINGS page, SELECT cycle, missing-preset fallback, program binary cache, GPU timer + watchdog. | Settings round trip + old-build lenient load of `"custom"`; sidecar scoping tests like `a_home_consoles_shader_is_saved_for_the_paused_game` (emulation.rs); UI feedback tests for the picker rows; runtime-tests with a fake root. |
| 6 | Kotlin `ShaderLibrary` (seedBundled, mirrorUser), `nativeSetShaderRoots`, `add_shaders.py`/`add_assets.py`, `make-personal-apk.sh` step. | Python unit test of the injector (closure, no dups, stored PNGs, manifest sha); Kotlin unit test of the copy decision; on-device: personal APK lists presets, public APK shows "no shaders bundled". |
| 7 | "Update shaders" (later): download the libretro zip, extract to `Shaders/updated/<sha>/`, scan, mark presets "unverified" until first successful build, keep the previous pack for rollback. | Offline-safe: no network → clear message; a corrupt zip never replaces the current pack. |
| 8 | Optional compat transforms (global-initializer hoisting; token pasting if Adreno rejects it). Phase 2: slang via offline glslang → SPIRV-Cross `--es --version 300`, plus a slang semantic map (`Source`, `OriginalSize` vec4, push-constant UBO flattening). | Rerun the survey and count recovered presets. |

Device playtest checklist per stage (Thor first, then KONKR and RPC): switch presets in game and from Settings, power-on animation, Overscale/Integer/Stretch, BFI on, rewind (FrameDirection), save-state thumbnail, app background/resume (context loss), Debug Log entries for a deliberately broken user preset.

---

## 7. Risks and open questions

Risks:
1. **Driver differences**: Mesa is stricter than Adreno in places (e.g. `##`) and looser in others. A preset that compiles here may fail or misrender on Mali (KONKR, if it is Mali). Mitigation: on-device compile at selection with fallback; an optional "Verify all presets" dev action that compiles everything in the background and writes a report to the Debug Log.
2. **Weak GPUs** (RPC, KONKR): heavy presets will drop frames. Mitigation: cost tier in the list, GPU-time guard, Recommended lists split by device class.
3. **Compile hitches** on first use (hundreds of ms): program binary cache + parallel compile + keep drawing the old look.
4. **Memory**: 14-pass chains at 1080p with float FBOs can reach 100+ MB. Enforce the FBO budget, catch `GL_OUT_OF_MEMORY`.
5. **Copy-ness of EmulationProfile**: the sidecar design avoids touching 24 call sites; if someone later makes it non-Copy anyway, fold the sidecar into the profile.
6. **Settings key space**: the picker and settings pages need new menu keys; check the key tables (RESUME notes that some keys are retired) before taking numbers.
7. The LCD Effect (Pixel Transparency / Sunlight Shimmer) and Curvature don't combine with presets; the bundle's pixel_transparency presets partly cover that.

Open questions for Andrew:
- Q1 Bundle scope: the trimmed 397-preset pack (8.4 MB), the smaller 376 without the very heavy ones (7.9 MB), or everything that renders (554, 16 MB, incl. the 8.9 MB console-border set)?
- Q2 Ask Android for an ES 3 context explicitly (with an ES 2 fallback), or keep version 2 and rely on drivers returning 3.2 (to be confirmed by the new log line)?
- Q3 Per-game presets: a sidecar file per game (proposed, keeps today's code paths) vs folding into the per-game profile.
- Q4 User Shaders folder location: `<save folder>/Shaders/`. When saves are "with ROMs" (no single save folder), use the ROM folder root `Shaders/`, or make it its own folder setting?
- Q5 Should Custom hide Curvature / LCD Effect rows, or keep the LCD Effect drawn over a preset (possible later as an extra final pass)?
- Q6 GPU-time guard: auto-revert with a toast, or only warn?
- Q7 "Recommended" lists: accept the picks above, or does he want his own favourites (e.g. from his RetroArch setups) as the defaults?
- Q8 Compat transforms (stage 8) worth doing for crt-hyllian / xbr-lv2 / pal, given slot already has hand ports of the first two?

---

## Appendix: reproduce the survey
```
# Needs python3 + Pillow + numpy and Mesa EGL/GLESv2 (Ubuntu: libegl1 libgles2 mesa)
python3 -I /tmp/survey/survey.py <glsl-shaders dir> /tmp/survey/out.json      # parse + compile (11 s)
python3 -I /tmp/survey/fixups.py                                              # fixup tiers -> final.json
xargs -a torender.txt -n 15 python3 -I /tmp/survey/render.py <dir> r_all.jsonl png/   # ~10 min on 2 cores
```
`render.py` is a complete reference implementation of section 2 (about 200 lines), and the starting point for the Rust port and its golden images.
