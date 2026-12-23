//! SAF ROM library metadata. SAF content URIs are *not* POSIX file paths.
//! This module only converts metadata and never attempts filesystem I/O on URIs.
use serde::Deserialize;
use slot_store::{sort_key, Cart, Outline, Platform, ShellChoice, ShellFinish};
use slot_store::gb::{Class, Header};
use std::path::PathBuf;
use std::sync::Mutex;

/// RomLibrary.MAX_ROMS: the most carts a shelf holds (upstream #122).
const MAX_ROMS: usize = 10_000;

#[derive(Clone, Debug, Deserialize)]
pub struct RomEntry {
    pub title: String,
    pub platform: String,
    pub uri: String,
    #[serde(default)]
    pub code: String,
    #[serde(default)]
    pub color_only: bool,
    #[serde(default)]
    pub shell_override: Option<String>,
    // Nintendo GB/GBC header fields are read once by the Android SAF scanner,
    // including from ZIPs, instead of trying to open a content URI as a file.
    #[serde(default)]
    pub gb_title: String,
    #[serde(default)]
    pub gb_code: String,
    #[serde(default)]
    pub gb_japan: bool,
    #[serde(default)]
    pub gb_cgb_flag: Option<i32>,
    // NES / SNES / Mega Drive header facts from the same scan: the
    // internal title, region (J, U, E or empty) and battery-backed save.
    #[serde(default)]
    pub home_title: String,
    #[serde(default)]
    pub home_region: String,
    #[serde(default)]
    pub home_battery: bool,
    /// The Mega Drive header's copyright field: "(C)T-50" is Electronic Arts.
    #[serde(default)]
    pub home_maker: String,
    /// The game's file name as the scan found it (a WonderSwan Color game
    /// is a .wsc).
    #[serde(default)]
    pub filename: String,
    /// The ROM's own extension inside a ZIP (the scan's rom_ext).
    #[serde(default)]
    pub rom_ext: String,
    /// The document URIs of identical copies that are not on the shelf (RomCopies.kt), and of this
    /// game's copies that are gone. What is remembered under one of them is this cart's.
    #[serde(default)]
    pub copies: Vec<String>,
    /// The folder that tells it from another cart with the same name.
    #[serde(default)]
    pub copy_folder: String,
}

/// The cart on the shelf that stands for the ROM at `uri`: itself, or the copy that is shown.
pub fn shown(uri: &str) -> String {
    let state = LIBRARY.lock().unwrap_or_else(|e| e.into_inner());
    state.entries.as_ref().and_then(|entries| entries.iter().find(|e| e.copies.iter().any(|c| c == uri)))
        .map_or_else(|| uri.to_owned(), |entry| entry.uri.clone())
}

/// The files and settings kept by a ROM's address (chosen core, per-game options, label, shell) that
/// a cart takes over from a copy that is not shown any more, where it has none of its own.
/// `pairs`: (shown, copy). Nothing is removed from the copy.
pub fn take_over(root: &std::path::Path, pairs: &[(String, String)]) -> std::io::Result<()> {
    use crate::core_selection::key;
    let list = |folder: &str| std::fs::read_dir(root.join(folder)).into_iter().flatten().flatten()
        .filter_map(|e| e.file_name().into_string().ok()).collect::<Vec<_>>();
    let folders = ["GameEmulation", "Labels", "Studio"].map(|name| (name, list(name)));
    for (shown, copy) in pairs {
        let (to, from) = (key(shown), key(copy));
        let cores = slot_store::SELECTED_CORE_FILE;
        if slot_store::ini::value(root, cores, &to).is_none() {
            if let Some(core) = slot_store::ini::value(root, cores, &from) {
                slot_store::ini::write(root, cores, &to, &core)?;
            }
        }
        for (folder, names) in &folders {
            // A label and its marks belong together.
            if names.iter().any(|n| n.starts_with(&format!("{to}."))) { continue; }
            for name in names.iter().filter(|n| n.starts_with(&format!("{from}."))) {
                let target = root.join(folder).join(name.replacen(&from, &to, 1));
                std::fs::copy(root.join(folder).join(name), target)?;
            }
        }
    }
    Ok(())
}

pub struct LibraryState {
    pub version: u64,
    /// None: no folder selected yet, show empty shelf and onboarding.
    /// Some([]): scanned folder has no supported games; show empty shelf.
    pub entries: Option<Vec<RomEntry>>,
}

pub static LIBRARY: Mutex<LibraryState> = Mutex::new(LibraryState {
    version: 0,
    entries: None,
});

/// Select the next shelf with games in the given direction, skipping empty
/// GB/GBC/GBA systems. Returns the current shelf if no alternative exists.
pub fn next_populated(current: usize, direction: i32, count: &[usize]) -> usize {
    let n = count.len();
    if n == 0 || current >= n { return current; }
    for step in 1..=n {
        let i = (current as i32 + direction * step as i32).rem_euclid(n as i32) as usize;
        if count[i] != 0 { return i; }
    }
    current
}

/// A WonderSwan Color game (.wsc, zipped or not) comes in the Color's clear
/// cart; the WonderSwan shelf's own mould is the black one.
fn colour_swan(shell: ShellChoice, entry: &RomEntry) -> ShellChoice {
    let colour = entry.filename.to_ascii_lowercase().ends_with(".wsc")
        || entry.rom_ext.eq_ignore_ascii_case("wsc");
    if !colour || shell.outline != Outline::WonderSwan { return shell; }
    ShellChoice { outline: Outline::WonderSwanColor, colour: [145, 148, 148],
        finish: slot_store::ShellFinish::Clear }
}

/// A cart's automatic shell, as the shelf gives it when Cart Studio names none.
fn auto_shell(entry: &RomEntry, platform: Platform) -> Option<ShellChoice> {
    match platform {
        Platform::Gba | Platform::Psx | Platform::Tgcd | Platform::Psp | Platform::Ps2
        | Platform::Dreamcast | Platform::NeoGeo => None,
        // The region's mould, a publisher's, and the game's colour. N64 and
        // Saturn also choose their Japan-only box/case here (3.0.16).
        Platform::Nes | Platform::Snes | Platform::Md | Platform::Fds | Platform::N64 | Platform::Saturn => slot_ui::home_shell(
            platform, entry.title.trim(), &entry.home_region, &entry.home_maker),
        // The Neo Geo Pocket's and WonderSwan's moulds; a WonderSwan Color
        // game in the Color's clear cart.
        Platform::Ngp | Platform::Ws => slot_ui::home_shell(
            platform, entry.title.trim(), &entry.home_region, &entry.home_maker)
            .map(|shell| colour_swan(shell, entry)),
        Platform::Gb | Platform::Gbc => {
            // Cart Studio and the shelf must resolve the same automatic
            // per-game shell, even for SAF content URIs and zipped ROMs.
            // Explicit saved Studio overrides still take precedence below.
            let detected = entry.gb_cgb_flag
                .and_then(|flag| u8::try_from(flag).ok())
                .map(|cgb| {
                    let header = Header {
                        title: entry.gb_title.clone(),
                        code: entry.gb_code.clone(),
                        japan: entry.gb_japan,
                        cgb,
                    };
                    let material = slot_ui::gb_shell_from_header(&header);
                    ShellChoice {
                        outline: if header.class() == Class::ColourOnly {
                            Outline::Rounded
                        } else {
                            Outline::Notched
                        },
                        colour: material.colour,
                        finish: material.finish.stored(),
                    }
                });
            Some(detected.unwrap_or_else(|| {
                // Legacy indexes continue to render until a background
                // scan supplies GB header identity, with no ROM writes.
                let color_only = entry.color_only;
                ShellChoice {
                    outline: if color_only { Outline::Rounded } else { Outline::Notched },
                    colour: match (platform, color_only) {
                        (_, true) => [0x7c, 0x7a, 0x8a],
                        (Platform::Gbc, false) => [0x33, 0x30, 0x31],
                        _ => [0x9a, 0x97, 0x8f],
                    },
                    finish: if color_only { ShellFinish::Clear } else { ShellFinish::Solid },
                }
            }))
        }
    }
}

/// The shell a cart wears with a Cart Studio choice over its automatic one.
pub fn chosen_shell(platform: Platform, auto: Option<ShellChoice>, chosen: Option<ShellChoice>) -> Option<ShellChoice> {
    chosen
        .map(|mut chosen| {
            // A Studio colour on a home cart keeps the automatic mould
            // unless it names one of that system's own. N64/Saturn gained a
            // regional automatic mould in 3.0.16: only Outline::Auto means a
            // colour/finish-only edit there. A deliberate shared disc case or
            // bare Disc is a shape choice and must never be replaced.
            if let Some(auto) = auto.filter(|_| {
                let home_console_edit = matches!(platform, Platform::Nes | Platform::Snes | Platform::Md | Platform::Fds
                    | Platform::Ngp | Platform::Ws)
                    && chosen.outline.platform() != Some(platform);
                let regional_box_edit = matches!(platform, Platform::N64 | Platform::Saturn)
                    && chosen.outline == Outline::Auto;
                home_console_edit || regional_box_edit
            }) {
                chosen.outline = auto.outline;
            }
            chosen
        })
        .or(auto)
}

/// The automatic shell of the cart at `uri` in the current library.
pub fn auto_shell_of(uri: &str) -> Option<ShellChoice> {
    let state = LIBRARY.lock().unwrap_or_else(|e| e.into_inner());
    let entry = state.entries.as_ref()?.iter().find(|e| e.uri == uri)?;
    auto_shell(entry, Platform::parse(&entry.platform)?)
}

/// Cart Studio saved a shell: the library keeps it for the next rebuild.
pub fn remember_shell(uri: &str, chosen: Option<ShellChoice>) {
    let mut state = LIBRARY.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(entry) = state.entries.as_mut().and_then(|e| e.iter_mut().find(|e| e.uri == uri)) {
        entry.shell_override = chosen.map(|c| c.to_value());
    }
}

pub fn carts_by_platform(entries: &[RomEntry]) -> [Vec<Cart>; Platform::ALL.len()] {
    let mut groups: [Vec<Cart>; Platform::ALL.len()] = std::array::from_fn(|_| Vec::new());
    for entry in entries.iter().take(MAX_ROMS) {
        if entry.title.trim().is_empty() || !entry.uri.starts_with("content://") {
            continue;
        }
        let Some(platform) = Platform::parse(&entry.platform) else { continue };
        let group = platform as usize;
        let shell = chosen_shell(platform, auto_shell(entry, platform),
            entry.shell_override.as_deref().and_then(ShellChoice::parse));
        groups[group].push(Cart {
            platform,
            stem: entry.title.trim().to_owned(),
            // A Neo Geo file is named after its MAME set; the shelf shows the
            // game (Cart::display). Everything keyed by the file (saves,
            // states, labels) keeps `stem`.
            title: match platform {
                Platform::NeoGeo => crate::neogeo_titles::display_title(&entry.title, &entry.home_title),
                _ => entry.title.trim().to_owned(),
            },
            code: entry.code.clone(),
            // Kept as opaque URI for the planned Android ContentResolver bridge.
            // Never pass this through std::fs::File or libc open().
            rom: PathBuf::from(&entry.uri),
            label: None,
            shell,
            battery: entry.home_battery,
            copy_folder: Some(entry.copy_folder.clone()).filter(|f| !f.is_empty()),
        });
    }
    for shelf in &mut groups {
        // Unicode casefold keys are allocated once per cart instead of on
        // every comparator call (thousands of extra allocations at startup).
        shelf.sort_by_cached_key(|cart| sort_key(cart.display()));
    }
    groups
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_fyi_slot_konkr_MainActivity_nativeSetLibrary(
    mut env: jni::JNIEnv<'_>,
    _this: jni::objects::JObject<'_>,
    json: jni::objects::JString<'_>,
) -> jni::sys::jint {
    let started = std::time::Instant::now();
    let Ok(input) = env.get_string(&json) else { return -1 };
    let Ok(entries) = serde_json::from_str::<Vec<RomEntry>>(&input.to_string_lossy()) else { return -1 };
    if entries.len() > MAX_ROMS { return -1; }
    let count = entries.len() as i32;
    let mut state = LIBRARY.lock().unwrap_or_else(|err| err.into_inner());
    state.entries = Some(entries);
    state.version = state.version.wrapping_add(1);
    crate::game::log_launch_timing(&format!(
        "ROM shelf JSON import: {count} carts in {}ms", started.elapsed().as_millis()));
    count
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shelf_navigation_skips_empty_platforms() {
        assert_eq!(next_populated(0, 1, &[]), 0);
        assert_eq!(next_populated(0, 1, &[2, 0, 0]), 0);
        assert_eq!(next_populated(0, -1, &[2, 0, 0]), 0);
        assert_eq!(next_populated(0, 1, &[2, 0, 3]), 2);
        assert_eq!(next_populated(0, -1, &[2, 0, 3]), 2);
        assert_eq!(next_populated(2, 1, &[2, 0, 3]), 0);
        assert_eq!(next_populated(0, 1, &[0, 0, 0]), 0);
    }

    #[test]
    fn a_shown_cart_takes_over_what_its_copy_had_and_keeps_its_own() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let key = crate::core_selection::key;
        let put = |name: String, text: &str| {
            std::fs::create_dir_all(root.join(&name).parent().unwrap()).unwrap();
            std::fs::write(root.join(name), text).unwrap();
        };
        crate::core_selection::choose(root, "copy", Platform::Gba, slot_store::Core::Gpsp).unwrap();
        put(format!("GameEmulation/{}.gpsp.json", key("copy")), "options");
        put(format!("Labels/{}.png", key("copy")), "label");
        put(format!("Labels/{}.title", key("copy")), "");
        put(format!("Studio/{}.shell", key("copy")), "theirs");
        put(format!("Studio/{}.shell", key("shown")), "own");
        for _ in 0..2 { take_over(root, &[("shown".into(), "copy".into())]).unwrap(); }
        assert_eq!(crate::core_selection::selected_for(root, "shown", Platform::Gba), slot_store::Core::Gpsp);
        let get = |name: String| std::fs::read_to_string(root.join(name)).ok();
        assert_eq!(get(format!("GameEmulation/{}.gpsp.json", key("shown"))).unwrap(), "options");
        assert_eq!(get(format!("Labels/{}.png", key("shown"))).unwrap(), "label");
        assert!(get(format!("Labels/{}.title", key("shown"))).is_some());
        assert_eq!(get(format!("Studio/{}.shell", key("shown"))).unwrap(), "own");
        assert!(get(format!("Labels/{}.png", key("copy"))).is_some());
    }

    #[test]
    fn sorts_and_rejects_non_saf_entries() {
        let example = |platform: &str, title: &str, uri: &str| RomEntry {
            platform: platform.into(), title: title.into(), uri: uri.into(),
            code: String::new(), color_only: false, shell_override: None,
            gb_title: String::new(), gb_code: String::new(),
            gb_japan: false, gb_cgb_flag: None,
            home_title: String::new(), home_region: String::new(), home_battery: false, home_maker: String::new(), filename: String::new(), rom_ext: String::new(), copies: Vec::new(), copy_folder: String::new(),
        };
        let grouped = carts_by_platform(&[
            example("GBA", "Zelda", "content://roms/z"),
            example("GBA", "Advance Wars", "content://roms/a"),
            example("GBA", "Not a ROM", "/storage/emulated/0/ROMs/foo.gba"),
            example("GBC", "Color Game", "content://roms/c"),
            example("SNES", "Ignored", "content://roms/s"),
        ]);
        assert_eq!(grouped[0].len(), 2);
        assert_eq!(grouped[0][0].stem, "Advance Wars");
        assert_eq!(grouped[1].len(), 0);
        assert_eq!(grouped[2].len(), 1);
    }
    #[test]
    fn all_six_platforms_are_available_to_recents_and_favorites() {
        let entry = |platform: &str, slug: &str| RomEntry {
            platform: platform.into(), title: slug.into(),
            uri: format!("content://roms/{slug}"), code: String::new(),
            color_only: false, shell_override: None,
            gb_title: String::new(), gb_code: String::new(),
            gb_japan: false, gb_cgb_flag: None,
            home_title: String::new(), home_region: String::new(), home_battery: false, home_maker: String::new(), filename: String::new(), rom_ext: String::new(), copies: Vec::new(), copy_folder: String::new(),
        };
        let grouped = carts_by_platform(&[
            entry("GBA", "gba"), entry("GB", "gb"), entry("GBC", "gbc"),
            entry("NES", "nes"), entry("SNES", "snes"), entry("MD", "md"),
            entry("PSX", "psx"),
            entry("TGCD", "tgcd"),
            entry("PSP", "psp"),
            entry("N64", "z64"),
            entry("PS2", "iso"),
            entry("NEOGEO", "neo"),
            entry("FDS", "fds"),
            entry("SATURN", "cue"),
            entry("DREAMCAST", "gdi"),
            entry("NGP", "ngc"),
            entry("WS", "wsc"),
        ]);
        assert_eq!(grouped.len(), slot_store::Platform::ALL.len());
        assert!(grouped.iter().all(|shelf| shelf.len() == 1));
        let sources: Vec<&[Cart]> = grouped.iter().map(|shelf| shelf.as_slice()).collect();
        let recent = crate::recents::carts(&[
            "content://roms/nes".into(), "content://roms/snes".into(),
            "content://roms/md".into(),
        ], &sources);
        assert_eq!(recent.iter().map(|c| c.stem.as_str()).collect::<Vec<_>>(),
            ["nes", "snes", "md"]);
        let favorites = crate::favorites::carts(&[
            "content://roms/nes".into(), "content://roms/snes".into(),
            "content://roms/md".into(),
        ], &sources);
        assert_eq!(favorites.len(), 3);
        assert!(favorites.iter().any(|c| c.platform == Platform::Nes));
        assert!(favorites.iter().any(|c| c.platform == Platform::Snes));
        assert!(favorites.iter().any(|c| c.platform == Platform::Md));
        assert!(grouped.iter().all(|shelf| shelf.len() == 1),
            "special-rack materialization must not overwrite a system shelf");
    }

    #[test]
    fn neo_geo_carts_show_the_game_title_but_keep_the_file_stem() {
        let neo = |stem: &str, header: &str| RomEntry {
            platform: "NEOGEO".into(), title: stem.into(),
            uri: format!("content://roms/{stem}"), code: String::new(),
            color_only: false, shell_override: None,
            gb_title: String::new(), gb_code: String::new(),
            gb_japan: false, gb_cgb_flag: None,
            home_title: header.into(), home_region: String::new(), home_battery: false, home_maker: String::new(), filename: String::new(), rom_ext: String::new(), copies: Vec::new(), copy_folder: String::new(),
        };
        let grouped = carts_by_platform(&[
            neo("mslug", ""), neo("garou", "Garou - Mark of the"), neo("kof98", ""),
            neo("homebrew", "My Homebrew"), neo("plain", ""),
        ]);
        let shelf = &grouped[Platform::NeoGeo as usize];
        let shown: Vec<&str> = shelf.iter().map(|c| c.display()).collect();
        // Sorted by what they show; known sets by table, then header, then stem.
        assert_eq!(shown, ["Garou: Mark of the Wolves", "Metal Slug: Super Vehicle-001",
            "My Homebrew", "plain", "The King of Fighters '98: The Slugfest"]);
        let stems: Vec<&str> = shelf.iter().map(|c| c.stem.as_str()).collect();
        assert_eq!(stems, ["garou", "mslug", "homebrew", "plain", "kof98"]);
        // Recents and Favorites pick the same carts, so they show the same names.
        let sources: Vec<&[Cart]> = grouped.iter().map(|g| g.as_slice()).collect();
        let recent = crate::recents::carts(&["content://roms/mslug".into()], &sources);
        assert_eq!(recent[0].display(), "Metal Slug: Super Vehicle-001");
        assert_eq!(recent[0].stem, "mslug");
        assert_eq!(slot_ui::label_text(&recent[0]), "Metal Slug: Super Vehicle-001");
    }

    #[test]
    fn other_platforms_keep_showing_their_file_stem() {
        let mut cart = grouped_one("GBA", "Advance Wars");
        cart.title = "SOMETHING ELSE".into();
        assert_eq!(cart.display(), "Advance Wars");
    }

    #[test]
    fn a_wonderswan_color_game_takes_the_clear_cart() {
        let black = ShellChoice { outline: Outline::WonderSwan, colour: [30, 30, 30],
            finish: ShellFinish::Solid };
        let entry = |filename: &str, rom_ext: &str| RomEntry {
            platform: "WS".into(), title: "Final Fantasy (Japan)".into(), uri: "content://roms/ff".into(),
            code: String::new(), color_only: false, shell_override: None,
            gb_title: String::new(), gb_code: String::new(), gb_japan: false, gb_cgb_flag: None,
            home_title: String::new(), home_region: String::new(), home_battery: false,
            home_maker: String::new(), filename: filename.into(), rom_ext: rom_ext.into(), copies: Vec::new(), copy_folder: String::new(),
        };
        // A zipped game: its ROM's own extension decides.
        assert_eq!(colour_swan(black, &entry("Final Fantasy (Japan).zip", "")).outline, Outline::WonderSwan);
        let zipped = colour_swan(black, &entry("Final Fantasy (Japan).zip", "wsc"));
        assert_eq!(zipped.outline, Outline::WonderSwanColor);
        let plain = colour_swan(black, &entry("Final Fantasy (Japan).WSC", ""));
        assert_eq!((plain.outline, plain.finish), (Outline::WonderSwanColor, ShellFinish::Clear));
        assert_eq!(colour_swan(black, &entry("Gunpey (Japan).ws", "")), black);
        // Another system's mould is never turned into the Color's.
        let ngp = ShellChoice { outline: Outline::NeoGeoPocket, ..black };
        assert_eq!(colour_swan(ngp, &entry("x.wsc", "wsc")), ngp);
    }

    fn grouped_one(platform: &str, title: &str) -> Cart {
        grouped_one_with_shell(platform, title, None)
    }

    fn grouped_one_with_shell(platform: &str, title: &str, shell: Option<&str>) -> Cart {
        let entry = RomEntry {
            platform: platform.into(), title: title.into(), uri: "content://roms/x".into(),
            code: String::new(), color_only: false, shell_override: shell.map(str::to_owned),
            gb_title: String::new(), gb_code: String::new(), gb_japan: false, gb_cgb_flag: None,
            home_title: String::new(), home_region: String::new(), home_battery: false, home_maker: String::new(), filename: String::new(), rom_ext: String::new(), copies: Vec::new(), copy_folder: String::new(),
        };
        carts_by_platform(&[entry]).into_iter().flatten().next().unwrap()
    }

    #[test]
    fn n64_and_saturn_library_entries_use_the_regional_automatic_shell() {
        assert_eq!(grouped_one("N64", "Wonder Project J2 (Japan)").shell.unwrap().outline, Outline::BoxJp);
        assert_eq!(grouped_one("N64", "Diddy Kong Racing (USA)").shell.unwrap().outline, Outline::Box);
        assert_eq!(grouped_one("N64", "Untagged N64 Hack").shell.unwrap().outline, Outline::Box);
        assert_eq!(grouped_one("SATURN", "Devil Summoner (Japan)").shell.unwrap().outline, Outline::BoxSq);
        assert_eq!(grouped_one("SATURN", "Radiant Silvergun (USA)").shell.unwrap().outline, Outline::Saturn);
        // A colour/finish-only Studio edit keeps the automatic Japan mould.
        let auto = grouped_one("N64", "Wonder Project J2 (Japan)").shell.unwrap();
        let chosen = ShellChoice::parse("auto 010203 solid").unwrap();
        assert_eq!(chosen_shell(Platform::N64, Some(auto), Some(chosen)).unwrap().outline, Outline::BoxJp);
    }

    #[test]
    fn saturn_studio_shapes_win_and_only_auto_keeps_the_regional_mould() {
        for (title, regional) in [("Devil Summoner (Japan)", Outline::BoxSq), ("Radiant Silvergun (USA)", Outline::Saturn)] {
            let auto = grouped_one("SATURN", title).shell.unwrap();
            assert_eq!(auto.outline, regional);
            let colour_edit = ShellChoice::parse("auto 010203 clear").unwrap();
            assert_eq!(chosen_shell(Platform::Saturn, Some(auto), Some(colour_edit)).unwrap().outline, regional);
            for (saved, deliberate) in [("disc 123456 solid", Outline::Disc), ("jewelcase 123456 solid", Outline::JewelCase)] {
                let cart = grouped_one_with_shell("SATURN", title, Some(saved));
                assert_eq!(cart.shell.unwrap().outline, deliberate, "saved override must beat the regional auto");
                assert_eq!(slot_ui::home_mould_of(&cart).map(|m| m.outline()), Some(deliberate));
            }
        }
    }

    #[test]
    fn gb_carts_use_studio_header_colours_and_preserve_overrides() {
        let entry = |platform: &str, name: &str, title: &str, code: &str, flag: i32| {
            RomEntry {
                platform: platform.into(), title: name.into(),
                uri: format!("content://roms/{name}"), code: String::new(),
                color_only: flag == 0xc0, shell_override: None,
                gb_title: title.into(), gb_code: code.into(),
                gb_japan: false, gb_cgb_flag: Some(flag),
                home_title: String::new(), home_region: String::new(), home_battery: false, home_maker: String::new(), filename: String::new(), rom_ext: String::new(), copies: Vec::new(), copy_folder: String::new(),
            }
        };
        let mut manual = entry("GB", "Manual", "POKEMON RED", "", 0);
        manual.shell_override = Some("rounded 123abc clear".into());
        let grouped = carts_by_platform(&[
            entry("GB", "Blue", "POKEMON BLU", "", 0),
            entry("GB", "Red", "POKEMON RED", "", 0),
            entry("GBC", "Crystal", "", "BYT", 0xc0),
            manual,
        ]);
        let pick = |group: usize, title: &str| grouped[group].iter()
            .find(|cart| cart.title == title).unwrap().shell.unwrap();
        assert_eq!(pick(1, "Blue").colour, [0x2b, 0x3a, 0x88]);
        assert_eq!(pick(1, "Red").colour, [0xc0, 0x28, 0x2c]);
        assert_eq!(pick(2, "Crystal").finish, ShellFinish::Glitter);
        assert_eq!(pick(2, "Crystal").outline, Outline::Rounded);
        assert_eq!(pick(1, "Manual").colour, [0x12, 0x3a, 0xbc]);
        assert_eq!(pick(1, "Manual").finish, ShellFinish::Clear);
        assert_eq!(pick(1, "Manual").outline, Outline::Rounded);
    }

}
