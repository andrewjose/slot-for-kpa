//! A loaded bundle: validated manifest plus every GLSL source (file IO, no GL).

use super::error::KokoError;
use super::manifest::{self, Checked};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::SystemTime;

pub(crate) struct KokoLibrary {
    pub checked: Checked,
    pub root: PathBuf,
    /// (glsl set, pass index) -> (vertex, fragment) source.
    pub glsl: HashMap<(String, usize), (String, String)>,
    pub bytes: usize,
    /// manifest.json modification time when loaded (cache key with `root`).
    pub mtime: Option<SystemTime>,
}

fn io(path: &Path, e: std::io::Error) -> KokoError {
    KokoError::Io { path: path.display().to_string(), msg: e.to_string() }
}

pub(crate) fn manifest_mtime(root: &Path) -> Option<SystemTime> {
    std::fs::metadata(root.join("manifest.json")).and_then(|m| m.modified()).ok()
}

impl KokoLibrary {
    pub fn load(root: &Path) -> Result<Self, KokoError> {
        let mtime = manifest_mtime(root);
        let checked = manifest::validate(manifest::load(root)?)?;
        let sizes: HashMap<&str, u64> = checked.m.files.iter()
            .filter_map(|f| f.bytes.map(|b| (f.path.as_str(), b)))
            .collect();
        let mut glsl = HashMap::new();
        let mut bytes = 0usize;
        for set in checked.m.glsl_sets.keys() {
            for (i, pass) in checked.m.passes.iter().enumerate() {
                let mut read = |file: &str| -> Result<String, KokoError> {
                    let rel = format!("glsl/{set}/{file}");
                    let path = root.join(&rel);
                    let text = std::fs::read_to_string(&path).map_err(|e| io(&path, e))?;
                    if let Some(&want) = sizes.get(rel.as_str()) {
                        if want != text.len() as u64 {
                            return Err(KokoError::Manifest(format!("{rel}: {} bytes, manifest says {want}", text.len())));
                        }
                    }
                    if text.contains('\0') {
                        return Err(KokoError::Manifest(format!("{rel}: contains a NUL byte")));
                    }
                    if !text.trim_start().starts_with("#version 300 es") {
                        return Err(KokoError::Manifest(format!("{rel}: does not start with #version 300 es")));
                    }
                    bytes += text.len();
                    Ok(text)
                };
                let vert = read(&pass.vert)?;
                let frag = read(&pass.frag)?;
                glsl.insert((set.clone(), i), (vert, frag));
            }
        }
        Ok(KokoLibrary { checked, root: root.to_path_buf(), glsl, bytes, mtime })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn loads_the_mini_fixture() {
        let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/koko-mini");
        let lib = KokoLibrary::load(&root).unwrap();
        assert_eq!(lib.glsl.len(), 3);
        assert!(lib.glsl[&("std".to_string(), 2)].1.contains("uniform highp sampler2D lut1;"));
        assert!(lib.bytes > 3000);
        assert!(lib.mtime.is_some());
    }
}
