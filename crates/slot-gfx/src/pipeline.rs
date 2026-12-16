use crate::lcd3x::{LcdEffect, ScreenEffect};
use crate::power::{screen_brightness, screen_rect_in};
use crate::quad::Quad;
use crate::shaders::{GAME_FRAG, RECT_VERT};
use crate::surface::{GfxError, OUT_H, out_w};

pub const SCALE: u32 = 3;
pub const SRC_W: u32 = crate::surface::BASE_W / SCALE;
pub const SRC_H: u32 = OUT_H / SCALE;

pub const WHOLE_TEXTURE: [f32; 4] = [0.0, 0.0, 1.0, 1.0];

/// One game program, specialised for a single screen effect.
struct GameProgram {
    prog: gl::types::GLuint,
    u_rect: gl::types::GLint,
    u_bright: gl::types::GLint,
    u_uv: gl::types::GLint,
    u_colour_correct: gl::types::GLint,
    u_paper_size: gl::types::GLint,
    u_fbo: gl::types::GLint,
    u_pic: gl::types::GLint,
    u_src: gl::types::GLint,
    u_light: gl::types::GLint,
    u_shadow: gl::types::GLint,
    /// The LCD Effect's parameters (lcd_params.rs); -1 without an effect.
    u_pt: [gl::types::GLint; 6],
    u_dm_fg: gl::types::GLint,
    u_dm_bgc: gl::types::GLint,
    u_dm_lum: gl::types::GLint,
    u_curve: gl::types::GLint,
    /// The even-scanline shaders' settings (LcdParams::scan_uniforms).
    u_scan: [gl::types::GLint; 3],
}

impl GameProgram {
    /// The game shader with its effect fixed: the compiler drops every
    /// other effect, so a light effect stays light on a small GPU instead
    /// of paying for the heaviest one's registers.
    fn new(effect: ScreenEffect, lcd: LcdEffect) -> Result<Self, GfxError> {
        let prog = crate::shaders::program(RECT_VERT, &game_frag(effect, lcd))?;
        let at = |name| crate::gl::uniform_location(prog, name);
        unsafe {
            gl::UseProgram(prog);
            gl::Uniform1i(at("u_game"), 0);
            gl::Uniform2f(at("u_src"), SRC_W as f32, SRC_H as f32);
            gl::Uniform2f(at("u_target"), out_w() as f32, OUT_H as f32);
            gl::Uniform1i(at("u_paper"), 1);
            gl::Uniform1i(at("u_dm_bg"), 2);
        }
        Ok(GameProgram {
            prog,
            u_rect: at("u_rect"),
            u_bright: at("u_bright"),
            u_uv: at("u_uv"),
            u_colour_correct: at("u_colour_correct"),
            u_paper_size: at("u_paper_size"),
            u_fbo: at("u_fbo"),
            u_pic: at("u_pic"),
            u_src: at("u_src"),
            u_light: at("u_light"),
            u_shadow: at("u_shadow"),
            u_pt: ["u_pt0", "u_pt1", "u_pt2", "u_pt3", "u_pt4", "u_pt5"].map(at),
            u_dm_fg: at("u_dm_fg"),
            u_dm_bgc: at("u_dm_bgc"),
            u_dm_lum: at("u_dm_lum"),
            u_curve: at("u_curve"),
            u_scan: ["u_scan0", "u_scan1", "u_scan2"].map(at),
        })
    }
}

fn game_frag(effect: ScreenEffect, lcd: LcdEffect) -> String {
    format!("#define LCD_FX {}\n", lcd as u8) + &GAME_FRAG.replace("uniform float u_mode;",
        &format!("const float u_mode = {:.1};", effect.mode()))
}

const EFFECTS: usize = ScreenEffect::Crt2tap as usize + 1;
const LCD_EFFECTS: usize = 3;

fn program_slot(effect: ScreenEffect, lcd: LcdEffect) -> usize {
    effect as usize * LCD_EFFECTS + lcd as usize
}

fn rgb(c: u32) -> [f32; 3] {
    [((c >> 16) & 255) as f32 / 255.0, ((c >> 8) & 255) as f32 / 255.0, (c & 255) as f32 / 255.0]
}

fn luma(c: [f32; 3]) -> f32 {
    0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2]
}

/// How a home console frame (any size) fills the screen. The Game Boy
/// family keeps its 240x160 canvas and the source/picture rects instead.
#[derive(Copy, Clone, PartialEq, Debug)]
pub enum Fit {
    /// The 240x160 canvas drawn over the game area.
    Canvas,
    /// Whole-number multiple of the frame height, at the display aspect.
    Integer(f32),
    /// The full height (or width) at the display aspect.
    Aspect(f32),
    /// RetroArch's integer overscale: the next whole multiple up when the
    /// picture doesn't fit exactly, its edges cut. Hi-res frames (448
    /// lines and up) count lines double.
    Overscale(f32),
    /// The whole screen.
    Stretch,
    /// `Aspect` within the top `frac` of the screen's height (the system's
    /// logo strip takes the rest, 3.0.21): the picture is fitted into
    /// `out.w x out.h * frac`; the caller puts it at the top (`set_top`).
    Inset(f32, f32),
}

/// The texture window that shows a `tex`-sized frame at `fit` on an
/// `out`-sized screen: outside 0..1 is drawn black by the shader.
pub fn fit_window(fit: Fit, tex: (u32, u32), out: (f32, f32)) -> [f32; 4] {
    let (tw, th) = (tex.0.max(1) as f32, tex.1.max(1) as f32);
    let (ow, oh) = out;
    let picture = |aspect: f32| if aspect > 0.0 { aspect } else { tw / th };
    let (pw, ph) = match fit {
        Fit::Canvas | Fit::Stretch => return WHOLE_TEXTURE,
        Fit::Aspect(aspect) => {
            let a = picture(aspect);
            if oh * a <= ow { (oh * a, oh) } else { (ow, ow / a) }
        }
        Fit::Inset(aspect, frac) => {
            let a = picture(aspect);
            let room = oh * frac.clamp(0.05, 1.0);
            if room * a <= ow { (room * a, room) } else { (ow, ow / a) }
        }
        Fit::Overscale(aspect) => {
            let a = picture(aspect);
            let unit = if th >= 400.0 { th / 2.0 } else { th };
            let k = (oh / unit).min(ow / (unit * a));
            // Within a hair of a whole multiple it fits: no cut.
            let k = if (k - k.round()).abs() < 1e-3 { k.round() } else { k.ceil() }.max(1.0);
            (unit * k * a, unit * k)
        }
        Fit::Integer(aspect) => {
            let a = picture(aspect);
            let mut k = (oh / th).floor().max(1.0);
            while k > 1.0 && th * k * a > ow { k -= 1.0; }
            let ph = th * k;
            ((ph * a).min(ow), ph)
        }
    };
    let (w, h) = (ow / pw, oh / ph);
    [(1.0 - w) / 2.0, (1.0 - h) / 2.0, w, h]
}

pub struct GamePass {
    context_lost: bool,
    /// Compiled on first use, one per effect and LCD Effect.
    programs: Vec<Option<GameProgram>>,
    game: gl::types::GLuint,
    // Reuse the Android GLES2-compatible RGBA staging pixels each frame.
    // The old per-frame flat_map().collect() allocated ~150 KiB at 60 Hz.
    #[cfg(target_os = "android")]
    rgba_upload: Vec<u8>,
    colour_correct: bool,
    fbo_scale: [f32; 2],
    pic: [f32; 4],
    paper: gl::types::GLuint,
    paper_size: f32,
    paper_pixels: Option<(u32, Vec<u8>)>,
    effect: ScreenEffect,
    lcd: LcdEffect,
    /// Sunlight Shimmer's light, 0..1 over the picture.
    light: [f32; 2],
    /// The LCD Effect's parameters.
    lcd_params: crate::LcdParams,
    /// Dot Matrix: background, dots, then the lightest and darkest shade
    /// the game draws (0xRRGGBB).
    dot_palette: [u32; 4],
    dot_bg: gl::types::GLuint,
    dot_bg_pixels: Option<(u32, Vec<u8>)>,
    power: f32,
    /// Black Frame Insertion: the picture's light on this refresh (1.0
    /// normally; the boost on a lit refresh, the dark level on a dark one).
    gain: f32,
    src: [f32; 4],
    /// Canvas rect the whole 240x160 game texture maps to.
    area: [f32; 4],
    /// The game texture's current size: 240x160, or a home console frame.
    size: (u32, u32),
    fit: Fit,
    /// A home console picture at the top of the screen, not centred (a
    /// Watomsk logo sits in the band under it).
    top: bool,
    /// CRT curvature (0 flat), for the shaders that bend.
    curve: f32,
    /// koko-aio chain runner (Mode S); idle unless a spec is set.
    pub(crate) koko: crate::koko::KokoRunner,
    /// The framebuffer the canvas is drawn into, and its size in pixels.
    canvas_fbo: gl::types::GLuint,
    canvas_size: (u32, u32),
}

impl GamePass {
    pub(crate) fn abandon_context(&mut self) {
        self.context_lost = true;
        self.koko.abandon();
    }

    pub(crate) fn set_canvas_target(&mut self, fbo: gl::types::GLuint, size: (u32, u32)) {
        self.canvas_fbo = fbo;
        self.canvas_size = size;
    }

    pub(crate) fn recovery_bytes(&self) -> usize {
        self.paper_pixels.as_ref().map_or(0, |p| p.1.len())
            + self.dot_bg_pixels.as_ref().map_or(0, |p| p.1.len())
            + self.koko.cpu_bytes()
    }

    pub(crate) fn restore_settings_into(&self, target: &mut Self) {
        target.colour_correct = self.colour_correct;
        target.fbo_scale = self.fbo_scale;
        target.pic = self.pic;
        target.lcd = self.lcd;
        target.set_effect(self.effect);
        target.light = self.light;
        target.lcd_params = self.lcd_params;
        target.curve = self.curve;
        target.dot_palette = self.dot_palette;
        if let Some((size, rgba)) = &self.dot_bg_pixels {
            target.set_dot_background(*size, rgba);
        }
        target.power = self.power;
        target.src = self.src;
        target.area = self.area;
        target.fit = self.fit;
        target.koko.restore_from(&self.koko);
        if let Some((size, rgba)) = &self.paper_pixels {
            target.set_paper(*size, rgba);
        }
    }

    pub fn new() -> Result<Self, GfxError> {
        // OpenGL ES 2 only guarantees RGBA, not BGRA texture uploads.
        #[cfg(target_os = "android")]
        let format = gl::RGBA;
        #[cfg(not(target_os = "android"))]
        let format = gl::BGRA;
        let effect = ScreenEffect::Lcd3x;
        let mut programs: Vec<Option<GameProgram>> = (0..EFFECTS * LCD_EFFECTS).map(|_| None).collect();
        programs[program_slot(effect, LcdEffect::Off)] = Some(GameProgram::new(effect, LcdEffect::Off)?);
        let game = crate::gl::texture(SRC_W, SRC_H, gl::NEAREST, gl::CLAMP_TO_EDGE, format, None);
        let paper = crate::gl::texture(1, 1, gl::NEAREST, gl::REPEAT, gl::RGBA, Some(&[255; 4]));
        let dot_bg = crate::gl::texture(1, 1, gl::NEAREST, gl::REPEAT, gl::RGBA, Some(&[128, 128, 128, 255]));
        Ok(GamePass {
            context_lost: false,
            programs,
            game,
            #[cfg(target_os = "android")]
            rgba_upload: vec![0; (SRC_W * SRC_H * 4) as usize],
            colour_correct: false,
            fbo_scale: [1.0, 1.0],
            pic: WHOLE_TEXTURE,
            paper,
            paper_size: 1.0,
            paper_pixels: None,
            effect,
            lcd: LcdEffect::Off,
            light: [0.5, 0.5],
            lcd_params: crate::LcdParams::default(),
            dot_palette: [0xD9C425, 0x1D6A6B, 0xFFFFFF, 0x000000],
            dot_bg,
            dot_bg_pixels: None,
            power: 1.0,
            gain: 1.0,
            src: WHOLE_TEXTURE,
            area: default_area(),
            size: (SRC_W, SRC_H),
            fit: Fit::Canvas,
            top: false, curve: 0.0,
            koko: crate::koko::KokoRunner::default(),
            canvas_fbo: 0,
            canvas_size: (out_w(), OUT_H),
        })
    }

    /// The picture's light on this refresh (Black Frame Insertion).
    pub fn set_gain(&mut self, gain: f32) {
        self.gain = if gain.is_finite() { gain.clamp(0.0, 4.0) } else { 1.0 };
    }

    pub fn set_power(&mut self, t: f32) {
        self.power = t.clamp(0.0, 1.0);
    }

    pub fn set_picture(&mut self, rect: [f32; 4]) {
        self.pic = rect;
    }

    pub fn set_fbo_scale(&mut self, x: f32, y: f32) {
        self.fbo_scale = [x, y];
    }

    pub fn set_effect(&mut self, effect: ScreenEffect) {
        if self.build(effect, self.lcd) {
            self.effect = effect;
        }
    }

    /// Pixel Transparency / Sunlight Shimmer over the current shader.
    pub fn set_lcd_effect(&mut self, lcd: LcdEffect) {
        if self.build(self.effect, lcd) {
            self.lcd = lcd;
        }
    }

    fn build(&mut self, effect: ScreenEffect, lcd: LcdEffect) -> bool {
        let slot = &mut self.programs[program_slot(effect, lcd)];
        if slot.is_none() {
            match GameProgram::new(effect, lcd) {
                Ok(program) => *slot = Some(program),
                // Keep the current effect rather than draw nothing.
                Err(_) => return false,
            }
        }
        true
    }

    /// The LCD Effect's parameters (Pixel Transparency, Sunlight Shimmer).
    pub fn set_lcd_params(&mut self, params: crate::LcdParams) {
        self.lcd_params = params;
    }

    /// Sunlight Shimmer's light position, 0..1 over the picture.
    pub fn set_light(&mut self, x: f32, y: f32) {
        self.light = [x, y];
    }

    /// Dot Matrix colours, 0xRRGGBB: background, dots, then the lightest
    /// and darkest shade the game draws (they set how dark a dot is).
    pub fn set_dot_palette(&mut self, colours: [u32; 4]) {
        self.dot_palette = colours;
    }

    pub fn has_dot_background(&self) -> bool {
        self.dot_bg_pixels.is_some()
    }

    pub fn has_paper(&self) -> bool {
        self.paper_pixels.is_some()
    }

    /// Dot Matrix background grain, a square RGBA texture.
    pub fn set_dot_background(&mut self, size: u32, rgba: &[u8]) {
        let tex = crate::gl::texture(size, size, gl::LINEAR, gl::REPEAT, gl::RGBA, Some(rgba));
        unsafe { gl::DeleteTextures(1, &self.dot_bg) };
        self.dot_bg = tex;
        self.dot_bg_pixels = Some((size, rgba.to_vec()));
    }

    pub fn set_colour_correction(&mut self, enabled: bool) {
        self.colour_correct = enabled;
    }

    /// CRT curvature: 0 flat; 1 crt-pi's own barrel. Only CRT-Pi, GDV
    /// Trinitron, Geom Deluxe and Fakelottes bend.
    pub fn set_curvature(&mut self, curve: f32) {
        self.curve = curve.max(0.0);
    }

    pub fn set_paper(&mut self, size: u32, rgba: &[u8]) {
        let tex = crate::gl::texture(size, size, gl::NEAREST, gl::REPEAT, gl::RGBA, Some(rgba));
        unsafe { gl::DeleteTextures(1, &self.paper) };
        self.paper = tex;
        self.paper_size = size as f32;
        self.paper_pixels = Some((size, rgba.to_vec()));
    }

    pub fn set_source_rect(&mut self, rect: [f32; 4]) {
        self.src = rect;
    }

    pub fn set_area(&mut self, area: [f32; 4]) {
        self.area = area;
    }

    pub fn set_fit(&mut self, fit: Fit) {
        self.fit = fit;
    }

    pub fn set_top(&mut self, top: bool) {
        self.top = top;
    }

    /// Reallocate the game texture when a frame arrives at another size
    /// (a home console, SNES hi-res, a Mega Drive mode switch).
    fn resize(&mut self, w: u32, h: u32) {
        if self.size == (w, h) {
            return;
        }
        #[cfg(target_os = "android")]
        let format = gl::RGBA;
        #[cfg(not(target_os = "android"))]
        let format = gl::BGRA;
        let tex = crate::gl::texture(w, h, gl::NEAREST, gl::CLAMP_TO_EDGE, format, None);
        unsafe { gl::DeleteTextures(1, &self.game) };
        self.game = tex;
        self.size = (w, h);
        #[cfg(target_os = "android")]
        self.rgba_upload.resize((w * h * 4) as usize, 0);
    }

    pub fn upload(&mut self, xrgb8888: &[u8]) {
        self.upload_sized(xrgb8888, (SRC_W, SRC_H));
    }

    /// Re-upload the same frame (recovery, paused redraw): no FrameCount bump.
    pub fn upload_redraw(&mut self, xrgb8888: &[u8]) {
        self.upload_sized_redraw(xrgb8888, (SRC_W, SRC_H));
    }

    pub fn upload_sized(&mut self, xrgb8888: &[u8], size: (u32, u32)) {
        self.upload_sized_inner(xrgb8888, size, true);
    }

    pub fn upload_sized_redraw(&mut self, xrgb8888: &[u8], size: (u32, u32)) {
        self.upload_sized_inner(xrgb8888, size, false);
    }

    fn upload_sized_inner(&mut self, xrgb8888: &[u8], (w, h): (u32, u32), new_frame: bool) {
        if w == 0 || h == 0 || xrgb8888.len() < (w * h * 4) as usize {
            return;
        }
        self.resize(w, h);
        #[cfg(target_os = "android")]
        {
            // ES2 requires RGBA; the libretro frame arrives as XRGB8888
            // in little-endian B,G,R,X order. Conversion is still required,
            // but happens in a persistent buffer without heap churn.
            for (src, dst) in xrgb8888
                .chunks_exact(4)
                .zip(self.rgba_upload.chunks_exact_mut(4))
            {
                dst.copy_from_slice(&[src[2], src[1], src[0], 255]);
            }
        }
        #[cfg(target_os = "android")]
        let pixels = self.rgba_upload.as_ptr();
        #[cfg(not(target_os = "android"))]
        let pixels = xrgb8888.as_ptr();
        #[cfg(target_os = "android")]
        let format = gl::RGBA;
        #[cfg(not(target_os = "android"))]
        let format = gl::BGRA;
        unsafe {
            gl::BindTexture(gl::TEXTURE_2D, self.game);
            gl::PixelStorei(gl::UNPACK_ALIGNMENT, 1);
            gl::TexSubImage2D(
                gl::TEXTURE_2D,
                0,
                0,
                0,
                w as i32,
                h as i32,
                format,
                gl::UNSIGNED_BYTE,
                pixels as *const std::ffi::c_void,
            );
        }
        self.koko.on_upload(new_frame);
    }

    pub fn draw(&mut self, quad: &Quad) {
        if self.fit != Fit::Canvas && self.koko.wants_draw() && self.draw_koko(quad) {
            return;
        }
        if self.fit != Fit::Canvas {
            // A home console frame fills the whole canvas through its fit window.
            let canvas = [0.0, 0.0, out_w() as f32, OUT_H as f32];
            let out = (canvas[2] * self.fbo_scale[0], canvas[3] * self.fbo_scale[1]);
            let mut window = fit_window(self.fit, self.size, out);
            if self.top { window[1] = 0.0; }
            self.draw_source(self.game, quad, window, self.size, WHOLE_TEXTURE, canvas);
            return;
        }
        let src = match self.effect {
            ScreenEffect::Grid => whole_scale_source(self.src, self.area, self.fbo_scale),
            _ => self.src,
        };
        self.draw_source(self.game, quad, src, self.size, self.pic, self.area);
    }

    /// koko path (plan 2.3 item 5): run the chain at V = the picture's size
    /// in canvas pixels, then present its output through the builtin Pixel AA
    /// program exactly like a game frame (fit window, `top`, power animation,
    /// BFI gain). False: koko is off or failed, draw the builtin path.
    fn draw_koko(&mut self, quad: &Quad) -> bool {
        let canvas = [0.0, 0.0, out_w() as f32, OUT_H as f32];
        let out = (canvas[2] * self.fbo_scale[0], canvas[3] * self.fbo_scale[1]);
        let mut window = fit_window(self.fit, self.size, out);
        if self.top { window[1] = 0.0; }
        let v = koko_v(out, window);
        let aspect = match self.fit {
            Fit::Aspect(a) | Fit::Integer(a) | Fit::Overscale(a) | Fit::Inset(a, _) if a > 0.0 => a,
            _ => self.size.0 as f32 / self.size.1.max(1) as f32,
        };
        let Some(tex) = self.koko.prepare_and_run(self.game, self.size, v, aspect, self.canvas_fbo, self.canvas_size) else {
            return false;
        };
        if let Some(bv) = self.koko.take_baseline_request() {
            self.crtpi_baseline(quad, bv);
        }
        if !self.build(ScreenEffect::None, LcdEffect::Off) {
            return false;
        }
        let slot = program_slot(ScreenEffect::None, LcdEffect::Off);
        self.draw_source_with(slot, tex, quad, window, v, WHOLE_TEXTURE, canvas);
        true
    }

    /// Time the builtin CRT-Pi drawing the game frame into a V-sized RGBA8
    /// target (plan 2.7 baseline): 8 draws inside one timer query, the
    /// result arrives as a `Baseline` event on a later frame.
    fn crtpi_baseline(&mut self, quad: &Quad, v: (u32, u32)) {
        if !self.build(ScreenEffect::CrtPi, LcdEffect::Off) {
            return;
        }
        let slot = program_slot(ScreenEffect::CrtPi, LcdEffect::Off);
        let canvas = [0.0, 0.0, out_w() as f32, OUT_H as f32];
        unsafe {
            let (mut tex, mut fbo) = (0, 0);
            gl::GenTextures(1, &mut tex);
            gl::BindTexture(gl::TEXTURE_2D, tex);
            gl::TexStorage2D(gl::TEXTURE_2D, 1, gl::RGBA8, v.0 as i32, v.1 as i32);
            gl::GenFramebuffers(1, &mut fbo);
            gl::BindFramebuffer(gl::FRAMEBUFFER, fbo);
            gl::FramebufferTexture2D(gl::FRAMEBUFFER, gl::COLOR_ATTACHMENT0, gl::TEXTURE_2D, tex, 0);
            if gl::CheckFramebufferStatus(gl::FRAMEBUFFER) == gl::FRAMEBUFFER_COMPLETE {
                gl::Viewport(0, 0, v.0 as i32, v.1 as i32);
                if self.koko.begin_baseline() {
                    for _ in 0..8 {
                        self.draw_source_with(slot, self.game, quad, WHOLE_TEXTURE, self.size, WHOLE_TEXTURE, canvas);
                    }
                    self.koko.end_baseline(v);
                }
            }
            gl::BindFramebuffer(gl::FRAMEBUFFER, self.canvas_fbo);
            gl::Viewport(0, 0, self.canvas_size.0 as i32, self.canvas_size.1 as i32);
            gl::DeleteFramebuffers(1, &fbo);
            gl::DeleteTextures(1, &tex);
        }
    }

    pub fn draw_still(&self, tex: gl::types::GLuint, quad: &Quad) {
        self.draw_source(tex, quad, WHOLE_TEXTURE, (SRC_W, SRC_H), self.pic, self.area);
    }

    fn draw_source(&self, tex: gl::types::GLuint, quad: &Quad, src: [f32; 4],
                   size: (u32, u32), pic: [f32; 4], area: [f32; 4]) {
        self.draw_source_with(program_slot(self.effect, self.lcd), tex, quad, src, size, pic, area);
    }

    #[allow(clippy::too_many_arguments)]
    fn draw_source_with(&self, slot: usize, tex: gl::types::GLuint, quad: &Quad, src: [f32; 4],
                        size: (u32, u32), pic: [f32; 4], area: [f32; 4]) {
        let Some(p) = &self.programs[slot] else { return };
        // The present uses Pixel AA's own LCD settings only when it is the effect drawn.
        let lcd = if slot == program_slot(self.effect, self.lcd) { self.lcd } else { LcdEffect::Off };
        let [bg, dots, light, dark] = self.dot_palette.map(rgb);
        let (x, y, w, h) = screen_rect_in(area, self.power);
        unsafe {
            gl::UseProgram(p.prog);
            gl::Uniform2f(p.u_src, size.0 as f32, size.1 as f32);
            gl::Uniform4f(p.u_rect, x, y, w, h);
            gl::Uniform4f(p.u_uv, src[0], src[1], src[2], src[3]);
            gl::Uniform1f(p.u_bright, screen_brightness(self.power) * self.gain);
            gl::Uniform1f(
                p.u_colour_correct,
                if self.colour_correct { 1.0 } else { 0.0 },
            );
            gl::Uniform1f(p.u_paper_size, self.paper_size);
            gl::Uniform2f(p.u_fbo, self.fbo_scale[0], self.fbo_scale[1]);
            gl::Uniform4f(p.u_pic, pic[0], pic[1], pic[2], pic[3]);
            gl::Uniform2f(p.u_light, self.light[0], self.light[1]);
            gl::Uniform1f(p.u_curve, self.curve);
            for (at, v) in p.u_scan.iter().zip(self.lcd_params.scan_uniforms()) {
                gl::Uniform4f(*at, v[0], v[1], v[2], v[3]);
            }
            if lcd != LcdEffect::Off {
                let [x, y] = self.lcd_params.shadow_offset;
                gl::Uniform2f(p.u_shadow, x, y);
                for (at, v) in p.u_pt.iter().zip(self.lcd_params.uniforms()) {
                    gl::Uniform4f(*at, v[0], v[1], v[2], v[3]);
                }
            }
            gl::Uniform3f(p.u_dm_fg, dots[0], dots[1], dots[2]);
            gl::Uniform3f(p.u_dm_bgc, bg[0], bg[1], bg[2]);
            gl::Uniform2f(p.u_dm_lum, luma(light), luma(dark));
            gl::ActiveTexture(gl::TEXTURE2);
            gl::BindTexture(gl::TEXTURE_2D, self.dot_bg);
            gl::ActiveTexture(gl::TEXTURE1);
            gl::BindTexture(gl::TEXTURE_2D, self.paper);
            gl::ActiveTexture(gl::TEXTURE0);
            gl::BindTexture(gl::TEXTURE_2D, tex);
        }
        quad.draw();
    }
}

/// koko's V (plan 2.3 item 5): the picture's size in canvas pixels, the
/// whole texture window mapped onto `out`; at least 1x1.
pub(crate) fn koko_v(out: (f32, f32), window: [f32; 4]) -> (u32, u32) {
    let w = (out.0 / window[2]).round();
    let h = (out.1 / window[3]).round();
    (if w.is_finite() { w.max(1.0) as u32 } else { 1 }, if h.is_finite() { h.max(1.0) as u32 } else { 1 })
}

/// The largest 3:2 rect centred on the canvas: the whole canvas on a 3:2
/// panel, full height on a wider one, full width on a narrower one.
pub fn default_area() -> [f32; 4] {
    let (cw, ch) = (out_w() as f32, OUT_H as f32);
    let s = (cw / SRC_W as f32).min(ch / SRC_H as f32);
    let (w, h) = (SRC_W as f32 * s, SRC_H as f32 * s);
    [(cw - w) / 2.0, (ch - h) / 2.0, w, h]
}

fn whole_scale_source(src: [f32; 4], area: [f32; 4], fbo: [f32; 2]) -> [f32; 4] {
    let (x, w) = whole_scale(src[0], src[2], SRC_W as f32, area[2] * fbo[0]);
    let (y, h) = whole_scale(src[1], src[3], SRC_H as f32, area[3] * fbo[1]);
    [x, y, w, h]
}

fn whole_scale(at: f32, len: f32, texels: f32, out: f32) -> (f32, f32) {
    let shown = len * texels;
    let scale = (out / shown).ceil();
    let trim = scale * shown - out;
    if trim >= 0.1 * shown {
        return (at, len);
    }
    let top = (trim / 2.0).floor();
    (at + top / scale / texels, out / scale / texels)
}

impl Drop for GamePass {
    fn drop(&mut self) {
        if self.context_lost {
            return;
        }
        unsafe {
            gl::DeleteTextures(1, &self.game);
            gl::DeleteTextures(1, &self.paper);
            gl::DeleteTextures(1, &self.dot_bg);
            for program in self.programs.iter().flatten() {
                gl::DeleteProgram(program.prog);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn each_effect_gets_its_own_constant_mode() {
        for effect in [ScreenEffect::None, ScreenEffect::ZfastLcd, ScreenEffect::SharpBilinear,
                       ScreenEffect::DotMatrix, ScreenEffect::XbrLv2, ScreenEffect::DotMatrixColour] {
            let frag = game_frag(effect, LcdEffect::SunlightShimmer);
            assert!(!frag.contains("uniform float u_mode;"));
            assert!(frag.contains(&format!("const float u_mode = {:.1};", effect.mode())));
            assert!(frag.starts_with("#define LCD_FX 2\n"));
        }
        assert_eq!(EFFECTS, 29);
        assert_eq!(program_slot(ScreenEffect::Crt2tap, LcdEffect::SunlightShimmer), EFFECTS * LCD_EFFECTS - 1);
    }

    /// The even-scanline shaders (and every other mode) compile: run with
    /// `--features test-support` (an EGL context; skipped otherwise).
    #[cfg(feature = "test-support")]
    #[test]
    fn every_effect_compiles() {
        let surface = crate::TestEgl::new();
        crate::gl::load(&surface);
        use ScreenEffect::*;
        let all = [None, Lcd3x, Grid, Dot, Simpletex, LcdGridV2, LcdGridV2Gba, ZfastLcd, Lcd1x,
            SimpletexGba, Agb001, Ags001, SharpBilinear, ZfastCrt, CrtPi, CrtGdvMiniUltra,
            CrtGeomDeluxe, Fakelottes, CrtAperture, DotMatrix, CrtEasymode, CrtHyllian, Sabr,
            SuperEagle, XbrLv2, DotMatrixColour, ShimmerlessCrt, Crt1tap, Crt2tap];
        assert_eq!(all.len(), EFFECTS);
        for (i, effect) in all.into_iter().enumerate() {
            assert_eq!(effect as usize, i);
            for lcd in [LcdEffect::Off, LcdEffect::PixelTransparency, LcdEffect::SunlightShimmer] {
                GameProgram::new(effect, lcd).unwrap_or_else(|e| panic!("{effect:?} {lcd:?}: {e:?}"));
            }
        }
    }

    #[test]
    fn original_ratio_pillarboxes_a_4_3_picture_on_3_2() {
        let [x, y, w, h] = fit_window(Fit::Aspect(4.0 / 3.0), (256, 224), (960.0, 640.0));
        assert!((h - 1.0).abs() < 1e-6 && y.abs() < 1e-6);
        // 853.3 of 960 columns show the picture.
        assert!((w - 960.0 / (640.0 * 4.0 / 3.0)).abs() < 1e-5);
        assert!((x + w / 2.0 - 0.5).abs() < 1e-6);
    }

    #[test]
    fn overscale_takes_the_next_whole_multiple_and_cuts_the_edges() {
        // SNES at 8:7 on the Retroid Pocket Classic: x5, 1280x1120.
        let [x, y, w, h] = fit_window(Fit::Overscale(256.0 / 224.0), (256, 224), (1240.0, 1080.0));
        assert!((1080.0 / h - 1120.0).abs() < 1e-2 && (1240.0 / w - 1280.0).abs() < 1e-2);
        assert!(x > 0.0 && y > 0.0, "the window crops the picture");
        // The same picture size for a hi-res interlaced frame.
        let [_, _, w2, h2] = fit_window(Fit::Overscale(256.0 / 224.0), (512, 448), (1240.0, 1080.0));
        assert!((w - w2).abs() < 1e-6 && (h - h2).abs() < 1e-6);
        // NES on a 720x720 square: x3, 768x720.
        let [_, _, w, h] = fit_window(Fit::Overscale(256.0 / 240.0), (256, 240), (720.0, 720.0));
        assert!((720.0 / w - 768.0).abs() < 1e-2 && (720.0 / h - 720.0).abs() < 1e-2);
    }

    #[test]
    fn integer_keeps_whole_line_multiples() {
        // 224 lines on a 640-line panel: twice, 448 lines tall.
        let [_, _, _, h] = fit_window(Fit::Integer(4.0 / 3.0), (256, 224), (960.0, 640.0));
        assert!((640.0 / h - 448.0).abs() < 1e-3);
        // A hi-res interlaced frame keeps the same picture size.
        let [_, _, _, h2] = fit_window(Fit::Integer(4.0 / 3.0), (512, 448), (960.0, 640.0));
        assert!((h - h2).abs() < 1e-6);
    }

    #[test]
    fn an_inset_picture_keeps_its_shape_in_the_room_above_the_strip() {
        // 4:3 on a 1024x768 panel with 6.5% reserved: 718 high, 957 wide.
        let frac = (768.0 - 50.0) / 768.0;
        let [x, y, w, h] = fit_window(Fit::Inset(4.0 / 3.0, frac), (256, 224), (1024.0, 768.0));
        let (pw, ph) = (1024.0 / w, 768.0 / h);
        assert!((ph - 718.0).abs() < 0.01, "{ph}");
        assert!((pw / ph - 4.0 / 3.0).abs() < 1e-4);
        // Centred across; the caller moves it to the top.
        assert!((x - (1.0 - w) / 2.0).abs() < 1e-6 && y < 0.0);
        // frac 1.0 is the plain Aspect fit.
        assert_eq!(fit_window(Fit::Inset(4.0 / 3.0, 1.0), (256, 224), (960.0, 640.0)),
            fit_window(Fit::Aspect(4.0 / 3.0), (256, 224), (960.0, 640.0)));
        // A short wide room is limited by its width instead.
        let [_, _, w2, h2] = fit_window(Fit::Inset(4.0 / 3.0, 0.5), (256, 224), (400.0, 800.0));
        assert!((400.0 / w2 - 400.0).abs() < 0.01 && (800.0 / h2 - 300.0).abs() < 0.01);
    }

    #[test]
    fn stretch_and_canvas_show_the_whole_texture() {
        assert_eq!(fit_window(Fit::Stretch, (320, 224), (960.0, 640.0)), WHOLE_TEXTURE);
        assert_eq!(fit_window(Fit::Canvas, (240, 160), (960.0, 640.0)), WHOLE_TEXTURE);
    }
}
