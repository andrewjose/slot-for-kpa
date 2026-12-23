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
//! When the ROM's content identity is known ([`resolve_with`]), a new
//! collision name is made from it instead of from the URI, so two devices
//! give the same file the same name. [`claim`], [`rebind`] and [`retarget`]
//! are the only ways a row is added or changed for a chosen name; none of
//! them gives a ROM a name another ROM of the family holds.
//!
//! Known limit: the registry cannot tell which of two same-stem ROMs made
//! the saves that already exist under the plain name. Whichever launches
//! first after the update keeps them.
use std::path::Path;
use std::sync::Mutex;

const FILE: &str = "Saves/SaveNames.tsv";
/// The longest save stem the runtime accepts is 200 characters.
const MAX_STEM: usize = 200;
#[cfg(test)]
const SUFFIX_CHARS: usize = 11; // " [" + 8 hex + "]"
/// A ROM content identity: a SHA-256 in hex.
const ID_CHARS: usize = 64;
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

fn sha256_hex(text: &str) -> String {
    let digest = ring::digest::digest(&ring::digest::SHA256, text.as_bytes());
    digest.as_ref().iter().map(|b| format!("{b:02x}")).collect()
}

/// " [8 hex]" from the ROM's URI.
pub fn suffix(uri: &str) -> String {
    format!(" [{}]", &sha256_hex(uri)[..8])
}

/// Whether a ROM of `family` other than `uri` holds the save name `name`.
/// Compared without case: the save folder may be case-insensitive.
fn held(rows: &[Row], family: &str, uri: &str, name: &str) -> bool {
    let lower = name.to_lowercase();
    rows.iter().any(|r| r.uri != uri
        && same_family(&r.family, family)
        && r.assigned.to_lowercase() == lower)
}

/// The name for a ROM whose plain stem is held: 8 then 12 hex of its content
/// identity when that is known, else 8 hex of its URI's hash. A candidate
/// another ROM holds is passed over (longer URI hashes are the last resort).
fn collision_name(rows: &[Row], family: &str, uri: &str, stem: &str, id: Option<&str>) -> String {
    let named = |hex: &str| {
        let keep: String = stem.chars().take(MAX_STEM - hex.len() - " []".len()).collect();
        format!("{keep} [{hex}]")
    };
    let id = id
        .filter(|id| id.len() == ID_CHARS && id.bytes().all(|b| b.is_ascii_hexdigit()))
        .map(str::to_ascii_lowercase);
    let by_uri = sha256_hex(uri);
    let free = id.iter()
        .flat_map(|id| [&id[..8], &id[..12]])
        .chain((8..=by_uri.len()).step_by(4).map(|n| &by_uri[..n]))
        .map(named)
        .find(|name| !held(rows, family, uri, name));
    free.unwrap_or_else(|| named(&by_uri[..8]))
}

/// Pure decision. Returns the save stem and, when it is new, the row to
/// remember.
pub fn decide(rows: &[Row], family: &str, uri: &str, stem: &str) -> (String, Option<Row>) {
    decide_with(rows, family, uri, stem, None)
}

/// [`decide`] with the ROM's content identity, when known.
fn decide_with(rows: &[Row], family: &str, uri: &str, stem: &str, id: Option<&str>)
    -> (String, Option<Row>) {
    // One URI is one system: its own earlier answer stands.
    if let Some(row) = rows.iter().find(|r| r.uri == uri && r.stem == stem) {
        return (row.assigned.clone(), None);
    }
    let assigned = if held(rows, family, uri, stem) {
        collision_name(rows, family, uri, stem, id)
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

/// [`parse`] for the cleanup's JNI entry point.
pub fn parse_rows(text: &str) -> Vec<Row> { parse(text) }

fn render(rows: &[Row]) -> String {
    rows.iter().map(|r| format!("{}\t{}\t{}\t{}\n", r.family, r.uri, r.stem, r.assigned))
        .collect()
}

fn clean(value: &str) -> bool {
    !value.is_empty() && !value.contains(['\t', '\n', '\r'])
}

/// Whether these can be a row: nothing that would break a line or a column.
fn askable(core: &str, uri: &str, stem: &str) -> bool {
    clean(uri) && clean(stem) && !core.contains(['\t', '\n', '\r'])
}

/// The registry's rows; none when there is no file yet. Call under [`LOCK`].
fn load(storage: &Path) -> std::io::Result<Vec<Row>> {
    match std::fs::read_to_string(storage.join(FILE)) {
        Ok(text) => Ok(parse(&text)),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(Vec::new()),
        Err(error) => Err(error),
    }
}

/// Rewritten whole through a temporary file: a crash leaves the old file or
/// the new one, never a torn line. Call under [`LOCK`].
fn store(storage: &Path, rows: &[Row]) -> std::io::Result<()> {
    let path = storage.join(FILE);
    path.parent().map_or(Ok(()), std::fs::create_dir_all)
        .and_then(|()| slot_store::atomic_write(&path, render(rows).as_bytes()))
}

/// The save stem for `uri` (whose file stem is `stem`) run by `core` (its
/// libretro key or RetroArch folder name). `storage` is the app's files
/// folder. Never fails: on an I/O error it answers `stem` (the old
/// behaviour) without remembering anything.
pub fn resolve(storage: &Path, core: &str, uri: &str, stem: &str) -> String {
    resolve_with(storage, core, uri, stem, None)
}

/// [`resolve`], naming a **new** collision after `id` (the ROM's content
/// identity, 64 hex) when it is given. An existing row is answered as it is.
pub fn resolve_with(storage: &Path, core: &str, uri: &str, stem: &str, id: Option<&str>) -> String {
    // Odd names are rejected later by the launch checks; leave them as they are.
    if !askable(core, uri, stem) {
        return stem.to_owned();
    }
    let family = family(core);
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut rows = match load(storage) {
        Ok(rows) => rows,
        // Unreadable: deciding without the rows could hand away a claimed name.
        Err(error) => {
            eprintln!("slot-konkr: save names unreadable: {error}");
            return stem.to_owned();
        }
    };
    let (assigned, new) = decide_with(&rows, &family, uri, stem, id);
    if let Some(row) = new {
        rows.push(row);
        if let Err(error) = store(storage, &rows) {
            eprintln!("slot-konkr: save name not remembered: {error}");
            return stem.to_owned();
        }
    }
    assigned
}

/// The save name in this ROM's row, or none when it has none (or nothing can
/// be read). Never writes.
pub fn row(storage: &Path, core: &str, uri: &str, stem: &str) -> Option<String> {
    if !askable(core, uri, stem) {
        return None;
    }
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    load(storage).ok()?.into_iter()
        .find(|r| r.uri == uri && r.stem == stem)
        .map(|r| r.assigned)
}

/// A change to the registry that was not made: the name is held, the rows are
/// not as the caller said, or the file cannot be read or written. Nothing
/// changed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Taken;

/// One change under [`LOCK`]; `change` says whether there is anything to write.
fn edit(storage: &Path, change: impl FnOnce(&mut Vec<Row>) -> Result<bool, Taken>)
    -> Result<(), Taken> {
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut rows = load(storage).map_err(|error| {
        eprintln!("slot-konkr: save names unreadable: {error}");
        Taken
    })?;
    if change(&mut rows)? {
        store(storage, &rows).map_err(|error| {
            eprintln!("slot-konkr: save name not remembered: {error}");
            Taken
        })?;
    }
    Ok(())
}

fn nameable(assigned: &str) -> bool {
    clean(assigned) && assigned.chars().count() <= MAX_STEM
}

/// Adds a row giving `uri`, which has none, the name `assigned`. Asking again
/// for the name it already has succeeds.
pub fn claim(storage: &Path, core: &str, uri: &str, stem: &str, assigned: &str)
    -> Result<(), Taken> {
    if !askable(core, uri, stem) || !nameable(assigned) {
        return Err(Taken);
    }
    let family = family(core);
    edit(storage, |rows| {
        if let Some(own) = rows.iter().find(|r| r.uri == uri && r.stem == stem) {
            return if own.assigned == assigned { Ok(false) } else { Err(Taken) };
        }
        if held(rows, &family, uri, assigned) {
            return Err(Taken);
        }
        rows.push(Row { family: family.clone(), uri: uri.to_owned(),
            stem: stem.to_owned(), assigned: assigned.to_owned() });
        Ok(true)
    })
}

/// Changes this ROM's row from the name `from` to `to`. A row that already
/// says `to` succeeds (a repeat after a crash).
pub fn rebind(storage: &Path, core: &str, uri: &str, stem: &str, from: &str, to: &str)
    -> Result<(), Taken> {
    if !askable(core, uri, stem) || !nameable(to) {
        return Err(Taken);
    }
    let family = family(core);
    edit(storage, |rows| {
        let own = rows.iter().position(|r| r.uri == uri && r.stem == stem).ok_or(Taken)?;
        if rows[own].assigned == to {
            return Ok(false);
        }
        // The row keeps its family column, so the name must be free there too.
        if rows[own].assigned != from || held(rows, &family, uri, to)
            || held(rows, &rows[own].family, uri, to) {
            return Err(Taken);
        }
        rows[own].assigned = to.to_owned();
        Ok(true)
    })
}

/// Gives `old_uri`'s row (of this family) to `new_uri`, which has no row of
/// its own for the stem: the ROM moved and keeps its save name. Refused when
/// a third ROM holds that name as well (an old file may say so): the moved
/// ROM would share its saves.
pub fn retarget(storage: &Path, core: &str, old_uri: &str, new_uri: &str, stem: &str)
    -> Result<(), Taken> {
    if !askable(core, old_uri, stem) || !clean(new_uri) {
        return Err(Taken);
    }
    let family = family(core);
    edit(storage, |rows| {
        if rows.iter().any(|r| r.uri == new_uri && r.stem == stem) {
            return Err(Taken);
        }
        let own = rows.iter().position(|r| r.uri == old_uri && r.stem == stem
            && same_family(&r.family, &family)).ok_or(Taken)?;
        // The row keeps its family column, so look there too (as `rebind`).
        if held(rows, &family, old_uri, &rows[own].assigned)
            || held(rows, &rows[own].family, old_uri, &rows[own].assigned) {
            return Err(Taken);
        }
        rows[own].uri = new_uri.to_owned();
        Ok(true)
    })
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

// ---------------------------------------------------------------------------------------------
// Cleanup of stale claims (3.0.19)
// ---------------------------------------------------------------------------------------------

/// A game of the library as the cleanup sees it: its save folder name (or core key), the
/// ROM's document URI and its plain file stem (what `resolve` is asked with).
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct LibEntry {
    pub core: String,
    pub uri: String,
    pub stem: String,
}

/// One game that holds a hashed save name only because ROMs that are no longer in the
/// library hold the plain one: giving it back needs the claimants' rows removed and this
/// game's row pointed at the plain name.
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct Fix {
    pub family: String,
    pub uri: String,
    pub stem: String,
    /// The name the game's saves have now ("Game [1a2b3c4d]").
    pub hashed: String,
    /// The name they get back (the plain stem).
    pub plain: String,
    /// URIs of the stale ROMs whose rows hold `plain`; every one is absent from the library.
    pub stale: Vec<String>,
}

fn same_family(row_family: &str, family: &str) -> bool {
    row_family == family || row_family == ANY_FAMILY
}

/// Pure plan. A fix is offered for a library game only when its own row says it was given a
/// suffix, and EVERY row that holds the plain name in its family belongs to a ROM that is
/// not in `library`. A game whose plain name is held by a ROM that is still in the library
/// is left alone, as is a plain name two library games would both want (ambiguous).
pub fn plan(rows: &[Row], library: &[LibEntry]) -> Vec<Fix> {
    let live: std::collections::HashSet<&str> = library.iter().map(|e| e.uri.as_str()).collect();
    let mut fixes: Vec<Fix> = Vec::new();
    for entry in library {
        if !clean(&entry.uri) || !clean(&entry.stem) || entry.core.contains(['\t', '\n', '\r']) {
            continue;
        }
        let family = family(&entry.core);
        let Some(own) = rows.iter().find(|r| r.uri == entry.uri && r.stem == entry.stem
            && same_family(&r.family, &family)) else { continue };
        if own.assigned == entry.stem { continue; }
        let lower = entry.stem.to_lowercase();
        let holders: Vec<&Row> = rows.iter().filter(|r| r.uri != entry.uri
            && same_family(&r.family, &family) && r.assigned.to_lowercase() == lower).collect();
        if holders.is_empty() || holders.iter().any(|r| live.contains(r.uri.as_str())) {
            continue;
        }
        let mut stale: Vec<String> = holders.iter().map(|r| r.uri.clone()).collect();
        stale.sort();
        stale.dedup();
        fixes.push(Fix {
            family: family.clone(), uri: entry.uri.clone(), stem: entry.stem.clone(),
            hashed: own.assigned.clone(), plain: entry.stem.clone(), stale,
        });
    }
    // Two library games that would both take the same plain name: neither does.
    let mut seen: std::collections::HashMap<(String, String), usize> = std::collections::HashMap::new();
    for f in &fixes {
        *seen.entry((family(&f.family), f.plain.to_lowercase())).or_default() += 1;
    }
    fixes.retain(|f| seen[&(family(&f.family), f.plain.to_lowercase())] == 1);
    fixes
}

/// Applies fixes the caller has already made safe (the saves are copied to the plain name):
/// under the registry lock it re-reads the rows, checks each fix still holds, removes the
/// stale claimants' rows and points the game's row at the plain name, then rewrites the
/// file once, atomically. Returns the URIs of the games that were changed. A fix whose rows
/// changed in the meantime is skipped, never forced.
pub fn apply(storage: &Path, fixes: &[Fix]) -> Result<Vec<String>, String> {
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let path = storage.join(FILE);
    let mut rows = parse(&std::fs::read_to_string(&path).map_err(|e| e.to_string())?);
    let mut done = Vec::new();
    for fix in fixes {
        let lower = fix.plain.to_lowercase();
        // `fix.family` is the game's family (not its row's column, which is empty in a 3-column row).
        let fam = family(&fix.family);
        let Some(own) = rows.iter().position(|r| r.uri == fix.uri && r.stem == fix.stem
            && r.assigned == fix.hashed && same_family(&r.family, &fam)) else { continue };
        let holders: Vec<usize> = rows.iter().enumerate().filter(|(_, r)| r.uri != fix.uri
            && same_family(&r.family, &fam) && r.assigned.to_lowercase() == lower)
            .map(|(i, _)| i).collect();
        if holders.is_empty() || holders.iter().any(|&i| !fix.stale.contains(&rows[i].uri)) {
            continue;
        }
        rows[own].assigned = fix.plain.clone();
        for &i in holders.iter().rev() { rows.remove(i); }
        done.push(fix.uri.clone());
    }
    if done.is_empty() { return Ok(done); }
    slot_store::atomic_write(&path, render(&rows).as_bytes()).map_err(|e| e.to_string())?;
    Ok(done)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `parse` exactly as release 3.2.0 (`1ef512f2`) shipped it, kept apart from the live one:
    /// a rolled-back build reads `SaveNames.tsv` with this. Do not edit it to match new code.
    fn parse_3_2_0(text: &str) -> Vec<Row> {
        const ANY_FAMILY: &str = "";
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

    /// The file as 3.2.0 reads it must be every line of it, and the same rows as today's.
    fn assert_3_2_0_reads(dir: &Path) -> Vec<Row> {
        let text = std::fs::read_to_string(dir.join(FILE)).unwrap();
        let old = parse_3_2_0(&text);
        assert_eq!(old.len(), text.lines().count(), "3.2.0 drops a line: {text}");
        assert_eq!(old, parse(&text), "{text}");
        assert!(text.lines().all(|l| l.split('\t').count() == 4), "{text}");
        old
    }

    #[test]
    fn the_3_2_0_parser_reads_what_resolve_writes() {
        let dir = tempfile::tempdir().unwrap();
        let a = resolve(dir.path(), "geolith", "content://a/Game.neo", "Game");
        let b = resolve(dir.path(), "geolith", "content://b/Game.neo", "Game");
        let rows = assert_3_2_0_reads(dir.path());
        assert_eq!(rows.iter().map(|r| r.assigned.clone()).collect::<Vec<_>>(), [a, b]);
    }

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

    fn lib(core: &str, uri: &str, stem: &str) -> LibEntry {
        LibEntry { core: core.into(), uri: uri.into(), stem: stem.into() }
    }

    /// Old ROM claimed "Game", it is gone, the ROM now in the library got "Game [hash]".
    fn stale_setup(dir: &Path) -> (String, String) {
        let old = resolve(dir, "mGBA", "content://old/Game.gba", "Game");
        let new = resolve(dir, "mGBA", "content://new/Game.gba", "Game");
        (old, new)
    }

    #[test]
    fn cleanup_plan_hands_the_plain_name_back_when_the_claimant_is_gone() {
        let dir = tempfile::tempdir().unwrap();
        let (old, new) = stale_setup(dir.path());
        assert_eq!(old, "Game");
        assert_ne!(new, "Game");
        let rows = parse(&std::fs::read_to_string(dir.path().join(FILE)).unwrap());
        let fixes = plan(&rows, &[lib("mGBA", "content://new/Game.gba", "Game")]);
        assert_eq!(fixes.len(), 1);
        assert_eq!(fixes[0].hashed, new);
        assert_eq!(fixes[0].plain, "Game");
        assert_eq!(fixes[0].stale, vec!["content://old/Game.gba".to_string()]);
    }

    #[test]
    fn cleanup_plan_leaves_games_alone_while_the_claimant_is_still_in_the_library() {
        let dir = tempfile::tempdir().unwrap();
        stale_setup(dir.path());
        let rows = parse(&std::fs::read_to_string(dir.path().join(FILE)).unwrap());
        let both = [lib("mGBA", "content://old/Game.gba", "Game"), lib("mGBA", "content://new/Game.gba", "Game")];
        assert!(plan(&rows, &both).is_empty());
    }

    #[test]
    fn cleanup_plan_ignores_plain_games_other_families_and_case() {
        let dir = tempfile::tempdir().unwrap();
        // A NES row holding "Game" never blocks a handheld game: not a claimant at all.
        resolve(dir.path(), "FCEUmm", "content://nes/Game.nes", "Game");
        let hashed = resolve(dir.path(), "mGBA", "content://a/Game.gba", "Game");
        assert_eq!(hashed, "Game");
        let rows = parse(&std::fs::read_to_string(dir.path().join(FILE)).unwrap());
        assert!(plan(&rows, &[lib("mGBA", "content://a/Game.gba", "Game")]).is_empty());
        // A case-only claimant counts, like decide().
        let d2 = tempfile::tempdir().unwrap();
        resolve(d2.path(), "mGBA", "content://old/GAME.gba", "GAME");
        let h = resolve(d2.path(), "mGBA", "content://new/Game.gba", "Game");
        assert_ne!(h, "Game");
        let rows = parse(&std::fs::read_to_string(d2.path().join(FILE)).unwrap());
        assert_eq!(plan(&rows, &[lib("mGBA", "content://new/Game.gba", "Game")]).len(), 1);
    }

    #[test]
    fn cleanup_plan_skips_a_name_two_library_games_would_both_take() {
        let dir = tempfile::tempdir().unwrap();
        resolve(dir.path(), "mGBA", "content://old/Game.gba", "Game");
        resolve(dir.path(), "mGBA", "content://b/Game.gba", "Game");
        resolve(dir.path(), "mGBA", "content://c/Game.gba", "Game");
        let rows = parse(&std::fs::read_to_string(dir.path().join(FILE)).unwrap());
        let library = [lib("mGBA", "content://b/Game.gba", "Game"), lib("mGBA", "content://c/Game.gba", "Game")];
        assert!(plan(&rows, &library).is_empty());
    }

    #[test]
    fn cleanup_apply_rewrites_rows_and_is_idempotent() {
        let dir = tempfile::tempdir().unwrap();
        let (_, new) = stale_setup(dir.path());
        resolve(dir.path(), "FCEUmm", "content://nes/Zelda.nes", "Zelda");
        let library = [lib("mGBA", "content://new/Game.gba", "Game")];
        let rows = parse(&std::fs::read_to_string(dir.path().join(FILE)).unwrap());
        let fixes = plan(&rows, &library);
        assert_eq!(apply(dir.path(), &fixes).unwrap(), vec!["content://new/Game.gba".to_string()]);
        assert_eq!(resolve(dir.path(), "mGBA", "content://new/Game.gba", "Game"), "Game");
        // The old ROM's row is gone; unrelated rows stay.
        let text = std::fs::read_to_string(dir.path().join(FILE)).unwrap();
        assert!(!text.contains("content://old/"), "{text}");
        assert!(text.contains("content://nes/Zelda.nes") && !text.contains(&new), "{text}");
        // Second run: nothing to plan, nothing to apply.
        let rows = parse(&text);
        assert!(plan(&rows, &library).is_empty());
        assert!(apply(dir.path(), &fixes).unwrap().is_empty());
        assert_eq!(std::fs::read_to_string(dir.path().join(FILE)).unwrap(), text);
    }

    #[test]
    fn cleanup_apply_skips_a_fix_whose_rows_changed() {
        let dir = tempfile::tempdir().unwrap();
        stale_setup(dir.path());
        let library = [lib("mGBA", "content://new/Game.gba", "Game")];
        let rows = parse(&std::fs::read_to_string(dir.path().join(FILE)).unwrap());
        let fixes = plan(&rows, &library);
        // A ROM that was not in the library when planned claims the name meanwhile.
        let mut forged = fixes[0].clone();
        forged.stale = vec!["content://other/Game.gba".to_string()];
        let before = std::fs::read(dir.path().join(FILE)).unwrap();
        assert!(apply(dir.path(), &[forged]).unwrap().is_empty());
        assert_eq!(std::fs::read(dir.path().join(FILE)).unwrap(), before);
        // A missing registry is an error, never a creation.
        let empty = tempfile::tempdir().unwrap();
        assert!(apply(empty.path(), &fixes).is_err());
    }

    #[test]
    fn cleanup_apply_keeps_legacy_three_column_claimants_blocking_until_stale() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("Saves")).unwrap();
        // First-format rows have no family and meet every family.
        std::fs::write(dir.path().join(FILE),
            "content://old/Game.gba\tGame\tGame\nhandheld\tcontent://new/Game.gba\tGame\tGame [11223344]\n").unwrap();
        let rows = parse(&std::fs::read_to_string(dir.path().join(FILE)).unwrap());
        let fixes = plan(&rows, &[lib("mGBA", "content://new/Game.gba", "Game")]);
        assert_eq!(fixes.len(), 1);
        assert_eq!(apply(dir.path(), &fixes).unwrap().len(), 1);
        let text = std::fs::read_to_string(dir.path().join(FILE)).unwrap();
        assert_eq!(parse(&text).len(), 1, "{text}");
    }

    #[test]
    fn cleanup_apply_works_for_a_three_column_own_row_with_a_family_claimant() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("Saves")).unwrap();
        // The game's own row is the legacy 3-column format; the stale claimant has a family.
        std::fs::write(dir.path().join(FILE),
            "handheld\tcontent://old/Game.gba\tGame\tGame\ncontent://new/Game.gba\tGame\tGame [11223344]\n").unwrap();
        let rows = parse(&std::fs::read_to_string(dir.path().join(FILE)).unwrap());
        let fixes = plan(&rows, &[lib("mGBA", "content://new/Game.gba", "Game")]);
        assert_eq!(fixes.len(), 1);
        assert_eq!(fixes[0].family, "handheld", "the fix carries the game's family");
        assert_eq!(apply(dir.path(), &fixes).unwrap(), vec!["content://new/Game.gba".to_string()]);
        let text = std::fs::read_to_string(dir.path().join(FILE)).unwrap();
        let rows = parse(&text);
        assert_eq!(rows.len(), 1, "{text}");
        assert_eq!(rows[0].assigned, "Game");
    }

    /// A content identity: `c` repeated to 64 hex.
    fn id(c: char) -> String {
        std::iter::repeat(c).take(64).collect()
    }

    fn text(dir: &Path) -> String {
        std::fs::read_to_string(dir.join(FILE)).unwrap()
    }

    fn registry(dir: &Path, rows: &str) {
        std::fs::create_dir_all(dir.join("Saves")).unwrap();
        std::fs::write(dir.join(FILE), rows).unwrap();
    }

    #[test]
    fn a_content_suffix_is_the_same_for_two_uris_with_one_id() {
        // Two devices: each has another ROM on the plain name, and this file at its own URI.
        let names: Vec<String> = ["content://one/x", "content://two/y"].iter().map(|uri| {
            let dir = tempfile::tempdir().unwrap();
            resolve(dir.path(), "mGBA", "content://first", "Game");
            resolve_with(dir.path(), "mGBA", uri, "Game", Some(&id('a')))
        }).collect();
        assert_eq!(names, ["Game [aaaaaaaa]", "Game [aaaaaaaa]"]);
    }

    #[test]
    fn a_held_content_suffix_grows_to_twelve_and_is_never_shared() {
        let dir = tempfile::tempdir().unwrap();
        let ask = |uri: &str| resolve_with(dir.path(), "mGBA", uri, "Game", Some(&id('A')));
        assert_eq!(ask("u1"), "Game", "the first keeps the plain name, id or not");
        assert_eq!(ask("u2"), "Game [aaaaaaaa]");
        assert_eq!(ask("u3"), "Game [aaaaaaaaaaaa]");
        // A fourth copy: both id names are held, so its URI's hash.
        assert_eq!(ask("u4"), format!("Game{}", suffix("u4")));
    }

    #[test]
    fn without_a_usable_id_the_suffix_is_the_uri_hash() {
        for bad in [None, Some(""), Some("abc"), Some("é")] {
            let dir = tempfile::tempdir().unwrap();
            resolve(dir.path(), "mGBA", "u1", "Game");
            assert_eq!(resolve_with(dir.path(), "mGBA", "u2", "Game", bad),
                format!("Game{}", suffix("u2")), "{bad:?}");
        }
    }

    #[test]
    fn a_name_a_moved_row_holds_is_not_given_out_again() {
        let dir = tempfile::tempdir().unwrap();
        resolve(dir.path(), "mGBA", "u1", "Game");
        let hashed = resolve(dir.path(), "mGBA", "old", "Game");
        retarget(dir.path(), "mGBA", "old", "new", "Game").unwrap();
        // Another ROM at the old place would hash to the moved row's name.
        let other = resolve(dir.path(), "mGBA", "old", "Game");
        assert_ne!(other, hashed);
        assert_eq!(other, format!("Game [{}]", &sha256_hex("old")[..12]));
    }

    #[test]
    fn rows_that_exist_are_answered_as_they_are_and_left_alone() {
        let dir = tempfile::tempdir().unwrap();
        let other = "content://a\tOld\tOld\nnes\tn\tGame\tGame\nhandheld\tu1\tGame\tGame\n\
                     handheld\tu2\tGame\tGame [11223344]\n";
        registry(dir.path(), other);
        // An existing row keeps its old suffix whatever id is given now.
        assert_eq!(resolve_with(dir.path(), "mGBA", "u2", "Game", Some(&id('b'))),
            "Game [11223344]");
        assert_eq!(row(dir.path(), "mGBA", "u2", "Game").unwrap(), "Game [11223344]");
        assert_eq!(text(dir.path()), other);
        resolve_with(dir.path(), "mGBA", "u3", "Game", Some(&id('b')));
        claim(dir.path(), "mGBA", "u4", "Game", "Game (hacks)").unwrap();
        rebind(dir.path(), "mGBA", "u4", "Game", "Game (hacks)", "Game 2").unwrap();
        retarget(dir.path(), "mGBA", "u4", "u5", "Game").unwrap();
        // Every earlier line as it was (a 3-column one gains its empty family).
        assert!(text(dir.path()).starts_with(&format!("\t{other}")), "{}", text(dir.path()));
        assert_eq!(parse(&text(dir.path()))[..4], parse(other)[..]);
    }

    #[test]
    fn row_answers_only_a_remembered_name_and_writes_nothing() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(row(dir.path(), "mGBA", "u1", "Game"), None);
        assert!(!dir.path().join("Saves").exists());
        resolve(dir.path(), "mGBA", "u1", "Game");
        assert_eq!(row(dir.path(), "mGBA", "u1", "Game").as_deref(), Some("Game"));
        assert_eq!(row(dir.path(), "mGBA", "u2", "Game"), None);
        assert_eq!(row(dir.path(), "mGBA", "u1", "Other"), None);
    }

    #[test]
    fn claim_is_refused_when_held_and_repeats_when_it_is_ours() {
        let dir = tempfile::tempdir().unwrap();
        claim(dir.path(), "mGBA", "u1", "Game", "Game [aaaaaaaa]").unwrap();
        let before = text(dir.path());
        claim(dir.path(), "mGBA", "u1", "Game", "Game [aaaaaaaa]").unwrap();
        // Held by another ROM of the family, without regard to case.
        assert_eq!(claim(dir.path(), "gpSP", "u2", "Game", "game [AAAAAAAA]"), Err(Taken));
        // A ROM that has a row is not renamed by a claim.
        assert_eq!(claim(dir.path(), "mGBA", "u1", "Game", "Game"), Err(Taken));
        assert_eq!(text(dir.path()), before);
        // Free elsewhere, and free here under another name.
        claim(dir.path(), "FCEUmm", "n1", "Game", "Game [aaaaaaaa]").unwrap();
        claim(dir.path(), "mGBA", "u2", "Game", "Game").unwrap();
        assert_eq!(resolve(dir.path(), "mGBA", "u2", "Game"), "Game");
    }

    #[test]
    fn claim_and_rebind_refuse_names_that_cannot_be_rows() {
        let dir = tempfile::tempdir().unwrap();
        claim(dir.path(), "mGBA", "u1", "Game", "Game").unwrap();
        let before = text(dir.path());
        for bad in ["", "a\tb", "a\nb", &"x".repeat(201)] {
            assert_eq!(claim(dir.path(), "mGBA", "u2", "Game", bad), Err(Taken), "{bad:?}");
            assert_eq!(rebind(dir.path(), "mGBA", "u1", "Game", "Game", bad), Err(Taken), "{bad:?}");
        }
        assert_eq!(claim(dir.path(), "mGBA", "u\t2", "Game", "Two"), Err(Taken));
        assert_eq!(retarget(dir.path(), "mGBA", "u1", "u\n2", "Game"), Err(Taken));
        assert_eq!(text(dir.path()), before);
    }

    #[test]
    fn rebind_there_and_back() {
        let dir = tempfile::tempdir().unwrap();
        resolve(dir.path(), "mGBA", "u1", "Game");
        let before = text(dir.path());
        rebind(dir.path(), "mGBA", "u1", "Game", "Game", "Game [aaaaaaaa]").unwrap();
        assert_eq!(row(dir.path(), "mGBA", "u1", "Game").as_deref(), Some("Game [aaaaaaaa]"));
        // A repeat succeeds.
        rebind(dir.path(), "mGBA", "u1", "Game", "Game", "Game [aaaaaaaa]").unwrap();
        rebind(dir.path(), "mGBA", "u1", "Game", "Game [aaaaaaaa]", "Game").unwrap();
        assert_eq!(text(dir.path()), before);
    }

    #[test]
    fn rebind_is_refused_when_held_not_from_that_name_or_without_a_row() {
        let dir = tempfile::tempdir().unwrap();
        resolve(dir.path(), "mGBA", "u1", "Game");
        claim(dir.path(), "mGBA", "u2", "Game", "Two").unwrap();
        let before = text(dir.path());
        assert_eq!(rebind(dir.path(), "mGBA", "u1", "Game", "Game", "TWO"), Err(Taken));
        assert_eq!(rebind(dir.path(), "mGBA", "u1", "Game", "Else", "Three"), Err(Taken));
        assert_eq!(rebind(dir.path(), "mGBA", "u3", "Game", "Game", "Three"), Err(Taken));
        assert_eq!(text(dir.path()), before);
    }

    #[test]
    fn retarget_there_and_back() {
        let dir = tempfile::tempdir().unwrap();
        resolve(dir.path(), "mGBA", "old", "Game");
        let before = text(dir.path());
        retarget(dir.path(), "mGBA", "old", "new", "Game").unwrap();
        assert_eq!(row(dir.path(), "mGBA", "new", "Game").as_deref(), Some("Game"));
        assert_eq!(row(dir.path(), "mGBA", "old", "Game"), None);
        retarget(dir.path(), "mGBA", "new", "old", "Game").unwrap();
        assert_eq!(text(dir.path()), before);
    }

    #[test]
    fn retarget_needs_a_row_of_the_family_and_a_free_target() {
        let dir = tempfile::tempdir().unwrap();
        resolve(dir.path(), "mGBA", "u1", "Game");
        resolve(dir.path(), "mGBA", "u2", "Game");
        let before = text(dir.path());
        assert_eq!(retarget(dir.path(), "mGBA", "u1", "u2", "Game"), Err(Taken));
        assert_eq!(retarget(dir.path(), "mGBA", "gone", "u3", "Game"), Err(Taken));
        assert_eq!(retarget(dir.path(), "FCEUmm", "u1", "u3", "Game"), Err(Taken));
        assert_eq!(text(dir.path()), before);
    }

    #[test]
    fn retarget_is_refused_while_a_third_rom_holds_the_name_too() {
        let dir = tempfile::tempdir().unwrap();
        // Not written by this build, but a file may hold it: one name, two ROMs.
        for (other, moved) in [("handheld", "handheld"), ("handheld", ""), ("", "handheld"), ("", "")] {
            registry(dir.path(), &format!("{other}\tthird\tgame\tGAME\n{moved}\told\tGame\tGame\n"));
            let before = text(dir.path());
            assert_eq!(retarget(dir.path(), "mGBA", "old", "new", "Game"), Err(Taken), "{other:?} {moved:?}");
            assert_eq!(text(dir.path()), before);
        }
        // The same name in another family is no reason.
        registry(dir.path(), "nes\tthird\tGame\tGame\nhandheld\told\tGame\tGame\n");
        retarget(dir.path(), "mGBA", "old", "new", "Game").unwrap();
        assert_eq!(row(dir.path(), "mGBA", "new", "Game").as_deref(), Some("Game"));
    }

    #[test]
    fn two_hundred_character_stems() {
        let dir = tempfile::tempdir().unwrap();
        let stem = "é".repeat(200);
        let ask = |uri: &str| resolve_with(dir.path(), "mGBA", uri, &stem, Some(&id('c')));
        assert_eq!(ask("u1"), stem);
        let (eight, twelve, hashed) = (ask("u2"), ask("u3"), ask("u4"));
        for (name, tail) in [(&eight, " [cccccccc]".to_owned()),
            (&twelve, " [cccccccccccc]".to_owned()), (&hashed, suffix("u4"))] {
            assert_eq!(name.chars().count(), 200, "{name}");
            assert!(name.ends_with(&tail), "{name}");
        }
        claim(dir.path(), "mGBA", "u5", "Game", &"y".repeat(200)).unwrap();
        rebind(dir.path(), "mGBA", "u5", "Game", &"y".repeat(200), &"z".repeat(200)).unwrap();
        assert_3_2_0_reads(dir.path());
    }

    #[test]
    fn the_3_2_0_parser_reads_what_the_new_functions_write() {
        let dir = tempfile::tempdir().unwrap();
        registry(dir.path(), "content://a\tOld\tOld\n");
        resolve(dir.path(), "mGBA", "u1", "Game");
        resolve_with(dir.path(), "mGBA", "u2", "Game", Some(&id('d')));
        assert_3_2_0_reads(dir.path());
        claim(dir.path(), "mGBA", "u3", "Game", "Game (hacks)").unwrap();
        assert_3_2_0_reads(dir.path());
        rebind(dir.path(), "mGBA", "u3", "Game", "Game (hacks)", "Game [dddddddddddd]").unwrap();
        assert_3_2_0_reads(dir.path());
        retarget(dir.path(), "mGBA", "u3", "u4", "Game").unwrap();
        // What a rolled-back 3.2.0 answers: its own row's name, as it is.
        let old = assert_3_2_0_reads(dir.path());
        let named: Vec<(&str, &str)> = old.iter()
            .map(|r| (r.uri.as_str(), r.assigned.as_str())).collect();
        assert_eq!(named, [("content://a", "Old"), ("u1", "Game"), ("u2", "Game [dddddddd]"),
            ("u4", "Game [dddddddddddd]")]);
    }

    #[test]
    fn unwritable_or_unreadable_storage_changes_nothing() {
        // Readable as empty, but Saves/ cannot be made: a link to nowhere.
        let dir = tempfile::tempdir().unwrap();
        std::os::unix::fs::symlink(dir.path().join("nowhere/at/all"), dir.path().join("Saves"))
            .unwrap();
        assert_eq!(claim(dir.path(), "mGBA", "u1", "Game", "Game"), Err(Taken));
        assert_eq!(resolve_with(dir.path(), "mGBA", "u1", "Game", Some(&id('e'))), "Game");
        assert!(!dir.path().join("nowhere").exists());
        // Unreadable: the registry is a folder.
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join(FILE)).unwrap();
        assert_eq!(row(dir.path(), "mGBA", "u1", "Game"), None);
        assert_eq!(claim(dir.path(), "mGBA", "u1", "Game", "Game"), Err(Taken));
        assert_eq!(rebind(dir.path(), "mGBA", "u1", "Game", "Game", "Two"), Err(Taken));
        assert_eq!(retarget(dir.path(), "mGBA", "u1", "u2", "Game"), Err(Taken));
        assert_eq!(resolve_with(dir.path(), "mGBA", "u1", "Game", None), "Game");
        assert_eq!(std::fs::read_dir(dir.path().join(FILE)).unwrap().count(), 0);
    }
}
