//! Save names for ROMs that share a file stem.
//!
//! Saves, states, .nv/.mcr and .rtc are named by the ROM's file stem for every
//! core (like RetroArch), so `Game.neo` in two ROM folders, or the same stem
//! in two regions/extensions, used to share one save. The first game to
//! launch with a stem keeps the plain name (existing saves are untouched);
//! a later game with the same stem gets ` [xxxxxxxx]` (8 hex of its URI's
//! SHA-256) appended. The decision is written to `Saves/SaveNames.tsv`
//! (`uri<TAB>stem<TAB>save stem`), so it is stable across launches and
//! independent of library order. Kotlin (`RetroArchStorage.target`) and the
//! runtime both ask through [`resolve`], which gives the same answer.
use std::io::Write;
use std::path::Path;
use std::sync::Mutex;

const FILE: &str = "Saves/SaveNames.tsv";
/// The longest save stem the runtime accepts is 200 characters.
const MAX_STEM: usize = 200;
const SUFFIX_CHARS: usize = 11; // " [" + 8 hex + "]"

static LOCK: Mutex<()> = Mutex::new(());

/// " [8 hex]" from the ROM's URI.
pub fn suffix(uri: &str) -> String {
    let digest = ring::digest::digest(&ring::digest::SHA256, uri.as_bytes());
    let hex: String = digest.as_ref().iter().take(4).map(|b| format!("{b:02x}")).collect();
    format!(" [{hex}]")
}

/// Pure decision. `rows` are (uri, stem, assigned). Returns the save stem and,
/// when it is new, the row to remember.
pub fn decide(rows: &[(String, String, String)], uri: &str, stem: &str)
    -> (String, Option<(String, String, String)>)
{
    if let Some(row) = rows.iter().find(|r| r.0 == uri && r.1 == stem) {
        return (row.2.clone(), None);
    }
    // Compared without case: the save folder may be case-insensitive.
    let taken = rows.iter().any(|r| r.0 != uri && r.2.to_lowercase() == stem.to_lowercase());
    let assigned = if taken {
        let keep: String = stem.chars().take(MAX_STEM - SUFFIX_CHARS).collect();
        format!("{keep}{}", suffix(uri))
    } else { stem.to_owned() };
    (assigned.clone(), Some((uri.to_owned(), stem.to_owned(), assigned)))
}

fn parse(text: &str) -> Vec<(String, String, String)> {
    text.lines().filter_map(|line| {
        let mut parts = line.split('\t');
        Some((parts.next()?.to_owned(), parts.next()?.to_owned(), parts.next()?.to_owned()))
    }).filter(|r| !r.0.is_empty() && !r.1.is_empty() && !r.2.is_empty()).collect()
}

/// The save stem for `uri` (whose file stem is `stem`). `storage` is the
/// app's files folder. Never fails: on an I/O error it answers `stem`
/// (the old behaviour) without remembering anything.
pub fn resolve(storage: &Path, uri: &str, stem: &str) -> String {
    // Odd names are rejected later by the launch checks; leave them as they are.
    if uri.is_empty() || stem.is_empty() || uri.contains(['\t', '\n', '\r'])
        || stem.contains(['\t', '\n', '\r']) { return stem.to_owned(); }
    let _guard = LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let path = storage.join(FILE);
    let rows = std::fs::read_to_string(&path).map(|t| parse(&t)).unwrap_or_default();
    let (assigned, new) = decide(&rows, uri, stem);
    if let Some((u, s, a)) = new {
        let appended = (|| -> std::io::Result<()> {
            if let Some(dir) = path.parent() { std::fs::create_dir_all(dir)?; }
            let mut file = std::fs::OpenOptions::new().create(true).append(true).open(&path)?;
            file.write_all(format!("{u}\t{s}\t{a}\n").as_bytes())?;
            file.sync_all()
        })();
        if let Err(error) = appended {
            eprintln!("slot-konkr: save name not remembered: {error}");
            return stem.to_owned();
        }
    }
    assigned
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn first_game_keeps_the_plain_name_second_gets_suffix() {
        let dir = tempfile::tempdir().unwrap();
        let a = resolve(dir.path(), "content://a/Game.neo", "Game");
        let b = resolve(dir.path(), "content://b/Game.neo", "Game");
        assert_eq!(a, "Game");
        assert_ne!(b, "Game");
        assert!(b.starts_with("Game [") && b.ends_with(']'), "{b}");
        assert_eq!(b.len(), "Game".len() + SUFFIX_CHARS);
    }

    #[test]
    fn stable_across_launches_and_order() {
        let dir = tempfile::tempdir().unwrap();
        let a = resolve(dir.path(), "content://a/Game.neo", "Game");
        let b = resolve(dir.path(), "content://b/Game.neo", "Game");
        // Asking again, in the other order, changes nothing.
        assert_eq!(resolve(dir.path(), "content://b/Game.neo", "Game"), b);
        assert_eq!(resolve(dir.path(), "content://a/Game.neo", "Game"), a);
        assert_eq!(b, format!("Game{}", suffix("content://b/Game.neo")));
    }

    #[test]
    fn unique_stems_are_untouched() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(resolve(dir.path(), "content://a/One", "One"), "One");
        assert_eq!(resolve(dir.path(), "content://a/Two", "Two"), "Two");
        assert_eq!(resolve(dir.path(), "content://a/One", "One"), "One");
    }

    #[test]
    fn case_only_difference_collides() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(resolve(dir.path(), "content://a/x", "Game"), "Game");
        assert_ne!(resolve(dir.path(), "content://b/x", "GAME"), "GAME");
    }

    #[test]
    fn long_stems_stay_within_the_limit() {
        let stem = "x".repeat(200);
        let rows = vec![("u1".to_owned(), stem.clone(), stem.clone())];
        let (assigned, _) = decide(&rows, "u2", &stem);
        assert_eq!(assigned.chars().count(), 200);
    }

    #[test]
    fn unwritable_storage_falls_back_to_the_plain_stem() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("blocker");
        std::fs::write(&file, b"x").unwrap();
        // Saves/ would have to live under a regular file.
        assert_eq!(resolve(&file, "content://a", "Game"), "Game");
    }

    #[test]
    fn same_uri_with_a_new_stem_is_a_new_claim() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(resolve(dir.path(), "content://a", "Old"), "Old");
        assert_eq!(resolve(dir.path(), "content://a", "New"), "New");
        assert_eq!(resolve(dir.path(), "content://a", "Old"), "Old");
    }
}
