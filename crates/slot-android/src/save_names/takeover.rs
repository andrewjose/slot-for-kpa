//! Up to 3.2.0 a game that was in two All Systems folders was called "Game (folder)" on the shelf, and
//! the engine named its save by that; the app's side, and so the save folder and the cloud, knew it as
//! "Game". The save name is "Game" now. This brings such a game along, once, before its name is used:
//! its battery save and the core's extra save files, slot.'s own files ([`Index`]) and its cheats.
//!
//! What was played last goes on. Another save of the game with other content (a "Game" from before the
//! second folder, or the one of an identical copy) is never lost: a file that is replaced is first
//! copied to `Saves/FolderBackups`, the "Game (folder)" files stay where they are, and
//! `Saves/TakenOver/*.tsv` tells the app's side what to put in Save Backups and to say so
//! (`AndroidSaves.settleTakenOver`). A save in the save folder is not touched here: the note
//! `FolderSync/<core>/<name>.taken-over` makes the launch ask when it is another one
//! (`RetroArchStorage.importBeforeLaunch`).
//!
//! Every step can be done again: a takeover that was cut off starts over.
use std::collections::{BTreeMap, HashMap};
use std::io;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use slot_store::{atomic_write, format_stamp, Core, Platform, RING_MAX};

use super::{by_rule, coded, decide, old_answer, private_id, same_family, with_folder, write, render, Tables, FILE};
use crate::moved_files::{join_links, rom_id, Index};

const EXTS: [&str; 7] = ["srm", "rtc", "nv", "mcr", "flash", "ngf", "sav"];
/// The library as 3.2.0 left it; the first scan replaces it. A title in it says what the game was last called.
const LIBRARY: &str = "rom-library-cache-v1.json";

/// A ROM and its plain file stem.
#[derive(Clone, Copy)]
pub(super) struct Rom<'a> { pub uri: &'a str, pub stem: &'a str }

/// The battery files under one save name, by core and extension.
#[derive(Default)]
struct Save {
    files: BTreeMap<(Core2, &'static str), PathBuf>,
    /// When the newest one was written, clocks aside.
    time: Option<SystemTime>,
    /// There is something in it: not only a clock or a blank chip.
    real: bool,
}

/// A core by its place in [`Core::ALL`]: ordered.
type Core2 = usize;

struct Line { rom: usize, stem: String, save: Save }

pub(super) fn has_rows(tables: &Tables, family: &str, rom: Rom) -> bool {
    tables.rows.iter().any(|r| same_family(&r.family, family) && with_folder(r, rom.uri, rom.stem))
}

/// The titles of the last library, by address.
pub(super) fn titles(storage: &Path) -> HashMap<String, String> {
    #[derive(serde::Deserialize)]
    struct Game { #[serde(default)] uri: String, #[serde(default)] title: String }
    #[derive(serde::Deserialize)]
    struct Library { #[serde(default)] games: Vec<Game> }
    std::fs::read(storage.join(LIBRARY)).ok()
        .and_then(|text| serde_json::from_slice::<Library>(&text).ok())
        .map_or_else(HashMap::new, |l| l.games.into_iter().map(|g| (g.uri, g.title.trim().to_owned())).collect())
}

/// A coded name that only the app's side gave: the engine saved this ROM as "Game (folder)".
fn unused_code(storage: &Path, tables: &Tables, family: &str, rom: Rom) -> bool {
    old_answer(&tables.rows, family, rom.uri, rom.stem).is_some_and(|row| coded(row)
        && has_rows(tables, family, rom) && save(storage, family, &row.assigned).is_ok_and(|s| s.files.is_empty()))
}

/// The save name of a game whose copies are `roms`, the shown one first. `elsewhere`: a game that is not one
/// of them has the plain name, or that is not known.
pub(super) fn target(storage: &Path, tables: &Tables, family: &str, platform: &str, roms: &[Rom], elsewhere: bool) -> String {
    let own = decide(tables, family, platform, roms[0].uri, roms[0].stem);
    let plain = by_rule(tables, family, platform, roms[0].stem);
    if own != plain && unused_code(storage, tables, family, roms[0])
        && (!elsewhere || roms[1..].iter().any(|r| decide(tables, family, platform, r.uri, r.stem) == plain)) { plain } else { own }
}

fn cores(family: &str) -> impl Iterator<Item = (Core2, Core)> + '_ {
    Core::ALL.into_iter().enumerate().filter(move |(_, core)| super::family(core.as_str()) == family)
}

fn save(storage: &Path, family: &str, stem: &str) -> io::Result<Save> {
    let mut out = Save::default();
    for (n, core) in cores(family) {
        for ext in EXTS {
            let path = storage.join("Saves").join(core.text()).join(format!("{stem}.{ext}"));
            let Some(bytes) = read(&path)?.filter(|b| !b.is_empty()) else { continue };
            if ext != "rtc" {
                out.time = out.time.max(path.metadata()?.modified().ok());
                out.real |= !blank(&bytes);
            }
            out.files.insert((n, ext), path);
        }
    }
    Ok(out)
}

/// A save chip nothing was written to.
fn blank(bytes: &[u8]) -> bool {
    matches!(bytes[0], 0 | 0xFF) && bytes.iter().all(|b| *b == bytes[0])
}

fn read(path: &Path) -> io::Result<Option<Vec<u8>>> {
    match std::fs::read(path) {
        Err(e) if matches!(e.kind(), io::ErrorKind::NotFound | io::ErrorKind::NotADirectory) => Ok(None),
        other => other.map(Some),
    }
}

/// Whether `a` has a file that `b` has not, or has with other content.
fn differs(a: &Save, b: &Save) -> io::Result<bool> {
    for (key, path) in &a.files {
        let there = match b.files.get(key) { Some(path) => read(path)?, None => None };
        if there != read(path)? { return Ok(true); }
    }
    Ok(false)
}

fn millis(at: SystemTime) -> u128 { at.duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis()) }

/// `bytes` of `from` at `to`, with its date: two cores' saves of a game are compared by date.
fn put(from: &Path, to: &Path) -> io::Result<()> {
    let bytes = std::fs::read(from)?;
    if let Some(folder) = to.parent() { std::fs::create_dir_all(folder)?; }
    atomic_write(to, &bytes)?;
    if std::fs::read(to)? != bytes { return Err(io::Error::other(format!("{} not copied whole", to.display()))); }
    if let Ok(at) = from.metadata().and_then(|m| m.modified()) {
        let _ = std::fs::File::options().write(true).open(to).and_then(|f| f.set_modified(at));
    }
    Ok(())
}

/// Where the file at `path` is kept: `Saves/FolderBackups/<folder>/<stem>.<time>.<ext>`.
fn keep(storage: &Path, folder: &str, stem: &str, ext: &str, path: &Path) -> io::Result<PathBuf> {
    let mut at = millis(SystemTime::now());
    loop {
        let to = storage.join("Saves/FolderBackups").join(folder).join(format!("{stem}.{at}.{ext}"));
        if !to.exists() { return put(path, &to).map(|()| to); }
        at += 1;
    }
}

/// The id slot.'s own files of `rom` have now.
fn id_now(files: &Index, tables: &Tables, family: &str, rom: Rom) -> String {
    let old = rom_id(rom.uri);
    if !files.is_empty(&old) { return old; }
    // An earlier test build of 3.3.0, or a disc set, whose title both sides used.
    tables.rows.iter().filter(|r| same_family(&r.family, family) && with_folder(r, rom.uri, rom.stem))
        .map(|r| private_id(family, &r.assigned)).find(|id| !files.is_empty(id)).unwrap_or(old)
}

/// Gives the name `target` to what was played last of `roms`; false when none of them was "Game (folder)".
/// The caller has seen that `target` was not launched yet. `tables` are the stored ones, and are changed.
pub(super) fn take_over(storage: &Path, tables: &mut Tables, files: &Index, family: &str, platform: &str,
                        roms: &[Rom], target: &str, titles: &HashMap<String, String>) -> io::Result<bool> {
    let roms: Vec<Rom> = roms.iter().copied().enumerate().filter(|(n, rom)| *n == 0
        || decide(tables, family, platform, rom.uri, rom.stem) == target
        || unused_code(storage, tables, family, *rom)).map(|(_, rom)| rom).collect();
    if !roms.iter().any(|rom| has_rows(tables, family, *rom)) { return Ok(false); }
    for rom in &roms { super::split_cores(storage, files, tables, family, platform, rom.uri, rom.stem)?; }
    let names: Vec<String> = roms.iter().map(|r| decide(tables, family, platform, r.uri, r.stem)).collect();
    let ids: Vec<String> = roms.iter().map(|r| id_now(files, tables, family, *r)).collect();

    // Everything these ROMs were saved as, and for each ROM the one it was last played with.
    let owner = names.iter().position(|name| name == target).unwrap_or(0);
    let mut lines = vec![Line { rom: owner, stem: target.to_owned(), save: save(storage, family, target)? }];
    for (n, rom) in roms.iter().enumerate() {
        for row in tables.rows.iter().filter(|r| same_family(&r.family, family) && with_folder(r, rom.uri, rom.stem)) {
            if lines.iter().all(|l| l.stem != row.assigned) {
                lines.push(Line { rom: n, stem: row.assigned.clone(), save: save(storage, family, &row.assigned)? });
            }
        }
    }
    let mut best: Vec<(usize, bool)> = Vec::new(); // a line, and whether the resume state is of another one
    for (n, rom) in roms.iter().enumerate() {
        let own = |l: &(usize, &Line)| l.1.rom == n;
        // Later ones first at a tie: "Game (folder)".
        let newest = lines.iter().enumerate().filter(own).max_by_key(|(_, l)| (l.save.real, l.save.time)).map(|(i, _)| i);
        let last = lines.iter().enumerate().filter(own)
            .find(|(_, l)| l.stem != target && titles.get(rom.uri) == Some(&l.stem)).map(|(i, _)| i);
        best.extend(match (last, newest) {
            (Some(last), _) if lines[last].save.real => Some((last, false)),
            // Only a state: it has the save in it.
            (Some(last), _) if lines[last].save.files.is_empty() && resume_state(storage, family, &ids[n])?.is_some() => Some((last, false)),
            (Some(last), Some(newest)) => Some((newest, newest != last && !lines[last].save.files.is_empty())),
            (None, Some(newest)) => Some((newest, false)),
            _ => None,
        });
    }
    let when = |i: usize| lines[i].save.time.max(files.newest(&ids[lines[i].rom]));
    let Some((won, stale)) = best.into_iter().rev().max_by_key(|(i, _)| (lines[*i].save.real, when(*i))) else { return Ok(false) };
    let (winner, plain) = (&lines[won], &lines[0]);
    let (from, taken) = (winner.rom, won != 0);
    let new = private_id(family, target);
    // A sync can have been first: with a state of the save that had this name, which is not this one now.
    let synced = !files.is_empty(&new) && !ids.contains(&new);

    // First what must not be lost, and the note about it.
    let mut note = String::new();
    let mut say = |core: Core2, stem: &str, ext: &str, path: &Path| {
        let path = path.strip_prefix(storage).unwrap_or(path).to_string_lossy();
        note += &format!("save\t{}\t{target}\t{stem}\t{ext}\t{path}\n", Core::ALL[core].text());
    };
    for (i, line) in lines.iter().enumerate().skip(1) {
        if i == won || !line.save.real || !differs(&line.save, &winner.save)? { continue; }
        for ((core, ext), path) in &line.save.files { say(*core, &line.stem, ext, path); }
    }
    // Of the plain name: the files in a core's folder where the winner has some. With only a state, all.
    let replaced: Vec<_> = plain.save.files.iter().filter(|((core, _), _)| taken
        && (winner.save.files.is_empty() || winner.save.files.keys().any(|(c, _)| c == core))).collect();
    if taken && differs(&plain.save, &winner.save)? {
        for ((core, ext), path) in &replaced {
            let kept = keep(storage, Core::ALL[*core].text(), target, ext, path)?;
            if plain.save.real { say(*core, target, ext, &kept); }
        }
    }
    // What was synced under the plain name is not this save, so no sync may take either for the newer one; another
    // copy's resume state is another one as well.
    for (_, core) in cores(family).filter(|_| taken) {
        note += &format!("name\t{}\t{target}\t{}\n", core.text(), if from == owner && !synced { "save" } else { "all" });
    }
    // The states in RetroArch's format have the name the app's side knew, or a disc set's.
    for name in [&winner.stem, &names[from]].into_iter().filter(|name| *name != target) {
        for (_, core) in cores(family) { note += &format!("states\t{}\t{name}\t{target}\n", core.text()); }
    }
    if !note.is_empty() {
        let folder = storage.join("Saves/TakenOver");
        std::fs::create_dir_all(&folder)?;
        let file = folder.join(format!("{}.tsv", &private_id(family, target)[..32]));
        // One that was cut off may have said more.
        let said = std::fs::read_to_string(&file).unwrap_or_default();
        atomic_write(&file, (said + &note).as_bytes())?;
    }

    if taken {
        // "ask": the plain save is the newer one, so not one that slot. may take for its own older copy.
        let text = if plain.save.real && plain.save.time > winner.save.time { "ask" } else { "newer" };
        for core in winner.save.files.keys().map(|(core, _)| *core).collect::<std::collections::BTreeSet<_>>() {
            let folder = storage.join("FolderSync").join(Core::ALL[core].text());
            std::fs::create_dir_all(&folder)?;
            atomic_write(&folder.join(format!("{target}.taken-over")), text.as_bytes())?;
        }
        for ((core, ext), path) in &winner.save.files {
            put(path, &storage.join("Saves").join(Core::ALL[*core].text()).join(format!("{target}.{ext}")))?;
        }
        if !winner.save.files.is_empty() {
            // A clock or a card that the winner has not is no part of its save. It was kept above.
            for (key, path) in &replaced {
                if !winner.save.files.contains_key(*key) { std::fs::remove_file(path)?; }
            }
        }
        let system = if platform.eq_ignore_ascii_case("GBC") { "GB" } else { platform };
        for (folder, ext) in [(format!("Saves/Shared/{system}"), "srm"), (format!("Cheats/{platform}"), "cht")] {
            replace(storage, &folder, ext, &winner.stem, target)?;
        }
    }

    // The names, then slot.'s own files: a carry that does not come to its end is ended by the next launch.
    let before = tables.rows.clone();
    for row in &mut tables.rows {
        let Some(rom) = roms.iter().find(|rom| rom.uri == row.uri) else { continue };
        if same_family(&row.family, family) && (with_folder(row, rom.uri, rom.stem) || (row.stem == rom.stem && coded(row))) {
            row.assigned = target.to_owned();
        }
    }
    if let Err(error) = write(storage, FILE, &render(&tables.rows)) {
        tables.rows = before;
        return Err(error);
    }
    let mut links: Vec<_> = if from == owner { Vec::new() } else { read_links(storage, family, &ids[owner]) };
    if synced { links.extend(read_links(storage, family, &new)); }
    if taken || !files.only_synced(&new) { files.carry(&ids[from], &new)?; } else { files.join(&ids[from], &new)?; }
    if stale {
        for (_, core) in cores(family) {
            if resume_state_of(storage, core, &new)?.is_some() {
                atomic_write(&storage.join(format!("Saves/{new}.{}.state-stale.once", core.as_str())), b"1")?;
            }
        }
    }
    // The other copies' states: Polaroids of this game too, as far as there is room. Theirs stay as well.
    for (core, text) in links { add_links(storage, core, &new, &text)?; }
    for (n, id) in ids.iter().enumerate() {
        if n != from && *id != ids[from] && *id != new { add_states(storage, family, platform, id, &new)?; }
    }
    Ok(true)
}

/// `<folder>/<from>.<ext>` becomes `<to>`'s; one that is there is kept.
fn replace(storage: &Path, folder: &str, ext: &str, from: &str, to: &str) -> io::Result<()> {
    let [from, target] = [from, to].map(|stem| storage.join(folder).join(format!("{stem}.{ext}")));
    let (new, old) = (read(&from)?, read(&target)?);
    // What two cores last agreed on belongs to the save that was replaced.
    if new == old || (new.is_none() && ext == "cht") { return Ok(()); }
    if old.is_some() { keep(storage, folder.rsplit('/').next().unwrap_or(folder), to, ext, &target)?; }
    if new.is_some() { put(&from, &target) } else { std::fs::remove_file(&target) }
}

/// The state `core` would resume for the game `id`.
fn resume_state_of(storage: &Path, core: Core, id: &str) -> io::Result<Option<PathBuf>> {
    let saves = storage.join("Saves");
    let key = format!("{id}.{}", core.as_str());
    let generation = read(&saves.join(format!("{key}.state-generation.active")))?
        .and_then(|b| String::from_utf8(b).ok()).map(|g| g.trim().to_owned())
        .filter(|g| g.strip_prefix(&key).is_some_and(|r| r.starts_with(".gen-") && r[5..].bytes().all(|b| b.is_ascii_digit())));
    let path = saves.join(format!("{}.state", generation.unwrap_or(key)));
    Ok(path.is_file().then_some(path))
}

fn resume_state(storage: &Path, family: &str, id: &str) -> io::Result<Option<PathBuf>> {
    for (_, core) in cores(family) {
        if let Some(path) = resume_state_of(storage, core, id)? { return Ok(Some(path)); }
    }
    Ok(None)
}

fn links_file(storage: &Path, core: Core, id: &str) -> PathBuf {
    storage.join(format!("Saves/ManualLinks/{id}.{}.links", core.as_str()))
}

fn read_links(storage: &Path, family: &str, id: &str) -> Vec<(Core, String)> {
    cores(family).filter_map(|(_, core)|
        std::fs::read_to_string(links_file(storage, core, id)).ok().map(|text| (core, text))).collect()
}

/// The states in the folder under the plain name are those of the copy that had it. Known, they are not taken for
/// new ones, which would push Polaroids out.
fn add_links(storage: &Path, core: Core, id: &str, text: &str) -> io::Result<()> {
    let path = links_file(storage, core, id);
    let own = std::fs::read_to_string(&path).unwrap_or_default();
    if let Some(folder) = path.parent() { std::fs::create_dir_all(folder)?; }
    atomic_write(&path, join_links(&own, text).as_bytes())
}

/// Copies the Polaroids of the game `old`, and the place it was left at, to `new` while that has fewer than ten.
fn add_states(storage: &Path, family: &str, platform: &str, old: &str, new: &str) -> io::Result<()> {
    let stamps = |dir: &Path| -> Vec<String> {
        let mut out: Vec<String> = std::fs::read_dir(dir).into_iter().flatten().flatten()
            .filter_map(|e| e.file_name().to_str()?.strip_suffix(".state").map(str::to_owned))
            .filter(|s| slot_store::parse_stamp(s).is_some()).collect();
        out.sort();
        out
    };
    for (_, core) in cores(family) {
        let dir = |system: &str, id: &str| storage.join("States").join(system).join(core.as_str()).join(id);
        let systems = || Platform::ALL.into_iter().map(Platform::dir_name);
        let system = systems().find(|s| dir(s, new).is_dir()).or_else(|| systems().find(|s| dir(s, old).is_dir()))
            .or_else(|| Platform::parse(platform).map(Platform::dir_name));
        let Some(system) = system else { continue };
        let to = dir(system, new);
        let mut have = stamps(&to);
        if let Some(state) = resume_state_of(storage, core, old)? {
            let secs = state.metadata()?.modified().map_or(0, millis) as i64 / 1000;
            let stamp = (secs..).map(format_stamp).find(|s| !have.contains(s)).unwrap_or_default();
            if have.len() < RING_MAX {
                put(&state, &to.join(format!("{stamp}.state")))?;
                have.push(stamp);
            }
        }
        for from in systems().map(|s| dir(s, old)) {
            for stamp in stamps(&from).into_iter().rev() {
                if have.len() >= RING_MAX || have.contains(&stamp) { continue; }
                for ext in ["png", "disc", "state"] {
                    let file = from.join(format!("{stamp}.{ext}"));
                    if file.is_file() { put(&file, &to.join(format!("{stamp}.{ext}")))?; }
                }
                have.push(stamp);
            }
        }
    }
    Ok(())
}

