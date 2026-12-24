//! The name a game's saves go by: its ROM's file name without the extension, wherever the file is.
//! The same name and system in any folder, on any device, is one game: one battery save, one set of
//! states, one set of slot.'s own files ([`private_id`]). As in RetroArch.
//!
//! Two save families hold more than one system in one folder ([`systems`]): GB(C) and GBA, NES and
//! FDS. There the first system to launch a name keeps it; another gets a tag, `Tetris [GBA]`. That is
//! remembered in `Saves/SaveSystems.tsv` (`family<TAB>system<TAB>stem<TAB>save stem`).
//!
//! `Saves/SaveNames.tsv` (`family<TAB>uri<TAB>stem<TAB>save stem`) is what 3.2.0 and older kept per ROM
//! address. A second ROM with a name got `Game [1a2b3c4d]` there. Such a game keeps that name until
//! Library > Saves > Clean Up Save Names ([`plan`], [`apply`]). Launches and scans write the file only
//! to bring along a game that 3.2.0 saved as "Game (folder)" ([`takeover`]).
//!
//! Known limit: which of two systems keeps the plain name is first come, so two devices can differ.
use std::collections::{BTreeMap, HashSet};
use std::path::Path;
use std::sync::Mutex;

use crate::moved_files::{rom_id, sha256_hex, Index};

mod takeover;
use takeover::Rom;

const FILE: &str = "Saves/SaveNames.tsv";
const SYSTEMS_FILE: &str = "Saves/SaveSystems.tsv";
/// The longest save stem the runtime accepts is 200 characters.
const MAX_STEM: usize = 200;
/// Rows from the first format (no family column) belong to an unknown family.
const ANY_FAMILY: &str = "";

static LOCK: Mutex<()> = Mutex::new(());

/// A launch: the app's files folder, the family, the ROM and the name [`launch`] gave it.
type Launch = (std::path::PathBuf, String, String, String);
/// The last launch, and whether the engine has asked for its name ([`launched`]).
static LAUNCH: Mutex<Option<(Launch, bool)>> = Mutex::new(None);

/// One remembered decision of 3.2.0 or older, or of Clean Up.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Row {
    pub family: String,
    pub uri: String,
    pub stem: String,
    pub assigned: String,
}

/// The name a system has for a stem, in a family of several systems.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Claim {
    pub family: String,
    pub system: String,
    pub stem: String,
    pub assigned: String,
}

/// Both tables.
#[derive(Default)]
struct Tables { rows: Vec<Row>, claims: Vec<Claim> }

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

/// The systems whose saves meet in a family, with their ROM extensions; empty for a family of one.
fn systems(family: &str) -> &'static [(&'static str, &'static [&'static str])] {
    match family {
        "handheld" => &[("GB", &["gb", "gbc"]), ("GBA", &["gba"])],
        "nes" => &[("NES", &["nes", "fc", "unf", "unif"]), ("FDS", &["fds", "qd"])],
        _ => &[],
    }
}

/// [`systems`]' name for a platform (`Platform::dir_name`, Kotlin's `Systems.GBA`); None when the
/// family has one system or the platform is not of it.
fn system_of(family: &str, platform: &str) -> Option<&'static str> {
    let platform = if platform.eq_ignore_ascii_case("GBC") { "GB" } else { platform };
    systems(family).iter().map(|(name, _)| *name).find(|name| name.eq_ignore_ascii_case(platform))
}

fn extension(uri: &str) -> String {
    let name = uri.rsplit('/').next().unwrap_or(uri);
    name.rsplit_once('.').map_or(String::new(), |(_, ext)| ext.to_ascii_lowercase())
}

/// The system a ROM address says it is, by its extension.
fn system_of_uri(family: &str, uri: &str) -> Option<&'static str> {
    let ext = extension(uri);
    systems(family).iter().find(|(_, exts)| exts.contains(&ext.as_str())).map(|(name, _)| *name)
}

fn tagged(stem: &str, system: &str) -> String {
    let tag = format!(" [{system}]");
    let keep: String = stem.chars().take(MAX_STEM - tag.len()).collect();
    keep + &tag
}

/// Up to 3.2.0 the engine named the saves of a game that was in two All Systems folders by the title on
/// the shelf, "Game (folder)"; the app's side knew it as "Game", so they were never copied anywhere.
/// [`takeover`] brings them along; when the game was launched under "Game" before that, Clean Up offers them.
fn with_folder(row: &Row, uri: &str, stem: &str) -> bool {
    row.uri == uri && row.assigned != stem && row.stem.strip_prefix(stem)
        .and_then(|rest| rest.strip_prefix(" (")).and_then(|rest| rest.strip_suffix(')'))
        // Not a disc that is part of a set now.
        .is_some_and(|label| !["disc", "disk", "cd"].iter().any(|d| label.to_lowercase().starts_with(d)))
}

/// The name whose private files an older version kept under this ROM's address.
fn older_name(tables: &Tables, family: &str, platform: &str, uri: &str, stem: &str) -> String {
    tables.rows.iter().find(|r| with_folder(r, uri, stem) && same_family(&r.family, family))
        .map_or_else(|| decide(tables, family, platform, uri, stem), |row| row.assigned.clone())
}

fn same_family(row_family: &str, family: &str) -> bool {
    row_family == family || row_family == ANY_FAMILY
}

/// What an older version, or Clean Up, gave this very ROM.
fn old_answer<'a>(rows: &'a [Row], family: &str, uri: &str, stem: &str) -> Option<&'a Row> {
    rows.iter().find(|r| r.uri == uri && r.stem == stem && same_family(&r.family, family))
}

/// The name by the rule: the plain stem, or the system's tag when another system has that.
fn by_rule(tables: &Tables, family: &str, platform: &str, stem: &str) -> String {
    let Some(system) = system_of(family, platform) else { return stem.to_owned() };
    // Compared without case: the save folder may be case-insensitive.
    let lower = stem.to_lowercase();
    if let Some(own) = tables.claims.iter().find(|c| c.family == family && c.system == system
        && c.stem.to_lowercase() == lower) {
        return own.assigned.clone();
    }
    let taken = tables.claims.iter().any(|c| c.family == family && c.system != system
            && c.assigned.to_lowercase() == lower)
        || tables.rows.iter().any(|r| same_family(&r.family, family)
            && r.assigned.to_lowercase() == lower
            && system_of_uri(family, &r.uri).is_some_and(|other| other != system));
    if taken { tagged(stem, system) } else { stem.to_owned() }
}

/// The save name of the ROM at `uri`: the older answer, else the rule.
fn decide(tables: &Tables, family: &str, platform: &str, uri: &str, stem: &str) -> String {
    old_answer(&tables.rows, family, uri, stem).map_or_else(
        || by_rule(tables, family, platform, stem), |row| row.assigned.clone())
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

fn read_or_empty(path: &Path) -> std::io::Result<String> {
    match std::fs::read_to_string(path) {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(String::new()),
        other => other,
    }
}

/// Both tables; an error when one exists but cannot be read.
fn read(storage: &Path) -> std::io::Result<Tables> {
    let rows = parse(&read_or_empty(&storage.join(FILE))?);
    let claims = read_or_empty(&storage.join(SYSTEMS_FILE))?.lines()
        .filter_map(|line| match line.split('\t').collect::<Vec<_>>().as_slice() {
            [family, system, stem, assigned] if !stem.is_empty() && !assigned.is_empty() =>
                Some(Claim { family: (*family).into(), system: (*system).into(),
                    stem: (*stem).into(), assigned: (*assigned).into() }),
            _ => None,
        }).collect();
    Ok(Tables { rows, claims })
}

/// Rewritten whole through a temporary file: a crash leaves the old file or the new one.
fn write(storage: &Path, file: &str, text: &str) -> std::io::Result<()> {
    std::fs::create_dir_all(storage.join("Saves"))?;
    slot_store::atomic_write(&storage.join(file), text.as_bytes())
}

fn clean(value: &str) -> bool {
    !value.is_empty() && !value.contains(['\t', '\n', '\r'])
}

/// Whether these can be a row: nothing that would break a line or a column.
fn askable(core: &str, uri: &str, stem: &str) -> bool {
    clean(uri) && clean(stem) && !core.contains(['\t', '\n', '\r'])
}

/// The id slot.'s own files of a game go by (resume states, guards, Polaroids, links): one per save
/// name, so every copy of a game, and a moved one, has the same. 64 hex, as the SHA-256 of the ROM's
/// address was up to 3.2.0.
pub fn private_id(core: &str, save_stem: &str) -> String {
    sha256_hex(&format!("slot-save-name\n{}\n{save_stem}", family(core)))
}

/// The save name for the ROM at `uri` (whose file stem is `stem`, of `platform`) run by `core` (its
/// libretro key or RetroArch folder name). `storage` is the app's files folder. A launch asks this: it
/// remembers which system has the name, and brings along slot.'s own files that an older version kept
/// under the ROM's address, and the save of a "Game (folder)" ([`takeover`]). An error when that save
/// could not be brought along: the game must not start without it. When the tables cannot be read it
/// answers `stem`.
pub fn launch(storage: &Path, core: &str, platform: &str, uri: &str, stem: &str) -> std::io::Result<String> {
    let name = name_for_launch(storage, core, platform, uri, stem)?;
    *LAUNCH.lock().unwrap_or_else(|e| e.into_inner()) =
        Some(((storage.to_owned(), family(core), uri.to_owned(), name.clone()), false));
    Ok(name)
}

/// For the engine: the name [`launch`] just gave this ROM, else [`peek`]. The library on the shelf can be
/// one of 3.2.0 until the first scan ends, with "Game (folder)" as the stem.
pub fn launched(storage: &Path, core: &str, platform: &str, uri: &str, stem: &str) -> String {
    if let Some(((root, of, rom, name), asked)) = LAUNCH.lock().unwrap_or_else(|e| e.into_inner()).as_mut() {
        if !*asked && root == storage && *of == family(core) && rom == uri {
            *asked = true;
            return name.clone();
        }
    }
    peek(storage, core, platform, uri, stem)
}

/// [`launch`], in tests that are not about its errors.
#[cfg(test)]
fn resolve(storage: &Path, core: &str, platform: &str, uri: &str, stem: &str) -> String {
    launch(storage, core, platform, uri, stem).unwrap()
}

fn name_for_launch(storage: &Path, core: &str, platform: &str, uri: &str, stem: &str) -> std::io::Result<String> {
    // Odd names are rejected later by the launch checks; leave them as they are.
    if !askable(core, uri, stem) { return Ok(stem.to_owned()); }
    let family = family(core);
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut tables = match read(storage) {
        Ok(tables) => tables,
        Err(error) => {
            eprintln!("slot-konkr: save names unreadable: {error}");
            return Ok(stem.to_owned());
        }
    };
    let assigned = decide(&tables, &family, platform, uri, stem);
    if let Some(system) = system_of(&family, platform) {
        let claimed = tables.claims.iter().any(|c| c.family == family && c.system == system
            && c.stem.to_lowercase() == stem.to_lowercase());
        // Not a game that still has a coded name: its plain name is not its own yet.
        if !claimed && (assigned == stem || assigned == tagged(stem, system)) {
            tables.claims.push(Claim { family: family.clone(), system: system.into(),
                stem: stem.into(), assigned: assigned.clone() });
            let text: String = tables.claims.iter().map(|c| format!("{}\t{}\t{}\t{}\n",
                c.family, c.system, c.stem, c.assigned)).collect();
            if let Err(error) = write(storage, SYSTEMS_FILE, &text) {
                eprintln!("slot-konkr: save name not remembered: {error}");
            }
        }
    }
    let new = private_id(core, &assigned);
    let rom = Rom { uri, stem };
    if takeover::has_rows(&tables, &family, rom) && !Index::settled(storage, &new) {
        let files = Index::read(storage)?;
        takeover::take_over(storage, &mut tables, &files, &family, platform, &[rom], &assigned, &takeover::titles(storage))?;
        return Ok(assigned);
    }
    let older = older_name(&tables, &family, platform, uri, stem) == assigned;
    if !Index::settled(storage, &new) {
        let carried = Index::read(storage).and_then(|files| {
            end_cut_off(&files, &tables.rows, &HashSet::from([family.as_str()]), &new)?;
            if Index::settled(storage, &new) { return Ok(()); }
            split_cores(storage, &files, &tables, &family, platform, uri, stem)?;
            // A sync can have been first with a note or two.
            if older && files.only_synced(&new) { files.join(&rom_id(uri), &new) } else { files.settle(&new) }
        });
        if let Err(error) = carried {
            eprintln!("slot-konkr: private files of an older version not renamed: {error}");
        }
    }
    Ok(assigned)
}

/// What [`launch`] would answer, without remembering or moving anything. For everything that is not
/// a launch.
pub fn peek(storage: &Path, core: &str, platform: &str, uri: &str, stem: &str) -> String {
    if !askable(core, uri, stem) { return stem.to_owned(); }
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    read(storage).map_or_else(|_| stem.to_owned(),
        |tables| decide(&tables, &family(core), platform, uri, stem))
}

/// A ROM of the library: its save folder name (or core key), its platform, its document URI and its
/// plain file stem (what [`launch`] is asked with). Every copy of a game is one.
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct LibEntry {
    pub core: String,
    pub system: String,
    pub uri: String,
    pub stem: String,
    /// The identical ROM that is shown in its place, or empty.
    #[serde(default)]
    pub copy_of: String,
    /// Another ROM with its name was not compared with it (yet): they can be one game or two.
    #[serde(default)]
    pub uncompared: bool,
}

// ---------------------------------------------------------------------------------------------
// slot.'s own files: from the ROM's address (3.2.0 and older) to the save name
// ---------------------------------------------------------------------------------------------

/// Ends a carry into `new` that was cut off. When the name it comes from is still in use, Clean Up
/// was stopped before it switched the name, and nothing has been renamed yet: forgotten.
fn end_cut_off(files: &Index, rows: &[Row], families: &HashSet<&str>, new: &str) -> std::io::Result<()> {
    let Some(old) = files.cut_off(new) else { return Ok(()) };
    let in_use = rows.iter().any(|r| families.iter().any(|family|
        same_family(&r.family, family) && private_id(family, &r.assigned) == old));
    if in_use { files.forget(new) } else { files.carry(&old, new) }
}

/// The two cores of the Neo Geo Pocket keep saves of their own, so a name has an id in each family. The older version
/// had one id for the ROM: what is there of the core that is not selected goes to its own name.
fn split_cores(storage: &Path, files: &Index, tables: &Tables, family: &str, platform: &str, uri: &str, stem: &str) -> std::io::Result<()> {
    let other = match family { "mednafen_ngp" => "race", "race" => "mednafen_ngp", _ => return Ok(()) };
    let new = private_id(other, &older_name(tables, other, platform, uri, stem));
    if Index::settled(storage, &new) { return Ok(()); }
    files.split(&rom_id(uri), &new, |core| self::family(core) == other)
}

/// Renames slot.'s own files from the ROM's address to the save name, for every ROM of `library`; how
/// many games had some. A name that was launched since, or has files that no sync wrote, is left alone. Several copies
/// with files: the newest file wins, the others stay where they are. Nothing is deleted.
///
/// First the games that 3.2.0 saved as "Game (folder)" ([`takeover`]), each with its identical copies: only
/// one of those is on the shelf now, so what was played last of any of them goes on.
pub fn rekey(storage: &Path, library: &[LibEntry]) -> std::io::Result<usize> {
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut tables = read(storage)?;
    let (mut taken, waiting) = take_over_all(storage, &mut tables, library)?;
    let files = Index::read(storage)?;
    let families: Vec<String> = library.iter().map(|e| family(&e.core)).collect::<HashSet<_>>()
        .into_iter().collect();
    let families: HashSet<&str> = families.iter().map(String::as_str).collect();
    // A game that can't be renamed now does not keep the others from it. The next scan, or its launch, tries again.
    let failed = |error| eprintln!("slot-konkr: private files of a game not renamed yet: {error}");
    for new in files.all_cut_off() {
        if let Err(error) = end_cut_off(&files, &tables.rows, &families, &new) { failed(error); }
    }
    // new id -> (the system, the ROMs' old ids)
    let mut wanted: BTreeMap<String, Vec<(Option<&'static str>, String)>> = BTreeMap::new();
    for entry in library {
        if !askable(&entry.core, &entry.uri, &entry.stem) || waiting.contains(&entry.uri) { continue; }
        let old = rom_id(&entry.uri);
        if files.is_empty(&old) { continue; }
        let family = family(&entry.core);
        if let Err(error) = split_cores(storage, &files, &tables, &family, &entry.system, &entry.uri, &entry.stem) {
            failed(error);
            continue;
        }
        if files.is_empty(&old) { continue; }
        let assigned = older_name(&tables, &family, &entry.system, &entry.uri, &entry.stem);
        wanted.entry(private_id(&entry.core, &assigned)).or_default()
            .push((system_of(&family, &entry.system), old));
    }
    for (new, from) in wanted {
        // Two systems that would share the name: the launches decide which one has it.
        if from.iter().any(|(system, _)| *system != from[0].0)
            || Index::settled(storage, &new) || !files.only_synced(&new) { continue; }
        let Some((_, old)) = from.iter().max_by_key(|(_, old)| files.newest(old)) else { continue };
        match files.join(old, &new) {
            Ok(()) => taken += 1,
            Err(error) => failed(error),
        }
    }
    Ok(taken)
}

/// How many games were taken over, and the ROMs that wait: for the next scan, those that were not compared with another
/// one of their name (taken for two versions, the older save could go on); for their launch, one that failed now, and the
/// ROM that was launched last, which may be running.
fn take_over_all(storage: &Path, tables: &mut Tables, library: &[LibEntry]) -> std::io::Result<(usize, HashSet<String>)> {
    let (mut count, mut waiting) = (0, HashSet::new());
    let mut read_once = None;
    let titled: HashSet<&str> = tables.rows.iter().filter(|r| r.stem.ends_with(')')).map(|r| r.uri.as_str()).collect();
    let titled: HashSet<&str> = library.iter().filter(|e| titled.contains(e.uri.as_str()))
        .map(|e| if e.copy_of.is_empty() { &e.uri } else { &e.copy_of }.as_str()).collect();
    for shown in library.iter().filter(|e| titled.contains(e.uri.as_str())) {
        let family = family(&shown.core);
        let copies: Vec<&LibEntry> = std::iter::once(shown).chain(library.iter()
            .filter(|e| e.copy_of == shown.uri && self::family(&e.core) == family)).collect();
        let roms: Vec<Rom> = copies.iter().filter(|e| askable(&e.core, &e.uri, &e.stem))
            .map(|e| Rom { uri: &e.uri, stem: &e.stem }).collect();
        if roms.first().is_none_or(|r| r.uri != shown.uri)
            || !roms.iter().any(|r| takeover::has_rows(tables, &family, *r)) { continue; }
        let plain = by_rule(tables, &family, &shown.system, &shown.stem);
        let elsewhere = library.iter().any(|e| roms.iter().all(|r| r.uri != e.uri) && self::family(&e.core) == family
            && decide(tables, &family, &e.system, &e.uri, &e.stem).to_lowercase() == plain.to_lowercase());
        let target = takeover::target(storage, tables, &family, &shown.system, &roms, elsewhere);
        if Index::settled(storage, &private_id(&family, &target)) { continue; }
        let same_name = |e: &&LibEntry| self::family(&e.core) == family && e.stem.to_lowercase() == shown.stem.to_lowercase();
        if copies.iter().any(|e| e.uncompared) {
            waiting.extend(library.iter().filter(same_name).filter(|e| e.uncompared || copies.iter().any(|c| c.uri == e.uri))
                .map(|e| e.uri.clone()));
            continue;
        }
        let running = LAUNCH.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
            .is_some_and(|((root, _, uri, _), _)| root == storage && roms.iter().any(|r| r.uri == uri));
        if read_once.is_none() { read_once = Some((Index::read(storage)?, takeover::titles(storage))); }
        let Some((files, titles)) = &read_once else { continue };
        match if running { Ok(false) } else {
            takeover::take_over(storage, tables, files, &family, &shown.system, &roms, &target, titles)
        } {
            Ok(true) => count += 1,
            other => {
                if let Err(error) = other { eprintln!("slot-konkr: {} not brought along yet: {error}", shown.stem); }
                waiting.extend(roms.iter().map(|r| r.uri.to_owned()));
            }
        }
    }
    Ok((count, waiting))
}

// ---------------------------------------------------------------------------------------------
// Clean Up Save Names: from a coded name (3.2.0 and older) to the name by the rule
// ---------------------------------------------------------------------------------------------

/// A save under a coded name, and the library game it belongs to.
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct Fix {
    pub family: String,
    /// The library game.
    pub uri: String,
    /// The ROM the row was written for: the same, or one that is no longer in the library.
    pub row_uri: String,
    pub stem: String,
    /// The name the saves have now ("Game [1a2b3c4d]").
    pub hashed: String,
    /// The name they get: the plain stem, or the system's tag.
    pub plain: String,
    /// slot. has files of its own (a resume state, Polaroids) under `plain` already.
    #[serde(default)]
    pub taken: bool,
    /// For [`apply`]: the saves under `hashed` are the ones that go on, so slot.'s own files go along.
    #[serde(default)]
    pub coded_wins: bool,
}

/// Whether `value` is a name 3.2.0 or older gave a second ROM: the stem and 8 hex of its address.
fn coded(row: &Row) -> bool {
    row.assigned.strip_suffix(']').and_then(|s| s.rsplit_once(" [")).is_some_and(|(_, code)|
        code.len() == 8 && code.bytes().all(|b| b.is_ascii_hexdigit())) && row.assigned != row.stem
}

/// Pure plan: every library ROM whose own row has a coded name, then every coded row whose ROM is no
/// longer in the library but whose name and system a library game has: that save is that game's. One
/// fix for each target name; the next run finds the others.
fn fixes(tables: &Tables, library: &[LibEntry]) -> Vec<Fix> {
    let live: HashSet<&str> = library.iter().map(|e| e.uri.as_str()).collect();
    let mut out: Vec<Fix> = Vec::new();
    let mut targets = HashSet::new();
    for orphans in [false, true] {
        for entry in library.iter().filter(|e| askable(&e.core, &e.uri, &e.stem)) {
            let family = family(&entry.core);
            for row in tables.rows.iter().filter(|r| same_family(&r.family, &family)) {
                let belongs = if !orphans {
                    (row.uri == entry.uri && row.stem == entry.stem && coded(row))
                        || with_folder(row, &entry.uri, &entry.stem)
                } else {
                    row.stem == entry.stem && coded(row) && !live.contains(row.uri.as_str())
                        && (row.family != ANY_FAMILY || extension(&row.uri) == extension(&entry.uri))
                        && (systems(&family).is_empty() || system_of_uri(&family, &row.uri)
                            .is_some_and(|system| Some(system) == system_of(&family, &entry.system)))
                };
                let plain = by_rule(tables, &family, &entry.system, &entry.stem);
                if !belongs || plain == row.assigned
                    || !targets.insert((family.clone(), plain.to_lowercase())) { continue; }
                out.push(Fix { family: family.clone(), uri: entry.uri.clone(), row_uri: row.uri.clone(),
                    stem: row.stem.clone(), hashed: row.assigned.clone(), plain,
                    taken: false, coded_wins: false });
            }
        }
    }
    out
}

/// [`fixes`] over the stored tables. A row of a ROM that is gone is only offered when something was
/// saved under its name. Never writes.
pub fn plan(storage: &Path, library: &[LibEntry]) -> std::io::Result<Vec<Fix>> {
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let tables = read(storage)?;
    let files = Index::read(storage)?;
    let used = |fix: &Fix| !files.is_empty(&private_id(&fix.family, &fix.hashed))
        || !files.is_empty(&rom_id(&fix.row_uri)) || files.saved_as(&fix.hashed);
    // Unused rows go first: they must not stand before another save for the same name.
    let tables = Tables { claims: tables.claims, rows: tables.rows.into_iter().filter(|row|
        (coded(row) && library.iter().any(|e| e.uri == row.uri && e.stem == row.stem))
            || (!coded(row) && !library.iter().any(|e| with_folder(row, &e.uri, &e.stem))) || {
            let family = if row.family == ANY_FAMILY { library.iter()
                .find(|e| e.stem == row.stem || e.uri == row.uri).map_or(String::new(), |e| self::family(&e.core))
            } else { row.family.clone() };
            used(&Fix { family, uri: String::new(), row_uri: row.uri.clone(), stem: String::new(),
                hashed: row.assigned.clone(), plain: String::new(), taken: false, coded_wins: false })
        }).collect() };
    let mut out = fixes(&tables, library);
    for fix in &mut out { fix.taken = !files.is_empty(&private_id(&fix.family, &fix.plain)); }
    Ok(out)
}

/// Switches the names of fixes whose saves the caller has already copied to `plain`; the `uri`s that
/// were changed. A fix whose row changed in the meantime is skipped, never forced. Where the coded
/// save won, slot.'s own files go to the new name with it, and what was there is set aside.
pub fn apply(storage: &Path, fixes: &[Fix]) -> std::io::Result<Vec<String>> {
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut rows = parse(&std::fs::read_to_string(storage.join(FILE))?);
    let mut done = Vec::new();
    for fix in fixes {
        if !clean(&fix.plain) { continue; }
        let Some(own) = rows.iter().position(|r| r.uri == fix.row_uri && r.stem == fix.stem
            && r.assigned == fix.hashed && same_family(&r.family, &fix.family)) else { continue };
        let new = private_id(&fix.family, &fix.plain);
        let mut old = private_id(&fix.family, &fix.hashed);
        let files = Index::read(storage)?;
        if files.is_empty(&old) { old = rom_id(&fix.row_uri); }
        // Noted before the name is switched and renamed after: see `end_cut_off`.
        if fix.coded_wins {
            if let Err(error) = files.begin(&old, &new) {
                eprintln!("slot-konkr: {} not cleaned up: {error}", fix.hashed);
                continue;
            }
        }
        rows[own].assigned = fix.plain.clone();
        if let Err(error) = write(storage, FILE, &render(&rows)) {
            let _ = files.forget(&new);
            return if done.is_empty() { Err(error) } else { Ok(done) };
        }
        if fix.coded_wins {
            if let Err(error) = files.carry(&old, &new) {
                eprintln!("slot-konkr: private files of a cleaned up name not renamed yet: {error}");
            }
        }
        done.push(fix.uri.clone());
    }
    Ok(done)
}

#[cfg(test)]
mod tests {
    use super::*;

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

    fn dir() -> tempfile::TempDir { tempfile::tempdir().unwrap() }
    fn put(root: &Path, name: &str, text: &str) {
        std::fs::create_dir_all(root.join(name).parent().unwrap()).unwrap();
        std::fs::write(root.join(name), text).unwrap();
    }
    fn get(root: &Path, name: &str) -> Option<String> { std::fs::read_to_string(root.join(name)).ok() }
    fn lib(core: &str, system: &str, uri: &str, stem: &str) -> LibEntry {
        LibEntry { core: core.into(), system: system.into(), uri: uri.into(), stem: stem.into(), copy_of: String::new(), uncompared: false }
    }
    fn state(id: &str) -> String { format!("Saves/{id}.mgba.state") }
    const CODED: &str = "Game [11223344]";

    #[test]
    fn one_name_in_two_folders_is_one_save_and_nothing_is_stored() {
        let dir = dir();
        for (core, system, ext) in [("geolith", "NEOGEO", "neo"), ("Snes9x", "SNES", "sfc"), ("snes9x", "SNES", "smc")] {
            for folder in ["a", "b"] {
                let uri = format!("content://{folder}/Game.{ext}");
                assert_eq!(resolve(dir.path(), core, system, &uri, "Game"), "Game");
                assert_eq!(peek(dir.path(), core, system, &uri, "Game"), "Game");
            }
        }
        assert!(!dir.path().join(FILE).exists() && !dir.path().join(SYSTEMS_FILE).exists());
    }

    #[test]
    fn the_second_system_in_a_folder_gets_its_tag() {
        for (first, second, tag) in [(("GB", "gb"), ("GBA", "gba"), "Tetris [GBA]"),
            (("GBA", "gba"), ("GB", "gb"), "Tetris [GB]"), (("GBA", "gba"), ("GBC", "gbc"), "Tetris [GB]")] {
            let dir = dir();
            let ask = |(system, ext): (&str, &str), folder: &str|
                resolve(dir.path(), "mGBA", system, &format!("content://{folder}/Tetris.{ext}"), "Tetris");
            assert_eq!(ask(first, "a"), "Tetris");
            assert_eq!(ask(second, "a"), tag);
            // The same in another folder, with another case, and again.
            assert_eq!(ask(second, "b"), tag);
            assert_eq!(ask(first, "b"), "Tetris");
            assert_eq!(resolve(dir.path(), "gpSP", second.0, "x", "TETRIS"), tag);
        }
        let dir = dir();
        assert_eq!(resolve(dir.path(), "fceumm", "FDS", "a/Zelda.fds", "Zelda"), "Zelda");
        assert_eq!(resolve(dir.path(), "Nestopia", "NES", "a/Zelda.nes", "Zelda"), "Zelda [NES]");
        assert_eq!(get(dir.path(), SYSTEMS_FILE).unwrap(),
            "nes\tFDS\tZelda\tZelda\nnes\tNES\tZelda\tZelda [NES]\n");
        // Another family's name does not meet these.
        assert_eq!(resolve(dir.path(), "mGBA", "GB", "a/Zelda.gb", "Zelda"), "Zelda");
    }

    #[test]
    fn gb_and_gbc_are_one_system() {
        let dir = dir();
        assert_eq!(resolve(dir.path(), "mGBA", "GB", "a/Game.gb", "Game"), "Game");
        assert_eq!(resolve(dir.path(), "Gambatte", "GBC", "a/Game.gbc", "Game"), "Game");
    }

    #[test]
    fn a_tag_stays_within_the_limit() {
        let dir = dir();
        let stem = "x".repeat(200);
        resolve(dir.path(), "mGBA", "GB", "a.gb", &stem);
        let tag = resolve(dir.path(), "mGBA", "GBA", "a.gba", &stem);
        assert!(tag.chars().count() == 200 && tag.ends_with(" [GBA]"), "{tag}");
    }

    #[test]
    fn peek_writes_nothing_and_answers_as_a_launch() {
        let dir = dir();
        assert_eq!(peek(dir.path(), "mGBA", "GB", "a.gb", "Game"), "Game");
        assert!(!dir.path().join("Saves").exists());
        resolve(dir.path(), "mGBA", "GB", "a.gb", "Game");
        let before = get(dir.path(), SYSTEMS_FILE);
        assert_eq!(peek(dir.path(), "mGBA", "GBA", "a.gba", "Game"), "Game [GBA]");
        assert_eq!(get(dir.path(), SYSTEMS_FILE), before);
    }

    #[test]
    fn older_answers_stand_and_older_rows_are_never_rewritten() {
        let dir = dir();
        let old = format!("handheld\tcontent://a/Game.gb\tGame\tGame\nhandheld\tcontent://b/Game.gb\tGame\t{CODED}\ntorn\tline\n");
        put(dir.path(), FILE, &old);
        assert_eq!(resolve(dir.path(), "mGBA", "GB", "content://b/Game.gb", "Game"), CODED);
        // The older plain row of a .gb is the other system for a .gba, before any launch.
        assert_eq!(resolve(dir.path(), "mGBA", "GBA", "content://a/Game.gba", "Game"), "Game [GBA]");
        // A third copy is the plain game.
        assert_eq!(resolve(dir.path(), "mGBA", "GB", "content://c/Game.gb", "Game"), "Game");
        assert_eq!(resolve(dir.path(), "mGBA", "GB", "content://a/Game.gb", "Game"), "Game");
        assert_eq!(get(dir.path(), FILE).unwrap(), old);
    }

    #[test]
    fn a_launch_of_an_older_plain_row_claims_the_name() {
        let dir = dir();
        // A .zip does not say which system it is; the launch does.
        put(dir.path(), FILE, "handheld\ta/Game.zip\tGame\tGame\n");
        assert_eq!(peek(dir.path(), "mGBA", "GBA", "a/Game.gba", "Game"), "Game");
        assert_eq!(resolve(dir.path(), "mGBA", "GB", "a/Game.zip", "Game"), "Game");
        assert_eq!(resolve(dir.path(), "mGBA", "GBA", "a/Game.gba", "Game"), "Game [GBA]");
    }

    #[test]
    fn three_column_rows_count() {
        let dir = dir();
        put(dir.path(), FILE, "a/Game.gb\tGame\tGame\nb/Game.gb\tGame\tGame [11223344]\n");
        assert_eq!(peek(dir.path(), "mGBA", "GB", "b/Game.gb", "Game"), CODED);
        assert_eq!(peek(dir.path(), "mGBA", "GBA", "a/Game.gba", "Game"), "Game [GBA]");
        // A .gb row says nothing in a family without that system.
        assert_eq!(peek(dir.path(), "FCEUmm", "NES", "a/Game.nes", "Game"), "Game");
    }

    #[test]
    fn an_unreadable_table_or_storage_answers_the_stem() {
        let dir = dir();
        std::fs::create_dir_all(dir.path().join(FILE)).unwrap();
        assert_eq!(resolve(dir.path(), "mGBA", "GB", "a.gb", "Game"), "Game");
        assert!(!dir.path().join(SYSTEMS_FILE).exists());
        let file = dir.path().join("blocker");
        std::fs::write(&file, b"x").unwrap();
        assert_eq!(resolve(&file, "geolith", "NEOGEO", "a", "Game"), "Game");
        assert_eq!(resolve(dir.path(), "geolith", "NEOGEO", "a\tb", "Game"), "Game");
    }

    #[test]
    fn the_private_id_follows_the_save_name() {
        let id = private_id("mGBA", "Game");
        assert_eq!(id, sha256_hex("slot-save-name\nhandheld\nGame"));
        assert_eq!(id, private_id("gpsp", "Game"));
        for other in [private_id("mgba", CODED), private_id("mgba", "Game [GBA]"), private_id("FCEUmm", "Game")] {
            assert_ne!(id, other);
        }
        assert!(id.len() == 64 && id.bytes().all(|b| b.is_ascii_hexdigit()));
    }

    #[test]
    fn rekey_renames_once_and_only_to_an_empty_name() {
        let dir = dir();
        let root = dir.path();
        put(root, FILE, &format!("handheld\tb\tGame\t{CODED}\n"));
        put(root, &state(&rom_id("a")), "plain");
        put(root, &state(&rom_id("b")), "coded");
        put(root, &state(&rom_id("c")), "old");
        put(root, &state(&private_id("mGBA", "Taken")), "new");
        let library = [lib("mGBA", "GBA", "a", "Game"), lib("gpSP", "GBA", "b", "Game"), lib("mGBA", "GBA", "c", "Taken")];
        assert_eq!(rekey(root, &library).unwrap(), 2);
        assert_eq!(get(root, &state(&private_id("mGBA", "Game"))).unwrap(), "plain");
        assert_eq!(get(root, &state(&private_id("mGBA", CODED))).unwrap(), "coded");
        assert_eq!(get(root, &state(&private_id("mGBA", "Taken"))).unwrap(), "new");
        assert_eq!(get(root, &state(&rom_id("c"))).unwrap(), "old");
        assert_eq!(rekey(root, &library).unwrap(), 0);
    }

    #[test]
    fn of_two_copies_the_newest_is_taken_and_the_other_never_comes_back() {
        let dir = dir();
        let root = dir.path();
        put(root, &state(&rom_id("b")), "newer");
        put(root, &state(&rom_id("a")), "older");
        std::fs::File::options().write(true).open(root.join(state(&rom_id("a")))).unwrap()
            .set_modified(std::time::SystemTime::now() - std::time::Duration::from_secs(60)).unwrap();
        let library = [lib("mGBA", "GBA", "a", "Game"), lib("mGBA", "GBA", "b", "Game")];
        assert_eq!(rekey(root, &library).unwrap(), 1);
        let new = state(&private_id("mGBA", "Game"));
        assert_eq!(get(root, &new).unwrap(), "newer");
        assert_eq!(get(root, &state(&rom_id("a"))).unwrap(), "older");
        // Without a state of its own now, the game must not resume the other copy's old one.
        std::fs::remove_file(root.join(&new)).unwrap();
        assert_eq!(rekey(root, &library).unwrap(), 0);
        resolve(root, "mGBA", "GBA", "a", "Game");
        assert!(get(root, &new).is_none());
    }

    #[test]
    fn what_a_sync_wrote_under_the_new_id_first_does_not_leave_the_older_files_behind() {
        for launch in [false, true] {
            for wrote in ["Saves/{}.mgba.cloud-state.once", "Saves/{}.mgba.adopt-folder.once", "Saves/ManualLinks/{}.mgba.links"] {
                let dir = dir();
                let root = dir.path();
                let (old, new) = (rom_id("a"), private_id("mGBA", "Game"));
                put(root, &state(&old), "resume");
                put(root, &format!("Saves/{old}.mgba.state-stale.once"), "1");
                put(root, &format!("States/GBA/mgba/{old}/2026-12-01_10-00-00.state"), "polaroid");
                put(root, &format!("Saves/ManualLinks/{old}.mgba.links"), ".state\told\n.state1\told\n");
                put(root, &wrote.replace("{}", &new), ".state1\tsync\n.state2\tsync\n");
                if launch { resolve(root, "mGBA", "GBA", "a", "Game"); }
                else { assert_eq!(rekey(root, &[lib("mGBA", "GBA", "a", "Game")]).unwrap(), 1, "{wrote}"); }
                assert_eq!(get(root, &state(&new)).as_deref(), Some("resume"), "{wrote}");
                assert!(get(root, &format!("Saves/{new}.mgba.state-stale.once")).is_some(), "the guard comes along");
                assert_eq!(get(root, &format!("States/GBA/mgba/{new}/2026-12-01_10-00-00.state")).as_deref(), Some("polaroid"));
                assert_eq!(get(root, &format!("Saves/ManualLinks/{new}.mgba.links")).unwrap(), if wrote.contains("links") {
                    ".state\told\n.state1\tsync\n.state2\tsync\n" } else { ".state\told\n.state1\told\n" });
                assert!(get(root, &wrote.replace("{}", &new)).is_some());
                assert!(Index::settled(root, &new));
            }
        }
    }

    #[test]
    fn a_game_that_cannot_be_renamed_does_not_stop_the_others() {
        let dir = dir();
        let root = dir.path();
        let library = [lib("mGBA", "GBA", "a", "One"), lib("mGBA", "GBA", "b", "Two"), lib("mGBA", "GBA", "c", "Three")];
        for uri in ["a", "b", "c"] { put(root, &state(&rom_id(uri)), uri); }
        // The note of this one's rename has no place to go.
        let bad = ["One", "Two", "Three"].map(|n| private_id("mGBA", n)).into_iter().min().unwrap();
        put(root, &format!("Saves/{bad}.moved-from/x"), "in the way");
        assert_eq!(rekey(root, &library).unwrap(), 2);
        std::fs::remove_dir_all(root.join(format!("Saves/{bad}.moved-from"))).unwrap();
        assert_eq!(rekey(root, &library).unwrap(), 1);
        for (uri, name) in [("a", "One"), ("b", "Two"), ("c", "Three")] {
            assert_eq!(get(root, &state(&private_id("mGBA", name))).as_deref(), Some(uri));
        }
    }

    #[test]
    fn both_neo_geo_pocket_cores_keep_their_state_and_polaroids() {
        for (core, launch) in [("Beetle NeoPop", false), ("RACE", false), ("Beetle NeoPop", true), ("RACE", true)] {
            let dir = dir();
            let root = dir.path();
            let old = rom_id("a.ngc");
            for key in ["mednafen_ngp", "race"] {
                put(root, &format!("Saves/{old}.{key}.state"), key);
                put(root, &format!("Saves/ManualLinks/{old}.{key}.links"), key);
                put(root, &format!("States/NGP/{key}/{old}/2026-12-01_10-00-00.state"), key);
            }
            if launch { resolve(root, core, "NGP", "a.ngc", "Game"); }
            else { assert_eq!(rekey(root, &[lib(core, "NGP", "a.ngc", "Game")]).unwrap(), 1); }
            for key in ["mednafen_ngp", "race"] {
                let id = private_id(key, "Game");
                for file in [format!("Saves/{id}.{key}.state"), format!("Saves/ManualLinks/{id}.{key}.links"),
                    format!("States/NGP/{key}/{id}/2026-12-01_10-00-00.state")] {
                    assert_eq!(get(root, &file).as_deref(), Some(key), "{core} launch={launch} {file}");
                }
            }
        }
    }

    #[test]
    fn a_neo_geo_pocket_game_of_two_folders_goes_on_with_either_core() {
        let dir = dir();
        let root = dir.path();
        put(root, FILE, "mednafen_ngp\ta/Game.ngc\tGame (SD)\tGame (SD)\nrace\ta/Game.ngc\tGame (SD)\tGame (SD)\n");
        put(root, "Saves/Beetle NeoPop/Game (SD).flash", "neopop");
        put(root, "Saves/RACE/Game (SD).ngf", "race");
        for key in ["mednafen_ngp", "race"] { put(root, &format!("Saves/{}.{key}.state", rom_id("a/Game.ngc")), key); }
        assert_eq!(rekey(root, &[lib("Beetle NeoPop", "NGP", "a/Game.ngc", "Game")]).unwrap(), 1);
        assert_eq!(resolve(root, "RACE", "NGP", "a/Game.ngc", "Game"), "Game");
        for (key, save) in [("mednafen_ngp", "Saves/Beetle NeoPop/Game.flash"), ("race", "Saves/RACE/Game.ngf")] {
            assert_eq!(get(root, &format!("Saves/{}.{key}.state", private_id(key, "Game"))).as_deref(), Some(key));
            assert!(get(root, save).is_some(), "{save}");
        }
    }

    #[test]
    fn two_systems_with_one_name_wait_for_their_launches() {
        let dir = dir();
        let root = dir.path();
        put(root, &state(&rom_id("Game.gb")), "gb");
        put(root, &state(&rom_id("Game.gba")), "gba");
        let library = [lib("mGBA", "GB", "Game.gb", "Game"), lib("mGBA", "GBA", "Game.gba", "Game")];
        assert_eq!(rekey(root, &library).unwrap(), 0);
        assert_eq!(resolve(root, "mGBA", "GBA", "Game.gba", "Game"), "Game");
        assert_eq!(resolve(root, "mGBA", "GB", "Game.gb", "Game"), "Game [GB]");
        assert_eq!(get(root, &state(&private_id("mGBA", "Game"))).unwrap(), "gba");
        assert_eq!(get(root, &state(&private_id("mGBA", "Game [GB]"))).unwrap(), "gb");
    }

    #[test]
    fn a_rekey_that_was_cut_off_is_ended_by_the_next_or_by_a_launch() {
        for launch in [false, true] {
            let dir = dir();
            let root = dir.path();
            let (old, new) = (rom_id("a"), private_id("mGBA", "Game"));
            put(root, &format!("Saves/{new}.moved-from"), &old);
            put(root, &format!("Saves/{new}.mgba.state-stale.once"), "1");
            put(root, &state(&old), "state");
            if launch { resolve(root, "mGBA", "GBA", "a", "Game"); }
            else { rekey(root, &[lib("mGBA", "GBA", "a", "Game")]).unwrap(); }
            assert_eq!(get(root, &state(&new)).unwrap(), "state");
            assert!(get(root, &format!("Saves/{new}.mgba.state-stale.once")).is_some());
            assert!(get(root, &format!("Saves/{new}.moved-from")).is_none());
        }
    }

    #[test]
    fn a_launch_brings_its_own_older_files_before_the_first_scan() {
        let dir = dir();
        put(dir.path(), &state(&rom_id("a")), "state");
        resolve(dir.path(), "geolith", "NEOGEO", "a", "Game");
        assert_eq!(get(dir.path(), &state(&private_id("geolith", "Game"))).unwrap(), "state");
    }

    fn planned(root: &Path, library: &[LibEntry]) -> Vec<(String, String, String)> {
        plan(root, library).unwrap().into_iter().map(|f| (f.row_uri, f.hashed, f.plain)).collect()
    }

    #[test]
    fn a_coded_game_is_offered_the_plain_name_also_beside_a_living_copy() {
        let dir = dir();
        let root = dir.path();
        put(root, FILE, &format!("handheld\ta/Game.gba\tGame\tGame\nhandheld\tb/Game.gba\tGame\t{CODED}\nhandheld\tc/Game.gba\tGame\tGame [55667788]\n"));
        let library = [lib("mGBA", "GBA", "a/Game.gba", "Game"), lib("mGBA", "GBA", "b/Game.gba", "Game"), lib("mGBA", "GBA", "c/Game.gba", "Game")];
        // One for each target; the other one is offered next time.
        assert_eq!(planned(root, &library), [("b/Game.gba".into(), CODED.into(), "Game".into())]);
        let fix = plan(root, &library).unwrap().remove(0);
        assert!(!fix.taken);
        assert_eq!(apply(root, &[fix.clone()]).unwrap(), ["b/Game.gba"]);
        assert_eq!(planned(root, &library), [("c/Game.gba".into(), "Game [55667788]".into(), "Game".into())]);
        assert!(apply(root, &[fix]).unwrap().is_empty(), "a changed row is skipped");
        assert!(get(root, FILE).unwrap().lines().all(|l| l.split('\t').count() == 4));
    }

    #[test]
    fn the_target_is_the_tag_when_another_system_has_the_plain_name() {
        let dir = dir();
        put(dir.path(), FILE, &format!("handheld\ta/Game.gb\tGame\tGame\nhandheld\ta/Game.gba\tGame\t{CODED}\n"));
        let library = [lib("mGBA", "GB", "a/Game.gb", "Game"), lib("mGBA", "GBA", "a/Game.gba", "Game")];
        assert_eq!(planned(dir.path(), &library), [("a/Game.gba".into(), CODED.into(), "Game [GBA]".into())]);
        let fix = plan(dir.path(), &library).unwrap();
        apply(dir.path(), &fix).unwrap();
        assert!(planned(dir.path(), &library).is_empty(), "a tag is not a code");
        assert_eq!(resolve(dir.path(), "mGBA", "GBA", "a/Game.gba", "Game"), "Game [GBA]");
    }

    #[test]
    fn a_coded_save_of_a_rom_that_is_gone_belongs_to_the_game_of_that_name_and_system() {
        let dir = dir();
        let root = dir.path();
        put(root, FILE, &format!("handheld\told/Game.gba\tGame\t{CODED}\nhandheld\told/None.gba\tNone\tNone [11223344]\n"));
        put(root, "Saves/mGBA/Game [11223344].srm", "x");
        let gba = [lib("mGBA", "GBA", "new/Game.gba", "Game"), lib("mGBA", "GBA", "new/None.gba", "None")];
        let fix = plan(root, &gba).unwrap();
        assert_eq!(fix.len(), 1, "nothing was saved as None [...]");
        assert_eq!((fix[0].uri.as_str(), fix[0].row_uri.as_str()), ("new/Game.gba", "old/Game.gba"));
        assert!(plan(root, &[lib("mGBA", "GB", "new/Game.gb", "Game")]).unwrap().is_empty());
        assert!(plan(root, &[lib("FCEUmm", "NES", "new/Game.nes", "Game")]).unwrap().is_empty());
        assert_eq!(apply(root, &fix).unwrap(), ["new/Game.gba"]);
        assert!(plan(root, &gba).unwrap().is_empty());
    }

    /// What 3.2.0 left for `a/Game.gba` while its shelf title was "Game (SD)".
    fn two_folders(root: &Path) -> [LibEntry; 1] {
        put(root, FILE, "handheld\ta/Game.gba\tGame\tGame\nhandheld\ta/Game.gba\tGame (SD)\tGame (SD)\n");
        put(root, "Saves/mGBA/Game (SD).srm", "latest");
        put(root, "Saves/mGBA/Game (SD).rtc", "clock");
        put(root, &state(&rom_id("a/Game.gba")), "resume");
        put(root, &format!("States/GBA/mgba/{}/2026-12-01_10-00-00.state", rom_id("a/Game.gba")), "polaroid");
        [lib("mGBA", "GBA", "a/Game.gba", "Game")]
    }

    #[test]
    fn after_the_update_a_game_of_two_folders_goes_on_where_it_was() {
        for scanned in [true, false] {
            let dir = dir();
            let root = dir.path();
            let library = two_folders(root);
            if scanned { rekey(root, &library).unwrap(); }
            assert_eq!(resolve(root, "mGBA", "GBA", "a/Game.gba", "Game"), "Game");
            let id = private_id("mGBA", "Game");
            assert_eq!(get(root, "Saves/mGBA/Game.srm").as_deref(), Some("latest"), "scanned={scanned}");
            assert_eq!(get(root, "Saves/mGBA/Game.rtc").as_deref(), Some("clock"));
            assert_eq!(get(root, &state(&id)).as_deref(), Some("resume"));
            assert_eq!(get(root, &format!("States/GBA/mgba/{id}/2026-12-01_10-00-00.state")).as_deref(), Some("polaroid"));
            assert_eq!(get(root, "Saves/mGBA/Game (SD).srm").as_deref(), Some("latest"), "the old file stays");
            assert!(plan(root, &library).unwrap().is_empty(), "nothing left for Clean Up");
        }
    }

    #[test]
    fn a_name_with_the_folder_in_it_is_offered_once_the_plain_one_was_launched() {
        let dir = dir();
        let root = dir.path();
        let library = two_folders(root);
        put(root, &format!("Saves/{}.moved", private_id("mGBA", "Game")), "");
        put(root, "Saves/mGBA/Game.srm", "new line");
        rekey(root, &library).unwrap();
        assert_eq!(resolve(root, "mGBA", "GBA", "a/Game.gba", "Game"), "Game");
        assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), "new line");
        assert_eq!(planned(root, &library), [("a/Game.gba".into(), "Game (SD)".into(), "Game".into())]);
        let mut fix = plan(root, &library).unwrap();
        fix[0].coded_wins = true;
        apply(root, &fix).unwrap();
        assert_eq!(get(root, &state(&private_id("mGBA", "Game"))).unwrap(), "resume");
        assert!(planned(root, &library).is_empty());
    }

    /// Everything kept anywhere under Saves/ of a file with this content.
    fn kept(root: &Path, text: &str) -> usize {
        fn walk(dir: &Path, text: &str) -> usize {
            std::fs::read_dir(dir).unwrap().flatten().map(|e| if e.path().is_dir() { walk(&e.path(), text) }
                else { usize::from(std::fs::read(e.path()).unwrap() == text.as_bytes()) }).sum()
        }
        walk(&root.join("Saves"), text)
    }
    fn age(root: &Path, name: &str, secs: u64) {
        std::fs::File::options().write(true).open(root.join(name)).unwrap()
            .set_modified(std::time::SystemTime::now() - std::time::Duration::from_secs(secs)).unwrap();
    }
    fn notes(root: &Path) -> String {
        std::fs::read_dir(root.join("Saves/TakenOver")).into_iter().flatten().flatten()
            .map(|e| std::fs::read_to_string(e.path()).unwrap()).collect()
    }
    fn note(root: &Path) -> Option<String> { get(root, "FolderSync/mGBA/Game.taken-over") }

    #[test]
    fn an_older_plain_save_is_kept_and_told_about() {
        let dir = dir();
        let root = dir.path();
        let library = two_folders(root);
        put(root, "Saves/mGBA/Game.srm", "from before the second folder");
        put(root, "Saves/Shared/GBA/Game.srm", "agreed");
        put(root, "Cheats/GBA/Game (SD).cht", "cheats");
        age(root, "Saves/mGBA/Game.srm", 90);
        age(root, "Saves/mGBA/Game (SD).srm", 50);
        rekey(root, &library).unwrap();
        assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), "latest");
        let at = |n: &str| root.join(n).metadata().unwrap().modified().unwrap();
        assert_eq!(at("Saves/mGBA/Game.srm"), at("Saves/mGBA/Game (SD).srm"));
        assert_eq!(kept(root, "from before the second folder"), 1);
        assert_eq!((kept(root, "agreed"), get(root, "Saves/Shared/GBA/Game.srm")), (1, None));
        assert_eq!(get(root, "Cheats/GBA/Game.cht").unwrap(), "cheats");
        assert_eq!(note(root).unwrap(), "newer");
        let notes = notes(root);
        let line = notes.lines().find(|l| l.starts_with("save\t")).unwrap().split('\t').collect::<Vec<_>>();
        assert_eq!(line[..5], ["save", "mGBA", "Game", "Game", "srm"]);
        assert_eq!(get(root, line[5]).unwrap(), "from before the second folder");
    }

    #[test]
    fn the_same_content_is_not_told_about() {
        let dir = dir();
        let library = two_folders(dir.path());
        put(dir.path(), "Saves/mGBA/Game.srm", "latest");
        put(dir.path(), "Saves/mGBA/Game.rtc", "clock");
        rekey(dir.path(), &library).unwrap();
        assert!(!notes(dir.path()).contains("save\t"));
        assert!(!dir.path().join("Saves/FolderBackups").exists());
    }

    #[test]
    fn a_newer_plain_save_goes_on_unless_the_game_was_last_called_by_its_folder() {
        for (title, wins) in [("Game", "plain"), ("Game (SD)", "latest")] {
            let dir = dir();
            let root = dir.path();
            let library = two_folders(root);
            put(root, "Saves/mGBA/Game.srm", "plain");
            age(root, "Saves/mGBA/Game (SD).srm", 50);
            put(root, "rom-library-cache-v1.json", &format!(r#"{{"schema":1,"games":[{{"uri":"a/Game.gba","title":"{title}"}}]}}"#));
            rekey(root, &library).unwrap();
            assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), wins);
            assert_eq!(notes(root).contains("name\tmGBA\tGame\tsave\n"), wins == "latest");
            assert_eq!(note(root).as_deref(), (wins == "latest").then_some("ask"));
            assert!(kept(root, "plain") > 0 && kept(root, "latest") > 0);
            assert_eq!(notes(root).lines().filter(|l| l.starts_with("save\t")).count(), if wins == "plain" { 2 } else { 1 });
            assert_eq!(get(root, &state(&private_id("mGBA", "Game"))).unwrap(), "resume");
        }
    }

    #[test]
    fn a_blank_save_is_none_and_its_resume_state_does_not_go_over_the_real_one() {
        let dir = dir();
        let root = dir.path();
        let library = two_folders(root);
        std::fs::write(root.join("Saves/mGBA/Game (SD).srm"), [0xFF; 64]).unwrap();
        put(root, "Saves/mGBA/Game.srm", "real");
        put(root, "rom-library-cache-v1.json", r#"{"games":[{"uri":"a/Game.gba","title":"Game (SD)"}]}"#);
        rekey(root, &library).unwrap();
        assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), "real");
        assert!(get(root, &format!("Saves/{}.mgba.state-stale.once", private_id("mGBA", "Game"))).is_some());
    }

    #[test]
    fn with_only_a_resume_state_the_plain_save_stays_and_is_kept() {
        let dir = dir();
        let root = dir.path();
        let library = two_folders(root);
        for ext in ["srm", "rtc"] { std::fs::remove_file(root.join(format!("Saves/mGBA/Game (SD).{ext}"))).unwrap(); }
        put(root, "Saves/mGBA/Game.srm", "plain");
        put(root, "rom-library-cache-v1.json", r#"{"games":[{"uri":"a/Game.gba","title":"Game (SD)"}]}"#);
        rekey(root, &library).unwrap();
        assert_eq!((get(root, "Saves/mGBA/Game.srm").as_deref(), kept(root, "plain")), (Some("plain"), 2));
        let id = private_id("mGBA", "Game");
        assert_eq!(get(root, &state(&id)).unwrap(), "resume");
        assert!(get(root, &format!("Saves/{id}.mgba.state-stale.once")).is_none());
    }

    #[test]
    fn the_extra_save_files_of_every_core_come_along() {
        for (core, exts) in [("Geolith", vec!["nv", "mcr"]), ("Beetle NeoPop", vec!["flash"]), ("RACE", vec!["ngf"]), ("Nestopia", vec!["sav"])] {
            let dir = dir();
            let root = dir.path();
            let family = family(core);
            put(root, FILE, &format!("{family}\ta/G.x\tG\tG\n{family}\ta/G.x\tG (SD)\tG (SD)\n"));
            for ext in &exts { put(root, &format!("Saves/{core}/G (SD).{ext}"), ext); }
            put(root, &format!("Saves/{core}/G.srm"), "no part of it");
            age(root, &format!("Saves/{core}/G.srm"), 90);
            resolve(root, core, "NEOGEO", "a/G.x", "G");
            for ext in &exts { assert_eq!(get(root, &format!("Saves/{core}/G.{ext}")).unwrap(), *ext); }
            assert_eq!((get(root, &format!("Saves/{core}/G.srm")), kept(root, "no part of it")), (None, 1));
        }
    }

    /// 3.2.0 with the same ROM in two folders, both played: the app's side gave the second one a code.
    fn two_copies(root: &Path) -> [LibEntry; 2] {
        let [a] = two_folders(root);
        let rows = get(root, FILE).unwrap();
        put(root, FILE, &format!("{rows}handheld\tb/Game.gba\tGame\t{CODED}\nhandheld\tb/Game.gba\tGame (ROMs)\tGame (ROMs)\n"));
        put(root, "Saves/mGBA/Game (ROMs).srm", "b's");
        put(root, &state(&rom_id("b/Game.gba")), "b resume");
        put(root, &format!("States/GBA/mgba/{}/2026-12-02_10-00-00.state", rom_id("b/Game.gba")), "b polaroid");
        put(root, &format!("Saves/ManualLinks/{}.mgba.links", rom_id("a/Game.gba")), ".state\ta-link\n");
        put(root, &format!("Saves/ManualLinks/{}.mgba.links", rom_id("b/Game.gba")), ".state\tb-link\n.state1\tb-link\n");
        [a, lib("mGBA", "GBA", "b/Game.gba", "Game")]
    }

    #[test]
    fn of_two_identical_copies_the_one_played_last_goes_on_and_the_other_is_kept() {
        for (old, wins) in [("a", "b's"), ("b", "latest")] {
            let dir = dir();
            let root = dir.path();
            let mut library = two_copies(root);
            library[1].copy_of = "a/Game.gba".into();
            for name in [format!("Saves/mGBA/Game ({}).srm", if old == "a" { "SD" } else { "ROMs" }), state(&rom_id(&format!("{old}/Game.gba"))),
                format!("States/GBA/mgba/{}/{}", rom_id(&format!("{old}/Game.gba")), if old == "a" { "2026-12-01_10-00-00.state" } else { "2026-12-02_10-00-00.state" }),
                format!("Saves/ManualLinks/{}.mgba.links", rom_id(&format!("{old}/Game.gba")))] { age(root, &name, 500); }
            assert_eq!(rekey(root, &library).unwrap(), 1);
            for uri in ["a/Game.gba", "b/Game.gba"] { assert_eq!(peek(root, "mGBA", "GBA", uri, "Game"), "Game"); }
            assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), wins);
            assert!(kept(root, "latest") > 0 && kept(root, "b's") > 0);
            assert_eq!(notes(root).lines().filter(|l| l.starts_with("save\t") && l.contains(".srm")).count(), 1);
            let id = private_id("mGBA", "Game");
            assert_eq!(get(root, &state(&id)).unwrap(), if old == "a" { "b resume" } else { "resume" });
            // Both games' Polaroids, and the place the other one was left at.
            let ring: Vec<String> = std::fs::read_dir(root.join(format!("States/GBA/mgba/{id}"))).unwrap().flatten()
                .map(|e| std::fs::read_to_string(e.path()).unwrap()).collect();
            for text in ["polaroid", "b polaroid", if old == "a" { "resume" } else { "b resume" }] { assert!(ring.iter().any(|s| s == text), "{text}"); }
            assert_eq!(get(root, &format!("Saves/ManualLinks/{id}.mgba.links")).unwrap(),
                if old == "a" { ".state\ta-link\n.state1\tb-link\n" } else { ".state\ta-link\n" });
            assert!(plan(root, &library).unwrap().is_empty());
            assert!(notes(root).contains(if old == "a" { "name\tmGBA\tGame\tall\n" } else { "name\tmGBA\tGame\tsave\n" }));
            let before = (get(root, FILE), kept(root, "latest"));
            assert_eq!(rekey(root, &library).unwrap(), 0);
            assert_eq!((get(root, FILE), kept(root, "latest")), before);
        }
    }

    #[test]
    fn two_versions_with_one_name_each_go_on_with_their_own() {
        let dir = dir();
        let root = dir.path();
        let library = two_copies(root);
        assert_eq!(rekey(root, &library).unwrap(), 2);
        for (uri, name, save, resume) in [("a/Game.gba", "Game", "latest", "resume"), ("b/Game.gba", CODED, "b's", "b resume")] {
            assert_eq!(resolve(root, "mGBA", "GBA", uri, "Game"), name);
            assert_eq!(get(root, &format!("Saves/mGBA/{name}.srm")).unwrap(), save);
            assert_eq!(get(root, &state(&private_id("mGBA", name))).unwrap(), resume);
        }
        assert_eq!(planned(root, &library).len(), 1, "the code is for Clean Up, as before");
    }

    #[test]
    fn copies_that_were_not_compared_yet_wait_for_the_next_scan_or_a_launch() {
        let dir = dir();
        let root = dir.path();
        let mut library = two_copies(root).to_vec();
        for e in &mut library { e.uncompared = true; }
        library.push(lib("mGBA", "GBA", "c/Other.gba", "Other"));
        put(root, &state(&rom_id("c/Other.gba")), "other");
        let before = get(root, FILE);
        age(root, "Saves/mGBA/Game (SD).srm", 500);
        assert_eq!(rekey(root, &library).unwrap(), 1, "only the other game");
        assert_eq!((get(root, FILE), get(root, "Saves/mGBA/Game.srm")), (before, None));
        for uri in ["a/Game.gba", "b/Game.gba"] { assert!(get(root, &state(&rom_id(uri))).is_some(), "{uri} is where it was"); }
        // Compared: they are the same game, and the one played last goes on.
        for e in &mut library { e.uncompared = false; }
        library[1].copy_of = "a/Game.gba".into();
        for uri in ["a/Game.gba"] {
            for f in [state(&rom_id(uri)), format!("States/GBA/mgba/{}/2026-12-01_10-00-00.state", rom_id(uri)),
                format!("Saves/ManualLinks/{}.mgba.links", rom_id(uri))] { age(root, &f, 500); }
        }
        assert_eq!(rekey(root, &library).unwrap(), 1);
        assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), "b's");
    }

    #[test]
    fn a_copy_without_a_name_of_its_own_waits_with_the_other_one() {
        let dir = dir();
        let root = dir.path();
        let mut library = vec![two_folders(root)[0].clone(), lib("mGBA", "GBA", "b/Game.gba", "Game")];
        put(root, &state(&rom_id("b/Game.gba")), "b resume");
        for e in &mut library { e.uncompared = true; }
        assert_eq!(rekey(root, &library).unwrap(), 0);
        assert!(!Index::settled(root, &private_id("mGBA", "Game")));
        assert_eq!(resolve(root, "mGBA", "GBA", "a/Game.gba", "Game"), "Game", "a launch takes the started one alone");
        assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), "latest");
    }

    #[test]
    fn a_takeover_after_a_sync_forgets_the_state_that_was_synced_and_keeps_the_slots() {
        let dir = dir();
        let root = dir.path();
        let library = two_folders(root);
        let new = private_id("mGBA", "Game");
        put(root, &format!("Saves/ManualLinks/{new}.mgba.links"), ".state3\tsync\n");
        put(root, &format!("Saves/{new}.mgba.cloud-state.once"), "of another save");
        assert_eq!(rekey(root, &library).unwrap(), 1);
        assert_eq!(get(root, &state(&new)).unwrap(), "resume");
        assert!(get(root, &format!("Saves/{new}.mgba.cloud-state.once")).is_none(), "it came with another save");
        assert_eq!(get(root, &format!("Saves/ManualLinks/{new}.mgba.links")).as_deref(), Some(".state3\tsync\n"));
        assert!(notes(root).contains("name\tmGBA\tGame\tall\n"));
    }

    #[test]
    fn no_more_polaroids_than_there_is_room_for() {
        let dir = dir();
        let root = dir.path();
        let mut library = two_copies(root);
        library[1].copy_of = "a/Game.gba".into();
        age(root, "Saves/mGBA/Game (ROMs).srm", 500);
        age(root, &state(&rom_id("b/Game.gba")), 500);
        age(root, &format!("States/GBA/mgba/{}/2026-12-02_10-00-00.state", rom_id("b/Game.gba")), 500);
        age(root, &format!("Saves/ManualLinks/{}.mgba.links", rom_id("b/Game.gba")), 500);
        for n in 1..10 { put(root, &format!("States/GBA/mgba/{}/2026-11-0{n}_10-00-00.state", rom_id("a/Game.gba")), "own"); }
        rekey(root, &library).unwrap();
        let count = |id: String| std::fs::read_dir(root.join(format!("States/GBA/mgba/{id}"))).unwrap().count();
        assert_eq!((count(private_id("mGBA", "Game")), count(rom_id("b/Game.gba"))), (10, 1));
    }

    #[test]
    fn a_launch_before_the_first_scan_gives_both_sides_one_name() {
        let dir = dir();
        let root = dir.path();
        // Never launched: the shelf still says "New (SD)", and there is no row.
        assert_eq!(resolve(root, "mGBA", "GBA", "a/New.gba", "New"), "New");
        assert_eq!(launched(root, "mgba", "GBA", "a/New.gba", "New (SD)"), "New");
        two_folders(root);
        assert_eq!(resolve(root, "mGBA", "GBA", "a/Game.gba", "Game"), "Game");
        assert_eq!(launched(root, "gpsp", "GBA", "a/Game.gba", "Game (SD)"), "Game");
        assert_eq!(launched(root, "mgba", "GBA", "a/Game.gba", "Game (SD)"), "Game", "the row says so as well");
    }

    #[test]
    fn a_scan_leaves_the_game_that_was_launched_last_alone() {
        let dir = dir();
        let root = dir.path();
        let library = two_folders(root);
        // A disc set: both sides knew it by its title until the scan.
        assert_eq!(resolve(root, "mGBA", "GBA", "a/Game.gba", "Game (SD)"), "Game (SD)");
        assert_eq!(rekey(root, &library).unwrap(), 0);
        assert_eq!(get(root, &state(&private_id("mGBA", "Game (SD)"))).unwrap(), "resume");
        assert_eq!(resolve(root, "mGBA", "GBA", "a/Game.gba", "Game"), "Game");
        assert_eq!(get(root, &state(&private_id("mGBA", "Game"))).unwrap(), "resume");
        assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), "latest");
    }

    #[test]
    fn a_takeover_that_fails_is_an_error_loses_nothing_and_is_done_later() {
        let dir = dir();
        let root = dir.path();
        let library = two_folders(root);
        put(root, "Saves/mGBA/Game.srm", "plain");
        age(root, "Saves/mGBA/Game.srm", 90);
        put(root, "Saves/FolderBackups", "in the way");
        assert_eq!(rekey(root, &library).unwrap(), 0);
        assert!(launch(root, "mGBA", "GBA", "a/Game.gba", "Game").is_err());
        assert_eq!(get(root, "Saves/mGBA/Game.srm").unwrap(), "plain");
        assert_eq!(get(root, &state(&rom_id("a/Game.gba"))).unwrap(), "resume");
        std::fs::remove_file(root.join("Saves/FolderBackups")).unwrap();
        assert_eq!(resolve(root, "mGBA", "GBA", "a/Game.gba", "Game"), "Game");
        assert_eq!((get(root, "Saves/mGBA/Game.srm").as_deref(), kept(root, "plain")), (Some("latest"), 1));
    }

    #[test]
    fn private_files_go_along_only_when_the_coded_save_won() {
        for coded_wins in [false, true] {
            let dir = dir();
            let root = dir.path();
            let (old, new) = (private_id("mGBA", CODED), private_id("mGBA", "Game"));
            // The coded row is a three-column one, and the plain game has files too.
            put(root, FILE, &format!("b\tGame\t{CODED}\nkeep\tK\tK\n"));
            put(root, &state(&old), "coded");
            put(root, &state(&new), "plain");
            put(root, &format!("Saves/{new}.mgba.state-stale.once"), "1");
            let mut fix = plan(root, &[lib("mGBA", "GBA", "b", "Game")]).unwrap();
            assert!(fix[0].taken);
            fix[0].coded_wins = coded_wins;
            assert_eq!(apply(root, &fix).unwrap(), ["b"]);
            assert_eq!(get(root, FILE).unwrap(), "\tb\tGame\tGame\n\tkeep\tK\tK\n");
            assert_eq!(get(root, &state(&new)).unwrap(), if coded_wins { "coded" } else { "plain" });
            assert_eq!(get(root, &state(&old)).is_none(), coded_wins);
            assert_eq!(get(root, &format!("Saves/{new}.mgba.state-stale.once")).is_none(), coded_wins);
            assert_eq!(root.join("Saves/RetroArchBackups").exists(), coded_wins, "set aside, not deleted");
        }
    }

    #[test]
    fn a_coded_row_that_was_never_rekeyed_brings_the_files_of_its_address() {
        let dir = dir();
        let root = dir.path();
        put(root, FILE, &format!("handheld\tb\tGame\t{CODED}\n"));
        put(root, &state(&rom_id("b")), "coded");
        let mut fix = plan(root, &[lib("mGBA", "GBA", "b", "Game")]).unwrap();
        fix[0].coded_wins = true;
        apply(root, &fix).unwrap();
        assert_eq!(get(root, &state(&private_id("mGBA", "Game"))).unwrap(), "coded");
    }

    #[test]
    fn a_clean_up_stopped_before_the_name_was_switched_moves_nothing() {
        let dir = dir();
        let root = dir.path();
        let (old, new) = (private_id("mGBA", CODED), private_id("mGBA", "Game"));
        put(root, FILE, &format!("handheld\tb\tGame\t{CODED}\n"));
        put(root, &state(&old), "coded");
        put(root, &format!("Saves/{new}.moved-from"), &old);
        rekey(root, &[lib("mGBA", "GBA", "b", "Game")]).unwrap();
        assert_eq!(get(root, &state(&old)).unwrap(), "coded");
        assert!(get(root, &format!("Saves/{new}.moved-from")).is_none());
        // Stopped after it: ended.
        put(root, FILE, "handheld\tb\tGame\tGame\n");
        put(root, &format!("Saves/{new}.moved-from"), &old);
        rekey(root, &[lib("mGBA", "GBA", "b", "Game")]).unwrap();
        assert_eq!(get(root, &state(&new)).unwrap(), "coded");
    }
}
