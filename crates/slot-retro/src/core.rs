use std::fmt;
use std::path::Path;

use crate::link::Link;
use crate::rumble::Rumble;

pub const GBA_W: u32 = 240;
pub const GBA_H: u32 = 160;

#[derive(Copy, Clone, Default, PartialEq, Eq, Debug)]
pub struct ButtonMask(pub u16);

impl ButtonMask {
    pub const B: u16 = 1 << 0;
    pub const Y: u16 = 1 << 1;
    pub const SELECT: u16 = 1 << 2;
    pub const START: u16 = 1 << 3;
    pub const UP: u16 = 1 << 4;
    pub const DOWN: u16 = 1 << 5;
    pub const LEFT: u16 = 1 << 6;
    pub const RIGHT: u16 = 1 << 7;
    pub const A: u16 = 1 << 8;
    pub const X: u16 = 1 << 9;
    pub const L: u16 = 1 << 10;
    pub const R: u16 = 1 << 11;
    /// Only a PlayStation game gets L2 / R2: elsewhere they are slot.'s.
    pub const L2: u16 = 1 << 12;
    pub const R2: u16 = 1 << 13;
    /// Stick clicks, for a PlayStation game's DualShock.
    pub const L3: u16 = 1 << 14;
    pub const R3: u16 = 1 << 15;

    pub fn without_turbo(self) -> ButtonMask {
        ButtonMask(self.0 & !(Self::X | Self::Y))
    }

    pub fn turbo(self, frame: u32) -> ButtonMask {
        let mut mask = self.0 & !(Self::X | Self::Y);
        if (frame / 3).is_multiple_of(2) {
            if self.0 & Self::X != 0 {
                mask |= Self::A;
            }
            if self.0 & Self::Y != 0 {
                mask |= Self::B;
            }
        }
        ButtonMask(mask)
    }
}

#[derive(Copy, Clone, Debug)]
pub struct AvInfo {
    pub fps: f64,
    pub sample_rate: f64,
}

#[derive(Debug)]
pub enum CoreError {
    Io(std::io::Error),
    Load(String),
    Unsupported(String),
    State(String),
}

impl fmt::Display for CoreError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            CoreError::Io(e) => write!(f, "io: {e}"),
            CoreError::Load(m) => write!(f, "load: {m}"),
            CoreError::Unsupported(m) => write!(f, "unsupported: {m}"),
            CoreError::State(m) => write!(f, "state: {m}"),
        }
    }
}

impl std::error::Error for CoreError {}

impl From<std::io::Error> for CoreError {
    fn from(e: std::io::Error) -> Self {
        CoreError::Io(e)
    }
}

pub trait RetroCore: Send {
    /// Copies the physical GBA IWRAM (0x8000), EWRAM (0x40000), and
    /// cartridge SRAM (0x10000) into a bounded 0x58000-byte snapshot.
    /// Returns the valid byte counts; never treat missing RAM as a zero.
    /// GBA only: GB/GBC need distinct RA console memory maps.
    /// Called exclusively on the libretro/GL thread between frames.
    fn achievement_memory(&self, _ram: &mut [u8]) -> [usize; 3] {
        [0; 3]
    }
    /// Game Boy consoles use their own memory-space, not the GBA layout.
    /// The coverage mask prevents unwritten or unmapped addresses from being
    /// incorrectly evaluated as zero-valued achievement conditions.
    fn achievement_memory_for_console(
        &self, ram: &mut [u8], _coverage: &mut [u8], _console: u32
    ) -> [usize; 3] {
        self.achievement_memory(ram)
    }
    fn load(&mut self, rom: &Path) -> Result<(), CoreError>;
    fn run_frame(&mut self, input: ButtonMask);
    /// A speculative video-only frame. Wrappers must not dispatch gameplay events,
    /// achievements or save notifications from this provisional timeline.
    fn run_speculative_frame(&mut self, input: ButtonMask) {
        self.run_frame(input);
    }
    fn run_frame_linked(&mut self, p1: ButtonMask, _p2: ButtonMask) {
        self.run_frame(p1);
    }
    /// A second local player's buttons, used by every following solo frame
    /// (real or speculative) until changed. Cores with one player ignore it.
    fn set_port2(&mut self, _input: ButtonMask) {}
    /// A port's two sticks (left x, y, right x, y; -32768..32767, up and
    /// left negative), for cores that read RETRO_DEVICE_ANALOG (a
    /// PlayStation DualShock). Kept until changed.
    fn set_analog(&mut self, _port: usize, _axes: [i16; 4]) {}
    /// A mouse or light gun driven from a touch screen, for cores that read
    /// RETRO_DEVICE_MOUSE / LIGHTGUN / POINTER. Kept until changed.
    fn set_pointer(&mut self, _pointer: Pointer) {}
    /// The devices a port can be, as the core named them (its
    /// SET_CONTROLLER_INFO): description and device id.
    fn controller_types(&self, _port: usize) -> Vec<(String, u32)> { Vec::new() }
    /// Plug `device` into `port`; 0 puts back the port's usual device.
    fn set_port_device(&mut self, _port: usize, _device: u32) {}
    /// Reject incomplete native GB/GBC lockstep frames before advancing netplay.
    fn link_step_fault(&self) -> bool { false }
    fn set_option(&mut self, _key: &str, _value: &str) {}
    /// The cheats to play with, replacing any before: each a code as the
    /// cheat files give it ("+" between the lines of a multi-line code).
    /// An empty list turns every cheat off.
    fn set_cheats(&mut self, _codes: &[String]) {}
    /// A solar cartridge's light, 0..=255 (mGBA's own levels stop at 205).
    fn set_sun(&mut self, _luminance: u8) {}
    fn set_frame_skip(&mut self, _skip: bool) {}
    /// Before load(): start on disc `index` of the playlist at `content`
    /// (the disc a game was last played on). False when the core can't.
    fn set_initial_disc(&mut self, _index: u32, _content: &Path) -> bool { false }
    /// Discs of a multi-disc game (0: the core has no disc controls).
    fn disc_count(&self) -> u32 { 0 }
    /// The disc in the drive, from 0.
    fn disc_index(&self) -> u32 { 0 }
    /// Opens the tray, puts disc `index` in and closes it a moment later.
    fn set_disc(&mut self, _index: u32) -> bool { false }
    fn video_xrgb8888(&self) -> &[u8];
    /// Width and height of `video_xrgb8888`: the 240x160 canvas, or a home
    /// console frame at the size its core produced.
    fn video_size(&self) -> (u32, u32) { (GBA_W, GBA_H) }
    /// The picture's display aspect the core reports (0: none).
    fn display_aspect(&self) -> f32 { 0.0 }
    fn take_audio(&mut self) -> Vec<i16>;
    /// Drop speculative audio without moving the core's output buffer.
    fn discard_audio(&mut self) { let _ = self.take_audio(); }
    /// Optional reusable audio storage for worker-wrapped libretro cores.
    fn recycle_audio(&mut self, _audio: Vec<i16>) {}
    fn serialize(&mut self) -> Result<Vec<u8>, CoreError>;
    /// Reuse a caller-owned buffer for per-frame speculative snapshots.
    /// The fallback preserves compatibility with existing RetroCore mocks.
    fn serialize_into(&mut self, output: &mut Vec<u8>) -> Result<(), CoreError> {
        *output = self.serialize()?;
        Ok(())
    }
    fn unserialize(&mut self, data: &[u8]) -> Result<(), CoreError>;
    /// Revert speculative execution without announcing a user timeline jump.
    fn restore_speculative_state(&mut self, data: &[u8]) -> Result<(), CoreError> {
        self.unserialize(data)
    }
    /// Sidecars capture mutable state deliberately omitted from ordinary
    /// save states (notably gpSP's internal audio mixer ring). They are
    /// never written into a RetroArch-compatible state file.
    fn speculative_audio_supported(&self) -> bool { true }
    fn capture_speculative_audio(&mut self) -> Result<(), CoreError> { Ok(()) }
    fn restore_speculative_audio(&mut self) -> Result<(), CoreError> { Ok(()) }
    fn save_ram(&self) -> Option<Vec<u8>>;
    /// Strict, current-timeline battery snapshot. mGBA's usual libretro
    /// memory pointer may remain stale after savestate masking; the official
    /// KPA core exposes its actual active savedata via a read-only clone.
    /// Unknown cores retain the existing behavior without changing formats.
    fn save_ram_verified(&self) -> Result<Option<Vec<u8>>, CoreError> {
        Ok(self.save_ram())
    }
    fn load_save_ram(&mut self, data: &[u8]) -> Result<(), CoreError>;
    /// Battery files the core itself writes in its save directory when the
    /// game unloads and never exposes as libretro save RAM, as (extension,
    /// bytes): Geolith's `.nv` (MVS NVRAM) and `.mcr` (memory card). A copy
    /// of what an unload would write now, so the host can write it earlier.
    /// Same thread rule as `save_ram`; empty when none.
    fn extra_saves(&mut self) -> Vec<(&'static str, Vec<u8>)> { Vec::new() }
    /// Optional libretro RETRO_MEMORY_RTC (Game Boy / Color battery clock).
    fn save_rtc(&self) -> Option<Vec<u8>> { None }
    fn load_rtc(&mut self, _data: &[u8]) -> Result<(), CoreError> {
        Err(CoreError::Unsupported("core exposes no RTC".into()))
    }
    fn av_info(&self) -> AvInfo;
    fn rumble(&self) -> Rumble {
        Rumble::default()
    }
    fn net(&self) -> Link {
        Link::default()
    }
    /// Core must have registered libretro netpacket callbacks; the default
    /// mock/foreign core cannot silently pretend to support wireless linking.
    fn supports_netpacket(&self) -> bool { false }
    fn start_link(&mut self, _client_id: u16) {}
    /// Reject sessions when the core refuses a peer (e.g. serial mode
    /// disabled), rather than displaying a false "Connected" message.
    fn try_start_link(&mut self, client_id: u16) -> bool {
        self.start_link(client_id);
        self.net().is_active()
    }
    fn pump_link(&mut self) {}
    fn stop_link(&mut self) {}
}

/// A touch-screen mouse or light gun, as the core will read it.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
pub struct Pointer {
    /// Motion since the last frame (mouse; a light gun's old relative axes).
    pub dx: i16,
    pub dy: i16,
    /// Aim on the picture, -32767..32767 from the left / top edge.
    pub x: i16,
    pub y: i16,
    /// Aimed off the picture (a reload, for most guns).
    pub offscreen: bool,
    /// Pointer::TRIGGER and the rest.
    pub buttons: u8,
}

impl Pointer {
    /// A mouse's left button; a gun's trigger; a touch on the picture.
    pub const TRIGGER: u8 = 1;
    /// A mouse's right button; a gun's first extra button.
    pub const AUX_A: u8 = 2;
    /// A mouse's middle button; a gun's second extra button.
    pub const AUX_B: u8 = 4;
    pub const START: u8 = 8;
    pub const RELOAD: u8 = 16;
    pub const SELECT: u8 = 32;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct Recorder(Vec<ButtonMask>);

    impl RetroCore for Recorder {
        fn load(&mut self, _rom: &Path) -> Result<(), CoreError> {
            Ok(())
        }
        fn run_frame(&mut self, input: ButtonMask) {
            self.0.push(input);
        }
        fn video_xrgb8888(&self) -> &[u8] {
            &[]
        }
        fn take_audio(&mut self) -> Vec<i16> {
            Vec::new()
        }
        fn serialize(&mut self) -> Result<Vec<u8>, CoreError> {
            Ok(Vec::new())
        }
        fn unserialize(&mut self, _data: &[u8]) -> Result<(), CoreError> {
            Ok(())
        }
        fn save_ram(&self) -> Option<Vec<u8>> {
            None
        }
        fn load_save_ram(&mut self, _data: &[u8]) -> Result<(), CoreError> {
            Ok(())
        }
        fn av_info(&self) -> AvInfo {
            AvInfo {
                fps: 60.0,
                sample_rate: 48_000.0,
            }
        }
    }

    #[test]
    fn a_core_without_link_mode_runs_player_1_alone() {
        let mut core = Recorder::default();
        core.run_frame_linked(ButtonMask(ButtonMask::A), ButtonMask(ButtonMask::B));
        assert_eq!(core.0, vec![ButtonMask(ButtonMask::A)]);
    }
}
