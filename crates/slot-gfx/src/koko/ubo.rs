//! Uniform values (plan 1.3 semantics) and the one shared std140 UBO image.

use super::manifest::{Member, MemberType, Src};
use gl::types::GLuint;

/// Column-major MVP mapping the 0..1 quad onto clip space (plan 1.8).
pub(crate) const MVP: [f32; 16] = [2.0, 0.0, 0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -1.0, -1.0, 0.0, 1.0];

/// Everything a static uniform can depend on.
pub(crate) struct Ctx<'a> {
    pub sizes: &'a [(u32, u32)],
    pub input: (u32, u32),
    pub v: (u32, u32),
    pub values: &'a [f32],
    pub aspect: f32,
    pub fps: f32,
    pub frame_count: u32,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) enum Val {
    S(f64),
    V4([f32; 4]),
    M4([f32; 16]),
}

fn size4((w, h): (u32, u32)) -> Val {
    let (w, h) = (w.max(1) as f32, h.max(1) as f32);
    Val::V4([w, h, 1.0 / w, 1.0 / h])
}

/// Nominal frame time in microseconds (deterministic; RetroArch passes the measured delta, plan 7.5).
pub(crate) fn frame_time_delta(fps: f32) -> u32 {
    let fps = if fps.is_finite() && fps > 1.0 { fps } else { 60.0 };
    (1e6 / fps as f64).round() as u32
}

pub(crate) fn eval(src: &Src, c: &Ctx, pass: usize) -> Val {
    match src {
        Src::Mvp => Val::M4(MVP),
        Src::SourceSize => size4(if pass == 0 { c.input } else { c.sizes[pass - 1] }),
        Src::OriginalSize => size4(c.input),
        Src::OutputSize => size4(c.sizes[pass]),
        Src::FinalViewportSize => size4(c.v),
        Src::FrameCount => Val::S(c.frame_count as f64),
        Src::FrameDirection => Val::S(1.0),
        Src::Rotation => Val::S(0.0),
        Src::OriginalFps => Val::S(if c.fps.is_finite() && c.fps > 1.0 { c.fps as f64 } else { 60.0 }),
        Src::FrameTimeDelta => Val::S(frame_time_delta(c.fps) as f64),
        Src::CurrentSubFrame | Src::TotalSubFrames => Val::S(1.0),
        Src::OriginalAspect | Src::OriginalAspectRotated => Val::S(c.aspect as f64),
        Src::AliasSize(n) | Src::FeedbackSize(n) => size4(c.sizes[*n]),
        Src::LutSize(_) => size4((1, 1)),
        Src::Param(i) => Val::S(c.values[*i] as f64),
        Src::Constant(v) => match v.len() {
            1 => Val::S(v[0] as f64),
            4 => Val::V4([v[0], v[1], v[2], v[3]]),
            _ => {
                let mut m = [0.0; 16];
                m.iter_mut().zip(v).for_each(|(d, s)| *d = *s);
                Val::M4(m)
            }
        },
    }
}

fn scalar_u32(x: f64) -> u32 {
    if x.is_finite() { x.round().clamp(0.0, u32::MAX as f64) as u32 } else { 0 }
}

fn scalar_i32(x: f64) -> i32 {
    if x.is_finite() { x.round().clamp(i32::MIN as f64, i32::MAX as f64) as i32 } else { 0 }
}

/// std140 bytes of `val` as `ty` (validation guarantees matching shapes).
pub(crate) fn write(dst: &mut [u8], ty: MemberType, val: Val) {
    match (ty, val) {
        (MemberType::Float, Val::S(x)) => dst[..4].copy_from_slice(&(x as f32).to_ne_bytes()),
        (MemberType::Uint, Val::S(x)) => dst[..4].copy_from_slice(&scalar_u32(x).to_ne_bytes()),
        (MemberType::Int, Val::S(x)) => dst[..4].copy_from_slice(&scalar_i32(x).to_ne_bytes()),
        (MemberType::Vec4, Val::V4(v)) => v.iter().enumerate().for_each(|(i, f)| dst[i * 4..i * 4 + 4].copy_from_slice(&f.to_ne_bytes())),
        (MemberType::Mat4, Val::M4(v)) => v.iter().enumerate().for_each(|(i, f)| dst[i * 4..i * 4 + 4].copy_from_slice(&f.to_ne_bytes())),
        _ => {}
    }
}

/// Set a plain (push) uniform of the current program.
pub(crate) unsafe fn set_uniform(loc: i32, ty: MemberType, val: Val) {
    match (ty, val) {
        (MemberType::Float, Val::S(x)) => gl::Uniform1f(loc, x as f32),
        (MemberType::Uint, Val::S(x)) => gl::Uniform1ui(loc, scalar_u32(x)),
        (MemberType::Int, Val::S(x)) => gl::Uniform1i(loc, scalar_i32(x)),
        (MemberType::Vec4, Val::V4(v)) => gl::Uniform4f(loc, v[0], v[1], v[2], v[3]),
        (MemberType::Mat4, Val::M4(v)) => gl::UniformMatrix4fv(loc, 1, gl::FALSE, v.as_ptr()),
        _ => {}
    }
}

/// The CPU image of the UBO and its GL buffer.
pub(crate) struct UboImage {
    pub bytes: Vec<u8>,
    pub buf: GLuint,
    /// FrameCount as a UBO member (koko has none): rewritten every run.
    pub frame_count_at: Option<(usize, MemberType)>,
}

impl UboImage {
    /// `size`: the buffer size (>= the manifest's block size).
    pub fn new(size: u32, members: &[(Member, Src)]) -> Self {
        let mut buf = 0;
        unsafe {
            gl::GenBuffers(1, &mut buf);
            gl::BindBuffer(gl::UNIFORM_BUFFER, buf);
            gl::BufferData(gl::UNIFORM_BUFFER, size as isize, std::ptr::null(), gl::DYNAMIC_DRAW);
            gl::BindBuffer(gl::UNIFORM_BUFFER, 0);
        }
        let frame_count_at = members.iter().find(|m| m.1 == Src::FrameCount)
            .map(|m| (m.0.offset.unwrap_or(0) as usize, m.0.ty));
        UboImage { bytes: vec![0; size as usize], buf, frame_count_at }
    }

    /// Write every member and upload the whole block.
    pub fn fill(&mut self, members: &[(Member, Src)], c: &Ctx) {
        self.bytes.iter_mut().for_each(|b| *b = 0);
        for (m, src) in members {
            let off = m.offset.unwrap_or(0) as usize;
            write(&mut self.bytes[off..], m.ty, eval(src, c, 0));
        }
        unsafe {
            gl::BindBuffer(gl::UNIFORM_BUFFER, self.buf);
            gl::BufferSubData(gl::UNIFORM_BUFFER, 0, self.bytes.len() as isize, self.bytes.as_ptr() as *const _);
            gl::BindBuffer(gl::UNIFORM_BUFFER, 0);
        }
    }

    /// Per-run part: only FrameCount, and only when it lives in the UBO. Buffer bound by the caller.
    pub fn set_frame_count(&mut self, fc: u32) {
        if let Some((off, ty)) = self.frame_count_at {
            write(&mut self.bytes[off..], ty, Val::S(fc as f64));
            unsafe {
                gl::BufferSubData(gl::UNIFORM_BUFFER, off as isize, 4, self.bytes[off..].as_ptr() as *const _);
            }
        }
    }

    pub fn delete(&mut self) {
        if self.buf != 0 {
            unsafe { gl::DeleteBuffers(1, &self.buf) };
            self.buf = 0;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn semantics_follow_the_plan() {
        let sizes = [(256, 224), (512, 448), (960, 640)];
        let values = [0.25, 1.0];
        let c = Ctx { sizes: &sizes, input: (256, 224), v: (960, 640), values: &values, aspect: 8.0 / 7.0, fps: 60.0, frame_count: 7 };
        assert_eq!(eval(&Src::SourceSize, &c, 0), Val::V4([256.0, 224.0, 1.0 / 256.0, 1.0 / 224.0]));
        assert_eq!(eval(&Src::SourceSize, &c, 2), Val::V4([512.0, 448.0, 1.0 / 512.0, 1.0 / 448.0]));
        assert_eq!(eval(&Src::OutputSize, &c, 1), Val::V4([512.0, 448.0, 1.0 / 512.0, 1.0 / 448.0]));
        assert_eq!(eval(&Src::FinalViewportSize, &c, 1), Val::V4([960.0, 640.0, 1.0 / 960.0, 1.0 / 640.0]));
        assert_eq!(eval(&Src::FeedbackSize(0), &c, 2), Val::V4([256.0, 224.0, 1.0 / 256.0, 1.0 / 224.0]));
        assert_eq!(eval(&Src::FrameTimeDelta, &c, 0), Val::S(16667.0));
        assert_eq!(eval(&Src::Param(0), &c, 0), Val::S(0.25));
        assert_eq!(eval(&Src::FrameCount, &c, 0), Val::S(7.0));
        assert_eq!(frame_time_delta(0.0), 16667);
        assert_eq!(frame_time_delta(50.0), 20000);
        let mut b = [0u8; 64];
        write(&mut b, MemberType::Uint, Val::S(16667.0));
        assert_eq!(u32::from_ne_bytes(b[..4].try_into().unwrap()), 16667);
        write(&mut b, MemberType::Mat4, Val::M4(MVP));
        assert_eq!(f32::from_ne_bytes(b[48..52].try_into().unwrap()), -1.0);
        write(&mut b, MemberType::Uint, Val::S(-3.0));
        assert_eq!(u32::from_ne_bytes(b[..4].try_into().unwrap()), 0);
    }
}
