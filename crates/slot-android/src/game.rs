//! Native libretro mGBA / gpSP game session. All core calls occur on GLSurfaceView's GL thread.
//! Android's SAF bridge materializes a **bounded private cache** copy of each selected ROM.
#[cfg(test)]
#[path = "game_runahead_tests.rs"]
pub(crate) mod runahead_tests;
use crate::pokemon_flash::pokemon_flash_complete_bank_count;
use slot_retro::{ButtonMask, LibretroCore, RetroCore, LinkChannel};
use crate::link_kind::LinkKind;
use crate::link_play::{Frame as LinkFrame, LinkError, LinkPlay};
use crate::multiplayer::Role;
use slot_store::{atomic_write, Core, Platform, StateEntry, StateRing, stamp_now, format_stamp, RING_MAX};
use crate::thumb;
use crate::retroarch_state;
use crate::rewind::{RewindThread, REWIND_BYTES};
use crate::battery_writer::{BatterySnapshot, BatteryWriter};
use std::path::{Path, PathBuf};
use std::io::{Read, Seek, SeekFrom};
use std::time::{Duration, Instant};

#[cfg(target_os = "android")]
#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(priority: i32, tag: *const std::ffi::c_char,
        text: *const std::ffi::c_char) -> i32;
}

pub(crate) fn log_launch_timing(message: &str) {
    #[cfg(target_os = "android")]
    if let Ok(text) = std::ffi::CString::new(message) {
        unsafe {
            __android_log_write(4, c"SlotKONKR".as_ptr(), text.as_ptr());
        }
    }
    #[cfg(not(target_os = "android"))]
    eprintln!("SlotKONKR: {message}");
    crate::debug_log::log(crate::debug_log::Level::Info, "SlotKONKR", message);
}

// A Link core must NEVER become a standalone emulator after End Link,
// peer loss or Android sleep. The private GBA state is a multiplayer-only
// timeline. Resume requires safe Eject followed by a new solo core launch.
fn emulation_may_advance(link_touched: bool, link_active: bool) -> bool {
    !link_touched || link_active
}

const SRAM_PERIOD: Duration = Duration::from_secs(30);
const REWIND_CAPTURE_FRAMES: u8 = 6; // 10 states/second at the original GBA FPS
const UNDO_WINDOW: Duration = Duration::from_secs(30);

/// Read/reset on the renderer's GL thread only; no extra ROM/core work.
#[derive(Clone, Copy, Default, Debug)]
pub(crate) struct RunaheadProbe {
    pub calls: u32,
    pub snapshots_us: u64,
    pub speculative_us: u64,
    pub restores_us: u64,
    pub max_us: u64,
    pub failures: u32,
    /// Calls served by the second-instance prediction core.
    pub second_instance_calls: u32,
    /// Preemptive Frames rollbacks (one per button change).
    pub preemptive_rollbacks: u32,
}

/// F8: WALL time spent inside the core and synchronous rewind work or
/// optional battery capture on the GL owner, measured once per real step.
/// Never infer hardware GPU or EGL swap timing from these values.
#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct FrameStepTimings {
    pub core_us: u64,
    pub rewind_work_us: u64,
    pub periodic_battery_us: u64,
}

/// Cartridge header code, not a localized filename: FireRed, LeafGreen,
/// Emerald, Ruby and Sapphire, across original game-code regions.
fn pokemon_gen3_flash_code(code: &[u8; 4]) -> bool {
    [b"BPR", b"BPG", b"BPE", b"AXV", b"AXP"]
        .iter().any(|prefix| code.starts_with(*prefix))
}
/// Drill Dozer has its own cartridge rumble motor. Forcing Game Boy Player
/// rumble for this ROM can interfere with mGBA's one-frame speculative path.
/// Limit the experimental bypass to physical cartridge header V49*, not titles
/// or filenames; gpSP and all other mGBA games retain their current options.
fn drill_dozer_mgba_gbp_bypass(rom: &Path, which: Core, platform: Platform) -> bool {
    if which != Core::Mgba || platform != Platform::Gba { return false; }
    let Ok(mut file) = std::fs::File::open(rom) else { return false; };
    if file.seek(SeekFrom::Start(0xAC)).is_err() { return false; }
    let mut code = [0u8; 4];
    file.read_exact(&mut code).is_ok()
        && code.starts_with(b"V49") && code[3].is_ascii_uppercase()
}

/// The core's own PCM rate, never altered except for absurd values. mGBA
/// emits Game Boy / Color audio at 131072Hz: the old 96kHz ceiling played it
/// 27% slow (and, once the queue filled, chopped) in every pacing mode, and
/// made RETROARCH resample it for the wrong rate. AudioTrack takes up to
/// 192kHz on every Android this app supports (minSdk 31).
pub(crate) fn core_sample_rate(reported: i32) -> i32 {
    reported.clamp(8_000, 192_000)
}

/// Gambatte refuses MBC7 cartridges (Kirby Tilt 'n' Tumble, Command
/// Master): their tilt sensor only runs on mGBA.
pub fn gambatte_cannot_run(rom: &Path) -> bool {
    let Ok(mut file) = std::fs::File::open(rom) else { return false; };
    if file.seek(SeekFrom::Start(0x147)).is_err() { return false; }
    let mut cart = [0u8; 1];
    file.read_exact(&mut cart).is_ok() && cart[0] == 0x22
}

/// gpSP emulates no cartridge sensor: Boktai's solar sensor, the tilt
/// of Yoshi Topsy-Turvy and Koro Koro Puzzle, WarioWare: Twisted!'s gyro.
/// These games only run on mGBA.
pub fn gpsp_cannot_run(rom: &Path) -> bool {
    const SENSOR_GAMES: [&[u8; 3]; 6] = [b"U3I", b"U32", b"U33", b"KYG", b"KHP", b"RZW"];
    let Ok(mut file) = std::fs::File::open(rom) else { return false; };
    if file.seek(SeekFrom::Start(0xAC)).is_err() { return false; }
    let mut code = [0u8; 3];
    file.read_exact(&mut code).is_ok() && SENSOR_GAMES.contains(&&code)
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Solar { Boktai1, Later }

/// Boktai 1, 2 and 3: cartridges with a solar sensor, which only mGBA
/// emulates.
fn solar_cart(rom: &Path, which: Core, platform: Platform) -> Option<Solar> {
    if which != Core::Mgba || platform != Platform::Gba { return None; }
    let mut file = std::fs::File::open(rom).ok()?;
    file.seek(SeekFrom::Start(0xAC)).ok()?;
    let mut code = [0u8; 4];
    file.read_exact(&mut code).ok()?;
    if code.starts_with(b"U3I") { Some(Solar::Boktai1) }
    else if code.starts_with(b"U32") || code.starts_with(b"U33") { Some(Solar::Later) }
    else { None }
}

/// A Neo Geo Pocket Color game (byte 0x23 of its header is 0x10, 0x00 for
/// the black and white Neo Geo Pocket) or a WonderSwan Color one (the
/// footer's second byte, the console it needs, is 1). Read from the ROM,
/// whatever its file is called.
pub fn colour_cart(platform: Platform, rom: &Path) -> bool {
    let read = |from: SeekFrom| -> std::io::Result<u8> {
        let mut file = std::fs::File::open(rom)?;
        file.seek(from)?;
        let mut byte = [0u8; 1];
        file.read_exact(&mut byte)?;
        Ok(byte[0])
    };
    match platform {
        Platform::Ngp => read(SeekFrom::Start(0x23)).is_ok_and(|b| b == 0x10),
        Platform::Ws => read(SeekFrom::End(-9)).is_ok_and(|b| b & 1 != 0),
        _ => false,
    }
}

/// A WonderSwan game made to be held upright: bit 0 of the flags byte in
/// the footer, the ROM's last 10 bytes (Mednafen reads it there too).
pub fn ws_upright(rom: &Path) -> bool {
    let footer = || -> std::io::Result<[u8; 10]> {
        let mut file = std::fs::File::open(rom)?;
        file.seek(SeekFrom::End(-10))?;
        let mut footer = [0u8; 10];
        file.read_exact(&mut footer)?;
        Ok(footer)
    };
    footer().is_ok_and(|f| f[6] & 1 != 0)
}

/// Tilt and gyro cartridges, which only mGBA emulates: Yoshi Topsy-Turvy
/// and Koro Koro Puzzle (tilt), WarioWare: Twisted! (gyro), and the Game
/// Boy Color MBC7 carts, Kirby Tilt 'n' Tumble's (upstream v2.3.0).
fn motion_cart(rom: &Path, which: Core, platform: Platform) -> bool {
    if which != Core::Mgba { return false; }
    let Ok(mut file) = std::fs::File::open(rom) else { return false; };
    match platform {
        Platform::Gba => {
            let mut code = [0u8; 3];
            file.seek(SeekFrom::Start(0xAC)).is_ok() && file.read_exact(&mut code).is_ok()
                && [b"KYG", b"KHP", b"RZW"].contains(&&code)
        }
        Platform::Gb | Platform::Gbc => {
            let mut cart = [0u8; 1];
            file.seek(SeekFrom::Start(0x147)).is_ok() && file.read_exact(&mut cart).is_ok()
                && cart[0] == 0x22
        }
        _ => false,
    }
}

fn sma4_runahead_guard(rom: &Path, platform: Platform) -> bool {
    if platform != Platform::Gba { return false; }
    let Ok(mut file) = std::fs::File::open(rom) else { return false; };
    if file.seek(SeekFrom::Start(0xAC)).is_err() { return false; }
    let mut code = [0u8; 4];
    file.read_exact(&mut code).is_ok()
        && code.starts_with(b"AX4") && code[3].is_ascii_uppercase()
}

fn mgba_flash_runahead_guard(rom: &Path, which: Core, platform: Platform) -> bool {
    if which != Core::Mgba || platform != Platform::Gba { return false; }
    let Ok(mut file) = std::fs::File::open(rom) else { return false; };
    if file.seek(SeekFrom::Start(0xAC)).is_err() { return false; }
    let mut code = [0u8; 4];
    file.read_exact(&mut code).is_ok() && pokemon_gen3_flash_code(&code)
}


/** The active protected state generation is part of the SOLO export path.
 * Link must snapshot and compare this very same path; using the legacy
 * {id}.{core}.retroarch-export path falsely detects concurrent writes and
 * ejects Pokémon on End Link after a legitimate cross-core save migration.
 */
fn active_state_generation(root: &Path, id: &str, which: Core) -> Result<Option<String>, String> {
    let record = root.join(format!("{id}.{}.state-generation.active", which.as_str()));
    let key = match std::fs::read_to_string(&record) {
        Ok(key) => key,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(format!("Cannot read protected state generation: {e}")),
    };
    // The core's name may hold '_' (mednafen_wswan, mednafen_ngp, upstream
    // #133): the nonce after "gen-" is digits only.
    let prefix = format!("{id}.{}.gen-", which.as_str());
    let valid_nonce = key.strip_prefix(&prefix).is_some_and(|nonce|
        !nonce.is_empty() && nonce.bytes().all(|b| b.is_ascii_digit()));
    if key.len() > 180 || !valid_nonce
        || !key.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_')) {
        return Err("Protected state-generation journal is corrupt; refusing stale auto-state".into());
    }
    Ok(Some(key))
}

/// RetroArch's own manual states, staged by Android as <stamp>.rastate and
/// <stamp>.png, become Polaroids. One that is already a Polaroid (a copy slot.
/// sent to RetroArch before the two were linked) takes the new stamp rather
/// than showing twice. A file that cannot be read stays for the next launch.
/// A Gambatte state saved without the Sachen items (every exported or synced
/// one), in the layout the bundled core takes; anything else as it is.
fn current_layout(which: Core, state: Vec<u8>) -> Vec<u8> {
    if which == Core::Gambatte && crate::gambatte_state::lacks_sachen(&state) {
        if let Some(current) = crate::gambatte_state::add_sachen(&state) {
            return current;
        }
    }
    state
}

fn adopt_retroarch_manual_states(ring: &StateRing, staged: &Path, which: Core) {
    let Ok(dir) = std::fs::read_dir(staged) else { return };
    let mut stamps: Vec<String> = dir.filter_map(|e| e.ok())
        .filter_map(|e| e.file_name().to_str()?.strip_suffix(".rastate").map(str::to_owned))
        .collect();
    stamps.sort();
    for stamp in stamps {
        let state_path = staged.join(format!("{stamp}.rastate"));
        let thumb_path = staged.join(format!("{stamp}.png"));
        let adopted = std::fs::read(&state_path).map_err(|e| e.to_string())
            .and_then(|bytes| retroarch_state::decode(&bytes))
            .and_then(|state| {
                if state.is_empty() { return Err("empty state".into()); }
                // Before the twin comparison: the private original has the items.
                let state = current_layout(which, state);
                let mut thumb = std::fs::read(&thumb_path).unwrap_or_default();
                for twin in ring.list().map_err(|e| e.to_string())? {
                    if std::fs::read(&twin.state).is_ok_and(|b| b == state) {
                        if thumb.is_empty() {
                            thumb = std::fs::read(&twin.thumb).unwrap_or_default();
                        }
                        ring.remove(&twin.stamp).map_err(|e| e.to_string())?;
                    }
                }
                ring.push(&state, &thumb, &stamp).map_err(|e| e.to_string())
            });
        match adopted {
            Ok(()) => {
                let _ = std::fs::remove_file(&state_path);
                let _ = std::fs::remove_file(&thumb_path);
                log_launch_timing(&format!("RetroArch manual state {stamp} is now a Polaroid"));
            }
            Err(error) => log_launch_timing(&format!(
                "RetroArch manual state {stamp} not adopted: {error}")),
        }
    }
}


/// `Saves/<id>.<core>.resume-failed.once`: the resume state did not load
/// (libretro refused it, e.g. a state from another core build). Android reads
/// it after a launch that used a cloud state and offers the previous one.
pub(crate) fn resume_failed_marker(root: &Path, id: &str, which: Core) -> PathBuf {
    root.join(format!("{id}.{}.resume-failed.once", which.as_str()))
}

fn note_resume_failed(root: &Path, id: &str, which: Core, error: &str) {
    let text: String = error.chars().take(200).collect();
    if let Err(e) = atomic_write(&resume_failed_marker(root, id, which), text.as_bytes()) {
        log_launch_timing(&format!("Resume failure note not written: {e}"));
    }
}

fn active_export_filename(root: &Path, id: &str, which: Core) -> Result<String, String> {
    Ok(match active_state_generation(root, id, which)? {
        Some(key) => format!("{key}.retroarch-export.state.auto"),
        None => format!("{id}.{}.retroarch-export.state.auto", which.as_str()),
    })
}

fn export_path_matches_snapshot(path: &Path, expected: &str) -> bool {
    path.file_name().and_then(|name| name.to_str()) == Some(expected)
}

enum PendingUndo {
    Saved { stamp: String, evicted: Option<(String, Vec<u8>, Vec<u8>)> },
    Loaded { prior: Vec<u8>, prior_disc: Option<u32> },
}


/// Validated local single-GBA checkpoint recovered from a private Link
/// session. The other player's SRAM and emulator state are NEVER included.
pub struct SoloRejoin {
    pub snapshot: Vec<u8>,
    pub ram: Option<Vec<u8>>,
    pub rtc: Option<Vec<u8>>,
    expected_ram: Option<Vec<u8>>,
    expected_rtc: Option<Vec<u8>>,
    expected_state: Vec<u8>,
    expected_ra_export: Option<Vec<u8>>,
    expected_ra_export_name: String,
}

fn battery_hash(ram: &[u8]) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    ram.hash(&mut hasher);
    hasher.finish()
}

/// The lower screen plugged a touch mouse / gun into `port` (its name
/// from the core), or put the port's own device back (None).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PointerChange {
    pub port: usize,
    pub device: Option<String>,
}

pub struct GameSession {
    // Wrapped with the native softcore evaluator for opted-in GBA sessions.
    core: Box<dyn RetroCore>,
    // Optional: only used after the real network handshake, never in solo play.
    link: Option<LinkPlay>,
    // Gambatte's Game Link: the core's own serial socket, no private session.
    game_link: Option<crate::gb_netlink::GameLink>,
    // A linked mGBA state may contain TWO cores, incompatible with solo
    // RetroArch .state files. Never overwrite solo timeline after link use.
    link_touched: bool,
    // NES/SNES/Mega Drive netplay: one console, the other player on port 2.
    // Join keeps its own game here and gets it back when the session ends.
    home_netplay: Option<HomeNetplay>,
    // mGBA Cable with two different BIOS: each GBA's state carries its own
    // player's BIOS checksum, so the two never compare equal.
    link_peer_bios: bool,
    // Isolated mGBA OR gpSP Link core boot. Apart from app-controlled SRAM,
    // libretro's GET_SAVE_DIRECTORY must itself point into this private root.
    // No running solo gpSP may have its save paths redirected in-place.
    linked_boot: Option<Role>,
    // Upstream gpSP serial hardware mode selected before retro_load_game.
    // Changing auto/rfu/mul_poke requires reloading the core, never a
    // cosmetic LinkKind flip after the existing serial port was initialized.
    gpsp_serial: &'static str,
    rom_path: PathBuf,
    rom_stem: String,
    /// The cart's system, for Share Core Saves after it saves.
    share_platform: Platform,
    /// Where a multi-disc game remembers the disc in the drive.
    disc_memory: Option<PathBuf>,
    save: PathBuf,
    rtc: PathBuf,
    manual_export_prefix: PathBuf,
    state: PathBuf,
    retroarch_export: PathBuf,
    // Solo only: written when the game was saved in-game during a session
    // ejected without a save state, so an older auto-state never resumes
    // over that newer battery (Auto Save on Eject turned off, then on).
    stale_state: Option<PathBuf>,
    // The battery as of the last auto-state (the session's start, after any
    // resume, or its last Save & Eject / suspend), to tell.
    opening_battery: Option<u64>,
    /// RetroArch's Gambatte predates the Sachen items: export its layout.
    gambatte_legacy_export: bool,
    ring: StateRing,
    rewind: RewindThread,
    rewind_frames: u8,
    /// This game's number for the lower screen's mouse / light gun owner.
    pointer_session: u64,
    /// The lower screen as a mouse or light gun: the mode now (pointer_input),
    /// the port it took, and the pointer for the next frame.
    pointer_mode: u8,
    pointer_port: Option<usize>,
    /// The device plugged into pointer_port (for a Run-Ahead copy loaded later).
    pointer_device: u32,
    pointer: slot_retro::Pointer,
    frame_count: u32,
    // Presentation-only pixels from speculative frames; save/RA keep the real state.
    runahead_video: Vec<u8>,
    /// Width and height of `runahead_video`.
    runahead_size: (u32, u32),
    // Preserve the libretro state allocation across speculative frames.
    runahead_state: Vec<u8>,
    runahead_unavailable: bool,
    // A failed rollback after speculative frames poisons the current core.
    // Never advance/save it; require explicit unsaved exit or full reinit.
    runahead_rollback_failed: bool,
    runahead_discard_confirm: bool,
    runahead_probe: RunaheadProbe,
    // Second instance: a private prediction copy of the core, booted on
    // first use. The real core is then never rewound for Run-Ahead.
    runahead_secondary_spec: Option<crate::runahead_secondary::Spec>,
    runahead_secondary: Option<Box<dyn RetroCore>>,
    runahead_secondary_unavailable: bool,
    // Preemptive Frames: states at the start of the last real frames.
    preempt: crate::preemptive::Preempt,
    last_step_timings: FrameStepTimings,
    // Keep mGBA speculative frames away from Pokémon Gen III FLASH1M.
    mgba_flash_runahead_guard: bool,
    /// Save & Eject kept the Pokémon save on disk over an empty Flash.
    kept_flash_save: bool,
    sma4_runahead_guard: bool,
    solar: Option<Solar>,
    motion: bool,
    // The light handed to a solar cart; None while the light sensor decides.
    sun_luminance: Option<u8>,
    // AUTO: the minute of day the sun was last set for.
    sun_auto_minutes: Option<u32>,
    palette_live: bool,
    core_kind: Core,
    /// SNES / Mega Drive: every face button goes to the core as is.
    full_pad: bool,
    /// A WonderSwan game held upright: its Controls are "wsv"'s.
    upright: bool,
    /// A Neo Geo Pocket Color or WonderSwan Color game.
    colour: bool,
    /// NES, SNES and Mega Drive take a second local player on port 2.
    second_player: bool,
    /// Port 2's buttons as slot. read them (Settings > Controls).
    port2: u16,
    /// Each port's Controls (system, then game): which slot. button plays
    /// which console button. None: the X/Y Buttons setting alone, as before.
    layouts: [Option<crate::controls::Resolved>; 2],
    /// A Famicom Disk System game on FCEUmm or Nestopia: its Change Disk
    /// presses (fds_disk.rs). None for every other game.
    fds: Option<crate::fds_disk::Drive>,
    /// Frame Blending as last given to the core (None: not yet), and the
    /// mixing slot. does itself for cores without an option for it.
    blending: Option<crate::settings::Blending>,
    slot_blending: crate::frame_blend::Mode,
    pending_undo: Option<(Instant, PendingUndo)>,
    /// Solo only: where this game's cheats turned on are kept.
    cheat_file: Option<PathBuf>,
    /// The cheats turned on (kept off during Multiplayer).
    cheats: Vec<crate::cheats::Cheat>,
    last_sram: Instant,
    // F7: owns at most one immutable periodic SRAM/RTC write per solo session.
    battery_writer: Option<BatteryWriter>,
    pub sample_rate: i32,
    pub fps: f64,
}

struct HomeNetplay {
    // Join's own game, restored when the session ends; None on Host.
    own: Option<Vec<u8>>,
}

/// Testable strict recovery used by both mGBA and gpSP after a Link
/// boot failure. Opening the core does not prove its solo save-state loaded.
fn restore_solo_checkpoint_to_core(core: &mut dyn RetroCore,
                                    saved: &[u8]) -> Result<(), String> {
    crate::linked_storage::validate_solo_snapshot(saved)?;
    core.unserialize(saved).map_err(|e|
        format!("Refusing unsafe solo recovery: saved state rejected by core: {e}"))?;
    let verified = core.serialize().map_err(|e|
        format!("Cannot verify restored solo state: {e}"))?;
    crate::linked_storage::validate_solo_snapshot(&verified)
}

/// Preserve original Slot turbo in TURBO mode; in A/B mode Y acts as A
/// and X as B, *in addition to* both original buttons. Applied equally to
/// real and speculative Run-Ahead frames so input prediction never diverges.
fn xy_buttons(buttons: ButtonMask, turbo: bool, frame: u32) -> ButtonMask {
    if turbo { return buttons.turbo(frame); }
    let mut mapped = buttons.without_turbo().0;
    if buttons.0 & ButtonMask::Y != 0 { mapped |= ButtonMask::A; }
    if buttons.0 & ButtonMask::X != 0 { mapped |= ButtonMask::B; }
    ButtonMask(mapped)
}

/// The cached cart under its game name, for a core that names its own
/// battery file after the ROM (bsnes). A hard link, or a copy.
fn named_rom_alias(storage: &Path, rom: &Path, rom_stem: &str) -> Result<PathBuf, String> {
    let dir = storage.join("RomNames");
    std::fs::create_dir_all(&dir).map_err(|e| format!("Cannot prepare ROM name: {e}"))?;
    let ext = rom.extension().and_then(|e| e.to_str()).unwrap_or("sfc");
    let alias = dir.join(format!("{rom_stem}.{ext}"));
    let _ = std::fs::remove_file(&alias);
    std::fs::hard_link(rom, &alias)
        .or_else(|_| std::fs::copy(rom, &alias).map(|_| ()))
        .map_err(|e| format!("Cannot prepare ROM name: {e}"))?;
    Ok(alias)
}

/// SNES and Mega Drive pads use X and Y (and L/R) as real buttons; the
/// X/Y Buttons setting (turbo or a second A/B) is for the two-button ones.
/// The PlayStation pad and memory cards, from the settings: read when a
/// disc boots (the runtime sets them just before), so a change applies
/// from the next game.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PsxPad {
    pub dualshock: bool,
    pub vibration: bool,
    pub card1: &'static str,
    pub card2: &'static str,
}

pub static PSX_PAD: std::sync::Mutex<PsxPad> = std::sync::Mutex::new(PsxPad {
    dualshock: true, vibration: true, card1: "libretro", card2: "none",
});

pub fn set_psx_pad(pad: PsxPad) {
    *PSX_PAD.lock().unwrap_or_else(|e| e.into_inner()) = pad;
}

/// The PCSX ReARMed options for a pad (in the order they are set).
pub fn psx_pad_options(pad: PsxPad) -> [(&'static str, &'static str); 5] {
    [
        // Card 1 "libretro" is the game's own save file (like a cart's
        // battery); "shared" and "serial" (per disc) are card files the
        // core keeps itself. Unset, the pinned core leaves both slots empty.
        ("pcsx_rearmed_memcard1", pad.card1),
        ("pcsx_rearmed_memcard2", pad.card2),
        ("pcsx_rearmed_vibration", if pad.vibration { "enabled" } else { "disabled" }),
        // The ANALOG button: games that start in digital mode switch with
        // L1+R1+L3 (the DualShock's own button isn't on a handheld).
        ("pcsx_rearmed_analog_combo", if pad.dualshock { "l1+r1+l3" } else { "disabled" }),
        // RETRO_DEVICE_SUBCLASS(ANALOG, 1) = DualShock; JOYPAD = standard.
        ("slot_port1_device", if pad.dualshock { "517" } else { "1" }),
    ]
}

/// Settings > Systems > Neo Geo, read when a game boots (the runtime sets it
/// just before, as for the PlayStation pad).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NeoGeoBios {
    pub system: crate::settings::NeoGeoSystem,
    pub region: crate::settings::NeoGeoRegion,
}

pub static NEOGEO_BIOS: std::sync::Mutex<NeoGeoBios> = std::sync::Mutex::new(NeoGeoBios {
    system: crate::settings::NeoGeoSystem::Auto, region: crate::settings::NeoGeoRegion::Auto,
});

pub fn set_neogeo_bios(bios: NeoGeoBios) {
    *NEOGEO_BIOS.lock().unwrap_or_else(|e| e.into_inner()) = bios;
}

/// What the BIOS folder holds for Neo Geo.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct NeoGeoFiles {
    pub neogeo_zip: bool,
    pub aes_zip: bool,
    /// neogeo.zip lists uni-bios_4_0.rom, the one Universe BIOS file
    /// Geolith loads (a ZIP keeps its names in plain text).
    pub neogeo_has_uni: bool,
    /// neogeo.zip holds the AES's own BIOS for the chosen region.
    pub neogeo_has_aes: bool,
    /// neogeo.zip names the MVS region BIOS file Geolith will ask for.
    pub neogeo_has_region_bios: bool,
}

/// Geolith's geolith_system_type for the chosen System and the files there
/// are, or what to tell the player is missing. Auto: Universe BIOS when
/// neogeo.zip has one, else the MVS, else the AES (aes.zip alone). An MVS
/// whose region BIOS file is missing gives way to an AES that can boot;
/// with no AES either, check_mvs_region_bios names the missing file.
pub(crate) fn neogeo_system(
    choice: crate::settings::NeoGeoSystem, files: NeoGeoFiles,
) -> Result<&'static str, &'static str> {
    use crate::settings::NeoGeoSystem::*;
    let aes = files.aes_zip || (files.neogeo_zip && files.neogeo_has_aes);
    match choice {
        Auto if files.neogeo_zip && files.neogeo_has_uni => Ok("uni"),
        Auto if files.neogeo_zip && files.neogeo_has_region_bios => Ok("mvs"),
        Auto if aes => Ok("aes"),
        Auto if files.neogeo_zip => Ok("mvs"),
        Auto => Err("Neo Geo needs neogeo.zip (or aes.zip) in the BIOS folder"),
        Aes if aes => Ok("aes"),
        Aes => Err("Neo Geo AES needs aes.zip in the BIOS folder"),
        Mvs if files.neogeo_zip => Ok("mvs"),
        Mvs => Err("Neo Geo MVS needs neogeo.zip in the BIOS folder"),
        Universe if files.neogeo_zip && files.neogeo_has_uni => Ok("uni"),
        Universe => Err("Neo Geo Universe BIOS needs a neogeo.zip that holds uni-bios"),
    }
}

/// The MVS BIOS file Geolith extracts from neogeo.zip for a region (geo.c
/// geo_bios_load, SYSTEM_MVS). Auto leaves Geolith's default region, USA.
/// Asia (sp-45.sp1) is not offered in the Region row.
pub(crate) fn mvs_region_bios(region: crate::settings::NeoGeoRegion) -> &'static str {
    use crate::settings::NeoGeoRegion::*;
    match region { Auto | Usa => "sp-u2.sp1", Japan => "japan-j3.bin", Europe => "sp-s2.sp1" }
}

/// Before launch: an MVS boot (`system` is what neogeo_system chose) needs
/// the region's BIOS file inside neogeo.zip, else Geolith fails to load with
/// no reason shown. AES and Universe read other files, so they pass.
pub(crate) fn check_mvs_region_bios(
    system: &str, region: crate::settings::NeoGeoRegion, files: NeoGeoFiles,
) -> Result<(), String> {
    if system != "mvs" || files.neogeo_has_region_bios { return Ok(()); }
    let name = mvs_region_bios(region);
    Err(format!("Neo Geo MVS needs {name} inside neogeo.zip (not found); \
        add it or pick another Region or System"))
}

/// The Disk System's BIOS: FCEUmm and Nestopia both read `disksys.rom` from
/// the system folder (the BIOS folder) and cannot start a disk without it.
pub(crate) const FDS_BIOS: &str = "disksys.rom";

/// Before launch: a disk game needs disksys.rom in the BIOS folder, else the
/// core fails to load with no reason shown.
pub(crate) fn check_fds_bios(bios: &Path) -> Result<(), String> {
    if bios.join(FDS_BIOS).is_file() { return Ok(()); }
    Err(format!("Famicom Disk System needs {FDS_BIOS} in the BIOS folder (not found)"))
}

/// Whether the APK carries a bundled BIOS: 0 unknown (not told yet),
/// 1 none (a public build), 2 yes (a personal build). MainActivity says so
/// after seeding the bundled BIOS (nativeSetBundledBios).
static BUNDLED_BIOS: std::sync::atomic::AtomicU8 = std::sync::atomic::AtomicU8::new(0);

pub fn set_bundled_bios(present: bool) {
    BUNDLED_BIOS.store(if present { 2 } else { 1 }, std::sync::atomic::Ordering::Release);
}

/// A missing-BIOS launch error, with where to get one when this build has
/// no bundled BIOS (`bundled`: None not known yet, then nothing is added).
pub(crate) fn missing_bios_hint(error: String, bundled: Option<bool>) -> String {
    if bundled == Some(false) {
        format!("{error}; this build has no bundled BIOS, install the personal APK")
    } else {
        error
    }
}

fn bundled_bios() -> Option<bool> {
    match BUNDLED_BIOS.load(std::sync::atomic::Ordering::Acquire) { 1 => Some(false), 2 => Some(true), _ => None }
}

/// Geolith's geolith_region; Auto leaves the core's own.
pub(crate) fn geolith_region(region: crate::settings::NeoGeoRegion) -> Option<&'static str> {
    use crate::settings::NeoGeoRegion::*;
    match region { Auto => None, Japan => Some("jp"), Usa => Some("us"), Europe => Some("eu") }
}

/// The only Universe BIOS file Geolith reads from neogeo.zip (geo.c
/// geo_bios_load): an older uni-bios_3_x alone does not boot.
const UNI_BIOS: &[u8] = b"uni-bios_4_0.rom";

/// Whether a BIOS archive names a file (a ZIP keeps its names in plain text).
fn zip_names(zip: &[u8], name: &[u8]) -> bool {
    zip.windows(name.len()).any(|w| w.eq_ignore_ascii_case(name))
}

/// Whether neogeo.zip holds the AES's own BIOS for a region (neo-po.bin in
/// Japan, neo-epo.bin elsewhere) and the 000-lo.lo every BIOS needs.
pub(crate) fn holds_aes_bios(zip: &[u8], japan: bool) -> bool {
    zip_names(zip, b"000-lo.lo") && zip_names(zip, if japan { b"neo-po.bin" } else { b"neo-epo.bin" })
}

/// The system folder handed to Geolith: links to the BIOS folder's
/// neogeo.zip and aes.zip (aes.zip being neogeo.zip itself when only that
/// one is there and it holds the AES BIOS), and what the folder holds.
fn geolith_system_dir(storage: &Path, bios: &Path, region: crate::settings::NeoGeoRegion)
    -> std::io::Result<(PathBuf, NeoGeoFiles)>
{
    let japan = region == crate::settings::NeoGeoRegion::Japan;
    let dir = storage.join("CoreLinks").join("geolith-system");
    std::fs::create_dir_all(&dir)?;
    let neogeo = bios.join("neogeo.zip");
    let own_aes = bios.join("aes.zip");
    let neogeo_bytes = std::fs::read(&neogeo).ok();
    let files = NeoGeoFiles {
        neogeo_zip: neogeo_bytes.is_some(),
        aes_zip: own_aes.is_file(),
        neogeo_has_uni: neogeo_bytes.as_deref().is_some_and(|z| zip_names(z, UNI_BIOS)),
        neogeo_has_aes: neogeo_bytes.as_deref().is_some_and(|z| holds_aes_bios(z, japan)),
        neogeo_has_region_bios: neogeo_bytes.as_deref()
            .is_some_and(|z| zip_names(z, mvs_region_bios(region).as_bytes())),
    };
    let aes_from = if files.aes_zip { Some(own_aes) }
        else if files.neogeo_has_aes { Some(neogeo.clone()) } else { None };
    // Geolith also reads irrmaze.zip (The Irritating Maze's trackball BIOS)
    // from the system folder: link it too when the BIOS folder has it.
    let irrmaze = bios.join("irrmaze.zip");
    let irrmaze = irrmaze.is_file().then_some(irrmaze);
    for (name, target) in [("neogeo.zip", files.neogeo_zip.then(|| neogeo.clone())),
            ("aes.zip", aes_from), ("irrmaze.zip", irrmaze)] {
        let link = dir.join(name);
        let _ = std::fs::remove_file(&link);
        if let Some(target) = target {
            std::os::unix::fs::symlink(std::fs::canonicalize(&target)?, &link)?;
        }
    }
    Ok((dir, files))
}

/// The cause shown when a core refuses a game: which step failed, by name
/// (never the private path), and what it usually means for that system.
pub(crate) fn load_error(which: Core, platform: Platform, error: &dyn std::fmt::Display) -> String {
    let error = error.to_string();
    // "load: core refused /data/.../RomNames/mslug.neo": keep the file name.
    let error = match error.rsplit_once('/') {
        Some((head, name)) if head.contains("core refused") => format!("core refused {name}"),
        _ => error,
    };
    let hint = match platform {
        Platform::NeoGeo => "; check that neogeo.zip holds this System's BIOS files and the .neo is good",
        Platform::Fds => "; check disksys.rom and the disk image",
        _ => "",
    };
    format!("{} couldn't load the game ({error}){hint}", which.text())
}

/// Geolith's colours (geolith_palette, its declared default). Geolith only
/// builds its colour tables when this option is answered: unanswered, every
/// colour stays 0 and the picture is black (upstream Slot's GEOLITH_PALETTE).
pub(crate) const GEOLITH_PALETTE: &str = "resnet";

fn pad_buttons(full_pad: bool, buttons: ButtonMask, turbo: bool, frame: u32) -> ButtonMask {
    if full_pad { buttons } else { xy_buttons(buttons, turbo, frame) }
}

impl GameSession {
    pub fn open(rom: &Path, core_file: &Path, storage: &Path,
                which: Core, platform: Platform, resume_state: bool,
                rom_stem: &str, gb_palette: Option<&str>,
                colour_correction: bool,
                achievements: Option<&slot_achievements::Service>) -> Result<Self, String> {
        Self::open_internal(rom, core_file, storage, which, platform, resume_state,
            rom_stem, gb_palette, colour_correction, achievements, None, "auto", None, None,
            &crate::link_net::PeerBios::Same)
    }

    /// Slot upstream treats GBA Cable/Wireless as a gpSP core option fixed
    /// at ROM load. For link-mode switches, reload the core with the selected
    /// official gpsp_serial option and restore the saved solo timeline.
    pub fn open_gpsp_serial(rom: &Path, core_file: &Path, storage: &Path,
                            rom_stem: &str, colour_correction: bool,
                            achievements: Option<&slot_achievements::Service>,
                            serial: &'static str) -> Result<Self, String> {
        if !matches!(serial, "auto" | "rfu" | "mul_poke" | "mul_aw1" | "mul_aw2") {
            return Err("Unsupported gpSP GBA serial mode".into());
        }
        Self::open_internal(rom, core_file, storage, Core::Gpsp, Platform::Gba,
            true, rom_stem, None, colour_correction, achievements, None, serial, None, None,
            &crate::link_net::PeerBios::Same)
    }

    /// A post-Link solo rebuild must not consume an old RetroArch auto-state,
    /// pre-Link checkpoint or one-shot cross-core guard before the live local
    /// GBA snapshot has been verified and durably promoted.
    pub fn open_gpsp_solo_unresumed(rom: &Path, core_file: &Path, storage: &Path,
                                   rom_stem: &str, colour_correction: bool,
                                   achievements: Option<&slot_achievements::Service>,
                                   serial: &'static str) -> Result<Self, String> {
        if !matches!(serial, "auto" | "rfu" | "mul_poke" | "mul_aw1" | "mul_aw2") {
            return Err("Unsupported gpSP solo serial mode".into());
        }
        Self::open_internal(rom, core_file, storage, Core::Gpsp, Platform::Gba,
            false, rom_stem, None, colour_correction, achievements, None, serial, None, None,
            &crate::link_net::PeerBios::Same)
    }

    /// Reopen a *fresh* two-console mGBA instance (two GBAs, or two Game
    /// Boys). The libretro link options must be set BEFORE retro_load_game;
    /// an existing solo core cannot switch.
    /// Never pass RetroAchievements to this experimental dual-instance session.
    pub fn open_mgba_linked(rom: &Path, core_file: &Path, storage: &Path,
                            platform: Platform, rom_stem: &str,
                            gb_palette: Option<&str>, colour_correction: bool,
                            role: Role, solo_state: &[u8],
                            peer_rom: Option<&Path>,
                            peer_bios: &crate::link_net::PeerBios) -> Result<Self, String> {
        // Fail BEFORE any filesystem writes or a dropped solo core if the
        // source state cannot fit as a valid single-console Link seed.
        crate::linked_storage::validate_solo_snapshot(solo_state)?;
        Self::open_internal(rom, core_file, storage, Core::Mgba, platform,
            false, rom_stem, gb_palette, colour_correction, None, Some(role), "auto",
            Some(solo_state), peer_rom, peer_bios)
    }

    /// gpSP requires a NEW libretro instance whose GET_SAVE_DIRECTORY is
    /// private from the moment retro_load_game runs. Merely redirecting
    /// GameSession.save/.rtc on a live solo core does not isolate libretro's
    /// own cached directory pointer or potential core-side battery writes.
    pub fn open_gpsp_linked(rom: &Path, core_file: &Path, storage: &Path,
                            rom_stem: &str, colour_correction: bool,
                            role: Role, solo_state: &[u8],
                            serial: &'static str) -> Result<Self, String> {
        if !matches!(serial, "auto" | "rfu" | "mul_poke" | "mul_aw1" | "mul_aw2") {
            return Err("Unsupported gpSP Link serial mode".into());
        }
        crate::linked_storage::validate_solo_snapshot(solo_state)?;
        Self::open_internal(rom, core_file, storage, Core::Gpsp, Platform::Gba,
            false, rom_stem, None, colour_correction, None, Some(role), serial,
            Some(solo_state), None, &crate::link_net::PeerBios::Same)
    }

    fn open_internal(rom: &Path, core_file: &Path, storage: &Path,
                     which: Core, platform: Platform, resume_state: bool,
                     rom_stem: &str, gb_palette: Option<&str>,
                     colour_correction: bool,
                     achievements: Option<&slot_achievements::Service>,
                     linked_boot: Option<Role>,
                     gpsp_serial: &'static str,
                     linked_resume: Option<&[u8]>,
                     peer_rom: Option<&Path>,
                     peer_bios: &crate::link_net::PeerBios) -> Result<Self, String> {
        let opening_at = Instant::now();
        // gpSP is GBA-only; mGBA also links two Game Boys.
        if linked_boot.is_some() && ((platform != Platform::Gba && which != Core::Mgba) ||
            resume_state || achievements.is_some()) ||
            (linked_boot.is_some() != linked_resume.is_some()) {
            return Err("Invalid isolated Multiplayer boot configuration".into());
        }
        // The pinned bsnes exposes no game memory, so no achievement can ever
        // trigger: it runs without RetroAchievements and shows none of its
        // notices, as RetroArch with that core (Snes9x keeps them).
        let achievements = achievements.filter(|_| which != Core::Bsnes);
        if peer_rom.is_some() && (linked_boot.is_none() || which != Core::Mgba) {
            return Err("A remote cartridge is only valid inside mGBA Cable Link".into());
        }
        if let Some(peer) = peer_rom {
            let wanted = if platform == Platform::Gba { "gba" } else { "gb" };
            if !peer.is_file() || peer.extension().and_then(|v|v.to_str()) != Some(wanted)
                || !peer.to_string_lossy().contains("/link-peer-cache/") {
                return Err("Unverified remote ROM cache location".into());
            }
        }
        // The other player's own BIOS (or none) for its GBA in mGBA Cable.
        let peer_bios_option = match peer_bios {
            crate::link_net::PeerBios::Same => None,
            _ if linked_boot.is_none() || which != Core::Mgba || platform != Platform::Gba =>
                return Err("A remote BIOS is only valid inside GBA mGBA Cable Link".into()),
            crate::link_net::PeerBios::BuiltIn => Some("hle".to_owned()),
            crate::link_net::PeerBios::File(path) => {
                let sized = path.metadata().is_ok_and(|m|
                    m.is_file() && m.len() == crate::link_net::GBA_BIOS_SIZE as u64);
                if !sized || !path.to_string_lossy().contains("/link-peer-cache/") {
                    return Err("Unverified remote BIOS cache location".into());
                }
                Some(path.to_str().ok_or("Remote BIOS path is not UTF-8")?.to_owned())
            }
        };
        if !core_file.exists() {
            return Err(format!("{} core file missing ({})", which.text(),
                core_file.file_name().and_then(|n| n.to_str()).unwrap_or("?")));
        }
        if !rom.exists() {
            return Err("ROM cache file missing; launch the game again".into());
        }
        let root = storage.join("Saves");
        std::fs::create_dir_all(&root).map_err(|e| e.to_string())?;
        // Canonical private layout matches RetroArch's per-core filenames.
        if rom_stem.is_empty() || rom_stem.chars().count() > 200 ||
            rom_stem == "." || rom_stem == ".." ||
            rom_stem.chars().any(|c| c == '/' || c == '\\' || c.is_control()) {
            return Err("Unsafe ROM save filename".into());
        }
        // slot.'s own files (states, guards, Polaroids) follow the save name, not the ROM's address.
        let id = &crate::save_names::private_id(which.as_str(), rom_stem);
        let solo_core_root = root.join(which.text());
        // Every Link attempt starts from live SOLO progress and gets a
        // unique private save timeline. Existing pre-a6 Multiplayer
        // Host/Join files and every earlier session remain untouched.
        let core_root = if let Some(role) = linked_boot {
            let name = if role == Role::Host { "host" } else { "join" };
            crate::linked_storage::fresh_session_for_core(&root, which.text(), id, name)
                .map_err(|e| format!("Cannot allocate private Link session: {e}"))?
        } else { solo_core_root.clone() };
        std::fs::create_dir_all(&core_root).map_err(|e| e.to_string())?;
        let save = core_root.join(format!("{rom_stem}.srm"));
        let rtc = core_root.join(format!("{rom_stem}.rtc"));
        if linked_boot.is_some() {
            // Preserve the exact pre-Link solo SRAM/RTC and state identity in
            // the unique private session. Check the original files have not
            // changed before promoting any Link gameplay to SOLO.
            for (ext, target) in [("srm", &save), ("rtc", &rtc)] {
                let source = solo_core_root.join(format!("{rom_stem}.{ext}"));
                crate::linked_storage::copy_solo_battery(&source, target)
                    .map_err(|e| format!("Cannot seed private Link {ext}: {e}"))?;
                let baseline = core_root.join(format!("{rom_stem}.prelink.{ext}"));
                crate::linked_storage::copy_solo_battery(&source, &baseline)
                    .map_err(|e| format!("Cannot stage Link baseline {ext}: {e}"))?;
            }
            if let Some(snapshot) = linked_resume {
                atomic_write(&core_root.join("prelink.state"), snapshot)
                    .map_err(|e| format!("Cannot stage Link state baseline: {e}"))?;
            }
            // A13r3: compare the generation that SOLO will actually promote,
            // not a stale legacy export abandoned by cross-core migration.
            let ra_name = active_export_filename(&root, id, which)?;
            atomic_write(&core_root.join("prelink.retroarch-export-target.name"),
                ra_name.as_bytes()).map_err(|e|
                format!("Cannot stage Link RetroArch generation identity: {e}"))?;
            let ra_before = root.join(&ra_name);
            log_launch_timing(&format!(
                "Link export generation checkpoint: {}", if ra_name.contains(".gen-") {
                    "protected" } else { "standard" }));
            match std::fs::read(&ra_before) {
                Ok(data) => {
                    if data.is_empty() || data.len() > crate::linked_storage::MAX_SOLO_SNAPSHOT {
                        return Err("Existing RetroArch export exceeds Link rollback limit".into());
                    }
                    atomic_write(&core_root.join("prelink.retroarch-export.state.auto"), &data)
                        .map_err(|e| format!("Cannot stage Link RetroArch baseline: {e}"))?;
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
                Err(e) => return Err(format!("Cannot inspect Link RetroArch baseline: {e}")),
            }
        }
        // Save states belong to their specific emulator core. Incompatible
        // mGBA/gpSP states must never be deserialized in the other core.
        // Legacy single-core .state files are still readable by mGBA only.
        let state_root = if linked_boot.is_some() { &core_root } else { &root };
        let mut state = state_root.join(format!("{id}.{}.state", which.as_str()));
        let mut retroarch_export = state_root.join(format!("{id}.{}.retroarch-export.state.auto", which.as_str()));
        // A cross-core SRAM import intentionally skips a possibly older
        // save-state. Its next Save & Eject must write a NEW generation,
        // never overwrite the ignored state or its RetroArch auto export.
        let generation_record = root.join(format!("{id}.{}.state-generation.active", which.as_str()));
        let generation_export_guard = root.join(format!("{id}.{}.state-export-protected", which.as_str()));
        let retroarch_import = state_root.join(format!("{id}.{}.retroarch-import.state.auto", which.as_str()));
        let manual_dir = state_root.join("ManualExports");
        std::fs::create_dir_all(&manual_dir).map_err(|e| e.to_string())?;
        let manual_export_prefix = manual_dir.join(format!("{id}.{}", which.as_str()));
        let ring = StateRing::new(
            if linked_boot.is_some() { core_root.as_path() } else { storage },
            platform, which, id);
        if linked_boot.is_none() {
            adopt_retroarch_manual_states(&ring,
                &root.join("ManualImports").join(format!("{id}.{}", which.as_str())), which);
        }
        // mGBA's libretro core looks for gba_bios.bin / gb_bios.bin /
        // gbc_bios.bin in RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY.
        // Keep the user-selected SAF folder external and read-only: Android
        // has already staged only allowed BIOS files into this private folder.
        let bios = storage.join("BIOS");
        std::fs::create_dir_all(&bios).map_err(|e| e.to_string())?;
        // Gambatte decides on the boot ROM in retro_init, before the
        // options below are set.
        // Geolith reads its system type in retro_init, before the options
        // below are set (upstream Slot passes them here too).
        let neogeo_bios = *NEOGEO_BIOS.lock().unwrap_or_else(|e| e.into_inner());
        let mut system_dir = bios.clone();
        let mut geolith_type = "mvs";
        if platform == Platform::NeoGeo {
            let (dir, files) = geolith_system_dir(storage, &bios, neogeo_bios.region)
                .map_err(|e| format!("Cannot prepare the Neo Geo BIOS links: {e}"))?;
            log_launch_timing(&format!("Neo Geo BIOS: {files:?}, System {:?}, Region {:?}",
                neogeo_bios.system, neogeo_bios.region));
            // Neither neogeo.zip nor aes.zip (as chosen) in the BIOS folder.
            geolith_type = neogeo_system(neogeo_bios.system, files)
                .map_err(|e| missing_bios_hint(e.to_string(), bundled_bios()))?;
            check_mvs_region_bios(geolith_type, neogeo_bios.region, files)?;
            system_dir = dir;
        }
        if platform == Platform::Fds {
            check_fds_bios(&bios).map_err(|e| missing_bios_hint(e, bundled_bios()))?;
        }
        let mut geolith_init = vec![
            ("geolith_system_type".to_string(), geolith_type.to_string()),
            ("geolith_palette".to_string(), GEOLITH_PALETTE.to_string()),
        ];
        if let Some(region) = geolith_region(neogeo_bios.region) {
            geolith_init.push(("geolith_region".to_string(), region.to_string()));
        }
        let init_options = match which {
            Core::Gambatte => vec![("gambatte_gb_bootloader".to_string(), "enabled".to_string())],
            Core::Geolith => geolith_init.clone(),
            _ => Vec::new(),
        };
        if platform == Platform::NeoGeo || platform == Platform::Fds {
            let system = if platform == Platform::NeoGeo { format!(" ({geolith_type})") } else { String::new() };
            log_launch_timing(&format!("{} launch: {}{system}; BIOS folder: {}",
                platform.name(), which.text(), crate::debug_log::bios_listing(&bios)));
        }
        let mut core = LibretroCore::open_with_options(core_file, &system_dir, &core_root, &init_options)
            .map_err(|e| format!("{} core didn't open: {e}", which.text()))?;
        // Home consoles hand over frames of varying size (SNES hi-res, MD
        // H32/H40): keep each as it is instead of the GBA canvas.
        core.set_native_video(!platform.handheld());
        // Exact upstream Slot libretro options for colour and Game Boy palettes.
        // Read only the 336-byte header: never read the entire cached ROM.
        // Game Boy carts only: byte 0x143 of a NES, SNES or Mega Drive ROM
        // is game data and once let SELECT+L2/R2 switch "palettes" there.
        let dmg_only = matches!(platform, Platform::Gb | Platform::Gbc) && which != Core::Gpsp
            && std::fs::File::open(rom).and_then(|mut file| {
                let mut header = [0u8; 0x150];
                file.read_exact(&mut header)?;
                Ok(header[0x143] & 0x80 == 0)
            }).unwrap_or(false);
        let palette_live = dmg_only && gb_palette.is_some();
        let solar = solar_cart(rom, which, platform);
        // An FDS image on either NES core: its disk is changed with L / R.
        let fds = match which {
            Core::Fceumm => Some(crate::fds_disk::FdsCore::Fceumm),
            Core::Nestopia => Some(crate::fds_disk::FdsCore::Nestopia),
            _ => None,
        }.and_then(|kind| crate::fds_disk::file_sides(rom)
            .map(|sides| crate::fds_disk::Drive::new(kind, sides)));
        let motion = motion_cart(rom, which, platform);
        slot_retro::sensors::set_light_wanted(false);
        slot_retro::sensors::set_tilt_inverted(platform != Platform::Gba);
        match which {
            Core::Mgba => {
                if let Some(role) = linked_boot {
                    core.set_option("mgba_link", "on");
                    core.set_option("mgba_link_player", if role == Role::Host { "0" } else { "1" });
                    if let Some(path) = peer_rom {
                        core.set_option("mgba_link_peer_rom", path.to_str()
                            .ok_or("Remote ROM path is not UTF-8")?);
                    }
                    // Unset: the other player's GBA uses this console's BIOS
                    // (the two are the same). See scripts/patch-mgba-link-peer-bios.py.
                    if let Some(value) = peer_bios_option.as_deref() {
                        core.set_option("mgba_link_peer_bios", value);
                    }
                } else {
                    core.set_option("mgba_link", "off");
                }
                core.set_option("mgba_use_bios", "ON");
                core.set_option("mgba_skip_bios", "OFF");
                core.set_option("mgba_sgb_borders", "OFF");
                // Drill Dozer's built-in rumble is not Game Boy Player
                // hardware. Keep normal mGBA behavior for all other ROMs.
                let force_gbp = !drill_dozer_mgba_gbp_bypass(rom, which, platform);
                core.set_option("mgba_force_gbp", if force_gbp { "ON" } else { "OFF" });
                if !force_gbp {
                    log_launch_timing("Drill Dozer mGBA: GBP rumble OFF; Run-Ahead remains enabled for testing");
                }
                if let Some(name) = gb_palette.filter(|_| dmg_only) {
                    core.set_option("mgba_gb_model", "Game Boy");
                    core.set_option("mgba_gb_colors_preset", "0");
                    core.set_option("mgba_gb_colors", name);
                } else {
                    core.set_option("mgba_gb_model", "Autodetect");
                    core.set_option("mgba_gb_colors_preset", "1");
                    core.set_option("mgba_gb_colors", "GBC Dark Green →A");
                }
                core.set_option("mgba_color_correction",
                    if colour_correction { "Auto" } else { "OFF" });
            }
            Core::Gpsp => {
                // Replicate official Slot/fork's core.rs: this option must
                // precede core.load(), and reloading is necessary to switch.
                core.set_option("gpsp_serial", gpsp_serial);
                core.set_option("gpsp_bios", "auto");
                core.set_option("gpsp_boot_mode", "bios");
                core.set_option("gpsp_color_correction",
                    if colour_correction { "enabled" } else { "disabled" });
            }
            Core::Gambatte => {
                // Same choices as mGBA: the GB/GBC boot ROM when the user
                // supplied one, GBC colours for DMG carts unless a Slot
                // palette is picked, and GBC colour correction on request.
                core.set_option("gambatte_gb_hwmode", "Auto");
                core.set_option("gambatte_gb_bootloader", "enabled");
                core.set_option("gambatte_up_down_allowed", "disabled");
                // RetroArch's default. Without a value Gambatte reads 0
                // and rumble carts (Pokémon Pinball) never vibrate.
                core.set_option("gambatte_rumble_level", "10");
                match gb_palette.and_then(crate::gb_core_switch::gambatte_palette) {
                    Some(name) => {
                        core.set_option("gambatte_gb_colorization", "internal");
                        core.set_option("gambatte_gb_internal_palette", name);
                        if let Some(twb64) = gb_palette.and_then(crate::gb_core_switch::gambatte_twb64) {
                            core.set_option("gambatte_gb_palette_twb64_1", twb64);
                        }
                    }
                    None => core.set_option("gambatte_gb_colorization", "GBC"),
                }
                core.set_option("gambatte_gbc_color_correction",
                    if colour_correction { "GBC only" } else { "disabled" });
            }
            // The home console cores run on their own defaults, exactly as
            // RetroArch starts them: region, palette and pads automatic.
            // Nestopia's FDS defaults, pinned: the first disk goes in at
            // power-on and reset, and the disk's writes are kept as
            // Saves/Nestopia/<game>.sav (a UPS patch), as in RetroArch.
            Core::Nestopia if fds.is_some() => {
                core.set_option("nestopia_fds_auto_insert", "enabled");
                core.set_option("nestopia_fds_savefile_format", "sav_ups");
            }
            Core::Fceumm | Core::Nestopia | Core::Snes9x | Core::Bsnes => {}
            Core::GenesisPlusGx => {
                // Sega CD and the lock-on adapters are not carts slot. shows.
                core.set_option("genesis_plus_gx_lock_on", "disabled");
            }
            Core::Picodrive => {}
            Core::PcsxRearmed => {
                // A BIOS from the BIOS folder (scph*.bin) when there is one,
                // else the core's own: no disc ever needs one to boot.
                core.set_option("pcsx_rearmed_bios", "auto");
                core.set_option("pcsx_rearmed_show_bios_bootlogo", "disabled");
                // The PlayStation's own resolution: the picture is scaled
                // by slot., and the frame stays within NATIVE_MAX.
                core.set_option("pcsx_rearmed_neon_enhancement_enable", "disabled");
                let pad = *PSX_PAD.lock().unwrap_or_else(|e| e.into_inner());
                for (key, value) in psx_pad_options(pad) { core.set_option(key, value); }
            }
            // System Card 3 (syscard3.pce) from the BIOS folder: the core's
            // default, and what most CD games need.
            Core::MednafenPceFast => {}
            // The System and Region chosen in Settings > Systems > Neo Geo
            // (geolith_init above), answered again after load.
            Core::Geolith => {
                for (key, value) in &geolith_init { core.set_option(key, value); }
            }
            // Never loaded: PSP games are handed to the PPSSPP app.
            Core::Ppsspp => return Err("PSP games play in PPSSPP".into()),
            Core::Joey64 => return Err("N64 games play in Joey64".into()),
            Core::Armsx2 => return Err("PS2 games play in ARMSX2".into()),
            Core::YabaSanshiro => return Err("Saturn games play in YabaSanshiro 2".into()),
            Core::Flycast => return Err("Dreamcast games play in Flycast".into()),
            // NeoPop runs on its own defaults, as RetroArch starts it.
            Core::Neopop => {}
            // RetroArch's "auto" gives 48 kHz on this output; slot. answers no
            // target rate, so the core fell back to 44.1 kHz (upstream 3.3).
            Core::Race => core.set_option("race_audio_samplerate", "48000"),
            // A game held upright is turned on screen, its buttons with it
            // (Beetle Cygne's own Auto mapping); never SELECT to rotate. The
            // core turns the picture with SET_ROTATION (slot-retro turns
            // the frame), or in software if a frontend refuses it.
            Core::BeetleCygne => {
                core.set_option("wswan_rotate_display", if ws_upright(rom) { "portrait" } else { "landscape" });
                core.set_option("wswan_rotate_keymap", "auto");
                core.set_option("wswan_60hz_mode", if crate::runtime::handheld_core_60hz(75.47) {
                    "enabled"
                } else { "disabled" });
            }
        }
        // The Neo Geo Pocket's and WonderSwan's own options from Settings >
        // Systems (language, palette, audio filter).
        for (key, value) in crate::settings::CoreExtras::current().options(platform, which) {
            core.set_option(key, value);
        }
        // rcheevos shares ONE evaluator, protected against cross-console
        // memory reads. GB=4 / GBA=5 / GBC=6 use their own libretro maps.
        // Speculative frames never reach it (including GB/GBC Run-Ahead).
        let console = match platform {
            Platform::Gb => Some(4), Platform::Gba => Some(5), Platform::Gbc => Some(6),
            Platform::Nes => Some(7), Platform::Snes => Some(3), Platform::Md => Some(1),
            // rcheevos hashes a disc by reading its tracks: not wired up.
            // (The Disk System's hashing is not wired up either.)
            Platform::Psx | Platform::Tgcd | Platform::Psp | Platform::N64 | Platform::Ps2
            | Platform::Saturn | Platform::Dreamcast
            | Platform::NeoGeo | Platform::Fds => None,
            // No RetroAchievements for the Neo Geo Pocket and WonderSwan.
            Platform::Ngp | Platform::Ws => None,
        };
        // Where a multi-disc game remembers the disc in the drive.
        let disc_memory = (platform.disc() && linked_boot.is_none())
            .then(|| root.join(format!("{id}.disc")));
        // Second-instance Run-Ahead boots its copy from these, solo only.
        let runahead_secondary_spec = linked_boot.is_none().then(|| crate::runahead_secondary::Spec {
            core_file: core_file.to_path_buf(),
            system_dir: system_dir.clone(),
            scratch_dir: storage.join("RunAheadInstance"),
            rom: rom.to_path_buf(),
            options: core.options(),
            primary_id: core.instance_id(),
            native_video: !platform.handheld(),
            disc_memory: disc_memory.clone(),
        });
        let mut core: Box<dyn RetroCore> = match achievements.zip(console) {
            Some((service, console)) => service.wrap_for_console(Box::new(core), console),
            None => Box::new(core),
        };
        // bsnes keeps its battery itself, named after the ROM file and
        // written to the save directory when the game unloads, as in
        // RetroArch. Hand it the cart under its own name, so the file is
        // Saves/bsnes/<game>.srm like every other core's. Geolith does the
        // same with its MVS NVRAM and memory card (Saves/Geolith/<game>.nv,
        // .mcr; it has no libretro save RAM): upstream Slot aliases it too.
        // Nestopia writes an FDS game's disk the same way (<game>.sav), and
        // Beetle NeoPop (.flash) and RACE (.ngf) their flash, as in RetroArch.
        let named_rom = if (matches!(which, Core::Bsnes | Core::Geolith | Core::Neopop | Core::Race)
            || (which == Core::Nestopia && fds.is_some())) && linked_boot.is_none() {
            Some(named_rom_alias(storage, rom, rom_stem)?)
        } else { None };
        // A multi-disc game starts on the disc it was last played on, so its
        // save state (taken on that disc) resumes on it.
        if let Some(index) = crate::runahead_secondary::remembered_disc(rom, disc_memory.as_deref()) {
            core.set_initial_disc(index, rom);
        }
        core.load(named_rom.as_deref().unwrap_or(rom)).map_err(|e| load_error(which, platform, &e))?;
        let load_ms = opening_at.elapsed().as_millis();
        let restore_started = Instant::now();
        // With Share Saves, a GB/GBC cart switched between mGBA and Gambatte
        // brings its newer battery along; that core's older state must not resume.
        let carried_battery = linked_boot.is_none() && crate::gb_core_switch::sharing() && match
            crate::gb_core_switch::carry_battery_for(&root, rom_stem, which, platform, Some(rom)) {
            Ok(carried) => carried,
            Err(error) => {
                eprintln!("slot-konkr: battery carry from the other core skipped: {error}");
                false
            }
        };
        if carried_battery {
            log_launch_timing(&format!(
                "{}: newer battery from the other GB core, save state not resumed", which.text()));
        }
        let ram = std::fs::read(&save).or_else(|err| {
            if linked_boot.is_none() && err.kind() == std::io::ErrorKind::NotFound {
                // Migrate the pre-0.0.7 hashed cache non-destructively.
                std::fs::read(root.join(format!("{id}.{}.srm", which.as_str())))
                    .or_else(|_| {
                        if which == Core::Mgba {
                            std::fs::read(root.join(format!("{id}.srm")))
                        } else { Err(err) }
                    })
            } else { Err(err) }
        });
        if let Ok(ram) = ram {
            if let Err(error) = core.load_save_ram(&ram) {
                // Never continue with blank RAM and subsequently export it
                // over a verified shared save from the OTHER emulator.
                let marker = root.join(format!("{id}.{}.skip-resume.once", which.as_str()));
                if linked_boot.is_some() || marker.is_file() {
                    // A fresh Link session must never continue with blank
                    // battery data when the exact solo SRAM copy was refused.
                    // Abandon this isolated attempt and restore the solo core.
                    return Err(format!("Core rejected required GBA SRAM; originals preserved: {error}"));
                }
                eprintln!("slot-konkr: SRAM restore skipped: {error}");
            }
        }
        if let Ok(bytes) = std::fs::read(&rtc) {
            if let Err(error) = core.load_rtc(&bytes) {
                eprintln!("slot-konkr: RTC restore skipped: {error}");
            }
        }
        // Both Link cores start from this player's exact live SOLO snapshot
        // and private SRAM/RTC. mGBA wraps it as a two-GBA SLK1 container;
        // gpSP restores the original single-GBA state in a NEW sandboxed
        // core with the desired serial mode already set before ROM load.
        // Neither may silently restart at the title screen on a bad state.
        if let Some(solo) = linked_resume {
            if which == Core::Mgba {
                // Another cartridge or another BIOS: this console's state
                // fits only its own GBA. The other player's GBA starts fresh
                // and receives that player's own state in the exchange.
                let own_half_only = peer_rom.is_some() || peer_bios_option.is_some();
                let combined = if own_half_only {
                    let fresh = core.serialize().map_err(|e|
                        format!("Cannot capture the fresh Link pair: {e}"))?;
                    let player = if linked_boot == Some(Role::Host) { 0 } else { 1 };
                    crate::link_state::with_local_player(&fresh, player, solo)
                        .ok_or("Cannot restore own state without modifying peer cartridge")?
                } else { crate::link_state::pair(solo) };
                core.unserialize(&combined).map_err(|error|
                    format!("Cannot restore live solo game into Link engine: {error}"))?;
                let verified = core.serialize().map_err(|error|
                    format!("Cannot verify new SLK1 link session: {error}"))?;
                if !crate::link_state::is_pair(&verified) {
                    return Err("mGBA Link restored without two-GBA SLK1 state".into());
                }
                log_launch_timing(if own_half_only {
                    "mGBA Link: distinct ROMs or BIOS, own solo state only; private peer kept fresh"
                } else {
                    "mGBA Link: loaded live solo progress into isolated SLK1 pair"
                });
            } else {
                core.unserialize(solo).map_err(|error|
                    format!("Cannot restore live gpSP progress into private Link core: {error}"))?;
                let verified = core.serialize().map_err(|error|
                    format!("Cannot verify private gpSP Link restore: {error}"))?;
                crate::linked_storage::validate_solo_snapshot(&verified)?;
                log_launch_timing("gpSP Link: loaded solo progress into private libretro save directory");
            }
        }
        // Switching GBA emulation cores can import a newer battery save from
        // the other core. A stale same-core .state.auto would roll progress
        // backwards despite correct SRAM syncing. Kotlin stages a one-shot
        // marker ONLY when the imported save comes from the other core.
        let skip_resume_marker = root.join(format!("{id}.{}.skip-resume.once", which.as_str()));
        // The same guard after a session that saved in-game but ejected
        // without a state: the old auto-state is older than the battery.
        let stale_state = root.join(format!("{id}.{}.state-stale.once", which.as_str()));
        // Link sessions never consume a pending solo mGBA/gpSP
        // cross-core guard; it belongs exclusively to solo resume.
        let cross_core_import = linked_boot.is_none()
            && (skip_resume_marker.exists() || stale_state.exists());
        if cross_core_import {
            use std::time::{SystemTime, UNIX_EPOCH};
            let nonce = SystemTime::now().duration_since(UNIX_EPOCH)
                .map_err(|e| format!("Invalid system clock for state generation: {e}"))?
                .as_nanos();
            let key = format!("{id}.{}.gen-{nonce}", which.as_str());
            state = root.join(format!("{key}.state"));
            retroarch_export = root.join(format!("{key}.retroarch-export.state.auto"));
            // Fail closed BEFORE consuming the legacy one-shot guard: if
            // storage is unavailable the user cannot accidentally overwrite
            // old states or resume the wrong historical timeline.
            atomic_write(&generation_export_guard, b"preserve previous auto-state")
                .map_err(|e| format!("Cannot guard existing RetroArch states: {e}"))?;
            atomic_write(&generation_record, key.as_bytes())
                .map_err(|e| format!("Cannot record protected save-state generation: {e}"))?;
            for marker in [&skip_resume_marker, &stale_state] {
                if marker.exists() {
                    std::fs::remove_file(marker)
                        .map_err(|e| format!("Cannot clear cross-core resume guard: {e}"))?;
                }
            }
            log_launch_timing("Cross-core SRAM selected: new immutable state generation; old auto states protected");
        } else if linked_boot.is_none() {
            if let Some(key) = active_state_generation(&root, id, which)? {
                state = root.join(format!("{key}.state"));
                retroarch_export = root.join(format!("{key}.retroarch-export.state.auto"));
            }
        }
        let gambatte_legacy_export = which == Core::Gambatte && std::fs::read(&retroarch_import)
            .ok().and_then(|bytes| retroarch_state::decode(&bytes).ok())
            .is_some_and(|raw| crate::gambatte_state::lacks_sachen(&raw));
        if resume_state && linked_boot.is_none() && !cross_core_import && !carried_battery {
            // Prefer a successfully decoded RetroArch auto state, then the
            // Slot private state. A compressed/unrecognized external file is
            // kept intact and is NEVER interpreted as raw emulator memory.
            let external = std::fs::read(&retroarch_import)
                .ok().and_then(|bytes| match retroarch_state::decode(&bytes) {
                    // An older RetroArch Gambatte's state gets today's layout.
                    Ok(raw) if gambatte_legacy_export =>
                        Some(crate::gambatte_state::add_sachen(&raw).unwrap_or(raw)),
                    Ok(raw) => Some(raw),
                    Err(error) => {
                        eprintln!("slot-konkr: external {} savestate skipped: {error}", which.text());
                        None
                    }
                });
            let local = || std::fs::read(&state).or_else(|err| {
                if which == Core::Mgba && err.kind() == std::io::ErrorKind::NotFound {
                    std::fs::read(root.join(format!("{id}.state")))
                } else {
                    Err(err)
                }
            }).ok();
            // Re-entering solo after mGBA Link must resume the *fresh*
            // solo snapshot preserved before switching cores. Older
            // RetroArch imports must not silently roll back that timeline.
            let marker = state.with_extension("prefer-solo-after-link.once");
            let prefer_private = marker.is_file();
            let (chosen, used_private) = if state != root.join(format!("{id}.{}.state", which.as_str()))
                && generation_export_guard.is_file() {
                // A state deliberately skipped during SharedGBA migration
                // cannot reappear through an old external RetroArch auto.
                // Android lifts the guard once that old auto-state is backed
                // up and the generation's own state has reached RetroArch.
                (std::fs::read(&state).ok(), false)
            } else if prefer_private {
                match local() {
                    Some(bytes) => (Some(bytes), true),
                    None => (external, false),
                }
            } else { (external.or_else(local), false) };
            if let Some(bytes) = chosen {
                match core.unserialize(&bytes) {
                    Ok(()) if used_private => {
                        std::fs::remove_file(&marker).map_err(|e|
                            format!("Cannot clear one-shot solo-state guard: {e}"))?;
                    }
                    Ok(()) => {}
                    Err(error) => {
                        eprintln!("slot-konkr: {} state resume skipped: {error}", which.text());
                        // Android (Cloud Saves, 3.0.18) tells the player when a state it took
                        // from the cloud did not load; the game boots from its save as before.
                        note_resume_failed(&root, id, which, &error.to_string());
                    }
                }
            }
        }
        log_launch_timing(&format!(
            "Core init + ROM: {load_ms}ms, SRAM/RTC/state restore: {}ms, resume={resume_state}, total: {}ms",
            restore_started.elapsed().as_millis(), opening_at.elapsed().as_millis()
        ));
        let sample_rate = core.av_info().sample_rate.round() as i32;
        let fps = core.av_info().fps.clamp(30.0, 120.0);
        let flash_guard = mgba_flash_runahead_guard(rom, which, platform);
        let sma4_guard = sma4_runahead_guard(rom, platform);
        if flash_guard && linked_boot.is_none() {
            log_launch_timing("mGBA Flash safety: Run-Ahead OFF for Pokemon Gen III, including after End Link; gpSP unchanged");
        }
        if sma4_guard {
            log_launch_timing("Super Mario Advance 4: Run-Ahead OFF for mGBA/gpSP to protect SRAM");
        }
        // A worker only owns immutable copies of SOLO battery files. Private
        // Link sessions retain their existing synchronous checkpointing.
        // Thread startup failure safely falls back to the old GL writes.
        let battery_writer = if linked_boot.is_none() {
            match BatteryWriter::spawn() {
                Ok(worker) => Some(worker),
                Err(error) => {
                    log_launch_timing(&format!(
                        "F7 async battery unavailable; using synchronous writes: {error}"));
                    None
                }
            }
        } else { None };
        let opening_battery = core.save_ram_verified().ok().flatten().map(|ram| battery_hash(&ram));
        let mut session = Self {
            stale_state: linked_boot.is_none().then_some(stale_state), opening_battery,
            core, link: None, game_link: None, link_touched: false, home_netplay: None,
            link_peer_bios: peer_bios_option.is_some(), linked_boot, gpsp_serial,
            rom_path: rom.to_path_buf(), rom_stem: rom_stem.to_owned(), share_platform: platform, disc_memory,
            save, rtc, manual_export_prefix, state, retroarch_export,
            gambatte_legacy_export, ring,
            rewind: RewindThread::spawn(REWIND_BYTES), rewind_frames: 0,
            pointer_session: crate::pointer_input::next_session(),
            pointer_mode: crate::pointer_input::NONE, pointer_port: None, pointer_device: 0,
            pointer: slot_retro::Pointer::default(),
            frame_count: 0, palette_live, core_kind: which,
            full_pad: matches!(platform, Platform::Snes | Platform::Md | Platform::Psx | Platform::NeoGeo
                | Platform::Ws),
            upright: which == Core::BeetleCygne && ws_upright(rom),
            colour: colour_cart(platform, rom),
            // The Neo Geo Pocket and WonderSwan have no second pad: their
            // link cable is another console.
            second_player: !platform.handheld() && !matches!(platform, Platform::Ngp | Platform::Ws), port2: 0, layouts: [None, None], fds,
            blending: None, slot_blending: crate::frame_blend::Mode::Off,
            runahead_video: Vec::new(), runahead_size: (0, 0), runahead_state: Vec::new(),
            // bsnes shows the frame before an unserialize on the first run
            // after it, so a predicted picture would be stale: no Run-Ahead.
            runahead_unavailable: which == Core::Bsnes,
            runahead_rollback_failed: false,
            runahead_discard_confirm: false,
            runahead_probe: RunaheadProbe::default(),
            runahead_secondary_spec, runahead_secondary: None,
            runahead_secondary_unavailable: false,
            preempt: crate::preemptive::Preempt::default(),
            last_step_timings: FrameStepTimings::default(),
            mgba_flash_runahead_guard: flash_guard,
            kept_flash_save: false,
            sma4_runahead_guard: sma4_guard,
            solar, motion, sun_luminance: None, sun_auto_minutes: None,
            pending_undo: None, last_sram: Instant::now(), battery_writer,
            cheat_file: linked_boot.is_none()
                .then(|| crate::cheats::saved_path(storage, platform, rom_stem)),
            cheats: Vec::new(),
            sample_rate: core_sample_rate(sample_rate),
            fps,
        };
        // The handheld's default sun until the runtime applies this game's own.
        let light = slot_retro::sensors::available() & slot_retro::sensors::ILLUMINANCE != 0;
        session.set_sun(crate::emulation::default_sun(light));
        if let Some(path) = session.cheat_file.as_ref() {
            session.cheats = crate::cheats::read_saved(path);
            if !session.cheats.is_empty() {
                log_launch_timing(&format!("Cheats: {} turned on", session.cheats.len()));
                session.apply_cheats();
            }
        }
        session.publish_pointer_devices();
        Ok(session)
    }

    /// The cheats turned on for this game.
    pub fn cheats(&self) -> &[crate::cheats::Cheat] { &self.cheats }

    /// Cheats belong to a solo game (Multiplayer boots a private one).
    pub fn takes_cheats(&self) -> bool { self.cheat_file.is_some() }

    /// Turn on these cheats (and off every other), kept for the next start.
    pub fn set_cheats(&mut self, cheats: Vec<crate::cheats::Cheat>) -> Result<(), String> {
        let path = self.cheat_file.clone().ok_or("No cheats during Multiplayer")?;
        crate::cheats::write_saved(&path, &cheats).map_err(|e| e.to_string())?;
        self.cheats = cheats;
        self.apply_cheats();
        Ok(())
    }

    /// Hand the cheats to the core (and Run-Ahead's copy): none while
    /// another console plays along, or the two would drift apart.
    fn apply_cheats(&mut self) {
        let codes: Vec<String> = if self.cheat_file.is_none() || self.in_multiplayer() {
            Vec::new()
        } else {
            self.cheats.iter().map(|cheat| cheat.code.clone()).collect()
        };
        self.core.set_cheats(&codes);
        if let Some(copy) = self.runahead_secondary.as_mut() { copy.set_cheats(&codes); }
        self.runahead_video.clear();
        self.preempt.clear();
    }

    /// The second local player's buttons for the next frames. Ignored by
    /// Game Boy games and during Multiplayer, where port 2 is the other
    /// console's.
    pub fn set_port2(&mut self, buttons: u16) {
        self.port2 = if self.second_player { buttons } else { 0 };
    }

    /// Both ports' Controls, resolved by the runtime for this game.
    pub fn set_layouts(&mut self, layouts: [crate::controls::Resolved; 2]) {
        self.layouts = layouts.map(Some);
    }

    pub fn has_layouts(&self) -> bool { self.layouts[0].is_some() }

    /// What L1/R1 do on Port 1 where the console has no such buttons.
    pub fn shoulder_role(&self) -> Option<crate::controls::ShoulderRole> {
        self.layouts[0].as_ref().and_then(|layout| layout.shoulders)
    }

    /// Port 1's C / Z role (as L1 / R1's).
    pub fn cz_role(&self) -> Option<crate::controls::ShoulderRole> { self.cz_role_on(0) }

    pub fn cz_role_on(&self, port: usize) -> Option<crate::controls::ShoulderRole> {
        self.layouts[port].as_ref().and_then(|layout| layout.cz)
    }

    /// slot.'s buttons on `port` as the core reads them on `frame`.
    fn pad(&self, port: usize, buttons: ButtonMask, turbo: bool, frame: u32) -> ButtonMask {
        let pad = match &self.layouts[port] {
            Some(layout) => ButtonMask(layout.apply(buttons.0, frame)),
            // Without Controls the core gets slot.'s buttons as they are, but
            // never C or Z: their bits are L3 and R3 to a core.
            None => {
                let cz = if self.share_platform == Platform::Psx { 0 }
                    else { crate::controls::bit::C | crate::controls::bit::Z };
                pad_buttons(self.full_pad, ButtonMask(buttons.0 & !cz), turbo, frame)
            }
        };
        // An FDS disk change's L / R, after Controls took L1 / R1 away.
        let disk = if port == 0 { self.fds.as_ref().map_or(0, |d| d.bits(frame)) } else { 0 };
        ButtonMask(pad.0 | disk)
    }

    /// An FDS game on FCEUmm or Nestopia: its Change Disk rows.
    pub fn fds_drive(&self) -> Option<&crate::fds_disk::Drive> { self.fds.as_ref() }

    /// Start an FDS disk change on the next real frame. False when this
    /// isn't an FDS game, the action doesn't apply, or one is running.
    pub fn change_disk(&mut self, action: crate::fds_disk::DiskAction) -> bool {
        if self.in_multiplayer() { return false; }
        let frame = self.frame_count;
        let started = self.fds.as_mut().is_some_and(|d| d.start(action, frame));
        if started {
            // Run-Ahead and Preemptive Frames sit the change out.
            self.runahead_video.clear();
            self.preempt.clear();
        }
        started
    }

    /// A disk change is pressing its buttons: no speculative frames.
    fn disk_busy(&self) -> bool {
        self.fds.as_ref().is_some_and(|d| d.busy(self.frame_count))
    }

    /// Port 2 as the core gets it on `frame`: turbo and X/Y like port 1.
    fn port2_at(&self, turbo: bool, frame: u32) -> ButtonMask {
        if !self.second_player || self.in_multiplayer() || self.port2 == 0 {
            return ButtonMask::default();
        }
        self.pad(1, ButtonMask(self.port2), turbo, frame)
    }

    /// Both ports, as Preemptive Frames compares them.
    fn both_ports(&self, buttons: u16) -> u32 {
        let port2 = if self.second_player && !self.in_multiplayer() { self.port2 } else { 0 };
        u32::from(buttons) | u32::from(port2) << 16
    }

    /// False while cable lockstep is awaiting the other player. The caller
    /// must not subtract an emulated-frame budget until this returns true.
    pub fn advance(&mut self, buttons: u16, turbo: bool, record_rewind: bool) -> bool {
        self.last_step_timings = FrameStepTimings::default();
        if self.runahead_rollback_failed { return false; }
        // A suspended or ended Multiplayer session must not fall through
        // to core.run_frame() merely because self.link became None. This
        // also handles Android onPause outside the Multiplayer overlay.
        if !emulation_may_advance(self.link_touched, self.link.is_some()) {
            return false;
        }
        if self.game_link.as_ref().is_some_and(|link| !link.may_run()) { return false; }
        self.runahead_video.clear();
        self.follow_light_sensor();
        if self.link.is_none() && !self.preempt_before_frame(buttons, turbo) { return false; }
        let pressed = ButtonMask(buttons);
        let mapped = self.pad(0, pressed, turbo, self.frame_count);
        let port2 = self.port2_at(turbo, self.frame_count);
        self.core.set_port2(port2);
        let pointer_given = self.pointer_port.is_some().then_some(self.pointer);
        if self.pointer_port.is_some() {
            self.core.set_pointer(self.pointer);
            // Motion counts once, in this frame.
            self.pointer.dx = 0;
            self.pointer.dy = 0;
        }
        let core_started = Instant::now();
        let advanced = if let Some(link) = self.link.as_mut() {
            matches!(link.frame(self.core.as_mut(), mapped), LinkFrame::Advanced)
        } else {
            self.core.run_frame(mapped);
            true
        };
        self.last_step_timings.core_us = core_started.elapsed().as_micros() as u64;
        // The motion was this frame's: speculative and preemptive re-runs
        // after it must not move the mouse again (review 2026-11-29).
        if let Some(given) = pointer_given.filter(|p| p.dx != 0 || p.dy != 0) {
            self.core.set_pointer(slot_retro::Pointer { dx: 0, dy: 0, ..given });
        }
        if !advanced { return false; }
        self.frame_count = self.frame_count.wrapping_add(1);
        if let Some(drive) = self.fds.as_mut() { drive.finish(self.frame_count); }
        if record_rewind && !self.in_multiplayer() {
            self.rewind_frames += 1;
            if self.rewind_frames >= REWIND_CAPTURE_FRAMES {
                self.rewind_frames = 0;
                // Original XOR/LZ4 history; never export it to RetroArch.
                let capture_started = Instant::now();
                if let Ok(snapshot) = self.core.serialize() {
                    if self.rewind.push(snapshot) {
                    }
                }
                self.last_step_timings.rewind_work_us =
                    capture_started.elapsed().as_micros() as u64;
            }
        } else { self.rewind_frames = 0; }
        if self.last_sram.elapsed() >= SRAM_PERIOD && !self.netplay_guest() {
            let battery_started = Instant::now();
            self.save_sram();
            self.last_step_timings.periodic_battery_us =
                battery_started.elapsed().as_micros() as u64;
        }
        true
    }

    pub(crate) fn last_step_timings(&self) -> FrameStepTimings {
        self.last_step_timings
    }

    /// The pinned mGBA libretro core is SINGLE-PLAYER (it ignores controller
    /// port 1 and never registers a netpacket interface). gpSP is the ONLY
    /// installed core with genuine GBA serial/RFU netpacket callbacks. Both
    /// Cable and Wireless therefore use gpSP's network interface, never the
    /// simulated two-input single-core path used by original Slot tests.
    pub fn begin_multiplayer(&mut self, role: Role, mode: LinkKind,
                             transport: Box<dyn LinkChannel>) -> Result<(), String> {
        if self.link.is_some() { return Err("Already linked".into()); }
        if self.link_touched {
            return Err("Relaunch cartridge before another link".into());
        }
        // Both cores are booted in immutable fresh private Link sessions.
        // For gpSP that includes libretro's GET_SAVE_DIRECTORY, not only
        // Slot's own SRAM/RTC writers. Refuse an in-place solo gpSP Link.
        let Some(boot_role) = self.linked_boot else {
            return Err("Reopen the core in a private Link session before connecting".into());
        };
        if boot_role != role {
            return Err("Private Link session role does not match network role".into());
        }
        match self.core_kind {
            Core::Mgba => {
                if mode != LinkKind::Cable || self.core.supports_netpacket() {
                    return Err("mGBA Link requires Cable lockstep".into());
                }
                let state = self.core.serialize().map_err(|e| e.to_string())?;
                if !crate::link_state::is_pair(&state) {
                    return Err("mGBA Link core did not initialize an SLK1 two-GBA state".into());
                }
            }
            Core::Gpsp => {
                if !self.core.supports_netpacket() {
                    return Err("gpSP did not register GBA serial/RFU netpacket callbacks".into());
                }
            }
            other => return Err(format!("{} has no Slot Link support", other.text())),
        }
        let mut link = LinkPlay::begin(self.core.as_mut(), role, mode, transport)?;
        if self.link_peer_bios { link = link.without_bios_check(); }
        self.link = Some(link);
        self.link_touched = true;
        self.runahead_video.clear();
        self.preempt.clear();
        self.rewind_frames = 0;
        self.pending_undo = None;
        Ok(())
    }

    /// Gambatte keeps playing its own solo game; Game Link only plugs the
    /// core's serial port into the other console. Run-Ahead, rewind and
    /// states stay off meanwhile: a replayed frame would resend its bytes.
    pub fn begin_game_link(&mut self, role: Role, host: std::net::Ipv4Addr,
                           transport: Box<dyn LinkChannel>) -> Result<(), String> {
        if self.core_kind != Core::Gambatte { return Err("Game Link needs Gambatte".into()); }
        if self.in_multiplayer() || self.link.is_some() { return Err("Already linked".into()); }
        if self.runahead_rollback_failed { return Err("Unsafe Run-Ahead state; Link blocked".into()); }
        self.game_link = Some(crate::gb_netlink::GameLink::begin(
            self.core.as_mut(), role, host, transport));
        if !self.cheats.is_empty() { self.apply_cheats(); }
        self.runahead_video.clear();
        self.preempt.clear();
        self.rewind_frames = 0;
        self.pending_undo = None;
        Ok(())
    }

    /// NES, SNES and Mega Drive play like RetroArch netplay: both devices
    /// run the same console from Host's state, Host's buttons on port 1 and
    /// Join's on port 2. Host keeps playing its own game; Join's game is
    /// saved first and comes back when the session ends.
    pub fn begin_home_netplay(&mut self, role: Role,
                              transport: Box<dyn LinkChannel>) -> Result<(), String> {
        if !self.core_kind.netplay() {
            return Err(format!("{} has no Multiplayer", self.core_kind.text()));
        }
        if self.in_multiplayer() || self.link.is_some() { return Err("Already linked".into()); }
        if self.runahead_rollback_failed { return Err("Unsafe Run-Ahead state; Link blocked".into()); }
        // Both sides keep a durable copy of their own progress first.
        self.save_for_eject(true)?;
        let own = match role {
            Role::Host => None,
            Role::Join => Some(self.core.serialize().map_err(|e| e.to_string())?),
        };
        let link = LinkPlay::begin(self.core.as_mut(), role, LinkKind::Cable, transport)?
            .without_bios_check();
        self.link = Some(link);
        self.home_netplay = Some(HomeNetplay { own });
        if !self.cheats.is_empty() { self.apply_cheats(); }
        self.runahead_video.clear();
        self.preempt.clear();
        if let Some(drive) = self.fds.as_mut() { drive.cancel(); }
        self.rewind_frames = 0;
        self.pending_undo = None;
        Ok(())
    }

    /// Join is playing Host's game: nothing of it may reach Join's saves.
    fn netplay_guest(&self) -> bool {
        self.home_netplay.as_ref().is_some_and(|net| net.own.is_some())
    }

    pub fn home_netplay(&self) -> bool { self.home_netplay.is_some() }

    /// A second local player plays now: a home console game outside
    /// Multiplayer (Settings > Controls, Port 2).
    pub fn takes_port2(&self) -> bool { self.second_player && !self.in_multiplayer() }

    /// A WonderSwan game held upright (turned on screen).
    pub fn upright(&self) -> bool { self.upright }

    /// A Neo Geo Pocket Color or WonderSwan Color game.
    pub fn colour(&self) -> bool { self.colour }

    /// A home console game whose port 2 is the other console's right now.
    pub fn port2_is_remote(&self) -> bool { self.second_player && self.in_multiplayer() }

    pub(crate) fn in_multiplayer(&self) -> bool {
        self.link_touched || self.linked_boot.is_some() || self.game_link.is_some()
            || self.home_netplay.is_some()
    }

    pub fn link_fault(&self) -> Option<LinkError> {
        self.link.as_ref().and_then(|link| link.fault())
            .or_else(|| self.game_link.as_ref().and_then(|link| link.fault()))
    }

    pub fn linked(&self) -> bool { self.link.is_some() || self.game_link.is_some() }

    /// Keep the connected gameplay session alive while a native overlay
    /// is open. The peer stops at its next emulation callback without
    /// sending any artificial GBA serial packets.
    pub fn set_link_paused(&mut self, paused: bool) {
        if let Some(link) = self.link.as_mut() { link.set_local_paused(paused); }
        if let Some(link) = self.game_link.as_mut() { link.set_local_paused(paused); }
    }

    /// An ended link must never become a local solo timeline. Eject and
    /// reopen the ROM to reinitialize both save and emulation state safely.
    pub fn requires_relaunch(&self) -> bool {
        self.link_touched && self.link.is_none()
    }

    pub fn core_kind(&self) -> Core { self.core_kind }
    pub fn loaded_serial(&self) -> &'static str { self.gpsp_serial }
    pub fn rom_path(&self) -> &Path { &self.rom_path }
    pub fn rom_stem(&self) -> &str { &self.rom_stem }

    /// Share Core Saves: after a save, copy this battery into the other
    /// core's save when that one hasn't moved on (gb_core_switch). Returns
    /// that core's name when its save was rewritten, so the app updates its
    /// folder copy too. GBA is shared by the app itself.
    pub fn mirror_shared_battery(&self) -> Option<&'static str> {
        if self.linked_boot.is_some() || self.link_touched || !crate::gb_core_switch::sharing() {
            return None;
        }
        let root = self.save.parent()?.parent()?;
        match crate::gb_core_switch::share_mirror(root, &self.rom_stem, self.core_kind,
                                                  self.share_platform, Some(&self.rom_path)) {
            Ok(true) => crate::gb_core_switch::other_core_text(self.core_kind, self.share_platform),
            Ok(false) => None,
            Err(error) => {
                log_launch_timing(&format!("Shared save copy to the other core skipped: {error}"));
                None
            }
        }
    }
    pub fn is_link_sandbox(&self) -> bool { self.linked_boot.is_some() || self.link_touched }

    /// After an attempted Link boot fails, the newly loaded solo core may
    /// have silently ignored an old/unreadable state during open_internal().
    /// Require an explicit successful deserialize of the live pre-Link bytes
    /// before calling the solo timeline recovered. No ROM title reset, no
    /// fallback to an arbitrary external RetroArch auto-state.
    pub fn restore_checkpoint_after_link_failure(&mut self,
                                                  saved: &[u8]) -> Result<(), String> {
        if self.linked_boot.is_some() || self.link_touched {
            return Err("Cannot restore a solo checkpoint inside a Link session".into());
        }
        // A previous real-frame battery copy cannot land after recovery.
        self.flush_periodic_battery();
        restore_solo_checkpoint_to_core(self.core.as_mut(), saved)?;
        // Clear presentation/input time travel from any pre-recovery state.
        self.runahead_video.clear();
        self.preempt.clear();
        self.rewind_frames = 0;
        self.pending_undo = None;
        Ok(())
    }

    /// Save the solo state before replacing the entire libretro core with
    /// the linked dual-GBA engine. Abort rather than discard solo progress.
    pub fn preserve_solo_for_link(&mut self) -> Result<Vec<u8>, String> {
        if self.runahead_rollback_failed { return Err("Unsafe Run-Ahead state; Link checkpoint blocked".into()); }
        if self.linked_boot.is_some() || self.link_touched {
            return Err("Only a clean solo game can start mGBA Link".into());
        }
        // A periodic save must not complete after this Link checkpoint and
        // replace the fresh solo state with an earlier battery generation.
        self.flush_periodic_battery();
        // A13: never seed a Pokémon Cable session from a malformed FLASH1M
        // image. The in-memory core can differ from the verified disk save,
        // so check it BEFORE writing the checkpoint or dropping the solo core.
        let battery = self.core.save_ram_verified()
            .map_err(|e| format!("Cannot read active battery before Link: {e}"))?;
        self.ensure_pokemon_flash(battery.as_deref(), "before Link")?;
        let bytes = self.core.serialize().map_err(|e| e.to_string())?;
        crate::linked_storage::validate_solo_snapshot(&bytes)?;
        atomic_write(&self.state, &bytes).map_err(|e| format!("Cannot preserve solo state: {e}"))?;
        if let Some(data) = battery {
            atomic_write(&self.save, &data).map_err(|e| format!("Cannot preserve solo SRAM: {e}"))?;
        }
        if let Some(data) = self.core.save_rtc() {
            atomic_write(&self.rtc, &data).map_err(|e| format!("Cannot preserve solo RTC: {e}"))?;
        }
        // One-time recovery preference. It leaves the RetroArch import file
        // intact and is cleared only after successful private state restore.
        atomic_write(&self.state.with_extension("prefer-solo-after-link.once"), b"1")
            .map_err(|e| format!("Cannot record solo recovery guard: {e}"))?;
        Ok(bytes)
    }

    /// Capture the player's own live GBA BEFORE the transport or core is
    /// destroyed. mGBA's SLK1 container has both consoles; only the local
    /// role may be extracted. gpSP already has one local GBA.
    fn ensure_pokemon_flash(&self, ram: Option<&[u8]>, stage: &str) -> Result<(), String> {
        if !self.mgba_flash_runahead_guard { return Ok(()); }
        let Some(bytes) = ram else {
            return Err(format!("Pokémon FLASH1M unavailable {stage}; solo save protected"));
        };
        if pokemon_flash_complete_bank_count(bytes) == 0 {
            log_launch_timing(&format!("Pokémon FLASH1M rejected {stage}: no complete checksum-valid save bank"));
            return Err(format!("Pokémon FLASH1M invalid {stage}; solo save protected"));
        }
        Ok(())
    }

    pub fn prepare_solo_rejoin(&mut self) -> Result<SoloRejoin, String> {
        let role = self.linked_boot.ok_or("Not a private multiplayer game")?;
        if !self.link_touched { return Err("Link was never started".into()); }
        let full = self.core.serialize().map_err(|e| format!("Cannot capture Link progress: {e}"))?;
        let snapshot = if self.core_kind == Core::Mgba {
            let player = if role == Role::Host { 0 } else { 1 };
            crate::link_state::local(&full, player)
                .ok_or("Cannot extract local mGBA from SLK1 pair")?
        } else { full };
        crate::linked_storage::validate_solo_snapshot(&snapshot)?;
        let ram = self.core.save_ram_verified()
            .map_err(|e| format!("Cannot read active Link battery: {e}"))?;
        // A13: a corrupt local Link player must never become the solo save,
        // even when its SLK1 snapshot itself deserializes correctly.
        self.ensure_pokemon_flash(ram.as_deref(), "after Link")?;
        let rtc = self.core.save_rtc();
        let root = self.save.parent().ok_or("No private Link save root")?;
        let baseline = |name: &str| -> Result<Option<Vec<u8>>, String> {
            match std::fs::read(root.join(name)) {
                Ok(data) => Ok(Some(data)),
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
                Err(e) => Err(format!("Cannot read Link baseline {name}: {e}")),
            }
        };
        let expected_ram = baseline(&format!("{}.prelink.srm", self.rom_stem))?;
        let expected_rtc = baseline(&format!("{}.prelink.rtc", self.rom_stem))?;
        let expected_state = std::fs::read(root.join("prelink.state"))
            .map_err(|e| format!("Missing pre-Link solo checkpoint: {e}"))?;
        crate::linked_storage::validate_solo_snapshot(&expected_state)?;
        let expected_ra_export = baseline("prelink.retroarch-export.state.auto")?;
        let expected_ra_export_name = std::fs::read_to_string(
            root.join("prelink.retroarch-export-target.name"))
            .map_err(|e| format!("Missing pre-Link RetroArch export identity: {e}"))?;
        if expected_ra_export_name.len() > 220 ||
            !expected_ra_export_name.ends_with(".retroarch-export.state.auto") ||
            !expected_ra_export_name.bytes().all(|b|
                b.is_ascii_alphanumeric() || b == b'.' || b == b'-') {
            return Err("Invalid pre-Link RetroArch generation identity".into());
        }
        // Always preserve the final native local snapshot in the isolated
        // private history even if a later solo recovery fails.
        atomic_write(&root.join("last-local-gba.state"), &snapshot)
            .map_err(|e| format!("Cannot preserve recovered Link state: {e}"))?;
        if let Some(ref bytes) = ram {
            atomic_write(&self.save, bytes)
                .map_err(|e| format!("Cannot preserve recovered Link SRAM: {e}"))?;
        }
        if let Some(ref bytes) = rtc {
            atomic_write(&self.rtc, bytes)
                .map_err(|e| format!("Cannot preserve recovered Link RTC: {e}"))?;
        }
        Ok(SoloRejoin { snapshot, ram, rtc, expected_ram, expected_rtc,
            expected_state, expected_ra_export, expected_ra_export_name })
    }

    /// The rebuilt core must be an ordinary single-GBA SOLO context.
    /// No link-specific state, netpacket callback, RA evaluator or network
    /// transport is carried into it. Verify the exact live checkpoint.
    pub fn restore_local_after_link(&mut self, rejoin: &SoloRejoin) -> Result<(), String> {
        if self.linked_boot.is_some() || self.link_touched || self.link.is_some() {
            return Err("Refusing to resume Link data in non-solo core".into());
        }
        self.ensure_pokemon_flash(rejoin.ram.as_deref(), "while restoring solo")?;
        restore_solo_checkpoint_to_core(self.core.as_mut(), &rejoin.snapshot)?;
        if let Some(ram) = rejoin.ram.as_deref() {
            self.core.load_save_ram(ram)
                .map_err(|e| format!("Core rejected local Link SRAM: {e}"))?;
        }
        if let Some(rtc) = rejoin.rtc.as_deref() {
            self.core.load_rtc(rtc)
                .map_err(|e| format!("Core rejected local Link RTC: {e}"))?;
        }
        self.runahead_video.clear();
        self.preempt.clear();
        self.rewind_frames = 0;
        self.pending_undo = None;
        Ok(())
    }

    /// Atomically switch the saved SOLO progress to its just-detached local
    /// GBA only when its pre-Link baseline is still untouched. Immutable
    /// before/after backup generations survive a crash or future conflict.
    pub fn commit_rejoined_solo(&mut self, rejoin: &SoloRejoin)
        -> Result<std::path::PathBuf, String> {
        if self.linked_boot.is_some() || self.link_touched || self.link.is_some() {
            return Err("A Link sandbox cannot promote itself to SOLO".into());
        }
        // If another worker really changed the active generation, still
        // refuse all publication. Only the false legacy-vs-generation
        // mismatch is fixed. This runs before ANY promotion writes.
        if !export_path_matches_snapshot(&self.retroarch_export,
            &rejoin.expected_ra_export_name) {
            return Err("Active RetroArch save generation changed during Link; original solo save protected".into());
        }
        // No publication to SOLO unless the new core has the exact local
        // FLASH and at least one complete generation after the transition.
        let battery = self.core.save_ram_verified()
            .map_err(|e| format!("Cannot verify active battery before promotion: {e}"))?;
        self.ensure_pokemon_flash(battery.as_deref(), "before promotion")?;
        let resumed = self.core.serialize()
            .map_err(|e| format!("Cannot verify resumed solo state: {e}"))?;
        crate::linked_storage::validate_solo_snapshot(&resumed)?;
        if let Some(expected) = rejoin.ram.as_deref() {
            if battery.as_deref() != Some(expected) {
                return Err("Recovered solo SRAM differs from Link original; refusing promotion".into());
            }
        }
        let compressed = retroarch_state::encode(&resumed)
            .map_err(|e| format!("Cannot encode resumed RetroArch state: {e}"))?;
        let backup_root = self.save.parent()
            .and_then(|d| d.parent())
            .ok_or("Missing Slot Saves root")?
            .join("LinkPromotions");
        let promotions = [
            crate::linked_storage::PromotionFile {
                path: self.save.as_path(), expected: rejoin.expected_ram.as_deref(),
                after: rejoin.ram.as_deref(),
            },
            crate::linked_storage::PromotionFile {
                path: self.rtc.as_path(), expected: rejoin.expected_rtc.as_deref(),
                after: rejoin.rtc.as_deref(),
            },
            crate::linked_storage::PromotionFile {
                path: self.state.as_path(), expected: Some(&rejoin.expected_state),
                after: Some(&resumed),
            },
            crate::linked_storage::PromotionFile {
                path: self.retroarch_export.as_path(),
                expected: rejoin.expected_ra_export.as_deref(),
                after: Some(&compressed),
            },
        ];
        let backup = crate::linked_storage::promote_player_files(&backup_root, &promotions)?;
        // A stale RetroArch external auto-state might still exist. Always
        // prefer newly promoted private progress at least on the next launch.
        atomic_write(&self.state.with_extension("prefer-solo-after-link.once"), b"1")
            .map_err(|e| format!("Link progress committed but resume guard failed: {e}"))?;
        self.last_sram = Instant::now();
        Ok(backup)
    }

    pub fn wireless_capable(&self) -> bool {
        self.core_kind == Core::Gpsp && self.core.supports_netpacket()
    }

    pub fn end_multiplayer(&mut self) {
        if let Some(mut link) = self.link.take() {
            link.end(self.core.as_mut());
        }
        if let Some(mut link) = self.game_link.take() {
            link.end(self.core.as_mut());
        }
        if let Some(net) = self.home_netplay.take() {
            if let Some(own) = net.own {
                if let Err(error) = self.core.unserialize(&own) {
                    // The core still holds Host's game: it must never reach
                    // Join's battery, state or RetroArch files. Stop it as an
                    // ended Link: no frame runs and nothing is saved until the
                    // cartridge is relaunched, which resumes Join's own game
                    // as saved when the session began.
                    log_launch_timing(&format!(
                        "Netplay: own game not restored ({error}); eject to resume it"));
                    self.link_touched = true;
                }
            }
        }
        if !self.cheats.is_empty() { self.apply_cheats(); }
        self.runahead_video.clear();
        self.preempt.clear();
        self.rewind_frames = 0;
    }

    pub fn mgba_flash_runahead_blocked(&self) -> bool { self.mgba_flash_runahead_guard }
    /// True once after Save & Eject kept the in-game save on disk.
    pub fn take_kept_flash_save(&mut self) -> bool { std::mem::take(&mut self.kept_flash_save) }
    pub fn sma4_runahead_blocked(&self) -> bool { self.sma4_runahead_guard }

    /// True only after prediction has mutated the core and full restoration
    /// failed. Treat all save paths as unsafe until a fresh session is loaded.
    pub fn runahead_rollback_failed(&self) -> bool { self.runahead_rollback_failed }

    /// Require two deliberate Exit actions before discarding a poisoned
    /// in-memory session. Do not touch existing on-disk checkpoints.
    pub fn confirm_rollback_discard(&mut self) -> bool {
        if !self.runahead_rollback_failed { return false; }
        if self.runahead_discard_confirm { true }
        else { self.runahead_discard_confirm = true; false }
    }

    pub fn runahead_supported(&self) -> bool {
        !self.mgba_flash_runahead_guard && !self.sma4_runahead_guard
            && !self.in_multiplayer()
            && self.link.is_none() && !self.runahead_unavailable
            && self.core.speculative_audio_supported()
    }

    /// Reset after each telemetry interval without touching persistent game state.
    pub(crate) fn take_runahead_probe(&mut self) -> RunaheadProbe {
        std::mem::take(&mut self.runahead_probe)
    }

    /// Roll back both standard libretro state and core-specific transient
    /// audio: gpSP's sound ring, or mGBA's converter/filter/queue sidecar.
    pub fn prepare_runahead(&mut self, buttons: u16, turbo: bool, frames: u8) {
        let started = Instant::now();
        self.runahead_video.clear();
        if frames == 0 || frames > 2 || self.runahead_rollback_failed || self.mgba_flash_runahead_guard ||
            self.sma4_runahead_guard ||
            self.runahead_unavailable || self.in_multiplayer() || self.disk_busy() { return; }
        if self.prepare_runahead_second_instance(buttons, turbo, frames) { return; }
        if !self.core.speculative_audio_supported() {
            self.runahead_probe.failures += 1;
            self.runahead_unavailable = true;
            log_launch_timing("Run-Ahead disabled: core has no safe speculative audio support");
            return;
        }
        if let Err(error) = self.core.serialize_into(&mut self.runahead_state) {
            self.runahead_probe.failures += 1;
            self.runahead_unavailable = true;
            log_launch_timing(&format!("Run-Ahead disabled: serialize failed: {error}"));
            return;
        }
        if let Err(error) = self.core.capture_speculative_audio() {
            self.runahead_probe.failures += 1;
            self.runahead_unavailable = true;
            log_launch_timing(&format!("Run-Ahead disabled: audio snapshot failed: {error}"));
            return;
        }
        let snapshot_us = started.elapsed().as_micros() as u64;
        let predicted = Instant::now();
        let pressed = ButtonMask(buttons);
        // Turbo flips every three REAL frames. Each predicted frame must
        // sample its own future phase; reusing one mask for all offsets
        // predicts incorrect key presses across a three-frame boundary.
        for future in 0..frames {
            let frame = self.frame_count.wrapping_add(u32::from(future));
            let mapped = self.pad(0, pressed, turbo, frame);
            let port2 = self.port2_at(turbo, frame);
            self.core.set_port2(port2);
            self.core.run_speculative_frame(mapped);
            // Discard predicted audio without reallocating libretro's buffer.
            self.core.discard_audio();
        }
        self.runahead_video.extend_from_slice(self.core.video_xrgb8888());
        self.runahead_size = self.core.video_size();
        let speculative_us = predicted.elapsed().as_micros() as u64;
        let restore_started = Instant::now();
        let restored = self.core.restore_speculative_state(&self.runahead_state)
            .and_then(|_| self.core.restore_speculative_audio());
        let restore_us = restore_started.elapsed().as_micros() as u64;
        self.runahead_probe.calls = self.runahead_probe.calls.saturating_add(1);
        self.runahead_probe.snapshots_us += snapshot_us;
        self.runahead_probe.speculative_us += speculative_us;
        self.runahead_probe.restores_us += restore_us;
        self.runahead_probe.max_us = self.runahead_probe.max_us.max(
            started.elapsed().as_micros() as u64);
        if let Err(error) = restored {
            self.runahead_probe.failures += 1;
            // A speculative frame HAS mutated the core. Disabling Run-Ahead
            // alone would continue gameplay and silently overwrite a valid
            // save with the wrong timeline. Fail CLOSED: freeze the session,
            // reject every automatic/export/manual/periodic save and only
            // allow a separately confirmed discard without writing.
            self.runahead_video.clear();
            self.runahead_unavailable = true;
            self.runahead_rollback_failed = true;
            log_launch_timing(&format!(
                "Run-Ahead ROLLBACK FAILED: session quarantined, ALL saves disabled: {error}"));
        }

    }

    /// RetroArch "second instance" Run-Ahead. Returns false when the copy is
    /// unavailable, so the caller uses the single-instance path instead.
    /// The real core is only serialized, never rewound: a failure here can
    /// never corrupt the real timeline.
    fn prepare_runahead_second_instance(&mut self, buttons: u16, turbo: bool, frames: u8) -> bool {
        if self.runahead_secondary_unavailable { return false; }
        let started = Instant::now();
        if self.runahead_secondary.is_none() {
            let Some(spec) = self.runahead_secondary_spec.as_ref() else {
                self.runahead_secondary_unavailable = true;
                return false;
            };
            let battery = self.core.save_ram_verified().ok().flatten();
            match crate::runahead_secondary::open(spec, battery.as_deref()) {
                Ok(copy) => {
                    log_launch_timing(&format!(
                        "Run-Ahead second instance ready in {}ms", started.elapsed().as_millis()));
                    let mut copy = copy;
                    // The lower screen's mouse / gun, plugged in the copy too.
                    if let Some(port) = self.pointer_port {
                        copy.set_port_device(port, self.pointer_device);
                        copy.set_pointer(slot_retro::Pointer { dx: 0, dy: 0, ..self.pointer });
                    }
                    self.runahead_secondary = Some(copy);
                    if !self.cheats.is_empty() { self.apply_cheats(); }
                    if self.solar.is_some() {
                        let luminance = self.sun_luminance.unwrap_or_else(||
                            crate::emulation::lux_luminance(slot_retro::sensors::illuminance()));
                        if let Some(copy) = self.runahead_secondary.as_mut() { copy.set_sun(luminance); }
                    }
                }
                Err(error) => {
                    self.runahead_secondary_unavailable = true;
                    log_launch_timing(&format!(
                        "Run-Ahead second instance unavailable, using single instance: {error}"));
                    return false;
                }
            }
        }
        if let Err(error) = self.core.serialize_into(&mut self.runahead_state) {
            self.runahead_probe.failures += 1;
            self.runahead_unavailable = true;
            log_launch_timing(&format!("Run-Ahead disabled: serialize failed: {error}"));
            return true;
        }
        let snapshot_us = started.elapsed().as_micros() as u64;
        let predicted = Instant::now();
        let pressed = ButtonMask(buttons);
        // Turbo flips every three REAL frames; each predicted frame samples
        // its own future phase, exactly like the single-instance path.
        let mut inputs = [(ButtonMask::default(), ButtonMask::default()); 2];
        for future in 0..usize::from(frames) {
            let frame = self.frame_count.wrapping_add(future as u32);
            inputs[future] = (self.pad(0, pressed, turbo, frame),
                self.port2_at(turbo, frame));
        }
        let copy = self.runahead_secondary.as_deref_mut().expect("booted above");
        match crate::runahead_secondary::predict(copy, &self.runahead_state,
            &inputs[..usize::from(frames)]) {
            Ok((video, size)) => {
                self.runahead_video.extend_from_slice(video);
                self.runahead_size = size;
            }
            Err(error) => {
                // Only the copy is affected: drop it and keep playing.
                self.runahead_probe.failures += 1;
                self.runahead_secondary = None;
                self.runahead_secondary_unavailable = true;
                log_launch_timing(&format!(
                    "Run-Ahead second instance stopped, using single instance: {error}"));
                return false;
            }
        }
        let speculative_us = predicted.elapsed().as_micros() as u64;
        self.runahead_probe.calls = self.runahead_probe.calls.saturating_add(1);
        self.runahead_probe.second_instance_calls =
            self.runahead_probe.second_instance_calls.saturating_add(1);
        self.runahead_probe.snapshots_us += snapshot_us;
        self.runahead_probe.speculative_us += speculative_us;
        self.runahead_probe.max_us = self.runahead_probe.max_us.max(
            started.elapsed().as_micros() as u64);
        true
    }

    /// RetroArch "Preemptive Frames" instead of Run-Ahead: `frames` real
    /// frames are kept and replayed when the buttons change. 0 turns it off.
    /// The Run-Ahead guards apply: Pokémon FLASH1M, SMA4, Link, and cores
    /// whose audio cannot be rolled back.
    pub fn set_preemptive_frames(&mut self, frames: u8) {
        let allowed = !self.runahead_rollback_failed && !self.runahead_unavailable
            && !self.mgba_flash_runahead_guard && !self.sma4_runahead_guard
            && !self.in_multiplayer()
            && self.core.speculative_audio_supported();
        self.preempt.set_frames(if allowed { usize::from(frames) } else { 0 });
    }

    /// Before each real solo frame: replay the window with the new buttons
    /// if they changed, then keep the state this frame starts from. False
    /// only when a rollback failed and the session was quarantined.
    fn preempt_before_frame(&mut self, buttons: u16, turbo: bool) -> bool {
        let n = self.preempt.frames();
        if n == 0 || self.in_multiplayer() { return true; }
        // An FDS disk change: no window (a replay would lose the cores'
        // press edges); it starts again empty after the change.
        if self.disk_busy() { self.preempt.clear(); return true; }
        let input = (self.both_ports(buttons), turbo);
        if self.preempt.needs_rollback(input) {
            let started = Instant::now();
            // The replayed frames rewrite the last n frames with the new
            // buttons; their audio was already played and is dropped. The
            // Run-Ahead audio sidecar is NOT restored afterwards: it holds
            // the old timeline's sound channels, and restoring it would
            // silence a sound the new buttons just started (a GB jump sound
            // heard frames late). After the replay the core's audio already
            // belongs to the new timeline, as in RetroArch.
            let pressed = ButtonMask(buttons);
            let first = self.frame_count.wrapping_sub(n as u32);
            let mut replayed = self.core.restore_speculative_state(self.preempt.state(0));
            for k in 0..n {
                if replayed.is_err() { break; }
                if k > 0 { replayed = self.core.serialize_into(self.preempt.state_mut(k)); }
                if replayed.is_err() { break; }
                let frame = first.wrapping_add(k as u32);
                let port2 = self.port2_at(turbo, frame);
                self.core.set_port2(port2);
                let mapped = self.pad(0, pressed, turbo, frame);
                self.core.run_speculative_frame(mapped);
                self.core.discard_audio();
            }
            let elapsed_us = started.elapsed().as_micros() as u64;
            self.runahead_probe.preemptive_rollbacks =
                self.runahead_probe.preemptive_rollbacks.saturating_add(1);
            self.runahead_probe.restores_us += elapsed_us;
            self.runahead_probe.max_us = self.runahead_probe.max_us.max(elapsed_us);
            if let Err(error) = replayed {
                // The core is somewhere inside the window: fail closed
                // exactly like a failed Run-Ahead rollback.
                self.runahead_probe.failures += 1;
                self.runahead_unavailable = true;
                self.runahead_rollback_failed = true;
                self.preempt.set_frames(0);
                log_launch_timing(&format!(
                    "Preemptive Frames ROLLBACK FAILED: session quarantined, ALL saves disabled: {error}"));
                return false;
            }
        }
        let started = Instant::now();
        if let Err(error) = self.core.serialize_into(self.preempt.push(input)) {
            self.runahead_probe.failures += 1;
            self.runahead_unavailable = true;
            self.preempt.set_frames(0);
            log_launch_timing(&format!("Preemptive Frames disabled: serialize failed: {error}"));
            return true;
        }
        self.runahead_probe.calls = self.runahead_probe.calls.saturating_add(1);
        self.runahead_probe.snapshots_us += started.elapsed().as_micros() as u64;
        true
    }

    /// The paused picture with a look option the core draws itself (colour
    /// correction, frame blending, GB palette) just changed: one frame run
    /// as Run-Ahead runs its frames (no achievements, no sound) from a
    /// snapshot that is then put back, so the game doesn't move a frame.
    /// The picture stays in view until play resumes. False when the core
    /// can't roll back safely: the change shows on resume.
    pub fn redraw_paused(&mut self) -> bool {
        if !self.runahead_supported() || self.runahead_rollback_failed { return false; }
        if self.core.serialize_into(&mut self.runahead_state).is_err()
            || self.core.capture_speculative_audio().is_err() { return false; }
        self.core.set_frame_skip(false);
        self.core.set_port2(ButtonMask::default());
        self.core.run_speculative_frame(ButtonMask(0));
        self.core.discard_audio();
        self.runahead_video.clear();
        self.runahead_video.extend_from_slice(self.core.video_xrgb8888());
        self.runahead_size = self.core.video_size();
        let restored = self.core.restore_speculative_state(&self.runahead_state)
            .and_then(|_| self.core.restore_speculative_audio());
        if let Err(error) = restored {
            // As a failed Run-Ahead rollback: the core has moved on, so no
            // save may be written from this timeline.
            self.runahead_video.clear();
            self.runahead_unavailable = true;
            self.runahead_rollback_failed = true;
            log_launch_timing(&format!(
                "Paused redraw ROLLBACK FAILED: session quarantined, ALL saves disabled: {error}"));
            return false;
        }
        true
    }

    pub fn rewind_step(&mut self) -> bool {
        self.rewind_steps(1)
    }

    fn rewind_steps(&mut self, steps: u32) -> bool {
        if self.runahead_rollback_failed || self.in_multiplayer() { return false; }
        self.runahead_video.clear();
        self.preempt.clear();
        if let Some(drive) = self.fds.as_mut() { drive.cancel(); }
        // Rewind is a real state restoration: finish any older disk snapshot
        // once before moving the core backward in time.
        self.flush_periodic_battery();
        // Never count more steps than the history holds.
        let steps = steps.min(self.rewind.depth().max(1));
        let Some(previous) = self.rewind.pop_steps(steps) else { return false; };
        self.show_rewound(&previous)
    }

    /// A rewound state on screen: restored, and one frame run to draw it.
    fn show_rewound(&mut self, previous: &[u8]) -> bool {
        if let Err(error) = self.core.unserialize(previous) {
            // A failed state restore must never silently eject the cartridge.
            // Leave the game alive and surface a diagnostic for real-device QA.
            log_launch_timing(&format!(
                "Rewind state restore was refused; staying in game: {error}"));
            return false;
        }
        // Match original Slot's rewind: force frame rendering (never inherit
        // an FF/speculative frame-skip state) before refreshing the picture.
        self.core.set_frame_skip(false);
        self.core.set_port2(ButtonMask::default());
        self.core.run_frame(ButtonMask(0));
        let _ = self.core.take_audio();
        self.rewind_frames = 0;
        true
    }

    pub fn can_change_gb_palette(&self) -> bool {
        self.palette_live
    }

    pub fn set_gb_palette(&mut self, name: &str) {
        if self.palette_live && self.core_kind == Core::Gambatte {
            self.set_gb_palette_mode(true, name);
        } else if self.palette_live {
            self.set_core_option("mgba_gb_colors_preset", "0");
            self.set_core_option("mgba_gb_colors", name);
        }
    }

    /// The Neo Geo Pocket's or WonderSwan's own options changed (Settings >
    /// Systems): the core takes them at its next frame, without restarting.
    pub fn apply_core_extras(&mut self, extras: crate::settings::CoreExtras, platform: Platform) {
        for (key, value) in extras.options(platform, self.core_kind) {
            self.set_core_option(key, value);
        }
    }

    /// Live option change on the real core, mirrored to the second-instance
    /// prediction copy so predicted pictures keep the same colours.
    fn set_core_option(&mut self, key: &str, value: &str) {
        self.core.set_option(key, value);
        if let Some(spec) = self.runahead_secondary_spec.as_mut() { spec.set_option(key, value); }
        if let Some(copy) = self.runahead_secondary.as_mut() { copy.set_option(key, value); }
    }

    /// Per-game GB palette enable/disable is applied through the core's live
    /// options, without restarting libretro or touching ROM SRAM/RTC.
    pub fn set_gb_palette_mode(&mut self, enabled: bool, name: &str) {
        if !self.palette_live { return; }
        if self.core_kind == Core::Gambatte {
            match crate::gb_core_switch::gambatte_palette(name).filter(|_| enabled) {
                Some(palette) => {
                    self.set_core_option("gambatte_gb_colorization", "internal");
                    if let Some(twb64) = crate::gb_core_switch::gambatte_twb64(name) {
                        self.set_core_option("gambatte_gb_palette_twb64_1", twb64);
                    }
                    self.set_core_option("gambatte_gb_internal_palette", palette);
                }
                None => self.set_core_option("gambatte_gb_colorization", "GBC"),
            }
            return;
        }
        self.set_core_option("mgba_gb_colors_preset", if enabled { "0" } else { "1" });
        if enabled { self.set_core_option("mgba_gb_colors", name); }
    }

    /// Frame Blending, as slot. original: the Game Boy cores mix frames
    /// themselves (gpSP has no Ghosting: Mix instead); the others leave
    /// it to slot. (slot_blending). Calls with an unchanged value cost nothing.
    pub fn set_frame_blending(&mut self, blending: crate::settings::Blending) {
        use crate::settings::Blending::{Ghosting, Mix, Off};
        if self.blending == Some(blending) { return; }
        self.blending = Some(blending);
        let option = match (self.core_kind, blending) {
            (Core::Mgba, Off) => Some(("mgba_interframe_blending", "OFF")),
            (Core::Mgba, Mix) => Some(("mgba_interframe_blending", "mix")),
            (Core::Mgba, Ghosting) => Some(("mgba_interframe_blending", "lcd_ghosting")),
            (Core::Gambatte, Off) => Some(("gambatte_mix_frames", "disabled")),
            (Core::Gambatte, Mix) => Some(("gambatte_mix_frames", "mix")),
            (Core::Gambatte, Ghosting) => Some(("gambatte_mix_frames", "lcd_ghosting")),
            (Core::Gpsp, Off) => Some(("gpsp_frame_mixing", "disabled")),
            (Core::Gpsp, _) => Some(("gpsp_frame_mixing", "enabled")),
            _ => None,
        };
        match option {
            Some((key, value)) => {
                self.slot_blending = crate::frame_blend::Mode::Off;
                self.set_core_option(key, value);
            }
            None => self.slot_blending = match blending {
                Off => crate::frame_blend::Mode::Off,
                Mix => crate::frame_blend::Mode::Mix,
                Ghosting => crate::frame_blend::Mode::Ghosting,
            },
        }
    }

    /// The mixing slot. does before the picture is drawn (NES, SNES, Mega Drive).
    pub fn slot_blending(&self) -> crate::frame_blend::Mode { self.slot_blending }

    pub fn set_colour_correction(&mut self, enabled: bool) {
        let (key, value) = match self.core_kind {
            Core::Mgba => ("mgba_color_correction",
                if enabled { "Auto" } else { "OFF" }),
            Core::Gpsp => ("gpsp_color_correction",
                if enabled { "enabled" } else { "disabled" }),
            Core::Gambatte => ("gambatte_gbc_color_correction",
                if enabled { "GBC only" } else { "disabled" }),
            // A TV console's colours need no LCD correction.
            _ => return,
        };
        self.set_core_option(key, value);
    }

    pub fn solar(&self) -> bool { self.solar.is_some() }

    /// A tilt or gyro cartridge: its Sensitivity row and shortcuts.
    pub fn motion(&self) -> bool { self.motion }

    /// The highest manual sun of this solar game, one per gauge bar.
    pub fn sun_top(&self) -> u8 {
        crate::emulation::sun_top(self.solar == Some(Solar::Boktai1))
    }

    /// The discs of a multi-disc game (0 or 1: nothing to change).
    pub fn disc_count(&self) -> u32 {
        self.core.disc_count()
    }

    /// The next disc in the drive (after the last, the first again), also
    /// in Run-Ahead's prediction copy. Some((disc, of)) from 1 when done.
    pub fn next_disc(&mut self) -> Option<(u32, u32)> {
        let count = self.core.disc_count();
        if count < 2 { return None; }
        let next = (self.core.disc_index() + 1) % count;
        if !self.change_disc(next) { return None; }
        Some((next + 1, count))
    }

    /// Put disc `disc` (from 0) in the drive, in Run-Ahead's copy too, and
    /// remember it for the next launch.
    fn change_disc(&mut self, disc: u32) -> bool {
        if !self.core.set_disc(disc) { return false; }
        if let Some(copy) = self.runahead_secondary.as_mut() {
            copy.set_disc(disc);
        }
        if let Some(file) = &self.disc_memory {
            if let Err(error) = slot_store::atomic_write(file, disc.to_string().as_bytes()) {
                eprintln!("slot-konkr: disc {disc} not remembered: {error}");
            }
        }
        true
    }

    /// The disc a state needs, when it isn't the one in the drive already.
    fn put_disc(&mut self, disc: u32) {
        if self.core.disc_count() >= 2 && self.core.disc_index() != disc && !self.change_disc(disc) {
            eprintln!("slot-konkr: couldn't change to disc {} for this state", disc + 1);
        }
    }

    /// Boktai's sun, live: mGBA reads it the next time the game samples
    /// its solar sensor. SENSOR follows the light sensor every frame,
    /// AUTO the clock.
    pub fn set_sun(&mut self, sun: u8) {
        let Some(solar) = self.solar else { return };
        let luminance = crate::emulation::sun_luminance(sun, solar == Solar::Boktai1);
        self.sun_auto_minutes = (sun == crate::emulation::SUN_AUTO).then(||
            crate::emulation::LOCAL_MINUTES.load(std::sync::atomic::Ordering::Relaxed));
        slot_retro::sensors::set_light_wanted(luminance.is_none());
        self.sun_luminance = luminance;
        self.give_sun(luminance.unwrap_or_else(||
            crate::emulation::lux_luminance(slot_retro::sensors::illuminance())));
    }

    fn pointer_ports(&self) -> Vec<Vec<(String, u32)>> {
        (0..2).map(|port| self.core.controller_types(port)).collect()
    }

    /// Tell the lower screen whether this game takes a mouse or a light gun.
    pub fn publish_pointer_devices(&self) {
        let ports = self.pointer_ports();
        crate::pointer_input::set_available(self.pointer_session,
            crate::pointer_input::find_device(&ports, crate::pointer_input::MOUSE).is_some(),
            crate::pointer_input::find_device(&ports, crate::pointer_input::GUN).is_some(),
            self.display_aspect_or_frame());
    }

    fn display_aspect_or_frame(&self) -> f32 {
        let aspect = self.display_aspect();
        if aspect > 0.0 { return aspect; }
        let (w, h) = self.frame_size();
        if h == 0 { 0.0 } else { w as f32 / h as f32 }
    }

    /// The lower screen's mode and pointer for the next frames: plugs the
    /// core's mouse or gun in (and the usual pad back) as the mode changes.
    pub fn set_pointer(&mut self, mode: u8, pointer: slot_retro::Pointer) -> Option<PointerChange> {
        let mut change = None;
        if mode != self.pointer_mode {
            self.pointer_mode = mode;
            if let Some(port) = self.pointer_port.take() {
                log_launch_timing(&format!("lower screen: port {} back to its pad", port + 1));
                // Nothing held or aimed is left for a core that reads it anyway.
                self.core.set_pointer(slot_retro::Pointer::default());
                self.core.set_port_device(port, 0);
                if let Some(copy) = self.runahead_secondary.as_mut() { copy.set_port_device(port, 0); }
                change = Some(PointerChange { port, device: None });
            }
            let ports = self.pointer_ports();
            if let Some((port, device)) = crate::pointer_input::find_device(&ports, mode) {
                log_launch_timing(&format!("lower screen: port {} -> device {device:#x} (mode {mode})", port + 1));
                self.core.set_port_device(port, device);
                if let Some(copy) = self.runahead_secondary.as_mut() { copy.set_port_device(port, device); }
                self.pointer_port = Some(port);
                self.pointer_device = device;
                let name = ports.get(port)
                    .and_then(|types| types.iter().find(|(_, id)| *id == device))
                    .map(|(name, _)| name.clone())
                    .unwrap_or_else(|| if mode == crate::pointer_input::GUN { "light gun".into() } else { "mouse".into() });
                change = Some(PointerChange { port, device: Some(name) });
            }
            self.pointer = slot_retro::Pointer::default();
        }
        if self.pointer_port.is_none() { return change; }
        let (dx, dy) = (self.pointer.dx, self.pointer.dy);
        self.pointer = slot_retro::Pointer {
            dx: dx.saturating_add(pointer.dx), dy: dy.saturating_add(pointer.dy), ..pointer
        };
        if let Some(copy) = self.runahead_secondary.as_mut() {
            copy.set_pointer(slot_retro::Pointer { dx: 0, dy: 0, ..pointer });
        }
        change
    }

    /// A pad's sticks (-1..1, up and left negative), for a DualShock.
    pub fn set_analog(&mut self, port: usize, sticks: [f32; 4]) {
        let axes = sticks.map(|v| (v.clamp(-1.0, 1.0) * 32767.0) as i16);
        self.core.set_analog(port, axes);
        if let Some(copy) = self.runahead_secondary.as_mut() { copy.set_analog(port, axes); }
    }

    fn give_sun(&mut self, luminance: u8) {
        self.core.set_sun(luminance);
        if let Some(copy) = self.runahead_secondary.as_mut() { copy.set_sun(luminance); }
    }

    fn follow_light_sensor(&mut self) {
        if self.solar.is_some() && self.sun_luminance.is_none() {
            self.give_sun(crate::emulation::lux_luminance(slot_retro::sensors::illuminance()));
        }
        if let Some(minutes) = self.sun_auto_minutes {
            let now = crate::emulation::LOCAL_MINUTES.load(std::sync::atomic::Ordering::Relaxed);
            if now != minutes { self.set_sun(crate::emulation::SUN_AUTO); }
        }
    }

    pub fn rumble_strength(&self) -> u16 {
        self.core.rumble().strength()
    }

    pub fn rewind_fill(&self) -> u8 {
        self.rewind.fill()
    }

    pub fn frame(&self) -> &[u8] {
        if !self.runahead_video.is_empty() { &self.runahead_video }
        else { self.core.video_xrgb8888() }
    }

    /// Width and height of [`Self::frame`].
    pub fn frame_size(&self) -> (u32, u32) {
        if !self.runahead_video.is_empty() { self.runahead_size }
        else { self.core.video_size() }
    }

    /// The core's display aspect (0 when it reports none).
    pub fn display_aspect(&self) -> f32 {
        self.core.display_aspect()
    }

    pub fn take_audio(&mut self) -> Vec<i16> {
        self.core.take_audio()
    }

    /// Caller consumed the REAL frame's PCM (or muted fast-forward PCM).
    /// Return its allocation to the libretro host before the next frame.
    /// Audio stays owned by the core during speculative Run-Ahead.
    pub fn recycle_audio(&mut self, audio: Vec<i16>) {
        self.core.recycle_audio(audio);
    }

    /// Build immutable real-core data on GL, but never do the 30-second
    /// fsync/rename on a frame callback. No speculative data crosses to disk.
    fn periodic_battery_snapshot(&mut self) -> Result<BatterySnapshot, String> {
        if self.runahead_rollback_failed {
            return Err("Unsafe Run-Ahead timeline; periodic save blocked".into());
        }
        let ram = self.core.save_ram_verified()
            .map_err(|error| format!("Active battery snapshot: {error}"))?;
        if ram.as_ref().is_some_and(|bytes| self.pokemon_flash_would_regress(bytes)) {
            return Err("Pokémon Flash save incomplete; prior checkpoint protected".into());
        }
        let extra = self.core_extra_saves();
        Ok(BatterySnapshot {
            save: self.save.clone(), rtc_path: self.rtc.clone(),
            ram, rtc: self.core.save_rtc(), extra,
        })
    }

    /// The files a core writes beside the battery only when it unloads
    /// (Geolith's .nv and .mcr), as paths next to the .srm in the core's save
    /// folder: written now, they are current if the process is killed.
    fn core_extra_saves(&mut self) -> Vec<(PathBuf, Vec<u8>)> {
        self.core.extra_saves().into_iter()
            .map(|(ext, bytes)| (self.save.with_extension(ext), bytes)).collect()
    }

    /// Order all earlier optional writes before any newer mandatory write.
    /// Errors are logged; a fresh checked checkpoint below must still be
    /// attempted, because it can repair an earlier storage failure.
    fn flush_periodic_battery(&mut self) {
        if let Some(writer) = self.battery_writer.as_mut() {
            if let Err(error) = writer.flush() {
                log_launch_timing(&format!(
                    "F7 periodic checkpoint failed before mandatory save: {error}"));
            }
        }
    }

    fn save_sram(&mut self) -> bool {
        if let Some(writer) = self.battery_writer.as_mut() {
            // Poll only every ~30 seconds; one pending snapshot maximum.
            // When disk is slow, skip this OPTIONAL generation, never wait
            // for an fsync on the GL callback or enqueue stale copies.
            if let Err(error) = writer.poll() {
                log_launch_timing(&format!("F7 periodic battery write failed: {error}"));
            }
            if writer.busy() {
                // Storage is still busy: throttle the next non-blocking poll
                // rather than querying the channel on every emulated frame.
                self.last_sram = Instant::now();
                return false;
            }
            let snapshot = match self.periodic_battery_snapshot() {
                Ok(snapshot) => snapshot,
                Err(error) => {
                    self.last_sram = Instant::now();
                    log_launch_timing(&format!("F7 battery snapshot rejected: {error}"));
                    return false;
                }
            };
            let has_data = snapshot.ram.is_some() || snapshot.rtc.is_some()
                || !snapshot.extra.is_empty();
            if !has_data {
                self.last_sram = Instant::now();
                return false;
            }
            let outcome = self.battery_writer.as_mut()
                .expect("writer previously verified").enqueue(snapshot);
            match outcome {
                Ok(()) => {
                    self.last_sram = Instant::now();
                    true
                }
                Err(error) => {
                    // A failed worker must not silently disable 30-second
                    // checkpoints for the rest of the session. Join it first
                    // (no stale concurrent write), then use the proven sync
                    // implementation until this game is closed.
                    log_launch_timing(&format!(
                        "F7 battery writer unavailable, falling back to sync: {error}"));
                    self.battery_writer.take();
                    match self.save_sram_checked() {
                        Ok(written) => written,
                        Err(error) => {
                            log_launch_timing(&format!(
                                "Battery/RTC fallback write failed: {error}"));
                            false
                        }
                    }
                }
            }
        } else {
            // No worker can be started, or the core is a private Link sandbox.
            match self.save_sram_checked() {
                Ok(written) => written,
                Err(error) => {
                    log_launch_timing(&format!("Battery/RTC periodic write failed: {error}"));
                    false
                }
            }
        }
    }

    /// A Pokémon Gen III image with no complete bank only threatens a save
    /// when the file on disk holds a complete one. A new game that was never
    /// saved in-game (erased 0xFF Flash) has nothing to protect: refusing it
    /// made every Save & Eject fail with "Couldn't save".
    fn pokemon_flash_would_regress(&self, bytes: &[u8]) -> bool {
        self.mgba_flash_runahead_guard && pokemon_flash_complete_bank_count(bytes) == 0
            && std::fs::read(&self.save)
                .is_ok_and(|disk| pokemon_flash_complete_bank_count(&disk) > 0)
    }

    /// The battery and RTC are independent persistent files. The legacy
    /// boolean used OR, so a successful RTC could hide a failed battery write.
    /// Return every attempted file write's error to callers that must retain
    /// the session (Save & Eject); none means the cartridge has no such file.
    /// The state in the layout of the RetroArch core that will load it.
    fn for_retroarch(&self, state: Vec<u8>) -> Vec<u8> {
        if !self.gambatte_legacy_export { return state; }
        crate::gambatte_state::strip_sachen(&state).unwrap_or(state)
    }

    fn save_sram_checked(&mut self) -> Result<bool, String> {
        // Mandatory suspend/eject: wait for all older periodic generations
        // before writing fresh SRAM/RTC and optionally a matching state.
        self.flush_periodic_battery();
        if self.runahead_rollback_failed {
            return Err("Run-Ahead rollback failed; unsafe timeline cannot be saved".into());
        }
        let mut wrote = false;
        let mut error: Option<String> = None;
        match self.core.save_ram_verified()
            .map_err(|e| format!("Active battery snapshot: {e}"))? {
            // A state from before the first in-game save holds an empty
            // Flash: keep the save on disk as it is and let the cart eject.
            // Refusing here left no way out of the game (issue #103).
            Some(bytes) if self.pokemon_flash_would_regress(&bytes) => {
                log_launch_timing("Pokémon Flash has no complete save; the save on disk is kept");
                self.kept_flash_save = true;
            }
            Some(bytes) => match atomic_write(&self.save, &bytes) {
                Ok(()) => wrote = true,
                Err(err) => error = Some(format!("Battery save: {err}")),
            },
            None => {}
        }
        if let Some(bytes) = self.core.save_rtc() {
            match atomic_write(&self.rtc, &bytes) {
                Ok(()) => wrote = true,
                Err(err) => {
                    let reason = format!("RTC save: {err}");
                    if let Some(previous) = error.as_mut() {
                        previous.push_str("; ");
                        previous.push_str(&reason);
                    } else { error = Some(reason); }
                }
            }
        }
        for (path, bytes) in self.core_extra_saves() {
            match atomic_write(&path, &bytes) {
                Ok(()) => wrote = true,
                Err(err) => {
                    let reason = format!("Core save: {err}");
                    if let Some(previous) = error.as_mut() {
                        previous.push_str("; ");
                        previous.push_str(&reason);
                    } else { error = Some(reason); }
                }
            }
        }
        self.last_sram = Instant::now();
        error.map_or(Ok(wrote), Err)
    }

    /// Mandatory ejection checkpoint: do not drop the only live core if its
    /// primary battery/RTC/state/export cannot be persisted. This never
    /// rewrites a corrupt battery over a known-good file. An absent battery
    /// on a ROM that does not implement SRAM is not an I/O failure.
    pub fn save_for_eject(&mut self, with_state: bool) -> Result<bool, String> {
        // A failed Link's private pair is not a valid solo timeline.
        // Preserve the immutable pre-Link solo checkpoint rather than
        // replacing good SRAM/RTC/auto-state with a damaged sandbox.
        if self.requires_relaunch() {
            log_launch_timing("Eject after failed Link: discarding private sandbox without native save");
            return Ok(false);
        }
        if self.netplay_guest() {
            // Join's own game was saved when the session began.
            return Ok(false);
        }
        if self.runahead_rollback_failed {
            return Err("Run-Ahead rollback failed; exit without saving instead".into());
        }
        let battery = self.save_sram_checked()?;
        if !with_state && !self.in_multiplayer() {
            self.mark_state_stale_if_saved();
        }
        if !with_state || self.in_multiplayer() {
            return Ok(battery);
        }
        let data = self.core.serialize()
            .map_err(|e| format!("Auto state capture: {e}"))?;
        atomic_write(&self.state, &data)
            .map_err(|e| format!("Auto state write: {e}"))?;
        let container = retroarch_state::encode(&self.for_retroarch(data))
            .map_err(|e| format!("RetroArch state encoding: {e}"))?;
        atomic_write(&self.retroarch_export, &container)
            .map_err(|e| format!("RetroArch state export: {e}"))?;
        // The auto-state now matches this battery.
        if self.stale_state.is_some() {
            self.opening_battery = self.core.save_ram_verified().ok().flatten().map(|ram| battery_hash(&ram));
        }
        Ok(true)
    }

    /// EJECT WITHOUT SAVING: nothing is written but the guard that stops an
    /// older auto-state resuming over a battery save that did reach disk.
    pub fn discard_unsaved(&mut self) {
        log_launch_timing("Ejected without saving, as picked on SAVE FAILED");
        // The failed write may have been the battery's: the save on disk is then
        // still the one the auto-state goes with, which must stay resumable.
        let on_disk = std::fs::read(&self.save).ok().map(|ram| battery_hash(&ram));
        if on_disk.is_none() || on_disk == self.opening_battery { return; }
        if !self.requires_relaunch() && !self.netplay_guest() && !self.in_multiplayer() {
            self.mark_state_stale_if_saved();
        }
    }

    /// Ejected without a state after saving in-game: the auto-state on disk
    /// is older than the battery, so the next resume must not bring it back.
    fn mark_state_stale_if_saved(&mut self) {
        let Some(marker) = self.stale_state.as_ref() else { return };
        let now = self.core.save_ram_verified().ok().flatten().map(|ram| battery_hash(&ram));
        if now.is_none() || now == self.opening_battery { return; }
        match atomic_write(marker, b"battery newer than the auto-state") {
            Ok(()) => log_launch_timing("Saved in-game without a state: the older auto-state won't resume"),
            Err(error) => log_launch_timing(&format!("Stale auto-state guard not written: {error}")),
        }
    }

    pub fn save(&mut self, with_state: bool) -> bool {
        // Suspend/Android lifecycle also requires a fully durable generation
        // before requesting RetroArch SAF export. It must not treat an RTC
        // success as proof that SRAM/state writes succeeded.
        match self.save_for_eject(with_state) {
            Ok(saved) => saved,
            Err(error) => {
                log_launch_timing(&format!(
                    "Save failed; keeping existing on-disk checkpoint: {error}"));
                false
            }
        }
    }
    /// Original Slot ring: 10 timestamped states per ROM/core, each with
    /// a 240×160 PNG thumbnail. Independent from RetroArch's manual slots.
    pub fn save_manual(&mut self) -> Result<String, String> {
        if self.runahead_rollback_failed { return Err("Unsafe Run-Ahead state; manual save blocked".into()); }
        if self.in_multiplayer() { return Err("Save States unavailable for Multiplayer sessions".into()); }
        let state = self.core.serialize().map_err(|e|e.to_string())?;
        let preview = thumb::png_fit(self.core.video_xrgb8888(), self.core.video_size(),
            self.core.display_aspect()).unwrap_or_default();
        let entries = self.ring.list().map_err(|e|e.to_string())?;
        let now = slot_store::parse_stamp(&stamp_now()).ok_or("Invalid system clock")?;
        let stamp = format_stamp(next_save_seconds(now,
            entries.iter().filter_map(|e| slot_store::parse_stamp(&e.stamp))));
        let evicted = if entries.len()>=RING_MAX {
            entries.last().and_then(|item|
                self.ring.read(&item.stamp).ok()
                    .map(|(state, thumb)|(item.stamp.clone(),state,thumb)))
        } else {None};
        self.ring.push(&state, &preview, &stamp).map_err(|e|e.to_string())?;
        if self.core.disc_count() >= 2 {
            if let Err(error) = self.ring.write_disc(&stamp, self.core.disc_index()) {
                eprintln!("slot-konkr: disc of Polaroid {stamp} not noted: {error}");
            }
        }
        self.pending_undo = Some((Instant::now(), PendingUndo::Saved {
            stamp: stamp.clone(), evicted
        }));
        // Keep Slot's Polaroid history private. The Android storage worker
        // publishes a distinct, verified RetroArch .stateN after this returns.
        let encoded = retroarch_state::encode(&self.for_retroarch(state.clone()))?;
        let export = std::path::PathBuf::from(format!(
            "{}.{}.rastate", self.manual_export_prefix.display(), stamp
        ));
        atomic_write(&export, &encoded).map_err(|error|
            format!("Polaroid saved, manual RetroArch export failed: {error}"))?;
        if !preview.is_empty() {
            let thumb = PathBuf::from(format!("{}.{}.png", self.manual_export_prefix.display(), stamp));
            if let Err(error) = atomic_write(&thumb, &preview) {
                log_launch_timing(&format!("Polaroid picture not staged for RetroArch: {error}"));
            }
        }
        Ok(stamp)
    }

    pub fn history(&self) -> Vec<StateEntry> {
        self.ring.list().unwrap_or_default()
    }

    pub fn load_manual(&mut self, stamp:&str) -> Result<(), String> {
        if self.runahead_rollback_failed { return Err("Run-Ahead state unsafe; restart from disk".into()); }
        if self.in_multiplayer() { return Err("Load State unavailable during Multiplayer".into()); }
        let (bytes, _) = self.ring.read(stamp).map_err(|e|e.to_string())?;
        // Polaroids adopted before this was done are still in the old layout.
        let bytes = current_layout(self.core_kind, bytes);
        let prior = self.core.serialize().map_err(|e|e.to_string())?;
        // Ensure a queued newer-generation battery write cannot race with
        // this explicit time-travel restore (the game state may move back).
        self.flush_periodic_battery();
        self.preempt.clear();
        if let Some(drive) = self.fds.as_mut() { drive.cancel(); }
        // A state taken on another disc of the game loads on that disc.
        let prior_disc = (self.core.disc_count() >= 2).then(|| self.core.disc_index());
        if let Some(disc) = self.ring.read_disc(stamp) { self.put_disc(disc); }
        if let Err(error) = self.core.unserialize(&bytes) {
            if let Some(disc) = prior_disc { self.put_disc(disc); }
            return Err(error.to_string());
        }
       
        self.pending_undo=Some((Instant::now(), PendingUndo::Loaded {prior, prior_disc}));
        Ok(())
    }

    pub fn load_latest(&mut self)->Result<(),String> {
        let newest=self.history().into_iter().next()
            .ok_or_else(||"No saved states yet".to_owned())?;
        self.load_manual(&newest.stamp)
    }

    pub fn delete_manual(&mut self, stamp:&str)->Result<(),String> {
        if self.in_multiplayer() { return Err("Save States unavailable during Multiplayer".into()); }
        self.ring.remove(stamp).map_err(|e|e.to_string())
    }

    /// Ok(Some(stamp)) when the undo removed the Polaroid just saved.
    pub fn undo_manual(&mut self)->Result<Option<String>,String> {
        if self.runahead_rollback_failed { return Err("Run-Ahead state unsafe; restart from disk".into()); }
        if self.in_multiplayer() { return Err("Undo unavailable during Multiplayer".into()); }
        let Some((since,_))=&self.pending_undo else { return Err("Nothing to undo".into())};
        if since.elapsed()>UNDO_WINDOW {
            self.pending_undo=None;
            return Err("Undo expired (30 seconds)".into());
        }
        // An undo may restore an earlier memory timeline.
        self.flush_periodic_battery();
        let (_, pending)=self.pending_undo.take().unwrap();
        self.preempt.clear();
        if let Some(drive) = self.fds.as_mut() { drive.cancel(); }
       
        match pending {
            PendingUndo::Loaded {prior, prior_disc} => {
                if let Some(disc) = prior_disc { self.put_disc(disc); }
                self.core.unserialize(&prior).map(|()| None).map_err(|e|e.to_string())
            }
            PendingUndo::Saved {stamp,evicted} => {
                self.ring.remove(&stamp).map_err(|e|e.to_string())?;
                if let Some((name,state,thumb))=evicted {
                    self.ring.push(&state,&thumb,&name).map_err(|e|e.to_string())?;
                }
                Ok(Some(stamp))
            }
        }
    }

    pub fn undo_available(&self)->bool {
        !self.in_multiplayer() && self.pending_undo.as_ref().is_some_and(|(at,_)|at.elapsed()<=UNDO_WINDOW)
    }

}

impl Drop for GameSession {
    fn drop(&mut self) {
        // Finish any periodic battery write BEFORE the core field drops: a
        // core that writes its own files at unload (Geolith's .nv/.mcr) must
        // not have them replaced afterwards by an older snapshot still in
        // flight (exit paths that skip save_for_eject's flush).
        drop(self.battery_writer.take());
        crate::pointer_input::clear_available(self.pointer_session);
        // Ejection, Android lifecycle teardown and failed launches must tell
        // the remote console the link ended, not leave an orphaned TCP session.
        self.end_multiplayer();
    }
}

#[cfg(test)]
mod pokemon_flash_guard_tests {
    use super::*;
    #[test]
    fn geolith_has_its_palette_answered() {
        // Unanswered, Geolith's picture is black (upstream Slot's note).
        assert_eq!(GEOLITH_PALETTE, "resnet");
    }
    #[test]
    fn neo_geo_system_follows_the_choice_and_the_files() {
        use crate::settings::NeoGeoSystem::*;
        let f = |neogeo_zip, aes_zip, neogeo_has_uni, neogeo_has_aes| NeoGeoFiles {
            neogeo_zip, aes_zip, neogeo_has_uni, neogeo_has_aes, neogeo_has_region_bios: false };
        let none = NeoGeoFiles::default();
        let mvs = f(true, false, false, false);
        let uni = f(true, false, true, true);
        let aes_only = f(false, true, false, false);
        assert_eq!(neogeo_system(Auto, uni), Ok("uni"));
        assert_eq!(neogeo_system(Auto, mvs), Ok("mvs"));
        assert_eq!(neogeo_system(Auto, aes_only), Ok("aes"));
        assert!(neogeo_system(Auto, none).is_err());
        assert_eq!(neogeo_system(Aes, uni), Ok("aes"), "neogeo.zip's own AES BIOS");
        assert_eq!(neogeo_system(Aes, aes_only), Ok("aes"));
        assert!(neogeo_system(Aes, mvs).is_err());
        assert_eq!(neogeo_system(Mvs, uni), Ok("mvs"));
        assert!(neogeo_system(Mvs, aes_only).is_err(), "no neogeo.zip");
        assert_eq!(neogeo_system(Universe, uni), Ok("uni"));
        assert!(neogeo_system(Universe, mvs).is_err());
        assert!(neogeo_system(Universe, none).is_err());
    }
    #[test]
    fn auto_prefers_a_bootable_aes_to_an_mvs_without_its_region_bios() {
        use crate::settings::NeoGeoSystem::*;
        let with_aes = NeoGeoFiles { neogeo_zip: true, neogeo_has_aes: true,
            ..NeoGeoFiles::default() };
        assert_eq!(neogeo_system(Auto, with_aes), Ok("aes"));
        let full = NeoGeoFiles { neogeo_has_region_bios: true, ..with_aes };
        assert_eq!(neogeo_system(Auto, full), Ok("mvs"));
        // MVS chosen by hand stays MVS (the pre-check then names the file).
        assert_eq!(neogeo_system(Mvs, with_aes), Ok("mvs"));
    }
    #[test]
    fn mvs_needs_its_region_bios_file_in_neogeo_zip() {
        use crate::settings::NeoGeoRegion::*;
        assert_eq!([Auto, Usa, Japan, Europe].map(mvs_region_bios),
            ["sp-u2.sp1", "sp-u2.sp1", "japan-j3.bin", "sp-s2.sp1"]);
        let missing = NeoGeoFiles { neogeo_zip: true, ..NeoGeoFiles::default() };
        let present = NeoGeoFiles { neogeo_has_region_bios: true, ..missing };
        let err = check_mvs_region_bios("mvs", Japan, missing).unwrap_err();
        assert!(err.contains("japan-j3.bin") && err.contains("neogeo.zip"), "{err}");
        assert!(check_mvs_region_bios("mvs", Auto, missing).unwrap_err().contains("sp-u2.sp1"));
        assert!(check_mvs_region_bios("mvs", Europe, missing).unwrap_err().contains("sp-s2.sp1"));
        assert_eq!(check_mvs_region_bios("mvs", Japan, present), Ok(()));
        // AES and Universe do not read the region file.
        assert_eq!(check_mvs_region_bios("aes", Japan, missing), Ok(()));
        assert_eq!(check_mvs_region_bios("uni", Europe, missing), Ok(()));
    }
    #[test]
    fn the_region_bios_is_found_in_a_real_system_dir() {
        use crate::settings::NeoGeoRegion::*;
        let dir = std::env::temp_dir().join(format!("slot-neogeo-region-{}", std::process::id()));
        let (storage, bios) = (dir.join("s"), dir.join("b"));
        std::fs::create_dir_all(&bios).unwrap();
        std::fs::write(bios.join("neogeo.zip"), b"PK..000-lo.lo..sp-u2.sp1..japan-j3.bin").unwrap();
        let has = |r| geolith_system_dir(&storage, &bios, r).unwrap().1.neogeo_has_region_bios;
        assert!(has(Auto) && has(Usa) && has(Japan));
        assert!(!has(Europe), "sp-s2.sp1 is not in this zip");
        let _ = std::fs::remove_dir_all(&dir);
    }
    #[test]
    fn a_disk_game_needs_disksys_rom_in_the_bios_folder() {
        let dir = std::env::temp_dir().join(format!("slot-fds-bios-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let err = check_fds_bios(&dir).unwrap_err();
        assert!(err.contains("disksys.rom") && err.contains("BIOS folder"), "{err}");
        // A public build (no bundled BIOS) says where to get one; a personal
        // build, or before MainActivity has said, keeps the plain text.
        let hinted = missing_bios_hint(err.clone(), Some(false));
        assert_eq!(hinted, format!("{err}; this build has no bundled BIOS, install the personal APK"));
        assert!(hinted.chars().count() <= 140, "fits under the error sentence: {hinted}");
        assert_eq!(missing_bios_hint(err.clone(), Some(true)), err);
        assert_eq!(missing_bios_hint(err.clone(), None), err);
        let neo = neogeo_system(crate::settings::NeoGeoSystem::Auto, NeoGeoFiles::default()).unwrap_err();
        assert!(missing_bios_hint(neo.into(), Some(false)).chars().count() <= 140);
        std::fs::write(dir.join("disksys.rom"), [0u8; 8192]).unwrap();
        assert_eq!(check_fds_bios(&dir), Ok(()));
        let _ = std::fs::remove_dir_all(&dir);
    }
    #[test]
    fn neo_geo_region_leaves_auto_to_the_core() {
        use crate::settings::NeoGeoRegion::*;
        assert_eq!([Auto, Japan, Usa, Europe].map(geolith_region),
            [None, Some("jp"), Some("us"), Some("eu")]);
    }
    #[test]
    fn a_zip_names_its_bios_files_in_plain_text() {
        let zip = b"PK..000-lo.lo..neo-epo.bin..uni-bios_4_0.rom";
        assert!(holds_aes_bios(zip, false));
        assert!(!holds_aes_bios(zip, true), "Japan wants neo-po.bin");
        assert!(zip_names(zip, UNI_BIOS));
        assert!(!zip_names(b"PK..uni-bios_3_3.rom", UNI_BIOS), "Geolith loads only 4.0");
        assert!(!holds_aes_bios(b"PK..neo-epo.bin", false), "needs 000-lo.lo too");
    }
    #[test]
    fn game_boy_audio_keeps_its_131072hz_rate() {
        assert_eq!(core_sample_rate(131_072), 131_072, "mGBA GB/GBC");
        assert_eq!(core_sample_rate(65_536), 65_536, "mGBA GBA, gpSP");
        assert_eq!(core_sample_rate(1_000_000), 192_000);
        assert_eq!(core_sample_rate(0), 8_000);
    }
    #[test]
    fn flash_guard_accepts_complete_checksum_banks_and_rejects_partial_erase() {
        fn write_sector(image: &mut [u8], physical: usize, section: usize, counter: u32) {
            let at = physical * 4096;
            let s = &mut image[at..at + 4096];
            s.fill(0);
            s[0] = section as u8;
            s[0xFF4..0xFF6].copy_from_slice(&(section as u16).to_le_bytes());
            s[0xFF8..0xFFC].copy_from_slice(&0x0801_2025u32.to_le_bytes());
            s[0xFFC..0x1000].copy_from_slice(&counter.to_le_bytes());
            let checksum = section as u16;
            s[0xFF6..0xFF8].copy_from_slice(&checksum.to_le_bytes());
        }
        let mut image = vec![0xFF; 128 * 1024];
        assert_eq!(pokemon_flash_complete_bank_count(&image), 0);
        for i in 0..14 {
            write_sector(&mut image, i, i, 22);
            write_sector(&mut image, 14+i, i, 21);
        }
        assert_eq!(pokemon_flash_complete_bank_count(&image), 2);
        image[0] ^= 0x01;
        assert_eq!(pokemon_flash_complete_bank_count(&image), 1);
        image[14 * 4096 + 0xFF8] = 0xff;
        assert_eq!(pokemon_flash_complete_bank_count(&image), 0);
        image.truncate(65536);
        assert_eq!(pokemon_flash_complete_bank_count(&image), 0);
    }

    #[test]
    fn drill_dozer_disables_only_forced_mgba_gbp_rumble() {
        let dir = std::env::temp_dir().join(format!("slot-drill-dozer-gbp-{}",std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("game-renamed-unrelated.gba");
        for code in [*b"V49E", *b"V49J", *b"V49P"] {
            let mut rom = vec![0u8; 192];
            rom[0xAC..0xB0].copy_from_slice(&code);
            std::fs::write(&path, rom).unwrap();
            assert!(drill_dozer_mgba_gbp_bypass(&path, Core::Mgba, Platform::Gba));
            assert!(!drill_dozer_mgba_gbp_bypass(&path, Core::Gpsp, Platform::Gba));
            assert!(!drill_dozer_mgba_gbp_bypass(&path, Core::Mgba, Platform::Gb));
        }
        for code in [*b"AX4E", *b"BPGE", *b"V48E", *b"V49-"] {
            let mut rom = vec![0u8; 192];
            rom[0xAC..0xB0].copy_from_slice(&code);
            std::fs::write(&path, rom).unwrap();
            assert!(!drill_dozer_mgba_gbp_bypass(&path, Core::Mgba, Platform::Gba));
        }
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn mario_advance_four_blocks_speculative_frames_for_both_gba_cores() {
        let dir = std::env::temp_dir().join(format!("slot-sma4-guard-{}",std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("patched-e-reader-rom.gba");
        for code in [*b"AX4E",*b"AX4P",*b"AX4J"] {
            let mut rom = vec![0u8; 192];
            rom[0xAC..0xB0].copy_from_slice(&code);
            std::fs::write(&path, &rom).unwrap();
            assert!(sma4_runahead_guard(&path, Platform::Gba));
            assert!(!sma4_runahead_guard(&path, Platform::Gb));
        }
        for code in [*b"AMAE",*b"AXVE",*b"AXPE",*b"    "] {
            let mut rom = vec![0u8; 192];
            rom[0xAC..0xB0].copy_from_slice(&code);
            std::fs::write(&path, &rom).unwrap();
            assert!(!sma4_runahead_guard(&path, Platform::Gba));
        }
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn per_rom_guard_is_mgba_pokemon_gen3_only() {
        for code in [*b"BPRE",*b"BPGE",*b"BPGJ",*b"BPEE",*b"AXVE",*b"AXPJ"] {
            assert!(pokemon_gen3_flash_code(&code), "{code:?}");
        }
        for code in [*b"AFZE",*b"AWRE",*b"BRBE",*b"    "] {
            assert!(!pokemon_gen3_flash_code(&code), "{code:?}");
        }
        let dir = std::env::temp_dir().join(format!("slot-flash-guard-{}",std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("renamed-localized-game.gba");
        let mut rom = vec![0u8; 192];
        rom[0xAC..0xB0].copy_from_slice(b"BPGE");
        std::fs::write(&path, &rom).unwrap();
        assert!(mgba_flash_runahead_guard(&path, Core::Mgba, Platform::Gba));
        assert!(!mgba_flash_runahead_guard(&path, Core::Gpsp, Platform::Gba));
        assert!(!mgba_flash_runahead_guard(&path, Core::Mgba, Platform::Gb));
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir_all(dir).unwrap();
    }
}

#[cfg(test)]
mod a13r3_generation_rejoin_tests {
    use super::*;
    use std::fs;

    fn fixture() -> PathBuf {
        let dir = std::env::temp_dir().join(format!("slot-a13r3-rejoin-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
        fs::create_dir(&dir).unwrap();
        dir
    }

    #[test]
    fn retroarch_manual_states_become_polaroids_without_twins() {
        let root = fixture();
        let ring = StateRing::new(&root, Platform::Gba, Core::Mgba, "game");
        ring.push(b"slot-made", b"slot-png", "2026-10-30_10-00-00").unwrap();
        let staged = root.join("ManualImports/game.mgba");
        fs::create_dir_all(&staged).unwrap();
        // A copy slot. sent before links existed, and RetroArch's own state.
        fs::write(staged.join("2026-10-30_10-00-03.rastate"),
            retroarch_state::encode(b"slot-made").unwrap()).unwrap();
        fs::write(staged.join("2026-10-31_09-00-00.rastate"),
            retroarch_state::encode(b"retroarch-made").unwrap()).unwrap();
        fs::write(staged.join("2026-10-31_09-00-00.png"), b"ra-png").unwrap();
        fs::write(staged.join("2026-10-31_09-30-00.rastate"), b"#RZIPv2#unreadable").unwrap();
        adopt_retroarch_manual_states(&ring, &staged, Core::Mgba);
        let stamps: Vec<_> = ring.list().unwrap().into_iter().map(|e| e.stamp).collect();
        assert_eq!(stamps, ["2026-10-31_09-00-00", "2026-10-30_10-00-03"]);
        assert_eq!(ring.read("2026-10-31_09-00-00").unwrap(),
            (b"retroarch-made".to_vec(), b"ra-png".to_vec()));
        assert_eq!(ring.read("2026-10-30_10-00-03").unwrap(),
            (b"slot-made".to_vec(), b"slot-png".to_vec()));
        assert!(staged.join("2026-10-31_09-30-00.rastate").is_file(), "kept for a later try");
        assert!(!staged.join("2026-10-31_09-00-00.rastate").exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn a_stripped_gambatte_export_is_adopted_in_todays_layout_without_a_twin() {
        let root = fixture();
        let ring = StateRing::new(&root, Platform::Gbc, Core::Gambatte, "game");
        // Version and empty snapshot header, then one item "zz".
        let old = [&[0u8, 1, 0, 0, 0][..], b"zz\0", &[0, 0, 1, 7]].concat();
        let current = crate::gambatte_state::add_sachen(&old).unwrap();
        ring.push(&current, b"png", "2026-10-30_10-00-00").unwrap();
        let staged = root.join("ManualImports/game.gambatte");
        fs::create_dir_all(&staged).unwrap();
        fs::write(staged.join("2026-10-30_10-00-03.rastate"),
            retroarch_state::encode(&crate::gambatte_state::strip_sachen(&current).unwrap()).unwrap()).unwrap();
        adopt_retroarch_manual_states(&ring, &staged, Core::Gambatte);
        let entries = ring.list().unwrap();
        assert_eq!(entries.len(), 1);
        assert_eq!(ring.read(&entries[0].stamp).unwrap().0, current);
        assert_eq!(current_layout(Core::Gambatte, old.clone()), current);
        assert_eq!(current_layout(Core::Mgba, old.clone()), old);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn protected_retroarch_export_checkpoint_uses_active_generation() {
        let root = fixture();
        let id = "a371cbb437f277426a3303a7e7cd83e6f38f0f426ff3b1f827ecc11fa3e25742";
        let plain = format!("{id}.mgba.retroarch-export.state.auto");
        assert_eq!(active_export_filename(&root, id, Core::Mgba).unwrap(), plain);
        let key = format!("{id}.mgba.gen-1792007598729624196");
        fs::write(root.join(format!("{id}.mgba.state-generation.active")), &key).unwrap();
        let name = active_export_filename(&root, id, Core::Mgba).unwrap();
        assert_eq!(name, format!("{key}.retroarch-export.state.auto"));
        assert!(export_path_matches_snapshot(&root.join(&name), &name));
        assert!(!export_path_matches_snapshot(&root.join(&plain), &name));
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn generation_switch_during_link_remains_fail_closed() {
        let root = fixture();
        let id = "abe34";
        let record = root.join(format!("{id}.mgba.state-generation.active"));
        let first = format!("{id}.mgba.gen-11111");
        fs::write(&record, &first).unwrap();
        let expected = active_export_filename(&root, id, Core::Mgba).unwrap();
        fs::write(&record, format!("{id}.mgba.gen-22222")).unwrap();
        let actual = active_export_filename(&root, id, Core::Mgba).unwrap();
        assert!(!export_path_matches_snapshot(&root.join(&actual), &expected));
        fs::write(&record, "../other").unwrap();
        assert!(active_export_filename(&root, id, Core::Mgba).is_err());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn a_state_generation_of_a_core_named_with_underscores_is_accepted() {
        // Upstream #133: mednafen_wswan and mednafen_ngp hold '_'.
        let root = fixture();
        let id = "c0ffee";
        for core in [Core::BeetleCygne, Core::Neopop, Core::Race] {
            let record = root.join(format!("{id}.{}.state-generation.active", core.as_str()));
            let key = format!("{id}.{}.gen-1234567", core.as_str());
            fs::write(&record, &key).unwrap();
            assert_eq!(active_state_generation(&root, id, core).unwrap(), Some(key.clone()), "{core:?}");
            let name = active_export_filename(&root, id, core).unwrap();
            assert_eq!(name, format!("{key}.retroarch-export.state.auto"));
            // Still fail-closed: no nonce, a non-digit nonce, another core's.
            for bad in [format!("{id}.{}.gen-", core.as_str()), format!("{id}.{}.gen-12a", core.as_str()),
                format!("{id}.mgba.gen-1"), format!("{id}.{}.gen-1/2", core.as_str())] {
                fs::write(&record, bad).unwrap();
                assert!(active_state_generation(&root, id, core).is_err(), "{core:?}");
            }
        }
        fs::remove_dir_all(root).unwrap();
    }

    fn rom_file(name: &str, bytes: &[u8]) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("slot-wsngp-{}-{name}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join(name);
        fs::write(&path, bytes).unwrap();
        path
    }

    #[test]
    fn colour_carts_are_read_from_the_rom() {
        // Neo Geo Pocket: header byte 0x23, 0x10 for the Color.
        let mut ngp = vec![0u8; 0x40];
        assert!(!colour_cart(Platform::Ngp, &rom_file("mono.ngp", &ngp)));
        ngp[0x23] = 0x10;
        assert!(colour_cart(Platform::Ngp, &rom_file("colour.ngc", &ngp)));
        // WonderSwan: the footer's second byte (end - 9), bit 0.
        let mut ws = vec![0u8; 0x100];
        assert!(!colour_cart(Platform::Ws, &rom_file("mono.ws", &ws)));
        let at = ws.len() - 9;
        ws[at] = 1;
        assert!(colour_cart(Platform::Ws, &rom_file("colour.wsc", &ws)));
        // Whatever the file is called, and never for another system.
        assert!(colour_cart(Platform::Ws, &rom_file("colour.ws", &ws)));
        assert!(!colour_cart(Platform::Gbc, &rom_file("other.gbc", &ws)));
        assert!(!colour_cart(Platform::Ngp, Path::new("/nonexistent/game.ngc")));
    }

    #[test]
    fn an_upright_wonderswan_game_is_read_from_its_footer() {
        // The footer is the last 10 bytes; its flags byte (index 6) bit 0.
        let mut ws = vec![0u8; 0x100];
        assert!(!ws_upright(&rom_file("sideways.ws", &ws)));
        let at = ws.len() - 10 + 6;
        ws[at] = 0x05;
        assert!(ws_upright(&rom_file("upright.ws", &ws)));
        ws[at] = 0x04;
        assert!(!ws_upright(&rom_file("flags.ws", &ws)));
        assert!(!ws_upright(&rom_file("short.ws", &[1, 2, 3])));
    }
}

#[cfg(test)]
mod solo_recovery_tests {
    use super::*;
    use slot_retro::{AvInfo, CoreError};

    struct CheckpointCore {
        state: Vec<u8>,
        reject_restore: bool,
        corrupt_verification: bool,
    }
    impl RetroCore for CheckpointCore {
        fn load(&mut self, _: &Path) -> Result<(), CoreError> { Ok(()) }
        fn run_frame(&mut self, _: ButtonMask) {}
        fn video_xrgb8888(&self) -> &[u8] { &[] }
        fn take_audio(&mut self) -> Vec<i16> { vec![] }
        fn serialize(&mut self) -> Result<Vec<u8>, CoreError> {
            if self.corrupt_verification { Ok(vec![0; 8]) }
            else { Ok(self.state.clone()) }
        }
        fn unserialize(&mut self, data: &[u8]) -> Result<(), CoreError> {
            if self.reject_restore {
                return Err(CoreError::State("wrong core state".into()));
            }
            self.state = data.to_vec();
            Ok(())
        }
        fn save_ram(&self) -> Option<Vec<u8>> { None }
        fn load_save_ram(&mut self, _: &[u8]) -> Result<(), CoreError> { Ok(()) }
        fn av_info(&self) -> AvInfo {
            AvInfo { fps: 59.7275, sample_rate: 32768.0 }
        }
    }

    #[test]
    fn failed_link_reopens_exact_solo_checkpoint_never_empty_title_state() {
        let mut core = CheckpointCore {
            state: vec![0xA1; 0x800], reject_restore: false,
            corrupt_verification: false,
        };
        let original = vec![0xB2; 0x800];
        restore_solo_checkpoint_to_core(&mut core, &original).unwrap();
        assert_eq!(core.state, original);
        let mut paired = original.clone();
        paired[..4].copy_from_slice(b"SLK1");
        assert!(restore_solo_checkpoint_to_core(&mut core, &paired).is_err());
        assert_eq!(core.state, original);
    }

    #[test]
    fn rejected_or_invalidly_serialized_checkpoint_must_report_failure() {
        let saved = vec![0xBA; 0x800];
        let mut core = CheckpointCore {
            state: vec![0x11; 0x800], reject_restore: true,
            corrupt_verification: false,
        };
        assert!(restore_solo_checkpoint_to_core(&mut core, &saved).is_err());
        assert_eq!(core.state, vec![0x11; 0x800]);
        core.reject_restore = false;
        core.corrupt_verification = true;
        assert!(restore_solo_checkpoint_to_core(&mut core, &saved).is_err(),
            "successful unserialize without valid serialization is not recovery");
    }
}

#[cfg(test)]
mod xy_mapping_tests {
    use super::*;
    #[test]
    fn ended_link_never_falls_through_to_solo_frames_after_android_sleep() {
        assert!(emulation_may_advance(false, false), "normal solo works");
        assert!(emulation_may_advance(true, true), "active Cable/RFU link works");
        assert!(!emulation_may_advance(true, false),
            "End Link, Wi-Fi loss or onPause must freeze the linked core");
    }

    #[test]
    fn classic_turbo_keeps_the_original_slot_x_y_behavior() {
        for frame in 0..12 {
            let buttons = ButtonMask(ButtonMask::X | ButtonMask::Y);
            assert_eq!(xy_buttons(buttons, true, frame), buttons.turbo(frame));
        }
    }
    #[test]
    fn ab_mode_maps_y_to_a_and_x_to_b_without_losing_original_buttons() {
        let y = xy_buttons(ButtonMask(ButtonMask::Y), false, 0);
        let x = xy_buttons(ButtonMask(ButtonMask::X), false, 3);
        assert_eq!(y.0, ButtonMask::A);
        assert_eq!(x.0, ButtonMask::B);
        let both = xy_buttons(ButtonMask(ButtonMask::A | ButtonMask::B |
            ButtonMask::X | ButtonMask::Y | ButtonMask::RIGHT), false, 5);
        assert_eq!(both.0, ButtonMask::A | ButtonMask::B | ButtonMask::RIGHT);
    }

    #[test]
    fn tilt_and_gyro_carts_are_found_by_their_header() {
        use super::{motion_cart, Core, Platform};
        let dir = std::env::temp_dir().join(format!("slot-motion-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let rom = |name: &str, at: usize, bytes: &[u8]| {
            let mut data = vec![0u8; 0x200];
            data[at..at + bytes.len()].copy_from_slice(bytes);
            let path = dir.join(name);
            std::fs::write(&path, data).unwrap();
            path
        };
        let warioware = rom("rzw.gba", 0xAC, b"RZWE");
        let yoshi = rom("kyg.gba", 0xAC, b"KYGE");
        let other = rom("axv.gba", 0xAC, b"AXVE");
        let kirby = rom("kirby.gbc", 0x147, &[0x22]);
        assert!(motion_cart(&warioware, Core::Mgba, Platform::Gba));
        assert!(motion_cart(&yoshi, Core::Mgba, Platform::Gba));
        assert!(!motion_cart(&other, Core::Mgba, Platform::Gba));
        assert!(!motion_cart(&warioware, Core::Gpsp, Platform::Gba), "gpSP has no sensors");
        assert!(motion_cart(&kirby, Core::Mgba, Platform::Gbc));
        assert!(!motion_cart(&kirby, Core::Gambatte, Platform::Gbc));
        std::fs::remove_dir_all(dir).unwrap();
    }
}

/// A new save's stamp: now, or just after the newest save when the clock
/// is behind it, so a full ring never evicts the save just made (review
/// 2026-11-29).
pub(crate) fn next_save_seconds(now: i64, existing: impl Iterator<Item = i64>) -> i64 {
    existing.map(|s| s + 1).fold(now, i64::max)
}

#[cfg(test)]
mod save_stamp_tests {
    use super::next_save_seconds;

    #[test]
    fn a_clock_behind_the_newest_save_stamps_just_after_it() {
        assert_eq!(next_save_seconds(100, [50, 500, 499].into_iter()), 501);
        assert_eq!(next_save_seconds(1000, [50, 500].into_iter()), 1000);
        assert_eq!(next_save_seconds(500, [500].into_iter()), 501);
        assert_eq!(next_save_seconds(7, std::iter::empty()), 7);
    }
}

/// Opens a real libretro core built for the host with the files a device
/// would have, through the same GameSession::open the runtime calls.
/// Skipped unless SLOT_HOST_CORES names a folder with
/// libgeolith_libretro.so / libfceumm_libretro.so, neogeo.zip, disksys.rom,
/// game.neo and game.fds (tools: see docs/debug-log.md, "Host launch check").
#[cfg(test)]
mod host_core_launch_tests {
    use super::*;
    fn fixture() -> Option<PathBuf> {
        std::env::var_os("SLOT_HOST_CORES").map(PathBuf::from).filter(|p| p.is_dir())
    }
    fn launch(core: Core, platform: Platform, rom: &str, bios: &[&str], stem: &str)
        -> Result<(), String>
    {
        let Some(src) = fixture() else { return Ok(()) };
        let dir = std::env::temp_dir().join(format!("slot-host-launch-{}-{}",
            core.as_str(), std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let storage = dir.join("files");
        std::fs::create_dir_all(storage.join("BIOS")).unwrap();
        for name in bios {
            std::fs::copy(src.join(name), storage.join("BIOS").join(name)).unwrap();
        }
        let ext = Path::new(rom).extension().unwrap().to_str().unwrap();
        let cache = dir.join("cache");
        std::fs::create_dir_all(&cache).unwrap();
        let local = cache.join(format!("0123abcd.{ext}"));
        std::fs::copy(src.join(rom), &local).unwrap();
        let core_file = src.join(format!("lib{}_libretro.so", core.as_str()));
        let result = GameSession::open(&local, &core_file, &storage, core, platform,
            false, stem, None, false, None).map(|_| ());
        let _ = std::fs::remove_dir_all(&dir);
        result
    }
    #[test]
    fn a_refused_game_names_the_core_and_file_not_the_private_path() {
        let err = slot_retro::CoreError::Load(
            "core refused /data/user/0/fyi.slot.konkr/files/RomNames/mslug.neo".into());
        let text = load_error(Core::Geolith, Platform::NeoGeo, &err);
        assert!(text.starts_with("Geolith couldn't load the game (core refused mslug.neo)"), "{text}");
        assert!(text.contains("neogeo.zip") && !text.contains("/data/"), "{text}");
        let text = load_error(Core::Fceumm, Platform::Fds, &"io: denied");
        assert!(text.contains("FCEUmm") && text.contains("disksys.rom"), "{text}");
    }
    #[test]
    fn geolith_starts_a_neo_cart_with_a_merged_neogeo_zip() {
        set_neogeo_bios(NeoGeoBios { system: crate::settings::NeoGeoSystem::Auto,
            region: crate::settings::NeoGeoRegion::Auto });
        launch(Core::Geolith, Platform::NeoGeo, "game.neo", &["neogeo.zip"], "vlinero")
            .expect("Geolith launch");
    }
    #[test]
    fn fceumm_starts_a_disk_with_disksys_rom() {
        launch(Core::Fceumm, Platform::Fds, "game.fds", &["disksys.rom"], "Akumajou Dracula")
            .expect("FCEUmm FDS launch");
    }
}

#[cfg(test)]
mod resume_failed_tests {
    use super::{note_resume_failed, resume_failed_marker};
    use slot_store::Core;

    #[test]
    fn a_refused_resume_leaves_a_one_shot_note_for_android() {
        let dir = tempfile::tempdir().unwrap();
        let marker = resume_failed_marker(dir.path(), "abcd", Core::Mgba);
        assert_eq!(marker.file_name().unwrap(), "abcd.mgba.resume-failed.once");
        note_resume_failed(dir.path(), "abcd", Core::Mgba, &"x".repeat(500));
        assert_eq!(std::fs::read(&marker).unwrap().len(), 200);
    }
}
