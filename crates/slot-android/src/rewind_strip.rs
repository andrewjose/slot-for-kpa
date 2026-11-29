//! The AYN Thor lower screen's rewind strip (Andrew, 2026-11-28): a small
//! picture of the game about once a second, each tied to the rewind
//! snapshot taken with it, so the lower screen can show how far back a
//! rewind reaches, where a held Rewind has got to, and jump straight to a
//! picture when it is tapped.
//!
//! Snapshots are counted as they are queued: `pos` is the snapshot a rewind
//! step would restore next. A picture taken with snapshot `p` is restored by
//! stepping back `pos - p + 1` snapshots.

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

/// GBA-sized (Andrew, 2026-11-29: 96x64 was too small to be useful).
pub const THUMB_W: u32 = 240;
pub const THUMB_H: u32 = 160;
/// A picture every 10 snapshots: once a second at 60 frames a second.
pub const THUMB_EVERY: u32 = 10;
/// Pictures kept at most (about 18 MB at 240x160).
pub const MAX_THUMBS: usize = 120;
/// Snapshots still queued for the rewind worker when its depth was read.
const DEPTH_SLACK: u64 = 4;

#[derive(Default)]
pub struct Strip {
    /// The game this strip belongs to (a new one starts empty).
    session: u64,
    pos: u64,
    depth: u32,
    since: u32,
    /// Milliseconds of play per snapshot.
    pub ms_per_step: u32,
    pub rewinding: bool,
    /// Scrubbing, this many snapshots back from `pos`.
    scrub: Option<u32>,
    thumbs: VecDeque<(u64, Arc<[i32]>)>,
}

pub static STRIP: Mutex<Strip> = Mutex::new(Strip {
    session: 0, pos: 0, depth: 0, since: 0, ms_per_step: 0, rewinding: false, scrub: None,
    thumbs: VecDeque::new(),
});

/// A lower-screen panel is up to show the pictures (set from Android).
pub static WANTED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

static SESSIONS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

/// A number for each game played, so a strip never mixes two.
pub fn next_session() -> u64 {
    SESSIONS.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
}

pub fn lock() -> std::sync::MutexGuard<'static, Strip> {
    STRIP.lock().unwrap_or_else(|e| e.into_inner())
}

impl Strip {
    /// A new game: forget the last one's pictures.
    pub fn start(&mut self, session: u64, ms_per_step: u32) {
        *self = Strip { session, ms_per_step, ..Strip::default() };
    }

    /// The game ended.
    pub fn end(&mut self, session: u64) {
        if self.session == session { *self = Strip::default(); }
    }

    /// A snapshot was queued; `picture` is asked for when one is due.
    pub fn pushed(&mut self, session: u64, depth: u32, picture: impl FnOnce() -> Vec<i32>) {
        if self.session != session { return; }
        self.pos += 1;
        self.since += 1;
        // Pictures only while a lower screen shows them (the Thor's panel):
        // other handhelds don't pay for them (review 2026-11-29).
        if !WANTED.load(std::sync::atomic::Ordering::Relaxed) {
            if !self.thumbs.is_empty() { self.thumbs.clear(); }
            self.trim(depth);
            return;
        }
        if self.since >= THUMB_EVERY || self.thumbs.is_empty() {
            self.since = 0;
            self.thumbs.push_back((self.pos, picture().into()));
            if self.thumbs.len() > MAX_THUMBS { self.thumbs.pop_front(); }
        }
        self.trim(depth);
    }

    /// Rewind stepped back `steps` snapshots.
    pub fn popped(&mut self, session: u64, steps: u32, depth: u32) {
        if self.session != session { return; }
        self.pos = self.pos.saturating_sub(u64::from(steps));
        self.since = 0;
        while self.thumbs.back().is_some_and(|&(p, _)| p > self.pos) { self.thumbs.pop_back(); }
        self.trim(depth);
    }

    /// Scrubbing to `back` snapshots behind the newest (None: not now).
    pub fn scrubbed(&mut self, session: u64, back: Option<u32>) {
        if self.session == session { self.scrub = back; }
    }

    /// Pictures older than the oldest snapshot still held go.
    fn trim(&mut self, depth: u32) {
        self.depth = depth;
        let reach = u64::from(depth) + DEPTH_SLACK;
        while self.thumbs.front().is_some_and(|&(p, _)| p + reach <= self.pos) {
            self.thumbs.pop_front();
        }
    }

    /// Snapshots to step back to land on picture `p` (None: gone).
    /// Snapshots back from the newest to picture `p`, for a scrub
    /// (None: gone).
    pub fn back_to(&self, p: u64) -> Option<u32> {
        self.thumbs.iter().any(|&(q, _)| q == p)
            .then(|| self.pos.saturating_sub(p).min(u64::from(u32::MAX)) as u32)
    }

    pub fn steps_to(&self, p: u64) -> Option<u32> {
        self.thumbs.iter().any(|&(q, _)| q == p)
            .then(|| (self.pos + 1).saturating_sub(p).min(u64::from(u32::MAX)) as u32)
            .filter(|&steps| steps > 0)
    }

    /// For the lower screen: [pos, depth, ms per step, rewinding (0 no, 1
    /// Rewind held, 2 + n scrubbing n snapshots back), count, then each
    /// picture's snapshot number, oldest first]. Numbers wrap at 32 bits;
    /// only differences matter.
    pub fn status(&self) -> Vec<i32> {
        let rewinding = match self.scrub {
            Some(back) => 2 + back.min(i32::MAX as u32 - 2) as i32,
            None => i32::from(self.rewinding),
        };
        let mut out = vec![self.pos as i32, self.depth as i32, self.ms_per_step as i32,
            rewinding, self.thumbs.len() as i32];
        out.extend(self.thumbs.iter().map(|&(p, _)| p as i32));
        out
    }

    /// Picture `p` (by its 32-bit number), THUMB_W x THUMB_H ARGB.
    pub fn picture(&self, p: i32) -> Option<Arc<[i32]>> {
        self.thumbs.iter().find(|&&(q, _)| q as i32 == p).map(|(_, px)| px.clone())
    }

    /// The full snapshot number of a picture the lower screen named.
    pub fn full_pos(&self, p: i32) -> Option<u64> {
        self.thumbs.iter().find(|&&(q, _)| q as i32 == p).map(|&(q, _)| q)
    }
}

/// A frame (XRGB8888 bytes) as a THUMB_W x THUMB_H ARGB picture, keeping
/// its display aspect with black bars.
pub fn picture(xrgb8888: &[u8], (w, h): (u32, u32), aspect: f32) -> Vec<i32> {
    let mut out = vec![0xff00_0000u32 as i32; (THUMB_W * THUMB_H) as usize];
    if w == 0 || h == 0 || xrgb8888.len() < (w * h * 4) as usize { return out; }
    let aspect = if aspect > 0.0 { aspect } else { w as f32 / h as f32 };
    let (tw, th) = (THUMB_W as f32, THUMB_H as f32);
    let (pw, ph) = if aspect > tw / th { (tw, tw / aspect) } else { (th * aspect, th) };
    let (x0, y0) = ((tw - pw) / 2.0, (th - ph) / 2.0);
    for y in 0..THUMB_H {
        let v = (y as f32 + 0.5 - y0) / ph;
        if !(0.0..1.0).contains(&v) { continue; }
        let sy = ((v * h as f32) as u32).min(h - 1);
        for x in 0..THUMB_W {
            let u = (x as f32 + 0.5 - x0) / pw;
            if !(0.0..1.0).contains(&u) { continue; }
            let sx = ((u * w as f32) as u32).min(w - 1);
            let s = ((sy * w + sx) * 4) as usize;
            let px = 0xff00_0000u32 | u32::from(xrgb8888[s + 2]) << 16
                | u32::from(xrgb8888[s + 1]) << 8 | u32::from(xrgb8888[s]);
            out[(y * THUMB_W + x) as usize] = px as i32;
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn strip() -> Strip {
        WANTED.store(true, std::sync::atomic::Ordering::Relaxed);
        let mut s = Strip::default();
        s.start(7, 100);
        s
    }

    #[test]
    fn a_picture_a_second_each_tied_to_its_snapshot() {
        let mut s = strip();
        for i in 1..=25u32 { s.pushed(7, i, || vec![i as i32]); }
        // The first snapshot, then every tenth.
        assert_eq!(&s.status()[5..], &[1, 11, 21]);
        // Snapshot 21 is the fifth back from 25.
        assert_eq!(s.steps_to(21), Some(5));
        assert_eq!(s.steps_to(12), None);
        // Another game's pushes are not this one's.
        s.pushed(8, 26, || vec![0]);
        assert_eq!(s.status()[0], 25);
    }

    #[test]
    fn rewinding_past_a_picture_drops_it_and_old_ones_go_with_the_history() {
        let mut s = strip();
        for i in 1..=25u32 { s.pushed(7, i, || vec![i as i32]); }
        s.popped(7, 5, 20);
        assert_eq!(s.status()[0], 20);
        assert_eq!(&s.status()[5..], &[1, 11]);
        // The history now holds only the last 10 snapshots: 1 is gone.
        for i in 0..5u32 { s.pushed(7, 12, || vec![i as i32]); }
        assert_eq!(&s.status()[5..], &[11]);
    }

    #[test]
    fn a_frame_becomes_a_picture_with_bars() {
        let frame = [0x10u8, 0x20, 0x30, 0].repeat(4 * 3);
        let pic = picture(&frame, (4, 3), 4.0 / 3.0);
        assert_eq!(pic.len(), (THUMB_W * THUMB_H) as usize);
        // 4:3 in 3:2: black at the left edge, the colour in the middle.
        assert_eq!(pic[0] as u32, 0xff00_0000);
        assert_eq!(pic[(THUMB_H / 2 * THUMB_W + THUMB_W / 2) as usize] as u32, 0xff30_2010);
    }
}
