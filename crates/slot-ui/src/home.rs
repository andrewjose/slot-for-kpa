//! NES / Famicom, Super Nintendo and Mega Drive carts: every mould at the
//! Game Boy pak's width (312), its height following the real shell. The art
//! comes from `assets/home/`, made by the nes-megadrive tools from Siham's
//! support-2D captures and PCB photos: a neutral grey shell the game's colour
//! is blended onto (as the GB/GBA shells), its back shell, the board with or
//! without its battery, and the big chip the core names sit on.

use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};

use slot_store::{Cart, Outline, Platform, ShellChoice, ShellFinish};

pub use crate::home_art::*;
#[cfg(test)]
use crate::home_art::{KILLER_INSTINCT, ZELDA_GOLD};

use crate::art::decode_png_bytes;
use crate::density::{self, px};

impl HomeMould {
    pub fn platform(self) -> Platform {
        match self {
            HomeMould::Nes | HomeMould::Famicom | HomeMould::FamicomNamco | HomeMould::FamicomKonami => {
                Platform::Nes
            }
            HomeMould::Snes | HomeMould::SnesUs => Platform::Snes,
            HomeMould::MegaDrive | HomeMould::MegaDriveJp | HomeMould::MegaDriveEa => Platform::Md,
            HomeMould::JewelCase => Platform::Psx,
            HomeMould::Umd => Platform::Psp,
            HomeMould::NeoGeo => Platform::NeoGeo,
            HomeMould::Dvd => Platform::Ps2,
            HomeMould::N64 => Platform::N64,
            HomeMould::Fds => Platform::Fds,
            HomeMould::Saturn => Platform::Saturn,
            HomeMould::Dreamcast => Platform::Dreamcast,
            HomeMould::TgCd => Platform::Tgcd,
        }
    }

    /// The shell a system's carts get when nothing picks another.
    pub fn default_for(platform: Platform) -> Option<HomeMould> {
        match platform {
            Platform::Nes => Some(HomeMould::Nes),
            Platform::Snes => Some(HomeMould::Snes),
            Platform::Md => Some(HomeMould::MegaDrive),
            // Discs come in a CD jewel case; a TurboGrafx-CD one has the wide black spine.
            Platform::Psx => Some(HomeMould::JewelCase),
            Platform::Tgcd => Some(HomeMould::TgCd),
            // PSP games come in a tall UMD case, the cover shown whole.
            Platform::Psp => Some(HomeMould::Umd),
            // A Nintendo 64 cartridge, drawn by tools/home-art/n64.py.
            Platform::N64 => Some(HomeMould::N64),
            // PS2 games come in a tall DVD case, the cover shown whole.
            Platform::Ps2 => Some(HomeMould::Dvd),
            // A Neo Geo (AES style) cartridge, drawn by tools/home-art/neogeo.py.
            Platform::NeoGeo => Some(HomeMould::NeoGeo),
            // A Famicom Disk System disk card, drawn by tools/home-art/fds.py.
            Platform::Fds => Some(HomeMould::Fds),
            // Saturn and Dreamcast games come in jewel cases, the cover shown whole.
            Platform::Saturn => Some(HomeMould::Saturn),
            Platform::Dreamcast => Some(HomeMould::Dreamcast),
            Platform::Gba | Platform::Gb | Platform::Gbc => None,
        }
    }

    pub fn outline(self) -> Outline {
        match self {
            HomeMould::Nes => Outline::Nes,
            HomeMould::Famicom => Outline::Famicom,
            HomeMould::FamicomNamco => Outline::FamicomNamco,
            HomeMould::FamicomKonami => Outline::FamicomKonami,
            HomeMould::Snes => Outline::Snes,
            HomeMould::SnesUs => Outline::SnesUs,
            HomeMould::MegaDrive => Outline::MegaDrive,
            HomeMould::MegaDriveJp => Outline::MegaDriveJp,
            HomeMould::MegaDriveEa => Outline::MegaDriveEa,
            HomeMould::JewelCase => Outline::JewelCase,
            HomeMould::Umd => Outline::Umd,
            HomeMould::NeoGeo => Outline::NeoGeo,
            HomeMould::Dvd => Outline::Dvd,
            HomeMould::N64 => Outline::N64,
            HomeMould::Fds => Outline::Fds,
            HomeMould::Saturn => Outline::Saturn,
            HomeMould::Dreamcast => Outline::Dreamcast,
            HomeMould::TgCd => Outline::TgCd,
        }
    }

    pub fn of_outline(outline: Outline) -> Option<HomeMould> {
        HomeMould::ALL.into_iter().find(|m| m.outline() == outline)
    }
}

/// The mould a home console cart is drawn with: the one its shell names
/// when it belongs to that system, else the system's own.
pub fn home_mould_of(cart: &Cart) -> Option<HomeMould> {
    let default = HomeMould::default_for(cart.platform)?;
    Some(
        cart.shell
            .and_then(|choice| HomeMould::of_outline(choice.outline))
            // Any disc may sit in either disc case (a jewel case for a PSP
            // game, a UMD case for a PlayStation one).
            .filter(|m| m.platform() == cart.platform || m.system() == HomeSystem::Disc && default.system() == HomeSystem::Disc)
            .unwrap_or(default),
    )
}

fn decoded(bytes: &'static [u8], w: u32, h: u32) -> Vec<u8> {
    let (rgba, sw, sh) = decode_png_bytes(bytes).expect("a home cart png decodes");
    if (sw, sh) == (w, h) {
        rgba
    } else {
        crate::native_assets::resample(&rgba, sw, sh, w, h)
    }
}

/// The neutral front shell at its logical size.
pub(crate) fn neutral(m: HomeMould) -> &'static [u8] {
    static CACHE: [OnceLock<Vec<u8>>; HomeMould::ALL.len()] = [const { OnceLock::new() }; HomeMould::ALL.len()];
    CACHE[m.index()].get_or_init(|| {
        let (w, h) = m.size();
        decoded(m.art().neutral, w, h)
    })
}

/// The publisher's decal at panel density, from its master.
pub(crate) fn dense_decal(m: HomeMould) -> Option<Arc<Vec<u8>>> {
    let (w, h) = m.size();
    Some(crate::bitmaps::dense_png(m.art().decal?, w, h))
}

/// The outline at 1x: the neutral shell's own alpha.
pub(crate) fn mask(m: HomeMould) -> &'static [u8] {
    static CACHE: [OnceLock<Vec<u8>>; HomeMould::ALL.len()] = [const { OnceLock::new() }; HomeMould::ALL.len()];
    CACHE[m.index()].get_or_init(|| neutral(m).iter().skip(3).step_by(4).copied().collect())
}

/// The outline at panel density.
pub(crate) fn dense_mask(m: HomeMould) -> Arc<Vec<u8>> {
    type Cache = Mutex<HashMap<(HomeMould, u32), Arc<Vec<u8>>>>;
    static CACHE: OnceLock<Cache> = OnceLock::new();
    let key = (m, density::scale().to_bits());
    let mut cache = CACHE.get_or_init(Mutex::default).lock().unwrap_or_else(|e| e.into_inner());
    cache
        .entry(key)
        .or_insert_with(|| {
            let big = crate::bitmaps::dense_shell(crate::bitmaps::Mould::Home(m), false);
            Arc::new(big.iter().skip(3).step_by(4).copied().collect())
        })
        .clone()
}

/// The board at panel density, with its battery or only the bare pads.
pub(crate) fn board_rgba(m: HomeMould, battery: bool) -> Vec<u8> {
    let art = m.art();
    let bytes = if battery { art.board_battery } else { art.board };
    let (w, h) = m.size();
    let (rgba, sw, sh) = decode_png_bytes(bytes).expect("a home board png decodes");
    debug_assert_eq!((sw, sh), (w * BOARD_K, h * BOARD_K));
    let (tw, th) = (px(w), px(h));
    if (sw, sh) == (tw, th) {
        rgba
    } else {
        crate::native_assets::resample(&rgba, sw, sh, tw, th)
    }
}

/// The automatic shell of a home console cart (see `home_art::home_pick`).
pub fn home_shell(platform: Platform, stem: &str, region: &str, maker: &str) -> Option<ShellChoice> {
    let system = match platform {
        Platform::Nes => HomeSystem::Nes,
        Platform::Snes => HomeSystem::Snes,
        Platform::Md => HomeSystem::Md,
        // One plain shell for every disc: no regional or publisher shells.
        Platform::Gba | Platform::Gb | Platform::Gbc | Platform::Psx | Platform::Tgcd | Platform::Psp
        | Platform::N64 | Platform::Ps2 | Platform::NeoGeo | Platform::Fds | Platform::Saturn | Platform::Dreamcast => return None,
    };
    let (mould, colour, glitter) = home_pick(system, stem, region, maker);
    let finish = if glitter { ShellFinish::Glitter } else { ShellFinish::Solid };
    Some(ShellChoice { outline: mould.outline(), colour, finish })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mould(platform: Platform, stem: &str, region: &str, maker: &str) -> HomeMould {
        let choice = home_shell(platform, stem, region, maker).unwrap();
        HomeMould::of_outline(choice.outline).unwrap()
    }

    #[test]
    fn regions_pick_the_real_shells() {
        assert_eq!(mould(Platform::Nes, "Super Mario Bros. (World)", "", ""), HomeMould::Nes);
        assert_eq!(mould(Platform::Nes, "Super Mario Bros. (Japan, USA)", "", ""), HomeMould::Nes);
        assert_eq!(mould(Platform::Nes, "Dig Dug (Japan)", "", ""), HomeMould::FamicomNamco);
        assert_eq!(mould(Platform::Nes, "Ganbare Goemon Gaiden - Kieta Ougon Kiseru (Japan)", "", ""), HomeMould::FamicomKonami);
        assert_eq!(mould(Platform::Nes, "Unknown Game (Japan)", "", ""), HomeMould::Famicom);
        // Other publishers' tall carts do not carry Konami's logo.
        assert_eq!(mould(Platform::Nes, "Final Fantasy III (Japan)", "", ""), HomeMould::Famicom);
        assert_eq!(mould(Platform::Snes, "Super Mario World (USA)", "", ""), HomeMould::SnesUs);
        assert_eq!(mould(Platform::Snes, "Super Mario World (Europe)", "", ""), HomeMould::Snes);
        assert_eq!(mould(Platform::Snes, "Super Mario World (Japan)", "", ""), HomeMould::Snes);
        assert_eq!(mould(Platform::Snes, "smw", "U", ""), HomeMould::SnesUs);
        assert_eq!(mould(Platform::Md, "Sonic (Japan)", "", ""), HomeMould::MegaDriveJp);
        assert_eq!(mould(Platform::Md, "Road Rash (USA, Europe)", "", "(C)T-50 1991.SEP"), HomeMould::MegaDriveEa);
        assert_eq!(mould(Platform::Md, "Road Rash (Europe)", "", "(C)T-50 1991.SEP"), HomeMould::MegaDrive);
        assert_eq!(mould(Platform::Md, "Sonic (USA, Europe)", "", "(C)SEGA 1991.APR"), HomeMould::MegaDrive);
    }

    #[test]
    fn colour_exceptions() {
        let zelda = home_shell(Platform::Nes, "Legend of Zelda, The (Europe)", "", "").unwrap();
        assert_eq!((zelda.colour, zelda.finish), (ZELDA_GOLD, ShellFinish::Glitter));
        let fc = home_shell(Platform::Nes, "Zelda no Densetsu 1 - The Hyrule Fantasy (Japan)", "", "").unwrap();
        assert_eq!(fc.colour, [0x01, 0x9f, 0x56]);
        let ki = home_shell(Platform::Snes, "Killer Instinct (Europe)", "", "").unwrap();
        assert_eq!(ki.colour, KILLER_INSTINCT);
    }

    #[test]
    fn publishers_own_shells_outside_japan() {
        let colour = |p, stem| home_shell(p, stem, "", "").unwrap().colour;
        let grey = HomeMould::Nes.art().colour;
        assert_eq!(colour(Platform::Nes, "Crystal Mines (USA)"), [0x9d, 0xc1, 0xd3]); // Color Dreams
        assert_eq!(colour(Platform::Nes, "Gauntlet (USA) (V1.1)"), [0x29, 0x2c, 0x30]); // Tengen
        assert_eq!(colour(Platform::Nes, "Bible Adventures (USA) (v1.5)"), [0x14, 0x14, 0x14]); // Wisdom Tree
        // Camerica in the US, Codemasters' black in Europe.
        assert_eq!(colour(Platform::Nes, "Micro Machines (USA)"), [0x62, 0x5e, 0x57]);
        assert_eq!(colour(Platform::Nes, "Micro Machines (Europe)"), [0x14, 0x14, 0x14]);
        // Nintendo's own Volleyball stays grey, though a Spanish one is black.
        assert_eq!(colour(Platform::Nes, "Volleyball (USA, Europe)"), grey);
        assert_eq!(colour(Platform::Nes, "Super Mario Bros. (World)"), grey);
        let nwc = home_shell(Platform::Nes, "Nintendo World Championships 1990 (USA)", "", "").unwrap();
        assert_eq!((nwc.colour, nwc.finish), (ZELDA_GOLD, ShellFinish::Glitter));
        // Red in the US only.
        assert_eq!(colour(Platform::Snes, "Doom (USA)"), [0xc9, 0x2b, 0x2b]);
        assert_eq!(colour(Platform::Snes, "Doom (Europe)"), HomeMould::Snes.art().colour);
        assert_eq!(colour(Platform::Snes, "Super Noah's Ark 3D (USA)"), [0x12, 0x12, 0x12]);
    }

    #[test]
    fn mould_names_are_the_shell_file_outlines() {
        for m in HomeMould::ALL {
            assert_eq!(m.name(), m.outline().name(), "{m:?}");
            assert_eq!(HomeMould::of_name(m.name()), Some(m));
            // Each disc case is its own system's: the jewel case the
            // PlayStation's, the UMD case the PSP's.
            let default = if m.system() == HomeSystem::Disc { m } else { HomeMould::default_of(m.system()) };
            assert_eq!(HomeMould::default_for(m.platform()), Some(default));
        }
    }

    #[test]
    fn psp_games_come_in_a_umd_case_and_may_wear_a_jewel_case() {
        assert_eq!(HomeMould::default_for(Platform::Psp), Some(HomeMould::Umd));
        assert_eq!(HomeMould::default_for(Platform::Psx), Some(HomeMould::JewelCase));
        // The case is shown as tall as a jewel case, the cover whole.
        let (_, _, lw, lh) = HomeMould::Umd.art().label;
        assert!((lw as f32 / lh as f32 - 0.565).abs() < 0.02);
        assert_eq!(slot_store::Outline::parse("umd"), Some(slot_store::Outline::Umd));
    }

    #[test]
    fn neo_geo_carts_wear_their_own_mould_with_a_small_landscape_label() {
        assert_eq!(HomeMould::default_for(Platform::NeoGeo), Some(HomeMould::NeoGeo));
        // A real AES label is a small landscape strip (~1.9:1), not the whole face.
        let (_, _, lw, lh) = HomeMould::NeoGeo.art().label;
        assert!((lw as f32 / lh as f32 - 1.9).abs() < 0.05, "{lw}x{lh}");
        let (w, h) = HomeMould::NeoGeo.size();
        assert!((w as f32 / h as f32 - 1.39).abs() < 0.03, "{w}x{h}");
        assert!(lw * lh * 4 < w * h, "the label stays well under a quarter of the face");
        assert_eq!(slot_store::Outline::parse("neogeo"), Some(slot_store::Outline::NeoGeo));
        assert_eq!(HomeMould::NeoGeo.outline().platform(), Some(Platform::NeoGeo));
    }

    #[test]
    fn n64_games_wear_their_own_cartridge_with_a_portrait_label_bay() {
        assert_eq!(HomeMould::default_for(Platform::N64), Some(HomeMould::N64));
        let (_, _, lw, lh) = HomeMould::N64.art().label;
        // A real N64 label (photographed 528 x 610) is portrait, ~0.86.
        assert!((lw as f32 / lh as f32 - 0.862).abs() < 0.02, "{lw}x{lh}");
        let (w, h) = HomeMould::N64.size();
        assert!((w as f32 / h as f32 - 1.32).abs() < 0.03, "{w}x{h}");
        assert_eq!(slot_store::Outline::parse("n64"), Some(slot_store::Outline::N64));
        assert_eq!(HomeMould::N64.outline().platform(), Some(Platform::N64));
    }

    #[test]
    fn fds_games_wear_their_own_disk_card_with_a_near_square_well() {
        assert_eq!(HomeMould::default_for(Platform::Fds), Some(HomeMould::Fds));
        // A real FDS front cover is 512x520 (0.985): the well shows it whole.
        let (_, _, lw, lh) = HomeMould::Fds.art().label;
        assert!((lw as f32 / lh as f32 - 512.0 / 520.0).abs() < 0.01);
        assert_eq!(slot_store::Outline::parse("fds"), Some(slot_store::Outline::Fds));
        assert_eq!(HomeMould::Fds.outline().platform(), Some(Platform::Fds));
        assert_eq!(HomeMould::Fds.platform(), Platform::Fds);
        assert_eq!(HomeMould::of_name("fds"), Some(HomeMould::Fds));
    }

    #[test]
    fn saturn_games_come_in_a_tall_case_whose_well_fits_the_libretro_box() {
        assert_eq!(HomeMould::default_for(Platform::Saturn), Some(HomeMould::Saturn));
        // The libretro Saturn Named_Boxart is 512 x 864 = 0.5926 (spine strip included).
        let (_, _, lw, lh) = HomeMould::Saturn.art().label;
        assert!((lw as f32 / lh as f32 - 0.5926).abs() < 0.005, "{lw}x{lh}");
        assert_eq!(slot_store::Outline::parse("saturn"), Some(slot_store::Outline::Saturn));
        assert_eq!(HomeMould::Saturn.outline().platform(), Some(Platform::Saturn));
        assert_eq!(HomeMould::of_name("saturn"), Some(HomeMould::Saturn));
        assert_eq!(HomeMould::Saturn.system(), HomeSystem::Saturn);
    }

    #[test]
    fn dreamcast_games_come_in_a_squarish_case_whose_well_fits_the_libretro_box() {
        assert_eq!(HomeMould::default_for(Platform::Dreamcast), Some(HomeMould::Dreamcast));
        // The libretro Dreamcast Named_Boxart is ~516 x 512 = 1.008.
        let (_, _, lw, lh) = HomeMould::Dreamcast.art().label;
        assert!((lw as f32 / lh as f32 - 1.008).abs() < 0.01, "{lw}x{lh}");
        assert_eq!(slot_store::Outline::parse("dreamcast"), Some(slot_store::Outline::Dreamcast));
        assert_eq!(HomeMould::Dreamcast.outline().platform(), Some(Platform::Dreamcast));
        assert_eq!(HomeMould::of_name("dreamcast"), Some(HomeMould::Dreamcast));
        assert_eq!(HomeMould::Dreamcast.system(), HomeSystem::Dreamcast);
    }

    #[test]
    fn ps2_games_come_in_a_dvd_case_with_a_portrait_well() {
        // A real keep case is 135 x 190 mm (0.711) and the cover fills its front.
        let (w, h) = HomeMould::Dvd.size();
        assert!((w as f32 / h as f32 - 0.711).abs() < 0.005, "{w}x{h}");
        let (_, _, cw, ch) = HomeMould::Dvd.art().label;
        assert!(cw * ch * 100 > w * h * 80, "the cover is most of the front");
        assert_eq!(HomeMould::default_for(Platform::Ps2), Some(HomeMould::Dvd));
        // The libretro PS2 boxart is portrait (~0.71): the well shows it whole.
        let (_, _, lw, lh) = HomeMould::Dvd.art().label;
        assert!((lw as f32 / lh as f32 - 0.71).abs() < 0.02);
        assert_eq!(slot_store::Outline::parse("dvd"), Some(slot_store::Outline::Dvd));
    }

    #[test]
    fn tg_cd_games_come_in_their_own_case_with_a_wide_black_spine() {
        assert_eq!(HomeMould::default_for(Platform::Tgcd), Some(HomeMould::TgCd));
        assert_eq!(HomeMould::default_for(Platform::Psx), Some(HomeMould::JewelCase));
        // The photographed case: 1.26 wide over tall, cover ~1.08, spine ~17% of the width.
        let (w, h) = HomeMould::TgCd.size();
        assert!((w as f32 / h as f32 - 1.26).abs() < 0.02, "{w}x{h}");
        let (lx, _, lw, lh) = HomeMould::TgCd.art().label;
        assert!((lw as f32 / lh as f32 - 1.078).abs() < 0.03, "{lw}x{lh}");
        assert!(lx as f32 / w as f32 > 0.15, "the spine is wider than a PlayStation case's");
        assert_eq!(slot_store::Outline::parse("tgcd"), Some(slot_store::Outline::TgCd));
        assert_eq!(HomeMould::TgCd.outline().platform(), Some(Platform::Tgcd));
        assert_eq!(HomeMould::of_name("tgcd"), Some(HomeMould::TgCd));
        assert_eq!(HomeMould::TgCd.system(), HomeSystem::Disc);
        assert_eq!(HomeMould::TgCd.platform(), Platform::Tgcd);
    }

    #[test]
    fn every_mould_decodes_at_its_size() {
        for m in HomeMould::ALL {
            let (w, h) = m.size();
            assert_eq!(neutral(m).len(), (w * h * 4) as usize, "{m:?}");
            assert_eq!(board_rgba(m, true).len(), (w * h * 4) as usize, "{m:?}");
            assert!(mask(m).iter().any(|a| *a == 255));
            let (lx, ly, lw, lh) = m.art().label;
            assert!(lx + lw <= w && ly + lh <= h, "{m:?} label");
        }
    }
}
