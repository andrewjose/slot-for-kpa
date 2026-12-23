//! koko-aio chain runner, Mode S (plan section 2): koko renders inside the
//! picture rect; slot's own present (Pixel AA), bezel, power animation and
//! BFI stay as they are.
//!
//! State machine: `set_spec` loads the bundle (IO, no GL). The next draw with
//! a frame builds programs + chain (build-then-swap: a failing preset keeps
//! the previous koko look, or falls back to the builtin path), warms it up
//! and refuses a black output. Context loss: names are abandoned and the
//! chain is rebuilt from the copied spec after recovery.

mod caps;
mod chain;
mod error;
mod library;
pub(crate) mod manifest;
mod program;
mod samplers;
mod targets;
mod timer;
mod ubo;

pub use error::KokoError;

use caps::KokoCaps;
use chain::{ChainSpec, KokoChain};
use library::KokoLibrary;
use program::ProgramSet;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Instant;
use timer::GpuTimer;

/// Chain runs on the current frame before the first koko picture is shown
/// (hides koko's cold-start transient, plan 2.6 step 4).
pub const WARMUP_RUNS: u32 = 32;
/// Release builds check for GL_OUT_OF_MEMORY once per this many runs.
const OOM_CHECK_EVERY: u64 = 300;
/// Largest V accepted (plan 2.3 item 5), also capped by GL_MAX_TEXTURE_SIZE.
pub(crate) const MAX_V: u32 = 4096;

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

/// One shader parameter the bundle declares.
#[derive(Clone, Debug, PartialEq)]
pub struct KokoParamInfo {
    pub id: String,
    pub label: String,
    pub default: f32,
    pub min: f32,
    pub max: f32,
    pub step: f32,
}

/// The parameters of the bundle at `root`, in manifest order, without the
/// header lines. Reads the manifest only.
pub fn koko_params(root: &Path) -> Result<Vec<KokoParamInfo>, KokoError> {
    Ok(manifest::load(root)?.parameters.into_iter().filter(|p| !p.header)
        .map(|p| KokoParamInfo { step: p.step(), id: p.id, label: p.label,
            default: p.default, min: p.min, max: p.max })
        .collect())
}

/// What `preset` itself sets; every other parameter is at its default. Empty
/// for an unknown preset or an unreadable bundle. Reads the manifest only.
pub fn koko_preset_params(root: &Path, preset: &str) -> Vec<(String, f32)> {
    let Ok(m) = manifest::load(root) else { return Vec::new() };
    m.presets.into_iter().find(|p| p.id == preset)
        .map_or_else(Vec::new, |p| p.params.into_iter().collect())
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

impl KokoEvent {
    /// One Debug Log line (tag `shader`, plan 2.7 format; ratio = timing avg / baseline crtpi_ms).
    pub fn log_line(&self) -> String {
        let mib = |b: usize| b as f64 / (1024.0 * 1024.0);
        match self {
            KokoEvent::Applied { preset, compile_ms, build_ms, warm_ms, fbo_bytes, input, v } => format!(
                "koko applied preset={preset} in={}x{} V={}x{} compile_ms={compile_ms} build_ms={build_ms} warm_ms={warm_ms} fbo_mib={:.1}",
                input.0, input.1, v.0, v.1, mib(*fbo_bytes)),
            KokoEvent::Failed { preset, error } => format!("koko failed preset={preset}: {error}"),
            KokoEvent::Timing { preset, v, input, gpu_ms_avg, gpu_ms_p95, samples, cpu_submit_us } => format!(
                "koko timing preset={preset} V={}x{} in={}x{} gpu_ms avg={gpu_ms_avg:.2} p95={gpu_ms_p95:.2} n={samples} cpu_submit_us={cpu_submit_us}",
                v.0, v.1, input.0, input.1),
            KokoEvent::PassTiming { preset, v, ms } => {
                let list: Vec<String> = ms.iter().map(|m| format!("{m:.2}")).collect();
                format!("koko passes preset={preset} V={}x{} ms=[{}]", v.0, v.1, list.join(","))
            }
            KokoEvent::Baseline { v, crtpi_ms } => format!("koko baseline V={}x{} crtpi_ms={crtpi_ms:.2}", v.0, v.1),
            KokoEvent::NoTimer => "koko timing unavailable: no EXT_disjoint_timer_query (cpu_submit_us only)".to_string(),
            KokoEvent::Resized { input, v, fbo_bytes } => format!(
                "koko resized in={}x{} V={}x{} fbo_mib={:.1}", input.0, input.1, v.0, v.1, mib(*fbo_bytes)),
        }
    }
}

#[cfg(feature = "test-support")]
#[derive(Clone, Debug, Default, PartialEq)]
pub struct KokoStats {
    pub chain_runs: u64,
    pub programs_compiled: u32,
    pub program_ids: Vec<u32>,
    pub parity: usize,
}

// ---------------------------------------------------------------- GL errors

/// Clear stale GL errors (bounded: a lost context can report forever).
pub(crate) fn drain_errors() {
    for _ in 0..16 {
        if unsafe { gl::GetError() } == gl::NO_ERROR {
            break;
        }
    }
}

pub(crate) fn check() -> Result<(), KokoError> {
    let e = unsafe { gl::GetError() };
    if e == gl::NO_ERROR {
        return Ok(());
    }
    drain_errors();
    Err(KokoError::GlError(e))
}

// ------------------------------------------------------------------ runner

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
enum State {
    #[default]
    Off,
    /// Spec set, not built.
    Pending,
    Active,
    /// Until the spec changes.
    Failed,
}

pub(crate) struct KokoRunner {
    lib: Option<Arc<KokoLibrary>>,
    spec: Option<KokoSpec>,
    state: State,
    programs: Option<ProgramSet>,
    chain: Option<KokoChain>,
    caps: Option<KokoCaps>,
    timer: Option<GpuTimer>,
    events: Vec<KokoEvent>,
    /// FrameCount of the next new frame's run.
    frame_count: u32,
    /// The chain must run before the next present.
    dirty: bool,
    /// A game frame was uploaded since the spec was set (nothing to warm up on before).
    has_frame: bool,
    context_lost: bool,
    no_timer_sent: bool,
    runs: u64,
    canvas: (gl::types::GLuint, (u32, u32)),
    baseline_due: Option<(u32, u32)>,
    force_float: Option<bool>,
    force_timer: Option<bool>,
    programs_compiled: u32,
}

impl Default for KokoRunner {
    fn default() -> Self {
        KokoRunner {
            lib: None, spec: None, state: State::Off, programs: None, chain: None, caps: None, timer: None,
            events: Vec::new(), frame_count: 0, dirty: false, has_frame: false, context_lost: false,
            no_timer_sent: false, runs: 0, canvas: (0, (1, 1)), baseline_due: None, force_float: None,
            force_timer: None, programs_compiled: 0,
        }
    }
}

impl KokoRunner {
    fn preset_name(&self) -> String {
        self.spec.as_ref().map(|s| s.preset.clone()).unwrap_or_default()
    }

    fn fail(&mut self, error: KokoError) {
        let preset = self.preset_name();
        self.events.push(KokoEvent::Failed { preset, error });
    }

    /// Drop chain and programs (GL names deleted unless the context is lost).
    fn release(&mut self) {
        self.chain = None;
        self.programs = None;
        self.timer = None;
    }

    /// Set (or clear) the chain. IO happens here (manifest + GLSL, cached by
    /// root + manifest mtime); GL work waits for the next draw with a frame.
    pub(crate) fn set_spec(&mut self, spec: Option<KokoSpec>) {
        if self.spec == spec {
            return;
        }
        self.spec = spec;
        self.dirty = true;
        let Some(spec) = self.spec.clone() else {
            self.state = State::Off;
            self.release();
            return;
        };
        let cached = self.lib.as_ref().is_some_and(|l| {
            l.root == spec.root && l.mtime.is_some() && l.mtime == library::manifest_mtime(&spec.root)
        });
        if !cached {
            match KokoLibrary::load(&spec.root) {
                Ok(lib) => self.lib = Some(Arc::new(lib)),
                Err(e) => {
                    self.lib = None;
                    self.state = State::Failed;
                    self.release();
                    self.fail(e);
                    return;
                }
            }
        }
        let lib = self.lib.as_ref().expect("loaded");
        if lib.checked.preset(&spec.preset).is_none() {
            self.state = State::Failed;
            self.fail(KokoError::UnknownPreset(spec.preset.clone()));
            return;
        }
        // An Active chain keeps drawing until the new one is built (build-then-swap).
        self.state = State::Pending;
    }

    pub(crate) fn take_events(&mut self) -> Vec<KokoEvent> {
        std::mem::take(&mut self.events)
    }

    pub(crate) fn is_active(&self) -> bool {
        self.state == State::Active
    }

    /// True when `GamePass::draw` should try the koko path.
    pub(crate) fn wants_draw(&self) -> bool {
        matches!(self.state, State::Pending | State::Active) && !self.context_lost
    }

    /// A game upload: a new frame advances FrameCount, a redraw does not.
    pub(crate) fn on_upload(&mut self, new_frame: bool) {
        if new_frame && self.has_frame {
            self.frame_count = self.frame_count.wrapping_add(1);
        }
        self.has_frame = true;
        self.dirty = true;
    }

    /// The crt-pi baseline the caller should time now (V), at most once per Applied/Resized.
    pub(crate) fn take_baseline_request(&mut self) -> Option<(u32, u32)> {
        self.baseline_due.take()
    }

    pub(crate) fn begin_baseline(&mut self) -> bool {
        self.timer.as_mut().is_some_and(|t| t.begin_baseline())
    }

    pub(crate) fn end_baseline(&mut self, v: (u32, u32)) {
        if let Some(t) = self.timer.as_mut() {
            t.end_baseline(v);
        }
    }

    /// Build/resize/run as needed; `Some(output texture)` or `None` for the builtin path.
    pub(crate) fn prepare_and_run(
        &mut self,
        game: gl::types::GLuint,
        input: (u32, u32),
        v: (u32, u32),
        aspect: f32,
        canvas_fbo: gl::types::GLuint,
        canvas_size: (u32, u32),
    ) -> Option<gl::types::GLuint> {
        if self.context_lost || !matches!(self.state, State::Pending | State::Active) {
            return None;
        }
        self.canvas = (canvas_fbo, canvas_size);
        if !self.has_frame {
            return self.chain.as_ref().and_then(|c| c.output());
        }
        if self.state == State::Pending {
            match self.build(game, input, v, aspect) {
                Ok(()) => {}
                Err(e) => {
                    self.restore_canvas();
                    self.fail(e);
                    if self.chain.is_some() {
                        // The previous preset keeps its look until the spec changes.
                        self.state = State::Active;
                    } else {
                        self.state = State::Failed;
                        self.release();
                        return None;
                    }
                }
            }
        }
        if let Err(e) = self.fit_to(input, v, aspect) {
            self.restore_canvas();
            self.fail(e);
            self.state = State::Failed;
            self.release();
            return None;
        }
        if self.dirty {
            if let Err(e) = self.run_once(game) {
                self.fail(e);
                self.state = State::Failed;
                self.release();
                self.restore_canvas();
                return None;
            }
            self.dirty = false;
        }
        if let (Some(t), Some(c)) = (self.timer.as_mut(), self.chain.as_ref()) {
            let preset = self.spec.as_ref().map_or("", |s| s.preset.as_str());
            t.poll(preset, c.v, c.input, &mut self.events);
        }
        self.chain.as_ref().and_then(|c| c.output())
    }

    fn restore_canvas(&self) {
        unsafe {
            gl::BindFramebuffer(gl::FRAMEBUFFER, self.canvas.0);
            gl::Viewport(0, 0, self.canvas.1 .0 as i32, self.canvas.1 .1 as i32);
        }
    }

    fn run_once(&mut self, game: gl::types::GLuint) -> Result<(), KokoError> {
        let (Some(chain), Some(progs), Some(timer)) = (self.chain.as_mut(), self.programs.as_ref(), self.timer.as_mut()) else {
            return Ok(());
        };
        let started = Instant::now();
        chain.run(progs, game, self.frame_count, self.canvas, timer)?;
        timer.add_cpu(started.elapsed().as_micros() as u64);
        self.runs += 1;
        if !cfg!(any(debug_assertions, feature = "test-support")) && self.runs.is_multiple_of(OOM_CHECK_EVERY) {
            let e = unsafe { gl::GetError() };
            if e == gl::OUT_OF_MEMORY {
                return Err(KokoError::GlError(e));
            }
        }
        Ok(())
    }

    /// Reallocate targets on an input size or V change; reapply statics on an aspect change.
    fn fit_to(&mut self, input: (u32, u32), v: (u32, u32), aspect: f32) -> Result<(), KokoError> {
        // The chain's own library, never `self.lib`: after a failed switch to
        // another bundle `self.lib` is the new one while chain + programs are
        // still the old ones (review F1).
        let (Some(chain), Some(progs), Some(caps)) = (self.chain.as_mut(), self.programs.as_ref(), self.caps) else {
            return Ok(());
        };
        if !progs.is_from(&chain.lib) {
            return Err(KokoError::Manifest("internal: programs do not match the chain's bundle".into()));
        }
        if chain.input == input && chain.v == v {
            if chain.aspect != aspect {
                chain.aspect = aspect;
                chain.apply_statics(progs)?;
                self.dirty = true;
            }
            return Ok(());
        }
        check_v(v, caps.max_texture)?;
        let spec = ChainSpec { preset: chain.preset, values: chain.values.clone(), input, v, aspect, fps: chain.fps,
                               max_texture: caps.max_texture, progs, held_bytes: 0 };
        // The old chain goes first: two full chains at once only during a preset switch.
        self.chain = None;
        let mut fresh = KokoChain::new(spec)?;
        fresh.apply_statics(progs)?;
        check()?;
        let bytes = fresh.fbo_bytes;
        self.chain = Some(fresh);
        self.dirty = true;
        self.events.push(KokoEvent::Resized { input, v, fbo_bytes: bytes });
        if self.caps.is_some_and(|c| c.timer) {
            self.baseline_due = Some(v);
        }
        Ok(())
    }

    /// Plan 2.6 steps 1-6. The current chain (if any) is untouched until the swap.
    fn build(&mut self, game: gl::types::GLuint, input: (u32, u32), v: (u32, u32), aspect: f32) -> Result<(), KokoError> {
        drain_errors();
        let lib = self.lib.clone().ok_or_else(|| KokoError::Manifest("no bundle loaded".into()))?;
        let chk = &lib.checked;
        let spec = self.spec.clone().ok_or_else(|| KokoError::Manifest("no spec".into()))?;
        let preset = chk.preset(&spec.preset).ok_or_else(|| KokoError::UnknownPreset(spec.preset.clone()))?;
        let caps = match self.caps {
            Some(c) => c,
            None => {
                let c = KokoCaps::query(chk.units, self.force_float, self.force_timer)?;
                self.caps = Some(c);
                c
            }
        };
        check_v(v, caps.max_texture)?;
        let set = chk.m.presets[preset].glsl_set.clone();
        let reuse = self.programs.as_ref().is_some_and(|p| p.set == set && p.is_from(&lib));
        let started = Instant::now();
        let new_progs = if reuse {
            None
        } else {
            let p = ProgramSet::build(&lib, &set)?;
            self.programs_compiled += p.passes.len() as u32;
            Some(p)
        };
        let compile_ms = if reuse { 0 } else { started.elapsed().as_millis() as u32 };
        let progs: &ProgramSet = match &new_progs {
            Some(p) => p,
            None => self.programs.as_ref().expect("reuse"),
        };
        let built = Instant::now();
        let values = chk.resolve_values(preset, &spec.params);
        // The current chain stays alive until the swap: old + new must fit the budget (review F5).
        let held_bytes = self.chain.as_ref().map_or(0, |c| c.fbo_bytes);
        let cs = ChainSpec { preset, values, input, v, aspect, fps: spec.original_fps, max_texture: caps.max_texture, progs,
                             held_bytes };
        let attempt = (|| -> Result<(KokoChain, GpuTimer, u32, u32), KokoError> {
            let mut chain = KokoChain::new(cs)?;
            chain.apply_statics(progs)?;
            check()?;
            let build_ms = built.elapsed().as_millis() as u32;
            let warm = Instant::now();
            // Warm-up runs are not timed.
            let mut idle = GpuTimer::new(false, 0);
            for k in 0..WARMUP_RUNS {
                chain.run(progs, game, self.frame_count.wrapping_add(k), self.canvas, &mut idle)?;
            }
            check()?;
            chain.black_check(game, input)?;
            check()?;
            let warm_ms = warm.elapsed().as_millis() as u32;
            let timer = GpuTimer::new(caps.timer, chk.m.passes.len());
            Ok((chain, timer, build_ms, warm_ms))
        })();
        let (chain, timer, build_ms, warm_ms) = match attempt {
            Ok(x) => x,
            Err(e) => {
                // Reused programs got the new statics: give them back to the old chain.
                if reuse {
                    if let (Some(old), Some(p)) = (self.chain.as_mut(), self.programs.as_ref()) {
                        // Same library (reuse): cannot mismatch; an error would only skip the restore.
                        let _ = old.apply_statics(p);
                    }
                }
                drop(new_progs);
                drain_errors();
                return Err(e);
            }
        };
        // Swap.
        self.frame_count = self.frame_count.wrapping_add(WARMUP_RUNS);
        self.runs += WARMUP_RUNS as u64;
        self.chain = None;
        if let Some(p) = new_progs {
            self.programs = Some(p);
        }
        let fbo_bytes = chain.fbo_bytes;
        let timer_on = timer.enabled;
        self.chain = Some(chain);
        self.timer = Some(timer);
        self.state = State::Active;
        self.dirty = true;
        self.restore_canvas();
        self.events.push(KokoEvent::Applied { preset: spec.preset.clone(), compile_ms, build_ms, warm_ms, fbo_bytes, input, v });
        if timer_on {
            self.baseline_due = Some(v);
        } else if !self.no_timer_sent {
            self.no_timer_sent = true;
            self.events.push(KokoEvent::NoTimer);
        }
        Ok(())
    }

    pub(crate) fn abandon(&mut self) {
        self.context_lost = true;
        if let Some(c) = self.chain.as_mut() {
            c.abandon();
        }
        if let Some(p) = self.programs.as_mut() {
            p.abandon();
        }
        if let Some(t) = self.timer.as_mut() {
            t.abandon();
        }
        self.caps = None;
    }

    /// Copy the settings of `old` into a fresh runner after a context loss (no GL).
    pub(crate) fn restore_from(&mut self, old: &KokoRunner) {
        self.spec = old.spec.clone();
        self.lib = old.lib.clone();
        self.frame_count = old.frame_count;
        self.force_float = old.force_float;
        self.force_timer = old.force_timer;
        self.no_timer_sent = old.no_timer_sent;
        self.programs_compiled = old.programs_compiled;
        self.runs = old.runs;
        self.state = if self.spec.is_some() && self.lib.is_some() { State::Pending } else { State::Off };
        self.has_frame = false;
        self.dirty = true;
    }

    /// CPU memory kept across a context loss (the loaded GLSL).
    pub(crate) fn cpu_bytes(&self) -> usize {
        self.lib.as_ref().map_or(0, |l| l.bytes)
    }

    #[cfg(feature = "test-support")]
    pub(crate) fn stats(&self) -> KokoStats {
        KokoStats {
            chain_runs: self.runs,
            programs_compiled: self.programs_compiled,
            program_ids: self.programs.as_ref().map(|p| p.ids()).unwrap_or_default(),
            parity: self.chain.as_ref().map_or(0, |c| c.parity),
        }
    }

    #[cfg(feature = "test-support")]
    pub(crate) fn force_caps(&mut self, float_targets: Option<bool>, timer: Option<bool>) {
        self.force_float = float_targets;
        self.force_timer = timer;
        self.caps = None;
    }

    #[cfg(feature = "test-support")]
    pub(crate) fn read_output(&self) -> Option<(u32, u32, Vec<u8>)> {
        let out = self.chain.as_ref()?.read_output();
        self.restore_canvas();
        out
    }
}

/// V must be 1..=min(MAX_V, GL_MAX_TEXTURE_SIZE).
fn check_v(v: (u32, u32), max_texture: u32) -> Result<(), KokoError> {
    let max = MAX_V.min(max_texture.max(1));
    if v.0 == 0 || v.1 == 0 || v.0 > max || v.1 > max {
        return Err(KokoError::TooBig { w: v.0, h: v.1, max });
    }
    Ok(())
}

impl Drop for KokoRunner {
    fn drop(&mut self) {
        if self.context_lost {
            self.abandon();
        }
        // chain / programs / timer delete their names in their own Drop unless abandoned.
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/koko-mini")
    }

    #[test]
    fn parameters_and_preset_values_come_from_the_manifest() {
        let params = koko_params(&fixture()).unwrap();
        assert_eq!(params[0].id, "PARAM_A");
        assert_eq!((params[1].id.as_str(), params[1].default, params[1].min, params[1].max, params[1].step),
            ("PARAM_B", 1.0, 0.0, 2.0, 0.1));
        assert_eq!(koko_preset_params(&fixture(), "light"), [("PARAM_A".to_string(), 0.25)]);
        assert!(koko_preset_params(&fixture(), "bare").is_empty());
        assert!(koko_preset_params(&fixture(), "nope").is_empty());
        assert!(koko_params(Path::new("/nonexistent/koko")).is_err());
        assert!(koko_preset_params(Path::new("/nonexistent/koko"), "light").is_empty());
    }

    #[test]
    fn koko_presets_lists_fixture_in_order() {
        let list = koko_presets(&fixture()).unwrap();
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
    fn a_missing_bundle_fails_once_at_set_spec() {
        let mut r = KokoRunner::default();
        let spec = KokoSpec { root: "/nonexistent/koko".into(), preset: "light".into(), params: vec![], original_fps: 60.0 };
        r.set_spec(Some(spec.clone()));
        assert!(!r.wants_draw());
        assert_eq!(r.prepare_and_run(0, (1, 1), (1, 1), 1.0, 0, (1, 1)), None);
        r.set_spec(Some(spec));
        let ev = r.take_events();
        assert_eq!(ev.len(), 1);
        assert!(matches!(&ev[0], KokoEvent::Failed { error: KokoError::Io { .. }, .. }));
        assert!(r.take_events().is_empty());
    }

    #[test]
    fn unknown_preset_fails_without_gl() {
        let mut r = KokoRunner::default();
        r.set_spec(Some(KokoSpec { root: fixture(), preset: "nope".into(), params: vec![], original_fps: 60.0 }));
        assert!(!r.wants_draw());
        assert!(matches!(&r.take_events()[..], [KokoEvent::Failed { error: KokoError::UnknownPreset(p), .. }] if p == "nope"));
        r.set_spec(Some(KokoSpec { root: fixture(), preset: "light".into(), params: vec![], original_fps: 60.0 }));
        assert!(r.wants_draw());
        assert!(r.cpu_bytes() > 3000);
        r.set_spec(None);
        assert!(!r.wants_draw());
    }

    #[test]
    fn frame_count_counts_new_frames_only() {
        let mut r = KokoRunner::default();
        r.on_upload(true);
        assert_eq!(r.frame_count, 0, "the first frame is FrameCount 0");
        r.on_upload(true);
        r.on_upload(false);
        r.on_upload(false);
        assert_eq!(r.frame_count, 1);
        r.on_upload(true);
        assert_eq!(r.frame_count, 2);
    }

    #[test]
    fn v_limits() {
        assert!(check_v((1240, 1080), 8192).is_ok());
        assert_eq!(check_v((5000, 1080), 8192), Err(KokoError::TooBig { w: 5000, h: 1080, max: 4096 }));
        assert_eq!(check_v((3000, 1080), 2048), Err(KokoError::TooBig { w: 3000, h: 1080, max: 2048 }));
        assert!(check_v((0, 10), 8192).is_err());
    }

    #[test]
    fn log_lines_are_single_lines() {
        let e = KokoEvent::Applied { preset: "slotmask".into(), compile_ms: 1, build_ms: 2, warm_ms: 3, fbo_bytes: 32 << 20, input: (256, 224), v: (1240, 1080) };
        assert_eq!(e.log_line(), "koko applied preset=slotmask in=256x224 V=1240x1080 compile_ms=1 build_ms=2 warm_ms=3 fbo_mib=32.0");
        let e = KokoEvent::Failed { preset: "x".into(), error: KokoError::Compile { pass: "p".into(), stage: "vertex", log: "a | b".into() } };
        assert!(!e.log_line().contains('\n'));
        let e = KokoEvent::PassTiming { preset: "x".into(), v: (1, 2), ms: vec![0.5, 1.25] };
        assert_eq!(e.log_line(), "koko passes preset=x V=1x2 ms=[0.50,1.25]");
    }
}
