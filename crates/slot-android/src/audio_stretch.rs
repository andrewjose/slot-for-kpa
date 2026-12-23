//! Fast Forward audio: slot's own time compressor (WSOLA), for devices where
//! Android refuses its pitch-preserving stretch. See docs/ff-audio-stretch.md.
//!
//! Interleaved stereo `i16` in and out. Every `hop` output frames are one
//! overlap-add step of a Hann window (two hops long, so the windows sum to one)
//! taken from `hop * speed` further along the input. Within +/-5 ms of that
//! nominal place the segment that best continues the previous one is chosen, on
//! a mono copy, which keeps the waveform in phase and so keeps the pitch.
//! All buffers are sized once, by `new`.

pub(crate) const MIN_SPEED: f64 = 1.25;
pub(crate) const MAX_SPEED: f64 = 6.0;

/// The search runs on every `DECIMATE`th mono value, then is refined.
const DECIMATE: usize = 4;

pub(crate) struct Stretcher {
    /// As asked for, so a caller that compares it builds only one.
    rate: u32,
    /// Output frames per step; the window is twice this.
    hop: usize,
    /// Search distance in frames, either way.
    search: usize,
    /// Rising half of the Hann window; the falling half is `1 - rise`.
    rise: Vec<f32>,
    /// Buffered input, interleaved. Its capacity never changes.
    input: Vec<i16>,
    /// A left sample whose right sample has not arrived yet.
    half: Option<i16>,
    /// Nominal start of the next segment, in frames from `input[0]`.
    nominal: f64,
    /// Where the previous segment would have carried on, once there is one.
    follow: Option<usize>,
    /// Faded-out second half of the previous segment.
    tail: Vec<f32>,
    target: Vec<i32>,
    region: Vec<i32>,
}

impl Stretcher {
    pub(crate) fn new(asked: u32) -> Self {
        let rate = asked.clamp(8_000, 192_000);
        // About 20 ms of window, a multiple of the decimation on both halves.
        let hop = (rate as usize / 100).div_ceil(DECIMATE) * DECIMATE;
        let search = (rate as usize / 200).div_ceil(DECIMATE) * DECIMATE;
        let rise = (0..hop)
            .map(|n| 0.5 - 0.5 * (std::f32::consts::PI * n as f32 / hop as f32).cos())
            .collect();
        // What must be buffered at once is at most `MAX_SPEED` hops behind the
        // nominal place plus a window and two searches beyond it.
        let frames = (MAX_SPEED as usize + 6) * hop + 4 * search;
        Self {
            rate: asked,
            hop,
            search,
            rise,
            input: Vec::with_capacity(frames * 2),
            half: None,
            nominal: 0.0,
            follow: None,
            tail: vec![0.0; hop * 2],
            target: Vec::with_capacity(hop / DECIMATE),
            region: Vec::with_capacity((2 * search + hop) / DECIMATE),
        }
    }

    pub(crate) fn rate(&self) -> u32 {
        self.rate
    }

    /// Forget all buffered sound.
    pub(crate) fn reset(&mut self) {
        self.input.clear();
        self.half = None;
        self.nominal = 0.0;
        self.follow = None;
        self.tail.fill(0.0);
    }

    /// Append the compressed form of `samples` to `out`. What does not yet fill
    /// a step is kept for the next call.
    pub(crate) fn process(&mut self, samples: &[i16], speed: f32, out: &mut Vec<i16>) {
        let speed = f64::from(speed).clamp(MIN_SPEED, MAX_SPEED);
        let mut rest = samples;
        if let Some(left) = self.half {
            let Some((&right, after)) = rest.split_first() else { return };
            self.half = None;
            rest = after;
            self.push(&[left, right], speed, out);
        }
        if rest.len() % 2 == 1 {
            self.half = rest.last().copied();
            rest = &rest[..rest.len() - 1];
        }
        self.push(rest, speed, out);
    }

    /// Whole frames only.
    fn push(&mut self, mut rest: &[i16], speed: f64, out: &mut Vec<i16>) {
        while !rest.is_empty() {
            let room = self.input.capacity() - self.input.len();
            let take = room.min(rest.len());
            self.input.extend_from_slice(&rest[..take]);
            rest = &rest[take..];
            while self.step(speed, out) {}
            self.compact();
        }
    }

    /// Drop the frames no later step can read.
    fn compact(&mut self) {
        let low = (self.nominal as usize).saturating_sub(self.search);
        let keep = self.follow.map_or(low, |follow| follow.min(low));
        let keep = keep.min(self.input.len() / 2);
        if keep == 0 {
            return;
        }
        self.input.copy_within(keep * 2.., 0);
        self.input.truncate(self.input.len() - keep * 2);
        self.nominal -= keep as f64;
        if let Some(follow) = self.follow.as_mut() {
            *follow -= keep;
        }
    }

    fn mono(&self, frame: usize) -> i32 {
        i32::from(self.input[frame * 2]) + i32::from(self.input[frame * 2 + 1])
    }

    fn step(&mut self, speed: f64, out: &mut Vec<i16>) -> bool {
        let hop = self.hop;
        let frames = self.input.len() / 2;
        let at = self.nominal.round() as usize;
        if at + self.search + 2 * hop > frames || self.follow.is_some_and(|f| f + hop > frames) {
            return false;
        }
        let start = match self.follow {
            Some(follow) => self.best(follow, at),
            None => at,
        };
        for n in 0..hop {
            let rise = if self.follow.is_some() { self.rise[n] } else { 1.0 };
            for channel in 0..2 {
                let new = f32::from(self.input[(start + n) * 2 + channel]) * rise;
                let mixed = self.tail[n * 2 + channel] + new;
                out.push(mixed.round().clamp(-32768.0, 32767.0) as i16);
                self.tail[n * 2 + channel] =
                    f32::from(self.input[(start + hop + n) * 2 + channel]) * (1.0 - self.rise[n]);
            }
        }
        self.follow = Some(start + hop);
        self.nominal += hop as f64 * speed;
        true
    }

    /// The start near `at` whose first hop looks most like the one at `follow`.
    fn best(&mut self, follow: usize, at: usize) -> usize {
        let low = at.saturating_sub(self.search);
        let high = at + self.search;
        let block = |s: &Self, first: usize| (0..DECIMATE).map(|i| s.mono(first + i)).sum::<i32>() / 4;
        self.target.clear();
        for k in 0..self.hop / DECIMATE {
            let value = block(self, follow + k * DECIMATE);
            self.target.push(value);
        }
        self.region.clear();
        for k in 0..(high - low + self.hop) / DECIMATE {
            let value = block(self, low + k * DECIMATE);
            self.region.push(value);
        }
        // Start from the nominal place, so silence and ties stay on time.
        let home = (at - low) / DECIMATE;
        let score = |j: usize| {
            likeness(self.target.iter().copied().zip(self.region[j..].iter().copied()))
        };
        let mut coarse = (home, score(home));
        for j in 0..=self.region.len() - self.target.len() {
            let value = score(j);
            if value > coarse.1 {
                coarse = (j, value);
            }
        }
        let middle = low + coarse.0 * DECIMATE;
        let fine = |start: usize| {
            likeness((0..self.hop).step_by(2).map(|n| (self.mono(follow + n), self.mono(start + n))))
        };
        let mut chosen = (middle, fine(middle));
        for start in middle.saturating_sub(DECIMATE - 1).max(low)..=(middle + DECIMATE - 1).min(high) {
            let value = fine(start);
            if value > chosen.1 {
                chosen = (start, value);
            }
        }
        chosen.0
    }
}

/// Correlation over the candidate's loudness, keeping its sign (no `sqrt`).
fn likeness(pairs: impl Iterator<Item = (i32, i32)>) -> f64 {
    let (mut dot, mut energy) = (0i64, 0i64);
    for (a, b) in pairs {
        dot += i64::from(a) * i64::from(b);
        energy += i64::from(b) * i64::from(b);
    }
    if energy == 0 {
        return 0.0;
    }
    let dot = dot as f64;
    dot * dot.abs() / energy as f64
}

/// Two times within a second that stretched sound did not fit the queue: the
/// device cannot keep up and Kotlin should go back to the raised pitch.
#[derive(Default)]
pub(crate) struct Overrun {
    last_ms: Option<u64>,
}

impl Overrun {
    pub(crate) fn note(&mut self, now_ms: u64) -> bool {
        let twice = self.last_ms.is_some_and(|last| now_ms.saturating_sub(last) <= 1000);
        self.last_ms = Some(now_ms);
        twice
    }

    pub(crate) fn clear(&mut self) {
        self.last_ms = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const RATE: u32 = 32_768;

    fn sine(hz: f64, frames: usize, amplitude: f64) -> Vec<i16> {
        (0..frames)
            .flat_map(|n| {
                let v = (std::f64::consts::TAU * hz * n as f64 / f64::from(RATE)).sin();
                [(v * amplitude) as i16; 2]
            })
            .collect()
    }

    fn stretch(input: &[i16], speed: f32) -> Vec<i16> {
        let mut out = Vec::new();
        Stretcher::new(RATE).process(input, speed, &mut out);
        out
    }

    fn left(samples: &[i16]) -> Vec<i16> {
        samples.iter().step_by(2).copied().collect()
    }

    fn frequency(samples: &[i16]) -> f64 {
        // Rising zero crossings, placed between samples.
        let mono = left(samples);
        let crossings: Vec<f64> = mono
            .windows(2)
            .enumerate()
            .filter(|(_, w)| w[0] < 0 && w[1] >= 0)
            .map(|(i, w)| i as f64 + f64::from(-w[0]) / f64::from(w[1] - w[0]))
            .collect();
        (crossings.len() - 1) as f64 * f64::from(RATE)
            / (crossings.last().unwrap() - crossings[0])
    }

    fn largest_step(samples: &[i16]) -> i32 {
        left(samples)
            .windows(2)
            .map(|w| (i32::from(w[1]) - i32::from(w[0])).abs())
            .max()
            .unwrap()
    }

    const SPEEDS: [f32; 5] = [1.5, 2.0, 3.0, 4.0, 6.0];

    #[test]
    fn output_length_is_input_over_speed_within_one_window() {
        let input = sine(440.0, RATE as usize * 4, 12_000.0);
        let window = Stretcher::new(RATE).hop * 2;
        for speed in SPEEDS {
            let frames = stretch(&input, speed).len() / 2;
            let wanted = (input.len() / 2) as f64 / f64::from(speed);
            assert!((frames as f64 - wanted).abs() <= window as f64, "{speed}: {frames} {wanted}");
        }
    }

    #[test]
    fn pitch_of_a_440_hz_sine_is_kept_within_one_percent() {
        let input = sine(440.0, RATE as usize * 4, 12_000.0);
        for speed in SPEEDS {
            let hz = frequency(&stretch(&input, speed));
            assert!((hz - 440.0).abs() < 4.4, "{speed}x: {hz} Hz");
        }
    }

    #[test]
    fn a_sine_comes_out_without_clicks() {
        let input = sine(440.0, RATE as usize * 4, 12_000.0);
        let bound = largest_step(&input) * 3 / 2;
        for speed in SPEEDS {
            let step = largest_step(&stretch(&input, speed));
            assert!(step <= bound, "{speed}x: {step} > {bound}");
        }
    }

    #[test]
    fn identical_channels_stay_identical_and_channels_do_not_swap() {
        let mut noise = 0x1234_5678u32;
        let same: Vec<i16> = (0..RATE as usize)
            .flat_map(|_| {
                noise = noise.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                [(noise >> 17) as i16; 2]
            })
            .collect();
        assert!(stretch(&same, 3.0).chunks_exact(2).all(|f| f[0] == f[1]));
        let one_side: Vec<i16> = sine(440.0, RATE as usize, 9_000.0)
            .chunks_exact(2)
            .flat_map(|f| [f[0], 0])
            .collect();
        let out = stretch(&one_side, 3.0);
        assert!(out.chunks_exact(2).all(|f| f[1] == 0));
        assert!(out.iter().any(|&s| s.abs() > 8_000));
    }

    #[test]
    fn feeding_small_pieces_gives_the_same_sound_as_one_call() {
        let input = sine(523.0, RATE as usize * 2, 12_000.0);
        for speed in SPEEDS {
            let whole = stretch(&input, speed);
            // 137 shorts also splits frames in half.
            for piece in [137, 274, 2200] {
                let mut stretcher = Stretcher::new(RATE);
                let mut out = Vec::new();
                for chunk in input.chunks(piece) {
                    stretcher.process(chunk, speed, &mut out);
                }
                assert_eq!(out, whole, "{speed}x in {piece}");
            }
        }
    }

    #[test]
    fn silence_stays_silence() {
        let out = stretch(&vec![0; RATE as usize], 4.0);
        assert!(!out.is_empty() && out.iter().all(|&s| s == 0));
    }

    #[test]
    fn a_speed_change_keeps_the_sound_continuous() {
        let input = sine(440.0, RATE as usize * 4, 12_000.0);
        let mut stretcher = Stretcher::new(RATE);
        let mut out = Vec::new();
        for (chunk, speed) in input.chunks(2200).zip([2.0, 6.0, 1.5, 4.0].iter().cycle()) {
            stretcher.process(chunk, *speed, &mut out);
        }
        assert!(largest_step(&out) <= largest_step(&input) * 3 / 2);
        assert!((frequency(&out) - 440.0).abs() < 4.4);
    }

    #[test]
    fn reset_drops_the_tail() {
        let input = sine(440.0, RATE as usize, 12_000.0);
        let mut stretcher = Stretcher::new(RATE);
        let mut out = Vec::new();
        stretcher.process(&input[..input.len() - 1], 2.0, &mut out);
        stretcher.reset();
        out.clear();
        stretcher.process(&vec![0; RATE as usize], 2.0, &mut out);
        assert!(!out.is_empty() && out.iter().all(|&s| s == 0));
        stretcher.reset();
        out.clear();
        stretcher.process(&input, 2.0, &mut out);
        assert_eq!(out, stretch(&input, 2.0));
    }

    #[test]
    fn nothing_is_allocated_after_the_start() {
        let input = sine(440.0, RATE as usize * 3, 12_000.0);
        for rate in [32_040, RATE, 48_000, 65_536, 131_072] {
            let mut stretcher = Stretcher::new(rate);
            let sizes = |s: &Stretcher| {
                [s.input.capacity(), s.tail.capacity(), s.target.capacity(), s.region.capacity()]
            };
            let at_start = sizes(&stretcher);
            let mut out = Vec::with_capacity(input.len());
            let mut most = 0;
            for speed in [1.25, 6.0, 1.25] {
                // One huge call and many small ones.
                stretcher.process(&input, speed, &mut out);
                out.clear();
                for chunk in input.chunks(2192) {
                    stretcher.process(chunk, speed, &mut out);
                    most = most.max(stretcher.input.len());
                    out.clear();
                }
            }
            assert_eq!(sizes(&stretcher), at_start, "{rate}");
            assert!(most < at_start[0], "{rate}: buffer filled up");
        }
    }

    #[test]
    fn the_queue_never_grows_past_its_limit() {
        let mut stretcher = Stretcher::new(RATE);
        let mut queue = std::collections::VecDeque::new();
        let input = sine(440.0, RATE as usize, 12_000.0);
        let mut out = Vec::new();
        let mut dropped = 0;
        for _ in 0..20 {
            out.clear();
            stretcher.process(&input, 2.0, &mut out);
            dropped += crate::audio_pcm::enqueue_pcm_bounded(&mut queue, &out, 96_000);
            assert!(queue.len() <= 96_000);
        }
        assert!(dropped > 0);
    }

    #[test]
    fn any_rate_is_reported_as_asked_and_takes_sound() {
        for rate in [0, 1, 7_999, 384_000, u32::MAX] {
            let mut stretcher = Stretcher::new(rate);
            assert_eq!(stretcher.rate(), rate, "else it is rebuilt every frame");
            let mut out = Vec::new();
            stretcher.process(&vec![5; 100_000], 6.0, &mut out);
            assert!(!out.is_empty());
        }
    }

    /// Full-scale noise, any chunk size and any speed: no panic, no overflow,
    /// and always room for the next sample.
    #[test]
    fn noise_in_any_pieces_at_changing_speeds_stays_in_bounds() {
        let mut seed = 0x9e37_79b9u32;
        let mut next = move || {
            seed ^= seed << 13;
            seed ^= seed >> 17;
            seed ^= seed << 5;
            seed
        };
        for rate in [8_000, RATE, 48_000, 192_000] {
            let mut stretcher = Stretcher::new(rate);
            let mut out = Vec::new();
            let (mut fed, mut got) = (0, 0);
            while fed < rate as usize * 6 {
                let chunk: Vec<i16> = (0..next() as usize % 9_000)
                    .map(|_| if next() & 1 == 0 { i16::MIN } else { i16::MAX }).collect();
                let speed = [0.0, 1.25, 1.5, 3.3, 6.0, 99.0][next() as usize % 6];
                out.clear();
                stretcher.process(&chunk, speed, &mut out);
                assert!(stretcher.input.len() < stretcher.input.capacity());
                fed += chunk.len();
                got += out.len();
            }
            assert!(got > fed / 7 && got < fed, "{rate}: {got} of {fed}");
        }
    }

    #[test]
    fn two_drops_inside_a_second_are_an_overrun() {
        let mut overrun = Overrun::default();
        assert!(!overrun.note(10));
        assert!(!overrun.note(2_000));
        assert!(overrun.note(2_500));
        overrun.clear();
        assert!(!overrun.note(2_600));
    }
}
