use serde::{Deserialize, Serialize};
use std::{fs, io, path::Path};
use slot_gfx::ScreenEffect;
use slot_store::GbPalette;

/// Matches Slot v1.7.0's canonical WallpaperPick semantics, while storing
/// the user's choice in the existing Android JSON settings file.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WallpaperPick {
    None,
    /// No wallpaper on true black: an OLED panel's pixels stay off.
    Black,
    Random,
    /// Upstream Slot v1.13: Wallpapers/GBA.png, GB.png, GBC.png,
    /// Recents.png or Favorites.png follow the shelf on screen.
    Shelf,
    #[default]
    Default,
    Blur,
    File(String),
}
impl WallpaperPick {
    pub fn choices(root: &Path) -> Vec<Self> {
        let mut choices=vec![Self::None, Self::Black, Self::Random, Self::Shelf, Self::Default, Self::Blur];
        choices.extend(crate::wallpaper::list(root).into_iter().map(Self::File));
        choices
    }
    pub fn step(&self, root: &Path, right: bool) -> Self {
        let choices=Self::choices(root);
        // A missing file counts as Default (a deleted image falls back there).
        let at=choices.iter().position(|v| v==self)
            .or_else(|| choices.iter().position(|v| *v==Self::Default)).unwrap_or(0);
        let n=choices.len();
        choices[if right {(at+1)%n}else{(at+n-1)%n}].clone()
    }
    pub fn label(&self) -> String {
        match self {
            Self::None=>"None".into(),
            Self::Black=>"OLED Black".into(),
            Self::Random=>"Random".into(),
            Self::Shelf=>"Shelf".into(),
            Self::Default=>"Default".into(),
            Self::Blur=>"Default Blur".into(),
            // The imported image reads "User", like the other values.
            Self::File(name)=>match name.rsplit_once('.').map(|(a,_)|a).unwrap_or(name) {
                stem if stem.eq_ignore_ascii_case("user") => "User".into(),
                stem => stem.into(),
            }
        }
    }
}

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WallpaperTint { #[default] Off, Low, Medium, High }
impl WallpaperTint {
    pub const ALL: [Self; 4]=[Self::Off, Self::Low, Self::Medium, Self::High];
    pub fn step(self, right: bool) -> Self {
        let at=Self::ALL.iter().position(|v|*v==self).unwrap_or(0);
        let n=Self::ALL.len();
        Self::ALL[if right {(at+1)%n}else{(at+n-1)%n}]
    }
    pub fn alpha(self)->f32 {
        // Exact Slot v1.7.0 app.rs tint_alpha().
        match self { Self::Off=>0.0, Self::Low=>0.25, Self::Medium=>0.45, Self::High=>0.65 }
    }
}

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Appearance { #[default] Dark, Light, Original }
impl Appearance {
    /// Dark, Light, then Original: the dark interface with every console
    /// bar in its console's own colours (Siham 2026-11-03).
    pub fn toggle(self)->Self {
        match self { Self::Dark=>Self::Light, Self::Light=>Self::Original, Self::Original=>Self::Dark }
    }
    /// Which set of console bars `slot_ui::bitmaps::home_slot` draws.
    pub fn bar_theme(self)->usize {
        match self { Self::Original=>0, Self::Dark=>1, Self::Light=>2 }
    }
}

/// Settings > Systems > Neo Geo > System (key 106): which Neo Geo Geolith
/// runs. Auto takes the Universe BIOS when neogeo.zip has one, else the MVS,
/// else the AES (aes.zip alone).
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum NeoGeoSystem { #[default] Auto, Aes, Mvs, Universe }
impl NeoGeoSystem {
    pub const ALL: [Self; 4]=[Self::Auto, Self::Aes, Self::Mvs, Self::Universe];
    pub fn step(self, right: bool) -> Self {
        let at=Self::ALL.iter().position(|v|*v==self).unwrap_or(0);
        let n=Self::ALL.len();
        Self::ALL[if right {(at+1)%n}else{(at+n-1)%n}]
    }
}

/// Settings > Systems > Neo Geo > Region (key 107). Auto leaves Geolith's own.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum NeoGeoRegion { #[default] Auto, Japan, Usa, Europe }
impl NeoGeoRegion {
    pub const ALL: [Self; 4]=[Self::Auto, Self::Japan, Self::Usa, Self::Europe];
    pub fn step(self, right: bool) -> Self {
        let at=Self::ALL.iter().position(|v|*v==self).unwrap_or(0);
        let n=Self::ALL.len();
        Self::ALL[if right {(at+1)%n}else{(at+n-1)%n}]
    }
}

/// Settings > Interface > Band Colour: the console bar along the bottom
/// (the slot the cartridge goes into, with the clock and battery) in a
/// colour of the person's choice. Default leaves the official bitmaps alone.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BandColour { #[default] Default, Blue, Teal, Green, Gold, Orange, Red, Pink, Purple, Black,
    /// The person's own hex colour (`Settings::band_hex`).
    Custom }
impl BandColour {
    pub const ALL: [Self; 11]=[Self::Default, Self::Blue, Self::Teal, Self::Green, Self::Gold,
        Self::Orange, Self::Red, Self::Pink, Self::Purple, Self::Black, Self::Custom];
    pub fn step(self, right: bool) -> Self {
        let at=Self::ALL.iter().position(|v|*v==self).unwrap_or(0);
        let n=Self::ALL.len();
        Self::ALL[if right {(at+1)%n}else{(at+n-1)%n}]
    }
    /// The colour the bar's grey takes; None keeps the bitmaps as drawn.
    /// Custom has no colour of its own: use `Settings::band_rgb`.
    pub fn rgb(self)->Option<[u8;3]> {
        match self {
            Self::Default|Self::Custom=>None, Self::Blue=>Some([0x2a,0x5d,0xd8]), Self::Teal=>Some([0x12,0x9a,0x96]),
            Self::Green=>Some([0x2f,0x9e,0x44]), Self::Gold=>Some([0xc9,0x9a,0x1c]),
            Self::Orange=>Some([0xe0,0x6a,0x17]), Self::Red=>Some([0xc8,0x2b,0x2b]),
            Self::Pink=>Some([0xe0,0x5a,0xa0]), Self::Purple=>Some([0x7a,0x3f,0xc9]),
            Self::Black=>Some([0x22,0x22,0x22]),
        }
    }
}

/// Reads a hex colour typed by the person: `#RRGGBB`, `RRGGBB`, or the
/// 3-digit shorthand `#RGB` / `RGB` (each digit doubled), any case, with
/// spaces around it ignored. Err is a short message for the entry page.
pub fn parse_hex_colour(text: &str)->Result<[u8;3],&'static str> {
    let t=text.trim();
    let t=t.strip_prefix('#').unwrap_or(t);
    if t.is_empty() { return Err("Type a colour like #1A2B3C."); }
    if !t.chars().all(|c|c.is_ascii_hexdigit()) { return Err("Only 0-9 and A-F are allowed."); }
    let d:Vec<u8>=t.chars().map(|c|c.to_digit(16).unwrap_or(0) as u8).collect();
    match d.len() {
        3=>Ok([d[0]*17,d[1]*17,d[2]*17]),
        6=>Ok([d[0]*16+d[1],d[2]*16+d[3],d[4]*16+d[5]]),
        _=>Err("Use 3 or 6 digits, like #1A2B3C."),
    }
}

/// `#RRGGBB`, upper case.
pub fn format_hex_colour(rgb:[u8;3])->String {
    format!("#{:02X}{:02X}{:02X}",rgb[0],rgb[1],rgb[2])
}

/// Original PR #2 by Its-TroyM: persisted optional 12/24-hour shelf clock.
/// Frame Blending: each picture mixed with the one before, as the slow
/// LCDs of the Game Boys showed sprites a game flickers every other frame.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum Blending {
    #[default]
    Off,
    Mix,
    /// Mix plus the fading trail of an LCD.
    Ghosting,
}

/// LCD Effect of the Game Boy family: Matt Akins' Pixel Transparency or
/// Sunlight Shimmer over the shader (Siham 2026-11-09).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum LcdEffect {
    #[default]
    Off,
    Transparency,
    Sunlight,
}

impl LcdEffect {
    pub fn step(self, right: bool) -> LcdEffect {
        const ALL: [LcdEffect; 3] = [LcdEffect::Off, LcdEffect::Transparency, LcdEffect::Sunlight];
        let at = ALL.iter().position(|b| *b == self).unwrap_or(0);
        ALL[if right { (at + 1) % 3 } else { (at + 2) % 3 }]
    }
    pub fn gpu(self) -> slot_gfx::LcdEffect {
        match self {
            LcdEffect::Off => slot_gfx::LcdEffect::Off,
            LcdEffect::Transparency => slot_gfx::LcdEffect::PixelTransparency,
            LcdEffect::Sunlight => slot_gfx::LcdEffect::SunlightShimmer,
        }
    }
}

impl Blending {
    pub fn step(self, right: bool) -> Blending {
        const ALL: [Blending; 3] = [Blending::Off, Blending::Mix, Blending::Ghosting];
        let at = ALL.iter().position(|b| *b == self).unwrap_or(0);
        ALL[if right { (at + 1) % 3 } else { (at + 2) % 3 }]
    }
}

/// Settings > Emulation > PS1 Memory Card 1: PCSX ReARMed's own card types
/// (Andrew, 2026-11-26). Per Game is the game's save file (.srm, kept with
/// the ROMs); Shared and Per Disc are .mcd files in slot.'s own storage.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PsxCard {
    #[default]
    PerGame,
    Shared,
    PerDisc,
    Off,
}
impl PsxCard {
    /// Card 1 offers all four; card 2 has no Per Game (the core keeps only
    /// card 1 in the game's save file).
    pub fn step(self, right: bool, card2: bool) -> Self {
        let all: &[PsxCard] = if card2 { &[PsxCard::Off, PsxCard::Shared, PsxCard::PerDisc] }
            else { &[PsxCard::PerGame, PsxCard::Shared, PsxCard::PerDisc, PsxCard::Off] };
        let at = all.iter().position(|c| *c == self).unwrap_or(0);
        all[if right { (at + 1) % all.len() } else { (at + all.len() - 1) % all.len() }]
    }
    /// The value of pcsx_rearmed_memcard1 / 2.
    pub fn option(self) -> &'static str {
        match self {
            PsxCard::PerGame => "libretro",
            PsxCard::Shared => "shared",
            PsxCard::PerDisc => "serial",
            PsxCard::Off => "none",
        }
    }
}

fn psx_card2_default() -> PsxCard { PsxCard::Off }

impl Settings {
    /// The colour the console bars take; None keeps the bitmaps as drawn
    /// (Default, or Custom before a colour was entered).
    pub fn band_rgb(&self)->Option<[u8;3]> {
        match self.band_colour { BandColour::Custom=>self.band_hex, c=>c.rgb() }
    }
    /// The shader's curvature for a Curvature level (crt-pi's own barrel
    /// is Medium).
    pub fn curve(&self) -> f32 {
        Self::CURVE_AMOUNTS.get(usize::from(self.curvature)).copied().unwrap_or(0.0)
    }
    /// The koko parameters a Custom Curvature level sets (none: the preset's
    /// own). Warp X/Y scale koko's defaults, 0.28 and 0.32.
    pub fn koko_curve_params(&self) -> Vec<(String, f32)> {
        const AMOUNTS: [f32; 5] = [0.2, 0.35, 0.5, 1.0, 1.6];
        match self.koko_curve {
            0 => Vec::new(),
            1 => vec![("DO_CURVATURE".to_string(), 0.0)],
            n => {
                let a = AMOUNTS[usize::from(n - 2).min(AMOUNTS.len() - 1)];
                vec![("DO_CURVATURE".to_string(), 1.0),
                     ("GEOM_WARP_X".to_string(), 0.28 * a),
                     ("GEOM_WARP_Y".to_string(), 0.32 * a)]
            }
        }
    }
    /// The Shader Settings page's values for a system, in the page's order.
    pub fn koko_page_params(&self, platform: slot_store::Platform) -> Vec<(String, f32)> {
        let Some(values) = koko_key(platform).and_then(|key| self.koko_params.get(key)) else {
            return Vec::new();
        };
        KOKO_PAGE_IDS.iter()
            .filter_map(|&id| values.get(id).map(|&v| (id.to_string(), v)))
            .collect()
    }
    /// Sets one of the system's page values, or (None) goes back to the preset's.
    pub fn set_koko_param(&mut self, platform: slot_store::Platform, id: &str, value: Option<f32>) {
        let Some(key) = koko_key(platform) else { return };
        match value {
            Some(v) => { self.koko_params.entry(key.to_string()).or_default().insert(id.to_string(), v); }
            None => if let Some(values) = self.koko_params.get_mut(key) {
                values.remove(id);
                if values.is_empty() { self.koko_params.remove(key); }
            },
        }
    }
    /// Curvature levels by saved value: 0 Off, 1 Light, 2 Medium, 3 Strong
    /// (the 3.0.16 values, unchanged), 4 Very Light, 5 Faint.
    pub const CURVE_AMOUNTS: [f32; 6] = [0.0, 0.5, 1.0, 1.6, 0.35, 0.2];
    /// The cycle order of the saved values: Off, Faint, Very Light, Light,
    /// Medium, Strong.
    pub const CURVE_CYCLE: [u8; 6] = [0, 5, 4, 1, 2, 3];
    /// The saved Curvature value one step on (right) or back, wrapping; a
    /// value outside 0..=5 counts as Off.
    pub fn curve_step(level: u8, right: bool) -> u8 {
        let at = Self::CURVE_CYCLE.iter().position(|&l| l == level).unwrap_or(0);
        let n = Self::CURVE_CYCLE.len();
        Self::CURVE_CYCLE[if right { (at + 1) % n } else { (at + n - 1) % n }]
    }
}
fn yes() -> bool { true }

/// Interface > Orientation: how slot.'s window turns. Landscape is what
/// slot. always did; Portrait suits handhelds like the RG Rotate, which
/// otherwise start landscape and then turn (Andrew, 2026-11-26). The
/// Android side reads it from this file at launch (MainActivity).
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Orientation {
    #[default]
    Landscape,
    Portrait,
    /// Android decides (auto-rotate, or the device's own way up).
    Device,
}
impl Orientation {
    pub fn step(self, right: bool) -> Self {
        const ALL: [Orientation; 3] = [Orientation::Landscape, Orientation::Portrait, Orientation::Device];
        let at = ALL.iter().position(|o| *o == self).unwrap_or(0);
        ALL[if right { (at + 1) % 3 } else { (at + 2) % 3 }]
    }
}

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum TimeFormat {
    #[default]
    #[serde(rename = "24h")]
    TwentyFourHour,
    #[serde(rename = "12h")]
    TwelveHour,
}
impl TimeFormat {
    pub fn toggle(self) -> Self {
        match self {
            Self::TwentyFourHour => Self::TwelveHour,
            Self::TwelveHour => Self::TwentyFourHour,
        }
    }

    /// Android supplies local time as ASCII HH:mm, independent of the choice.
    pub fn format_clock(self, clock: &str) -> String {
        if self == Self::TwentyFourHour { return clock.to_owned(); }
        let time = clock.split_once(':').and_then(|(hour, minute)| {
            Some((hour.parse::<u8>().ok()?, minute.parse::<u8>().ok()?))
        });
        match time {
            Some((hour, minute)) if hour < 24 && minute < 60 => {
                let period = if hour < 12 { "AM" } else { "PM" };
                let display_hour = if hour % 12 == 0 { 12 } else { hour % 12 };
                format!("{display_hour}:{minute:02} {period}")
            }
            _ => clock.to_owned(),
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all="snake_case")]
pub enum Bezel {
    None,
    #[default]
    Default,
    // Watomsk's overlays (github.com/Watomsk/Overlays, used with his
    // permission), recomposed for each screen shape. His dark grey versions
    // were dropped (Siham, 2026-11-04): a saved grey reads as the black one.
    #[serde(alias="gb_grey")] Gb,
    #[serde(alias="pocket_grey")] Pocket,
    #[serde(alias="color_grey")] Color,
    #[serde(alias="gba_classic_grey")] GbaClassic,
    #[serde(alias="gba_grey")] Gba,
    #[serde(alias="gba_sp_grey")] GbaSp,
    #[serde(alias="gba_alt_grey")] GbaAlt,
    #[serde(alias="nes_grey")] Nes,
    #[serde(alias="nes_gray_logo_grey")] NesGrayLogo,
    #[serde(alias="snes_grey")] Snes,
    #[serde(alias="snes_alt_grey")] SnesAlt,
    #[serde(alias="snes_gray_logo_grey")] SnesGrayLogo,
    #[serde(alias="snes_gray_logo_alt_grey")] SnesGrayLogoAlt,
    #[serde(alias="genesis_classic_grey")] GenesisClassic,
    #[serde(alias="genesis_grey")] Genesis,
    #[serde(alias="mega_drive_grey")] MegaDrive,
    // His PlayStation and TurboGrafx-16 / PC Engine overlays.
    Psx, Turbografx, PcEngine,
    // His Neo Geo overlay.
    NeoGeo,
    // slot.'s own overlays for the Neo Geo Pocket and WonderSwan (upstream
    // 3.0, in Watomsk's style; Siham 2026-11-21): AUTO shows the Color
    // logo for a Color game, the plain one otherwise. Saved under
    // upstream's names.
    NgpAuto, Ngp, NgpColor,
    WsAuto, Ws, WsColor,
}
impl Bezel {
    /// GB and GBC also keep the slot. bezel; every system's own Watomsk
    /// designs follow, the classic one first (Siham, 2026-11-03).
    pub const GB: [Bezel; 4] = [Bezel::None, Bezel::Default, Bezel::Gb, Bezel::Pocket];
    pub const GBC: [Bezel; 3] = [Bezel::None, Bezel::Default, Bezel::Color];
    pub const GBA: [Bezel; 5] = [Bezel::None, Bezel::GbaClassic, Bezel::Gba, Bezel::GbaSp,
        Bezel::GbaAlt];
    pub const NES: [Bezel; 3] = [Bezel::None, Bezel::Nes, Bezel::NesGrayLogo];
    pub const SNES: [Bezel; 5] = [Bezel::None, Bezel::Snes, Bezel::SnesAlt,
        Bezel::SnesGrayLogo, Bezel::SnesGrayLogoAlt];
    pub const MD: [Bezel; 4] = [Bezel::None, Bezel::GenesisClassic, Bezel::Genesis,
        Bezel::MegaDrive];
    pub const PSX: [Bezel; 2] = [Bezel::None, Bezel::Psx];
    /// TurboGrafx-CD: the TurboGrafx-16 frame first, then the PC Engine.
    pub const TGCD: [Bezel; 3] = [Bezel::None, Bezel::Turbografx, Bezel::PcEngine];
    pub const NEOGEO: [Bezel; 2] = [Bezel::None, Bezel::NeoGeo];
    pub const NGP: [Bezel; 4] = [Bezel::None, Bezel::NgpAuto, Bezel::Ngp, Bezel::NgpColor];
    pub const WS: [Bezel; 4] = [Bezel::None, Bezel::WsAuto, Bezel::Ws, Bezel::WsColor];
    /// PSP games play in PPSSPP: no bezel of slot.'s.
    pub const PSP: [Bezel; 1] = [Bezel::None];
    pub fn list(platform: slot_store::Platform) -> &'static [Bezel] {
        use slot_store::Platform;
        match platform {
            Platform::Gb => &Self::GB,
            Platform::Gbc => &Self::GBC,
            Platform::Gba => &Self::GBA,
            // The Disk System is a NES: the same Bezel choices.
            Platform::Nes | Platform::Fds => &Self::NES,
            Platform::Snes => &Self::SNES,
            Platform::Md => &Self::MD,
            Platform::Psx => &Self::PSX,
            Platform::Tgcd => &Self::TGCD,
            Platform::NeoGeo => &Self::NEOGEO,
            Platform::Ngp => &Self::NGP,
            Platform::Ws => &Self::WS,
            Platform::Psp | Platform::N64 | Platform::Ps2 | Platform::Saturn
            | Platform::Dreamcast => &Self::PSP,
        }
    }
    pub fn step_in(self,list:&[Bezel],right:bool)->Self {
        let n=list.len();
        let at=list.iter().position(|b| *b==self).unwrap_or(0);
        list[if right {(at+1)%n} else {(at+n-1)%n}]
    }
    /// Which Watomsk design.
    pub fn watomsk(self) -> Option<slot_ui::watomsk::Design> {
        use slot_ui::watomsk::Design as D;
        Some(match self {
            Bezel::None | Bezel::Default => return None,
            // slot.'s own: Bezel::own.
            Bezel::NgpAuto | Bezel::Ngp | Bezel::NgpColor
            | Bezel::WsAuto | Bezel::Ws | Bezel::WsColor => return None,
            Bezel::Gb => D::Gb, Bezel::Pocket => D::Pocket, Bezel::Color => D::Color,
            Bezel::GbaClassic => D::GbaClassic, Bezel::Gba => D::Gba,
            Bezel::GbaSp => D::GbaSp, Bezel::GbaAlt => D::GbaAlt,
            Bezel::Nes => D::Nes, Bezel::NesGrayLogo => D::NesGrayLogo,
            Bezel::Snes => D::Snes, Bezel::SnesAlt => D::SnesAlt,
            Bezel::SnesGrayLogo => D::SnesGrayLogo, Bezel::SnesGrayLogoAlt => D::SnesGrayLogoAlt,
            Bezel::GenesisClassic => D::GenesisClassic, Bezel::Genesis => D::Genesis,
            Bezel::MegaDrive => D::MegaDrive,
            Bezel::Psx => D::Psx, Bezel::Turbografx => D::Turbografx,
            Bezel::PcEngine => D::PcEngine, Bezel::NeoGeo => D::NeoGeo,
        })
    }
    /// Which of slot.'s own overlays (slot_ui::own_overlay); `colour`: the
    /// game is a Neo Geo Pocket Color or WonderSwan Color one (for AUTO).
    pub fn own(self, colour: bool) -> Option<slot_ui::own_overlay::Design> {
        use slot_ui::own_overlay::Design as D;
        Some(match self {
            Bezel::NgpAuto if colour => D::NeoGeoPocketColor,
            Bezel::NgpAuto | Bezel::Ngp => D::NeoGeoPocket,
            Bezel::NgpColor => D::NeoGeoPocketColor,
            Bezel::WsAuto if colour => D::WonderSwanColor,
            Bezel::WsAuto | Bezel::Ws => D::WonderSwan,
            Bezel::WsColor => D::WonderSwanColor,
            _ => return None,
        })
    }
    /// AUTO made definite for the game played: the Color design for a
    /// Color game, the plain one otherwise. Other choices are kept.
    pub fn resolve(self, colour: bool) -> Self {
        match self {
            Bezel::NgpAuto => if colour { Bezel::NgpColor } else { Bezel::Ngp },
            Bezel::WsAuto => if colour { Bezel::WsColor } else { Bezel::Ws },
            bezel => bezel,
        }
    }
}

fn bezel_nes_default() -> Bezel { Bezel::Nes }
fn bezel_snes_default() -> Bezel { Bezel::Snes }
fn bezel_md_default() -> Bezel { Bezel::GenesisClassic }
// The Neo Geo Pocket and WonderSwan start with their overlay, where it has
// room (upstream 3.0); their settings are new, so no earlier choice is lost.
fn bezel_ngp_default() -> Bezel { Bezel::NgpAuto }
fn bezel_ws_default() -> Bezel { Bezel::WsAuto }
fn shader_lcd3x() -> Shader { Shader::Lcd3x }
fn blending_ws_default() -> Blending { Blending::Mix }

/// Settings keys of the Neo Geo Pocket's and WonderSwan's rows (the fork
/// used up to 110 by 3.0.14; upstream 3.0 numbers these differently).
/// Neo Geo Pocket: Default Core (Beetle NeoPop / RACE), Shader, Frame
/// Blending, LCD Effect, Language. WonderSwan (one core): Shader, Frame
/// Blending, LCD Effect, Palette, Language, Audio Filter.
pub const CORE_NGP_KEY: usize = 111;
pub const SHADER_NGP_KEY: usize = 112;
pub const SHADER_WS_KEY: usize = 113;
pub const BLENDING_NGP_KEY: usize = 114;
pub const BLENDING_WS_KEY: usize = 115;
pub const LCD_EFFECT_NGP_KEY: usize = 116;
pub const LCD_EFFECT_WS_KEY: usize = 117;
pub const NGP_LANGUAGE_KEY: usize = 118;
pub const WS_PALETTE_KEY: usize = 119;
pub const WS_LANGUAGE_KEY: usize = 120;
pub const WS_AUDIO_FILTER_KEY: usize = 121;
/// Bezel rows of the Neo Geo Pocket and WonderSwan (slot.'s own overlays).
pub const BEZEL_NGP_KEY: usize = 122;
pub const BEZEL_WS_KEY: usize = 123;
/// The Custom shader's Curvature row (Screen page of a paused game).
pub const KOKO_CURVE_KEY: usize = 160;

/// Beetle Cygne's palettes for black-and-white WonderSwan games: its own
/// grey first, then the three consoles' screens (the core's own values;
/// "wondeswan_color" is spelled as the core spells it).
pub const WS_PALETTES: [&str; 4] = ["default", "wonderswan", "wondeswan_color", "swancrystal"];

/// The Neo Geo Pocket's and WonderSwan's core options a game starts with,
/// kept by the runtime whenever Settings change (the game thread reads
/// them at launch, as upstream 3.0's CORE_EXTRAS).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct CoreExtras {
    pub ngp_language: u8,
    pub ws_palette: u8,
    pub ws_language: u8,
    pub ws_audio_filter: bool,
}
pub static CORE_EXTRAS: std::sync::Mutex<CoreExtras> = std::sync::Mutex::new(CoreExtras {
    ngp_language: 0, ws_palette: 0, ws_language: 0, ws_audio_filter: false });

impl CoreExtras {
    pub fn of(s: &Settings) -> Self {
        Self { ngp_language: s.ngp_language, ws_palette: s.ws_palette,
            ws_language: s.ws_language, ws_audio_filter: s.ws_audio_filter }
    }
    pub fn store(s: &Settings) {
        *CORE_EXTRAS.lock().unwrap_or_else(|e| e.into_inner()) = Self::of(s);
    }
    pub fn current() -> Self { *CORE_EXTRAS.lock().unwrap_or_else(|e| e.into_inner()) }
    /// The core options these choices set for a system's core.
    pub fn options(&self, platform: slot_store::Platform, core: slot_store::Core)
        -> Vec<(&'static str, &'static str)>
    {
        use slot_store::{Core, Platform};
        let language = |japanese: u8| if japanese == 1 { "japanese" } else { "english" };
        match (platform, core) {
            (Platform::Ngp, Core::Neopop) => vec![("ngp_language", language(self.ngp_language))],
            (Platform::Ngp, Core::Race) => vec![("race_language", language(self.ngp_language))],
            (Platform::Ws, Core::BeetleCygne) => vec![
                ("wswan_mono_palette", WS_PALETTES[usize::from(self.ws_palette).min(WS_PALETTES.len() - 1)]),
                ("wswan_language", language(self.ws_language)),
                ("wswan_sound_low_pass", if self.ws_audio_filter { "enabled" } else { "disabled" }),
            ],
            _ => Vec::new(),
        }
    }
}

pub const REWIND_SPEEDS: [u8; 4] = [1, 2, 3, 5];

/// BFI's lit-refresh brightness steps and dark-refresh levels, in percent.
pub const BFI_BOOSTS: [u8; 11] = [100, 110, 120, 130, 140, 150, 160, 170, 180, 190, 200];
pub const BFI_DARKS: [u8; 6] = [0, 10, 20, 30, 40, 50];

/// The next (or previous) value of `list` after `at`, wrapping; the first
/// for a value that isn't in it.
fn step_in(list: &[u8], at: u8, right: bool) -> u8 {
    let n = list.len();
    match list.iter().position(|v| *v == at) {
        Some(i) => list[if right { (i + 1) % n } else { (i + n - 1) % n }],
        None => list[0],
    }
}

/// Port: 1x means ten stored snapshots/sec, 2x (upstream feel) means twenty,
/// and 5x means fifty. Upstream captures 30/s, not 10/s.
/// Hold L2 continuously; the memory meter indicates occupied history, not progress.
pub fn rewind_step_seconds(speed: u8) -> f32 {
    0.1 / f32::from(if REWIND_SPEEDS.contains(&speed) { speed } else { 2 })
}

fn cycle_rewind_setting(enabled: &mut bool, speed: &mut u8, right: bool) {
    // Five values on the existing six-row Gameplay screen: OFF, 1x, 2x, 3x, 5x.
    // No new row means original Slot's menu geometry and keycaps are preserved.
    let at = if !*enabled { 0 } else {
        REWIND_SPEEDS.iter().position(|v| *v == *speed).map_or(4, |i| i + 1)
    };
    let next = if right { (at + 1) % 5 } else { (at + 4) % 5 };
    *enabled = next != 0;
    if *enabled { *speed = REWIND_SPEEDS[next-1]; }
}

/// Index of "GBC Green" in slot_store's palette list (the default before
/// TWB64 Game.com).
const GB_PALETTE_GBC_GREEN: u8 = 13;
/// Index of "TWB64 028 Game.com Ver.", the Game Boy default since 1.3.5.
const GB_PALETTE_TWB64_GAME_COM: u8 = 48;

/// Original Slot 1.8.1 (#123): 0 means Fast Forward Off.
pub const SPEEDS: [u8; 5] = [0, 2, 3, 4, 6];
const NAME: &str = "slot-konkr-settings.json";
/// Written by the personal build's PersonalDefaults.kt next to the settings:
/// "show the personal wallpaper once" on an install that already had settings.
pub const PERSONAL_WALLPAPER_PENDING: &str = "personal-wallpaper.pending";

/// A settings or controls file that couldn't be read whole, for the first
/// message after start (review 2026-11-29: it used to fall back to the
/// defaults silently, and the next save wrote over the player's file).
static LOAD_WARNING: std::sync::Mutex<Option<String>> = std::sync::Mutex::new(None);

pub fn take_load_warning() -> Option<String> {
    LOAD_WARNING.lock().unwrap_or_else(|e| e.into_inner()).take()
}

/// Keep a copy of a file slot. couldn't read (`<name>.bad`, the newest
/// one) and say so once.
pub(crate) fn keep_unreadable(path: &Path, what: &str, detail: &str) {
    let bad = path.with_extension("json.bad");
    let kept = fs::copy(path, &bad).is_ok();
    eprintln!("slot: {what} at {} couldn't be read ({detail}); {}",
        path.display(), if kept { format!("kept a copy as {}", bad.display()) } else { "no copy kept".into() });
    let mut warning = LOAD_WARNING.lock().unwrap_or_else(|e| e.into_inner());
    if warning.is_none() {
        *warning = Some(format!("{what} couldn't be read in full: kept a copy, {detail}"));
    }
}

/// A JSON object read field by field onto `base`: a field that doesn't
/// fit (an unknown shader or bezel from a newer version, a hand edit)
/// keeps base's value; every other field keeps the file's. None when the
/// file isn't a JSON object at all. Also answers the fields left out.
pub(crate) fn lenient_from_slice<T>(bytes: &[u8], base: &T) -> Option<(T, Vec<String>)>
where T: serde::de::DeserializeOwned + Serialize {
    let serde_json::Value::Object(file) = serde_json::from_slice::<serde_json::Value>(bytes).ok()? else {
        return None;
    };
    let mut merged = serde_json::to_value(base).ok()?;
    let mut dropped = Vec::new();
    for (key, value) in file {
        let mut candidate = merged.clone();
        if let serde_json::Value::Object(map) = &mut candidate { map.insert(key.clone(), value); }
        if serde_json::from_value::<T>(candidate.clone()).is_ok() { merged = candidate; } else { dropped.push(key); }
    }
    Some((serde_json::from_value(merged).ok()?, dropped))
}

/// True when a koko bundle with presets is installed (set by the runtime's
/// nativeSetShaderRoot). Public builds never set it: Custom never appears.
pub static KOKO_AVAILABLE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// The parameters of the Custom shader's Shader Settings page, in row order,
/// as koko-aio names them. Curvature has its own row.
pub const KOKO_PAGE_IDS: [&str; 11] = ["DO_VIGNETTE", "V_SIZE", "DO_SPOT", "S_POWER",
    "DO_PIXELGRID_W", "HALO_POWER", "BLOOM_POWER", "GAMMA_OUT", "TEMPERATURE", "SATURATION",
    "NTSC_MIX"];

/// One step of a page value from `current` (None: the preset's own, `preset`),
/// on a grid of `step` around `preset`, inside `min..=max`. None when the step
/// lands on the preset's value again.
pub fn koko_step(current: Option<f32>, preset: f32, min: f32, max: f32, step: f32,
    right: bool) -> Option<f32> {
    let from = current.unwrap_or(preset);
    if !(step > 0.0 && min <= max) { return current; }
    // Off the grid (at an end of the range): on to the nearest line.
    let at = (from - preset) / step;
    let line = if right { (at + 0.02).floor() + 1.0 } else { (at - 0.02).ceil() - 1.0 };
    let value = (preset + line * step).clamp(min, max);
    if (value - preset).abs() < step * 0.02 { return None; }
    Some((f64::from(value) * 10_000.0).round() as f32 / 10_000.0)
}

/// The key of a system in `Settings::koko_presets` (NES and FDS share one).
pub fn koko_key(platform: slot_store::Platform) -> Option<&'static str> {
    use slot_store::Platform as P;
    match platform {
        P::Nes | P::Fds => Some("nes"),
        P::Snes => Some("snes"),
        P::Md => Some("md"),
        P::Psx => Some("psx"),
        P::Tgcd => Some("tgcd"),
        P::NeoGeo => Some("neogeo"),
        _ => None,
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Shader {
    Off, Lcd3x, Grid, Dot, Simpletex,
    LcdGridV2, LcdGridV2Gba, ZfastLcd, Lcd1x, SimpletexGba,
    Agb001, Ags001, SharpBilinear,
    // NES, Super Nintendo and Mega Drive (Siham 2026-11-04).
    ZfastCrt, CrtGdvTrinitron, CrtGeomDeluxe, CrtPi,
    // Light ones for the weaker GPUs (Siham 2026-11-05).
    Fakelottes, CrtAperture,
    // Game Boy Dot Matrix, the player's palette (Siham 2026-11-09).
    DotMatrix,
    // Five more for NES, Super Nintendo and Mega Drive (Siham 2026-11-09).
    CrtEasymode,
    CrtHyllian,
    Sabr,
    SuperEagle,
    XbrLv2,
    // Game Boy Color only: Dot Matrix in the game's colours (Siham
    // 2026-11-10).
    DotMatrixColor,
    // Scanlines that stay even at any size (Andrew 2026-11-28): zadpos's
    // sharp-shimmerless with scanlines, fishku's crt-1tap and crt-2tap.
    ShimmerlessCrt,
    Crt1tap,
    Crt2tap,
    // koko-aio chain (personal builds only; Andrew 2026-12-15). Appended
    // LAST so every older index and file stays valid. Never written into a
    // per-game screen_shader (see emulation.rs screen_custom).
    Custom,
}
impl Shader {
    // Exactly ten GBA RetroArch shaders plus Off, preserving the backward
    // cycling shortcut (Left from Off selects Dot).
    pub const GBA: [Self; 11] = [
        Self::Off, Self::Lcd3x, Self::LcdGridV2, Self::LcdGridV2Gba,
        Self::ZfastLcd, Self::Lcd1x, Self::SimpletexGba,
        Self::Agb001, Self::Ags001, Self::SharpBilinear, Self::Dot,
    ];
    // GB/GBC: their own four, then the GBA presets without GBA colours.
    pub const GB: [Self; 9] = [
        Self::Off, Self::Lcd3x, Self::Grid, Self::Simpletex,
        Self::ZfastLcd, Self::Lcd1x, Self::LcdGridV2, Self::SharpBilinear, Self::Dot,
    ];
    /// Game Boy Color: the GB/GBC list plus Dot Matrix Color, the Dot
    /// Matrix in the game's own colours (Siham 2026-11-10).
    pub const GBC: [Self; 10] = [
        Self::Off, Self::Lcd3x, Self::Grid, Self::Simpletex,
        Self::ZfastLcd, Self::Lcd1x, Self::LcdGridV2, Self::SharpBilinear, Self::Dot,
        Self::DotMatrixColor,
    ];
    /// Game Boy (DMG) only: the GB/GBC list plus Dot Matrix, a shader made
    /// for the original Game Boy's greens (Siham 2026-11-09).
    pub const DMG: [Self; 10] = [
        Self::Off, Self::Lcd3x, Self::Grid, Self::Simpletex,
        Self::ZfastLcd, Self::Lcd1x, Self::LcdGridV2, Self::SharpBilinear, Self::Dot,
        Self::DotMatrix,
    ];
    /// NES / Super Nintendo / Mega Drive: Off, then Siham's CRT list with
    /// zfast-crt first (the default), fakelottes second, crt-aperture third.
    pub const HOME: [Self; 16] = [
        Self::Off, Self::ZfastCrt, Self::Fakelottes, Self::CrtAperture,
        Self::CrtGdvTrinitron, Self::CrtGeomDeluxe, Self::CrtPi,
        Self::CrtEasymode, Self::CrtHyllian, Self::ShimmerlessCrt, Self::Crt1tap,
        Self::Crt2tap, Self::Sabr, Self::SuperEagle, Self::XbrLv2,
        Self::Custom,
    ];
    /// Neo Geo Pocket and WonderSwan LCDs: the Game Boys' LCD shaders
    /// without their own colours (upstream 3.0, Siham 2026-11-21).
    pub const LCD: [Self; 8] = [
        Self::Off, Self::SharpBilinear, Self::Lcd1x, Self::Lcd3x, Self::ZfastLcd,
        Self::Simpletex, Self::Dot, Self::LcdGridV2,
    ];
    pub fn effect(self) -> ScreenEffect {
        match self {
            Self::Off => ScreenEffect::None,
            Self::Lcd3x => ScreenEffect::Lcd3x,
            Self::Grid => ScreenEffect::Grid,
            Self::Dot => ScreenEffect::Dot,
            Self::Simpletex => ScreenEffect::Simpletex,
            Self::LcdGridV2 => ScreenEffect::LcdGridV2,
            Self::LcdGridV2Gba => ScreenEffect::LcdGridV2Gba,
            Self::ZfastLcd => ScreenEffect::ZfastLcd,
            Self::Lcd1x => ScreenEffect::Lcd1x,
            Self::SimpletexGba => ScreenEffect::SimpletexGba,
            Self::Agb001 => ScreenEffect::Agb001,
            Self::Ags001 => ScreenEffect::Ags001,
            Self::SharpBilinear => ScreenEffect::SharpBilinear,
            Self::ZfastCrt => ScreenEffect::ZfastCrt,
            Self::CrtGdvTrinitron => ScreenEffect::CrtGdvMiniUltra,
            Self::CrtGeomDeluxe => ScreenEffect::CrtGeomDeluxe,
            Self::CrtPi => ScreenEffect::CrtPi,
            Self::Fakelottes => ScreenEffect::Fakelottes,
            Self::CrtAperture => ScreenEffect::CrtAperture,
            Self::DotMatrix => ScreenEffect::DotMatrix,
            Self::CrtEasymode => ScreenEffect::CrtEasymode,
            Self::CrtHyllian => ScreenEffect::CrtHyllian,
            Self::Sabr => ScreenEffect::Sabr,
            Self::SuperEagle => ScreenEffect::SuperEagle,
            Self::XbrLv2 => ScreenEffect::XbrLv2,
            Self::DotMatrixColor => ScreenEffect::DotMatrixColour,
            Self::ShimmerlessCrt => ScreenEffect::ShimmerlessCrt,
            Self::Crt1tap => ScreenEffect::Crt1tap,
            Self::Crt2tap => ScreenEffect::Crt2tap,
            // The koko chain draws the picture; slot.'s own pass is Pixel AA.
            Self::Custom => ScreenEffect::None,
        }
    }
    /// The shaders the Curvature setting bends: the in-game Screen page
    /// shows its row for them. Must match the game shader's own test
    /// (shaders.rs: u_curve on modes 14-17 and 27-28). Shimmerless CRT
    /// bends by its own Curvature on its Shader Settings page instead.
    pub fn bends(self) -> bool {
        matches!(self, Self::CrtPi | Self::CrtGdvTrinitron | Self::CrtGeomDeluxe
            | Self::Fakelottes | Self::Crt1tap | Self::Crt2tap)
    }
    /// The shaders with a SHADER SETTINGS page (A on their row).
    pub fn has_settings(self) -> bool {
        matches!(self, Self::ShimmerlessCrt | Self::Crt1tap | Self::Crt2tap)
    }
    pub fn includes_gba_color(self) -> bool {
        // Simpletex on the GBA lost its own GBA Color in 2.2.1: Color
        // Correction is an option there too (Siham 2026-11-10).
        matches!(self, Self::LcdGridV2Gba)
    }
    pub fn core_colour(self, requested: bool) -> bool {
        // GBA Color is already in the shader; avoid applying it twice
        // through mGBA/gpSP core options when user enables correction.
        requested && !self.includes_gba_color()
    }
    fn step(self, values: &[Self], right: bool) -> Self {
        let at = values.iter().position(|v| *v == self).unwrap_or(0);
        let n = values.len();
        let mut next = values[if right { (at + 1) % n } else { (at + n - 1) % n }];
        // Custom is offered only where a koko bundle is installed.
        if next == Self::Custom && !KOKO_AVAILABLE.load(std::sync::atomic::Ordering::Relaxed) {
            next = values[if right { (at + 2) % n } else { (at + n - 2) % n }];
        }
        next
    }
}

/// What a fresh install's defaults depend on.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Device {
    /// The KONKR Pocket Advance's 960x640 panel.
    pub konkr: bool,
    pub retroid_pocket_classic: bool,
    /// A 3:2 panel (the KONKR's and others): NES, SNES and Mega Drive start
    /// at Original Ratio there, with no overlay (Siham, 2026-11-04).
    pub three_two: bool,
}

impl Device {
    pub const KONKR: Device = Device { konkr: true, retroid_pocket_classic: false, three_two: true };
    pub const RPC: Device = Device { konkr: false, retroid_pocket_classic: true, three_two: false };
    /// Whether a panel is 3:2, within 1%.
    pub fn is_three_two(panel: (u32, u32)) -> bool {
        let a = panel.0.max(1) as f32 / panel.1.max(1) as f32;
        (a / 1.5 - 1.0).abs() < 0.01
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub ff_speed: u8, pub ff_sound: bool, pub colour_correction: bool,
    pub rumble: bool, pub shader_gba: Shader, pub shader_gb: Shader,
    pub shader_gbc: Shader,
    /// The home consoles' CRT shaders (new in 1.3.5: zfast-crt by default).
    pub shader_nes: Shader, pub shader_snes: Shader, pub shader_md: Shader,
    /// PlayStation: off by default, its 240- and 480-line modes scale
    /// differently (Systems > PlayStation > Shader).
    pub shader_psx: Shader,
    /// TurboGrafx-CD: off by default, as the PlayStation.
    pub shader_tgcd: Shader,
    /// Neo Geo: off by default, as the PlayStation and TurboGrafx-CD.
    pub shader_neogeo: Shader,
    /// Neo Geo Pocket and WonderSwan LCDs: LCD3x by default (upstream 3.0).
    #[serde(default = "shader_lcd3x")]
    pub shader_ngp: Shader,
    #[serde(default = "shader_lcd3x")]
    pub shader_ws: Shader,
    // Retain legacy field for old RC1 Settings.json and old desktop Link code;
    // the three platform fields below are authoritative after migration.
    pub colour_correction_gba: bool,
    pub colour_correction_gb: bool,
    pub colour_correction_gbc: bool,
    pub bezel_gba: Bezel, pub bezel_gbc: Bezel, pub bezel_gb: Bezel,
    #[serde(default="bezel_nes_default")]
    pub bezel_nes: Bezel,
    #[serde(default="bezel_snes_default")]
    pub bezel_snes: Bezel,
    #[serde(default="bezel_md_default")]
    pub bezel_md: Bezel,
    /// PlayStation and TurboGrafx-CD overlays: off for existing installs,
    /// on for a fresh one (first_install_defaults) except on 3:2 screens.
    pub bezel_psx: Bezel, pub bezel_tgcd: Bezel, pub bezel_neogeo: Bezel,
    /// Neo Geo Pocket and WonderSwan: slot.'s own overlays, AUTO by default.
    #[serde(default="bezel_ngp_default")]
    pub bezel_ngp: Bezel,
    #[serde(default="bezel_ws_default")]
    pub bezel_ws: Bezel,
    /// Black Frame Insertion, on for the systems whose bit is set (by
    /// Platform index); off everywhere by default.
    /// u32 since the WonderSwan (index 16): a saved u16 reads as before.
    pub bfi_systems: u32,
    /// BFI: the lit refreshes' brightness, in percent (100..=200).
    pub bfi_boost: u8,
    /// BFI: the dark refreshes' brightness, in percent (0 black ..= 50).
    pub bfi_dark: u8,
    /// BFI: dark refreshes per game frame, 0 for the most the screen allows.
    pub bfi_frames: u8,
    pub gb_palettes: bool, pub gb_palette: u8, pub rewind: bool,
    // Number of historical rewind snapshots restored per 100 ms of game time.
    // Prior Android builds captured 10/s and replayed 10/s (1x). Original
    // Slot captures ~30/s and replays ~60/s (2x). Optional 5x is faster.
    pub rewind_speed: u8,
    /// The AYN Thor's lower-screen panel while a game plays (Andrew,
    /// 2026-11-29: an option to turn it off). On by default.
    #[serde(default = "lower_screen_default")]
    pub lower_screen: bool,
    /// Screen Timeout (Andrew, 2026-12-01): minutes with no button or touch
    /// before slot. pauses the game and lets the screen sleep; 0 is Off
    /// (Android's own timeout, as before).
    #[serde(default)]
    pub screen_timeout: u8,
    // X/Y Buttons: true = Slot's original Turbo, false = Y=A and X=B.
    // Existing persisted turbo=false now selects the alternative A/B mapping.
    pub turbo: bool, pub eject_save: bool,
    // Optional one-line FPS display.
    pub show_fps: bool,
    // Frame Pacing is always RetroArch's (display-clocked core, resampled
    // audio with rate control). false = NATIVE (swap-paced loop), true =
    // RESPONSIVE (Choreographer VSync loop, a little less lag, a little less
    // smooth).
    pub responsive_loop: bool,
    pub run_ahead_frames: u8,
    // Opt-in only. Old builds enabled these by default; the migration
    // below must not interpret those historical booleans as explicit consent.
    pub show_wifi: bool, pub show_bluetooth: bool,
    pub show_integrations: bool,
    /// Missing legacy field retains original 24h display.
    pub time_format: TimeFormat,
    pub orientation: Orientation,
    /// PS1: a DualShock (sticks, L3/R3, analog mode) or a standard pad.
    #[serde(default = "yes")]
    pub psx_dualshock: bool,
    /// PS1: the DualShock's rumble.
    #[serde(default = "yes")]
    pub psx_vibration: bool,
    pub psx_card1: PsxCard,
    #[serde(default = "psx_card2_default")]
    pub psx_card2: PsxCard,
    /// Screen > Curvature for the CRT shaders that bend: 0 Off, 1 Light,
    /// 2 Medium, 3 Strong, 4 Very Light, 5 Faint (cycle: Settings::CURVE_CYCLE).
    pub curvature: u8,
    /// Clock & Battery at the top of the shelf instead of on the bar.
    #[serde(default)]
    pub clock_on_top: bool,
    /// Wi-Fi, Bluetooth and app icons on the bar instead of at the top.
    #[serde(default)]
    pub icons_on_bottom: bool,
    /// Apps: only the running ones, instead of the stopped ones dimmed.
    #[serde(default)]
    pub apps_running_only: bool,
    /// Cart Studio's size step (SELECT), the same for every system; 0, two
    /// big carts, is the default (Siham 2026-11-10).
    #[serde(default)]
    pub cart_studio_size: u8,
    #[serde(default)]
    pub status_opt_in_v2: bool,
    // Slot v1.7 visual settings; independent of saved emulation profiles.
    pub wallpaper: WallpaperPick,
    pub wallpaper_tint: WallpaperTint,
    pub appearance: Appearance,
    /// Settings > Interface > Band Colour (key 108).
    #[serde(default)]
    pub band_colour: BandColour,
    /// The colour behind Band Colour > Custom. Left out of the file while
    /// unset, so a settings file without a custom colour is unchanged.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub band_hex: Option<[u8;3]>,
    /// Settings > Systems > Neo Geo: System (106) and Region (107).
    #[serde(default)]
    pub neogeo_system: NeoGeoSystem,
    #[serde(default)]
    pub neogeo_region: NeoGeoRegion,
    /// Settings > Interface > Debug Log (key 110): slot-log.txt, on by default.
    #[serde(default = "debug_log_default")]
    pub debug_log: bool,
    /// Slot v1.7 GENERAL: Recents is off by default; persist its list regardless.
    pub show_recents: bool,
    pub show_titles: bool,
    /// Set once the home consoles' 3:2 default (no overlay) was applied.
    #[serde(default)]
    pub home_bezel_three_two: bool,
    /// One-time move of the old GBC Green default to TWB64 Game.com.
    #[serde(default)]
    pub gb_palette_twb64: bool,
    /// One-time move of GB/GBC overlays left OFF to Watomsk's frames.
    #[serde(default)]
    pub gb_overlays_watomsk: bool,
    /// One-time Color Correction ON for a GBA Simpletex chosen before 2.2.1,
    /// when the shader still had its own GBA Color.
    #[serde(default)]
    pub simpletex_gba_colour: bool,
    /// Frame Blending of each system (Systems > [system] > Frame Blending).
    #[serde(default)]
    pub blending_gba: Blending,
    #[serde(default)]
    pub blending_gbc: Blending,
    #[serde(default)]
    pub blending_gb: Blending,
    #[serde(default)]
    pub blending_nes: Blending,
    #[serde(default)]
    pub blending_snes: Blending,
    #[serde(default)]
    pub blending_md: Blending,
    #[serde(default)]
    pub blending_psx: Blending,
    #[serde(default)]
    pub blending_tgcd: Blending,
    #[serde(default)]
    pub blending_neogeo: Blending,
    #[serde(default)]
    pub blending_ngp: Blending,
    /// The WonderSwan mixes each picture with the one before, as its slow
    /// LCD showed the sprites its games flicker (upstream 3.0).
    #[serde(default = "blending_ws_default")]
    pub blending_ws: Blending,
    /// LCD Effect of each Game Boy (Systems > [system] > LCD Effect).
    #[serde(default)]
    pub lcd_effect_gba: LcdEffect,
    #[serde(default)]
    pub lcd_effect_gbc: LcdEffect,
    #[serde(default)]
    pub lcd_effect_gb: LcdEffect,
    /// LCD Effect of the Neo Geo Pocket and WonderSwan (upstream 3.1).
    #[serde(default)]
    pub lcd_effect_ngp: LcdEffect,
    #[serde(default)]
    pub lcd_effect_ws: LcdEffect,
    /// The Neo Geo Pocket's and WonderSwan's own core options (upstream
    /// 3.0-3.2), each at the core's own default so games start as on the
    /// real console: the Neo Geo Pocket's language (0 English, 1 Japanese),
    /// the WonderSwan's palette for black-and-white games (WS_PALETTES),
    /// its language and its audio low-pass filter.
    #[serde(default)]
    pub ngp_language: u8,
    #[serde(default)]
    pub ws_palette: u8,
    #[serde(default)]
    pub ws_language: u8,
    #[serde(default)]
    pub ws_audio_filter: bool,
    /// Mega Drive: Sp00kyFox's GDAPT blends the dithering games used for
    /// transparency (Systems > Mega Drive > Dither Blending).
    #[serde(default)]
    pub dither_blend_md: bool,
    /// The LCD Effect's parameters, shared by the Game Boy systems (A on a
    /// system's LCD Effect row).
    #[serde(default)]
    pub lcd_params: crate::lcd_params::LcdSettings,
    /// The koko preset id of each home system (Custom shader), keyed by
    /// `koko_key`. Missing or unknown: `koko_default`, else koko TV NTSC, else
    /// the bundle's first preset.
    #[serde(default)]
    pub koko_presets: std::collections::BTreeMap<String, String>,
    /// The player's fallback preset id for systems with no pick of their own
    /// (Y on a Custom Shader row). Left out of the file while unset.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub koko_default: Option<String>,
    /// The `koko_key`s of the home systems that use the Custom shader. Custom
    /// is never written into a `shader_<sys>` field (an older build would
    /// drop the unknown value and warn): those keep the builtin shader, and
    /// this set says Custom is on top. Left out of the file while empty.
    #[serde(default, skip_serializing_if = "std::collections::BTreeSet::is_empty")]
    pub koko_custom: std::collections::BTreeSet<String>,
    /// Curvature of the Custom (koko) shader: 0 the preset's own, then Off,
    /// Faint, Very Light, Light, Medium, Strong (Medium is koko's own warp).
    #[serde(default)]
    pub koko_curve: u8,
    /// The Custom shader's Shader Settings page, per `koko_key`: parameter id
    /// to value. A parameter not listed is the preset's own. Left out of the
    /// file while empty.
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub koko_params: std::collections::BTreeMap<String, std::collections::BTreeMap<String, f32>>,
    /// Settings > Interface > Shelves: systems whose shelf is hidden on this
    /// device, by `Platform::dir_name()`. Names this build doesn't know are
    /// kept. Left out of the file while empty.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub hidden_systems: Vec<String>,
}
impl Default for Settings {
    fn default() -> Self {
        // Historical defaults for serde's partial legacy JSON. Do not change:
        // old installs may omit fields and still need their prior values.
        Self { hidden_systems: Vec::new(), ff_speed: 2, ff_sound: true, colour_correction: false,
            rumble: true, shader_gba: Shader::Off, shader_gb: Shader::Off,
            shader_gbc: Shader::Off,
            shader_nes: Shader::ZfastCrt, shader_snes: Shader::ZfastCrt,
            shader_md: Shader::ZfastCrt, shader_psx: Shader::Off, shader_tgcd: Shader::Off,
            shader_neogeo: Shader::Off,
            shader_ngp: Shader::Lcd3x, shader_ws: Shader::Lcd3x,
            colour_correction_gba: false, colour_correction_gb: false,
            colour_correction_gbc: false,
            bezel_gba: Bezel::None, bezel_gbc: Bezel::Default, bezel_gb: Bezel::Default,
            bezel_nes: Bezel::Nes, bezel_snes: Bezel::Snes, bezel_md: Bezel::GenesisClassic,
            bezel_psx: Bezel::None, bezel_tgcd: Bezel::None, bezel_neogeo: Bezel::None,
            bezel_ngp: Bezel::NgpAuto, bezel_ws: Bezel::WsAuto,
            bfi_systems: 0, bfi_boost: 100, bfi_dark: 0, bfi_frames: 0,
            gb_palettes: false, gb_palette: 1, rewind: true,
            rewind_speed: 2, lower_screen: true, screen_timeout: 0,
            turbo: true, eject_save: true,
            show_fps: false, responsive_loop: false,
            run_ahead_frames: 0,
            show_wifi: false, show_bluetooth: false, show_integrations: false,
            time_format: TimeFormat::TwentyFourHour,
            orientation: Orientation::Landscape,
            psx_dualshock: true, psx_vibration: true,
            psx_card1: PsxCard::PerGame, psx_card2: PsxCard::Off,
            curvature: 0,
            clock_on_top: false, icons_on_bottom: false, apps_running_only: false,
            cart_studio_size: 0,
            status_opt_in_v2: true, wallpaper: WallpaperPick::Default,
            wallpaper_tint: WallpaperTint::Off, appearance: Appearance::Dark, band_colour: BandColour::Default, band_hex: None, neogeo_system: NeoGeoSystem::Auto, neogeo_region: NeoGeoRegion::Auto, debug_log: true,
            show_recents: false, show_titles: false, home_bezel_three_two: false,
            gb_palette_twb64: false, gb_overlays_watomsk: false,
            simpletex_gba_colour: false,
            blending_gba: Blending::Off, blending_gbc: Blending::Off, blending_gb: Blending::Off,
            blending_nes: Blending::Off, blending_snes: Blending::Off, blending_md: Blending::Off,
            blending_psx: Blending::Off,
            blending_tgcd: Blending::Off,
            blending_neogeo: Blending::Off,
            blending_ngp: Blending::Off, blending_ws: Blending::Mix,
            lcd_effect_gba: LcdEffect::Off, lcd_effect_gbc: LcdEffect::Off, lcd_effect_gb: LcdEffect::Off,
            lcd_effect_ngp: LcdEffect::Off, lcd_effect_ws: LcdEffect::Off,
            ngp_language: 0, ws_palette: 0, ws_language: 0, ws_audio_filter: false,
            dither_blend_md: false,
            lcd_params: crate::lcd_params::LcdSettings::default(),
            koko_presets: std::collections::BTreeMap::new(), koko_default: None,
            koko_custom: std::collections::BTreeSet::new(), koko_curve: 0,
            koko_params: std::collections::BTreeMap::new() }
    }
}
impl Settings {
    /// The chosen koko preset id of a system, if any was stored.
    pub fn koko_preset_for(&self, platform: slot_store::Platform) -> Option<&str> {
        self.koko_presets.get(koko_key(platform)?).map(String::as_str)
    }
    pub fn set_koko_preset_for(&mut self, platform: slot_store::Platform, id: &str) {
        if let Some(k) = koko_key(platform) { self.koko_presets.insert(k.to_string(), id.to_string()); }
    }
    /// Defaults for a truly fresh KONKR install only. The serde Default above
    /// is intentionally the legacy baseline for existing, sometimes partial,
    /// settings JSON. Changing it would silently reset old users' choices.
    pub fn first_install_defaults() -> Self {
        // Andrew's fresh-install set (2026-11-27): OLED Black (or his own
        // wallpaper, seeded by the personal build), the clock and battery on
        // the bottom bar with Wi-Fi and Bluetooth shown, Grid v2 with GBA
        // colour on the GBA, Dot Matrix (Color) with Pixel Transparency, Color
        // Correction and Original Ratio on the Game Boys, every system's bezel, Run-Ahead 1. The GB/GBC core
        // (Gambatte) and Original Ratio size live in their own files:
        // seed_fresh_install.
        Self {
            wallpaper: WallpaperPick::Black,
            clock_on_top: false,
            show_wifi: true,
            show_bluetooth: true,
            shader_gba: Shader::LcdGridV2Gba,
            shader_gbc: Shader::DotMatrixColor,
            shader_gb: Shader::DotMatrix,
            colour_correction_gbc: true,
            colour_correction_gb: true,
            lcd_effect_gba: LcdEffect::Off,
            lcd_effect_gbc: LcdEffect::Transparency,
            lcd_effect_gb: LcdEffect::Transparency,
            // Watomsk's frames, wherever the screen leaves room beside the
            // picture (3:2, 4:3, 16:9; Siham 2026-11-04).
            bezel_gbc: Bezel::Color,
            bezel_gb: Bezel::Gb,
            // Shown only where the GBA picture leaves room (not the KONKR).
            bezel_gba: Bezel::GbaClassic,
            bezel_psx: Bezel::Psx,
            bezel_tgcd: Bezel::Turbografx,
            bezel_neogeo: Bezel::NeoGeo,
            gb_palettes: true,
            gb_palette: GB_PALETTE_TWB64_GAME_COM,
            ff_speed: 3,
            // Fast-forward sound off on a fresh install (Andrew, 2026-12-16): the
            // stretch is refused on some devices and the fallback raises the pitch.
            ff_sound: false,
            rewind_speed: 3,
            turbo: false,
            // Frame Pacing NATIVE: RetroArch's loop, smoother than RetroArch
            // itself on the KONKR (1.2.3 beta22 captures).
            responsive_loop: false,
            run_ahead_frames: 1,
            home_bezel_three_two: true,
            gb_palette_twb64: true,
            gb_overlays_watomsk: true,
            simpletex_gba_colour: true,
            ..Self::default()
        }
    }
    /// Device-local first-install defaults: LCD3x on every screen (Siham
    /// 2026-11-04); Frame Pacing RESPONSIVE everywhere but on the KONKR,
    /// which keeps NATIVE (Siham 2026-11-05): with RESPONSIVE every shader
    /// keeps up on the weaker GPUs (Retroid Pocket Classic and others).
    pub fn first_install_defaults_for_device(device: Device) -> Self {
        let mut defaults = Self::first_install_defaults();
        defaults.responsive_loop = !device.konkr;
        // Bezels on for every system, 3:2 screens too (Andrew, 2026-11-27).
        let _ = device.three_two;
        defaults
    }
    /// NES, SNES, Mega Drive, PlayStation and TurboGrafx-CD without an
    /// overlay.
    fn home_bezels_off(&mut self) {
        self.bezel_nes = Bezel::None;
        self.bezel_snes = Bezel::None;
        self.bezel_md = Bezel::None;
        self.bezel_psx = Bezel::None;
        self.bezel_tgcd = Bezel::None;
        self.bezel_neogeo = Bezel::None;
    }
    /// Existing Settings.json always wins, including an explicit NATIVE choice.
    /// Only a missing or unreadable first-install configuration gets a
    /// model-specific default; never rewrite the file just to apply a default.
    pub fn load_for_device(dir: &Path, device: Device) -> Self {
        fs::read(dir.join(NAME)).ok()
            .and_then(|b| {
                let old_json=serde_json::from_slice::<serde_json::Value>(&b).ok();
                let had_wallpaper_choice=old_json.as_ref()
                    .is_some_and(|v|v.get("wallpaper").is_some());
                serde_json::from_slice::<Self>(&b).ok().or_else(|| {
                    // Some field doesn't fit: keep the rest, and a copy.
                    let base = Self::first_install_defaults_for_device(device);
                    let (s, dropped) = lenient_from_slice::<Self>(&b, &base)?;
                    keep_unreadable(&dir.join(NAME), "Settings",
                        &format!("reset {}", if dropped.is_empty() { "nothing".into() } else { dropped.join(", ") }));
                    Some(s)
                }).map(|mut s| {
                    // Critical: prior U1/RC1 stored a shared GB/GBC shader and
                    // shared color correction. Copy those values *once* into
                    // independent fields, never reset the user's preferences.
                    if let Some(json)=old_json.as_ref() {
                        if json.get("shader_gbc").is_none() {s.shader_gbc=s.shader_gb;}
                        for (name,platform) in [
                            ("colour_correction_gba", slot_store::Platform::Gba),
                            ("colour_correction_gb", slot_store::Platform::Gb),
                            ("colour_correction_gbc", slot_store::Platform::Gbc),
                        ] {
                            if json.get(name).is_none() {
                                s.set_colour_for(platform,s.colour_correction);
                            }
                        }
                        if legacy_pacing_is_native(json) { s.responsive_loop=false; }
                    }
                    // Beta RC1 imported user.png but lacked an option to turn
                    // it off. Preserve that picture on update to U1 instead
                    // of silently replacing it with Slot's bundled default.
                    if !had_wallpaper_choice &&
                        dir.join("Wallpapers/user.png").is_file() {
                        s.wallpaper=WallpaperPick::File("user.png".into());
                    }
                    // The personal build (PersonalDefaults.kt) asks, once, for
                    // its wallpaper on an install that already had settings.
                    // The marker goes only after the choice is saved, so a
                    // failed save is tried again on the next start.
                    let pending=dir.join(PERSONAL_WALLPAPER_PENDING);
                    if pending.is_file() {
                        if dir.join("Wallpapers/user.png").is_file() {
                            s.wallpaper=WallpaperPick::File("user.png".into());
                            if s.save(dir).is_ok() { let _ = fs::remove_file(&pending); }
                        } else {
                            let _ = fs::remove_file(&pending);
                        }
                    }
                    s
                })
            })
            .map(|mut s| {
                if !SPEEDS.contains(&s.ff_speed) { s.ff_speed = 2; }
                s.migrate_stray_custom();
                if s.shader_gba == Shader::Grid { s.shader_gba = Shader::LcdGridV2; }
                if !Shader::GBA.contains(&s.shader_gba) { s.shader_gba = Shader::Off; }
                if !Shader::DMG.contains(&s.shader_gb) { s.shader_gb = Shader::Off; }
                if !Shader::GBC.contains(&s.shader_gbc) { s.shader_gbc = Shader::Off; }
                for shader in [&mut s.shader_nes, &mut s.shader_snes, &mut s.shader_md] {
                    if !Shader::HOME.contains(shader) { *shader = Shader::ZfastCrt; }
                }
                if !Shader::HOME.contains(&s.shader_psx) { s.shader_psx = Shader::Off; }
                if !Shader::HOME.contains(&s.shader_tgcd) { s.shader_tgcd = Shader::Off; }
                if !Shader::HOME.contains(&s.shader_neogeo) { s.shader_neogeo = Shader::Off; }
                if !Shader::LCD.contains(&s.shader_ngp) { s.shader_ngp = Shader::Lcd3x; }
                if !Shader::LCD.contains(&s.shader_ws) { s.shader_ws = Shader::Lcd3x; }
                if usize::from(s.ws_palette) >= WS_PALETTES.len() { s.ws_palette = 0; }
                if usize::from(s.curvature) >= Settings::CURVE_AMOUNTS.len() { s.curvature = 0; }
                if s.koko_curve > 6 { s.koko_curve = 0; }
                for values in s.koko_params.values_mut() { values.retain(|_, v| v.is_finite()); }
                s.koko_params.retain(|_, values| !values.is_empty());
                s.ngp_language = s.ngp_language.min(1);
                s.ws_language = s.ws_language.min(1);
                if s.gb_palette as usize >= GbPalette::COUNT { s.gb_palette = 1; }
                s.lcd_params = s.lcd_params.sanitize();
                if !REWIND_SPEEDS.contains(&s.rewind_speed) { s.rewind_speed = 2; }
                if s.run_ahead_frames > 2 { s.run_ahead_frames = 0; }
                // Before this version all three toggles defaulted ON.
                // A previously written settings file therefore isn't proof
                // that the user chose to permit status probing. One-time
                // safe migration, without touching any other preference.
                if !s.status_opt_in_v2 {
                    s.show_wifi = false;
                    s.show_bluetooth = false;
                    s.show_integrations = false;
                    s.status_opt_in_v2 = true;
                }
                // Once: on 3:2 the home consoles' overlays were on by
                // default in the betas; they now start without one.
                if !s.home_bezel_three_two {
                    if device.three_two { s.home_bezels_off(); }
                    s.home_bezel_three_two = true;
                }
                // Once: Game Boy carts that still wore the old default
                // (GBC Green) move to the new one, TWB64 Game.com.
                if !s.gb_palette_twb64 {
                    if s.gb_palette == GB_PALETTE_GBC_GREEN {
                        s.gb_palette = GB_PALETTE_TWB64_GAME_COM;
                    }
                    s.gb_palette_twb64 = true;
                }
                // Once: GB/GBC overlays left OFF take Watomsk's frames, the
                // new default; a later OFF is kept.
                if !s.gb_overlays_watomsk {
                    if s.bezel_gb == Bezel::None { s.bezel_gb = Bezel::Gb; }
                    if s.bezel_gbc == Bezel::None { s.bezel_gbc = Bezel::Color; }
                    s.gb_overlays_watomsk = true;
                }
                // Once: Simpletex on the GBA no longer has its own GBA
                // Color; a player who used it keeps colours close to before.
                if !s.simpletex_gba_colour {
                    if s.shader_gba == Shader::SimpletexGba {
                        s.colour_correction_gba = true;
                    }
                    s.simpletex_gba_colour = true;
                }
                s
            }).unwrap_or_else(|| {
                if dir.join(NAME).is_file() {
                    keep_unreadable(&dir.join(NAME), "Settings", "using the defaults");
                }
                let mut fresh = Self::first_install_defaults_for_device(device);
                // The personal build's own wallpaper, seeded on a fresh
                // install (MainActivity), is the one shown.
                if dir.join("Wallpapers/user.png").is_file() {
                    fresh.wallpaper = WallpaperPick::File("user.png".into());
                }
                fresh
            })
    }

    /// A fresh install: no settings file yet.
    pub fn is_fresh(dir: &Path) -> bool { !dir.join(NAME).exists() }

    /// The fresh-install choices kept outside the settings file: the Game
    /// Boys' default core (Gambatte) and Screen Size (Original Ratio). Only where
    /// nothing was chosen yet.
    pub fn seed_fresh_install(dir: &Path) {
        use slot_store::Platform;
        for platform in [Platform::Gb, Platform::Gbc] {
            let core_set = slot_store::ini::value(dir, slot_store::DEFAULT_CORE_FILE,
                slot_store::default_key(platform)).is_some();
            if !core_set {
                let _ = slot_store::write_default_core(dir, platform, slot_store::Core::Gambatte);
            }
            let size_set = slot_store::ini::value(dir, crate::video_mode::VIDEO_MODE_FILE,
                &crate::video_mode::system_key(platform)).is_some();
            if !size_set {
                let _ = crate::video_mode::write_system_mode(dir, platform,
                    crate::video_mode::VideoMode::Aspect);
            }
        }
    }
    /// Settings > Reset to Fresh Install: the fresh-install set, as a new
    /// install starts. The screen's orientation is kept (a portrait device
    /// stays upright), and so is his own wallpaper as the one shown. Every
    /// system's default core and Screen Size go back to unset, then the
    /// Game Boys' are seeded again. Per-game choices, saves, states, labels
    /// and folders are not settings and stay.
    pub fn reset_to_fresh_install(dir: &Path, device: Device, keep: &Self) -> io::Result<Self> {
        let mut fresh = Self::first_install_defaults_for_device(device);
        fresh.orientation = keep.orientation;
        if dir.join("Wallpapers/user.png").is_file() {
            fresh.wallpaper = WallpaperPick::File("user.png".into());
        }
        for platform in slot_store::Platform::ALL {
            slot_store::ini::write_entry(dir, slot_store::DEFAULT_CORE_FILE,
                slot_store::default_key(platform), None)?;
            slot_store::ini::write_entry(dir, crate::video_mode::VIDEO_MODE_FILE,
                &crate::video_mode::system_key(platform), None)?;
        }
        Self::seed_fresh_install(dir);
        fresh.save(dir)?;
        Ok(fresh)
    }
    pub fn load(dir: &Path) -> Self {
        Self::load_for_device(dir, Device::KONKR)
    }
    pub fn system_hidden(&self, platform: slot_store::Platform) -> bool {
        self.hidden_systems.iter().any(|name| name.eq_ignore_ascii_case(platform.dir_name()))
    }
    /// Hides or shows a system's shelf. Only the list changes: no file, star,
    /// recent or ROM Sync mode depends on it.
    pub fn set_system_hidden(&mut self, platform: slot_store::Platform, hidden: bool) {
        self.hidden_systems.retain(|name| !name.eq_ignore_ascii_case(platform.dir_name()));
        if hidden { self.hidden_systems.push(platform.dir_name().to_owned()); }
    }
    pub fn save(&self, dir: &Path) -> io::Result<()> {
        fs::create_dir_all(dir)?;
        let mut clean = self.clone();
        clean.migrate_stray_custom();
        let bytes = serde_json::to_vec_pretty(&clean).map_err(io::Error::other)?;
        // Durable like battery saves: a power cut must never leave an empty
        // Settings.json that silently resets every preference.
        slot_store::atomic_write(&dir.join(NAME), &bytes)
    }
    pub fn shader_for(&self, platform: slot_store::Platform)->Shader {
        if koko_key(platform).is_some_and(|k| self.koko_custom.contains(k)) {
            return Shader::Custom;
        }
        match platform {
            slot_store::Platform::Gba=>self.shader_gba,
            slot_store::Platform::Gbc=>self.shader_gbc,
            slot_store::Platform::Gb=>self.shader_gb,
            slot_store::Platform::Nes | slot_store::Platform::Fds=>self.shader_nes,
            slot_store::Platform::Snes=>self.shader_snes,
            slot_store::Platform::Md=>self.shader_md,
            slot_store::Platform::Psx=>self.shader_psx,
            slot_store::Platform::Tgcd=>self.shader_tgcd,
            slot_store::Platform::NeoGeo=>self.shader_neogeo,
            slot_store::Platform::Ngp=>self.shader_ngp,
            slot_store::Platform::Ws=>self.shader_ws,
            // PSP games play in PPSSPP, with its own shaders.
            slot_store::Platform::Psp | slot_store::Platform::N64 | slot_store::Platform::Ps2 | slot_store::Platform::Saturn | slot_store::Platform::Dreamcast=>Shader::Off,
        }
    }
    /// Custom sets only the koko_custom flag and leaves the builtin shader
    /// field alone; any other value sets the field and clears the flag.
    pub fn set_shader_for(&mut self,platform:slot_store::Platform,shader:Shader) {
        if let Some(k)=koko_key(platform) {
            if shader==Shader::Custom { self.koko_custom.insert(k.to_string()); return; }
            self.koko_custom.remove(k);
        } else if shader==Shader::Custom { return; }
        match platform {
            slot_store::Platform::Gba=>self.shader_gba=shader,
            slot_store::Platform::Gbc=>self.shader_gbc=shader,
            slot_store::Platform::Gb=>self.shader_gb=shader,
            slot_store::Platform::Nes | slot_store::Platform::Fds=>self.shader_nes=shader,
            slot_store::Platform::Snes=>self.shader_snes=shader,
            slot_store::Platform::Md=>self.shader_md=shader,
            slot_store::Platform::Psx=>self.shader_psx=shader,
            slot_store::Platform::Tgcd=>self.shader_tgcd=shader,
            slot_store::Platform::NeoGeo=>self.shader_neogeo=shader,
            slot_store::Platform::Ngp=>self.shader_ngp=shader,
            slot_store::Platform::Ws=>self.shader_ws=shader,
            slot_store::Platform::Psp | slot_store::Platform::N64 | slot_store::Platform::Ps2 | slot_store::Platform::Saturn | slot_store::Platform::Dreamcast=>{}
        }
    }
    /// The Shader row's key of a home console (47 NES, 48 SNES, 49 MD,
    /// 70 PlayStation), and of the Neo Geo Pocket (112) and WonderSwan (113).
    pub fn home_shader_key(platform:slot_store::Platform)->Option<usize> {
        match platform {
            slot_store::Platform::Nes | slot_store::Platform::Fds=>Some(47),
            slot_store::Platform::Snes=>Some(48),
            slot_store::Platform::Md=>Some(49),
            slot_store::Platform::Psx=>Some(70),
            slot_store::Platform::Tgcd=>Some(73),
            slot_store::Platform::NeoGeo=>Some(103),
            slot_store::Platform::Ngp=>Some(SHADER_NGP_KEY),
            slot_store::Platform::Ws=>Some(SHADER_WS_KEY),
            _=>None,
        }
    }
    pub fn colour_for(&self,platform:slot_store::Platform)->bool {
        match platform {
            slot_store::Platform::Gba=>self.colour_correction_gba,
            slot_store::Platform::Gbc=>self.colour_correction_gbc,
            slot_store::Platform::Gb=>self.colour_correction_gb,
            _=>false,
        }
    }
    /// The Settings key of a system's Frame Blending row (60..=65, 71).
    pub fn blending_key(platform: slot_store::Platform) -> usize {
        use slot_store::Platform::*;
        // PSP (in PPSSPP) has no Frame Blending row: it shares TG-CD's
        // key, never shown for it.
        match platform { Gba => 60, Gbc => 61, Gb => 62, Nes | Fds => 63, Snes => 64, Md => 65, Psx => 71,
            Tgcd | Psp | N64 | Ps2 | Saturn | Dreamcast => 74, NeoGeo => 104,
            Ngp => BLENDING_NGP_KEY, Ws => BLENDING_WS_KEY }
    }

    pub(crate) fn blending_mut(&mut self, platform: slot_store::Platform) -> &mut Blending {
        use slot_store::Platform::*;
        match platform {
            Gba => &mut self.blending_gba, Gbc => &mut self.blending_gbc, Gb => &mut self.blending_gb,
            Nes | Fds => &mut self.blending_nes, Snes => &mut self.blending_snes, Md => &mut self.blending_md,
            Psx => &mut self.blending_psx, Tgcd | Psp | N64 | Ps2 | Saturn | Dreamcast => &mut self.blending_tgcd,
            NeoGeo => &mut self.blending_neogeo,
            Ngp => &mut self.blending_ngp, Ws => &mut self.blending_ws,
        }
    }

    /// The Settings key of a Game Boy's LCD Effect row (66..=68), the
    /// Mega Drive's Dither Blending row (69), or the Neo Geo Pocket's and
    /// WonderSwan's LCD Effect rows: the row after the shader.
    pub fn look_key(platform: slot_store::Platform) -> Option<usize> {
        use slot_store::Platform::*;
        match platform { Gba => Some(66), Gbc => Some(67), Gb => Some(68), Md => Some(69),
            Ngp => Some(LCD_EFFECT_NGP_KEY), Ws => Some(LCD_EFFECT_WS_KEY), _ => None }
    }

    /// The system an LCD Effect row's key belongs to.
    pub fn lcd_effect_platform(key: usize) -> Option<slot_store::Platform> {
        use slot_store::Platform::*;
        Some(match key {
            66 => Gba, 67 => Gbc, 68 => Gb,
            LCD_EFFECT_NGP_KEY => Ngp, LCD_EFFECT_WS_KEY => Ws,
            _ => return None,
        })
    }

    pub fn lcd_effect_for(&self, platform: slot_store::Platform) -> LcdEffect {
        use slot_store::Platform::*;
        match platform {
            Gba => self.lcd_effect_gba, Gbc => self.lcd_effect_gbc, Gb => self.lcd_effect_gb,
            Ngp => self.lcd_effect_ngp, Ws => self.lcd_effect_ws,
            _ => LcdEffect::Off,
        }
    }

    pub fn set_lcd_effect_for(&mut self, platform: slot_store::Platform, value: LcdEffect) {
        use slot_store::Platform::*;
        match platform {
            Gba => self.lcd_effect_gba = value, Gbc => self.lcd_effect_gbc = value,
            Gb => self.lcd_effect_gb = value,
            Ngp => self.lcd_effect_ngp = value, Ws => self.lcd_effect_ws = value, _ => {}
        }
    }

    pub fn blending_for(&self, platform: slot_store::Platform) -> Blending {
        use slot_store::Platform::*;
        match platform {
            Gba => self.blending_gba, Gbc => self.blending_gbc, Gb => self.blending_gb,
            Nes | Fds => self.blending_nes, Snes => self.blending_snes, Md => self.blending_md,
            Psx => self.blending_psx, Tgcd => self.blending_tgcd, NeoGeo => self.blending_neogeo,
            Ngp => self.blending_ngp, Ws => self.blending_ws,
            Psp | N64 | Ps2 | Saturn | Dreamcast => Blending::Off,
        }
    }

    pub fn set_colour_for(&mut self,platform:slot_store::Platform,value:bool) {
        match platform {
            slot_store::Platform::Gba=>{
                self.colour_correction_gba=value;
                self.colour_correction=value; // compatibility with old JSON
            },
            slot_store::Platform::Gbc=>self.colour_correction_gbc=value,
            slot_store::Platform::Gb=>self.colour_correction_gb=value,
            _=>{}
        }
    }
    pub fn bezel_for(&self,platform:slot_store::Platform)->Bezel {
        match platform {
            // GBA's old ON is its classic Watomsk frame.
            slot_store::Platform::Gba=>match self.bezel_gba {
                Bezel::Default=>Bezel::GbaClassic, bezel=>bezel,
            },
            slot_store::Platform::Gbc=>self.bezel_gbc,
            slot_store::Platform::Gb=>self.bezel_gb,
            slot_store::Platform::Nes | slot_store::Platform::Fds=>self.bezel_nes,
            slot_store::Platform::Snes=>self.bezel_snes,
            slot_store::Platform::Md=>self.bezel_md,
            slot_store::Platform::Psx=>self.bezel_psx,
            slot_store::Platform::Tgcd=>self.bezel_tgcd,
            slot_store::Platform::NeoGeo=>self.bezel_neogeo,
            slot_store::Platform::Ngp=>self.bezel_ngp,
            slot_store::Platform::Ws=>self.bezel_ws,
            slot_store::Platform::Psp | slot_store::Platform::N64 | slot_store::Platform::Ps2 | slot_store::Platform::Saturn | slot_store::Platform::Dreamcast=>Bezel::None,
        }
    }
    pub fn set_bezel_for(&mut self,platform:slot_store::Platform,value:Bezel) {
        match platform {
            slot_store::Platform::Gba=>self.bezel_gba=value,
            slot_store::Platform::Gbc=>self.bezel_gbc=value,
            slot_store::Platform::Gb=>self.bezel_gb=value,
            slot_store::Platform::Nes | slot_store::Platform::Fds=>self.bezel_nes=value,
            slot_store::Platform::Snes=>self.bezel_snes=value,
            slot_store::Platform::Md=>self.bezel_md=value,
            slot_store::Platform::Psx=>self.bezel_psx=value,
            slot_store::Platform::Tgcd=>self.bezel_tgcd=value,
            slot_store::Platform::NeoGeo=>self.bezel_neogeo=value,
            slot_store::Platform::Ngp=>self.bezel_ngp=value,
            slot_store::Platform::Ws=>self.bezel_ws=value,
            slot_store::Platform::Psp | slot_store::Platform::N64 | slot_store::Platform::Ps2 | slot_store::Platform::Saturn | slot_store::Platform::Dreamcast=>{}
        }
    }
    /// Whether Black Frame Insertion is on for this system.
    pub fn bfi_for(&self, platform: slot_store::Platform) -> bool {
        self.bfi_systems & (1u32 << (platform as u32 & 31)) != 0
    }
    pub fn set_bfi_for(&mut self, platform: slot_store::Platform, on: bool) {
        let bit = 1u32 << (platform as u32 & 31);
        if on { self.bfi_systems |= bit } else { self.bfi_systems &= !bit }
    }
    /// BFI's lit and dark brightness as picture gains, and how many of
    /// `refreshes` (refreshes per game frame, 2 or more) are dark.
    pub fn bfi_plan(&self, refreshes: u32) -> (f32, f32, u32) {
        let boost = f32::from(self.bfi_boost.clamp(100, 200)) / 100.0;
        let dark = f32::from(self.bfi_dark.min(50)) / 100.0;
        let most = refreshes.saturating_sub(1).max(1);
        let frames = if self.bfi_frames == 0 { most } else { u32::from(self.bfi_frames).min(most) };
        (boost, dark, frames)
    }

    /// The Bezel row's settings key for each system.
    pub fn bezel_key(platform:slot_store::Platform)->usize {
        match platform {
            slot_store::Platform::Gba=>25, slot_store::Platform::Gbc=>26,
            slot_store::Platform::Gb=>27, slot_store::Platform::Nes | slot_store::Platform::Fds=>44,
            slot_store::Platform::Snes=>45, slot_store::Platform::Md=>46,
            slot_store::Platform::Psx=>72,
            slot_store::Platform::NeoGeo=>105,
            slot_store::Platform::Ngp=>BEZEL_NGP_KEY,
            slot_store::Platform::Ws=>BEZEL_WS_KEY,
            slot_store::Platform::Tgcd | slot_store::Platform::Psp | slot_store::Platform::N64 | slot_store::Platform::Ps2 | slot_store::Platform::Saturn | slot_store::Platform::Dreamcast=>75,
        }
    }
    fn step_bezel(&mut self,platform:slot_store::Platform,right:bool) {
        let next=self.bezel_for(platform).step_in(Bezel::list(platform),right);
        self.set_bezel_for(platform,next);
    }
    // Screen: 0 GBA shader, 1 GB shader, 2 legacy GBA correction, 3 palettes.
    // 21 GBC shader, 22/23/24 independent corrections, 25/26/27 bezels.
    // Gameplay: keys 4..9.
    // Faithful to Slot quick_menu.rs except Date & Time (owned by Android).
    fn step_home_shader(&mut self, platform: slot_store::Platform, right: bool) {
        let next = self.shader_for(platform).step(&Shader::HOME, right);
        self.set_shader_for(platform, next);
    }
    /// A stray "custom" in a `shader_<sys>` field (an earlier test build
    /// wrote it) becomes the koko_custom flag over the system's default
    /// builtin; the field itself never keeps Custom.
    fn migrate_stray_custom(&mut self) {
        use slot_store::Platform as P;
        for (platform, fallback) in [(P::Nes, Shader::ZfastCrt), (P::Snes, Shader::ZfastCrt),
            (P::Md, Shader::ZfastCrt), (P::Psx, Shader::Off), (P::Tgcd, Shader::Off),
            (P::NeoGeo, Shader::Off)] {
            let stored = match platform {
                P::Nes => &mut self.shader_nes, P::Snes => &mut self.shader_snes,
                P::Md => &mut self.shader_md, P::Psx => &mut self.shader_psx,
                P::Tgcd => &mut self.shader_tgcd, _ => &mut self.shader_neogeo,
            };
            if *stored == Shader::Custom {
                *stored = fallback;
                if let Some(k) = koko_key(platform) { self.koko_custom.insert(k.to_string()); }
            }
        }
    }
    pub fn change(&mut self, key: usize, right: bool) -> bool {
        let before = self.clone();
        match key {
            0 => self.shader_gba = self.shader_gba.step(&Shader::GBA, right),
            1 => self.shader_gb = self.shader_gb.step(&Shader::DMG, right),
            2 | 22 => self.set_colour_for(slot_store::Platform::Gba,
                !self.colour_correction_gba),
            23 => self.set_colour_for(slot_store::Platform::Gbc,
                !self.colour_correction_gbc),
            24 => self.set_colour_for(slot_store::Platform::Gb,
                !self.colour_correction_gb),
            21 => self.shader_gbc=self.shader_gbc.step(&Shader::GBC,right),
            60..=65 => {
                use slot_store::Platform::*;
                let platform = [Gba, Gbc, Gb, Nes, Snes, Md][key - 60];
                let blending = self.blending_mut(platform);
                *blending = blending.step(right);
            }
            LCD_EFFECT_NGP_KEY => self.lcd_effect_ngp = self.lcd_effect_ngp.step(right),
            LCD_EFFECT_WS_KEY => self.lcd_effect_ws = self.lcd_effect_ws.step(right),
            SHADER_NGP_KEY => self.shader_ngp = self.shader_ngp.step(&Shader::LCD, right),
            SHADER_WS_KEY => self.shader_ws = self.shader_ws.step(&Shader::LCD, right),
            BLENDING_NGP_KEY => self.blending_ngp = self.blending_ngp.step(right),
            BLENDING_WS_KEY => self.blending_ws = self.blending_ws.step(right),
            NGP_LANGUAGE_KEY => self.ngp_language = cycle_u8(self.ngp_language, 1, right),
            WS_PALETTE_KEY => self.ws_palette = cycle_u8(self.ws_palette, WS_PALETTES.len() as u8 - 1, right),
            WS_LANGUAGE_KEY => self.ws_language = cycle_u8(self.ws_language, 1, right),
            WS_AUDIO_FILTER_KEY => self.ws_audio_filter = !self.ws_audio_filter,
            BEZEL_NGP_KEY => self.step_bezel(slot_store::Platform::Ngp, right),
            BEZEL_WS_KEY => self.step_bezel(slot_store::Platform::Ws, right),
            66 => self.lcd_effect_gba = self.lcd_effect_gba.step(right),
            67 => self.lcd_effect_gbc = self.lcd_effect_gbc.step(right),
            68 => self.lcd_effect_gb = self.lcd_effect_gb.step(right),
            69 => self.dither_blend_md = !self.dither_blend_md,
            25 => self.step_bezel(slot_store::Platform::Gba,right),
            26 => self.step_bezel(slot_store::Platform::Gbc,right),
            27 => self.step_bezel(slot_store::Platform::Gb,right),
            44 => self.step_bezel(slot_store::Platform::Nes,right),
            45 => self.step_bezel(slot_store::Platform::Snes,right),
            46 => self.step_bezel(slot_store::Platform::Md,right),
            72 => self.step_bezel(slot_store::Platform::Psx,right),
            // Black Frame Insertion (80, on/off per system, is the runtime's).
            81 => self.bfi_boost = step_in(&BFI_BOOSTS, self.bfi_boost, right),
            82 => self.bfi_dark = step_in(&BFI_DARKS, self.bfi_dark, right),
            83 => self.bfi_frames = step_in(&[0, 1, 2, 3], self.bfi_frames, right),
            75 => self.step_bezel(slot_store::Platform::Tgcd,right),
            105 => self.step_bezel(slot_store::Platform::NeoGeo,right),
            106 => self.neogeo_system=self.neogeo_system.step(right),
            107 => self.neogeo_region=self.neogeo_region.step(right),
            47 => self.step_home_shader(slot_store::Platform::Nes,right),
            48 => self.step_home_shader(slot_store::Platform::Snes,right),
            49 => self.step_home_shader(slot_store::Platform::Md,right),
            70 => self.step_home_shader(slot_store::Platform::Psx,right),
            71 => self.blending_psx = self.blending_psx.step(right),
            73 => self.step_home_shader(slot_store::Platform::Tgcd,right),
            74 => self.blending_tgcd = self.blending_tgcd.step(right),
            103 => self.step_home_shader(slot_store::Platform::NeoGeo,right),
            104 => self.blending_neogeo = self.blending_neogeo.step(right),
            3 => step_palette(&mut self.gb_palettes, &mut self.gb_palette, right),
            4 => {
                let at = SPEEDS.iter().position(|x| *x == self.ff_speed).unwrap_or(0);
                let n = SPEEDS.len();
                self.ff_speed = SPEEDS[if right { (at + 1) % n } else { (at + n - 1) % n }];
            }
            5 => self.ff_sound = !self.ff_sound,
            6 => cycle_rewind_setting(&mut self.rewind, &mut self.rewind_speed, right),
            98 => self.lower_screen = !self.lower_screen,
            99 => self.screen_timeout = step_screen_timeout(self.screen_timeout, right),
            7 => self.turbo = !self.turbo,
            8 => self.rumble = !self.rumble,
            9 => self.eject_save = !self.eject_save,
            10 => self.show_fps = !self.show_fps,
            11 => self.responsive_loop = !self.responsive_loop,
            12 => self.run_ahead_frames = cycle_u8(self.run_ahead_frames, 2, right),
            // Wi-Fi & Bluetooth: BOTH, WI-FI, BLUETOOTH, OFF.
            13 => {
                const RADIOS: [(bool, bool); 4] = [(true, true), (true, false), (false, true), (false, false)];
                let at = RADIOS.iter().position(|r| *r == (self.show_wifi, self.show_bluetooth)).unwrap_or(3);
                (self.show_wifi, self.show_bluetooth) = RADIOS[if right { (at + 1) % 4 } else { (at + 3) % 4 }];
            }
            14 => self.show_bluetooth = !self.show_bluetooth,
            // Apps: ALL, RUNNING, OFF.
            15 => {
                const APPS: [(bool, bool); 3] = [(true, false), (true, true), (false, false)];
                let now = if self.show_integrations { (true, self.apps_running_only) } else { (false, false) };
                let at = APPS.iter().position(|a| *a == now).unwrap_or(2);
                (self.show_integrations, self.apps_running_only) =
                    APPS[if right { (at + 1) % 3 } else { (at + 2) % 3 }];
            }
            32 => self.clock_on_top = !self.clock_on_top,
            33 => self.icons_on_bottom = !self.icons_on_bottom,
            28 => self.time_format = self.time_format.toggle(),
            91 => self.orientation = self.orientation.step(right),
            92 => self.psx_dualshock = !self.psx_dualshock,
            93 => self.psx_vibration = !self.psx_vibration,
            94 => self.psx_card1 = self.psx_card1.step(right, false),
            95 => self.psx_card2 = self.psx_card2.step(right, true),
            96 => self.curvature = Self::curve_step(self.curvature, right),
            KOKO_CURVE_KEY => { let at = self.koko_curve.min(6);
                self.koko_curve = if right { (at + 1) % 7 } else { (at + 6) % 7 }; }
            _ => return false,
        }
        *self != before
    }
    #[cfg(test)]
    pub fn palette_label(&self) -> &'static str {
        GbPalette::all().nth(self.gb_palette as usize)
            .unwrap_or(GbPalette::DEFAULT).label()
    }
    pub fn palette_name(&self) -> &'static str {
        GbPalette::all().nth(self.gb_palette as usize)
            .unwrap_or(GbPalette::DEFAULT).core_name()
    }
}
/// One live Palette row, as slot. 1.8.1: OFF, then every palette in order,
/// then OFF again. Left walks the same ring backwards.
fn step_palette(on: &mut bool, index: &mut u8, right: bool) {
    let last = (GbPalette::COUNT - 1) as u8;
    match (*on, right) {
        (false, true) => { *on = true; *index = 0; }
        (false, false) => { *on = true; *index = last; }
        (true, true) if *index >= last => *on = false,
        (true, false) if *index == 0 => *on = false,
        (true, true) => *index += 1,
        (true, false) => *index -= 1,
    }
}
/// Frame Pacing has two options, both RetroArch pacing (display-clocked
/// core, resampled audio with rate control): NATIVE runs RetroArch's
/// swap-paced loop, RESPONSIVE the Choreographer VSync loop. Up to 1.2.3 the
/// JSON also stored older modes (STANDARD, DISPLAY SYNC, SYNC LAB, RA CLOCK
/// LAB) as `retroarch_sync_pacing: false`; every one of them loads as NATIVE.
pub fn legacy_pacing_is_native(json: &serde_json::Value) -> bool {
    json.get("retroarch_sync_pacing").and_then(serde_json::Value::as_bool) == Some(false)
}

/// RA CLOCK: accumulate fractional GBA time from Choreographer VSync
/// deltas, not jitter between GL callbacks. Used by RetroArch pacing when
/// the panel cannot clock the core. Still one real frame per callback.
pub fn frame_debt_ra_clock(prev: f64, elapsed: f64, speed: f64, period: f64) -> f64 {
    (prev + elapsed * speed).clamp(0.0, period * 4.0)
}

pub fn cycle_u8(value: u8, max: u8, right: bool) -> u8 {
    if right { if value >= max { 0 } else { value + 1 } }
    else if value == 0 || value > max { max } else { value - 1 }
}

/// Wall-clock frame debt for fast-forward and linked sessions, the only
/// paths not clocked by the display.
pub fn frame_debt(prev: f64, elapsed: f64, speed: f64, fast: bool) -> f64 {
    let max = if fast { 0.40 } else { 0.10 };
    (prev + elapsed * speed).min(max)
}

/// A11: linked mGBA Cable can legitimately stall while awaiting a real
/// remote input frame. Its lost emulation time must not be discarded, or
/// the PCM producer permanently falls behind AudioTrack.
/// The 2.5-frame cap avoids runaway catch-up after a long AVD/Wi-Fi hitch.
/// The runtime may emulate at most TWO frames in one GL callback and each
/// still requires confirmed local AND peer inputs: never predict link traffic.
pub fn frame_debt_mgba_cable(prev: f64, elapsed: f64, period: f64) -> f64 {
    (prev + elapsed.max(0.0)).min(period * 2.5)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    #[test]
    fn a_settings_file_without_a_koko_default_loads_and_stays_without_one() {
        let mut old=serde_json::to_value(Settings::default()).unwrap();
        assert!(old.get("koko_default").is_none(), "unset: left out of the file");
        old["koko_presets"]=serde_json::json!({"snes":"bare"});
        let mut s:Settings=serde_json::from_value(old).unwrap();
        assert_eq!(s.koko_default,None);
        s.koko_default=Some("light".into());
        let back:Settings=serde_json::from_str(&serde_json::to_string(&s).unwrap()).unwrap();
        assert_eq!(back.koko_default.as_deref(),Some("light"));
        assert_eq!(back.koko_preset_for(slot_store::Platform::Snes),Some("bare"));
    }
    #[test]
    fn a_pending_personal_wallpaper_applies_once_on_an_updated_install() {
        let root=std::env::temp_dir().join(format!("slot-pw-{}",std::process::id()));
        let _=std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("Wallpapers")).unwrap();
        let mut old=Settings::first_install_defaults_for_device(Device::KONKR);
        old.wallpaper=WallpaperPick::Black;
        old.save(&root).unwrap();
        // No marker: the saved choice stays.
        assert_eq!(Settings::load(&root).wallpaper, WallpaperPick::Black);
        std::fs::write(root.join("Wallpapers/user.png"),b"png").unwrap();
        std::fs::write(root.join(PERSONAL_WALLPAPER_PENDING),b"").unwrap();
        assert_eq!(Settings::load(&root).wallpaper, WallpaperPick::File("user.png".into()));
        assert!(!root.join(PERSONAL_WALLPAPER_PENDING).exists());
        // Chosen again later: the marker is gone, so it is not forced back.
        let mut chosen=Settings::load(&root);
        chosen.wallpaper=WallpaperPick::Random;
        chosen.save(&root).unwrap();
        assert_eq!(Settings::load(&root).wallpaper, WallpaperPick::Random);
        // A marker with no picture is dropped without changing the choice.
        std::fs::remove_file(root.join("Wallpapers/user.png")).unwrap();
        std::fs::write(root.join(PERSONAL_WALLPAPER_PENDING),b"").unwrap();
        assert_eq!(Settings::load(&root).wallpaper, WallpaperPick::Random);
        assert!(!root.join(PERSONAL_WALLPAPER_PENDING).exists());
        let _=std::fs::remove_dir_all(&root);
    }

    #[test]
    fn an_unknown_shader_resets_only_that_field_and_keeps_a_copy() {
        let dir = tempfile::tempdir().unwrap();
        let mut value = serde_json::to_value(
            Settings::first_install_defaults_for_device(Device::KONKR)).unwrap();
        value["rumble"] = serde_json::json!(false);
        value["shader_gba"] = serde_json::json!("ShaderFromTheFuture");
        std::fs::write(dir.path().join(NAME), serde_json::to_vec(&value).unwrap()).unwrap();
        let _ = take_load_warning();
        let loaded = Settings::load_for_device(dir.path(), Device::KONKR);
        assert!(!loaded.rumble, "the readable field keeps the player's value");
        assert_eq!(loaded.shader_gba,
            Settings::first_install_defaults_for_device(Device::KONKR).shader_gba);
        assert!(dir.path().join(NAME).with_extension("json.bad").is_file());
        assert!(take_load_warning().unwrap().contains("shader_gba"));
    }

    #[test]
    fn a_file_that_isnt_json_is_kept_aside() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join(NAME), b"{ not json").unwrap();
        let _ = Settings::load_for_device(dir.path(), Device::KONKR);
        assert_eq!(std::fs::read(dir.path().join(NAME).with_extension("json.bad")).unwrap(), b"{ not json");
    }

    #[test]
    fn clock_formats_midnight_noon_and_day_boundaries() {
        for (clock, expected) in [
            ("00:00", "12:00 AM"),
            ("00:07", "12:07 AM"),
            ("01:05", "1:05 AM"),
            ("11:59", "11:59 AM"),
            ("12:00", "12:00 PM"),
            ("12:07", "12:07 PM"),
            ("13:05", "1:05 PM"),
            ("23:59", "11:59 PM"),
        ] {
            assert_eq!(TimeFormat::TwelveHour.format_clock(clock), expected);
            assert_eq!(TimeFormat::TwentyFourHour.format_clock(clock), clock);
        }
        for clock in ["", "invalid", "24:00", "12:60"] {
            assert_eq!(TimeFormat::TwelveHour.format_clock(clock), clock);
        }
    }

    #[test]
    fn time_format_defaults_preserve_existing_and_fresh_install_clocks() {
        let legacy: Settings = serde_json::from_str(
            r#"{"ff_speed":4,"show_titles":true}"#).unwrap();
        assert_eq!(legacy.time_format, TimeFormat::TwentyFourHour);
        assert_eq!(Settings::first_install_defaults().time_format,
            TimeFormat::TwentyFourHour);
        assert_eq!(legacy.ff_speed, 4);
        assert!(legacy.show_titles);
    }

    #[test]
    fn time_format_changes_in_both_directions_and_survives_restart() {
        let root = std::env::temp_dir().join(format!(
            "slot-time-format-{}-{}", std::process::id(),
            std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
                .unwrap().as_nanos()));
        let mut settings = Settings::first_install_defaults();
        settings.ff_speed = 4;
        settings.show_titles = true;
        let before = settings.clone();
        for right in [true, false] {
            assert!(settings.change(28, right));
            assert_eq!(settings.time_format, TimeFormat::TwelveHour);
            settings.save(&root).unwrap();
            assert_eq!(Settings::load(&root), settings);
            assert!(settings.change(28, right));
            assert_eq!(settings, before);
            settings.save(&root).unwrap();
            assert_eq!(Settings::load(&root), before);
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn old_shared_gb_gbc_shader_and_colour_migrate_identically_then_split() {
        let root=std::env::temp_dir().join(format!("konkr-u1-screen-migrate-{}",std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join(NAME),
            r#"{"shader_gb":"grid","colour_correction":true,"ff_speed":3}"#).unwrap();
        let mut settings=Settings::load(&root);
        assert_eq!(settings.shader_for(slot_store::Platform::Gb),Shader::Grid);
        assert_eq!(settings.shader_for(slot_store::Platform::Gbc),Shader::Grid);
        for p in [slot_store::Platform::Gba,slot_store::Platform::Gbc,slot_store::Platform::Gb] {
            assert!(settings.colour_for(p));
        }
        settings.change(21,true); // GBC shader only
        settings.change(23,true); // GBC correction only
        assert_eq!(settings.shader_gb,Shader::Grid);
        assert_ne!(settings.shader_gbc,Shader::Grid);
        assert!(!settings.colour_correction_gbc);
        assert!(settings.colour_correction_gb);
        assert_eq!(settings.ff_speed,3);
        settings.save(&root).unwrap();
        assert_eq!(Settings::load(&root),settings);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn general_recents_and_titles_are_opt_in_and_persist_without_losing_settings() {
        let previous=r#"{"ff_speed":4,"wallpaper":"none","run_ahead_frames":1}"#;
        let mut s:Settings=serde_json::from_str(previous).unwrap();
        assert!(!s.show_recents && !s.show_titles);
        s.show_recents=true;s.show_titles=true;
        let copy:Settings=serde_json::from_str(&serde_json::to_string(&s).unwrap()).unwrap();
        assert!(copy.show_recents && copy.show_titles);
        assert_eq!(copy.ff_speed,4);
        assert_eq!(copy.run_ahead_frames,1);
        assert_eq!(copy.wallpaper,WallpaperPick::None);
    }

    #[test]
    fn upstream_v17_wallpaper_picker_follows_original_order() {
        use WallpaperPick::*;
        let root=std::env::temp_dir().join(format!(
            "slot-wallpaper-choice-test-{}", std::process::id()));
        let dir=root.join("Wallpapers");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("user.png"), b"placeholder").unwrap();
        std::fs::write(dir.join("another.png"), b"placeholder").unwrap();
        std::fs::write(dir.join("GBA.png"), b"placeholder").unwrap();
        let choices=WallpaperPick::choices(&root);
        assert_eq!(choices, vec![None,Black,Random,Shelf,Default,Blur,
            File("another.png".into()),File("user.png".into())]);
        assert_eq!(None.step(&root,true), Black);
        assert_eq!(Black.step(&root,true), Random);
        assert_eq!(Black.label(), "OLED Black");
        assert_eq!(serde_json::to_string(&Black).unwrap(), "\"black\"");
        assert_eq!(Random.step(&root,true), Shelf);
        assert_eq!(Shelf.step(&root,true), Default);
        assert_eq!(None.step(&root,false), File("user.png".into()));
        assert_eq!(Default.step(&root,true), Blur);
        assert_eq!(Blur.step(&root,true), File("another.png".into()));
        assert_eq!(File("missing.png".into()).step(&root,true), Blur);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn wallpaper_none_persists_with_other_dev13_preferences_unchanged() {
        let mut settings: Settings=serde_json::from_str(
            r#"{"run_ahead_frames":2,"show_wifi":true,"status_opt_in_v2":true}"#).unwrap();
        assert_eq!(settings.wallpaper, WallpaperPick::Default);
        assert_eq!(settings.appearance, Appearance::Dark);
        assert_eq!(settings.wallpaper_tint, WallpaperTint::Off);
        settings.wallpaper=WallpaperPick::None;
        settings.wallpaper_tint=WallpaperTint::High;
        settings.appearance=Appearance::Light;
        let saved=serde_json::to_string(&settings).unwrap();
        let restored:Settings=serde_json::from_str(&saved).unwrap();
        assert_eq!(restored.wallpaper,WallpaperPick::None);
        assert_eq!(restored.wallpaper_tint.alpha(),0.65);
        assert_eq!(restored.appearance,Appearance::Light);
        assert_eq!(restored.run_ahead_frames,2);
        assert!(restored.show_wifi && restored.status_opt_in_v2);
        settings.wallpaper=WallpaperPick::Shelf;
        let saved=serde_json::to_string(&settings).unwrap();
        assert!(saved.contains(r#""wallpaper":"shelf""#), "{saved}");
        let restored:Settings=serde_json::from_str(&saved).unwrap();
        assert_eq!(restored.wallpaper,WallpaperPick::Shelf);
    }

    #[test]
    fn old_user_png_migrates_to_file_without_overwriting_existing_settings() {
        let root=std::env::temp_dir().join(format!(
            "slot-wallpaper-migration-test-{}",std::process::id()));
        std::fs::create_dir_all(root.join("Wallpapers")).unwrap();
        std::fs::write(root.join("Wallpapers/user.png"),b"png").unwrap();
        std::fs::write(root.join("slot-konkr-settings.json"),
            br#"{"eject_save":false,"status_opt_in_v2":true}"#).unwrap();
        let s=Settings::load(&root);
        assert_eq!(s.wallpaper,WallpaperPick::File("user.png".into()));
        assert!(!s.eject_save);
        let mut settings=s.clone();
        settings.wallpaper=WallpaperPick::None;
        settings.save(&root).unwrap();
        assert_eq!(Settings::load(&root).wallpaper,WallpaperPick::None);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn neo_geo_system_and_region_step_and_old_files_load_with_auto() {
        let mut s=Settings::default();
        assert_eq!((s.neogeo_system,s.neogeo_region),(NeoGeoSystem::Auto,NeoGeoRegion::Auto));
        for _ in 0..4 { s.change(106,true); s.change(107,false); }
        assert_eq!((s.neogeo_system,s.neogeo_region),(NeoGeoSystem::Auto,NeoGeoRegion::Auto));
        s.change(106,true); s.change(107,false);
        assert_eq!((s.neogeo_system,s.neogeo_region),(NeoGeoSystem::Aes,NeoGeoRegion::Europe));
        let mut v=serde_json::to_value(&s).unwrap();
        assert_eq!(v["neogeo_system"],"aes");
        v.as_object_mut().unwrap().remove("neogeo_system");
        v.as_object_mut().unwrap().remove("neogeo_region");
        let old:Settings=serde_json::from_value(v).unwrap();
        assert_eq!((old.neogeo_system,old.neogeo_region),(NeoGeoSystem::Auto,NeoGeoRegion::Auto));
    }
    #[test]
    fn band_colour_steps_round_and_old_settings_load_with_the_default() {
        let mut c=BandColour::Default;
        for _ in 0..BandColour::ALL.len() { c=c.step(true); }
        assert_eq!(c,BandColour::Default);
        assert_eq!(BandColour::Default.step(false),BandColour::Custom);
        assert_eq!(BandColour::Black.step(true),BandColour::Custom);
        assert!(BandColour::Default.rgb().is_none());
        assert!(BandColour::ALL[1..10].iter().all(|c|c.rgb().is_some()));
        assert!(BandColour::Custom.rgb().is_none());
        let mut v=serde_json::to_value(Settings::default()).unwrap();
        v.as_object_mut().unwrap().remove("band_colour");
        let s:Settings=serde_json::from_value(v).unwrap();
        assert_eq!(s.band_colour,BandColour::Default);
    }
    #[test]
    fn hex_colours_parse_in_every_accepted_spelling() {
        assert_eq!(parse_hex_colour("#1A2B3C"),Ok([0x1a,0x2b,0x3c]));
        assert_eq!(parse_hex_colour("1a2b3c"),Ok([0x1a,0x2b,0x3c]));
        assert_eq!(parse_hex_colour("  #FfA500 "),Ok([0xff,0xa5,0x00]));
        assert_eq!(parse_hex_colour("#fa0"),Ok([0xff,0xaa,0x00]));
        assert_eq!(parse_hex_colour("FFF"),Ok([255,255,255]));
        assert_eq!(parse_hex_colour("#000"),Ok([0,0,0]));
        assert_eq!(format_hex_colour([0x0a,0xbc,0xde]),"#0ABCDE");
        assert_eq!(parse_hex_colour(&format_hex_colour([1,2,3])),Ok([1,2,3]));
    }
    #[test]
    fn bad_hex_colours_are_refused_with_a_message() {
        for bad in ["","#","  ","#12","#1234","#12345","#1234567","#GGGGGG","12 456","##123","#12345é","0x1a2b3c"] {
            let e=parse_hex_colour(bad);
            assert!(e.is_err(),"{bad:?} should be refused");
            assert!(!e.unwrap_err().is_empty());
        }
        assert!(parse_hex_colour("#12G").unwrap_err().contains("0-9"));
        assert!(parse_hex_colour("#1234").unwrap_err().contains("3 or 6"));
    }
    #[test]
    fn custom_band_colour_round_trips_and_default_files_are_unchanged() {
        let plain=serde_json::to_value(Settings::default()).unwrap();
        assert!(plain.get("band_hex").is_none(),"an unset custom colour is not written");
        assert_eq!(Settings::default().band_rgb(),None);
        let mut s=Settings::default();
        s.band_colour=BandColour::Custom;
        assert_eq!(s.band_rgb(),None,"Custom with no colour entered leaves the bars alone");
        s.band_hex=Some([0x12,0x34,0x56]);
        assert_eq!(s.band_rgb(),Some([0x12,0x34,0x56]));
        let back:Settings=serde_json::from_str(&serde_json::to_string(&s).unwrap()).unwrap();
        assert_eq!((back.band_colour,back.band_hex),(BandColour::Custom,Some([0x12,0x34,0x56])));
        // A named colour wins over a remembered custom one.
        s.band_colour=BandColour::Red;
        assert_eq!(s.band_rgb(),BandColour::Red.rgb());
        // An old file has neither field and loads unchanged.
        let mut v=plain;
        v.as_object_mut().unwrap().remove("band_colour");
        let old:Settings=serde_json::from_value(v).unwrap();
        assert_eq!((old.band_colour,old.band_hex),(BandColour::Default,None));
    }
    #[test]
    fn official_wallpaper_tint_alpha_and_theme_toggle_are_exact() {
        assert_eq!(WallpaperTint::ALL.map(WallpaperTint::alpha),
            [0.0,0.25,0.45,0.65]);
        assert_eq!(Appearance::Dark.toggle(),Appearance::Light);
        assert_eq!(Appearance::Light.toggle(),Appearance::Original);
        assert_eq!(Appearance::Original.toggle(),Appearance::Dark);
    }

    #[test]
    fn mgba_cable_preserves_bounded_debt_while_peer_frame_is_missing() {
        let frame = 1.0 / 59.7275;
        let mut debt = frame_debt_mgba_cable(0.0, frame, frame);
        assert!((debt - frame).abs() < 1e-9);
        // A missing peer input blocks the real frame: do not consume debt.
        debt = frame_debt_mgba_cable(debt, frame, frame);
        assert!((debt - 2.0 * frame).abs() < 1e-9);
        debt = frame_debt_mgba_cable(debt, 0.20, frame);
        assert!((debt - 2.5 * frame).abs() < 1e-9);
        // Represent TWO successful lockstep frames, only after peer data.
        for _ in 0..2 { debt -= frame; }
        assert!((debt - 0.5 * frame).abs() < 1e-9);
        assert_eq!(frame_debt_mgba_cable(0.0, -1.0, frame), 0.0);
    }

    #[test]
    fn mgba_cable_keeps_more_debt_than_wall_clock_pacing() {
        let frame = 1.0 / 59.7275;
        let linked = frame_debt_mgba_cable(0.0, 0.1, frame);
        assert!((linked - 2.5 * frame).abs() < 1e-9);
        assert!((frame_debt(0.0, 0.05, 1.0, false) - 0.05).abs() < 1e-9);
        assert!((frame_debt(0.0, 0.5, 1.0, false) - 0.10).abs() < 1e-9);
        assert!((frame_debt(0.0, 0.35, 2.0, true) - 0.40).abs() < 1e-9);
    }

    #[test]
    fn ra_clock_keeps_a_bounded_four_frame_backlog() {
        let p = 1.0 / 59.7275;
        assert!((frame_debt_ra_clock(0.0, 3.0 * p, 1.0, p) - 3.0 * p).abs() < 1e-9);
        assert_eq!(frame_debt_ra_clock(0.0, 10.0, 1.0, p), 4.0 * p);
        assert_eq!(frame_debt_ra_clock(0.0, -1.0, 1.0, p), 0.0);
    }

    #[test]
    fn frame_pacing_is_native_or_responsive_and_old_modes_become_native() {
        let mut s = Settings::default();
        assert!(!s.responsive_loop);
        assert!(s.change(11, true));
        assert!(s.responsive_loop);
        assert!(s.change(11, false));
        assert!(!s.responsive_loop);
        assert!(s.change(11, false) && s.responsive_loop);
        let dir = std::env::temp_dir().join(format!("slot-konkr-pacing-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        for old in [r#"{"responsive_pacing":false}"#, r#"{"responsive_pacing":true}"#,
            r#"{"responsive_pacing":true,"display_sync_pacing":true}"#,
            r#"{"hybrid_pacing":true}"#, r#"{"retroarch_clock_pacing":true}"#,
            r#"{"retroarch_sync_pacing":false,"responsive_loop":true}"#] {
            fs::write(dir.join(NAME), old).unwrap();
            assert!(!Settings::load(&dir).responsive_loop, "{old}");
        }
        fs::write(dir.join(NAME), r#"{"retroarch_sync_pacing":true,"responsive_loop":true}"#)
            .unwrap();
        assert!(Settings::load(&dir).responsive_loop);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn fresh_install_configuration_matches_all_seven_settings_screenshots() {
        let s=Settings::first_install_defaults();
        use slot_store::Platform::{Gba,Gbc,Gb};
        // GENERAL / WALLPAPER / INTERFACE
        // Andrew's set (2026-11-27): OLED Black, Wi-Fi and Bluetooth on
        // the bar with the clock and battery at the bottom.
        assert_eq!(s.wallpaper,WallpaperPick::Black);
        assert_eq!(s.appearance,Appearance::Dark);
        assert_eq!(s.wallpaper_tint,WallpaperTint::Off);
        assert!(!s.show_recents && !s.show_titles);
        assert!(!s.clock_on_top);
        assert!(s.show_wifi && s.show_bluetooth && !s.show_integrations);
        // SCREEN: Grid v2 + GBA colour; Dot Matrix (Color) with Pixel
        // Transparency on the Game Boys, Color Correction on both, Original Ratio.
        assert_eq!(s.shader_for(Gba),Shader::LcdGridV2Gba);
        assert_eq!(s.shader_for(Gbc),Shader::DotMatrixColor);
        assert_eq!(s.shader_for(Gb),Shader::DotMatrix);
        assert!(!s.colour_for(Gba) && s.colour_for(Gbc) && s.colour_for(Gb));
        assert_eq!(s.lcd_effect_for(Gba),LcdEffect::Off);
        assert_eq!(s.lcd_effect_for(Gbc),LcdEffect::Transparency);
        assert_eq!(s.lcd_effect_for(Gb),LcdEffect::Transparency);
        // GBA's classic Watomsk frame is shown only off the KONKR.
        assert_eq!(s.bezel_gba,Bezel::GbaClassic);
        // GB/GBC: Watomsk's frames where the screen has room (2026-11-04).
        assert_eq!(s.bezel_gbc,Bezel::Color);
        assert_eq!(s.bezel_gb,Bezel::Gb);
        assert_eq!((s.bezel_nes,s.bezel_snes,s.bezel_md),
            (Bezel::Nes,Bezel::Snes,Bezel::GenesisClassic));
        assert!(s.gb_palettes);
        assert_eq!(s.palette_label(),"TWB64 Game.com");
        // GAMEPLAY: Fast Forward 3x, Rewind 3x, X/Y Buttons A/B.
        assert_eq!(s.ff_speed,3);
        assert!(s.rewind);
        assert_eq!(s.rewind_speed,3);
        assert!(!s.turbo);
        assert!(!s.ff_sound && s.rumble && s.eject_save);
        // TIME: 24 HR clock.
        assert_eq!(s.time_format,TimeFormat::TwentyFourHour);
        // EMULATION: Frame Pacing NATIVE.
        assert!(!s.show_fps);
        assert!(!s.responsive_loop);
        assert_eq!(s.run_ahead_frames,1);
    }
    #[test]
    fn reset_to_fresh_install_starts_over_but_keeps_the_orientation() {
        use slot_store::Platform;
        let root=std::env::temp_dir().join(format!("slot-reset-fresh-{}", std::process::id()));
        let _=fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let mut mine=Settings::first_install_defaults();
        mine.run_ahead_frames=0;
        mine.shader_gba=Shader::Off;
        mine.clock_on_top=true;
        let upright=mine.orientation;
        mine.save(&root).unwrap();
        slot_store::write_default_core(&root, Platform::Gbc, slot_store::Core::Mgba).unwrap();
        slot_store::write_default_core(&root, Platform::Nes, slot_store::Core::Nestopia).unwrap();
        crate::video_mode::write_system_mode(&root, Platform::Gb,
            crate::video_mode::VideoMode::Stretch).unwrap();
        let fresh=Settings::reset_to_fresh_install(&root, Device::KONKR, &mine).unwrap();
        assert_eq!(fresh.run_ahead_frames,1);
        assert_eq!(fresh.shader_gba,Shader::LcdGridV2Gba);
        assert!(!fresh.clock_on_top);
        assert_eq!(fresh.orientation,upright);
        // Saved: the restart loads the same.
        assert_eq!(Settings::load_for_device(&root, Device::KONKR).run_ahead_frames,1);
        assert_eq!(slot_store::default_core(&root, Platform::Gbc), slot_store::Core::Gambatte);
        assert_eq!(slot_store::ini::value(&root, slot_store::DEFAULT_CORE_FILE,
            slot_store::default_key(Platform::Nes)), None);
        assert_eq!(crate::video_mode::system_mode(&root, Platform::Gb, (960, 640)),
            crate::video_mode::VideoMode::Aspect);
        let _=fs::remove_dir_all(&root);
    }
    #[test]
    fn a_fresh_install_seeds_gambatte_and_original_ratio_for_the_game_boys() {
        use slot_store::Platform;
        let root=std::env::temp_dir().join(format!("slot-fresh-seed-{}", std::process::id()));
        let _=fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        assert!(Settings::is_fresh(&root));
        // A GB choice of his own is kept; the GBC gets the fresh-install set.
        crate::video_mode::write_system_mode(&root, Platform::Gb,
            crate::video_mode::VideoMode::Stretch).unwrap();
        Settings::seed_fresh_install(&root);
        for platform in [Platform::Gb, Platform::Gbc] {
            assert_eq!(slot_store::default_core(&root, platform), slot_store::Core::Gambatte);
        }
        assert_eq!(crate::video_mode::system_mode(&root, Platform::Gbc, (960, 640)),
            crate::video_mode::VideoMode::Aspect);
        assert_eq!(crate::video_mode::system_mode(&root, Platform::Gb, (960, 640)),
            crate::video_mode::VideoMode::Stretch);
        // The personal build's seeded wallpaper is the one shown.
        fs::create_dir_all(root.join("Wallpapers")).unwrap();
        fs::write(root.join("Wallpapers/user.png"), b"png").unwrap();
        assert_eq!(Settings::load_for_device(&root, Device::KONKR).wallpaper,
            WallpaperPick::File("user.png".into()));
        let _=fs::remove_dir_all(&root);
    }
    #[test]
    fn gb_and_gbc_overlays_left_off_move_to_watomsk_once() {
        let root=std::env::temp_dir().join(format!("slot-gb-watomsk-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let old=Settings { bezel_gb: Bezel::None, bezel_gbc: Bezel::None, bezel_gba: Bezel::None,
            ..Settings::default() };
        old.save(&root).unwrap();
        let mut s=Settings::load_for_device(&root, Device::KONKR);
        assert_eq!((s.bezel_gb, s.bezel_gbc), (Bezel::Gb, Bezel::Color));
        assert_eq!(s.bezel_gba, Bezel::None, "GBA keeps its choice");
        // Turned OFF again afterwards: kept.
        s.bezel_gb=Bezel::None;
        s.save(&root).unwrap();
        assert_eq!(Settings::load_for_device(&root, Device::KONKR).bezel_gb, Bezel::None);
        // The slot. bezel someone picked is kept too.
        let picked=Settings { bezel_gb: Bezel::Default, ..Settings::default() };
        picked.save(&root).unwrap();
        assert_eq!(Settings::load_for_device(&root, Device::KONKR).bezel_gb, Bezel::Default);
        let _=std::fs::remove_dir_all(&root);
    }
    #[test]
    fn every_screen_starts_with_lcd3x_on_a_fresh_install() {
        let konkr=Settings::first_install_defaults_for_device(Device::KONKR);
        // Every system's bezel on, the KONKR's 3:2 too (Andrew, 2026-11-27).
        assert_eq!(konkr, Settings::first_install_defaults());
        let other=Settings::first_install_defaults_for_device(
            Device { konkr: false, retroid_pocket_classic: false, three_two: false });
        assert_eq!((other.shader_gba, other.shader_gb, other.shader_gbc),
            (Shader::LcdGridV2Gba, Shader::DotMatrix, Shader::DotMatrixColor));
        assert!(other.responsive_loop, "RESPONSIVE everywhere but on the KONKR");
        assert!(Settings::first_install_defaults_for_device(Device::RPC).responsive_loop);
        assert!(!konkr.responsive_loop, "the KONKR keeps NATIVE");
    }
    #[test]
    fn responsive_by_default_but_native_on_the_konkr_preserving_saved_pacing() {
        let root=std::env::temp_dir().join(format!(
            "slot-rpc-responsive-default-{}-{}", std::process::id(),
            std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
                .unwrap().as_nanos()));
        fs::create_dir_all(&root).unwrap();
        assert!(Settings::load_for_device(&root, Device::RPC).responsive_loop);
        assert!(!Settings::load_for_device(&root, Device::KONKR).responsive_loop);
        assert!(!Settings::first_install_defaults_for_device(Device::KONKR).responsive_loop);
        assert!(Settings::first_install_defaults_for_device(Device::RPC).responsive_loop);
        assert!(!root.join(NAME).exists(), "defaults must never auto-save");
        let mut native=Settings::first_install_defaults_for_device(Device::RPC);
        native.responsive_loop=false;
        native.save(&root).unwrap();
        assert!(!Settings::load_for_device(&root, Device::RPC).responsive_loop,
            "a user's explicit persisted NATIVE choice must survive");
        native.responsive_loop=true;
        native.save(&root).unwrap();
        assert!(Settings::load_for_device(&root, Device::RPC).responsive_loop);
        assert!(Settings::load_for_device(&root, Device::KONKR).responsive_loop,
            "a saved RESPONSIVE choice must also survive other models");
        fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn missing_settings_file_gets_new_defaults_but_existing_json_is_untouched() {
        let root=std::env::temp_dir().join(format!(
            "slot-konkr-first-install-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
        std::fs::create_dir_all(&root).unwrap();
        let fresh=Settings::load(&root);
        assert_eq!(fresh,Settings::first_install_defaults_for_device(Device::KONKR));
        assert!(!root.join(NAME).exists(), "loading must not write settings");
        // Saved existing settings MUST survive upgrading from 0.2.0.
        let mut customised=fresh.clone();
        customised.shader_gba=Shader::Dot;
        customised.shader_gbc=Shader::Grid;
        customised.shader_gb=Shader::Simpletex;
        customised.wallpaper=WallpaperPick::Default;
        customised.responsive_loop=true;
        customised.run_ahead_frames=0;
        customised.show_recents=true;
        customised.show_wifi=true;
        customised.save(&root).unwrap();
        assert_eq!(Settings::load(&root),customised);
        // An older *partial* JSON must use old missing-field values, not
        // freshly introduced LCD3x/Display Sync/Run-Ahead preferences.
        std::fs::write(root.join(NAME),r#"{"ff_speed":4,"show_titles":true}"#).unwrap();
        let previous=Settings::load(&root);
        assert_eq!(previous.ff_speed,4);
        assert!(previous.show_titles);
        assert_eq!(previous.shader_gba,Shader::Off);
        assert_eq!(previous.shader_gb,Shader::Off);
        assert_eq!(previous.shader_gbc,Shader::Off);
        assert_eq!(previous.wallpaper,WallpaperPick::Default);
        assert!(!previous.responsive_loop);
        assert_eq!(previous.run_ahead_frames,0);
        std::fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn defaults_preserve_dev13() {
        let s = Settings::default();
        assert_eq!(s.ff_speed, 2);
        assert!(s.ff_sound && s.rumble && s.rewind && s.turbo && s.eject_save);
        assert!(!s.gb_palettes);
        assert_eq!(s.shader_gba, Shader::Off);
    }
    #[test]
    fn gba_has_ten_unique_serde_roundtripping_presets_plus_off() {
        assert_eq!(Shader::GBA.len(),11);
        assert_eq!(Shader::GB.len(),9);
        for shader in Shader::GBA {
            assert_eq!(Shader::GBA.iter().filter(|s| **s == shader).count(),1);
            let json=serde_json::to_string(&shader).unwrap();
            assert_eq!(serde_json::from_str::<Shader>(&json).unwrap(),shader);
            assert_eq!(shader.core_colour(true), !shader.includes_gba_color());
        }
        // Simpletex on the GBA has no GBA Color of its own since 2.2.1.
        assert!(Shader::SimpletexGba.core_colour(true));
        assert!(!Shader::LcdGridV2Gba.core_colour(true));
        assert!(Shader::Dot.core_colour(true));
    }
    /// Serialises the tests that flip the process-wide KOKO_AVAILABLE flag.
    pub(crate) static KOKO_FLAG_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
    #[test]
    fn shader_settings_step_from_the_presets_value_and_back() {
        use super::koko_step;
        let step = |c, right| koko_step(c, 0.9, 0.0, 2.0, 0.1, right);
        assert_eq!(step(None, true), Some(1.0));
        assert_eq!(step(Some(1.0), false), None, "back on the preset's value");
        assert_eq!(step(None, false), Some(0.8));
        // Twenty steps up stop at the end, and the way back passes the preset.
        let mut v = None;
        for _ in 0..20 { v = step(v, true); }
        assert_eq!(v, Some(2.0));
        assert_eq!(step(v, true), Some(2.0));
        let mut back = 0;
        while v.is_some() { v = step(v, false); back += 1; assert!(back < 30); }
        assert_eq!(back, 11);
        // A preset between the grid lines of the range is still reachable.
        let odd = |c, right| koko_step(c, 0.056, 0.01, 1.0, 0.01, right);
        assert_eq!(odd(odd(None, true), false), None);
        assert_eq!(koko_step(Some(0.01), 0.056, 0.01, 1.0, 0.01, false), Some(0.01));
        assert_eq!(odd(Some(0.01), true), Some(0.016));
        // A preset at an end of the range.
        assert_eq!(koko_step(None, 0.0, 0.0, 1.0, 1.0, false), None);
    }

    #[test]
    fn shader_settings_round_trip_per_system() {
        use slot_store::Platform;
        let dir = std::env::temp_dir().join(format!("slot-koko-params-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let mut s = Settings::default();
        assert!(!serde_json::to_string(&s).unwrap().contains("koko_params"));
        s.set_koko_param(Platform::Snes, "SATURATION", Some(1.2));
        s.set_koko_param(Platform::Snes, "DO_VIGNETTE", Some(0.0));
        s.set_koko_param(Platform::Md, "NOT_ON_THE_PAGE", Some(3.0));
        s.save(&dir).unwrap();
        let read = Settings::load(&dir);
        assert_eq!(read.koko_page_params(Platform::Snes),
            [("DO_VIGNETTE".to_string(), 0.0), ("SATURATION".to_string(), 1.2)]);
        assert!(read.koko_page_params(Platform::Md).is_empty());
        assert!(read.koko_page_params(Platform::Nes).is_empty());
        s.set_koko_param(Platform::Snes, "SATURATION", None);
        s.set_koko_param(Platform::Snes, "DO_VIGNETTE", None);
        assert!(!s.koko_params.contains_key("snes"));
        std::fs::remove_dir_all(&dir).unwrap();
    }

    /// Every row of the page exists in the real bundle (KOKO_BUNDLE only).
    #[test]
    fn the_page_names_the_bundles_parameters() {
        let Ok(root) = std::env::var("KOKO_BUNDLE") else { return };
        let params = slot_gfx::koko_params(std::path::Path::new(&root)).unwrap();
        for id in super::KOKO_PAGE_IDS {
            assert!(params.iter().any(|p| p.id == id), "{id}");
        }
    }

    pub(crate) fn with_koko_available<R>(on: bool, f: impl FnOnce() -> R) -> R {
        let _g = KOKO_FLAG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let before = KOKO_AVAILABLE.swap(on, std::sync::atomic::Ordering::Relaxed);
        let out = f();
        KOKO_AVAILABLE.store(before, std::sync::atomic::Ordering::Relaxed);
        out
    }
    #[test]
    fn custom_is_last_in_home_and_round_trips() {
        assert_eq!(Shader::HOME.last(), Some(&Shader::Custom));
        for list in [&Shader::GBA[..], &Shader::GB[..], &Shader::GBC[..], &Shader::DMG[..], &Shader::LCD[..]] {
            assert!(!list.contains(&Shader::Custom));
        }
        assert_eq!(Shader::Custom.effect(), ScreenEffect::None);
        assert!(!Shader::Custom.bends() && !Shader::Custom.has_settings()
            && !Shader::Custom.includes_gba_color());
        assert_eq!(serde_json::to_string(&Shader::Custom).unwrap(), "\"custom\"");
        let mut s = Settings::default();
        s.set_shader_for(slot_store::Platform::Snes, Shader::Custom);
        let back: Settings = serde_json::from_str(&serde_json::to_string(&s).unwrap()).unwrap();
        assert_eq!(back.shader_for(slot_store::Platform::Snes), Shader::Custom);
        // Every home shader key reaches Custom as the step after XbrLv2.
        with_koko_available(true, || {
            let snes = slot_store::Platform::Snes;
            let mut s = Settings { shader_snes: Shader::XbrLv2, ..Settings::default() };
            assert!(s.change(48, true));
            assert_eq!(s.shader_for(snes), Shader::Custom);
            assert_eq!(s.shader_snes, Shader::XbrLv2, "the builtin stays under Custom");
            assert!(s.change(48, true));
            assert_eq!(s.shader_for(snes), Shader::Off);
            assert!(s.koko_custom.is_empty());
            assert!(s.change(48, false));
            assert_eq!(s.shader_for(snes), Shader::Custom);
        });
    }
    #[test]
    fn custom_is_skipped_without_koko() {
        with_koko_available(false, || {
            for key in [47usize, 48, 49, 70, 73, 103] {
                let mut s = Settings::default();
                for _ in 0..40 {
                    s.change(key, true);
                    let v = match key { 47 => s.shader_nes, 48 => s.shader_snes, 49 => s.shader_md,
                        70 => s.shader_psx, 73 => s.shader_tgcd, _ => s.shader_neogeo };
                    assert_ne!(v, Shader::Custom, "key {key} right");
                    assert!(s.koko_custom.is_empty());
                }
                for _ in 0..40 {
                    s.change(key, false);
                    let v = match key { 47 => s.shader_nes, 48 => s.shader_snes, 49 => s.shader_md,
                        70 => s.shader_psx, 73 => s.shader_tgcd, _ => s.shader_neogeo };
                    assert_ne!(v, Shader::Custom, "key {key} left");
                }
            }
        });
    }
    #[test]
    fn koko_presets_round_trip() {
        use slot_store::Platform as P;
        let mut s = Settings::default();
        assert_eq!(s.koko_preset_for(P::Snes), None);
        s.set_koko_preset_for(P::Snes, "slotmask");
        s.set_koko_preset_for(P::Fds, "bare");
        assert_eq!(s.koko_preset_for(P::Nes), Some("bare"), "NES and FDS share one entry");
        assert_eq!(koko_key(P::Gba), None);
        s.set_koko_preset_for(P::Gba, "x");
        assert!(!s.koko_presets.values().any(|v| v == "x"));
        let back: Settings = serde_json::from_str(&serde_json::to_string(&s).unwrap()).unwrap();
        assert_eq!(back.koko_preset_for(P::Snes), Some("slotmask"));
        assert_eq!(back.koko_presets, s.koko_presets);
    }
    const HOME_KEYS: [(slot_store::Platform, &str); 6] = {
        use slot_store::Platform as P;
        [(P::Nes, "shader_nes"), (P::Snes, "shader_snes"), (P::Md, "shader_md"),
         (P::Psx, "shader_psx"), (P::Tgcd, "shader_tgcd"), (P::NeoGeo, "shader_neogeo")]
    };
    fn all_custom() -> Settings {
        let mut s = Settings::default();
        s.shader_snes = Shader::CrtPi;
        for (p, _) in HOME_KEYS { s.set_shader_for(p, Shader::Custom); }
        s
    }
    #[test]
    fn custom_never_written_into_shader_fields() {
        let s = all_custom();
        let json: serde_json::Value = serde_json::to_value(&s).unwrap();
        for (_, field) in HOME_KEYS {
            assert_ne!(json[field], "custom", "{field}");
        }
        assert_eq!(json["shader_snes"], "crtpi", "the last builtin is kept");
        assert_eq!(json["koko_custom"].as_array().unwrap().len(), 6);
        assert!(!serde_json::to_string(&s).unwrap().contains("\"custom\""));
        // save() writes the same, and the file round-trips with Custom on.
        let dir = tempfile::tempdir().unwrap();
        s.save(dir.path()).unwrap();
        let text = fs::read_to_string(dir.path().join(NAME)).unwrap();
        assert!(!text.contains("\"custom\""), "{text}");
        let back = Settings::load(dir.path());
        for (p, _) in HOME_KEYS { assert_eq!(back.shader_for(p), Shader::Custom); }
        assert_eq!(back.shader_snes, Shader::CrtPi);
        // Off Custom the file has no koko_custom at all.
        assert!(serde_json::to_value(Settings::default()).unwrap().get("koko_custom").is_none());
    }
    #[test]
    fn an_older_loader_reads_a_custom_settings_file() {
        // The shader enum of a build before Custom: every shader_<sys> value
        // must be one it knows (a variant list taken from the shared enum
        // minus Custom).
        let json: serde_json::Value = serde_json::to_value(all_custom()).unwrap();
        for (_, field) in HOME_KEYS {
            let v: Shader = serde_json::from_value(json[field].clone()).unwrap();
            assert_ne!(v, Shader::Custom, "{field}");
            assert!(Shader::HOME.contains(&v) && v != Shader::Custom);
        }
        // An older build also ignores the unknown koko_custom field and
        // loads the file in full: no field is dropped.
        let base = Settings::default();
        let bytes = serde_json::to_vec(&json).unwrap();
        let (_, dropped) = lenient_from_slice::<Settings>(&bytes, &base).unwrap();
        assert!(dropped.is_empty(), "{dropped:?}");
        // Simulate the old struct: strip the new field, still valid.
        let mut old = json.clone();
        old.as_object_mut().unwrap().remove("koko_custom");
        let s: Settings = serde_json::from_value(old).unwrap();
        assert_eq!(s.shader_snes, Shader::CrtPi);
        assert!(s.koko_custom.is_empty());
    }
    #[test]
    fn stray_custom_string_migrates() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join(NAME),
            r#"{"shader_snes":"custom","shader_psx":"custom","shader_md":"crt1tap","ff_speed":3}"#).unwrap();
        let s = Settings::load(dir.path());
        use slot_store::Platform as P;
        assert_eq!(s.shader_for(P::Snes), Shader::Custom);
        assert_eq!(s.shader_snes, Shader::ZfastCrt, "default builtin");
        assert_eq!(s.shader_for(P::Psx), Shader::Custom);
        assert_eq!(s.shader_psx, Shader::Off);
        assert_eq!(s.shader_for(P::Md), Shader::Crt1tap);
        assert_eq!(s.ff_speed, 3);
        // Stepping off restores a builtin and clears the flag.
        let mut s = s;
        with_koko_available(true, || { s.change(48, true); });
        assert_eq!(s.shader_for(P::Snes), Shader::Off);
        s.save(dir.path()).unwrap();
        assert!(!fs::read_to_string(dir.path().join(NAME)).unwrap().contains("\"custom\""));
    }
    #[test]
    fn an_older_settings_file_loads_without_koko_presets() {
        let s: Settings = serde_json::from_str(r#"{"shader_snes":"crtpi","ff_speed":3}"#).unwrap();
        assert!(s.koko_presets.is_empty());
        assert_eq!(s.shader_snes, Shader::CrtPi);
    }
    #[test]
    fn gba_simpletex_players_get_color_correction_once() {
        let dir=std::env::temp_dir().join(format!(
            "slot-simpletex-gba-colour-{}",std::process::id()));
        let _=fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join(NAME),
            r#"{"shader_gba":"simpletexgba","colour_correction_gba":false}"#).unwrap();
        let mut s=Settings::load(&dir);
        assert_eq!(s.shader_gba,Shader::SimpletexGba);
        assert!(s.colour_correction_gba && s.simpletex_gba_colour);
        // A later OFF is kept.
        s.colour_correction_gba=false;
        s.save(&dir).unwrap();
        assert!(!Settings::load(&dir).colour_correction_gba);
        // Another shader keeps the player's choice.
        fs::write(dir.join(NAME),
            r#"{"shader_gba":"lcd3x","colour_correction_gba":false}"#).unwrap();
        assert!(!Settings::load(&dir).colour_correction_gba);
        fs::remove_dir_all(&dir).unwrap();
    }
    #[test]
    fn the_curvature_row_shows_for_every_shader_the_gpu_bends() {
        // shaders.rs bends modes 14..=17 and 26..=28 (u_curve).
        for shader in Shader::HOME {
            let mode = shader.effect().mode();
            let gpu = (13.5..17.5).contains(&mode) || mode > 26.5;
            assert_eq!(shader.bends(), gpu, "{shader:?}");
        }
    }
    #[test]
    fn new_shaders_lcd_effects_and_dither_blending_roundtrip() {
        assert_eq!(Shader::HOME.len(), 16);
        assert!(Shader::DMG.contains(&Shader::DotMatrix) && !Shader::GB.contains(&Shader::DotMatrix));
        assert!(Shader::GBC.contains(&Shader::DotMatrixColor) && !Shader::DMG.contains(&Shader::DotMatrixColor)
            && !Shader::GBA.contains(&Shader::DotMatrixColor));
        let mut s = Settings::default();
        assert_eq!(s.lcd_effect_for(slot_store::Platform::Gb), LcdEffect::Off);
        assert!(s.change(68, true) && s.lcd_effect_gb == LcdEffect::Transparency);
        assert!(s.change(66, false) && s.lcd_effect_gba == LcdEffect::Sunlight);
        assert!(s.change(69, true) && s.dither_blend_md);
        s.shader_md = Shader::XbrLv2;
        s.shader_gb = Shader::DotMatrix;
        let json = serde_json::to_string(&s).unwrap();
        assert!(json.contains("\"xbrlv2\"") && json.contains("\"dotmatrix\"") && json.contains("\"sunlight\""));
        assert_eq!(serde_json::from_str::<Settings>(&json).unwrap(), s);
        // Older settings files have none of these.
        let old: Settings = serde_json::from_str(r#"{"shader_md":"zfastcrt"}"#).unwrap();
        assert_eq!((old.lcd_effect_gbc, old.dither_blend_md), (LcdEffect::Off, false));
        assert_eq!(Settings::look_key(slot_store::Platform::Nes), None);
    }
    #[test]
    fn neo_geo_pocket_and_wonderswan_bezels_are_their_own() {
        use slot_store::Platform;
        use slot_ui::own_overlay::Design;
        assert_eq!(Bezel::list(Platform::Ngp), &[Bezel::None, Bezel::NgpAuto, Bezel::Ngp, Bezel::NgpColor]);
        assert_eq!(Bezel::list(Platform::Ws), &[Bezel::None, Bezel::WsAuto, Bezel::Ws, Bezel::WsColor]);
        // New keys after the WonderSwan's Audio Filter (121), one per system.
        assert_eq!((BEZEL_NGP_KEY, BEZEL_WS_KEY), (122, 123));
        assert_eq!(Settings::bezel_key(Platform::Ngp), BEZEL_NGP_KEY);
        assert_eq!(Settings::bezel_key(Platform::Ws), BEZEL_WS_KEY);
        let mut s = Settings::default();
        assert_eq!((s.bezel_ngp, s.bezel_ws), (Bezel::NgpAuto, Bezel::WsAuto));
        assert_eq!(Settings::first_install_defaults().bezel_ngp, Bezel::NgpAuto);
        assert!(s.change(BEZEL_NGP_KEY, true) && s.bezel_ngp == Bezel::Ngp && s.bezel_ws == Bezel::WsAuto);
        assert!(s.change(BEZEL_WS_KEY, false) && s.bezel_ws == Bezel::None && s.bezel_ngp == Bezel::Ngp);
        assert!(s.change(BEZEL_WS_KEY, false) && s.bezel_ws == Bezel::WsColor);
        // Saved under upstream 3.0's names; none is a Watomsk design.
        let json = serde_json::to_string(&s).unwrap();
        assert!(json.contains(r#""bezel_ngp":"ngp""#) && json.contains(r#""bezel_ws":"ws_color""#), "{json}");
        assert_eq!(serde_json::from_str::<Settings>(&json).unwrap(), s);
        for bezel in Bezel::NGP.into_iter().chain(Bezel::WS).skip(1) {
            assert!(bezel.watomsk().is_none(), "{bezel:?}");
        }
        // AUTO follows the game; the plain and Color choices don't.
        assert_eq!(Bezel::NgpAuto.own(true), Some(Design::NeoGeoPocketColor));
        assert_eq!(Bezel::NgpAuto.own(false), Some(Design::NeoGeoPocket));
        assert_eq!(Bezel::WsAuto.own(true), Some(Design::WonderSwanColor));
        assert_eq!(Bezel::WsColor.own(false), Some(Design::WonderSwanColor));
        assert_eq!(Bezel::Ws.own(true), Some(Design::WonderSwan));
        assert_eq!(Bezel::NgpAuto.resolve(true), Bezel::NgpColor);
        assert_eq!(Bezel::WsAuto.resolve(false), Bezel::Ws);
        assert_eq!(Bezel::Nes.resolve(true), Bezel::Nes);
        assert_eq!(Bezel::NeoGeo.own(true), None);
        assert_eq!(Bezel::None.own(true), None);
    }
    #[test]
    fn neo_geo_pocket_and_wonderswan_settings_start_as_upstream_and_are_their_own() {
        use slot_store::{Core, Platform};
        // Old settings files have none of these: LCD3x, the WonderSwan's
        // Frame Blending on, every option at the core's own default.
        let old: Settings = serde_json::from_str(r#"{"shader_md":"zfastcrt","bfi_systems":2}"#).unwrap();
        assert_eq!((old.shader_ngp, old.shader_ws), (Shader::Lcd3x, Shader::Lcd3x));
        assert_eq!((old.blending_ngp, old.blending_ws), (Blending::Off, Blending::Mix));
        assert_eq!((old.lcd_effect_ngp, old.lcd_effect_ws), (LcdEffect::Off, LcdEffect::Off));
        assert_eq!((old.ngp_language, old.ws_palette, old.ws_language, old.ws_audio_filter), (0, 0, 0, false));
        assert!(old.bfi_for(Platform::Gb) && !old.bfi_for(Platform::Ws));
        // The keys are new (the fork's own used up to 110) and distinct.
        let keys = [CORE_NGP_KEY, SHADER_NGP_KEY, SHADER_WS_KEY, BLENDING_NGP_KEY, BLENDING_WS_KEY,
            LCD_EFFECT_NGP_KEY, LCD_EFFECT_WS_KEY, NGP_LANGUAGE_KEY, WS_PALETTE_KEY, WS_LANGUAGE_KEY,
            WS_AUDIO_FILTER_KEY];
        assert_eq!(keys, std::array::from_fn(|i| 111 + i));
        assert_eq!(Settings::home_shader_key(Platform::Ngp), Some(SHADER_NGP_KEY));
        assert_eq!(Settings::home_shader_key(Platform::Ws), Some(SHADER_WS_KEY));
        assert_eq!(Settings::blending_key(Platform::Ngp), BLENDING_NGP_KEY);
        assert_eq!(Settings::blending_key(Platform::Ws), BLENDING_WS_KEY);
        assert_eq!(Settings::look_key(Platform::Ngp), Some(LCD_EFFECT_NGP_KEY));
        assert_eq!(Settings::lcd_effect_platform(LCD_EFFECT_WS_KEY), Some(Platform::Ws));
        // Each key changes only its own system.
        let mut s = Settings::default();
        assert!(s.change(SHADER_NGP_KEY, true) && s.shader_ngp != Shader::Lcd3x && s.shader_ws == Shader::Lcd3x);
        assert!(s.change(BLENDING_WS_KEY, true) && s.blending_ws == Blending::Ghosting && s.blending_ngp == Blending::Off);
        assert!(s.change(LCD_EFFECT_WS_KEY, true) && s.lcd_effect_ws == LcdEffect::Transparency
            && s.lcd_effect_ngp == LcdEffect::Off && s.lcd_effect_gb == LcdEffect::Off);
        assert!(s.change(WS_PALETTE_KEY, false) && usize::from(s.ws_palette) == WS_PALETTES.len() - 1);
        assert!(s.change(NGP_LANGUAGE_KEY, true) && s.ngp_language == 1 && s.ws_language == 0);
        assert!(s.change(WS_AUDIO_FILTER_KEY, true) && s.ws_audio_filter);
        for _ in 0..Shader::LCD.len() {
            assert!(Shader::LCD.contains(&s.shader_ngp));
            s.change(SHADER_NGP_KEY, true);
        }
        // slot.'s own overlays: AUTO first, each system its own.
        assert_eq!((old.bezel_ngp, old.bezel_ws), (Bezel::NgpAuto, Bezel::WsAuto));
        assert_eq!(s.bezel_for(Platform::Ws), Bezel::WsAuto);
        // Black Frame Insertion: the WonderSwan (index 16) has its own bit.
        s.set_bfi_for(Platform::Ws, true);
        assert!(s.bfi_for(Platform::Ws) && !s.bfi_for(Platform::Gba));
        let json = serde_json::to_string(&s).unwrap();
        assert_eq!(serde_json::from_str::<Settings>(&json).unwrap(), s);
        // The core options each choice sets.
        let value = |options: Vec<(&str, &str)>, key: &str| options.into_iter()
            .find(|(k, _)| *k == key).map(|(_, v)| v.to_owned());
        let extras = CoreExtras::of(&s);
        assert_eq!(value(extras.options(Platform::Ngp, Core::Neopop), "ngp_language").as_deref(), Some("japanese"));
        assert_eq!(value(extras.options(Platform::Ngp, Core::Race), "race_language").as_deref(), Some("japanese"));
        let ws = extras.options(Platform::Ws, Core::BeetleCygne);
        assert_eq!(value(ws.clone(), "wswan_mono_palette").as_deref(), Some("swancrystal"));
        assert_eq!(value(ws.clone(), "wswan_language").as_deref(), Some("english"));
        assert_eq!(value(ws, "wswan_sound_low_pass").as_deref(), Some("enabled"));
        let defaults = CoreExtras::of(&Settings::default());
        assert_eq!(value(defaults.options(Platform::Ws, Core::BeetleCygne), "wswan_mono_palette").as_deref(), Some("default"));
        assert_eq!(value(defaults.options(Platform::Ws, Core::BeetleCygne), "wswan_sound_low_pass").as_deref(), Some("disabled"));
        assert!(defaults.options(Platform::Gba, Core::Mgba).is_empty());
        assert!(defaults.options(Platform::Ngp, Core::BeetleCygne).is_empty());
    }

    #[test]
    fn gba_grid_v2_migration_keeps_original_gb_gbc() {
        let root=std::env::temp_dir().join(format!(
            "slot-gba-shader-migration-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join(NAME),
            r#"{"shader_gba":"grid","shader_gb":"grid","shader_gbc":"lcd3x"}"#).unwrap();
        let s=Settings::load(&root);
        assert_eq!(s.shader_gba,Shader::LcdGridV2);
        assert_eq!(s.shader_gb,Shader::Grid);
        assert_eq!(s.shader_gbc,Shader::Lcd3x);
        std::fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn rewind_speed_steps_and_legacy_upgrade_do_not_change_unrelated_options() {
        let old: Settings = serde_json::from_str(
            r#"{"rewind":true,"ff_speed":4,"shader_gba":"dot","colour_correction_gba":true}"#
        ).unwrap();
        assert_eq!(old.rewind_speed, 2, "match upstream pacing for old profiles");
        assert_eq!(rewind_step_seconds(1), 0.1);
        assert!((rewind_step_seconds(5) - 0.02).abs() < 1e-6);
        let mut s = old.clone();
        s.rewind = false;
        for (speed, rate) in [(1, 0.1_f32), (2, 0.05), (3, 1.0/30.0), (5, 0.02)] {
            s.change(6,true);
            assert!(s.rewind);
            assert_eq!(s.rewind_speed,speed);
            assert!((rewind_step_seconds(speed)-rate).abs()<1e-6);
        }
        assert_eq!(s.ff_speed,old.ff_speed);
        assert_eq!(s.shader_gba,old.shader_gba);
        assert_eq!(s.colour_correction_gba,old.colour_correction_gba);
        let json=serde_json::to_string(&s).unwrap();
        assert_eq!(serde_json::from_str::<Settings>(&json).unwrap(),s);
        let invalid: Settings=serde_json::from_str(r#"{"rewind_speed":255}"#).unwrap();
        assert_eq!(rewind_step_seconds(invalid.rewind_speed),0.05);
    }

    #[test]
    fn shader_color_pipeline_never_applies_mgba_correction_twice() {
        for shader in Shader::GBA {
            for wanted in [false,true] {
                let core=shader.core_colour(wanted);
                assert!(!(core && shader.includes_gba_color()));
                if !shader.includes_gba_color() { assert_eq!(core,wanted); }
            }
        }
        for shader in Shader::GB {
            assert!(!shader.includes_gba_color());
            assert!(shader.core_colour(true));
        }
    }

    #[test]
    fn screen_gameplay_original_choices_cycle() {
        let mut s = Settings::default();
        s.change(0, false); assert_eq!(s.shader_gba, Shader::Dot);
        s.change(1, false); assert_eq!(s.shader_gb, Shader::DotMatrix);
        // 2x wraps left to Off (original Slot 1.8.1), then back to 6x.
        s.change(4, false); assert_eq!(s.ff_speed, 0);
        s.change(4, false); assert_eq!(s.ff_speed, 6);
        s.change(4, true); assert_eq!(s.ff_speed, 0);
        s.change(4, true); assert_eq!(s.ff_speed, 2);
        for i in [2, 3, 5, 7, 8, 9] { assert!(s.change(i, true)); }
        for _ in 0..3 { assert!(s.change(6,true)); } // 2x -> 3x -> 5x -> OFF
        assert!(!s.change(16, true));
        assert!(!s.rewind && !s.turbo && !s.eject_save);
        assert!(s.change(10, true) && s.show_fps);
        assert!(s.change(11, true) && s.responsive_loop);
        assert!(s.change(12, true) && s.run_ahead_frames == 1);
    }
    #[test]
    fn fast_forward_off_survives_a_round_trip() {
        let mut s = Settings::default();
        s.ff_speed = 0;
        let json = serde_json::to_vec(&s).unwrap();
        let back: Settings = serde_json::from_slice(&json).unwrap();
        assert_eq!(back.ff_speed, 0);
    }
    #[test]
    fn dev13_json_migrates_without_wiping_preferences() {
        let s: Settings = serde_json::from_str(
            r#"{"ff_speed":4,"ff_sound":false,"colour_correction":true,"rumble":false}"#
        ).unwrap();
        assert_eq!(s.ff_speed, 4);
        assert!(!s.ff_sound && !s.rumble);
        assert!(s.rewind && s.turbo && s.eject_save);
        assert!(!s.show_fps && !s.responsive_loop);
        assert_eq!(s.run_ahead_frames, 0);
    }
    #[test]
    fn beta8_obsolete_experiment_fields_are_ignored_when_migrating() {
        let old = r#"{
            "responsive_pacing": true,
            "display_sync_pacing": true,
            "run_ahead_frames": 1,
            "frame_delay_ms": 2,
            "gpu_sync": true,
            "audio_latency_ms": 96
        }"#;
        let parsed: Settings = serde_json::from_str(old).unwrap();
        assert!(!parsed.responsive_loop);
        assert_eq!(parsed.run_ahead_frames, 1);
        let serialized = serde_json::to_string(&parsed).unwrap();
        for removed in ["frame_delay_ms", "gpu_sync", "audio_latency_ms",
            "responsive_pacing", "display_sync_pacing"] {
            assert!(!serialized.contains(removed),
                "obsolete Beta 8 field must not survive next save: {removed}");
        }
    }
    #[test]
    fn interface_status_indicators_are_opt_in_only() {
        let mut s = Settings::default();
        assert!(!s.show_wifi && !s.show_bluetooth && !s.show_integrations);
        assert!(s.status_opt_in_v2);
        assert!(s.change(13, true) && s.show_wifi && s.show_bluetooth);
        assert!(s.change(15, true) && s.show_integrations && !s.apps_running_only);
        let json = serde_json::to_string(&s).unwrap();
        let restored: Settings = serde_json::from_str(&json).unwrap();
        assert_eq!(restored, s);
    }
    #[test]
    fn screen_timeout_steps_through_off_and_minutes_and_old_files_keep_it_off() {
        let mut s = Settings::default();
        assert_eq!(s.screen_timeout, 0);
        let mut seen = vec![];
        for _ in 0..SCREEN_TIMEOUTS.len() {
            assert!(s.change(99, true));
            seen.push(s.screen_timeout);
        }
        assert_eq!(seen, vec![1, 2, 5, 10, 30, 0], "wraps back to Off");
        assert!(s.change(99, false) && s.screen_timeout == 30, "left from Off is 30 minutes");
        let old: Settings = serde_json::from_str("{}").unwrap();
        assert_eq!(old.screen_timeout, 0);
        let stray = Settings { screen_timeout: 7, ..Settings::default() };
        assert!(step_screen_timeout(stray.screen_timeout, true) == 1, "an odd value restarts at 1");
    }

    #[test]
    fn the_thor_lower_screen_is_on_until_turned_off_and_old_files_keep_it_on() {
        let mut s = Settings::default();
        assert!(s.lower_screen);
        assert!(s.change(98, true) && !s.lower_screen);
        let old: Settings = serde_json::from_str(r#"{"rewind":true}"#).unwrap();
        assert!(old.lower_screen);
    }

    #[test]
    fn an_old_saved_rewind_style_is_ignored_without_error() {
        // 3.0.13 removed the lower-screen scrub and its Rewind Style row.
        let old: Settings = serde_json::from_str(r#"{"rewind":true,"rewind_scrub":true,"rewind_speed":3}"#).unwrap();
        assert!(old.rewind && old.rewind_speed == 3);
        assert!(!serde_json::to_string(&old).unwrap().contains("rewind_scrub"));
        let lenient = crate::settings::lenient_from_slice::<Settings>(
            br#"{"rewind_scrub":"junk","rewind":true}"#, &Settings::default());
        assert!(lenient.is_some_and(|(s, dropped)| s.rewind && dropped.is_empty()));
    }
    #[test]
    fn status_bar_rows_cycle_their_choices() {
        let mut s = Settings::default();
        // Wi-Fi & Bluetooth: OFF > BOTH > WI-FI > BLUETOOTH > OFF.
        let mut radios = Vec::new();
        for _ in 0..4 {
            s.change(13, true);
            radios.push((s.show_wifi, s.show_bluetooth));
        }
        assert_eq!(radios, [(true, true), (true, false), (false, true), (false, false)]);
        s.change(13, false);
        assert_eq!((s.show_wifi, s.show_bluetooth), (false, true));
        // Apps: OFF > ALL > RUNNING > OFF.
        s.change(15, true);
        assert!(s.show_integrations && !s.apps_running_only);
        s.change(15, true);
        assert!(s.show_integrations && s.apps_running_only);
        s.change(15, true);
        assert!(!s.show_integrations && !s.apps_running_only);
        // Clock & Battery and Icons swap places.
        assert!(!s.clock_on_top && !s.icons_on_bottom);
        assert!(s.change(32, true) && s.clock_on_top);
        assert!(s.change(33, true) && s.icons_on_bottom);
        let restored: Settings = serde_json::from_str(&serde_json::to_string(&s).unwrap()).unwrap();
        assert_eq!(restored, s);
    }
    #[test]
    fn old_status_defaults_are_migrated_without_resurrecting_permission_prompts() {
        let legacy = r#"{"ff_speed":3,"show_wifi":true,"show_bluetooth":true,"show_integrations":true}"#;
        let dir = std::env::temp_dir().join(format!("kpa-status-opt-in-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join(NAME), legacy).unwrap();
        let mut migrated = Settings::load(&dir);
        assert_eq!(migrated.ff_speed, 3);
        assert!(!migrated.show_wifi && !migrated.show_bluetooth && !migrated.show_integrations);
        assert!(migrated.status_opt_in_v2);
        migrated.change(14, true);
        migrated.save(&dir).unwrap();
        let restored = Settings::load(&dir);
        assert!(!restored.show_wifi && restored.show_bluetooth && !restored.show_integrations);
        let _ = std::fs::remove_dir_all(dir);
    }
    #[test]
    fn roundtrip_and_invalid_values() {
        let dir = std::env::temp_dir().join(format!("slot-konkr-dev14-{}", std::process::id()));
        // Already past the one-time 3:2 home overlay change.
        let mut s = Settings { home_bezel_three_two: true, gb_palette_twb64: true,
            gb_overlays_watomsk: true, simpletex_gba_colour: true,
            ..Settings::default() };
        s.change(0, true); s.change(6, true); s.gb_palette = 47;
        s.save(&dir).unwrap();
        assert_eq!(Settings::load(&dir), s);
        fs::write(dir.join(NAME), r#"{"ff_speed":99,"shader_gba":"simpletex","gb_palette":89}"#).unwrap();
        let s = Settings::load(&dir);
        assert_eq!(s.ff_speed, 2);
        assert_eq!(s.shader_gba, Shader::Off);
        assert_eq!(s.gb_palette, 1);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_old_gbc_green_default_moves_to_twb64_game_com_once() {
        let dir = std::env::temp_dir().join(format!("slot-konkr-twb64-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join(NAME), r#"{"gb_palettes":true,"gb_palette":13}"#).unwrap();
        let mut s = Settings::load(&dir);
        assert_eq!(s.palette_name(), "TWB64 028 Game.com Ver.");
        assert!(s.gb_palette_twb64);
        // A palette picked afterwards, GBC Green included, is kept.
        s.gb_palette = 13;
        s.save(&dir).unwrap();
        assert_eq!(Settings::load(&dir).gb_palette, 13);
        fs::write(dir.join(NAME), r#"{"gb_palettes":true,"gb_palette":2}"#).unwrap();
        assert_eq!(Settings::load(&dir).palette_name(), "GB Pocket");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn palette_row_rings_off_then_every_palette_then_off() {
        let mut s = Settings::default();
        assert!(!s.gb_palettes);
        assert!(s.change(3, true));
        assert!(s.gb_palettes && s.gb_palette == 0);
        assert!(s.change(3, false));
        assert!(!s.gb_palettes, "left from the first palette is OFF");
        assert!(s.change(3, false));
        assert_eq!((s.gb_palettes, s.gb_palette as usize), (true, GbPalette::COUNT - 1));
        assert_eq!(s.palette_label(), "TWB64 Game.com");
        assert!(s.change(3, true));
        assert!(!s.gb_palettes, "right from the last palette is OFF");
        s.change(3, true);
        s.change(3, true);
        assert_eq!(s.palette_name(), "DMG Green");
    }

    #[test]
    fn each_bezel_row_offers_only_its_own_watomsk_overlays() {
        use slot_store::Platform;
        let mut s=Settings::default();
        for want in [Bezel::Gb,Bezel::Pocket,Bezel::None,Bezel::Default] {
            s.change(27,true);
            assert_eq!(s.bezel_gb,want);
        }
        for want in [Bezel::Color,Bezel::None,Bezel::Default] {
            s.change(26,true);
            assert_eq!(s.bezel_gbc,want);
        }
        assert_eq!(serde_json::to_string(&Bezel::Pocket).unwrap(),"\"pocket\"");
        // GBA: OFF, then the classic frame first (an old ON reads as it).
        s.change(25,true);
        assert_eq!(s.bezel_gba,Bezel::GbaClassic);
        s.change(25,false);
        assert_eq!(s.bezel_gba,Bezel::None);
        s.bezel_gba=Bezel::Default;
        assert_eq!(s.bezel_for(Platform::Gba),Bezel::GbaClassic);
        s.change(25,true);
        assert_eq!(s.bezel_gba,Bezel::Gba);
        // The home consoles start on their classic frame.
        assert_eq!(s.bezel_for(Platform::Md),Bezel::GenesisClassic);
        s.change(46,true);
        assert_eq!(s.bezel_md,Bezel::Genesis);
        s.change(44,false);
        assert_eq!(s.bezel_nes,Bezel::None);
        s.change(45,false);
        assert_eq!(s.bezel_snes,Bezel::None);
        for bezel in Bezel::list(Platform::Snes).iter().skip(1) {
            assert!(bezel.watomsk().is_some());
        }
        // Old settings files without the new fields keep the defaults.
        let old: Settings = serde_json::from_str("{}").unwrap();
        assert_eq!(old.bezel_nes,Bezel::Nes);
        // A grey overlay saved by an earlier beta reads as the black one.
        let grey: Settings = serde_json::from_str(
            r#"{"bezel_gb":"pocket_grey","bezel_gba":"gba_sp_grey","bezel_md":"mega_drive_grey","bezel_snes":"snes_gray_logo_alt_grey"}"#).unwrap();
        assert_eq!((grey.bezel_gb,grey.bezel_gba,grey.bezel_md,grey.bezel_snes),
            (Bezel::Pocket,Bezel::GbaSp,Bezel::MegaDrive,Bezel::SnesGrayLogoAlt));
    }

    #[test]
    fn custom_curvature_sets_koko_warp_and_steps_through_seven_levels() {
        let mut s = Settings::default();
        assert!(s.koko_curve_params().is_empty(), "0 leaves the preset's own curvature");
        s.koko_curve = 1;
        assert_eq!(s.koko_curve_params(), vec![("DO_CURVATURE".to_string(), 0.0)]);
        s.koko_curve = 5;
        let p = s.koko_curve_params();
        assert_eq!(p[1], ("GEOM_WARP_X".to_string(), 0.28));
        assert_eq!(p[2], ("GEOM_WARP_Y".to_string(), 0.32));
        let mut t = Settings::default();
        for _ in 0..7 { assert!(t.change(KOKO_CURVE_KEY, true)); }
        assert_eq!(t.koko_curve, 0, "seven steps wrap");
        assert!(t.change(KOKO_CURVE_KEY, false));
        assert_eq!(t.koko_curve, 6);
    }
    #[test]
    fn home_consoles_start_without_an_overlay_on_three_two_screens() {
        assert!(Device::is_three_two((960, 640)) && Device::is_three_two((1620, 1080)));
        assert!(!Device::is_three_two((1240, 1080)) && !Device::is_three_two((1920, 1080)));
        // A fresh install now shows every system's bezel, 3:2 included
        // (Andrew, 2026-11-27); only a beta's saved overlays go off once.
        let konkr=Settings::first_install_defaults_for_device(Device::KONKR);
        assert_eq!((konkr.bezel_nes,konkr.bezel_snes,konkr.bezel_md),
            (Bezel::Nes,Bezel::Snes,Bezel::GenesisClassic));
        let rpc=Settings::first_install_defaults_for_device(Device::RPC);
        assert_eq!((rpc.bezel_nes,rpc.bezel_snes,rpc.bezel_md),
            (Bezel::Nes,Bezel::Snes,Bezel::GenesisClassic));
        assert_eq!((konkr.bezel_psx,konkr.bezel_tgcd),(Bezel::Psx,Bezel::Turbografx));
        assert_eq!((rpc.bezel_psx,rpc.bezel_tgcd),(Bezel::Psx,Bezel::Turbografx));
        // A beta's saved overlays go off once on 3:2; a later choice stays.
        let root=std::env::temp_dir().join(format!("slot-home-bezel-{}",std::process::id()));
        let _=fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        fs::write(root.join(NAME), r#"{"bezel_nes":"nes","bezel_md":"genesis"}"#).unwrap();
        let mut s=Settings::load_for_device(&root, Device::KONKR);
        assert_eq!((s.bezel_nes,s.bezel_md),(Bezel::None,Bezel::None));
        assert_eq!(Settings::load_for_device(&root, Device::RPC).bezel_md,Bezel::Genesis);
        s.bezel_md=Bezel::MegaDrive;
        s.save(&root).unwrap();
        assert_eq!(Settings::load_for_device(&root, Device::KONKR).bezel_md,Bezel::MegaDrive);
        let _=fs::remove_dir_all(&root);
    }
}

fn debug_log_default() -> bool { true }
fn lower_screen_default() -> bool { true }

/// Screen Timeout's choices: Off, then minutes.
pub const SCREEN_TIMEOUTS: [u8; 6] = [0, 1, 2, 5, 10, 30];

fn step_screen_timeout(now: u8, right: bool) -> u8 {
    let at = SCREEN_TIMEOUTS.iter().position(|&m| m == now).unwrap_or(0);
    let n = SCREEN_TIMEOUTS.len();
    SCREEN_TIMEOUTS[if right { (at + 1) % n } else { (at + n - 1) % n }]
}
