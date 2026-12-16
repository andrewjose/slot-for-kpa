//! Manifest parse types (plan section 1). Only what listing presets needs;
//! unknown fields are ignored so the full schema can grow here (T2).

use super::error::KokoError;
use serde::Deserialize;
use std::path::Path;

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct Manifest {
    pub schema: u32,
    #[serde(default)]
    pub presets: Vec<Preset>,
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct Preset {
    pub id: String,
    pub title: String,
    /// Measured llvmpipe cost ratio hint (plan 1.7 `llvmpipe_x_crtpi_mode_s`).
    #[serde(default)]
    pub llvmpipe_x_crtpi_mode_s: Option<f32>,
}

pub(crate) fn load(root: &Path) -> Result<Manifest, KokoError> {
    let path = root.join("manifest.json");
    let text = std::fs::read_to_string(&path).map_err(|e| KokoError::Io {
        path: path.display().to_string(),
        msg: e.to_string(),
    })?;
    let m: Manifest = serde_json::from_str(&text).map_err(|e| KokoError::Manifest(e.to_string()))?;
    if m.schema != 1 {
        return Err(KokoError::Manifest(format!("unsupported schema {}", m.schema)));
    }
    Ok(m)
}
