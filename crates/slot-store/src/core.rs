use std::collections::HashMap;
use std::path::Path;

use crate::Platform;

pub const SELECTED_CORE_FILE: &str = "Config/selected_core.ini";
pub const DEFAULT_CORE_FILE: &str = "Config/default_core.ini";

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum Core {
    #[default]
    Mgba,
    Gpsp,
    Gambatte,
    Fceumm,
    Nestopia,
    Snes9x,
    Bsnes,
    GenesisPlusGx,
    Picodrive,
    PcsxRearmed,
    /// Beetle PCE Fast, the TurboGrafx-CD's (System Card BIOS needed).
    MednafenPceFast,
    /// Not a libretro core: the PPSSPP app, which a PSP game is handed to.
    Ppsspp,
    /// Not a libretro core: the Joey64 app, which an N64 game is handed to.
    Joey64,
    /// Not a libretro core: the ARMSX2 app, which a PS2 game is handed to.
    Armsx2,
    /// Geolith, the Neo Geo's (neogeo.zip / aes.zip BIOS needed).
    Geolith,
    /// Not a libretro core: the YabaSanshiro 2 app, which a Saturn game is handed to.
    YabaSanshiro,
    /// Not a libretro core: the standalone Flycast app, which a Dreamcast game
    /// is handed to (this is not libretro's flycast core).
    Flycast,
    /// Beetle NeoPop, the Neo Geo Pocket's default core.
    Neopop,
    /// RACE, the Neo Geo Pocket's alternate core.
    Race,
    /// Beetle WonderSwan (Cygne), the WonderSwan's only core.
    BeetleCygne,
}

impl Core {
    pub const ALL: [Core; 20] = [
        Core::Mgba, Core::Gpsp, Core::Gambatte,
        Core::Fceumm, Core::Nestopia, Core::Snes9x, Core::Bsnes,
        Core::GenesisPlusGx, Core::Picodrive, Core::PcsxRearmed, Core::MednafenPceFast,
        Core::Ppsspp, Core::Joey64, Core::Armsx2,
        Core::Geolith, Core::YabaSanshiro, Core::Flycast,
        Core::Neopop, Core::Race, Core::BeetleCygne,
    ];

    /// The libretro cores slot. ships (lib{as_str}_libretro.so).
    pub const LIBRETRO: [Core; 15] = [
        Core::Mgba, Core::Gpsp, Core::Gambatte,
        Core::Fceumm, Core::Nestopia, Core::Snes9x, Core::Bsnes,
        Core::GenesisPlusGx, Core::Picodrive, Core::PcsxRearmed, Core::MednafenPceFast,
        Core::Geolith, Core::Neopop, Core::Race, Core::BeetleCygne,
    ];

    /// Another app, not a core slot. runs.
    pub fn external(self) -> bool {
        matches!(self, Core::Ppsspp | Core::Joey64 | Core::Armsx2 | Core::YabaSanshiro | Core::Flycast)
    }

    /// libretro's own core name: lib{as_str}_libretro.so, and the key
    /// written to the ini files.
    pub fn as_str(&self) -> &'static str {
        match self {
            Core::Mgba => "mgba",
            Core::Gpsp => "gpsp",
            Core::Gambatte => "gambatte",
            Core::Fceumm => "fceumm",
            Core::Nestopia => "nestopia",
            Core::Snes9x => "snes9x",
            Core::Bsnes => "bsnes",
            Core::GenesisPlusGx => "genesis_plus_gx",
            Core::Picodrive => "picodrive",
            Core::PcsxRearmed => "pcsx_rearmed",
            Core::MednafenPceFast => "mednafen_pce_fast",
            Core::Ppsspp => "ppsspp",
            Core::Joey64 => "joey64",
            Core::Armsx2 => "armsx2",
            Core::Geolith => "geolith",
            Core::YabaSanshiro => "yabasanshiro",
            Core::Flycast => "flycast",
            Core::Neopop => "mednafen_ngp",
            Core::Race => "race",
            Core::BeetleCygne => "mednafen_wswan",
        }
    }

    pub fn index(self) -> usize {
        self as usize
    }

    /// A home console core that plays Multiplayer like RetroArch netplay:
    /// one console on both devices, the second player on port 2. bsnes keeps
    /// its own save file and cannot hand a session to another device.
    pub fn netplay(self) -> bool {
        matches!(self, Core::Fceumm | Core::Nestopia | Core::Snes9x
            | Core::GenesisPlusGx | Core::Picodrive)
    }

    /// The name RetroArch gives the core, also its save folder name.
    pub fn text(self) -> &'static str {
        match self {
            Core::Mgba => "mGBA",
            Core::Gpsp => "gpSP",
            Core::Gambatte => "Gambatte",
            Core::Fceumm => "FCEUmm",
            Core::Nestopia => "Nestopia",
            Core::Snes9x => "Snes9x",
            Core::Bsnes => "bsnes",
            Core::GenesisPlusGx => "Genesis Plus GX",
            Core::Picodrive => "PicoDrive",
            Core::PcsxRearmed => "PCSX-ReARMed",
            Core::MednafenPceFast => "Beetle PCE Fast",
            Core::Ppsspp => "PPSSPP",
            Core::Joey64 => "Joey64",
            Core::Armsx2 => "ARMSX2",
            Core::Geolith => "Geolith",
            Core::YabaSanshiro => "YabaSanshiro",
            Core::Flycast => "Flycast",
            Core::Neopop => "Beetle NeoPop",
            Core::Race => "RACE",
            Core::BeetleCygne => "Beetle WonderSwan",
        }
    }

    pub fn parse(s: &str) -> Option<Core> {
        let s = s.trim();
        Core::ALL.into_iter().find(|core| s.eq_ignore_ascii_case(core.as_str()))
    }

    pub fn runs(self, platform: Platform) -> bool {
        self == Core::primary_for(platform) || self == Core::alternate_for(platform)
    }

    /// The first socket on the board, and the system's default core.
    pub fn primary_for(platform: Platform) -> Core {
        match platform {
            Platform::Gba | Platform::Gb | Platform::Gbc => Core::Mgba,
            Platform::Nes | Platform::Fds => Core::Fceumm,
            Platform::Snes => Core::Snes9x,
            Platform::Md => Core::GenesisPlusGx,
            Platform::Psx => Core::PcsxRearmed,
            Platform::Tgcd => Core::MednafenPceFast,
            Platform::Psp => Core::Ppsspp,
            Platform::N64 => Core::Joey64,
            Platform::Ps2 => Core::Armsx2,
            Platform::NeoGeo => Core::Geolith,
            Platform::Saturn => Core::YabaSanshiro,
            Platform::Dreamcast => Core::Flycast,
            Platform::Ngp => Core::Neopop,
            Platform::Ws => Core::BeetleCygne,
        }
    }

    /// The second socket on the board: gpSP for GBA, Gambatte for GB/GBC,
    /// Nestopia for NES, bsnes for SNES, PicoDrive for Mega Drive, RACE for
    /// the Neo Geo Pocket (Beetle NeoPop is its first). The PlayStation has
    /// a single core: both are PCSX ReARMed; so do the WonderSwan's (both
    /// Beetle WonderSwan).
    pub fn alternate_for(platform: Platform) -> Core {
        match platform {
            Platform::Gba => Core::Gpsp,
            Platform::Gb | Platform::Gbc => Core::Gambatte,
            Platform::Nes | Platform::Fds => Core::Nestopia,
            Platform::Snes => Core::Bsnes,
            Platform::Md => Core::Picodrive,
            Platform::Psx => Core::PcsxRearmed,
            Platform::Tgcd => Core::MednafenPceFast,
            Platform::Psp => Core::Ppsspp,
            Platform::N64 => Core::Joey64,
            Platform::Ps2 => Core::Armsx2,
            Platform::NeoGeo => Core::Geolith,
            Platform::Saturn => Core::YabaSanshiro,
            Platform::Dreamcast => Core::Flycast,
            Platform::Ngp => Core::Race,
            Platform::Ws => Core::BeetleCygne,
        }
    }

    /// Which of the board's two sockets this core sits in.
    pub fn socket(self) -> usize {
        match self {
            Core::Mgba | Core::Fceumm | Core::Snes9x | Core::GenesisPlusGx | Core::PcsxRearmed
            | Core::MednafenPceFast | Core::Ppsspp | Core::Joey64 | Core::Armsx2 | Core::Geolith
            | Core::YabaSanshiro | Core::Flycast | Core::Neopop | Core::BeetleCygne => 0,
            Core::Gpsp | Core::Gambatte | Core::Nestopia | Core::Bsnes | Core::Picodrive
            | Core::Race => 1,
        }
    }

    pub fn default_for(platform: Platform) -> Core {
        Core::primary_for(platform)
    }

    /// A system with one core: no board to pick from.
    pub fn single(platform: Platform) -> bool {
        Core::primary_for(platform) == Core::alternate_for(platform)
    }
}

pub fn read_selected_cores(root: &Path) -> HashMap<String, Core> {
    crate::ini::read(root, SELECTED_CORE_FILE)
        .into_iter()
        .filter_map(|(stem, name)| Core::parse(&name).map(|core| (stem, core)))
        .collect()
}

pub fn core_for(root: &Path, stem: &str) -> Core {
    crate::ini::value(root, SELECTED_CORE_FILE, stem)
        .as_deref()
        .and_then(Core::parse)
        .unwrap_or_default()
}

pub fn core_for_platform(root: &Path, stem: &str, platform: Platform) -> Core {
    crate::ini::value(root, SELECTED_CORE_FILE, stem)
        .as_deref()
        .and_then(Core::parse)
        .filter(|core| core.runs(platform))
        .unwrap_or_else(|| default_core(root, platform))
}

pub fn default_key(platform: Platform) -> &'static str {
    match platform {
        Platform::Gba => "gba",
        Platform::Gb => "gb",
        Platform::Gbc => "gbc",
        Platform::Nes => "nes",
        Platform::Snes => "snes",
        Platform::Md => "md",
        Platform::Psx => "psx",
        Platform::Tgcd => "tgcd",
        Platform::Psp => "psp",
        Platform::N64 => "n64",
        Platform::Ps2 => "ps2",
        Platform::NeoGeo => "neogeo",
        Platform::Fds => "fds",
        Platform::Saturn => "saturn",
        Platform::Dreamcast => "dreamcast",
        Platform::Ngp => "ngp",
        Platform::Ws => "ws",
    }
}

/// The core a system's carts run on unless a cart was given the other one.
pub fn default_core(root: &Path, platform: Platform) -> Core {
    crate::ini::value(root, DEFAULT_CORE_FILE, default_key(platform))
        .as_deref()
        .and_then(Core::parse)
        .filter(|core| core.runs(platform))
        .unwrap_or_else(|| Core::default_for(platform))
}

pub fn write_default_core(root: &Path, platform: Platform, core: Core) -> std::io::Result<()> {
    // Before default cores existed every confirmed pick was written down,
    // mGBA included. Those mGBA lines only meant "the default": drop them
    // once so those carts follow the new default too.
    if !root.join(DEFAULT_CORE_FILE).exists() {
        for (stem, _) in read_selected_cores(root)
            .into_iter()
            .filter(|(_, core)| *core == Core::Mgba)
        {
            crate::ini::write_entry(root, SELECTED_CORE_FILE, &stem, None)?;
        }
    }
    crate::ini::write(root, DEFAULT_CORE_FILE, default_key(platform), core.as_str())
}

/// A cart's pick from the board: only a core other than the system's
/// default is written down, so the cart keeps following the default.
pub fn choose_core(root: &Path, stem: &str, platform: Platform, core: Core) -> std::io::Result<()> {
    let value = (core != default_core(root, platform)).then(|| core.as_str());
    crate::ini::write_entry(root, SELECTED_CORE_FILE, stem, value)
}

pub fn write_selected_core(root: &Path, stem: &str, core: Core) -> std::io::Result<()> {
    crate::ini::write(root, SELECTED_CORE_FILE, stem, core.as_str())
}
