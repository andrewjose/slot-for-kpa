//! Render targets: immutable RGBA16F/RGBA8 textures with their FBOs, two of
//! each for a feedback pass (ping-pong), a full mip chain when a later pass
//! samples the output with mipmapping.

use super::error::KokoError;
use gl::types::GLuint;

pub(crate) struct Target {
    pub tex: [GLuint; 2],
    pub fbo: [GLuint; 2],
    pub size: (u32, u32),
    pub half: bool,
    pub levels: i32,
    pub feedback: bool,
}

impl Target {
    /// Allocate and clear to 0. On failure every name made here is deleted.
    pub fn new(pass: &str, size: (u32, u32), half: bool, levels: i32, feedback: bool) -> Result<Self, KokoError> {
        let mut t = Target { tex: [0; 2], fbo: [0; 2], size, half, levels, feedback };
        let count = if feedback { 2 } else { 1 };
        let format = if half { gl::RGBA16F } else { gl::RGBA8 };
        for k in 0..count {
            unsafe {
                gl::GenTextures(1, &mut t.tex[k]);
                gl::BindTexture(gl::TEXTURE_2D, t.tex[k]);
                gl::TexStorage2D(gl::TEXTURE_2D, levels, format, size.0 as i32, size.1 as i32);
                // Sampler objects decide filtering; keep the texture itself complete for any level count.
                gl::TexParameteri(gl::TEXTURE_2D, gl::TEXTURE_MAX_LEVEL, levels - 1);
                gl::GenFramebuffers(1, &mut t.fbo[k]);
                gl::BindFramebuffer(gl::FRAMEBUFFER, t.fbo[k]);
                gl::FramebufferTexture2D(gl::FRAMEBUFFER, gl::COLOR_ATTACHMENT0, gl::TEXTURE_2D, t.tex[k], 0);
                let status = gl::CheckFramebufferStatus(gl::FRAMEBUFFER);
                if status != gl::FRAMEBUFFER_COMPLETE {
                    t.delete();
                    return Err(KokoError::Fbo { pass: pass.to_string(), status });
                }
            }
        }
        t.clear();
        Ok(t)
    }

    /// Clear every texture to 0 (feedback starts black after any (re)allocation).
    pub fn clear(&self) {
        let zero = [0.0f32; 4];
        for k in 0..2 {
            if self.fbo[k] == 0 {
                continue;
            }
            unsafe {
                gl::BindFramebuffer(gl::FRAMEBUFFER, self.fbo[k]);
                gl::ClearBufferfv(gl::COLOR, 0, zero.as_ptr());
                if self.levels > 1 {
                    gl::BindTexture(gl::TEXTURE_2D, self.tex[k]);
                    gl::GenerateMipmap(gl::TEXTURE_2D);
                }
            }
        }
    }

    pub fn bytes(&self) -> usize {
        let texel = if self.half { 8 } else { 4 };
        let mut sum = 0;
        for l in 0..self.levels {
            sum += ((self.size.0 >> l).max(1) * (self.size.1 >> l).max(1)) as usize * texel;
        }
        sum * if self.feedback { 2 } else { 1 }
    }

    pub fn delete(&mut self) {
        unsafe {
            for k in 0..2 {
                if self.fbo[k] != 0 {
                    gl::DeleteFramebuffers(1, &self.fbo[k]);
                }
                if self.tex[k] != 0 {
                    gl::DeleteTextures(1, &self.tex[k]);
                }
            }
        }
        self.tex = [0; 2];
        self.fbo = [0; 2];
    }
}
