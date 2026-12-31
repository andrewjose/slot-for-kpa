//! Hidden system shelves and the Apps shelf.
use super::*;

/// A storage root of this test's own (see TEST_ROOT).
struct Root(PathBuf);
impl Root {
    fn new(name: &str) -> Root {
        let dir = std::env::temp_dir().join(format!("slot-shelf-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        TEST_ROOT.with(|root| *root.borrow_mut() = Some(dir.clone()));
        Root(dir)
    }
    fn read(&self, file: &str) -> Vec<u8> {
        std::fs::read(self.0.join(file)).unwrap()
    }
}
impl Drop for Root {
    fn drop(&mut self) {
        TEST_ROOT.with(|root| *root.borrow_mut() = None);
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

const A: &str = "content://roms/GBA/alpha.gba";
const B: &str = "content://roms/GBA/beta.gba";
const C: &str = "content://roms/NES/gamma.nes";
const GBA: usize = Platform::Gba as usize;
const NES: usize = Platform::Nes as usize;

fn library() -> Vec<RomEntry> {
    serde_json::from_value(serde_json::json!([
        {"title": "Alpha", "platform": "GBA", "uri": A},
        {"title": "Beta", "platform": "GBA", "uri": B},
        {"title": "Gamma", "platform": "NES", "uri": C},
    ])).unwrap()
}

/// Stars on Alpha and Gamma; Gamma played last, then Alpha; Recents shown.
fn marked(name: &str) -> Root {
    let root = Root::new(name);
    let mut settings = crate::settings::Settings::first_install_defaults();
    settings.show_recents = true;
    settings.save(&root.0).unwrap();
    crate::favorites::toggle(&root.0, A).unwrap();
    crate::favorites::toggle(&root.0, C).unwrap();
    crate::recents::store(&root.0, &[C.to_owned(), A.to_owned()]).unwrap();
    root
}

fn roms(shelf: &Shelf) -> Vec<String> {
    shelf.carts.iter().map(|c| c.rom.to_string_lossy().into_owned()).collect()
}

fn stars(shelf: &Shelf) -> Vec<bool> {
    (0..shelf.carts.len()).map(|i| shelf.is_starred(i)).collect()
}

fn press(engine: &mut Engine, code: i32) {
    engine.handle(Input::Key(code, true));
    engine.handle(Input::Key(code, false));
}

#[test]
fn every_rack_sized_list_includes_the_apps_rack() {
    let _root = Root::new("racks");
    let _surface = slot_gfx::TestEgl::new();
    let engine = Engine::new(0, None).unwrap();
    assert_eq!(APPS_RACK, FAVORITES_RACK + 1);
    assert_eq!(engine.shelves.len(), APPS_RACK + 1);
    assert_eq!(crate::wallpaper::SHELF_KEYS.len(), APPS_RACK + 1);
    assert_eq!(crate::wallpaper::SHELF_KEYS[APPS_RACK], "Apps");
}

#[test]
fn hiding_and_showing_a_system_restores_everything_and_writes_only_the_setting() {
    let root = marked("hide");
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(1, Some(&library())).unwrap();
    let favorites = root.read("konkr-favorites.json");
    let recents = root.read("konkr-recents.json");
    engine.active = GBA;
    engine.set_system_hidden(Platform::Gba, true);
    assert!(engine.shelves[GBA].carts.is_empty());
    assert_eq!(roms(&engine.shelves[RECENTS_RACK]), [C]);
    assert_eq!(roms(&engine.shelves[FAVORITES_RACK]), [C]);
    assert_eq!(engine.active, NES, "moved off the shelf that emptied");
    assert_eq!(engine.library_version, 1, "no rescan");
    assert_eq!(crate::settings::Settings::load(&root.0).hidden_systems, ["GBA"]);
    assert_eq!(root.read("konkr-favorites.json"), favorites);
    assert_eq!(root.read("konkr-recents.json"), recents);

    engine.set_system_hidden(Platform::Gba, false);
    assert_eq!(roms(&engine.shelves[GBA]), [A, B]);
    assert_eq!(stars(&engine.shelves[GBA]), [true, false]);
    assert_eq!(roms(&engine.shelves[RECENTS_RACK]), [C, A]);
    assert_eq!(stars(&engine.shelves[RECENTS_RACK]), [true, true]);
    assert_eq!(roms(&engine.shelves[FAVORITES_RACK]), [A, C]);
    assert!(crate::settings::Settings::load(&root.0).hidden_systems.is_empty());
}

#[test]
fn a_system_hidden_before_start_is_out_of_every_shelf_and_comes_back() {
    let root = marked("start");
    let mut settings = crate::settings::Settings::load(&root.0);
    settings.set_system_hidden(Platform::Nes, true);
    settings.save(&root.0).unwrap();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(1, Some(&library())).unwrap();
    assert!(engine.shelves[NES].carts.is_empty());
    assert_eq!(roms(&engine.shelves[RECENTS_RACK]), [A]);
    assert_eq!(roms(&engine.shelves[FAVORITES_RACK]), [A]);
    engine.set_system_hidden(Platform::Nes, false);
    assert_eq!(roms(&engine.shelves[NES]), [C]);
    assert_eq!(roms(&engine.shelves[RECENTS_RACK]), [C, A]);
}

#[test]
fn hiding_every_system_is_not_an_empty_library() {
    let _root = marked("all");
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(1, Some(&library())).unwrap();
    assert!(!engine.all_hidden());
    engine.active = RECENTS_RACK;
    engine.set_system_hidden(Platform::Gba, true);
    engine.set_system_hidden(Platform::Nes, true);
    assert!(engine.shelves.iter().all(|s| s.carts.is_empty()));
    assert!(engine.all_hidden());
    // The empty shelf is safe to draw and to press keys on.
    engine.draw(0, || {});
    for code in [96, 99, 100, 109, 102, 103, 21, 22, 19, 20] {
        press(&mut engine, code);
    }
    engine.draw(0, || {});
    assert_eq!(engine.overlay, ShelfOverlay::None);
    assert!(!engine.inserted);
    engine.set_system_hidden(Platform::Nes, false);
    assert!(!engine.all_hidden());
    assert!(!engine.shelves[engine.active].carts.is_empty());
}

#[test]
fn the_shelves_page_lists_systems_with_games_and_toggles_them() {
    let _root = marked("page");
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(1, Some(&library())).unwrap();
    let row = engine.general_rows().iter().position(|&r| r == SHELVES_TEXT).unwrap();
    assert_eq!(MENU_TEXT[SHELVES_TEXT], "Shelves");
    engine.overlay = ShelfOverlay::GeneralSettings { row };
    press(&mut engine, 96);
    assert_eq!(engine.overlay, ShelfOverlay::Shelves { row: 0 });
    assert_eq!(engine.shelf_rows(), [Platform::Gba, Platform::Nes]);
    press(&mut engine, 96);
    assert!(engine.settings.system_hidden(Platform::Gba));
    assert_eq!(engine.shelf_rows(), [Platform::Gba, Platform::Nes], "a hidden system stays listed");
    engine.draw(0, || {});
    press(&mut engine, 22);
    assert!(!engine.settings.system_hidden(Platform::Gba));
    press(&mut engine, 97);
    assert_eq!(engine.overlay, ShelfOverlay::GeneralSettings { row });
}

#[test]
fn hidden_systems_round_trip_and_unknown_names_are_kept() {
    let root = Root::new("settings");
    let mut settings = crate::settings::Settings::first_install_defaults();
    settings.save(&root.0).unwrap();
    let text = String::from_utf8(root.read("slot-konkr-settings.json")).unwrap();
    assert!(!text.contains("hidden_systems"), "left out while empty");
    settings.hidden_systems = vec!["FUTURE".into()];
    settings.set_system_hidden(Platform::Md, true);
    settings.save(&root.0).unwrap();
    let mut loaded = crate::settings::Settings::load(&root.0);
    assert_eq!(loaded.hidden_systems, ["FUTURE", "MD"]);
    assert!(loaded.system_hidden(Platform::Md));
    loaded.set_system_hidden(Platform::Md, false);
    assert_eq!(loaded.hidden_systems, ["FUTURE"]);
}

const ONE: &str = "a.one/a.one.Main";
const APP_ONE: &str = "app://a.one/a.one.Main";

fn write_apps(root: &Root, components: &[&str]) {
    let apps: Vec<_> = components.iter()
        .map(|c| serde_json::json!({"component": c, "label": c, "icon": ""}))
        .collect();
    std::fs::write(root.0.join(crate::apps::FILE), serde_json::to_vec(&apps).unwrap()).unwrap();
}

#[test]
fn the_apps_shelf_is_skipped_until_something_is_marked_and_rebuilds_in_place() {
    let root = marked("apps");
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(1, Some(&library())).unwrap();
    assert!(engine.shelves[APPS_RACK].carts.is_empty());
    engine.active = GBA;
    press(&mut engine, 102);
    assert_ne!(engine.active, APPS_RACK, "an empty shelf is no stop");
    write_apps(&root, &[ONE, "a.two/a.two.Main"]);
    engine.rebuild_apps();
    assert_eq!(roms(&engine.shelves[APPS_RACK])[0], APP_ONE);
    engine.active = GBA;
    press(&mut engine, 102);
    assert_eq!(engine.active, APPS_RACK, "L1 from the first shelf wraps to the last");
    engine.draw(0, || {});
    write_apps(&root, &[]);
    engine.rebuild_apps();
    assert!(engine.shelves[APPS_RACK].carts.is_empty());
    assert_ne!(engine.active, APPS_RACK, "moved off the shelf that emptied");
}

#[test]
fn an_app_is_launched_and_nothing_else_happens_to_it() {
    let _actions = super::ui_feedback_tests::lock_ui_actions();
    let root = marked("launch");
    write_apps(&root, &[ONE]);
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(1, Some(&library())).unwrap();
    engine.active = APPS_RACK;
    let favorites = root.read("konkr-favorites.json");
    let recents = root.read("konkr-recents.json");
    assert_eq!(engine.selected_rom_uri(), None);
    UI_ACTION.lock().unwrap().clear();
    *HANDOFF.lock().unwrap() = None;
    for code in [99, 100, 109] {
        engine.refusal = None;
        press(&mut engine, code);
        assert!(engine.refusal.is_some(), "key {code} shakes");
        assert_eq!(engine.overlay, ShelfOverlay::None);
        assert!(engine.picker.is_none() && engine.studio.is_none());
    }
    engine.open_cart_studio();
    engine.toggle_name_band();
    engine.request_label_rescrape();
    assert!(!engine.request_rom_delete());
    assert!(UI_ACTION.lock().unwrap().is_empty(), "nothing asked of Android");
    assert!(HANDOFF.lock().unwrap().is_none());
    press(&mut engine, 96);
    assert_eq!(HANDOFF.lock().unwrap().take(), Some(format!("APP\n{ONE}")));
    assert!(!engine.inserted && !engine.awaiting_game);
    assert!(UI_ACTION.lock().unwrap().is_empty());
    assert_eq!(root.read("konkr-favorites.json"), favorites);
    assert_eq!(root.read("konkr-recents.json"), recents);
}

#[test]
fn a_start_without_the_library_keeps_the_saved_game_focus() {
    let root = marked("focus");
    write_apps(&root, &[ONE]);
    let focus = crate::selection::Focus { rack: GBA, uri: B.to_owned() };
    crate::selection::store(&root.0, &focus).unwrap();
    let _surface = slot_gfx::TestEgl::new();
    let mut placeholder = Engine::new(0, None).unwrap();
    assert!(!placeholder.had_library);
    assert_eq!(placeholder.active, APPS_RACK, "only the apps are there yet");
    for _ in 0..2 {
        placeholder.persist_focus_if_idle();
        std::thread::sleep(Duration::from_millis(520));
    }
    placeholder.persist_focus_if_idle();
    assert_eq!(crate::selection::load(&root.0), Some(focus));
    let engine = Engine::new(1, Some(&library())).unwrap();
    assert!(engine.had_library);
    assert_eq!(engine.active, GBA);
    assert_eq!(engine.shelves[GBA].index, 1);
}

#[test]
fn the_apps_shelf_is_remembered_and_outlives_hidden_systems() {
    let root = marked("remember");
    write_apps(&root, &[ONE]);
    crate::selection::store(&root.0,
        &crate::selection::Focus { rack: APPS_RACK, uri: APP_ONE.to_owned() }).unwrap();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(1, Some(&library())).unwrap();
    assert_eq!(engine.active, APPS_RACK);
    engine.set_system_hidden(Platform::Gba, true);
    engine.set_system_hidden(Platform::Nes, true);
    assert!(!engine.all_hidden(), "there is still a shelf to stand on");
    assert_eq!(engine.active, APPS_RACK);
    assert_eq!(roms(&engine.shelves[APPS_RACK]), [APP_ONE]);
}
