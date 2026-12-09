//! A label picked in Cart Studio, as the files the shelf reads.
use std::path::Path;

/// Writes `Labels/<key>.png`, the "his own pick" marker (Library > Redo All
/// Labels keeps it, CartLabelReset.kt) and removes the `.kind` sidecar of an
/// earlier cart/disc art label (DiscLabels.kt), so a box picked over a disc
/// face is not cut to a disc.
pub fn save_picked_label(root: &Path, key: &str, png: &[u8]) -> std::io::Result<()> {
    let labels = root.join("Labels");
    crate::atomic_write(&labels.join(format!("{key}.png")), png)?;
    let _ = std::fs::write(labels.join(format!("{key}.picked")), b"");
    match std::fs::remove_file(labels.join(format!("{key}.kind"))) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e),
        _ => Ok(()),
    }
}

#[cfg(test)]
mod tests {
    use super::save_picked_label;

    #[test]
    fn saving_a_label_drops_the_stale_kind_sidecar() {
        let root = std::env::temp_dir().join(format!("slot-label-kind-{}", std::process::id()));
        let labels = root.join("Labels");
        std::fs::create_dir_all(&labels).unwrap();
        std::fs::write(labels.join("abc.png"), b"old disc face").unwrap();
        std::fs::write(labels.join("abc.kind"), b"disc").unwrap();
        save_picked_label(&root, "abc", b"new box").unwrap();
        assert_eq!(std::fs::read(labels.join("abc.png")).unwrap(), b"new box");
        assert!(labels.join("abc.picked").exists());
        assert!(!labels.join("abc.kind").exists());
        // No sidecar to remove is fine too.
        save_picked_label(&root, "abc", b"again").unwrap();
        let _ = std::fs::remove_dir_all(&root);
    }
}
