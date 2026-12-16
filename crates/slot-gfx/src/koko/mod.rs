//! koko-aio chain runner, Mode S. API skeleton (task T0): the public types
//! and a `KokoRunner` stub. The real build/run state machine is T2.

mod error;
mod manifest;

pub use error::KokoError;

use std::path::{Path, PathBuf};

/// Preset to run, plus overrides.
#[derive(Clone, Debug, PartialEq)]
pub struct KokoSpec {
    pub root: PathBuf,
    pub preset: String,
    pub params: Vec<(String, f32)>,
    pub original_fps: f32,
}

#[derive(Clone, Debug, PartialEq)]
pub struct KokoPresetInfo {
    pub id: String,
    pub title: String,
    pub cost_hint: Option<f32>,
}

/// Presets of the bundle at `root`, in manifest order. Reads the manifest only.
pub fn koko_presets(root: &Path) -> Result<Vec<KokoPresetInfo>, KokoError> {
    let m = manifest::load(root)?;
    Ok(m
        .presets
        .into_iter()
        .map(|p| KokoPresetInfo { id: p.id, title: p.title, cost_hint: p.llvmpipe_x_crtpi_mode_s })
        .collect())
}

#[derive(Clone, Debug, PartialEq)]
pub enum KokoEvent {
    Applied { preset: String, compile_ms: u32, build_ms: u32, warm_ms: u32, fbo_bytes: usize, input: (u32, u32), v: (u32, u32) },
    Failed { preset: String, error: KokoError },
    Timing { preset: String, v: (u32, u32), input: (u32, u32), gpu_ms_avg: f32, gpu_ms_p95: f32, samples: u32, cpu_submit_us: u32 },
    PassTiming { preset: String, v: (u32, u32), ms: Vec<f32> },
    Baseline { v: (u32, u32), crtpi_ms: f32 },
    NoTimer,
    Resized { input: (u32, u32), v: (u32, u32), fbo_bytes: usize },
}

#[cfg(feature = "test-support")]
#[derive(Clone, Debug, Default, PartialEq)]
pub struct KokoStats {
    pub chain_runs: u64,
    pub programs_compiled: u32,
    pub program_ids: Vec<u32>,
    pub parity: usize,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
enum State {
    #[default]
    Off,
    /// Spec set, not built.
    Pending,
    #[allow(dead_code)]
    Active,
    /// Until the spec changes.
    Failed,
}

/// Stub: never renders. Queues `Failed(Manifest("not built yet"))` once per spec.
#[derive(Default)]
pub(crate) struct KokoRunner {
    spec: Option<KokoSpec>,
    state: State,
    events: Vec<KokoEvent>,
    frame_count: u32,
    dirty: bool,
    context_lost: bool,
}

impl KokoRunner {
    pub(crate) fn set_spec(&mut self, spec: Option<KokoSpec>) {
        if self.spec == spec {
            return;
        }
        self.state = if spec.is_some() { State::Pending } else { State::Off };
        self.spec = spec;
        self.dirty = true;
    }

    pub(crate) fn take_events(&mut self) -> Vec<KokoEvent> {
        std::mem::take(&mut self.events)
    }

    pub(crate) fn is_active(&self) -> bool {
        self.state == State::Active
    }

    /// True when `GamePass::draw` should try the koko path.
    pub(crate) fn wants_draw(&self) -> bool {
        matches!(self.state, State::Pending | State::Active)
    }

    pub(crate) fn on_upload(&mut self, new_frame: bool) {
        if new_frame {
            self.frame_count = self.frame_count.wrapping_add(1);
        }
        self.dirty = true;
    }

    /// Build/resize/run as needed; `Some(output texture)` or `None` for the builtin path.
    pub(crate) fn prepare_and_run(
        &mut self,
        _game: gl::types::GLuint,
        _input: (u32, u32),
        _v: (u32, u32),
        _aspect: f32,
        _canvas_fbo: gl::types::GLuint,
        _canvas_size: (u32, u32),
    ) -> Option<gl::types::GLuint> {
        if self.state == State::Pending {
            self.state = State::Failed;
            let preset = self.spec.as_ref().map(|s| s.preset.clone()).unwrap_or_default();
            self.events.push(KokoEvent::Failed { preset, error: KokoError::Manifest("not built yet".into()) });
        }
        None
    }

    pub(crate) fn abandon(&mut self) {
        self.context_lost = true;
    }

    /// Copy the settings of `old` into a fresh runner after a context loss (no GL).
    pub(crate) fn restore_from(&mut self, old: &KokoRunner) {
        self.spec = old.spec.clone();
        self.frame_count = old.frame_count;
        self.state = if self.spec.is_some() { State::Pending } else { State::Off };
        self.dirty = true;
    }

    pub(crate) fn cpu_bytes(&self) -> usize {
        0
    }

    #[cfg(feature = "test-support")]
    pub(crate) fn stats(&self) -> KokoStats {
        KokoStats::default()
    }
}

impl Drop for KokoRunner {
    fn drop(&mut self) {
        // Nothing owned on the GPU yet; T2 deletes names here unless `context_lost`.
        let _ = self.context_lost;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn koko_presets_lists_fixture_in_order() {
        let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/koko-mini");
        let list = koko_presets(&root).unwrap();
        let ids: Vec<&str> = list.iter().map(|p| p.id.as_str()).collect();
        assert_eq!(ids, ["light", "bare", "mini-nofb"]);
        assert_eq!(list[0].title, "koko Light");
        assert_eq!(list[0].cost_hint, Some(3.5));
        assert_eq!(list[1].cost_hint, None);
    }

    #[test]
    fn missing_root_is_an_io_error() {
        assert!(matches!(koko_presets(Path::new("/nonexistent/koko")), Err(KokoError::Io { .. })));
    }

    #[test]
    fn stub_fails_once_per_spec() {
        let mut r = KokoRunner::default();
        let spec = KokoSpec { root: "x".into(), preset: "light".into(), params: vec![], original_fps: 60.0 };
        r.set_spec(Some(spec));
        assert!(r.wants_draw());
        assert_eq!(r.prepare_and_run(0, (1, 1), (1, 1), 1.0, 0, (1, 1)), None);
        assert_eq!(r.prepare_and_run(0, (1, 1), (1, 1), 1.0, 0, (1, 1)), None);
        let ev = r.take_events();
        assert_eq!(ev.len(), 1);
        assert!(matches!(&ev[0], KokoEvent::Failed { error: KokoError::Manifest(m), .. } if m == "not built yet"));
        assert!(!r.wants_draw());
        assert!(r.take_events().is_empty());
    }
}
