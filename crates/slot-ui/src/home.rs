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
            HomeMould::Box | HomeMould::BoxJp => Platform::N64,
            HomeMould::BoxFds => Platform::Fds,
            HomeMould::Saturn | HomeMould::BoxSq => Platform::Saturn,
            HomeMould::Dreamcast => Platform::Dreamcast,
            HomeMould::NeoGeoPocket => Platform::Ngp,
            HomeMould::WonderSwan | HomeMould::WonderSwanColor => Platform::Ws,
            HomeMould::TgCd => Platform::Tgcd,
            // Any disc system's; the PlayStation's stands for them (see is_disc_platform).
            HomeMould::Disc => Platform::Psx,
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
            // 3.0.13: the N64 and FDS show their BOX ART in a box (the drawn
            // cartridges and disk did not look right on device; the old moulds stay
            // selectable in code but are no one's default). N64 and FDS: the plain box.
            Platform::N64 => Some(HomeMould::Box),
            // PS2 games come in a tall DVD case, the cover shown whole.
            Platform::Ps2 => Some(HomeMould::Dvd),
            // A Neo Geo (AES style) cartridge, drawn by tools/home-art/neogeo.py.
            Platform::NeoGeo => Some(HomeMould::NeoGeo),
            Platform::Fds => Some(HomeMould::BoxFds),
            // Saturn and Dreamcast games come in jewel cases, the cover shown whole.
            Platform::Saturn => Some(HomeMould::Saturn),
            Platform::Dreamcast => Some(HomeMould::Dreamcast),
            // The Neo Geo Pocket and WonderSwan carts: upstream slot.'s 3.0 art.
            Platform::Ngp => Some(HomeMould::NeoGeoPocket),
            Platform::Ws => Some(HomeMould::WonderSwan),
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
            HomeMould::Box => Outline::Box,
            HomeMould::BoxFds => Outline::BoxFds,
            HomeMould::BoxJp => Outline::BoxJp,
            HomeMould::BoxSq => Outline::BoxSq,
            HomeMould::Saturn => Outline::Saturn,
            HomeMould::Dreamcast => Outline::Dreamcast,
            HomeMould::TgCd => Outline::TgCd,
            HomeMould::Disc => Outline::Disc,
            HomeMould::NeoGeoPocket => Outline::NeoGeoPocket,
            HomeMould::WonderSwan => Outline::WonderSwan,
            HomeMould::WonderSwanColor => Outline::WonderSwanColor,
        }
    }

    pub fn of_outline(outline: Outline) -> Option<HomeMould> {
        HomeMould::ALL.into_iter().find(|m| m.outline() == outline)
    }
}

/// The systems whose games are discs: any of them may wear the bare-disc mould.
pub fn is_disc_platform(platform: Platform) -> bool {
    matches!(
        platform,
        Platform::Psx | Platform::Tgcd | Platform::Psp | Platform::Ps2 | Platform::Saturn | Platform::Dreamcast
    )
}

/// The mould a home console cart is drawn with: the one its shell names
/// when it belongs to that system, else the system's own.
pub fn home_mould_of(cart: &Cart) -> Option<HomeMould> {
    let default = HomeMould::default_for(cart.platform)?;
    Some(
        cart.shell
            .and_then(|choice| HomeMould::of_outline(choice.outline))
            // Any disc system may use a shared disc case, and any may use
            // the bare disc. This includes Saturn/Dreamcast Studio picks;
            // their regional defaults are not in HomeSystem::Disc.
            .filter(|m| {
                m.platform() == cart.platform
                    || m.system() == HomeSystem::Disc && is_disc_platform(cart.platform)
                    || *m == HomeMould::Disc && is_disc_platform(cart.platform)
            })
            .unwrap_or(default),
    )
}

/// 3.0.13: the systems whose shelf item is always the game's BOX ART in a
/// box-shaped case (FDS and N64 in a plain box, PS2 in its DVD case, PlayStation
/// in its jewel case since 3.0.14, Saturn and Dreamcast in their cases since
/// 3.0.15): never a cartridge, disk or disc scan, and never the automatic bare
/// disc. (A shape picked in Cart Studio still wins.)
pub fn is_box_art_platform(platform: Platform) -> bool {
    matches!(
        platform,
        Platform::Fds | Platform::N64 | Platform::Ps2 | Platform::Psx | Platform::Saturn | Platform::Dreamcast
    )
}

/// The shell a disc system's game wears automatically when it has disc art:
/// the bare disc in its plain silver. None for a system that has no discs, or
/// that shows box art only (PS2 since 3.0.13, PlayStation 3.0.14, Saturn and
/// Dreamcast 3.0.15): so today only PSP and TurboGrafx-CD, whose disc art the
/// app does not fetch, could take it.
pub fn disc_shell(platform: Platform) -> Option<ShellChoice> {
    (is_disc_platform(platform) && !is_box_art_platform(platform)).then(|| ShellChoice {
        outline: Outline::Disc,
        colour: HomeMould::Disc.art().colour,
        finish: ShellFinish::Solid,
    })
}

/// Whether a label file is disc art (a printed disc face, as against a box):
/// Android writes `<label>.kind` = `disc` beside a label it took from a disc
/// scan (CartArt.markKind). No file, no sidecar or any other word: a box or
/// cart label.
pub fn label_is_disc(label: Option<&std::path::Path>) -> bool {
    let Some(label) = label.filter(|l| l.is_file()) else { return false };
    std::fs::read_to_string(label.with_extension("kind")).is_ok_and(|kind| kind.trim() == "disc")
}

/// A label that 3.0.12 saved from a cart or disc scan (its `.kind` sidecar says
/// `cart` or `disc`) for a box-art system: it is stale now and is not drawn
/// (the app fetches the box art again and replaces it, dropping the sidecar).
pub fn stale_media_label(platform: Platform, label: Option<&std::path::Path>) -> bool {
    let Some(label) = label.filter(|l| l.is_file()) else { return false };
    is_box_art_platform(platform)
        && std::fs::read_to_string(label.with_extension("kind")).is_ok_and(|k| matches!(k.trim(), "cart" | "disc"))
}

/// The automatic shell of a disc system's game given its label: the bare
/// disc when the label is disc art, otherwise None (its case, as ever).
pub fn disc_art_shell(platform: Platform, label: Option<&std::path::Path>) -> Option<ShellChoice> {
    disc_shell(platform).filter(|_| label_is_disc(label))
}

/// Brings a disc system's cart in line with its label's kind: a cart that
/// wears no shell choice of its own (none, or the automatic disc) shows the
/// disc when the label is disc art and its case otherwise; a shape Cart
/// Studio picked stays. True when the cart's shell changed (its face needs
/// drawing again, and its size may differ).
pub fn refresh_disc_shell(cart: &mut Cart) -> bool {
    let Some(auto) = disc_shell(cart.platform) else { return false };
    if cart.shell.is_some_and(|s| s != auto) {
        return false;
    }
    let new = disc_art_shell(cart.platform, cart.label.as_deref());
    let changed = new != cart.shell;
    cart.shell = new;
    changed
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
    CACHE[m.index()].get_or_init(|| match m.art().silhouette {
        Some(png) => {
            let (w, h) = m.size();
            decoded(png, w, h).iter().skip(3).step_by(4).copied().collect()
        }
        None => neutral(m).iter().skip(3).step_by(4).copied().collect(),
    })
}

/// A clear shell's opacity at panel density, one byte a texel, where the
/// mould has its own (see `MouldArt::opacity`).
pub(crate) fn dense_opacity(m: HomeMould) -> Option<Arc<Vec<u8>>> {
    let (w, h) = m.size();
    let rgba = crate::bitmaps::dense_png(m.art().opacity?, w, h);
    Some(Arc::new(rgba.iter().step_by(4).copied().collect()))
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
            let big = match m.art().silhouette {
                Some(png) => {
                    let (w, h) = m.size();
                    crate::bitmaps::dense_png(png, w, h)
                }
                None => crate::bitmaps::dense_shell(crate::bitmaps::Mould::Home(m), false),
            };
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
        Platform::Ngp => HomeSystem::NeoGeoPocket,
        Platform::Ws => HomeSystem::WonderSwan,
        // Box-art platforms can still pick a regional case by the file name.
        // N64 Japan gets the portrait box; Saturn Japan the square case.
        Platform::N64 => HomeSystem::Box,
        Platform::Saturn => HomeSystem::Saturn,
        // One plain shell for every other disc/system: no regional or publisher shells.
        Platform::Gba | Platform::Gb | Platform::Gbc | Platform::Psx | Platform::Tgcd | Platform::Psp
        | Platform::Ps2 | Platform::NeoGeo | Platform::Fds | Platform::Dreamcast => return None,
    };
    let (mould, colour, glitter) = home_pick(system, stem, region, maker);
    let finish = if glitter { ShellFinish::Glitter } else { ShellFinish::Solid };
    Some(ShellChoice { outline: mould.outline(), colour, finish })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cart::body_of;
    use crate::cart::Body;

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
    fn japan_only_names_pick_the_regional_n64_and_saturn_boxes() {
        assert_eq!(mould(Platform::N64, "Wonder Project J2 (Japan)", "", ""), HomeMould::BoxJp);
        assert_eq!(mould(Platform::N64, "Diddy Kong Racing (USA)", "", ""), HomeMould::Box);
        assert_eq!(mould(Platform::N64, "Untagged N64 Hack", "", ""), HomeMould::Box);
        assert_eq!(mould(Platform::N64, "Shared Release (Japan, USA)", "", ""), HomeMould::Box);
        assert_eq!(mould(Platform::Saturn, "Devil Summoner (Japan)", "", ""), HomeMould::BoxSq);
        assert_eq!(mould(Platform::Saturn, "Radiant Silvergun (USA)", "", ""), HomeMould::Saturn);
        assert_eq!(mould(Platform::Saturn, "Untagged Saturn Hack", "", ""), HomeMould::Saturn);
        assert_eq!(mould(Platform::Saturn, "Shared Release (Japan, Europe)", "", ""), HomeMould::Saturn);
    }

    #[test]
    fn disc_and_cart_header_regions_pick_the_japanese_boxes() {
        // An untagged Japanese Saturn disc (region read from IP.BIN) gets the square case.
        assert_eq!(mould(Platform::Saturn, "RSG_EX_SAT", "J", ""), HomeMould::BoxSq);
        assert_eq!(mould(Platform::Saturn, "RSG_EX_SAT", "", ""), HomeMould::Saturn);
        assert_eq!(mould(Platform::Saturn, "RSG_EX_SAT", "U", ""), HomeMould::Saturn);
        assert_eq!(mould(Platform::Saturn,
            "Castlevania Symphony of the Night (Ultimate v1.9b)[PS1 script]", "J", ""), HomeMould::BoxSq);
        assert_eq!(mould(Platform::N64, "Untagged N64 Hack", "J", ""), HomeMould::BoxJp);
        assert_eq!(mould(Platform::N64, "Untagged N64 Hack", "U", ""), HomeMould::Box);
        // A translation with a US header keeps the US mould; the name's tag still wins.
        assert_eq!(mould(Platform::Nes, "Untagged Game (English v1.0)", "U", ""), HomeMould::Nes);
        assert_eq!(mould(Platform::Saturn, "Untagged Game (English v1.0)", "U", ""), HomeMould::Saturn);
        assert_eq!(mould(Platform::Saturn, "Some Game (USA)", "J", ""), HomeMould::Saturn);
        assert_eq!(mould(Platform::N64, "Some Game (USA)", "J", ""), HomeMould::Box);
        // A translation whose header says E is not forced to Japan either.
        assert_eq!(mould(Platform::Saturn, "Untagged Game (English v1.0)", "E", ""), HomeMould::Saturn);
    }

    #[test]
    fn fan_translations_count_as_japan_after_name_tags_and_headers() {
        assert_eq!(mould(Platform::Nes, "Adventure Island 4 (English v1.0)", "", ""), HomeMould::Famicom);
        assert_eq!(mould(Platform::Nes, "Adventure Island 4 (English v1.0)", "U", ""), HomeMould::Nes);
        assert_eq!(mould(Platform::Nes, "Adventure Island 4 (English v1.0)", "J", ""), HomeMould::Famicom);
        assert_eq!(mould(Platform::Nes, "Adventure Island 4 (USA) (English v1.0)", "J", ""), HomeMould::Nes);
        assert_eq!(mould(Platform::Nes, "Untagged Ordinary Game", "", ""), HomeMould::Nes);
        assert_eq!(mould(Platform::Snes, "Tales of Phantasia [T-En]", "U", ""), HomeMould::SnesUs);
        assert_eq!(mould(Platform::Snes, "Tales of Phantasia [T-En]", "", ""), HomeMould::Snes);
        assert_eq!(mould(Platform::Snes, "Tales of Phantasia (USA) [T-En]", "J", ""), HomeMould::SnesUs);
        assert_eq!(mould(Platform::Md, "Bare Knuckle III (English v1.0)", "U", ""), HomeMould::MegaDrive);
        assert_eq!(mould(Platform::Md, "Bare Knuckle III (English v1.0)", "", ""), HomeMould::MegaDriveJp);
        assert_eq!(mould(Platform::Md, "Bare Knuckle III (USA) (English v1.0)", "J", ""), HomeMould::MegaDrive);
        assert_eq!(mould(Platform::N64, "Wonder Project J2 (English v1.0)", "", ""), HomeMould::BoxJp);
        assert_eq!(mould(Platform::N64, "Diddy Kong Racing (USA) (English v1.0)", "", ""), HomeMould::Box);
        assert_eq!(mould(Platform::Saturn, "Devil Summoner (English v1.0)", "", ""), HomeMould::BoxSq);
        assert_eq!(mould(Platform::Saturn, "Radiant Silvergun (USA) (English v1.0)", "", ""), HomeMould::Saturn);
        // An explicit region outside J/U/E also beats the translation fallback.
        assert_eq!(mould(Platform::Nes, "Game (Korea) [T-En]", "J", ""), HomeMould::Nes);
        assert_eq!(mould(Platform::N64, "Game (Korea) [T-En]", "J", ""), HomeMould::Box);
        assert_eq!(mould(Platform::Saturn, "Game (Korea) [T-En]", "J", ""), HomeMould::Saturn);
        assert_eq!(mould(Platform::N64, "Game (Taiwan) [T-En]", "J", ""), HomeMould::Box);
        // ArtGuess's combined short USA tags keep their old meaning too, in any case.
        assert_eq!(mould(Platform::Snes, "Game (UE) [T-En]", "J", ""), HomeMould::SnesUs);
        assert_eq!(mould(Platform::Snes, "Game (ue) [T-En]", "J", ""), HomeMould::SnesUs);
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
            // The bare disc is no system's default: it is chosen per game.
            if m == HomeMould::Disc {
                assert_eq!(slot_store::Outline::parse("disc"), Some(slot_store::Outline::Disc));
                continue;
            }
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
    fn neo_geo_carts_wear_slots_own_aes_mould_with_the_label_at_the_top() {
        assert_eq!(HomeMould::default_for(Platform::NeoGeo), Some(HomeMould::NeoGeo));
        // 3.0.13: upstream slot.'s AES cart (312 x 226): the label well is 47% of the
        // face's width and 43% of its height, flush with its top, centred.
        let (lx, ly, lw, lh) = HomeMould::NeoGeo.art().label;
        let (w, h) = HomeMould::NeoGeo.size();
        assert_eq!((w, h), (312, 226));
        assert_eq!((lx, ly, lw, lh), (84, 1, 145, 97));
        assert!((lw as f32 / w as f32 - 0.47).abs() < 0.01 && (lh as f32 / h as f32 - 0.43).abs() < 0.01);
        assert!(((lx + lw / 2) as f32 - w as f32 / 2.0).abs() < 2.0, "the well is centred");
        // The silhouette and clear-shell opacity ship with the mould.
        assert!(HomeMould::NeoGeo.art().silhouette.is_some() && HomeMould::NeoGeo.art().opacity.is_some());
        assert_eq!(mask(HomeMould::NeoGeo).len(), (w * h) as usize);
        assert_eq!(slot_store::Outline::parse("neogeo"), Some(slot_store::Outline::NeoGeo));
        assert_eq!(HomeMould::NeoGeo.outline().platform(), Some(Platform::NeoGeo));
    }

    #[test]
    fn n64_cartridge_mould_is_still_there_but_no_default() {
        // 3.0.13: N64 games show their box art in the plain box.
        assert_eq!(HomeMould::default_for(Platform::N64), Some(HomeMould::Box));
        let (_, _, lw, lh) = HomeMould::N64.art().label;
        // A real N64 label (photographed 528 x 610) is portrait, ~0.86.
        assert!((lw as f32 / lh as f32 - 0.862).abs() < 0.02, "{lw}x{lh}");
        let (w, h) = HomeMould::N64.size();
        assert!((w as f32 / h as f32 - 1.32).abs() < 0.03, "{w}x{h}");
        assert_eq!(slot_store::Outline::parse("n64"), Some(slot_store::Outline::N64));
        assert_eq!(HomeMould::N64.outline().platform(), Some(Platform::N64));
    }

    #[test]
    fn fds_disk_card_mould_is_still_there_but_no_default() {
        assert_eq!(HomeMould::default_for(Platform::Fds), Some(HomeMould::BoxFds));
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
    fn japan_n64_and_saturn_moulds_fit_their_measured_cover_ratios() {
        assert_eq!(HomeMould::BoxJp.size(), (312, 425));
        assert_eq!(HomeMould::BoxJp.art().label, (12, 12, 288, 401));
        let (_, _, jw, jh) = HomeMould::BoxJp.art().label;
        assert!((jw as f32 / jh as f32 - 0.72).abs() < 0.0072, "{jw}x{jh}");
        assert_eq!(HomeMould::BoxSq.size(), (312, 312));
        assert_eq!(HomeMould::BoxSq.art().label, (12, 12, 288, 288));
        let (_, _, sw, sh) = HomeMould::BoxSq.art().label;
        assert!((sw as f32 / sh as f32 - 1.0).abs() < 0.01, "{sw}x{sh}");
        assert_eq!(HomeMould::BoxJp.platform(), Platform::N64);
        assert_eq!(HomeMould::BoxSq.platform(), Platform::Saturn);
        assert_eq!(HomeMould::BoxJp.system(), HomeSystem::BoxJp);
        assert_eq!(HomeMould::BoxSq.system(), HomeSystem::BoxSq);
        assert_eq!(HomeMould::default_of(HomeSystem::BoxJp), HomeMould::Box);
        assert_eq!(HomeMould::default_of(HomeSystem::BoxSq), HomeMould::Saturn);
        assert_eq!(slot_store::Outline::parse("boxjp"), Some(slot_store::Outline::BoxJp));
        assert_eq!(slot_store::Outline::parse("boxsq"), Some(slot_store::Outline::BoxSq));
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
        // The case keeps its 1.26 shape and wide spine; 3.0.16 makes the cover well square.
        let (w, h) = HomeMould::TgCd.size();
        assert!((w as f32 / h as f32 - 1.26).abs() < 0.02, "{w}x{h}");
        let (lx, _, lw, lh) = HomeMould::TgCd.art().label;
        assert_eq!((lw, lh), (232, 232));
        assert!((lw as f32 / lh as f32 - 1.0).abs() < 0.01, "{lw}x{lh}");
        assert!(lx as f32 / w as f32 > 0.15, "the spine is wider than a PlayStation case's");
        assert_eq!(slot_store::Outline::parse("tgcd"), Some(slot_store::Outline::TgCd));
        assert_eq!(HomeMould::TgCd.outline().platform(), Some(Platform::Tgcd));
        assert_eq!(HomeMould::of_name("tgcd"), Some(HomeMould::TgCd));
        assert_eq!(HomeMould::TgCd.system(), HomeSystem::Disc);
        assert_eq!(HomeMould::TgCd.platform(), Platform::Tgcd);
    }


    fn disc_cart(platform: Platform, label: Option<std::path::PathBuf>) -> Cart {
        Cart {
            platform,
            stem: "Game (USA)".into(),
            rom: "game.chd".into(),
            label,
            title: "Game".into(),
            code: String::new(),
            shell: None,
            battery: false,
        }
    }

    /// A label file in a fresh directory, with a `.kind` sidecar when given.
    fn label_in(name: &str, kind: Option<&str>) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("slot-disc-{name}-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let label = dir.join("abc.png");
        std::fs::write(&label, b"png").unwrap();
        match kind {
            Some(kind) => std::fs::write(dir.join("abc.kind"), kind).unwrap(),
            None => drop(std::fs::remove_file(dir.join("abc.kind"))),
        }
        label
    }

    #[test]
    fn the_disc_mould_is_a_round_312_square_with_a_hub_hole_and_a_clear_ring() {
        assert_eq!(HomeMould::Disc.size(), (312, 312));
        assert_eq!(HomeMould::of_name("disc"), Some(HomeMould::Disc));
        assert_eq!(HomeMould::Disc.system(), HomeSystem::Disc);
        let (lx, ly, lw, lh) = HomeMould::Disc.art().label;
        assert_eq!((lw, lh), (300, 300), "the whole printed face, a square");
        assert_eq!((lx, ly), (6, 6));
        // The silhouette: opaque on the rim, clear ring half-covered, hole and corners empty.
        let (w, _) = HomeMould::Disc.size();
        let at = |x: u32, y: u32| mask(HomeMould::Disc)[(y * w + x) as usize];
        assert_eq!(at(0, 0), 0, "corner");
        assert_eq!(at(156, 156), 0, "hub hole");
        assert_eq!(at(156, 4), 255, "rim");
        assert_eq!(at(156, 156 - 30), 128, "clear stacking ring");
        assert_eq!(at(156 + 100, 156), 255, "the face");
    }

    #[test]
    fn the_label_kind_sidecar_makes_a_disc_system_game_wear_the_disc() {
        let disc = label_in("disc", Some("disc"));
        let cart_art = label_in("cart", Some("cart"));
        let box_art = label_in("box", None);
        for platform in [Platform::Psp, Platform::Tgcd] {
            let mut cart = disc_cart(platform, Some(disc.clone()));
            assert!(refresh_disc_shell(&mut cart), "{platform:?}");
            assert_eq!(home_mould_of(&cart), Some(HomeMould::Disc), "{platform:?}");
            assert_eq!(body_of(&cart), Body::Home(HomeMould::Disc));
            // No disc art (a box, or cart art): the case it always had.
            for label in [Some(cart_art.clone()), Some(box_art.clone()), None] {
                let mut cart = disc_cart(platform, label);
                assert!(!refresh_disc_shell(&mut cart));
                assert_eq!(home_mould_of(&cart), HomeMould::default_for(platform), "{platform:?}");
            }
        }
        // PS2 shows box art only (3.0.13): a stale disc sidecar never makes it a disc,
        // and the stale scan is not drawn.
        let mut ps2 = disc_cart(Platform::Ps2, Some(disc.clone()));
        assert!(!refresh_disc_shell(&mut ps2));
        assert_eq!(home_mould_of(&ps2), Some(HomeMould::Dvd));
        assert!(stale_media_label(Platform::Ps2, Some(&disc)));
        assert!(stale_media_label(Platform::N64, Some(&cart_art)));
        assert!(!stale_media_label(Platform::N64, Some(&box_art)));
        // PlayStation shows box art only since 3.0.14: a disc scan is stale and never a disc.
        assert!(stale_media_label(Platform::Psx, Some(&disc)));
        let mut psx = disc_cart(Platform::Psx, Some(disc.clone()));
        assert!(!refresh_disc_shell(&mut psx));
        assert_eq!(home_mould_of(&psx), Some(HomeMould::JewelCase));
        // Saturn and Dreamcast show box art only since 3.0.15: likewise.
        for (platform, case) in [(Platform::Saturn, HomeMould::Saturn), (Platform::Dreamcast, HomeMould::Dreamcast)] {
            assert!(stale_media_label(platform, Some(&disc)), "{platform:?}");
            assert!(stale_media_label(platform, Some(&cart_art)), "{platform:?}");
            assert!(!stale_media_label(platform, Some(&box_art)), "{platform:?}");
            let mut cart = disc_cart(platform, Some(disc.clone()));
            assert!(!refresh_disc_shell(&mut cart), "{platform:?}");
            assert_eq!(cart.shell, None);
            assert_eq!(home_mould_of(&cart), Some(case), "{platform:?}");
            assert_eq!(body_of(&cart), Body::Home(case));
        }
        assert!(!stale_media_label(Platform::Psp, Some(&disc)));
        // A sidecar without its label file is stale: still a case.
        let mut gone = disc_cart(Platform::Ps2, Some(disc.with_file_name("missing.png")));
        assert!(!refresh_disc_shell(&mut gone));
        assert_eq!(home_mould_of(&gone), Some(HomeMould::Dvd));
        // Cartridge systems never wear the disc.
        let mut n64 = disc_cart(Platform::N64, Some(disc));
        assert!(!refresh_disc_shell(&mut n64));
        assert_eq!(disc_shell(Platform::N64), None);
        assert_eq!(home_mould_of(&n64), Some(HomeMould::Box));
    }

    #[test]
    fn box_art_systems_wear_a_box_shaped_case() {
        // FDS, N64, PS2 and PlayStation show box art whole: no cartridge, disk or round disc.
        // Each box is the shape of its libretro box art (measured 3.0.14): N64 1.37-1.43,
        // FDS 0.89-1.03, PS2 0.70, PlayStation 1.00.
        assert_eq!(HomeMould::default_for(Platform::Fds), Some(HomeMould::BoxFds));
        assert_eq!(HomeMould::default_for(Platform::N64), Some(HomeMould::Box));
        assert_eq!(HomeMould::default_for(Platform::Psx), Some(HomeMould::JewelCase));
        assert_eq!(HomeMould::default_for(Platform::NeoGeo), Some(HomeMould::NeoGeo));
        assert_eq!(HomeMould::default_for(Platform::Ps2), Some(HomeMould::Dvd));
        let (_, _, lw, lh) = HomeMould::Box.art().label;
        assert!((lw as f32 / lh as f32 - 1.40).abs() < 0.03, "{lw}x{lh}");
        let (_, _, fw, fh) = HomeMould::BoxFds.art().label;
        assert!((fw as f32 / fh as f32 - 0.98).abs() < 0.03, "{fw}x{fh}");
        let (_, _, jw, jh) = HomeMould::JewelCase.art().label;
        assert!((jw as f32 / jh as f32 - 1.0).abs() < 0.02, "{jw}x{jh}");
        let (_, _, dw, dh) = HomeMould::Dvd.art().label;
        assert!((dw as f32 / dh as f32 - 0.705).abs() < 0.02, "{dw}x{dh}");
        assert_eq!(slot_store::Outline::parse("box"), Some(slot_store::Outline::Box));
        assert_eq!(slot_store::Outline::parse("boxfds"), Some(slot_store::Outline::BoxFds));
        assert_eq!(HomeMould::of_name("box"), Some(HomeMould::Box));
        assert_eq!(HomeMould::of_name("boxfds"), Some(HomeMould::BoxFds));
        assert_eq!(HomeMould::BoxFds.outline().platform(), Some(Platform::Fds));
        // A disc sidecar never turns them into a disc.
        for p in [Platform::Fds, Platform::N64, Platform::Saturn, Platform::Dreamcast] {
            assert_eq!(disc_shell(p), None);
            let mut cart = disc_cart(p, None);
            assert!(!refresh_disc_shell(&mut cart));
        }
    }

    #[test]
    fn cart_studio_japan_shapes_are_accepted_only_on_their_own_platform() {
        for (platform, outline, expected) in [
            (Platform::N64, Outline::BoxJp, HomeMould::BoxJp),
            (Platform::Saturn, Outline::BoxSq, HomeMould::BoxSq),
            // A shape from another platform is filtered back to the default.
            (Platform::N64, Outline::BoxSq, HomeMould::Box),
            (Platform::Saturn, Outline::BoxJp, HomeMould::Saturn),
        ] {
            let mut cart = disc_cart(platform, None);
            cart.shell = Some(ShellChoice { outline, colour: [1, 2, 3], finish: ShellFinish::Solid });
            assert_eq!(home_mould_of(&cart), Some(expected), "{platform:?} {outline:?}");
        }
    }

    #[test]
    fn a_shelf_mixes_discs_and_cases_and_follows_the_label_when_it_changes() {
        let disc = label_in("mix-disc", Some("disc"));
        let mut with = disc_cart(Platform::Psp, Some(disc.clone()));
        let mut without = disc_cart(Platform::Psp, None);
        refresh_disc_shell(&mut with);
        refresh_disc_shell(&mut without);
        assert_eq!(body_of(&with), Body::Home(HomeMould::Disc));
        assert_eq!(body_of(&without), Body::Home(HomeMould::default_for(Platform::Psp).unwrap()));
        assert_ne!(crate::cart::shelf_box_for(&with), crate::cart::shelf_box_for(&without));
        // The disc stands as tall as a jewel case (276 at 1.2x).
        let (dw, dh) = crate::cart::shelf_box(Body::Home(HomeMould::Disc));
        assert!((dh - 331.2).abs() < 0.5 && (dw - dh).abs() < 0.5, "{dw}x{dh}");
        // The label turns out to be a box (Cart Studio replaced it): the case returns.
        std::fs::write(disc.with_extension("kind"), "cart").unwrap();
        assert!(refresh_disc_shell(&mut with));
        assert_eq!(body_of(&with), Body::Home(HomeMould::default_for(Platform::Psp).unwrap()));
    }

    #[test]
    fn a_shape_cart_studio_picked_beats_the_disc_art() {
        let disc = label_in("studio", Some("disc"));
        let case = ShellChoice { outline: Outline::Dvd, colour: [10, 10, 10], finish: ShellFinish::Solid };
        let mut cart = disc_cart(Platform::Ps2, Some(disc.clone()));
        cart.shell = Some(case);
        assert!(!refresh_disc_shell(&mut cart));
        assert_eq!(home_mould_of(&cart), Some(HomeMould::Dvd));
        // And the disc can be picked on a game that has only a box, Saturn and
        // Dreamcast (box art in the case by default since 3.0.15) included:
        // the pick survives the label refresh and stale-scan checks.
        let picked = ShellChoice { outline: Outline::Disc, colour: HomeMould::Disc.art().colour, finish: ShellFinish::Solid };
        for platform in [Platform::Saturn, Platform::Dreamcast] {
            let mut box_game = disc_cart(platform, None);
            box_game.shell = Some(picked);
            assert!(!refresh_disc_shell(&mut box_game), "{platform:?}");
            assert_eq!(box_game.shell, Some(picked));
            assert_eq!(home_mould_of(&box_game), Some(HomeMould::Disc), "{platform:?}");
            let mut with_scan = disc_cart(platform, Some(disc.clone()));
            with_scan.shell = Some(picked);
            assert!(!refresh_disc_shell(&mut with_scan), "{platform:?}");
            assert_eq!(home_mould_of(&with_scan), Some(HomeMould::Disc), "{platform:?}");
        }
        // Shared disc cases are deliberate Studio shapes on these systems too,
        // not a colour edit for the regional automatic case.
        for platform in [Platform::Saturn, Platform::Dreamcast] {
            let mut picked_case = disc_cart(platform, None);
            picked_case.shell = Some(ShellChoice { outline: Outline::JewelCase, colour: [10, 10, 10], finish: ShellFinish::Solid });
            assert_eq!(home_mould_of(&picked_case), Some(HomeMould::JewelCase), "{platform:?}");
        }
        // Not on a cartridge system's cart, whatever its shell says.
        let mut nes = disc_cart(Platform::Nes, None);
        nes.shell = disc_shell(Platform::Psx);
        assert_eq!(home_mould_of(&nes), Some(HomeMould::Nes));
    }

    #[test]
    fn neo_geo_pocket_and_wonderswan_carts() {
        assert_eq!(HomeMould::default_for(Platform::Ngp), Some(HomeMould::NeoGeoPocket));
        assert_eq!(HomeMould::default_for(Platform::Ws), Some(HomeMould::WonderSwan));
        assert_eq!(HomeMould::NeoGeoPocket.platform(), Platform::Ngp);
        assert_eq!((HomeMould::WonderSwan.platform(), HomeMould::WonderSwanColor.platform()), (Platform::Ws, Platform::Ws));
        assert_eq!(HomeMould::of_name("wonderswan-color"), Some(HomeMould::WonderSwanColor));
        assert_eq!(HomeMould::of_outline(Outline::WonderSwanColor), Some(HomeMould::WonderSwanColor));
        let ngp = home_shell(Platform::Ngp, "Metal Slug 1st Mission (World)", "", "").unwrap();
        assert_eq!((ngp.outline, ngp.finish), (Outline::NeoGeoPocket, ShellFinish::Solid));
        let ws = home_shell(Platform::Ws, "Gunpey (Japan)", "", "").unwrap();
        assert_eq!(ws.outline, Outline::WonderSwan);
        // The WonderSwan's board has one core and no printed sockets, but its
        // cart opens like a PlayStation's (so X toggles the file name band):
        // its board and the Pocket's both draw without panicking.
        let cart = |platform, shell: ShellChoice| Cart {
            platform,
            stem: "Test".into(),
            rom: "content://x/y".into(),
            label: None,
            title: "Test".into(),
            code: String::new(),
            shell: Some(shell),
            battery: false,
        };
        for c in [cart(Platform::Ws, ws), cart(Platform::Ws, ShellChoice { outline: Outline::WonderSwanColor, ..ws }), cart(Platform::Ngp, ngp)] {
            let face = crate::board_face(&c);
            assert_eq!(face.rgba.len(), (face.w * face.h * 4) as usize, "{:?}", c.platform);
            assert!(face.rgba.iter().any(|b| *b != 0));
        }
        assert!(ngp_and_ws_chip_faces_decode());
        // A WonderSwan Color cart picked in Cart Studio keeps its own mould.
        let color = ShellChoice { outline: Outline::WonderSwanColor, colour: [145, 148, 148], finish: ShellFinish::Clear };
        assert_eq!(home_mould_of(&cart(Platform::Ws, color)), Some(HomeMould::WonderSwanColor));
        // Not on a NES cart.
        assert_eq!(home_mould_of(&cart(Platform::Nes, color)), Some(HomeMould::Nes));
        assert!(HomeMould::WonderSwanColor.art().opacity.is_some() && HomeMould::WonderSwan.art().single_core);
        assert!(!HomeMould::NeoGeoPocket.art().single_core);
    }

    fn ngp_and_ws_chip_faces_decode() -> bool {
        [Platform::Ngp, Platform::Ws].into_iter().all(|p| {
            let face = crate::home_chip_face(p, None);
            face.rgba.len() == (face.w * face.h * 4) as usize
        })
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
