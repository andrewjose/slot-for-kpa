//! GL implementation facts (version, vendor, extensions, limits) for the Debug Log.
//! The parse and format code is pure so it is tested without a GL context.
use std::ffi::CStr;

/// Extensions the shader-preset loader cares about, in log order.
pub const KEY_EXTENSIONS: [&str; 5] = [
    "EXT_color_buffer_float",
    "EXT_color_buffer_half_float",
    "EXT_disjoint_timer_query",
    "NV_shader_noperspective_interpolation",
    "OES_texture_float_linear",
];

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct GlInfo {
    pub version: String,
    pub renderer: String,
    pub vendor: String,
    pub glsl: String,
    pub extensions: Vec<String>,
    pub max_texture_size: i32,
    pub max_color_attachments: i32,
    pub program_binary_formats: i32,
}

/// Split a space separated `GL_EXTENSIONS` string into names.
pub fn parse_extensions(raw: &str) -> Vec<String> {
    raw.split_whitespace().map(str::to_owned).collect()
}

impl GlInfo {
    /// True when `name` is listed, with or without the `GL_` prefix.
    pub fn has(&self, name: &str) -> bool {
        let bare = name.strip_prefix("GL_").unwrap_or(name);
        self.extensions
            .iter()
            .any(|e| e.strip_prefix("GL_").unwrap_or(e) == bare)
    }

    /// One Debug Log line, prefixed `gl:`.
    pub fn line(&self) -> String {
        let mut line = format!(
            "gl: version=\"{}\" renderer=\"{}\" vendor=\"{}\" glsl=\"{}\" max_texture_size={} max_color_attachments={} program_binary_formats={} extensions={}",
            self.version,
            self.renderer,
            self.vendor,
            self.glsl,
            self.max_texture_size,
            self.max_color_attachments,
            self.program_binary_formats,
            self.extensions.len()
        );
        for name in KEY_EXTENSIONS {
            line.push(' ');
            line.push_str(name);
            line.push('=');
            line.push(if self.has(name) { '1' } else { '0' });
        }
        line
    }
}

unsafe fn string(name: gl::types::GLenum) -> String {
    let ptr = gl::GetString(name);
    if ptr.is_null() {
        return String::new();
    }
    CStr::from_ptr(ptr as *const std::ffi::c_char)
        .to_string_lossy()
        .into_owned()
}

unsafe fn integer(name: gl::types::GLenum) -> i32 {
    let mut value = 0;
    gl::GetIntegerv(name, &mut value);
    value
}

/// Query the current context. `crate::gl::load` must have run first.
pub fn query() -> GlInfo {
    unsafe {
        while gl::GetError() != gl::NO_ERROR {}
        let mut extensions = Vec::new();
        if gl::GetStringi::is_loaded() {
            let count = integer(gl::NUM_EXTENSIONS);
            for index in 0..count.max(0) {
                let ptr = gl::GetStringi(gl::EXTENSIONS, index as gl::types::GLuint);
                if !ptr.is_null() {
                    extensions.push(
                        CStr::from_ptr(ptr as *const std::ffi::c_char)
                            .to_string_lossy()
                            .into_owned(),
                    );
                }
            }
        }
        // ES2 contexts (and failed GetStringi) expose one space separated string.
        if gl::GetError() != gl::NO_ERROR || extensions.is_empty() {
            extensions = parse_extensions(&string(gl::EXTENSIONS));
        }
        let info = GlInfo {
            version: string(gl::VERSION),
            renderer: string(gl::RENDERER),
            vendor: string(gl::VENDOR),
            glsl: string(gl::SHADING_LANGUAGE_VERSION),
            extensions,
            max_texture_size: integer(gl::MAX_TEXTURE_SIZE),
            max_color_attachments: integer(gl::MAX_COLOR_ATTACHMENTS),
            program_binary_formats: integer(gl::NUM_PROGRAM_BINARY_FORMATS),
        };
        // Unsupported queries on ES2 leave errors behind; do not leak them.
        while gl::GetError() != gl::NO_ERROR {}
        info
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_and_formats_without_gl() {
        let info = GlInfo {
            version: "OpenGL ES 3.2".into(),
            extensions: parse_extensions("GL_EXT_color_buffer_float  GL_OES_texture_float_linear\n"),
            max_texture_size: 8192,
            max_color_attachments: 8,
            program_binary_formats: 1,
            ..GlInfo::default()
        };
        assert_eq!(info.extensions.len(), 2);
        assert!(info.has("EXT_color_buffer_float") && info.has("GL_OES_texture_float_linear"));
        assert!(!info.has("EXT_disjoint_timer_query"));
        let line = info.line();
        assert!(line.starts_with("gl: version=\"OpenGL ES 3.2\""));
        assert!(line.contains("max_texture_size=8192"));
        assert!(line.contains("EXT_color_buffer_float=1"));
        assert!(line.contains("EXT_disjoint_timer_query=0"));
        assert!(!line.contains('\n'));
    }
}
