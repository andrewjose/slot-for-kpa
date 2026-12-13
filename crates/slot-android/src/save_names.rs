//! Save names for ROMs that share a file stem.
//!
//! Saves, states, .nv/.mcr and .rtc are named by the ROM's file stem inside
//! a core's folder (like RetroArch), so `Game.neo` in two ROM folders, or
//! `Game.gb` and `Game.gba` (both in Saves/mGBA), used to share one save.
//! The first game to launch with a stem keeps the plain name (existing saves
//! are untouched); a later game with the same stem gets ` [xxxxxxxx]` (8 hex
//! of its URI's SHA-256) appended. Only games whose saves can meet collide:
//! the stems are compared within a save family (the cores that share save
//! folders or carry saves between them, [`family`]), so `Tetris.gb` and
//! `Tetris.nes` both keep their names and their existing saves.
//!
//! The decision is written to `Saves/SaveNames.tsv`
//! (`family<TAB>uri<TAB>stem<TAB>save stem`, rewritten atomically), so it is
//! stable across launches and independent of library order. Kotlin
//! (`RetroArchStorage.target`) and the runtime both ask through [`resolve`],
//! which gives the same answer.
//!
//! Known limit: the registry cannot tell which of two same-stem ROMs made
//! the saves that already exist under the plain name. Whichever launches
//! first after the update keeps them.
use std::path::Path;
use std::sync::Mutex;

const FILE: &str = "Saves/SaveNames.tsv";
/// The longest save stem the runtime accepts is 200 characters.
const MAX_STEM: usize = 200;
const SUFFIX_CHARS: usize = 11; // " [" + 8 hex + "]"
/// Rows from the first format (no family column) collide with every family.
const ANY_FAMILY: &str = "";

static LOCK: Mutex<()> = Mutex::new(());

/// One remembered decision.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Row {
    pub family: String,
    pub uri: String,
    pub stem: String,
    pub assigned: String,
}

/// The save family of a core, by its libretro key (`mgba`) or its RetroArch
/// folder name (`mGBA`): cores that write into one folder (GB, GBC and GBA
/// all use mGBA's) or move saves between each other (Share Saves) share one.
pub fn family(core: &str) -> String {
    let core = core.to_ascii_lowercase();
    match core.as_str() {
        "mgba" | "gpsp" | "gambatte" => "handheld",
        "fceumm" | "nestopia" => "nes",
        "snes9x" | "bsnes" => "snes",
        "genesis_plus_gx" | "genesis plus gx" | "picodrive" => "md",
        "pcsx_rearmed" | "pcsx-rearmed" => "psx",
        "mednafen_pce_fast" | "beetle pce fast" => "pce",
        "geolith" => "neogeo",
        "mednafen_ngp" | "beetle neopop" => "mednafen_ngp",
        "mednafen_wswan" | "beetle wonderswan" => "mednafen_wswan",
        other => return other.to_owned(),
    }.to_owned()
}

/// " [8 hex]" from the ROM's URI.
pub fn suffix(uri: &str) -> String {
    let digest = ring::digest::digest(&ring::digest::SHA256, uri.as_bytes());
    let hex: String = digest.as_ref().iter().take(4).map(|b| format!("{b:02x}")).collect();
    format!(" [{hex}]")
}

/// Pure decision. Returns the save stem and, when it is new, the row to
/// remember.
pub fn decide(rows: &[Row], family: &str, uri: &str, stem: &str) -> (String, Option<Row>) {
    // One URI is one system: its own earlier answer stands.
    if let Some(row) = rows.iter().find(|r| r.uri == uri && r.stem == stem) {
        return (row.assigned.clone(), None);
    }
    // Compared without case: the save folder may be case-insensitive.
    let lower = stem.to_lowercase();
    let taken = rows.iter().any(|r| r.uri != uri
        && (r.family == family || r.family == ANY_FAMILY)
        && r.assigned.to_lowercase() == lower);
    let assigned = if taken {
        let keep: String = stem.chars().take(MAX_STEM - SUFFIX_CHARS).collect();
        format!("{keep}{}", suffix(uri))
    } else { stem.to_owned() };
    (assigned.clone(), Some(Row {
        family: family.to_owned(), uri: uri.to_owned(), stem: stem.to_owned(), assigned,
    }))
}

/// Rows of either format; a line with any other number of fields (a torn
/// write from an older build) is skipped.
fn parse(text: &str) -> Vec<Row> {
    text.lines().filter_map(|line| {
        let parts: Vec<&str> = line.split('\t').collect();
        let (family, uri, stem, assigned) = match parts.as_slice() {
            [f, u, s, a] => (*f, *u, *s, *a),
            [u, s, a] => (ANY_FAMILY, *u, *s, *a),
            _ => return None,
        };
        (!uri.is_empty() && !stem.is_empty() && !assigned.is_empty()).then(|| Row {
            family: family.to_owned(), uri: uri.to_owned(),
            stem: stem.to_owned(), assigned: assigned.to_owned(),
        })
    }).collect()
}

fn render(rows: &[Row]) -> String {
    rows.iter().map(|r| format!("{}\t{}\t{}\t{}\n", r.family, r.uri, r.stem, r.assigned))
        .collect()
}

fn clean(value: &str) -> bool {
    !value.is_empty() && !value.contains(['\t', '\n', '\r'])
}

/// The save stem for `uri` (whose file stem is `stem`) run by `core` (its
/// libretro key or RetroArch folder name). `storage` is the app's files
/// folder. Never fails: on an I/O error it answers `stem` (the old
/// behaviour) without remembering anything.
pub fn resolve(storage: &Path, core: &str, uri: &str, stem: &str) -> String {
    // Odd names are rejected later by the launch checks; leave them as they are.
    if !clean(uri) || !clean(stem) || core.contains(['\t', '\n', '\r']) {
        return stem.to_owned();
    }
    let family = family(core);
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let path = storage.join(FILE);
    let mut rows = match std::fs::read_to_string(&path) {
        Ok(text) => parse(&text),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Vec::new(),
        // Unreadable: deciding without the rows could hand away a claimed name.
        Err(error) => {
            eprintln!("slot-konkr: save names unreadable: {error}");
            return stem.to_owned();
        }
    };
    let (assigned, new) = decide(&rows, &family, uri, stem);
    if let Some(row) = new {
        rows.push(row);
        // Rewritten whole through a temporary file: a crash leaves the old
        // file or the new one, never a torn line.
        let written = path.parent().map_or(Ok(()), std::fs::create_dir_all)
            .and_then(|()| slot_store::atomic_write(&path, render(&rows).as_bytes()));
        if let Err(error) = written {
            eprintln!("slot-konkr: save name not remembered: {error}");
            return stem.to_owned();
        }
    }
    assigned
}

/// What [`resolve`] would answer for `uri`, without remembering anything:
/// the stored save stem for this uri and stem, else the name a launch would
/// give now (the plain stem, or the stem plus hash when another ROM of the
/// family already holds it). Never writes `SaveNames.tsv`, never creates
/// `Saves/`: only a real launch registers a game. On any read error it
/// answers `stem`.
pub fn peek(storage: &Path, core: &str, uri: &str, stem: &str) -> String {
    if !clean(uri) || !clean(stem) || core.contains(['\t', '\n', '\r']) {
        return stem.to_owned();
    }
    let family = family(core);
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let rows = match std::fs::read_to_string(storage.join(FILE)) {
        Ok(text) => parse(&text),
        Err(_) => return stem.to_owned(),
    };
    decide(&rows, &family, uri, stem).0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn first_game_keeps_the_plain_name_second_gets_suffix() {
        let dir = tempfile::tempdir().unwrap();
        let a = resolve(dir.path(), "geolith", "content://a/Game.neo", "Game");
        let b = resolve(dir.path(), "geolith", "content://b/Game.neo", "Game");
        assert_eq!(a, "Game");
        assert_ne!(b, "Game");
        assert!(b.starts_with("Game [") && b.ends_with(']'), "{b}");
        assert_eq!(b.len(), "Game".len() + SUFFIX_CHARS);
    }

    #[test]
    fn stable_across_launches_and_order() {
        let dir = tempfile::tempdir().unwrap();
        let a = resolve(dir.path(), "geolith", "content://a/Game.neo", "Game");
        let b = resolve(dir.path(), "geolith", "content://b/Game.neo", "Game");
        // Asking again, in the other order, changes nothing.
        assert_eq!(resolve(dir.path(), "geolith", "content://b/Game.neo", "Game"), b);
        assert_eq!(resolve(dir.path(), "geolith", "content://a/Game.neo", "Game"), a);
        assert_eq!(b, format!("Game{}", suffix("content://b/Game.neo")));
    }

    #[test]
    fn unique_stems_are_untouched() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(resolve(dir.path(), "geolith", "content://a/One", "One"), "One");
        assert_eq!(resolve(dir.path(), "geolith", "content://a/Two", "Two"), "Two");
        assert_eq!(resolve(dir.path(), "geolith", "content://a/One", "One"), "One");
    }

    #[test]
    fn case_only_difference_collides() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(resolve(dir.path(), "geolith", "content://a/x", "Game"), "Game");
        assert_ne!(resolve(dir.path(), "geolith", "content://b/x", "GAME"), "GAME");
    }

    #[test]
    fn long_stems_stay_within_the_limit() {
        let stem = "x".repeat(200);
        let rows = vec![Row { family: "nes".into(), uri: "u1".into(),
            stem: stem.clone(), assigned: stem.clone() }];
        let (assigned, _) = decide(&rows, "nes", "u2", &stem);
        assert_eq!(assigned.chars().count(), 200);
    }

    #[test]
    fn unwritable_storage_falls_back_to_the_plain_stem() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("blocker");
        std::fs::write(&file, b"x").unwrap();
        // Saves/ would have to live under a regular file.
        assert_eq!(resolve(&file, "geolith", "content://a", "Game"), "Game");
    }

    #[test]
    fn same_uri_with_a_new_stem_is_a_new_claim() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(resolve(dir.path(), "geolith", "content://a", "Old"), "Old");
        assert_eq!(resolve(dir.path(), "geolith", "content://a", "New"), "New");
        assert_eq!(resolve(dir.path(), "geolith", "content://a", "Old"), "Old");
    }

    #[test]
    fn other_systems_keep_their_names() {
        // Saves/FCEUmm/Tetris.srm and Saves/mGBA/Tetris.srm never meet.
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(resolve(dir.path(), "gambatte", "content://a/Tetris.gb", "Tetris"), "Tetris");
        assert_eq!(resolve(dir.path(), "FCEUmm", "content://a/Tetris.nes", "Tetris"), "Tetris");
        // GB and GBA share mGBA's folder: they do meet.
        assert_ne!(resolve(dir.path(), "mGBA", "content://a/Tetris.gba", "Tetris"), "Tetris");
    }

    #[test]
    fn kotlin_folder_names_and_native_keys_agree() {
        for (key, folder) in [("mgba", "mGBA"), ("gpsp", "gpSP"), ("gambatte", "Gambatte"),
            ("fceumm", "FCEUmm"), ("nestopia", "Nestopia"), ("snes9x", "Snes9x"),
            ("bsnes", "bsnes"), ("genesis_plus_gx", "Genesis Plus GX"),
            ("picodrive", "PicoDrive"), ("pcsx_rearmed", "PCSX-ReARMed"),
            ("mednafen_pce_fast", "Beetle PCE Fast"), ("geolith", "Geolith"),
            ("mednafen_ngp", "Beetle NeoPop"), ("mednafen_wswan", "Beetle WonderSwan")] {
            assert_eq!(family(key), family(folder), "{key}");
        }
        assert_eq!(family("gambatte"), family("gpSP"));
        assert_ne!(family("snes9x"), family("fceumm"));
    }

    #[test]
    fn first_format_rows_still_count_and_torn_lines_are_skipped() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("Saves")).unwrap();
        std::fs::write(dir.path().join(FILE),
            "content://a\tGame\tGame\ncontent://c\tTorn").unwrap();
        assert_eq!(resolve(dir.path(), "geolith", "content://a", "Game"), "Game");
        assert_ne!(resolve(dir.path(), "fceumm", "content://b", "Game"), "Game");
        let text = std::fs::read_to_string(dir.path().join(FILE)).unwrap();
        assert!(text.ends_with('\n') && !text.contains("Torn"), "{text}");
        assert_eq!(parse(&text).len(), 2);
    }

    #[test]
    fn peek_never_writes_the_registry() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(peek(dir.path(), "geolith", "content://a/Game.neo", "Game"), "Game");
        assert!(!dir.path().join("Saves").exists());
        assert_eq!(resolve(dir.path(), "geolith", "content://a/Game.neo", "Game"), "Game");
        let before = std::fs::read(dir.path().join(FILE)).unwrap();
        // Unregistered games, colliding or not: still nothing written.
        peek(dir.path(), "geolith", "content://b/Game.neo", "Game");
        peek(dir.path(), "geolith", "content://c/Other.neo", "Other");
        assert_eq!(std::fs::read(dir.path().join(FILE)).unwrap(), before);
    }

    #[test]
    fn peek_matches_resolve_for_registered_rows() {
        let dir = tempfile::tempdir().unwrap();
        let a = resolve(dir.path(), "geolith", "content://a/Game.neo", "Game");
        let b = resolve(dir.path(), "geolith", "content://b/Game.neo", "Game");
        assert_eq!(peek(dir.path(), "geolith", "content://a/Game.neo", "Game"), a);
        assert_eq!(peek(dir.path(), "geolith", "content://b/Game.neo", "Game"), b);
        assert_ne!(a, b);
    }

    #[test]
    fn peek_of_an_unregistered_stem_is_the_plain_stem() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(peek(dir.path(), "mGBA", "content://a/Zelda.gba", "Zelda"), "Zelda");
        resolve(dir.path(), "mGBA", "content://a/Zelda.gba", "Zelda");
        assert_eq!(peek(dir.path(), "FCEUmm", "content://n/Other.nes", "Other"), "Other");
        // Another family's stem does not meet it.
        assert_eq!(peek(dir.path(), "FCEUmm", "content://n/Zelda.nes", "Zelda"), "Zelda");
        // The same family would get the hash at launch, and peek says so.
        assert_eq!(peek(dir.path(), "Gambatte", "content://g/Zelda.gb", "Zelda"),
            format!("Zelda{}", suffix("content://g/Zelda.gb")));
    }
}
