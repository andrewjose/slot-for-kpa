use std::collections::HashMap;

use unicode_normalization::UnicodeNormalization;

pub const CART_SHELL_FILE: &str = "Config/cart_shell.ini";
pub const LABELS_SHELL_FILE: &str = "Labels/cart_shell.ini";

#[derive(Copy, Clone, PartialEq, Eq, Debug)]
pub enum Outline {
    Auto,
    Notched,
    Rounded,
    // NES, Super Nintendo and Mega Drive shells: the region's own mould or
    // a publisher's (Namco and Konami Famicom carts, Electronic Arts).
    Nes,
    Famicom,
    FamicomNamco,
    FamicomKonami,
    Snes,
    SnesUs,
    MegaDrive,
    MegaDriveJp,
    MegaDriveEa,
    /// A CD jewel case: PlayStation and TurboGrafx-CD discs.
    JewelCase,
    /// A PSP UMD keep case.
    Umd,
    /// A Neo Geo (AES style) cartridge.
    NeoGeo,
    /// A PlayStation 2 DVD case.
    Dvd,
    /// A Nintendo 64 cartridge.
    N64,
    /// A Famicom Disk System disk card.
    Fds,
    /// A plain landscape game box showing its box art whole (N64 games, art 1.37-1.43), drawn by tools/home-art/box.py.
    Box,
    /// A plain near-square game box (FDS games, art 0.89-1.03), drawn by tools/home-art/box.py.
    BoxFds,
    /// A portrait Japanese Nintendo 64 game box (art 0.719).
    BoxJp,
    /// A square Japanese Sega Saturn jewel case (art 1.0).
    BoxSq,
    /// A Sega Saturn jewel case (tall: the cover with its spine strip).
    Saturn,
    /// A Sega Dreamcast jewel case (square-ish cover).
    Dreamcast,
    /// A TurboGrafx-CD / PC Engine CD case (jewel case, wide black spine).
    TgCd,
    /// A bare optical disc showing its printed face: any disc system's
    /// game that has disc art (the cases are for games that have only a box).
    Disc,
    /// A Neo Geo Pocket (Color) cartridge.
    NeoGeoPocket,
    /// A WonderSwan cartridge.
    WonderSwan,
    /// A WonderSwan Color cartridge.
    WonderSwanColor,
}

impl Outline {
    pub const NAMES: [(Outline, &'static str); 29] = [
        (Outline::Auto, "auto"),
        (Outline::Notched, "notched"),
        (Outline::Rounded, "rounded"),
        (Outline::Nes, "nes"),
        (Outline::Famicom, "famicom"),
        (Outline::FamicomNamco, "famicom-namco"),
        (Outline::FamicomKonami, "famicom-konami"),
        (Outline::Snes, "snes"),
        (Outline::SnesUs, "snes-us"),
        (Outline::MegaDrive, "megadrive"),
        (Outline::MegaDriveJp, "megadrive-jp"),
        (Outline::MegaDriveEa, "megadrive-ea"),
        (Outline::JewelCase, "jewelcase"),
        (Outline::Umd, "umd"),
        (Outline::NeoGeo, "neogeo"),
        (Outline::Dvd, "dvd"),
        (Outline::N64, "n64"),
        (Outline::Fds, "fds"),
        (Outline::Box, "box"),
        (Outline::BoxFds, "boxfds"),
        (Outline::BoxJp, "boxjp"),
        (Outline::BoxSq, "boxsq"),
        (Outline::Saturn, "saturn"),
        (Outline::Dreamcast, "dreamcast"),
        (Outline::TgCd, "tgcd"),
        (Outline::Disc, "disc"),
        (Outline::NeoGeoPocket, "ngp"),
        (Outline::WonderSwan, "wonderswan"),
        (Outline::WonderSwanColor, "wonderswan-color"),
    ];

    pub fn name(self) -> &'static str {
        Outline::NAMES.iter().find(|(o, _)| *o == self).map_or("auto", |(_, n)| n)
    }

    pub fn parse(name: &str) -> Option<Outline> {
        Outline::NAMES.iter().find(|(_, n)| *n == name).map(|(o, _)| *o)
    }

    /// The system whose carts this outline belongs to; None for auto.
    pub fn platform(self) -> Option<crate::Platform> {
        use crate::Platform;
        match self {
            Outline::Auto => None,
            Outline::Notched | Outline::Rounded => Some(Platform::Gb),
            Outline::Nes | Outline::Famicom | Outline::FamicomNamco | Outline::FamicomKonami => {
                Some(Platform::Nes)
            }
            Outline::Snes | Outline::SnesUs => Some(Platform::Snes),
            Outline::MegaDrive | Outline::MegaDriveJp | Outline::MegaDriveEa => Some(Platform::Md),
            // TurboGrafx-CD discs come in the same case.
            Outline::JewelCase => Some(Platform::Psx),
            Outline::Umd => Some(Platform::Psp),
            Outline::NeoGeo => Some(Platform::NeoGeo),
            Outline::Dvd => Some(Platform::Ps2),
            Outline::N64 => Some(Platform::N64),
            Outline::Fds => Some(Platform::Fds),
            // The box stands in for the N64's (and the FDS's) cartridge.
            Outline::Box => Some(Platform::N64),
            // The squarer box of the FDS (its front covers are near-square).
            Outline::BoxFds => Some(Platform::Fds),
            Outline::BoxJp => Some(Platform::N64),
            Outline::BoxSq => Some(Platform::Saturn),
            Outline::Saturn => Some(Platform::Saturn),
            Outline::Dreamcast => Some(Platform::Dreamcast),
            Outline::TgCd => Some(Platform::Tgcd),
            // Any disc system's: the PlayStation's stands for them all, as the jewel case does.
            Outline::Disc => Some(Platform::Psx),
            Outline::NeoGeoPocket => Some(Platform::Ngp),
            Outline::WonderSwan | Outline::WonderSwanColor => Some(Platform::Ws),
        }
    }
}

#[derive(Copy, Clone, PartialEq, Eq, Debug)]
pub enum ShellFinish {
    Solid,
    Clear,
    /// Flecks on the system's own glitter plastic: clear on a Game Boy or
    /// a Game Boy Advance cart, opaque on a home console's (the gold Zelda).
    Glitter,
    /// Flecks on opaque plastic, on any system.
    SolidGlitter,
    /// Flecks on clear plastic, on any system.
    ClearGlitter,
}

#[derive(Copy, Clone, PartialEq, Eq, Debug)]
pub struct ShellChoice {
    pub outline: Outline,
    pub colour: [u8; 3],
    pub finish: ShellFinish,
}

impl ShellChoice {
    pub fn parse(value: &str) -> Option<ShellChoice> {
        let mut words = value.split_whitespace();
        let outline = Outline::parse(words.next()?)?;
        let hex = words.next()?;
        if hex.len() != 6 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
            return None;
        }
        let colour = [0, 2, 4].map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap_or(0));
        let finish = match words.next()? {
            "solid" => ShellFinish::Solid,
            "clear" => ShellFinish::Clear,
            "glitter" => ShellFinish::Glitter,
            "solid-glitter" => ShellFinish::SolidGlitter,
            "clear-glitter" => ShellFinish::ClearGlitter,
            _ => return None,
        };
        words.next().is_none().then_some(ShellChoice {
            outline,
            colour,
            finish,
        })
    }

    pub fn to_value(&self) -> String {
        let outline = self.outline.name();
        let finish = match self.finish {
            ShellFinish::Solid => "solid",
            ShellFinish::Clear => "clear",
            ShellFinish::Glitter => "glitter",
            ShellFinish::SolidGlitter => "solid-glitter",
            ShellFinish::ClearGlitter => "clear-glitter",
        };
        let [r, g, b] = self.colour;
        format!("{outline} {r:02x}{g:02x}{b:02x} {finish}")
    }
}

pub fn key(stem: &str) -> String {
    stem.nfc().collect()
}

pub fn choices(text: &str) -> HashMap<String, ShellChoice> {
    crate::ini::parse(text)
        .into_iter()
        .filter_map(|(stem, value)| Some((key(&stem), ShellChoice::parse(&value)?)))
        .collect()
}

pub fn layered(system: &str, labels: &str) -> HashMap<String, ShellChoice> {
    let mut out = choices(system);
    for (stem, value) in crate::ini::parse(labels) {
        if value.trim() == "auto" {
            out.remove(&key(&stem));
        } else if let Some(choice) = ShellChoice::parse(&value) {
            out.insert(key(&stem), choice);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn japan_box_outline_names_round_trip() {
        for (name, outline, platform) in [
            ("boxjp", Outline::BoxJp, crate::Platform::N64),
            ("boxsq", Outline::BoxSq, crate::Platform::Saturn),
        ] {
            assert_eq!(Outline::parse(name), Some(outline));
            assert_eq!(outline.name(), name);
            assert_eq!(outline.platform(), Some(platform));
        }
    }
}
