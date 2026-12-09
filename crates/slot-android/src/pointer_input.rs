//! The AYN Thor lower screen as a mouse (Trackball) or a light gun (Andrew,
//! 2026-11-28). The lower screen writes here from Android's UI thread; the
//! game takes it once per drawn frame.

use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::Mutex;

use slot_retro::Pointer;

/// The lower screen's mode, as far as the game is concerned.
pub const NONE: u8 = 0;
pub const MOUSE: u8 = 1;
pub const GUN: u8 = 2;

#[derive(Default)]
struct Touch {
    mode: u8,
    pointer: Pointer,
    /// Mouse motion not yet given to the game.
    dx: i32,
    dy: i32,
}

static TOUCH: Mutex<Touch> = Mutex::new(Touch {
    mode: NONE, pointer: Pointer { dx: 0, dy: 0, x: 0, y: 0, offscreen: false, buttons: 0 },
    dx: 0, dy: 0,
});

/// What the game offers: bit 0 a mouse, bit 1 a light gun; the picture's
/// aspect x 1000 above bit 8. Read by the lower screen.
static AVAILABLE: AtomicI32 = AtomicI32::new(0);

fn touch() -> std::sync::MutexGuard<'static, Touch> {
    TOUCH.lock().unwrap_or_else(|e| e.into_inner())
}

/// The lower screen switched mode (NONE when it shows something else).
pub fn set_mode(mode: u8) {
    let mut t = touch();
    if t.mode != mode { *t = Touch { mode, ..Touch::default() }; }
}

/// Trackball motion, in the core's mouse units.
pub fn add_motion(dx: i32, dy: i32) {
    let mut t = touch();
    t.dx = t.dx.saturating_add(dx);
    t.dy = t.dy.saturating_add(dy);
}

/// The gun's aim (-32767..32767 across the picture) and whether it is off
/// the picture.
pub fn aim(x: i32, y: i32, offscreen: bool) {
    let mut t = touch();
    t.pointer.x = x.clamp(-32767, 32767) as i16;
    t.pointer.y = y.clamp(-32767, 32767) as i16;
    t.pointer.offscreen = offscreen;
}

/// Pointer::TRIGGER and the rest, as held now.
pub fn set_buttons(buttons: u8) {
    touch().pointer.buttons = buttons;
}

/// This frame's mode and pointer; the motion is handed over once.
pub fn take_frame() -> (u8, Pointer) {
    let mut t = touch();
    let mut pointer = t.pointer;
    pointer.dx = t.dx.clamp(-32767, 32767) as i16;
    pointer.dy = t.dy.clamp(-32767, 32767) as i16;
    t.dx = 0;
    t.dy = 0;
    (t.mode, pointer)
}

static OWNER: Mutex<u64> = Mutex::new(0);

static SESSIONS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

/// A number for each game played, so one game's pointer owner never clears another's.
pub fn next_session() -> u64 {
    SESSIONS.fetch_add(1, Ordering::Relaxed)
}

/// A game (by its pointer session number) says what it takes.
pub fn set_available(session: u64, mouse: bool, gun: bool, aspect: f32) {
    let aspect = (aspect.clamp(0.0, 4.0) * 1000.0).round() as i32;
    *OWNER.lock().unwrap_or_else(|e| e.into_inner()) = session;
    AVAILABLE.store(i32::from(mouse) | i32::from(gun) << 1 | aspect << 8, Ordering::Relaxed);
}

/// That game ended (a later one keeps its own answer).
pub fn clear_available(session: u64) {
    let owner = OWNER.lock().unwrap_or_else(|e| e.into_inner());
    if *owner == session { AVAILABLE.store(0, Ordering::Relaxed); }
}

pub fn available() -> i32 {
    AVAILABLE.load(Ordering::Relaxed)
}

/// The port and device a core offers for a mouse or a light gun, by the
/// names it gave its devices: a gun on the second port where it can go
/// there (the NES, SNES and Mega Drive need it there), a mouse on the first.
pub fn find_device(ports: &[Vec<(String, u32)>], mode: u8) -> Option<(usize, u32)> {
    let wanted = |name: &str| {
        let name = name.to_lowercase();
        match mode {
            MOUSE => name.contains("mouse"),
            GUN => ["zapper", "scope", "justifier", "menacer", "phaser", "guncon", "gun"]
                .iter().any(|w| name.contains(w)),
            _ => false,
        }
    };
    let order: [usize; 2] = if mode == GUN { [1, 0] } else { [0, 1] };
    order.into_iter().find_map(|port| {
        ports.get(port)?.iter().find(|(name, _)| wanted(name)).map(|&(_, id)| (port, id))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn types(names: &[(&str, u32)]) -> Vec<(String, u32)> {
        names.iter().map(|&(n, id)| (n.to_owned(), id)).collect()
    }

    #[test]
    fn guns_go_on_the_second_port_and_mice_on_the_first() {
        // Snes9x: both ports take a mouse; the Super Scope only port 2.
        let snes = vec![
            types(&[("SNES Joypad", 1), ("SNES Mouse", 0x102)]),
            types(&[("SNES Joypad", 1), ("SNES Mouse", 0x102), ("Super Scope", 0x104)]),
        ];
        assert_eq!(find_device(&snes, MOUSE), Some((0, 0x102)));
        assert_eq!(find_device(&snes, GUN), Some((1, 0x104)));
        // A core with only pads offers neither.
        let pads = vec![types(&[("Gamepad", 1)])];
        assert_eq!(find_device(&pads, GUN), None);
        assert_eq!(find_device(&pads, NONE), None);
        // GunCon on whichever port has it.
        let psx = vec![types(&[("Standard", 1), ("Guncon", 0x204)])];
        assert_eq!(find_device(&psx, GUN), Some((0, 0x204)));
    }

    #[test]
    fn motion_is_handed_to_the_game_once() {
        set_mode(MOUSE);
        add_motion(3, -4);
        add_motion(2, 1);
        let (mode, p) = take_frame();
        assert_eq!((mode, p.dx, p.dy), (MOUSE, 5, -3));
        assert_eq!(take_frame().1.dx, 0);
        set_mode(NONE);
    }
}
