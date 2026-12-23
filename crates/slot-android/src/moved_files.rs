//! slot.'s own files of a game: resume states, guards, Polaroids and their links. They are named by an
//! id, [`crate::save_names::private_id`]; up to 3.2.0 that was the SHA-256 of the ROM's address. This
//! renames them from one id to another ([`crate::save_names::rekey`], and Clean Up Save Names).
//!
//! The guards matter most: without `<id>.<core>.state-stale.once` a game would resume an auto-state
//! that is older than its save, and write that old save back. Files are renamed, never deleted.
use std::collections::{BTreeMap, HashMap};
use std::io;
use std::path::{Path, PathBuf};
use std::time::SystemTime;

const SAVES: &str = "Saves";
/// Folders under `Saves/` whose entries start with an id.
const SAVES_FOLDERS: [&str; 4] = ["ManualLinks", "ManualImports", "ManualExports", "SharedGBA"];
/// Holds the id the files of this one are coming from, while they are being renamed.
const JOURNAL: &str = "moved-from";
/// This id has been launched, or got its files: nothing an older version left is brought to it any
/// more. Otherwise an old copy's resume state could come back once this one has none.
const SETTLED: &str = "moved";
const GENERATION: &str = "state-generation.active";
/// All that a cloud sync writes under an id: notes for the next launch, which slot holds which state, the disc.
const SYNCED: [&str; 6] = [".links", ".cloud-state.once", ".adopt-folder.once", ".state-stale.once", ".resume-failed.once", ".disc"];
const ID_LEN: usize = 64;

pub(crate) fn sha256_hex(text: &str) -> String {
    ring::digest::digest(&ring::digest::SHA256, text.as_bytes()).as_ref().iter()
        .map(|b| format!("{b:02x}")).collect()
}

/// The id of 3.2.0 and older, from the ROM's document URI.
pub(crate) fn rom_id(uri: &str) -> String { sha256_hex(uri) }

/// Every entry by id, read once.
pub(crate) struct Index {
    saves: PathBuf,
    by_id: HashMap<String, Vec<PathBuf>>,
}

impl Index {
    pub(crate) fn read(storage: &Path) -> io::Result<Index> {
        let saves = storage.join(SAVES);
        let mut folders = vec![saves.clone()];
        folders.extend(SAVES_FOLDERS.iter().map(|name| saves.join(name)));
        // FolderSync/<Core>/<id>.import.seen
        folders.extend(list(&storage.join("FolderSync"))?);
        // The Polaroids: States/<system>/<core>/<id>/
        for system in list(&storage.join("States"))? { folders.extend(list(&system)?); }
        let mut by_id: HashMap<String, Vec<PathBuf>> = HashMap::new();
        for folder in folders {
            for path in list(&folder)? {
                let Some(name) = path.file_name().and_then(|n| n.to_str()) else { continue };
                let Some((id, rest)) = name.split_at_checked(ID_LEN) else { continue };
                if id.bytes().all(|b| b.is_ascii_hexdigit()) && (rest.is_empty() || rest.starts_with('.')) {
                    by_id.entry(id.to_owned()).or_default().push(path);
                }
            }
        }
        Ok(Index { saves, by_id })
    }

    /// What was there under `id`, and still is, without the two notes.
    fn of(&self, id: &str) -> Vec<PathBuf> {
        let notes = [self.note(id, JOURNAL), self.note(id, SETTLED)];
        self.by_id.get(id).into_iter().flatten()
            .filter(|p| !notes.contains(p) && p.symlink_metadata().is_ok()).cloned().collect()
    }

    fn note(&self, id: &str, kind: &str) -> PathBuf { self.saves.join(format!("{id}.{kind}")) }

    pub(crate) fn is_empty(&self, id: &str) -> bool { self.of(id).is_empty() }

    /// Nothing is under `id` but what a sync wrote there before the older files came.
    pub(crate) fn only_synced(&self, id: &str) -> bool {
        self.of(id).iter().all(|p| p.is_file() && p.file_name().and_then(|n| n.to_str())
            .is_some_and(|n| SYNCED.iter().any(|end| n.ends_with(end))))
    }

    /// When the newest file under `id` was written.
    pub(crate) fn newest(&self, id: &str) -> Option<SystemTime> {
        self.of(id).iter().filter_map(|p| p.metadata().and_then(|m| m.modified()).ok()).max()
    }

    /// See [`SETTLED`].
    pub(crate) fn settled(storage: &Path, id: &str) -> bool {
        storage.join(SAVES).join(format!("{id}.{SETTLED}")).exists()
    }

    pub(crate) fn settle(&self, id: &str) -> io::Result<()> {
        std::fs::create_dir_all(&self.saves)?;
        std::fs::write(self.note(id, SETTLED), b"")?;
        self.forget(id)
    }

    /// The id a carry into `new` that did not finish was coming from.
    pub(crate) fn cut_off(&self, new: &str) -> Option<String> {
        std::fs::read_to_string(self.note(new, JOURNAL)).ok().filter(|old| old.len() == ID_LEN)
    }

    /// Every id with such a carry.
    pub(crate) fn all_cut_off(&self) -> Vec<String> {
        self.by_id.keys().filter(|id| self.note(id, JOURNAL).exists()).cloned().collect()
    }

    pub(crate) fn forget(&self, new: &str) -> io::Result<()> {
        match std::fs::remove_file(self.note(new, JOURNAL)) {
            Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
            _ => Ok(()),
        }
    }

    /// Whether a battery save or a state has the save name `stem` in slot.'s own folders.
    pub(crate) fn saved_as(&self, stem: &str) -> bool {
        let prefix = format!("{stem}.");
        [self.saves.clone(), self.saves.with_file_name("States")].iter().flat_map(|root| list(root).unwrap_or_default())
            .flat_map(|core| list(&core).unwrap_or_default())
            .any(|p| p.file_name().and_then(|n| n.to_str()).is_some_and(|n| n.starts_with(&prefix)))
    }

    /// Sets files under `new` aside and notes that `old`'s are coming; false when there are none.
    pub(crate) fn begin(&self, old: &str, new: &str) -> io::Result<bool> {
        if self.cut_off(new).as_deref() == Some(old) { return Ok(true); }
        let left = self.of(new);
        if !left.is_empty() {
            let nonce = SystemTime::now().duration_since(SystemTime::UNIX_EPOCH)
                .map_or(0, |d| d.as_nanos());
            let aside = self.saves.join("RetroArchBackups").join(format!("moved-{nonce}"));
            for (n, path) in left.iter().enumerate() {
                // Numbered: two folders can hold the same name.
                let folder = aside.join(n.to_string());
                std::fs::create_dir_all(&folder)?;
                std::fs::rename(path, folder.join(path.file_name().unwrap_or_default()))?;
            }
        }
        if self.of(old).is_empty() { return Ok(false); }
        slot_store::atomic_write(&self.note(new, JOURNAL), old.as_bytes())?;
        Ok(true)
    }

    /// Gives `old`'s files to `new`. Cut off in the middle, a second call ends it.
    pub(crate) fn carry(&self, old: &str, new: &str) -> io::Result<()> {
        if self.begin(old, new)? { self.rename(old, new, |_| true)?; }
        self.settle(new)
    }

    /// [`Self::carry`] beside what is under `new` already ([`Self::only_synced`]). A note that both have stays
    /// `new`'s; `old`'s is left where it is.
    pub(crate) fn join(&self, old: &str, new: &str) -> io::Result<()> {
        if !self.of(old).is_empty() {
            slot_store::atomic_write(&self.note(new, JOURNAL), old.as_bytes())?;
            self.rename(old, new, |_| true)?;
        }
        self.settle(new)
    }

    /// Gives only the files of the cores that `mine` says yes to (key or folder name). Cut off, a second call goes on.
    pub(crate) fn split(&self, old: &str, new: &str, mine: impl Fn(&str) -> bool) -> io::Result<()> {
        let of = |path: &Path| path.file_name().and_then(|n| n.to_str()).and_then(|n| n.get(ID_LEN + 1..))
            .and_then(|rest| rest.split('.').next()).is_some_and(&mine)
            || path.parent().and_then(|p| p.file_name()).and_then(|n| n.to_str()).is_some_and(&mine);
        if !self.of(old).iter().any(|p| of(p)) { return Ok(()); }
        self.rename(old, new, of)?;
        self.settle(new)
    }

    fn rename(&self, old: &str, new: &str, mine: impl Fn(&Path) -> bool) -> io::Result<()> {
        for path in self.of(old).into_iter().filter(|p| mine(p)) {
            let Some(rest) = path.file_name().and_then(|n| n.to_str()).and_then(|n| n.get(ID_LEN..))
                else { continue };
            let target = path.with_file_name(format!("{new}{rest}"));
            if rest.ends_with(GENERATION) {
                // It names the generation's files, which are renamed as well.
                let key = std::fs::read_to_string(&path)?;
                slot_store::atomic_write(&target, key.replace(old, new).as_bytes())?;
                std::fs::remove_file(&path)?;
            } else if target.symlink_metadata().is_err() {
                std::fs::rename(&path, &target)?;
            } else if rest.ends_with(".links") {
                let links = join_links(&std::fs::read_to_string(&path)?, &std::fs::read_to_string(&target)?);
                slot_store::atomic_write(&target, links.as_bytes())?;
            }
        }
        Ok(())
    }
}

/// Two lists of which slot holds which state (ManualStateLinks.kt), a line for each slot: `over`'s where both have it.
pub(crate) fn join_links(under: &str, over: &str) -> String {
    let slot = |line: &str| line.split('\t').next().unwrap_or_default().to_owned();
    under.lines().chain(over.lines()).map(|line| (slot(line), line)).collect::<BTreeMap<_, _>>()
        .values().map(|line| format!("{line}\n")).collect()
}

/// A folder's entries; none when it does not exist or is a file.
fn list(folder: &Path) -> io::Result<Vec<PathBuf>> {
    match std::fs::read_dir(folder) {
        Ok(entries) => entries.map(|e| e.map(|e| e.path())).collect(),
        Err(e) if matches!(e.kind(), io::ErrorKind::NotFound | io::ErrorKind::NotADirectory) => Ok(Vec::new()),
        Err(e) => Err(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn put(root: &Path, name: &str, text: &str) {
        let path = root.join(name);
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, text).unwrap();
    }
    fn get(root: &Path, name: &str) -> Option<String> { std::fs::read_to_string(root.join(name)).ok() }

    #[test]
    fn guards_states_polaroids_and_links_go_along() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let (a, b, other) = (rom_id("old"), rom_id("new"), rom_id("other"));
        put(root, "Saves/mGBA/Game.srm", "save");
        put(root, &format!("Saves/{a}.mgba.state-stale.once"), "1");
        put(root, &format!("Saves/{a}.mgba.state-generation.active"), &format!("{a}.mgba.gen-12"));
        put(root, &format!("Saves/{a}.mgba.gen-12.state"), "state");
        put(root, &format!("Saves/ManualLinks/{a}.mgba.links"), "links");
        put(root, &format!("Saves/SharedGBA/{a}.loaded.srm"), "loaded");
        put(root, &format!("FolderSync/mGBA/{a}.import.seen"), "seen");
        put(root, &format!("States/gba/mgba/{a}/1.state"), "polaroid");
        put(root, &format!("Saves/{other}.mgba.state"), "not its");
        let index = Index::read(root).unwrap();
        index.carry(&a, &b).unwrap();
        for (name, text) in [(format!("Saves/{b}.mgba.state-stale.once"), "1".to_owned()),
            (format!("Saves/{b}.mgba.state-generation.active"), format!("{b}.mgba.gen-12")),
            (format!("Saves/{b}.mgba.gen-12.state"), "state".into()),
            (format!("Saves/ManualLinks/{b}.mgba.links"), "links".into()),
            (format!("Saves/SharedGBA/{b}.loaded.srm"), "loaded".into()),
            (format!("FolderSync/mGBA/{b}.import.seen"), "seen".into()),
            (format!("States/gba/mgba/{b}/1.state"), "polaroid".into()),
            (format!("Saves/{other}.mgba.state"), "not its".into()),
            ("Saves/mGBA/Game.srm".into(), "save".into())] {
            assert_eq!(get(root, &name), Some(text), "{name}");
        }
        let after = Index::read(root).unwrap();
        assert!(after.of(&a).is_empty());
        assert!(after.all_cut_off().is_empty() && Index::settled(root, &b));
    }

    #[test]
    fn older_files_under_the_new_id_are_set_aside_not_mixed_in() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let (a, b) = (rom_id("old"), rom_id("new"));
        put(root, &format!("Saves/{a}.mgba.state"), "current");
        put(root, &format!("Saves/{b}.mgba.state"), "ancient");
        put(root, &format!("Saves/{b}.mgba.state-export-protected"), "x");
        Index::read(root).unwrap().carry(&a, &b).unwrap();
        assert_eq!(get(root, &format!("Saves/{b}.mgba.state")).unwrap(), "current");
        assert!(!root.join(format!("Saves/{b}.mgba.state-export-protected")).exists());
        let aside = list(&list(&root.join("Saves/RetroArchBackups")).unwrap()[0]).unwrap();
        assert_eq!(aside.len(), 2, "kept, not deleted");
    }

    #[test]
    fn a_carry_that_was_cut_off_is_ended_by_the_next() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let (a, b) = (rom_id("old"), rom_id("new"));
        // The guard is already across, the state is not.
        put(root, &format!("Saves/{b}.moved-from"), &a);
        put(root, &format!("Saves/{b}.mgba.state-stale.once"), "1");
        put(root, &format!("Saves/{a}.mgba.state"), "state");
        Index::read(root).unwrap().carry(&a, &b).unwrap();
        assert!(root.join(format!("Saves/{b}.mgba.state-stale.once")).exists());
        assert_eq!(get(root, &format!("Saves/{b}.mgba.state")).unwrap(), "state");
        assert!(!root.join("Saves/RetroArchBackups").exists());
    }
}
