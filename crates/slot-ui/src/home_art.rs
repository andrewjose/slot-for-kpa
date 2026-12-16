//! The NES / Famicom, Super Nintendo and Mega Drive moulds: their art, where
//! things sit on them, and which one (and which colour) a game's cart came in.
//!
//! Nothing here depends on slot-store, so Cart Studio compiles this very file
//! (by `#[path]`) and draws the same shells, wells and automatic choices the
//! device does. It needs only `crate::cart::label_tags`, which both have.

use std::collections::HashMap;
use std::sync::OnceLock;

use unicode_normalization::UnicodeNormalization;

/// The three home consoles, and the disc systems (one CD case).
#[derive(Copy, Clone, PartialEq, Eq, Hash, Debug)]
pub enum HomeSystem {
    Nes,
    Snes,
    Md,
    Disc,
    NeoGeo,
    N64,
    Fds,
    Box,
    BoxFds,
    BoxJp,
    BoxSq,
    Saturn,
    Dreamcast,
    NeoGeoPocket,
    WonderSwan,
}

#[derive(Copy, Clone, PartialEq, Eq, Hash, Debug)]
pub enum HomeMould {
    Nes,
    Famicom,
    FamicomNamco,
    FamicomKonami,
    Snes,
    SnesUs,
    MegaDrive,
    MegaDriveJp,
    MegaDriveEa,
    JewelCase,
    /// A PSP game's tall UMD keep case.
    Umd,
    /// The Neo Geo AES cart (3.0.13: slot.'s own, the label at the top, flush).
    NeoGeo,
    /// A PlayStation 2 DVD keep case, drawn by tools/home-art/dvdcase.py.
    Dvd,
    /// A Nintendo 64 cartridge, drawn by tools/home-art/n64.py.
    N64,
    /// A Famicom Disk System disk card, drawn by tools/home-art/fds.py.
    Fds,
    /// A plain landscape game box (box art shown whole), drawn by tools/home-art/box.py: N64 games.
    Box,
    /// A plain near-square game box, drawn by tools/home-art/box.py: FDS games.
    BoxFds,
    /// A portrait Japanese Nintendo 64 game box (cover ratio 0.718).
    BoxJp,
    /// A square Japanese Sega Saturn jewel case (cover ratio 1.0).
    BoxSq,
    /// A Sega Saturn tall jewel case, drawn by tools/home-art/saturn.py.
    Saturn,
    /// A Sega Dreamcast squarish jewel case, drawn by tools/home-art/dreamcast.py.
    Dreamcast,
    /// A TurboGrafx-CD / PC Engine CD case (wide black spine), drawn by tools/home-art/tgcd.py.
    TgCd,
    /// A bare optical disc showing its printed face, drawn by tools/home-art/disc.py:
    /// what a disc system's game wears when it has disc art.
    Disc,
    /// The Neo Geo Pocket (Color) cart, from upstream slot.'s 3.0 art.
    NeoGeoPocket,
    /// The WonderSwan cart: black, its contacts left open (the decal draws them).
    WonderSwan,
    /// The WonderSwan Color cart: clear plastic.
    WonderSwanColor,
}

/// A mould's art and where things sit on it, in its logical pixels.
pub(crate) struct MouldArt {
    pub h: u32,
    /// The label well: x, y, w, h.
    pub label: (u32, u32, u32, u32),
    /// The two big-chip footprints (left, top, w, h): the cores' sockets.
    pub footprints: [(f32, f32, f32, f32); 2],
    /// The small chip the game's title is printed on.
    pub title: (f32, f32, f32, f32),
    /// The plain shell's colour when nothing names another.
    pub colour: [u8; 3],
    pub neutral: &'static [u8],
    pub decal: Option<&'static [u8]>,
    pub shell_svg: &'static str,
    pub board: &'static [u8],
    pub board_battery: &'static [u8],
    pub chip_svg: &'static str,
    /// The outline when it is not the neutral shell's own alpha (3.0.13:
    /// the Neo Geo's, from upstream slot.'s art): else None.
    pub silhouette: Option<&'static [u8]>,
    /// How opaque a clear shell is, texel by texel (its red channel), where
    /// it is not the same 80% everywhere: else None.
    pub opacity: Option<&'static [u8]>,
    /// One core only: the board prints no sockets (the WonderSwan); the cart still opens, with its one core.
    pub single_core: bool,
}

pub const HOME_CART_W: u32 = 312;
/// Boards are drawn at three times the logical size, for 3x panels.
pub const BOARD_K: u32 = 3;
/// So are the front shells and decals (Siham 2026-11-03).
pub const FRONT_K: u32 = 3;

macro_rules! art {
    ($name:literal, $h:expr, $label:expr, $fp:expr, $title:expr, $colour:expr, $decal:expr) => {
        MouldArt {
            h: $h,
            label: $label,
            footprints: $fp,
            title: $title,
            colour: $colour,
            neutral: include_bytes!(concat!("../../../assets/home/", $name, "_neutral.png")),
            decal: $decal,
            shell_svg: include_str!(concat!("../../../assets/home/", $name, "_shell.svg")),
            board: include_bytes!(concat!("../../../assets/home/", $name, "_board.png")),
            board_battery: include_bytes!(concat!("../../../assets/home/", $name, "_board_battery.png")),
            chip_svg: include_str!(concat!("../../../assets/home/", $name, "_chip.svg")),
            silhouette: None,
            opacity: None,
            single_core: false,
        }
    };
    ($name:literal, $h:expr, $label:expr, $fp:expr, $title:expr, $colour:expr, $decal:expr,
     $silhouette:expr, $opacity:expr, $single:expr) => {
        MouldArt {
            single_core: $single,
            ..art!($name, $h, $label, $fp, $title, $colour, $decal, $silhouette, $opacity)
        }
    };
    ($name:literal, $h:expr, $label:expr, $fp:expr, $title:expr, $colour:expr, $decal:expr,
     $silhouette:expr, $opacity:expr) => {
        MouldArt {
            silhouette: $silhouette,
            opacity: $opacity,
            ..art!($name, $h, $label, $fp, $title, $colour, $decal)
        }
    };
}

// Printed by nes-megadrive/export_app.py.
static ARTS: [MouldArt; 26] = [
    art!("nes", 352, (126, 0, 145, 239),
        [(40.6, 234.6, 101.0, 46.5), (170.4, 234.6, 101.0, 46.5)],
        (166.3, 103.6, 121.6, 39.5), [126, 126, 128], None),
    art!("fc", 207, (22, 22, 269, 133),
        [(32.1, 96.7, 109.0, 53.0), (170.9, 96.7, 109.0, 53.0)],
        (72.2, 50.6, 135.4, 31.6), [196, 125, 8], None),
    art!("fc_namco", 204, (14, 33, 280, 138),
        [(32.1, 93.0, 109.0, 53.0), (170.9, 93.0, 109.0, 53.0)],
        (72.2, 46.9, 135.4, 31.6), [18, 18, 18], None),
    art!("fc_konami", 294, (27, 25, 214, 159),
        [(32.6, 183.4, 108.8, 52.9), (171.2, 183.4, 108.8, 52.9)],
        (72.7, 137.5, 135.1, 31.5), [12, 21, 34], None),
    art!("snes", 215, (22, 11, 269, 92),
        [(141.4, 82.7, 58.4, 53.1), (216.5, 82.7, 58.4, 53.1)],
        (45.4, 76.3, 76.0, 29.6), [162, 157, 163], None),
    art!("snes_us", 200, (63, 0, 185, 84),
        [(141.7, 81.8, 57.3, 52.1), (215.4, 81.8, 57.3, 52.1)],
        (47.5, 75.5, 74.5, 29.0), [163, 156, 163], None),
    art!("md", 210, (48, 0, 216, 179),
        [(52.1, 82.9, 103.6, 51.9), (164.5, 82.9, 103.6, 51.9)],
        (153.2, 26.6, 108.6, 30.9), [18, 18, 19], None),
    art!("md_jp", 209, (39, 0, 232, 175),
        [(52.0, 82.6, 103.7, 51.8), (164.5, 82.6, 103.7, 51.8)],
        (153.2, 26.5, 108.7, 30.8), [12, 12, 12], None),
    art!("md_ea", 290, (62, 0, 218, 240),
        [(52.1, 149.8, 103.6, 58.3), (164.5, 149.8, 103.6, 58.3)],
        (153.2, 86.6, 108.6, 34.7), [14, 14, 15],
        Some(include_bytes!("../../../assets/home/md_ea_decal.png"))),
    // Drawn by tools/home-art/jewelcase.py: the cover in the insert well,
    // the core's name on a sticker on the disc, the title printed above it.
    art!("jewelcase", 276, (36, 8, 260, 260),
        [(87.0, 196.0, 150.0, 34.0), (87.0, 196.0, 150.0, 34.0)],
        (91.0, 52.0, 130.0, 30.0), [24, 24, 26], None),
    // Drawn by tools/home-art/umd.py: the cover whole in the tall insert
    // well; opened, the UMD in its caddy with the core's name on a sticker.
    art!("umd", 540, (22, 22, 280, 496),
        [(81.0, 236.0, 150.0, 34.0), (81.0, 236.0, 150.0, 34.0)],
        (91.0, 60.0, 130.0, 30.0), [24, 24, 26], None),
    // 3.0.13: slot.'s own Neo Geo AES cart, ported from Baggio94/slot-for-android
    // (3.2.0), from Siham's kit and previews: the AES label is 47% of the
    // face's width and 43% of its height, at its top; vents along the bottom.
    // Replaces the cart drawn by tools/home-art/neogeo.py (superseded).
    art!("neogeo", 226, (84, 1, 145, 97),
        [(52.1, 89.2, 103.6, 55.9), (164.5, 89.2, 103.6, 55.9)],
        (153.2, 28.6, 108.6, 33.3), [19, 19, 20],
        None,
        Some(include_bytes!("../../../assets/home/neogeo_silhouette.png")),
        Some(include_bytes!("../../../assets/home/neogeo_opacity.png"))),
    // Drawn by tools/home-art/dvdcase.py: a 135 x 190 mm keep case (312 x 439,
    // 0.711) whose well is the whole front under the film (288 x 406 = 0.709, a
    // PS2 cover); opened, the disc on its tray with the core's name on a sticker.
    art!("dvd", 439, (14, 16, 288, 406),
        [(81.0, 260.0, 150.0, 34.0), (81.0, 260.0, 150.0, 34.0)],
        (91.0, 60.0, 130.0, 30.0), [24, 24, 26], None),
    // Drawn by tools/home-art/n64.py: a Game Pak 312 x 236 (1.32) with raised
    // side blocks; the label bay is a real N64 label's shape, portrait 0.862
    // (163 x 189); see WELL in n64.py.
    art!("n64", 236, (75, 28, 163, 189),
        [(36.0, 76.0, 110.0, 56.0), (166.0, 76.0, 110.0, 56.0)],
        (91.0, 30.0, 130.0, 30.0), [0x7a, 0x7c, 0x80], None),
    // Drawn by tools/home-art/fds.py. The well is 250 x 254 (0.984): the shape
    // of a real FDS front cover (512x520 sample); see WELL in fds.py.
    art!("fds", 330, (31, 22, 250, 254),
        [(40.6, 234.6, 101.0, 46.5), (170.4, 234.6, 101.0, 46.5)],
        (91.0, 44.0, 130.0, 30.0), [150, 148, 140], None),
    // Drawn by tools/home-art/box.py (3.0.14): a plain landscape box 312 x 230 whose
    // well (288 x 206 = 1.398) is the shape of a libretro N64 box art (512 x 357..374,
    // 1.37-1.43); opened, a dark tray with the core's name on a sticker.
    art!("box", 230, (12, 12, 288, 206),
        [(81.0, 98.0, 150.0, 34.0), (81.0, 98.0, 150.0, 34.0)],
        (91.0, 38.0, 130.0, 30.0), [150, 140, 120], None),
    // Drawn by tools/home-art/box.py (3.0.14): a near-square box 312 x 319 whose well
    // (288 x 295 = 0.976) is the shape of a libretro Famicom Disk System box art
    // (512 x 495..577, median 0.98); same tray inside.
    art!("boxfds", 319, (12, 12, 288, 295),
        [(81.0, 160.0, 150.0, 34.0), (81.0, 160.0, 150.0, 34.0)],
        (91.0, 60.0, 130.0, 30.0), [150, 140, 120], None),
    // 3.0.16: a Japanese N64 box, 312 x 425. Its well is 288 x 401 =
    // 0.718, the measured 512 x 712 (0.719) libretro cover's shape.
    art!("boxjp", 425, (12, 12, 288, 401),
        [(81.0, 215.0, 150.0, 34.0), (81.0, 215.0, 150.0, 34.0)],
        (91.0, 80.0, 130.0, 30.0), [150, 140, 120], None),
    // 3.0.16: a Japanese Saturn square jewel case, 312 x 312, with a
    // square 288 x 288 well for the measured 512 x 512 cover.
    art!("boxsq", 312, (12, 12, 288, 288),
        [(81.0, 156.0, 150.0, 34.0), (81.0, 156.0, 150.0, 34.0)],
        (91.0, 60.0, 130.0, 30.0), [150, 140, 120], None),
    // Drawn by tools/home-art/saturn.py: a TALL case; the well (240 x 405 =
    // 0.5926) is the shape of a libretro Saturn boxart (512 x 864, spine
    // strip included), shown whole.
    art!("saturn", 468, (36, 24, 240, 405),
        [(81.0, 286.0, 150.0, 34.0), (81.0, 286.0, 150.0, 34.0)],
        (91.0, 60.0, 130.0, 30.0), [34, 34, 38], None),
    // Drawn by tools/home-art/dreamcast.py (3.0.21): a thin white CD jewel
    // case, 312 x 308, like the Saturn square case; the well (286 x 284 =
    // 1.007) is the shape of a libretro Dreamcast boxart (~516 x 512).
    art!("dreamcast", 308, (14, 12, 286, 284),
        [(81.0, 180.0, 150.0, 34.0), (81.0, 180.0, 150.0, 34.0)],
        (91.0, 30.0, 130.0, 30.0), [0xe6, 0xe8, 0xea], None),
    // Drawn by tools/home-art/tgcd.py: a jewel case with a wide black spine
    // (17% of the width), 312 x 248 (1.26); the cover well is square, 232 x 232.
    art!("tgcd", 248, (63, 8, 232, 232),
        [(104.0, 180.0, 150.0, 34.0), (104.0, 180.0, 150.0, 34.0)],
        (114.0, 36.0, 130.0, 30.0), [24, 24, 26], None),
    // Drawn by tools/home-art/disc.py: a 120 mm disc, 312 x 312, silver. The
    // well is the printed face inside the rim (300 x 300, 1.0); the app cuts the
    // art to that circle and the hub hole (cart.rs disc_face_mask). Opened: the
    // data side with the core's name on a sticker.
    art!("disc", 312, (6, 6, 300, 300),
        [(81.0, 206.0, 150.0, 34.0), (81.0, 206.0, 150.0, 34.0)],
        (91.0, 76.0, 130.0, 30.0), [196, 200, 208], None),
    // The Neo Geo Pocket and WonderSwan carts, from upstream slot.'s 3.0 art
    // package (ported with WS/NGP, 3.0.15). The WonderSwan's board has one core
    // (Beetle WonderSwan), so its board prints no sockets (its cart still opens, like a PlayStation's).
    art!("ngp", 280, (31, 66, 252, 138),
        [(46.0, 132.0, 98.0, 64.0), (168.0, 132.0, 98.0, 64.0)],
        (150.0, 58.0, 100.0, 38.0), [18, 18, 18],
        None,
        None,
        None),
    art!("ws", 188, (10, 26, 293, 108),
        [(30.0, 30.0, 110.0, 54.0), (30.0, 30.0, 110.0, 54.0)],
        (30.0, 30.0, 110.0, 54.0), [30, 30, 30],
        Some(include_bytes!("../../../assets/home/ws_decal.png")),
        Some(include_bytes!("../../../assets/home/ws_silhouette.png")),
        None, true),
    art!("wsc", 188, (10, 26, 293, 108),
        [(30.0, 30.0, 110.0, 54.0), (30.0, 30.0, 110.0, 54.0)],
        (30.0, 30.0, 110.0, 54.0), [145, 148, 148],
        Some(include_bytes!("../../../assets/home/wsc_decal.png")),
        Some(include_bytes!("../../../assets/home/wsc_silhouette.png")),
        Some(include_bytes!("../../../assets/home/wsc_opacity.png")), true),
];

/// A disc's hub hole as a fraction of the printed face's radius: 19.25 of 150 logical px.
pub const DISC_HUB_HOLE: f32 = 19.25 / 150.0;


impl HomeMould {
    pub const ALL: [HomeMould; 26] = [
        HomeMould::Nes,
        HomeMould::Famicom,
        HomeMould::FamicomNamco,
        HomeMould::FamicomKonami,
        HomeMould::Snes,
        HomeMould::SnesUs,
        HomeMould::MegaDrive,
        HomeMould::MegaDriveJp,
        HomeMould::MegaDriveEa,
        HomeMould::JewelCase,
        HomeMould::Umd,
        HomeMould::NeoGeo,
        HomeMould::Dvd,
        HomeMould::N64,
        HomeMould::Fds,
        HomeMould::Box,
        HomeMould::BoxFds,
        HomeMould::BoxJp,
        HomeMould::BoxSq,
        HomeMould::Saturn,
        HomeMould::Dreamcast,
        HomeMould::TgCd,
        HomeMould::Disc,
        HomeMould::NeoGeoPocket,
        HomeMould::WonderSwan,
        HomeMould::WonderSwanColor,
    ];

    pub fn index(self) -> usize {
        self as usize
    }

    pub(crate) fn art(self) -> &'static MouldArt {
        &ARTS[self.index()]
    }

    pub fn size(self) -> (u32, u32) {
        (HOME_CART_W, self.art().h)
    }

    pub fn system(self) -> HomeSystem {
        match self {
            HomeMould::Nes | HomeMould::Famicom | HomeMould::FamicomNamco | HomeMould::FamicomKonami => {
                HomeSystem::Nes
            }
            HomeMould::Snes | HomeMould::SnesUs => HomeSystem::Snes,
            HomeMould::MegaDrive | HomeMould::MegaDriveJp | HomeMould::MegaDriveEa => HomeSystem::Md,
            HomeMould::JewelCase | HomeMould::Umd | HomeMould::Dvd | HomeMould::TgCd | HomeMould::Disc => {
                HomeSystem::Disc
            }
            HomeMould::NeoGeo => HomeSystem::NeoGeo,
            HomeMould::N64 => HomeSystem::N64,
            HomeMould::Fds => HomeSystem::Fds,
            HomeMould::Box => HomeSystem::Box,
            HomeMould::BoxFds => HomeSystem::BoxFds,
            HomeMould::BoxJp => HomeSystem::BoxJp,
            HomeMould::BoxSq => HomeSystem::BoxSq,
            HomeMould::Saturn => HomeSystem::Saturn,
            HomeMould::Dreamcast => HomeSystem::Dreamcast,
            HomeMould::NeoGeoPocket => HomeSystem::NeoGeoPocket,
            HomeMould::WonderSwan | HomeMould::WonderSwanColor => HomeSystem::WonderSwan,
        }
    }

    /// The shell a system's carts get when nothing picks another.
    pub fn default_of(system: HomeSystem) -> HomeMould {
        match system {
            HomeSystem::Nes => HomeMould::Nes,
            HomeSystem::Snes => HomeMould::Snes,
            HomeSystem::Md => HomeMould::MegaDrive,
            HomeSystem::Disc => HomeMould::JewelCase,
            HomeSystem::NeoGeo => HomeMould::NeoGeo,
            // 3.0.13: FDS and N64 show box art in a plain box (the drawn cartridge and disk did not look right);
            // 3.0.14: each in a box of its own art's shape (N64 landscape, FDS near-square).
            HomeSystem::N64 | HomeSystem::Box | HomeSystem::BoxJp => HomeMould::Box,
            HomeSystem::Fds | HomeSystem::BoxFds => HomeMould::BoxFds,
            HomeSystem::Saturn | HomeSystem::BoxSq => HomeMould::Saturn,
            HomeSystem::Dreamcast => HomeMould::Dreamcast,
            HomeSystem::NeoGeoPocket => HomeMould::NeoGeoPocket,
            HomeSystem::WonderSwan => HomeMould::WonderSwan,
        }
    }

    /// The outline's name in `cart_shell.txt`.
    pub fn name(self) -> &'static str {
        match self {
            HomeMould::Nes => "nes",
            HomeMould::Famicom => "famicom",
            HomeMould::FamicomNamco => "famicom-namco",
            HomeMould::FamicomKonami => "famicom-konami",
            HomeMould::Snes => "snes",
            HomeMould::SnesUs => "snes-us",
            HomeMould::MegaDrive => "megadrive",
            HomeMould::MegaDriveJp => "megadrive-jp",
            HomeMould::MegaDriveEa => "megadrive-ea",
            HomeMould::JewelCase => "jewelcase",
            HomeMould::Umd => "umd",
            HomeMould::NeoGeo => "neogeo",
            HomeMould::Dvd => "dvd",
            HomeMould::N64 => "n64",
            HomeMould::Fds => "fds",
            HomeMould::Box => "box",
            HomeMould::BoxFds => "boxfds",
            HomeMould::BoxJp => "boxjp",
            HomeMould::BoxSq => "boxsq",
            HomeMould::Saturn => "saturn",
            HomeMould::Dreamcast => "dreamcast",
            HomeMould::TgCd => "tgcd",
            HomeMould::Disc => "disc",
            HomeMould::NeoGeoPocket => "ngp",
            HomeMould::WonderSwan => "wonderswan",
            HomeMould::WonderSwanColor => "wonderswan-color",
        }
    }

    pub fn of_name(name: &str) -> Option<HomeMould> {
        HomeMould::ALL.into_iter().find(|m| m.name().eq_ignore_ascii_case(name))
    }
}

// ---------------------------------------------------------------- shells ---

/// The Legend of Zelda (and Zelda II) came in gold outside Japan.
pub(crate) const ZELDA_GOLD: [u8; 3] = [158, 133, 54];
const ZELDA_GOLD_KEYS: &[&str] = &["legendofzeldathe", "thelegendofzelda", "zeldaiitheadventureoflink"];
pub(crate) const KILLER_INSTINCT: [u8; 3] = [17, 16, 17];
/// Unknown Famicom carts: the most common shell, black.
const FAMICOM_BLACK: [u8; 3] = [16, 16, 16];
/// Super Mario Bros.' own Famicom shell, measured from its support-2D.
const FAMICOM_SMB: [u8; 3] = [196, 125, 8];

const FAMICOM_TSV: &str = include_str!("../../../assets/home/famicom.tsv");
/// Carts outside Japan whose shell is not the console's grey (Tengen, Color
/// Dreams, Camerica, Wisdom Tree, red Doom...), read from ScreenScraper's
/// support-2D: system, mould, title key, region (us, eu or any), colour, finish.
const SHELLS_TSV: &str = include_str!("../../../assets/home/shells.tsv");

/// A game's title as the shell tables key it: the No-Intro name without its
/// tags, lowercased, letters and digits only.
pub fn title_key(name: &str) -> String {
    let mut bare = String::with_capacity(name.len());
    let mut depth = 0u32;
    for ch in name.chars() {
        match ch {
            '(' | '[' => depth += 1,
            ')' | ']' => depth = depth.saturating_sub(1),
            _ if depth == 0 => bare.push(ch),
            _ => {}
        }
    }
    bare.nfkd()
        .filter(|c| c.is_ascii_alphanumeric())
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

/// English titles of fan translations Andrew owns whose Japanese No-Intro
/// title differs. Keys and targets are `title_key`-normalized. Verified against
/// the translation pages linked in docs/translation-region.md; do not add an
/// alias by guessing a subtitle or romanization.
const TRANSLATION_TITLE_ALIASES: &[(&str, &str)] = &[
    ("adventureisland4", "takahashimeijinnoboukenjimaiv"),
    ("adventureislandiv", "takahashimeijinnoboukenjimaiv"),
    ("bananaprince", "banananoujinodaibouken"),
    ("thequestofki", "kinoboukenthequestofki"),
    ("samuraipizzacats", "catnindenteyandee"),
    ("fireemblem", "fireemblemankokuryuutohikarinotsurugi"),
    ("fireemblemshadowdragonandthebladeoflight", "fireemblemankokuryuutohikarinotsurugi"),
    ("godslayersonataofthedistantheavens", "godslayerharukatenkuunosonata"),
    ("takeshischallenge", "takeshinochousenjou"),
    ("littleninjahattori", "ninjahattorikunninjawasyugyoudegozarunomaki"),
    ("wingofmadoolathe", "madoolanotsubasa"),
    ("thelordofking", "lordofkingthe"),
];

fn translation_title_key(name: &str) -> String {
    let key = title_key(name);
    TRANSLATION_TITLE_ALIASES.iter().find_map(|(english, japanese)| {
        (key == *english).then_some((*japanese).to_owned())
    }).unwrap_or(key)
}

fn famicom_table() -> &'static HashMap<&'static str, ([u8; 3], HomeMould)> {
    static TABLE: OnceLock<HashMap<&'static str, ([u8; 3], HomeMould)>> = OnceLock::new();
    TABLE.get_or_init(|| {
        FAMICOM_TSV
            .lines()
            .filter_map(|line| {
                let mut cols = line.split('\t');
                let key = cols.next()?;
                let hex = cols.next()?;
                let mould = match cols.next()? {
                    "namco" => HomeMould::FamicomNamco,
                    "konami" => HomeMould::FamicomKonami,
                    _ => HomeMould::Famicom,
                };
                if hex.len() != 6 {
                    return None;
                }
                let colour = [0, 2, 4].map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap_or(0));
                Some((key, (colour, mould)))
            })
            .collect()
    })
}

/// A game's own shell on a mould, from `shells.tsv`: colour and glitter.
/// Some titles differ by region (Camerica's US carts, Codemasters' in Europe).
fn own_shell(mould: HomeMould, key: &str, usa: bool) -> Option<([u8; 3], bool)> {
    type Table = HashMap<(&'static str, &'static str, &'static str), ([u8; 3], bool)>;
    static TABLE: OnceLock<Table> = OnceLock::new();
    let table = TABLE.get_or_init(|| {
        SHELLS_TSV
            .lines()
            .filter_map(|line| {
                let mut cols = line.split('\t');
                let _system = cols.next()?;
                let mould = cols.next()?;
                let key = cols.next()?;
                let region = cols.next()?;
                let hex = cols.next()?;
                let glitter = cols.next()? == "glitter";
                if hex.len() != 6 {
                    return None;
                }
                let colour = [0, 2, 4].map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap_or(0));
                Some(((mould, key, region), (colour, glitter)))
            })
            .collect()
    });
    let region = if usa { "us" } else { "eu" };
    table
        .get(&(mould.name(), key, region))
        .or_else(|| table.get(&(mould.name(), key, "any")))
        .copied()
}

/// The same fan-translation tag test as Kotlin's `ArtGuess.translated`.
/// Keep these patterns in step: [T-En], [T+Eng], "(English ...",
/// "English vN/patch/translation", translated/translation and "(patched)".
/// No-Intro's "(En)" and the word "English" by itself do not count.
pub fn fan_translated(stem: &str) -> bool {
    fn word_byte(byte: u8) -> bool { byte.is_ascii_alphanumeric() || byte == b'_' }
    fn has_word(haystack: &str, word: &str) -> bool {
        haystack.match_indices(word).any(|(at, _)| {
            let before = haystack[..at].bytes().next_back();
            let after = haystack[at + word.len()..].bytes().next();
            !before.is_some_and(word_byte) && !after.is_some_and(word_byte)
        })
    }
    let name = stem.to_ascii_lowercase();
    if has_word(&name, "translated") || has_word(&name, "translation") || name.contains("(patched)") {
        return true;
    }
    // \(English\b: a parenthesised English patch, including "(English)".
    if name.match_indices("(english").any(|(at, _)| {
        name[at + "(english".len()..].bytes().next().is_none_or(|b| !word_byte(b))
    }) {
        return true;
    }
    // English followed by whitespace and v<number>, patch or translation.
    for (at, _) in name.match_indices("english") {
        if name[..at].bytes().next_back().is_some_and(word_byte)
            || name[at + "english".len()..].bytes().next().is_some_and(word_byte)
        {
            continue;
        }
        let rest = &name[at + "english".len()..];
        if !rest.bytes().next().is_some_and(|b| b.is_ascii_whitespace()) { continue; }
        let rest = rest.trim_start();
        if rest.starts_with("patch") || rest.starts_with("translation")
            || rest.strip_prefix('v').is_some_and(|v| v.bytes().next().is_some_and(|b| b.is_ascii_digit()))
        {
            return true;
        }
    }
    // T-En / T+Eng, with the optional-sign form allowed just after '['.
    let bytes = name.as_bytes();
    for at in 0..bytes.len() {
        if bytes[at] != b't' || at > 0 && word_byte(bytes[at - 1]) { continue; }
        let mut cursor = at + 1;
        let signed = cursor < bytes.len() && matches!(bytes[cursor], b'-' | b'+');
        if signed {
            cursor += 1;
        } else if at == 0 || bytes[at - 1] != b'[' {
            continue;
        }
        while cursor < bytes.len() && bytes[cursor].is_ascii_whitespace() { cursor += 1; }
        if name[cursor..].starts_with("en") {
            let after = cursor + 2;
            if bytes.get(after) == Some(&b'g') || bytes.get(after).is_none_or(|b| !word_byte(*b)) {
                return true;
            }
        }
    }
    false
}

/// Which regions a No-Intro / GoodTools name lists: (Japan, USA, Europe),
/// None when it lists none.
fn name_regions(stem: &str) -> Option<(bool, bool, bool)> {
    let mut found = None::<(bool, bool, bool)>;
    for tag in crate::cart::label_tags(stem) {
        for word in tag.split(',') {
            let r = found.get_or_insert((false, false, false));
            match word.trim().to_ascii_lowercase().as_str() {
                "japan" | "j" | "jp" | "jpn" | "asia" => r.0 = true,
                "usa" | "u" | "us" | "canada" | "world" | "w" => r.1 = true,
                "europe" | "e" | "eu" | "pal" | "france" | "germany" | "spain" | "italy" | "uk"
                | "australia" | "sweden" | "netherlands" | "f" | "g" | "scandinavia" | "brazil" => {
                    r.2 = true
                }
                _ => {}
            }
        }
    }
    found.filter(|r| r.0 || r.1 || r.2)
}

/// An explicit filename region: J/U/E, or OTHER for a real region outside
/// those three. Null only when the name has no region tag, so translation
/// detection can never overwrite an explicit tag such as (Korea).
fn explicit_region(stem: &str) -> Option<&'static str> {
    if let Some((j, u, e)) = name_regions(stem) {
        return Some(if j && !u && !e { "J" } else if u { "U" } else if e { "E" } else { "OTHER" });
    }
    // ArtGuess.regionOf also knows combined short tags and Korea. Taiwan is
    // another explicit OTHER example; other long tags are name_regions' job.
    // Each comma-separated part counts, as in name_regions and Kotlin's
    // explicitRegion: "(Korea, Taiwan)" is OTHER.
    for tag in crate::cart::label_tags(stem) {
        for part in tag.split(',') {
            match part.trim().to_ascii_lowercase().as_str() {
                "ue" | "ju" | "jue" => return Some("U"),
                "korea" | "taiwan" => return Some("OTHER"),
                _ => {}
            }
        }
    }
    region_prefix(stem)
}

/// Kotlin explicitRegion's last step, ArtGuess.regionOf's long-tag prefix
/// rule: the first "(" directly followed by one of its region words and a
/// word boundary, ignoring ASCII case like Kotlin's IGNORE_CASE regex.
/// "(USA Beta)" and "(usa beta)" are U, "(Japan Rev 1)" J, "(Brazil Beta)"
/// OTHER. Copied here so both sides agree on prefixed tags.
fn region_prefix(stem: &str) -> Option<&'static str> {
    const WORDS: [(&str, &str); 12] = [
        ("USA", "U"), ("Europe", "E"), ("Japan", "J"), ("World", "U"),
        ("Asia", "OTHER"), ("Korea", "OTHER"), ("Brazil", "OTHER"), ("Australia", "OTHER"),
        ("France", "OTHER"), ("Germany", "OTHER"), ("Spain", "OTHER"), ("Italy", "OTHER"),
    ];
    for (at, _) in stem.match_indices('(') {
        let rest = &stem[at + 1..];
        for (word, region) in WORDS {
            if rest.get(..word.len()).is_some_and(|p| p.eq_ignore_ascii_case(word))
                && rest[word.len()..].chars().next().is_none_or(|c| !(c.is_alphanumeric() || c == '_'))
            {
                return Some(region);
            }
        }
    }
    None
}

/// The automatic shell of a home console cart, as the real one: the
/// region's mould (Famicom, the US Super Nintendo, the Japanese Mega Drive),
/// a publisher's own (Namco and Konami Famicom carts, Electronic Arts in the
/// US) and the game's colour where it is known. The bool is a glitter finish.
///
/// Region precedence: the file-name tag, else Japan for a fan translation,
/// else `region` (the header's J, U, E or empty). Same order as Kotlin's
/// HomeCartLabels.preferredRegion ("one region rule"): Japanese MD carts often
/// carry JU/JUE codes, so a header "U" must not undo a translation's Japan.
/// `maker` is the Mega Drive copyright field.
pub fn home_pick(system: HomeSystem, stem: &str, region: &str, maker: &str) -> (HomeMould, [u8; 3], bool) {
    let translated = fan_translated(stem);
    let (japan_only, usa) = match explicit_region(stem) {
        // An explicit file-name region always wins, including "(USA)" on a translation.
        Some("J") => (true, false),
        Some("U") => (false, true),
        Some("E" | "OTHER") => (false, false),
        // A fan translation counts as Japan before the ROM header is read.
        None => (translated || region == "J", !translated && region == "U"),
        Some(_) => unreachable!(),
    };
    let key = if translated { translation_title_key(stem) } else { title_key(stem) };
    match system {
        HomeSystem::Nes if japan_only => {
            let (colour, mould) = famicom_table().get(key.as_str()).copied().unwrap_or(
                if key == "supermariobros" {
                    (FAMICOM_SMB, HomeMould::Famicom)
                } else {
                    (FAMICOM_BLACK, HomeMould::Famicom)
                },
            );
            (mould, colour, false)
        }
        HomeSystem::Nes if ZELDA_GOLD_KEYS.contains(&key.as_str()) => (HomeMould::Nes, ZELDA_GOLD, true),
        HomeSystem::Nes => {
            let (colour, glitter) = own_shell(HomeMould::Nes, &key, usa).unwrap_or((HomeMould::Nes.art().colour, false));
            (HomeMould::Nes, colour, glitter)
        }
        HomeSystem::Snes => {
            let mould = if usa { HomeMould::SnesUs } else { HomeMould::Snes };
            let (colour, glitter) = if key == "killerinstinct" {
                (KILLER_INSTINCT, false)
            } else {
                own_shell(mould, &key, usa).unwrap_or((mould.art().colour, false))
            };
            (mould, colour, glitter)
        }
        HomeSystem::Md => {
            let maker = maker.to_ascii_uppercase();
            let ea = maker.contains("T-50") || maker.contains("ELECTRONIC ARTS");
            let mould = if japan_only {
                HomeMould::MegaDriveJp
            } else if ea && usa {
                HomeMould::MegaDriveEa
            } else {
                HomeMould::MegaDrive
            };
            (mould, mould.art().colour, false)
        }
        HomeSystem::Disc => (HomeMould::JewelCase, HomeMould::JewelCase.art().colour, false),
        HomeSystem::NeoGeo => (HomeMould::NeoGeo, HomeMould::NeoGeo.art().colour, false),
        HomeSystem::N64 => (HomeMould::N64, HomeMould::N64.art().colour, false),
        HomeSystem::Fds => (HomeMould::Fds, HomeMould::Fds.art().colour, false),
        HomeSystem::Box => {
            let mould = if japan_only { HomeMould::BoxJp } else { HomeMould::Box };
            (mould, mould.art().colour, false)
        }
        HomeSystem::BoxFds => (HomeMould::BoxFds, HomeMould::BoxFds.art().colour, false),
        HomeSystem::BoxJp => (HomeMould::BoxJp, HomeMould::BoxJp.art().colour, false),
        HomeSystem::BoxSq => (HomeMould::BoxSq, HomeMould::BoxSq.art().colour, false),
        HomeSystem::Saturn => {
            let mould = if japan_only { HomeMould::BoxSq } else { HomeMould::Saturn };
            (mould, mould.art().colour, false)
        }
        HomeSystem::Dreamcast => (HomeMould::Dreamcast, HomeMould::Dreamcast.art().colour, false),
        HomeSystem::NeoGeoPocket => (HomeMould::NeoGeoPocket, HomeMould::NeoGeoPocket.art().colour, false),
        // The WonderSwan Color's clear cart is picked from the file (Android), not here.
        HomeSystem::WonderSwan => (HomeMould::WonderSwan, HomeMould::WonderSwan.art().colour, false),
    }
}

#[cfg(test)]
mod art_table_tests {
    use super::*;

    #[test]
    fn arts_and_all_have_the_same_length_and_index_order() {
        assert_eq!(ARTS.len(), HomeMould::ALL.len());
        for (index, mould) in HomeMould::ALL.into_iter().enumerate() {
            assert_eq!(mould.index(), index, "{mould:?} must match its ARTS slot");
            assert!(std::ptr::eq(mould.art(), &ARTS[index]), "{mould:?} reads the wrong art");
            assert!(!mould.art().neutral.is_empty(), "{mould:?} has no front art");
        }
    }

    #[test]
    fn translation_aliases_land_on_real_famicom_colour_and_publisher_keys() {
        for (english, japanese) in TRANSLATION_TITLE_ALIASES {
            assert_eq!(translation_title_key(english), *japanese, "{english}");
            assert!(famicom_table().contains_key(japanese), "missing Famicom key {japanese}");
        }
        let adventure = home_pick(HomeSystem::Nes, "Adventure Island 4 (English v1.0)", "", "");
        assert_eq!(adventure.0, HomeMould::Famicom);
        assert_eq!(adventure.1, famicom_table()["takahashimeijinnoboukenjimaiv"].0);
        let banana = home_pick(HomeSystem::Nes, "Banana Prince (English v1.1a)", "", "");
        assert_eq!((banana.0, banana.1), (HomeMould::Famicom, [0x13, 0x32, 0x66]));
        let ki = home_pick(HomeSystem::Nes, "The Quest of Ki (English v2.0)", "", "");
        assert_eq!(ki.0, HomeMould::FamicomNamco, "the Japanese publisher table applies too");
        // The alias table is only consulted for a tagged fan translation.
        assert_eq!(translation_title_key("Fire Emblem"), "fireemblemankokuryuutohikarinotsurugi");
        assert_eq!(title_key("Fire Emblem"), "fireemblem");
    }

    /// The region-parity table shared with Kotlin's
    /// HomeCartLabelsTest.explicitRegionMatchesTheRustParityTable: name,
    /// explicit tag, and whether the automatic N64/Saturn case is Japan's.
    const REGION_PARITY: &[(&str, Option<&str>, bool)] = &[
        ("Game (Japan)", Some("J"), true),
        ("Game (J)", Some("J"), true),
        ("Game (j) [T-En]", Some("J"), true),
        ("Game (Asia)", Some("J"), true),
        ("Game (Japan) [T-En by X]", Some("J"), true),
        ("Game (USA)", Some("U"), false),
        ("Game (U) [!]", Some("U"), false),
        ("Game (World)", Some("U"), false),
        ("Game (UE)", Some("U"), false),
        ("Game (JU)", Some("U"), false),
        ("Game (JUE)", Some("U"), false),
        ("Game (ue) [T-En]", Some("U"), false),
        ("Game (Japan, USA)", Some("U"), false),
        ("Game (USA Beta) [T-En]", Some("U"), false),
        ("Game (usa beta) [T-En]", Some("U"), false),
        ("Game (Europe)", Some("E"), false),
        ("Game (Japan, Europe)", Some("E"), false),
        ("Game (Europe, Japan)", Some("E"), false),
        ("Game (Korea) [T-En]", Some("OTHER"), false),
        ("Game (Taiwan) [T-En]", Some("OTHER"), false),
        ("Game (Korea, Taiwan) [T-En]", Some("OTHER"), false),
        ("Game (Hong Kong, Korea) [T-En]", Some("OTHER"), false),
        ("Game (Brazil Beta) [T-En]", Some("OTHER"), false),
        ("Game [T-En]", None, true),
        ("Game (T-En by X)", None, true),
        ("Game Translation", None, true),
        ("Game", None, false),
    ];

    #[test]
    fn explicit_regions_match_the_kotlin_parity_table() {
        for &(name, explicit, japan) in REGION_PARITY {
            assert_eq!(explicit_region(name), explicit, "{name}");
            let jp = |system| home_pick(system, name, "", "").0;
            assert_eq!(jp(HomeSystem::Box) == HomeMould::BoxJp, japan, "N64 {name}");
            assert_eq!(jp(HomeSystem::Saturn) == HomeMould::BoxSq, japan, "Saturn {name}");
        }
    }

    #[test]
    fn translation_tags_match_the_kotlin_art_guess_fixtures() {
        for name in [
            "Bahamut Lagoon (Japan) [T-En by Tom & Near v1.2].sfc",
            "Seiken Densetsu 3 (J) [T+Eng1.01_NCorlett+LNFT].smc",
            "Rhythm Tengoku (English v1.0).zip",
            "Mother 1+2 (Japan) (patched).gba",
            "Ace Combat 3 - Electrosphere (English v1.1)(Disc 1)[LoadWordTeam].chd",
            "Gargoyle's Quest II - The Demon Darkness (Japan) [T-En by Bailli v1.0] [n].7z",
            "Adventure Island 4 (English v1.0).zip",
            "A game [T Eng].nes",
        ] {
            assert!(fan_translated(name), "{name}");
        }
        for name in [
            "Treasure Hunter G.zip",
            "Mother 3 (Japan).gba",
            "Final Fantasy Tactics Advance (USA, Australia).gba",
            "Pokemon - Crystal Version (USA, Europe) (Rev 1).gbc",
            "Puyo Puyo (Japan) (En,Ja).gb",
            "Ten.nes",
            "English.nes",
            "Retranslation only.nes",
        ] {
            assert!(!fan_translated(name), "{name}");
        }
    }
}
