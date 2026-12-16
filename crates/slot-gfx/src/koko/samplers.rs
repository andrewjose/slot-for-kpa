//! GL sampler objects keyed by (filter, wrap, mipmap): the sampling state of
//! every binding without touching texture parameters (one texture is read
//! with different states by different passes).

use super::manifest::{Filter, Wrap};
use gl::types::GLuint;

type Key = (Filter, Wrap, bool);

#[derive(Default)]
pub(crate) struct SamplerCache {
    list: Vec<(Key, GLuint)>,
}

impl SamplerCache {
    pub fn get(&mut self, filter: Filter, wrap: Wrap, mipmap: bool) -> GLuint {
        let key = (filter, wrap, mipmap);
        if let Some(s) = self.list.iter().find(|e| e.0 == key) {
            return s.1;
        }
        let linear = filter == Filter::Linear;
        let min = match (mipmap, linear) {
            (true, true) => gl::LINEAR_MIPMAP_LINEAR,
            (true, false) => gl::NEAREST_MIPMAP_NEAREST,
            (false, true) => gl::LINEAR,
            (false, false) => gl::NEAREST,
        };
        let mag = if linear { gl::LINEAR } else { gl::NEAREST };
        let mut s = 0;
        unsafe {
            gl::GenSamplers(1, &mut s);
            gl::SamplerParameteri(s, gl::TEXTURE_MIN_FILTER, min as i32);
            gl::SamplerParameteri(s, gl::TEXTURE_MAG_FILTER, mag as i32);
            gl::SamplerParameteri(s, gl::TEXTURE_WRAP_S, wrap.gl() as i32);
            gl::SamplerParameteri(s, gl::TEXTURE_WRAP_T, wrap.gl() as i32);
        }
        self.list.push((key, s));
        s
    }

    pub fn delete(&mut self) {
        for (_, s) in self.list.drain(..) {
            unsafe { gl::DeleteSamplers(1, &s) };
        }
    }

    pub fn forget(&mut self) {
        self.list.clear();
    }
}
