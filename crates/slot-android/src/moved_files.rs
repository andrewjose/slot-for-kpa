//! The private files a game keeps under its ROM's id (SHA-256 of the document URI), for a ROM
//! whose row in the save-name registry moves to a new URI ([`crate::save_names::retarget_all`]).
//!
//! The battery save is named by the save name and stays. The guards beside it are not: without
//! `<id>.<core>.state-stale.once` a moved game would resume an auto-state (named by the save
//! name) that is older than its save, and write that old save back. So the guards, slot.'s own
//! states, the Polaroids and their links go with the row. Files are renamed, never deleted.
use std::collections::HashMap;
use std::io;
use std::path::{Path, PathBuf};

const SAVES: &str = "Saves";
/// Folders under `Saves/` whose entries start with a ROM id.
const SAVES_FOLDERS: [&str; 4] = ["ManualLinks", "ManualImports", "ManualExports", "SharedGBA"];
/// Holds the id of the ROM the files of this one are coming from, until the row has moved too.
const JOURNAL: &str = "moved-from";
const GENERATION: &str = "state-generation.active";
const ID_LEN: usize = 64;

pub(crate) fn rom_id(uri: &str) -> String {
    ring::digest::digest(&ring::digest::SHA256, uri.as_bytes()).as_ref().iter()
        .map(|b| format!("{b:02x}")).collect()
}

/// Every per-ROM entry by id, read once for a whole batch of moves.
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

    /// What is there now under `id`, without the journal.
    fn of(&self, id: &str) -> Vec<PathBuf> {
        let journal = self.journal(id);
        self.by_id.get(id).into_iter().flatten()
            .filter(|p| **p != journal && p.symlink_metadata().is_ok()).cloned().collect()
    }

    fn journal(&self, id: &str) -> PathBuf { self.saves.join(format!("{id}.{JOURNAL}")) }

    /// Gives `old_uri`'s files to `new_uri`. Older files left under the new id are set aside first.
    /// Cut off in the middle, a second call ends it. Call [`Index::finish`] once the row is written.
    pub(crate) fn carry(&self, old_uri: &str, new_uri: &str) -> io::Result<()> {
        let (old, new) = (rom_id(old_uri), rom_id(new_uri));
        let journal = self.journal(&new);
        let begun = std::fs::read_to_string(&journal).is_ok_and(|from| from == old);
        if !begun {
            let left = self.of(&new);
            if !left.is_empty() {
                let nonce = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
                    .map_or(0, |d| d.as_nanos());
                let aside = self.saves.join("RetroArchBackups").join(format!("moved-{nonce}"));
                for (n, path) in left.iter().enumerate() {
                    // Numbered: two folders can hold the same name.
                    let folder = aside.join(n.to_string());
                    std::fs::create_dir_all(&folder)?;
                    std::fs::rename(path, folder.join(path.file_name().unwrap_or_default()))?;
                }
            }
            if self.of(&old).is_empty() { return Ok(()); }
            slot_store::atomic_write(&journal, old.as_bytes())?;
        }
        for path in self.of(&old) {
            let Some(rest) = path.file_name().and_then(|n| n.to_str()).and_then(|n| n.get(ID_LEN..))
                else { continue };
            let target = path.with_file_name(format!("{new}{rest}"));
            if rest.ends_with(GENERATION) {
                // It names the generation's files, which are renamed as well.
                let key = std::fs::read_to_string(&path)?;
                slot_store::atomic_write(&target, key.replace(&old, &new).as_bytes())?;
                std::fs::remove_file(&path)?;
            } else {
                std::fs::rename(&path, &target)?;
            }
        }
        Ok(())
    }

    pub(crate) fn finish(&self, new_uri: &str) {
        let _ = std::fs::remove_file(self.journal(&rom_id(new_uri)));
    }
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
    fn guards_states_polaroids_and_links_go_with_the_rom() {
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
        index.carry("old", "new").unwrap();
        index.finish("new");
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
        assert!(!after.journal(&b).exists());
    }

    #[test]
    fn older_files_under_the_new_id_are_set_aside_not_mixed_in() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let (a, b) = (rom_id("old"), rom_id("new"));
        put(root, &format!("Saves/{a}.mgba.state"), "current");
        put(root, &format!("Saves/{b}.mgba.state"), "ancient");
        put(root, &format!("Saves/{b}.mgba.state-export-protected"), "x");
        Index::read(root).unwrap().carry("old", "new").unwrap();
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
        Index::read(root).unwrap().carry("old", "new").unwrap();
        assert!(root.join(format!("Saves/{b}.mgba.state-stale.once")).exists());
        assert_eq!(get(root, &format!("Saves/{b}.mgba.state")).unwrap(), "state");
        assert!(!root.join("Saves/RetroArchBackups").exists());
    }
}
