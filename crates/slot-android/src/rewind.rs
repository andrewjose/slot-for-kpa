use std::collections::VecDeque;

pub const REWIND_BYTES: usize = 20 * 1024 * 1024;

/// A full snapshot is kept every this many deltas, so a long jump (the
/// lower screen's pictures, a far touch scrub) decodes at most about this
/// many deltas instead of the whole history (review 2026-11-29: PS1 states
/// are megabytes, and the game waits for the jump).
pub const KEY_EVERY: usize = 50;

/// One step of history: the XOR delta between state i and state i + 1
/// (LZ4), and every KEY_EVERY steps state i itself (LZ4).
struct Entry {
    delta: Vec<u8>,
    key: Option<Vec<u8>>,
}

impl Entry {
    fn bytes(&self) -> usize { self.delta.len() + self.key.as_ref().map_or(0, Vec::len) }
}

pub struct Rewind {
    budget: usize,
    cur: Option<Vec<u8>>,
    deltas: VecDeque<Entry>,
    bytes: usize,
    scratch: Vec<u8>,
    /// Deltas pushed since the last keyframe.
    since_key: usize,
    /// Scrubbing (Rewind Style: Scrub): the state `back` snapshots before
    /// the newest, rebuilt without dropping any history, so the cursor can
    /// go forward again. Committed (newer history dropped) on release.
    scrub: Option<(usize, Vec<u8>)>,
}

impl Rewind {
    pub fn new(budget_bytes: usize) -> Self {
        Rewind {
            budget: budget_bytes,
            cur: None,
            deltas: VecDeque::new(),
            bytes: 0,
            scratch: Vec::new(),
            since_key: 0,
            scrub: None,
        }
    }

    /// XOR delta `index` (oldest first) into `state`: delta i links state i
    /// and i + 1, so the same step goes back or forward.
    fn apply_delta(&mut self, index: usize, state: &mut [u8]) -> bool {
        let Some(entry) = self.deltas.get(index) else { return false };
        self.scratch.resize(state.len(), 0);
        if lz4_flex::decompress_into(&entry.delta, &mut self.scratch).is_err() { return false; }
        for (s, d) in state.iter_mut().zip(&self.scratch) { *s ^= d; }
        true
    }

    /// State `t` (0 = oldest, deltas.len() = newest), built from whichever
    /// is nearest: the newest state, a keyframe, or `from` (an index and
    /// the state there, e.g. where a scrub is).
    fn state_at(&mut self, t: usize, from: Option<(usize, &[u8])>) -> Option<Vec<u8>> {
        let n = self.deltas.len();
        let len = self.cur.as_ref()?.len();
        if t > n { return None; }
        let dist = |k: usize| k.abs_diff(t);
        // The nearest keyframe.
        let mut key: Option<usize> = None;
        for (k, entry) in self.deltas.iter().enumerate() {
            if entry.key.is_some() && key.is_none_or(|best| dist(k) < dist(best)) { key = Some(k); }
        }
        let mut best = (n, 0u8); // (index, source: 0 newest, 1 key, 2 from)
        if let Some(k) = key { if dist(k) < dist(best.0) { best = (k, 1); } }
        if let Some((k, _)) = from { if k <= n && dist(k) < dist(best.0) { best = (k, 2); } }
        let (k, source) = best;
        let mut state = match source {
            1 => {
                let packed = self.deltas[k].key.as_ref()?;
                let mut out = vec![0u8; len];
                lz4_flex::decompress_into(packed, &mut out).ok()?;
                out
            }
            2 => from?.1.to_vec(),
            _ => self.cur.as_ref()?.clone(),
        };
        if k > t {
            for i in (t..k).rev() { if !self.apply_delta(i, &mut state) { return None; } }
        } else {
            for i in k..t { if !self.apply_delta(i, &mut state) { return None; } }
        }
        Some(state)
    }

    /// Scrub to `back` snapshots before the newest (clamped to the history);
    /// answers the state there and how far back that is.
    pub fn scrub_to(&mut self, back: usize) -> Option<(Vec<u8>, usize)> {
        self.cur.as_ref()?;
        let n = self.deltas.len();
        let target = back.min(n);
        let held = self.scrub.take();
        let from = held.as_ref().map(|(at, state)| (n - (*at).min(n), state.as_slice()));
        let state = match self.state_at(n - target, from) {
            Some(state) => state,
            None => {
                // A history that won't decode: stay where the scrub was.
                let (at, state) = held.or_else(|| self.cur.clone().map(|c| (0, c)))?;
                self.scrub = Some((at, state.clone()));
                return Some((state, at));
            }
        };
        let out = state.clone();
        self.scrub = Some((target, state));
        Some((out, target))
    }

    /// Scrubbing ended where it is: that state becomes the newest; the
    /// history after it is gone. Answers how far back it was.
    pub fn scrub_commit(&mut self) -> usize {
        let Some((back, state)) = self.scrub.take() else { return 0 };
        self.truncate(self.deltas.len().saturating_sub(back));
        self.cur = Some(state);
        back
    }

    /// Drop the newest deltas until `len` are left.
    fn truncate(&mut self, len: usize) {
        while self.deltas.len() > len {
            if let Some(entry) = self.deltas.pop_back() { self.bytes -= entry.bytes(); }
        }
        // Steps since the newest keyframe (none left: the next push keys).
        self.since_key = self.deltas.iter().rev().position(|e| e.key.is_some())
            .map_or(0, |p| (p + 1) % KEY_EVERY);
    }

    pub fn push(&mut self, state: &[u8]) {
        self.scrub_commit();
        let Some(prev) = self.cur.replace(state.to_vec()) else {
            return;
        };
        if prev.len() != state.len() {
            self.deltas.clear();
            self.bytes = 0;
            self.since_key = 0;
            return;
        }
        self.scratch.clear();
        self.scratch
            .extend(prev.iter().zip(state).map(|(a, b)| a ^ b));
        let delta = lz4_flex::compress(&self.scratch);
        // The older end of this step, whole, every KEY_EVERY steps.
        let key = (self.since_key == 0).then(|| lz4_flex::compress(&prev));
        self.since_key = (self.since_key + 1) % KEY_EVERY;
        let entry = Entry { delta, key };
        self.bytes += entry.bytes();
        self.deltas.push_back(entry);
        while self.bytes > self.budget {
            match self.deltas.pop_front() {
                Some(oldest) => self.bytes -= oldest.bytes(),
                None => break,
            }
        }
    }

    pub fn pop(&mut self) -> Option<Vec<u8>> {
        self.scrub_commit();
        let cur = self.cur.take()?;
        let Some(entry) = self.deltas.pop_back() else {
            return Some(cur);
        };
        self.bytes -= entry.bytes();
        self.since_key = self.since_key.checked_sub(1).unwrap_or(KEY_EVERY - 1);
        let mut prev = vec![0u8; cur.len()];
        match lz4_flex::decompress_into(&entry.delta, &mut prev) {
            Ok(_) => {
                for (p, c) in prev.iter_mut().zip(&cur) {
                    *p ^= c;
                }
                self.cur = Some(prev);
            }
            Err(e) => {
                eprintln!("slot: rewind: {e}");
                self.deltas.clear();
                self.bytes = 0;
                self.since_key = 0;
            }
        }
        Some(cur)
    }

    /// `steps` snapshots back at once: answers the last one (as `steps`
    /// pops would), decoding from the nearest keyframe rather than every
    /// step in between.
    pub fn pop_steps(&mut self, steps: usize) -> Option<Vec<u8>> {
        if steps <= 1 { return self.pop(); }
        self.scrub_commit();
        self.cur.as_ref()?;
        let n = self.deltas.len();
        let s = steps.min(n + 1);
        // The state handed back: s - 1 steps below the newest.
        let t = n + 1 - s;
        let Some(out) = self.state_at(t, None) else {
            // Undecodable: step by step, as before.
            let mut out = None;
            for _ in 0..s { match self.pop() { Some(state) => out = Some(state), None => break } }
            return out;
        };
        if t == 0 {
            self.cur = None;
            self.truncate(0);
        } else {
            let mut prev = out.clone();
            if !self.apply_delta(t - 1, &mut prev) {
                self.cur = None;
                self.truncate(0);
                return Some(out);
            }
            self.truncate(t - 1);
            self.cur = Some(prev);
        }
        Some(out)
    }

    #[cfg(test)]
    pub fn bytes_used(&self) -> usize {
        self.bytes
    }

    /// Snapshots held: how many steps back a rewind can go.
    pub fn depth(&self) -> usize {
        self.deltas.len() + usize::from(self.cur.is_some())
    }

    pub fn fill(&self) -> u8 {
        if self.budget == 0 {
            return 0;
        }
        (self.bytes * 100 / self.budget).min(100) as u8
    }
}

pub struct RewindThread {
    tx: std::sync::mpsc::SyncSender<Msg>,
    fill: std::sync::Arc<std::sync::atomic::AtomicU8>,
    depth: std::sync::Arc<std::sync::atomic::AtomicU32>,
}

enum Msg {
    Push(Vec<u8>),
    /// Step back this many snapshots; answers the last one.
    Pop(u32, std::sync::mpsc::SyncSender<Option<Vec<u8>>>),
    /// Scrub to this many snapshots back: the state and where it landed.
    Scrub(u32, std::sync::mpsc::SyncSender<Option<(Vec<u8>, usize)>>),
    /// Scrubbing ended: how far back it was.
    Commit(std::sync::mpsc::SyncSender<usize>),
}

impl RewindThread {
    pub fn spawn(budget_bytes: usize) -> Self {
        let (tx, rx) = std::sync::mpsc::sync_channel::<Msg>(4);
        let fill = std::sync::Arc::new(std::sync::atomic::AtomicU8::new(0));
        let published = fill.clone();
        let depth = std::sync::Arc::new(std::sync::atomic::AtomicU32::new(0));
        let held = depth.clone();
        let publish = move |rewind: &Rewind| {
            published.store(rewind.fill(), std::sync::atomic::Ordering::Relaxed);
            held.store(rewind.depth() as u32, std::sync::atomic::Ordering::Relaxed);
        };
        std::thread::Builder::new()
            .name("slot-rewind".into())
            .spawn(move || {
                let mut rewind = Rewind::new(budget_bytes);
                while let Ok(msg) = rx.recv() {
                    match msg {
                        Msg::Push(state) => {
                            rewind.push(&state);
                            publish(&rewind);
                        }
                        Msg::Pop(steps, reply) => {
                            let out = rewind.pop_steps(steps.max(1) as usize);
                            publish(&rewind);
                            let _ = reply.send(out);
                        }
                        Msg::Scrub(back, reply) => {
                            let _ = reply.send(rewind.scrub_to(back as usize));
                        }
                        Msg::Commit(reply) => {
                            let back = rewind.scrub_commit();
                            publish(&rewind);
                            let _ = reply.send(back);
                        }
                    }
                }
            })
            .expect("rewind thread");
        RewindThread { tx, fill, depth }
    }

    pub fn push(&self, state: Vec<u8>) -> bool {
        // Compression lives on a worker but the old bounded send could block
        // the GL/libretro thread once four snapshots were queued. A rewind
        // snapshot is optional history, never save data: skip an overloaded
        // capture rather than freeze gameplay/audio waiting for compression.
        // Pop remains ordered/synchronous so the player only sees completed
        // and fully restored historical states.
        // Answers whether it was queued (the rewind strip counts them).
        self.tx.try_send(Msg::Push(state)).is_ok()
    }

    pub fn pop(&self) -> Option<Vec<u8>> {
        self.pop_steps(1)
    }

    /// Several snapshots back at once (the lower screen's rewind strip):
    /// only the last one is restored.
    pub fn pop_steps(&self, steps: u32) -> Option<Vec<u8>> {
        let (tx, rx) = std::sync::mpsc::sync_channel(0);
        if self.tx.send(Msg::Pop(steps, tx)).is_err() {
            return None;
        }
        rx.recv().ok().flatten()
    }

    /// Scrub to `back` snapshots before the newest (nothing is dropped
    /// until scrub_commit): the state there and how far back it landed.
    pub fn scrub_to(&self, back: u32) -> Option<(Vec<u8>, u32)> {
        let (tx, rx) = std::sync::mpsc::sync_channel(0);
        self.tx.send(Msg::Scrub(back, tx)).ok()?;
        rx.recv().ok().flatten().map(|(state, at)| (state, at as u32))
    }

    /// Keep the scrubbed state, drop the history after it; how far back.
    pub fn scrub_commit(&self) -> u32 {
        let (tx, rx) = std::sync::mpsc::sync_channel(0);
        if self.tx.send(Msg::Commit(tx)).is_err() { return 0; }
        rx.recv().unwrap_or(0) as u32
    }

    /// Snapshots held once the queued work is done.
    pub fn depth(&self) -> u32 {
        self.depth.load(std::sync::atomic::Ordering::Relaxed)
    }

    pub fn fill(&self) -> u8 {
        self.fill.load(std::sync::atomic::Ordering::Relaxed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn state(n: u32) -> Vec<u8> {
        // Real save states contain slowly changing areas plus bursts of
        // entropy; deliberately fill the very small test history budget.
        let mut out=vec![0u8;8192];
        let mut seed=n.wrapping_mul(747796405).wrapping_add(2891336453);
        for b in out[1000..5000].iter_mut() {
            seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
            *b=(seed>>24) as u8;
        }
        out[..4].copy_from_slice(&n.to_le_bytes());
        out
    }

    #[test]
    fn a_full_rewind_meter_evicts_history_without_ending_the_session() {
        // The displayed 100% is compressed ring usage, NOT a signal to
        // eject, unload the core, exit slot., or reset the ROM.
        let mut rewind=Rewind::new(32*1024);
        for i in 0..250 {rewind.push(&state(i));}
        assert!(rewind.fill()>=90);
        assert!(rewind.bytes_used()<=32*1024);
        let mut kept=0usize;
        while let Some(frame)=rewind.pop() {
            if kept==0 { assert_eq!(frame,state(249)); }
            kept+=1;
        }
        assert!(kept>1 && kept<250, "compressed budget must evict old entries");
        assert_eq!(rewind.fill(),0);
        assert_eq!(rewind.depth(),0);
        // The game can resume capturing after exhausting its rewind history.
        rewind.push(&state(300));
        rewind.push(&state(301));
        assert_eq!(rewind.pop(),Some(state(301)));
        assert_eq!(rewind.pop(),Some(state(300)));
        assert_eq!(rewind.pop(),None);
    }

    #[test]
    fn scrubbing_goes_back_and_forward_and_keeps_where_it_stops() {
        let mut rewind=Rewind::new(REWIND_BYTES);
        for i in 0..10 {rewind.push(&state(i));}
        assert_eq!(rewind.scrub_to(4), Some((state(5), 4)));
        assert_eq!(rewind.scrub_to(1), Some((state(8), 1)), "forward again");
        assert_eq!(rewind.scrub_to(99), Some((state(0), 9)), "the oldest is as far as it goes");
        assert_eq!(rewind.scrub_to(0), Some((state(9), 0)));
        assert_eq!(rewind.depth(), 10, "nothing dropped while scrubbing");
        rewind.scrub_to(3);
        assert_eq!(rewind.scrub_commit(), 3);
        assert_eq!(rewind.depth(), 7);
        // Play carries on from snapshot 6.
        rewind.push(&state(50));
        assert_eq!(rewind.pop(), Some(state(50)));
        assert_eq!(rewind.pop(), Some(state(6)));
        assert_eq!(rewind.pop(), Some(state(5)));
    }

    fn small(n: u32) -> Vec<u8> {
        let mut out = vec![0u8; 256];
        out[..4].copy_from_slice(&n.to_le_bytes());
        out[100] = (n * 7) as u8;
        out
    }

    #[test]
    fn long_jumps_start_from_the_nearest_keyframe_and_land_exactly() {
        let mut rewind = Rewind::new(REWIND_BYTES);
        for i in 0..230 { rewind.push(&small(i)); }
        assert_eq!(rewind.depth(), 230);
        // A jump far back, past several keyframes: as many single pops would.
        let mut copy = Rewind::new(REWIND_BYTES);
        for i in 0..230 { copy.push(&small(i)); }
        let mut by_one = None;
        for _ in 0..180 { by_one = copy.pop(); }
        assert_eq!(by_one, Some(small(50)));
        assert_eq!(rewind.pop_steps(180), by_one);
        assert_eq!(rewind.depth(), copy.depth());
        assert_eq!(rewind.pop(), copy.pop());
        // Play on and push across where keyframes were cut away.
        for i in 500..620 { rewind.push(&small(i)); copy.push(&small(i)); }
        assert_eq!(rewind.pop_steps(70), { let mut last = None; for _ in 0..70 { last = copy.pop(); } last });
        assert_eq!(rewind.depth(), copy.depth());
        // To the very oldest, and past it.
        let d = rewind.depth();
        assert!(rewind.pop_steps(d + 10).is_some());
        assert_eq!(rewind.depth(), 0);
        assert_eq!(rewind.pop(), None);
    }

    #[test]
    fn scrubbing_crosses_keyframes_both_ways() {
        let mut rewind = Rewind::new(REWIND_BYTES);
        for i in 0..200 { rewind.push(&small(i)); }
        assert_eq!(rewind.scrub_to(170), Some((small(29), 170)));
        assert_eq!(rewind.scrub_to(20), Some((small(179), 20)), "forward past keyframes");
        assert_eq!(rewind.scrub_to(121), Some((small(78), 121)));
        assert_eq!(rewind.scrub_to(500), Some((small(0), 199)));
        assert_eq!(rewind.depth(), 200, "nothing dropped while scrubbing");
        rewind.scrub_to(60);
        assert_eq!(rewind.scrub_commit(), 60);
        assert_eq!(rewind.depth(), 140);
        assert_eq!(rewind.pop(), Some(small(139)));
        assert_eq!(rewind.pop_steps(100), Some(small(39)));
    }

    #[test]
    fn evicting_the_oldest_keyframe_keeps_long_jumps_exact() {
        // A budget that holds roughly 120 small steps plus their keyframes.
        let mut rewind = Rewind::new(6 * 1024);
        for i in 0..2000 { rewind.push(&state(i).iter().take(512).copied().collect::<Vec<_>>()); }
        assert!(rewind.bytes_used() <= 6 * 1024);
        let d = rewind.depth();
        assert!(d > 2 && d < 2000, "budget evicts: {d}");
        let want: Vec<u8> = state(2000 - d as u32).iter().take(512).copied().collect();
        assert_eq!(rewind.pop_steps(d), Some(want), "the oldest still decodes");
        assert_eq!(rewind.fill(), 0);
    }

    #[test]
    fn changing_rewind_state_size_drops_only_incompatible_history() {
        let mut rewind=Rewind::new(REWIND_BYTES);
        rewind.push(&state(1));
        rewind.push(&state(2));
        let different=vec![7u8;4500];
        rewind.push(&different);
        assert_eq!(rewind.pop(),Some(different));
        assert_eq!(rewind.pop(),None);
    }
}
