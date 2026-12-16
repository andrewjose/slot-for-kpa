//! Compile and link the chain's programs and check them against the
//! manifest: the UBO offsets GL reports must equal the manifest's (std140),
//! every active uniform must be a known UBO member, push member or bound
//! sampler. Static uniforms are set here; per run only FrameCount changes.

use super::error::KokoError;
use super::library::KokoLibrary;
use super::manifest::{Checked, MemberType, Src};
use super::ubo::{self, Ctx};
use gl::types::{GLint, GLuint};
use std::ffi::CString;
use std::sync::Arc;
use std::time::Instant;

const SAMPLER_2D: u32 = 0x8B5E;

pub(crate) struct PushSlot {
    pub loc: GLint,
    pub ty: MemberType,
    pub src: Src,
}

pub(crate) struct PassProgram {
    pub prog: GLuint,
    /// FrameCount push member (-1 when unused) and its type.
    pub frame_count_loc: GLint,
    pub frame_count_ty: MemberType,
    /// Static push members (set at build/resize/param change).
    pub push: Vec<PushSlot>,
    /// Per manifest sampler: active in this program (unit = manifest index).
    pub sampler_active: Vec<bool>,
    pub compile_ms: f32,
    /// GL_UNIFORM_BLOCK_DATA_SIZE of the UBO (0 when the program does not use it).
    pub ubo_bytes: u32,
}

pub(crate) struct ProgramSet {
    pub set: String,
    /// The library the programs were built from. A chain is only ever built
    /// from (and run with) programs of its own library (review F1).
    pub lib: Arc<KokoLibrary>,
    pub passes: Vec<PassProgram>,
    pub compile_ms: u32,
    lost: bool,
}

fn info_log(id: GLuint, program: bool) -> String {
    unsafe {
        let mut len = 0;
        if program {
            gl::GetProgramiv(id, gl::INFO_LOG_LENGTH, &mut len);
        } else {
            gl::GetShaderiv(id, gl::INFO_LOG_LENGTH, &mut len);
        }
        let mut buf = vec![0u8; len.max(1) as usize];
        let mut got = 0;
        if program {
            gl::GetProgramInfoLog(id, buf.len() as i32, &mut got, buf.as_mut_ptr() as *mut _);
        } else {
            gl::GetShaderInfoLog(id, buf.len() as i32, &mut got, buf.as_mut_ptr() as *mut _);
        }
        buf.truncate(got.max(0) as usize);
        String::from_utf8_lossy(&buf).trim().replace('\n', " | ")
    }
}

fn compile(kind: u32, src: &str, pass: &str, stage: &'static str) -> Result<GLuint, KokoError> {
    let c = CString::new(src).map_err(|_| KokoError::Compile { pass: pass.into(), stage, log: "NUL byte in source".into() })?;
    unsafe {
        let id = gl::CreateShader(kind);
        if id == 0 {
            return Err(KokoError::Compile { pass: pass.into(), stage, log: "glCreateShader returned 0".into() });
        }
        gl::ShaderSource(id, 1, &c.as_ptr(), std::ptr::null());
        gl::CompileShader(id);
        let mut ok = 0;
        gl::GetShaderiv(id, gl::COMPILE_STATUS, &mut ok);
        if ok == 0 {
            let log = info_log(id, false);
            gl::DeleteShader(id);
            return Err(KokoError::Compile { pass: pass.into(), stage, log });
        }
        Ok(id)
    }
}

fn layout(pass: &str, member: &str, msg: String) -> KokoError {
    KokoError::Layout { pass: pass.into(), member: member.into(), msg }
}

impl ProgramSet {
    pub fn build(lib: &Arc<KokoLibrary>, set: &str) -> Result<Self, KokoError> {
        let chk = &lib.checked;
        let started = Instant::now();
        let mut ps = ProgramSet { set: set.to_string(), lib: lib.clone(), passes: Vec::with_capacity(chk.m.passes.len()), compile_ms: 0, lost: false };
        for (i, pass) in chk.m.passes.iter().enumerate() {
            let (vs_src, fs_src) = lib.glsl.get(&(set.to_string(), i))
                .ok_or_else(|| KokoError::Manifest(format!("no GLSL for set {set} pass {i}")))?;
            let t = Instant::now();
            let prog = link(vs_src, fs_src, &pass.name)?;
            // Owned from here: a later error drops `ps`, which deletes it.
            ps.passes.push(PassProgram { prog, frame_count_loc: -1, frame_count_ty: MemberType::Uint, push: Vec::new(),
                                         sampler_active: vec![false; pass.samplers.len()], compile_ms: 0.0, ubo_bytes: 0 });
            let pp = ps.passes.last_mut().unwrap();
            introspect(chk, i, pp)?;
            pp.compile_ms = t.elapsed().as_secs_f32() * 1000.0;
        }
        ps.compile_ms = started.elapsed().as_millis().min(u32::MAX as u128) as u32;
        Ok(ps)
    }

    /// True when these programs came from `lib` (same loaded bundle).
    pub fn is_from(&self, lib: &Arc<KokoLibrary>) -> bool {
        Arc::ptr_eq(&self.lib, lib)
    }

    /// Program state that depends on sizes, params, aspect: every static push member.
    pub fn apply_statics(&self, c: &Ctx) {
        for (i, p) in self.passes.iter().enumerate() {
            unsafe {
                gl::UseProgram(p.prog);
                for s in &p.push {
                    ubo::set_uniform(s.loc, s.ty, ubo::eval(&s.src, c, i));
                }
            }
        }
    }

    /// UBO buffer size: the manifest's, or GL's padded size when larger.
    pub fn ubo_bytes(&self, manifest: u32) -> u32 {
        self.passes.iter().map(|p| p.ubo_bytes).fold(manifest, u32::max)
    }

    #[cfg(feature = "test-support")]
    pub fn ids(&self) -> Vec<u32> {
        self.passes.iter().map(|p| p.prog).collect()
    }

    pub fn abandon(&mut self) {
        self.lost = true;
    }
}

impl Drop for ProgramSet {
    fn drop(&mut self) {
        if self.lost {
            return;
        }
        for p in &self.passes {
            unsafe { gl::DeleteProgram(p.prog) };
        }
    }
}

fn link(vs_src: &str, fs_src: &str, pass: &str) -> Result<GLuint, KokoError> {
    let vs = compile(gl::VERTEX_SHADER, vs_src, pass, "vertex")?;
    let fs = match compile(gl::FRAGMENT_SHADER, fs_src, pass, "fragment") {
        Ok(fs) => fs,
        Err(e) => {
            unsafe { gl::DeleteShader(vs) };
            return Err(e);
        }
    };
    unsafe {
        let p = gl::CreateProgram();
        gl::AttachShader(p, vs);
        gl::AttachShader(p, fs);
        // Harmless with the explicit layout(location) of the converted stages.
        gl::BindAttribLocation(p, 0, c"Position".as_ptr());
        gl::BindAttribLocation(p, 1, c"TexCoord".as_ptr());
        gl::LinkProgram(p);
        gl::DetachShader(p, vs);
        gl::DetachShader(p, fs);
        gl::DeleteShader(vs);
        gl::DeleteShader(fs);
        let mut ok = 0;
        gl::GetProgramiv(p, gl::LINK_STATUS, &mut ok);
        if ok == 0 {
            let log = info_log(p, true);
            gl::DeleteProgram(p);
            return Err(KokoError::Link { pass: pass.into(), log });
        }
        Ok(p)
    }
}

/// Check the program's active uniforms against the manifest and record
/// locations and sampler units (plan 2.6 step 2).
fn introspect(chk: &Checked, i: usize, pp: &mut PassProgram) -> Result<(), KokoError> {
    let pass = &chk.m.passes[i];
    let pname = pass.name.as_str();
    let ubo = chk.m.ubo.as_ref().expect("validated");
    let prefix = chk.m.push.as_ref().expect("validated").gl_prefix.as_str();
    let prog = pp.prog;
    unsafe {
        gl::UseProgram(prog);
        let block = gl::GetUniformBlockIndex(prog, c"UBO".as_ptr());
        if block != gl::INVALID_INDEX {
            let mut size = 0;
            gl::GetActiveUniformBlockiv(prog, block, gl::UNIFORM_BLOCK_DATA_SIZE, &mut size);
            // GL may report the std140 size padded to a vec4 multiple (Mesa: 1204 -> 1216);
            // the buffer must then be at least that big.
            let padded = (ubo.size + 15) & !15;
            if (size as u32) < ubo.size || size as u32 > padded {
                return Err(layout(pname, "UBO", format!("block size {size}, manifest {}", ubo.size)));
            }
            pp.ubo_bytes = size as u32;
            gl::UniformBlockBinding(prog, block, ubo.binding);
        }
        let mut count = 0;
        gl::GetProgramiv(prog, gl::ACTIVE_UNIFORMS, &mut count);
        let mut max_len = 0;
        gl::GetProgramiv(prog, gl::ACTIVE_UNIFORM_MAX_LENGTH, &mut max_len);
        let mut buf = vec![0u8; (max_len.max(1) as usize) + 1];
        for k in 0..count.max(0) as u32 {
            let (mut len, mut size, mut ty) = (0, 0, 0u32);
            gl::GetActiveUniform(prog, k, buf.len() as i32, &mut len, &mut size, &mut ty, buf.as_mut_ptr() as *mut _);
            let full = String::from_utf8_lossy(&buf[..len.max(0) as usize]).into_owned();
            let name = full.strip_suffix("[0]").unwrap_or(&full).to_string();
            let (mut blk, mut off) = (-1, -1);
            gl::GetActiveUniformsiv(prog, 1, &k, gl::UNIFORM_BLOCK_INDEX, &mut blk);
            gl::GetActiveUniformsiv(prog, 1, &k, gl::UNIFORM_OFFSET, &mut off);
            if blk >= 0 {
                if block == gl::INVALID_INDEX || blk as u32 != block {
                    return Err(KokoError::UnknownUniform { pass: pname.into(), name });
                }
                let member = name.rsplit('.').next().unwrap_or(&name);
                let Some((m, _)) = chk.ubo.iter().find(|(m, _)| m.name == member) else {
                    return Err(KokoError::UnknownUniform { pass: pname.into(), name });
                };
                if m.offset != Some(off as u32) {
                    return Err(layout(pname, member, format!("GL offset {off}, manifest {:?}", m.offset)));
                }
                if m.ty.gl_type() != ty || size != 1 {
                    return Err(layout(pname, member, format!("GL type 0x{ty:x} x{size}, manifest {:?}", m.ty)));
                }
                continue;
            }
            let loc = {
                let c = CString::new(full.as_str()).unwrap_or_default();
                gl::GetUniformLocation(prog, c.as_ptr())
            };
            if let Some(member) = name.strip_prefix(prefix) {
                let Some((m, src)) = chk.push.iter().find(|(m, _)| m.name == member) else {
                    return Err(KokoError::UnknownUniform { pass: pname.into(), name });
                };
                if m.ty.gl_type() != ty || size != 1 {
                    return Err(layout(pname, member, format!("GL type 0x{ty:x} x{size}, manifest {:?}", m.ty)));
                }
                if *src == Src::FrameCount {
                    pp.frame_count_loc = loc;
                    pp.frame_count_ty = m.ty;
                } else {
                    pp.push.push(PushSlot { loc, ty: m.ty, src: src.clone() });
                }
                continue;
            }
            if ty == SAMPLER_2D {
                let Some(unit) = pass.samplers.iter().position(|b| b.name == name) else {
                    return Err(KokoError::UnknownUniform { pass: pname.into(), name });
                };
                gl::Uniform1i(loc, unit as i32);
                pp.sampler_active[unit] = true;
                continue;
            }
            return Err(KokoError::UnknownUniform { pass: pname.into(), name });
        }
    }
    Ok(())
}
