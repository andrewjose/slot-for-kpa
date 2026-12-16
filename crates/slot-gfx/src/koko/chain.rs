//! One built chain: targets, samplers, UBO, quad; the per-frame run (plan 2.5).

use super::error::KokoError;
use super::library::KokoLibrary;
use super::manifest::{self, Checked, TexSrc};
use super::program::ProgramSet;
use super::samplers::SamplerCache;
use super::targets::Target;
use super::timer::{GpuTimer, Mode};
use super::ubo::{Ctx, UboImage};
use gl::types::GLuint;
use std::sync::Arc;

#[derive(Clone, Copy)]
struct RunBind {
    unit: u32,
    src: TexSrc,
    sampler: GLuint,
}

/// Full-screen quad: Position (x, y) and TexCoord both 0..1, MVP maps to clip space.
const QUAD: [f32; 8] = [0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];

pub(crate) struct KokoChain {
    /// The library this chain was built from (the same one as its programs).
    /// Resizes rebuild from this one, never from the runner's current library,
    /// which may already be a newer bundle that failed to build (review F1).
    pub lib: Arc<KokoLibrary>,
    pub targets: Vec<Target>,
    blank: GLuint,
    samplers: SamplerCache,
    pub ubo: UboImage,
    vbo: GLuint,
    /// Per pass, the active bindings only.
    binds: Vec<Vec<RunBind>>,
    /// Highest texture unit used + 1 (units 0..units_used are unbound after a run).
    units_used: u32,
    pub parity: usize,
    pub input: (u32, u32),
    pub v: (u32, u32),
    pub aspect: f32,
    pub fps: f32,
    pub sizes: Vec<(u32, u32)>,
    pub preset: usize,
    pub values: Vec<f32>,
    pub fbo_bytes: usize,
    /// (target, texture index) written by the last run.
    last: Option<(usize, usize)>,
    lost: bool,
}

pub(crate) struct ChainSpec<'a> {
    pub preset: usize,
    pub values: Vec<f32>,
    pub input: (u32, u32),
    pub v: (u32, u32),
    pub aspect: f32,
    pub fps: f32,
    pub max_texture: u32,
    pub progs: &'a ProgramSet,
    /// Target bytes another chain still holds while this one is built
    /// (build-then-swap). Old + new must fit the budget together (review F5).
    pub held_bytes: usize,
}

fn mismatch(what: &str) -> KokoError {
    KokoError::Manifest(format!("internal: {what} do not match the chain's bundle"))
}

impl KokoChain {
    /// Allocate everything. Any error drops the partly built chain, which
    /// deletes every name it made.
    /// The manifest is always the programs' own (`s.progs.lib`).
    pub fn new(s: ChainSpec) -> Result<Self, KokoError> {
        let lib = s.progs.lib.clone();
        let chk: &Checked = &lib.checked;
        let passes = &chk.m.passes;
        if passes.is_empty() || s.progs.passes.len() != passes.len() || chk.binds.len() != passes.len() {
            return Err(mismatch("programs"));
        }
        if s.preset >= chk.m.presets.len() {
            return Err(KokoError::Manifest(format!("preset index {} out of range", s.preset)));
        }
        let sizes = manifest::pass_sizes(&chk.scales(s.preset), s.input, s.v);
        let max = s.max_texture.max(1);
        for &(w, h) in &sizes {
            if w > max || h > max {
                return Err(KokoError::TooBig { w, h, max });
            }
        }
        let bytes = manifest::target_bytes(passes, &sizes);
        manifest::check_budget(bytes)?;
        manifest::check_budget_with(bytes, s.held_bytes)?;
        let ubo_def = chk.m.ubo.as_ref().ok_or_else(|| mismatch("UBO"))?;
        let ubo = UboImage::new(s.progs.ubo_bytes(ubo_def.size), &chk.ubo);
        let mut c = KokoChain {
            lib: lib.clone(), targets: Vec::with_capacity(passes.len()), blank: 0, samplers: SamplerCache::default(),
            ubo, vbo: 0, binds: Vec::with_capacity(passes.len()),
            units_used: 0, parity: 0, input: s.input, v: s.v, aspect: s.aspect, fps: s.fps, sizes,
            preset: s.preset, values: s.values, fbo_bytes: 0, last: None, lost: false,
        };
        for (i, p) in passes.iter().enumerate() {
            let (w, h) = c.sizes[i];
            let levels = if p.mip_levels_output { manifest::full_levels(w, h) } else { 1 };
            let t = Target::new(&p.name, (w, h), p.format == manifest::Format::Rgba16f, levels, p.feedback)?;
            c.fbo_bytes += t.bytes();
            c.targets.push(t);
        }
        unsafe {
            // Mode S: every LUT is one 1x1 (0,0,0,0) texture (plan 0.7).
            gl::GenTextures(1, &mut c.blank);
            gl::BindTexture(gl::TEXTURE_2D, c.blank);
            gl::TexStorage2D(gl::TEXTURE_2D, 1, gl::RGBA8, 1, 1);
            let zero = [0u8; 4];
            gl::PixelStorei(gl::UNPACK_ALIGNMENT, 1);
            gl::TexSubImage2D(gl::TEXTURE_2D, 0, 0, 0, 1, 1, gl::RGBA, gl::UNSIGNED_BYTE, zero.as_ptr() as *const _);
            gl::GenBuffers(1, &mut c.vbo);
            gl::BindBuffer(gl::ARRAY_BUFFER, c.vbo);
            gl::BufferData(gl::ARRAY_BUFFER, std::mem::size_of_val(&QUAD) as isize, QUAD.as_ptr() as *const _, gl::STATIC_DRAW);
        }
        for (i, p) in passes.iter().enumerate() {
            let prog = &s.progs.passes[i];
            if prog.sampler_active.len() != p.samplers.len() || chk.binds[i].len() != p.samplers.len() {
                return Err(mismatch("sampler lists"));
            }
            let mut list = Vec::with_capacity(p.samplers.len());
            for (k, b) in p.samplers.iter().enumerate() {
                if !prog.sampler_active[k] {
                    continue;
                }
                // Mode S LUTs are 1x1 without mips: never a mipmap sampler for them.
                let src = chk.binds[i][k];
                let in_range = match src {
                    TexSrc::Output(j) | TexSrc::Feedback(j) => j < passes.len(),
                    _ => true,
                };
                if !in_range {
                    return Err(mismatch("sampler sources"));
                }
                let mip = b.mipmap && !matches!(src, TexSrc::Lut(_));
                let sampler = c.samplers.get(b.filter, b.wrap, mip);
                list.push(RunBind { unit: k as u32, src, sampler });
                c.units_used = c.units_used.max(k as u32 + 1);
            }
            c.binds.push(list);
        }
        super::check()?;
        Ok(c)
    }

    /// The UBO image and every program's static push members for this chain.
    /// `progs` must be the programs the chain was built with.
    pub fn apply_statics(&mut self, progs: &ProgramSet) -> Result<(), KokoError> {
        if !progs.is_from(&self.lib) {
            return Err(mismatch("programs"));
        }
        let lib = self.lib.clone();
        let sizes = std::mem::take(&mut self.sizes);
        let values = std::mem::take(&mut self.values);
        {
            let c = Ctx { sizes: &sizes, input: self.input, v: self.v, values: &values, aspect: self.aspect, fps: self.fps, frame_count: 0 };
            self.ubo.fill(&lib.checked.ubo, &c);
            progs.apply_statics(&c);
        }
        self.sizes = sizes;
        self.values = values;
        Ok(())
    }

    /// Texture written by the last run (the chain output).
    pub fn output(&self) -> Option<GLuint> {
        self.last.map(|(t, k)| self.targets[t].tex[k])
    }

    pub fn output_fbo(&self) -> Option<(GLuint, (u32, u32), bool)> {
        self.last.map(|(t, k)| (self.targets[t].fbo[k], self.targets[t].size, self.targets[t].half))
    }

    /// One chain run (plan 2.5). No allocation, no glGet except IsEnabled(BLEND).
    /// Restores: blend, sampler bindings 0..units_used, active unit 0, attrib 1,
    /// UBO binding, the canvas framebuffer and viewport.
    pub fn run(&mut self, progs: &ProgramSet, game: GLuint, frame_count: u32, canvas: (GLuint, (u32, u32)),
               timer: &mut GpuTimer) -> Result<GLuint, KokoError> {
        // Cheap guard (one pointer compare): programs of another bundle never
        // index this chain's targets/bindings (review F1).
        let n = self.targets.len();
        if n == 0 || !progs.is_from(&self.lib) || progs.passes.len() != n || self.binds.len() != n {
            return Err(mismatch("programs"));
        }
        let debug_checks = cfg!(any(debug_assertions, feature = "test-support"));
        if debug_checks {
            // Errors left by other code must not be blamed on a koko pass.
            super::drain_errors();
        }
        let mode = timer.plan();
        let parity = self.parity;
        let mut failure = None;
        unsafe {
            let blend = gl::IsEnabled(gl::BLEND) == gl::TRUE;
            gl::Disable(gl::BLEND);
            gl::BindBuffer(gl::ARRAY_BUFFER, self.vbo);
            gl::EnableVertexAttribArray(0);
            gl::VertexAttribPointer(0, 2, gl::FLOAT, gl::FALSE, 0, std::ptr::null());
            gl::EnableVertexAttribArray(1);
            gl::VertexAttribPointer(1, 2, gl::FLOAT, gl::FALSE, 0, std::ptr::null());
            gl::BindBufferBase(gl::UNIFORM_BUFFER, 0, self.ubo.buf);
            self.ubo.set_frame_count(frame_count);
            if let Mode::Whole(slot) = mode {
                timer.begin_whole(slot);
            }
            for i in 0..n {
                let t = &self.targets[i];
                let cur = if t.feedback { parity } else { 0 };
                if mode == Mode::PerPass {
                    timer.begin_pass(i);
                }
                gl::BindFramebuffer(gl::FRAMEBUFFER, t.fbo[cur]);
                gl::Viewport(0, 0, t.size.0 as i32, t.size.1 as i32);
                let p = &progs.passes[i];
                gl::UseProgram(p.prog);
                if p.frame_count_loc >= 0 {
                    match p.frame_count_ty {
                        manifest::MemberType::Float => gl::Uniform1f(p.frame_count_loc, frame_count as f32),
                        manifest::MemberType::Int => gl::Uniform1i(p.frame_count_loc, frame_count as i32),
                        _ => gl::Uniform1ui(p.frame_count_loc, frame_count),
                    }
                }
                for b in &self.binds[i] {
                    let tex = match b.src {
                        TexSrc::Source if i == 0 => game,
                        TexSrc::Source => {
                            let s = &self.targets[i - 1];
                            s.tex[if s.feedback { parity } else { 0 }]
                        }
                        TexSrc::Original => game,
                        TexSrc::Output(k) => {
                            let s = &self.targets[k];
                            s.tex[if s.feedback { parity } else { 0 }]
                        }
                        TexSrc::Feedback(k) => self.targets[k].tex[1 - parity],
                        TexSrc::Lut(_) => self.blank,
                    };
                    gl::ActiveTexture(gl::TEXTURE0 + b.unit);
                    gl::BindTexture(gl::TEXTURE_2D, tex);
                    gl::BindSampler(b.unit, b.sampler);
                }
                gl::DrawArrays(gl::TRIANGLE_STRIP, 0, 4);
                if t.levels > 1 {
                    gl::BindTexture(gl::TEXTURE_2D, t.tex[cur]);
                    gl::GenerateMipmap(gl::TEXTURE_2D);
                }
                if mode == Mode::PerPass {
                    timer.end_pass(i);
                }
                if debug_checks && failure.is_none() {
                    let e = gl::GetError();
                    if e != gl::NO_ERROR {
                        failure = Some(e);
                    }
                }
            }
            if let Mode::Whole(slot) = mode {
                timer.end_whole(slot);
            }
            for u in 0..self.units_used {
                gl::BindSampler(u, 0);
            }
            gl::ActiveTexture(gl::TEXTURE0);
            gl::DisableVertexAttribArray(1);
            gl::BindBufferBase(gl::UNIFORM_BUFFER, 0, 0);
            gl::BindFramebuffer(gl::FRAMEBUFFER, canvas.0);
            gl::Viewport(0, 0, canvas.1 .0 as i32, canvas.1 .1 as i32);
            if blend {
                gl::Enable(gl::BLEND);
            }
        }
        let last = n - 1;
        let k = if self.targets[last].feedback { parity } else { 0 };
        self.last = Some((last, k));
        self.parity ^= 1;
        if let Some(e) = failure {
            super::drain_errors();
            return Err(KokoError::GlError(e));
        }
        Ok(self.targets[last].tex[k])
    }

    /// 8x8 RGBA8 picture of a framebuffer through a LINEAR blit (black check).
    pub fn probe(read_fbo: GLuint, size: (u32, u32)) -> Option<[u8; 256]> {
        let mut out = [0u8; 256];
        unsafe {
            let (mut tex, mut fbo) = (0, 0);
            gl::GenTextures(1, &mut tex);
            gl::BindTexture(gl::TEXTURE_2D, tex);
            gl::TexStorage2D(gl::TEXTURE_2D, 1, gl::RGBA8, 8, 8);
            gl::GenFramebuffers(1, &mut fbo);
            gl::BindFramebuffer(gl::FRAMEBUFFER, fbo);
            gl::FramebufferTexture2D(gl::FRAMEBUFFER, gl::COLOR_ATTACHMENT0, gl::TEXTURE_2D, tex, 0);
            let ok = gl::CheckFramebufferStatus(gl::FRAMEBUFFER) == gl::FRAMEBUFFER_COMPLETE;
            if ok {
                gl::BindFramebuffer(gl::READ_FRAMEBUFFER, read_fbo);
                gl::BindFramebuffer(gl::DRAW_FRAMEBUFFER, fbo);
                gl::BlitFramebuffer(0, 0, size.0 as i32, size.1 as i32, 0, 0, 8, 8, gl::COLOR_BUFFER_BIT, gl::LINEAR);
                gl::BindFramebuffer(gl::FRAMEBUFFER, fbo);
                gl::PixelStorei(gl::PACK_ALIGNMENT, 1);
                gl::ReadPixels(0, 0, 8, 8, gl::RGBA, gl::UNSIGNED_BYTE, out.as_mut_ptr() as *mut _);
            }
            gl::BindFramebuffer(gl::FRAMEBUFFER, 0);
            gl::DeleteFramebuffers(1, &fbo);
            gl::DeleteTextures(1, &tex);
            let err = gl::GetError();
            if !ok || err != gl::NO_ERROR {
                super::drain_errors();
                return None;
            }
        }
        Some(out)
    }

    /// Black check (plan 2.6 step 5): refuse an output with every channel
    /// below 2/255 while the game frame is not black (mean > 8/255). A game
    /// frame that cannot be probed (format not renderable) skips the check.
    pub fn black_check(&self, game: GLuint, input: (u32, u32)) -> Result<(), KokoError> {
        let Some((fbo, size, _)) = self.output_fbo() else { return Ok(()) };
        let Some(out) = Self::probe(fbo, size) else { return Ok(()) };
        let lit = out.chunks_exact(4).any(|p| p[0] >= 2 || p[1] >= 2 || p[2] >= 2);
        if lit {
            return Ok(());
        }
        let input_mean = unsafe {
            let mut f = 0;
            gl::GenFramebuffers(1, &mut f);
            gl::BindFramebuffer(gl::FRAMEBUFFER, f);
            gl::FramebufferTexture2D(gl::FRAMEBUFFER, gl::COLOR_ATTACHMENT0, gl::TEXTURE_2D, game, 0);
            let complete = gl::CheckFramebufferStatus(gl::FRAMEBUFFER) == gl::FRAMEBUFFER_COMPLETE;
            let px = if complete { Self::probe(f, input) } else { None };
            gl::BindFramebuffer(gl::FRAMEBUFFER, 0);
            gl::DeleteFramebuffers(1, &f);
            super::drain_errors();
            px.map(|p| {
                let sum: u32 = p.chunks_exact(4).map(|c| c[0] as u32 + c[1] as u32 + c[2] as u32).sum();
                sum as f32 / (64.0 * 3.0)
            })
        };
        match input_mean {
            Some(m) if m > 8.0 => Err(KokoError::BlackOutput),
            _ => Ok(()),
        }
    }

    /// Final output as RGBA8, FBO row 0 (= picture top, Vulkan style) first.
    #[cfg(feature = "test-support")]
    pub fn read_output(&self) -> Option<(u32, u32, Vec<u8>)> {
        let (fbo, (w, h), half) = self.output_fbo()?;
        let n = (w * h * 4) as usize;
        unsafe {
            gl::BindFramebuffer(gl::FRAMEBUFFER, fbo);
            gl::PixelStorei(gl::PACK_ALIGNMENT, 1);
            if half {
                let mut f = vec![0f32; n];
                gl::ReadPixels(0, 0, w as i32, h as i32, gl::RGBA, gl::FLOAT, f.as_mut_ptr() as *mut _);
                return Some((w, h, f.iter().map(|x| (x.clamp(0.0, 1.0) * 255.0).round() as u8).collect()));
            }
            let mut b = vec![0u8; n];
            gl::ReadPixels(0, 0, w as i32, h as i32, gl::RGBA, gl::UNSIGNED_BYTE, b.as_mut_ptr() as *mut _);
            Some((w, h, b))
        }
    }

    pub fn abandon(&mut self) {
        self.lost = true;
        self.samplers.forget();
    }
}

impl Drop for KokoChain {
    fn drop(&mut self) {
        if self.lost {
            return;
        }
        for t in &mut self.targets {
            t.delete();
        }
        self.samplers.delete();
        self.ubo.delete();
        unsafe {
            if self.blank != 0 {
                gl::DeleteTextures(1, &self.blank);
            }
            if self.vbo != 0 {
                gl::DeleteBuffers(1, &self.vbo);
            }
        }
    }
}
