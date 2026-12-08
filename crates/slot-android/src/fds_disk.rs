//! Famicom Disk System disk changes.
//!
//! Neither NES core slot. runs (FCEUmm, Nestopia) offers the libretro Disk
//! Control interface for FDS games: both change the disk when the RetroPad
//! L / R buttons are pressed, and each gives them its own meaning.
//!
//! * FCEUmm: R inserts or ejects the disk; L picks the next side (only while
//!   ejected), in order 1A, 1B, 2A, 2B, then 1A again.
//! * Nestopia: L flips the inserted disk to its other side; R swaps a
//!   two-disk game to the other disk's side A. Nothing ejects.
//!
//! slot. keeps L1 / R1 for itself on the NES, so a disk change is a short
//! sequence of virtual L / R presses ORed into port 1 on the frames after
//! the player picks it in the game's Settings. Each press is held
//! `HOLD` frames and followed by `GAP` frames released: both cores act on
//! the press edge only (a static prev flag, not in the save state), and the
//! FDS BIOS needs to see the drive empty for a while between an eject and
//! the next insert.
//!
//! The buttons are a pure function of the frame number, so a frame re-run
//! with the same number gets the same buttons. Run-Ahead and Preemptive
//! Frames are nonetheless held off while a sequence runs: the cores' edge
//! flags live outside the save state, so a speculative frame that saw a
//! press would hide that press's edge from the real frame after it.

/// RetroPad L and R (their libretro ids, as slot.'s ButtonMask bits).
pub const L: u16 = 1 << 10;
pub const R: u16 = 1 << 11;

/// Frames each virtual press is held.
pub const HOLD: u32 = 6;
/// Frames released after each press, before the next one (or the end).
pub const GAP: u32 = 20;
const STEP: u32 = HOLD + GAP;

/// Bytes of one disk side in an .fds image.
const SIDE_BYTES: u64 = 65_500;

/// The NES core the FDS game runs on: their buttons mean different things.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FdsCore { Fceumm, Nestopia }

/// What the player asked for.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DiskAction {
    /// The next side. FCEUmm: in order across every disk (1A, 1B, 2A, 2B);
    /// Nestopia: the other side of the disk in the drive.
    NextSide,
    /// The other disk of a multi-disk game. FCEUmm: the same side of the
    /// next disk; Nestopia: side A of the other disk.
    SwitchDisk,
}

impl DiskAction {
    /// What slot. says once the sequence is under way.
    pub fn message(self) -> &'static str {
        match self {
            DiskAction::NextSide => "Changing disk side...",
            DiskAction::SwitchDisk => "Changing disk...",
        }
    }
}

/// The virtual presses, in order, for an action on a core. `sides`: the
/// image's disk sides. Empty when the action does not apply (SwitchDisk on
/// a one-disk game).
pub fn presses(core: FdsCore, action: DiskAction, sides: u8) -> Vec<u16> {
    match (core, action) {
        // Eject, select the next side, insert.
        (FdsCore::Fceumm, DiskAction::NextSide) => vec![R, L, R],
        // Two sides on: the next disk's same side (FCEUmm cycles at most
        // four sides, so this is "the other disk" for every 2-disk game).
        (FdsCore::Fceumm, DiskAction::SwitchDisk) if sides > 2 => vec![R, L, L, R],
        (FdsCore::Nestopia, DiskAction::NextSide) => vec![L],
        (FdsCore::Nestopia, DiskAction::SwitchDisk) if sides > 2 => vec![R],
        _ => Vec::new(),
    }
}

/// A disk change under way: `presses` from frame `start`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Sequence {
    start: u32,
    presses: Vec<u16>,
}

impl Sequence {
    pub fn new(start: u32, presses: Vec<u16>) -> Self { Self { start, presses } }

    /// Frames from start to the end of the last gap.
    pub fn len(&self) -> u32 { self.presses.len() as u32 * STEP }

    /// The buttons the sequence adds on `frame` (0 outside it; frames
    /// before `start` wrap to large offsets and are outside too).
    pub fn bits(&self, frame: u32) -> u16 {
        let t = frame.wrapping_sub(self.start);
        if t >= self.len() || t % STEP >= HOLD { return 0; }
        self.presses[(t / STEP) as usize]
    }

    /// True until `frame` is past the last gap.
    pub fn running(&self, frame: u32) -> bool {
        frame.wrapping_sub(self.start) < self.len()
    }
}

/// An FDS game's disk drive, as slot. drives it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Drive {
    pub core: FdsCore,
    /// Disk sides in the image (2 per disk; at least 1).
    pub sides: u8,
    sequence: Option<Sequence>,
}

impl Drive {
    pub fn new(core: FdsCore, sides: u8) -> Self { Self { core, sides: sides.max(1), sequence: None } }

    /// More than one disk: Switch Disk is offered.
    pub fn multi_disk(&self) -> bool { self.sides > 2 }

    /// Start `action` on `frame`. False when it doesn't apply or another
    /// change is still running.
    pub fn start(&mut self, action: DiskAction, frame: u32) -> bool {
        if self.busy(frame) { return false; }
        let presses = presses(self.core, action, self.sides);
        if presses.is_empty() { return false; }
        self.sequence = Some(Sequence::new(frame, presses));
        true
    }

    /// The buttons added on `frame`.
    pub fn bits(&self, frame: u32) -> u16 {
        self.sequence.as_ref().map_or(0, |s| s.bits(frame))
    }

    /// A change is running on `frame` (Run-Ahead and Preemptive Frames off).
    pub fn busy(&self, frame: u32) -> bool {
        self.sequence.as_ref().is_some_and(|s| s.running(frame))
    }

    /// Drop a finished sequence (called once per real frame).
    pub fn finish(&mut self, frame: u32) {
        if self.sequence.as_ref().is_some_and(|s| !s.running(frame)) { self.sequence = None; }
    }

    /// The game's timeline jumped (state load, rewind, undo): the rest of a
    /// change would press the buttons on a disk in another position.
    pub fn cancel(&mut self) { self.sequence = None; }
}

/// The disk sides of an FDS image from its first bytes and size: the
/// fwNES header's count ("FDS\x1a", then sides), else a headerless image's
/// size in 65500-byte sides. None when it isn't an FDS image.
pub fn image_sides(head: &[u8], size: u64) -> Option<u8> {
    if head.len() >= 5 && &head[..4] == b"FDS\x1a" {
        return Some(head[4].max(1));
    }
    if head.len() >= 15 && head[0] == 0x01 && &head[1..15] == b"*NINTENDO-HVC*" {
        return Some((size / SIDE_BYTES).clamp(1, 255) as u8);
    }
    None
}

/// The disk sides of the FDS image at `path`, or None for any other ROM.
pub fn file_sides(path: &std::path::Path) -> Option<u8> {
    use std::io::Read;
    let mut file = std::fs::File::open(path).ok()?;
    let size = file.metadata().ok()?.len();
    let mut head = [0u8; 16];
    let n = file.read(&mut head).ok()?;
    image_sides(&head[..n], size)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn timeline(seq: &Sequence, from: u32, to: u32) -> Vec<u16> {
        (from..to).map(|f| seq.bits(f)).collect()
    }

    #[test]
    fn fceumm_next_side_is_eject_select_insert() {
        assert_eq!(presses(FdsCore::Fceumm, DiskAction::NextSide, 2), vec![R, L, R]);
        assert_eq!(presses(FdsCore::Fceumm, DiskAction::SwitchDisk, 4), vec![R, L, L, R]);
        assert!(presses(FdsCore::Fceumm, DiskAction::SwitchDisk, 2).is_empty());
    }

    #[test]
    fn nestopia_flips_with_l_and_swaps_disks_with_r() {
        assert_eq!(presses(FdsCore::Nestopia, DiskAction::NextSide, 2), vec![L]);
        assert_eq!(presses(FdsCore::Nestopia, DiskAction::SwitchDisk, 4), vec![R]);
        assert!(presses(FdsCore::Nestopia, DiskAction::SwitchDisk, 1).is_empty());
    }

    #[test]
    fn each_press_is_held_then_released_for_the_gap() {
        let seq = Sequence::new(100, vec![R, L, R]);
        assert_eq!(seq.len(), 3 * (HOLD + GAP));
        let t = timeline(&seq, 100, 100 + seq.len());
        for (i, bits) in t.iter().enumerate() {
            let i = i as u32;
            let want = if i % STEP < HOLD { [R, L, R][(i / STEP) as usize] } else { 0 };
            assert_eq!(*bits, want, "frame +{i}");
        }
        // Exactly one rising edge per press: the cores act on edges.
        let edges = t.windows(2).filter(|w| w[1] != 0 && w[0] != w[1]).count()
            + usize::from(t[0] != 0);
        assert_eq!(edges, 3);
        // Released before and after.
        assert_eq!(seq.bits(99), 0);
        assert_eq!(seq.bits(100 + seq.len()), 0);
        assert!(seq.running(100) && seq.running(100 + seq.len() - 1));
        assert!(!seq.running(100 + seq.len()) && !seq.running(99));
    }

    #[test]
    fn the_same_frame_always_gets_the_same_buttons() {
        // A replayed or predicted frame (same number) sees the same press.
        let seq = Sequence::new(7, vec![R, L, R]);
        for f in 0..200 { assert_eq!(seq.bits(f), seq.bits(f)); }
        assert_eq!(seq.bits(7), R);
        assert_eq!(seq.bits(7 + STEP), L);
    }

    #[test]
    fn frame_numbers_wrap() {
        let start = u32::MAX - 3;
        let seq = Sequence::new(start, vec![L]);
        assert_eq!(seq.bits(start), L);
        assert_eq!(seq.bits(start.wrapping_add(HOLD)), 0);
        assert!(seq.running(start.wrapping_add(STEP - 1)));
        assert!(!seq.running(start.wrapping_add(STEP)));
        assert_eq!(seq.bits(start.wrapping_sub(1)), 0);
    }

    #[test]
    fn a_drive_runs_one_change_at_a_time() {
        let mut drive = Drive::new(FdsCore::Fceumm, 2);
        assert!(!drive.multi_disk());
        assert!(!drive.start(DiskAction::SwitchDisk, 0), "one disk");
        assert!(drive.start(DiskAction::NextSide, 10));
        assert!(drive.busy(10) && drive.bits(10) == R);
        assert!(!drive.start(DiskAction::NextSide, 20), "still running");
        let end = 10 + 3 * STEP;
        drive.finish(end - 1);
        assert!(drive.busy(end - 1));
        drive.finish(end);
        assert!(!drive.busy(end) && drive.bits(end) == 0);
        assert!(drive.start(DiskAction::NextSide, end));
        drive.cancel();
        assert!(!drive.busy(end) && drive.bits(end) == 0);
    }

    #[test]
    fn sides_from_the_header_or_the_size() {
        let mut fwnes = *b"FDS\x1a\x04\0\0\0\0\0\0\0\0\0\0\0";
        assert_eq!(image_sides(&fwnes, 16 + 4 * 65_500), Some(4));
        fwnes[4] = 0;
        assert_eq!(image_sides(&fwnes, 16), Some(1));
        let mut raw = [0u8; 16];
        raw[0] = 1;
        raw[1..15].copy_from_slice(b"*NINTENDO-HVC*");
        assert_eq!(image_sides(&raw, 2 * 65_500), Some(2));
        assert_eq!(image_sides(b"NES\x1a\x02\x01\0\0\0\0\0\0\0\0\0\0", 40_976), None);
        assert_eq!(image_sides(b"FDS", 3), None);
    }
}
