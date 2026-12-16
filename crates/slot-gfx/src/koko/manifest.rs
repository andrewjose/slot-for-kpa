//! Manifest schema 1 (plan section 1): serde types, validation, value
//! precedence and scale math. No GL here, so all of it is unit tested.

use super::error::KokoError;
use serde::Deserialize;
use std::collections::BTreeMap;
use std::path::Path;

/// Mode S forces these off (plan 1.2 `mode_s.force`); a manifest that does
/// not force every one of them to 0 is refused.
pub const MODE_S_REQUIRED: [&str; 7] = [
    "DO_BEZEL",
    "DO_BG_IMAGE",
    "DO_AMBILIGHT",
    "DO_BACKDROP",
    "DO_GLOBAL_SHZO",
    "DO_GAME_GEOM_OVERRIDE",
    "DO_TILT",
];

/// Render target budget (plan 2.4).
pub const BUDGET_BYTES: usize = 256 << 20;
/// Largest chain the runner accepts (koko has 17 passes).
pub const MAX_PASSES: usize = 64;
/// Largest uniform block the runner accepts (koko: 1204 bytes; ES 3.0 guarantees 16 KiB).
pub const MAX_UBO_BYTES: u32 = 16384;

fn bad(msg: impl Into<String>) -> KokoError {
    KokoError::Manifest(msg.into())
}

// ---------------------------------------------------------------- serde types

#[derive(Clone, Debug, Deserialize)]
#[allow(dead_code)] // read by the converter/tests or kept for the Debug Log
pub(crate) struct Manifest {
    pub schema: u32,
    #[serde(default)]
    pub bundle_id: String,
    #[serde(default)]
    pub glsl_version: String,
    #[serde(default)]
    pub requires: Requires,
    #[serde(default)]
    pub glsl_sets: BTreeMap<String, GlslSet>,
    #[serde(default)]
    pub ubo: Option<Ubo>,
    #[serde(default)]
    pub push: Option<Push>,
    #[serde(default)]
    pub parameters: Vec<Param>,
    #[serde(default)]
    pub luts: Vec<Lut>,
    #[serde(default)]
    pub passes: Vec<Pass>,
    #[serde(default)]
    pub mode_s: Option<ModeS>,
    #[serde(default)]
    pub presets: Vec<Preset>,
    #[serde(default)]
    pub files: Vec<FileEntry>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[allow(dead_code)]
pub(crate) struct Requires {
    #[serde(default)]
    pub es_major: u32,
    #[serde(default)]
    pub float_targets: bool,
    #[serde(default)]
    pub texture_units: u32,
}

#[derive(Clone, Debug, Default, Deserialize)]
pub(crate) struct GlslSet {
    #[serde(default)]
    #[allow(dead_code)]
    pub defines: Vec<String>,
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct Ubo {
    pub block: String,
    pub size: u32,
    pub binding: u32,
    pub members: Vec<Member>,
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct Push {
    pub gl_prefix: String,
    pub members: Vec<Member>,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub(crate) enum MemberType {
    Float,
    Uint,
    Int,
    Vec4,
    Mat4,
}

impl MemberType {
    /// The GL type enum `glGetActiveUniform` reports for it.
    pub fn gl_type(self) -> u32 {
        match self {
            MemberType::Float => 0x1406,
            MemberType::Uint => 0x1405,
            MemberType::Int => 0x1404,
            MemberType::Vec4 => 0x8B52,
            MemberType::Mat4 => 0x8B5C,
        }
    }

    pub fn bytes(self) -> u32 {
        match self {
            MemberType::Float | MemberType::Uint | MemberType::Int => 4,
            MemberType::Vec4 => 16,
            MemberType::Mat4 => 64,
        }
    }

    fn components(self) -> usize {
        (self.bytes() / 4) as usize
    }
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct Member {
    pub name: String,
    #[serde(rename = "type")]
    pub ty: MemberType,
    #[serde(default)]
    pub offset: Option<u32>,
    pub src: RawSrc,
}

/// One of `{semantic[,pass|lut]}`, `{param}`, `{constant}` (plan 1.3).
#[derive(Clone, Debug, Default, Deserialize)]
pub(crate) struct RawSrc {
    #[serde(default)]
    pub semantic: Option<String>,
    #[serde(default)]
    pub pass: Option<u32>,
    #[serde(default)]
    pub lut: Option<String>,
    #[serde(default)]
    pub param: Option<String>,
    #[serde(default)]
    pub constant: Option<Vec<f64>>,
}

#[derive(Clone, Debug, Deserialize)]
#[allow(dead_code)] // read by the converter/tests or kept for the Debug Log
pub(crate) struct Param {
    pub id: String,
    #[serde(default)]
    pub label: String,
    pub default: f32,
    pub min: f32,
    pub max: f32,
    #[serde(default)]
    pub step: f32,
    #[serde(default)]
    pub header: bool,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq, Hash, PartialOrd, Ord)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Filter {
    Linear,
    Nearest,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq, Hash, PartialOrd, Ord)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Wrap {
    ClampToEdge,
    Repeat,
    MirroredRepeat,
}

impl Wrap {
    pub fn gl(self) -> u32 {
        match self {
            Wrap::ClampToEdge => 0x812F,
            Wrap::Repeat => 0x2901,
            Wrap::MirroredRepeat => 0x8370,
        }
    }
}

#[derive(Clone, Debug, Deserialize)]
#[allow(dead_code)] // read by the converter/tests or kept for the Debug Log
pub(crate) struct Lut {
    pub name: String,
    #[serde(default)]
    #[allow(dead_code)]
    pub file: Option<String>,
    pub filter: Filter,
    pub wrap: Wrap,
    #[serde(default)]
    pub mipmap: bool,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub(crate) enum ScaleType {
    Source,
    Viewport,
    Absolute,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq)]
pub(crate) struct Axis {
    #[serde(rename = "type")]
    pub ty: ScaleType,
    pub factor: f32,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq)]
pub(crate) struct Scale {
    pub x: Axis,
    pub y: Axis,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
pub(crate) enum Format {
    #[serde(rename = "RGBA8")]
    Rgba8,
    #[serde(rename = "RGBA16F")]
    Rgba16f,
}

#[derive(Clone, Debug, Deserialize)]
#[allow(dead_code)] // read by the converter/tests or kept for the Debug Log
pub(crate) struct Pass {
    pub index: u32,
    pub name: String,
    #[serde(default)]
    pub alias: String,
    pub vert: String,
    pub frag: String,
    pub scale: Scale,
    pub format: Format,
    #[serde(default)]
    pub feedback: bool,
    #[serde(default)]
    pub mip_levels_output: bool,
    #[serde(default)]
    pub samplers: Vec<Bind>,
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct Bind {
    pub name: String,
    pub src: RawTexSrc,
    pub filter: Filter,
    pub wrap: Wrap,
    #[serde(default)]
    pub mipmap: bool,
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct RawTexSrc {
    pub kind: String,
    #[serde(default)]
    pub pass: Option<u32>,
    #[serde(default)]
    pub lut: Option<String>,
    #[serde(default)]
    #[allow(dead_code)]
    pub n: Option<u32>,
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct ModeS {
    #[serde(default)]
    pub force: BTreeMap<String, f32>,
    #[serde(default)]
    pub lut_policy: String,
}

#[derive(Clone, Debug, Default, Deserialize)]
pub(crate) struct PassOverride {
    #[serde(default)]
    pub scale: Option<Scale>,
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct Preset {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub glsl_set: String,
    #[serde(default)]
    pub pass_overrides: BTreeMap<String, PassOverride>,
    #[serde(default)]
    pub params: BTreeMap<String, f32>,
    /// Measured llvmpipe cost ratio hint (plan 1.7 `llvmpipe_x_crtpi_mode_s`).
    #[serde(default)]
    pub llvmpipe_x_crtpi_mode_s: Option<f32>,
}

#[derive(Clone, Debug, Deserialize)]
pub(crate) struct FileEntry {
    pub path: String,
    #[serde(default)]
    pub bytes: Option<u64>,
}

// ------------------------------------------------------------ resolved forms

/// Where a uniform member's value comes from (plan 1.3), resolved to indices.
#[derive(Clone, Debug, PartialEq)]
pub(crate) enum Src {
    Mvp,
    SourceSize,
    OriginalSize,
    OutputSize,
    FinalViewportSize,
    FrameCount,
    FrameDirection,
    Rotation,
    OriginalFps,
    FrameTimeDelta,
    CurrentSubFrame,
    TotalSubFrames,
    OriginalAspect,
    OriginalAspectRotated,
    AliasSize(usize),
    FeedbackSize(usize),
    LutSize(usize),
    Param(usize),
    Constant(Vec<f32>),
}

/// A texture a pass samples (plan 1.6 TSRC), resolved.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum TexSrc {
    Source,
    Original,
    Output(usize),
    Feedback(usize),
    Lut(usize),
}

/// The manifest after validation, with every name resolved to an index.
#[derive(Clone, Debug)]
pub(crate) struct Checked {
    pub m: Manifest,
    /// Texture units the chain needs: the most samplers any pass binds, or
    /// `requires.texture_units` when that is larger (it is a hint; the
    /// bindings are the truth).
    pub units: u32,
    pub ubo: Vec<(Member, Src)>,
    pub push: Vec<(Member, Src)>,
    /// Per pass, per sampler (manifest order = texture unit).
    pub binds: Vec<Vec<TexSrc>>,
}

pub(crate) fn parse(text: &str) -> Result<Manifest, KokoError> {
    let m: Manifest = serde_json::from_str(text).map_err(|e| bad(e.to_string()))?;
    if m.schema != 1 {
        return Err(bad(format!("unsupported schema {}", m.schema)));
    }
    Ok(m)
}

pub(crate) fn load(root: &Path) -> Result<Manifest, KokoError> {
    let path = root.join("manifest.json");
    let text = std::fs::read_to_string(&path).map_err(|e| KokoError::Io {
        path: path.display().to_string(),
        msg: e.to_string(),
    })?;
    parse(&text)
}

/// A relative path inside the bundle: no absolute paths, no `..`, no NUL.
fn safe_rel(p: &str) -> bool {
    !p.is_empty()
        && !p.starts_with('/')
        && !p.starts_with('\\')
        && !p.contains('\0')
        && !p.contains(':')
        && p.split(['/', '\\']).all(|c| !c.is_empty() && c != "..")
}

fn resolve_src(m: &Manifest, owner: &str, mem: &Member, in_ubo: bool) -> Result<Src, KokoError> {
    let s = &mem.src;
    let given = s.semantic.is_some() as u8 + s.param.is_some() as u8 + s.constant.is_some() as u8;
    if given != 1 {
        return Err(bad(format!("{owner} member {}: src needs exactly one of semantic/param/constant", mem.name)));
    }
    let ty = mem.ty;
    let want = |ok: bool, what: &str| -> Result<(), KokoError> {
        if ok { Ok(()) } else { Err(bad(format!("{owner} member {}: {what} cannot be {:?}", mem.name, ty))) }
    };
    let scalar = matches!(ty, MemberType::Float | MemberType::Uint | MemberType::Int);
    if let Some(id) = &s.param {
        let i = m.parameters.iter().position(|p| &p.id == id)
            .ok_or_else(|| bad(format!("{owner} member {}: unknown param {id}", mem.name)))?;
        want(scalar, "a param")?;
        return Ok(Src::Param(i));
    }
    if let Some(c) = &s.constant {
        // A scalar takes the first value (the converter writes [0,0,0,0] for every unmapped member).
        let fits = if ty.components() == 1 { !c.is_empty() } else { c.len() == ty.components() };
        if !fits {
            return Err(bad(format!("{owner} member {}: constant has {} values, type needs {}", mem.name, c.len(), ty.components())));
        }
        let n = ty.components();
        return Ok(Src::Constant(c.iter().take(n).map(|v| *v as f32).collect()));
    }
    let sem = s.semantic.as_deref().unwrap_or_default();
    let pass = |what: &str| -> Result<usize, KokoError> {
        let n = s.pass.ok_or_else(|| bad(format!("{owner} member {}: {what} needs pass", mem.name)))? as usize;
        if n >= m.passes.len() {
            return Err(bad(format!("{owner} member {}: pass {n} out of range", mem.name)));
        }
        Ok(n)
    };
    let src = match sem {
        "MVP" => { want(ty == MemberType::Mat4, sem)?; Src::Mvp }
        "SourceSize" | "OutputSize" => {
            // The one UBO is shared by every pass; per-pass sizes only fit the push block.
            if in_ubo {
                return Err(bad(format!("ubo member {}: {sem} is per pass, it must be a push member", mem.name)));
            }
            want(ty == MemberType::Vec4, sem)?;
            if sem == "SourceSize" { Src::SourceSize } else { Src::OutputSize }
        }
        "OriginalSize" => { want(ty == MemberType::Vec4, sem)?; Src::OriginalSize }
        "FinalViewportSize" => { want(ty == MemberType::Vec4, sem)?; Src::FinalViewportSize }
        "FrameCount" => { want(scalar, sem)?; Src::FrameCount }
        "FrameDirection" => { want(scalar, sem)?; Src::FrameDirection }
        "Rotation" => { want(scalar, sem)?; Src::Rotation }
        "OriginalFPS" => { want(scalar, sem)?; Src::OriginalFps }
        "FrameTimeDelta" => { want(scalar, sem)?; Src::FrameTimeDelta }
        "CurrentSubFrame" => { want(scalar, sem)?; Src::CurrentSubFrame }
        "TotalSubFrames" => { want(scalar, sem)?; Src::TotalSubFrames }
        "OriginalAspect" => { want(scalar, sem)?; Src::OriginalAspect }
        "OriginalAspectRotated" => { want(scalar, sem)?; Src::OriginalAspectRotated }
        "AliasSize" => { want(ty == MemberType::Vec4, sem)?; Src::AliasSize(pass(sem)?) }
        "FeedbackSize" => { want(ty == MemberType::Vec4, sem)?; Src::FeedbackSize(pass(sem)?) }
        "LutSize" => {
            want(ty == MemberType::Vec4, sem)?;
            let name = s.lut.as_deref().ok_or_else(|| bad(format!("{owner} member {}: LutSize needs lut", mem.name)))?;
            let i = m.luts.iter().position(|l| l.name == name)
                .ok_or_else(|| bad(format!("{owner} member {}: unknown lut {name}", mem.name)))?;
            Src::LutSize(i)
        }
        other => return Err(bad(format!("{owner} member {}: unknown semantic {other}", mem.name))),
    };
    Ok(src)
}

fn check_scale(owner: &str, s: &Scale) -> Result<(), KokoError> {
    for (axis, a) in [("x", s.x), ("y", s.y)] {
        let ok = a.factor.is_finite() && a.factor > 0.0 && a.factor <= 16384.0;
        let whole = a.ty != ScaleType::Absolute || a.factor.fract() == 0.0;
        if !ok || !whole {
            return Err(bad(format!("{owner} scale {axis}: bad factor {}", a.factor)));
        }
    }
    Ok(())
}

/// Validate everything the runtime relies on (plan 1.x) and resolve names.
pub(crate) fn validate(m: Manifest) -> Result<Checked, KokoError> {
    if m.schema != 1 {
        return Err(bad(format!("unsupported schema {}", m.schema)));
    }
    if m.glsl_version != "300 es" {
        return Err(bad(format!("glsl_version {:?}, expected \"300 es\"", m.glsl_version)));
    }
    if m.requires.es_major > 3 {
        return Err(bad(format!("requires es_major {}", m.requires.es_major)));
    }
    if m.glsl_sets.is_empty() {
        return Err(bad("no glsl_sets"));
    }
    for set in m.glsl_sets.keys() {
        if !safe_rel(set) || set.contains('/') {
            return Err(bad(format!("bad glsl set name {set:?}")));
        }
    }
    // Parameters.
    let mut ids = std::collections::HashSet::new();
    for p in &m.parameters {
        if !ids.insert(p.id.as_str()) {
            return Err(bad(format!("parameter {} defined twice", p.id)));
        }
        if !(p.min.is_finite() && p.max.is_finite() && p.default.is_finite()) || p.min > p.max {
            return Err(bad(format!("parameter {}: bad range", p.id)));
        }
    }
    // LUTs.
    let mut lut_names = std::collections::HashSet::new();
    for l in &m.luts {
        if !lut_names.insert(l.name.as_str()) {
            return Err(bad(format!("lut {} defined twice", l.name)));
        }
    }
    // Passes.
    let n = m.passes.len();
    if n == 0 || n > MAX_PASSES {
        return Err(bad(format!("{n} passes")));
    }
    let mut binds = Vec::with_capacity(n);
    let mut feedback_read = vec![false; n];
    let mut most_units = 0usize;
    for (i, p) in m.passes.iter().enumerate() {
        let owner = format!("pass {i} ({})", p.name);
        if p.index as usize != i {
            return Err(bad(format!("{owner}: index {} out of order", p.index)));
        }
        if !safe_rel(&p.vert) || !safe_rel(&p.frag) {
            return Err(bad(format!("{owner}: bad shader path")));
        }
        check_scale(&owner, &p.scale)?;
        let mut names = std::collections::HashSet::new();
        let mut srcs = Vec::with_capacity(p.samplers.len());
        for b in &p.samplers {
            if !names.insert(b.name.as_str()) {
                return Err(bad(format!("{owner}: sampler {} bound twice", b.name)));
            }
            let pass_of = |what: &str| -> Result<usize, KokoError> {
                let k = b.src.pass.ok_or_else(|| bad(format!("{owner} sampler {}: {what} needs pass", b.name)))? as usize;
                if k >= n {
                    return Err(bad(format!("{owner} sampler {}: pass {k} out of range", b.name)));
                }
                Ok(k)
            };
            let src = match b.src.kind.as_str() {
                "Source" => TexSrc::Source,
                "Original" => TexSrc::Original,
                "PassOutput" => {
                    let k = pass_of("PassOutput")?;
                    if k >= i {
                        return Err(bad(format!("{owner} sampler {}: reads pass {k} before it is drawn (use PassFeedback)", b.name)));
                    }
                    TexSrc::Output(k)
                }
                "PassFeedback" => {
                    let k = pass_of("PassFeedback")?;
                    if !m.passes[k].feedback {
                        return Err(bad(format!("{owner} sampler {}: pass {k} has feedback false", b.name)));
                    }
                    feedback_read[k] = true;
                    TexSrc::Feedback(k)
                }
                "Lut" => {
                    let name = b.src.lut.as_deref().unwrap_or_default();
                    let k = m.luts.iter().position(|l| l.name == name)
                        .ok_or_else(|| bad(format!("{owner} sampler {}: unknown lut {name:?}", b.name)))?;
                    TexSrc::Lut(k)
                }
                "OriginalHistory" => {
                    return Err(bad(format!("{owner} sampler {}: OriginalHistory is not supported", b.name)))
                }
                other => return Err(bad(format!("{owner} sampler {}: unknown kind {other}", b.name))),
            };
            // A mipmapped read of a texture without a mip chain samples an
            // incomplete texture (black): refuse it here instead.
            if b.mipmap {
                let has_mips = match src {
                    TexSrc::Source if i > 0 => m.passes[i - 1].mip_levels_output,
                    TexSrc::Output(k) | TexSrc::Feedback(k) => m.passes[k].mip_levels_output,
                    TexSrc::Lut(_) => true,
                    TexSrc::Source | TexSrc::Original => false,
                };
                if !has_mips {
                    return Err(bad(format!("{owner} sampler {}: mipmap read of a texture without mip levels", b.name)));
                }
            }
            srcs.push(src);
        }
        most_units = most_units.max(srcs.len());
        binds.push(srcs);
    }
    // UBO.
    let ubo = m.ubo.as_ref().ok_or_else(|| bad("no ubo"))?;
    if ubo.block != "UBO" || ubo.binding != 0 {
        return Err(bad(format!("ubo block {} binding {}: expected UBO at 0", ubo.block, ubo.binding)));
    }
    if ubo.size == 0 || ubo.size > MAX_UBO_BYTES {
        return Err(bad(format!("ubo size {}", ubo.size)));
    }
    let mut seen = std::collections::HashSet::new();
    let mut ubo_r = Vec::with_capacity(ubo.members.len());
    let mut spans: Vec<(u32, u32, &str)> = Vec::new();
    for mem in &ubo.members {
        if !seen.insert(mem.name.as_str()) {
            return Err(bad(format!("ubo member {} listed twice", mem.name)));
        }
        let off = mem.offset.ok_or_else(|| bad(format!("ubo member {}: no offset", mem.name)))?;
        let align = if matches!(mem.ty, MemberType::Vec4 | MemberType::Mat4) { 16 } else { 4 };
        if off % align != 0 || off + mem.ty.bytes() > ubo.size {
            return Err(bad(format!("ubo member {}: offset {off} misaligned or past size {}", mem.name, ubo.size)));
        }
        spans.push((off, off + mem.ty.bytes(), mem.name.as_str()));
        ubo_r.push((mem.clone(), resolve_src(&m, "ubo", mem, true)?));
    }
    spans.sort();
    for w in spans.windows(2) {
        if w[1].0 < w[0].1 {
            return Err(bad(format!("ubo members {} and {} overlap", w[0].2, w[1].2)));
        }
    }
    // Push.
    let push = m.push.as_ref().ok_or_else(|| bad("no push block"))?;
    if push.gl_prefix.is_empty() {
        return Err(bad("push gl_prefix is empty"));
    }
    let mut seen = std::collections::HashSet::new();
    let mut push_r = Vec::with_capacity(push.members.len());
    for mem in &push.members {
        if !seen.insert(mem.name.as_str()) {
            return Err(bad(format!("push member {} listed twice", mem.name)));
        }
        push_r.push((mem.clone(), resolve_src(&m, "push", mem, false)?));
    }
    // Mode S.
    let mode_s = m.mode_s.as_ref().ok_or_else(|| bad("no mode_s"))?;
    if mode_s.lut_policy != "blank" {
        return Err(bad(format!("mode_s lut_policy {:?}, only \"blank\" is supported", mode_s.lut_policy)));
    }
    for k in mode_s.force.keys() {
        if !ids.contains(k.as_str()) {
            return Err(bad(format!("mode_s forces unknown param {k}")));
        }
    }
    for k in MODE_S_REQUIRED {
        match mode_s.force.get(k) {
            Some(v) if *v == 0.0 => {}
            Some(v) => return Err(bad(format!("mode_s forces {k}={v}, Mode S needs 0"))),
            None => return Err(bad(format!("mode_s.force misses {k}"))),
        }
    }
    // Presets.
    if m.presets.is_empty() {
        return Err(bad("no presets"));
    }
    let mut pids = std::collections::HashSet::new();
    for p in &m.presets {
        if !pids.insert(p.id.as_str()) {
            return Err(bad(format!("preset {} listed twice", p.id)));
        }
        if !m.glsl_sets.contains_key(&p.glsl_set) {
            return Err(bad(format!("preset {}: unknown glsl_set {:?}", p.id, p.glsl_set)));
        }
        for (k, v) in &p.params {
            if !ids.contains(k.as_str()) {
                return Err(bad(format!("preset {}: unknown param {k}", p.id)));
            }
            if !v.is_finite() {
                return Err(bad(format!("preset {}: {k} is not finite", p.id)));
            }
        }
        for (k, o) in &p.pass_overrides {
            let i: usize = k.parse().map_err(|_| bad(format!("preset {}: pass override key {k:?}", p.id)))?;
            if i >= n {
                return Err(bad(format!("preset {}: pass override {i} out of range", p.id)));
            }
            if let Some(s) = &o.scale {
                check_scale(&format!("preset {} pass {i}", p.id), s)?;
            }
        }
    }
    for f in &m.files {
        if !safe_rel(&f.path) {
            return Err(bad(format!("bad file path {:?}", f.path)));
        }
    }
    let _ = feedback_read;
    let units = (most_units as u32).max(m.requires.texture_units);
    Ok(Checked { m, units, ubo: ubo_r, push: push_r, binds })
}

// ------------------------------------------------------------- value logic

impl Param {
    /// Missing or non-positive step: a hundredth of the range (plan 1.4).
    #[allow(dead_code)]
    pub fn step(&self) -> f32 {
        if self.step > 0.0 { self.step } else { (self.max - self.min) / 100.0 }
    }
}

impl Checked {
    pub fn preset(&self, id: &str) -> Option<usize> {
        self.m.presets.iter().position(|p| p.id == id)
    }

    /// Parameter values in `parameters` order. Precedence (plan 1.7): pragma
    /// default (clamped) -> preset.params -> user (clamped, unknown ids
    /// ignored) -> mode_s.force (always last).
    pub fn resolve_values(&self, preset: usize, user: &[(String, f32)]) -> Vec<f32> {
        let ps = &self.m.parameters;
        let mut v: Vec<f32> = ps.iter().map(|p| p.default.clamp(p.min, p.max)).collect();
        let at = |id: &str| ps.iter().position(|p| p.id == id);
        for (k, x) in &self.m.presets[preset].params {
            if let Some(i) = at(k) {
                v[i] = *x;
            }
        }
        for (k, x) in user {
            if let Some(i) = at(k) {
                if x.is_finite() {
                    v[i] = x.clamp(ps[i].min, ps[i].max);
                }
            }
        }
        if let Some(ms) = &self.m.mode_s {
            for (k, x) in &ms.force {
                if let Some(i) = at(k) {
                    v[i] = *x;
                }
            }
        }
        v
    }

    /// Pass scales after the preset's overrides.
    pub fn scales(&self, preset: usize) -> Vec<Scale> {
        let p = &self.m.presets[preset];
        self.m.passes.iter().enumerate().map(|(i, pass)| {
            p.pass_overrides.get(&i.to_string()).and_then(|o| o.scale).unwrap_or(pass.scale)
        }).collect()
    }
}

/// Target size of every pass (plan 2.4): `source` x previous (pass 0: the
/// game frame), `viewport` x V, `absolute` px; rounded, at least 1.
pub(crate) fn pass_sizes(scales: &[Scale], input: (u32, u32), v: (u32, u32)) -> Vec<(u32, u32)> {
    let mut prev = input;
    scales.iter().map(|s| {
        let dim = |a: Axis, prev: u32, vp: u32| -> u32 {
            let x = match a.ty {
                ScaleType::Source => prev as f64 * a.factor as f64,
                ScaleType::Viewport => vp as f64 * a.factor as f64,
                ScaleType::Absolute => a.factor as f64,
            };
            x.round().clamp(1.0, u32::MAX as f64) as u32
        };
        let size = (dim(s.x, prev.0, v.0), dim(s.y, prev.1, v.1));
        prev = size;
        size
    }).collect()
}

/// Mip levels of a `w`x`h` texture with a full chain.
pub(crate) fn full_levels(w: u32, h: u32) -> i32 {
    32 - w.max(h).max(1).leading_zeros() as i32
}

/// Bytes the targets need: texel size x (2 with feedback) x the exact mip chain.
pub(crate) fn target_bytes(passes: &[Pass], sizes: &[(u32, u32)]) -> usize {
    passes.iter().zip(sizes).map(|(p, &(w, h))| {
        let texel: usize = if p.format == Format::Rgba16f { 8 } else { 4 };
        let levels = if p.mip_levels_output { full_levels(w, h) } else { 1 };
        let mut sum = 0usize;
        for l in 0..levels {
            let (lw, lh) = ((w >> l).max(1) as usize, (h >> l).max(1) as usize);
            sum = sum.saturating_add(lw.saturating_mul(lh).saturating_mul(texel));
        }
        sum.saturating_mul(if p.feedback { 2 } else { 1 })
    }).fold(0usize, |a, b| a.saturating_add(b))
}

pub(crate) fn check_budget(bytes: usize) -> Result<(), KokoError> {
    if bytes > BUDGET_BYTES { Err(KokoError::TooMuchMemory(bytes)) } else { Ok(()) }
}

/// Build-then-swap (review F5): the chain being replaced (`held` bytes) stays
/// alive until the new one is warmed up, so both must fit the budget together.
pub(crate) fn check_budget_with(bytes: usize, held: usize) -> Result<(), KokoError> {
    if bytes.saturating_add(held) > BUDGET_BYTES {
        Err(KokoError::OverBudgetWithCurrent { new: bytes, current: held })
    } else {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture_text() -> String {
        let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/koko-mini/manifest.json");
        std::fs::read_to_string(root).unwrap()
    }

    fn edit(f: impl FnOnce(&mut serde_json::Value)) -> Result<Checked, KokoError> {
        let mut v: serde_json::Value = serde_json::from_str(&fixture_text()).unwrap();
        f(&mut v);
        validate(parse(&v.to_string())?)
    }

    fn manifest_err(r: Result<Checked, KokoError>) -> String {
        match r {
            Err(KokoError::Manifest(m)) => m,
            Err(e) => panic!("expected a manifest error, got {e}"),
            Ok(_) => panic!("expected a manifest error, got Ok"),
        }
    }

    #[test]
    fn parses_mini_fixture() {
        let c = validate(parse(&fixture_text()).unwrap()).unwrap();
        assert_eq!(c.m.passes.len(), 3);
        assert_eq!(c.m.passes[0].format, Format::Rgba16f);
        assert!(c.m.passes[0].feedback && c.m.passes[0].mip_levels_output);
        assert_eq!(c.binds[0], [TexSrc::Source, TexSrc::Feedback(0)]);
        assert_eq!(c.binds[1], [TexSrc::Source, TexSrc::Output(0)]);
        assert_eq!(c.binds[2], [TexSrc::Source, TexSrc::Output(0), TexSrc::Lut(0)]);
        assert_eq!(c.ubo[0].1, Src::Mvp);
        assert_eq!(c.ubo[2].1, Src::AliasSize(0));
        assert_eq!(c.ubo[3].1, Src::FeedbackSize(0));
        assert_eq!(c.ubo[4].0.offset, Some(112));
        assert_eq!(c.push[3].1, Src::FrameCount);
        assert_eq!(c.push[4].1, Src::Param(1));
        assert_eq!(c.m.ubo.as_ref().unwrap().size, 128);
        assert_eq!(c.preset("mini-nofb"), Some(2));
        assert_eq!(c.m.files.len(), 6);
    }

    /// The real bundle validates (skipped unless KOKO_BUNDLE is set).
    #[test]
    fn validates_the_koko_bundle_when_given() {
        let Ok(root) = std::env::var("KOKO_BUNDLE") else {
            eprintln!("SKIP validates_the_koko_bundle_when_given: KOKO_BUNDLE not set");
            return;
        };
        let c = validate(load(Path::new(&root)).unwrap()).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.m.passes.len(), 17);
        assert_eq!(c.m.ubo.as_ref().unwrap().size, 1204);
        assert_eq!(c.m.passes.iter().filter(|p| p.feedback).count(), 5);
        assert!(c.units <= 16, "ES 3.0 guarantees 16 units, the chain needs {}", c.units);
    }

    #[test]
    fn rejects_schema_2() {
        let mut v: serde_json::Value = serde_json::from_str(&fixture_text()).unwrap();
        v["schema"] = 2.into();
        assert!(manifest_err(parse(&v.to_string()).and_then(validate)).contains("schema 2"));
    }

    #[test]
    fn rejects_unknown_semantic() {
        let e = manifest_err(edit(|v| v["ubo"]["members"][1]["src"]["semantic"] = "FinalViewportSizeX".into()));
        assert!(e.contains("unknown semantic FinalViewportSizeX"), "{e}");
        let e = manifest_err(edit(|v| v["push"]["members"][0]["src"] = serde_json::json!({"semantic": "SourceSize", "param": "PARAM_A"})));
        assert!(e.contains("exactly one"), "{e}");
        let e = manifest_err(edit(|v| v["ubo"]["members"][5]["src"]["param"] = "NOPE".into()));
        assert!(e.contains("unknown param NOPE"), "{e}");
        // Per-pass sizes in the shared UBO cannot be right for every pass.
        let e = manifest_err(edit(|v| v["ubo"]["members"][1]["src"]["semantic"] = "SourceSize".into()));
        assert!(e.contains("per pass"), "{e}");
    }

    #[test]
    fn rejects_bad_bindings_and_layouts() {
        let e = manifest_err(edit(|v| v["passes"][1]["samplers"][1]["src"]["pass"] = 1.into()));
        assert!(e.contains("before it is drawn"), "{e}");
        let e = manifest_err(edit(|v| v["passes"][0]["mip_levels_output"] = false.into()));
        assert!(e.contains("without mip levels"), "{e}");
        let e = manifest_err(edit(|v| v["passes"][0]["feedback"] = false.into()));
        assert!(e.contains("feedback false"), "{e}");
        let e = manifest_err(edit(|v| v["ubo"]["members"][5]["offset"] = 114.into()));
        assert!(e.contains("misaligned"), "{e}");
        let e = manifest_err(edit(|v| v["ubo"]["members"][5]["offset"] = 112.into()));
        assert!(e.contains("overlap"), "{e}");
        let e = manifest_err(edit(|v| v["passes"][2]["samplers"][0]["src"] = serde_json::json!({"kind": "OriginalHistory", "n": 1})));
        assert!(e.contains("OriginalHistory"), "{e}");
        let e = manifest_err(edit(|v| v["passes"][2]["vert"] = "../../etc/passwd".into()));
        assert!(e.contains("bad shader path"), "{e}");
        let e = manifest_err(edit(|v| v["passes"][1]["index"] = 5.into()));
        assert!(e.contains("out of order"), "{e}");
        let e = manifest_err(edit(|v| v["presets"][0]["glsl_set"] = "nolastfb".into()));
        assert!(e.contains("unknown glsl_set"), "{e}");
    }

    #[test]
    fn scale_source_viewport_absolute() {
        let a = |ty, factor| Axis { ty, factor };
        let scales = [
            Scale { x: a(ScaleType::Source, 1.0), y: a(ScaleType::Source, 1.0) },
            Scale { x: a(ScaleType::Source, 2.0), y: a(ScaleType::Source, 0.5) },
            Scale { x: a(ScaleType::Absolute, 96.0), y: a(ScaleType::Absolute, 64.0) },
            Scale { x: a(ScaleType::Source, 0.001), y: a(ScaleType::Viewport, 0.5) },
            Scale { x: a(ScaleType::Viewport, 1.0), y: a(ScaleType::Viewport, 1.0) },
        ];
        let s = pass_sizes(&scales, (256, 224), (1240, 1080));
        assert_eq!(s, [(256, 224), (512, 112), (96, 64), (1, 540), (1240, 1080)]);
        // Preset override replaces one pass's scale.
        let c = edit(|v| v["presets"][1]["pass_overrides"] = serde_json::json!({"1": {"scale": {"x": {"type": "source", "factor": 1.0}, "y": {"type": "source", "factor": 1.0}}}})).unwrap();
        let s = pass_sizes(&c.scales(1), (256, 224), (960, 640));
        assert_eq!(s, [(256, 224), (256, 224), (960, 640)]);
        let s = pass_sizes(&c.scales(0), (256, 224), (960, 640));
        assert_eq!(s, [(256, 224), (512, 448), (960, 640)]);
        assert_eq!(full_levels(256, 224), 9);
        assert_eq!(full_levels(1, 1), 1);
        let e = manifest_err(edit(|v| v["passes"][2]["scale"]["x"] = serde_json::json!({"type": "absolute", "factor": 1.5})));
        assert!(e.contains("bad factor"), "{e}");
    }

    #[test]
    fn value_precedence_default_preset_user_force() {
        let c = edit(|v| {
            v["presets"][0]["params"] = serde_json::json!({"PARAM_A": 0.25, "DO_BEZEL": 1.0});
            v["parameters"][0]["default"] = 7.0.into(); // clamped into [0, 1]
        }).unwrap();
        let ids: Vec<&str> = c.m.parameters.iter().map(|p| p.id.as_str()).collect();
        let at = |id: &str| ids.iter().position(|x| *x == id).unwrap();
        let bare = c.resolve_values(1, &[]);
        assert_eq!(bare[at("PARAM_A")], 1.0, "default clamped");
        assert_eq!(bare[at("PARAM_B")], 1.0);
        let light = c.resolve_values(0, &[]);
        assert_eq!(light[at("PARAM_A")], 0.25, "preset over default");
        let user = c.resolve_values(0, &[("PARAM_A".into(), 0.75), ("PARAM_B".into(), 9.0), ("NOPE".into(), 1.0), ("DO_BEZEL".into(), 1.0)]);
        assert_eq!(user[at("PARAM_A")], 0.75, "user over preset");
        assert_eq!(user[at("PARAM_B")], 2.0, "user clamped to max");
        // Force wins over preset and user.
        assert_eq!(light[at("DO_BEZEL")], 0.0);
        assert_eq!(user[at("DO_BEZEL")], 0.0);
        assert_eq!(bare[at("DO_TILT")], 0.0);
    }

    #[test]
    fn mode_s_required_forces_checked() {
        let c = validate(parse(&fixture_text()).unwrap()).unwrap();
        let force = &c.m.mode_s.as_ref().unwrap().force;
        for k in MODE_S_REQUIRED {
            assert_eq!(force.get(k), Some(&0.0), "{k}");
        }
        for k in MODE_S_REQUIRED {
            let e = manifest_err(edit(|v| { v["mode_s"]["force"].as_object_mut().unwrap().remove(k); }));
            assert!(e.contains(&format!("misses {k}")), "{e}");
        }
        let e = manifest_err(edit(|v| v["mode_s"]["force"]["DO_BEZEL"] = 1.0.into()));
        assert!(e.contains("needs 0"), "{e}");
        let e = manifest_err(edit(|v| v["mode_s"]["force"]["NOT_A_PARAM"] = 0.0.into()));
        assert!(e.contains("unknown param NOT_A_PARAM"), "{e}");
        let e = manifest_err(edit(|v| v["mode_s"]["lut_policy"] = "images".into()));
        assert!(e.contains("lut_policy"), "{e}");
    }

    #[test]
    fn budget_refuses_over_256_mib() {
        let c = validate(parse(&fixture_text()).unwrap()).unwrap();
        let sizes = pass_sizes(&c.scales(0), (256, 224), (1240, 1080));
        let bytes = target_bytes(&c.m.passes, &sizes);
        // p0: 256x224 half float x2 with mips; p1 512x448 half; p2 1240x1080 RGBA8.
        let mut p0 = 0;
        for l in 0..9 { p0 += (256usize >> l).max(1) * (224usize >> l).max(1) * 8; }
        assert_eq!(bytes, p0 * 2 + 512 * 448 * 8 + 1240 * 1080 * 4);
        assert!(check_budget(bytes).is_ok());
        let huge = pass_sizes(&c.scales(0), (4096, 4096), (4096, 4096));
        let big = target_bytes(&c.m.passes, &huge);
        assert!(big > BUDGET_BYTES);
        assert_eq!(check_budget(big), Err(KokoError::TooMuchMemory(big)));
        assert!(check_budget(BUDGET_BYTES).is_ok());
        // Old + new together (F5).
        let half = BUDGET_BYTES / 2;
        assert!(check_budget_with(half, half).is_ok());
        assert!(check_budget_with(half + 1, 0).is_ok());
        assert_eq!(check_budget_with(half + 1, half), Err(KokoError::OverBudgetWithCurrent { new: half + 1, current: half }));
        assert!(check_budget_with(usize::MAX, 1).is_err(), "no overflow");
    }
}
