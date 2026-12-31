use std::cell::RefCell;
use std::collections::{HashSet, VecDeque};
use std::ffi::{c_char, c_void, CString};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use crate::game::GameSession;
use crate::settings::Settings;
use crate::emulation::EmulationProfile;
use crate::lcd_params::{LcdField, LcdPage, LcdSettings};
use std::time::Duration;
use crate::video_mode::{self, VideoMode};
use crate::core_selection;
use crate::cart_render::CartRender;
use crate::core_picker::{CorePicker, Press};
use slot_retro::ButtonMask;
use jni::{JNIEnv, objects::{JObject, JString, JShortArray}, sys::{jint, jboolean, jlongArray, jstring}};
use std::sync::Mutex;
use std::time::Instant;
use std::net::Ipv4Addr;
use crate::multiplayer::{LinkStarter, Progress as LinkProgress, Role as LinkRole};
use crate::link_kind::{self, LinkKind};
use crate::app::{GameMenu as LinkMenu, LinkRow, LinkFail, LinkStep, ReleaseFrom};
use crate::link_screen::{self, LinkSprites, Marks, Sprite};
use slot_ui::link_hardware::{self, Hardware};

use slot_gfx::{Compositor, GfxError, Surface, OUT_H, out_w};
use slot_store::{Platform, Core, stamp_now};
use slot_power::{Battery, Charge};
use crate::library::{carts_by_platform, RomEntry, LIBRARY};
use slot_ui::{
    board_face, chip_face, pak_chip_face, chip_shadow_face, socket_face, quick_value_face, cart_face_with_material,
    cart_shadow, gb_cart_shadow, lift_of,
    lid_toward, board_toward,
    grown, Draw, GbShell, Shelf, SlotChrome, SOCKET_W, SOCKET_H,
    TURN_PAD,
    hint_face, arrows_hint_face, title_face, photo_face, Polaroids, Printed, HINT_H, HINT_EDGE, draw_slot_name, draw_platform_name, platform_name_face,
    icon_face, badge_face, menu_face, Icon, LinkBadge, BOLT_PX, HUD_INK,
    Hud, HudKind, FfState, Toast, toast_face, QUICK_PITCH, opening, edge, centred_hints, LEGEND_GAP, MOUTH_H,
    sticker_face_konkr, StickerFields, STICKER_W, STICKER_H, quick_caret_face,
    onboarding_instruction_face, onboarding_note_face,
};

/// Upload a Slot face at whatever density it was rendered at. Draws keep
/// using the face's logical `w`/`h`; only the texel count differs.
trait FaceTextures {
    fn create_face(&mut self, face: &impl slot_ui::Face) -> slot_gfx::TexId;
    fn update_face(&mut self, tex: slot_gfx::TexId, face: &impl slot_ui::Face);
}

impl FaceTextures for Compositor {
    fn create_face(&mut self, face: &impl slot_ui::Face) -> slot_gfx::TexId {
        let (w, h) = face.texels();
        self.create_texture(w, h, face.rgba())
    }

    fn update_face(&mut self, tex: slot_gfx::TexId, face: &impl slot_ui::Face) {
        let (w, h) = face.texels();
        self.update_texture(tex, w, h, face.rgba());
    }
}

// Android GLSurfaceView owns EGL context creation, current context and buffer swaps.
#[link(name = "EGL")]
unsafe extern "C" {
    fn eglGetProcAddress(name: *const c_char) -> *const c_void;
}

struct AndroidSurface {
    size: (u32, u32),
}

impl Surface for AndroidSurface {
    fn make_current(&mut self) -> Result<(), GfxError> {
        Ok(())
    }

    fn window_size(&self) -> (u32, u32) {
        self.size
    }

    fn swap(&mut self) -> Result<(), GfxError> {
        Ok(())
    }

    fn proc_address(&self, name: &str) -> *const c_void {
        CString::new(name)
            .map(|c| unsafe { eglGetProcAddress(c.as_ptr()) })
            .unwrap_or(std::ptr::null())
    }
}

#[derive(Clone)]
enum Input {
    Key(i32, bool),
    /// A key of one of Android's input devices (Settings > Controls).
    PadKey { device: i32, code: i32, pressed: bool, stick: bool },
    /// A controller's sticks: left x, y, right x, y (-1..1).
    PadAnalog { device: i32, sticks: [f32; 4] },
    /// Every controller connected now.
    Controllers(Vec<crate::controls::Device>),
    // Predefined shelf UI states from Android: no untrusted or long text on GL.
    ShelfStatus(u8),
    /// A scan's progress: carts read and how many, 0 while listing folders.
    ScanProgress(u32, u32),
    UpdateStatus(u8, String, String, bool),
    Reset,
    GameReady { uri: String, path: String },
    GameError { uri: String, message: String },
    Exit,
    Suspend,
    /// Android's audio went elsewhere (a call, another app, headphones
    /// pulled): pause into the game menu; `resumable` when it's only for a
    /// moment, so AudioBack plays on again.
    AudioAway { resumable: bool },
    AudioBack,
    ReloadVisuals,
    ReloadCartLabel { uri: String },
    /// An automatic label was saved for this cart (nativeLabelChanged): its
    /// face is redrawn on the render workers, never on the GL thread.
    LabelChanged { uri: String },
    /// Settings > Reset to Fresh Install, confirmed: then slot. restarts.
    ResetSettings,
    /// A button of the Thor's lower-screen panel (LowerScreenPanel.kt), by
    /// its number in TOUCH_ACTIONS; Fast Forward and Rewind are held.
    TouchAction { action: u8, pressed: bool },
    /// Cart Studio's pictures for a cart: the real label and the logo.
    StudioArt { uri: String, real: Option<Vec<u8>>, logo: Option<Vec<u8>>, kind: i32, name: String },
    // Android announces network return; only wake the HTTP retry timer.
    // Never infer RA API authentication/reachability from Wi-Fi alone.
    RaNetworkAvailable,
    RaAccountConfigured,
    // Kotlin acquires the multicast lock before returning a Wi-Fi IPv4.
    LinkNetworkReady(String),
    LinkNetworkError(String),
    LinkPeerRomConsent(i32),
    RaPrefetchHash(String, u32),
    ExternalReturn,
}

static INPUT: Mutex<VecDeque<Input>> = Mutex::new(VecDeque::new());
static REQUEST: Mutex<Option<String>> = Mutex::new(None);
/// A game for another app, as "<system dir name>\n<document URI>" (a PSP
/// game for PPSSPP, an N64 game for Joey64, a PS2 game for ARMSX2, a Saturn game for YabaSanshiro 2, a Dreamcast game for Flycast): Android starts it.
pub(crate) static HANDOFF: Mutex<Option<String>> = Mutex::new(None);
/// The game whose Save Backups menu Android should open (UI_ACTION 58), as
/// JSON {"uri","platform","core","file","playing"}. Taken by
/// nativePollSaveMenu.
pub(crate) static SAVE_MENU: Mutex<Option<String>> = Mutex::new(None);
/// UI_ACTION: Library > Export Saves / Import Saves, and a game's Save Backups.
const EXPORT_SAVES_ACTION: i32 = 55;
const IMPORT_SAVES_ACTION: i32 = 56;
const CLOUD_SAVES_ACTION: i32 = 57;
const SAVE_BACKUPS_ACTION: i32 = 58;
/// Library > Clean Up Save Names (3.0.19).
const CLEAN_SAVE_NAMES_ACTION: i32 = 59;
/// The SELECT menu's R1: rescrape the selected game's label (3.0.21). The
/// game is in RESCRAPE_REQUEST as JSON {"uri","platform"} (Kotlin's
/// Systems name), taken by nativePollRescrape.
const RESCRAPE_LABEL_ACTION: i32 = 60;
/// Library > ROM Sync, Server Library, Clean Up ROMs (ROM Sync, WP-12).
const ROM_SYNC_ACTION: i32 = 61;
const SERVER_LIBRARY_ACTION: i32 = 62;
const CLEAN_UP_ROMS_ACTION: i32 = 63;
pub(crate) static RESCRAPE_REQUEST: Mutex<Option<String>> = Mutex::new(None);
/// The SELECT menu's L1: ask to delete the selected game from this device.
/// The game is in DELETE_ROM_REQUEST as JSON {"uri","platform"}, taken by
/// nativePollDeleteRom. Android asks, checks and deletes; Rust deletes nothing.
const DELETE_ROM_ACTION: i32 = 66;
/// MENU > Sync Now (MainActivity opens the SYNC NOW page and starts the run).
const SYNC_NOW_ACTION: i32 = 67;
pub(crate) static DELETE_ROM_REQUEST: Mutex<Option<String>> = Mutex::new(None);
/// A page for Android to show (SPEC K3d): a game or core that did not start,
/// settings that had to be repaired. Fields joined by \u{1f}, taken by
/// nativePollShellPage.
const SHELL_PAGE_ACTION: i32 = 64;
pub(crate) static SHELL_PAGE: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());

fn show_shell_page(fields: &[&str]) {
    SHELL_PAGE.lock().unwrap_or_else(|e| e.into_inner()).push_back(fields.join("\u{1f}"));
    UI_ACTION.lock().unwrap_or_else(|e| e.into_inner()).push_back(SHELL_PAGE_ACTION);
}

/// The SAVE_SYNC event for a flushed save. `exited` is true only when the
/// game was ejected (Android then updates the mirror and may snapshot).
fn save_sync_event(uri: &str, core: &str, mirrored: &str, exited: bool) -> String {
    save_sync_event_with_state(uri, core, mirrored, exited, false)
}

/// As `save_sync_event`; `state` is true when this eject also wrote the
/// resume state (Save and Eject with a state, not Link): Cloud Saves (3.0.18)
/// then pairs that state with the save just written and uploads it.
fn save_sync_event_with_state(uri: &str, core: &str, mirrored: &str, exited: bool, state: bool) -> String {
    let mut event = serde_json::json!({"uri": uri, "core": core, "mirrored_core": mirrored});
    if exited { event["exited"] = serde_json::Value::Bool(true); }
    if exited && state { event["state"] = serde_json::Value::Bool(true); }
    event.to_string()
}

/// The event of a save flushed because slot goes to sleep or the background
/// (ST9). `suspended` makes the app upload what was just exported; `state` is
/// the game's Save and Eject state option. A Link session (`linked`) is never
/// marked: its event is a plain save flush.
fn save_sync_suspend_event(uri: &str, core: &str, mirrored: &str, linked: bool, eject_save: bool) -> String {
    let plain = save_sync_event(uri, core, mirrored, false);
    if linked { return plain; }
    let mut event: serde_json::Value = serde_json::from_str(&plain).unwrap_or_default();
    event["suspended"] = serde_json::Value::Bool(true);
    event["state"] = serde_json::Value::Bool(eject_save);
    event.to_string()
}

/// The Save Backups menu's payload for one game. `file` is the ROM's file
/// name as the library scan found it (empty when the library has no entry).
fn save_menu_payload(uri: &str, platform: Platform, core: &str, playing: bool) -> String {
    let file = LIBRARY.lock().unwrap_or_else(|e| e.into_inner()).entries.as_ref()
        .and_then(|entries| entries.iter().find(|e| e.uri == uri))
        .map(|e| e.filename.clone()).unwrap_or_default();
    serde_json::json!({"uri": uri, "platform": platform.name(), "core": core,
        "file": file, "playing": playing}).to_string()
}

/// The SELECT menu's second hint row: X (the file name band, with its state),
/// Y (this game's Save Backups), R1 (rescrape this game's label) and L1
/// (delete the game). Y must stay at index 1: a launcher shelf hides it by
/// its index.
pub(crate) fn picker_extra_hints(name_band_on: bool) -> [slot_ui::UndoFace; 4] {
    [
        // Short, so the row fits the board's width at full size.
        hint_face("X", if name_band_on { "Names: On" } else { "Names: Off" }),
        hint_face("Y", "Backups"),
        hint_face("R1", "Rescrape"),
        hint_face("L1", "Delete"),
    ]
}

/// The hand-off text for a launcher shelf's game: the shelf's directory name
/// (Kotlin's Systems.PSP / N64 / PS2 / SATURN / DREAMCAST), a newline, then
/// the document URI. MainActivity splits it and picks the app.
pub(crate) fn handoff_text(platform: Platform, uri: &str) -> String {
    format!("{}\n{uri}", platform.dir_name())
}
// The core the requested cart boots on, as its platform resolves it: Android
// names the save folder from it before the ROM is opened.
static LAUNCH_CORE: Mutex<Option<(String, Core)>> = Mutex::new(None);
static LABEL_PICK_REQUEST: Mutex<Option<String>> = Mutex::new(None);
/// File name in Wallpapers/ that Import / Delete Wallpaper acts on: user.png,
/// or the current shelf's <shelf>.png while the Shelf wallpaper is picked.
pub(crate) static WALLPAPER_TARGET: Mutex<Option<String>> = Mutex::new(None);
static UI_ACTION: Mutex<VecDeque<i32>> = Mutex::new(VecDeque::new());
/// AppShelf.kt rewrote the APPS shelf's file. A flag, not an input event:
/// `nativeResetInput` empties that queue.
static APPS_CHANGED: AtomicBool = AtomicBool::new(false);
static SAVE_SYNC: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());
/// Geolith ignores retro_cheat_set, so a Neo Geo game's menu has no Cheats row.
static NO_CHEATS: AtomicBool = AtomicBool::new(false);
static SHARE_SAVES_ENABLED: AtomicBool = AtomicBool::new(false);
/// The display's landscape size in pixels, set by Android before the first
/// surface. 0 keeps the KONKR's 960x640.
static PANEL_SIZE: AtomicU64 = AtomicU64::new(0);

/// Paused Screen row choosing the game's size: GBA off the 3:2 KONKR, and
/// the home consoles everywhere (Integer / Original Ratio / Stretch).
const SCREEN_SIZE_KEY: usize = 40;
/// "INTEGER", "ORIGINAL RATIO", "STRETCH" in the setting value faces.
const SCREEN_SIZE_VALUE: usize = 67;

/// A canvas fitted to a panel that isn't 3:2: the game uses the real panel.
fn fitted_canvas() -> bool {
    slot_gfx::out_w() != slot_gfx::BASE_W
}

/// Whether the 3:2 game frame is a whole multiple of 240x160 on `panel`.
fn whole_game_scale(panel: (u32, u32)) -> bool {
    if fitted_canvas() { return true; }
    let h = slot_gfx::default_area()[3] * panel.1 as f32 / OUT_H as f32;
    let k = h / slot_gfx::SRC_H as f32;
    k >= 1.0 && (k - k.round()).abs() < 0.01
}

/// A KONKR Pocket Advance: its 960x640 panel, or its Android model GT78-VN
/// (maker ARBOR; getprop on Siham's KPA, 2026-11-05).
fn is_konkr() -> bool {
    panel_size() == (960, 640) ||
        DEVICE_NAME.lock().unwrap_or_else(|e| e.into_inner()).1.eq_ignore_ascii_case("GT78-VN")
}

fn panel_size() -> (u32, u32) {
    let packed = PANEL_SIZE.load(Ordering::Acquire);
    let (w, h) = ((packed >> 32) as u32, packed as u32);
    if w == 0 || h == 0 { (960, 640) } else { (w.max(h), w.min(h)) }
}
// -1 = preserve ordinary Slot rule, 0 = start from SRAM, 1 = user chose
// existing destination-core state in the explicit Share Saves dialogue.
static NEXT_RESUME_MODE: AtomicI32 = AtomicI32::new(-1);
static CART_SFX: Mutex<VecDeque<i32>> = Mutex::new(VecDeque::new());
const CART_INSERT_SFX: i32 = 1;
const CART_EJECT_SFX: i32 = 2;
// Exact upstream Slot timeline: 450ms mechanical seating + 280ms hold.
const INSERT_S: f32 = 0.73;
const SEATED_AT: f32 = 0.45;
// Original Slot starts the 48-kHz insert clip 97ms before the cart seats,
// so the recorded contact lands at 450ms, not 143ms early.
const INSERT_SOUND_LEAD_S: f32 = 0.097;
const INSERT_SOUND_PROGRESS: f32 = (SEATED_AT - INSERT_SOUND_LEAD_S) / SEATED_AT;
// Upstream Slot screen power transition times (app.rs).
const SCREEN_POWER_ON_S: f32 = 0.22;
const SCREEN_POWER_OFF_S: f32 = 0.16;
const EJECT_S: f32 = 0.45;
const EJECT_HOLD_S: f32 = 0.35; // Original Slot hold after CRT-off.
// Slightly later than upstream's first-motion eject click, by request:
// retain the original 160ms CRT + 350ms hold + 450ms travel unchanged.
const EJECT_SOUND_DELAY_S: f32 = 0.040;
const EJECT_SOUND_PROGRESS: f32 = 1.0 - EJECT_SOUND_DELAY_S / EJECT_S;
const SELECT_CHORD_MS: u128 = 600;
const SELECT_TAP_FRAMES: u8 = 6;
/// A SELECT tap reaches the game only when let go (it may yet start a
/// hotkey), so the game gets it afterwards for as long as it was really
/// held: never less than SELECT_TAP_FRAMES (100 ms, a normal tap), at most
/// half a second. Three frames was too short for games that skip input
/// reads while busy: Link's Awakening DX's map on Gambatte needed SELECT
/// held (Andrew, RG Rotate, 2026-11-28).
/// SELECT held this long with no hotkey is the game's: from then on it
/// reaches the game live, for as long as it stays down (RetroArch's Hotkey
/// Enable Delay, 5 frames). A hotkey within the window keeps SELECT from the
/// game entirely; one after it lets SELECT go first (Andrew 2026-11-28).
const SELECT_LIVE_AFTER: Duration = Duration::from_millis(83);
fn select_tap_frames_for(held: Duration) -> u8 {
    let frames = (held.as_secs_f32() * 60.0).round() as u32;
    frames.clamp(u32::from(SELECT_TAP_FRAMES), 30) as u8
}
/// slot. original's in-game menu: the paused game under this much black.
const GAME_MENU_SCRIM: f32 = 0.65;
/// The game menu waits this long for a second slot. tap (Save States).
const MENU_REVEAL_MS: u64 = 120;
/// A second slot. press this soon after a tap opens Save States.
const DOUBLE_TAP_MS: u128 = 360;
const SHELF_STATUS_TEXT: [&str; 8] = [
    "", "SCANNING CARTRIDGES...", "NO GAMES FOUND",
    "LIBRARY IMPORT FAILED", "FOLDER ACCESS EXPIRED",
    "CANNOT READ ROM FOLDER", "FOLDER PICKER UNAVAILABLE",
    "FOLDER PERMISSION FAILED",
];
// Original Slot records ~30 rewind states/sec and replays ~60/sec (~2x).
// Android v1.2.2 recorded/replayed ~10/sec (~1x). Playback rate is computed
// by settings::rewind_step_seconds, never confused with capture frequency.

const FF_DOUBLE_TAP_MS: u128 = 320;
// RA worker runs off the GL thread. The engine samples its nonblocking status
// and forwards bounded, sanitized user-facing notices to Android's main thread.
static RA_NOTICES: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());
static RA_STATUS: Mutex<Option<String>> = Mutex::new(None);
// F10: do not allocate, stringify and lock a new RA JSON status on every
// 60/120Hz GL draw. Only publish on actual status/progress changes.
static RA_STATUS_KEY: AtomicU64 = AtomicU64::new(u64::MAX);
const RA_NOTICE_LIMIT: usize = 8;
// Up to 96 prepared cartridge faces (~70 MiB worst-case native RGBA artwork).
// KONKR has 4 GiB shared RAM; the LRU still reuses existing GLES textures.
const CART_TEXTURE_CACHE_CAPACITY: usize = 160;
const CART_IDLE_PREFETCH_CAP: usize = 155;
const CART_IDLE_GRACE: Duration = Duration::from_millis(400);
const CART_GPU_UPLOAD_BUDGET: Duration = Duration::from_millis(2);

fn ra_notice_payload(title: &str, detail: &str, earned: bool, badge: Option<&Path>) -> String {
    let clean = |value: &str, limit: usize| -> String {
        value.chars().filter(|ch| !ch.is_control()).take(limit).collect()
    };
    // BadgeName is validated by slot_achievements::badges::path before being
    // attached to Notice. Android must still verify canonical app-private path
    // before reading the image. Empty means fall back to a Slot glyph.
    serde_json::json!({
        "title": clean(title, 100),
        "detail": clean(detail, 160),
        "earned": earned,
        "badge": badge.and_then(|path| path.to_str()).unwrap_or(""),
    }).to_string()
}

fn queue_ra_notice(queue: &mut VecDeque<String>, payload: String) {
    if queue.len() >= RA_NOTICE_LIMIT { queue.pop_front(); }
    queue.push_back(payload);
}

static PATHS: Mutex<Option<(PathBuf, PathBuf)>> = Mutex::new(None);
/// The installed koko-aio bundle (personal builds): set by Kotlin's
/// nativeSetShaderRoot, None on a public build.
static KOKO_ROOT: Mutex<Option<PathBuf>> = Mutex::new(None);

/// Stores the bundle's folder and tells Settings whether Custom may appear:
/// only when the bundle lists at least one preset.
pub(crate) fn set_koko_root(root: Option<PathBuf>) -> bool {
    let available = root.as_deref()
        .is_some_and(|r| slot_gfx::koko_presets(r).is_ok_and(|p| !p.is_empty()));
    *KOKO_ROOT.lock().unwrap_or_else(|e| e.into_inner()) = root;
    crate::settings::KOKO_AVAILABLE.store(available, Ordering::Relaxed);
    available
}
fn koko_root() -> Option<PathBuf> {
    KOKO_ROOT.lock().unwrap_or_else(|e| e.into_inner()).clone()
}
/// The Shader rows of the home consoles (Systems and the pause Screen page).
fn is_home_shader_key(key: usize) -> bool {
    matches!(key, 47 | 48 | 49 | 70 | 73 | 103)
}
/// `text`, cut with an ellipsis until its value face is at most `max` wide.
fn fit_value_text(text: String, max: u32) -> String {
    if quick_value_face(&text, true).w <= max { return text; }
    let mut head = text;
    while head.pop().is_some() {
        let short = format!("{}…", head.trim_end());
        if quick_value_face(&short, true).w <= max { return short; }
    }
    "…".to_string()
}
/// The widest value face that sits beside the "Shader" label on this screen
/// at the normal 0.79 scale, carets and margins allowed for (as fit_scales).
fn koko_value_room(caret_w: u32) -> u32 {
    let room = out_w() as f32 - 34.0 - 22.0 - (caret_w as f32 + 8.0) - 12.0 - 37.0;
    let label = quick_value_face("Shader", true).w as f32;
    ((room - label * 0.79) / 0.79).max(0.0) as u32
}
/// One line of the Debug Log for a koko event, with its level.
fn koko_event_line(event: &slot_gfx::KokoEvent) -> (crate::debug_log::Level, String) {
    use crate::debug_log::Level;
    use slot_gfx::KokoEvent as E;
    match event {
        E::Applied { preset, compile_ms, build_ms, warm_ms, fbo_bytes, input, v } => (Level::Info,
            format!("koko {preset} ready: compile {compile_ms} ms, build {build_ms} ms, warm {warm_ms} ms, \
                {} KiB targets, input {}x{}, view {}x{}", fbo_bytes / 1024, input.0, input.1, v.0, v.1)),
        E::Failed { preset, error } => (Level::Error, format!("koko {preset} failed: {error}")),
        E::Timing { preset, v, input, gpu_ms_avg, gpu_ms_p95, samples, cpu_submit_us } => (Level::Info,
            format!("koko {preset} {}x{} from {}x{}: gpu avg {gpu_ms_avg:.2} ms p95 {gpu_ms_p95:.2} ms \
                ({samples} samples), cpu submit {cpu_submit_us} us", v.0, v.1, input.0, input.1)),
        E::PassTiming { preset, v, ms } => (Level::Info,
            format!("koko {preset} {}x{} per pass ms: {}", v.0, v.1,
                ms.iter().map(|m| format!("{m:.2}")).collect::<Vec<_>>().join(" "))),
        E::Baseline { v, crtpi_ms } => (Level::Info,
            format!("koko baseline {}x{}: crt-pi {crtpi_ms:.2} ms", v.0, v.1)),
        E::NoTimer => (Level::Warn, "koko: no GPU timer query on this device, CPU time only".into()),
        E::Resized { input, v, fbo_bytes } => (Level::Info,
            format!("koko resized: input {}x{}, view {}x{}, {} KiB targets", input.0, input.1, v.0, v.1,
                fbo_bytes / 1024)),
    }
}

/// The storage folder, cloned out so PATHS isn't held through file writes
/// (an atomic write + fsync on the GL thread; review 2026-11-29).
fn storage_root() -> Option<PathBuf> {
    #[cfg(test)]
    if let Some(root) = TEST_ROOT.with(|root| root.borrow().clone()) { return Some(root); }
    PATHS.lock().unwrap_or_else(|e| e.into_inner()).as_ref().map(|(root, _)| root.clone())
}
// A test's own storage root: PATHS is one global and tests run side by side.
#[cfg(test)]
thread_local! {
    pub(crate) static TEST_ROOT: RefCell<Option<PathBuf>> = const { RefCell::new(None) };
}
// F9: loss diagnostics only; never used to pace or drop native PCM.
// Cumulative atomics, sampled as deltas by the Android audio worker
// every ~5 seconds.
static AUDIO_FIFO_OVERFLOW_EVENTS: AtomicU64 = AtomicU64::new(0);
static AUDIO_FIFO_DROPPED_SHORTS: AtomicU64 = AtomicU64::new(0);

static AUDIO: Mutex<VecDeque<i16>> = Mutex::new(VecDeque::new());
static PLAYING: AtomicBool = AtomicBool::new(false);
/// Settings > Gameplay > Lower Screen (Thor): the panel shows while playing.
static LOWER_SCREEN: AtomicBool = AtomicBool::new(true);
/// Interface > Screen Timeout, in minutes (0 Off): the app's idle timer reads it.
static SCREEN_TIMEOUT: std::sync::atomic::AtomicU8 = std::sync::atomic::AtomicU8::new(0);
static SAMPLE_RATE: AtomicI32 = AtomicI32::new(0);
// RETROARCH pacing inputs from Kotlin: the panel refresh rate (mHz) and the
// AudioTrack queue depth/capacity in frames, sampled by the audio worker.
static DISPLAY_REFRESH_MILLIHZ: AtomicI32 = AtomicI32::new(0);

/// Whether a handheld core whose own rate is `native_hz` (the WonderSwan's
/// 75.47 Hz) should run its 60 Hz mode: yes unless the panel shows every
/// frame at a whole multiple of its rate. Beetle WonderSwan keeps the
/// game's and sound's speed by emulating the frames in between inside a
/// 60 Hz callback. An unknown refresh counts as 60 Hz (upstream 3.0).
pub(crate) fn handheld_core_60hz(native_hz: f64) -> bool {
    let display_hz = f64::from(DISPLAY_REFRESH_MILLIHZ.load(Ordering::Acquire)) / 1000.0;
    handheld_core_60hz_for_display(native_hz, display_hz)
}

pub(crate) fn handheld_core_60hz_for_display(native_hz: f64, display_hz: f64) -> bool {
    if !(native_hz > 0.0) || !(display_hz > 0.0) { return true; }
    let multiple = (display_hz / native_hz).round().max(1.0);
    ((display_hz / native_hz) - multiple).abs() > 0.02
}
/// The fastest refresh the panel offers, in mHz (0 = unknown): Black Frame
/// Insertion is offered when it is at least twice the game's.
static MAX_REFRESH_MILLIHZ: AtomicI32 = AtomicI32::new(0);
/// A game with Black Frame Insertion on is running: Android is asked for
/// the panel's fastest refresh (and its default again otherwise).
static HIGH_REFRESH_WANTED: AtomicBool = AtomicBool::new(false);

/// Black Frame Insertion's refreshes per game frame at `display_hz`: the
/// whole ratio (2 at 120Hz for a 60fps game, 4 at 240Hz) when the panel can
/// clock the game at it, None otherwise (a 60Hz screen, a PAL game at 120Hz).
fn bfi_refreshes(display_hz: f64, fps: f64) -> Option<u32> {
    if !(display_hz > 0.0 && fps > 0.0) { return None; }
    let n = (display_hz / fps).round();
    if !(2.0..=8.0).contains(&n) { return None; }
    crate::ra_sync::display_can_clock_core(display_hz / n, fps).then_some(n as u32)
}
static AUDIO_OUT_QUEUED_FRAMES: AtomicI32 = AtomicI32::new(0);
static AUDIO_OUT_CAPACITY_FRAMES: AtomicI32 = AtomicI32::new(0);
static DISPLAY_SYNC: AtomicBool = AtomicBool::new(false);
// Frame Pacing NATIVE for the running solo game: Kotlin renders
// continuously and the blocking buffer swap paces the core (RetroArch's own
// loop). False (RESPONSIVE, menus, Link) renders on Choreographer VSyncs.
static RA_SWAP_LOOP: AtomicBool = AtomicBool::new(false);
// Updated by the GL owner after an entirely settled, fully preloaded shelf frame.
// Kotlin may switch the idle carousel to requestRender without affecting games.
static CAROUSEL_QUIET: AtomicBool = AtomicBool::new(false);
// Android reports the exact device model before the first EGL surface is made.
// Used only to choose initial settings when no stored settings file exists.
static RPC_DEFAULT_RESPONSIVE: AtomicBool = AtomicBool::new(false);
// How the handheld names itself (Kotlin: model, with its maker before a short
// code such as RG405M) and its Android model, for the About sticker.
pub(crate) static DEVICE_NAME: Mutex<(String, String)> = Mutex::new((String::new(), String::new()));
// The GLES owner reports a stable selection, never dereferencing SAF URIs itself.
static WARM_ROM_URI: Mutex<Option<String>> = Mutex::new(None);
// Read-only GL-owned library swap gate for Kotlin's background scanner.
static LIBRARY_UPDATE_SAFE: AtomicBool = AtomicBool::new(false);
// A12 diagnostic A/B. Default keeps A11 recovery; flag file selects legacy.
static MGBA_CABLE_RECOVERY: AtomicBool = AtomicBool::new(true);
// Android AudioTrack time-stretches 2x game audio while preserving pitch.
// Expose the current transport speed separately from libretro's sample rate.
static AUDIO_SPEED_PERMILLE: AtomicI32 = AtomicI32::new(1000);
// How Kotlin's writer plays Fast Forward sound, and so what is queued for it:
// muted, Android's stretch, a raised pitch, or slot's own stretch.
const FAST_AUDIO_MUTED: i32 = 0;
const FAST_AUDIO_ANDROID: i32 = 1;
const FAST_AUDIO_PITCHED: i32 = 2;
const FAST_AUDIO_SLOT: i32 = 3;
static FAST_AUDIO_MODE: AtomicI32 = AtomicI32::new(FAST_AUDIO_ANDROID);
// Set when slot's stretch overran the queue; read by Kotlin.
static SLOT_STRETCH_OVERRUN: AtomicBool = AtomicBool::new(false);
/// The koko preset a system starts on until the player picks one.
const KOKO_DEFAULT_PRESET: &str = "tv-ntsc";
static FF_AUDIO_ENABLED: AtomicBool = AtomicBool::new(true);
static RUMBLE_STRENGTH: AtomicI32 = AtomicI32::new(0);
// Updated once per second by the GL thread; read-only and optional on Android.
static PERF_STATUS: Mutex<Option<String>> = Mutex::new(None);
static PERF_ACTIVE: AtomicBool = AtomicBool::new(false);
// Read-only 1 Hz emulator telemetry, independent of Show Stats UI.
static EMULATION_DIAGNOSTICS: Mutex<Option<String>> = Mutex::new(None);
// Read-only status bar snapshot for Android's upper shelf overlays.
// Updated on the GL thread alongside the *existing* Slot footer gate.
static SHELF_INDICATOR_FLAGS: AtomicI32 = AtomicI32::new(0);
// Read-only lifecycle bit polled by Kotlin; never touch WifiManager on GL.
static LINK_NEEDS_MULTICAST: AtomicBool = AtomicBool::new(false);
// Set while a Link session plays, so Kotlin holds Wi-Fi out of power save.
static LINK_ACTIVE: AtomicBool = AtomicBool::new(false);
// Authenticated peer key fingerprint, never a user-supplied device name.
static LINK_PEER_LABEL: Mutex<Option<String>> = Mutex::new(None);
// Internet Multiplayer: the message Kotlin's share sheet sends (UI action 23).
static LINK_SHARE_TEXT: Mutex<Option<String>> = Mutex::new(None);

#[derive(Clone)]
struct SystemStatus {
    clock: String,
    battery: Option<Battery>,
}
static SYSTEM_STATUS: Mutex<SystemStatus> = Mutex::new(SystemStatus {
    clock: String::new(), battery: None,
});
// Android's existing status push owns the generation. The GL loop should not
// clone a String, acquire SYSTEM_STATUS, or reformat the clock every frame.
static SYSTEM_STATUS_REV: AtomicU64 = AtomicU64::new(1);

fn controls(code: i32) -> u16 {
    match code {
        97 => ButtonMask::B, 100 => ButtonMask::Y, 109 => ButtonMask::SELECT,
        108 => ButtonMask::START, 19 => ButtonMask::UP, 20 => ButtonMask::DOWN,
        21 => ButtonMask::LEFT, 22 => ButtonMask::RIGHT,
        96 => ButtonMask::A, 99 => ButtonMask::X,
        102 => ButtonMask::L, 103 => ButtonMask::R,
        // Six-button pads: slot.'s own C and Z, which Controls can map.
        98 => crate::controls::bit::C, 101 => crate::controls::bit::Z,
        _ => 0,
    }
}

/// A key as a PlayStation game reads it: L2 and R2 are its own buttons.
fn disc_controls(code: i32) -> u16 {
    match code {
        104 => ButtonMask::L2, 105 => ButtonMask::R2,
        106 => ButtonMask::L3, 107 => ButtonMask::R3,
        // Their bits are L3's and R3's here.
        98 | 101 => 0,
        other => controls(other),
    }
}

/// A key as the running system's game reads it.
fn game_controls(code: i32, disc: bool) -> u16 {
    if disc { disc_controls(code) } else { controls(code) }
}

// A consumed SELECT chord must also consume that key's release.
fn select_chord_bit(code: i32) -> u16 {
    match code {
        96 => 1, 97 => 2, 100 => 4, 102 => 8,
        103 => 16, 104 => 32, 105 => 64,
        19 => 128, 20 => 256, 21 => 512, 22 => 1024,
        _ => 0,
    }
}

/// Upstream slot-input: SELECT held, then HOME/MODE opens the Link menu.
/// Consume both the press and its release, otherwise HOME also opens the
/// regular game menu (or cancels the Link picker on release).
#[derive(Copy, Clone, Debug, Eq, PartialEq)]
enum SelectHomeAction { Pass, OpenLink, Swallow }

fn select_home_action(
    pressed: bool,
    select_held: bool,
    in_game: bool,
    may_open: bool,
    home_consumed: &mut bool,
) -> SelectHomeAction {
    if *home_consumed {
        if !pressed { *home_consumed = false; }
        return SelectHomeAction::Swallow;
    }
    if pressed && select_held && in_game && may_open {
        *home_consumed = true;
        return SelectHomeAction::OpenLink;
    }
    SelectHomeAction::Pass
}

/// What the player reads when Android couldn't prepare a game: Kotlin
/// puts the step that failed before the reason (backport of upstream 39db0c3).
fn game_error_text(message: &str) -> &'static str {
    if message.starts_with("rom:") {
        "Couldn't read this game file. Refresh the library, or choose your ROM folder again."
    } else if message.starts_with("saves:") {
        "Couldn't read your save folder. Choose it again in Library."
    } else {
        "Couldn't open this game. Check the ROM and core."
    }
}

/// What the player reads when a launch stopped without a failed step: their own
/// "no" to a launch question is not a broken game.
fn game_stopped_notice(message: &str) -> Notice {
    if message.ends_with(" cancelled") {
        Notice::flash("Launch cancelled")
    } else if message.starts_with("Couldn't copy the chosen save") {
        Notice::problem("Couldn't copy the chosen save").hint("Both saves are unchanged")
    } else {
        Notice::problem(game_error_text(message))
    }
}

/// The step of a game preparation that failed, as Kotlin prefixes it. None
/// for the player's own "no" to a launch question, which stays a notice.
fn game_error_step(message: &str) -> Option<&'static str> {
    ["rom", "saves", "core"].into_iter()
        .find(|step| message.strip_prefix(step).is_some_and(|rest| rest.starts_with(':')))
}

/// A failure: the sentence (and its plain hint) on screen; the technical
/// cause goes to logcat and the Debug Log only (debug_log.rs), flushed at once.
fn set_error_message(notice: Notice, detail: &dyn std::fmt::Display) {
    log_error(&notice, detail);
    notify(notice);
}

/// The log half of `set_error_message`, for a failure shown as a page.
fn log_error(notice: &Notice, detail: &dyn std::fmt::Display) {
    let detail = crate::debug_log::redact(&detail.to_string());
    let line = format!("{} {}", notice.title, notice.hint);
    let line = format!("{} ({detail})", line.trim_end());
    crate::game::log_launch_timing(&line);
    crate::debug_log::log(crate::debug_log::Level::Error, "SlotKONKR", &line);
}


// A12 GL-thread-only diagnostic; no extra simulation step or GPU readback.
// Native draw duration is measured BEFORE GLSurfaceView's EGL buffer swap.
struct A12DrawProbe {
    started: Instant,
    callbacks: u64,
    steps0: u64,
    steps1: u64,
    steps2: u64,
    native_us_max: u64,
    over_16ms: u64,
    over_33ms: u64,
}
impl A12DrawProbe {
    fn new() -> Self {
        Self { started: Instant::now(), callbacks: 0, steps0: 0,
            steps1: 0, steps2: 0, native_us_max: 0,
            over_16ms: 0, over_33ms: 0 }
    }
    fn record(&mut self, steps: usize, us: u64, recovery: bool) {
        self.callbacks += 1;
        match steps {
            0 => self.steps0 += 1,
            1 => self.steps1 += 1,
            _ => self.steps2 += 1,
        }
        self.native_us_max = self.native_us_max.max(us);
        if us > 16_667 { self.over_16ms += 1; }
        if us > 33_333 { self.over_33ms += 1; }
        let span = self.started.elapsed();
        if span >= Duration::from_secs(5) {
            crate::game::log_launch_timing(&format!(
                "Link display pacing: recovery={} callbacks={} emu_fps={:.1} steps0={} steps1={} steps2={} native_us_max={} native_over_16ms={} native_over_33ms={}",
                if recovery { "a11" } else { "legacy" }, self.callbacks,
                (self.steps1 + 2 * self.steps2) as f64 / span.as_secs_f64(),
                self.steps0, self.steps1, self.steps2, self.native_us_max,
                self.over_16ms, self.over_33ms));
            *self = Self::new();
        }
    }
}
thread_local! {
    static A12_DRAW_PROBE: RefCell<Option<A12DrawProbe>> = const { RefCell::new(None) };
    // GL-owner only, no atomics, Java JNI roundtrip or per-frame logging.
    static FRAME_PHASE_PROBE: RefCell<Option<crate::frame_phases::PhaseWindow>> =
        const { RefCell::new(None) };
}
fn a12_draw_sample(linked: bool, steps: usize, native_us: u64, recovery: bool) {
    A12_DRAW_PROBE.with(|probe| {
        let mut probe = probe.borrow_mut();
        if linked {
            probe.get_or_insert_with(A12DrawProbe::new).record(steps, native_us, recovery);
        } else {
            *probe = None;
        }
    });
}

// All engine / OpenGL work occurs on GLSurfaceView's dedicated GL thread.
thread_local! {
    static ENGINE: RefCell<Option<Engine>> = const { RefCell::new(None) };
}

#[derive(Copy, Clone, Debug, PartialEq, Eq)]
enum LinkEntry { Shortcut, GameMenu, Stopped }

impl LinkEntry {
    fn back(self, linked: bool, requires_relaunch: bool) -> ShelfOverlay {
        match self {
            Self::Shortcut => ShelfOverlay::None,
            Self::Stopped => ShelfOverlay::GameMenu { row: 0 },
            Self::GameMenu => ShelfOverlay::GameMenu {
                row: pause_rows(linked, requires_relaunch).iter()
                    .position(|item| *item == PauseRow::Multiplayer).unwrap_or(0),
            },
        }
    }
}

#[derive(Copy, Clone, Debug, PartialEq, Eq)]
enum ShelfOverlay {
    None,
    Menu { row: usize },
    Library { row: usize },
    /// Library > Saves and Library > ROM Sync.
    LibrarySaves { row: usize },
    LibraryRomSync { row: usize },
    Settings { row: usize },
    ScreenSettings { row: usize },
    ScreenSystemSettings { platform: Platform, row: usize },
    GameplaySettings { row: usize },
    EmulationSettings { row: usize },
    InterfaceSettings { row: usize },
    GeneralSettings { row: usize },
    /// Settings > Controls, and its Port 1 / Port 2 pages.
    ControlsSettings { row: usize },
    ControlsPort { port: usize, row: usize },
    /// Systems > [system] > Controls (game: false), or the in-game
    /// Settings > Controls of the game being played (game: true).
    LayoutPorts { platform: Platform, game: bool, row: usize },
    /// Settings > Controls > Hotkeys.
    Hotkeys { row: usize },
    LayoutPort { platform: Platform, game: bool, port: usize, row: usize },
    // Pause submenus never mutate the global Settings object.
    PauseSettings { row: usize },
    PauseScreenSettings { row: usize },
    PauseGameplaySettings { row: usize },
    PauseEmulationSettings { row: usize },
    /// Black Frame Insertion, from the paused game's Settings.
    PauseBfiSettings { row: usize },
    About { row: usize },
    /// Settings > Interface > Shelves (runtime/shelves.rs).
    Shelves { row: usize },
    Core,
    GameMenu { row: usize },
    /// Save and Eject couldn't save: retry, cancel or eject without saving.
    EjectFailed { row: usize },
    Multiplayer,
    States,
    /// Game menu > Cheats: the game's cheat files, each cheat on or off.
    Cheats { row: usize },
    /// X on a cart: its label and shell (runtime/cart_studio.rs).
    CartStudio,
    CartLibrary,
    /// Interface > Band Colour > Custom: the hex colour keypad.
    HexEntry,
    /// A on an LCD Effect row: its parameter pages (`page` None), or one
    /// page's rows.
    LcdEffect { from: LcdFrom, page: Option<LcdPage>, row: usize },
    /// The Custom shader's Shader Settings (runtime/koko_page.rs);
    /// `confirm`: the Reset question's chosen row.
    KokoPage { from: LcdFrom, row: usize, confirm: Option<usize> },
}

/// The page the LCD Effect menu returns to on B.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
enum LcdFrom {
    /// Settings > Systems, from a system's LCD Effect row.
    Systems { platform: Platform, row: usize },
    /// A paused game's Screen settings: the game shows behind the menu.
    Pause { row: usize },
}

const MENU_TEXT: [&str; 195] = [
    "MENU",                             // 0
    "Library",                          // 1
    "Cart Studio",                      // 2
    "RetroAchievements",               // 3
    "A Select     B Back",              // 4
    "LIBRARY",                          // 5
    "Choose ROM Folder",               // 6
    "Choose Save Folder",              // 7
    "Choose Save State Folder",        // 8
    "Refresh Library",                 // 9
    "RetroArch core folders",           // 10
    "CART STUDIO",                      // 11
    "A: Open Cart Studio",             // 12
    "RETROACHIEVEMENTS",               // 13
    "A: RA account / sign in",         // 14
    "SELECT CORE",                      // 15
    "mGBA",                             // 16
    "gpSP",                            // 17
    "A Confirm     B Back",             // 18
    "GAME MENU",                        // 19
    "Resume",                           // 20
    "Save and Eject",                   // 21
    "Save States",                      // 22
    "A Select     B Back",              // 23
    "Choose BIOS Folder",               // 24
    "Settings",                         // 25
    "SETTINGS",                         // 26
    "Fast Forward",                     // 27
    "Fast Forward Sound",               // 28
    "Color Correction",                 // 29
    "Rumble",                           // 30
    "About",                            // 31
    "SCREEN",                           // 32
    "GAMEPLAY",                         // 33
    "GBA Shader",                       // 34
    "GB / GBC Shader",                  // 35
    "GB Palette",                       // 36
    "Rewind",                           // 37
    "X/Y Buttons",                       // 38
    "Auto Save on Eject",               // 39
    "",                                 // 40 retired
    "",                                 // 41 retired
    "",                                 // 42 retired
    "Import Wallpaper",                 // 43
    "",                                 // 44 retired
    "Delete Wallpaper",                 // 45
    "",                                 // 46 retired
    "",                                 // 47 retired
    "Apps",                             // 48
    "Emulation",                        // 49
    "EMULATION",                        // 50
    "Show Stats",                       // 51
    "Frame pacing",                     // 52
    "STANDARD",                         // 53
    "RESPONSIVE",                       // 54
    "Run-Ahead",                        // 55
    "GAME EMULATION",                   // 56
    "Reset to global",                  // 57
    "Status Bar",                       // 58
    "STATUS BAR",                       // 59
    "Wi-Fi",                            // 60
    "Bluetooth",                        // 61
    "App Integrations",                 // 62 legacy
    "Wi-Fi Icon",                       // 63
    "Bluetooth Icon",                   // 64
    "App Icons",                        // 65
    "Multiplayer",                      // 66
    "End Link",                         // 67
    "",                                 // 68 retired: old non-Slot Multiplayer title
    "",                                 // 69 retired: LinkRow::text() is upstream
    "",                                 // 70 retired: LinkRow::text() is upstream
    "",                                 // 71 retired: no extraneous mode heading
    "",                                 // 72 retired: no extraneous mode heading
    "",                                 // 73 retired: LinkStep::line() is upstream
    "",                                 // 74 retired: upstream says Linked
    "",                                 // 75 retired: LinkFail::line() is upstream
    "",                                 // 76 retired: no middle-page helper text
    "",                                 // 77 retired: upstream shows A OK
    "Eject to play solo",               // 78
    "Share Core Saves",                 // 79
    "",                                  // 80 retired: value rendered at right
    "Interface",                          // 81, Slot v1.7's General (Siham 2026-11-09)
    "INTERFACE",                          // 82
    "Wallpaper",                          // 83
    "Wallpaper Tint",                     // 84
    "Theme",                              // 85
    "Recents",                            // 86
    "Game Titles",                        // 87
    "GBC Shader",                         // 88
    "GB Shader",                          // 89
    "Bezel",                              // 90
    "Game Boy Advance",                   // 91
    "Game Boy Color",                     // 92
    "Game Boy",                           // 93
    "SOFTWARE UPDATE",                  // 94
    "Check for Updates",                // 95
    "Release Notes",                    // 96
    "Download & Install",              // 97
    "Automatic Checks",                 // 98
    "Up to date",                       // 99
    "New update available",             // 100
    "Checking for updates",             // 101
    "Downloading update",               // 102
    "Unable to check",                  // 103
    "OFF",                              // 104
    "ON",                               // 105
    "Update available",                 // 106
    "SOFTWARE UPDATE  >",              // 107, actionable About row
    "INSTALLED VERSION",                // 108
    "AVAILABLE VERSION",                // 109
    "Install Update",                    // 110
    "UP TO DATE",                        // 111
    "CHECKING...",                       // 112
    "CHECK FAILED",                      // 113
    "DOWNLOADING...",                    // 114
    "AVAILABLE",                         // 115
    "Time Format",                       // 116, Its-TroyM PR #2
    "SYSTEMS",                           // 117
    "Default Core",                      // 118
    "Sun",                               // 119, Boktai's solar sensor
    "Screen Size",                        // 120
    "NES",                               // 121
    "Super Nintendo",                    // 122
    "Mega Drive",                        // 123
    "Shader",                            // 124, NES / SNES / Mega Drive
    "Controls",                          // 125, Settings > Controls
    "Frame Blending",                    // 126, Systems / in-game Screen
    "Clock & Battery",                   // 127, Status Bar
    "Icons",                             // 128
    "Wi-Fi & Bluetooth",                 // 129
    "Apps",                              // 130
    "LCD Effect",                        // 131, Game Boys (Siham 2026-11-09)
    "Dither Blending",                    // 132, Mega Drive GDAPT
    "Shelf",                              // 133, Interface: whose wallpaper
    "Cheats",                             // 134, game menu (Siham 2026-11-09)
    "PlayStation",                        // 135
    "TurboGrafx-CD",                      // 136
    "Change Disc",                        // 137, multi-disc games' Settings
    "Black Frames",                       // 138, BFI (game Settings, its row)
    "BLACK FRAMES",                       // 139, its page
    "Brightness",                         // 140, lit refreshes
    "Dark Level",                         // 141, dark refreshes
    "Dark Frames",                        // 142, dark refreshes per frame
    "Sensitivity",                        // 143, tilt and gyro games (upstream v2.3.0)
    "Orientation",                        // 144, Interface (RG Rotate)
    "PS1 Controller",                     // 145, Emulation (PCSX ReARMed)
    "PS1 Vibration",                      // 146
    "PS1 Memory Card 1",                  // 147
    "PS1 Memory Card 2",                  // 148
    "Curvature",                          // 149
    "Redo All Labels",                    // 150
    "Reset to Fresh Install",             // 151, Settings
    "Rewind Style",                       // 152, Gameplay
    "Lower Screen (Thor)",                // 153, Gameplay
    "Screen Timeout",                     // 154, Interface
    "Neo Geo",                            // 155, Settings > Systems
    "Band Colour",                        // 156, Interface (key 108)
    "System",                             // 157, Settings > Systems > Neo Geo (key 106)
    "Region",                             // 158, Settings > Systems > Neo Geo (key 107)
    "Next Disk Side",                     // 159, FDS games' Settings (fds_disk.rs)
    "Switch Disk",                        // 160, multi-disk FDS games' Settings
    "Debug Log",                          // 161, Interface (key 110), debug_log.rs
    "Save Log",                           // 162, Interface: copy / share slot-log.txt
    "Clear Log",                          // 163, Interface
    "Previous Versions",                  // 164, Interface: step back to an older release
    "Neo Geo Pocket",                     // 165, Settings > Systems
    "WonderSwan",                         // 166, Settings > Systems
    "Language",                           // 167, Neo Geo Pocket / WonderSwan (core option)
    "Palette",                            // 168, WonderSwan black-and-white games
    "Audio Filter",                       // 169, WonderSwan low-pass filter
    "Export Saves",                       // 170, Library
    "Import Saves",                       // 171, Library
    "Save Backups",                       // 172, pause menu (and the shelf's Select menu, Y)
    "Cloud Saves",                        // 173, Library
    "Clean Up Save Names",                // 174, Library
    "ROM Sync",                           // 175, Library
    "Server Library",                     // 176, Library
    "Clean Up ROMs",                      // 177, Library
    "SAVE FAILED",                        // 178, Save and Eject couldn't save
    "Retry",                              // 179
    "Cancel",                             // 180
    "Eject Without Saving",               // 181
    "SAVES",                              // 182, Library > Saves
    "ROM SYNC",                           // 183, Library > ROM Sync
    "Saves",                              // 184, Library
    "ROM Folder",                         // 185, Library
    "BIOS Folder",                        // 186, Library
    "Save Folder",                        // 187, Library > Saves
    "Save State Folder",                  // 188, Library > Saves
    "Sync Settings",                      // 189, Library > ROM Sync
    "Set Up From Server",                 // 190, Library
    "Sync Now",                           // 191, MENU
    "Keep Screen On",                     // 192, MENU
    "Let Screen Sleep",                   // 193, MENU (while kept on)
    "Shelves",                            // 194, Interface: hide systems
];
/// The shelf MENU's rows (MENU_TEXT): Library, Sync Now, Cart Studio,
/// RetroAchievements, Apps, Keep Screen On, Settings, About.
const MAIN_MENU_ROWS: [usize; 8] = [1, 191, 2, 3, 48, KEEP_SCREEN_TEXT, 25, 31];
const KEEP_SCREEN_TEXT: usize = 192;
const LET_SLEEP_TEXT: usize = 193;
const KEEP_SCREEN_ROW: usize = 5;
const SETTINGS_ROW: usize = 6;
const ABOUT_ROW: usize = 7;
/// MENU > Keep Screen On: this session only, never saved. Android holds the
/// screen on while set and clears it when the device goes to sleep.
pub(crate) static KEEP_SCREEN_ON: std::sync::atomic::AtomicBool =
    std::sync::atomic::AtomicBool::new(false);
const EJECT_FAILED_TEXT: usize = 178;
const EJECT_FAILED_ROWS: [usize; 3] = [179, 180, 181];
/// MENU_TEXT's Neo Geo Pocket / WonderSwan option rows.
const LANGUAGE_TEXT: usize = 167;
const WS_PALETTE_TEXT: usize = 168;
const AUDIO_FILTER_TEXT: usize = 169;
/// MENU_TEXT's Debug Log rows (Settings > Interface).
const DEBUG_LOG_TEXT: usize = 161;
const SAVE_LOG_TEXT: usize = 162;
const CLEAR_LOG_TEXT: usize = 163;
/// Settings > Interface > Previous Versions: MainActivity lists the older
/// releases Android will install over this one (PreviousVersions.kt), asks,
/// backs up the settings, then hands the APK to the system installer.
const PREVIOUS_VERSIONS_TEXT: usize = 164;
const PREVIOUS_VERSIONS_ACTION: i32 = 54;
/// Settings > Interface > Shelves (MENU_TEXT).
const SHELVES_TEXT: usize = 194;
/// The Debug Log row's setting key (ON / OFF faces).
const DEBUG_LOG_KEY: usize = 110;
/// UI_ACTION for Settings > Interface > Save Log (MainActivity: copy the log
/// to the chosen save folder's logs/, or share it).
const SAVE_LOG_ACTION: i32 = 53;
/// MENU_TEXT's FDS Change Disk rows (the in-game Settings page).
const NEXT_DISK_SIDE_TEXT: usize = 159;
const SWITCH_DISK_TEXT: usize = 160;
/// MENU_TEXT's Sensitivity row (tilt and gyro games).
const SENSITIVITY_TEXT: usize = 143;

/// Black Frame Insertion's page: on/off for this system, then the lit
/// refreshes' brightness, the dark ones' level and how many are dark.
const BFI_ROWS: [usize; 4] = [138, 140, 141, 142];
const BFI_KEYS: [usize; 4] = [80, 81, 82, 83];

/// LCD Effect menu text, loaded after MENU_TEXT: its heading, Reset to
/// Defaults, then each page's name and title, then every parameter's label.
const LCD_TEXT: usize = MENU_TEXT.len();
const LCD_HEADING: usize = LCD_TEXT;
const LCD_RESET: usize = LCD_TEXT + 1;
fn lcd_texts() -> impl Iterator<Item = &'static str> {
    ["LCD EFFECT", "Reset to Defaults"].into_iter()
        .chain(LcdPage::ALL.map(LcdPage::name))
        .chain(LcdPage::ALL.map(LcdPage::title))
        .chain(LcdField::ALL.map(LcdField::label))
        .chain(["SHADER SETTINGS"])
        .chain(koko_page::texts())
}
/// The home consoles' list heading (the even-scanline shaders' settings).
const SCAN_HEADING: usize = LCD_TEXT + 2 + 2 * LcdPage::ALL.len() + LcdField::ALL.len();
fn lcd_page_name(page: LcdPage) -> usize { LCD_TEXT + 2 + page.index() }
fn lcd_page_title(page: LcdPage) -> usize { LCD_TEXT + 2 + LcdPage::ALL.len() + page.index() }
fn lcd_field_label(field: LcdField) -> usize {
    LCD_TEXT + 2 + 2 * LcdPage::ALL.len() + field.index()
}
/// A page list: one row per page, then Reset to Defaults.
fn lcd_list(pages: &[LcdPage]) -> Vec<usize> {
    pages.iter().copied().map(lcd_page_name).chain([LCD_RESET]).collect()
}
/// The home consoles' Shader row keys, and their systems.
fn home_shader_platform(key: usize) -> Option<Platform> {
    Some(match key {
        47 => Platform::Nes, 48 => Platform::Snes, 49 => Platform::Md,
        70 => Platform::Psx, 73 => Platform::Tgcd, 103 => Platform::NeoGeo,
        crate::settings::SHADER_NGP_KEY => Platform::Ngp,
        crate::settings::SHADER_WS_KEY => Platform::Ws,
        _ => return None,
    })
}
/// In-game Screen keys that change the picture itself: the paused game's
/// look is redone after them (each system's shader, palette, LCD Effect).
fn game_look_key(key: usize) -> bool {
    use crate::settings::{SHADER_NGP_KEY, SHADER_WS_KEY};
    matches!(key, 0 | 1 | 3 | 21 | 47 | 48 | 49 | 66..=68 | 70 | 73 | 103
        | SHADER_NGP_KEY | SHADER_WS_KEY) || lcd_key(key)
}
/// Settings keys of the LCD Effect rows: the Game Boys', the Neo Geo
/// Pocket's and the WonderSwan's.
fn lcd_key(key: usize) -> bool {
    (66..=68).contains(&key)
        || matches!(key, crate::settings::LCD_EFFECT_NGP_KEY | crate::settings::LCD_EFFECT_WS_KEY)
}

/// Settings > Systems, top to bottom.
const SYSTEM_ORDER: [Platform; 11] = [
    Platform::Gba, Platform::Gbc, Platform::Gb,
    Platform::Nes, Platform::Snes, Platform::Md, Platform::Psx, Platform::Tgcd,
    Platform::NeoGeo, Platform::Ngp, Platform::Ws,
];
const SYSTEM_TITLES: [usize; 11] = [91, 92, 93, 121, 122, 123, 135, 136, 155, 165, 166];
// Special racks follow the supported platforms, not hard-coded GB-era indices.
const RECENTS_RACK: usize = Platform::ALL.len();
const FAVORITES_RACK: usize = RECENTS_RACK + 1;
/// The marked Android apps (apps.rs): the last rack. Not a system.
const APPS_RACK: usize = FAVORITES_RACK + 1;

/// Every Settings value face, by index: setting_face gives these indices.
const SETTING_VALUE_NAMES: [&str; 196] = ["2×", "3×", "4×", "6×", "ON", "OFF",
                              "LCD3x", "Grid", "Dot", "Simpletex",
                              "STANDARD", "RESPONSIVE", "1 FRAME", "2 FRAMES",
                              "DISPLAY SYNC", "TURBO A/B", "A/B",
                              "None", "Random", "Default", "Default Blur",
                              "Dark", "Light", "Low", "Medium", "High", "Custom",
                               "LCD Grid V2", "Grid V2 + GBA", "zfast LCD",
                               "LCD1x", "Simpletex", "AGB-001",
                               "AGS-001", "Sharp Bilinear", "12 HR", "24 HR",
                               "SYNC LAB", "1×", "2×", "3×", "5×", "BUILT-IN",
                               "RA CLOCK LAB", "RETROARCH", "NATIVE",
                               "SLOT.", "GAME BOY", "POCKET", "COLOR",
                               "mGBA", "gpSP", "Gambatte", "SENSOR",
                               "0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10",
                               "Shelf", "AUTO",
                               "INTEGER", "ORIGINAL RATIO", "STRETCH",
                               "FCEUmm", "Nestopia", "Snes9x", "bsnes",
                               "Genesis Plus GX", "PicoDrive", "Original",
                               "GBA CLASSIC", "GBA", "GBA SP", "GBA ALT",
                               "NES", "NES SILVER",
                               "SNES", "SNES ALT", "SNES SILVER", "SNES SILVER ALT",
                               "GENESIS CLASSIC", "GENESIS", "MEGA DRIVE",
                               "zfast-crt", "GDV Trinitron", "CRT Geom Deluxe", "crt-pi",
                               "fakelottes", "crt-aperture", "MIX", "GHOSTING",
                               "BOTTOM", "TOP", "BOTH", "WI-FI", "BLUETOOTH", "ALL", "RUNNING",
                               "Dot Matrix", "crt-easymode", "crt-hyllian", "SABR",
                               "Super Eagle", "xBR-lv2",
                               "Pixel Transparency", "Sunlight Shimmer",
                               "Dot Matrix Color",
                               "PCSX-ReARMed", "Beetle PCE Fast",
                               "PLAYSTATION", "TURBOGRAFX-16", "PC ENGINE",
                               // 119: BFI Brightness, 100% to 200%.
                               "100%", "110%", "120%", "130%", "140%", "150%",
                               "160%", "170%", "180%", "190%", "200%",
                               // 130: BFI Dark Level, BLACK then 10% to 50%.
                               "BLACK", "10%", "20%", "30%", "40%", "50%",
                               // 136: Interface > Wallpaper's OLED Black.
                               "OLED Black",
                               // 137: Interface > Orientation.
                               "LANDSCAPE", "PORTRAIT", "FOLLOW DEVICE",
                               // 140: Emulation > PS1 rows.
                               "DUALSHOCK", "STANDARD", "PER GAME", "SHARED", "PER DISC",
                               // 145: Curvature (OFF is 5).
                               "LIGHT", "MEDIUM", "STRONG",
                               // 148: Screen Size on NES/SNES on narrow screens.
                               "INTEGER (NO CROP)", "4:3",
                               // 150: the even-scanline shaders.
                               "Shimmerless CRT", "crt-1tap", "crt-2tap",
                               // 153: formerly Gameplay > Rewind Style (the row is gone).
                               "CLASSIC", "SCRUB",
                               // 155: Interface > Screen Timeout (OFF is 5).
                               "1 MIN", "2 MIN", "5 MIN", "10 MIN", "30 MIN",
                               // 160: Geolith, the Neo Geo's core.
                               "Geolith",
                               // 161: the Neo Geo bezel.
                               "NEO GEO",
                               // 162: Interface > Band Colour (its own DEFAULT,
                               // not 19's mixed-case "Default").
                               "DEFAULT", "BLUE", "TEAL", "GREEN", "GOLD",
                               "ORANGE", "RED", "PINK", "PURPLE", "BLACK",
                               // 172: Neo Geo System (AUTO, AES, MVS, UNIVERSE),
                               // then Region (AUTO is 172, JAPAN, USA, EUROPE).
                               "AUTO", "AES", "MVS", "UNIVERSE", "JAPAN", "USA", "EUROPE",
                               // 179: Band Colour > Custom, until a hex is chosen.
                               "CUSTOM",
                               // 180: the Neo Geo Pocket's cores, then the WonderSwan's.
                               "Beetle NeoPop", "RACE", "Beetle WonderSwan",
                               // 183: Neo Geo Pocket / WonderSwan Language.
                               "ENGLISH", "JAPANESE",
                               // 185: WonderSwan Palette (WS_PALETTES' order).
                               "GRAYSCALE", "WONDERSWAN", "WONDERSWAN COLOR", "SWANCRYSTAL",
                               // 189 (OWN_BEZEL_VALUES): slot.'s own Neo Geo
                               // Pocket and WonderSwan overlays (AUTO is 66).
                               "NEO GEO POCKET", "NGP COLOR", "WONDERSWAN", "WONDERSWAN COLOR",
                               // 193: Curvature's two lighter steps (saved 5, 4);
                               // appended so no later index moves.
                               "FAINT", "VERY LIGHT",
                               // 195: Custom Curvature left to the preset.
                               "PRESET"];
/// SETTING_VALUE_NAMES' Language values (English, Japanese).
const LANGUAGE_VALUE: usize = 183;
/// SETTING_VALUE_NAMES' own overlay names: Neo Geo Pocket, NGP Color,
/// WonderSwan, WonderSwan Color.
const OWN_BEZEL_VALUES: usize = 189;
/// SETTING_VALUE_NAMES' WonderSwan Palette values.
const WS_PALETTE_VALUE: usize = 185;
/// SETTING_VALUE_NAMES' Neo Geo System values; Region's are NEOGEO_REGION_VALUE.
const NEOGEO_SYSTEM_VALUE: usize = 172;
const NEOGEO_REGION_VALUE: usize = 172;
/// SETTING_VALUE_NAMES' first Band Colour value (Default).
const BAND_VALUE: usize = 162;
/// SETTING_VALUE_NAMES' Band Colour > Custom (after the Neo Geo values).
const BAND_CUSTOM_VALUE: usize = 179;
/// The first start pictures are the console bars: 2 official themes x
/// back/front, then 3 themes x every console bar (CONSOLE_SLOTS: the Neo
/// Geo Pocket's and WonderSwans' since 3.0.15) x back/front.
const BAND_PICTURES: usize = 4 + 3 * slot_ui::bitmaps::CONSOLE_SLOTS * 2;
/// SETTING_VALUE_NAMES' Integer (No Crop), then 4:3.
const SCREEN_FIT_VALUE: usize = 148;
/// Library's rows (MENU_TEXT): Refresh Library (first since 3.0.23), ROM
/// and BIOS folders, Saves, ROM Sync, Redo All Labels, Set Up From Server.
const LIBRARY_ROWS: [usize; 7] = [9, 185, 186, 184, 175, 150, 190];
/// UI_ACTION for Library > Set Up From Server (guided setup).
const SET_UP_ACTION: i32 = 65;
/// LIBRARY_ROWS' rows that open a sub-page (B there returns to them).
const LIBRARY_SAVES_ROW: usize = 3;
const LIBRARY_ROM_SYNC_ROW: usize = 4;
/// Library > Saves: Cloud Saves, Export Saves, Import Saves, the save and
/// state folders, Share Saves, Clean Up Save Names.
const SAVES_HEADING: usize = 182;
const SAVES_ROWS: [usize; 7] = [173, 170, 171, 187, 188, 79, 174];
/// SAVES_ROWS' Share Saves row (it toggles in place).
const SAVES_SHARE_ROW: usize = 5;
/// Library > ROM Sync: Sync Settings, Server Library, Clean Up ROMs.
const ROM_SYNC_HEADING: usize = 183;
const ROM_SYNC_ROWS: [usize; 3] = [189, 176, 177];
/// SETTING_VALUE_NAMES' first Curvature value: Light, Medium, Strong.
const CURVE_VALUE: usize = 145;
/// SETTING_VALUE_NAMES' Faint and Very Light (saved Curvature 5 and 4).
const CURVE_FAINT_VALUE: usize = 193;
/// The Curvature row (MENU_TEXT) and its setting key.
const CURVE_ROW: usize = 149;
const CURVE_KEY: usize = 96;
/// The value face (SETTING_VALUE_NAMES index) of a saved Curvature level;
/// an unknown level shows OFF.
fn curve_face(level: u8) -> usize {
    match level {
        1..=3 => CURVE_VALUE + usize::from(level) - 1,
        4 => CURVE_FAINT_VALUE + 1,
        5 => CURVE_FAINT_VALUE,
        _ => 5,
    }
}
/// SETTING_VALUE_NAMES' PS1 values: DualShock, Standard, then the cards'.
const PSX_VALUE: usize = 140;
/// Settings > Emulation: its rows (MENU_TEXT) and their setting keys.
const EMULATION_ROWS: [usize; 7] = [51, 52, 55, 145, 146, 147, 148];
const EMULATION_KEYS: [usize; 7] = [10, 11, 12, 92, 93, 94, 95];
/// SETTING_VALUE_NAMES' first Orientation value (Landscape, Portrait, Device).
const ORIENTATION_VALUE: usize = 137;
/// SETTING_VALUE_NAMES' "OLED Black" (Interface > Wallpaper).
const OLED_BLACK_VALUE: usize = 136;

/// The value face (an index in SETTING_VALUE_NAMES) a Settings key shows,
/// None for an action-only row. Every key a menu lists must have one: the
/// test every_settings_row_shows_its_value checks all menus on all screens.
fn setting_face(key: usize, settings: &Settings, scoped: &Settings,
                profile: &EmulationProfile, cart: Platform, video: VideoMode,
                cores: &[Core]) -> Option<usize> {
    use crate::settings::Shader;
    let shader = |shader| match shader {
        Shader::Off => 5, Shader::Lcd3x => 6, Shader::Grid => 7,
        Shader::Dot => 8, Shader::Simpletex => 9,
         Shader::LcdGridV2 => 27, Shader::LcdGridV2Gba => 28,
         Shader::ZfastLcd => 29, Shader::Lcd1x => 30,
         Shader::SimpletexGba => 31, Shader::Agb001 => 32,
         Shader::Ags001 => 33, Shader::SharpBilinear => 34,
         Shader::ZfastCrt => 90, Shader::CrtGdvTrinitron => 91,
         Shader::CrtGeomDeluxe => 92, Shader::CrtPi => 93,
         Shader::Fakelottes => 94, Shader::CrtAperture => 95,
         Shader::DotMatrix => 105, Shader::CrtEasymode => 106,
         Shader::CrtHyllian => 107, Shader::Sabr => 108,
         Shader::SuperEagle => 109, Shader::XbrLv2 => 110,
         Shader::DotMatrixColor => 113,
         Shader::ShimmerlessCrt => 150, Shader::Crt1tap => 151, Shader::Crt2tap => 152,
         // SETTING_VALUE_NAMES[26] is "Custom".
         Shader::Custom => 26,
    };
    Some(match key {
        0 => shader(scoped.shader_gba),
        1 => shader(scoped.shader_gb),
        2 => if scoped.shader_for(cart).includes_gba_color() {42}
             else if scoped.colour_for(cart) {4}else{5},
        3 => if scoped.gb_palettes { 4 } else { 5 },
        4 => match scoped.ff_speed { 0 => 5, 2 => 0, 3 => 1, 4 => 2, _ => 3 },
        5 => if scoped.ff_sound { 4 } else { 5 },
        98 => if settings.lower_screen { 4 } else { 5 },
        99 => match crate::settings::SCREEN_TIMEOUTS.iter().position(|&m| m == settings.screen_timeout) {
            Some(at) if at > 0 => TIMEOUT_VALUE + at - 1,
            _ => 5,
        },
        6 => if !scoped.rewind { 5 } else {
            match scoped.rewind_speed { 1 => 38, 2 => 39, 3 => 40, _ => 41 }
        },
        7 => if scoped.turbo { 15 } else { 16 },
        8 => if scoped.rumble { 4 } else { 5 },
        9 => if scoped.eject_save { 4 } else { 5 },
        10 => if profile.show_fps { 4 } else { 5 },
        11 => if profile.responsive_loop { 11 } else { 45 },
        12 => match profile.run_ahead_frames { 1 => 12, 2 => 13, _ => 5 },
        13 => match (settings.show_wifi, settings.show_bluetooth) {
            (true, true) => 100, (true, false) => 101, (false, true) => 102, (false, false) => 5,
        },
        14 => if settings.show_bluetooth { 4 } else { 5 },
        15 => match (settings.show_integrations, settings.apps_running_only) {
            (false, _) => 5, (true, false) => 103, (true, true) => 104,
        },
        32 => if settings.clock_on_top { 99 } else { 98 },
        33 => if settings.icons_on_bottom { 98 } else { 99 },
        16 => match &settings.wallpaper {
            crate::settings::WallpaperPick::None => 17,
            crate::settings::WallpaperPick::Black => OLED_BLACK_VALUE,
            crate::settings::WallpaperPick::Random => 18,
            crate::settings::WallpaperPick::Shelf => 65,
            crate::settings::WallpaperPick::Default => 19,
            crate::settings::WallpaperPick::Blur => 20,
            crate::settings::WallpaperPick::File(_) => 26,
        },
        17 => match settings.wallpaper_tint {
            crate::settings::WallpaperTint::Off => 5,
            crate::settings::WallpaperTint::Low => 23,
            crate::settings::WallpaperTint::Medium => 24,
            crate::settings::WallpaperTint::High => 25,
        },
        18 => match settings.appearance {
            crate::settings::Appearance::Dark => 21,
            crate::settings::Appearance::Light => 22,
            crate::settings::Appearance::Original => 76,
        },
        19 => if settings.show_recents {4}else{5},
        20 => if settings.show_titles {4}else{5},
        21 => shader(scoped.shader_gbc),
        47 => shader(scoped.shader_for(Platform::Nes)),
        48 => shader(scoped.shader_for(Platform::Snes)),
        49 => shader(scoped.shader_for(Platform::Md)),
        70 => shader(scoped.shader_for(Platform::Psx)),
        73 => shader(scoped.shader_for(Platform::Tgcd)),
        103 => shader(scoped.shader_for(Platform::NeoGeo)),
        104 => match scoped.blending_for(Platform::NeoGeo) {
            crate::settings::Blending::Off => 5,
            crate::settings::Blending::Mix => 96,
            crate::settings::Blending::Ghosting => 97,
        },
        74 => match scoped.blending_for(Platform::Tgcd) {
            crate::settings::Blending::Off => 5,
            crate::settings::Blending::Mix => 96,
            crate::settings::Blending::Ghosting => 97,
        },
        // The game's own in game, the system's in Settings > Systems.
        71 => match scoped.blending_for(Platform::Psx) {
            crate::settings::Blending::Off => 5,
            crate::settings::Blending::Mix => 96,
            crate::settings::Blending::Ghosting => 97,
        },
        22 => if scoped.shader_gba.includes_gba_color() { 42 }
            else if scoped.colour_correction_gba {4}else{5},
        23 => if scoped.colour_correction_gbc {4}else{5},
        24 => if scoped.colour_correction_gb {4}else{5},
        25 => bezel_value(scoped.bezel_for(Platform::Gba)),
        44 => bezel_value(scoped.bezel_nes),
        45 => bezel_value(scoped.bezel_snes),
        46 => bezel_value(scoped.bezel_md),
        72 => bezel_value(scoped.bezel_psx),
        // Black Frame Insertion: global, its on/off per system.
        80 => if settings.bfi_for(cart) {4} else {5},
        81 => 119 + usize::from((settings.bfi_boost.clamp(100, 200) - 100) / 10),
        82 => 130 + usize::from(settings.bfi_dark.min(50) / 10),
        83 => if settings.bfi_frames == 0 { 66 } else { 54 + usize::from(settings.bfi_frames.min(3)) },
        75 => bezel_value(scoped.bezel_tgcd),
        105 => bezel_value(scoped.bezel_neogeo),
        crate::settings::BEZEL_NGP_KEY => bezel_value(scoped.bezel_ngp),
        crate::settings::BEZEL_WS_KEY => bezel_value(scoped.bezel_ws),
        106 => NEOGEO_SYSTEM_VALUE + crate::settings::NeoGeoSystem::ALL.iter()
            .position(|c| *c == settings.neogeo_system).unwrap_or(0),
        107 => match settings.neogeo_region {
            crate::settings::NeoGeoRegion::Auto => NEOGEO_REGION_VALUE,
            crate::settings::NeoGeoRegion::Japan => NEOGEO_REGION_VALUE + 4,
            crate::settings::NeoGeoRegion::Usa => NEOGEO_REGION_VALUE + 5,
            crate::settings::NeoGeoRegion::Europe => NEOGEO_REGION_VALUE + 6,
        },
        crate::settings::SHADER_NGP_KEY => shader(scoped.shader_ngp),
        crate::settings::SHADER_WS_KEY => shader(scoped.shader_ws),
        crate::settings::BLENDING_NGP_KEY | crate::settings::BLENDING_WS_KEY =>
            match scoped.blending_for(if key == crate::settings::BLENDING_NGP_KEY { Platform::Ngp } else { Platform::Ws }) {
                crate::settings::Blending::Off => 5,
                crate::settings::Blending::Mix => 96,
                crate::settings::Blending::Ghosting => 97,
            },
        crate::settings::LCD_EFFECT_NGP_KEY | crate::settings::LCD_EFFECT_WS_KEY =>
            match scoped.lcd_effect_for(if key == crate::settings::LCD_EFFECT_NGP_KEY { Platform::Ngp } else { Platform::Ws }) {
                crate::settings::LcdEffect::Off => 5,
                crate::settings::LcdEffect::Transparency => 111,
                crate::settings::LcdEffect::Sunlight => 112,
            },
        crate::settings::NGP_LANGUAGE_KEY => LANGUAGE_VALUE + usize::from(settings.ngp_language.min(1)),
        crate::settings::WS_LANGUAGE_KEY => LANGUAGE_VALUE + usize::from(settings.ws_language.min(1)),
        crate::settings::WS_PALETTE_KEY => WS_PALETTE_VALUE
            + usize::from(settings.ws_palette).min(crate::settings::WS_PALETTES.len() - 1),
        crate::settings::WS_AUDIO_FILTER_KEY => if settings.ws_audio_filter {4} else {5},
        DEBUG_LOG_KEY => if settings.debug_log {4} else {5},
        108 => if settings.band_colour == crate::settings::BandColour::Custom { BAND_CUSTOM_VALUE }
            else { BAND_VALUE + crate::settings::BandColour::ALL.iter()
                .position(|c| *c == settings.band_colour).unwrap_or(0) },
        SCREEN_SIZE_KEY => match video {
            VideoMode::Actual => SCREEN_SIZE_VALUE, VideoMode::Aspect => SCREEN_SIZE_VALUE + 1,
            VideoMode::Stretch => SCREEN_SIZE_VALUE + 2,
            VideoMode::Fit => SCREEN_FIT_VALUE, VideoMode::Wide => SCREEN_FIT_VALUE + 1,
        },
        26 => bezel_value(scoped.bezel_gbc),
        27 => bezel_value(scoped.bezel_gb),
        28 => if settings.time_format==crate::settings::TimeFormat::TwelveHour
            {35}else{36},
        91 => ORIENTATION_VALUE + settings.orientation as usize,
        92 => PSX_VALUE + if settings.psx_dualshock { 0 } else { 1 },
        93 => if settings.psx_vibration { 4 } else { 5 },
        CURVE_KEY => curve_face(settings.curvature),
        crate::settings::KOKO_CURVE_KEY => match settings.koko_curve {
            0 => 195, 1 => 5, 2 => CURVE_FAINT_VALUE, 3 => CURVE_FAINT_VALUE + 1,
            4..=6 => CURVE_VALUE + usize::from(settings.koko_curve) - 4,
            _ => 195,
        },
        94 | 95 => {
            use crate::settings::PsxCard;
            match if key == 94 { settings.psx_card1 } else { settings.psx_card2 } {
                PsxCard::PerGame => PSX_VALUE + 2,
                PsxCard::Shared => PSX_VALUE + 3,
                PsxCard::PerDisc => PSX_VALUE + 4,
                PsxCard::Off => 5,
            }
        }
        29..=31 | 41..=43 | crate::settings::CORE_NGP_KEY => core_value(Engine::core_key_platform(key)
            .map_or(Core::Mgba, |platform| cores[platform as usize])),
        // Frame Blending, LCD Effect and Dither Blending: the game's own in
        // game, the system's default in Settings > Systems.
        60..=65 => {
            use slot_store::Platform::*;
            match scoped.blending_for([Gba, Gbc, Gb, Nes, Snes, Md][key - 60]) {
                crate::settings::Blending::Off => 5,
                crate::settings::Blending::Mix => 96,
                crate::settings::Blending::Ghosting => 97,
            }
        }
        66..=68 => {
            use slot_store::Platform::*;
            match scoped.lcd_effect_for([Gba, Gbc, Gb][key - 66]) {
                crate::settings::LcdEffect::Off => 5,
                crate::settings::LcdEffect::Transparency => 111,
                crate::settings::LcdEffect::Sunlight => 112,
            }
        }
        69 => if scoped.dither_blend_md { 4 } else { 5 },
        _ => return None,
    })
}

/// Simpletex's paper (slot.'s own, restored in 2.1.2) and Dot Matrix's
/// background grain (LuigiRa's dmg-bg, GPL-3), both greyscale PNGs.
const PAPER_PNG: &[u8] = include_bytes!(concat!(env!("CARGO_MANIFEST_DIR"), "/../../assets/shaders/paper.png"));
const DOT_MATRIX_PNG: &[u8] = include_bytes!(concat!(env!("CARGO_MANIFEST_DIR"), "/../../assets/shaders/dmg-bg.png"));

/// A square greyscale PNG as RGBA pixels for the GPU.
fn shader_texture(png: &[u8]) -> Option<(u32, Vec<u8>)> {
    let decoder = png::Decoder::new(std::io::Cursor::new(png));
    let mut reader = decoder.read_info().ok()?;
    let mut buf = vec![0; reader.output_buffer_size()];
    let info = reader.next_frame(&mut buf).ok()?;
    if info.width != info.height || info.bit_depth != png::BitDepth::Eight { return None; }
    let channels = info.color_type.samples();
    let pixels = (info.width * info.height) as usize;
    let rgba = buf[..pixels * channels].chunks_exact(channels).flat_map(|p| match channels {
        1 | 2 => [p[0], p[0], p[0], 255],
        _ => [p[0], p[1], p[2], 255],
    }).collect();
    Some((info.width, rgba))
}

/// Dot Matrix colours for the game's palette: its lightest shade behind,
/// its dark shade for the dots. Without a palette the cores colour the
/// game, and the dots take the classic DMG preset's green.
fn dot_matrix_colours(view: &Settings) -> [u32; 4] {
    if view.gb_palettes {
        let palette = slot_store::GbPalette::all().nth(view.gb_palette as usize)
            .unwrap_or(slot_store::GbPalette::DEFAULT);
        let [light, dots, dark] = palette.dot_matrix();
        [light, dots, light, dark]
    } else {
        [0xD9C425, 0x1D6A6B, 0xFFFFFF, 0x000000]
    }
}

/// A core's name among the setting values.
fn core_value(core: Core) -> usize {
    match core {
        Core::Mgba => 50, Core::Gpsp => 51, Core::Gambatte => 52,
        Core::PcsxRearmed => 114,
        Core::MednafenPceFast => 115,
        Core::Geolith => 160,
        Core::Neopop => 180, Core::Race => 181, Core::BeetleCygne => 182,
        other => 70 + other.index() - Core::Fceumm.index(),
    }
}

/// Pause Emulation's Sun row, drawn with the sun values, not a Settings key.
const SUN_KEY: usize = 100;
/// Pause Emulation's Sensitivity row (tilt and gyro games), drawn with the
/// number values 1 to 10.
const MOTION_KEY: usize = 102;
/// The longest a core picker waits for a clear cart's lid before opening.
const PICKER_LID_WAIT_MS: u64 = 600;
/// Interface > Shelf's value: a shelf name, no Settings key.
const SHELF_PICK_KEY: usize = 101;

/// Hand a motion game's sensitivity to the sensors; every other game
/// reads them as they are.
fn apply_motion(game: Option<&GameSession>, level: u8) {
    let motion = game.is_some_and(GameSession::motion);
    slot_retro::sensors::set_sensitivity(
        if motion { crate::emulation::motion_factor(level) } else { 1.0 });
}

fn light_sensor() -> bool {
    slot_retro::sensors::available() & slot_retro::sensors::ILLUMINANCE != 0
}

/// GB/GBC Bezel row value: OFF, SLOT., or a Watomsk overlay's name.
fn bezel_value(bezel: crate::settings::Bezel) -> usize {
    use crate::settings::Bezel::*;
    match bezel {
        None => 5,
        Default => 46,
        Gb => 47,
        Pocket => 48,
        Color => 49,
        // Watomsk's other designs: setting_values from 77, in this order.
        GbaClassic => 77, Gba => 78, GbaSp => 79, GbaAlt => 80,
        Nes => 81, NesGrayLogo => 82,
        Snes => 83, SnesAlt => 84, SnesGrayLogo => 85, SnesGrayLogoAlt => 86,
        GenesisClassic => 87, Genesis => 88, MegaDrive => 89,
        Psx => 116, Turbografx => 117, PcEngine => 118, NeoGeo => 161,
        // slot.'s own Neo Geo Pocket and WonderSwan overlays.
        NgpAuto | WsAuto => 66,
        Ngp => OWN_BEZEL_VALUES, NgpColor => OWN_BEZEL_VALUES + 1,
        Ws => OWN_BEZEL_VALUES + 2, WsColor => OWN_BEZEL_VALUES + 3,
    }
}

/// Gameplay page labels and the Settings keys they change, in row order.
/// Settings: General, Systems, Controls, Gameplay, Emulation, Status Bar.
// General, Systems, Gameplay, Emulation, Controls, Status Bar.
// Reset to Fresh Install last (Andrew, 2026-11-27): Android asks first.
const SETTINGS_ROWS: [usize; 7] = [81, 117, 33, 49, 125, 58, 151];

/// X/Y Buttons (38, key 7) moved to Systems > Controls (X / Y), where its
/// old value is the default until a system or game chooses.
const GAMEPLAY_ROWS: [usize; 5] = [27, 28, 37, 30, 39];
const GAMEPLAY_KEYS: [usize; 5] = [4, 5, 6, 8, 9];
const SHELF_GAMEPLAY_ROWS: [usize; 6] = [27, 28, 37, 30, 39, 153];
const SHELF_GAMEPLAY_KEYS: [usize; 6] = [4, 5, 6, 8, 9, 98];

/// Settings > Status Bar (Siham 2026-11-09).
const INTERFACE_ROWS: [usize; 7] = [127, 128, 129, 130, 116, 144, 154];
const INTERFACE_KEYS: [usize; 7] = [32, 33, 13, 15, 28, 91, 99];
/// SETTING_VALUE_NAMES' first Screen Timeout minutes value (1 MIN).
const TIMEOUT_VALUE: usize = 155;

#[derive(Clone, Copy)]
struct LiveGameOptions {
    ff_speed: u8,
    ff_sound: bool,
    rewind: bool,
    rewind_speed: u8,
    turbo: bool, // KONKR X/Y Buttons
    rumble: bool,
    eject_save: bool,
}
impl LiveGameOptions {
    fn from_profile(global: &crate::settings::Settings, p: Option<EmulationProfile>,
        platform: Platform) -> Self
    {
        let ff_speed=p.and_then(|v|v.ff_speed_override).unwrap_or(global.ff_speed);
        Self {
            ff_speed,
            ff_sound:p.and_then(|v|v.ff_sound_override).unwrap_or(global.ff_sound),
            // A PlayStation game rewinds only when it was turned on for it.
            rewind:p.and_then(|v|v.rewind_override)
                .unwrap_or(global.rewind && platform != Platform::Psx),
            rewind_speed:p.and_then(|v|v.rewind_speed_override).unwrap_or(global.rewind_speed),
            turbo:p.and_then(|v|v.turbo_override).unwrap_or(global.turbo),
            rumble:p.and_then(|v|v.rumble_override).unwrap_or(global.rumble),
            eject_save:p.and_then(|v|v.eject_save_override).unwrap_or(global.eject_save),
        }
    }
}

#[derive(Clone,Copy)]
struct ClearMaterial {
    key:(usize,usize),
    tex:[slot_gfx::TexId;3], // official back -> PCB -> plastic front
}

struct Engine {
    /// Built with games, not the placeholder a cold start shows before
    /// Android's cached library arrives (where only APPS can be populated).
    had_library: bool,
    /// Each hidden system's carts, out of its rack (Settings > Interface > Shelves).
    hidden_carts: [Vec<slot_store::Cart>; Platform::ALL.len()],
    gpu: Compositor,
    size: (u32, u32),
    shelves: Vec<Shelf>,
    active: usize,
    inserted: bool,
    progress: f32,
    // Original slot. 300ms/6px refusal shake; shelf visuals only.
    refusal: Option<slot_ui::Refusal>,
    insert_started: Option<Instant>,
    screen_power: f32,
    exiting_screen: bool,
    eject_hold_remaining: f32,
    select_down_at: Option<Instant>,
    // HOME release must not close the Link screen opened by SELECT + HOME.
    select_home_consumed: bool,
    select_chorded: bool,
    select_forwarded: bool,
    select_tap_frames: u8,
    chord_releases: u16,
    /// PlayStation: SELECT + L2 / R2 held, rewinding or fast-forwarding
    /// until released (select_chord_bit bits).
    disc_time_held: u16,
    born: Instant,
    last: Instant,
    library_version: u64,
    texture_cache: VecDeque<(usize, usize, slot_gfx::TexId)>,
    last_cart_navigation: Instant,
    cart_render: CartRender,
    clear_material: Option<ClearMaterial>,
    game: Option<GameSession>,
    pending_game: Option<GameSession>,
    link_identity: Option<crate::link_rom::GbaIdentity>,
    link_role: LinkRow,
    link_mode: LinkKind,
    // Optional mode chosen from original Slot's SELECT Mode key. Reset on
    // each new cartridge; keep it when returning from a cancelled link menu.
    link_mode_override: Option<LinkKind>,
    link_phase: LinkMenu,
    link_entry: LinkEntry,
    link_worked_at: u64,
    link_starter: Option<LinkStarter>,
    // Internet tab, typed room code and relayed attempt (link_internet.rs),
    // and the one heading face it draws instead of the stock ones.
    link_inet: crate::link_internet::InternetUi,
    link_inet_face: Option<(slot_gfx::TexId, u32, u32)>,
    link_inet_face_text: String,
    link_art: Option<LinkSprites>,
    link_marks: Marks,
    // A single account-scoped engine outlives individual games, allowing
    // queued offline awards to sync even after the cartridge is ejected.
    ra_service: Option<slot_achievements::Service>,
    ra_signing_out: bool,
    buttons: u16,
    // Settings > Controls: who plays on which port, and Port 2's buttons.
    controls: crate::controls::Controls,
    pad_devices: Vec<crate::controls::Device>,
    pad_held: crate::controls::Held,
    buttons2: u16,
    unseen2: u16,
    held_releases2: u16,
    /// What Port 2's C and Z pressed, for their release.
    cz_pressed2: [u16; 2],
    controls_listen: Option<crate::controls::Listen>,
    controls_faces: std::collections::HashMap<String, (slot_gfx::TexId, u32, u32)>,
    controls_spare_faces: Vec<slot_gfx::TexId>,
    controls_hint_faces: std::collections::HashMap<(&'static str, &'static str), (slot_gfx::TexId, u32)>,
    controls_view: controls_ui::ControlsView,
    /// Game menu > Cheats: the game's cheat files, and the one shown.
    cheat_sources: Vec<crate::cheats::Source>,
    cheat_source: usize,
    port2_remote_noticed: bool,
    // A key came from the handheld's own controls this session.
    builtin_seen: bool,
    // Bumped on every Controls change: the game's layouts are resolved
    // again (with the X/Y Buttons setting they were resolved with).
    controls_rev: u64,
    layouts_for: Option<(u64, bool)>,
    // Changed hotkeys: the Hotkey Button held, whether it made a hotkey or
    // reached the game, keys whose release belongs to a hotkey, and the
    // Hotkey Button held while a hotkey is being mapped.
    hk_mod_down: bool,
    /// When SELECT went down (its tap's length reaches the game).
    select_tap_held: Instant,
    hk_chorded: bool,
    hk_forwarded: bool,
    hk_releases: std::collections::BTreeMap<i32, crate::controls::Action>,
    hk_listen_mod: bool,
    /// EJECT WITHOUT SAVING was picked: the next Input::Exit writes nothing.
    discard_eject: bool,
    // The game menu waits out a possible second slot. tap (Save States).
    menu_reveal_at: Option<Instant>,
    // Save States came from the game menu: B goes back there.
    states_from_menu: bool,
    // The second press of a double tap opened Save States: its release is spent.
    mode_double_press: bool,
    // The slot under the in-game menu: 0 down out of sight, 1 up.
    footer: f32,
    /// B on the in-game Screen page: the slot is sliding down before the
    /// opaque Settings page comes back.
    screen_closing: bool,
    /// The Screen page was opened by its hotkey: Back returns to the game.
    screen_direct: bool,
    /// The Hotkey Button is held on an in-game settings page.
    screen_hotkey_held: bool,
    frame_blend: crate::frame_blend::FrameBlend,
    /// Mega Drive Dither Blending (GDAPT), after Frame Blending.
    dither_blend: crate::dither_blend::DitherBlend,
    /// Sunlight Shimmer's light, and whether it follows the accelerometer.
    tilt: crate::tilt_light::TiltLight,
    tilt_on: bool,
    // Presses no core frame has read yet, and releases held back until one
    // has: a quick tap between two frames must still reach the game.
    unseen_presses: u16,
    held_releases: u16,
    ff_held: bool,
    ff_latched: bool,
    ff_last_release: Option<Instant>,
    rewind_held: bool,
    /// The touch mouse / gun was unplugged for a menu (plugged back quietly).
    pointer_paused: bool,
    /// The game menu was opened by a passing audio-focus loss.
    audio_paused: bool,
    rewind_accum: f32,
    awaiting_game: bool,
    requested_uri: Option<String>,
    prepared_rom: Option<String>,
    game_accum: f64,
    ra_clock: crate::ra_clock_lab::Clock,
    ra_sync_steps: crate::ra_sync::VsyncSteps,
    ra_resampler: crate::ra_sync::Resampler,
    ra_resampled: Vec<i16>,
    ff_stretch: Option<crate::audio_stretch::Stretcher>,
    ff_stretched: Vec<i16>,
    ff_overrun: crate::audio_stretch::Overrun,
    ra_adjust: f64,
    /// Black Frame Insertion: refreshes counted since it began, and the
    /// picture gain chosen for this refresh (1.0 when off).
    bfi_phase: u64,
    bfi_gain: f32,
    /// RETROARCH mode's automatic Frame Delay; `frame_delay_used_ns` is the
    /// wait applied in this callback.
    frame_delay: crate::ra_sync::FrameDelay,
    frame_delay_used_ns: Option<i64>,
    perf_last: Instant,
    perf_rendered: u32,
    perf_emulated: u32,
    perf_catchup: u32,
    // Read-only cadence: real libretro steps per GL callback, not RA guesses.
    perf_step0: u32,
    perf_step1: u32,
    perf_step_multi: u32,
    external_pending: bool,
    overlay: ShelfOverlay,
    studio: Option<cart_studio::Studio>,
    cart_library: Option<cart_library::CartLibrary>,
    /// Textures Cart Studio drew its small carts in, free to draw again.
    studio_pool: Vec<slot_gfx::TexId>,
    settings: Settings,
    game_emulation: Option<EmulationProfile>,
    emulation_core_labels: [(slot_gfx::TexId, u32, u32); Core::ALL.len()],
    video_mode: VideoMode,
    wallpaper_texture: Option<slot_gfx::TexId>,
    wallpaper_personal: bool,
    /// Shelf wallpaper: one texture per shelf, decoded off the GL thread.
    shelf_wallpaper_texs: Vec<Option<slot_gfx::TexId>>,
    shelf_wallpaper_ready: Vec<bool>,
    shelf_wallpaper_rx: Option<std::sync::mpsc::Receiver<(usize, Vec<u8>)>>,
    wallpaper_name_face: Option<(slot_gfx::TexId, u32, u32)>,
    /// Band Colour's value while Custom: the chosen #RRGGBB.
    band_hex_face: Option<(slot_gfx::TexId, u32, u32)>,
    /// The Custom colour page, while it is open.
    hex_entry: Option<hex_entry::HexEntry>,
    /// Interface > Shelf: the shelf (SHELF_KEYS) whose wallpaper Import and
    /// Delete act on while the Shelf wallpaper is picked, and its names.
    wallpaper_shelf: usize,
    shelf_name_faces: Vec<(slot_gfx::TexId, u32, u32)>,
    /// Live rear/front v1.7.0 slot textures. Always draw in proper depth order.
    slot_faces: Option<(slot_gfx::TexId, slot_gfx::TexId)>,
    slot_dark_faces: (slot_gfx::TexId, slot_gfx::TexId),
    /// Every console's slot bar in the current appearance's bar theme.
    home_slot_faces: [(slot_gfx::TexId, slot_gfx::TexId); slot_ui::bitmaps::CONSOLE_SLOTS],
    /// The console bars in the three bar themes, made once like slot.'s own.
    home_slot_themes: [[(slot_gfx::TexId, slot_gfx::TexId); slot_ui::bitmaps::CONSOLE_SLOTS];
        slot_ui::bitmaps::BAR_THEMES],
    /// Whether the footer's clock and percent textures are inked black.
    footer_inked_dark: bool,
    /// What closes those slots' holes (none for the Famicom's open slot).
    home_closers: [Option<slot_ui::SlotCloser>; 4],
    slot_light_faces: (slot_gfx::TexId, slot_gfx::TexId),
    gb_bezel_tex: slot_gfx::TexId,
    gbc_bezel_tex: slot_gfx::TexId,
    /// The bezel fitted to the panel, and what it was fitted for (the
    /// picture rect it frames, rounded).
    fitted_bezel: Option<(slot_gfx::TexId, (crate::settings::Bezel, Platform, (u32, u32), [i32; 4]))>,
    /// The game picture sits at the top of the screen: a Watomsk logo is
    /// in the band under it.
    picture_top: bool,
    /// A system logo strip under the picture (WatomskFit::Strip): the share of
    /// the screen's height the picture may use. None: the usual fit.
    picture_inset: Option<f32>,
    custom_wallpaper_present: bool,
    /// user.png's modified time, to tell a fresh import from any other reload.
    user_wallpaper_stamp: Option<std::time::SystemTime>,
    /// The Screenshot hotkey: read the next frame shown.
    screenshot_requested: bool,
    setting_values: Vec<(slot_gfx::TexId, u32, u32)>,
    // Settings > Systems default cores, by Platform order.
    default_cores: [Core; Platform::ALL.len()],
    /// Settings > Systems' Screen Size, per system.
    system_video_modes: [VideoMode; Platform::ALL.len()],
    // The live Palette row shows the palette's own name, one face per palette.
    palette_values: Vec<(slot_gfx::TexId, u32, u32)>,
    setting_carets: [(slot_gfx::TexId, u32, u32); 2],
    settings_hints: [(slot_gfx::TexId, u32); 2],
    /// The in-game Screen page's L1 R1 Size, right of the cart.
    screen_size_hint: (slot_gfx::TexId, u32),
    // A Custom Shader row's legend (with Y), and Y alone beside the slot.
    koko_row_hints: [(slot_gfx::TexId, u32); 3],
    koko_panel_hint: (slot_gfx::TexId, u32),
    // LCD Effect parameters: the shown page's values (redrawn as they
    // change), the legends offering A Adjust and in-game Y Preview, the
    // preview itself, and edits not yet written to Settings.json.
    lcd_value_faces: Vec<(slot_gfx::TexId, u32, u32)>,
    lcd_row_hints: [(slot_gfx::TexId, u32); 3],
    lcd_page_hints: [(slot_gfx::TexId, u32); 3],
    lcd_preview: bool,
    lcd_dirty_since: Option<Instant>,
    // The koko bundle's presets (manifest order) and the folder they came from.
    koko_list: Vec<slot_gfx::KokoPresetInfo>,
    koko_list_root: Option<PathBuf>,
    koko_warned: bool,
    // The Shader row's "Custom: <preset>" faces, one per listed preset, and
    // the bundle folder and screen width they were made for.
    koko_faces: Vec<(slot_gfx::TexId, u32, u32)>,
    koko_faces_for: Option<(Option<PathBuf>, u32)>,
    // Shader Settings: the bundle's rows, the open preset's values and the
    // value faces.
    koko_page_rows: Vec<PageRow>,
    koko_page_preset: Vec<(String, f32)>,
    koko_value_faces: Vec<(slot_gfx::TexId, u32, u32)>,
    about_texture: Option<slot_gfx::TexId>,
    update_status: u8,
    update_auto: bool,
    update_installed_face: Option<(slot_gfx::TexId,u32,u32)>,
    update_version_face: Option<(slot_gfx::TexId,u32,u32)>,
    menu_seen: u8,
    menu_opened: Instant,
    menu_cursor_y: f32,
    menu_textures: Vec<(slot_gfx::TexId, u32, u32)>,
    menu_hints: [(slot_gfx::TexId, u32); 2],
    first_run_hint: (slot_gfx::TexId, u32),
    onboarding_note: (slot_gfx::TexId, u32),
    all_hidden_title: (slot_gfx::TexId, u32, u32),
    all_hidden_hint: (slot_gfx::TexId, u32),
    shelf_no_games_hint: (slot_gfx::TexId, u32),
    shelf_status: u8,
    /// The scan under way: carts read, of how many (0 while listing).
    scan_progress: (u32, u32),
    /// Its count under the bar, and the text it was drawn from.
    scan_count: Option<(slot_gfx::TexId, u32, u32)>,
    scan_count_text: String,
    shelf_status_faces: [(slot_gfx::TexId, u32, u32); 8],
    shelf_status_start: (slot_gfx::TexId, u32),
    game_menu_hints: [(slot_gfx::TexId, u32); 3],
    // Same centered role, progress and failure faces as original slot.
    link_role_faces: [(slot_gfx::TexId, u32, u32); 2],
    link_step_faces: [(slot_gfx::TexId, u32, u32); 2],
    link_fail_faces: [(slot_gfx::TexId, u32, u32); 4],
    link_connected_face: (slot_gfx::TexId, u32, u32),
    link_hints: [[(slot_gfx::TexId, u32); 3]; 2],
    link_switch_hints: [[(slot_gfx::TexId, u32); 4]; 2],
    link_swap_icon: [(slot_gfx::TexId, u32); 2],
    /// Multiplayer's LAN / WAN slide switch: track, knob, house, globe.
    net_switch_faces: [(slot_gfx::TexId, u32, u32); 4],
    /// Where its knob is: 0 at the house (LAN), 1 at the globe (WAN).
    net_switch_t: f32,
    link_connected_hints: [[(slot_gfx::TexId, u32); 2]; 2],
    link_failed_hints: [[(slot_gfx::TexId, u32); 1]; 2],
    // R1 WAN, L1 LAN, Y Share, UP Digit, arrows Move, A Join.
    link_inet_hints: [[(slot_gfx::TexId, u32); 6]; 2],
    board_texture: Option<slot_gfx::TexId>,
    picker: Option<CorePicker>,
    socket_textures: [slot_gfx::TexId; Core::ALL.len()],
    chip_textures: [slot_gfx::TexId; Core::ALL.len()],
    chip_blank: slot_gfx::TexId,
    pak_chip_textures: [slot_gfx::TexId; Core::ALL.len()],
    pak_chip_blank: slot_gfx::TexId,
    /// The NES, Super Nintendo and Mega Drive chips with no core name.
    home_chip_blanks: [slot_gfx::TexId; 6],
    chip_shadow: slot_gfx::TexId,
    core_legend_faces: [(slot_gfx::TexId, u32); 3],
    /// The picker's second hint row: X File names (On/Off), Y Backups,
    /// R1 Rescrape label (3.0.21), L1 Delete.
    core_legend_extra: [(slot_gfx::TexId, u32); 4],
    /// Faces drawn before their cart's label changed: kept on screen until
    /// the worker's new face replaces them in place (key = shelf, index).
    stale_faces: HashSet<(usize, usize)>,
    a_down_at: Option<Instant>,
    home_launch_held: bool,
    fresh_launch: bool,
    mode_down_at: Option<Instant>,
    /// SELECT is physically down, whatever screen has the input.
    select_physical: bool,
    /// SELECT+X / SELECT+START presses whose releases are still to consume.
    combo_releases: u8,
    eject_sound_armed: bool,
    mode_last_tap: Option<Instant>,
    polaroids: Option<Polaroids>,
    photo_textures: Vec<slot_gfx::TexId>,
    /// The Save States legend and its confirm legend, made once and
    /// redrawn on each opening (they used to leak a texture each time).
    polaroid_legend: Vec<slot_gfx::TexId>,
    polaroid_title_texture: Option<slot_gfx::TexId>,
    hud: Hud,
    clock_text: String,
    last_system_status_rev: u64,
    clock_texture: Option<slot_gfx::TexId>,
    clock_face: Printed,
    battery_percent: Option<u8>,
    battery_texture: Option<slot_gfx::TexId>,
    battery_face: Printed,
    battery: Option<Battery>,
    bolt_texture: slot_gfx::TexId,
    bolt_light_texture: slot_gfx::TexId,
    letter_texture: Option<slot_gfx::TexId>,
    letter_face: Printed,
    letter_shown_at: Option<Instant>,
    // Unmodified upstream system names: 200ms in, 1200ms hold, 800ms out.
    platform_faces: [Printed; Platform::ALL.len()],
    recents_platform_face: Printed,
    favorites_platform_face: Printed,
    apps_platform_face: Printed,
    focus_seen: Option<(usize, String)>,
    focus_dirty_since: Option<Instant>,
    // Upstream v1.7 menu key-repeat belongs to the UI clock, never libretro.
    menu_held: Option<(i32,u64,usize)>,
    menu_repeat_dispatch: bool,
    platform_shown_at: Option<Instant>,
    selected_title_name: String,
    selected_title_face: Printed,
    selected_title_texture: Option<slot_gfx::TexId>,
}

/// The upstream wallpaper.deck expects Config/ to exist on an SD card.
/// Android's fresh app-private filesDir does not necessarily contain it yet.
fn pick_wallpaper_android(root: &Path) -> Option<PathBuf> {
    if let Err(error) = std::fs::create_dir_all(root.join("Config")) {
        eprintln!("slot-konkr: cannot initialize wallpaper deck: {error}");
    }
    crate::wallpaper::pick(root, 0)
}

/// Reuse Slot v1.7.0's exact wallpaper selector. Only Android app-private
/// The Screenshot hotkey's PNG, for Android to file in Pictures/Screenshots.
pub(crate) static SCREENSHOT: Mutex<Option<Vec<u8>>> = Mutex::new(None);

/// The screen as shown, encoded off the GL thread; Android saves it.
fn capture_screenshot(gpu: &Compositor, size: (u32, u32)) {
    let (w, h) = size;
    if w == 0 || h == 0 { return; }
    let rgba = gpu.read_window(size);
    std::thread::spawn(move || {
        if let Some(png) = cart_studio::encode_png(&rgba, w, h) {
            *SCREENSHOT.lock().unwrap_or_else(|e| e.into_inner()) = Some(png);
            UI_ACTION.lock().unwrap_or_else(|e| e.into_inner()).push_back(40);
        }
    });
}

/// When Wallpapers/user.png was last written, if it exists.
fn user_wallpaper_stamp(root: &Path) -> Option<std::time::SystemTime> {
    std::fs::metadata(root.join("Wallpapers/user.png")).and_then(|m| m.modified()).ok()
}

/// Wallpapers/ files are eligible: never access ROMs or external SAF paths.
fn wallpaper_pixels(root: Option<&Path>, selection: &crate::settings::WallpaperPick)
    -> (Option<Vec<u8>>, bool)
{
    use crate::settings::WallpaperPick;
    let default = || slot_ui::default_background_native().map(|v|v.to_vec());
    let personal = match (selection, root) {
        (WallpaperPick::None | WallpaperPick::Black, _) => return (None, false),
        (WallpaperPick::Default, _) => return (default(), false),
        (WallpaperPick::Blur, _) =>
            return (slot_ui::blur_background_native().map(|v|v.to_vec()), false),
        // Shelves without their own file show the bundled default.
        (WallpaperPick::Shelf, _) => return (default(), false),
        (WallpaperPick::File(name), Some(root)) => {
            if crate::wallpaper::list(root).contains(name) {
                Some(root.join("Wallpapers").join(name))
            } else { None }
        }
        (WallpaperPick::Random, Some(root)) => pick_wallpaper_android(root),
        _ => None,
    };
    if let Some(image) = personal.and_then(|p|slot_ui::wallpaper_face_native(&p)) {
        (Some(image), true)
    } else {
        // Official Slot falls back to the bundled default for an empty random
        // deck or a deleted file. Never silently mutate the saved selection.
        (default(), false)
    }
}

/// The lower-screen panel's buttons, by the number LowerScreenPanel.kt
/// sends: each does what its hotkey does.
const TOUCH_ACTIONS: [crate::controls::Action; 11] = {
    use crate::controls::Action::*;
    [SaveState, LoadState, FastForward, Rewind, Screenshot, Smaller, Bigger,
     ShaderPrev, ShaderNext, Screen, GameMenu]
};

/// The device the fresh-install defaults are chosen for.
fn this_device(size: (u32, u32)) -> crate::settings::Device {
    crate::settings::Device {
        konkr: is_konkr(),
        retroid_pocket_classic: RPC_DEFAULT_RESPONSIVE.load(Ordering::Acquire),
        three_two: crate::settings::Device::is_three_two(size),
    }
}

impl Engine {
    fn new(library_version: u64, library: Option<&[RomEntry]>) -> Result<Self, String> {
        let size = panel_size();
        // The canvas stays 480 high and takes the panel's shape (720 wide on
        // the KONKR's 3:2). Text, glyphs and vector art are drawn for the
        // panel, not stretched. Set both before the first face is built.
        slot_gfx::set_canvas_for_panel(size);
        slot_ui::density::set_scale(size.1 as f32 / OUT_H as f32);
        // The slot bars and bezels decode on worker threads while GL starts.
        let start_pixels = start_pixels();
        let mut gpu = Compositor::new(&AndroidSurface { size }).map_err(|e| e.to_string())?;
        let device = this_device(size);
        let settings = storage_root().map(|root| {
                if Settings::is_fresh(&root) { Settings::seed_fresh_install(&root); }
                Settings::load_for_device(&root, device)
            })
            .unwrap_or_else(|| Settings::first_install_defaults_for_device(device));
        let mut controls = storage_root()
            .map(|root| crate::controls::Controls::load(&root))
            .unwrap_or_default();
        if let Some(warning) = crate::settings::take_load_warning() {
            // "Settings ..." or "Controls ...": the file the page names.
            log_error(&Notice::problem(warning.as_str()), &"kept as .json.bad");
            show_shell_page(&["settings", warning.split(' ').next().unwrap_or("Settings")]);
        }
        // Until Android lists the controllers: L3/R3 only if seen before.
        controls.hotkeys.sticks = controls.builtin_sticks;
        // Upstream Slot delegates colour correction to libretro core options.
        // Disable the dev13 approximate GPU grade to avoid double correction.
        gpu.enable_context_recovery();
        gpu.set_colour_correction(false);
        FF_AUDIO_ENABLED.store(settings.ff_sound, Ordering::Release);
        crate::debug_log::set_enabled(settings.debug_log);
        // One `gl:` line per context creation (GL version, vendor, extensions, limits).
        crate::debug_log::log(crate::debug_log::Level::Info, "SlotKONKR", &slot_gfx::gl_info().line());
        crate::settings::CoreExtras::store(&settings);
        let visuals_root = storage_root();
        if let Some(root) = visuals_root.as_deref() {
            slot_ui::set_theme(slot_store::Theme::read(root));
        }
        let custom_wallpaper_present = visuals_root.as_deref()
            .is_some_and(|root| root.join("Wallpapers/user.png").is_file());
        let user_wallpaper_stamp = visuals_root.as_deref().and_then(user_wallpaper_stamp);
        let (wallpaper_pixels, wallpaper_personal) =
            wallpaper_pixels(visuals_root.as_deref(), &settings.wallpaper);
        let wallpaper_texture = wallpaper_pixels.map(|rgba|
            gpu.create_texture(slot_ui::native_w(), slot_ui::native_h(), &rgba));
        // Preserve existing Config/theme.txt custom colours as an opt-out.
        let custom_colours = visuals_root.as_deref()
            .is_some_and(|root| root.join("Config/theme.txt").exists());
        let mut pixels = start_pixels.join().unwrap_or_else(|_| {
            crate::game::log_launch_timing("start pictures made on the GL thread (a worker failed)");
            StartJob::all().iter().map(StartJob::make).collect()
        }).into_iter();
        let band_rgb = settings.band_rgb();
        let mut made = 0usize;
        let mut upload = |gpu: &mut Compositor| match pixels.next().expect("every start picture decoded") {
            StartPicture::Texture(mut rgba, w, h) => {
                if made < BAND_PICTURES {
                    if let Some(rgb) = band_rgb { slot_ui::tint_band(&mut rgba, rgb); }
                }
                made += 1;
                gpu.create_texture(w, h, &rgba)
            }
            StartPicture::Face(face) => gpu.create_face(&face),
        };
        // Both official themes are cached once. Toggling doesn't allocate
        // textures on the GL thread or shift the original Slot animation.
        let slot_dark_faces = (upload(&mut gpu), upload(&mut gpu));
        let slot_light_faces = (upload(&mut gpu), upload(&mut gpu));
        let footer_inked_dark_at_start = settings.appearance == crate::settings::Appearance::Light;
        let home_slot_themes = [0usize, 1, 2].map(|_| [(); slot_ui::bitmaps::CONSOLE_SLOTS]
            .map(|_| (upload(&mut gpu), upload(&mut gpu))));
        let home_slot_faces = home_slot_themes[settings.appearance.bar_theme()];
        // The home consoles' bars are open recesses like the GB/GBA bar
        // (Siham 2026-11-02): no flap or doors close them any more.
        let home_closers: [Option<slot_ui::SlotCloser>; 4] = [None; 4];
        let slot_faces = if custom_colours { None }
            else if settings.appearance == crate::settings::Appearance::Light {
                Some(slot_light_faces)
            } else { Some(slot_dark_faces) };
        // Official 720x480 GB/GBC screen bezels, sampled once for KONKR.
        let gb_bezel_tex = upload(&mut gpu);
        let gbc_bezel_tex = upload(&mut gpu);

        let mut shelves = Vec::new();

        // First-run empty shelf: never synthesize fake demo cartridges.
        let grouped = library.map(carts_by_platform)
            .unwrap_or_else(|| std::array::from_fn(|_| Vec::new()));
        let mut hidden_carts: [Vec<slot_store::Cart>; Platform::ALL.len()] =
            std::array::from_fn(|_| Vec::new());
        for (system, mut carts) in grouped.into_iter().enumerate() {
            if let Some(root) = visuals_root.as_deref() {
                for cart in &mut carts {
                    let uri = cart.rom.to_string_lossy();
                    let filename = format!("{}.png", core_selection::key(&uri));
                    // Only app-private labels are used; never rewrite ROMs.
                    cart.label = Some(root.join("Labels").join(filename));
                    // A disc system's game whose label is disc art (the
                    // `.kind` sidecar) is drawn as a disc; the rest keep
                    // their case and box.
                    slot_ui::refresh_disc_shell(cart);
                }
            }
            // A hidden system keeps its rack, emptied: its carts wait aside,
            // so Recents and Favorites (built from the racks) skip them too.
            if settings.system_hidden(Platform::ALL[system]) {
                hidden_carts[system] = std::mem::take(&mut carts);
            }
            shelves.push(Shelf::new(carts));
        }
        // The rack following all supported systems mirrors ten recent ROMs.
        // Do not modify the system shelves or their ROM roots.
        let recent_ids=visuals_root.as_deref().map(crate::recents::load)
            .unwrap_or_default();
        let system_carts: Vec<&[slot_store::Cart]> = shelves.iter()
            .take(Platform::ALL.len()).map(|shelf| shelf.carts.as_slice()).collect();
        let recent_carts=crate::recents::carts(&recent_ids, &system_carts);
        shelves.push(Shelf::new(if settings.show_recents {
            recent_carts
        } else { Vec::new() }));
        // The Favorites rack contains cartridges from every supported system.
        // URI identity keeps identical ROM filenames in distinct folders separate.
        let favorite_ids=visuals_root.as_deref().map(crate::favorites::load)
            .unwrap_or_default();
        let system_carts: Vec<&[slot_store::Cart]> = shelves.iter()
            .take(Platform::ALL.len()).map(|shelf| shelf.carts.as_slice()).collect();
        let favorite_carts=crate::favorites::carts(&favorite_ids, &system_carts);
        shelves.push(Shelf::new(favorite_carts));
        // The marked Android apps: no system's, so not in the two above.
        shelves.push(Shelf::new(visuals_root.as_deref()
            .map(crate::apps::load).unwrap_or_default()));

        // Original Slot names, not abbreviations: Game Boy Advance,
        // Game Boy, Game Boy Color. Keep the existing 3x antialiased 16px
        // font, centered placement and official 200/1200/800ms fade.
        // Cache textures once rather than rebuilding on every L1/R1.
        let platform_faces = Platform::ALL.map(|platform| {
            let face = platform_name_face(platform.name());
            let tex = gpu.create_face(&face);
            Printed::new(tex, face.w)
        });

        let recent_label = platform_name_face("RECENTS");
        let recents_platform_face=Printed::new(
            gpu.create_face(&recent_label),
            recent_label.w);
        let favorites_label=platform_name_face("FAVORITES");
        let favorites_platform_face=Printed::new(
            gpu.create_face(&favorites_label),
            favorites_label.w);
        let apps_label=platform_name_face("APPS");
        let apps_platform_face=Printed::new(
            gpu.create_face(&apps_label),
            apps_label.w);

        let gba = upload(&mut gpu);
        let gb = upload(&mut gpu);
        let gbc = upload(&mut gpu);
        let home_shadows = slot_ui::HomeMould::ALL.map(|m| (m, upload(&mut gpu)));
        // The exact original Slot 9x9 pixel star, bright yellow with dark rim.
        let star=slot_ui::star_face(2, [0xf6,0xc3,0x2c]);
        let star_tex=gpu.create_face(&star);
        for shelf in &mut shelves {
            shelf.set_shadow(gba);
            shelf.set_gb_shadow(GbShell::Notched, gb);
            shelf.set_gb_shadow(GbShell::Rounded, gbc);
            for (m, tex) in home_shadows { shelf.set_home_shadow(m, tex); }
            shelf.set_star(star_tex,star.w,star.h);
            shelf.mark_starred(|cart|favorite_ids.iter()
                .any(|uri|uri==cart.rom.to_string_lossy().as_ref()));
        }

        let art = slot_ui::link_marks();
        let mut sprite = |face: slot_ui::CartFace| Sprite {
            tex: gpu.create_face(&face), w: face.w, h: face.h,
        };
        let link_marks = Marks {
            arcs_right: art.arcs_right.map(&mut sprite),
            arcs_left: art.arcs_left.map(&mut sprite),
            clicks: sprite(art.clicks),
            arrow_left: sprite(art.arrow_left),
            arrow_right: sprite(art.arrow_right),
        };
        let menu_textures = MENU_TEXT.iter().copied().chain(lcd_texts()).map(|label| {
            let face = quick_value_face(label, true);
            let tex = gpu.create_face(&face);
            (tex, face.w, face.h)
        }).collect();
        let swap = controls.menu_swap_ab;
        let menu_hints = [("A", "Select"), ("B", "Back")].map(|(key, label)| {
            let face = hint_face(crate::controls::menu_keycap(key, swap), label);
            let tex = gpu.create_face(&face);
            (tex, face.w)
        });
        // Authentic Slot raster/keycap for a clean library. Render it in the
        // GL scene rather than above it in an Android TextView.
        let first_run_hint = {
            let face = onboarding_instruction_face(
                "PRESS", "START", ", THEN SELECT LIBRARY TO ADD GAMES");
            (gpu.create_face(&face), face.w)
        };
        let shelf_no_games_hint = {
            let face = onboarding_instruction_face(
                "PRESS", "START", "TO SELECT YOUR ROM FOLDER");
            (gpu.create_face(&face), face.w)
        };
        let all_hidden_title = {
            let face = quick_value_face("ALL SYSTEMS HIDDEN", true);
            (gpu.create_face(&face), face.w, face.h)
        };
        let all_hidden_hint = {
            let face = onboarding_instruction_face("PRESS", "START", ", THEN SETTINGS TO SHOW THEM");
            (gpu.create_face(&face), face.w)
        };
        let onboarding_note = {
            let face = onboarding_note_face("(ZIP ROMS SUPPORTED)");
            (gpu.create_face(&face), face.w)
        };
        let shelf_status_faces = SHELF_STATUS_TEXT.map(|label| {
            let face = quick_value_face(label, true);
            (gpu.create_face(&face), face.w, face.h)
        });
        let shelf_status_start = {
            let face = hint_face("START", "Open Library");
            (gpu.create_face(&face), face.w)
        };
        // Original Slot keycap typography also describes the actual in-game
        // shortcuts, so users need not guess physical controller buttons.
        let game_menu_hints = [
            ("B", "Back"), ("SEL+R1", "Save"), ("SEL+L1", "Load"),
        ].map(|(key, label)| {
            let face = hint_face(crate::controls::menu_keycap(key, swap), label);
            let tex = gpu.create_face(&face);
            (tex, face.w)
        });
        let make_link_text = |gpu: &mut Compositor, label: &str| {
            // Identical font, 30px scale, ink, centering and side padding
            // to original slot/src/frontend.rs menu_faces(), not our
            // Android Settings quick_value_face fallback.
            let face = menu_face(label);
            (gpu.create_face(&face), face.w, face.h)
        };
        let link_role_faces = LinkRow::ALL
            .map(|role| make_link_text(&mut gpu, role.text()));
        let link_step_faces = LinkStep::ALL
            .map(|step| make_link_text(&mut gpu, step.line()));
        let link_fail_faces = LinkFail::SHOWN
            .map(|failure| make_link_text(&mut gpu, failure.line()));
        let link_connected_face = make_link_text(&mut gpu, "Linked");
        let mut link_hint = |key, label, ink| {
            let face = if key == "SWAP" { slot_ui::arrows_hint_face_ink(label, ink) }
                else { slot_ui::hint_face_ink(crate::controls::menu_keycap(key, swap), label, ink) };
            (gpu.create_face(&face), face.w)
        };
        let inks = [[246,244,239], [23,23,25]];
        let link_switch_hints = inks.map(|ink| [("B","Cancel"), ("SELECT","Mode"),
            ("SWAP","Swap"), ("A","Link")].map(|(k,v)| link_hint(k,v,ink)));
        let link_hints = link_switch_hints.map(|[cancel, _, swap, link]| [cancel, swap, link]);
        let link_connected_hints = inks.map(|ink| [("B","Back"), ("A","End Link")]
            .map(|(k,v)| link_hint(k,v,ink)));
        let link_failed_hints = inks.map(|ink| [link_hint("A","OK",ink)]);
        let link_inet_hints = inks.map(|ink| [("R1","WAN"), ("L1","LAN"),
            ("Y","Share"), ("UP","Digit"), ("SWAP","Move"), ("A","Join")]
            .map(|(k,v)| link_hint(k,v,ink)));
        let net_switch_faces = [slot_ui::NetPart::Track, slot_ui::NetPart::Knob,
            slot_ui::NetPart::House, slot_ui::NetPart::Globe].map(|part| {
            let face = slot_ui::net_switch_face(part);
            (gpu.create_face(&face), face.w, face.h)
        });
        // The arrows alone, for a legend too wide for a narrow screen.
        let link_swap_icon = inks.map(|ink| {
            let face = slot_ui::arrows_hint_face_ink("", ink);
            (gpu.create_face(&face), face.w)
        });
        let setting_values = SETTING_VALUE_NAMES
            .into_iter().map(|value| {
                let face = quick_value_face(value, true);
                let tex = gpu.create_face(&face);
                (tex, face.w, face.h)
            }).collect();
        let palette_values = slot_store::GbPalette::all().map(|palette| {
            let face = quick_value_face(palette.label(), true);
            (gpu.create_face(&face), face.w, face.h)
        }).collect();
        let wallpaper_name_face = match &settings.wallpaper {
            crate::settings::WallpaperPick::File(_) => {
                let name = settings.wallpaper.label();
                let short: String = name.chars().take(18).collect();
                let face = quick_value_face(&short, true);
                Some((gpu.create_face(&face), face.w, face.h))
            }
            _ => None,
        };
        let band_hex_face = settings.band_hex.map(|rgb| {
            let face = quick_value_face(&crate::settings::format_hex_colour(rgb), true);
            (gpu.create_face(&face), face.w, face.h)
        });
        let shelf_name_faces = crate::wallpaper::SHELF_KEYS.iter().map(|key| {
            let face = quick_value_face(key, true);
            (gpu.create_face(&face), face.w, face.h)
        }).collect();
        let emulation_core_labels = Core::ALL.map(|core| {
            let face = quick_value_face(core.text(), true);
            (gpu.create_face(&face), face.w, face.h)
        });
        let setting_carets = [false, true].map(|right| {
            let face = quick_caret_face(right);
            let tex = gpu.create_face(&face);
            (tex, face.w, face.h)
        });
        let settings_hints = [
            hint_face(crate::controls::menu_keycap("B", swap), "Back"), arrows_hint_face("Change")
        ].map(|face| {
            let tex = gpu.create_face(&face);
            (tex, face.w)
        });
        let koko_value_faces = (0..crate::settings::KOKO_PAGE_IDS.len()).map(|_| {
            let face = quick_value_face("Preset", true);
            (gpu.create_face(&face), face.w, face.h)
        }).collect();
        let lcd_value_faces = (0..6).map(|_| {
            let face = quick_value_face("0.00", true);
            (gpu.create_face(&face), face.w, face.h)
        }).collect();
        let [lcd_row_hints, lcd_page_hints] = [("A", "Adjust"), ("Y", "Preview")].map(|middle| {
            [hint_face(crate::controls::menu_keycap("B", swap), "Back"),
                hint_face(crate::controls::menu_keycap(middle.0, swap), middle.1), arrows_hint_face("Change")]
                .map(|face| (gpu.create_face(&face), face.w))
        });
        let koko_row_hints = [hint_face(crate::controls::menu_keycap("B", swap), "Back"),
            hint_face(crate::controls::menu_keycap("Y", swap), "Use for All"), arrows_hint_face("Change")]
            .map(|face| (gpu.create_face(&face), face.w));
        let koko_panel_hint = {
            let face = hint_face(crate::controls::menu_keycap("Y", swap), "For All");
            (gpu.create_face(&face), face.w)
        };
        let screen_size_hint = {
            let face = hint_face("L1+R1", "Size");
            (gpu.create_face(&face), face.w)
        };
        // Rasterize the detailed barcode About label only when opened.
        // Creating SVG / fonts during every cold boot needlessly delays shelf.
        let about_texture = None;
        let chip = chip_face(Some(Core::Mgba));
        let chip_texture = gpu.create_face(&chip);
        let socket_textures = Core::ALL.map(|core| {
            let face = socket_face(core);
            gpu.create_face(&face)
        });
        let chip_textures = Core::ALL.map(|core| {
            if core == Core::Mgba { return chip_texture; }
            let face = chip_face(Some(core));
            gpu.create_face(&face)
        });
        let blank = chip_face(None);
        let chip_blank = gpu.create_face(&blank);
        // GB/GBC boards hop their own big pak chip between two footprints.
        let pak_chip_textures = Core::ALL.map(|core| gpu.create_face(&pak_chip_face(Some(core))));
        let pak_chip_blank = gpu.create_face(&pak_chip_face(None));
        let home_chip_blanks = [Platform::Nes, Platform::Snes, Platform::Md, Platform::NeoGeo, Platform::Ngp, Platform::Ws]
            .map(|p| gpu.create_face(&slot_ui::home_chip_face(p, None)));
        let shadow = chip_shadow_face();
        let chip_shadow = gpu.create_face(&shadow);
        // The actual Slot legend is a set of three compact keycaps, not
        // oversized menu labels. These are the original Slot UI generators.
        let core_legend_faces = [
            hint_face(crate::controls::menu_keycap("B", swap), "Cancel"),
            arrows_hint_face("Swap"),
            hint_face(crate::controls::menu_keycap("A", swap), "Choose"),
        ].map(|face| {
            let texture = gpu.create_face(&face);
            (texture, face.w)
        });

        let core_legend_extra = picker_extra_hints(true).map(|face| {
            let texture = gpu.create_face(&face);
            (texture, face.w)
        });

        // Use the original Slot toast faces and HUD, not Android text banners.
        let mut hud = Hud::new();
        let toasts = Toast::all().into_iter().map(|toast| {
            let face = toast_face(toast);
            gpu.create_face(&face)
        }).collect();
        hud.set_toasts(toasts);
        // The upstream glyph subset is already packaged. Enable its exact
        // fast-forward badge and rewind progress icon in the Android HUD.
        let icons = Icon::ALL.into_iter().map(|icon| {
            let face = icon_face(icon, slot_ui::HUD_ICON_PX, HUD_INK);
            gpu.create_face(&face)
        }).collect();
        hud.set_icons(icons);
        // Exact upstream slot. Link badge glyphs, colour and 24px halo.
        // The HUD already places these in the top-right of the game image,
        // but Android previously never populated its link texture atlas.
        let link_faces = LinkBadge::FACES.into_iter().map(|badge| {
            let glyph = badge.badge().expect("only visible LinkBadge variants");
            let colour = badge.colour().expect("visible LinkBadge has a colour");
            let face = badge_face(glyph, slot_ui::HUD_ICON_PX, colour);
            gpu.create_face(&face)
        }).collect();
        hud.set_link_faces(link_faces);
        let bolt = icon_face(Icon::Charging, BOLT_PX, slot_ui::footer_ink(false));
        let bolt_texture = gpu.create_face(&bolt);
        let bolt = icon_face(Icon::Charging, BOLT_PX, slot_ui::footer_ink(true));
        let bolt_light_texture = gpu.create_face(&bolt);

        // On a GBA-only library do not begin on an empty GB or GBC shelf.
        let saved_focus=visuals_root.as_deref().and_then(crate::selection::load);
        let active=saved_focus.as_ref().and_then(|focus|restore_saved_focus(&mut shelves,focus))
            .unwrap_or_else(||shelves.iter().position(|s|!s.carts.is_empty()).unwrap_or(0));
        let now = Instant::now();
        let has_multiple_systems = shelves.iter().filter(|s| !s.carts.is_empty()).count() > 1;
        Ok(Self {
            gpu,
            size,
            had_library: library.is_some_and(|entries| !entries.is_empty()),
            shelves,
            hidden_carts,
            active,
            inserted: false,
            progress: 0.0,
            refusal: None,
            insert_started: None,
            screen_power: 0.0,
            exiting_screen: false,
            eject_hold_remaining: 0.0,
            select_down_at: None,
            select_home_consumed: false,
            select_chorded: false,
            select_forwarded: false,
            select_tap_frames: 0,
            chord_releases: 0,
            disc_time_held: 0,
            born: now,
            last: now,
            library_version,
            texture_cache: VecDeque::new(),
            last_cart_navigation: now,
            cart_render: CartRender::start(visuals_root.as_deref())?,
            clear_material: None,
            game: None,
            pending_game: None,
            link_identity: None,
            link_role: LinkRow::Host,
            link_mode: LinkKind::Cable,
            link_mode_override: None,
            link_phase: LinkMenu::Pick(LinkRow::Host),
            link_entry: LinkEntry::GameMenu,
            link_worked_at: 0,
            link_starter: None,
            link_inet: Default::default(),
            link_inet_face: None,
            link_inet_face_text: String::new(),
            link_art: None,
            link_marks,
            ra_service: None,
            ra_signing_out: false,
            buttons: 0,
            controls,
            pad_devices: Vec::new(),
            pad_held: Default::default(),
            buttons2: 0,
            unseen2: 0,
            held_releases2: 0,
            cz_pressed2: [0; 2],
            controls_listen: None,
            controls_faces: Default::default(),
            controls_spare_faces: Vec::new(),
            controls_hint_faces: Default::default(),
            controls_view: Default::default(),
            cheat_sources: Vec::new(),
            cheat_source: 0,
            port2_remote_noticed: false,
            builtin_seen: false,
            controls_rev: 0,
            layouts_for: None,
            hk_mod_down: false,
            select_tap_held: Instant::now(),
            hk_chorded: false,
            hk_forwarded: false,
            hk_releases: Default::default(),
            hk_listen_mod: false,
            discard_eject: false,
            menu_reveal_at: None,
            states_from_menu: false,
            mode_double_press: false,
            footer: 0.0,
            screen_closing: false,
            screen_direct: false,
            screen_hotkey_held: false,
            frame_blend: Default::default(),
            dither_blend: Default::default(),
            tilt: Default::default(),
            tilt_on: false,
            unseen_presses: 0,
            held_releases: 0,
            ff_held: false,
            ff_latched: false,
            ff_last_release: None,
            rewind_held: false, pointer_paused: false, audio_paused: false,
            rewind_accum: 0.0,
            awaiting_game: false,
            requested_uri: None,
            prepared_rom: None,
            game_accum: 0.0,
            ra_clock: crate::ra_clock_lab::Clock::default(),
            ra_sync_steps: crate::ra_sync::VsyncSteps::default(),
            ra_resampler: crate::ra_sync::Resampler::default(),
            ra_resampled: Vec::with_capacity(4096),
            ff_stretch: None,
            ff_stretched: Vec::new(),
            ff_overrun: Default::default(),
            ra_adjust: 1.0,
            bfi_phase: 0,
            bfi_gain: 1.0,
            frame_delay: crate::ra_sync::FrameDelay::default(),
            frame_delay_used_ns: None,
            perf_last: now,
            perf_rendered: 0,
            perf_emulated: 0,
            perf_catchup: 0,
            perf_step0: 0,
            perf_step1: 0,
            perf_step_multi: 0,
            external_pending: false,
            overlay: ShelfOverlay::None,
            studio: None,
            cart_library: None,
            studio_pool: Vec::new(),
            settings,
            game_emulation: None,
            emulation_core_labels,
            video_mode: VideoMode::Actual,
            wallpaper_texture,
            wallpaper_personal,
            shelf_wallpaper_texs: Vec::new(),
            shelf_wallpaper_ready: Vec::new(),
            shelf_wallpaper_rx: None,
            wallpaper_name_face,
            band_hex_face,
            hex_entry: None,
            wallpaper_shelf: 0,
            shelf_name_faces,
            slot_faces,
            slot_dark_faces,
            home_slot_faces,
            home_slot_themes,
            footer_inked_dark: footer_inked_dark_at_start,
            home_closers,
            slot_light_faces,
            gb_bezel_tex,
            gbc_bezel_tex,
            fitted_bezel: None,
            picture_top: false,
            picture_inset: None,
            custom_wallpaper_present,
            user_wallpaper_stamp,
            screenshot_requested: false,
            setting_values,
            default_cores: Platform::ALL.map(Core::default_for),
            system_video_modes: Platform::ALL.map(|platform| video_mode::default_mode(platform, panel_size())),
            palette_values,
            setting_carets,
            settings_hints,
            screen_size_hint,
            koko_row_hints,
            koko_panel_hint,
            lcd_value_faces,
            lcd_row_hints,
            lcd_page_hints,
            lcd_preview: false,
            lcd_dirty_since: None,
            koko_list: Vec::new(),
            koko_list_root: None,
            koko_warned: false,
            koko_faces: Vec::new(),
            koko_faces_for: None,
            koko_page_rows: Vec::new(),
            koko_page_preset: Vec::new(),
            koko_value_faces,
            about_texture,
            update_status: 0,
            update_auto: true,
            update_installed_face: None,
            update_version_face: None,
            menu_seen: 0,
            menu_opened: now,
            menu_cursor_y: 0.0,
            menu_textures,
            menu_hints,
            first_run_hint,
            onboarding_note,
            all_hidden_title,
            all_hidden_hint,
            shelf_no_games_hint,
            shelf_status: 0,
            scan_progress: (0, 0),
            scan_count: None,
            scan_count_text: String::new(),
            shelf_status_faces,
            shelf_status_start,
            game_menu_hints,
            link_role_faces,
            link_step_faces,
            link_fail_faces,
            link_connected_face,
            link_hints,
            link_switch_hints,
            link_swap_icon,
            net_switch_faces,
            net_switch_t: 0.0,
            link_connected_hints,
            link_failed_hints,
            link_inet_hints,
            board_texture: None,
            picker: None,
            socket_textures,
            chip_textures,
            chip_blank,
            pak_chip_textures,
            pak_chip_blank,
            home_chip_blanks,
            chip_shadow,
            core_legend_faces,
            core_legend_extra,
            stale_faces: HashSet::new(),
            a_down_at: None,
            home_launch_held: false,
            fresh_launch: false,
            mode_down_at: None,
            select_physical: false,
            combo_releases: 0,
            eject_sound_armed: false,
            mode_last_tap: None,
            polaroids: None,
            photo_textures: Vec::new(), polaroid_legend: Vec::new(),
            polaroid_title_texture: None,
            hud,
            clock_text: String::new(),
            last_system_status_rev: 0,
            clock_texture: None,
            clock_face: Printed::default(),
            battery_percent: None,
            battery_texture: None,
            battery_face: Printed::default(),
            battery: None,
            bolt_texture,
            bolt_light_texture,
            letter_texture: None,
            letter_face: Printed::default(),
            letter_shown_at: None,
            platform_faces,
            recents_platform_face,
            favorites_platform_face,
            apps_platform_face,
            focus_seen: None,
            focus_dirty_since: None,
            menu_held: None,
            menu_repeat_dispatch: false,
            platform_shown_at: has_multiple_systems.then_some(now),
            selected_title_name: String::new(),
            selected_title_face: Printed::default(),
            selected_title_texture: None,
        }.with_shelf_wallpapers(visuals_root.as_deref()))
    }

    fn with_shelf_wallpapers(mut self, root: Option<&Path>) -> Self {
        self.reload_shelf_wallpapers(root);
        self
    }

    /// Upstream Slot v1.13 decodes shelf wallpapers on a worker after boot so
    /// L1/R1 never waits on a PNG. The current shelf is decoded first.
    fn reload_shelf_wallpapers(&mut self, root: Option<&Path>) {
        let count = self.shelves.len();
        self.shelf_wallpaper_texs.resize(count, None);
        self.shelf_wallpaper_ready = vec![false; count];
        self.shelf_wallpaper_rx = None;
        let (crate::settings::WallpaperPick::Shelf, Some(root)) = (&self.settings.wallpaper, root)
            else { return };
        let mut order: Vec<usize> = (0..count).collect();
        order.sort_by_key(|i| *i != self.active);
        let files: Vec<(usize, PathBuf)> = order.into_iter()
            .filter_map(|i| crate::wallpaper::for_shelf(root, i)
                .map(|name| (i, root.join("Wallpapers").join(name))))
            .collect();
        if files.is_empty() { return; }
        let (tx, rx) = std::sync::mpsc::channel();
        let spawned = std::thread::Builder::new().name("slot-wallpaper".into()).spawn(move || {
            for (index, path) in files {
                if let Some(rgba) = slot_ui::wallpaper_face_native(&path) {
                    if tx.send((index, rgba)).is_err() { return; }
                }
            }
        });
        match spawned {
            Ok(_) => self.shelf_wallpaper_rx = Some(rx),
            Err(error) => eprintln!("slot-konkr: shelf wallpaper worker failed: {error}"),
        }
    }

    /// Upload at most one decoded shelf wallpaper per frame.
    fn poll_shelf_wallpapers(&mut self) {
        let Some(rx) = self.shelf_wallpaper_rx.as_ref() else { return };
        let Ok((index, rgba)) = rx.try_recv() else { return };
        let Some(slot) = self.shelf_wallpaper_texs.get_mut(index) else { return };
        *slot = Some(if let Some(tex) = *slot {
            self.gpu.update_texture(tex, slot_ui::NATIVE_W, slot_ui::NATIVE_H, &rgba);
            tex
        } else {
            self.gpu.create_texture(slot_ui::NATIVE_W, slot_ui::NATIVE_H, &rgba)
        });
        self.shelf_wallpaper_ready[index] = true;
    }

    /// Whether Delete Wallpaper has a file to remove: the current shelf's own
    /// wallpaper while Shelf is picked, user.png otherwise.
    fn removable_wallpaper(&self) -> bool {
        if self.settings.wallpaper == crate::settings::WallpaperPick::Shelf {
            Self::recents_root().is_some_and(|root|
                crate::wallpaper::for_shelf(&root, self.wallpaper_shelf).is_some())
        } else { self.custom_wallpaper_present }
    }

    fn set_wallpaper_target(&self) {
        let target = if self.settings.wallpaper == crate::settings::WallpaperPick::Shelf {
            crate::wallpaper::shelf_target(self.wallpaper_shelf)
        } else { None };
        *WALLPAPER_TARGET.lock().unwrap_or_else(|e| e.into_inner()) = target;
    }

    /// Black or white footer ink: the console bar's own (the GBA's with no
    /// cart yet), or the theme's over a custom-coloured bar.
    fn footer_dark_ink(&self) -> bool {
        let shelf = &self.shelves[self.active];
        match self.slot_faces {
            Some(_) => slot_ui::bitmaps::console_slot_takes_dark_ink(
                shelf.carts.get(shelf.index).filter(|c| !crate::apps::is_app(c))
                    .map_or(GBA_SLOT, slot_ui::bitmaps::console_slot_family),
                self.settings.appearance.bar_theme()),
            None => self.settings.appearance == crate::settings::Appearance::Light,
        }
    }

    fn recolour_footer_text(&mut self) {
        self.recolour_footer_text_to(self.footer_dark_ink());
    }

    fn recolour_footer_text_to(&mut self, dark: bool) {
        self.footer_inked_dark = dark;
        let ink = slot_ui::footer_ink(dark);
        if let Some(tex) = self.clock_texture {
            let face = slot_ui::word_ink(&self.clock_text, ink);
            self.gpu.update_face(tex, &face);
            self.clock_face = Printed::new(tex, face.w);
        }
        if let (Some(tex), Some(percent)) = (self.battery_texture, self.battery_percent) {
            let face = slot_ui::word_ink(&format!("{percent}%"), ink);
            self.gpu.update_face(tex, &face);
            self.battery_face = Printed::new(tex, face.w);
        }
    }

    fn refresh_system_status(&mut self) {
        let revision = SYSTEM_STATUS_REV.load(Ordering::Acquire);
        if self.last_system_status_rev == revision { return; }
        let status = SYSTEM_STATUS.lock().unwrap_or_else(|p| p.into_inner()).clone();
        self.last_system_status_rev = revision;
        let clock = self.settings.time_format.format_clock(&status.clock);
        if clock != self.clock_text {
            self.clock_text = clock;
            if !self.clock_text.is_empty() {
                let face = slot_ui::word_ink(&self.clock_text, slot_ui::footer_ink(self.footer_inked_dark));
                let tex = match self.clock_texture {
                    Some(tex) => { self.gpu.update_face(tex, &face); tex }
                    None => { let tex = self.gpu.create_face(&face);
                        self.clock_texture = Some(tex); tex }
                };
                self.clock_face = Printed::new(tex, face.w);
            }
        }
        self.battery = status.battery;
        let percent = self.battery.map(|b| b.percent);
        if percent != self.battery_percent {
            self.battery_percent = percent;
            // Just as with original Slot, the About label reflects the live
            // battery without rebuilding it on every animation frame.
            if let Some(tex) = self.about_texture {
                let sticker = sticker_face_konkr(&StickerFields {
                    battery: percent, serial: "0000130", dirty_digit: '0',
                });
                self.gpu.update_face(tex, &sticker);
            }
            if let Some(percent) = percent {
                let face = slot_ui::word_ink(&format!("{percent}%"), slot_ui::footer_ink(self.footer_inked_dark));
                let tex = match self.battery_texture {
                    Some(tex) => { self.gpu.update_face(tex, &face); tex }
                    None => { let tex = self.gpu.create_face(&face);
                        self.battery_texture = Some(tex); tex }
                };
                self.battery_face = Printed::new(tex, face.w);
            } else { self.battery_face = Printed::default(); }
        }
    }

    fn reset_time_controls(&mut self) {
        self.ff_held = false;
        self.ff_latched = false;
        self.ff_last_release = None;
        self.rewind_held = false;
        self.rewind_accum = 0.0;
        self.game_accum = 0.0;
        self.select_down_at = None;
        self.select_home_consumed = false;
        self.select_chorded = false;
        self.select_forwarded = false;
        self.select_tap_frames = 0;
        self.chord_releases = 0;
        self.disc_time_held = 0;
        self.hud.set_ff(FfState::Off);
        self.hud.release_rewind();
        AUDIO_SPEED_PERMILLE.store(1000, Ordering::Release);
        RUMBLE_STRENGTH.store(0, Ordering::Release);
    }


    /// The SAVE FAILED menu. Only its third row throws the unsaved game
    /// away; B, and any other way out, keeps it running.
    fn eject_failed_key(&mut self, row: usize, code: i32) {
        match code {
            19 | 20 => self.overlay = ShelfOverlay::EjectFailed {
                row: move_menu_row(row, code, EJECT_FAILED_ROWS.len()),
            },
            96 if row == 0 => self.handle(Input::Exit),
            96 if row == 2 => {
                self.discard_eject = true;
                self.handle(Input::Exit);
            }
            96 | 97 => self.overlay = ShelfOverlay::GameMenu { row: 0 },
            _ => {}
        }
    }

    /// A short press of the slot. button in game: the game menu, or the
    /// Polaroids when it follows another press within 360 ms.
    fn slot_button_tap(&mut self) {
        if self.game.as_ref().is_some_and(GameSession::requires_relaunch) {
            self.mode_last_tap = None;
            self.overlay = ShelfOverlay::GameMenu { row: 0 };
            notify(Notice::note("Press A to eject, then reinsert to play solo."));
        } else if self.game.is_some() {
            let is_double=self.mode_last_tap.take()
                .is_some_and(|t|t.elapsed().as_millis()<360);
            self.buttons=0;
            self.game_accum=0.0;
            AUDIO.lock().unwrap_or_else(|e|e.into_inner()).clear();
            self.reset_time_controls();
            RUMBLE_STRENGTH.store(0, Ordering::Release);
            if is_double {
                self.menu_reveal_at=None;
                self.states_from_menu=false;
                self.open_polaroids();
            } else {
                self.mode_last_tap=Some(Instant::now());
                // Opening: show the menu only once a second tap (Save
                // States) can no longer come. The game is paused already.
                if matches!(self.overlay, ShelfOverlay::None) {
                    self.menu_reveal_at=Some(Instant::now()+Duration::from_millis(MENU_REVEAL_MS));
                }
                self.overlay=match self.overlay {
                    ShelfOverlay::GameMenu { .. }
                    | ShelfOverlay::PauseSettings { .. }
                    | ShelfOverlay::PauseScreenSettings { .. }
                    | ShelfOverlay::PauseGameplaySettings { .. }
                    | ShelfOverlay::PauseEmulationSettings { .. } | ShelfOverlay::PauseBfiSettings { .. }
                    | ShelfOverlay::LayoutPorts { game: true, .. }
                    | ShelfOverlay::LayoutPort { game: true, .. }
                    | ShelfOverlay::Cheats { .. }
                    | ShelfOverlay::LcdEffect { .. }
                    | ShelfOverlay::KokoPage { .. }
                    | ShelfOverlay::States => ShelfOverlay::None,
                    _=>ShelfOverlay::GameMenu {row:0},
                };
            }
        }
    }

    /// SELECT held past SELECT_LIVE_AFTER with no hotkey: the game's, live
    /// (both the original gestures and changed hotkeys with SELECT as the
    /// Hotkey Button). Checked every drawn frame, before the core steps.
    fn select_goes_live(&mut self) {
        if self.select_tap_held.elapsed() < SELECT_LIVE_AFTER { return; }
        if self.select_down_at.is_some() && !self.select_chorded && !self.select_forwarded {
            self.select_forwarded = true;
            self.buttons |= ButtonMask::SELECT;
        }
        if self.hk_mod_down && self.controls.hotkeys.hotkey_button() == 109
            && !self.hk_chorded && !self.hk_forwarded
        {
            self.hk_forwarded = true;
            self.buttons |= ButtonMask::SELECT;
        }
    }

    /// The slot. button on any handheld, in game: SELECT+X is a short press
    /// (game menu, twice for the Polaroids) and SELECT+START ejects at once
    /// (save and eject). Both keys' releases are consumed too.
    fn select_slot_combo(&mut self, code: i32, pressed: bool) -> bool {
        let bit = match code { 99 => 1u8, 108 => 2, _ => return false };
        if !pressed {
            if self.combo_releases & bit == 0 { return false; }
            self.combo_releases &= !bit;
            return true;
        }
        if !self.select_physical || self.game.is_none()
            || !matches!(self.overlay, ShelfOverlay::None | ShelfOverlay::GameMenu { .. }) {
            return false;
        }
        // A+B+START+SELECT is the Game Boy soft reset: leave it to the game.
        if code == 108 && self.buttons & (ButtonMask::A | ButtonMask::B) != 0 {
            return false;
        }
        self.combo_releases |= bit;
        // SELECT belongs to the gesture, never to the game.
        self.select_chorded = true;
        self.select_forwarded = false;
        self.select_tap_frames = 0;
        self.buttons &= !ButtonMask::SELECT;
        if code == 99 {
            self.slot_button_tap();
        } else {
            self.mode_last_tap = None;
            self.mode_down_at = None;
            crate::game::log_launch_timing("Exit requested by SELECT+START");
            self.handle(Input::Exit);
        }
        true
    }

    // Upstream slot-input gestures: SELECT chords have priority over game input.
    // Distinct release bits avoid leaking A/B/shoulder releases into libretro.
    /// PlayStation, slot.'s own shortcuts: SELECT + L2 rewinds and SELECT +
    /// R2 fast-forwards while held. L2 / R2 alone are the game's (false).
    fn disc_time_key(&mut self, code: i32, pressed: bool) -> bool {
        if !matches!(code, 104 | 105) { return false; }
        let bit = select_chord_bit(code);
        let linked = self.game.as_ref().is_some_and(GameSession::linked);
        if !pressed {
            if self.disc_time_held & bit == 0 { return false; }
            self.disc_time_held &= !bit;
            if !linked {
                if code == 104 { self.rewind_key(false) } else { self.fast_forward_key(false) }
            }
            return true;
        }
        if self.select_down_at.is_none() { return false; }
        self.select_chorded = true;
        self.select_tap_frames = 0;
        self.select_forwarded = false;
        self.buttons &= !ButtonMask::SELECT;
        self.disc_time_held |= bit;
        if !linked {
            if code == 104 { self.rewind_key(true) } else { self.fast_forward_key(true) }
        }
        true
    }

    fn handle_select_chord(&mut self, code: i32, pressed: bool) -> bool {
        let bit = select_chord_bit(code);
        if !pressed && bit != 0 && self.chord_releases & bit != 0 {
            self.chord_releases &= !bit;
            return true;
        }
        if !pressed || bit == 0 || self.select_down_at.is_none() { return false; }
        self.chord_releases |= bit;
        self.select_chorded = true;
        self.select_tap_frames = 0;
        self.select_forwarded = false;
        self.buttons &= !ButtonMask::SELECT;
        // SELECT + Y: the Screen page (Color Correction is on it).
        if code == 100 { self.open_screen_shortcut(); } else { self.shortcut(code); }
        true
    }

    /// Hotkey + Y: the in-game Screen page straight from the game, the slot
    /// rising with it; Back or slot. sends it down and the game resumes
    /// (Siham 2026-11-06).
    fn open_screen_shortcut(&mut self) {
        let Some(game) = self.game.as_ref() else { return };
        if game.requires_relaunch() || !matches!(self.overlay, ShelfOverlay::None) { return; }
        self.buttons = 0;
        self.game_accum = 0.0;
        AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        self.reset_time_controls();
        RUMBLE_STRENGTH.store(0, Ordering::Release);
        self.menu_reveal_at = None;
        self.mode_last_tap = None;
        self.footer = 0.0;
        self.screen_closing = false;
        self.screen_direct = true;
        // Its Hotkey Button is still down: Y again closes the page.
        self.screen_hotkey_held = true;
        self.overlay = ShelfOverlay::PauseScreenSettings { row: 0 };
    }

    /// The SELECT + button shortcuts, also played by L1/R1 when a system's
    /// Controls give them a shortcut (Load / Save, Shader, Palette).
    fn shortcut(&mut self, code: i32) {
        let time = self.born.elapsed().as_millis() as u64;
        match code {
            96 | 97 => {
                let platform = self.current_cart_platform();
                let key = if platform == Platform::Gba { 0 } else {
                    crate::settings::Settings::home_shader_key(platform).unwrap_or(1)
                };
                if self.game.is_some() {
                    self.change_game_screen_or_gameplay(key,code == 96);
                } else { self.change_setting(key,code == 96); }
                let shader = self.game_shader();
                self.apply_game_look();
                let toast: Option<Toast> = Some(match shader {
                    crate::settings::Shader::Off => Toast::ShaderOff,
                    crate::settings::Shader::Lcd3x => Toast::ShaderLcd3x,
                    crate::settings::Shader::Grid => Toast::ShaderGrid,
                    crate::settings::Shader::Dot => Toast::ShaderDot,
                    crate::settings::Shader::Simpletex => Toast::ShaderSimpletex,
                     crate::settings::Shader::LcdGridV2 => Toast::ShaderLcdGridV2,
                     crate::settings::Shader::LcdGridV2Gba => Toast::ShaderLcdGridV2Gba,
                     crate::settings::Shader::ZfastLcd => Toast::ShaderZfastLcd,
                     crate::settings::Shader::Lcd1x => Toast::ShaderLcd1x,
                     crate::settings::Shader::SimpletexGba => Toast::ShaderSimpletexGba,
                     crate::settings::Shader::Agb001 => Toast::ShaderAgb001,
                     crate::settings::Shader::Ags001 => Toast::ShaderAgs001,
                     crate::settings::Shader::SharpBilinear => Toast::ShaderSharpBilinear,
                     crate::settings::Shader::ZfastCrt => Toast::ShaderZfastCrt,
                     crate::settings::Shader::CrtGdvTrinitron => Toast::ShaderCrtGdv,
                     crate::settings::Shader::CrtGeomDeluxe => Toast::ShaderCrtGeomDeluxe,
                     crate::settings::Shader::CrtPi => Toast::ShaderCrtPi,
                     crate::settings::Shader::Fakelottes => Toast::ShaderFakelottes,
                     crate::settings::Shader::CrtAperture => Toast::ShaderCrtAperture,
                     crate::settings::Shader::DotMatrix => Toast::ShaderDotMatrix,
                     crate::settings::Shader::CrtEasymode => Toast::ShaderCrtEasymode,
                     crate::settings::Shader::CrtHyllian => Toast::ShaderCrtHyllian,
                     crate::settings::Shader::Sabr => Toast::ShaderSabr,
                     crate::settings::Shader::SuperEagle => Toast::ShaderSuperEagle,
                     crate::settings::Shader::XbrLv2 => Toast::ShaderXbrLv2,
                     crate::settings::Shader::ShimmerlessCrt => Toast::ShaderShimmerlessCrt,
                     crate::settings::Shader::Crt1tap => Toast::ShaderCrt1tap,
                     crate::settings::Shader::Crt2tap => Toast::ShaderCrt2tap,
                     crate::settings::Shader::DotMatrixColor => Toast::ShaderDotMatrixColor,
                     // No toast: the preset name goes out as a message.
                     crate::settings::Shader::Custom => {
                         let title = self.koko_title(platform);
                         notify(Notice::flash(format!("Custom: {}", cut(&title, notify::LINE - 8))).topic("shader"));
                         return;
                     }
                });
                if let Some(toast) = toast { self.hud.toast(toast, time); }
            }
            100 => {
                let platform=self.current_cart_platform();
                // Game Boy colours are the palette's: nothing to correct.
                if platform==Platform::Gb {return;}
                if self.game_settings().shader_for(platform).includes_gba_color() {
                    notify(text::color_in_shader());
                    return;
                }
                if self.game.is_some() {
                    self.change_game_screen_or_gameplay(2,true);
                } else {
                    // Global shortcut should toggle the selected platform,
                    // not the old GBA-only compatibility setting.
                    let key=match platform {
                        Platform::Gba=>22, Platform::Gbc=>23, Platform::Gb=>24,
                        _=>return,
                    };
                    self.change_setting(key,true);
                }
                self.hud.toast(if self.game_settings().colour_for(platform) {
                    Toast::ColourOn
                } else { Toast::ColourOff }, time);
            }
            102 => {
                if let Some(game) = self.game.as_mut() {
                    match game.load_latest() {
                        Ok(()) => self.hud.toast(Toast::StateLoaded, time),
                        Err(err) => set_error_message(text::load_state(), &err),
                    }
                }
            }
            103 => {
                if let Some(game) = self.game.as_mut() {
                    match game.save_manual() {
                        Ok(stamp) => {
                            self.hud.toast(Toast::StateSaved, time);
                            if let Some(uri) = self.requested_uri.as_deref() {
                                let core = game.core_kind().as_str();
                                let event = serde_json::json!({
                                    "uri": uri, "core": core, "manual_stamp": stamp
                                }).to_string();
                                SAVE_SYNC.lock().unwrap_or_else(|e| e.into_inner())
                                    .push_back(event);
                            }
                        }
                        Err(err) => set_error_message(text::state_not_copied(), &err),
                    }
                }
            }
            // SELECT + Up / Down: one screen size up / down on every system.
            19 | 20 => self.step_screen_size(code == 19),
            // SELECT + Left / Right: Run-Ahead OFF, 1 FRAME, 2 FRAMES.
            21 | 22 => {
                let frames = |s: &Self| s.game_emulation
                    .map_or(s.settings.run_ahead_frames, |p| p.run_ahead_frames);
                let before = frames(self);
                self.change_game_emulation(12, code == 22);
                let after = frames(self);
                if after != before {
                    self.hud.toast(match after {
                        1 => Toast::RunAhead1, 2 => Toast::RunAhead2, _ => Toast::RunAheadOff,
                    }, time);
                }
            }
            // Boktai's sun, like L3 / R3, for handhelds without stick clicks.
            104 | 105 if self.game.as_ref().is_some_and(GameSession::solar) => {
                self.nudge_sun(code == 105);
            }
            // A tilt or gyro game's sensitivity, on the same keys.
            104 | 105 if self.game.as_ref().is_some_and(GameSession::motion) => {
                self.nudge_motion(code == 105);
            }
            // Also valid for GB-compatible .gbc ROMs (CGB flag bit 7 unset).
            104 | 105 if self.game_settings().gb_palettes
                && self.game.as_ref().is_some_and(|g| g.can_change_gb_palette()) => {
                    let index = if code == 105 {
                        (self.settings.gb_palette + 1) % slot_store::GbPalette::COUNT as u8
                    } else {
                        let count = slot_store::GbPalette::COUNT as u8;
                        (self.settings.gb_palette + count - 1) % count
                    };
                    self.settings.gb_palette = index;
                    if let Some(game) = self.game.as_mut() {
                        game.set_gb_palette(self.settings.palette_name());
                    }
                    let palette = slot_store::GbPalette::all().nth(index as usize)
                        .unwrap_or(slot_store::GbPalette::DEFAULT);
                    self.hud.toast(Toast::Palette(palette), time);
                    self.persist_settings();
                }
            _ => {}
        }
    }

    /// SELECT + slot. (or its hotkey): the Multiplayer screen over the game.
    fn open_multiplayer_shortcut(&mut self) {
        // The SELECT+HOME gesture belongs to Slot, not to
        // libretro or Android's normal HOME handler.
        self.select_down_at = None;
        self.select_chorded = true;
        self.select_forwarded = false;
        self.select_tap_frames = 0;
        self.buttons = 0;
        self.mode_down_at = None;
        self.mode_last_tap = None;
        self.game_accum = 0.0;
        if self.game.as_ref().is_some_and(GameSession::linked) {
            self.link_entry = LinkEntry::Shortcut;
            // Upstream SELECT+MENU reopens the animated
            // linked adapter and A=End Link / B=Back.
            self.link_phase = LinkMenu::Linked {
                role: self.link_role,
                worked: self.link_worked_at,
                since: self.link_millis(),
                opened: true,
            };
            self.overlay = ShelfOverlay::Multiplayer;
        } else {
            self.enter_multiplayer_menu();
            if matches!(self.overlay, ShelfOverlay::Multiplayer) {
                self.link_entry = LinkEntry::Shortcut;
            }
        }
    }

    /// Rewind's key (L2 by default) held or released.
    fn rewind_key(&mut self, pressed: bool) {
        // Only a press waits on the Rewind option: a release always lands.
        if pressed && !self.live_game_options().rewind { return; }
        if pressed {
            self.rewind_held = true;
            self.rewind_accum = 0.0;
            self.ff_held = false;
            self.ff_latched = false;
            self.ff_last_release = None;
            self.hud.set_ff(FfState::Off);
            AUDIO_SPEED_PERMILLE.store(1000, Ordering::Release);
            AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        } else {
            self.rewind_held = false;
            self.rewind_accum = 0.0;
            self.game_accum = 0.0;
            self.hud.release_rewind();
            AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        }
    }

    /// Fast Forward's key (R2 by default): held, or double-tapped to lock.
    fn fast_forward_key(&mut self, pressed: bool) {
        // Fast Forward Off (original Slot 1.8.1): R2 does nothing.
        if pressed && self.live_game_options().ff_speed == 0 { return; }
        if pressed {
            if self.ff_latched {
                self.ff_latched = false;
                self.ff_held = false;
                self.ff_last_release = None;
            } else {
                let double = self.ff_last_release.take().is_some_and(
                    |at| at.elapsed().as_millis() <= FF_DOUBLE_TAP_MS);
                self.ff_latched = double;
                self.ff_held = true;
            }
            self.rewind_held = false;
            self.hud.release_rewind();
            AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        } else if self.ff_held {
            self.ff_held = false;
            self.ff_last_release = Some(Instant::now());
        }
        AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        AUDIO_SPEED_PERMILLE.store(
            if self.ff_latched || self.ff_held {
                i32::from(self.live_game_options().ff_speed) * 1000
            } else { 1000 },
            Ordering::Release);
        self.hud.set_ff(match (self.ff_latched, self.ff_held) {
            (true, _) => FfState::Latched,
            (false, true) => FfState::Held,
            (false, false) => FfState::Off,
        });
    }

    fn link_millis(&self) -> u64 {
        self.born.elapsed().as_millis() as u64
    }

    fn cancel_link_discovery(&mut self) {
        if let Some(starter) = self.link_starter.take() { starter.cancel(); }
        LINK_NEEDS_MULTICAST.store(false, Ordering::Release);
        self.link_inet.end_attempt();
    }

    /// Keys of the Internet tab. True when the key was used here.
    fn internet_link_key(&mut self, code: i32) -> bool {
        use crate::link_internet as inet;
        if let Some(entry) = self.link_inet.entry.as_mut() {
            if !matches!(self.link_phase, LinkMenu::Pick(_)) {
                self.link_inet.entry = None;
                return false;
            }
            match code {
                inet::KEY_UP => entry.up(),
                inet::KEY_DOWN => entry.down(),
                inet::KEY_LEFT => entry.left(),
                inet::KEY_RIGHT => entry.right(),
                inet::KEY_0..=inet::KEY_9 => entry.type_digit((code - inet::KEY_0) as u8),
                96 => {
                    let typed = entry.code();
                    self.link_inet.entry = None;
                    self.link_inet.last_code = Some(typed.clone());
                    self.start_internet_link(Some(typed));
                }
                97 | 108 => self.link_inet.entry = None,
                _ => {}
            }
            self.refresh_internet_heading();
            return true;
        }
        match self.link_phase {
            LinkMenu::Pick(role) => match code {
                inet::KEY_L1 => { self.link_inet.internet = false; true }
                inet::KEY_R1 => { self.link_inet.internet = true; true }
                96 if self.link_inet.internet => {
                    if role == LinkRow::Host {
                        self.start_internet_link(None);
                    } else {
                        self.link_inet.entry = Some(inet::CodeEntry::new(
                            self.link_inet.last_code.as_deref()));
                        self.refresh_internet_heading();
                    }
                    true
                }
                _ => false,
            },
            LinkMenu::Working { .. } if code == inet::KEY_Y
                && self.link_inet.can_share(self.link_phase) => {
                self.share_room_code();
                true
            }
            _ => false,
        }
    }

    /// Internet Multiplayer: both consoles dial the relay. Host gets a room
    /// code to share; Join brings the code it was sent.
    fn start_internet_link(&mut self, code: Option<String>) {
        if !matches!(self.overlay, ShelfOverlay::Multiplayer) { return; }
        if matches!(self.link_phase, LinkMenu::Working {..} | LinkMenu::Linked {..}) { return; }
        if self.game.as_ref().is_some_and(|g| g.core_kind() == Core::Gambatte) {
            notify(Notice::problem("WAN link isn't ready yet. L1 for LAN."));
            return;
        }
        let storage = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .clone().map(|(storage, _)| storage);
        let Some(relay) = crate::link_internet::relay_address(storage.as_deref()) else {
            notify(Notice::problem("WAN Multiplayer isn't set up in this build."));
            return;
        };
        if let Err(error) = self.ensure_gpsp_link_serial() {
            self.link_worked_at = self.link_millis();
            self.fail_multiplayer(&error, LinkFail::Radio);
            return;
        }
        let config = match self.link_config() {
            Ok(config) => config,
            Err(error) => {
                self.link_worked_at = self.link_millis();
                self.fail_multiplayer(&error, LinkFail::Radio);
                return;
            }
        };
        self.cancel_link_discovery();
        let now = self.link_millis();
        self.link_worked_at = now;
        self.link_phase = LinkMenu::Working {
            role: self.link_role, step: LinkStep::Waiting, since: now,
        };
        let role = if self.link_role == LinkRow::Host { LinkRole::Host } else { LinkRole::Join };
        let network = crate::multiplayer::Network::Internet { relay, code: code.clone() };
        match LinkStarter::spawn_on(role, network, config) {
            Ok(starter) => {
                self.link_starter = Some(starter);
                self.link_inet.session = true;
                self.link_inet.joining = code;
                // Ready before the next draw: never a frame of Local text.
                self.refresh_internet_heading();
            }
            Err(error) => self.fail_multiplayer(&error.to_string(), LinkFail::Radio),
        }
    }

    /// Y on a waiting Internet host: Android's share sheet (WhatsApp, SMS...).
    fn share_room_code(&mut self) {
        let Some(code) = self.link_inet.room.clone() else { return };
        let game = self.game.as_ref().map(|g| {
            let stem = g.rom_stem();
            stem.split(" (").next().unwrap_or(stem).trim().to_owned()
        }).unwrap_or_default();
        *LINK_SHARE_TEXT.lock().unwrap_or_else(|e| e.into_inner()) =
            Some(crate::link_internet::share_text(&code, &game));
        UI_ACTION.lock().unwrap_or_else(|e| e.into_inner()).push_back(23);
    }

    /// The Internet heading face follows the text it should show; it is
    /// rendered here, on the GL thread, only when that text changes.
    fn refresh_internet_heading(&mut self) {
        let Some(text) = self.link_inet.heading(self.link_phase, self.link_millis()) else { return };
        if text == self.link_inet_face_text && self.link_inet_face.is_some() { return; }
        let face = menu_face(&text);
        let tex = match self.link_inet_face {
            Some((tex, _, _)) => { self.gpu.update_face(tex, &face); tex }
            None => self.gpu.create_face(&face),
        };
        self.link_inet_face = Some((tex, face.w, face.h));
        self.link_inet_face_text = text;
    }

    fn enter_multiplayer_menu(&mut self) {
        if self.game.is_none() { return; }
        if self.game.as_ref().is_some_and(GameSession::requires_relaunch) {
            notify(Notice::problem("Eject and reinsert the cartridge to link again."));
            return;
        }
        if self.link_identity.is_none() {
            notify(Notice::problem("Multiplayer needs a valid cartridge."));
            return;
        }
        let game = self.game.as_ref().expect("checked above");
        let identity = self.link_identity.as_ref().expect("checked above");
        if game.core_kind() == Core::Bsnes {
            notify(Notice::problem("Multiplayer needs the Snes9x core."));
            return;
        }
        if game.core_kind() != Core::Gpsp {
            // Slot original lockstep uses Cable only. mGBA is reopened in
            // dual-GBA (or dual-Game Boy) mode after the network connection
            // succeeds; Gambatte plugs its own Game Link cable in place.
            self.link_mode = LinkKind::Cable;
        } else {
            if !game.wireless_capable() {
                notify(Notice::problem("No Multiplayer with gpSP. Try mGBA."));
                return;
            }
            if !link_kind::link_carried(&identity.code, &identity.title) {
                crate::game::log_launch_timing(&format!(
                    "Multiplayer unsupported protocol: game_code={}, title={}, clean_header={}",
                    identity.code, identity.title, identity.clean_header
                ));
                notify(Notice::problem("gpSP can't link this game yet. Try mGBA."));
                return;
            }
            self.link_mode = self.link_mode_override.unwrap_or_else(||
                link_kind::preferred_mode(&identity.code, &identity.title,
                    identity.clean_header));
            if !link_kind::gpsp_runtime_mode_supported(&identity.code, self.link_mode) {
                notify(Notice::problem("gpSP can't link this game. Try mGBA on both."));
                return;
            }
        }
        self.cancel_link_discovery();
        self.link_role = LinkRow::Host;
        self.link_phase = LinkMenu::Pick(self.link_role);
        self.game_accum = 0.0;
        self.buttons = 0;
        self.overlay = ShelfOverlay::Multiplayer;
    }

    /// Upstream SELECT Mode is only offered if its two values produce
    /// genuinely different gpSP serial hardware configurations. mGBA is
    /// intentionally Cable-only with this Android dual-GBA Lab backend.
    fn link_mode_switchable(&self) -> bool {
        let Some(identity) = self.link_identity.as_ref() else { return false };
        let Some(game) = self.game.as_ref() else { return false };
        link_mode_can_switch(game.core_kind(), self.link_mode,
            &identity.code, &identity.title, identity.clean_header)
    }

    /// Original Slot/fork reload the gpSP core when SELECT changes the
    /// serial hardware. Never begin a connection with a cosmetic mode that
    /// differs from the live libretro serial implementation.
    fn ensure_gpsp_link_serial(&mut self) -> Result<(), String> {
        let game = self.game.as_ref().ok_or("No running GBA game")?;
        if game.core_kind() != Core::Gpsp { return Ok(()); }
        let identity = self.link_identity.as_ref().ok_or("No valid GBA ROM identity")?;
        let automatic = link_kind::link_kind(&identity.code, &identity.title,
            identity.clean_header);
        let wanted = link_kind::serial_option(self.link_mode, automatic,
            &identity.code, &identity.title);
        let previous = game.loaded_serial();
        if wanted == previous { return Ok(()); }

        let (storage, library) = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .clone().ok_or("Slot storage not mounted")?;
        let (rom, stem) = (game.rom_path().to_path_buf(), game.rom_stem().to_owned());
        let core_file = library.join("libgpsp_libretro.so");
        // An atomic private state+SRAM+RTC snapshot is required BEFORE the
        // existing core is dropped. The one-shot marker makes the reloaded
        // core prefer this state over a stale RetroArch auto-save.
        self.game.as_mut().ok_or("Game disappeared before serial switch")?
            .preserve_solo_for_link()?;
        drop(self.game.take());
        let resume = |serial| GameSession::open_gpsp_serial(
            &rom, &core_file, &storage, &stem, self.settings.colour_correction,
            self.ra_service.as_ref(), serial);
        let replacement = match resume(wanted) {
            Ok(game) => game,
            Err(error) => {
                // Reopen the last known working mode if the requested one
                // fails, retaining the pre-switch state and battery data.
                match resume(previous) {
                    Ok(original) => {
                        SAMPLE_RATE.store(original.sample_rate, Ordering::Release);
                        self.game = Some(original);
                        crate::game::log_launch_timing(&format!(
                            "Cannot activate gpSP {wanted}: {error}; previous mode restored"));
                        return Err("Couldn't switch the link mode. Your game is unchanged.".into());
                    }
                    Err(recovery) => {
                        SAMPLE_RATE.store(0, Ordering::Release);
                        PLAYING.store(false, Ordering::Release);
                        self.handle(Input::Exit);
                        crate::game::log_launch_timing(&format!(
                            "gpSP Link mode failed: {error}; recovery requires cartridge relaunch ({recovery})"));
                        return Err("Couldn't switch the link mode. Reinsert the cartridge; your saves are safe.".into());
                    }
                }
            }
        };
        SAMPLE_RATE.store(replacement.sample_rate, Ordering::Release);
        AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        RUMBLE_STRENGTH.store(0, Ordering::Release);
        self.game_accum = 0.0;
        self.buttons = 0;
        self.game = Some(replacement);
        crate::game::log_launch_timing(&format!(
            "gpSP serial reload: {previous} -> {wanted} (upstream Link hardware selection)"));
        Ok(())
    }

    fn request_multiplayer_network(&mut self) {
        if !matches!(self.overlay, ShelfOverlay::Multiplayer) { return; }
        if matches!(self.link_phase, LinkMenu::Working {..} | LinkMenu::Linked {..}) { return; }
        if let Err(error) = self.ensure_gpsp_link_serial() {
            if self.game.is_some() {
                self.link_worked_at = self.link_millis();
                self.fail_multiplayer(&error, LinkFail::Radio);
            } else {
                notify(Notice::problem(error));
            }
            return;
        }
        self.cancel_link_discovery();
        let now = self.link_millis();
        self.link_worked_at = now;
        self.link_phase = LinkMenu::Working {
            role: self.link_role, step: LinkStep::Radio, since: now,
        };
        LINK_NEEDS_MULTICAST.store(true, Ordering::Release);
        UI_ACTION.lock().unwrap_or_else(|e| e.into_inner()).push_back(16);
    }

    /// A Lab session must negotiate exact backend, mode, ROM revision,
    /// compiled core and BIOS before touching the current solo timeline.
    /// The worker hashes all files; the GL/render thread only passes paths.
    fn link_config(&self) -> Result<crate::multiplayer::LinkConfig, String> {
        let session = self.game.as_ref().ok_or("No running game")?;
        let identity = self.link_identity.as_ref().ok_or("No Link identity")?;
        let (storage, library) = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .clone().ok_or("Slot storage not mounted")?;
        let kind = session.core_kind();
        let backend = match kind {
            Core::Mgba => crate::multiplayer::Backend::MgbaSlotCable,
            Core::Gpsp => crate::multiplayer::Backend::GpspNetpacket,
            Core::Gambatte => crate::multiplayer::Backend::GambatteGameLink,
            other if other.netplay() => crate::multiplayer::Backend::HomeNetplay,
            other => return Err(format!("{} has no Multiplayer", other.text())),
        };
        Ok(crate::multiplayer::LinkConfig {
            game: identity.code.clone(),
            rom: session.rom_path().to_path_buf(),
            core_file: library.join(format!("lib{}_libretro.so", kind.as_str())),
            // A Game Boy link starts from the two consoles' exchanged states,
            // so the boot ROM never runs and cannot tell the two sides apart.
            bios_file: if self.current_cart_platform() == Platform::Gba {
                storage.join("BIOS/gba_bios.bin")
            } else { PathBuf::new() },
            backend,
            mode: self.link_mode,
            trusted_dir: storage.join("TrustedLinkDevices"),
        })
    }

    fn fail_multiplayer(&mut self, reason: &str, failure: LinkFail) {
        self.cancel_link_discovery();
        // No link has been established: never display a false connected icon.
        self.hud.set_link(LinkBadge::Off);
        self.link_phase = LinkMenu::Failed {
            role: self.link_role, fail: failure,
            worked: self.link_worked_at, since: self.link_millis(),
        };
        notify(Notice::problem(reason).topic("multiplayer"));
    }

    fn begin_link_session(&mut self, role: LinkRole,
                          wire: crate::link_net::TcpLink,
                          peer_rom: Option<PathBuf>,
                          peer_bios: crate::link_net::PeerBios) -> Result<(), String> {
        let game = self.game.as_ref().ok_or("No game active")?;
        if game.core_kind().netplay() {
            self.game.as_mut().ok_or("No game active")?
                .begin_home_netplay(role, Box::new(wire))?;
            self.reset_time_controls();
            return Ok(());
        }
        if game.core_kind() == Core::Gambatte {
            // Join dials the Host's Game Link server; the Host listens.
            let host = match role {
                LinkRole::Host => Ipv4Addr::UNSPECIFIED,
                LinkRole::Join => wire.peer_ipv4()
                    .ok_or("Couldn't read the other console's address")?,
            };
            self.game.as_mut().ok_or("No game active")?
                .begin_game_link(role, host, Box::new(wire))?;
            self.reset_time_controls();
            return Ok(());
        }
        if game.core_kind() == Core::Gpsp {
            if game.linked() || game.is_link_sandbox() {
                return Err("gpSP Link requires a fresh private session".into());
            }
            let (storage, library) = PATHS.lock().unwrap_or_else(|e| e.into_inner())
                .clone().ok_or("Slot storage is not mounted")?;
            let (rom, stem, serial) = (game.rom_path().to_path_buf(),
                game.rom_stem().to_owned(), game.loaded_serial());
            let core_file = library.join("libgpsp_libretro.so");
            // Close solo only AFTER its exact state/SRAM/RTC are durable.
            // A live gpSP core keeps the solo libretro GET_SAVE_DIRECTORY;
            // redirecting Slot's own save paths is insufficient isolation.
            let solo_snapshot = self.game.as_mut().ok_or("No game active")?
                .preserve_solo_for_link()?;
            drop(self.game.take());
            let mut private = match GameSession::open_gpsp_linked(
                &rom, &core_file, &storage, &stem,
                self.settings.colour_correction, role, &solo_snapshot, serial) {
                Ok(game) => game,
                Err(error) => {
                    let recovery = self.restore_gpsp_solo_after_link_failure(
                        &rom, &core_file, &storage, &stem, serial, &solo_snapshot);
                    return Err(link_boot_failure("Cannot initialize private gpSP Link",
                        &error, recovery));
                }
            };
            if let Err(error) = private.begin_multiplayer(role, self.link_mode, Box::new(wire)) {
                drop(private);
                let recovery = self.restore_gpsp_solo_after_link_failure(
                    &rom, &core_file, &storage, &stem, serial, &solo_snapshot);
                return Err(link_boot_failure("Cannot begin private gpSP Link",
                    &error, recovery));
            }
            SAMPLE_RATE.store(private.sample_rate, Ordering::Release);
            AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
            RUMBLE_STRENGTH.store(0, Ordering::Release);
            self.game_accum = 0.0;
            self.buttons = 0;
            self.game = Some(private);
            return Ok(());
        }
        if self.link_mode != LinkKind::Cable || game.linked() || game.is_link_sandbox() {
            return Err("mGBA Link requires a fresh Cable session".into());
        }
        let (storage, library) = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .clone().ok_or("Slot storage is not mounted".to_owned())?;
        let rom = game.rom_path().to_path_buf();
        let stem = game.rom_stem().to_owned();
        let core_file = library.join("libmgba_libretro.so");
        let platform = self.current_cart_platform();
        let (palette, colour) = self.solo_core_look(platform);
        // Save the current solo state/ram/RTC atomically BEFORE replacing
        // the core. Failure stops link without losing the solo instance.
        let solo_snapshot = self.game.as_mut()
            .ok_or("No game active".to_owned())?
            .preserve_solo_for_link()?;
        // The exact private solo snapshot is passed in-memory; the linked
        // engine loads it as both GBA halves before Host/Join state exchange.
        // The existing solo core remains alive until its checkpoint is durable.
        drop(self.game.take());
        let mut linked = match GameSession::open_mgba_linked(&rom, &core_file,
            &storage, platform, &stem, palette.as_deref(), colour, role,
            &solo_snapshot, peer_rom.as_deref(), &peer_bios) {
            Ok(session) => session,
            Err(error) => {
                let recovery = self.restore_solo_after_link_failure(
                    &rom, &core_file, &storage, &stem, &solo_snapshot);
                return Err(link_boot_failure("Cannot initialize mGBA Link",
                    &error, recovery));
            }
        };
        if let Err(error) = linked.begin_multiplayer(role, LinkKind::Cable, Box::new(wire)) {
            drop(linked);
            let recovery = self.restore_solo_after_link_failure(
                &rom, &core_file, &storage, &stem, &solo_snapshot);
            return Err(link_boot_failure("Cannot begin mGBA Link",
                &error, recovery));
        }
        SAMPLE_RATE.store(linked.sample_rate, Ordering::Release);
        AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        self.game_accum = 0.0;
        self.buttons = 0;
        self.game = Some(linked);
        Ok(())
    }

    /// An explicit unplug is a core transition, not a cartridge ejection.
    /// Capture the live LOCAL player's GBA, destroy its private Link core,
    /// verify a fresh non-Link emulator before modifying any solo save,
    /// and promote an immutable, conflict-checked battery/state generation.
    fn return_link_to_solo(&mut self) -> Result<(), String> {
        let linked = self.game.as_mut().ok_or("No Link game to unplug")?;
        let which = linked.core_kind();
        if which == Core::Gambatte || linked.home_netplay() {
            // Game Link never left the solo game: just pull the cable.
            // Home netplay: Host keeps playing, Join gets its own game back.
            linked.end_multiplayer();
            if linked.requires_relaunch() {
                // Join's own game could not be put back: the session stays
                // stopped and unsaved until the cartridge is reinserted.
                return Err("Join’s solo state could not be restored. Eject and reinsert the cartridge.".into());
            }
            self.game_accum = 0.0;
            self.buttons = 0;
            return Ok(());
        }
        let serial = linked.loaded_serial();
        let rom = linked.rom_path().to_path_buf();
        let stem = linked.rom_stem().to_owned();
        let rejoin = linked.prepare_solo_rejoin()?;
        let (storage, library) = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .clone().ok_or("Slot storage not configured")?;
        // libretro cores cannot safely have two independent active instances
        // in this single process. Store the complete private snapshot before
        // dropping the Link instance, never write to solo until verified.
        linked.end_multiplayer();
        drop(self.game.take());
        let dylib = library.join(format!("lib{}_libretro.so", which.as_str()));
        let platform = self.current_cart_platform();
        let (palette, colour) = self.solo_core_look(platform);
        let mut solo = match which {
            Core::Mgba => GameSession::open(&rom, &dylib, &storage,
                which, platform, false, &stem, palette.as_deref(),
                colour, self.ra_service.as_ref()),
            Core::Gpsp => GameSession::open_gpsp_solo_unresumed(
                &rom, &dylib, &storage, &stem,
                self.settings.colour_correction, self.ra_service.as_ref(), serial),
            other => Err(format!("{} never links", other.text())),
        }?;
        solo.restore_local_after_link(&rejoin)?;
        let backup = solo.commit_rejoined_solo(&rejoin)?;
        crate::game::log_launch_timing(&format!(
            "Link -> SOLO validated for {} in {}, immutable backup={}",
            which.text(), stem, backup.display()));
        SAMPLE_RATE.store(solo.sample_rate, Ordering::Release);
        AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        RUMBLE_STRENGTH.store(0, Ordering::Release);
        self.game_accum = 0.0;
        self.buttons = 0;
        self.reset_time_controls();
        self.game = Some(solo);
        // Kotlin may now export current SOLO SRAM and the newly regenerated
        // compatible RetroArch auto-state. It must not export private Link
        // session files, nor mix FireRed with LeafGreen.
        if let Some(uri) = self.requested_uri.as_deref() {
            let event = serde_json::json!({
                "uri": uri, "core": which.as_str(),
            }).to_string();
            SAVE_SYNC.lock().unwrap_or_else(|e| e.into_inner()).push_back(event);
        }
        Ok(())
    }

    /// Game Boy palette and core colour correction for an mGBA core opened
    /// around Link, as the cartridge was launched. GBA keeps its own rule.
    fn solo_core_look(&self, platform: Platform) -> (Option<String>, bool) {
        if platform == Platform::Gba {
            return (None, self.settings.colour_correction);
        }
        let settings = self.game_settings();
        (settings.gb_palettes.then(|| settings.palette_name().to_owned()),
         settings.shader_for(platform).core_colour(settings.colour_for(platform)))
    }

    fn restore_gpsp_solo_after_link_failure(&mut self, rom: &Path,
                                             core_file: &Path, storage: &Path,
                                             stem: &str, serial: &'static str,
                                             snapshot: &[u8]) -> Result<(), String> {
        // A successful core open is NOT evidence of a successful state
        // resume: libretro can reject the saved state and start at the title.
        // Re-apply the in-memory checkpoint and fail closed if it is rejected.
        let result = (|| {
            let mut game = GameSession::open_gpsp_serial(rom, core_file, storage, stem,
                self.settings.colour_correction, self.ra_service.as_ref(), serial)?;
            game.restore_checkpoint_after_link_failure(snapshot)?;
            SAMPLE_RATE.store(game.sample_rate, Ordering::Release);
            self.game = Some(game);
            Ok(())
        })();
        if result.is_err() {
            SAMPLE_RATE.store(0, Ordering::Release);
            PLAYING.store(false, Ordering::Release);
        }
        result
    }

    fn restore_solo_after_link_failure(&mut self, rom: &Path,
                                       core_file: &Path, storage: &Path,
                                       stem: &str, snapshot: &[u8]) -> Result<(), String> {
        let platform = self.current_cart_platform();
        let (palette, colour) = self.solo_core_look(platform);
        let result = (|| {
            let mut game = GameSession::open(rom, core_file, storage,
                Core::Mgba, platform, true, stem, palette.as_deref(),
                colour, self.ra_service.as_ref())?;
            game.restore_checkpoint_after_link_failure(snapshot)?;
            SAMPLE_RATE.store(game.sample_rate, Ordering::Release);
            self.game = Some(game);
            Ok(())
        })();
        if result.is_err() {
            SAMPLE_RATE.store(0, Ordering::Release);
            PLAYING.store(false, Ordering::Release);
        }
        result
    }

    fn poll_multiplayer(&mut self) {
        if !matches!(self.overlay, ShelfOverlay::Multiplayer) { return; }
        self.prepare_link_art();
        self.refresh_internet_heading();
        let internet = self.link_inet.session;
        let event = self.link_starter.as_mut().and_then(LinkStarter::poll);
        if let Some(event) = event {
            match event {
                LinkProgress::RoomCode(code) => {
                    // The heading shows the code; Y Share is in the legend.
                    self.link_inet.room = Some(code);
                    self.refresh_internet_heading();
                }
                LinkProgress::Looking => {
                    self.link_phase = LinkMenu::Working {
                        role: self.link_role, step: LinkStep::Waiting,
                        since: self.link_worked_at,
                    };
                }
                LinkProgress::PeerRomConsent(label) => {
                    *LINK_PEER_LABEL.lock().unwrap_or_else(|e| e.into_inner()) = Some(label);
                    // Kotlin displays a Slot-styled choice and returns the
                    // decision asynchronously; GL stays nonblocking.
                    UI_ACTION.lock().unwrap_or_else(|e| e.into_inner()).push_back(18);
                }
                LinkProgress::Ready(wire, peer_rom, peer_bios) => {
                    self.cancel_link_discovery();
                    crate::link_play::set_internet_profile(internet);
                    let role = if self.link_role == LinkRow::Host {
                        LinkRole::Host
                    } else { LinkRole::Join };
                    let joined = self.begin_link_session(role, wire, peer_rom, peer_bios);
                    match joined {
                        Ok(()) => {
                            // Host purple / Join grey, permanently shown in
                            // the exact upstream top-right in-game HUD.
                            self.hud.set_link(link_badge_for(self.link_role, false));
                            self.link_phase = LinkMenu::Linked {
                                role: self.link_role,
                                worked: self.link_worked_at,
                                since: self.link_millis(), opened: false,
                            };
                        }
                        Err(reason) => self.fail_multiplayer(&reason, LinkFail::PeerVanished),
                    }
                }
                LinkProgress::Failed(reason) => {
                    let fail = match reason {
                        crate::multiplayer::Failure::NoNetwork => LinkFail::Radio,
                        crate::multiplayer::Failure::NobodyCame => LinkFail::NobodyCame,
                        crate::multiplayer::Failure::IncompatiblePeer => LinkFail::PeerVanished,
                        crate::multiplayer::Failure::Cancelled => LinkFail::Cancelled,
                        crate::multiplayer::Failure::PeerVanished => LinkFail::PeerVanished,
                        crate::multiplayer::Failure::WrongCode => LinkFail::WrongCode,
                        crate::multiplayer::Failure::NoRelay => LinkFail::Radio,
                    };
                    let details = if reason == crate::multiplayer::Failure::IncompatiblePeer {
                        "The other console refused. Use the same game, core and slot. version."
                    } else if internet {
                        match reason {
                            crate::multiplayer::Failure::WrongCode => "No room has this code. Check it with your friend.",
                            crate::multiplayer::Failure::NoRelay => "Couldn't reach the slot. WAN server. Check your connection.",
                            crate::multiplayer::Failure::NobodyCame => "Nobody joined in time. Open a new room and share the code again.",
                            crate::multiplayer::Failure::Cancelled => "Connection cancelled.",
                            _ => "Connection lost with the other console.",
                        }
                    } else {
                        match reason {
                            crate::multiplayer::Failure::NobodyCame => "No host found. Make sure it's waiting on the same Wi-Fi.",
                            crate::multiplayer::Failure::NoNetwork => "Connect to Wi-Fi to play Multiplayer.",
                            crate::multiplayer::Failure::Cancelled => "Connection cancelled.",
                            _ => "Connection lost with the other console.",
                        }
                    };
                    self.fail_multiplayer(details, fail);
                }
            }
        }
        if link_menu_auto_closes(self.link_phase, self.link_millis()) {
            self.overlay = ShelfOverlay::None;
            self.game_accum = 0.0;
            self.buttons = 0;
        }
        if link_unplug_complete(self.link_phase, self.link_millis()) {
            // A successfully rebuilt solo cartridge resumes *in place*.
            // A failed conversion remains in the fail-closed Eject menu.
            // A cancelled search or a failure returns to the Host/Join
            // picker (same role, same Local/Internet tab) to try again;
            // only B on the picker leaves Multiplayer.
            let relaunch = self.game.as_ref().is_some_and(GameSession::requires_relaunch);
            let seated = matches!(self.link_phase, LinkMenu::Unplug { from: ReleaseFrom::Seated, .. });
            self.overlay = if relaunch { ShelfOverlay::GameMenu { row: 0 } }
                else if seated { ShelfOverlay::None }
                else {
                    self.link_phase = LinkMenu::Pick(self.link_role);
                    self.game_accum = 0.0;
                    self.buttons = 0;
                    ShelfOverlay::Multiplayer
                };
        }
    }

    fn show_unplug(&mut self, from: ReleaseFrom) {
        self.link_phase = LinkMenu::Unplug { role: self.link_role, since: self.link_millis(), from };
        self.overlay = ShelfOverlay::Multiplayer;
        self.game_accum = 0.0;
        self.buttons = 0;
    }

    fn dismiss_link(&mut self) {
        self.cancel_link_discovery();
        match self.link_phase {
            LinkMenu::Working { since, .. } => self.show_unplug(ReleaseFrom::Search { worked: since }),
            LinkMenu::Failed { worked, since, .. } => self.show_unplug(ReleaseFrom::Failure { worked, failed: since }),
            LinkMenu::Unplug { .. } => {}
            _ => self.overlay = self.link_entry.back(
                self.game.as_ref().is_some_and(GameSession::linked),
                self.game.as_ref().is_some_and(GameSession::requires_relaunch)),
        }
    }

    fn link_recovery_failed(&mut self, message: &str, reason: &str) {
        if let Some(game) = self.game.as_mut() {
            game.end_multiplayer();
            self.hud.set_link(link_badge_for(self.link_role, true));
            self.link_entry = LinkEntry::Stopped;
            self.link_phase = LinkMenu::Failed { role: self.link_role, fail: LinkFail::PeerVanished,
                worked: self.link_worked_at, since: self.link_millis() };
            self.overlay = ShelfOverlay::Multiplayer;
        } else { self.handle(Input::Exit); }
        set_error_message(Notice::problem(message), &reason);
    }

    fn peer_link_stopped(&mut self, fault: crate::link_play::LinkError) {
        use crate::link_play::LinkError::{Disconnected, PeerEnded};
        self.ff_held = false;
        self.ff_latched = false;
        self.rewind_held = false;
        self.hud.set_ff(FfState::Off);
        AUDIO_SPEED_PERMILLE.store(1000, Ordering::Release);
        if matches!(fault, PeerEnded | Disconnected) {
            match self.return_link_to_solo() {
                Ok(()) => {
                    self.hud.set_link(LinkBadge::Off);
                    self.show_unplug(ReleaseFrom::Seated);
                }
                Err(reason) => self.link_recovery_failed("Connection lost with the other console.", &reason),
            }
        } else {
            let now = self.link_millis();
            self.hud.toast(link_fault_toast(fault), now);
            self.link_recovery_failed("Multiplayer paused. Check the connection and try again.", &format!("{fault:?}"));
        }
    }

    fn handle(&mut self, input: Input) {
        match input {
            Input::LinkPeerRomConsent(choice) => {
                if let Some(starter) = self.link_starter.as_ref() {
                    let decision = match choice {
                        1 => crate::trusted_link::PeerPermission::AllowOnce,
                        2 => crate::trusted_link::PeerPermission::Remember,
                        _ => crate::trusted_link::PeerPermission::Reject,
                    };
                    starter.approve_peer_rom(decision);
                    if choice != 1 && choice != 2 {
                        self.cancel_link_discovery();
                        self.fail_multiplayer("Link cancelled. The cartridge wasn't shared.",
                            LinkFail::Cancelled);
                    }
                }
            }
            Input::LinkNetworkReady(address) => {
                if matches!(self.overlay, ShelfOverlay::Multiplayer) &&
                    matches!(self.link_phase, LinkMenu::Working {..}) {
                    let start = address.parse::<Ipv4Addr>()
                        .map_err(|_| "Couldn't read this console's Wi-Fi address.".to_string())
                        .and_then(|ip| {
                            let config = self.link_config()?;
                            let role = if self.link_role == LinkRow::Host {
                                LinkRole::Host
                            } else { LinkRole::Join };
                            LinkStarter::spawn(role, ip, config).map_err(|e| e.to_string())
                        });
                    match start {
                        Ok(starter) => self.link_starter = Some(starter),
                        Err(e) => self.fail_multiplayer(&e, LinkFail::Radio),
                    }
                } else {
                    LINK_NEEDS_MULTICAST.store(false, Ordering::Release);
                }
            }
            Input::LinkNetworkError(reason) => {
                if matches!(self.overlay, ShelfOverlay::Multiplayer) &&
                    matches!(self.link_phase, LinkMenu::Working {..}) {
                    self.fail_multiplayer(&reason, LinkFail::Radio);
                }
            }
            Input::RaAccountConfigured => {
                // A newly authenticated account may start a fresh worker.
                self.ra_signing_out = false;
                self.ensure_ra_service();
            }
            Input::RaPrefetchHash(hash, console) => {
                // In-flight Android SAF scans from the old account must not
                // relaunch native networking during a hot logout.
                if !self.ra_signing_out {
                    self.ensure_ra_service();
                    if let Some(service) = self.ra_service.as_ref() {
                        service.prefetch_rom_hash_for_console(&hash, console);
                    }
                }
            }
            Input::RaNetworkAvailable => {
                if let Some(service) = self.ra_service.as_ref() {
                    service.network_available();
                }
            }
            Input::ReloadVisuals => {
                // Triggered from Android SAF, applied on the GL thread only.
                let root = PATHS.lock().unwrap_or_else(|e| e.into_inner())
                    .as_ref().map(|(root, _)| root.clone());
                if let Some(root) = root {
                    slot_ui::set_theme(slot_store::Theme::read(&root));
                    let custom_colours=root.join("Config/theme.txt").is_file();
                    self.slot_faces=if custom_colours { None }
                        else if self.settings.appearance == crate::settings::Appearance::Light {
                            Some(self.slot_light_faces)
                        } else { Some(self.slot_dark_faces) };
                    self.custom_wallpaper_present = root.join("Wallpapers/user.png").is_file();
                    // A freshly imported user.png shows at once, whatever was
                    // picked, None included (Siham 2026-11-09); the Shelf
                    // wallpaper keeps its pick, its shelf's file was updated.
                    let stamp = user_wallpaper_stamp(&root);
                    if stamp.is_some() && stamp != self.user_wallpaper_stamp &&
                        self.settings.wallpaper != crate::settings::WallpaperPick::Shelf {
                        self.settings.wallpaper =
                            crate::settings::WallpaperPick::File("user.png".into());
                        self.persist_settings();
                    }
                    self.user_wallpaper_stamp = stamp;
                    // A deleted custom image falls back to Default only if
                    // it was the current selection.
                    if let crate::settings::WallpaperPick::File(name) = &self.settings.wallpaper {
                        if !crate::wallpaper::list(&root).contains(name) {
                            self.settings.wallpaper = crate::settings::WallpaperPick::Default;
                            self.persist_settings();
                        }
                    }
                    // A row may have gone with the wallpaper.
                    if let ShelfOverlay::GeneralSettings { row } = self.overlay {
                        let last = self.general_rows().len().saturating_sub(1);
                        self.overlay = ShelfOverlay::GeneralSettings { row: row.min(last) };
                    }
                    self.reload_wallpaper(Some(&root));
                    self.refresh_wallpaper_name();
                }
            }
            Input::StudioArt { uri, real, logo, kind, name } => self.studio_art(uri, real, logo, kind, name),
            Input::ReloadCartLabel { uri } => self.reload_cart_label(&uri),
            Input::LabelChanged { uri } => self.refresh_cart_label(&uri),
            Input::ResetSettings => self.reset_to_fresh_install(),
            Input::TouchAction { action, pressed } => {
                // Only while a game runs: the panel shows only then, but a
                // tap can land as the game ends.
                if self.game.is_some() {
                    if let Some(action) = TOUCH_ACTIONS.get(usize::from(action)) {
                        self.run_hotkey(*action, pressed);
                    }
                }
            }
            Input::ExternalReturn => {
                if self.external_pending {
                    self.external_pending = false;
                    // Keep the original Menu and selected row when coming back
                    // from Cart Studio, Apps or the RetroAchievements panel.
                }
            }
            Input::Reset => {
                self.reset_time_controls();
                self.buttons = 0;
                // Android won't tell the releases of keys held while away.
                self.buttons2 = 0;
                self.unseen2 = 0;
                self.held_releases2 = 0;
                self.controls_listen = None;
                self.hk_mod_down = false;
                self.hk_releases.clear();
                // Nor of SELECT, the Hotkey Button or a controller's keys
                // (#138): a release lost while away left them held.
                self.select_physical = false;
                self.screen_hotkey_held = false;
                self.pad_held = Default::default();
                self.menu_reveal_at = None;
                self.mode_down_at = None;
                self.mode_last_tap = None;
                self.home_launch_held = false;
                self.select_home_consumed = false;
                self.a_down_at = None;
                self.polaroids = None;
                // Android calls Reset onPause. Retain the *native menu* behind
                // Apps/Studio while the new Activity animates in, otherwise
                // the user briefly sees the cartridge carousel again. An
                // Internet host away sharing its code keeps its room screen.
                let sharing_room = matches!(self.overlay, ShelfOverlay::Multiplayer)
                    && self.link_inet.keeps_room_in_background(self.link_phase);
                if !self.external_pending && !sharing_room {
                    self.overlay = if self.game.as_ref().is_some_and(GameSession::requires_relaunch) {
                        ShelfOverlay::GameMenu { row: 0 }
                    } else { ShelfOverlay::None };
                }
                self.picker = None;
                for shelf in &mut self.shelves {
                    shelf.release_hold();
                }
            }
            Input::Suspend if matches!(self.overlay, ShelfOverlay::Multiplayer)
                && self.link_inet.keeps_room_in_background(self.link_phase) => {
                // The host is away sending its room code (WhatsApp, SMS):
                // the relay connection lives on a worker thread, so keep
                // the room and pick up where it is when slot. returns.
                if let Some(session) = self.game.as_mut() {
                    let _ = session.save(true);
                }
                self.buttons = 0;
                AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
            }
            Input::AudioAway { resumable } => {
                let playing = matches!(self.overlay, ShelfOverlay::None)
                    && self.game.as_ref().is_some_and(|s| !s.in_multiplayer() && !s.requires_relaunch());
                if playing {
                    self.buttons = 0;
                    self.game_accum = 0.0;
                    AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
                    self.reset_time_controls();
                    RUMBLE_STRENGTH.store(0, Ordering::Release);
                    self.overlay = ShelfOverlay::GameMenu { row: 0 };
                    self.audio_paused = resumable;
                } else if !resumable {
                    self.audio_paused = false;
                }
            }
            Input::AudioBack => {
                if std::mem::take(&mut self.audio_paused)
                    && matches!(self.overlay, ShelfOverlay::GameMenu { .. }) {
                    self.overlay = ShelfOverlay::None;
                    self.game_accum = 0.0;
                }
            }
            Input::Suspend => {
                self.cancel_link_discovery();
                // Read before the session ends: nothing of a Link game is sent.
                let linked = self.game.as_ref()
                    .is_some_and(|session| session.in_multiplayer() || session.requires_relaunch());
                let eject_save = self.live_game_options().eject_save;
                if let Some(session) = self.game.as_mut() { session.end_multiplayer(); }
                self.hud.set_link(LinkBadge::Off);
                // Android can go to sleep while a linked game is fullscreen,
                // not just while its Multiplayer menu is visible. The peer
                // has now been disconnected and continuing in-game would
                // accidentally run a private Link core as SOLO. Always
                // resume through the safe Eject-to-solo menu in this case.
                if suspend_returns_to_eject_menu(
                    self.game.as_ref().is_some_and(GameSession::requires_relaunch),
                    matches!(self.overlay, ShelfOverlay::Multiplayer)) {
                    self.overlay = ShelfOverlay::GameMenu { row: 0 };
                    self.game_accum = 0.0;
                }
                if let Some(session) = self.game.as_mut() {
                    if session.save(true) && !session.is_link_sandbox() {
                        if let Some(uri) = self.requested_uri.as_deref() {
                            let core = session.core_kind().as_str();
                            let mirrored = session.mirror_shared_battery().unwrap_or("");
                            let event = save_sync_suspend_event(uri, core, mirrored, linked, eject_save);
                            SAVE_SYNC.lock().unwrap_or_else(|e| e.into_inner()).push_back(event);
                        }
                    }
                }
                self.buttons = 0;
                AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
            }
            Input::Exit => {
                // A failed battery/RTC/auto-state write must not destroy the
                // only live emulator state. Keep gameplay and the save menu
                // available so a storage issue can be resolved and retried.
                let with_state = self.live_game_options().eject_save;
                // A resume state is written only with the option on and outside Link.
                let state_written = with_state && self.game.as_ref()
                    .is_some_and(|session| !session.in_multiplayer());
                // One-shot, taken even with no game: it must never reach the next one.
                let discard = std::mem::take(&mut self.discard_eject);
                let eject_saved = match self.game.as_mut() {
                    Some(session) if discard => {
                        session.discard_unsaved();
                        false
                    }
                    Some(session) if session.runahead_rollback_failed() => {
                        // The in-memory core may be from speculative time.
                        // First Exit must NEVER persist it; require a second
                        // explicit Exit to discard and reload from last disk
                        // checkpoint. This branch has NO SAVE_SYNC event.
                        if !session.confirm_rollback_discard() {
                            notify(text::unsafe_eject_again());
                            self.overlay = ShelfOverlay::GameMenu { row: 0 };
                            self.game_accum = 0.0;
                            return;
                        }
                        crate::game::log_launch_timing(
                            "Unsafe Run-Ahead core discarded WITHOUT SRAM/state/RetroArch export");
                        false
                    }
                    Some(session) => match session.save_for_eject(with_state) {
                        Ok(saved) => {
                            if session.take_kept_flash_save() {
                                notify(Notice::note("In-game save kept").hint("This state has none yet"));
                            }
                            saved
                        }
                        Err(error) => {
                            let line = format!("Save & Eject cancelled; core preserved: {}",
                                crate::debug_log::redact(&error.to_string()));
                            crate::game::log_launch_timing(&line);
                            crate::debug_log::log(crate::debug_log::Level::Error, "SlotKONKR", &line);
                            self.overlay = ShelfOverlay::EjectFailed { row: 0 };
                            // The menu takes the releases: nothing stays held.
                            self.buttons = 0;
                            self.reset_time_controls();
                            self.game_accum = 0.0;
                            return;
                        }
                    },
                    None => false,
                };
                self.hud.set_link(LinkBadge::Off);
                self.cancel_link_discovery();
                self.link_identity = None;
                self.reset_time_controls();
                // A changed hotkey's Save and Eject (#139): its keys are let
                // go once the game is gone, where custom_hotkey no longer
                // runs, so nothing must stay held into the next game.
                self.hk_mod_down = false;
                self.hk_chorded = false;
                self.hk_forwarded = false;
                self.hk_releases.clear();
                self.pending_game = None;
                // Preserve the final video texture for the original 160ms CRT
                // power-off before the mechanical 450ms cartridge ejection.
                if self.game.is_some() {
                    self.exiting_screen = true;
                    self.eject_hold_remaining = EJECT_HOLD_S;
                    // The next input is most likely a scroll: keep the shelf
                    // at full rate (no 4 Hz idle) for 3.2 s after the eject.
                    self.last_cart_navigation = Instant::now();
                }
                // The reversed cart animation will emit the original eject sound.
                if self.progress > 0.0 || self.inserted { self.eject_sound_armed = true; }
                if let Some(session) = self.game.take() {
                    // A durable checkpoint was verified BEFORE taking/drop-
                    // ping the session. Never report a false success from a
                    // battery error masked by an unrelated RTC/state write.
                    let event = (eject_saved && !session.is_link_sandbox())
                        .then(|| self.requested_uri.as_deref()).flatten().map(|uri| {
                            let core = session.core_kind().as_str();
                            let mirrored = session.mirror_shared_battery().unwrap_or("");
                            save_sync_event_with_state(uri, core, mirrored, true, state_written)
                        });
                    // Unload the core before Android may export: Geolith
                    // writes its .nv/.mcr only in retro_unload_game.
                    drop(session);
                    if let Some(event) = event {
                        SAVE_SYNC.lock().unwrap_or_else(|e| e.into_inner()).push_back(event);
                    }
                }
                PLAYING.store(false, Ordering::Release);
                SAMPLE_RATE.store(0, Ordering::Release);
                AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
                self.buttons = 0;
                self.awaiting_game = false;
                self.inserted = false;
                self.overlay = ShelfOverlay::None;
                self.picker = None;
                self.a_down_at = None;
                self.home_launch_held = false;
                self.fresh_launch = false;
                self.mode_down_at = None;
                self.mode_last_tap = None;
                self.select_home_consumed = false;
                self.polaroids = None;
                self.requested_uri = None;
                self.prepared_rom = None;
                self.link_identity = None;
                self.link_mode_override = None;
                self.game_emulation = None;
                *REQUEST.lock().unwrap_or_else(|e| e.into_inner()) = None;
            }
            Input::UpdateStatus(status, installed, available, automatic) => {
                self.update_status = status.min(5);
                self.update_auto = automatic;
                // Two selection rows regardless of update status.
                for (label, is_installed) in [(installed, true), (available, false)] {
                    if label.is_empty() || !label.is_ascii() || label.len() > 48 {
                        continue;
                    }
                    let face = quick_value_face(&label, true);
                    let existing = if is_installed { self.update_installed_face }
                        else { self.update_version_face };
                    let tex = match existing {
                        Some((tex,_,_)) => {
                            self.gpu.update_face(tex, &face);
                            tex
                        }
                        None => self.gpu.create_face(&face),
                    };
                    if is_installed {
                        self.update_installed_face = Some((tex,face.w,face.h));
                    } else {
                        self.update_version_face = Some((tex,face.w,face.h));
                    }
                }
            }
            Input::ShelfStatus(code) => {
                self.shelf_status = if usize::from(code) < SHELF_STATUS_TEXT.len() {
                    code
                } else { 0 };
                if self.shelf_status == 1 { self.set_scan_progress(0, 0); }
            }
            Input::ScanProgress(done, total) => self.set_scan_progress(done, total),
            Input::GameError { uri, message } => {
                if !self.inserted || !self.awaiting_game
                    || self.requested_uri.as_deref() != Some(uri.as_str())
                {
                    return;
                }
                match game_error_step(&message) {
                    Some(step) => {
                        log_error(&Notice::problem(game_error_text(&message)), &message);
                        show_shell_page(&["game", step]);
                    }
                    None => set_error_message(game_stopped_notice(&message), &message),
                }
                self.awaiting_game = false;
                self.inserted = false;
                self.requested_uri = None;
                self.prepared_rom = None;
            }
            Input::GameReady { uri, path } => {
                // ROM preparation is asynchronous: a previously cancelled cart must
                // never launch after selecting another cartridge.
                if self.awaiting_game && self.inserted
                    && self.requested_uri.as_deref() == Some(uri.as_str())
                {
                    self.awaiting_game = false;
                    self.prepared_rom = Some(path);
                }
            }
            Input::PadKey { device, code, pressed, stick } =>
                self.pad_key(device, code, pressed, stick),
            Input::PadAnalog { device, sticks } => self.pad_analog(device, sticks),
            Input::Controllers(devices) => self.controllers_changed(devices),
            Input::Key(code, pressed) => {
                // A Map or Detect waits for a controller's button (pad_key);
                // the slot. button cancels it.
                if self.controls_listen.is_some() {
                    if pressed && code == crate::controls::MODE { self.controls_listen = None; }
                    return;
                }
                // A key during the double-tap wait shows the game menu at once.
                if pressed && code != crate::controls::MODE && self.menu_reveal_at.take().is_some() {
                    self.menu_seen = 0;
                }
                // Changed hotkeys have their own dispatcher; untouched ones
                // run through slot.'s original gestures below.
                self.controls.hotkeys.disc = self.game.is_some() && self.current_cart_platform() == Platform::Psx;
                self.controls.hotkeys.shoulders = self.shoulders_swapped();
                // A key let go is let go (#138): changed hotkeys take their
                // releases below, which must not leave SELECT, or the
                // Hotkey Button on the Screen page, held for the session.
                if !pressed {
                    if code == 109 { self.select_physical = false; }
                    if code == self.controls.hotkeys.hotkey_button() { self.screen_hotkey_held = false; }
                }
                if self.game.is_some() && !self.controls.hotkeys.is_default()
                    && self.custom_hotkey(code, pressed) { return; }
                if code == 109 { self.select_physical = pressed; }
                if self.select_slot_combo(code, pressed) { return; }
                // Letting go of the held key always ends its repeat.
                if !pressed && self.menu_held.is_some_and(|(held,_,_)|held==code) {
                    self.menu_held=None;
                }
                // Held Left / Right repeat on an LCD Effect page; on the
                // Search keyboard they do too, and so does deleting (X, or A
                // on DEL), as Up / Down do in every menu.
                if matches!(code, 19 | 20) || (matches!(code, 21 | 22) && self.lcd_page_open())
                    || self.keyboard_repeats(code) {
                    if !pressed {
                        if self.menu_held.is_some_and(|(held,_,_)|held==code) {
                            self.menu_held=None;
                        }
                    } else if !self.menu_repeat_dispatch
                        && !matches!(self.overlay,ShelfOverlay::None)
                    {
                        self.menu_held=Some((code,self.born.elapsed().as_millis() as u64+400,0));
                    }
                } else if pressed && matches!(code,96|97|108) {
                    self.menu_held=None;
                }
                if code == 110 {
                    match select_home_action(
                        pressed,
                        self.select_down_at.is_some(),
                        self.game.is_some(),
                        matches!(self.overlay, ShelfOverlay::None | ShelfOverlay::GameMenu { .. }),
                        &mut self.select_home_consumed,
                    ) {
                        SelectHomeAction::Swallow => return,
                        SelectHomeAction::OpenLink => {
                            self.open_multiplayer_shortcut();
                            return;
                        }
                        SelectHomeAction::Pass => {}
                    }
                }
                if code == 110 && matches!(self.overlay, ShelfOverlay::Multiplayer) {
                    if !pressed {
                        if matches!(self.link_phase, LinkMenu::Linked { opened: true, .. }) {
                            self.overlay = ShelfOverlay::None;
                        } else if !matches!(self.link_phase, LinkMenu::Unplug { .. }) {
                            self.dismiss_link();
                        }
                    }
                    return;
                }
                // KONKR's top-round controller key emits Linux BTN_MODE. Android
                // normally delivers that as KEYCODE_BUTTON_MODE (110); this is
                // separate from the system HOME launcher key.
                if code == 110 {
                    // On the carousel ONLY, Home/MODE mirrors A's insert and
                    // 400ms fresh-launch logic. Consumed releases never enter
                    // the game menu or the system launcher.
                    if self.home_launch_held {
                        if !pressed {
                            self.home_launch_held = false;
                            if self.game.is_none() {
                                self.handle(Input::Key(96, false));
                            } else {
                                self.a_down_at = None;
                            }
                        }
                        return;
                    }
                    if pressed && self.game.is_none() && !self.inserted
                        && matches!(self.overlay, ShelfOverlay::None)
                        && self.shelves.get(self.active).is_some_and(|s| !s.carts.is_empty())
                    {
                        self.home_launch_held = true;
                        self.handle(Input::Key(96, true));
                        return;
                    }
                    // Second press of a double tap: Save States at once,
                    // without waiting for the release.
                    if pressed && self.game.is_some()
                        && matches!(self.overlay, ShelfOverlay::GameMenu { .. })
                        && self.mode_last_tap.is_some_and(|t| t.elapsed().as_millis() < DOUBLE_TAP_MS)
                    {
                        self.mode_last_tap = None;
                        self.menu_reveal_at = None;
                        self.states_from_menu = false;
                        self.mode_double_press = true;
                        self.open_polaroids();
                        return;
                    }
                    if !pressed && self.mode_double_press {
                        self.mode_double_press = false;
                        return;
                    }
                    if pressed {
                        if self.mode_down_at.is_none() {
                            self.mode_down_at = Some(Instant::now());
                        }
                    } else if let Some(since) = self.mode_down_at.take() {
                        if since.elapsed().as_millis() >= 650 {
                            self.mode_last_tap = None;
                            if self.game.is_some() {
                                crate::game::log_launch_timing(&format!(
                                    "Exit requested by MODE key release (rewind_held={})",
                                    self.rewind_held));
                                self.handle(Input::Exit);
                            }
                        } else {
                            self.slot_button_tap();
                        }
                        // START remains the ONLY menu key on the carousel.
                    }
                    return;
                }
                if self.game.is_some() && matches!(self.overlay, ShelfOverlay::Multiplayer) {
                    if pressed && self.internet_link_key(code) { return; }
                    if pressed {
                        match self.link_phase {
                            LinkMenu::Pick(_) => match code {
                                109 if self.link_mode_switchable() => {
                                    self.link_mode = self.link_mode.other();
                                    self.link_mode_override = Some(self.link_mode);
                                    // The actual gpSP option is applied by an
                                    // atomic core reload before linking.
                                }
                                21 | 22 => {
                                    self.link_role = if self.link_role == LinkRow::Host {
                                        LinkRow::Join
                                    } else { LinkRow::Host };
                                    self.link_phase = LinkMenu::Pick(self.link_role);
                                }
                                96 => self.request_multiplayer_network(),
                                97 | 108 => {
                                    self.cancel_link_discovery();
                                    self.overlay = self.link_entry.back(
                                        self.game.as_ref().is_some_and(GameSession::linked),
                                        self.game.as_ref().is_some_and(GameSession::requires_relaunch));
                                }
                                _ => {}
                            },
                            LinkMenu::Working { .. } => {
                                if code == 97 || code == 108 { self.dismiss_link(); }
                            }
                            LinkMenu::Failed { .. } => {
                                if code == 96 || code == 97 || code == 108 { self.dismiss_link(); }
                            }
                            LinkMenu::Linked { opened: true, .. } => match code {
                                96 => {
                                    // End Link is a virtual unplug, not a
                                    // cartridge ejection. Solo save states and
                                    // Polaroids become available ONLY after
                                    // a verified one-GBA recovery + promotion.
                                    match self.return_link_to_solo() {
                                        Ok(()) => {
                                            self.hud.set_link(LinkBadge::Off);
                                            // The physical unplug animation is the success cue.
                                            // No additional transient toast over gameplay.
                                            self.show_unplug(ReleaseFrom::Seated);
                                        }
                                        Err(reason) => {
                                            // Never continue in a stale Link
                                            // core and never overwrite solo
                                            // progress following recovery error.
                                            self.link_recovery_failed("Couldn't return to solo. Your solo progress is safe.", &reason);
                                        }
                                    }
                                }
                                97 | 108 => self.overlay = self.link_entry.back(
                                        self.game.as_ref().is_some_and(GameSession::linked),
                                        self.game.as_ref().is_some_and(GameSession::requires_relaunch)),
                                _ => {}
                            },
                            LinkMenu::Linked { opened: false, .. } | LinkMenu::Unplug { .. } => {}
                        }
                    }
                    return;
                }
                if self.game.is_some() && matches!(self.overlay, ShelfOverlay::States)
                    && self.polaroids.as_ref().is_some_and(Polaroids::confirming) {
                    // Original Slot 1.8: while "Delete this state?" shows,
                    // only X deletes and B keeps; every other key is ignored.
                    if pressed {
                        match code {
                            99 => self.delete_selected_polaroid(),
                            97 => {
                                if let Some(p) = self.polaroids.as_mut() { p.keep(); }
                                self.update_polaroid_title();
                            }
                            _ => {}
                        }
                    }
                    return;
                }
                if self.game.is_some() && matches!(self.overlay, ShelfOverlay::States) {
                    if pressed {
                        match code {
                            21 => {
                                if let Some(p) = self.polaroids.as_mut() { p.left(); }
                                self.update_polaroid_title();
                            }
                            22 => {
                                if let Some(p) = self.polaroids.as_mut() { p.right(); }
                                self.update_polaroid_title();
                            }
                            96 => {
                                if let (Some(game),Some(p))=(self.game.as_mut(),self.polaroids.as_ref()) {
                                    if let Some(entry)=p.selected() {
                                        if let Err(err)=game.load_manual(&entry.stamp) {
                                            set_error_message(text::load_state(), &err);
                                        }
                                    }
                                }
                                self.overlay=ShelfOverlay::None;
                            }
                            100 => { // Y asks before deleting one Slot history entry.
                                if self.polaroids.as_mut().is_some_and(Polaroids::ask_delete) {
                                    self.update_polaroid_title();
                                }
                            }
                            99 => { // X: original Slot's 30-second undo.
                                let undone=self.game.as_mut().map(|game|
                                    (game.core_kind().as_str(), game.undo_manual()));
                                match undone {
                                    Some((core, Ok(Some(stamp)))) => self.forget_polaroid(core, &stamp),
                                    Some((_, Err(err))) => notify(text::undo(&err)),
                                    _ => {}
                                }
                                self.overlay=ShelfOverlay::None;
                            }
                            // Back where Save States was opened from.
                            97=>self.overlay=if self.states_from_menu {
                                let linked=self.game.as_ref().is_some_and(GameSession::linked);
                                let relaunch=self.game.as_ref().is_some_and(GameSession::requires_relaunch);
                                ShelfOverlay::GameMenu {
                                    row: pause_rows(linked, relaunch).iter()
                                        .position(|item| *item==PauseRow::States).unwrap_or(0),
                                }
                            } else { ShelfOverlay::None },
                            _=>{}
                        }
                    }
                    return;
                }
        if self.game.is_some() && matches!(self.overlay, ShelfOverlay::Cheats { .. }) {
                    if pressed { self.cheats_menu_key(code); }
                    return;
                }
        if let ShelfOverlay::EjectFailed { row } = self.overlay {
                    if pressed { self.eject_failed_key(row, code); }
                    return;
                }
        if self.game.is_some() && matches!(self.overlay, ShelfOverlay::GameMenu { .. }) {
                    if pressed {
                        let linked = self.game.as_ref().is_some_and(GameSession::linked);
                        let relaunch = self.game.as_ref().is_some_and(GameSession::requires_relaunch);
                        if let ShelfOverlay::GameMenu { row } = self.overlay {
                            match code {
                                19 | 20 => self.overlay = ShelfOverlay::GameMenu {
                                    row: move_menu_row(row, code, pause_rows(linked, relaunch).len()),
                                },
                                96 => match pause_rows(linked, relaunch).get(row).copied() {
                                    Some(PauseRow::SaveEject) => self.handle(Input::Exit),
                                    Some(PauseRow::Resume) => self.overlay = ShelfOverlay::None,
                                    Some(PauseRow::States) if !linked && !relaunch => {
                                        self.states_from_menu=true;
                                        self.open_polaroids();
                                    }
                                    Some(PauseRow::Multiplayer) => {
                                        self.link_entry = LinkEntry::GameMenu;
                                        if linked {
                                            // Show existing connected adapter, never unplug
                                            // when merely opening the Multiplayer menu.
                                            self.link_phase = LinkMenu::Linked {
                                                role: self.link_role,
                                                worked: self.link_worked_at,
                                                since: self.link_millis(), opened: true,
                                            };
                                            self.overlay = ShelfOverlay::Multiplayer;
                                        } else { self.enter_multiplayer_menu(); }
                                    },
                                    Some(PauseRow::Cheats) if !linked && !relaunch => self.open_cheats(),
                                    Some(PauseRow::SaveBackups) if !linked && !relaunch => {
                                        // The dialog sits over the paused game; the menu stays.
                                        if let (Some(uri), Some(session)) =
                                            (self.requested_uri.as_deref(), self.game.as_ref()) {
                                            let platform = self.shelves[self.active].carts
                                                .get(self.shelves[self.active].index)
                                                .map_or(Platform::Gba, |c| c.platform);
                                            *SAVE_MENU.lock().unwrap_or_else(|e| e.into_inner()) =
                                                Some(save_menu_payload(uri, platform,
                                                    session.core_kind().as_str(), true));
                                            UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                                .push_back(SAVE_BACKUPS_ACTION);
                                        }
                                    }
                                    Some(PauseRow::Settings) if !relaunch =>
                                        self.overlay = ShelfOverlay::PauseSettings { row: 0 },
                                    _ => {}
                                },
                                97 => if !relaunch {
                                    self.overlay = ShelfOverlay::None
                                } else { notify(Notice::problem("Eject the cartridge to play solo.")); },
                                _ => {}
                            }
                        }
                    }
                    return;
                }
                if matches!(self.overlay, ShelfOverlay::LcdEffect { .. }) {
                    self.lcd_menu_key(code, pressed);
                    return;
                }
                if matches!(self.overlay, ShelfOverlay::KokoPage { .. }) {
                    self.koko_page_key(code, pressed);
                    return;
                }
                if self.game.is_some() && matches!(self.overlay, ShelfOverlay::PauseSettings { .. }
                    | ShelfOverlay::PauseScreenSettings { .. }
                    | ShelfOverlay::PauseGameplaySettings { .. }
                    | ShelfOverlay::PauseEmulationSettings { .. } | ShelfOverlay::PauseBfiSettings { .. }
                    | ShelfOverlay::LayoutPorts { game: true, .. }
                    | ShelfOverlay::LayoutPort { game: true, .. }) {
                    // The Screen hotkey (Hotkey + Y) again on the Screen
                    // page: the slot slides down and the game resumes.
                    let hotkey = self.controls.hotkeys.hotkey_button();
                    if code == hotkey { self.screen_hotkey_held = pressed; }
                    if pressed && self.screen_hotkey_held && code != hotkey && !self.screen_closing
                        && matches!(self.overlay, ShelfOverlay::PauseScreenSettings { .. })
                        && self.controls.hotkeys.action_for(true, code, false)
                            == Some(crate::controls::Action::Screen) {
                        self.screen_direct = true;
                        self.screen_closing = true;
                        return;
                    }
                    if pressed {
                        match self.overlay {
                            ShelfOverlay::LayoutPorts { .. } | ShelfOverlay::LayoutPort { .. } =>
                                self.controls_menu_key(code),
                            ShelfOverlay::PauseSettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::PauseSettings {
                                    row: move_menu_row(row, code, self.pause_settings_rows().len()),
                                },
                                96 => {
                                    let linked=self.game.as_ref().is_some_and(GameSession::linked);
                                    self.overlay=match row {
                                        0 => ShelfOverlay::PauseScreenSettings { row: 0 },
                                        1 if !linked => ShelfOverlay::PauseGameplaySettings { row: 0 },
                                        2 if !linked => ShelfOverlay::PauseEmulationSettings { row: 0 },
                                        3 if !linked => Self::layout_entry(self.current_cart_platform(), true),
                                        4 if !linked => {self.reset_game_emulation();
                                            ShelfOverlay::PauseSettings { row }},
                                        5.. if !linked => match self.pause_settings_rows().get(row) {
                                            Some(137) => {self.change_disc();
                                                if matches!(self.overlay, ShelfOverlay::None) { ShelfOverlay::None }
                                                else { ShelfOverlay::PauseSettings { row } }},
                                            Some(&text @ (NEXT_DISK_SIDE_TEXT | SWITCH_DISK_TEXT)) => {
                                                self.change_disk(text == SWITCH_DISK_TEXT);
                                                if matches!(self.overlay, ShelfOverlay::None) { ShelfOverlay::None }
                                                else { ShelfOverlay::PauseSettings { row } }},
                                            Some(138) => ShelfOverlay::PauseBfiSettings { row: 0 },
                                            _ => ShelfOverlay::PauseSettings { row },
                                        },
                                        _ => ShelfOverlay::PauseSettings { row },
                                    };
                                },
                                97 => self.overlay = ShelfOverlay::GameMenu {
                                    row: pause_rows(self.game.as_ref().is_some_and(GameSession::linked),
                                        self.game.as_ref().is_some_and(GameSession::requires_relaunch))
                                        .iter().position(|item| *item==PauseRow::Settings).unwrap_or(0),
                                },
                                _ => {}
                            },
                            ShelfOverlay::PauseScreenSettings { row } => match code {
                                // The slot is sliding down on the way out.
                                _ if self.screen_closing => {}
                                // L1 / R1: the picture one size up / down, for
                                // every system (the game doesn't get them here).
                                102 | 103 if self.pause_screen_page_key(row).is_some_and(is_home_shader_key)
                                    && self.game_shader() == crate::settings::Shader::Custom =>
                                    self.cycle_koko(self.current_cart_platform(), code == 103),
                                // Not as part of a hotkey, or as the Hotkey Button itself.
                                100 if !self.screen_hotkey_held && self.pause_screen_page_key(row)
                                    .and_then(|key| self.custom_shader_row(key)).is_some() =>
                                    self.set_koko_default(self.current_cart_platform()),
                                102 | 103 => if self.screen_page_sizes() {
                                    self.step_screen_size(code == 102);
                                },
                                19 | 20 => self.overlay = ShelfOverlay::PauseScreenSettings {
                                    row: move_menu_row(row,code,self.pause_screen_page_rows().len()),
                                },
                                21 | 22 | 96 if self.pause_screen_page_key(row) == Some(KOKO_PAGE_KEY) =>
                                    if code == 96 { self.open_koko_page(LcdFrom::Pause { row }) },
                                96 if self.pause_screen_page_key(row)
                                    .is_some_and(|key| self.adjust_key(key, true)) =>
                                    self.open_lcd(LcdFrom::Pause { row }),
                                21 | 22 if matches!(self.pause_screen_page_key(row),
                                    Some(CURVE_KEY | crate::settings::KOKO_CURVE_KEY)) => {
                                    let key = self.pause_screen_page_key(row).unwrap_or(CURVE_KEY);
                                    self.change_setting(key, code == 22);
                                    self.redraw_paused_game();
                                },
                                21 | 22 => if let Some(key)=self.pause_screen_page_key(row) {
                                    self.change_game_screen_or_gameplay(key,code==22);
                                    // Shader keys can switch the core's own GBA Color.
                                    // (Frame Blending acts between frames: a
                                    // still picture can't show it.)
                                    if matches!(key, 0..=3 | 21..=24 | 66..=69) {
                                        self.redraw_paused_game();
                                    }
                                },
                                // Back: the slot slides down, then Settings.
                                97 => self.screen_closing = true,
                                _ => {}
                            },
                            ShelfOverlay::PauseGameplaySettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::PauseGameplaySettings {
                                    row: move_menu_row(row,code,GAMEPLAY_KEYS.len()),
                                },
                                21 | 22 => self.change_game_screen_or_gameplay(GAMEPLAY_KEYS[row],code==22),
                                97 => self.overlay = ShelfOverlay::PauseSettings { row: 1 },
                                _ => {}
                            },
                            ShelfOverlay::PauseBfiSettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::PauseBfiSettings {
                                    row: move_menu_row(row, code, BFI_ROWS.len()),
                                },
                                21 | 22 | 96 => match BFI_KEYS.get(row).copied() {
                                    Some(80) => {
                                        let platform = self.current_cart_platform();
                                        let on = !self.settings.bfi_for(platform);
                                        self.settings.set_bfi_for(platform, on);
                                        // BFI paces each dark frame to the display: it
                                        // needs Native frame pacing (Andrew, 2026-11-23).
                                        if on { self.force_native_pacing(); }
                                        self.persist_settings();
                                    }
                                    Some(key) => self.change_setting(key, code != 21),
                                    None => {}
                                },
                                97 => self.overlay = ShelfOverlay::PauseSettings {
                                    row: self.pause_settings_rows().iter().position(|r| *r == 138).unwrap_or(0),
                                },
                                _ => {}
                            },
                            ShelfOverlay::PauseEmulationSettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::PauseEmulationSettings {
                                    row: move_menu_row(row, code, self.pause_emulation_rows().len()),
                                },
                                21 | 22 if row == 3 && self.game.as_ref().is_some_and(GameSession::motion) =>
                                    self.change_game_motion(code == 22),
                                21 | 22 if row == 3 => self.change_game_sun(code == 22),
                                21 | 22 => self.change_game_emulation(row + 10, code == 22),
                                97 => self.overlay = ShelfOverlay::PauseSettings { row: 2 },
                                _ => {}
                            },
                            _ => {}
                        }
                    }
                    return;
                }

                if self.game.is_some() {
                    // Defer SELECT to reserve chord handling, as in upstream Gestures.
                    if code == 109 {
                        if pressed {
                            self.select_down_at = Some(Instant::now());
                            self.select_tap_held = Instant::now();
                            self.select_chorded = false;
                            self.select_forwarded = false;
                            self.select_tap_frames = 0;
                            self.buttons &= !ButtonMask::SELECT;
                        } else {
                            if self.select_down_at.take().is_some() && !self.select_chorded {
                                if self.select_forwarded {
                                    self.buttons &= !ButtonMask::SELECT;
                                } else {
                                    self.buttons |= ButtonMask::SELECT;
                                    self.select_tap_frames = select_tap_frames_for(
                                        self.select_tap_held.elapsed());
                                }
                            } else { self.buttons &= !ButtonMask::SELECT; }
                            self.select_chorded = false;
                            self.select_forwarded = false;
                        }
                        return;
                    }
                    // Only the PlayStation plays L2 / R2 (the TurboGrafx-CD leaves them to slot.).
                    let disc = self.current_cart_platform() == Platform::Psx;
                    if disc && self.disc_time_key(code, pressed) { return; }
                    if self.handle_select_chord(code, pressed) { return; }
                    if pressed && self.select_down_at.is_some() && !self.select_chorded {
                        self.select_forwarded = true;
                        self.buttons |= ButtonMask::SELECT;
                    }
                    // Linked frames are ordered by both players. Never allow
                    // local time travel or accelerated single-player frames.
                    if self.game.as_ref().is_some_and(GameSession::linked)
                        && (code == 104 || code == 105) && !disc { return; }
                    // Stick clicks (L3 / R3) set Boktai's sun, as in mGBA;
                    // a PlayStation game plays them (its DualShock's).
                    if (code == 106 || code == 107) && !disc {
                        if pressed && self.game.as_ref().is_some_and(GameSession::solar) {
                            self.nudge_sun(code == 107);
                        } else if pressed && self.game.as_ref().is_some_and(GameSession::motion) {
                            self.nudge_motion(code == 107);
                        }
                        return;
                    }
                    // Shoulders swapped (Rewind / Fast Forward on L1 / R1):
                    // L2 / R2 are the screen size instead.
                    let swapped = self.shoulders_swapped();
                    if swapped && (code == 104 || code == 105) && !disc {
                        if pressed { self.step_screen_size(code == 104); }
                        return;
                    }
                    // A swapped L1 / R1 always ends its rewind or fast
                    // forward, even let go with SELECT held.
                    if swapped && !pressed && (code == 102 || code == 103) {
                        if code == 102 { self.rewind_key(false); } else { self.fast_forward_key(false); }
                        return;
                    }
                    // A PlayStation game plays L2 / R2 (disc_time_key).
                    if code == 104 && !disc {
                        self.rewind_key(pressed);
                        return;
                    }
                    if code == 105 && !disc {
                        self.fast_forward_key(pressed);
                        return;
                    }
                    // GB/GBC: L1 = one size up, R1 = one size down
                    // (Integer, Original Ratio, Stretch).
                    // On GBA the shoulder buttons remain owned by the core.
                    // SELECT+shoulder save/load is handled below and takes priority.
                    // SNES and Mega Drive games use L/R themselves.
                    // Systems > Controls can give L1/R1 another shortcut, or
                    // make them buttons (then they reach the game below).
                    // C / Z (six-button pads) take the same shortcuts.
                    let cz_key = code == 98 || code == 101;
                    if self.buttons & ButtonMask::SELECT == 0 && (code == 102 || code == 103 || cz_key) {
                        use crate::controls::ShoulderRole as Role;
                        let platform = self.current_cart_platform();
                        let session = self.game.as_ref();
                        let role = match session {
                            Some(game) if game.has_layouts() =>
                                if cz_key { game.cz_role() } else { game.shoulder_role() },
                            _ if !cz_key && !matches!(platform, Platform::Gba | Platform::Snes | Platform::Md
                                | Platform::Psx) => Some(Role::Rewind),
                            _ => None,
                        };
                        let linked = session.is_some_and(GameSession::linked);
                        let first = code == 102 || code == 98;
                        if role == Some(Role::Rewind) {
                            // Held keys: their release ends the rewind or
                            // the fast forward. Never in a Link.
                            if !linked {
                                if first { self.rewind_key(pressed); } else { self.fast_forward_key(pressed); }
                            }
                            return;
                        }
                        let shortcut = match role {
                            Some(Role::ScreenSize) => Some(0),
                            // A Link never loads or saves a state on its own.
                            Some(Role::States) if linked => Some(-1),
                            // L1 loads and R1 saves; C saves and Z loads.
                            Some(Role::States) => Some(if first != cz_key { 102 } else { 103 }),
                            Some(Role::Shader) => Some(if first { 97 } else { 96 }),
                            Some(Role::Palette) => Some(if first { 104 } else { 105 }),
                            _ => None,
                        };
                        if let Some(shortcut) = shortcut {
                            if pressed {
                                match shortcut {
                                    0 => self.step_screen_size(first),
                                    -1 => {}
                                    other => self.shortcut(other),
                                }
                            }
                            return;
                        }
                    }
                    let mask = self.port_mask(0, code, disc);
                    if pressed {
                        self.buttons |= mask;
                        self.unseen_presses |= mask;
                        self.held_releases &= !mask;
                    } else if self.unseen_presses & mask != 0 {
                        self.held_releases |= mask;
                    } else {
                        self.buttons &= !mask;
                    }
                    return;
                }
                if self.overlay != ShelfOverlay::None {
                    if pressed {
                        match self.overlay {
                            ShelfOverlay::Menu { row } => match code {
                                19 | 20 => {
                                    self.overlay = ShelfOverlay::Menu { row: move_menu_row(row, code, MAIN_MENU_ROWS.len()) };
                                }
                                // Debounce taps while Apps, Studio or RA is opening.
                                96 if !self.external_pending => {
                                    self.overlay = match row {
                                        0 => ShelfOverlay::Library { row: 0 },
                                        1 => {
                                            UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                                .push_back(SYNC_NOW_ACTION);
                                            ShelfOverlay::None
                                        },
                                        // Cart Studio's library page.
                                        2 => if self.open_cart_library() { ShelfOverlay::CartLibrary }
                                            else { ShelfOverlay::Menu { row } },
                                        3 => {
                                            // Keep Menu rendered behind the RA dialog until
                                            // Android has actually shown it, just like Apps.
                                            // Closing the native overlay immediately flashes
                                            // the carousel before Dialog.show() is reached.
                                            UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                                .push_back(3);
                                            self.external_pending = true;
                                            ShelfOverlay::Menu { row }
                                        },
                                        4 => {
                                            UI_ACTION.lock().unwrap_or_else(|e| e.into_inner()).push_back(15);
                                            self.external_pending = true;
                                            ShelfOverlay::Menu { row }
                                        },
                                        KEEP_SCREEN_ROW => {
                                            let on = !KEEP_SCREEN_ON.fetch_xor(true, Ordering::AcqRel);
                                            notify(Notice::flash(if on { "Screen stays on until you sleep it" }
                                                else { "Screen can sleep again" }));
                                            ShelfOverlay::None
                                        },
                                        SETTINGS_ROW => ShelfOverlay::Settings { row: 0 },
                                        _ => {
                                            self.prepare_about();
                                            ShelfOverlay::About { row: 0 }
                                        },
                                    };
                                }
                                97 | 108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::Library { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::Library {
                                    row: move_menu_row(row, code, LIBRARY_ROWS.len()),
                                },
                                96 => match row {
                                    LIBRARY_SAVES_ROW =>
                                        self.overlay = ShelfOverlay::LibrarySaves { row: 0 },
                                    LIBRARY_ROM_SYNC_ROW =>
                                        self.overlay = ShelfOverlay::LibraryRomSync { row: 0 },
                                    _ => {
                                        // Refresh, ROM, BIOS, Redo All Labels
                                        // (Android asks about his picks), Set
                                        // Up From Server.
                                        let action = match row {
                                            0 => 2,
                                            1 => 1,
                                            2 => 4,
                                            5 => 50,
                                            6 => SET_UP_ACTION,
                                            _ => return,
                                        };
                                        UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                            .push_back(action);
                                        self.overlay = ShelfOverlay::None;
                                    }
                                },
                                97 => self.overlay = ShelfOverlay::Menu { row: 0 },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::LibrarySaves { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::LibrarySaves {
                                    row: move_menu_row(row, code, SAVES_ROWS.len()),
                                },
                                // Identical left/right + A toggle to Settings.
                                // Keep the selected row and refresh value in place.
                                21 | 22 | 96 if row == SAVES_SHARE_ROW => {
                                    UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                        .push_back(17);
                                }
                                96 => {
                                    let action = match row {
                                        0 => CLOUD_SAVES_ACTION,
                                        1 => EXPORT_SAVES_ACTION,
                                        2 => IMPORT_SAVES_ACTION,
                                        3 => 5,
                                        4 => 6,
                                        6 => CLEAN_SAVE_NAMES_ACTION,
                                        _ => return,
                                    };
                                    UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                        .push_back(action);
                                    self.overlay = ShelfOverlay::None;
                                }
                                97 => self.overlay = ShelfOverlay::Library { row: LIBRARY_SAVES_ROW },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::LibraryRomSync { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::LibraryRomSync {
                                    row: move_menu_row(row, code, ROM_SYNC_ROWS.len()),
                                },
                                96 => {
                                    let action = match row {
                                        0 => ROM_SYNC_ACTION,
                                        1 => SERVER_LIBRARY_ACTION,
                                        2 => CLEAN_UP_ROMS_ACTION,
                                        _ => return,
                                    };
                                    UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                        .push_back(action);
                                    self.overlay = ShelfOverlay::None;
                                }
                                97 => self.overlay =
                                    ShelfOverlay::Library { row: LIBRARY_ROM_SYNC_ROW },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::ControlsSettings { .. } | ShelfOverlay::ControlsPort { .. }
                            | ShelfOverlay::LayoutPorts { .. } | ShelfOverlay::LayoutPort { .. }
                            | ShelfOverlay::Hotkeys { .. } =>
                                self.controls_menu_key(code),
                            ShelfOverlay::Shelves { row } => self.shelves_menu_key(row, code),
                            ShelfOverlay::CartStudio => self.cart_studio_key(code),
                            ShelfOverlay::CartLibrary => self.cart_library_key(code),
                            ShelfOverlay::HexEntry => self.hex_entry_key(code),
                            ShelfOverlay::Settings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::Settings {
                                    row: move_menu_row(row, code, SETTINGS_ROWS.len()),
                                },
                                96 => match row {
                                    0 => {
                                        self.wallpaper_shelf = self.active;
                                        self.overlay = ShelfOverlay::GeneralSettings { row: 0 };
                                    }
                                    1 => self.overlay = ShelfOverlay::ScreenSettings { row: 0 },
                                    2 => self.overlay = ShelfOverlay::GameplaySettings { row: 0 },
                                    3 => self.overlay = ShelfOverlay::EmulationSettings { row: 0 },
                                    4 => self.overlay = ShelfOverlay::ControlsSettings { row: 0 },
                                    5 => self.overlay = ShelfOverlay::InterfaceSettings { row: 0 },
                                    6 => {
                                        // Android asks before anything changes.
                                        UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                            .push_back(51);
                                        self.overlay = ShelfOverlay::None;
                                    }
                                    _ => return,
                                },
                                97 => self.overlay = ShelfOverlay::Menu { row: SETTINGS_ROW },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::GeneralSettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::GeneralSettings {
                                    row: move_menu_row(row, code, self.general_rows().len()),
                                },
                                21 | 22 | 96 => {
                                    self.cycle_general_row(row,code!=21,code==96);
                                },
                                97 => self.overlay = ShelfOverlay::Settings { row: 0 },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::InterfaceSettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::InterfaceSettings {
                                    row: move_menu_row(row, code, INTERFACE_ROWS.len()),
                                },
                                21 | 22 | 96 => {
                                    if let Some(&key) = INTERFACE_KEYS.get(row) {
                                        self.change_setting(key, code != 21);
                                    }
                                },
                                97 => self.overlay = ShelfOverlay::Settings { row: 5 },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::ScreenSettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::ScreenSettings {
                                    row: move_menu_row(row, code, SYSTEM_ORDER.len()),
                                },
                                96 => {
                                    self.load_default_cores();
                                    self.overlay=ShelfOverlay::ScreenSystemSettings {
                                        platform:Self::screen_submenu_platform(row),row:0,
                                    };
                                },
                                97 => self.overlay = ShelfOverlay::Settings { row: 1 },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::ScreenSystemSettings { platform,row } => match code {
                                19 | 20 => self.overlay=ShelfOverlay::ScreenSystemSettings {
                                    platform,row:move_menu_row(row,code,self.shown_system_rows(platform).len()),
                                },
                                21 | 22 | 96 if self.shown_system_keys(platform).get(row) == Some(&KOKO_PAGE_KEY) =>
                                    if code == 96 { self.open_koko_page(LcdFrom::Systems { platform, row }) },
                                96 if row+1==Self::system_page_rows(platform).len() =>
                                    self.overlay=Self::layout_entry(platform, false),
                                96 if Self::system_page_keys(platform).get(row).copied()
                                    .is_some_and(|key| self.adjust_key(key, false)) =>
                                    self.open_lcd(LcdFrom::Systems { platform, row }),
                                102 | 103 if Self::system_page_keys(platform).get(row).copied()
                                    .is_some_and(is_home_shader_key)
                                    && self.settings.shader_for(platform) == crate::settings::Shader::Custom =>
                                    self.cycle_koko(platform, code == 103),
                                100 if Self::system_page_keys(platform).get(row).copied()
                                    .and_then(|key| self.custom_shader_row(key)).is_some() =>
                                    self.set_koko_default(platform),
                                21 | 22 | 96 => if let Some(key)=Self::system_page_keys(platform).get(row).copied()
                                    .filter(|key| *key!=usize::MAX) {
                                    self.change_setting(key,code!=21);
                                },
                                97 => self.overlay=ShelfOverlay::ScreenSettings {
                                    row:SYSTEM_ORDER.iter().position(|p| *p==platform).unwrap_or(0),
                                },
                                108 => self.overlay=ShelfOverlay::None,
                                _=>{}
                            },
                            ShelfOverlay::EmulationSettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::EmulationSettings {
                                    row: move_menu_row(row, code, EMULATION_KEYS.len()),
                                },
                                21 | 22 => self.change_setting(EMULATION_KEYS[row], code == 22),
                                97 => self.overlay = ShelfOverlay::Settings { row: 3 },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::GameplaySettings { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::GameplaySettings {
                                    row: move_menu_row(row, code, SHELF_GAMEPLAY_KEYS.len()),
                                },
                                21 | 22 => self.change_setting(SHELF_GAMEPLAY_KEYS[row], code == 22),
                                97 => self.overlay = ShelfOverlay::Settings { row: 2 },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::About { row } => match code {
                                19 | 20 => self.overlay = ShelfOverlay::About {
                                    row: move_menu_row(row, code, 2),
                                },
                                96 => {
                                    let action = if row == 0 {
                                        about_primary_action(self.update_status)
                                    } else { 22 };
                                    UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                        .push_back(action);
                                },
                                21 | 22 if row == 1 =>
                                    UI_ACTION.lock().unwrap_or_else(|e| e.into_inner()).push_back(22),
                                97 => self.overlay = ShelfOverlay::Menu { row: ABOUT_ROW },
                                108 => self.overlay = ShelfOverlay::None,
                                _ => {}
                            },
                            ShelfOverlay::Core => {
                                let now = self.born.elapsed().as_millis() as u64;
                                if let Some(picker) = self.picker.as_mut() {
                                    match code {
                                        21 => { picker.press(Press::Left, now); }
                                        22 => { picker.press(Press::Right, now); }
                                        96 => {
                                            let core = picker.seat();
                                            let cart = &self.shelves[self.active].carts
                                                [self.shelves[self.active].index];
                                            let uri = cart.rom.to_string_lossy().into_owned();
                                            let platform = cart.platform;
                                            let paths = PATHS.lock()
                                                .unwrap_or_else(|e| e.into_inner()).clone();
                                            if let Some((storage, library)) = paths {
                                                let core_file = library.join(
                                                    format!("lib{}_libretro.so", core.as_str()));
                                                if !core_file.is_file() {
                                                    notify(text::core_missing(core.text()));
                                                } else {
                                                    match core_selection::choose(&storage, &uri, platform, core) {
                                                        Ok(()) => {
                                                            // A core swap must invalidate the
                                                            // previous core's cached profile
                                                            // immediately, even when Y was
                                                            // opened before selecting this chip.
                                                            self.game_emulation =
                                                                EmulationProfile::load(
                                                                    &storage, &uri, core);
                                                            picker.press(Press::Keep, now);
                                                        }
                                                        Err(err) => set_error_message(
                                                            text::core_choice(), &err),
                                                    }
                                                }
                                            }
                                        }
                                        // X: the cart's file name band on or off,
                                        // as Cart Studio's File name row.
                                        99 => self.toggle_name_band(),
                                        // Y: this cart's Save Backups (Android's dialog).
                                        // Launcher shelves keep no slot-managed saves.
                                        100 => {
                                            let core = picker.seat();
                                            let shelf = &self.shelves[self.active];
                                            if let Some(cart) = shelf.carts.get(shelf.index)
                                                .filter(|c| !c.platform.external()) {
                                                let uri = cart.rom.to_string_lossy();
                                                *SAVE_MENU.lock().unwrap_or_else(|e| e.into_inner()) =
                                                    Some(save_menu_payload(&uri, cart.platform,
                                                        core.as_str(), false));
                                                UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                                                    .push_back(SAVE_BACKUPS_ACTION);
                                                picker.press(Press::Back, now);
                                            }
                                        }
                                        // R1: rescrape THIS game's label (Android's
                                        // label worker; a label he picked stays).
                                        103 => self.request_label_rescrape(),
                                        // L1: delete THIS game, on every shelf (Android
                                        // asks first). The menu closes, as for Y.
                                        102 => if !picker.closing() && self.request_rom_delete() {
                                            if let Some(picker) = self.picker.as_mut() {
                                                picker.press(Press::Back, now);
                                            }
                                        },
                                        97 | 109 => { picker.press(Press::Back, now); }
                                        _ => {}
                                    }
                                }
                            },
                            ShelfOverlay::GameMenu { .. } | ShelfOverlay::EjectFailed { .. } | ShelfOverlay::Multiplayer |
                            ShelfOverlay::PauseSettings { .. } | ShelfOverlay::PauseScreenSettings { .. } |
                            ShelfOverlay::PauseGameplaySettings { .. } | ShelfOverlay::PauseEmulationSettings { .. } | ShelfOverlay::PauseBfiSettings { .. } |
                            ShelfOverlay::States | ShelfOverlay::Cheats { .. } |
                            ShelfOverlay::LcdEffect { .. } | ShelfOverlay::KokoPage { .. } |
                            ShelfOverlay::None => {}
                        }
                    }
                    return;
                }
                if pressed {
                    match code {
                        // Cart Studio, the star and the core menu are a
                        // game's: an app shakes them off.
                        99 | 100 | 109 if !self.inserted && self.selected_is_app() => {
                            self.refusal = Some(slot_ui::Refusal::started(
                                self.born.elapsed().as_millis() as u64));
                            return;
                        }
                        // X edits the current cartridge directly without insertion.
                        99 if !self.inserted && !self.shelves[self.active].carts.is_empty() => {
                            self.open_cart_studio();
                            return;
                        }
                        // Original Slot v1.7: Y silently toggles the star.
                        // All per-ROM settings remain in Pause -> Settings.
                        100 if !self.inserted => {
                            self.toggle_favorite();
                            return;
                        }
                        108 if !self.inserted => {
                            self.shelves[self.active].release_hold();
                            self.overlay = ShelfOverlay::Menu { row: 0 };
                            return;
                        }
                        // One-core systems (PS1, TG-CD, WonderSwan) open the menu too, with
                        // their one core, so X there toggles the file name band
                        // like everywhere else (Andrew, 2026-11-25).
                        109 if !self.inserted && !self.shelves[self.active].carts.is_empty() => {
                            let selected = &self.shelves[self.active].carts[self.shelves[self.active].index];
                            let face = board_face(selected);
                            if let Some(texture) = self.board_texture {
                                self.gpu.update_face(texture, &face);
                            } else {
                                self.board_texture = Some(self.gpu.create_face(&face));
                            }
                            let now = self.born.elapsed().as_millis() as u64;
                            let current_core = PATHS.lock()
                                .unwrap_or_else(|e| e.into_inner())
                                .as_ref()
                                .map(|(storage, _)| core_selection::selected_for(
                                    storage, &selected.rom.to_string_lossy(), selected.platform))
                                .unwrap_or_else(|| Core::default_for(selected.platform));
                            let mut picker = CorePicker::open_between(current_core,
                                Core::primary_for(selected.platform),
                                Core::alternate_for(selected.platform), now);
                            // A clear cart's lid waits for its plastic without
                            // the board (start_waiting_picker), or the shelf
                            // face would lift with the board drawn on it.
                            if self.picker_lid_ready() { picker.start(now); }
                            self.picker = Some(picker);
                            self.overlay = ShelfOverlay::Core;
                            self.refresh_picker_hints();
                            return;
                        }
                        102 | 103 if !self.inserted => {
                            let delta = if code == 102 { -1 } else { 1 };
                            // An empty platform is never a visible stop.
                            let next = next_nonempty_shelf(&self.shelves, self.active, delta);
                            if next != self.active {
                                self.shelves[self.active].release_hold();
                                self.active = next;
                                self.progress = 0.0;
                                self.letter_shown_at = None;
                                self.platform_shown_at = Some(Instant::now());
                                self.last_cart_navigation = Instant::now();
                            }
                            return;
                        }
                        96 if !self.inserted && self.shelves[self.active].carts.is_empty() => {
                            self.refusal = Some(slot_ui::Refusal::started(
                                self.born.elapsed().as_millis() as u64));
                            return;
                        }
                        // An app: Android starts it. No insert, no Recents.
                        96 if !self.inserted && self.selected_is_app() => {
                            let shelf = &self.shelves[self.active];
                            if let Some(id) = crate::apps::component(&shelf.carts[shelf.index]) {
                                *HANDOFF.lock().unwrap_or_else(|e| e.into_inner()) =
                                    Some(format!("APP\n{id}"));
                            }
                            return;
                        }
                        // A launcher shelf's game (PSP): another app plays it.
                        96 if !self.inserted && self.shelves[self.active].carts
                            .get(self.shelves[self.active].index)
                            .is_some_and(|cart| cart.platform.external()) => {
                            let cart = &self.shelves[self.active].carts[self.shelves[self.active].index];
                            // "<system>\n<uri>": Android picks the app (PSP -> PPSSPP, N64 -> Joey64, PS2 -> ARMSX2, SATURN -> YabaSanshiro 2, DREAMCAST -> Flycast).
                            let uri = cart.rom.to_string_lossy().into_owned();
                            let handoff = handoff_text(cart.platform, &uri);
                            *HANDOFF.lock().unwrap_or_else(|e| e.into_inner()) = Some(handoff);
                            return;
                        }
                        96 if !self.inserted && !self.shelves[self.active].carts.is_empty() => {
                            self.load_selected_emulation();
                            self.inserted = true;
                            let selected = &self.shelves[self.active].carts[self.shelves[self.active].index];
                            let uri = selected.rom.to_string_lossy();
                                        self.prepared_rom = None;
                            self.pending_game = None;
                            self.insert_started = Some(Instant::now());
                            self.a_down_at = self.insert_started;
                            self.fresh_launch = false;
                            if uri.starts_with("content://") {
                                let uri = uri.into_owned();
                                let platform = selected.platform;
                                *LAUNCH_CORE.lock().unwrap_or_else(|e| e.into_inner()) =
                                    PATHS.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
                                        .map(|(storage, _)| (uri.clone(),
                                            core_selection::selected_for(storage, &uri, platform)));
                                self.requested_uri = Some(uri.clone());
                                self.awaiting_game = true;
                                *REQUEST.lock().unwrap_or_else(|e| e.into_inner()) = Some(uri);
                            }
                            return;
                        }
                        97 => {
                            if self.inserted && self.progress > 0.0 {
                                self.eject_sound_armed = true;
                            }
                            self.inserted = false;
                            self.a_down_at = None;
                            self.fresh_launch = false;
                            self.awaiting_game = false;
                            self.prepared_rom = None;
                            self.pending_game = None;
                            self.requested_uri = None;
                                        *REQUEST.lock().unwrap_or_else(|e| e.into_inner()) = None;
                            return;
                        }
                        _ => {}
                    }
                }
                if code == 96 && !pressed {
                    if let Some(when) = self.a_down_at.take() {
                        self.fresh_launch = when.elapsed().as_millis() >= 400;
                    }
                    return;
                }
                let ms = self.born.elapsed().as_millis() as u64;
                if !self.inserted && pressed && matches!(code,19..=22) {
                    self.last_cart_navigation=Instant::now();
                }
                let shelf = &mut self.shelves[self.active];
                let before = shelf.index;
                match (code, pressed) {
                    (21, true) if !self.inserted => shelf.hold_left(ms),
                    (22, true) if !self.inserted => shelf.hold_right(ms),
                    (21, false) => shelf.release_left(),
                    (22, false) => shelf.release_right(),
                    (19, true) if !self.inserted => shelf.hold_up(ms),
                    (20, true) if !self.inserted => shelf.hold_down(ms),
                    (19, false) => shelf.release_up(),
                    (20, false) => shelf.release_down(),
                    _ => {}
                }
                let jumped= !self.inserted && pressed && (code==19 || code==20)
                    && shelf.index!=before;
                if jumped { self.show_selected_letter(); }
            }
        }
    }

    fn upload_clear_material(&mut self, key:(usize,usize), layers:[slot_ui::CartFace;3]) {
        let textures=if let Some(existing)=self.clear_material {
            for (tex,face) in existing.tex.iter().copied().zip(layers) {
                self.gpu.update_face(tex, &face);
            }
            existing.tex
        } else {
            layers.map(|face|self.gpu.create_face(&face))
        };
        self.clear_material=Some(ClearMaterial{key,tex:textures});
    }
    /// Whether the selected cart's lid can lift: not clear, or its clear
    /// layers are uploaded.
    fn picker_lid_ready(&self) -> bool {
        let shelf = &self.shelves[self.active];
        !shelf.carts.get(shelf.index).is_some_and(slot_ui::is_clear) || self.clear_layers().1.is_some()
    }

    /// A core picker held for a clear cart's lid opens once the lid is
    /// ready, or after PICKER_LID_WAIT_MS at worst (Siham 2026-11-09).
    fn start_waiting_picker(&mut self) {
        let now = self.born.elapsed().as_millis() as u64;
        let ready = self.picker_lid_ready();
        if let Some(picker) = self.picker.as_mut() {
            if picker.waiting() && (ready || picker.waited(now) >= PICKER_LID_WAIT_MS) {
                picker.start(now);
            }
        }
    }

    fn clear_layers(&self) -> ([Option<slot_gfx::TexId>;2],Option<slot_gfx::TexId>) {
        let selected=self.shelves.get(self.active).map(|s|(self.active,s.index));
        match (self.clear_material,selected) {
            (Some(layer),Some(key)) if layer.key==key =>
                ([Some(layer.tex[0]),Some(layer.tex[1])],Some(layer.tex[2])),
            _ => ([None,None],None),
        }
    }

    // Upstream Slot rasterizes its artwork on worker threads. Keep the same
    // separation on Android: no slow PNG decode/embossing on the GLES thread.
    // GPU texture uploads stay on their GL owner and are bounded per frame.
    /// A cart's label file changed: redraw its face on every shelf.
    fn reload_cart_label(&mut self, uri: &str) {
        for shelf in &mut self.shelves {
            for index in 0..shelf.carts.len() {
                if shelf.carts[index].rom.to_string_lossy() != uri { continue; }
                // The new label may be disc art where there was a box (or the
                // reverse): the cart then changes shape, and its texture is
                // redrawn at the new size (update_face resizes it).
                slot_ui::refresh_disc_shell(&mut shelf.carts[index]);
                shelf.refresh_body(index);
                if let Some(tex) = shelf.face(index) {
                    let face = cart_face_with_material(&shelf.carts[index], None);
                    self.gpu.update_face(tex, &face);
                }
            }
        }
    }

    /// An automatic label was saved for a cart (nativeLabelChanged). Cheap by
    /// design: nothing is decoded here. Every face of the cart (system shelf,
    /// Recents, Favorites) is marked stale and its queued or in-flight render
    /// is dropped; `prepare_visible` requests a fresh one on the render
    /// workers when the cart is wanted, and the result is uploaded into the
    /// same texture. This also covers a cart whose first face was still being
    /// drawn when the label landed (`reload_cart_label` skips a cart with no
    /// texture, and the in-flight face then stayed label-less).
    fn refresh_cart_label(&mut self, uri: &str) {
        let mut keys = Vec::new();
        for (sid, shelf) in self.shelves.iter_mut().enumerate() {
            for index in 0..shelf.carts.len() {
                if shelf.carts[index].rom.to_string_lossy() != uri { continue; }
                // The label may be disc art where there was a box: the cart
                // then changes shape (the redrawn face resizes its texture).
                slot_ui::refresh_disc_shell(&mut shelf.carts[index]);
                shelf.refresh_body(index);
                keys.push((sid, index));
            }
        }
        for key in keys {
            self.cart_render.invalidate_cart(key);
            if self.shelves[key.0].face(key.1).is_some() { self.stale_faces.insert(key); }
            if let Some(material) = self.clear_material.as_mut() {
                if material.key == key { material.key = (usize::MAX, usize::MAX); }
            }
        }
    }

    fn prepare_visible(&mut self) {
        // During scrolling cap uploads to one per frame and never work on
        // background disk tasks on the OpenGL thread.
        // A launch owns the CPU: an inserted cartridge stops the idle fill.
        let quiet=!self.inserted
            && self.last_cart_navigation.elapsed()>=CART_IDLE_GRACE
            && !self.shelves[self.active].is_scrolling()
            && matches!(self.overlay,ShelfOverlay::None);
        let limit=if quiet {2} else {1};
        let upload_started=Instant::now();
        for _ in 0..limit {
            if upload_started.elapsed()>=CART_GPU_UPLOAD_BUDGET {break}
            let Some(((shelf_id,index),face,layers))=self.cart_render.ready() else {break};
            let Some(shelf)=self.shelves.get(shelf_id) else {continue};
            if index>=shelf.carts.len(){continue}
            if let Some(layers)=layers {
                if shelf_id==self.active && index==shelf.index {
                    self.upload_clear_material((shelf_id,index),layers);
                }
            }
            if let Some(existing) = self.shelves[shelf_id].face(index) {
                // A face drawn before its label changed: the new one goes into
                // the same texture, so the old picture stays until then.
                if self.stale_faces.remove(&(shelf_id, index)) {
                    self.gpu.update_face(existing, &face);
                }
                continue
            }
            let texture = if self.texture_cache.len() >= CART_TEXTURE_CACHE_CAPACITY {
                // Pin selected +/- one cart from each nonempty shelf (up to
                // 15 across GBA/GB/GBC/Recents/Favorites). Preserve warm art
                // while the 96-face LRU bounds shared GPU memory.
                let victim = self.texture_cache.iter().position(|(sid, index, _)| {
                    self.shelves.get(*sid).is_none_or(|shelf|
                        shelf.carts.is_empty() || shelf.index.abs_diff(*index) > 1)
                }).unwrap_or(0);
                let (old_shelf, old_index, tex) = self.texture_cache
                    .remove(victim).expect("nonempty texture pool");
                if let Some(shelf) = self.shelves.get_mut(old_shelf) {
                    shelf.take_face(old_index);
                }
                self.stale_faces.remove(&(old_shelf, old_index));
                self.gpu.update_face(tex, &face);
                tex
            } else {
                self.gpu.create_face(&face)
            };
            self.shelves[shelf_id].set_face(index, texture);
            self.texture_cache.push_back((shelf_id, index, texture));
        }
        let shelf_id = self.active;
        let selected = self.shelves[shelf_id].index;
        // Priorities are recomputed every frame, so a rapid D-pad or L1/R1
        // turn promotes new visible carts ahead of stale background requests.
        // Order: selected, active +/-1, next/previous system, the rest.
        let mut priority: Vec<(usize,usize)> = selected_prefetch_entry(&self.shelves,shelf_id)
            .into_iter().collect();
        for delta in [-1isize,1] {
            let pos=(selected as isize+delta).rem_euclid(
                self.shelves[shelf_id].carts.len().max(1) as isize) as usize;
            if !self.shelves[shelf_id].carts.is_empty()
                && !priority.contains(&(shelf_id,pos)) {
                priority.push((shelf_id,pos));
            }
        }
        for direction in [1,-1] {
            let sid=next_nonempty_shelf(&self.shelves,shelf_id,direction);
            if sid!=shelf_id && !priority.contains(&(sid,self.shelves[sid].index)) {
                priority.push((sid,self.shelves[sid].index));
            }
        }
        for index in self.shelves[shelf_id].on_screen() {
            if !priority.contains(&(shelf_id,index)) {
                priority.push((shelf_id,index));
            }
        }
        for direction in [1,-1] {
            let sid=next_nonempty_shelf(&self.shelves,shelf_id,direction);
            if sid==shelf_id { continue; }
            let shelf=&self.shelves[sid];
            for delta in [-1isize,1] {
                let index=(shelf.index as isize+delta)
                    .rem_euclid(shelf.carts.len().max(1) as isize) as usize;
                if !priority.contains(&(sid,index)) {
                    priority.push((sid,index));
                }
            }
        }
        for (sid,shelf) in self.shelves.iter().enumerate() {
            if !shelf.carts.is_empty() && !priority.contains(&(sid,shelf.index)) {
                priority.push((sid,shelf.index));
            }
        }
        if quiet {
            // Fill the 160-entry LRU while idle, not while the D-pad is
            // moving. Active system first; other systems around their focus.
            for (sid,shelf) in self.shelves.iter().enumerate() {
                let radius=if sid==shelf_id {80} else {16};
                for index in shelf.around(radius) {
                    if priority.len()>=CART_IDLE_PREFETCH_CAP {break}
                    if !priority.contains(&(sid,index)) {priority.push((sid,index));}
                }
                if priority.len()>=CART_IDLE_PREFETCH_CAP {break}
            }
        }
        // Cart Studio's library page: the carts it shows come first.
        let mut cells = self.cart_library_cells();
        if !cells.is_empty() {
            let rest: Vec<(usize,usize)> = priority.into_iter().filter(|p| !cells.contains(p)).collect();
            cells.extend(rest);
            priority = cells;
        }
        self.cart_render.prioritize(&priority);
        for (sid, index) in priority {
            // Clear-cart composite is expensive: delay its three material
            // uploads until the carousel has settled.
            // The core picker lifts a clear cart's lid: its plastic without
            // the board is wanted at once, settled carousel or not.
            let wants_material=(quiet || self.picker.is_some()) && sid==self.active && index==selected &&
                self.shelves[sid].carts.get(index).is_some_and(slot_ui::is_clear) &&
                self.clear_material.map(|m|m.key)!=Some((sid,index));
            if self.shelves[sid].face(index).is_some() {
                if let Some(pos) = self.texture_cache.iter()
                    .position(|(s, i, _)| *s == sid && *i == index)
                {
                    if let Some(entry) = self.texture_cache.remove(pos) {
                        self.texture_cache.push_back(entry);
                    }
                }
                if !wants_material && !self.stale_faces.contains(&(sid, index)) {continue;}
            }
            // A freshly configured AVD has no ROMs yet. Skip the empty
            // shelf instead of indexing carts[0] and aborting the GL thread.
            let Some(cart) = self.shelves.get(sid).and_then(|shelf| shelf.carts.get(index))
            else { continue; };
            self.cart_render.request((sid, index), cart, wants_material);
        }
    }

    fn ensure_ra_service(&mut self) {
        if self.ra_signing_out || self.ra_service.is_some() { return; }
        let root = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .as_ref().map(|(root, _)| root.clone());
        if let Some(root) = root {
            // Explicit opt-in from the Android account login. Never start RA
            // until an actual private config exists.
            if root.join("Config/retroachievements.toml").is_file() {
                self.ra_service = Some(slot_achievements::Service::start(root));
            }
        }
    }

    fn prepare_game_core(&mut self, local: &str) {
        let paths = PATHS.lock().unwrap_or_else(|e| e.into_inner()).clone();
        if let Some((storage, library)) = paths {
            let uri = self.requested_uri.as_deref().unwrap_or_default();
            let platform = self.shelves[self.active].carts
                .get(self.shelves[self.active].index)
                .map_or(Platform::Gba, |cart|cart.platform);
            NO_CHEATS.store(matches!(platform, Platform::NeoGeo | Platform::Ngp | Platform::Ws), Ordering::Release);
            let mut core = core_selection::selected_for(&storage, uri, platform);
            if core == Core::Gambatte && crate::game::gambatte_cannot_run(Path::new(local)) {
                crate::game::log_launch_timing("MBC7 tilt cartridge: mGBA instead of Gambatte");
                core = Core::Mgba;
            }
            if core == Core::Gpsp && crate::game::gpsp_cannot_run(Path::new(local)) {
                crate::game::log_launch_timing("Sensor cartridge: mGBA instead of gpSP");
                core = Core::Mgba;
            }
            let core_file = library.join(format!("lib{}_libretro.so", core.as_str()));
            // First game still wakes RA if the asynchronous SAF scan has not run.
            // Perform this mutable operation BEFORE borrowing rom_stem.
            // GBA, GB and GBC use the verified per-console memory maps.
            self.ensure_ra_service();
            let cart_stem = self.shelves[self.active].carts
                .get(self.shelves[self.active].index)
                .map_or("", |cart| cart.stem.as_str());
            // Kotlin's launch asked `launch` just before: both sides save under that name.
            let rom_stem = crate::save_names::launched(
                &storage, core.as_str(), platform.dir_name(), self.requested_uri.as_deref().unwrap_or_default(), cart_stem);
            let rom_stem = rom_stem.as_str();
            let effective_settings = self.game_settings();
            crate::game::set_neogeo_bios(crate::game::NeoGeoBios {
                system: self.settings.neogeo_system,
                region: self.settings.neogeo_region,
            });
            crate::game::set_psx_pad(crate::game::PsxPad {
                dualshock: effective_settings.psx_dualshock,
                vibration: effective_settings.psx_vibration,
                card1: effective_settings.psx_card1.option(),
                card2: effective_settings.psx_card2.option(),
            });
            let ext = Path::new(local).extension().and_then(|e| e.to_str()).unwrap_or("");
            crate::game::log_launch_timing(&format!("Launch: {} game \"{rom_stem}.{ext}\" on {}",
                platform.name(), core.text()));
            let started = Instant::now();
            let resume_preference = NEXT_RESUME_MODE.swap(-1, Ordering::AcqRel);
            let wants_state = match resume_preference {
                0 => false, 1 => true,
                _ => effective_settings.eject_save && !self.fresh_launch,
            };
            match GameSession::open(Path::new(local), &core_file, &storage,
                core, platform, wants_state,
                rom_stem, effective_settings.gb_palettes.then(|| effective_settings.palette_name()),
                effective_settings.shader_for(platform)
                    .core_colour(effective_settings.colour_for(platform)),
                self.ra_service.as_ref()) {
                Ok(session) => {
                    self.link_identity = if platform == Platform::Gba {
                        crate::link_rom::identify(Path::new(local)).ok()
                    } else if platform.handheld() {
                        crate::link_rom::identify_gb(Path::new(local)).ok()
                    } else {
                        crate::link_rom::identify_home(Path::new(local)).ok()
                    };
                    self.link_mode_override = None;
                    // Create libretro on the same GL thread, but defer audio
                    // and CRT presentation until Slot's seated hold completes.
                    crate::game::log_launch_timing(&format!(
                        "Core prepared: {}ms loading, {}ms since A",
                        started.elapsed().as_millis(),
                        self.insert_started.map_or(0, |at| at.elapsed().as_millis())
                    ));
                    // Keep launch bookkeeping INSIDE the cartridge seated
                    // hold, not the first visible gameplay frame. Recording
                    // the selected game performs synchronous focus/Recents
                    // writes and can rebuild the carousel rack on the GL
                    // thread. That caused avoidable work right when the CRT
                    // first switched on. A failed core launch never reaches
                    // this point, so failed games are not recorded.
                    let cheats_on = session.cheats().len();
                    if cheats_on > 0 {
                        notify(Notice::flash(if cheats_on == 1 { "1 cheat on".into() }
                            else { format!("{cheats_on} cheats on") }));
                    }
                    self.pending_game = Some(session);
                    let recents_started = Instant::now();
                    self.record_recent();
                    crate::game::log_launch_timing(&format!(
                        "Recents staged during cartridge hold: {}ms",
                        recents_started.elapsed().as_millis()));
                }
                Err(error) => {
                    let cause = error.to_string();
                    log_error(&text::core_not_started(core.text(), &cause), &error);
                    let bios = if cause.contains("BIOS") { "bios" } else { "" };
                    show_shell_page(&["core", core.text(), bios]);
                    self.inserted = false;
                    self.requested_uri = None;
                }
            }
        } else {
            notify(text::no_rom_folder());
            self.inserted = false;
            self.requested_uri = None;
        }
    }

    /// A row label at `scale` (fit_scales), centred on the row.
    fn text_scaled(&self, index: usize, x: f32, y: f32, scale: f32,
                   alpha: f32, out: &mut Vec<Draw>) {
        let (tex, raw_w, raw_h) = self.menu_textures[index];
        if raw_w == 0 || raw_h == 0 { return; }
        let scale = scale.min((out_w() as f32 - 70.0) / raw_w as f32);
        out.push(Draw::Tex {
            x, y: y + raw_h as f32 * (0.79 - scale) / 2.0,
            w: raw_w as f32 * scale, h: raw_h as f32 * scale,
            tex, alpha,
        });
    }

    fn text_fit(&self, index: usize, x: f32, y: f32, max_w: f32,
                alpha: f32, out: &mut Vec<Draw>) {
        let (tex, raw_w, raw_h) = self.menu_textures[index];
        // Keep original Slot typography, but fit long settings labels without
        // horizontally stretching them or overflowing a 3:2 display.
        if raw_w == 0 || raw_h == 0 { return; }
        let scale = 0.79f32.min(max_w / raw_w as f32);
        out.push(Draw::Tex {
            x, y, w: raw_w as f32 * scale, h: raw_h as f32 * scale,
            tex, alpha,
        });
    }

    fn prepare_about(&mut self) {
        if self.about_texture.is_none() {
            let fields = StickerFields {
                battery: self.battery_percent, serial: "0000130", dirty_digit: '0',
            };
            // The KONKR keeps its own logos; every other handheld gets
            // slot.'s wordmark and its own name (Siham, 2026-11-04).
            let sticker = if is_konkr() {
                sticker_face_konkr(&fields)
            } else {
                let (name, model) = DEVICE_NAME.lock().unwrap_or_else(|e| e.into_inner()).clone();
                slot_ui::sticker_face_handheld(&fields, &name, &model)
            };
            self.about_texture = Some(self.gpu.create_face(&sticker));
        }
    }

    fn current_cart_platform(&self) -> Platform {
        self.shelves[self.active].carts
            .get(self.shelves[self.active].index)
            .map_or(Platform::Gba, |cart| cart.platform)
    }

    fn apply_video_geometry(&mut self) {
        let platform = self.current_cart_platform();
        if !platform.handheld() {
            let aspect = self.game.as_ref().map_or(4.0 / 3.0, GameSession::display_aspect);
            self.gpu.set_picture(slot_gfx::WHOLE_TEXTURE);
            self.gpu.set_game_source_rect(slot_gfx::WHOLE_TEXTURE);
            let frame = self.game.as_ref().map_or((256, 224), GameSession::frame_size);
            let mut fit = video_mode::home_fit(platform, self.video_mode, aspect,
                frame, panel_size());
            if let (Some(frac), slot_gfx::Fit::Aspect(a)) = (self.picture_inset, fit) {
                fit = slot_gfx::Fit::Inset(a, frac);
            }
            self.gpu.set_game_fit(fit);
            self.gpu.set_game_top(self.picture_top);
            self.apply_game_look();
            return;
        }
        self.gpu.set_game_fit(slot_gfx::Fit::Canvas);
        let (w, h) = platform.picture();
        let x = (slot_gfx::SRC_W - w) as f32 / (2 * slot_gfx::SRC_W) as f32;
        let y = (slot_gfx::SRC_H - h) as f32 / (2 * slot_gfx::SRC_H) as f32;
        let x2 = 1.0 - x;
        let y2 = 1.0 - y;
        self.gpu.set_picture([x, y, x2, y2]);
        if fitted_canvas() {
            // Off the 3:2 KONKR each size is laid out on the real panel.
            let panel = panel_size();
            let [px, py, pw, ph] = video_mode::picture_rect(platform, self.video_mode, panel);
            let py = if self.picture_top { 0.0 } else { py };
            let (sx, sy) = (slot_gfx::out_w() as f32 / panel.0 as f32,
                OUT_H as f32 / panel.1 as f32);
            self.gpu.set_game_area([px * sx, py * sy, pw * sx, ph * sy]);
            self.gpu.set_game_source_rect(video_mode::picture_source(platform));
        } else {
            self.gpu.set_game_area(slot_gfx::default_area());
            self.gpu.set_game_source_rect(video_mode::source_rect(platform, self.video_mode));
        }
        self.apply_game_look();
    }

    fn set_video_mode(&mut self, mode: VideoMode) {
        if self.video_mode == mode
            || (self.current_cart_platform() == Platform::Gba && !fitted_canvas()) {
            return;
        }
        self.video_mode = mode;
        self.apply_video_geometry();
        let name = self.shelves[self.active].carts
            .get(self.shelves[self.active].index)
            .map_or("", |cart| cart.stem.as_str());
        if let Some(root) = storage_root().as_deref() {
            if let Err(err) = video_mode::write_video_mode(root, name, mode) {
                set_error_message(text::screen_size(), &err);
            }
        }
    }

    /// Merge this ROM+core's optional visual/gameplay overrides on top of
    /// globally persisted Settings without mutating them or another ROM.
    fn game_settings(&self) -> crate::settings::Settings {
        let mut effective = self.settings.clone();
        match self.game_emulation {
            Some(profile) => profile.apply_visual_and_gameplay(&mut effective, self.current_cart_platform()),
            None if self.current_cart_platform() == Platform::Psx => effective.rewind = false,
            None => {}
        }
        effective
    }
    /// Frame Blending, LCD Effect and Dither Blending of the game played:
    /// its own when changed in game, else the system's (Siham 2026-11-10).
    /// Read every frame, so without cloning the settings.
    fn game_blending(&self, platform: Platform) -> crate::settings::Blending {
        self.game_emulation.and_then(|p| p.blending_override)
            .unwrap_or_else(|| self.settings.blending_for(platform))
    }
    fn game_lcd_effect(&self, platform: Platform) -> crate::settings::LcdEffect {
        if Settings::look_key(platform).is_none_or(|key| !lcd_key(key)) {
            return crate::settings::LcdEffect::Off;
        }
        self.game_emulation.and_then(|p| p.lcd_effect_override)
            .unwrap_or_else(|| self.settings.lcd_effect_for(platform))
    }
    fn game_dither(&self) -> bool {
        self.game_emulation.and_then(|p| p.dither_override)
            .unwrap_or(self.settings.dither_blend_md)
    }
    fn live_game_options(&self) -> LiveGameOptions {
        LiveGameOptions::from_profile(&self.settings, self.game_emulation, self.current_cart_platform())
    }
    fn game_shader(&self) -> crate::settings::Shader {
        self.game_settings().shader_for(self.current_cart_platform())
    }
    /// Re-reads the bundle's preset list when its folder changed.
    fn koko_refresh(&mut self) -> Option<PathBuf> {
        let root = koko_root();
        if root != self.koko_list_root {
            self.koko_list = root.as_deref()
                .and_then(|r| slot_gfx::koko_presets(r).ok()).unwrap_or_default();
            self.koko_page_rows = root.as_deref().map_or_else(Vec::new, PageRow::of_bundle);
            self.koko_list_root = root.clone();
        }
        root
    }
    /// The system's preset as an index into the list: its own pick, else the
    /// player's default, else TV NTSC, else the first. A stored id the bundle
    /// no longer has falls through.
    fn koko_index(&self, platform: Platform) -> usize {
        let at = |id: &str| self.koko_list.iter().position(|p| p.id == id);
        self.settings.koko_preset_for(platform).and_then(at)
            .or_else(|| self.settings.koko_default.as_deref().and_then(at))
            // Nothing picked yet: koko TV NTSC (Andrew, 2026-12-16), else the first.
            .or_else(|| at(KOKO_DEFAULT_PRESET))
            .unwrap_or(0)
    }
    /// The Shader row's text for preset `at`: the title without "koko ",
    /// upper-cased, shortened to the row.
    fn custom_row_text(&self, at: usize) -> Option<String> {
        let title = &self.koko_list.get(at)?.title;
        let name = title.strip_prefix("koko ").unwrap_or(title).to_uppercase();
        let caret = self.setting_carets[0].1;
        Some(fit_value_text(format!("Custom: {name}"), koko_value_room(caret)))
    }
    /// A value text that isn't in SETTING_VALUE_NAMES: the preset's name on a
    /// Shader row showing Custom. None without a bundle.
    fn setting_value_text(&self, key: usize) -> Option<String> {
        let platform = self.custom_shader_row(key)?;
        self.custom_row_text(self.koko_index(platform))
    }
    /// Makes the faces of setting_value_text before the rows are painted,
    /// again when the bundle or the screen width changes.
    fn prepare_koko_faces(&mut self) {
        let made_for = (self.koko_refresh(), out_w() as u32);
        if self.koko_faces_for.as_ref() == Some(&made_for) { return; }
        for at in 0..self.koko_list.len() {
            let Some(text) = self.custom_row_text(at) else { continue };
            let face = quick_value_face(&text, true);
            if let Some(slot) = self.koko_faces.get_mut(at) {
                self.gpu.update_face(slot.0, &face);
                (slot.1, slot.2) = (face.w, face.h);
            } else {
                self.koko_faces.push((self.gpu.create_face(&face), face.w, face.h));
            }
        }
        // Faces past the list's end stay for the next bundle; none are shown.
        self.koko_faces_for = Some(made_for);
    }
    fn koko_title(&mut self, platform: Platform) -> String {
        self.koko_refresh();
        self.koko_list.get(self.koko_index(platform)).map_or_else(|| "koko".to_string(), |p| p.title.clone())
    }
    /// Hands the system's koko preset to the compositor, or switches the
    /// chain off (with one message per launch) when no bundle is installed.
    fn apply_koko(&mut self) {
        let platform = self.current_cart_platform();
        let Some(root) = self.koko_refresh().filter(|_| !self.koko_list.is_empty()) else {
            self.gpu.set_koko(None);
            if !std::mem::replace(&mut self.koko_warned, true) {
                notify(text::no_custom_shaders());
            }
            return;
        };
        let preset = self.koko_list[self.koko_index(platform)].id.clone();
        let original_fps = self.game.as_ref().map_or(60.0, |g| g.fps as f32);
        // Curvature's values, then Shader Settings' (the game's own in game).
        let mut params = self.settings.koko_curve_params();
        params.extend(self.game_settings().koko_page_params(platform));
        self.gpu.set_koko(Some(slot_gfx::KokoSpec { root, preset, params, original_fps }));
    }
    /// L1 / R1 on a Shader row set to Custom: the next or previous koko
    /// preset of the system, wrapping.
    fn cycle_koko(&mut self, platform: Platform, next: bool) {
        self.koko_refresh();
        let n = self.koko_list.len();
        if n == 0 {
            notify(text::no_custom_shaders());
            return;
        }
        let at = self.koko_index(platform);
        let to = if next { (at + 1) % n } else { (at + n - 1) % n };
        let (id, title) = (self.koko_list[to].id.clone(), self.koko_list[to].title.clone());
        self.settings.set_koko_preset_for(platform, &id);
        self.persist_settings();
        if self.game.is_some() {
            self.apply_game_look();
            self.redraw_paused_game();
        }
        let tail = format!(" ({}/{n})", to + 1);
        let title = cut(&title, notify::LINE - 8 - tail.len());
        notify(Notice::flash(format!("Custom: {title}{tail}")).topic("shader"));
    }
    /// Y on a Custom Shader row: the preset shown there becomes the fallback
    /// for every system without a pick of its own. Picks are left alone.
    fn set_koko_default(&mut self, platform: Platform) {
        self.koko_refresh();
        if self.koko_list.is_empty() {
            notify(text::no_custom_shaders());
            return;
        }
        let preset = &self.koko_list[self.koko_index(platform)];
        let (id, title) = (preset.id.clone(), preset.title.clone());
        self.settings.koko_default = Some(id);
        self.persist_settings();
        notify(Notice::note("Default Custom preset").hint(cut(&title, notify::LINE))
            .topic("shader"));
    }
    /// The system of a Shader row that shows Custom, on the Systems pages or
    /// the in-game Screen page (the paused game's own shader).
    fn custom_shader_row(&self, key: usize) -> Option<Platform> {
        if !is_home_shader_key(key) { return None; }
        let (platform, shader) = if matches!(self.overlay, ShelfOverlay::PauseScreenSettings { .. }) {
            (self.current_cart_platform(), self.game_shader())
        } else {
            let platform = home_shader_platform(key)?;
            (platform, self.settings.shader_for(platform))
        };
        (shader == crate::settings::Shader::Custom).then_some(platform)
    }
    /// Logs the chain runner's events and tells the player when a preset
    /// could not be built.
    fn pump_koko_events(&mut self) {
        for event in self.gpu.take_koko_events() {
            let (level, line) = koko_event_line(&event);
            crate::debug_log::log(level, "shader", &line);
            if let slot_gfx::KokoEvent::Failed { preset, .. } = &event {
                let title = self.koko_list.iter().find(|p| &p.id == preset)
                    .map_or(preset.as_str(), |p| p.title.as_str());
                notify(text::preset_failed(title));
            }
        }
    }
    /// The game's shader and what it needs: Simpletex's paper, Dot
    /// Matrix's grain and the game's palette, the system's LCD Effect
    /// (with the accelerometer for Sunlight Shimmer).
    fn apply_game_look(&mut self) {
        use slot_gfx::ScreenEffect as E;
        let effect = self.game_effect();
        if matches!(effect, E::Simpletex | E::SimpletexGba) && !self.gpu.has_paper() {
            if let Some((size, rgba)) = shader_texture(PAPER_PNG) { self.gpu.set_paper(size, &rgba); }
        }
        if matches!(effect, E::DotMatrix | E::DotMatrixColour) {
            if !self.gpu.has_dot_background() {
                if let Some((size, rgba)) = shader_texture(DOT_MATRIX_PNG) {
                    self.gpu.set_dot_background(size, &rgba);
                }
            }
            self.gpu.set_dot_palette(dot_matrix_colours(&self.game_settings()));
        }
        self.gpu.set_screen_effect(effect);
        let custom = self.game_shader() == crate::settings::Shader::Custom;
        if custom { self.apply_koko(); } else { self.gpu.set_koko(None); }
        // The koko chain draws the CRT: no LCD Effect under it.
        let lcd = if custom { crate::settings::LcdEffect::Off }
            else { self.game_lcd_effect(self.current_cart_platform()) };
        self.gpu.set_lcd_effect(lcd.gpu());
        self.gpu.set_lcd_params(self.settings.lcd_params.shader());
        self.gpu.set_curvature(self.settings.curve());
        let sunlight = lcd == crate::settings::LcdEffect::Sunlight && self.game.is_some();
        if sunlight != self.tilt_on {
            self.tilt_on = sunlight;
            self.tilt.reset();
            self.gpu.set_light(0.5, 0.5);
            slot_retro::sensors::set_tilt_wanted(sunlight);
        }
    }
    fn game_effect(&self) -> slot_gfx::ScreenEffect {
        let effect = video_mode::screen_effect(self.game_shader(),
            self.current_cart_platform(), self.video_mode);
        // Off the KONKR Original Ratio is rarely a whole multiple of the
        // picture: keep every pixel the same size, as on the KONKR.
        let platform = self.current_cart_platform();
        let uneven = fitted_canvas() && self.video_mode != VideoMode::Stretch
            && !video_mode::whole_scale(platform,
                video_mode::picture_rect(platform, self.video_mode, panel_size()));
        if effect == slot_gfx::ScreenEffect::None && (uneven || !whole_game_scale(panel_size())) {
            slot_gfx::ScreenEffect::SharpBilinear
        } else { effect }
    }

    /// The game's own size choice (or its system's), as saved.
    fn chosen_video_mode(&self) -> VideoMode {
        let platform = self.current_cart_platform();
        let name = self.shelves[self.active].carts
            .get(self.shelves[self.active].index)
            .map_or("", |cart| cart.stem.as_str());
        PATHS.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
            .map_or(video_mode::default_mode(platform, panel_size()),
                |(root, _)| video_mode::video_mode_for(root, name, platform, panel_size()))
    }

    /// Per frame: LCD Effect edits reach Settings.json once they settle (a
    /// held arrow would otherwise write the file every 50 ms).
    fn tick_lcd_params(&mut self) {
        if let Some(since) = self.lcd_dirty_since {
            if !self.lcd_page_open() || since.elapsed() >= Duration::from_millis(700) {
                self.lcd_dirty_since = None;
                self.persist_settings();
            }
        }
    }
    fn lcd_page_open(&self) -> bool {
        matches!(self.overlay, ShelfOverlay::LcdEffect { page: Some(_), .. }
            | ShelfOverlay::KokoPage { .. })
    }
    /// New parameters for the GPU, and on the paused game behind the menu.
    fn push_lcd_params(&mut self) {
        self.gpu.set_lcd_params(self.settings.lcd_params.shader());
        if self.game.is_some() { self.redraw_paused_game(); }
    }

    /// The pages A opened: the Game Boys' LCD Effect, or the home
    /// consoles' Shader Settings (the even-scanline shaders).
    fn lcd_pages(&self, from: LcdFrom) -> &'static [LcdPage] {
        let platform = match from {
            LcdFrom::Systems { platform, .. } => platform,
            LcdFrom::Pause { .. } => self.current_cart_platform(),
        };
        if platform.handheld() || matches!(platform, Platform::Ngp | Platform::Ws) { &LcdPage::LCD }
        else { &LcdPage::SCAN }
    }

    /// A settings row whose A opens a parameter list: a Game Boy's LCD
    /// Effect, or a home console's Shader when its shader has settings
    /// (`in_game`: the paused game's own shader).
    fn adjust_key(&self, key: usize, in_game: bool) -> bool {
        if lcd_key(key) { return true; }
        let Some(platform) = home_shader_platform(key) else { return false };
        let shader = if in_game { self.game_shader() } else { self.settings.shader_for(platform) };
        shader.has_settings()
    }

    fn open_lcd(&mut self, from: LcdFrom) {
        self.lcd_preview = false;
        self.overlay = ShelfOverlay::LcdEffect { from, page: None, row: 0 };
    }

    /// Keys on the LCD Effect menus, on the shelf and in a paused game. The
    /// parameters are shared by the Game Boy systems.
    fn lcd_menu_key(&mut self, code: i32, pressed: bool) {
        let ShelfOverlay::LcdEffect { from, page, row } = self.overlay else { return };
        let in_game = matches!(from, LcdFrom::Pause { .. }) && self.game.is_some();
        if code == 100 {
            // Hold Y: only the chosen row stays, over the paused game.
            self.lcd_preview = pressed && in_game && page.is_some();
            return;
        }
        if !pressed { return; }
        let at = |page, row| ShelfOverlay::LcdEffect { from, page, row };
        match (page, code) {
            (_, 108) if !in_game => {
                self.lcd_preview = false;
                self.overlay = ShelfOverlay::None;
            }
            (None, 19 | 20) => {
                let rows = self.lcd_pages(from).len() + 1;
                self.overlay = at(None, move_menu_row(row, code, rows));
            }
            (None, 96) => match self.lcd_pages(from).get(row) {
                Some(&page) => {
                    self.overlay = at(Some(page), 0);
                    self.refresh_lcd_values();
                }
                None => {
                    let pages = self.lcd_pages(from);
                    self.settings.lcd_params.reset(pages);
                    self.lcd_dirty_since = None;
                    self.persist_settings();
                    self.push_lcd_params();
                    notify(Notice::flash(if pages == &LcdPage::LCD[..] {
                        "LCD Effect reset"
                    } else {
                        "Shader settings reset"
                    }));
                }
            },
            (None, 97) => {
                self.overlay = match from {
                    LcdFrom::Systems { platform, row } =>
                        ShelfOverlay::ScreenSystemSettings { platform, row },
                    LcdFrom::Pause { row } => ShelfOverlay::PauseScreenSettings { row },
                };
            }
            (Some(page), 19 | 20) => {
                self.overlay = at(Some(page), move_menu_row(row, code, page.fields().len()));
            }
            (Some(page), 21 | 22) => {
                let Some(&field) = page.fields().get(row) else { return };
                if field.step(&mut self.settings.lcd_params, code == 22) {
                    self.lcd_dirty_since = Some(Instant::now());
                    self.refresh_lcd_values();
                    self.push_lcd_params();
                }
            }
            (Some(page), 97) => {
                self.lcd_preview = false;
                self.overlay = at(None, page.row());
            }
            _ => {}
        }
    }

    /// Redraw the shown page's values into their faces.
    fn refresh_lcd_values(&mut self) {
        let ShelfOverlay::LcdEffect { page: Some(page), .. } = self.overlay else { return };
        for (slot, field) in self.lcd_value_faces.iter_mut().zip(page.fields()) {
            let face = quick_value_face(&field.text(&self.settings.lcd_params), true);
            self.gpu.update_face(slot.0, &face);
            *slot = (slot.0, face.w, face.h);
        }
    }

    /// Whether the game shows an LCD Effect (Pixel Transparency or Sunlight
    /// Shimmer): its own when changed in game, else its system's. Only the
    /// Game Boy family has one.
    fn lcd_effect_on(&self) -> bool {
        self.game_lcd_effect(self.current_cart_platform()) != crate::settings::LcdEffect::Off
    }

    /// The game back at its chosen size, with that size's banner. LCD
    /// Effects once held the game at Integer; since 2026-11-26 (Andrew)
    /// they run at any size, so this only restores a size an older build
    /// left forced.
    fn keep_lcd_integer(&mut self) {
        if self.game.is_none() { return; }
        let Some(wanted) = self.lcd_video_mode() else { return };
        self.video_mode = wanted;
        self.apply_video_geometry();
        let toast = self.video_mode_toast();
        self.hud.toast(toast, self.born.elapsed().as_millis() as u64);
        self.tell_hidden_bezel();
    }

    /// The size the game should switch to now that its LCD Effect is on
    /// (Integer) or off (the chosen size), if it isn't there already.
    fn lcd_video_mode(&self) -> Option<VideoMode> {
        let wanted = self.chosen_video_mode();
        // GBA on the KONKR has a single size (set_video_mode's rule).
        let single = self.current_cart_platform() == Platform::Gba && !fitted_canvas();
        (wanted != self.video_mode && !single).then_some(wanted)
    }

    /// The top banner naming the new screen size.
    /// One screen size up (Integer -> Original Ratio -> Stretch) or down,
    /// with its banner. GBA on the KONKR has a single size.
    /// The full-screen menu on show (a kind number), its selected row and
    /// its row count, for the selection bar. The count must be the page's
    /// own: a stale one puts the bar between rows.
    fn menu_cursor(&self) -> (u8, usize, usize) {
        match self.overlay {
            ShelfOverlay::Menu { row } => (1u8, row, MAIN_MENU_ROWS.len()),
            ShelfOverlay::Library { row } => (2u8, row, LIBRARY_ROWS.len()),
            ShelfOverlay::LibrarySaves { row } => (44u8, row, SAVES_ROWS.len()),
            ShelfOverlay::LibraryRomSync { row } => (45u8, row, ROM_SYNC_ROWS.len()),
            ShelfOverlay::GameMenu { row } => (3u8, row, pause_rows(
                self.game.as_ref().is_some_and(GameSession::linked),
                self.game.as_ref().is_some_and(GameSession::requires_relaunch)).len()),
            ShelfOverlay::EjectFailed { row } => (43u8, row, EJECT_FAILED_ROWS.len()),
            ShelfOverlay::PauseSettings { row } => (13u8, row, self.pause_settings_rows().len()),
            ShelfOverlay::PauseScreenSettings { row } =>
                (14u8, row, self.pause_screen_page_rows().len()),
            ShelfOverlay::PauseGameplaySettings { row } => (15u8, row, GAMEPLAY_KEYS.len()),
            ShelfOverlay::Multiplayer => (11u8, 0, 0usize),
            ShelfOverlay::Settings { row } => (4u8, row, SETTINGS_ROWS.len()),
            ShelfOverlay::ControlsSettings { .. } | ShelfOverlay::ControlsPort { .. }
            | ShelfOverlay::LayoutPorts { .. } | ShelfOverlay::LayoutPort { .. }
            | ShelfOverlay::Hotkeys { .. } | ShelfOverlay::Cheats { .. } =>
                self.controls_cursor().unwrap_or((0, 0, 0)),
            ShelfOverlay::GeneralSettings { row } =>
                (12u8, row, self.general_rows().len()),
            ShelfOverlay::About { row } => (17u8, row, 2usize),
            ShelfOverlay::InterfaceSettings { row } => (10u8, row, INTERFACE_ROWS.len()),
            ShelfOverlay::EmulationSettings { row } => (8u8, row, EMULATION_KEYS.len()),
            ShelfOverlay::PauseEmulationSettings { row } =>
                (9u8, row, self.pause_emulation_rows().len()),
            ShelfOverlay::PauseBfiSettings { row } => (42u8, row, BFI_ROWS.len()),
            ShelfOverlay::ScreenSettings { row } => (5u8, row, SYSTEM_ORDER.len()),
            ShelfOverlay::ScreenSystemSettings { platform,row } =>
                (16u8,row,self.shown_system_rows(platform).len()),
            ShelfOverlay::GameplaySettings { row } => (6u8, row, SHELF_GAMEPLAY_KEYS.len()),
            // Counted from the lists the pages draw (lcd_list, fields), so the
            // highlight bar stays on its row. Ids 40, 49 and 50+ are free
            // (42 is the Black Frames page).
            ShelfOverlay::LcdEffect { from, page: None, row } => {
                let pages = self.lcd_pages(from);
                (if pages == &LcdPage::LCD[..] { 40u8 } else { 49u8 }, row, lcd_list(pages).len())
            }
            ShelfOverlay::LcdEffect { page: Some(page), row, .. } =>
                (50u8 + page.index() as u8, row, page.fields().len()),
            ShelfOverlay::KokoPage { row, confirm, .. } => self.koko_page_cursor(row, confirm),
            ShelfOverlay::Shelves { .. } => self.controls_cursor().unwrap_or((0, 0, 0)),
            ShelfOverlay::CartStudio => (30u8, 0, 0),
            ShelfOverlay::CartLibrary => (31u8, 0, 0),
            ShelfOverlay::HexEntry => (32u8, 0, 0),
            _ => (0, 0, 0),
        }
    }

    /// Systems > Controls set L1 / R1 to Rewind / Fast Forward for the
    /// game playing (so L2 / R2 size the screen).
    fn shoulders_swapped(&self) -> bool {
        self.game.as_ref().is_some_and(|game| game.has_layouts()
            && game.shoulder_role() == Some(crate::controls::ShoulderRole::Rewind))
    }

    fn step_screen_size(&mut self, bigger: bool) {
        let square = self.square_pixels();
        let mode = if bigger { self.video_mode.bigger_on(square) } else { self.video_mode.smaller_on(square) };
        if mode == self.video_mode { return; }
        self.set_video_mode(mode);
        if self.video_mode != mode { return; }
        self.hud.toast(self.video_mode_toast(), self.born.elapsed().as_millis() as u64);
        self.tell_hidden_bezel();
    }

    fn video_mode_toast(&self) -> Toast {
        match self.video_mode.on(self.square_pixels()) {
            VideoMode::Actual => Toast::ScreenInteger,
            VideoMode::Aspect => Toast::ScreenRatio,
            VideoMode::Stretch => Toast::ScreenStretch,
            VideoMode::Fit => Toast::ScreenFit,
            VideoMode::Wide => Toast::ScreenWide,
        }
    }

    /// NES/SNES on a screen narrower than 4:3: five screen sizes.
    fn square_pixels(&self) -> bool {
        video_mode::square_pixels(self.current_cart_platform(), panel_size())
    }

    /// A short Android message when the chosen bezel can't frame this size.
    fn tell_hidden_bezel(&self) {
        if self.current_cart_platform() == Platform::Gba {return;}
        if !video_mode::bezel_offered(self.current_cart_platform(),panel_size()) {return;}
        let bezel=self.game_settings().bezel_for(self.current_cart_platform());
        if let Some(message)=video_mode::bezel_hidden_message(bezel,self.video_mode) {
            notify(Notice::note(message).topic("screen-size"));
        }
    }

    /// The home console's display aspect and frame size, for its overlay.
    fn home_shape(&self) -> (f32, (u32, u32)) {
        self.game.as_ref().map_or((4.0 / 3.0, (256, 224)),
            |session| (session.display_aspect(), session.frame_size()))
    }

    /// Native 3:2 KONKR: GBA fills the panel and has no overlay. GB/GBC
    /// keep the official 720x480 slot. bezel; every system has Watomsk's
    /// overlays, placed by video_mode::watomsk_fit for the real panel (the
    /// picture moves to the top when his logo goes under it). A bezel that
    /// can't frame the screen size is hidden, and the setting is kept.
    /// Returns the texture and the canvas rect it covers.
    fn game_bezel(&mut self) -> Option<(slot_gfx::TexId, [f32; 4])> {
        use crate::settings::Bezel;
        use video_mode::WatomskFit;
        let platform=self.current_cart_platform();
        // AUTO (Neo Geo Pocket, WonderSwan): the Color logo for a Color
        // game, the plain one otherwise (upstream 3.0).
        let colour=self.game.as_ref().is_some_and(GameSession::colour);
        let bezel=self.game_settings().bezel_for(platform).resolve(colour);
        let panel=panel_size();
        let fit=video_mode::watomsk_fit(bezel,platform,self.video_mode,panel,self.home_shape());
        let top=matches!(fit,Some(WatomskFit::Band(_)
            |WatomskFit::Strip(_)
            |WatomskFit::Own(slot_ui::own_overlay::Place::Band,_)));
        // The strip layout: the picture fits above the logo strip.
        let inset=match fit {
            Some(WatomskFit::Strip(f)) => Some(f.picture[3]/panel.1.max(1) as f32),
            _ => None,
        };
        if top!=self.picture_top || inset!=self.picture_inset {
            self.picture_top=top;
            self.picture_inset=inset;
            self.apply_video_geometry();
        }
        let whole=[0.0,0.0,slot_gfx::out_w() as f32,OUT_H as f32];
        let rect=|r: [f32; 4]| r.map(|v| v.round() as i32);
        let (key,rgba)=if bezel==Bezel::Default {
            if !video_mode::bezel_fits(bezel,self.video_mode) ||
                !matches!(platform,Platform::Gb|Platform::Gbc) {return None;}
            if !fitted_canvas() {
                let tex=if platform==Platform::Gb {self.gb_bezel_tex} else {self.gbc_bezel_tex};
                // Bezels frame the 3:2 game frame, wherever it sits.
                return Some((tex,slot_gfx::default_area()));
            }
            if !video_mode::bezel_has_room(bezel,platform,panel) {return None;}
            let window=video_mode::bezel_window(bezel,platform,panel);
            let key=(bezel,platform,panel,rect(window));
            if let Some((tex,fitted))=self.fitted_bezel {
                if fitted==key {return Some((tex,whole));}
            }
            use slot_ui::{bitmaps, fit_overlay::{fit_overlay, slot_bezel_sized}};
            let (master,mw,mh)=slot_ui::decode_png(bitmaps::bezel_master(platform==Platform::Gbc))?;
            (key,fit_overlay(&slot_bezel_sized(&master,(mw,mh)),panel,window))
        } else {
            let fit=fit?;
            let key=(bezel,platform,panel,rect(match fit {
                WatomskFit::Side(_,r)|WatomskFit::Band(r)|WatomskFit::Own(_,r)=>r,
                WatomskFit::Strip(f)=>f.picture,
            }));
            // On the KONKR the 3:2 game frame is the whole panel.
            let area=if fitted_canvas() {whole} else {slot_gfx::default_area()};
            if let Some((tex,fitted))=self.fitted_bezel {
                if fitted==key {return Some((tex,area));}
            }
            use slot_ui::{watomsk, own_overlay, fit_overlay::{fit_band, fit_overlay}};
            let rgba=match fit {
                WatomskFit::Side(shape,window)=>{
                    let side=watomsk::side(bezel.watomsk()?,shape)?;
                    fit_overlay(&side.art(),panel,window)
                }
                WatomskFit::Band(pic)=>{
                    let band=watomsk::band(bezel.watomsk()?)?;
                    fit_band(&band.art(),panel,pic)
                }
                // slot.'s own: drawn for the panel around the picture.
                WatomskFit::Own(place,pic)=>own_overlay::draw(bezel.own(colour)?,place,panel,pic)?,
                // A thin logo strip under a slightly smaller picture (an almost
                // 4:3 screen), in the chosen Band Colour.
                WatomskFit::Strip(f)=>{
                    let strip=watomsk::strip(bezel.watomsk()?)?;
                    watomsk::fit_strip(&strip,panel,&f,self.settings.band_rgb())
                }
            };
            let tex=self.bezel_texture(panel,&rgba);
            self.fitted_bezel=Some((tex,key));
            return Some((tex,area));
        };
        let tex=self.bezel_texture(panel,&rgba);
        self.fitted_bezel=Some((tex,key));
        Some((tex,whole))
    }

    fn bezel_texture(&mut self, panel: (u32, u32), rgba: &[u8]) -> slot_gfx::TexId {
        match self.fitted_bezel {
            Some((tex,_)) => { self.gpu.update_texture(tex,panel.0,panel.1,rgba); tex }
            None => self.gpu.create_texture(panel.0,panel.1,rgba),
        }
    }

    // The Bezel row shows only where an overlay can appear on this panel
    // (video_mode::bezel_offered): not GBA on the KONKR, not the Game Boys
    // on near-square screens, not NES/SNES on 4:3 or narrower.
    fn screen_rows(platform: Platform)-> &'static [usize] {
        Self::screen_rows_on(platform,panel_size())
    }
    fn screen_rows_on(platform: Platform, panel: (u32,u32))-> &'static [usize] {
        let bezel=video_mode::bezel_offered(platform,panel);
        match (platform,bezel) {
            (Platform::Gba,false)=>&[34,29],
            (Platform::Gba,true)=>&[34,29,90],
            (Platform::Gbc,false)=>&[88,29],
            (Platform::Gbc,true)=>&[88,29,90],
            // No Color Correction row: a Game Boy picture is its palette,
            // the cores correct only GBC/GBA colours (Siham, 2026-11-04).
            (Platform::Gb,false)=>&[89,36],
            (Platform::Gb,true)=>&[89,36,90],
            // NES sizes with L1/R1 in game: no Screen Size row (Siham
            // 2026-11-06); SNES and Mega Drive games use L/R themselves.
            (Platform::Nes | Platform::Fds,false)=>&[124],
            (Platform::Nes | Platform::Fds,true)=>&[124,90],
            (Platform::Snes|Platform::Md,false)=>&[120,124],
            (Platform::Snes|Platform::Md,true)=>&[120,124,90],
            (Platform::Psx | Platform::Tgcd,false)=>&[120,124],
            (Platform::Psx | Platform::Tgcd,true)=>&[120,124,90],
            // PSP games play in PPSSPP: nothing of slot.'s to set.
            // Neo Geo: a Shader row like the TurboGrafx-CD's, and Watomsk's
            // bezel where the screen leaves room (bezel_offered).
            (Platform::NeoGeo,false)=>&[120,124],
            (Platform::NeoGeo,true)=>&[120,124,90],
            // Neo Geo Pocket and WonderSwan: Screen Size and Shader, and
            // slot.'s own overlay where the screen leaves room; LCD Effect
            // and Frame Blending follow (look_rows).
            (Platform::Ngp | Platform::Ws,false)=>&[120,124],
            (Platform::Ngp | Platform::Ws,true)=>&[120,124,90],
            (Platform::Psp | Platform::N64 | Platform::Ps2 | Platform::Saturn | Platform::Dreamcast,_)=>&[],
        }
    }
    fn screen_keys(platform: Platform)-> &'static [usize] {
        Self::screen_keys_on(platform,panel_size())
    }
    fn screen_keys_on(platform: Platform, panel: (u32,u32))-> &'static [usize] {
        let bezel=video_mode::bezel_offered(platform,panel);
        match (platform,bezel) {
            (Platform::Gba,false)=>&[0,22],
            (Platform::Gba,true)=>&[0,22,25],
            (Platform::Gbc,false)=>&[21,23],
            (Platform::Gbc,true)=>&[21,23,26],
            (Platform::Gb,false)=>&[1,3],
            (Platform::Gb,true)=>&[1,3,27],
            (Platform::Nes | Platform::Fds,false)=>&[47],
            (Platform::Snes,false)=>&[SCREEN_SIZE_KEY,48],
            (Platform::Md,false)=>&[SCREEN_SIZE_KEY,49],
            (Platform::Nes | Platform::Fds,true)=>&[47,44],
            (Platform::Snes,true)=>&[SCREEN_SIZE_KEY,48,45],
            (Platform::Md,true)=>&[SCREEN_SIZE_KEY,49,46],
            (Platform::Psx,false)=>&[SCREEN_SIZE_KEY,70],
            (Platform::Psx,true)=>&[SCREEN_SIZE_KEY,70,72],
            (Platform::Tgcd,false)=>&[SCREEN_SIZE_KEY,73],
            (Platform::Tgcd,true)=>&[SCREEN_SIZE_KEY,73,75],
            (Platform::NeoGeo,false)=>&[SCREEN_SIZE_KEY,103],
            (Platform::NeoGeo,true)=>&[SCREEN_SIZE_KEY,103,105],
            (Platform::Ngp,false)=>&[SCREEN_SIZE_KEY,crate::settings::SHADER_NGP_KEY],
            (Platform::Ngp,true)=>&[SCREEN_SIZE_KEY,crate::settings::SHADER_NGP_KEY,crate::settings::BEZEL_NGP_KEY],
            (Platform::Ws,false)=>&[SCREEN_SIZE_KEY,crate::settings::SHADER_WS_KEY],
            (Platform::Ws,true)=>&[SCREEN_SIZE_KEY,crate::settings::SHADER_WS_KEY,crate::settings::BEZEL_WS_KEY],
            (Platform::Psp | Platform::N64 | Platform::Ps2 | Platform::Saturn | Platform::Dreamcast,_)=>&[],
        }
    }
    // Settings > Systems opens with the system's default core, then its
    // Screen Size, then the screen rows a paused game of that system also
    // shows. A system whose shape the panel already has (GBA on the KONKR)
    // offers neither Screen Size nor a bezel (Siham 2026-11-02).
    /// The rows after a system's own ones: LCD Effect (Game Boys) or
    /// Dither Blending (Mega Drive), then Frame Blending, as row labels
    /// and Settings keys.
    fn look_rows(platform: Platform) -> (Vec<usize>, Vec<usize>) {
        let mut rows = Vec::new();
        let mut keys = Vec::new();
        if let Some(key) = Settings::look_key(platform) {
            rows.push(if platform == Platform::Md { 132 } else { 131 });
            keys.push(key);
        }
        rows.push(126);
        keys.push(Settings::blending_key(platform));
        (rows, keys)
    }
    /// The Neo Geo Pocket's and WonderSwan's own core options, as row
    /// labels and Settings keys: Settings > Systems only (they take effect
    /// at once in a running game, and at the next start for Language).
    fn extra_rows(platform: Platform) -> (Vec<usize>, Vec<usize>) {
        use crate::settings::{NGP_LANGUAGE_KEY, WS_PALETTE_KEY, WS_LANGUAGE_KEY, WS_AUDIO_FILTER_KEY};
        match platform {
            Platform::Ngp => (vec![LANGUAGE_TEXT], vec![NGP_LANGUAGE_KEY]),
            Platform::Ws => (vec![WS_PALETTE_TEXT, LANGUAGE_TEXT, AUDIO_FILTER_TEXT],
                vec![WS_PALETTE_KEY, WS_LANGUAGE_KEY, WS_AUDIO_FILTER_KEY]),
            _ => (Vec::new(), Vec::new()),
        }
    }
    /// A system's page: its own rows, LCD Effect or Dither Blending, Frame
    /// Blending, the core's own options, then Controls (a page).
    fn system_page_rows(platform: Platform) -> Vec<usize> {
        let mut rows = Self::system_rows(platform).to_vec();
        rows.extend(Self::look_rows(platform).0);
        rows.extend(Self::extra_rows(platform).0);
        rows.push(125);
        rows
    }
    fn system_page_keys(platform: Platform) -> Vec<usize> {
        let mut keys = Self::system_keys(platform).to_vec();
        keys.extend(Self::look_rows(platform).1);
        keys.extend(Self::extra_rows(platform).1);
        keys.push(usize::MAX);
        keys
    }
    /// The in-game Screen page: its rows, then LCD Effect or Dither
    /// Blending, then Frame Blending.
    fn pause_screen_page_rows(&self) -> Vec<usize> {
        let mut rows = self.pause_screen_rows().to_vec();
        if self.shader_bends() || self.custom_curves() { rows.push(CURVE_ROW); }
        if self.koko_page_offered(self.game_shader()) { rows.push(KOKO_ROW_TEXT); }
        rows.extend(Self::look_rows(self.current_cart_platform()).0);
        rows
    }
    fn pause_screen_page_key(&self, row: usize) -> Option<usize> {
        let own = self.pause_screen_rows().len();
        let curve = usize::from(self.shader_bends() || self.custom_curves());
        if row < own { self.pause_screen_key(row) }
        else if row < own + curve {
            Some(if self.custom_curves() { crate::settings::KOKO_CURVE_KEY } else { CURVE_KEY })
        }
        else {
            let page = usize::from(self.koko_page_offered(self.game_shader()));
            if page == 1 && row == own + curve { return Some(KOKO_PAGE_KEY); }
            Self::look_rows(self.current_cart_platform()).1.get(row - own - curve - page).copied()
        }
    }
    /// The game's shader bends the picture (Curvature): CRT-Pi, GDV
    /// Trinitron, CRT Geom Deluxe, Fakelottes, and the even-scanline
    /// shaders (Shimmerless CRT, crt-1tap, crt-2tap; fork.38 drew their
    /// curve but left the row out).
    /// The Custom (koko) shader has its own Curvature row.
    fn custom_curves(&self) -> bool {
        self.game_shader() == crate::settings::Shader::Custom
    }
    fn shader_bends(&self) -> bool {
        self.game_shader().bends()
    }
    fn system_rows(platform: Platform)-> &'static [usize] {
        Self::system_rows_on(platform,panel_size())
    }
    fn system_rows_on(platform: Platform, panel: (u32,u32))-> &'static [usize] {
        let fits=video_mode::screen_fits(platform,panel);
        let bezel=video_mode::bezel_offered(platform,panel);
        match (platform,fits,bezel) {
            (Platform::Gba,true,_)=>&[118,34,29],
            (Platform::Gba,false,false)=>&[118,120,34,29],
            (Platform::Gba,false,true)=>&[118,120,34,29,90],
            (Platform::Gbc,true,_)=>&[118,88,29],
            (Platform::Gbc,false,false)=>&[118,120,88,29],
            (Platform::Gbc,false,true)=>&[118,120,88,29,90],
            (Platform::Gb,true,_)=>&[118,89,36],
            (Platform::Gb,false,false)=>&[118,120,89,36],
            (Platform::Gb,false,true)=>&[118,120,89,36,90],
            (Platform::Nes|Platform::Snes|Platform::Md,true,_)=>&[118,124],
            (Platform::Nes|Platform::Snes|Platform::Md,false,false)=>&[118,120,124],
            (Platform::Nes|Platform::Snes|Platform::Md,false,true)=>&[118,120,124,90],
            // One core: no Default Core row.
            (Platform::Psx | Platform::Tgcd,true,_)=>&[124],
            (Platform::Psx | Platform::Tgcd,false,false)=>&[120,124],
            (Platform::Psx | Platform::Tgcd,false,true)=>&[120,124,90],
            // The Disk System shares the NES's Shader, Bezel and Frame
            // Blending settings; its page has no Default Core row (the NES
            // page's is the NES's).
            (Platform::Fds,true,_)=>&[124],
            (Platform::Fds,false,false)=>&[120,124],
            (Platform::Fds,false,true)=>&[120,124,90],
            (Platform::NeoGeo,true,_)=>&[124,157,158],
            (Platform::NeoGeo,false,false)=>&[120,124,157,158],
            (Platform::NeoGeo,false,true)=>&[120,124,90,157,158],
            // The Neo Geo Pocket picks Beetle NeoPop or RACE; the WonderSwan
            // has one core. Bezel: slot.'s own overlays, where they fit.
            (Platform::Ngp,true,_)=>&[118,124],
            (Platform::Ngp,false,false)=>&[118,120,124],
            (Platform::Ngp,false,true)=>&[118,120,124,90],
            (Platform::Ws,true,_)=>&[124],
            (Platform::Ws,false,false)=>&[120,124],
            (Platform::Ws,false,true)=>&[120,124,90],
            (Platform::Psp | Platform::N64 | Platform::Ps2 | Platform::Saturn | Platform::Dreamcast,_,_)=>&[],
        }
    }
    fn system_keys(platform: Platform)-> &'static [usize] {
        Self::system_keys_on(platform,panel_size())
    }
    fn system_keys_on(platform: Platform, panel: (u32,u32))-> &'static [usize] {
        let fits=video_mode::screen_fits(platform,panel);
        let bezel=video_mode::bezel_offered(platform,panel);
        match (platform,fits,bezel) {
            (Platform::Gba,true,_)=>&[29,0,22],
            (Platform::Gba,false,false)=>&[29,SCREEN_SIZE_KEY,0,22],
            (Platform::Gba,false,true)=>&[29,SCREEN_SIZE_KEY,0,22,25],
            (Platform::Gbc,true,_)=>&[30,21,23],
            (Platform::Gbc,false,false)=>&[30,SCREEN_SIZE_KEY,21,23],
            (Platform::Gbc,false,true)=>&[30,SCREEN_SIZE_KEY,21,23,26],
            (Platform::Gb,true,_)=>&[31,1,3],
            (Platform::Gb,false,false)=>&[31,SCREEN_SIZE_KEY,1,3],
            (Platform::Gb,false,true)=>&[31,SCREEN_SIZE_KEY,1,3,27],
            (Platform::Nes,true,_)=>&[41,47],
            (Platform::Nes,false,false)=>&[41,SCREEN_SIZE_KEY,47],
            (Platform::Nes,false,true)=>&[41,SCREEN_SIZE_KEY,47,44],
            (Platform::Snes,true,_)=>&[42,48],
            (Platform::Snes,false,false)=>&[42,SCREEN_SIZE_KEY,48],
            (Platform::Snes,false,true)=>&[42,SCREEN_SIZE_KEY,48,45],
            (Platform::Md,true,_)=>&[43,49],
            (Platform::Md,false,false)=>&[43,SCREEN_SIZE_KEY,49],
            (Platform::Md,false,true)=>&[43,SCREEN_SIZE_KEY,49,46],
            (Platform::Psx,true,_)=>&[70],
            (Platform::Psx,false,false)=>&[SCREEN_SIZE_KEY,70],
            (Platform::Psx,false,true)=>&[SCREEN_SIZE_KEY,70,72],
            (Platform::Tgcd,true,_)=>&[73],
            (Platform::Tgcd,false,false)=>&[SCREEN_SIZE_KEY,73],
            (Platform::Tgcd,false,true)=>&[SCREEN_SIZE_KEY,73,75],
            (Platform::Fds,true,_)=>&[47],
            (Platform::Fds,false,false)=>&[SCREEN_SIZE_KEY,47],
            (Platform::Fds,false,true)=>&[SCREEN_SIZE_KEY,47,44],
            (Platform::NeoGeo,true,_)=>&[103,106,107],
            (Platform::NeoGeo,false,false)=>&[SCREEN_SIZE_KEY,103,106,107],
            (Platform::NeoGeo,false,true)=>&[SCREEN_SIZE_KEY,103,105,106,107],
            (Platform::Ngp,true,_)=>&[crate::settings::CORE_NGP_KEY,crate::settings::SHADER_NGP_KEY],
            (Platform::Ngp,false,false)=>&[crate::settings::CORE_NGP_KEY,SCREEN_SIZE_KEY,crate::settings::SHADER_NGP_KEY],
            (Platform::Ngp,false,true)=>&[crate::settings::CORE_NGP_KEY,SCREEN_SIZE_KEY,crate::settings::SHADER_NGP_KEY,crate::settings::BEZEL_NGP_KEY],
            (Platform::Ws,true,_)=>&[crate::settings::SHADER_WS_KEY],
            (Platform::Ws,false,false)=>&[SCREEN_SIZE_KEY,crate::settings::SHADER_WS_KEY],
            (Platform::Ws,false,true)=>&[SCREEN_SIZE_KEY,crate::settings::SHADER_WS_KEY,crate::settings::BEZEL_WS_KEY],
            (Platform::Psp | Platform::N64 | Platform::Ps2 | Platform::Saturn | Platform::Dreamcast,_,_)=>&[],
        }
    }
    fn core_key_platform(key:usize)->Option<Platform> {
        match key {
            29=>Some(Platform::Gba), 30=>Some(Platform::Gbc), 31=>Some(Platform::Gb),
            41=>Some(Platform::Nes), 42=>Some(Platform::Snes), 43=>Some(Platform::Md),
            crate::settings::CORE_NGP_KEY=>Some(Platform::Ngp),
            _=>None,
        }
    }
    fn load_default_cores(&mut self) {
        let paths=PATHS.lock().unwrap_or_else(|e| e.into_inner()).clone();
        if let Some((storage,_))=paths {
            self.default_cores=Platform::ALL.map(|platform| core_selection::default(&storage,platform));
            self.system_video_modes=Platform::ALL.map(|platform| video_mode::system_mode(&storage,platform,panel_size()));
        }
    }
    /// On the Systems page, an LCD Effect just turned on for a system whose
    /// Screen Size isn't Integer: its games will play at Integer.
    /// Settings > Systems' Screen Size: Integer, Original Ratio, Stretch.
    fn cycle_system_video_mode(&mut self, platform: Platform, right: bool) {
        let at=platform as usize;
        let now=self.system_video_modes[at];
        let square=video_mode::square_pixels(platform,panel_size());
        let mode=now.cycle_on(square, right);
        if mode==now { return; }
        let paths=PATHS.lock().unwrap_or_else(|e| e.into_inner()).clone();
        let Some((root,_))=paths else { return };
        match video_mode::write_system_mode(&root,platform,mode) {
            Ok(()) => self.system_video_modes[at]=mode,
            Err(err) => set_error_message(text::screen_size(), &err),
        }
    }
    /// The Default Core row swaps between the system's two cores.
    fn cycle_default_core(&mut self, platform: Platform) {
        let Some((storage,library))=PATHS.lock().unwrap_or_else(|e| e.into_inner()).clone()
            else { return };
        let at=platform as usize;
        let core=if self.default_cores[at]==Core::primary_for(platform) {
            Core::alternate_for(platform)
        } else { Core::primary_for(platform) };
        if !library.join(format!("lib{}_libretro.so", core.as_str())).is_file() {
            notify(text::core_missing(core.text()));
            return;
        }
        match core_selection::set_default(&storage,platform,core) {
            Ok(()) => self.default_cores[at]=core,
            Err(err) => set_error_message(text::default_core(), &err),
        }
    }
    /// The heading of Settings > Systems > <system>: the same face as its
    /// row in the Systems list (MENU_TEXT 121..=123 are NES, Super
    /// Nintendo, Mega Drive; 120 is "Screen Size").
    fn screen_title(platform:Platform)->usize {
        // The Disk System has no page of its own: the NES's.
        let platform=if platform==Platform::Fds {Platform::Nes} else {platform};
        SYSTEM_TITLES[SYSTEM_ORDER.iter().position(|p| *p==platform).unwrap_or(0)]
    }
    fn screen_submenu_platform(row:usize)->Platform {
        SYSTEM_ORDER.get(row).copied().unwrap_or(Platform::Gb)
    }

    fn pause_screen_rows(&self) -> &'static [usize] {
        // GB/GBC resize with L1/R1; GBA's shoulders belong to the game.
        let bezel=video_mode::bezel_offered(self.current_cart_platform(),panel_size());
        if self.current_cart_platform()==Platform::Gba && fitted_canvas() {
            return if bezel {&[34,29,120,90]} else {&[34,29,120]};
        }
        if self.current_cart_platform()==Platform::Gb &&
            !self.game.as_ref().is_some_and(GameSession::can_change_gb_palette) {
            if bezel {&[89,90]} else {&[89]}
        } else {
            Self::screen_rows(self.current_cart_platform())
        }
    }
    fn pause_screen_key(&self,row:usize)->Option<usize> {
        if self.current_cart_platform()==Platform::Gba && fitted_canvas() {
            return [0,22,SCREEN_SIZE_KEY,25].get(row).copied();
        }
        if self.current_cart_platform()==Platform::Gb &&
            !self.game.as_ref().is_some_and(GameSession::can_change_gb_palette) {
            [1,27].get(row).copied()
        } else {
            Self::screen_keys(self.current_cart_platform()).get(row).copied()
        }
    }
    fn pause_emulation_rows(&self) -> &'static [usize] {
        if self.game.as_ref().is_some_and(GameSession::solar) {
            &[51,52,55,119]
        } else if self.game.as_ref().is_some_and(GameSession::motion) {
            &[51,52,55,SENSITIVITY_TEXT]
        } else {
            &[51,52,55]
        }
    }
    fn pause_settings_rows(&self) -> Vec<usize> {
        if self.game.as_ref().is_some_and(GameSession::linked) {
            // Display-only settings cannot alter GBA Link/RFU state.
            vec![32]
        } else {
            // A multi-disc game: Change Disc puts the next one in. An FDS
            // game: Next Disk Side, and Switch Disk with two disks. A panel
            // fast enough for Black Frame Insertion: its page.
            let mut rows = vec![32,33,49,125,57];
            if self.game.as_ref().is_some_and(|game| game.disc_count() > 1) { rows.push(137); }
            if let Some(drive) = self.game.as_ref().and_then(GameSession::fds_drive) {
                rows.push(NEXT_DISK_SIDE_TEXT);
                if drive.multi_disk() { rows.push(SWITCH_DISK_TEXT); }
            }
            if self.bfi_offered() { rows.push(138); }
            rows
        }
    }

    /// Whether this game could run with Black Frame Insertion: the panel's
    /// fastest refresh is at least twice its frame rate.
    fn bfi_offered(&self) -> bool {
        let Some(game) = self.game.as_ref() else { return false };
        if game.linked() { return false; }
        let fastest = f64::from(MAX_REFRESH_MILLIHZ.load(Ordering::Acquire)
            .max(DISPLAY_REFRESH_MILLIHZ.load(Ordering::Acquire))) / 1000.0;
        bfi_refreshes(fastest, game.fps).is_some()
    }

    /// FDS Next Disk Side / Switch Disk: the game resumes while slot.
    /// presses the core's disk buttons for it (up to about 1.7 seconds).
    fn change_disk(&mut self, switch: bool) {
        use crate::fds_disk::DiskAction;
        let action = if switch { DiskAction::SwitchDisk } else { DiskAction::NextSide };
        if self.game.as_mut().is_some_and(|game| game.change_disk(action)) {
            notify(Notice::flash(action.message().trim_end_matches('.')).topic("disc"));
            self.overlay = ShelfOverlay::None;
        } else {
            notify(text::change_disk());
        }
    }

    /// Change Disc: the next disc goes in and the game resumes on it.
    fn change_disc(&mut self) {
        match self.game.as_mut().and_then(GameSession::next_disc) {
            Some((disc, of)) => {
                notify(Notice::flash(format!("Disc {disc} of {of}")).topic("disc"));
                self.overlay = ShelfOverlay::None;
            }
            None => notify(text::change_disc()),
        }
    }

    /// The Frame Delay to apply in this callback: only while a solo game
    /// runs at 1x in RETROARCH mode with the display clocking the core.
    fn frame_delay_wanted(&self, vsync_frame_ns: i64) -> Option<i64> {
        let session = self.game.as_ref()?;
        let display_hz = f64::from(DISPLAY_REFRESH_MILLIHZ.load(Ordering::Acquire)) / 1000.0;
        let clocked = vsync_frame_ns > 0
            && matches!(self.overlay, ShelfOverlay::None)
            && !self.exiting_screen && !self.rewind_held
            && !self.ff_held && !self.ff_latched && !session.linked()
            && !RA_SWAP_LOOP.load(Ordering::Acquire)
            && crate::ra_sync::display_can_clock_core(display_hz, session.fps);
        clocked.then(|| self.frame_delay.delay_ns())
    }

    /// Called once the frame is drawn: feeds this callback's cost (VSync to
    /// now, minus the delay) back into the automatic Frame Delay.
    fn observe_frame_delay(&mut self, vsync_frame_ns: i64) {
        let Some(delay) = self.frame_delay_used_ns.take() else { return };
        let reported = f64::from(DISPLAY_REFRESH_MILLIHZ.load(Ordering::Acquire)) / 1000.0;
        if !(reported > 0.0) { return; }
        let period = (1e9 / self.ra_sync_steps.display_hz(reported)) as i64;
        let cost = crate::ra_sync::monotonic_ns() - vsync_frame_ns - delay;
        self.frame_delay.observe_frame(cost, period);
    }

    /// This game's own profile, else a new one from Settings. Geolith costs
    /// about ten times FinalBurn Neo, and run-ahead replays frames: a Neo Geo
    /// game's new profile starts with it off, so editing any other in-game
    /// option (which saves the profile) doesn't turn it back on.
    fn game_profile_base(&self) -> EmulationProfile {
        self.game_emulation.unwrap_or_else(|| {
            let mut profile = EmulationProfile::from_settings(&self.settings);
            if self.game.as_ref().is_some_and(|g| g.core_kind() == Core::Geolith) {
                profile.run_ahead_frames = 0;
            }
            profile
        })
    }
    fn current_emulation(&self) -> EmulationProfile {
        let mut profile = self.game_profile_base();
        // Legacy per-cart profiles inherit global Show Stats. Newly
        // customized profiles can override it explicitly per cartridge.
        profile.show_fps = profile.show_fps_override.unwrap_or(self.settings.show_fps);
        // Only gpSP needs the private mixer snapshot ABI. If an unexpected
        // unpatched core is loaded, do not run speculative frames with audio
        // corruption; preserve the user's requested profile on disk.
        if self.game.as_ref().is_some_and(|game| !game.runahead_supported()) {
            profile.run_ahead_frames = 0;
        }
        profile
    }
    fn selected_emulation_core(&self) -> Core {
        // GB/GBC never invoke gpSP, nor GBA Gambatte, even if a stale core
        // preference exists.
        // A running game names its own core (MBC7 carts run on mGBA).
        if let Some(game) = self.game.as_ref() { return game.core_kind(); }
        let platform = self.current_cart_platform();
        let Some(uri) = self.selected_rom_uri() else { return Core::default_for(platform); };
        PATHS.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
            .map(|(root, _)| core_selection::selected_for(root, &uri, platform))
            .unwrap_or_else(|| Core::default_for(platform))
    }
    /// The selected game's URI. None for an app: it has no saves, core,
    /// star or history.
    fn selected_rom_uri(&self) -> Option<String> {
        self.shelves.get(self.active)?.carts
            .get(self.shelves[self.active].index)
            .filter(|cart| !crate::apps::is_app(cart))
            .map(|cart| cart.rom.to_string_lossy().into_owned())
    }
    fn load_selected_emulation(&mut self) {
        let uri = self.selected_rom_uri();
        let core = self.selected_emulation_core();
        self.game_emulation = uri.as_deref().and_then(|uri| {
            PATHS.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
                .and_then(|(root, _)| EmulationProfile::load(root, uri, core))
        });
    }
    /// The in-game Screen page previews a look option the core draws itself
    /// at once: the paused game redrawn, the game not moved (Siham
    /// 2026-11-06).
    fn redraw_paused_game(&mut self) {
        let platform = self.current_cart_platform();
        let blending = self.game_blending(platform);
        let dither = platform == Platform::Md && self.game_dither();
        let Some(session) = self.game.as_mut() else { return };
        session.set_frame_blending(blending);
        if !session.redraw_paused() { return; }
        if session.frame_size() == (slot_retro::GBA_W, slot_retro::GBA_H)
            && session.display_aspect() <= 0.0 {
            self.gpu.upload_game_redraw(session.frame());
        } else {
            let size = session.frame_size();
            let picture = self.frame_blend.apply(session.slot_blending(), session.frame(), size);
            let picture = if dither { self.dither_blend.apply(picture, size) } else { picture };
            self.gpu.upload_game_sized_redraw(picture, size);
        }
    }

    fn change_game_screen_or_gameplay(&mut self, key: usize, right: bool) {
        if key == SCREEN_SIZE_KEY {
            let square = self.square_pixels();
            let mode = self.video_mode.cycle_on(square, right);
            if mode != self.video_mode {
                self.set_video_mode(mode);
            }
            return;
        }
        let Some(uri)=self.selected_rom_uri() else { return };
        let core=self.selected_emulation_core();
        let platform=self.current_cart_platform();
        if key == 2 && self.game_settings().shader_for(platform).includes_gba_color() {
            // These two RetroArch presets bake GBA Color into the shader.
            // Never silently toggle an option that cannot affect the picture.
            notify(text::color_in_shader());
            return;
        }
        let linked=self.game.as_ref().is_some_and(GameSession::linked);
        let relaunch=self.game.as_ref().is_some_and(GameSession::requires_relaunch);
        // Shader and color-correction are display-only and safe while linked;
        // never change input, save states, emulation speed or rewind in Link.
        if relaunch || (linked && !matches!(key,0|1|2|21|22|23|24|25|26|27|44|45|46|47|48|49|60..=69|72|75|105)) {
            notify(text::not_during_multiplayer());
            return;
        }
        // This method is only called from the paused game, not the carousel.
        let mut profile=self.game_profile_base();
        // The per-game profile keeps only Palette ON/OFF; which palette is
        // the shared choice, exactly as the in-game SELECT shortcut keeps it.
        let palette = (key==3).then(|| {
            let mut view=self.game_settings();
            view.change(3,right);
            view.gb_palette
        });
        if !profile.change_visual_and_gameplay(&self.settings,platform,key,right) { return; }
        if let Some(index)=palette {
            if self.settings.gb_palette!=index {
                self.settings.gb_palette=index;
                self.persist_settings();
            }
        }
        if let Some(root) = storage_root().as_deref() {
            if let Err(error)=profile.save(root,&uri,core) {
                set_error_message(text::game_settings(), &error);
                return;
            }
        } else { return; }
        self.game_emulation=Some(profile);
        if matches!(key,26|27|crate::settings::BEZEL_NGP_KEY|crate::settings::BEZEL_WS_KEY) {self.tell_hidden_bezel();}
        let view=self.game_settings();
        if game_look_key(key) {
            self.apply_game_look();
        }
        // This game's LCD Effect holds it at Integer, or gives its size back.
        if lcd_key(key) { self.keep_lcd_integer(); }
        // A shader change can switch to/from a preset with its own GBA Color.
        // Recompute core colour here as well as when the correction toggle moves.
        if matches!(key,0|1|21|2|22|23|24) {
            if let Some(session)=self.game.as_mut() {
                session.set_colour_correction(view.shader_for(platform)
                    .core_colour(view.colour_for(platform)));
            }
        }
        if key==3 {
            if let Some(session)=self.game.as_mut() {
                session.set_gb_palette_mode(view.gb_palettes,view.palette_name());
            }
        }
        if key==5 {
            FF_AUDIO_ENABLED.store(view.ff_sound,Ordering::Release);
            AUDIO.lock().unwrap_or_else(|e|e.into_inner()).clear();
        }
        // No stale FF, rewind or frame debt after an option changes.
        if (4..=9).contains(&key) { self.reset_time_controls(); }
    }

    fn change_game_emulation(&mut self, key: usize, right: bool) {
        if self.game.as_ref().is_some_and(|game|game.linked() || game.requires_relaunch()) {
            // In a linked session, do not alter the effective frame cadence
            // or speculative time travel. Keep the current session in sync.
            notify(text::not_during_multiplayer());
            return;
        }
        if key == 12 && self.game.as_ref().is_some_and(|game|
            game.sma4_runahead_blocked()) {
            notify(Notice::note("Run-Ahead is off for this game").hint("It protects the save"));
            return;
        }
        if key == 12 && self.game.as_ref().is_some_and(|game|
            game.mgba_flash_runahead_blocked()) {
            notify(Notice::note("Run-Ahead is off with mGBA here").hint("It protects the save"));
            return;
        }
        if key == 12 && self.game.as_ref().is_some_and(|game|
            !game.runahead_supported()) {
            notify(Notice::note("No Run-Ahead for this game"));
            return;
        }
        let Some(uri) = self.selected_rom_uri() else { return; };
        let core = self.selected_emulation_core();
        // Edit the persisted intent, not the safety-clamped effective profile.
        // A core that temporarily disables speculative frames must not erase
        // saved Run-Ahead preference when we change Show Stats / pacing.
        let mut profile = self.game_profile_base();
        profile.show_fps = profile.show_fps_override.unwrap_or(self.settings.show_fps);
        if !profile.change(key, right) { return; }
        if let Some(root) = storage_root().as_deref() {
            if let Err(error) = profile.save(root, &uri, core) {
                set_error_message(text::game_settings(), &error);
                return;
            }
        } else { return; }
        self.game_emulation = Some(profile);
        // Avoid reinterpreting a frame debt accumulated under the previous
        // timing policy, and discard any prior predictive video/audio frame.
        // The core stays alive; edits take effect on the first resumed frame.
        self.game_accum = 0.0;
        self.ra_clock.reset();
        self.ra_sync_steps.reset();
        self.frame_delay.reset();
        AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
    }
    fn sun_top(&self) -> u8 {
        self.game.as_ref().map_or(10, |game| game.sun_top())
    }
    fn change_game_sun(&mut self, right: bool) {
        if self.game.as_ref().is_some_and(|game|game.linked() || game.requires_relaunch()) {
            notify(text::not_during_multiplayer());
            return;
        }
        let Some(uri) = self.selected_rom_uri() else { return; };
        let core = self.selected_emulation_core();
        let mut profile = self.game_profile_base();
        profile.change_sun(light_sensor(), self.sun_top(), right);
        self.save_game_sun(profile, &uri, core);
    }
    /// L3 / R3 (and SELECT + L2 / R2) in a solar game, as mGBA's own R3
    /// brighten / L3 darken: one step of the same round as the menu,
    /// 0 … top, SENSOR, AUTO, 0.
    fn nudge_sun(&mut self, brighter: bool) {
        if self.game.as_ref().is_some_and(|game|game.linked() || game.requires_relaunch()) {
            return;
        }
        let Some(uri) = self.selected_rom_uri() else { return; };
        let core = self.selected_emulation_core();
        let mut profile = self.game_profile_base();
        let time = self.born.elapsed().as_millis() as u64;
        profile.change_sun(light_sensor(), self.sun_top(), brighter);
        // The same banner as State Saved or a shader change.
        self.hud.toast(match profile.sun(light_sensor(), self.sun_top()) {
            crate::emulation::SUN_SENSOR => Toast::SunSensor,
            crate::emulation::SUN_AUTO => Toast::SunAuto,
            sun => Toast::Sun(sun),
        }, time);
        self.save_game_sun(profile, &uri, core);
    }
    /// Frame Pacing to Native: the system default, and this game's own
    /// setting when it has one (Black Frame Insertion needs it).
    fn force_native_pacing(&mut self) {
        self.settings.responsive_loop = false;
        if let Some(mut profile) = self.game_emulation.filter(|p| p.responsive_loop) {
            profile.responsive_loop = false;
            let uri = self.selected_rom_uri();
            let core = self.selected_emulation_core();
            if let (Some(uri), Some((root, _))) = (uri,
                PATHS.lock().unwrap_or_else(|e| e.into_inner()).as_ref())
            {
                if let Err(error) = profile.save(root, &uri, core) {
                    set_error_message(text::game_settings(), &error);
                    return;
                }
            }
            self.game_emulation = Some(profile);
        }
    }

    fn change_game_motion(&mut self, up: bool) {
        let Some(uri) = self.selected_rom_uri() else { return; };
        let core = self.selected_emulation_core();
        let mut profile = self.game_profile_base();
        profile.change_motion(up);
        self.save_game_motion(profile, &uri, core);
    }
    /// L3 / R3 (and SELECT + L2 / R2) in a tilt or gyro game, as for
    /// Boktai's sun: one step of its sensitivity, with the banner.
    fn nudge_motion(&mut self, up: bool) {
        let Some(uri) = self.selected_rom_uri() else { return; };
        let core = self.selected_emulation_core();
        let mut profile = self.game_profile_base();
        let time = self.born.elapsed().as_millis() as u64;
        profile.change_motion(up);
        self.hud.toast(Toast::Motion(profile.motion()), time);
        self.save_game_motion(profile, &uri, core);
    }
    fn save_game_motion(&mut self, profile: EmulationProfile, uri: &str, core: Core) {
        if let Some(root) = storage_root().as_deref() {
            if let Err(error) = profile.save(root, uri, core) {
                set_error_message(text::game_settings(), &error);
                return;
            }
        } else { return; }
        self.game_emulation = Some(profile);
        apply_motion(self.game.as_ref(), profile.motion());
    }
    fn save_game_sun(&mut self, profile: EmulationProfile, uri: &str, core: Core) {
        if let Some(root) = storage_root().as_deref() {
            if let Err(error) = profile.save(root, uri, core) {
                set_error_message(text::game_settings(), &error);
                return;
            }
        } else { return; }
        self.game_emulation = Some(profile);
        if let Some(session) = self.game.as_mut() {
            session.set_sun(profile.sun(light_sensor(), session.sun_top()));
        }
    }
    fn reset_game_emulation(&mut self) {
        if self.game.as_ref().is_some_and(|game|game.linked() || game.requires_relaunch()) {
            notify(text::not_during_multiplayer());
            return;
        }
        let Some(uri) = self.selected_rom_uri() else { return; };
        let core = self.selected_emulation_core();
        if let Some(root) = storage_root().as_deref() {
            if let Err(error) = EmulationProfile::clear(root, &uri, core) {
                set_error_message(text::reset_game_settings(), &error);
                return;
            }
        } else { return; }
        self.game_emulation = None;
        if let Some(session) = self.game.as_mut() {
            session.set_sun(crate::emulation::default_sun(light_sensor()));
        }
        apply_motion(self.game.as_ref(), crate::emulation::MOTION_DEFAULT);
        let globals=self.game_settings();
        let platform=self.current_cart_platform();
        self.apply_game_look();
        if let Some(session)=self.game.as_mut() {
            session.set_colour_correction(globals.shader_for(platform)
                .core_colour(globals.colour_for(platform)));
            session.set_gb_palette_mode(globals.gb_palettes,globals.palette_name());
        }
        FF_AUDIO_ENABLED.store(globals.ff_sound,Ordering::Release);
        self.reset_time_controls();
        AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
    }
    /// Settings > Reset to Fresh Install. The new settings are saved before
    /// Android restarts slot. (UI action 52), which loads them like a fresh
    /// start: the wallpaper, shaders, cores and sizes all come up anew.
    fn reset_to_fresh_install(&mut self) {
        if self.game.is_some() {
            return;
        }
        let Some(root) = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .as_ref().map(|(root, _)| root.clone()) else { return };
        match Settings::reset_to_fresh_install(&root, this_device(panel_size()), &self.settings) {
            Ok(fresh) => {
                self.settings = fresh;
                UI_ACTION.lock().unwrap_or_else(|e| e.into_inner()).push_back(52);
            }
            Err(error) => set_error_message(text::reset_settings(), &error),
        }
    }
    fn persist_settings(&self) {
        crate::debug_log::set_enabled(self.settings.debug_log);
        crate::settings::CoreExtras::store(&self.settings);
        if let Some(root) = storage_root().as_deref() {
            if let Err(error) = self.settings.save(root) {
                set_error_message(text::settings(), &error);
            }
        }
    }

    fn reload_wallpaper(&mut self, root: Option<&Path>) {
        let (image, personal) = wallpaper_pixels(root, &self.settings.wallpaper);
        self.wallpaper_personal = personal;
        if let Some(rgba) = image {
            self.wallpaper_texture = Some(if let Some(tex) = self.wallpaper_texture {
                self.gpu.update_texture(tex, slot_ui::native_w(), slot_ui::native_h(), &rgba);
                tex
            } else {
                self.gpu.create_texture(slot_ui::native_w(), slot_ui::native_h(), &rgba)
            });
        }
        // None deliberately leaves the texture allocated for quick reactivation
        // but never draws it, avoiding repeated GL allocations on toggling.
        self.reload_shelf_wallpapers(root);
    }

    fn refresh_wallpaper_name(&mut self) {
        let crate::settings::WallpaperPick::File(_) = &self.settings.wallpaper
            else { return };
        let name = self.settings.wallpaper.label();
        let short: String = name.chars().take(18).collect();
        let face = quick_value_face(&short, true);
        self.wallpaper_name_face = Some(
            if let Some((tex, _, _)) = self.wallpaper_name_face {
                self.gpu.update_face(tex, &face);
                (tex, face.w, face.h)
            } else {
                (self.gpu.create_face(&face), face.w, face.h)
            });
    }

    fn cycle_wallpaper(&mut self, right: bool) {
        let root = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .as_ref().map(|(root,_)|root.clone());
        let Some(root) = root.as_deref() else { return };
        self.settings.wallpaper = self.settings.wallpaper.step(root, right);
        self.reload_wallpaper(Some(root));
        self.refresh_wallpaper_name();
        self.persist_settings();
    }

    fn recents_root() -> Option<PathBuf> {
        storage_root()
    }
    fn persist_focus_if_idle(&mut self) {
        // Before the library arrives the engine stands on APPS only because
        // nothing else is there: never save that over the game last chosen.
        let current=self.shelves.get(self.active)
            .filter(|_| self.had_library || self.active != APPS_RACK)
            .and_then(|shelf|shelf.carts.get(shelf.index))
            .map(|cart|(self.active,cart.rom.to_string_lossy().into_owned()));
        if current!=self.focus_seen {
            self.focus_seen=current;
            self.focus_dirty_since=Some(Instant::now());
        }
        if self.focus_dirty_since.is_some_and(|since|since.elapsed().as_millis()>=500) {
            self.focus_dirty_since=None;
            if let Some((rack,uri))=self.focus_seen.as_ref() {
                if let Some(root)=Self::recents_root() {
                    let focus=crate::selection::Focus { rack:*rack,uri:uri.clone() };
                    if let Err(err)=crate::selection::store(&root,&focus) {
                        eprintln!("slot-konkr: last selection could not persist: {err}");
                    }
                }
            }
        }
    }
    fn toggle_favorite(&mut self) {
        let Some(uri)=self.selected_rom_uri() else {return};
        let Some(root)=Self::recents_root() else {return};
        match crate::favorites::toggle(&root,&uri) {
            Ok(_) => self.rebuild_favorites(),
            Err(error)=>set_error_message(text::favorite(), &error),
        }
    }
    fn rebuild_favorites(&mut self) {
        let Some(root)=Self::recents_root() else {return};
        let ids=crate::favorites::load(&root);
        let system_carts: Vec<&[slot_store::Cart]> = self.shelves.iter()
            .take(Platform::ALL.len()).map(|shelf| shelf.carts.as_slice()).collect();
        let carts=crate::favorites::carts(&ids, &system_carts);
        let was_favorite=self.active==FAVORITES_RACK;
        let previous_index=self.shelves[FAVORITES_RACK].index;
        let previous_uri=self.shelves[FAVORITES_RACK].carts.get(previous_index).map(|c|c.rom.clone());
        self.cart_render.invalidate_shelf(FAVORITES_RACK);
        let moves=self.shelves[FAVORITES_RACK].replace_carts_preserving_visuals(carts);
        self.rekey_rack_visuals(FAVORITES_RACK,&moves);
        // Unstarring from Favorites selects the next cart, exactly as upstream.
        if was_favorite && !self.shelves[FAVORITES_RACK].carts.is_empty() &&
            previous_uri.as_ref().is_some_and(|uri|
                !self.shelves[FAVORITES_RACK].carts.iter().any(|cart|&cart.rom==uri)) {
            let last=self.shelves[FAVORITES_RACK].carts.len()-1;
            self.shelves[FAVORITES_RACK].select(previous_index.min(last));
        }
        for shelf in &mut self.shelves {
            shelf.mark_starred(|cart|ids.iter()
                .any(|uri|uri==cart.rom.to_string_lossy().as_ref()));
        }
        if was_favorite && self.shelves[FAVORITES_RACK].carts.is_empty() {
            self.active=next_nonempty_shelf(&self.shelves,0,1);
            self.platform_shown_at=Some(Instant::now());
        }
    }
    // Preserve cart textures/material across Recents or Favorites reorder.
    fn rekey_rack_visuals(&mut self, rack:usize, moves:&[(usize,usize)]) {
        let stale: Vec<_> = self.stale_faces.iter().filter(|k| k.0==rack).copied().collect();
        // Remove every old key first, then insert the new ones: a shift like
        // 2->3, 3->4 must not overwrite its own entries.
        for key in &stale { self.stale_faces.remove(key); }
        for key in stale {
            if let Some((_,new))=moves.iter().find(|(old,_)|*old==key.1) {
                self.stale_faces.insert((rack,*new));
            }
        }
        for (shelf,index,_) in &mut self.texture_cache {
            if *shelf!=rack {continue;}
            if let Some((_,new))=moves.iter().find(|(old,_)|*old==*index) {
                *index=*new;
            } else {
                *shelf=usize::MAX;
                *index=usize::MAX;
            }
        }
        if let Some(material)=self.clear_material.as_mut() {
            if material.key.0==rack {
                if let Some((_,new))=moves.iter().find(|(old,_)|*old==material.key.1) {
                    material.key.1=*new;
                } else {
                    material.key=(usize::MAX,usize::MAX);
                }
            }
        }
    }
    fn rebuild_recents(&mut self) {
        let Some(root)=Self::recents_root() else { return };
        let ids=crate::recents::load(&root);
        let system_carts: Vec<&[slot_store::Cart]> = self.shelves.iter()
            .take(Platform::ALL.len()).map(|shelf| shelf.carts.as_slice()).collect();
        let carts=crate::recents::carts(&ids, &system_carts);
        let was_recent=self.active==RECENTS_RACK;
        // Reject completed worker art from the previous URI->index mapping.
        self.cart_render.invalidate_shelf(RECENTS_RACK);
        let moves=self.shelves[RECENTS_RACK].replace_carts_preserving_visuals(
            if self.settings.show_recents { carts } else { Vec::new() });
        self.rekey_rack_visuals(RECENTS_RACK,&moves);
        // Restocking Recents must not erase Favorite stars: its Shelf rebuild
        // necessarily reconstructs the per-cart starred flags from scratch.
        let favorites=crate::favorites::load(&root);
        self.shelves[RECENTS_RACK].mark_starred(|cart|favorites.iter()
            .any(|uri|uri==cart.rom.to_string_lossy().as_ref()));
        if was_recent && self.shelves[RECENTS_RACK].carts.is_empty() {
            self.active=next_nonempty_shelf(&self.shelves,0,1);
        }
    }
    fn record_recent(&mut self) {
        let Some(root)=Self::recents_root() else { return };
        let Some(uri)=self.selected_rom_uri() else { return };
        // Launches may immediately leave the shelf renderer. Flush the selected
        // game identity now, rather than relying on a 500ms idle debounce.
        let focus=crate::selection::Focus {rack:self.active,uri:uri.clone()};
        if let Err(err)=crate::selection::store(&root,&focus) {
            eprintln!("slot-konkr: launch shelf-focus save failed: {err}");
        } else {
            self.focus_seen=Some((focus.rack,focus.uri));
            self.focus_dirty_since=None;
        }
        let next=crate::recents::append_previous(&crate::recents::load(&root),&uri);
        if let Err(err)=crate::recents::store(&root,&next) {
            eprintln!("slot-konkr: unable to update recents rack: {err}");
        } else {
            self.rebuild_recents();
        }
    }
    /// Interface rows. Wallpaper Tint and Delete Wallpaper stay, dimmed
    /// when they can't act, so the list never jumps (Siham 2026-11-09);
    /// Shelf, whose wallpaper, only while the Shelf wallpaper is picked.
    fn general_rows(&self) -> Vec<usize> {
        let mut rows=vec![83]; // Wallpaper
        if self.settings.wallpaper == crate::settings::WallpaperPick::Shelf {rows.push(133);}
        rows.extend_from_slice(&[84,85,156,86,87,SHELVES_TEXT,43,45,DEBUG_LOG_TEXT,SAVE_LOG_TEXT,CLEAR_LOG_TEXT,PREVIOUS_VERSIONS_TEXT]);
        rows
    }
    /// A row shown but idle: Wallpaper Tint over no personal image, Delete
    /// Wallpaper with nothing to delete.
    fn general_row_dimmed(&self, item: usize) -> bool {
        match item {
            84 => !self.show_general_tint(),
            45 => !self.removable_wallpaper(),
            _ => false,
        }
    }
    /// Interface > Shelf: the next shelf with carts (Recents and Favorites
    /// included), the current one always offered.
    fn cycle_wallpaper_shelf(&mut self, right: bool) {
        let n = crate::wallpaper::SHELF_KEYS.len().min(self.shelves.len());
        if n == 0 { return; }
        let mut next = self.wallpaper_shelf.min(n - 1);
        for _ in 0..n {
            next = if right { (next + 1) % n } else { (next + n - 1) % n };
            if next == self.active || !self.shelves[next].carts.is_empty() { break; }
        }
        self.wallpaper_shelf = next;
    }
    fn cycle_general_row(&mut self, row: usize, right: bool, confirm: bool) {
        let Some(which)=self.general_rows().get(row).copied() else {return};
        match which {
            83 => {
                self.cycle_wallpaper(right);
                self.wallpaper_shelf = self.active;
            }
            133 => self.cycle_wallpaper_shelf(right),
            84 if self.show_general_tint() => self.cycle_wallpaper_tint(right),
            85 => self.cycle_appearance(),
            // A on Custom edits its hex; anything else steps the colours.
            156 if confirm && self.settings.band_colour == crate::settings::BandColour::Custom =>
                self.open_hex_entry(row, crate::settings::BandColour::Custom),
            156 => self.cycle_band_colour(right, row),
            DEBUG_LOG_TEXT => {
                self.settings.debug_log = !self.settings.debug_log;
                crate::debug_log::set_enabled(self.settings.debug_log);
                self.persist_settings();
            }
            SAVE_LOG_TEXT if confirm => {
                crate::debug_log::flush();
                UI_ACTION.lock().unwrap_or_else(|e|e.into_inner()).push_back(SAVE_LOG_ACTION);
            }
            CLEAR_LOG_TEXT if confirm => {
                crate::debug_log::clear();
                notify(Notice::flash("Debug Log cleared"));
            }
            PREVIOUS_VERSIONS_TEXT if confirm => {
                UI_ACTION.lock().unwrap_or_else(|e|e.into_inner()).push_back(PREVIOUS_VERSIONS_ACTION);
            }
            SHELVES_TEXT if confirm => self.overlay = ShelfOverlay::Shelves { row: 0 },
            86 => {
                self.settings.show_recents=!self.settings.show_recents;
                self.rebuild_recents();
                self.persist_settings();
            }
            87 => {
                self.settings.show_titles=!self.settings.show_titles;
                self.selected_title_name.clear();
                self.persist_settings();
            }
            43 if confirm => {
                self.set_wallpaper_target();
                UI_ACTION.lock().unwrap_or_else(|e|e.into_inner()).push_back(8);
            }
            45 if confirm && self.removable_wallpaper() => {
                self.set_wallpaper_target();
                UI_ACTION.lock().unwrap_or_else(|e|e.into_inner()).push_back(10);
                if self.settings.wallpaper != crate::settings::WallpaperPick::Shelf {
                    self.custom_wallpaper_present=false;
                }
            }
            _ => {}
        }
    }
    /// The count under the first scan's bar: carts found while the folders
    /// are listed, then carts read of how many.
    fn set_scan_progress(&mut self, done: u32, total: u32) {
        self.scan_progress = (done, total);
        let text = if total == 0 {
            if done == 0 { String::new() } else { format!("{done} FOUND") }
        } else {
            format!("{} / {total}", done.min(total))
        };
        if text == self.scan_count_text { return; }
        self.scan_count_text = text;
        if self.scan_count_text.is_empty() { return; }
        let face = quick_value_face(&self.scan_count_text, false);
        let tex = match self.scan_count {
            Some((tex, _, _)) => { self.gpu.update_face(tex, &face); tex }
            None => self.gpu.create_face(&face),
        };
        self.scan_count = Some((tex, face.w, face.h));
    }

    /// Rasterise only when the selected game changes; no repeated label
    /// processing on 60/120Hz draw callbacks.
    fn show_selected_letter(&mut self) {
        let Some(cart)=self.shelves.get(self.active)
            .and_then(|shelf|shelf.carts.get(shelf.index)) else {return};
        let letter=slot_store::initial(cart.display());
        let face=slot_ui::word_ink(&letter.to_string(),[255,255,255]);
        let tex=match self.letter_texture {
            Some(tex)=>{self.gpu.update_face(tex, &face);tex},
            None=>{let tex=self.gpu.create_face(&face);
                self.letter_texture=Some(tex);tex},
        };
        self.letter_face=Printed::new(tex,face.w);
        // Upstream clears the previous system-name display when a letter jump
        // occurs. Otherwise a quick UP just after L1/R1 stays invisible.
        self.platform_shown_at=None;
        self.letter_shown_at=Some(Instant::now());
    }

    /// The first scan, on an empty shelf: a smaller "SCANNING CARTRIDGES...",
    /// a thin bar and the count. The bar sweeps while the folders are listed
    /// and fills as the carts are read (Siham 2026-11-09).
    fn draw_first_scan(&self, out: &mut Vec<Draw>) {
        let width = out_w() as f32;
        let (tex, w, h) = self.shelf_status_faces[1];
        let s = 0.75;
        let (tw, th) = (w as f32 * s, h as f32 * s);
        out.push(Draw::Tex { x: (width - tw) / 2.0, y: 74.0, w: tw, h: th, tex, alpha: 1.0 });
        let (bw, bh) = (220.0f32, 3.0f32);
        let (bx, by) = ((width - bw) / 2.0, 74.0 + th + 10.0);
        out.push(Draw::Rect { x: bx, y: by, w: bw, h: bh, colour: [1.0, 1.0, 1.0, 0.22] });
        let (done, total) = self.scan_progress;
        let (fx, fw) = if total == 0 {
            let t = (self.born.elapsed().as_millis() % 1600) as f32 / 1600.0;
            let swing = if t < 0.5 { t * 2.0 } else { 2.0 - t * 2.0 };
            let seg = bw * 0.3;
            (bx + slot_ui::ease(swing) * (bw - seg), seg)
        } else {
            (bx, bw * (done.min(total) as f32 / total as f32))
        };
        out.push(Draw::Rect { x: fx, y: by, w: fw, h: bh, colour: [1.0, 1.0, 1.0, 0.85] });
        if let (Some((tex, w, h)), false) = (self.scan_count, self.scan_count_text.is_empty()) {
            let s = 0.6;
            let (cw, ch) = (w as f32 * s, h as f32 * s);
            out.push(Draw::Tex { x: (width - cw) / 2.0, y: by + bh + 8.0, w: cw, h: ch, tex, alpha: 0.76 });
        }
    }

    /// The carousel ground under no wallpaper: slot.'s dark grey, or true
    /// black for OLED Black so an OLED panel leaves those pixels off.
    fn ground_colour(&self) -> [f32; 4] {
        if self.settings.wallpaper == crate::settings::WallpaperPick::Black { [0.0, 0.0, 0.0, 1.0] }
        else { [0.085, 0.085, 0.093, 1.0] }
    }

    /// The CRT-off / black-hold picture: dark slot, seated cartridge.
    fn push_hold_scene(&self, commands: &mut Vec<Draw>) {
        commands.push(Draw::Rect {
            x: 0.0, y: 0.0, w: out_w() as f32, h: OUT_H as f32,
            colour: self.ground_colour(),
        });
        if let Some(shelf) = self.shelves.get(self.active) {
            if let Some(cart) = shelf.carts.get(shelf.index) {
                let (rest, scale) = shelf.selected_at();
                // Match upstream slot. v1.7: neighbours move out/fade in sync with
                // the 450ms seat animation and return on reverse ejection.
                shelf.draw_row(Some(cart.stem.as_str()), 0.0, self.progress, 1.0, commands);
                SlotChrome {
                    cart, face: shelf.face(shelf.index), rest, scale,
                    seat: self.progress, alert: None, dim: 0.0,
                    screen: self.screen_power, game: true, over: false,
                    slot_faces: pick_slot_faces(self.slot_faces, self.home_slot_faces, Some(cart)),
                }.draw_with_closer(commands,self.clear_layers().0,self.clear_layers().1,
                    pick_closer(self.slot_faces, self.home_closers, Some(cart)),
                    !self.inserted && self.progress > 0.0);
            } else {
                commands.push(Draw::Game);
            }
        }
    }

    fn refresh_selected_title(&mut self) {
        if !self.settings.show_titles || self.game.is_some() {return;}
        // Original v1.7 shelf Game Titles use label_text() (cleaned
        // filename), NOT the GBA internal ROM header. Reuse the same value
        // and Slot's native fit/ellipsis, without arbitrary 39-char clipping.
        let name=self.shelves.get(self.active)
            .and_then(|s|s.carts.get(s.index))
            .map(slot_ui::label_text).unwrap_or_default();
        if name==self.selected_title_name {return;}
        self.selected_title_name=name.clone();
        if name.is_empty(){self.selected_title_face=Printed::default();return;}
        let image=slot_ui::title_line_face(&name);
        if image.w==0 || image.h==0 {
            self.selected_title_face=Printed::default();
            return;
        }
        let tex=if let Some(tex)=self.selected_title_texture {
            self.gpu.update_face(tex, &image);
            tex
        }else{
            let tex=self.gpu.create_face(&image);
            self.selected_title_texture=Some(tex);
            tex
        };
        self.selected_title_face=Printed::new(tex,image.w);
    }

    fn show_general_tint(&self) -> bool {
        self.wallpaper_personal ||
            self.settings.wallpaper == crate::settings::WallpaperPick::Shelf
    }

    fn cycle_wallpaper_tint(&mut self, right: bool) {
        self.settings.wallpaper_tint=self.settings.wallpaper_tint.step(right);
        self.persist_settings();
    }

    fn cycle_band_colour(&mut self, right: bool, row: usize) {
        let previous = self.settings.band_colour;
        self.settings.band_colour=self.settings.band_colour.step(right);
        // Custom with no colour chosen yet asks for one.
        if self.settings.band_colour == crate::settings::BandColour::Custom
            && self.settings.band_hex.is_none() {
            self.open_hex_entry(row, previous);
            return;
        }
        self.apply_band_colour();
        self.persist_settings();
    }

    /// Remakes every console bar from its bitmap (the start pictures are
    /// kept on disk) in the chosen colour, into the textures already drawn.
    fn apply_band_colour(&mut self) {
        let scale = slot_ui::density::scale();
        let cache = PATHS.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
            .map(|(root, _)| crate::cart_disk_cache::DiskCache::at(root.join("Cache").join("start-pictures")));
        let mut ids = vec![self.slot_dark_faces.0, self.slot_dark_faces.1,
            self.slot_light_faces.0, self.slot_light_faces.1];
        for theme in &self.home_slot_themes { for (back, front) in theme { ids.extend([*back, *front]); } }
        let rgb = self.settings.band_rgb();
        // The strip under a game's picture takes the colour too: its cached
        // overlay no longer matches (panel (0,0) never does), so it is rebuilt
        // into the same texture on the next frame.
        if let Some((_, key)) = self.fitted_bezel.as_mut() { key.2 = (0, 0); }
        for (job, id) in StartJob::all().iter().take(BAND_PICTURES).zip(ids) {
            let StartPicture::Texture(mut rgba, w, h) =
                slot_ui::density::with_scale(scale, || job.make_cached(cache.as_ref(), scale))
                else { continue };
            if let Some(rgb) = rgb { slot_ui::tint_band(&mut rgba, rgb); }
            self.gpu.update_texture(id, w, h, &rgba);
        }
    }

    fn cycle_appearance(&mut self) {
        self.settings.appearance=self.settings.appearance.toggle();
        self.home_slot_faces=self.home_slot_themes[self.settings.appearance.bar_theme()];
        let custom_colours = PATHS.lock().unwrap_or_else(|e| e.into_inner())
            .as_ref().is_some_and(|(root,_)|
                root.join("Config/theme.txt").is_file());
        self.slot_faces=if custom_colours { None }
            else if self.settings.appearance == crate::settings::Appearance::Light {
                Some(self.slot_light_faces)
            } else { Some(self.slot_dark_faces) };
        self.recolour_footer_text();
        self.persist_settings();
    }

    fn change_setting(&mut self, key: usize, right: bool) {
        if key == SCREEN_SIZE_KEY {
            if let ShelfOverlay::ScreenSystemSettings { platform, .. } = self.overlay {
                self.cycle_system_video_mode(platform, right);
            }
            return;
        }
        if let Some(platform)=Self::core_key_platform(key) {
            self.cycle_default_core(platform);
            return;
        }
        if matches!(key,2|22) && self.settings.shader_gba.includes_gba_color() {
            notify(text::color_in_shader());
            return;
        }
        if !self.settings.change(key, right) { return; }
        LOWER_SCREEN.store(self.settings.lower_screen, Ordering::Release);
        SCREEN_TIMEOUT.store(self.settings.screen_timeout, Ordering::Release);
        // Clock formatting can change independently of Android's next
        // status event. Force one re-render of the existing clock value.
        if key == 28 { self.last_system_status_rev = 0; }
        // The Android side turns the window: UI action 41 Landscape,
        // 42 Portrait, 43 the device's way.
        if key == 91 {
            UI_ACTION.lock().unwrap_or_else(|e| e.into_inner())
                .push_back(41 + self.settings.orientation as i32);
        }
        if lcd_key(key) || key == CURVE_KEY || key == crate::settings::KOKO_CURVE_KEY {
            if self.game.is_some() { self.apply_game_look(); }
            self.keep_lcd_integer();
        }
        // The Neo Geo Pocket's and WonderSwan's own options reach a game of
        // that system at once (Language at its next start, as the cores say).
        if matches!(key, crate::settings::NGP_LANGUAGE_KEY | crate::settings::WS_PALETTE_KEY
            | crate::settings::WS_LANGUAGE_KEY | crate::settings::WS_AUDIO_FILTER_KEY) {
            let platform = self.current_cart_platform();
            let extras = crate::settings::CoreExtras::of(&self.settings);
            if let Some(game) = self.game.as_mut() { game.apply_core_extras(extras, platform); }
        }
        if key == 5 {
            FF_AUDIO_ENABLED.store(self.settings.ff_sound, Ordering::Release);
            AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
        }
        if matches!(key,0|1|21|2|22|23|24) {
            let platform=self.current_cart_platform();
            let colour=self.settings.shader_for(platform)
                .core_colour(self.settings.colour_for(platform));
            if let Some(game) = self.game.as_mut() {
                game.set_colour_correction(colour);
            }
        }
        self.persist_settings();
    }

    /// The Palette row's value face while a palette is on; None shows OFF.
    fn palette_value(&self) -> Option<(slot_gfx::TexId, u32, u32)> {
        let scoped = if matches!(self.overlay, ShelfOverlay::PauseScreenSettings { .. }) {
            self.game_settings()
        } else { self.settings.clone() };
        scoped.gb_palettes.then(|| self.palette_values.get(scoped.gb_palette as usize).copied()).flatten()
    }

    /// The value face a Settings key shows, None for an action-only row.
    fn setting_value(&self, key: usize) -> Option<usize> {
        let profile = if matches!(self.overlay, ShelfOverlay::PauseEmulationSettings { .. }) {
            self.current_emulation()
        } else { EmulationProfile::from_settings(&self.settings) };
        let scoped = if matches!(self.overlay,
            ShelfOverlay::PauseScreenSettings { .. } |
            ShelfOverlay::PauseGameplaySettings { .. }) {
            self.game_settings()
        } else { self.settings.clone() };
        let video = match self.overlay {
            // An LCD Effect no longer holds a size (Andrew, 2026-12-14): the
            // row shows the system's own Screen Size.
            ShelfOverlay::ScreenSystemSettings { platform, .. } =>
                self.system_video_modes[platform as usize],
            _ => self.video_mode,
        };
        setting_face(key, &self.settings, &scoped, &profile,
            self.current_cart_platform(), video, &self.default_cores)
    }

    /// Exact Settings ON/OFF texture and carets on the Saves page's Share
    /// Saves row.
    fn draw_library_share_value(&self, row: usize, out: &mut Vec<Draw>) {
        let which = if SHARE_SAVES_ENABLED.load(Ordering::Acquire) { 4 } else { 5 };
        let (tex, width, height) = self.setting_values[which];
        // The Share Saves row of a page that scrolls by one once Clean Up
        // Save Names (row 6) is selected.
        let offset = crate::controls::scroll_offset(row, SAVES_ROWS.len());
        let y = settings_row_top(6) + (SAVES_SHARE_ROW - offset) as f32 * QUICK_PITCH + 8.0;
        let scale = 0.79f32;
        let w = width as f32 * scale;
        let right = out_w() as f32 - 34.0;
        let selected = row == SAVES_SHARE_ROW;
        let x = right - w - if selected { 22.0 } else { 0.0 };
        out.push(Draw::Tex { x, y, w, h: height as f32 * scale, tex,
            alpha: if selected { 1.0 } else { 0.62 } });
        if selected {
            let (left, lw, lh) = self.setting_carets[0];
            let (right_tex, rw, rh) = self.setting_carets[1];
            out.push(Draw::Tex { x: x - lw as f32 - 8.0, y,
                w: lw as f32, h: lh as f32, tex: left, alpha: 1.0 });
            out.push(Draw::Tex { x: right - rw as f32, y,
                w: rw as f32, h: rh as f32, tex: right_tex, alpha: 1.0 });
        }
    }

    /// The face of a setting's current value; None for an action row.
    fn value_face(&self, key: usize) -> Option<(slot_gfx::TexId, u32, u32)> {
        // Only action rows (usize::MAX) have no value: setting_face
        // answers every other key, so a new key can't go blank.
        Some(if key == MOTION_KEY {
                    self.setting_values[54 + usize::from(self.current_emulation().motion())]
                } else if key == SUN_KEY {
                    let sun = self.current_emulation().sun(light_sensor(), self.sun_top());
                    self.setting_values[match sun {
                        crate::emulation::SUN_SENSOR => 53,
                        crate::emulation::SUN_AUTO => 66,
                        sun => 54 + sun as usize,
                    }]
                } else if let Some(&face) = self.custom_shader_row(key)
                    .filter(|_| !self.koko_list.is_empty())
                    .and_then(|platform| self.koko_faces.get(self.koko_index(platform))) {
                    face
                } else if key == SHELF_PICK_KEY {
                    *self.shelf_name_faces.get(self.wallpaper_shelf)?
                } else if key == 16 && matches!(self.settings.wallpaper,
                    crate::settings::WallpaperPick::File(_)) {
                    self.wallpaper_name_face.unwrap_or(self.setting_values[26])
                } else if key == 108 && self.settings.band_colour == crate::settings::BandColour::Custom
                    && self.band_hex_face.is_some() {
                    self.band_hex_face.unwrap_or(self.setting_values[BAND_CUSTOM_VALUE])
                } else if let Some(face) = (key == 3).then(|| self.palette_value()).flatten() {
                    face
                } else if let Some(face) = self.setting_value(key)
                    .and_then(|value| self.setting_values.get(value)) {
                    *face
                } else { return None })
    }

    /// Each row's label and value scales, so the two never meet on a narrow
    /// screen: the label gives way first, down to 0.55, then the value,
    /// down to 0.5 (as the Controls pages). The room assumes the carets, so
    /// nothing resizes as the selection moves. 0.79 each where both fit.
    fn fit_scales(&self, items: &[usize], keys: &[usize]) -> Vec<(f32, f32)> {
        let caret = self.setting_carets[0].1 as f32 + 8.0;
        // From the label's x to the value's right edge, less the carets
        // and a 12 px gap.
        let room = out_w() as f32 - 34.0 - 22.0 - caret - 12.0 - 37.0;
        items.iter().enumerate().map(|(i, &label)| {
            let vw = keys.get(i).and_then(|&k| self.value_face(k)).map_or(0, |f| f.1) as f32;
            self.fit_row(label, vw, room)
        }).collect()
    }

    /// One row's label and value scales for `room` px (see fit_scales).
    fn fit_row(&self, label: usize, vw: f32, room: f32) -> (f32, f32) {
        let lw = self.menu_textures.get(label).map_or(0, |t| t.1) as f32;
        if vw == 0.0 || (lw + vw) * 0.79 <= room { return (0.79, 0.79); }
        let label_scale = ((room - vw * 0.79) / lw.max(1.0)).clamp(0.55, 0.79);
        let value_scale = ((room - lw * label_scale) / vw).clamp(0.5, 0.79);
        (label_scale, value_scale)
    }

    /// A settings page: its rows, then their values, fitted together.
    fn draw_settings_menu(&self, heading: usize, items: &[usize], row: usize,
                          keys: &[usize], out: &mut Vec<Draw>) {
        let scales = self.fit_scales(items, keys);
        self.draw_menu_rows(heading, items, row, &scales, out);
        self.draw_values(row, keys, &scales, out);
    }

    fn draw_values(&self, row: usize, keys: &[usize], scales: &[(f32, f32)],
                   out: &mut Vec<Draw>) {
        // Six rows at most on screen; a longer page scrolls (as Controls).
        let offset = crate::controls::scroll_offset(row, keys.len());
        let top = self.menu_rows_top(keys.len().min(crate::controls::VISIBLE_ROWS));
        for (index, key) in keys.iter().copied().enumerate()
            .skip(offset).take(crate::controls::VISIBLE_ROWS) {
            let Some((tex, width, height)) = self.value_face(key) else { continue };
            let scale = scales.get(index).map_or(0.79, |s| s.1);
            // A smaller value stays centred on its row.
            let y = top + (index - offset) as f32 * QUICK_PITCH + 8.0
                + height as f32 * (0.79 - scale) / 2.0;
            let w = width as f32 * scale;
            let right = out_w() as f32 - 34.0;
            // Interface's Wallpaper Tint, idle over no personal image.
            let idle = key == 17 && matches!(self.overlay, ShelfOverlay::GeneralSettings { .. })
                && !self.show_general_tint();
            let chosen = row == index && !idle;
            let x = right - w - if chosen { 22.0 } else { 0.0 };
            out.push(Draw::Tex {
                x, y, w, h: height as f32 * scale,
                tex, alpha: if chosen { 1.0 } else if idle { 0.3 } else { 0.62 },
            });
            if chosen {
                let y = top + (index - offset) as f32 * QUICK_PITCH + 8.0;
                let (left, lw, lh) = self.setting_carets[0];
                let (right_tex, rw, rh) = self.setting_carets[1];
                out.push(Draw::Tex {
                    x: x - lw as f32 - 8.0, y, w: lw as f32,
                    h: lh as f32, tex: left, alpha: 1.0,
                });
                out.push(Draw::Tex {
                    x: right - rw as f32, y, w: rw as f32,
                    h: rh as f32, tex: right_tex, alpha: 1.0,
                });
            }
        }
        // The original Back / Change physical keycap legend; on the in-game
        // Screen page, either side of the seated cart. On an LCD Effect
        // row, A opens its parameters.
        let in_game = matches!(self.overlay, ShelfOverlay::PauseScreenSettings { .. });
        let lcd_row = keys.get(row).copied().is_some_and(|key| self.adjust_key(key, in_game));
        let koko_row = keys.get(row).is_some_and(|&key| self.custom_shader_row(key).is_some());
        let page_row = keys.get(row) == Some(&KOKO_PAGE_KEY);
        if page_row && !self.screen_panel() {
            self.draw_lcd_legend(&self.menu_hints, out);
            return;
        }
        if self.screen_panel() {
            // B Back | L1 R1 Size; where the screen already has the
            // system's shape there is no size: arrows Change.
            let right = if page_row { self.menu_hints[0] }
                else if lcd_row { self.lcd_row_hints[1] }
                else if koko_row && self.controls.hotkeys.hotkey_button() != 100 { self.koko_panel_hint }
                else if self.screen_page_sizes() { self.screen_size_hint }
                else { self.settings_hints[1] };
            self.draw_flanking_hints(&[self.settings_hints[0], right], out);
            return;
        }
        let hints = if lcd_row { &self.lcd_row_hints[..] }
            else if koko_row { &self.koko_row_hints[..] }
            else { &self.settings_hints[..] };
        self.draw_lcd_legend(hints, out);
    }

    /// One LCD Effect page: labels, values, and the legend. In a paused
    /// game, holding Y leaves only the chosen row at the foot of the screen
    /// so each change shows on the game above it.
    fn draw_lcd_page(&self, from: LcdFrom, page: LcdPage, row: usize, out: &mut Vec<Draw>) {
        let fields = page.fields();
        let row = row.min(fields.len() - 1);
        let in_game = matches!(from, LcdFrom::Pause { .. }) && self.game.is_some();
        let hints = if in_game { &self.lcd_page_hints[..] } else { &self.settings_hints[..] };
        if in_game && self.lcd_preview {
            self.draw_lcd_strip(fields[row], row, hints, out);
            return;
        }
        let labels: Vec<usize> = fields.iter().map(|field| lcd_field_label(*field)).collect();
        let room = out_w() as f32 - 34.0 - 22.0 - (self.setting_carets[0].1 as f32 + 8.0)
            - 12.0 - 37.0;
        let scales: Vec<(f32, f32)> = labels.iter().zip(&self.lcd_value_faces)
            .map(|(&label, face)| self.fit_row(label, face.1 as f32, room)).collect();
        self.draw_menu_rows(lcd_page_title(page), &labels, row, &scales, out);
        // Six rows at most: an LCD Effect page never scrolls.
        let top = self.menu_rows_top(fields.len());
        for (index, face) in self.lcd_value_faces.iter().take(fields.len()).enumerate() {
            let y = top + index as f32 * QUICK_PITCH + 8.0;
            self.draw_lcd_value(*face, y, index == row, scales[index].1, out);
        }
        self.draw_lcd_legend(hints, out);
    }

    /// The Y preview: the chosen row alone at the foot of the screen.
    fn draw_lcd_strip(&self, field: LcdField, row: usize,
                      hints: &[(slot_gfx::TexId, u32)], out: &mut Vec<Draw>) {
        const ROW_TOP: f32 = 364.0;
        out.push(Draw::Rect {
            x: 0.0, y: ROW_TOP - 4.0, w: out_w() as f32, h: OUT_H as f32 - ROW_TOP + 4.0,
            colour: opening(),
        });
        out.push(Draw::Rect {
            x: 0.0, y: ROW_TOP + 4.0, w: out_w() as f32, h: QUICK_PITCH - 8.0,
            colour: edge(),
        });
        // The label stops short of the value and its carets on any width.
        let value = self.lcd_value_faces[row];
        let value_left = out_w() as f32 - 34.0 - value.1 as f32 * 0.79 - 22.0
            - self.setting_carets[0].1 as f32 - 8.0;
        self.text_fit(lcd_field_label(field), 37.0, ROW_TOP + 8.0,
            (value_left - 37.0 - 16.0).max(120.0), 1.0, out);
        self.draw_lcd_value(value, ROW_TOP + 8.0, true, 0.79, out);
        self.draw_lcd_legend(hints, out);
    }

    /// A value at the right of its row, with carets when chosen, exactly as
    /// draw_values places them.
    fn draw_lcd_value(&self, (tex, width, height): (slot_gfx::TexId, u32, u32),
                      y: f32, chosen: bool, scale: f32, out: &mut Vec<Draw>) {
        let w = width as f32 * scale;
        let right = out_w() as f32 - 34.0;
        let x = right - w - if chosen { 22.0 } else { 0.0 };
        // A smaller value stays centred on its row.
        out.push(Draw::Tex {
            x, y: y + height as f32 * (0.79 - scale) / 2.0, w, h: height as f32 * scale,
            tex, alpha: if chosen { 1.0 } else { 0.62 },
        });
        if chosen {
            let (left, lw, lh) = self.setting_carets[0];
            let (right_tex, rw, rh) = self.setting_carets[1];
            out.push(Draw::Tex {
                x: x - lw as f32 - 8.0, y, w: lw as f32,
                h: lh as f32, tex: left, alpha: 1.0,
            });
            out.push(Draw::Tex {
                x: right - rw as f32, y, w: rw as f32,
                h: rh as f32, tex: right_tex, alpha: 1.0,
            });
        }
    }

    /// The menu's keycap legend along the foot of the screen.
    fn draw_lcd_legend(&self, hints: &[(slot_gfx::TexId, u32)], out: &mut Vec<Draw>) {
        out.push(Draw::Rect {
            x: 0.0, y: 420.0, w: out_w() as f32, h: 60.0,
            colour: opening(),
        });
        for (tex, w, x) in centred_hints(hints, LEGEND_GAP) {
            out.push(Draw::Tex {
                x, y: self.legend_y(), w: w as f32, h: HINT_H as f32,
                tex, alpha: 1.0,
            });
        }
    }

    /// slot. original's legends with the slot up: the first at the left
    /// edge, the second at the right, clear of the bay.
    fn draw_flanking_hints(&self, hints: &[(slot_gfx::TexId, u32)], out: &mut Vec<Draw>) {
        let seen = |w: u32| w.saturating_sub(slot_ui::HINT_EDGE) as f32;
        let width = out_w() as f32;
        // Closer to the edges on the narrowest screens (1:1), so the right
        // legend still clears the bay.
        let margin = if width < 520.0 { 8.0 } else { 16.0 };
        let bay_right = (width + slot_ui::MOUTH_W) / 2.0;
        let y = self.legend_y();
        if let Some(&(tex, w)) = hints.first() {
            out.push(Draw::Tex { x: margin, y, w: w as f32, h: HINT_H as f32, tex, alpha: 1.0 });
        }
        if let Some(&(tex, w)) = hints.get(1) {
            let x = (width - margin - seen(w)).max(bay_right + 4.0).round();
            out.push(Draw::Tex { x, y, w: w as f32, h: HINT_H as f32, tex, alpha: 1.0 });
        }
    }

    /// The in-game Screen page: rows above the slot, the game in view above,
    /// as slot. original's in-game menu. Every other in-game page is opaque
    /// (Siham 2026-11-06).
    /// The game's system has a Screen Size (the screen hasn't the system's
    /// own shape, as Systems > Screen Size), so L1 / R1 size the picture
    /// on the in-game Screen page, row or not.
    fn screen_page_sizes(&self) -> bool {
        !video_mode::screen_fits(self.current_cart_platform(), panel_size())
    }

    fn screen_panel(&self) -> bool {
        self.game.is_some() && matches!(self.overlay, ShelfOverlay::PauseScreenSettings { .. })
    }

    /// Where a menu's first row goes.
    fn menu_rows_top(&self, count: usize) -> f32 {
        if self.screen_panel() {
            (OUT_H as f32 - MOUTH_H - 6.0 - QUICK_PITCH * count as f32).round()
        } else { settings_row_top(count) }
    }

    /// How far the slot still is below its place (0 when up).
    fn footer_dy(&self) -> f32 { (1.0 - slot_ui::ease(self.footer)) * MOUTH_H }

    /// The legend's line: in the slot on the in-game Screen page, at the
    /// bottom otherwise.
    fn legend_y(&self) -> f32 {
        if self.screen_panel() {
            OUT_H as f32 - MOUTH_H + ((MOUTH_H - HINT_H as f32) / 2.0).round() + self.footer_dy()
        } else { 427.0 }
    }

    /// slot. original's seated slot: the slot with the playing cart in it,
    /// rising from below with the in-game menu.
    fn draw_game_footer(&self, out: &mut Vec<Draw>) {
        if self.footer <= 0.0 || self.game.is_none() { return; }
        let Some(shelf) = self.shelves.get(self.active) else { return };
        let Some(cart) = shelf.carts.get(shelf.index) else { return };
        let (rest, scale) = shelf.selected_at();
        let start = out.len();
        SlotChrome {
            cart, face: shelf.face(shelf.index), rest, scale,
            seat: 1.0, alert: None, dim: 0.0, screen: 0.0, game: false, over: true,
            slot_faces: pick_slot_faces(self.slot_faces, self.home_slot_faces, Some(cart)),
        }.draw_with_closer(out, [None, None], None,
            pick_closer(self.slot_faces, self.home_closers, Some(cart)), false);
        shift_down(&mut out[start..], self.footer_dy());
    }

    /// A menu's ground: opaque, except on the in-game Screen page: there the
    /// paused game, a scrim behind the rows, then the slot.
    fn draw_menu_ground(&self, rows_top: f32, out: &mut Vec<Draw>) {
        if !self.screen_panel() {
            out.push(Draw::Rect {
                x: 0.0, y: 0.0, w: out_w() as f32, h: OUT_H as f32,
                colour: opening(),
            });
            return;
        }
        let y = rows_top - 8.0;
        let bottom = OUT_H as f32 - MOUTH_H + self.footer_dy();
        out.push(Draw::Rect {
            x: 0.0, y, w: out_w() as f32, h: (bottom - y).max(0.0),
            colour: [0.0, 0.0, 0.0, GAME_MENU_SCRIM],
        });
        self.draw_game_footer(out);
    }

    fn draw_original_style_menu(&self, heading: usize, items: &[usize],
                                selected: usize, out: &mut Vec<Draw>) {
        self.draw_menu_rows(heading, items, selected, &[], out);
    }

    /// `scales`: each row's label scale (fit_scales), or none for 0.79.
    fn draw_menu_rows(&self, heading: usize, items: &[usize], selected: usize,
                      scales: &[(f32, f32)], out: &mut Vec<Draw>) {
        // The original Slot full-screen quick menu uses the housing palette,
        // full-width selected bar, 52px pitch, and centred physical keycaps.
        // Reuse those exact primitives for Android's library settings.
        // Six rows at most on screen; a longer page scrolls (as Controls).
        let offset = crate::controls::scroll_offset(selected, items.len());
        let top = self.menu_rows_top(items.len().min(crate::controls::VISIBLE_ROWS));
        self.draw_menu_ground(top, out);
        let cursor = if self.menu_cursor_y.is_finite() { self.menu_cursor_y }
            else { top + (selected - offset) as f32 * QUICK_PITCH };
        // The game menu fades in over 100 ms, after its 120 ms wait for a
        // second tap; every other menu over the original 160 ms.
        let fade_s = if heading == 19 { 0.10 } else { 0.16 };
        let intro = (self.menu_opened.elapsed().as_secs_f32() / fade_s).clamp(0.0, 1.0);
        let fade = slot_ui::ease(intro);
        out.push(Draw::Rect {
            x: 0.0, y: cursor + 4.0, w: out_w() as f32,
            h: QUICK_PITCH - 8.0,
            colour: { let mut c = edge(); c[3] *= fade; c },
        });
        // The in-game Screen page leaves the game in view above its rows.
        if !self.screen_panel() {
            self.text_fit(heading, 32.0, 33.0, out_w() as f32 - 70.0, 0.68 * fade, out);
        }
        for (i, index) in items.iter().copied().enumerate()
            .skip(offset).take(crate::controls::VISIBLE_ROWS) {
            let x = 37.0;
            let y = top + (i - offset) as f32 * QUICK_PITCH + 8.0
                + (1.0 - fade) * 8.0;
            let alpha = if heading == 82 && self.general_row_dimmed(index) { 0.4 * fade } else { fade };
            match scales.get(i) {
                Some(&(scale, _)) => self.text_scaled(index, x, y, scale, alpha, out),
                None => self.text_fit(index, x, y, out_w() as f32 - 70.0, alpha, out),
            }
        }
        // All menus use the original Slot keycap generator. The paused game
        // screen additionally advertises its active SAVE / LOAD shortcuts.
        // (The Screen page's values draw its legend, either side of the cart.)
        if self.screen_panel() {
            return;
        }
        if heading == 19 {
            let linked = self.game.as_ref().is_some_and(|session|
                session.linked() || session.requires_relaunch());
            // A paused Link never offers save/load, even in its keycap hints.
            let hints: &[(slot_gfx::TexId, u32)] = if linked {
                &self.game_menu_hints[..1] // B Back only
            } else { &self.game_menu_hints };
            for (tex, w, x) in centred_hints(hints, 15.0) {
                out.push(Draw::Tex {
                    x, y: self.legend_y(), w: w as f32, h: HINT_H as f32,
                    tex, alpha: fade,
                });
            }
        } else {
            // The Saves page's Share Saves row is a toggle, not a submenu.
            let hints = if heading == SAVES_HEADING && selected == SAVES_SHARE_ROW {
                &self.settings_hints }
                else { &self.menu_hints };
            for (tex, w, x) in centred_hints(hints, LEGEND_GAP) {
                out.push(Draw::Tex {
                    x, y: self.legend_y(), w: w as f32, h: HINT_H as f32,
                    tex, alpha: fade,
                });
            }
        }
    }

    /// Resolve the inserted cart, including mixed shelves and regional NES moulds.
    /// Reuse texture IDs so switching themes or cartridges cannot grow the GL cache.
    fn prepare_link_art(&mut self) {
        let shelf = &self.shelves[self.active];
        let Some(cart) = shelf.carts.get(shelf.index) else { return };
        let key = Hardware::new(slot_ui::bitmaps::console_slot_family(cart),
            self.settings.appearance.bar_theme(), self.link_mode == LinkKind::Wireless);
        let previous = self.link_art.as_ref();
        if previous.is_some_and(|art| art.key == key) { return; }
        let faces = link_hardware::hardware_art(key);
        let mut upload = |face: slot_ui::CartFace, old: Option<Sprite>| {
            let tex = if let Some(sprite) = old {
                self.gpu.update_face(sprite.tex, &face);
                sprite.tex
            } else { self.gpu.create_face(&face) };
            Sprite { tex, w: face.w, h: face.h }
        };
        // Retain the four small release-button slots when switching away from RFU.
        let old_buttons = previous.and_then(|s| s.buttons);
        let buttons = faces.buttons.map(|pair| {
            let [host, join] = pair;
            [(0, host), (1, join)].map(|(i, [left, right])| {
                [upload(left, old_buttons.map(|b| b[i][0])),
                 upload(right, old_buttons.map(|b| b[i][1]))]
            })
        }).or(old_buttons);
        let [host,join] = faces.grips;
        self.link_art = Some(LinkSprites {
            key, buttons,
            grips: [upload(host, previous.map(|s|s.grips[0])),
                    upload(join, previous.map(|s|s.grips[1]))],
            wall: upload(faces.wall, previous.map(|s|s.wall)),
            front: upload(faces.front, previous.map(|s|s.front)),
            socket: upload(faces.socket, previous.map(|s|s.socket)),
            rim: upload(faces.rim, previous.map(|s|s.rim)),
            contact: upload(faces.contact, previous.map(|s|s.contact)),
            nose: upload(faces.nose, previous.map(|s|s.nose)),
        });
    }

    fn draw_multiplayer(&self, out: &mut Vec<Draw>) {
        out.push(Draw::Rect {
            x: 0.0, y: 0.0, w: out_w() as f32, h: OUT_H as f32,
            colour: opening(),
        });
        let Some(art) = &self.link_art else { return };
        link_screen::draw_link_art_with(self.link_phase, self.link_millis(), art, &self.link_marks,
            self.link_inet.entry.is_none(), out);
        let ink = usize::from(art.key.dark_ink());
        // While the Internet tab has its own heading, never fall back to the
        // Local text: if its face is not rendered yet, draw no heading.
        let wanted = self.link_inet.heading(self.link_phase, self.link_millis());
        let internet_heading = wanted.as_ref()
            .filter(|text| **text == self.link_inet_face_text)
            .and(self.link_inet_face);
        let text = if wanted.is_some() { internet_heading } else { match self.link_phase {
            LinkMenu::Pick(role) => Some(self.link_role_faces[role.index()]),
            LinkMenu::Working { step, .. } => Some(self.link_step_faces[step.index()]),
            LinkMenu::Linked { .. } => Some(self.link_connected_face),
            LinkMenu::Failed { fail, .. } => fail.shown()
                .and_then(|i| self.link_fail_faces.get(i).copied()),
            LinkMenu::Unplug { .. } => None,
        } };
        if let Some((tex, w, h)) = text {
            out.push(Draw::Tex {
                x: link_heading_x(w),
                y: LINK_TEXT_Y, w: w as f32, h: h as f32,
                tex, alpha: 1.0,
            });
        }
        // LAN / WAN: the slide switch top right, level with the heading,
        // unless a long heading reaches it on a narrow screen.
        let switch_x = out_w() as f32 - 16.0 - slot_ui::NET_SWITCH_W as f32;
        if text.is_none_or(|(_, w, _)| link_heading_x(w) + w as f32 + 8.0 <= switch_x) {
            let [track, knob, house, globe] = self.net_switch_faces;
            let heading_h = self.link_role_faces[0].2 as f32;
            let y = (LINK_TEXT_Y + (heading_h - slot_ui::NET_SWITCH_H as f32) / 2.0).round();
            let t = slot_ui::ease(self.net_switch_t.clamp(0.0, 1.0));
            let [lan, wan] = slot_ui::NET_KNOB_X;
            let kx = (switch_x + lan + (wan - lan) * t).round();
            let ky = y + slot_ui::NET_KNOB_Y;
            let face = |(tex, w, h): (slot_gfx::TexId, u32, u32), x: f32, y: f32, alpha: f32|
                Draw::Tex { x, y, w: w as f32, h: h as f32, tex, alpha };
            out.push(face(track, switch_x, y, 1.0));
            out.push(face(knob, kx, ky, 1.0));
            let (ix, iy) = (kx + slot_ui::NET_ICON_X, ky + slot_ui::NET_ICON_Y);
            if t < 1.0 { out.push(face(house, ix, iy, 1.0 - t)); }
            if t > 0.0 { out.push(face(globe, ix, iy, t)); }
        }
        let stock: &[(slot_gfx::TexId, u32)] =
            match link_legend_profile(self.link_phase, self.link_mode_switchable()) {
                LinkLegendProfile::PickerWithMode => &self.link_switch_hints[ink],
                LinkLegendProfile::Picker => &self.link_hints[ink],
                LinkLegendProfile::Searching => &self.link_hints[ink][..1],
                LinkLegendProfile::ConnectedMenu => &self.link_connected_hints[ink],
                LinkLegendProfile::Failed => &self.link_failed_hints[ink],
                LinkLegendProfile::None => &[],
            };
        let inet = &self.link_inet_hints[ink];
        let mut hints: Vec<(slot_gfx::TexId, u32)> = stock.to_vec();
        if self.link_inet.entry.is_some() {
            // B Back | UP Digit | arrows Move | A Join
            hints = vec![self.link_connected_hints[ink][0], inet[3], inet[4], inet[5]];
        } else if matches!(self.link_phase, LinkMenu::Pick(_)) {
            // Right after B Cancel: the tab the shoulder button switches to.
            let tab = if self.link_inet.internet { inet[1] } else { inet[0] };
            hints.insert(1.min(hints.len()), tab);
        } else if self.link_inet.can_share(self.link_phase) {
            hints.push(inet[2]);
        }
        // Too wide for the screen (GBA's five keycaps on a 4:3 or narrower
        // screen): closer together, then the arrows without "Swap".
        let mut gap = link_legend_gap(&hints);
        if gap.is_none() {
            let swap = self.link_switch_hints[ink][2].0;
            for hint in hints.iter_mut().filter(|hint| hint.0 == swap) {
                *hint = self.link_swap_icon[ink];
            }
            gap = link_legend_gap(&hints);
        }
        let gap = gap.unwrap_or(LINK_LEGEND_MIN_GAP);
        let hints = hints.as_slice();
        let seen = |w: u32| w.saturating_sub(HINT_EDGE) as f32;
        let mut x = link_legend_start(hints, gap);
        for &(tex, w) in hints {
            out.push(Draw::Tex {
                x, y: LINK_LEGEND_Y,
                w: w as f32, h: HINT_H as f32,
                tex, alpha: 1.0,
            });
            x += (seen(w) + gap).round();
        }
    }

    /// Draw an optional version label on a common vertical centerline and
    /// return the true right edge for the following AVAILABLE glyph.
    fn draw_update_value(&self, face: Option<(slot_gfx::TexId,u32,u32)>,
                         x: f32, center_y: f32, alpha: f32, out: &mut Vec<Draw>) -> f32 {
        if let Some((tex,w,h)) = face {
            let scale = (185.0 / w.max(1) as f32).min(0.79);
            let width = w as f32 * scale;
            let height = h as f32 * scale;
            out.push(Draw::Tex {
                x, y: center_y - height / 2.0,
                w: width, h: height, tex, alpha,
            });
            return x + width;
        }
        x
    }

    fn draw_update_status_centered(&self, index: usize, x: f32, center_y: f32,
                                   max_w: f32, alpha: f32, out: &mut Vec<Draw>) {
        let (tex,w,h) = self.menu_textures[index];
        if w == 0 || h == 0 { return; }
        let scale = (max_w / w as f32).min(0.79);
        let height = h as f32 * scale;
        out.push(Draw::Tex {
            x, y: center_y - height / 2.0,
            w: w as f32 * scale, h: height, tex, alpha,
        });
    }

    fn draw_overlay(&self, out: &mut Vec<Draw>) {
        match self.overlay {
            ShelfOverlay::None => {}
            ShelfOverlay::Menu { row } => {
                let mut rows = MAIN_MENU_ROWS;
                if KEEP_SCREEN_ON.load(Ordering::Acquire) { rows[KEEP_SCREEN_ROW] = LET_SLEEP_TEXT; }
                self.draw_original_style_menu(0, &rows, row, out);
                let offset = crate::controls::scroll_offset(row, MAIN_MENU_ROWS.len());
                // About is the last row: on screen only once the list has scrolled to the end.
                if self.update_status == 1
                    && offset == MAIN_MENU_ROWS.len() - crate::controls::VISIBLE_ROWS {
                    // Scale to the available right-hand width, then center the
                    // resulting shorter glyph vertically within About's row.
                    let about = MAIN_MENU_ROWS.len() - 1;
                    self.draw_update_status_centered(106, 523.0,
                        settings_row_top(crate::controls::VISIBLE_ROWS)
                            + (about - offset) as f32 * QUICK_PITCH + 0.5 * QUICK_PITCH,
                        175.0, 0.70, out);
                }
            }
            ShelfOverlay::Library { row } => {
                self.draw_original_style_menu(5, &LIBRARY_ROWS, row, out);
            }
            ShelfOverlay::LibrarySaves { row } => {
                self.draw_original_style_menu(SAVES_HEADING, &SAVES_ROWS, row, out);
                self.draw_library_share_value(row, out);
            }
            ShelfOverlay::LibraryRomSync { row } => {
                self.draw_original_style_menu(ROM_SYNC_HEADING, &ROM_SYNC_ROWS, row, out);
            }
            ShelfOverlay::Settings { row } => {
                self.draw_original_style_menu(26, &SETTINGS_ROWS, row, out);
            }
            ShelfOverlay::GeneralSettings { row } => {
                let rows=self.general_rows();
                let keys:Vec<usize>=rows.iter().map(|id|match *id {
                    83=>16,84=>17,85=>18,156=>108,86=>19,87=>20,133=>SHELF_PICK_KEY,
                    DEBUG_LOG_TEXT=>DEBUG_LOG_KEY,_=>usize::MAX
                }).collect();
                self.draw_settings_menu(82,&rows,row,&keys,out);
            }
            ShelfOverlay::InterfaceSettings { row } => {
                self.draw_settings_menu(59, &INTERFACE_ROWS, row, &INTERFACE_KEYS, out);
            }
            ShelfOverlay::EmulationSettings { row } => {
                self.draw_settings_menu(50, &EMULATION_ROWS, row, &EMULATION_KEYS, out);
            }
            ShelfOverlay::PauseBfiSettings { row } => {
                self.draw_settings_menu(139, &BFI_ROWS, row, &BFI_KEYS, out);
            }
            ShelfOverlay::PauseEmulationSettings { row } => {
                // One value per visible row: an extra action sentinel
                // displaced ALL value glyphs by half a row and
                // desynchronised them from their carets.
                let keys: &[usize] = if self.pause_emulation_rows().len() < 4 {
                    &[10, 11, 12]
                } else if self.game.as_ref().is_some_and(GameSession::motion) {
                    &[10, 11, 12, MOTION_KEY]
                } else { &[10, 11, 12, SUN_KEY] };
                self.draw_settings_menu(50, self.pause_emulation_rows(), row, keys, out);
                // Identify the selected core without changing Slot's menu
                // layout or existing keycap typography.
                let (tex, w, h) = self.emulation_core_labels[self.selected_emulation_core().index()];
                // Match text_fit's 0.79x header scale and exactly the heading
                // baseline at y=33; right align to the same 32px inset.
                // Core names are short enough to never overlap the left title.
                let scale = 0.79f32;
                let fade = slot_ui::ease(
                    (self.menu_opened.elapsed().as_secs_f32() / 0.16).clamp(0.0, 1.0));
                out.push(Draw::Tex {
                    x: out_w() as f32 - 32.0 - w as f32 * scale, y: 33.0,
                    w: w as f32 * scale, h: h as f32 * scale,
                    tex, alpha: 0.68 * fade,
                });
            }
            ShelfOverlay::ScreenSettings { row } => {
                self.draw_original_style_menu(117, &SYSTEM_TITLES, row, out);
            }
            ShelfOverlay::ScreenSystemSettings {platform,row} => {
                let rows=self.shown_system_rows(platform);
                let keys=self.shown_system_keys(platform);
                self.draw_settings_menu(Self::screen_title(platform),&rows,row,&keys,out);
            }
            ShelfOverlay::LcdEffect { from, page: None, row } => {
                let pages = self.lcd_pages(from);
                let heading = if pages == &LcdPage::LCD[..] { LCD_HEADING } else { SCAN_HEADING };
                self.draw_original_style_menu(heading, &lcd_list(pages), row, out);
            }
            ShelfOverlay::LcdEffect { from, page: Some(page), row } => {
                self.draw_lcd_page(from, page, row, out);
            }
            ShelfOverlay::KokoPage { from, row, confirm } => {
                self.draw_koko_page(from, row, confirm, out);
            }
            ShelfOverlay::GameplaySettings { row } => {
                self.draw_settings_menu(33, &SHELF_GAMEPLAY_ROWS, row, &SHELF_GAMEPLAY_KEYS, out);
            }
            ShelfOverlay::About { row } => {
                // The native KONKR sticker stays intact, shifted up to make room
                // for two transparent menu rows and a non-focusable status line.
                out.push(Draw::Rect {
                    x: 0.0, y: 0.0, w: out_w() as f32, h: OUT_H as f32,
                    colour: opening(),
                });
                // Narrower than the 720 of the KONKR's 3:2 (4:3 640, Retroid
                // Pocket Classic 552, 1:1 480): the sticker shrinks to the
                // width and the rows keep their right margin. It once went
                // off-screen there: (out_w - STICKER_W) wrapped as a u32.
                let width = out_w() as f32;
                let narrower = (width - 720.0).min(0.0);
                if let Some(tex) = self.about_texture {
                    let scale = ((width - 24.0) / STICKER_W as f32).min(1.0);
                    let (w, h) = (STICKER_W as f32 * scale, STICKER_H as f32 * scale);
                    out.push(Draw::Tex {
                        x: (width - w) / 2.0,
                        y: 30.0, w, h,
                        tex, alpha: 1.0,
                    });
                }
                let fade = slot_ui::ease(
                    (self.menu_opened.elapsed().as_secs_f32() / 0.16).clamp(0.0, 1.0));
                let top = about_row_top();
                let cursor = if self.menu_cursor_y.is_finite() {
                    self.menu_cursor_y
                } else { top + row as f32 * QUICK_PITCH };
                out.push(Draw::Rect {
                    x: 0.0, y: cursor + 4.0, w: out_w() as f32,
                    h: QUICK_PITCH - 8.0,
                    colour: { let mut c = edge(); c[3] *= fade; c },
                });
                self.text_fit(if about_primary_action(self.update_status) == 21 {110} else {95},
                    37.0, top + 8.0, 590.0 + narrower, fade, out);
                self.text_fit(98, 37.0, top + QUICK_PITCH + 8.0, 475.0 + narrower, fade, out);
                self.text_fit(if self.update_auto {105}else{104},
                    592.0 + narrower, top + QUICK_PITCH + 8.0, 95.0, fade, out);
                // Equal first-pixel baselines: the third status line begins
                // exactly one QUICK_PITCH after the second line, rather than
                // being vertically centered using a different offset.
                // Its optional version is still centered against AVAILABLE.
                let status_top = top + 2.0 * QUICK_PITCH + 8.0;
                if matches!(self.update_status, 1 | 5) {
                    let (label_w, label_h) = {
                        let (_, w, h) = self.menu_textures[115];
                        (w.max(1) as f32, h as f32)
                    };
                    let status_center = status_top +
                        label_h * (0.79f32.min((420.0 + narrower) / label_w)) / 2.0;
                    let right = self.draw_update_value(self.update_version_face,
                        37.0, status_center, 0.90 * fade, out);
                    self.draw_update_status_centered(115, right + 17.0,
                        status_center, 600.0 + narrower - right, 0.78 * fade, out);
                } else {
                    let status = match self.update_status {
                        2 => 112, 3 => 114, 4 => 113, _ => 111,
                    };
                    let (_, w, h) = self.menu_textures[status];
                    let status_center = status_top +
                        h as f32 * (0.79f32.min((610.0 + narrower) / w.max(1) as f32)) / 2.0;
                    self.draw_update_status_centered(status, 37.0,
                        status_center, 610.0 + narrower, 0.78 * fade, out);
                }
                for (tex,w,x) in centred_hints(&self.menu_hints, LEGEND_GAP) {
                    out.push(Draw::Tex {
                        x, y: 427.0, w: w as f32, h: HINT_H as f32,
                        tex, alpha: fade,
                    });
                }
            }
            // Waiting out a second slot. tap: the paused game, no menu yet.
            ShelfOverlay::GameMenu { .. } if self.menu_reveal_at.is_some_and(|at| Instant::now() < at) => {}
            ShelfOverlay::EjectFailed { row } =>
                self.draw_original_style_menu(EJECT_FAILED_TEXT, &EJECT_FAILED_ROWS, row, out),
            ShelfOverlay::GameMenu { row } => {
                let linked = self.game.as_ref().is_some_and(GameSession::linked);
                let relaunch = self.game.as_ref().is_some_and(GameSession::requires_relaunch);
                let indices: Vec<usize> = pause_rows(linked, relaunch).iter()
                    .map(|item| pause_row_text(*item, relaunch)).collect();
                self.draw_original_style_menu(19, &indices, row, out);
            }
            ShelfOverlay::PauseSettings { row } => {
                self.draw_original_style_menu(26, &self.pause_settings_rows(), row, out);
            }
            ShelfOverlay::PauseScreenSettings { row } => {
                let items=self.pause_screen_page_rows();
                let keys: Vec<usize>=(0..items.len())
                    .filter_map(|index|self.pause_screen_page_key(index)).collect();
                self.draw_settings_menu(32, &items, row, &keys, out);
            }
            ShelfOverlay::PauseGameplaySettings { row } => {
                self.draw_settings_menu(33, &GAMEPLAY_ROWS, row, &GAMEPLAY_KEYS, out);
            }
            ShelfOverlay::Multiplayer => self.draw_multiplayer(out),
            ShelfOverlay::CartStudio => self.draw_cart_studio(out),
            ShelfOverlay::CartLibrary => self.draw_cart_library(out),
            ShelfOverlay::HexEntry => self.draw_hex_entry(out),
            ShelfOverlay::ControlsSettings { .. } | ShelfOverlay::ControlsPort { .. }
            | ShelfOverlay::LayoutPorts { .. } | ShelfOverlay::LayoutPort { .. }
            | ShelfOverlay::Hotkeys { .. } | ShelfOverlay::Cheats { .. } | ShelfOverlay::Shelves { .. } =>
                self.draw_controls(out),
            ShelfOverlay::Core => {
                self.draw_original_core_picker(out);
            }
            ShelfOverlay::States => {
                // Rendered separately as full-screen original Slot Polaroids.
            }
        }
    }

    /// Slot's original board/lid/socket/chip geometry and timelines.
    /// The picker state machine is the unmodified upstream core_picker.rs.
    fn draw_original_core_picker(&self, out: &mut Vec<Draw>) {
        let Some(picker) = self.picker else { return };
        let now = self.born.elapsed().as_millis() as u64;
        let progress = picker.openness(now);
        let lift = lift_of(progress);
        let shelf = &self.shelves[self.active];
        let (rest, scale) = shelf.selected_at();
        let platform = shelf.carts.get(shelf.index).map_or(Platform::Gba, |c| c.platform);
        let shape = shelf.carts.get(shelf.index).map_or(slot_ui::Body::Gba, slot_ui::body_of);
        let cart = slot_ui::shelf_cart_body(shape, rest, scale);
        let layout = slot_ui::board_layout_body(shape);
        let board = board_toward(cart, layout.rest, progress);
        let zoom = layout.zoom(board);

        if let Some(tex) = self.board_texture {
            out.push(Draw::Tex {
                x: board.x, y: board.y, w: board.w, h: board.h,
                tex, alpha: 1.0,
            });
        }
        for (i, core) in [picker.left(), picker.right()].into_iter().enumerate() {
            if !layout.sockets { break; }
            // A one-core system: its single socket only.
            if i == 1 && picker.right() == picker.left() { break; }
            let tex = self.socket_textures[core.index()];
            let (x, y) = layout.at(board, layout.socket_u[i], layout.socket_v);
            out.push(Draw::Tex {
                x: x.round(), y: y.round(),
                w: SOCKET_W as f32 * zoom, h: SOCKET_H as f32 * zoom,
                tex, alpha: 1.0,
            });
        }

        let chip = picker.chip(now);
        let u = layout.chip_u[0] + (layout.chip_u[1] - layout.chip_u[0]) * chip.across;
        if chip.lift > 0.0 {
            let (cx, cy) = layout.at(board,
                u + layout.shadow_at.0, layout.chip_v + layout.shadow_at.1);
            let (w, h) = (layout.shadow.0 * zoom, layout.shadow.1 * zoom);
            out.push(Draw::Tex {
                x: cx - w / 2.0, y: cy - h / 2.0, w, h,
                tex: self.chip_shadow, alpha: 0.6 * chip.lift * lift,
            });
        }
        let (chips, blank) = if layout.sockets {
            (&self.chip_textures, self.chip_blank)
        } else {
            let blank = match platform {
                // The Disk System's cores are the NES's: the same chips.
                Platform::Nes | Platform::Fds => self.home_chip_blanks[0],
                Platform::Snes => self.home_chip_blanks[1],
                // Neo Geo's own mould carries its own chip.
                Platform::NeoGeo => self.home_chip_blanks[3],
                Platform::Ngp => self.home_chip_blanks[4],
                Platform::Ws => self.home_chip_blanks[5],
                // PlayStation games borrow the Mega Drive shell.
                Platform::Md | Platform::Psx | Platform::Tgcd => self.home_chip_blanks[2],
                _ => self.pak_chip_blank,
            };
            (&self.pak_chip_textures, blank)
        };
        let tex = chip.seated.map(|core| chips[core.index()]).unwrap_or(blank);
        let (x, y) = layout.at(board, u, layout.chip_v - layout.hop * chip.lift);
        let body = grown(slot_ui::Placed {
            x: x + chip.shake, y,
            w: layout.chip.0 * zoom, h: layout.chip.1 * zoom,
        }, TURN_PAD as f32 * zoom);
        out.push(Draw::Turned {
            x: body.x.round(), y: body.y.round(),
            w: body.w, h: body.h, tex, alpha: 1.0, turn: chip.tip,
        });

        // The original lid slides up first (160ms), lifts and tilts (260ms)
        // and returns smoothly from any partial openness on B/A (320ms).
        let (lid, turn) = lid_toward(cart, slot_ui::lid_rest_body(shape), progress);
        let k = lid.w / slot_ui::lid_at(1.0).0.w;
        let (w, h) = (168.0 * k, 18.0 * k);
        out.push(Draw::Tex {
            x: lid.x + (lid.w - w) / 2.0,
            y: lid.y + lid.h + 29.0 * k - h / 2.0,
            w, h,
            tex: self.chip_shadow,
            alpha: 0.8 * lift,
        });
        let (mut behind,front)=self.clear_layers();
        // The board has left the cart: its lifted front shows only its own
        // plastic and label, not the board a clear shell shows on the shelf.
        if front.is_some() { behind = [None, None]; }
        let face=grown(lid,TURN_PAD as f32*lid.w/slot_ui::body_box(shape).0 as f32);
        for tex in behind.into_iter().flatten()
            .chain(front.or_else(||shelf.face(shelf.index))) {
            out.push(Draw::Turned {
                x:face.x,y:face.y,w:face.w,h:face.h,
                tex,alpha:1.0,turn,
            });
        }

        // Restore the original Slot keycap legends. The original positions
        // anchor Cancel to the board's left edge, Swap in the centre and
        // Choose to the board's right edge. Shrink uniformly only if needed
        // to preserve >=12px spacing on small screens / font changes.
        let widths = self.core_legend_faces.map(|(_, w)| w.saturating_sub(HINT_EDGE));
        let positions = crate::core_legend::positions(widths);
        for ((tex, w), (x, scale)) in self.core_legend_faces.into_iter().zip(positions) {
            let height = HINT_H as f32 * scale;
            out.push(Draw::Tex {
                x: x.round(),
                y: crate::core_legend::ROW_Y[0] + (HINT_H as f32 - height) / 2.0,
                w: w as f32 * scale,
                h: height,
                tex,
                alpha: lift,
            });
        }
        // Second row: X File names, Y Backups (not on a launcher shelf: no
        // slot-managed saves), R1 Rescrape label, L1 Delete.
        let launcher = shelf.carts.get(shelf.index).is_some_and(|c| c.platform.external());
        let shown: Vec<(slot_gfx::TexId, u32)> = self.core_legend_extra.iter().enumerate()
            .filter(|(i, _)| !(launcher && *i == 1))
            .map(|(_, f)| *f).collect();
        let widths: Vec<u32> = shown.iter().map(|(_, w)| w.saturating_sub(HINT_EDGE)).collect();
        for ((tex, w), (x, scale)) in shown.into_iter().zip(crate::core_legend::extra_row(&widths)) {
            let height = HINT_H as f32 * scale;
            out.push(Draw::Tex {
                x: x.round(),
                y: crate::core_legend::ROW_Y[1] + (HINT_H as f32 - height) / 2.0,
                w: w as f32 * scale,
                h: height,
                tex,
                alpha: lift,
            });
        }
    }

    /// Android removes the Polaroid's RetroArch copy too.
    fn forget_polaroid(&self, core: &str, stamp: &str) {
        if let Some(uri) = self.requested_uri.as_deref() {
            let event = serde_json::json!({
                "uri": uri, "core": core, "deleted_stamp": stamp
            }).to_string();
            SAVE_SYNC.lock().unwrap_or_else(|e| e.into_inner()).push_back(event);
        }
    }

    fn delete_selected_polaroid(&mut self) {
        let mut deleted=None;
        if let (Some(game),Some(p))=(self.game.as_mut(),self.polaroids.as_mut()) {
            if let Some(entry)=p.selected() {
                if let Err(err)=game.delete_manual(&entry.stamp) {
                    set_error_message(text::delete_state(), &err);
                    p.keep();
                } else {
                    deleted=Some((game.core_kind().as_str(), entry.stamp.clone()));
                    p.remove_selected();
                }
            }
        }
        if let Some((core,stamp))=deleted { self.forget_polaroid(core,&stamp); }
        if self.polaroids.as_ref().is_some_and(|p|p.is_empty()) {
            self.overlay=ShelfOverlay::None;
        } else {
            self.update_polaroid_title();
        }
    }

    fn update_polaroid_title(&mut self) {
        let Some(p)=self.polaroids.as_mut() else {return;};
        let title=if p.confirming() { slot_ui::CONFIRM_TITLE.to_owned() }
            else { p.title(&stamp_now()) };
        let face=title_face(&title);
        let tex=match self.polaroid_title_texture {
            Some(tex)=>{
                self.gpu.update_face(tex, &face);
                tex
            }
            None=>{
                let tex=self.gpu.create_face(&face);
                self.polaroid_title_texture=Some(tex);
                tex
            }
        };
        p.set_title_face(Some(tex));
    }

    fn open_polaroids(&mut self) {
        let Some(game)=self.game.as_ref() else {return;};
        let entries=game.history();
        if entries.is_empty() {
            notify(text::no_save_states(
                &self.controls.hotkeys.label(crate::controls::Action::SaveState)));
            return;
        }
        let mut polaroids=Polaroids::new(entries);
        let mut faces=Vec::new();
        for (index,entry) in polaroids.entries.iter().enumerate() {
            let face=photo_face(entry);
            let tex=if let Some(tex)=self.photo_textures.get(index).copied() {
                self.gpu.update_face(tex, &face);
                tex
            } else {
                let tex=self.gpu.create_face(&face);
                self.photo_textures.push(tex);
                tex
            };
            faces.push(tex);
        }
        polaroids.set_faces(faces);
        let hints=[("B","Back"),("Y","Delete"),("A","Load"),("X","Undo")];
        let legend: Vec<_> = hints.iter().chain(slot_ui::CONFIRM_LEGEND.iter())
            .enumerate().map(|(index, (key, label))| {
                let face=hint_face(crate::controls::menu_keycap(key, self.controls.menu_swap_ab),label);
                if let Some(tex)=self.polaroid_legend.get(index).copied() {
                    self.gpu.update_face(tex, &face);
                    tex
                } else {
                    let tex=self.gpu.create_face(&face);
                    self.polaroid_legend.push(tex);
                    tex
                }
            }).collect();
        polaroids.set_hint_faces(legend[..hints.len()].to_vec());
        polaroids.set_confirm_faces(legend[hints.len()..].to_vec());
        if game.undo_available() {polaroids.set_undo(Some("undo"));}
        self.polaroids=Some(polaroids);
        self.update_polaroid_title();
        self.overlay=ShelfOverlay::States;
    }

    // 400ms hold then the original accelerated 110/85/65/50ms repeat
    // in Slot-owned menus. Android key repeats are filtered at MainActivity.
    fn tick_menu_repeat(&mut self) {
        let Some((key,due,count))=self.menu_held else {return};
        // A and X repeat only on the Search keyboard: never once it's closed.
        if matches!(self.overlay,ShelfOverlay::None) || (matches!(key,96|99) && !self.keyboard_repeats(key)) {
            self.menu_held=None;
            return;
        }
        let now=self.born.elapsed().as_millis() as u64;
        if now<due {return;}
        const GAPS:[u64;4]=[110,85,65,50];
        self.menu_held=Some((key,now+GAPS[count.min(3)],count+1));
        self.menu_repeat_dispatch=true;
        self.handle(Input::Key(key,true));
        self.menu_repeat_dispatch=false;
    }
    fn draw(&mut self, vsync_frame_ns: i64, mut on_pcm_ready: impl FnMut()) {
        if !self.gpu.graphics_ready() { return; }
        // Includes Slot-side input/menu/RA/status preparation in "other_us".
        // The enclosing JNI caller's library gate and later EGL swap remain
        // outside the scope; Kotlin times the broader nativeDrawFrame call.
        let phase_native_started = Instant::now();
        LINK_ACTIVE.store(self.game.as_ref().is_some_and(|game| game.linked()), Ordering::Release);
        self.tick_menu_repeat();
        self.tick_lcd_params();
        self.pump_koko_events();
        self.prepare_koko_faces();
        self.refresh_system_status();
        self.poll_shelf_wallpapers();
        // Poll the already-running achievement evaluator without blocking GL.
        // Only Android's foreground UI displays notices; the worker never
        // touches JNI, an Activity, the renderer or the filesystem here.
        if let Some(service) = self.ra_service.as_ref() {
            let status = service.sync_status();
            let progress = service.sync_progress();
            let pending = service.sync_pending();
            let unsaved = service.has_unsaved_awards();
            let key = u64::from(status as u8)
                | (u64::from(progress.map_or(256u16, u16::from)) << 8)
                | ((pending as u64) << 24)
                | ((unsaved as u64) << 25);
            if RA_STATUS_KEY.swap(key, Ordering::AcqRel) != key {
                let snapshot = serde_json::json!({
                    "state": format!("{status:?}"),
                    "pending": pending,
                    "unsaved": unsaved,
                    "progress": progress,
                }).to_string();
                *RA_STATUS.lock().unwrap_or_else(|e| e.into_inner()) = Some(snapshot);
            }
            // Bound per-frame overhead and pending Android UI messages.
            for _ in 0..4 {
                let Some(notice) = service.take_notice() else { break };
                let payload = ra_notice_payload(
                    &notice.title, &notice.detail,
                    notice.kind == slot_achievements::NoticeKind::Earned,
                    notice.badge.as_deref(),
                );
                let mut queue = RA_NOTICES.lock().unwrap_or_else(|e| e.into_inner());
                queue_ra_notice(&mut queue, payload);
            }
        }
        let now = Instant::now();
        // After an idle gap (the settled shelf draws at 4 Hz) the first frame
        // advances one display frame, not a 50 ms jump: a scroll that wakes
        // the carousel then starts as smoothly as one that continues.
        let elapsed = (now - self.last).as_secs_f32();
        let mut dt = if elapsed > 0.1 && self.game.is_none() { 1.0 / 60.0 }
            else { elapsed.min(0.05) };
        self.last = now;
        let mut cover_with_hold = false;

        // Measure real libretro simulation FPS independently of the optional
        // performance HUD. No display toggles or simulation timing changes.
        // The 1Hz snapshot is read on Android's existing 100ms UI heartbeat.
        if self.game.is_some() {
            let show_fps = self.current_emulation().show_fps;
            if show_fps {
                PERF_ACTIVE.store(true, Ordering::Release);
            } else if PERF_ACTIVE.swap(false, Ordering::AcqRel) {
                *PERF_STATUS.lock().unwrap_or_else(|e| e.into_inner()) = None;
            }
            self.perf_rendered += 1;
            let span = self.perf_last.elapsed().as_secs_f64();
            if span >= 1.0 {
                let emu = self.perf_emulated as f64 / span;
                let render = self.perf_rendered as f64 / span;
                let catchup = 100.0 * self.perf_catchup as f64 /
                    self.perf_rendered.max(1) as f64;
                let (target, core, linked) = self.game.as_ref().map_or(
                    (60.0, "none", false),
                    |g| (g.fps, g.core_kind().as_str(), g.linked()));
                let profile = self.current_emulation();
                let requested = profile.run_ahead_frames;
                let probe = self.game.as_mut()
                    .map(|g| g.take_runahead_probe()).unwrap_or_default();
                *EMULATION_DIAGNOSTICS.lock().unwrap_or_else(|e|e.into_inner()) =
                    Some(format!(
                        "core={core} emu_fps={emu:.3} target_fps={target:.3} display_callbacks_fps={render:.3} catchup_percent={catchup:.1} pacing_mode=retroarch frame_debt_ms={:.3} emu_step0_1s={} emu_step1_1s={} emu_step_multi_1s={} runahead_requested={} runahead_calls={} runahead_snapshot_us={} runahead_speculative_us={} runahead_restore_us={} runahead_max_us={} runahead_failures={} runahead_second_instance_calls={} runahead_preemptive_rollbacks={} ra_sync_rate_adjust={:.5} ra_display_hz={:.3} frame_delay_ms={:.1} ra_loop={} linked={linked}",
                        self.game_accum * 1000.0,
                        self.perf_step0, self.perf_step1, self.perf_step_multi,
                        requested, probe.calls, probe.snapshots_us,
                        probe.speculative_us, probe.restores_us, probe.max_us,
                        probe.failures, probe.second_instance_calls,
                        probe.preemptive_rollbacks, self.ra_adjust,
                        self.ra_sync_steps.display_hz(
                            f64::from(DISPLAY_REFRESH_MILLIHZ.load(Ordering::Acquire)) / 1000.0),
                        self.frame_delay.delay_ns() as f64 / 1e6,
                        if RA_SWAP_LOOP.load(Ordering::Acquire) { "swap" } else { "vsync" }));
                if show_fps {
                    *PERF_STATUS.lock().unwrap_or_else(|e|e.into_inner()) =
                        Some(format!("EMU {emu:.1}/{target:.1} | DISPLAY {render:.1} | CATCHUP {catchup:.0}%"));
                }
                self.perf_last = now;
                self.perf_rendered = 0;
                self.perf_emulated = 0;
                self.perf_catchup = 0;
                self.perf_step0 = 0;
                self.perf_step1 = 0;
                self.perf_step_multi = 0;
            }
        } else {
            self.perf_last = now;
            self.perf_rendered = 0;
            self.perf_emulated = 0;
            self.perf_catchup = 0;
            self.perf_step0 = 0;
            self.perf_step1 = 0;
            self.perf_step_multi = 0;
            *EMULATION_DIAGNOSTICS.lock().unwrap_or_else(|e|e.into_inner()) = None;
            if PERF_ACTIVE.swap(false, Ordering::AcqRel) {
                *PERF_STATUS.lock().unwrap_or_else(|e|e.into_inner()) = None;
            }
        }

        // RetroArch Frame Delay: wait after VSync before reading the buttons,
        // so the core runs on fresher input for the same refresh.
        self.frame_delay_used_ns = self.frame_delay_wanted(vsync_frame_ns);
        if let Some(delay) = self.frame_delay_used_ns {
            let wait = (vsync_frame_ns + delay - crate::ra_sync::monotonic_ns()).min(delay);
            if wait > 0 { std::thread::sleep(Duration::from_nanos(wait as u64)); }
        }
        let events: Vec<Input> = INPUT
            .lock()
            .unwrap_or_else(|poison| poison.into_inner())
            .drain(..)
            .collect();
        for event in events {
            self.handle(event);
        }
        if self.game.is_none() && !self.inserted && self.progress <= 0.0
            && APPS_CHANGED.swap(false, Ordering::AcqRel)
        {
            self.rebuild_apps();
        }
        self.publish_menu_keys();
        self.poll_multiplayer();
        if self.picker.is_some_and(|p| p.finished(self.born.elapsed().as_millis() as u64)) {
            self.picker = None;
            self.overlay = ShelfOverlay::None;
        }
        if self.menu_reveal_at.is_some_and(|at| Instant::now() >= at) {
            self.menu_reveal_at = None;
            self.menu_seen = 0; // the menu's own fade-in, now
        }
        if !matches!(self.overlay, ShelfOverlay::GameMenu { .. }) { self.menu_reveal_at = None; }
        // slot. original: the slot rises with the in-game menu and slides
        // back down as the game resumes, over a power-on's 220 ms.
        if self.game.is_none() || matches!(self.overlay, ShelfOverlay::States | ShelfOverlay::Multiplayer) {
            self.footer = 0.0;
            self.screen_closing = false;
            self.screen_direct = false;
        } else {
            let step = dt / SCREEN_POWER_ON_S;
            self.footer = if self.screen_panel() && !self.screen_closing { (self.footer + step).min(1.0) }
                else { (self.footer - step).max(0.0) };
            // Leaving the Screen page: once the slot is down, Settings (or
            // the game, when its hotkey opened it).
            if self.screen_closing && self.footer <= 0.0 {
                self.screen_closing = false;
                if self.screen_panel() {
                    self.overlay = if self.screen_direct { ShelfOverlay::None }
                        else { ShelfOverlay::PauseSettings { row: 0 } };
                }
            }
            if !self.screen_panel() { self.screen_direct = false; self.screen_hotkey_held = false; }
        }
        // Multiplayer's LAN / WAN knob slides over 220 ms, as the slot.
        {
            let wan = if self.link_inet.internet || self.link_inet.entry.is_some() { 1.0 } else { 0.0 };
            if matches!(self.overlay, ShelfOverlay::Multiplayer) {
                let step = dt / SCREEN_POWER_ON_S;
                self.net_switch_t = if wan > self.net_switch_t { (self.net_switch_t + step).min(wan) }
                    else { (self.net_switch_t - step).max(wan) };
            } else {
                self.net_switch_t = wan;
            }
        }
        self.prepare_controls();
        self.prepare_cart_studio();
        self.prepare_hex_entry();
        self.prepare_cart_library();
        // Update full-screen menus and spring-smooth the selection bar.
        // Keep animation entirely in rendering: never delay controller input.
        let (kind, selected, count) = self.menu_cursor();
        // A page of more than six rows shows six and scrolls: the bar
        // follows the selected row within them (Controls' are already so).
        let offset = crate::controls::scroll_offset(selected, count);
        let (selected, count) = (selected - offset, count.min(crate::controls::VISIBLE_ROWS));
        if kind != self.menu_seen {
            self.menu_seen = kind;
            self.menu_opened = now;
            if count > 0 {
                self.menu_cursor_y = (if kind == 17 { about_row_top() }
                    else { self.menu_rows_top(count) }) + selected as f32 * QUICK_PITCH;
            }
        } else if count > 0 {
            let goal = (if kind == 17 { about_row_top() }
                else { self.menu_rows_top(count) }) + selected as f32 * QUICK_PITCH;
            let response = 1.0 - (-dt * 24.0).exp();
            self.menu_cursor_y += (goal - self.menu_cursor_y) * response;
        }

        // Upstream CRT: 160ms extinction, 350ms black hold, 450ms ejection.
        // Do not move the cart during screen power-off or the blank hold.
        if self.exiting_screen || self.eject_hold_remaining > 0.0 {
            if self.exiting_screen {
                self.screen_power = (self.screen_power - dt / SCREEN_POWER_OFF_S).max(0.0);
            } else {
                self.eject_hold_remaining = (self.eject_hold_remaining - dt).max(0.0);
            }
            self.gpu.set_screen_power(self.screen_power);
            if !self.exiting_screen && self.game.is_none() {
                // Keep the GPU on the shelf's workload through the black hold:
                // a frozen (dt = 0) shelf frame is drawn over the hold picture
                // at 1/255 opacity, so its textures are really sampled (an
                // occluded draw would be culled) and the GPU clock stays up.
                cover_with_hold = true;
                dt = 0.0;
            } else {
                let mut commands = Vec::new();
                self.push_hold_scene(&mut commands);
                self.gpu.fit(self.size);
                self.gpu.begin_frame();
                self.gpu.draw_list(&commands);
                self.gpu.end_frame(self.size);
                if self.screen_power <= 0.0 { self.exiting_screen = false; }
                return;
            }
        }
        if self.game.is_some() {
            self.screen_power = (self.screen_power + dt / SCREEN_POWER_ON_S).min(1.0);
            self.gpu.set_screen_power(self.screen_power);
        }
        // Holding physical MENU saves, ejects, and returns to shelf without
        // requiring a second keypress or sending MENU to libretro.
        if self.game.is_some()
            && self.mode_down_at.is_some_and(|t| t.elapsed().as_millis() >= 650)
        {
            self.mode_down_at = None;
            crate::game::log_launch_timing(&format!(
                "Exit requested by held MODE key (rewind_held={})", self.rewind_held));
            self.handle(Input::Exit);
        }

        // A long A press skips loading the auto-save state, but preserves SRAM.
        // At least 400ms must pass before treating a held A as a fresh launch.
        if let Some(when) = self.a_down_at {
            if when.elapsed().as_millis() >= 400 {
                self.fresh_launch = true;
                self.a_down_at = None;
            }
        }
        // Mirror original Slot: the cartridge seats at 450ms and remains
        // seated until 730ms (or until the core is ready, if later).
        // Use the hold to initialize mGBA/gpSP and restore SRAM/auto-state
        // instead of running this work only AFTER the insertion has ended.
        if self.inserted && self.game.is_none() {
            // Read wall time, not accumulated clipped frame dt: a slow core
            // load must be hidden INSIDE the hold, not added after it.
            let inserted_for = self.insert_started.map_or(0.0, |t| t.elapsed().as_secs_f32());
            if inserted_for >= SEATED_AT && self.a_down_at.is_none()
                && self.pending_game.is_none()
            {
                if let Some(local) = self.prepared_rom.take() {
                    self.prepare_game_core(&local);
                }
            }
            // Re-read wall time after core.load() and save-state import.
            let inserted_for = self.insert_started.map_or(0.0, |t| t.elapsed().as_secs_f32());
            if inserted_for >= INSERT_S {
                if let Some(session) = self.pending_game.take() {
                    crate::game::log_launch_timing(&format!(
                        "Start CRT: {}ms since A (upstream target 730ms)",
                        self.insert_started.map_or(0, |at| at.elapsed().as_millis())
                    ));
                    self.buttons = 0;
                    // RETROARCH resamples to 48kHz; open AudioTrack there once.
                    let ra_sync = !session.linked();
                    SAMPLE_RATE.store(if ra_sync { crate::ra_sync::OUTPUT_RATE }
                        else { session.sample_rate }, Ordering::Release);
                    self.ra_resampler.reset();
                    self.ra_sync_steps.reset();
                    let mut session = session;
                    let top = session.sun_top();
                    session.set_sun(self.current_emulation().sun(light_sensor(), top));
                    apply_motion(Some(&session), self.current_emulation().motion());
                    self.game = Some(session);
                    // Focus and Recents were persisted during core
                    // preparation; avoid synchronous IO/rebuilding the
                    // carousel in the first game-frame callback.
                    self.game_accum = 0.0;
                    self.apply_game_look();
                    // The exact Slot upstream geometry: GB/GBC 160x144
                    // is centred within the 240x160 libretro canvas.
                    // An LCD Effect holds the game at Integer.
                    self.video_mode = self.chosen_video_mode();
                    self.apply_video_geometry();
                    self.keep_lcd_integer();
                    self.screen_power = 0.0;
                    self.exiting_screen = false;
                    self.gpu.set_screen_power(0.0);
                    PLAYING.store(true, Ordering::Release);
                    LOWER_SCREEN.store(self.settings.lower_screen, Ordering::Release);
        SCREEN_TIMEOUT.store(self.settings.screen_timeout, Ordering::Release);
                }
            }
        }

        if self.game.is_some() && matches!(self.overlay, ShelfOverlay::States) {
            // Polaroids are a full-screen, paused overlay. Render once per
            // display frame (not from a key event) and never advance libretro
            // or enqueue audio while browsing saved states.
            self.game_accum = 0.0;
            let mut commands = Vec::new();
            if let Some(p) = self.polaroids.as_mut() {
                p.set_undo(self.game.as_ref()
                    .is_some_and(|game| game.undo_available())
                    .then_some("undo"));
                p.draw(None, Printed::default(), None, Printed::default(), &mut commands);
            }
            self.gpu.fit(self.size);
            self.gpu.begin_frame();
            self.gpu.draw_list(&commands);
            self.gpu.end_frame(self.size);
            return;
        }
        if self.game.is_some() && matches!(self.overlay,
            ShelfOverlay::GameMenu { .. } | ShelfOverlay::EjectFailed { .. } | ShelfOverlay::Multiplayer |
            ShelfOverlay::PauseSettings { .. } | ShelfOverlay::PauseScreenSettings { .. } |
            ShelfOverlay::PauseGameplaySettings { .. } | ShelfOverlay::PauseEmulationSettings { .. } | ShelfOverlay::PauseBfiSettings { .. } |
            ShelfOverlay::LayoutPorts { game: true, .. } | ShelfOverlay::LayoutPort { game: true, .. } |
            ShelfOverlay::Cheats { .. } | ShelfOverlay::LcdEffect { .. } | ShelfOverlay::KokoPage { .. }) {
            // A paused game is drawn at full light (no Black Frame Insertion).
            self.gpu.set_picture_gain(1.0);
            self.bfi_gain = 1.0;
            // Coordinate the pause with the remote game. Without this
            // the other Cable peer times out and gpSP RFU can drift.
            if let Some(game) = self.game.as_mut() { game.set_link_paused(true); }
            // No libretro frames are evaluated while a native overlay is
            // visible. Poll transport atomics here as well; otherwise a remote
            // End Link or a broken socket is invisible until the local player
            // closes the menu, potentially leaving a permanent "Linked" UI.
            if let Some(fault) = self.game.as_ref().and_then(GameSession::link_fault) {
                self.peer_link_stopped(fault);
            }
            self.game_accum = 0.0;
            // The paused game as it plays: under its overlay, which the
            // Screen page changes live.
            let bezel = self.game_bezel();
            let mut commands = vec![Draw::Game];
            if let Some((tex,[x,y,w,h])) = bezel {
                commands.push(Draw::Tex { x,y,w,h,tex,alpha:1.0 });
            }
            self.draw_overlay(&mut commands);
            // The original Slot app draws the HUD AFTER draw_game_menu()
            // (app.rs), including during its Linked animation. The four
            // cyan/purple chain badges are already loaded into our Hud but
            // used to disappear behind the Multiplayer overlay because we
            // skipped this final HUD pass. Keep the exact upstream z-order.
            // The Screen page shows the game, and its toasts (Integer,
            // Original Ratio, Stretch) at the top as in game.
            if matches!(self.overlay, ShelfOverlay::Multiplayer) || self.screen_panel() {
                self.hud.draw(self.born.elapsed().as_millis() as u64, &mut commands);
            }
            self.gpu.fit(self.size);
            self.gpu.begin_frame();
            self.gpu.draw_list(&commands);
            self.gpu.end_frame(self.size);
            return;
        }
        if self.game.is_some() && self.select_down_at.is_some_and(
            |at| at.elapsed().as_millis() >= SELECT_CHORD_MS)
            && !self.select_chorded && !self.select_forwarded
        {
            self.select_forwarded = true;
            self.buttons |= ButtonMask::SELECT;
        }
        let profile = self.current_emulation();
        // Only a game draws its bezel: fitting one on the shelf, each time
        // the selected cart's system changed, held a shelf switch ~200ms on
        // the KONKR (beta41 bench); the game's first frame fits it.
        let bezel = if self.game.is_some() { self.game_bezel() } else { None }; // resolved before mutably borrowing GameSession
        let cart_platform=self.current_cart_platform();
        let live=self.live_game_options(); // Copy, zero allocations on 60/120Hz callback
        FF_AUDIO_ENABLED.store(live.ff_sound,Ordering::Release);
        if live.ff_speed == 0 && (self.ff_held || self.ff_latched) {
            // Fast Forward was set to Off while held or latched: a 0x
            // multiplier would freeze the game, so drop back to 1x.
            self.ff_held = false;
            self.ff_latched = false;
            AUDIO_SPEED_PERMILLE.store(1000, Ordering::Release);
            self.hud.set_ff(FfState::Off);
        }
        // Android's frame callback switches GLSurfaceView to Choreographer
        // frame requests while a solo game runs (RetroArch pacing). No engine
        // work or GL resource ownership ever leaves the GL render thread.
        // Linked sessions keep continuous rendering and wall-clock pacing.
        let solo = self.game.as_ref().is_some_and(|session| !session.linked());
        DISPLAY_SYNC.store(solo, Ordering::Release);
        RA_SWAP_LOOP.store(solo && !profile.responsive_loop, Ordering::Release);
        // Grab clear-cart textures before borrowing the mutable emulator
        // session. They are used only for the 220ms CRT start transition.
        let (transition_back, transition_front) = self.clear_layers();
        let a12_native_started = Instant::now();
        let mut frame_phases = crate::frame_phases::FramePhaseSample::default();
        self.apply_layouts(live.turbo);
        let blending = self.game_blending(cart_platform);
        if let Some(game) = self.game.as_mut() { game.set_frame_blending(blending); }
        let dither = cart_platform == Platform::Md && self.game_dither();
        if self.tilt_on {
            let [x, y] = self.tilt.step(slot_retro::sensors::gravity());
            self.gpu.set_light(x, y);
        }
        // The slot sliding back down over the game just resumed.
        let mut footer_draws = Vec::new();
        self.draw_game_footer(&mut footer_draws);
        // Before this frame's input reaches the core.
        if self.game.is_some() { self.select_goes_live(); }
        // The Thor lower screen as a mouse or light gun.
        // While a menu is over the game the pad is back (the menu, and the
        // game after it, are driven with it), and plugged again as play
        // resumes - quietly, unlike a tab change (review 2026-11-29).
        let running = self.controls_moment().playing;
        if let Some(session) = self.game.as_mut() {
            let (wanted, pointer) = crate::pointer_input::take_frame();
            let mode = if running { wanted } else { crate::pointer_input::NONE };
            if let Some(change) = session.set_pointer(mode, pointer) {
                if !running {
                    self.pointer_paused = true;
                } else if std::mem::take(&mut self.pointer_paused) && change.device.is_some() {
                    // Back from the menu: no news.
                } else {
                    let port = change.port + 1;
                    notify(Notice::flash(match &change.device {
                        Some(name) => format!("Port {port}: {}", cut(name, notify::LINE - 8)),
                        None => format!("Port {port}: pad"),
                    }).topic("pointer"));
                }
            }
        }
        if let Some(session) = self.game.as_mut() {
            // Resume only after the remote has also left its pause menu;
            // LinkPlay::frame holds either core while peer_paused is true.
            session.set_link_paused(false);
            // In-game HUD replaces the shelf chrome; never let the upper
            // Android indicators remain visible on the first game frame.
            SHELF_INDICATOR_FLAGS.store(0, Ordering::Release);
            let mut stepped = 0;
            let mut peer_fault = None;
            // Full light unless Black Frame Insertion chooses otherwise below.
            self.bfi_gain = 1.0;
            // RETROARCH mode runs Run-Ahead as RetroArch's Preemptive Frames.
            let mut preemptive = false;
            if self.rewind_held {
                self.ra_clock.reset();
                self.ra_sync_steps.reset();
                // Rewind is mutually exclusive with forward libretro frames.
                // Restore up to 3 historical snapshots per render frame and
                // never pass rewound audio into the normal AudioTrack.
                self.game_accum = 0.0;
                // At 1x this restores 10 snapshots/s; at 2x (upstream feel)
                // 20/s; at 5x, 50/s. Native Slot replays ~60 of its 30
                // captures per second. Each restored state
                // refreshes just one video frame, with no forward PCM or
                // speculative Run-Ahead; keep bounded work per callback.
                let rewind_period = crate::settings::rewind_step_seconds(live.rewind_speed);
                self.rewind_accum = (self.rewind_accum + dt).min(0.30);
                while self.rewind_accum >= rewind_period && stepped < 3 {
                    self.rewind_accum -= rewind_period;
                    let rewind_started = Instant::now();
                    let rewound = session.rewind_step();
                    frame_phases.rewind_work_us = frame_phases.rewind_work_us
                        .saturating_add(rewind_started.elapsed().as_micros() as u64);
                    if !rewound {
                        self.rewind_accum = 0.0;
                        break;
                    }
                    stepped += 1;
                }
                AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
                self.hud.show(HudKind::Rewind, session.rewind_fill(), false,
                    self.born.elapsed().as_millis() as u64);
            } else {
                // Original Slot offers 2/3/4/6x, independent of display Hz.
                let fast = self.ff_held || self.ff_latched;
                let multiplier = if fast { f64::from(live.ff_speed) } else { 1.0 };
                let period = 1.0 / session.fps;
                // RETROARCH: the display refresh clocks the core whenever the
                // panel is within RetroArch's 5% timing skew of the core rate.
                // Audio is always resampled to 48kHz in solo play (also while
                // fast-forwarding) so the AudioTrack is never rebuilt.
                let ra_sync = !session.linked();
                let display_hz = f64::from(DISPLAY_REFRESH_MILLIHZ.load(Ordering::Acquire)) / 1000.0;
                // Black Frame Insertion: N refreshes per game frame, the
                // core clocked by every Nth refresh (as RetroArch's BFI).
                let bfi = (ra_sync && !fast && self.settings.bfi_for(cart_platform))
                    .then(|| bfi_refreshes(display_hz, session.fps)).flatten();
                HIGH_REFRESH_WANTED.store(ra_sync && self.settings.bfi_for(cart_platform), Ordering::Release);
                let bfi_n = f64::from(bfi.unwrap_or(1));
                let ra_display_clocked = ra_sync && !fast
                    && crate::ra_sync::display_can_clock_core(display_hz / bfi_n, session.fps);
                let wanted_rate = if ra_sync { crate::ra_sync::OUTPUT_RATE } else { session.sample_rate };
                let current_rate = SAMPLE_RATE.load(Ordering::Acquire);
                if current_rate != 0 && current_rate != wanted_rate {
                    // Mode switched mid-game: never play PCM at the wrong rate.
                    SAMPLE_RATE.store(wanted_rate, Ordering::Release);
                    AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
                    AUDIO_OUT_QUEUED_FRAMES.store(0, Ordering::Release);
                    self.ra_resampler.reset();
                }
                let ra_ratio = if ra_sync {
                    let core_rate = f64::from(session.sample_rate);
                    let base = if ra_display_clocked {
                        crate::ra_sync::base_ratio(core_rate, session.fps,
                            self.ra_sync_steps.display_hz(display_hz) / bfi_n)
                    } else { f64::from(crate::ra_sync::OUTPUT_RATE) / core_rate };
                    self.ra_adjust = if fast { 1.0 } else {
                        let fifo_frames = AUDIO.lock().unwrap_or_else(|e| e.into_inner()).len() / 2;
                        let track = AUDIO_OUT_QUEUED_FRAMES.load(Ordering::Acquire).max(0) as usize;
                        let capacity = AUDIO_OUT_CAPACITY_FRAMES.load(Ordering::Acquire).max(0) as usize;
                        crate::ra_sync::rate_control_adjust(fifo_frames + track, capacity)
                    };
                    base * self.ra_adjust
                } else {
                    self.ra_adjust = 1.0;
                    self.ra_resampler.reset();
                    1.0
                };
                // When the panel cannot clock the core, accumulate UI VSync
                // time instead of GL wall time (RA CLOCK).
                let ra_clock = ra_sync && !ra_display_clocked && !fast;
                let ra_elapsed = if ra_clock {
                    self.ra_clock.sample(vsync_frame_ns, f64::from(dt))
                } else {
                    self.ra_clock.reset();
                    f64::from(dt)
                };
                // Preemptive Frames: only real frames are shown, and the core
                // rolls back and replays only when the buttons change.
                preemptive = ra_sync && !fast;
                session.set_preemptive_frames(
                    if preemptive { profile.run_ahead_frames } else { 0 });
                // A11: this is the *same* double-GBA lockstep on both ends,
                // even for equal ROMs. One late packet must not make gameplay
                // and audio permanently lose an emulated frame. Restrict
                // recovery to mGBA Cable; gpSP and solo retain their policy.
                let mgba_cable_pacing = session.linked()
                    && session.core_kind() == Core::Mgba && !fast
                    && MGBA_CABLE_RECOVERY.load(Ordering::Acquire);
                if ra_display_clocked {
                    // No fractional debt: run exactly the refreshes that elapsed.
                    let refreshes = if RA_SWAP_LOOP.load(Ordering::Acquire) {
                        self.ra_sync_steps.swap_paced_steps(vsync_frame_ns, display_hz)
                    } else {
                        self.ra_sync_steps.steps(vsync_frame_ns, display_hz)
                    };
                    // BFI: a game frame on every Nth refresh, the picture lit
                    // on the first refreshes of each and dark on the rest.
                    let frames = match bfi {
                        Some(n) => {
                            let n64 = u64::from(n);
                            let before = self.bfi_phase;
                            self.bfi_phase = self.bfi_phase.wrapping_add(refreshes as u64);
                            let (boost, dark, darks) = self.settings.bfi_plan(n);
                            self.bfi_gain = if self.bfi_phase % n64 < u64::from(n - darks) { boost } else { dark };
                            (self.bfi_phase / n64 - before / n64) as usize
                        }
                        None => { self.bfi_phase = 0; refreshes }
                    };
                    self.game_accum = period * frames as f64;
                } else if mgba_cable_pacing {
                    self.ra_sync_steps.reset();
                    self.game_accum = crate::settings::frame_debt_mgba_cable(
                        self.game_accum, f64::from(dt), period);
                } else if ra_clock {
                    self.game_accum = crate::settings::frame_debt_ra_clock(
                        self.game_accum, ra_elapsed, multiplier, period);
                } else {
                    self.game_accum = crate::settings::frame_debt(
                        self.game_accum, f64::from(dt), multiplier, fast);
                }
                // RA CLOCK commits strictly one frame per callback: two-frame
                // catch-up measured worse motion and controls on the KONKR.
                let frame_limit = if ra_display_clocked || mgba_cable_pacing { 2 }
                    else if fast { usize::from(live.ff_speed) * 4 }
                    else if ra_clock { 1 } else { 4 };
                // A13.1: revert the experimental second-frame budget.
                // Real-world A13 KONKR/AVD tests suffered repeated Link
                // wait_peer stalls and severe AudioTrack starvation.
                // A12's A11 bounded-debt/2-frame policy was smoother.
                while self.game_accum >= period && stepped < frame_limit {
                    // Cable lockstep must not consume emulation time while
                    // the remote frame has not arrived. NEVER invent a solo
                    // frame or perform speculative Run-Ahead on a held link.
                    session.set_port2(self.buttons2);
                    let advanced = session.advance(self.buttons, live.turbo,
                        live.rewind && !session.linked());
                    let timing = session.last_step_timings();
                    frame_phases.core_us = frame_phases.core_us
                        .saturating_add(timing.core_us);
                    frame_phases.rewind_work_us = frame_phases.rewind_work_us
                        .saturating_add(timing.rewind_work_us);
                    frame_phases.periodic_battery_us = frame_phases.periodic_battery_us
                        .saturating_add(timing.periodic_battery_us);
                    if !advanced {
                        // A waiting mGBA Cable frame is NOT an emulated frame.
                        // Retain at most two frames of debt; only real remote
                        // inputs can advance them later. Never preserve debt
                        // after an actual Link fault or in solo/gpSP.
                        self.game_accum = if mgba_cable_pacing
                            && session.link_fault().is_none() {
                            self.game_accum.min(period * 2.0)
                        } else { 0.0 };
                        if let Some(fault) = session.link_fault() {
                            // Release the session borrow after its last frame, then recover.
                            peer_fault = Some(fault);
                        }
                        break;
                    }
                    // This frame read every pending press: apply held releases.
                    self.unseen_presses = 0;
                    self.buttons &= !self.held_releases;
                    self.held_releases = 0;
                    self.unseen2 = 0;
                    self.buttons2 &= !self.held_releases2;
                    self.held_releases2 = 0;
                    self.perf_emulated = self.perf_emulated.saturating_add(1);
                    frame_phases.core_steps = frame_phases.core_steps.saturating_add(1);
                    self.game_accum -= period;
                    stepped += 1;
                    let samples = session.take_audio();
                    let fast_mode = FAST_AUDIO_MODE.load(Ordering::Acquire);
                    let slot_stretch =
                        fast && live.ff_sound && fast_mode == FAST_AUDIO_SLOT;
                    // Nothing of one Fast Forward is carried into the next.
                    if !slot_stretch {
                        if let Some(stretcher) = self.ff_stretch.as_mut() { stretcher.reset(); }
                        self.ff_overrun.clear();
                    }
                    let queue_pcm = (!fast || (live.ff_sound &&
                        fast_mode != FAST_AUDIO_MUTED))
                        && !samples.is_empty();
                    if queue_pcm {
                        // Only the committed timeline's PCM is forwarded.
                        // Drop AUDIO's lock before waking its Java writer;
                        // speculative Run-Ahead MUST never supply audio.
                        {
                            let pcm: &[i16] = if ra_sync {
                                self.ra_resampled.clear();
                                self.ra_resampler.process(&samples, ra_ratio, &mut self.ra_resampled);
                                &self.ra_resampled
                            } else { &samples };
                            let pcm: &[i16] = if slot_stretch {
                                let rate = SAMPLE_RATE.load(Ordering::Acquire).max(0) as u32;
                                if self.ff_stretch.as_ref().is_none_or(|s| s.rate() != rate) {
                                    self.ff_stretch =
                                        Some(crate::audio_stretch::Stretcher::new(rate));
                                }
                                self.ff_stretched.clear();
                                if let Some(stretcher) = self.ff_stretch.as_mut() {
                                    let speed = AUDIO_SPEED_PERMILLE.load(Ordering::Acquire)
                                        as f32 / 1000.0;
                                    stretcher.process(pcm, speed, &mut self.ff_stretched);
                                }
                                &self.ff_stretched
                            } else { pcm };
                            // Locked only now: Kotlin's writer never waits for
                            // the resampler or the stretch.
                            let mut audio = AUDIO.lock().unwrap_or_else(|e| e.into_inner());
                            // Extracted, host-tested copy of the beta8 FIFO
                            // policy. The observed dropped-old count never
                            // changes ordering, capacity or playback timing.
                            // RETROARCH keeps at most one output buffer
                            // waiting here, so audio can never lag the picture
                            // by more than that even if production runs fast.
                            let limit = if ra_sync && !fast {
                                crate::ra_sync::fifo_limit_shorts(
                                    AUDIO_OUT_CAPACITY_FRAMES.load(Ordering::Acquire).max(0) as usize)
                            } else { 96_000 };
                            let dropped = crate::audio_pcm::enqueue_pcm_bounded(
                                &mut audio, pcm, limit);
                            if dropped > 0 {
                                AUDIO_FIFO_OVERFLOW_EVENTS.fetch_add(1, Ordering::Relaxed);
                                AUDIO_FIFO_DROPPED_SHORTS.fetch_add(dropped as u64, Ordering::Relaxed);
                                if slot_stretch && self.ff_overrun.note(
                                    self.born.elapsed().as_millis() as u64) {
                                    SLOT_STRETCH_OVERRUN.store(true, Ordering::Release);
                                }
                            }
                        }
                        // The Android notification otherwise happens only
                        // AFTER speculation + GLES. Wake AudioTrack as soon
                        // as committed PCM exists, so its writer can run
                        // during speculation.
                        if ra_sync && !fast { on_pcm_ready(); }
                    }
                    // The only consumer has already queued/muted these samples.
                    // Retain its Vec allocation for the next committed frame.
                    // No changes to packet contents, audio scheduling or
                    // speculative Run-Ahead frame ordering.
                    session.recycle_audio(samples);
                }
                // RETROARCH never carries fractional time between refreshes.
                if ra_display_clocked { self.game_accum = 0.0; }
            }
            if stepped > 0 && !self.rewind_held && !self.ff_held && !self.ff_latched
                && profile.run_ahead_frames > 0 && !preemptive {
                // The normal frames and their audio are already consumed.
                // Predicted video never advances the real saved/RA timeline.
                let speculation_started = Instant::now();
                session.set_port2(self.buttons2);
                session.prepare_runahead(self.buttons, live.turbo,
                    profile.run_ahead_frames);
                frame_phases.speculative_us = speculation_started.elapsed().as_micros() as u64;
            }
            // Run-Ahead or Preemptive Frames may have quarantined the session.
            if session.runahead_rollback_failed() {
                // A partially restored speculative core must never tick
                // or reach any periodic/manual/eject save path. Stop audio
                // and force a visible, retryable unsaved-exit warning.
                self.game_accum = 0.0;
                self.rewind_held = false;
                self.ff_held = false;
                self.ff_latched = false;
                RUMBLE_STRENGTH.store(0, Ordering::Release);
                PLAYING.store(false, Ordering::Release);
                AUDIO.lock().unwrap_or_else(|e| e.into_inner()).clear();
                self.overlay = ShelfOverlay::GameMenu { row: 0 };
                notify(text::unsafe_eject_twice());
            }
            match stepped {
                0 => self.perf_step0 = self.perf_step0.saturating_add(1),
                1 => self.perf_step1 = self.perf_step1.saturating_add(1),
                _ => self.perf_step_multi = self.perf_step_multi.saturating_add(1),
            }
            if stepped > 1 {
                self.perf_catchup = self.perf_catchup.saturating_add(1);
            }
            if stepped > 0 {
                if self.select_tap_frames > 0 {
                    self.select_tap_frames = self.select_tap_frames.saturating_sub(stepped as u8);
                    if self.select_tap_frames == 0 { self.buttons &= !ButtonMask::SELECT; }
                }
                let upload_started = Instant::now();
                if session.frame_size() == (slot_retro::GBA_W, slot_retro::GBA_H)
                    && session.display_aspect() <= 0.0 {
                    self.gpu.upload_game(session.frame());
                } else {
                    // Home consoles: the frame at its own size, fitted at
                    // the aspect the core reports (it may change mid-game).
                    // NES, SNES and Mega Drive Frame Blending: mixed here,
                    // before any shader draws the picture.
                    let size = session.frame_size();
                    let picture = self.frame_blend.apply(session.slot_blending(), session.frame(), size);
                    let picture = if dither { self.dither_blend.apply(picture, size) } else { picture };
                    self.gpu.upload_game_sized(picture, size);
                    self.gpu.set_game_fit(video_mode::home_fit(cart_platform, self.video_mode,
                        session.display_aspect(), session.frame_size(), panel_size()));
                }
                frame_phases.gpu_upload_us = upload_started.elapsed().as_micros() as u64;
                RUMBLE_STRENGTH.store(
                    if live.rumble && !self.rewind_held {
                        i32::from(session.rumble_strength())
                    } else { 0 },
                    Ordering::Release,
                );
            }
            // CPU wall time issuing the GL draw work. This is NOT asynchronous
            // GPU execution and excludes Android's later eglSwapBuffers.
            let submit_started = Instant::now();
            self.gpu.set_picture_gain(self.bfi_gain);
            self.gpu.fit(self.size);
            self.gpu.begin_frame();
            frame_phases.submit_setup_us = submit_started.elapsed().as_micros() as u64;
            let build_started = Instant::now();
            let mut commands = Vec::new();
            if self.screen_power < 1.0 {
                // Native Slot v1.7 draws the seated cart and slot behind the
                // CRT picture while the LCD grows to full width (220ms).
                // We use the existing GamePass screen-power shader, without
                // adding a separate full-screen fade or extra libretro frames.
                let shelf = &self.shelves[self.active];
                if let Some(cart) = shelf.carts.get(shelf.index) {
                    let (rest, scale) = shelf.selected_at();
                    slot_ui::draw_ground_tinted(None, 0.0, &mut commands);
                    SlotChrome {
                        cart, face: shelf.face(shelf.index), rest, scale,
                        seat: self.progress, alert: None, dim: 0.0,
                        screen: self.screen_power, game: true, over: false,
                        slot_faces: pick_slot_faces(self.slot_faces, self.home_slot_faces, Some(cart)),
                    }.draw_with_closer(&mut commands, transition_back, transition_front,
                    pick_closer(self.slot_faces, self.home_closers, Some(cart)),
                    !self.inserted && self.progress > 0.0);
                } else {
                    commands.push(Draw::Game);
                }
            } else {
                commands.push(Draw::Game);
            }
            if let Some((tex,[x,y,w,h]))=bezel {
                commands.push(Draw::Tex { x,y,w,h,tex,alpha:1.0 });
            }
            commands.extend_from_slice(&footer_draws);
            self.hud.draw(self.born.elapsed().as_millis() as u64, &mut commands);
            frame_phases.submit_build_us = build_started.elapsed().as_micros() as u64;
            let draw_started = Instant::now();
            self.gpu.draw_list(&commands);
            frame_phases.submit_draw_us = draw_started.elapsed().as_micros() as u64;
            let blit_started = Instant::now();
            let end_phases = self.gpu.end_frame_profiled(self.size);
            if std::mem::take(&mut self.screenshot_requested) { capture_screenshot(&self.gpu, self.size); }
            frame_phases.submit_blit_us = blit_started.elapsed().as_micros() as u64;
            frame_phases.end_setup_us = end_phases.setup_us;
            frame_phases.end_geometry_us = end_phases.geometry_us;
            frame_phases.end_bind_us = end_phases.bind_us;
            frame_phases.end_viewport_us = end_phases.viewport_us;
            frame_phases.end_clear_us = end_phases.clear_us;
            frame_phases.end_state_us = end_phases.state_us;
            frame_phases.end_quad_us = end_phases.quad_us;
            frame_phases.end_bezel_us = end_phases.bezel_us;
            // The nested setup/build/draw/blit timers are subsets of submit;
            // do not add them a second time in the native residual.
            frame_phases.gpu_submit_us = submit_started.elapsed().as_micros() as u64;
            frame_phases.native_total_us = phase_native_started.elapsed().as_micros() as u64;
            FRAME_PHASE_PROBE.with(|probe| {
                let mut probe = probe.borrow_mut();
                let window = probe.get_or_insert_with(crate::frame_phases::PhaseWindow::new);
                if let Some(summary) = window.add(frame_phases) {
                    // Exactly one log entry per ~5s; never stringify each draw.
                    crate::game::log_launch_timing(&summary.report());
                }
            });
            a12_draw_sample(session.linked() && session.core_kind() == Core::Mgba,
                stepped, a12_native_started.elapsed().as_micros() as u64,
                MGBA_CABLE_RECOVERY.load(Ordering::Acquire));
            if let Some(fault) = peer_fault { self.peer_link_stopped(fault); }
            return;
        }

        // Shelf mode clears the opt-in clock between cartridges.
        self.ra_clock.reset();
        self.ra_sync_steps.reset();
        self.frame_delay.reset();
        // Shelf mode is not emulation: do not merge idle UI into game phases.
        FRAME_PHASE_PROBE.with(|probe| *probe.borrow_mut() = None);
        let ms = self.born.elapsed().as_millis() as u64;
        let repeated_letter = if !self.inserted && matches!(self.overlay,ShelfOverlay::None) {
            self.shelves[self.active].tick(ms)
        } else {
            self.shelves[self.active].release_hold();
            false
        };
        if repeated_letter { self.show_selected_letter(); }
        self.shelves[self.active].update(dt);
        self.prepare_visible();
        self.start_waiting_picker();
        // Only warm a settled carousel selection. Actual ROM I/O takes place
        // on an independently cancelable Android background executor.
        let warming = !self.inserted && self.game.is_none()
            && self.pending_game.is_none() && !self.awaiting_game
            && self.progress <= 0.0
            && matches!(self.overlay, ShelfOverlay::None)
            && !self.shelves[self.active].is_scrolling()
            && self.last_cart_navigation.elapsed() >= Duration::from_millis(900);
        let candidate = if warming {
            self.shelves[self.active].carts
                .get(self.shelves[self.active].index)
                .filter(|cart| !crate::apps::is_app(cart))
                .map(|cart|cart.rom.to_string_lossy().into_owned())
        } else { None };
        let mut last = WARM_ROM_URI.lock().unwrap_or_else(|e|e.into_inner());
        if *last != candidate { *last = candidate; }
        drop(last);
        self.refresh_selected_title();
        self.persist_focus_if_idle();
        // Resolve the optional transparent material before mutably borrowing
        // the selected rack, otherwise Rust rejects the overlapping borrows.
        let (selected_clear_back, selected_clear_front) = self.clear_layers();
        let ground = self.ground_colour();
        let shelf = &mut self.shelves[self.active];

        // Original Slot: 450ms seating + 280ms hold. Start the original
        // insert clip 97ms before full contact; its embedded lead completes
        // exactly at the seating point. Ejection follows CRT-off + black hold.
        let previous_progress = self.progress;
        self.progress = advance_cart(self.progress, self.inserted, dt);
        if self.inserted && previous_progress < INSERT_SOUND_PROGRESS
            && self.progress >= INSERT_SOUND_PROGRESS
        {
            CART_SFX.lock().unwrap_or_else(|e| e.into_inner()).push_back(CART_INSERT_SFX);
        }
        if !self.inserted && self.eject_sound_armed
            && self.progress < previous_progress
            && self.progress <= EJECT_SOUND_PROGRESS {
            self.eject_sound_armed = false;
            CART_SFX.lock().unwrap_or_else(|e| e.into_inner()).push_back(CART_EJECT_SFX);
        }

        let mut commands = vec![Draw::Rect {
            x: 0.0,
            y: 0.0,
            w: out_w() as f32,
            h: OUT_H as f32,
            // OLED Black: true black, the panel's pixels off.
            colour: ground,
        }];
        // Slot v1.7 carousel ground: None has no wallpaper; personal images
        // receive only the selected Wallpaper Tint (never a fixed scrim).
        let shelf_wallpaper = (self.settings.wallpaper == crate::settings::WallpaperPick::Shelf)
            .then(|| self.shelf_wallpaper_ready.get(self.active).copied().unwrap_or(false)
                .then(|| self.shelf_wallpaper_texs.get(self.active).copied().flatten()).flatten())
            .flatten();
        let active_wallpaper = if matches!(self.settings.wallpaper,
            crate::settings::WallpaperPick::None | crate::settings::WallpaperPick::Black) { None }
            else { shelf_wallpaper.or(self.wallpaper_texture) };
        let tint = if self.wallpaper_personal || shelf_wallpaper.is_some() {
            self.settings.wallpaper_tint.alpha()
        } else { 0.0 };
        slot_ui::draw_ground_tinted(active_wallpaper, tint, &mut commands);
        if self.progress == 0.0 {
            if let Some(picker) = self.picker {
                let openness = picker.openness(self.born.elapsed().as_millis() as u64);
                let t = slot_ui::ease(openness);
                let dim = 1.0 + (0.614 - 1.0) * t;
                let span = Some(picker_span(shelf, openness));
                let selected = shelf.carts.get(shelf.index).map(|c| c.stem.as_str());
                shelf.draw_row_clear_of(selected, 0.0, 0.26 * t, dim, span, &mut commands);
                slot_ui::draw_empty_slot_closed(
                    pick_slot_faces(self.slot_faces, self.home_slot_faces, shelf.carts.get(shelf.index)),
                    pick_closer(self.slot_faces, self.home_closers, shelf.carts.get(shelf.index)), &mut commands);
            } else {
                // Match upstream Refusal: only the shelf carts shake.
                // The physical slot stays fixed; no input delay or layout changes.
                let shake = self.refusal.map_or(0.0, |r| r.offset(ms));
                shelf.draw_row(None, shake, 0.0, 1.0, &mut commands);
                slot_ui::draw_empty_slot_closed(
                    pick_slot_faces(self.slot_faces, self.home_slot_faces, shelf.carts.get(shelf.index)),
                    pick_closer(self.slot_faces, self.home_closers, shelf.carts.get(shelf.index)), &mut commands);
                // Official v1.7.0 shelf: system (L1/R1) or letter
                // (D-pad Up/Down) uses a 200/1200/800 ms full-opacity name.
                // Game Titles crossfade back in during the last 800ms, and
                // stay visible after the name expires. Plain Left/Right
                // scrolling swaps the title immediately with no name fade.
                let name = if let Some(since) = self.platform_shown_at {
                    let elapsed=since.elapsed().as_millis() as u64;
                    if platform_name_running(elapsed) {
                        let face=match self.active {
                                RECENTS_RACK=>self.recents_platform_face,
                                FAVORITES_RACK=>self.favorites_platform_face,
                                APPS_RACK=>self.apps_platform_face,
                                index=>self.platform_faces[index],
                            };
                        Some((face,elapsed,true))
                    } else {
                        self.platform_shown_at=None;
                        None
                    }
                } else if let Some(since)=self.letter_shown_at {
                    let elapsed=since.elapsed().as_millis() as u64;
                    if platform_name_running(elapsed) {
                        Some((self.letter_face,elapsed,false))
                    } else {
                        self.letter_shown_at=None;
                        None
                    }
                } else {None};
                if let Some((face,elapsed,is_platform))=name {
                    let alpha=slot_name_alpha(elapsed);
                    if alpha>0.0 {
                        if is_platform {draw_platform_name(face,alpha,&mut commands);}
                        else {draw_slot_name(face,alpha,&mut commands);}
                    }
                }
                if self.settings.show_titles {
                    let alpha=name.map_or(1.0,|(_,elapsed,_)|slot_title_alpha(elapsed));
                    slot_ui::draw_slot_title(self.selected_title_face,alpha,&mut commands);
                }
            }
        } else {
            let cart = &shelf.carts[shelf.index];
            let (rest, scale) = shelf.selected_at();
            // Identical 450ms recede/return as upstream slot. v1.7.
            // Use the existing seat progress; never alter the ROM or game timing.
            shelf.draw_row(Some(cart.stem.as_str()), 0.0, self.progress, 1.0, &mut commands);
            SlotChrome {
                cart,
                face: shelf.face(shelf.index),
                rest,
                scale,
                seat: self.progress,
                alert: None,
                dim: 0.0,
                screen: 0.0,
                game: false,
                over: true,
                slot_faces: pick_slot_faces(self.slot_faces, self.home_slot_faces, Some(cart)),
            }
            .draw_with_closer(&mut commands,selected_clear_back,selected_clear_front,
                pick_closer(self.slot_faces, self.home_closers, Some(cart)),
                !self.inserted && self.progress > 0.0);
        }
        // The onboarding keycap belongs to Slot's own rendering lifecycle,
        // never the Android overlay. No hint is drawn behind an open menu.
        if self.progress == 0.0 && matches!(self.overlay, ShelfOverlay::None) {
            let library_shown = self.shelves.iter().any(|s| !s.carts.is_empty());
            if self.shelf_status == 1 && library_shown {
                // Refresh Library: the scan shows top right, by the labels'
                // (Android's task rail), never over the carts.
            } else if self.shelf_status == 1 {
                self.draw_first_scan(&mut commands);
            } else if self.all_hidden() {
                // Not a first run: the games are there, their shelves hidden.
                self.draw_all_hidden(&mut commands);
            } else if self.shelf_status > 0
                // "No games" would be printed across a marked app's case.
                && !(self.shelf_status == 2 && self.selected_is_app()) {
                let (tex, w, h) = self.shelf_status_faces[usize::from(self.shelf_status)];
                commands.push(Draw::Tex {
                    x: (out_w() as f32 - w as f32) / 2.0,
                    // Keep status text below the Android corner indicators.
                    y: 74.0,
                    w: w as f32, h: h as f32,
                    tex, alpha: 1.0,
                });
                {
                    // Exactly the upstream Slot START keycap; menus hide both
                    // messages and keycaps rather than leaving Android overlays.
                    let (tex,w)=if self.shelf_status==2 {
                        self.shelf_no_games_hint
                    } else {
                        self.shelf_status_start
                    };
                    commands.push(Draw::Tex {
                        x: (out_w() as f32 - w as f32) / 2.0,
                        y: 110.0,
                        w: w as f32, h: HINT_H as f32,
                        tex, alpha: 1.0,
                    });
                    if self.shelf_status==2 {
                        let (tex,w)=self.onboarding_note;
                        commands.push(Draw::Tex {
                            x: (out_w() as f32 - w as f32) / 2.0,
                            y: 140.0,
                            w: w as f32, h: HINT_H as f32,
                            tex, alpha: 0.76,
                        });
                    }
                }
            } else if self.shelves.iter().all(|s| s.carts.is_empty()) {
                let (tex, w) = self.first_run_hint;
                // Shrunk just enough to fit a square screen (Siham 2026-11-09).
                let k = ((out_w() as f32 - 24.0) / w.max(1) as f32).min(1.0);
                let (w, h) = (w as f32 * k, HINT_H as f32 * k);
                commands.push(Draw::Tex {
                    x: (out_w() as f32 - w) / 2.0,
                    y: 34.0 + (HINT_H as f32 - h) / 2.0,
                    w,
                    h,
                    tex, alpha: 1.0,
                });
                let (tex,w)=self.onboarding_note;
                commands.push(Draw::Tex {
                    x: (out_w() as f32 - w as f32) / 2.0,
                    y: 64.0,
                    w: w as f32, h: HINT_H as f32,
                    tex, alpha: 0.76,
                });
            }
        }
        self.draw_overlay(&mut commands);
        if cover_with_hold {
            let mut hold = Vec::with_capacity(commands.len() + 8);
            self.push_hold_scene(&mut hold);
            hold.extend(commands.iter().filter_map(|draw| ghost(*draw)));
            self.gpu.fit(self.size);
            self.gpu.begin_frame();
            self.gpu.draw_list(&hold);
            self.gpu.end_frame(self.size);
            return;
        }
        // Keep the upper indicators on the identical visibility lifecycle
        // as Slot's footer: only on an idle, menu-free cartridge carousel.
        // A first run shows its sentence alone: no clock, battery or icons
        // until the first scan starts (Siham 2026-11-09).
        let first_run = self.shelf_status == 0 && !self.all_hidden()
            && self.shelves.iter().all(|s| s.carts.is_empty());
        let chrome = self.progress == 0.0 && matches!(self.overlay, ShelfOverlay::None) && !first_run;
        let mut indicator_flags = 0;
        if chrome {
            indicator_flags |= 1; // show upper indicators
            if self.settings.show_wifi { indicator_flags |= 2; }
            if self.settings.show_bluetooth { indicator_flags |= 4; }
            if self.settings.show_integrations { indicator_flags |= 8; }
            let light=self.settings.appearance==crate::settings::Appearance::Light;
            if light { indicator_flags |= 16; } // theme ink for Android Wi-Fi/task glyphs
            // Settings > Status Bar: where the icons and the clock go. On
            // the same line they share it, the icons on the left.
            let clock_top = self.settings.clock_on_top;
            let icons_bottom = self.settings.icons_on_bottom;
            let icons = self.settings.show_wifi || self.settings.show_bluetooth
                || self.settings.show_integrations;
            let grouped = icons && clock_top != icons_bottom;
            if icons_bottom { indicator_flags |= 32; }
            if grouped { indicator_flags |= 64; }
            if self.settings.apps_running_only { indicator_flags |= 128; }
            // On a light console bar the icons are inked black, as its clock.
            if icons_bottom && self.footer_dark_ink() { indicator_flags |= 256; }
            // On the bar the ink follows the bar; at the top, the theme.
            let dark_ink = if clock_top { light } else { self.footer_dark_ink() };
            if dark_ink != self.footer_inked_dark { self.recolour_footer_text_to(dark_ink); }
            let (clock_w, battery_w) = slot_ui::draw_status_clock(clock_top,
                self.battery, self.battery_face,
                Some(if dark_ink {self.bolt_light_texture} else {self.bolt_texture}),
                self.clock_face, slot_ui::footer_ink(dark_ink), &mut commands);
            // Sharing the line, the icons sit after the clock and before the
            // battery: Android places them from these widths (8 bits each).
            if grouped {
                indicator_flags |= (clock_w.round().clamp(0.0, 255.0) as i32) << 10;
                indicator_flags |= (battery_w.round().clamp(0.0, 255.0) as i32) << 18;
            }
        }
        SHELF_INDICATOR_FLAGS.store(indicator_flags, Ordering::Release);
        self.gpu.fit(self.size);
        self.gpu.begin_frame();
        self.gpu.draw_list(&commands);
        self.gpu.end_frame(self.size);
        // Idle throttle is an output-only pacing hint; never change upstream
        // animation timings, input handling, or cartridge prefetch priorities.
        let quiet = !self.inserted
            && self.game.is_none() && self.pending_game.is_none()
            && !self.awaiting_game && !self.external_pending
            && self.progress <= 0.0
            && matches!(self.overlay, ShelfOverlay::None)
            && self.shelf_status != 1 // library scanner progress remains animated
            && self.last_cart_navigation.elapsed() >= Duration::from_millis(3200)
            && self.menu_opened.elapsed() >= Duration::from_millis(1200)
            && !self.shelves[self.active].is_scrolling()
            && self.cart_render.is_idle();
        CAROUSEL_QUIET.store(quiet, Ordering::Release);
    }
}

/// The same draw at 1/255 opacity: invisible, but never culled by the GPU.
fn ghost(draw: Draw) -> Option<Draw> {
    const GHOST: f32 = 1.0 / 255.0;
    match draw {
        Draw::Rect { x, y, w, h, colour: [r, g, b, a] } =>
            Some(Draw::Rect { x, y, w, h, colour: [r, g, b, a * GHOST] }),
        Draw::Tex { x, y, w, h, tex, alpha } =>
            Some(Draw::Tex { x, y, w, h, tex, alpha: alpha * GHOST }),
        Draw::Turned { x, y, w, h, tex, alpha, turn } =>
            Some(Draw::Turned { x, y, w, h, tex, alpha: alpha * GHOST, turn }),
        Draw::Game | Draw::Shot { .. } => None,
    }
}

/// Do not report an unsuccessful core reopen as "solo restored".
/// Always surface the genuine checkpoint error to the user: the durable
/// solo state and battery files remain on disk for safe cartridge relaunch.
/// Match the upstream Eject-first rule even if Android onPause occurs
/// outside the Multiplayer menu. Pure so its fullscreen branch cannot
/// silently regress when editing the lifecycle handling.
fn suspend_returns_to_eject_menu(requires_relaunch: bool,
                                 menu_is_multiplayer: bool) -> bool {
    requires_relaunch || menu_is_multiplayer
}

fn link_boot_failure(context: &str, error: &str,
                     recovery: Result<(), String>) -> String {
    match recovery {
        Ok(()) => {
            crate::game::log_launch_timing(&format!(
                "{context}: {error}; original solo progress restored"));
            "Couldn't start the link. Your game is back to solo.".into()
        }
        Err(cause) => {
            crate::game::log_launch_timing(&format!(
                "{context}: {error}; solo recovery failed: {cause}"));
            "Couldn't start the link. Eject and reinsert the cartridge; your saves are safe.".into()
        }
    }
}

// Keep the upstream centred heading and keycaps. The hints sit below the
// sockets on the console’s 58-pixel bar, including on narrow canvases.
const LINK_TEXT_Y: f32 = 44.0;
const LINK_LEGEND_Y: f32 = OUT_H as f32 - HINT_H as f32 - 11.0;
const LINK_LEGEND_GAP: f32 = 40.0;

fn link_heading_x(width: u32) -> f32 {
    ((out_w() as f32 - width as f32) / 2.0).round()
}

/// Room kept free each side of a legend.
const LEGEND_MARGIN: f32 = 8.0;

/// How wide a legend is drawn, as centred_hints lays it out.
fn legend_width(hints: &[(slot_gfx::TexId, u32)]) -> f32 {
    hints.iter().map(|&(_, w)| w.saturating_sub(HINT_EDGE) as f32).sum::<f32>()
        + LEGEND_GAP * hints.len().saturating_sub(1) as f32
}

/// A legend too wide for the screen: true, and a hint the user can do
/// without should go (Siham 2026-11-09).
fn legend_too_wide(hints: &[(slot_gfx::TexId, u32)]) -> bool {
    legend_width(hints) > out_w() as f32 - 2.0 * LEGEND_MARGIN
}

const LINK_LEGEND_MIN_GAP: f32 = 14.0;

/// The gap that fits the legend on screen with 12 px either side: the
/// original 40 px, or less, down to 14; None if even that is too wide.
fn link_legend_gap(hints: &[(slot_gfx::TexId, u32)]) -> Option<f32> {
    let gaps = hints.len().saturating_sub(1) as f32;
    let keys = hints.iter().map(|(_, w)| w.saturating_sub(HINT_EDGE) as f32).sum::<f32>();
    let room = out_w() as f32 - 24.0 - keys;
    if gaps == 0.0 { return (room >= 0.0).then_some(LINK_LEGEND_GAP); }
    let gap = (room / gaps).min(LINK_LEGEND_GAP).floor();
    (gap >= LINK_LEGEND_MIN_GAP).then_some(gap)
}

fn link_legend_start(hints: &[(slot_gfx::TexId, u32)], gap: f32) -> f32 {
    let total = hints.iter().map(|(_, w)| w.saturating_sub(HINT_EDGE) as f32)
        .sum::<f32>() + gap * hints.len().saturating_sub(1) as f32;
    ((out_w() as f32 - total) / 2.0).round()
}

/// Original Slot / fork draw_game_menu() picks exactly these groups of
/// bottom keycaps. Keep selection separate from the GL scene so changes
/// cannot accidentally show A Link while searching/linked or conceal
/// SELECT Mode on a real gpSP RFU/Cable switchable title.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
enum LinkLegendProfile {
    PickerWithMode, // B CANCEL | SELECT MODE | arrows SWAP | A LINK
    Picker,         // B CANCEL | arrows SWAP | A LINK
    Searching,      // B CANCEL
    ConnectedMenu,  // B BACK | A END LINK (only reopened overlay)
    Failed,         // A OK
    None,           // initial LINKED / animated Unplug
}

fn link_legend_profile(menu: LinkMenu, selectable_mode: bool) -> LinkLegendProfile {
    match menu {
        LinkMenu::Pick(_) if selectable_mode => LinkLegendProfile::PickerWithMode,
        LinkMenu::Pick(_) => LinkLegendProfile::Picker,
        LinkMenu::Working { .. } => LinkLegendProfile::Searching,
        LinkMenu::Linked { opened: true, .. } => LinkLegendProfile::ConnectedMenu,
        LinkMenu::Linked { opened: false, .. } | LinkMenu::Unplug { .. } =>
            LinkLegendProfile::None,
        LinkMenu::Failed { .. } => LinkLegendProfile::Failed,
    }
}

/// A Link Mode toggle must never lie about actual physical/serial support.
fn link_mode_can_switch(core: Core, chosen: LinkKind, code: &str,
                        title: &str, clean: bool) -> bool {
    if core != Core::Gpsp || !link_kind::link_carried(code, title)
        || !link_kind::has_wireless_adapter(code)
        || !link_kind::gpsp_runtime_mode_supported(code, chosen)
        || !link_kind::gpsp_runtime_mode_supported(code, chosen.other()) { return false; }
    let automatic = link_kind::link_kind(code, title, clean);
    let selected_serial = link_kind::serial_option(chosen, automatic, code, title);
    let opposite_serial = link_kind::serial_option(chosen.other(), automatic, code, title);
    selected_serial != opposite_serial
}

/// These rows are modelled by *action*, not by a hardcoded screen index.
/// It prevents a linked session from routing "Save & Eject" to "Resume".
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum PauseRow { Resume, States, Multiplayer, Cheats, SaveBackups, Settings, SaveEject }
const SOLO_PAUSE_ROWS: &[PauseRow] = &[
    PauseRow::Resume, PauseRow::States, PauseRow::Multiplayer, PauseRow::Cheats,
    PauseRow::SaveBackups, PauseRow::Settings, PauseRow::SaveEject,
];
const SOLO_NO_CHEATS_ROWS: &[PauseRow] = &[
    PauseRow::Resume, PauseRow::States, PauseRow::Multiplayer,
    PauseRow::SaveBackups, PauseRow::Settings, PauseRow::SaveEject,
];
const LINK_PAUSE_ROWS: &[PauseRow] = &[
    PauseRow::Resume, PauseRow::Multiplayer, PauseRow::Settings,
    PauseRow::SaveEject,
];
// If a Link core must be relaunched before solo, it must not expose
// unsafe actions or a misleading Resume control.
const RELAUNCH_PAUSE_ROWS: &[PauseRow] = &[
    PauseRow::SaveEject, PauseRow::Multiplayer,
];
fn pause_rows(linked: bool, requires_relaunch: bool) -> &'static [PauseRow] {
    pause_rows_for(linked, requires_relaunch, NO_CHEATS.load(Ordering::Acquire))
}
fn pause_rows_for(linked: bool, requires_relaunch: bool, no_cheats: bool) -> &'static [PauseRow] {
    if requires_relaunch { RELAUNCH_PAUSE_ROWS }
    else if linked { LINK_PAUSE_ROWS }
    else if no_cheats { SOLO_NO_CHEATS_ROWS }
    else { SOLO_PAUSE_ROWS }
}
fn pause_row_text(row: PauseRow, requires_relaunch: bool) -> usize {
    match row {
        PauseRow::Resume => 20,
        PauseRow::States => 22,
        PauseRow::Multiplayer => 66, // Entry always opens status; End Link stays inside adapter
        PauseRow::Cheats => 134,
        PauseRow::SaveBackups => 172,
        PauseRow::Settings => 25,
        PauseRow::SaveEject if requires_relaunch => 78,
        PauseRow::SaveEject => 21,
    }
}

/// Ejection and resume are never inferred from their displayed row numbers.
#[cfg(test)]
fn game_menu_ejects(row: usize, linked: bool, requires_relaunch: bool) -> bool {
    matches!(pause_rows(linked, requires_relaunch).get(row), Some(PauseRow::SaveEject))
}

/// The original Slot HUD distinguishes a remote end and a BIOS mismatch.
fn link_fault_toast(fault: crate::link_play::LinkError) -> Toast {
    match fault {
        crate::link_play::LinkError::BiosMismatch => Toast::BiosMismatch,
        crate::link_play::LinkError::PeerEnded
        | crate::link_play::LinkError::Disconnected
        | crate::link_play::LinkError::InvalidState
        | crate::link_play::LinkError::Timeout => Toast::PeerEnded,
    }
}

/// Map the negotiated on-wire role to upstream Slot Link icon variants.
fn link_badge_for(role: LinkRow, disconnected: bool) -> LinkBadge {
    match (role, disconnected) {
        (LinkRow::Host, false) => LinkBadge::Hosting,
        (LinkRow::Join, false) => LinkBadge::Joined,
        (LinkRow::Host, true) => LinkBadge::HostingLost,
        (LinkRow::Join, true) => LinkBadge::JoinedLost,
    }
}

/// Only the initial "Linked" seating animation is self-dismissing.
/// Reopening from SELECT+HOME must keep End Link/Back visible until input.
fn link_menu_auto_closes(phase: LinkMenu, now: u64) -> bool {
    matches!(phase, LinkMenu::Linked { since, opened: false, .. }
        if now.saturating_sub(since) >= 1000)
}

/// Hold the screen through the cable or RFU release and its settling time.
fn link_unplug_complete(phase: LinkMenu, now: u64) -> bool {
    // Includes the RFU’s initial button press and the return to the free pose.
    matches!(phase, LinkMenu::Unplug { since, .. }
        if now.saturating_sub(since) >= 420)
}

/// A library refresh may never terminate an inserted or pending game.
fn may_apply_library_update(game_active: bool, inserted: bool, awaiting: bool) -> bool {
    !game_active && !inserted && !awaiting
}

/// A clean install has three shelves but zero cartridges. Never enqueue
/// nonexistent artwork for the first draw (or after clearing the library).
fn selected_prefetch_entry(shelves: &[Shelf], active: usize) -> Option<(usize, usize)> {
    let shelf = shelves.get(active)?;
    shelf.carts.get(shelf.index).map(|_| (active, shelf.index))
}

/// Restart on the exact platform + cart when possible; if a hidden/removed
/// Recents or Favorites rack no longer contains it, recover the source cart.
fn restore_saved_focus(shelves:&mut [Shelf], focus:&crate::selection::Focus)->Option<usize> {
    let candidate=shelves.get(focus.rack).and_then(|shelf|
        shelf.carts.iter().position(|cart|cart.rom.to_string_lossy()==focus.uri.as_str()));
    if let Some(index)=candidate {
        shelves[focus.rack].select(index);
        return Some(focus.rack);
    }
    for rack in 0..Platform::ALL.len() {
        if let Some(index)=shelves.get(rack).and_then(|shelf|
            shelf.carts.iter().position(|cart|cart.rom.to_string_lossy()==focus.uri.as_str())) {
            shelves[rack].select(index);
            return Some(rack);
        }
    }
    None
}

/// Preserve stable ROM identity and platform on a Cart Studio shelf rebuild.
/// Missing/removed games safely fall back to the first available cartridge.
fn restore_shelf_focus(shelves: &mut [Shelf], active: usize, uris: &[Option<PathBuf>]) -> usize {
    for (shelf, wanted) in shelves.iter_mut().zip(uris.iter()) {
        if let Some(path) = wanted {
            if let Some(index) = shelf.carts.iter().position(|cart| cart.rom == *path) {
                shelf.select(index);
            }
        }
    }
    if shelves.get(active).is_some_and(|shelf| !shelf.carts.is_empty()) {
        active
    } else {
        next_nonempty_shelf(shelves, active.min(shelves.len().saturating_sub(1)), 1)
    }
}

/// Slot. keeps the label timer alive even when fade-in alpha is initially zero.
/// Time-based expiry (not alpha-based) is essential for reliable GBA startup
/// and every L1/R1 GB/GBC/GBA switch on a high-refresh-rate Android panel.
fn platform_name_running(elapsed_ms: u64) -> bool {
    elapsed_ms < 200 + 1200 + 800
}

/// Official upstream v1.7 name / title animation is full opacity (1.0).
/// Hide titles until 1400ms, then crossfade during the 800ms fade-out.
fn slot_title_alpha(elapsed_ms: u64) -> f32 {
    if elapsed_ms < 1400 { return 0.0; }
    (1.0 - slot_name_alpha(elapsed_ms)).clamp(0.0, 1.0)
}

fn slot_name_alpha(elapsed_ms: u64) -> f32 {
    let level = if elapsed_ms < 200 {
        elapsed_ms as f32 / 200.0
    } else if elapsed_ms < 1400 {
        1.0
    } else {
        (1.0 - (elapsed_ms - 1400) as f32 / 800.0).max(0.0)
    };
    slot_ui::ease(level)
}

/// Native About rows share one cursor. The third status line never receives focus.
fn about_row_top() -> f32 { 270.0 }

/// A verified downloaded release (READY=5) remains eligible for installation.
fn about_primary_action(status: u8) -> i32 {
    if matches!(status, 1 | 5) { 21 } else { 19 }
}

/// Physical D-pad UP and DOWN must move the selection in opposite
/// directions, including wraparound; never leak navigation to libretro.
fn move_menu_row(row: usize, key: i32, count: usize) -> usize {
    if count == 0 { return 0; }
    match key {
        19 => (row + count - 1) % count,
        20 => (row + 1) % count,
        _ => row % count,
    }
}

/// Match Slot's centred menu row layout on the 720x480 design canvas.
/// Move draws down by `dy` (the slot rising with the in-game menu).
fn shift_down(draws: &mut [Draw], dy: f32) {
    if dy == 0.0 { return; }
    for draw in draws {
        match draw {
            Draw::Rect { y, .. } | Draw::Tex { y, .. } | Draw::Turned { y, .. } => *y += dy,
            Draw::Game | Draw::Shot { .. } => {}
        }
    }
}

fn settings_row_top(rows: usize) -> f32 {
    ((OUT_H as f32 - QUICK_PITCH * rows as f32) / 2.0).round()
}

/// Same easing timeline for the shelf and CRT-composited exit frames.
/// Separating progress from rendering makes the animation durations testable.
fn advance_cart(progress: f32, inserted: bool, dt: f32) -> f32 {
    if inserted {
        (progress + dt / SEATED_AT).min(1.0)
    } else {
        (progress - dt / EJECT_S).max(0.0)
    }
}

/// Return the current shelf if it is the only populated one, and never
/// select an empty GB/GBC/GBA shelf. Safe even if all libraries are empty.
fn next_nonempty_shelf(shelves: &[Shelf], current: usize, delta: i32) -> usize {
    let counts: Vec<usize> = shelves.iter().map(|s| s.carts.len()).collect();
    crate::library::next_populated(current, delta, &counts)
}

/// The slot bar a cart goes into: its console's own for NES, Famicom, Super
/// Nintendo and Mega Drive carts. Custom theme colours keep the drawn bar
/// for every system.
/// The GBA's bar in `home_slot`'s order.
const GBA_SLOT: usize = 6;


/// A picture the cold renderer needs from its first frame, made off the GL
/// thread (beta41): the slot bars in both themes, every console's bars in
/// the three bar themes, the GB and GBC bezels, the carts' shadows. In
/// upload order.
enum StartJob { Band(&'static [u8]), Bezel(bool), Shadow(Option<GbShell>), HomeShadow(slot_ui::HomeMould) }

/// A StartJob's result, ready for the GPU.
enum StartPicture { Texture(Vec<u8>, u32, u32), Face(slot_ui::CartFace) }

impl StartJob {
    fn all() -> Vec<StartJob> {
        use slot_ui::bitmaps::{home_slot_png, slot_bar_png};
        let mut jobs = Vec::new();
        for light in [false, true] {
            let (back, front) = slot_bar_png(light);
            jobs.extend([StartJob::Band(back), StartJob::Band(front)]);
        }
        for theme in 0..3 {
            for family in 0..slot_ui::bitmaps::CONSOLE_SLOTS {
                let (back, front) = home_slot_png(family, theme);
                jobs.extend([StartJob::Band(back), StartJob::Band(front)]);
            }
        }
        jobs.extend([StartJob::Bezel(false), StartJob::Bezel(true)]);
        jobs.extend([StartJob::Shadow(None), StartJob::Shadow(Some(GbShell::Notched)),
            StartJob::Shadow(Some(GbShell::Rounded))]);
        jobs.extend(slot_ui::HomeMould::ALL.map(StartJob::HomeShadow));
        jobs
    }

    fn make(&self) -> StartPicture {
        match *self {
            StartJob::Band(png) => {
                let (rgba, w, h) = slot_ui::native_png(
                    png, slot_ui::bitmaps::SLOT_W, slot_ui::bitmaps::SLOT_H);
                let wide = (w as f32 * out_w() as f32 / slot_ui::bitmaps::SLOT_W as f32)
                    .round() as u32;
                StartPicture::Texture(slot_ui::refit_band(&rgba, w, h, wide), wide, h)
            }
            StartJob::Bezel(gbc) => {
                let (rgba, w, h) = slot_ui::native_png(slot_ui::bitmaps::bezel_master(gbc), 720, 480);
                StartPicture::Texture(rgba, w, h)
            }
            StartJob::Shadow(None) => StartPicture::Face(cart_shadow()),
            StartJob::Shadow(Some(shell)) => StartPicture::Face(gb_cart_shadow(shell)),
            StartJob::HomeShadow(mould) => StartPicture::Face(slot_ui::home_cart_shadow(mould)),
        }
    }
}

impl StartJob {
    /// Its cache name: what it is drawn from and at what size. Only the
    /// pictures decoded from a PNG are kept (the shadows are quick).
    fn cache_key(&self, scale: f32) -> Option<String> {
        let (png, what): (&[u8], &str) = match *self {
            StartJob::Band(png) => (png, "band"),
            StartJob::Bezel(gbc) => (slot_ui::bitmaps::bezel_master(gbc), "bezel"),
            _ => return None,
        };
        let mut input = format!("slot-start-v1:{what}:{}:{}:", scale.to_bits(), out_w()).into_bytes();
        input.extend_from_slice(png);
        let hash = ring::digest::digest(&ring::digest::SHA256, &input);
        Some(hash.as_ref().iter().map(|b| format!("{b:02x}")).collect())
    }

    /// From the cache when drawn there before at this size (upstream
    /// beta42: the KONKR spent 2.2 s on these on every start), else made
    /// and kept.
    fn make_cached(&self, cache: Option<&crate::cart_disk_cache::DiskCache>, scale: f32) -> StartPicture {
        let key = cache.and(self.cache_key(scale));
        if let (Some(cache), Some(key)) = (cache, key.as_deref()) {
            if let Some(face) = cache.read(key) {
                return StartPicture::Texture(face.rgba, face.w, face.h);
            }
        }
        let picture = self.make();
        if let (Some(cache), Some(key), StartPicture::Texture(rgba, w, h)) = (cache, key.as_deref(), &picture) {
            let _ = cache.write(key, &slot_ui::CartFace { rgba: rgba.clone(), w: *w, h: *h });
        }
        picture
    }
}

/// Makes StartJob::all() on up to four threads; joined once GL is up.
fn start_pixels() -> std::thread::JoinHandle<Vec<StartPicture>> {
    let scale = slot_ui::density::scale();
    let cache = PATHS.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
        .map(|(root, _)| crate::cart_disk_cache::DiskCache::at(root.join("Cache").join("start-pictures")));
    std::thread::spawn(move || {
        let began = Instant::now();
        let cache = cache.as_ref();
        let jobs = StartJob::all();
        let n = std::thread::available_parallelism().map_or(2, |n| n.get()).clamp(1, 4);
        let mut out: Vec<Option<StartPicture>> = (0..jobs.len()).map(|_| None).collect();
        std::thread::scope(|scope| {
            let workers: Vec<_> = (0..n).map(|k| {
                let jobs = &jobs;
                scope.spawn(move || slot_ui::density::with_scale(scale, || {
                    jobs.iter().enumerate().skip(k).step_by(n)
                        .map(|(i, job)| (i, job.make_cached(cache, scale))).collect::<Vec<_>>()
                }))
            }).collect();
            for worker in workers {
                for (i, picture) in worker.join().expect("a start picture worker") { out[i] = Some(picture); }
            }
        });
        crate::game::log_launch_timing(&format!("start pictures: {} in {} ms (cache {})",
            jobs.len(), began.elapsed().as_millis(), if cache.is_some() { "on" } else { "off" }));
        out.into_iter().map(|p| p.expect("every start picture made")).collect()
    })
}

fn pick_slot_faces(
    faces: Option<(slot_gfx::TexId, slot_gfx::TexId)>,
    home: [(slot_gfx::TexId, slot_gfx::TexId); slot_ui::bitmaps::CONSOLE_SLOTS],
    cart: Option<&slot_store::Cart>,
) -> Option<(slot_gfx::TexId, slot_gfx::TexId)> {
    faces?;
    // No cart yet (a fresh install): the GBA's bar, in the chosen theme
    // (Siham 2026-11-09). The old plain bar is no longer shown.
    // An app is on no console: the same bar as an empty shelf.
    Some(home[cart.filter(|c| !crate::apps::is_app(c))
        .map_or(GBA_SLOT, slot_ui::bitmaps::console_slot_family)])
}

/// What closes the slot a cart goes into: the NES flap, the Super Nintendo's
/// flaps, the Mega Drive's doors, the Famicom's open slot. None for the GBA /
/// Game Boy bar and for custom theme colours.
fn pick_closer(
    faces: Option<(slot_gfx::TexId, slot_gfx::TexId)>,
    closers: [Option<slot_ui::SlotCloser>; 4],
    cart: Option<&slot_store::Cart>,
) -> Option<slot_ui::SlotCloser> {
    faces?;
    // The Neo Geo Pocket's and WonderSwans' bars (families 7-9) have none.
    closers.get(cart.filter(|c| !crate::apps::is_app(c))
        .and_then(slot_ui::bitmaps::home_slot_family)?).copied().flatten()
}

/// The screen columns the core picker covers at `progress`.
fn picker_span(shelf: &Shelf, progress: f32) -> [f32; 2] {
    let (rest, scale) = shelf.selected_at();
    let body = shelf.carts.get(shelf.index).map_or(slot_ui::Body::Gba, slot_ui::body_of);
    slot_ui::picker_span_body(body, slot_ui::shelf_cart_body(body, rest, scale), progress)
}

#[cfg(test)]
mod ui_feedback_tests;

#[cfg(test)]
mod link_hardware_tests;
#[cfg(test)]
mod eject_hotkey_tests;
#[cfg(test)]
mod shelf_feature_tests;

mod jni_exports;
mod controls_ui;
mod shelves;
mod notify;
use notify::{cut, notify, text, Notice};
mod cheats_ui;
mod cart_studio;
mod hex_entry;
mod koko_page;
use koko_page::{PageRow, KOKO_PAGE_KEY, KOKO_ROW_TEXT};
mod cart_library;
#[cfg(all(test, target_os = "linux"))]
pub(crate) use jni_exports::exercise_session_graphics_recovery;

/// Every row of every Settings and game menu shows its value, on every
/// screen shape and for every choice the row cycles through. A key missing
/// from setting_face would draw a blank value (the NES/SNES/MD Shader row,
/// 2026-11-04, after the Default Core rows on 2026-11-02).
#[cfg(test)]
mod settings_value_tests {
    use super::*;

    #[test]
    fn each_system_page_is_titled_with_its_own_name() {
        // Reported on 2.0.0: NES showed "Screen Size", SNES "NES" and Mega
        // Drive "Super Nintendo".
        // The PSP shelf (PPSSPP) has no Systems page.
        for platform in Platform::ALL.into_iter().filter(|p| !p.external() && *p != Platform::Fds) {
            assert_eq!(MENU_TEXT[Engine::screen_title(platform)], platform.name(),
                "Settings > Systems > {platform:?} heading");
        }
        for (platform, title) in SYSTEM_ORDER.iter().zip(SYSTEM_TITLES) {
            assert_eq!(MENU_TEXT[title], platform.name(), "Systems list row");
        }
    }

    #[test]
    fn each_system_page_changes_only_its_own_system() {
        // Default core, shader, colour/palette and overlay keys of each page.
        let own: [(Platform, &[usize]); 11] = [
            (Platform::Gba, &[29, 0, 22, 25]),
            (Platform::Gbc, &[30, 21, 23, 26]),
            (Platform::Gb, &[31, 1, 3, 27]),
            (Platform::Nes, &[41, 47, 44]),
            (Platform::Snes, &[42, 48, 45]),
            (Platform::Md, &[43, 49, 46]),
            (Platform::Psx, &[70, 72]),
            (Platform::Tgcd, &[73, 75]),
            (Platform::NeoGeo, &[103, 105, 106, 107]),
            (Platform::Ngp, &[111, 112, 114, 116, 118, 122]),
            (Platform::Ws, &[113, 115, 117, 119, 120, 121, 123]),
        ];
        for (platform, keys) in own {
            for panel in PANELS {
                for key in Engine::system_keys_on(platform, panel) {
                    assert!(*key == SCREEN_SIZE_KEY || keys.contains(key),
                        "Settings > Systems > {platform:?} on {panel:?} shows key {key}");
                    if let Some(core) = Engine::core_key_platform(*key) {
                        assert_eq!(core, platform, "default core row of {platform:?}");
                    }
                }
            }
        }
    }

    const PANELS: [(u32, u32); 7] = [(960, 640), (1240, 1080), (1920, 1080),
        (720, 720), (1024, 768), (1280, 720), (1920, 1152)];

    fn menu_keys() -> Vec<(String, usize, Platform)> {
        let mut keys = Vec::new();
        for platform in Platform::ALL {
            for panel in PANELS {
                let system = (Engine::system_rows_on(platform, panel),
                    Engine::system_keys_on(platform, panel));
                let screen = (Engine::screen_rows_on(platform, panel),
                    Engine::screen_keys_on(platform, panel));
                assert_eq!(system.0.len(), system.1.len(),
                    "Settings > Systems > {platform:?} on {panel:?}: rows and values differ");
                assert_eq!(screen.0.len(), screen.1.len(),
                    "{platform:?} game menu Screen on {panel:?}: rows and values differ");
                for key in system.1 {
                    keys.push((format!("Settings > Systems > {platform:?} on {panel:?}"), *key, platform));
                }
                for key in screen.1 {
                    keys.push((format!("{platform:?} game menu > Screen on {panel:?}"), *key, platform));
                }
            }
            for key in SHELF_GAMEPLAY_KEYS {
                keys.push(("Gameplay".into(), key, platform));
            }
            for key in INTERFACE_KEYS.into_iter().chain(EMULATION_KEYS).chain(16..=20) {
                keys.push(("Interface/Emulation/General".into(), key, platform));
            }
        }
        assert_eq!(GAMEPLAY_ROWS.len(), GAMEPLAY_KEYS.len());
        assert_eq!(SHELF_GAMEPLAY_ROWS.len(), SHELF_GAMEPLAY_KEYS.len());
        assert_eq!(INTERFACE_ROWS.len(), INTERFACE_KEYS.len());
        keys
    }

    fn face(settings: &Settings, key: usize, cart: Platform, video: VideoMode) -> Option<usize> {
        setting_face(key, settings, settings, &EmulationProfile::from_settings(settings),
            cart, video, &Platform::ALL.map(Core::default_for))
    }

    #[test]
    fn every_settings_row_shows_its_value() {
        for (menu, key, platform) in menu_keys() {
            let mut settings = Settings::default();
            let mut seen = std::collections::BTreeSet::new();
            // Walk every choice the row offers, both ways.
            for step in 0..40 {
                seen.insert(face(&settings, key, platform, VideoMode::Aspect));
                for video in [VideoMode::Actual, VideoMode::Aspect, VideoMode::Stretch] {
                    let value = face(&settings, key, platform, video).unwrap_or_else(||
                        panic!("{menu}: key {key} shows no value"));
                    assert!(value < SETTING_VALUE_NAMES.len(),
                        "{menu}: key {key} points at value {value}, past the names");
                }
                settings.change(key, step < 20);
            }
            // Screen Size and Default Core keep their own files, and General
            // (16-20) changes through cycle_general_row, not Settings::change.
            let own_file = key == SCREEN_SIZE_KEY || Engine::core_key_platform(key).is_some()
                || (16..=20).contains(&key) || key == 108;
            assert!(own_file || seen.len() > 1, "{menu}: key {key} never changes its value");
        }
    }

    #[test]
    fn a_neo_geo_game_menu_has_no_cheats_row() {
        // Not through NO_CHEATS: other tests read pause_rows in parallel.
        assert!(!pause_rows_for(false, false, true).contains(&PauseRow::Cheats));
        assert!(pause_rows_for(false, false, false).contains(&PauseRow::Cheats));
    }

    #[test]
    fn the_first_start_pictures_are_the_console_bars() {
        let jobs = StartJob::all();
        assert!(jobs[..BAND_PICTURES].iter().all(|j| matches!(j, StartJob::Band(_))));
        assert!(!matches!(jobs[BAND_PICTURES], StartJob::Band(_)));
    }

    #[test]
    fn band_colour_row_is_in_interface_and_names_every_colour() {
        for (i, c) in crate::settings::BandColour::ALL.iter().enumerate() {
            let mut s = Settings::default();
            s.band_colour = *c;
            let want = if *c == crate::settings::BandColour::Custom { BAND_CUSTOM_VALUE } else { BAND_VALUE + i };
            assert_eq!(face(&s, 108, Platform::Gba, VideoMode::Aspect), Some(want));
        }
        assert_eq!(SETTING_VALUE_NAMES[BAND_VALUE + 9], "BLACK");
        assert_eq!(SETTING_VALUE_NAMES[BAND_CUSTOM_VALUE], "CUSTOM");
        // The Neo Geo values keep their places.
        assert_eq!(SETTING_VALUE_NAMES[NEOGEO_SYSTEM_VALUE], "AUTO");
        assert_eq!(SETTING_VALUE_NAMES[NEOGEO_REGION_VALUE + 6], "EUROPE");
    }

    #[test]
    fn a_launcher_shelf_hands_over_its_system_and_the_document_uri() {
        let uri = "content://com.android.externalstorage.documents/tree/primary%3AROMs/document/primary%3AROMs%2Fsaturn%2FNiGHTS.cue";
        assert_eq!(handoff_text(Platform::Saturn, uri), format!("SATURN\n{uri}"));
        assert_eq!(handoff_text(Platform::Dreamcast, uri), format!("DREAMCAST\n{uri}"));
        assert_eq!(handoff_text(Platform::Ps2, "u"), "PS2\nu");
        assert_eq!(handoff_text(Platform::N64, "u"), "N64\nu");
        assert_eq!(handoff_text(Platform::Psp, "u"), "PSP\nu");
        // Android splits at the first newline: a URI never contains one, and
        // the system name is the Kotlin Systems constant.
        for platform in Platform::ALL.into_iter().filter(|p| p.external()) {
            let text = handoff_text(platform, uri);
            let (system, rest) = text.split_once('\n').unwrap();
            assert_eq!((system, rest), (platform.dir_name(), uri));
        }
        // The external shelves, exactly: nothing else is handed to another app.
        let external: Vec<_> = Platform::ALL.into_iter().filter(|p| p.external())
            .map(|p| p.dir_name()).collect();
        assert_eq!(external, ["PSP", "N64", "PS2", "SATURN", "DREAMCAST"]);
        // Their cores are the launcher "cores", and none has a Systems page.
        for platform in Platform::ALL.into_iter().filter(|p| p.external()) {
            assert!(Core::default_for(platform).external(), "{platform:?}");
            assert!(Engine::system_rows(platform).is_empty(), "{platform:?}");
        }
    }

    #[test]
    fn every_core_and_bezel_has_a_name() {
        for core in Core::ALL {
            assert!(core_value(core) < SETTING_VALUE_NAMES.len(), "{core:?}");
        }
        use crate::settings::Bezel;
        for bezel in Bezel::GB.into_iter().chain(Bezel::GBC).chain(Bezel::GBA)
            .chain(Bezel::NES).chain(Bezel::SNES).chain(Bezel::MD)
            .chain(Bezel::NGP).chain(Bezel::WS) {
            assert!(bezel_value(bezel) < SETTING_VALUE_NAMES.len(), "{bezel:?}");
        }
        assert_eq!(SETTING_VALUE_NAMES[bezel_value(Bezel::NgpAuto)], "AUTO");
        assert_eq!(SETTING_VALUE_NAMES[bezel_value(Bezel::WsAuto)], "AUTO");
        assert_eq!(SETTING_VALUE_NAMES[bezel_value(Bezel::Ngp)], "NEO GEO POCKET");
        assert_eq!(SETTING_VALUE_NAMES[bezel_value(Bezel::NgpColor)], "NGP COLOR");
        assert_eq!(SETTING_VALUE_NAMES[bezel_value(Bezel::Ws)], "WONDERSWAN");
        assert_eq!(SETTING_VALUE_NAMES[bezel_value(Bezel::WsColor)], "WONDERSWAN COLOR");
    }
}

#[cfg(test)]
mod error_notice_tests {
    use super::*;

    #[test]
    fn the_cause_never_reaches_the_screen() {
        while notify::take().is_some() {}
        set_error_message(text::settings(), &"Permission denied (os error 13)");
        set_error_message(Notice::problem(game_error_text("core: boom")), &"core: boom");
        assert_eq!(notify::take().as_deref(),
            Some("E\u{1f}\u{1f}Couldn't save settings\u{1f}Storage may be full"));
        assert_eq!(notify::take().as_deref(),
            Some("E\u{1f}\u{1f}Couldn't open this game. Check the ROM and core.\u{1f}"));
        assert_eq!(notify::take(), None);
    }

    #[test]
    fn only_a_failed_step_becomes_a_page() {
        assert_eq!(game_error_step("rom: ROM too small"), Some("rom"));
        assert_eq!(game_error_step("saves: Permission denied"), Some("saves"));
        assert_eq!(game_error_step("core: boom"), Some("core"));
        for refused in ["Save choice cancelled", "Shared save selection cancelled",
            "Core switch cancelled", "Couldn't copy the chosen save; both are unchanged",
            "Invalid ROM URI"] {
            assert_eq!(game_error_step(refused), None, "{refused}");
        }
    }

    #[test]
    fn a_launch_the_player_stopped_is_not_called_a_broken_game() {
        for said_no in ["Save choice cancelled", "Shared save selection cancelled",
            "Core switch cancelled"] {
            assert_eq!(game_stopped_notice(said_no), Notice::flash("Launch cancelled"), "{said_no}");
        }
        assert_eq!(game_stopped_notice("Couldn't copy the chosen save; both are unchanged"),
            Notice::problem("Couldn't copy the chosen save").hint("Both saves are unchanged"));
        assert_eq!(game_stopped_notice("Invalid ROM URI"),
            Notice::problem("Couldn't open this game. Check the ROM and core."));
    }

    #[test]
    fn the_debug_log_row_is_in_interface_with_save_and_clear() {
        assert_eq!(MENU_TEXT[DEBUG_LOG_TEXT], "Debug Log");
        assert_eq!(MENU_TEXT[SAVE_LOG_TEXT], "Save Log");
        assert_eq!(MENU_TEXT[CLEAR_LOG_TEXT], "Clear Log");
        assert_eq!(MENU_TEXT[PREVIOUS_VERSIONS_TEXT], "Previous Versions");
        let mut s = Settings::default();
        assert!(s.debug_log, "on by default");
        let face = |s: &Settings| setting_face(DEBUG_LOG_KEY, s, s,
            &EmulationProfile::from_settings(s), Platform::Gba, VideoMode::Aspect,
            &Platform::ALL.map(Core::default_for));
        assert_eq!(face(&s), Some(4));
        s.debug_log = false;
        assert_eq!(face(&s), Some(5));
        let mut v = serde_json::to_value(Settings::default()).unwrap();
        v.as_object_mut().unwrap().remove("debug_log");
        let old: Settings = serde_json::from_value(v).unwrap();
        assert!(old.debug_log, "settings saved before 3.0.9 load with the log on");
    }
}

#[cfg(test)]
mod cloud_state_event_tests {
    use super::{save_sync_event, save_sync_event_with_state, save_sync_suspend_event};

    fn parsed(event: &str) -> serde_json::Value { serde_json::from_str(event).unwrap() }

    #[test]
    fn a_suspend_says_so_and_carries_the_state_option() {
        let v = parsed(&save_sync_suspend_event("content://g", "mgba", "gpsp", false, true));
        assert_eq!(v["uri"], "content://g");
        assert_eq!(v["core"], "mgba");
        assert_eq!(v["mirrored_core"], "gpsp");
        assert_eq!(v["suspended"], true);
        assert_eq!(v["state"], true);
        assert!(v.get("exited").is_none(), "a suspend is not an eject");
    }

    #[test]
    fn a_suspend_without_the_eject_state_option_says_no_state() {
        let v = parsed(&save_sync_suspend_event("u", "mgba", "", false, false));
        assert_eq!(v["suspended"], true);
        assert_eq!(v["state"], false);
    }

    #[test]
    fn a_link_session_is_never_marked_suspended() {
        for option in [true, false] {
            let v = parsed(&save_sync_suspend_event("u", "mgba", "", true, option));
            assert!(v.get("suspended").is_none());
            assert!(v.get("state").is_none());
        }
    }

    #[test]
    fn an_eject_with_a_state_says_so() {
        let v: serde_json::Value = serde_json::from_str(
            &save_sync_event_with_state("content://g", "mgba", "", true, true)).unwrap();
        assert_eq!(v["exited"], true);
        assert_eq!(v["state"], true);
    }

    #[test]
    fn no_state_flag_without_a_state_or_outside_an_eject() {
        for event in [save_sync_event("u", "mgba", "", true),
                      save_sync_event_with_state("u", "mgba", "", true, false),
                      save_sync_event_with_state("u", "mgba", "", false, true)] {
            let v: serde_json::Value = serde_json::from_str(&event).unwrap();
            assert!(v.get("state").is_none(), "{event}");
        }
    }
}
