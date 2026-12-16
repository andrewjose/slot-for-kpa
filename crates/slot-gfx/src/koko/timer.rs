//! GPU timing (plan 2.7): EXT_disjoint_timer_query around every 30th chain
//! run (never blocking: results are polled on later frames), one run timed
//! pass by pass every 10 s, the crt-pi baseline query, plus CPU submit time.

use super::KokoEvent;
use gl::types::GLuint;
use std::time::{Duration, Instant};

const GPU_DISJOINT_EXT: u32 = 0x8FBB;
const RING: usize = 4;
const SAMPLES: usize = 64;
pub(crate) const EVERY_NTH_RUN: u64 = 30;
pub(crate) const TIMING_PERIOD: Duration = Duration::from_secs(5);
pub(crate) const PASS_PERIOD: Duration = Duration::from_secs(10);
pub(crate) const BASELINE_DRAWS: u32 = 8;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Mode {
    Off,
    Whole(usize),
    PerPass,
}

pub(crate) struct GpuTimer {
    pub enabled: bool,
    queries: [GLuint; RING],
    busy: [bool; RING],
    pass_queries: Vec<GLuint>,
    pass_pending: bool,
    baseline_query: GLuint,
    baseline_pending: Option<(u32, u32)>,
    runs: u64,
    gpu: [f32; SAMPLES],
    gpu_len: usize,
    gpu_at: usize,
    gpu_n: u32,
    cpu_us_sum: u64,
    cpu_n: u32,
    since: Instant,
    last_pass: Option<Instant>,
    lost: bool,
}

impl GpuTimer {
    /// `enabled` from the caps; the names are made here and checked with one
    /// empty query (a driver that lists the extension but rejects
    /// TIME_ELAPSED on the core entry point turns timing off, no error left).
    pub fn new(enabled: bool, passes: usize) -> Self {
        let mut t = GpuTimer {
            enabled, queries: [0; RING], busy: [false; RING], pass_queries: vec![0; passes], pass_pending: false,
            baseline_query: 0, baseline_pending: None, runs: 0, gpu: [0.0; SAMPLES], gpu_len: 0, gpu_at: 0, gpu_n: 0,
            cpu_us_sum: 0, cpu_n: 0, since: Instant::now(), last_pass: None, lost: false,
        };
        if !enabled {
            return t;
        }
        unsafe {
            super::drain_errors();
            gl::GenQueries(RING as i32, t.queries.as_mut_ptr());
            if passes > 0 {
                gl::GenQueries(passes as i32, t.pass_queries.as_mut_ptr());
            }
            gl::GenQueries(1, &mut t.baseline_query);
            gl::BeginQuery(gl::TIME_ELAPSED, t.queries[0]);
            gl::EndQuery(gl::TIME_ELAPSED);
            let mut disjoint = 0;
            gl::GetIntegerv(GPU_DISJOINT_EXT, &mut disjoint);
            if gl::GetError() != gl::NO_ERROR {
                super::drain_errors();
                t.delete();
                t.enabled = false;
                return t;
            }
        }
        t
    }

    /// Called at the start of every run.
    pub fn plan(&mut self) -> Mode {
        self.runs += 1;
        if !self.enabled {
            return Mode::Off;
        }
        let pass_due = !self.pass_pending && !self.pass_queries.is_empty()
            && self.last_pass.map_or(self.runs > EVERY_NTH_RUN, |t| t.elapsed() >= PASS_PERIOD);
        if pass_due {
            return Mode::PerPass;
        }
        if self.runs.is_multiple_of(EVERY_NTH_RUN) {
            if let Some(slot) = (0..RING).find(|k| !self.busy[*k]) {
                return Mode::Whole(slot);
            }
        }
        Mode::Off
    }

    pub fn begin_whole(&mut self, slot: usize) {
        unsafe { gl::BeginQuery(gl::TIME_ELAPSED, self.queries[slot]) };
    }

    pub fn end_whole(&mut self, slot: usize) {
        unsafe { gl::EndQuery(gl::TIME_ELAPSED) };
        self.busy[slot] = true;
    }

    pub fn begin_pass(&mut self, i: usize) {
        // A timer sized for another pass count skips the pass instead of panicking.
        if let Some(&q) = self.pass_queries.get(i) {
            unsafe { gl::BeginQuery(gl::TIME_ELAPSED, q) };
        }
    }

    pub fn end_pass(&mut self, i: usize) {
        if i >= self.pass_queries.len() {
            return;
        }
        unsafe { gl::EndQuery(gl::TIME_ELAPSED) };
        if i + 1 == self.pass_queries.len() {
            self.pass_pending = true;
            self.last_pass = Some(Instant::now());
        }
    }

    pub fn add_cpu(&mut self, us: u64) {
        self.cpu_us_sum = self.cpu_us_sum.saturating_add(us);
        self.cpu_n = self.cpu_n.saturating_add(1);
    }

    /// The crt-pi baseline: bracket `BASELINE_DRAWS` draws.
    pub fn begin_baseline(&mut self) -> bool {
        if !self.enabled || self.baseline_pending.is_some() {
            return false;
        }
        unsafe { gl::BeginQuery(gl::TIME_ELAPSED, self.baseline_query) };
        true
    }

    pub fn end_baseline(&mut self, v: (u32, u32)) {
        unsafe { gl::EndQuery(gl::TIME_ELAPSED) };
        self.baseline_pending = Some(v);
    }

    fn ready(q: GLuint) -> Option<u32> {
        unsafe {
            let mut avail = 0;
            gl::GetQueryObjectuiv(q, gl::QUERY_RESULT_AVAILABLE, &mut avail);
            if avail == 0 {
                return None;
            }
            let mut ns = 0;
            gl::GetQueryObjectuiv(q, gl::QUERY_RESULT, &mut ns);
            Some(ns)
        }
    }

    fn disjoint() -> bool {
        let mut d = 0;
        unsafe { gl::GetIntegerv(GPU_DISJOINT_EXT, &mut d) };
        d != 0
    }

    /// Collect finished queries (never waits) and queue due events.
    pub fn poll(&mut self, preset: &str, v: (u32, u32), input: (u32, u32), events: &mut Vec<KokoEvent>) {
        if self.enabled {
            let mut got = [None; RING];
            #[allow(clippy::needless_range_loop)]
            for k in 0..RING {
                if self.busy[k] {
                    if let Some(ns) = Self::ready(self.queries[k]) {
                        self.busy[k] = false;
                        got[k] = Some(ns);
                    }
                }
            }
            let mut pass_ms = None;
            if self.pass_pending {
                if let Some(&last) = self.pass_queries.last() {
                    if Self::ready(last).is_some() {
                        self.pass_pending = false;
                        let ms: Vec<f32> = self.pass_queries.iter()
                            .map(|q| Self::ready(*q).map_or(f32::NAN, |ns| ns as f32 / 1e6)).collect();
                        pass_ms = Some(ms);
                    }
                }
            }
            let mut baseline = None;
            if let Some(bv) = self.baseline_pending {
                if let Some(ns) = Self::ready(self.baseline_query) {
                    self.baseline_pending = None;
                    baseline = Some((bv, ns));
                }
            }
            let any = got.iter().any(Option::is_some) || pass_ms.is_some() || baseline.is_some();
            // GPU_DISJOINT_EXT: a frequency change or similar made the results unreliable.
            if any && !Self::disjoint() {
                for ns in got.into_iter().flatten() {
                    self.gpu[self.gpu_at] = ns as f32 / 1e6;
                    self.gpu_at = (self.gpu_at + 1) % SAMPLES;
                    self.gpu_len = (self.gpu_len + 1).min(SAMPLES);
                    self.gpu_n += 1;
                }
                if let Some(ms) = pass_ms {
                    events.push(KokoEvent::PassTiming { preset: preset.to_string(), v, ms });
                }
                if let Some((bv, ns)) = baseline {
                    events.push(KokoEvent::Baseline { v: bv, crtpi_ms: ns as f32 / 1e6 / BASELINE_DRAWS as f32 });
                }
            }
        }
        if self.since.elapsed() >= TIMING_PERIOD && (self.gpu_n > 0 || (!self.enabled && self.cpu_n > 0)) {
            let (avg, p95) = self.stats();
            let cpu = if self.cpu_n > 0 { (self.cpu_us_sum / self.cpu_n as u64).min(u32::MAX as u64) as u32 } else { 0 };
            events.push(KokoEvent::Timing { preset: preset.to_string(), v, input, gpu_ms_avg: avg, gpu_ms_p95: p95,
                                            samples: self.gpu_n, cpu_submit_us: cpu });
            self.gpu_n = 0;
            self.cpu_us_sum = 0;
            self.cpu_n = 0;
            self.since = Instant::now();
        }
    }

    /// Average and p95 over the sample ring (no allocation); NaN without samples.
    fn stats(&self) -> (f32, f32) {
        if self.gpu_len == 0 {
            return (f32::NAN, f32::NAN);
        }
        let mut s = [0.0f32; SAMPLES];
        s[..self.gpu_len].copy_from_slice(&self.gpu[..self.gpu_len]);
        let s = &mut s[..self.gpu_len];
        s.sort_by(|a, b| a.total_cmp(b));
        let avg = s.iter().sum::<f32>() / s.len() as f32;
        let k = ((s.len() as f32 * 0.95).ceil() as usize).clamp(1, s.len()) - 1;
        (avg, s[k])
    }

    pub fn abandon(&mut self) {
        self.lost = true;
    }

    fn delete(&mut self) {
        unsafe {
            for q in self.queries.iter().chain(self.pass_queries.iter()).chain(std::iter::once(&self.baseline_query)) {
                if *q != 0 {
                    gl::DeleteQueries(1, q);
                }
            }
        }
        self.queries = [0; RING];
        self.pass_queries.iter_mut().for_each(|q| *q = 0);
        self.baseline_query = 0;
    }
}

impl Drop for GpuTimer {
    fn drop(&mut self) {
        if !self.lost && self.enabled {
            self.delete();
        }
    }
}
