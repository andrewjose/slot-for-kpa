//! Frame-exact Rewind Style: Scrub (Andrew, 2026-11-28). The rewind history
//! keeps a snapshot every few frames; this keeps what the game was given on
//! each frame after each snapshot, so any frame in between can be rebuilt:
//! restore the snapshot, replay its frames' input.
//!
//! Entries line up with the rewind history from the newest end: entry 0
//! (the back) belongs to the newest snapshot, entry 1 to the one before it,
//! and so on. A position is (b, f): f frames (1..=len) after snapshot b.
//! Counted from the game as it is now, "k frames back" walks those
//! positions newest first; 0 frames back is the live game.

use std::collections::VecDeque;

use slot_retro::Pointer;

/// What one frame gave the core.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
pub struct FrameInput {
    pub p1: u16,
    pub p2: u16,
    pub analog: [[i16; 4]; 2],
    /// The touch mouse / light gun, when the lower screen drives one.
    pub pointer: Option<Pointer>,
}

#[derive(Default)]
struct Entry {
    frames: Vec<FrameInput>,
    /// The next snapshot closed it: its frames lead from its snapshot to
    /// that one, so replaying them must give that snapshot again.
    complete: bool,
}

/// At most this many frames after one snapshot (a run of skipped captures).
const MAX_FRAMES: usize = 600;

#[derive(Default)]
pub struct ScrubLog {
    entries: VecDeque<Entry>,
    /// Frames still go to the newest entry (false after a load, a reset or
    /// a classic rewind, until the next snapshot).
    open: bool,
    /// Replay matched the history (Some(true)), didn't (Some(false): this
    /// game scrubs by snapshots), or not checked yet.
    pub verified: Option<bool>,
}

impl ScrubLog {
    /// A snapshot went into the rewind history.
    pub fn snapshot(&mut self) {
        if let Some(back) = self.entries.back_mut() {
            back.complete = self.open;
        }
        self.entries.push_back(Entry::default());
        self.open = true;
    }

    /// A frame ran with this input.
    pub fn frame(&mut self, input: FrameInput) {
        if !self.open { return; }
        match self.entries.back_mut() {
            Some(back) if back.frames.len() < MAX_FRAMES => back.frames.push(input),
            _ => self.open = false,
        }
    }

    /// The game jumped (state load, reset, cartridge swap): the newest
    /// entry's frames stop where they are.
    pub fn close(&mut self) {
        self.open = false;
    }

    /// Keep no more entries than the history has snapshots.
    pub fn trim(&mut self, snapshots: usize) {
        while self.entries.len() > snapshots { self.entries.pop_front(); }
    }

    /// Classic rewind restored and dropped `n` snapshots.
    pub fn popped(&mut self, n: usize) {
        for _ in 0..n { self.entries.pop_back(); }
        self.open = false;
    }

    /// A scrub by snapshots kept snapshot `b` (the game is at it, plus one
    /// frame with no buttons): its frames no longer follow it.
    pub fn kept_snapshot(&mut self, b: usize) {
        for _ in 0..b { self.entries.pop_back(); }
        if let Some(back) = self.entries.back_mut() {
            back.frames.clear();
            back.complete = false;
        }
        self.open = false;
    }

    /// A frame scrub ended at (b, f): snapshot b is the newest, the game is
    /// f frames after it and plays on from there.
    pub fn kept_frame(&mut self, b: usize, f: usize) {
        for _ in 0..b { self.entries.pop_back(); }
        if let Some(back) = self.entries.back_mut() {
            back.frames.truncate(f);
            back.complete = false;
        }
        self.open = !self.entries.is_empty();
    }

    fn entry(&self, b: usize) -> Option<&Entry> {
        let n = self.entries.len();
        (b < n).then(|| &self.entries[n - 1 - b])
    }

    /// Frames recorded after snapshot b.
    pub fn len(&self, b: usize) -> usize {
        self.entry(b).map_or(0, |e| e.frames.len())
    }

    /// The input of frames 1..=f after snapshot b.
    pub fn inputs(&self, b: usize, f: usize) -> &[FrameInput] {
        self.entry(b).map_or(&[][..], |e| &e.frames[..f.min(e.frames.len())])
    }

    /// Whether snapshot b's frames lead to snapshot b - 1.
    pub fn complete(&self, b: usize) -> bool {
        self.entry(b).is_some_and(|e| e.complete && !e.frames.is_empty())
    }

    /// Frames back that can be reached (all positions after the oldest
    /// snapshot with a log).
    pub fn reach(&self) -> u32 {
        self.entries.iter().map(|e| e.frames.len() as u32).sum::<u32>()
            .saturating_sub(1)
    }

    /// The position `back` frames behind the live game, newest first:
    /// (snapshot, frames after it).
    pub fn locate(&self, back: u32) -> Option<(usize, usize)> {
        let mut k = back as usize;
        for b in 0..self.entries.len() {
            let len = self.len(b);
            if k < len { return Some((b, len - k)); }
            k -= len;
        }
        None
    }

    /// Frames back for a position (the inverse of locate).
    pub fn frames_back(&self, b: usize, f: usize) -> u32 {
        let newer: usize = (0..b).map(|i| self.len(i)).sum();
        (newer + self.len(b) - f.min(self.len(b))) as u32
    }

    /// Frames back to the moment snapshot b was taken (the last frame
    /// after the snapshot before it), for the lower screen's pictures.
    pub fn frames_back_to_snapshot(&self, b: usize) -> u32 {
        let through: usize = (0..=b).map(|i| self.len(i)).sum();
        (through as u32).min(self.reach())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn input(n: u16) -> FrameInput { FrameInput { p1: n, ..FrameInput::default() } }

    /// Snapshots every 6 frames, as the game takes them: frame 1..=n.
    fn played(frames: u16) -> ScrubLog {
        let mut log = ScrubLog::default();
        log.snapshot();
        for n in 1..=frames {
            log.frame(input(n));
            if n % 6 == 0 { log.snapshot(); }
        }
        log
    }

    #[test]
    fn frames_back_walk_the_snapshots_newest_first() {
        // Snapshots after frames 0, 6, 12; frames 13 and 14 since.
        let log = played(14);
        assert_eq!(log.len(0), 2);
        assert_eq!(log.locate(0), Some((0, 2)), "the live game");
        assert_eq!(log.locate(1), Some((0, 1)));
        assert_eq!(log.locate(2), Some((1, 6)), "= the newest snapshot itself");
        assert_eq!(log.locate(7), Some((1, 1)));
        assert_eq!(log.locate(8), Some((2, 6)));
        assert_eq!(log.locate(13), Some((2, 1)));
        assert_eq!(log.locate(14), None);
        assert_eq!(log.reach(), 13);
        for k in 0..=13 {
            let (b, f) = log.locate(k).unwrap();
            assert_eq!(log.frames_back(b, f), k);
        }
        // Frame 8 is the second after snapshot 1 (taken after frame 6).
        assert_eq!(log.inputs(1, 2), &[input(7), input(8)]);
        assert!(log.complete(1) && !log.complete(0));
        assert_eq!(log.frames_back_to_snapshot(0), 2);
    }

    #[test]
    fn the_log_follows_the_history_through_trims_rewinds_and_commits() {
        let mut log = played(14);
        log.trim(2);
        assert_eq!(log.locate(8), None, "the oldest snapshot left the history");
        // Classic rewind dropped the newest snapshot: frames stop going in.
        log.popped(1);
        log.frame(input(99));
        assert_eq!(log.len(0), 6);
        // A scrub kept frame 4 after the newest snapshot: play goes on there.
        let mut log = played(14);
        log.kept_frame(1, 4);
        log.frame(input(50));
        assert_eq!(log.inputs(0, 5), &[input(7), input(8), input(9), input(10), input(50)]);
        assert!(!log.complete(0));
        // A load: the newest entry ends, the next snapshot starts a new one.
        log.close();
        log.frame(input(60));
        assert_eq!(log.len(0), 5);
        log.snapshot();
        assert!(!log.complete(1), "interrupted, so never checked against the next");
        log.frame(input(61));
        assert_eq!(log.inputs(0, 1), &[input(61)]);
    }
}
