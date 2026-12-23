//! Per-cartridge opt-in latency profiles. Never touch the ROM or RetroArch saves.
use std::{fs, io, path::{Path, PathBuf}};
use serde::{Deserialize, Serialize};
use crate::{core_selection, settings::{self, Settings, Shader, Bezel, Blending, LcdEffect}};
use slot_store::{Core, Platform};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct EmulationProfile {
    pub show_fps: bool,
    // None means a legacy per-game profile inherits global Show Stats.
    // A newly edited profile persists its own explicit ON/OFF selection.
    pub show_fps_override: Option<bool>,
    // Frame Pacing RESPONSIVE (Choreographer loop) instead of NATIVE.
    pub responsive_loop: bool,
    pub run_ahead_frames: u8,
    // U1 pause menus: all are optional and inherit the corresponding
    // global preference until this specific ROM+core is edited.
    pub screen_shader: Option<Shader>,
    // The koko Custom shader chosen for this game. Kept apart from
    // screen_shader so an older build, which cannot parse "custom", still
    // reads the profile and shows the system's builtin shader instead.
    // Some(false) clears a Custom the system default has.
    pub screen_custom: Option<bool>,
    // This game's Shader Settings, over its system's.
    #[serde(skip_serializing_if = "KokoOverrides::is_empty")]
    pub koko_params: KokoOverrides,
    pub screen_bezel: Option<Bezel>,
    pub colour_correction_override: Option<bool>,
    pub gb_palettes_override: Option<bool>,
    pub ff_speed_override: Option<u8>,
    pub ff_sound_override: Option<bool>,
    pub rewind_override: Option<bool>,
    pub rewind_speed_override: Option<u8>,
    pub turbo_override: Option<bool>, // original KONKR "X/Y Buttons"
    pub rumble_override: Option<bool>,
    pub eject_save_override: Option<bool>,
    // Boktai's sun: 0..=10, SUN_AUTO for the time of day, or SUN_SENSOR
    // for the light sensor. None follows the handheld (sensor if it has
    // one).
    pub sun: Option<u8>,
    // Frame Blending, LCD Effect and Dither Blending changed in game are
    // this game's; Settings > Systems keeps each system's default (Siham
    // 2026-11-10).
    pub blending_override: Option<Blending>,
    pub lcd_effect_override: Option<LcdEffect>,
    pub dither_override: Option<bool>,
    // Tilt and gyro games' sensitivity, MOTION_MIN..=MOTION_MAX; None is
    // MOTION_DEFAULT, the sensors as they read (upstream v2.3.0).
    pub motion: Option<u8>,
}

/// A game's own Shader Settings, one entry per `KOKO_PAGE_IDS`: inherit the
/// system's, the preset's own, or a value (kept in ten-thousandths so the
/// profile stays `Copy + Eq`). In the file: id to number, null for the preset's.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct KokoOverrides([Option<Option<i32>>; settings::KOKO_PAGE_IDS.len()]);

const KOKO_SCALE: f64 = 10_000.0;

impl KokoOverrides {
    pub fn is_empty(&self) -> bool { self.0.iter().all(Option::is_none) }
    /// Records what `settings` (the system's) has to become for this game:
    /// `value`, or with None the preset's own.
    pub fn set(&mut self, system: &Settings, platform: Platform, id: &str, value: Option<f32>) {
        let Some(at) = settings::KOKO_PAGE_IDS.iter().position(|&i| i == id) else { return };
        let inherited = system.koko_page_params(platform).iter().any(|(i, _)| i == id);
        self.0[at] = match value {
            Some(v) => Some(Some((f64::from(v) * KOKO_SCALE).round() as i32)),
            None if inherited => Some(None),
            None => None,
        };
    }
    fn apply(&self, target: &mut Settings, platform: Platform) {
        for (&id, entry) in settings::KOKO_PAGE_IDS.iter().zip(self.0) {
            if let Some(value) = entry {
                target.set_koko_param(platform, id,
                    value.map(|v| (f64::from(v) / KOKO_SCALE) as f32));
            }
        }
    }
}

impl Serialize for KokoOverrides {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.collect_map(settings::KOKO_PAGE_IDS.iter().zip(self.0)
            .filter_map(|(id, entry)| entry.map(|v| (id, v.map(|v| f64::from(v) / KOKO_SCALE)))))
    }
}

impl<'de> Deserialize<'de> for KokoOverrides {
    fn deserialize<D: serde::Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let file = std::collections::BTreeMap::<String, Option<f64>>::deserialize(deserializer)?;
        let mut out = Self::default();
        for (slot, id) in out.0.iter_mut().zip(settings::KOKO_PAGE_IDS) {
            *slot = file.get(id).map(|v| v.map(|v| (v * KOKO_SCALE).round() as i32));
        }
        Ok(out)
    }
}

pub const MOTION_MIN: u8 = 1;
pub const MOTION_MAX: u8 = 10;
pub const MOTION_DEFAULT: u8 = 5;
/// How much a sensitivity level scales a tilt or a turn: 1.0 at the
/// default, each step the same feel (x1.41 below it, x1.32 above), from
/// 0.25 at 1 to 4.0 at 10.
pub fn motion_factor(level: u8) -> f32 {
    let steps = f32::from(level.clamp(MOTION_MIN, MOTION_MAX)) - f32::from(MOTION_DEFAULT);
    2f32.powf(steps / if steps < 0.0 { 2.0 } else { 2.5 })
}

pub const SUN_SENSOR: u8 = 11;
pub const SUN_AUTO: u8 = 12;
/// Local time of day in minutes, from Android's status clock; u32::MAX
/// until the first one arrives.
pub static LOCAL_MINUTES: std::sync::atomic::AtomicU32 =
    std::sync::atomic::AtomicU32::new(u32::MAX);
/// "HH:MM" from the status clock, in minutes since midnight.
pub fn set_local_clock(clock: &str) {
    let mut parts = clock.split(':').map(|part| part.parse::<u32>().ok());
    if let (Some(Some(hours)), Some(Some(minutes)), None) =
        (parts.next(), parts.next(), parts.next()) {
        if hours < 24 && minutes < 60 {
            LOCAL_MINUTES.store(hours * 60 + minutes, std::sync::atomic::Ordering::Relaxed);
        }
    }
}
/// AUTO: the sun follows the clock, as the real cartridge follows the
/// sky. Night until 6:00, full at 13:00, night again from 20:00. Without
/// a clock yet, half the gauge.
pub fn auto_sun(minutes: u32, top: u8) -> u8 {
    const RISE: f32 = 6.0 * 60.0;
    const SET: f32 = 20.0 * 60.0;
    if minutes == u32::MAX { return top.div_ceil(2); }
    let minutes = minutes as f32;
    if minutes <= RISE || minutes >= SET { return 0; }
    let day = std::f32::consts::PI * (minutes - RISE) / (SET - RISE);
    (f32::from(top) * day.sin()).round() as u8
}
/// Night, like RetroArch, or the real light when the handheld can
/// measure it. Each Boktai calibrates its sensor in the dark once and
/// counts its bars from there: calibrated under a manual sun, its gauge
/// never fills.
pub fn default_sun(light_sensor: bool) -> u8 {
    if light_sensor { SUN_SENSOR } else { 0 }
}
/// The highest manual sun: one per bar of the game's gauge, 8 in
/// Boktai 1 and 10 in Boktai 2 and 3.
pub fn sun_top(boktai1: bool) -> u8 {
    if boktai1 { 8 } else { 10 }
}
/// The light a solar cartridge reads for a manual sun, None for SENSOR.
/// Sun N shows N bars, measured on a KPA with the game calibrated at 0.
/// Boktai 1 (8 bars) uses mGBA's own steps (0x16 + GBA_LUX_LEVELS),
/// leaving out the two that repeated a bar (106 and 161). Boktai 2 (10
/// bars) showed 2 bars at 33, 3 at 39 and 45, 4 at 56, 5 at 68, 6 at 80,
/// 7 from 91 (flickering with 6 right there), 8 at 114, 9 at 137 and 10
/// from 183; 1 lies below 33.
pub fn sun_luminance(sun: u8, boktai1: bool) -> Option<u8> {
    const BOKTAI1: [u8; 9] = [22, 27, 33, 40, 49, 64, 84, 131, 205];
    const LATER: [u8; 11] = [22, 27, 33, 45, 56, 68, 80, 96, 114, 137, 183];
    if sun == SUN_SENSOR { return None; }
    let top = sun_top(boktai1);
    let sun = if sun == SUN_AUTO {
        auto_sun(LOCAL_MINUTES.load(std::sync::atomic::Ordering::Relaxed), top)
    } else { sun };
    let sun = usize::from(sun.min(top));
    Some(if boktai1 { BOKTAI1[sun] } else { LATER[sun] })
}
/// The brightest light a game accepts: from 254, Boktai 2 reads the
/// cartridge's answer as no sun at all and its gauge drains to 0.
pub const MAX_LUMINANCE: u8 = 253;
/// mGBA's own conversion of light sensor lux (cbrt(lux) * 8).
pub fn lux_luminance(lux: f32) -> u8 {
    (lux.max(0.0).cbrt() * 8.0).min(f32::from(MAX_LUMINANCE)) as u8
}

/// The shader a home system starts with (Settings::default).
fn default_home_shader(platform: Platform) -> Shader {
    match platform {
        Platform::Nes | Platform::Fds | Platform::Snes | Platform::Md => Shader::ZfastCrt,
        _ => Shader::Off,
    }
}

impl EmulationProfile {
    pub fn from_settings(settings: &Settings) -> Self {
        Self { show_fps: settings.show_fps,
            show_fps_override: None,
            responsive_loop: settings.responsive_loop,
            run_ahead_frames: settings.run_ahead_frames,
            screen_shader: None, screen_custom: None, koko_params: KokoOverrides::default(),
            screen_bezel: None,
            colour_correction_override: None,
            gb_palettes_override: None, ff_speed_override: None,
            ff_sound_override: None, rewind_override: None,
            rewind_speed_override: None,
            turbo_override: None, rumble_override: None,
            eject_save_override: None, sun: None, motion: None,
            blending_override: None, lcd_effect_override: None, dither_override: None }
    }
    /// Materialise the *current* game's per-ROM settings without mutating
    /// Settings.json or any other game's configured defaults.
    pub fn apply_visual_and_gameplay(&self, settings: &mut Settings, platform: Platform) {
        if let Some(shader)=self.screen_shader {
            // Non-destructive migration for GBA per-game profiles saved before
            // the official LCD Grid V2 replaced Slot's old Grid entry.
            let shader=if platform==Platform::Gba && shader==Shader::Grid {
                Shader::LcdGridV2
            } else { shader };
            settings.set_shader_for(platform,shader);
        }
        if settings::koko_key(platform).is_some() {
            match self.screen_custom {
                Some(true) => settings.set_shader_for(platform,Shader::Custom),
                // This game left Custom: without its own builtin it gets
                // the system's default one.
                Some(false) if self.screen_shader.is_none()
                    && settings.shader_for(platform)==Shader::Custom =>
                    settings.set_shader_for(platform,default_home_shader(platform)),
                _ => {}
            }
        }
        self.koko_params.apply(settings, platform);
        if let Some(value)=self.colour_correction_override {
            settings.set_colour_for(platform,value);
        }
        if let Some(value)=self.screen_bezel {settings.set_bezel_for(platform,value);}
        if let Some(value)=self.gb_palettes_override { settings.gb_palettes=value; }
        if let Some(value)=self.ff_speed_override { settings.ff_speed=value; }
        if let Some(value)=self.ff_sound_override { settings.ff_sound=value; }
        if let Some(value)=self.rewind_override { settings.rewind=value; }
        // A PlayStation state is ~5 MB: Rewind is off unless this game
        // turns it on.
        else if platform==Platform::Psx { settings.rewind=false; }
        if let Some(speed)=self.rewind_speed_override { settings.rewind_speed=speed; }
        if let Some(value)=self.turbo_override { settings.turbo=value; }
        if let Some(value)=self.rumble_override { settings.rumble=value; }
        if let Some(value)=self.eject_save_override { settings.eject_save=value; }
        if let Some(value)=self.blending_override { *settings.blending_mut(platform)=value; }
        if let Some(value)=self.lcd_effect_override { settings.set_lcd_effect_for(platform,value); }
        if let Some(value)=self.dither_override {
            if platform==Platform::Md { settings.dither_blend_md=value; }
        }
    }

    /// Screen/Gameplay pause edits are scoped to the current cart and core.
    /// Using the existing global Settings::change() preserves Slot's exact
    /// cycling rules, including its KONKR X/Y Buttons naming/values.
    pub fn change_visual_and_gameplay(&mut self, global: &Settings,
        platform: Platform, key: usize, right: bool) -> bool
    {
        let mut view=global.clone();
        self.apply_visual_and_gameplay(&mut view,platform);
        // Menu key 1 inherited shared GB/GBC shader from RC1. Route
        // GBC to its new key without altering the GBA or GB settings.
        let actual_key=match (platform,key) {
            (Platform::Gbc,1)=>21,
            (Platform::Gba,2)=>22,
            (Platform::Gbc,2)=>23,
            (Platform::Gb,2)=>24,
            (_,25..=27|44..=46|72|75|105|settings::BEZEL_NGP_KEY|settings::BEZEL_WS_KEY)=>
                Settings::bezel_key(platform),
            (_,47..=49|70|73|103)=>Settings::home_shader_key(platform).unwrap_or(key),
            _=>key,
        };
        if !view.change(actual_key,right) { return false; }
        match key {
            0 if platform==Platform::Gba =>
                self.screen_shader=Some(view.shader_gba),
            // The paused game's rows send each system's own key (21 GBC
            // shader, 22/23/24 corrections); 1 and 2 are the old shared ones.
            1|21|47..=49|70|73|103|settings::SHADER_NGP_KEY|settings::SHADER_WS_KEY
                if platform!=Platform::Gba => {
                let shader=view.shader_for(platform);
                if shader==Shader::Custom {
                    // Never written into screen_shader (older builds).
                    self.screen_custom=Some(true);
                } else {
                    self.screen_shader=Some(shader);
                    if settings::koko_key(platform).is_some() {
                        self.screen_custom=Some(false);
                    }
                }
            },
            2|22|23|24 => self.colour_correction_override=Some(view.colour_for(platform)),
            25..=27|44..=46|72|75|105|settings::BEZEL_NGP_KEY|settings::BEZEL_WS_KEY =>
                self.screen_bezel=Some(view.bezel_for(platform)),
            3 if platform==Platform::Gb =>
                self.gb_palettes_override=Some(view.gb_palettes),
            4 => self.ff_speed_override=Some(view.ff_speed),
            5 => self.ff_sound_override=Some(view.ff_sound),
            6 => {
                self.rewind_override=Some(view.rewind);
                self.rewind_speed_override=Some(view.rewind_speed);
            },
            7 => self.turbo_override=Some(view.turbo),
            8 => self.rumble_override=Some(view.rumble),
            9 => self.eject_save_override=Some(view.eject_save),
            60..=65|71|74|settings::BLENDING_NGP_KEY|settings::BLENDING_WS_KEY =>
                self.blending_override=Some(view.blending_for(platform)),
            66..=68|settings::LCD_EFFECT_NGP_KEY|settings::LCD_EFFECT_WS_KEY =>
                self.lcd_effect_override=Some(view.lcd_effect_for(platform)),
            69 if platform==Platform::Md => self.dither_override=Some(view.dither_blend_md),
            _ => return false,
        }
        true
    }

    pub fn sanitize(mut self) -> Self {
        if self.screen_shader==Some(Shader::Custom) {
            self.screen_shader=None;
            self.screen_custom=Some(true);
        }
        if self.run_ahead_frames > 2 { self.run_ahead_frames = 0; }
        if self.rewind_speed_override.is_some_and(|speed|
            !settings::REWIND_SPEEDS.contains(&speed)) {
            self.rewind_speed_override=None;
        }
        if !settings::SPEEDS.contains(&self.ff_speed_override.unwrap_or(2)) {
            self.ff_speed_override=None;
        }
        if self.sun.is_some_and(|sun| sun > SUN_AUTO) { self.sun = None; }
        if self.motion.is_some_and(|m| !(MOTION_MIN..=MOTION_MAX).contains(&m)) {
            self.motion = None;
        }
        self
    }
    /// The game's motion sensitivity.
    pub fn motion(&self) -> u8 {
        self.motion.unwrap_or(MOTION_DEFAULT).clamp(MOTION_MIN, MOTION_MAX)
    }
    /// One step up or down, stopping at the ends.
    pub fn change_motion(&mut self, up: bool) {
        let level = self.motion();
        self.motion = Some(if up { (level + 1).min(MOTION_MAX) }
            else { level.saturating_sub(1).max(MOTION_MIN) });
    }
    pub fn change(&mut self, key: usize, right: bool) -> bool {
        let before = *self;
        match key {
            10 => {
                self.show_fps = !self.show_fps;
                self.show_fps_override = Some(self.show_fps);
            },
            11 => self.responsive_loop = !self.responsive_loop,
            12 => self.run_ahead_frames =
                settings::cycle_u8(self.run_ahead_frames, 2, right),
            _ => return false,
        }
        *self != before
    }
    /// The game's sun, `top` being its highest manual level.
    pub fn sun(&self, light_sensor: bool, top: u8) -> u8 {
        match self.sun {
            Some(SUN_SENSOR) if !light_sensor => default_sun(false),
            Some(SUN_SENSOR) => SUN_SENSOR,
            Some(SUN_AUTO) => SUN_AUTO,
            Some(sun) => sun.min(top),
            None => default_sun(light_sensor),
        }
    }
    /// 0, 1 … top, SENSOR when the handheld has a light sensor, AUTO,
    /// then round to 0 again: in the menu and with the in-game shortcuts.
    pub fn change_sun(&mut self, light_sensor: bool, top: u8, right: bool) {
        let sensor = light_sensor as u8;
        let at = match self.sun(light_sensor, top) {
            SUN_SENSOR => top + 1,
            SUN_AUTO => top + 1 + sensor,
            sun => sun,
        };
        let next = settings::cycle_u8(at, top + 1 + sensor, right);
        self.sun = Some(match next {
            next if next <= top => next,
            next if next == top + 1 + sensor => SUN_AUTO,
            _ => SUN_SENSOR,
        });
    }
    fn legacy_path(root: &Path, uri: &str) -> PathBuf {
        root.join("GameEmulation").join(format!("{}.json", core_selection::key(uri)))
    }
    fn path(root: &Path, uri: &str, core: Core) -> PathBuf {
        root.join("GameEmulation").join(
            format!("{}.{}.json", core_selection::key(uri), core.as_str()))
    }
    /// Core-specific profiles supersede old ROM-only JSON files. Reading an
    /// old profile never migrates or deletes it: the other core can still
    /// inherit it until the user customizes or resets that core explicitly.
    pub fn load(root: &Path, uri: &str, core: Core) -> Option<Self> {
        let value: serde_json::Value = match fs::read(Self::path(root, uri, core)) {
            Ok(bytes) => {
                let value: serde_json::Value = serde_json::from_slice(&bytes).ok()?;
                // A reset must mask legacy ROM-only overrides for this core.
                if value.get("inherit_global").and_then(|v| v.as_bool()) == Some(true) {
                    return None;
                }
                value
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound =>
                serde_json::from_slice(&fs::read(Self::legacy_path(root, uri)).ok()?).ok()?,
            Err(_) => return None,
        };
        let native = settings::legacy_pacing_is_native(&value);
        serde_json::from_value::<Self>(value).ok().map(|mut profile| {
            if native { profile.responsive_loop = false; }
            profile.sanitize()
        })
    }
    fn atomic_write(path: &Path, data: &[u8]) -> io::Result<()> {
        fs::create_dir_all(path.parent().expect("app-owned profile path"))?;
        // fsync before and after the rename: a power cut keeps either the
        // previous profile or the new one, never an empty file.
        slot_store::atomic_write(path, data)
    }
    pub fn save(self, root: &Path, uri: &str, core: Core) -> io::Result<()> {
        let data = serde_json::to_vec_pretty(&self.sanitize()).map_err(io::Error::other)?;
        Self::atomic_write(&Self::path(root, uri, core), &data)
    }
    /// Reset only the selected core. A tiny marker masks an earlier per-ROM
    /// profile without rewriting or deleting that legacy file (or the other
    /// core's profile). With no legacy profile, removal restores inheritance.
    pub fn clear(root: &Path, uri: &str, core: Core) -> io::Result<()> {
        let path = Self::path(root, uri, core);
        if Self::legacy_path(root, uri).exists() {
            Self::atomic_write(&path, br#"{"inherit_global":true}"#)
        } else {
            match fs::remove_file(path) {
                Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
                result => result,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn a_games_shader_settings_sit_over_its_systems() {
        let mut system = Settings::default();
        system.set_koko_param(Platform::Snes, "SATURATION", Some(1.2));
        system.set_koko_param(Platform::Snes, "GAMMA_OUT", Some(0.4));
        let mut game = EmulationProfile::from_settings(&system);
        assert!(!serde_json::to_string(&game).unwrap().contains("koko_params"));
        game.koko_params.set(&system, Platform::Snes, "SATURATION", Some(0.8));
        // The preset's own, though the system has a value.
        game.koko_params.set(&system, Platform::Snes, "GAMMA_OUT", None);
        // The preset's own where the system has none: nothing to remember.
        game.koko_params.set(&system, Platform::Snes, "NTSC_MIX", None);
        let json = serde_json::to_string(&game).unwrap();
        assert!(json.contains(r#""koko_params":{"GAMMA_OUT":null,"SATURATION":0.8}"#), "{json}");
        let read: EmulationProfile = serde_json::from_str(&json).unwrap();
        assert_eq!(read, game);
        let mut view = system.clone();
        read.apply_visual_and_gameplay(&mut view, Platform::Snes);
        assert_eq!(view.koko_page_params(Platform::Snes), [("SATURATION".to_string(), 0.8)]);
        assert_eq!(system.koko_page_params(Platform::Snes).len(), 2, "the system's own is untouched");
        let other: EmulationProfile = serde_json::from_str(r#"{"koko_params":{"GONE":1}}"#).unwrap();
        assert!(other.koko_params.is_empty());
    }

    #[test]
    fn motion_sensitivity_steps_between_its_ends() {
        let mut profile = EmulationProfile::default();
        assert_eq!(profile.motion(), MOTION_DEFAULT);
        assert_eq!(motion_factor(profile.motion()), 1.0, "the default leaves the sensors alone");
        profile.change_motion(true);
        assert_eq!(profile.motion(), 6);
        for _ in 0..10 { profile.change_motion(true); }
        assert_eq!(profile.motion(), MOTION_MAX);
        for _ in 0..20 { profile.change_motion(false); }
        assert_eq!(profile.motion(), MOTION_MIN);
        assert_eq!(motion_factor(MOTION_MIN), 0.25);
        assert!((motion_factor(MOTION_MAX) - 4.0).abs() < 1e-5);
        assert!((motion_factor(3) - 0.5).abs() < 1e-6);
        assert_eq!(EmulationProfile { motion: Some(42), ..profile }.sanitize().motion, None);
    }

    #[test]
    fn sun_follows_the_handheld_until_chosen() {
        let mut profile=EmulationProfile::default();
        assert_eq!(profile.sun(true, 10), SUN_SENSOR);
        assert_eq!(profile.sun(false, 10), 0, "night, to calibrate in the dark");
        profile.change_sun(true, 10, true);
        assert_eq!(profile.sun(true, 10), SUN_AUTO, "after SENSOR comes AUTO");
        profile.change_sun(true, 10, true);
        assert_eq!(profile.sun(true, 10), 0, "after AUTO comes 0");
        profile.change_sun(false, 10, false);
        assert_eq!(profile.sun(false, 10), SUN_AUTO, "AUTO closes the round");
        profile.change_sun(false, 10, false);
        assert_eq!(profile.sun(false, 10), 10);
        assert_eq!(profile.sun(false, 8), 8, "Boktai 1 stops at 8 bars");
        profile.change_sun(true, 8, true);
        assert_eq!(profile.sun(true, 8), SUN_SENSOR, "SENSOR follows 8 in Boktai 1");
        profile.change_sun(true, 8, true);
        assert_eq!(profile.sun(true, 8), SUN_AUTO, "then AUTO");
        profile.change_sun(true, 8, true);
        assert_eq!(profile.sun(true, 8), 0, "then 0 again");
        profile.change_sun(true, 8, false);
        assert_eq!(profile.sun(true, 8), SUN_AUTO, "and back the other way");
        profile.change_sun(false, 8, false);
        assert_eq!(profile.sun(false, 8), 8, "no SENSOR without a light sensor");
        assert_eq!(EmulationProfile { sun: Some(SUN_AUTO), ..profile }.sanitize().sun,
            Some(SUN_AUTO));
        profile.sun=Some(SUN_SENSOR);
        assert_eq!(profile.sun(false, 10), 0, "no light sensor on this handheld");
        assert_eq!(sun_luminance(SUN_SENSOR, true), None);
        assert_eq!(sun_luminance(0, true), Some(0x16));
        assert_eq!(sun_luminance(7, true), Some(0x16 + 109));
        assert_eq!(sun_luminance(8, true), Some(0x16 + 183));
        assert_eq!(sun_luminance(10, true), Some(0x16 + 183));
        assert_eq!(sun_luminance(0, false), Some(22));
        assert_eq!(sun_luminance(5, false), Some(68));
        assert_eq!(sun_luminance(10, false), Some(183));
        assert_eq!(lux_luminance(1000.0), 80);
        assert_eq!(lux_luminance(1e9), MAX_LUMINANCE);
        assert_eq!(EmulationProfile { sun: Some(40), ..profile }.sanitize().sun, None);
    }
    #[test]
    fn auto_sun_follows_the_clock() {
        let at = |h: u32, m: u32| auto_sun(h * 60 + m, 10);
        assert_eq!(at(3, 0), 0);
        assert_eq!(at(6, 0), 0);
        assert_eq!(at(9, 30), 7);
        assert_eq!(at(13, 0), 10, "full at 13:00");
        assert_eq!(at(16, 30), 7);
        assert_eq!(at(20, 0), 0);
        assert_eq!(auto_sun(13 * 60, 8), 8);
        assert_eq!(auto_sun(u32::MAX, 10), 5, "half the gauge without a clock");
        set_local_clock("bad");
        set_local_clock("25:00");
        assert_eq!(LOCAL_MINUTES.load(std::sync::atomic::Ordering::Relaxed), u32::MAX);
        set_local_clock("13:00");
        assert_eq!(sun_luminance(SUN_AUTO, false), Some(183));
        assert_eq!(sun_luminance(SUN_AUTO, true), Some(0x16 + 183));
    }
    #[test]
    fn old_per_game_gba_grid_becomes_grid_v2_without_changing_gb() {
        let profile=EmulationProfile {
            screen_shader: Some(Shader::Grid), ..Default::default()
        };
        let mut gba=Settings::default();
        profile.apply_visual_and_gameplay(&mut gba,Platform::Gba);
        assert_eq!(gba.shader_gba,Shader::LcdGridV2);
        let mut gb=Settings::default();
        profile.apply_visual_and_gameplay(&mut gb,Platform::Gb);
        assert_eq!(gb.shader_gb,Shader::Grid);
    }

    #[test]
    fn legacy_globals_inherited_until_game_is_customized() {
        let mut settings = Settings::default();
        settings.responsive_loop = true;
        let mut profile = EmulationProfile::from_settings(&settings);
        assert!(profile.responsive_loop);
        assert!(profile.change(12, true));
        assert_eq!(profile.run_ahead_frames, 1);
        assert!(profile.change(12, true));
        assert_eq!(profile.run_ahead_frames, 2);
        assert!(profile.change(12, true));
        assert_eq!(profile.run_ahead_frames, 0);
        assert_eq!(EmulationProfile::default().show_fps_override, None);
    }

    #[test]
    fn old_per_game_pacing_modes_become_native() {
        let root = std::env::temp_dir().join(format!(
            "slot-konkr-emulation-pacing-{}", std::process::id()));
        let uri = "content://roms/pacing";
        let path = EmulationProfile::path(&root, uri, Core::Mgba);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        for old in [r#"{"responsive_pacing":true,"run_ahead_frames":1}"#,
            r#"{"responsive_pacing":true,"display_sync_pacing":true}"#,
            r#"{"hybrid_pacing":true}"#, r#"{"retroarch_clock_pacing":true}"#,
            r#"{"retroarch_sync_pacing":false,"responsive_loop":true}"#] {
            fs::write(&path, old).unwrap();
            let p = EmulationProfile::load(&root, uri, Core::Mgba).unwrap();
            assert!(!p.responsive_loop, "{old}");
        }
        fs::write(&path,
            r#"{"retroarch_sync_pacing":true,"responsive_loop":true,"run_ahead_frames":1}"#)
            .unwrap();
        let kept = EmulationProfile::load(&root, uri, Core::Mgba).unwrap();
        assert!(kept.responsive_loop && kept.run_ahead_frames == 1);
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn per_game_frame_pacing_toggles_and_roundtrips_without_global_changes() {
        let globals = Settings::first_install_defaults();
        let mut profile = EmulationProfile::from_settings(&globals);
        assert!(!profile.responsive_loop);
        assert!(profile.change(11, true));
        assert!(profile.responsive_loop);
        let json = serde_json::to_string(&profile).unwrap();
        let restored: EmulationProfile = serde_json::from_str(&json).unwrap();
        assert_eq!(restored, profile);
        assert!(!globals.responsive_loop);
        assert!(profile.change(11, false) && !profile.responsive_loop);
    }

    #[test]
    fn playstation_blending_and_rewind_in_game_are_the_games() {
        let globals = Settings::first_install_defaults();
        let mut profile = EmulationProfile::from_settings(&globals);
        assert!(profile.change_visual_and_gameplay(&globals, Platform::Psx, 71, true));
        assert_eq!(profile.blending_override, Some(settings::Blending::Mix));
        assert_eq!(globals.blending_psx, settings::Blending::Off);
        let mut view = globals.clone();
        view.rewind = true;
        let fresh = EmulationProfile::from_settings(&globals);
        fresh.apply_visual_and_gameplay(&mut view, Platform::Psx);
        assert!(!view.rewind, "Rewind is off for a PlayStation game until it turns it on");
        profile.apply_visual_and_gameplay(&mut view, Platform::Psx);
        assert_eq!(view.blending_psx, settings::Blending::Mix);
    }

    #[test]
    fn in_game_lcd_effect_blending_and_dither_stay_the_games() {
        let globals = Settings { lcd_effect_gbc: settings::LcdEffect::Off,
            ..Settings::first_install_defaults() };
        let mut profile = EmulationProfile::from_settings(&globals);
        assert!(profile.change_visual_and_gameplay(&globals, Platform::Gbc, 67, true));
        assert!(profile.change_visual_and_gameplay(&globals, Platform::Gbc, 61, true));
        assert!(profile.change_visual_and_gameplay(&globals, Platform::Md, 69, true));
        assert!(!profile.change_visual_and_gameplay(&globals, Platform::Gb, 69, true));
        assert_eq!(globals.lcd_effect_gbc, settings::LcdEffect::Off);
        assert_eq!(globals.blending_gbc, settings::Blending::Off);
        let mut view = globals.clone();
        profile.apply_visual_and_gameplay(&mut view, Platform::Gbc);
        assert_eq!(view.lcd_effect_gbc, settings::LcdEffect::Transparency);
        assert_eq!(view.blending_gbc, settings::Blending::Mix);
        assert_eq!(view.lcd_effect_gba, globals.lcd_effect_gba);
        let json = serde_json::to_string(&profile).unwrap();
        assert_eq!(serde_json::from_str::<EmulationProfile>(&json).unwrap(), profile);
        let legacy: EmulationProfile = serde_json::from_str("{}").unwrap();
        assert_eq!((legacy.lcd_effect_override, legacy.blending_override, legacy.dither_override),
            (None, None, None));
    }

    #[test]
    fn new_game_profiles_inherit_native_pacing_and_no_runahead() {
        let fresh = Settings::first_install_defaults();
        let game = EmulationProfile::from_settings(&fresh);
        assert!(!game.responsive_loop);
        // Run-Ahead 1 on a fresh install (Andrew, 2026-11-27).
        assert_eq!(game.run_ahead_frames, 1);
        let mut responsive = fresh.clone();
        responsive.responsive_loop = true;
        responsive.run_ahead_frames = 1;
        let game = EmulationProfile::from_settings(&responsive);
        assert!(game.responsive_loop && game.run_ahead_frames == 1);
    }

    #[test]
    fn old_game_profiles_inherit_global_stats_until_explicitly_changed() {
        let old: EmulationProfile = serde_json::from_str(
            r#"{"show_fps":false,"display_sync_pacing":true,"responsive_pacing":true}"#
        ).unwrap();
        assert_eq!(old.show_fps_override, None);
        assert!(!old.show_fps);
        let mut profile = EmulationProfile::from_settings(&Settings::default());
        assert_eq!(profile.show_fps_override, None);
        assert!(profile.change(10, true));
        assert_eq!(profile.show_fps_override, Some(true));
        assert!(profile.change(10, true));
        assert_eq!(profile.show_fps_override, Some(false));
    }

    #[test]
    fn rewind_speed_inherits_global_until_per_game_is_customized() {
        let mut global=Settings::default();
        global.rewind_speed=3;
        let mut profile=EmulationProfile::from_settings(&global);
        let legacy: EmulationProfile=serde_json::from_str(
            r#"{"rewind_override":true,"ff_speed_override":4}"#).unwrap();
        assert_eq!(legacy.rewind_speed_override,None);
        let mut scoped=global.clone();
        legacy.apply_visual_and_gameplay(&mut scoped,Platform::Gba);
        assert_eq!(scoped.rewind_speed,3);
        assert!(profile.change_visual_and_gameplay(&global,Platform::Gba,6,true));
        assert_eq!(profile.rewind_override,Some(true));
        assert_eq!(profile.rewind_speed_override,Some(5));
        assert_eq!(global.rewind_speed,3);
        let mut scoped=global.clone();
        profile.apply_visual_and_gameplay(&mut scoped,Platform::Gba);
        assert_eq!(scoped.rewind_speed,5);
        assert_eq!(scoped.ff_speed,global.ff_speed);
        assert_eq!(scoped.run_ahead_frames,global.run_ahead_frames);
        let json=serde_json::to_string(&profile).unwrap();
        assert_eq!(serde_json::from_str::<EmulationProfile>(&json).unwrap(),profile);
    }

    #[test]
    fn pause_screen_and_gameplay_edits_never_change_global_defaults() {
        let baseline=Settings::default();
        let global=baseline.clone();
        let mut p=EmulationProfile::from_settings(&global);
        assert!(p.change_visual_and_gameplay(&global,Platform::Gba,0,true));
        assert!(p.change_visual_and_gameplay(&global,Platform::Gba,2,true));
        assert!(p.change_visual_and_gameplay(&global,Platform::Gba,7,true));
        assert_eq!(baseline,global,"Pause edits never mutate Settings.json");
        assert_eq!(p.screen_shader,Some(Shader::Lcd3x));
        assert_eq!(p.colour_correction_override,Some(true));
        assert_eq!(p.turbo_override,Some(!global.turbo));
        let mut effective=global.clone();
        p.apply_visual_and_gameplay(&mut effective,Platform::Gba);
        assert_eq!(effective.shader_gba,Shader::Lcd3x);
        assert_eq!(effective.shader_gb,global.shader_gb);
        assert!(!effective.turbo);
        assert!(effective.colour_correction);
    }

    #[test]
    fn gbc_screen_override_does_not_touch_gb_or_gba_defaults() {
        let global=Settings::default();
        let mut profile=EmulationProfile::from_settings(&global);
        assert!(profile.change_visual_and_gameplay(&global,Platform::Gbc,1,true));
        assert!(profile.change_visual_and_gameplay(&global,Platform::Gbc,2,true));
        assert!(profile.change_visual_and_gameplay(&global,Platform::Gbc,26,true));
        let mut scoped=global.clone();
        profile.apply_visual_and_gameplay(&mut scoped,Platform::Gbc);
        assert_ne!(scoped.shader_gbc,global.shader_gbc);
        assert_eq!(scoped.shader_gb,global.shader_gb);
        assert_eq!(scoped.shader_gba,global.shader_gba);
        assert!(scoped.colour_correction_gbc);
        assert_eq!(scoped.colour_correction_gb,global.colour_correction_gb);
        assert_eq!(scoped.bezel_gbc,Bezel::Color);
        assert_eq!(global,Settings::default());
    }

    #[test]
    fn a_paused_neo_geo_pocket_or_wonderswan_keeps_its_own_bezel() {
        let global=Settings::default();
        for (platform,key,want) in [(Platform::Ngp,settings::BEZEL_NGP_KEY,Bezel::Ngp),
            (Platform::Ws,settings::BEZEL_WS_KEY,Bezel::Ws)] {
            let mut profile=EmulationProfile::from_settings(&global);
            assert!(profile.change_visual_and_gameplay(&global,platform,key,true),"{platform:?}");
            assert_eq!(profile.screen_bezel,Some(want));
            let mut scoped=global.clone();
            profile.apply_visual_and_gameplay(&mut scoped,platform);
            assert_eq!(scoped.bezel_for(platform),want);
        }
        assert_eq!((global.bezel_ngp,global.bezel_ws),(Bezel::NgpAuto,Bezel::WsAuto));
    }

    #[test]
    fn the_paused_games_own_screen_keys_are_saved_for_that_game() {
        let global=Settings::default();
        for (platform,shader,colour) in [(Platform::Gba,0,22),(Platform::Gbc,21,23),(Platform::Gb,1,24)] {
            let mut p=EmulationProfile::from_settings(&global);
            assert!(p.change_visual_and_gameplay(&global,platform,colour,true),"{platform:?}");
            assert_eq!(p.colour_correction_override,Some(!global.colour_for(platform)));
            assert!(p.change_visual_and_gameplay(&global,platform,shader,true),"{platform:?}");
            let mut scoped=global.clone();
            p.apply_visual_and_gameplay(&mut scoped,platform);
            assert_ne!(scoped.shader_for(platform),global.shader_for(platform),"{platform:?}");
            assert_ne!(scoped.colour_for(platform),global.colour_for(platform),"{platform:?}");
        }
    }

    #[test]
    fn custom_in_game_sets_screen_custom_not_screen_shader() {
        settings::tests::with_koko_available(true, || {
            let global=Settings { shader_snes: Shader::XbrLv2, ..Settings::default() };
            let mut p=EmulationProfile::from_settings(&global);
            assert!(p.change_visual_and_gameplay(&global,Platform::Snes,48,true));
            assert_eq!(p.screen_custom,Some(true));
            assert_eq!(p.screen_shader,None,"custom must never be written into screen_shader");
            assert!(!serde_json::to_string(&p).unwrap().contains("\"custom\"")
                || serde_json::to_string(&p).unwrap().contains("\"screen_custom\":true"));
            assert!(!serde_json::to_string(&p).unwrap().contains("\"screen_shader\":\"custom\""));
            let mut scoped=global.clone();
            p.apply_visual_and_gameplay(&mut scoped,Platform::Snes);
            assert_eq!(scoped.shader_for(Platform::Snes),Shader::Custom);
            assert_eq!(global.shader_snes,Shader::XbrLv2);
            // Stepping on from Custom leaves it: a builtin, screen_custom off.
            let mut view=global.clone();
            p.apply_visual_and_gameplay(&mut view,Platform::Snes);
            assert!(p.change_visual_and_gameplay(&view,Platform::Snes,48,true));
            assert_eq!(p.screen_custom,Some(false));
            assert_eq!(p.screen_shader,Some(Shader::Off));
            // A hand-edited screen_shader Custom is moved into screen_custom.
            let q=EmulationProfile { screen_shader: Some(Shader::Custom), ..Default::default() }.sanitize();
            assert_eq!((q.screen_shader,q.screen_custom),(None,Some(true)));
            // Some(false) on a system that has Custom gives back the default.
            let mut on=Settings::default(); on.set_shader_for(Platform::Nes,Shader::Custom);
            let off=EmulationProfile { screen_custom: Some(false), ..Default::default() };
            let mut s=on.clone();
            off.apply_visual_and_gameplay(&mut s,Platform::Nes);
            assert_eq!(s.shader_for(Platform::Nes),Shader::ZfastCrt);
        });
    }

    #[test]
    fn an_older_build_reads_a_custom_profile_as_its_builtin() {
        settings::tests::with_koko_available(true, || {
            // XbrLv2 is the step before Custom: one press, no screen_shader.
            let global=Settings { shader_snes: Shader::XbrLv2, ..Settings::default() };
            let mut p=EmulationProfile::from_settings(&global);
            assert!(p.change_visual_and_gameplay(&global,Platform::Snes,48,true));
            assert_eq!(p.screen_custom,Some(true));
            // An older build has no screen_custom field: drop it from the JSON.
            let mut json: serde_json::Value=serde_json::to_value(p).unwrap();
            json.as_object_mut().unwrap().remove("screen_custom");
            let old: EmulationProfile=serde_json::from_value(json).unwrap();
            assert_eq!(old.screen_shader,None);
            let mut scoped=global.clone();
            old.apply_visual_and_gameplay(&mut scoped,Platform::Snes);
            assert_eq!(scoped.shader_snes,Shader::XbrLv2,"the system's builtin");
        });
    }

    #[test]
    fn a_home_consoles_shader_is_saved_for_the_paused_game() {
        // Every home system's Shader row, Neo Geo's (103) included: the
        // paused game's choice must be kept as that game's own.
        let global=Settings::default();
        for platform in [Platform::Nes,Platform::Snes,Platform::Md,Platform::Psx,Platform::Tgcd,Platform::NeoGeo,Platform::Fds] {
            let key=Settings::home_shader_key(platform).unwrap();
            let mut p=EmulationProfile::from_settings(&global);
            assert!(p.change_visual_and_gameplay(&global,platform,key,true),"{platform:?}");
            assert!(p.screen_shader.is_some(),"{platform:?} shader not saved for the game");
            let mut scoped=global.clone();
            p.apply_visual_and_gameplay(&mut scoped,platform);
            assert_ne!(scoped.shader_for(platform),global.shader_for(platform),"{platform:?}");
        }
    }

    #[test]
    fn a_neo_geo_pocket_or_wonderswan_games_look_is_its_own() {
        // Shader, LCD Effect and Frame Blending changed in game are that
        // game's; the system's defaults stay.
        let global=Settings::default();
        for platform in [Platform::Ngp,Platform::Ws] {
            let keys=[Settings::home_shader_key(platform).unwrap(),
                Settings::look_key(platform).unwrap(), Settings::blending_key(platform)];
            let mut p=EmulationProfile::from_settings(&global);
            for key in keys {
                assert!(p.change_visual_and_gameplay(&global,platform,key,true),"{platform:?} {key}");
            }
            let mut scoped=global.clone();
            p.apply_visual_and_gameplay(&mut scoped,platform);
            assert_ne!(scoped.shader_for(platform),global.shader_for(platform),"{platform:?}");
            assert_ne!(scoped.lcd_effect_for(platform),global.lcd_effect_for(platform),"{platform:?}");
            assert_ne!(scoped.blending_for(platform),global.blending_for(platform),"{platform:?}");
            // The other system keeps its own.
            let other=if platform==Platform::Ngp {Platform::Ws} else {Platform::Ngp};
            assert_eq!(scoped.shader_for(other),global.shader_for(other));
        }
        // Language, palette and audio filter are the system's, never a game's.
        let mut p=EmulationProfile::from_settings(&global);
        assert!(!p.change_visual_and_gameplay(&global,Platform::Ws,settings::WS_PALETTE_KEY,true));
        assert!(!p.change_visual_and_gameplay(&global,Platform::Ngp,settings::NGP_LANGUAGE_KEY,true));
    }

    #[test]
    fn new_per_game_visual_overrides_are_absent_in_all_legacy_json() {
        let p:EmulationProfile=serde_json::from_str(
            r#"{"responsive_pacing":true,"run_ahead_frames":1}"#).unwrap();
        assert_eq!(p.screen_shader,None);
        assert_eq!(p.ff_speed_override,None);
        assert_eq!(p.turbo_override,None);
        let mut s=Settings::default();
        p.apply_visual_and_gameplay(&mut s,Platform::Gba);
        assert_eq!(s,Settings::default());
    }

    #[test]
    fn profiles_are_isolated_by_cartridge_uri_and_reset_cleanly() {
        let root = std::env::temp_dir().join(format!(
            "slot-konkr-emulation-{}", std::process::id()));
        let a = "content://game/A";
        let b = "content://game/B";
        let mut profile = EmulationProfile::default();
        profile.run_ahead_frames = 1;
        profile.show_fps = true;
        profile.show_fps_override = Some(true);
        profile.save(&root, a, Core::Mgba).unwrap();
        assert_eq!(EmulationProfile::load(&root, a, Core::Mgba), Some(profile));
        assert_eq!(EmulationProfile::load(&root, b, Core::Mgba), None);
        EmulationProfile::clear(&root, a, Core::Mgba).unwrap();
        assert_eq!(EmulationProfile::load(&root, a, Core::Mgba), None);
        let _ = fs::remove_dir_all(root);
    }
    #[test]
    fn legacy_json_survives_core_isolation_and_explicit_resets() {
        let root = std::env::temp_dir().join(format!(
            "slot-konkr-emulation-legacy-{}", std::process::id()));
        let uri = "content://roms/advance-wars-2";
        let legacy = EmulationProfile::legacy_path(&root, uri);
        fs::create_dir_all(legacy.parent().unwrap()).unwrap();
        let bytes = br#"{"responsive_pacing":true,"display_sync_pacing":true,"run_ahead_frames":1}"#;
        fs::write(&legacy, bytes).unwrap();
        let inherited = EmulationProfile::load(&root, uri, Core::Mgba).unwrap();
        assert_eq!(EmulationProfile::load(&root, uri, Core::Gpsp), Some(inherited));
        assert_eq!(inherited.show_fps_override, None);

        let mut mgba = inherited;
        mgba.run_ahead_frames = 2;
        mgba.show_fps_override = Some(false);
        mgba.save(&root, uri, Core::Mgba).unwrap();
        assert_eq!(EmulationProfile::load(&root, uri, Core::Mgba), Some(mgba));
        assert_eq!(EmulationProfile::load(&root, uri, Core::Gpsp), Some(inherited));

        EmulationProfile::clear(&root, uri, Core::Mgba).unwrap();
        assert_eq!(EmulationProfile::load(&root, uri, Core::Mgba), None);
        assert_eq!(EmulationProfile::load(&root, uri, Core::Gpsp), Some(inherited));
        EmulationProfile::clear(&root, uri, Core::Gpsp).unwrap();
        assert_eq!(EmulationProfile::load(&root, uri, Core::Gpsp), None);
        assert_eq!(fs::read(&legacy).unwrap().as_slice(), bytes);
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn profiles_for_each_core_and_each_rom_do_not_collide() {
        let root = std::env::temp_dir().join(format!(
            "slot-konkr-emulation-scope-{}", std::process::id()));
        let uri = "content://roms/virtua-tennis";
        let other = "content://roms/advance-wars-2";
        let mut one = EmulationProfile::default();
        one.run_ahead_frames = 1;
        let mut two = one;
        two.run_ahead_frames = 2;
        one.save(&root, uri, Core::Mgba).unwrap();
        two.save(&root, uri, Core::Gpsp).unwrap();
        assert_eq!(EmulationProfile::load(&root, uri, Core::Mgba), Some(one));
        assert_eq!(EmulationProfile::load(&root, uri, Core::Gpsp), Some(two));
        assert_eq!(EmulationProfile::load(&root, other, Core::Mgba), None);
        EmulationProfile::clear(&root, uri, Core::Gpsp).unwrap();
        assert_eq!(EmulationProfile::load(&root, uri, Core::Mgba), Some(one));
        assert_eq!(EmulationProfile::load(&root, uri, Core::Gpsp), None);
        let _ = fs::remove_dir_all(root);
    }

}
