//! Errors of the koko-aio chain runner (plan 2.1).

use std::fmt;

#[derive(Clone, Debug, PartialEq)]
pub enum KokoError {
    Io { path: String, msg: String },
    Manifest(String),
    UnknownPreset(String),
    NeedsEs3,
    NoFloatTargets,
    MissingGlFunction(&'static str),
    TooFewTextureUnits { need: u32, have: i32 },
    Compile { pass: String, stage: &'static str, log: String },
    Link { pass: String, log: String },
    Layout { pass: String, member: String, msg: String },
    UnknownUniform { pass: String, name: String },
    Fbo { pass: String, status: u32 },
    TooBig { w: u32, h: u32, max: u32 },
    TooMuchMemory(usize),
    /// The new chain fits alone, but not next to the current one (build-then-swap).
    OverBudgetWithCurrent { new: usize, current: usize },
    GlError(u32),
    BlackOutput,
}

impl fmt::Display for KokoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            KokoError::Io { path, msg } => write!(f, "io error on {path}: {msg}"),
            KokoError::Manifest(m) => write!(f, "manifest: {m}"),
            KokoError::UnknownPreset(p) => write!(f, "unknown preset {p}"),
            KokoError::NeedsEs3 => write!(f, "needs OpenGL ES 3"),
            KokoError::NoFloatTargets => write!(f, "no float render targets"),
            KokoError::MissingGlFunction(n) => write!(f, "missing GL function {n}"),
            KokoError::TooFewTextureUnits { need, have } => {
                write!(f, "too few texture units: need {need}, have {have}")
            }
            KokoError::Compile { pass, stage, log } => write!(f, "compile {pass} {stage}: {log}"),
            KokoError::Link { pass, log } => write!(f, "link {pass}: {log}"),
            KokoError::Layout { pass, member, msg } => write!(f, "layout {pass} {member}: {msg}"),
            KokoError::UnknownUniform { pass, name } => write!(f, "unknown uniform {name} in {pass}"),
            KokoError::Fbo { pass, status } => write!(f, "framebuffer {pass} incomplete (0x{status:x})"),
            KokoError::TooBig { w, h, max } => write!(f, "target {w}x{h} exceeds {max}"),
            KokoError::TooMuchMemory(b) => write!(f, "targets need {b} bytes, over the budget"),
            KokoError::OverBudgetWithCurrent { new, current } => {
                let mib = |b: usize| b as f64 / (1024.0 * 1024.0);
                write!(f, "targets need {:.1} MiB while the current preset still holds {:.1} MiB: over the {} MiB budget \
                           (keeping the current preset; switch to a builtin shader first, or lower the screen size)",
                       mib(*new), mib(*current), super::manifest::BUDGET_BYTES >> 20)
            }
            KokoError::GlError(e) => write!(f, "GL error 0x{e:x}"),
            KokoError::BlackOutput => write!(f, "chain output is black"),
        }
    }
}

impl std::error::Error for KokoError {}
