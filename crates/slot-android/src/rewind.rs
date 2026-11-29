use std::collections::VecDeque;

pub const REWIND_BYTES: usize = 20 * 1024 * 1024;

pub struct Rewind {
    budget: usize,
    cur: Option<Vec<u8>>,
    deltas: VecDeque<Vec<u8>>,
    bytes: usize,
    scratch: Vec<u8>,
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
            scrub: None,
        }
    }

    /// XOR delta `index` (oldest first) into `state`: delta i links state i
    /// and i + 1, so the same step goes back or forward.
    fn apply_delta(&mut self, index: usize, state: &mut [u8]) -> bool {
        let Some(entry) = self.deltas.get(index) else { return false };
        self.scratch.resize(state.len(), 0);
        if lz4_flex::decompress_into(entry, &mut self.scratch).is_err() { return false; }
        for (s, d) in state.iter_mut().zip(&self.scratch) { *s ^= d; }
        true
    }

    /// Scrub to `back` snapshots before the newest (clamped to the history);
    /// answers the state there and how far back that is.
    pub fn scrub_to(&mut self, back: usize) -> Option<(Vec<u8>, usize)> {
        let cur = self.cur.as_ref()?;
        let (mut at, mut state) = self.scrub.take().unwrap_or_else(|| (0, cur.clone()));
        let target = back.min(self.deltas.len());
        let n = self.deltas.len();
        while at < target {
            // Back: the delta between this state and the one before it.
            if !self.apply_delta(n - 1 - at, &mut state) { break; }
            at += 1;
        }
        while at > target {
            at -= 1;
            if !self.apply_delta(n - 1 - at, &mut state) { break; }
        }
        let out = state.clone();
        self.scrub = Some((at, state));
        Some((out, at))
    }

    /// Scrubbing ended where it is: that state becomes the newest; the
    /// history after it is gone. Answers how far back it was.
    pub fn scrub_commit(&mut self) -> usize {
        let Some((back, state)) = self.scrub.take() else { return 0 };
        for _ in 0..back {
            if let Some(entry) = self.deltas.pop_back() { self.bytes -= entry.len(); }
        }
        self.cur = Some(state);
        back
    }

    pub fn push(&mut self, state: &[u8]) {
        self.scrub_commit();
        let Some(prev) = self.cur.replace(state.to_vec()) else {
            return;
        };
        if prev.len() != state.len() {
            self.deltas.clear();
            self.bytes = 0;
            return;
        }
        self.scratch.clear();
        self.scratch
            .extend(prev.iter().zip(state).map(|(a, b)| a ^ b));
        let entry = lz4_flex::compress(&self.scratch);
        self.bytes += entry.len();
        self.deltas.push_back(entry);
        while self.bytes > self.budget {
            match self.deltas.pop_front() {
                Some(oldest) => self.bytes -= oldest.len(),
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
        self.bytes -= entry.len();
        let mut prev = vec![0u8; cur.len()];
        match lz4_flex::decompress_into(&entry, &mut prev) {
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
            }
        }
        Some(cur)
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
                            let mut out = None;
                            for _ in 0..steps.max(1) {
                                match rewind.pop() {
                                    Some(state) => out = Some(state),
                                    None => break,
                                }
                            }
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
