use std::path::Path;

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum Platform {
    #[default]
    Gba,
    Gb,
    Gbc,
    /// NES and Famicom: one system, the cart shell follows the region.
    Nes,
    /// Super Nintendo and Super Famicom.
    Snes,
    /// Mega Drive and Genesis.
    Md,
    /// PlayStation: discs, read from the library where they are.
    Psx,
    /// TurboGrafx-CD / PC Engine CD-ROM: discs, like the PlayStation.
    Tgcd,
    /// PSP: a launcher shelf. slot. shows the games and hands each one to
    /// the PPSSPP app (Andrew, 2026-11-23: slot. as a launcher); no core.
    Psp,
    /// Nintendo 64: a launcher shelf like the PSP's, its games handed to the
    /// Joey64 app (Andrew, 2026-11-30).
    N64,
    /// PlayStation 2: a launcher shelf, its games handed to the ARMSX2 app
    /// (Andrew, 2026-12-05). Discs, read where they are.
    Ps2,
    /// Neo Geo (AES/MVS carts, `.neo`): run in slot. by the Geolith libretro
    /// core; BIOS (neogeo.zip) supplied by the user.
    NeoGeo,
    /// Famicom Disk System (`.fds`, `.qd`): run in slot. by the NES cores
    /// (FCEUmm, Nestopia); the BIOS (disksys.rom) is supplied by the user.
    Fds,
}

impl Platform {
    pub const ALL: [Platform; 13] = [
        Platform::Gba, Platform::Gb, Platform::Gbc,
        Platform::Nes, Platform::Snes, Platform::Md, Platform::Psx, Platform::Tgcd,
        Platform::Psp, Platform::N64, Platform::Ps2,
        Platform::NeoGeo, Platform::Fds,
    ];

    pub fn name(self) -> &'static str {
        match self {
            Platform::Gba => "Game Boy Advance",
            Platform::Gb => "Game Boy",
            Platform::Gbc => "Game Boy Color",
            Platform::Nes => "NES",
            Platform::Snes => "Super Nintendo",
            Platform::Md => "Mega Drive",
            Platform::Psx => "PlayStation",
            Platform::Tgcd => "TurboGrafx-CD",
            Platform::Psp => "PSP",
            Platform::N64 => "Nintendo 64",
            Platform::Ps2 => "PlayStation 2",
            Platform::NeoGeo => "Neo Geo",
            Platform::Fds => "Famicom Disk System",
        }
    }

    pub fn dir_name(self) -> &'static str {
        match self {
            Platform::Gba => "GBA",
            Platform::Gb => "GB",
            Platform::Gbc => "GBC",
            Platform::Nes => "NES",
            Platform::Snes => "SNES",
            Platform::Md => "MD",
            Platform::Psx => "PSX",
            Platform::Tgcd => "TGCD",
            Platform::Psp => "PSP",
            Platform::N64 => "N64",
            Platform::Ps2 => "PS2",
            Platform::NeoGeo => "NEOGEO",
            Platform::Fds => "FDS",
        }
    }

    pub fn parse(name: &str) -> Option<Platform> {
        Platform::ALL.into_iter().find(|p| name.eq_ignore_ascii_case(p.dir_name()))
    }

    pub fn extensions(self) -> &'static [&'static str] {
        match self {
            Platform::Gba => &["gba"],
            Platform::Gb | Platform::Gbc => &["gb", "gbc"],
            Platform::Nes => &["nes", "fc", "unf", "unif"],
            Platform::Snes => &["sfc", "smc"],
            // .bin is also used by other systems: Android only files a .bin
            // here when its header says SEGA.
            Platform::Md => &["md", "gen", "smd", "bin"],
            // A cue sheet's tracks are found beside it (Android's DiscSource).
            Platform::Psx => &["chd", "pbp", "iso", "cue"],
            // A CHD or cue is either system's: the library folder tells (Android).
            Platform::Tgcd => &["chd", "cue"],
            // In a PSP folder (Android): an ISO, CSO or CHD is a UMD there.
            Platform::Psp => &["iso", "cso", "chd", "pbp"],
            // Big-endian, byte-swapped and little-endian dumps (Joey64 reads all three).
            Platform::N64 => &["z64", "n64", "v64"],
            // In a PS2 folder (Android): its discs are PS2 games there.
            Platform::Ps2 => &["iso", "chd", "cso", "zso", "gz"],
            // Geolith reads the .neo container only (Andrew: no zip sets).
            Platform::NeoGeo => &["neo"],
            // Disk images: .fds (with or without the fwNES header) and .qd (Quick Disk).
            Platform::Fds => &["fds", "qd"],
        }
    }

    /// The Game Boy family draws into the fixed 240x160 canvas; the home
    /// consoles hand over each frame at the size their core produced.
    pub fn handheld(self) -> bool {
        matches!(self, Platform::Gba | Platform::Gb | Platform::Gbc)
    }

    /// A disc system: the game stays in the library (hundreds of MB),
    /// the core reads it by path.
    pub fn disc(self) -> bool {
        matches!(self, Platform::Psx | Platform::Tgcd | Platform::Psp | Platform::Ps2)
    }

    /// A launcher shelf: its games run in another app (PSP in PPSSPP, N64
    /// in Joey64), not in slot.
    pub fn external(self) -> bool {
        matches!(self, Platform::Psp | Platform::N64 | Platform::Ps2)
    }

    /// The usual picture: for the home consoles, what the core shows most
    /// of the time (a frame may differ, e.g. SNES hi-res or MD H32).
    pub fn picture(self) -> (u32, u32) {
        match self {
            Platform::Gba => (240, 160),
            Platform::Gb | Platform::Gbc => (160, 144),
            Platform::Nes => (256, 240),
            Platform::Snes => (256, 224),
            Platform::Md => (320, 224),
            Platform::Psx => (320, 240),
            Platform::Tgcd => (256, 224),
            Platform::Psp => (480, 272),
            Platform::N64 => (320, 240),
            Platform::Ps2 => (640, 448),
            Platform::NeoGeo => (320, 224),
            Platform::Fds => (256, 240),
        }
    }

    pub fn accepts(self, path: &Path) -> bool {
        path.extension()
            .and_then(|e| e.to_str())
            .is_some_and(|ext| {
                self.extensions()
                    .iter()
                    .any(|k| ext.eq_ignore_ascii_case(k))
            })
    }
}
