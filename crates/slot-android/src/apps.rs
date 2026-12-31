//! The marked Android apps, shown on the APPS shelf. AppShelf.kt writes
//! `konkr-apps-shelf.json` in the storage root, already filtered to apps that
//! can be launched and sorted by label: `[{"component","label","icon"}]`,
//! `component` a flattened ComponentName and `icon` a square PNG's path.
//!
//! An app is a `Cart` like any other, so the shelf draws and scrolls it, but
//! it is no game: `is_app` is how every game-only action turns it away.
use serde::Deserialize;
use slot_store::{Cart, Platform};
use std::path::{Path, PathBuf};

pub const FILE: &str = "konkr-apps-shelf.json";
const SCHEME: &str = "app://";
const MAX_APPS: usize = 500;

#[derive(Deserialize)]
struct Entry {
    component: String,
    #[serde(default)]
    label: String,
    #[serde(default)]
    icon: String,
}

/// The component to launch, when the cart is an app.
pub fn component(cart: &Cart) -> Option<&str> {
    cart.rom.to_str()?.strip_prefix(SCHEME)
}

pub fn is_app(cart: &Cart) -> bool {
    component(cart).is_some()
}

/// The APPS shelf's carts. A missing or unreadable file is an empty shelf;
/// one bad entry does not take the others with it.
pub fn load(root: &Path) -> Vec<Cart> {
    let entries = std::fs::read(root.join(FILE)).ok()
        .and_then(|bytes| serde_json::from_slice::<Vec<serde_json::Value>>(&bytes).ok())
        .unwrap_or_default();
    let mut carts: Vec<Cart> = Vec::new();
    for entry in entries.into_iter().filter_map(|v| serde_json::from_value::<Entry>(v).ok()) {
        if carts.len() == MAX_APPS { break; }
        let id = entry.component.trim();
        if id.is_empty() || id.contains(char::is_whitespace) { continue; }
        let rom = PathBuf::from(format!("{SCHEME}{id}"));
        if carts.iter().any(|cart| cart.rom == rom) { continue; }
        let name = match entry.label.trim() {
            "" => id.split('/').next().unwrap_or(id),
            label => label,
        };
        carts.push(Cart {
            // Not a system: the Saturn's square case is what this borrows.
            platform: Platform::Saturn,
            stem: name.to_owned(),
            title: name.to_owned(),
            rom,
            label: Some(PathBuf::from(&entry.icon)).filter(|_| !entry.icon.is_empty()),
            code: String::new(),
            shell: Some(slot_ui::app_shell()),
            battery: false,
            copy_folder: None,
        });
    }
    carts
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn apps_are_square_case_carts_and_bad_input_is_an_empty_shelf() {
        let dir = std::env::temp_dir().join(format!("slot-apps-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        assert!(load(&dir).is_empty(), "no file");
        std::fs::write(dir.join(FILE), "not json").unwrap();
        assert!(load(&dir).is_empty(), "bad file");
        std::fs::write(dir.join(FILE), r#"[
            {"component":"a.one/a.one.Main","label":"One","icon":"/icons/one.png"},
            {"label":"no component"},
            {"component":"a.one/a.one.Main","label":"Twice"},
            {"component":"a.two/.Main","label":"  "},
            7
        ]"#).unwrap();
        let carts = load(&dir);
        assert_eq!(carts.len(), 2);
        let one = &carts[0];
        assert!(is_app(one));
        assert_eq!(component(one), Some("a.one/a.one.Main"));
        assert_eq!((one.stem.as_str(), one.title.as_str()), ("One", "One"));
        assert_eq!(one.label, Some(PathBuf::from("/icons/one.png")));
        assert_eq!(slot_ui::home_mould_of(one), Some(slot_ui::HomeMould::BoxSq));
        assert_eq!((carts[1].stem.as_str(), &carts[1].label), ("a.two", &None));
        std::fs::remove_dir_all(dir).unwrap();
    }
}
