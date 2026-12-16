//! What the context can do for koko (plan 2.6 step 1). Refuse with a clear
//! error instead of a silent fallback: koko stores negative and >1 values in
//! its float targets, so an RGBA8 fallback would draw a wrong picture.

use super::error::KokoError;
use crate::GlInfo;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct KokoCaps {
    pub es: (u32, u32),
    pub float_targets: bool,
    pub units: i32,
    pub max_texture: u32,
    pub timer: bool,
}

/// `(major, minor)` of an `OpenGL ES x.y ...` version string; None for desktop GL.
pub(crate) fn es_version(version: &str) -> Option<(u32, u32)> {
    let rest = version.strip_prefix("OpenGL ES ")?;
    // "OpenGL ES 3.2 Mesa 24.0" / "OpenGL ES-CM 1.1" (no: ES-CM is not ES 2+).
    let num = rest.split_whitespace().next()?;
    let mut it = num.split('.');
    let major = it.next()?.parse().ok()?;
    let minor = it.next().and_then(|m| m.trim_end_matches(|c: char| !c.is_ascii_digit()).parse().ok()).unwrap_or(0);
    Some((major, minor))
}

/// The ES 3 entry points the runner calls. `gl` 0.14 panics on an unloaded
/// function, so every one is checked before the first call.
fn missing_function() -> Option<&'static str> {
    let checks: [(&'static str, bool); 24] = [
        ("glGenSamplers", gl::GenSamplers::is_loaded()),
        ("glBindSampler", gl::BindSampler::is_loaded()),
        ("glSamplerParameteri", gl::SamplerParameteri::is_loaded()),
        ("glDeleteSamplers", gl::DeleteSamplers::is_loaded()),
        ("glBindBufferBase", gl::BindBufferBase::is_loaded()),
        ("glGetUniformBlockIndex", gl::GetUniformBlockIndex::is_loaded()),
        ("glUniformBlockBinding", gl::UniformBlockBinding::is_loaded()),
        ("glGetActiveUniformBlockiv", gl::GetActiveUniformBlockiv::is_loaded()),
        ("glGetActiveUniformsiv", gl::GetActiveUniformsiv::is_loaded()),
        ("glGetActiveUniform", gl::GetActiveUniform::is_loaded()),
        ("glUniform1ui", gl::Uniform1ui::is_loaded()),
        ("glTexStorage2D", gl::TexStorage2D::is_loaded()),
        ("glGenerateMipmap", gl::GenerateMipmap::is_loaded()),
        ("glClearBufferfv", gl::ClearBufferfv::is_loaded()),
        ("glBlitFramebuffer", gl::BlitFramebuffer::is_loaded()),
        ("glBufferSubData", gl::BufferSubData::is_loaded()),
        ("glReadPixels", gl::ReadPixels::is_loaded()),
        ("glVertexAttribPointer", gl::VertexAttribPointer::is_loaded()),
        ("glUniformMatrix4fv", gl::UniformMatrix4fv::is_loaded()),
        ("glUniform4f", gl::Uniform4f::is_loaded()),
        ("glUniform1f", gl::Uniform1f::is_loaded()),
        ("glUniform1i", gl::Uniform1i::is_loaded()),
        ("glCheckFramebufferStatus", gl::CheckFramebufferStatus::is_loaded()),
        ("glGetError", gl::GetError::is_loaded()),
    ];
    checks.iter().find(|c| !c.1).map(|c| c.0)
}

fn timer_functions() -> bool {
    gl::GenQueries::is_loaded()
        && gl::DeleteQueries::is_loaded()
        && gl::BeginQuery::is_loaded()
        && gl::EndQuery::is_loaded()
        && gl::GetQueryObjectuiv::is_loaded()
}

/// Pure decision (unit tested): `units` is GL_MAX_TEXTURE_IMAGE_UNITS.
pub(crate) fn decide(info: &GlInfo, units: i32, need_units: u32, force_float: Option<bool>,
                     force_timer: Option<bool>, functions: Option<&'static str>, timer_fns: bool)
                     -> Result<KokoCaps, KokoError> {
    let es = es_version(&info.version).ok_or(KokoError::NeedsEs3)?;
    if es.0 < 3 {
        return Err(KokoError::NeedsEs3);
    }
    // ES 3.2 made RGBA16F colour-renderable in core; before that it takes one of the extensions.
    let float_targets = force_float.unwrap_or(
        info.has("EXT_color_buffer_half_float") || info.has("EXT_color_buffer_float") || es >= (3, 2),
    );
    if !float_targets {
        return Err(KokoError::NoFloatTargets);
    }
    if units < need_units as i32 {
        return Err(KokoError::TooFewTextureUnits { need: need_units, have: units });
    }
    if let Some(name) = functions {
        return Err(KokoError::MissingGlFunction(name));
    }
    let timer = force_timer.unwrap_or(info.has("EXT_disjoint_timer_query")) && timer_fns;
    Ok(KokoCaps { es, float_targets, units, max_texture: info.max_texture_size.max(1) as u32, timer })
}

impl KokoCaps {
    pub fn query(need_units: u32, force_float: Option<bool>, force_timer: Option<bool>) -> Result<Self, KokoError> {
        let info = crate::gl_info();
        // Desktop GL answers before any ES 3 call is made.
        es_version(&info.version).filter(|v| v.0 >= 3).ok_or(KokoError::NeedsEs3)?;
        let mut units = 0;
        unsafe { gl::GetIntegerv(gl::MAX_TEXTURE_IMAGE_UNITS, &mut units) };
        decide(&info, units, need_units, force_float, force_timer, missing_function(), timer_functions())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn info(version: &str, ext: &[&str]) -> GlInfo {
        GlInfo { version: version.into(), extensions: ext.iter().map(|s| s.to_string()).collect(),
                 max_texture_size: 8192, ..Default::default() }
    }

    #[test]
    fn parses_es_versions() {
        assert_eq!(es_version("OpenGL ES 3.2 Mesa 24.0.5"), Some((3, 2)));
        assert_eq!(es_version("OpenGL ES 3.0 V@0502.0"), Some((3, 0)));
        assert_eq!(es_version("OpenGL ES 2.0 build 1.13"), Some((2, 0)));
        assert_eq!(es_version("4.5 (Core Profile) Mesa 24.0.5"), None);
        assert_eq!(es_version("3.3 (Core Profile) Mesa"), None);
    }

    #[test]
    fn refuses_with_reasons() {
        let d = |i: &GlInfo, units, f| decide(i, units, 14, f, None, None, true);
        assert_eq!(d(&info("4.5 (Core Profile) Mesa", &[]), 32, None), Err(KokoError::NeedsEs3));
        assert_eq!(d(&info("OpenGL ES 2.0", &["GL_EXT_color_buffer_half_float"]), 32, None), Err(KokoError::NeedsEs3));
        assert_eq!(d(&info("OpenGL ES 3.0", &[]), 32, None), Err(KokoError::NoFloatTargets));
        assert!(d(&info("OpenGL ES 3.0", &["GL_EXT_color_buffer_half_float"]), 32, None).is_ok());
        assert!(d(&info("OpenGL ES 3.1", &["GL_EXT_color_buffer_float"]), 32, None).is_ok());
        assert!(d(&info("OpenGL ES 3.2", &[]), 32, None).is_ok());
        assert_eq!(d(&info("OpenGL ES 3.2", &[]), 32, Some(false)), Err(KokoError::NoFloatTargets));
        assert_eq!(d(&info("OpenGL ES 3.2", &[]), 8, None), Err(KokoError::TooFewTextureUnits { need: 14, have: 8 }));
        assert_eq!(decide(&info("OpenGL ES 3.2", &[]), 16, 14, None, None, Some("glTexStorage2D"), true),
                   Err(KokoError::MissingGlFunction("glTexStorage2D")));
        let c = decide(&info("OpenGL ES 3.2", &["GL_EXT_disjoint_timer_query"]), 16, 14, None, None, None, true).unwrap();
        assert!(c.timer);
        let c = decide(&info("OpenGL ES 3.2", &["GL_EXT_disjoint_timer_query"]), 16, 14, None, Some(false), None, true).unwrap();
        assert!(!c.timer);
        let c = decide(&info("OpenGL ES 3.2", &["GL_EXT_disjoint_timer_query"]), 16, 14, None, None, None, false).unwrap();
        assert!(!c.timer);
    }
}
