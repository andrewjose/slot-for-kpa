use super::*;

#[test]
fn failed_eject_requires_explicit_discard_and_allows_cancel() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let menu = ShelfOverlay::GameMenu { row: 0 };
    let failed = |row| ShelfOverlay::EjectFailed { row };
    assert_eq!(MENU_TEXT[EJECT_FAILED_TEXT], "SAVE FAILED");
    assert_eq!(MENU_TEXT[EJECT_FAILED_ROWS[2]], "Eject Without Saving");
    engine.inserted = true;
    engine.overlay = failed(0);
    engine.handle(Input::Key(96, false)); // releasing the original eject selection
    assert!(engine.overlay == failed(0));
    engine.handle(Input::Key(20, true));
    engine.handle(Input::Key(96, true));
    assert!(engine.overlay == menu && engine.inserted && !engine.discard_eject);
    engine.overlay = failed(2);
    engine.handle(Input::Key(97, true)); // B cancels, whatever is highlighted
    assert!(engine.overlay == menu && engine.inserted && !engine.discard_eject);
    engine.overlay = failed(0);
    engine.handle(Input::Key(20, true));
    engine.handle(Input::Key(20, true));
    assert!(engine.overlay == failed(2) && engine.inserted);
    engine.handle(Input::Key(96, true));
    assert!(!engine.inserted && engine.overlay == ShelfOverlay::None);
}

fn root(name: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!("slot-eject-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn an_unwritable_save_keeps_the_game_until_discard_is_picked() {
    let _surface = slot_gfx::TestEgl::new();
    let dir = root("unwritable");
    // A folder where the battery save goes: every write of it fails.
    std::fs::create_dir(dir.join("test.srm")).unwrap();
    let mut engine = Engine::new(0, None).unwrap();
    engine.game = Some(crate::game::runahead_tests::plain_session(&dir));
    engine.inserted = true;
    engine.overlay = ShelfOverlay::GameMenu { row: 0 };
    while notify::take().is_some() {}
    engine.handle(Input::Exit);
    assert!(engine.overlay == ShelfOverlay::EjectFailed { row: 0 } && engine.game.is_some());
    assert_eq!(notify::take(), None, "the SAVE FAILED menu says it");
    engine.handle(Input::Key(96, true)); // RETRY, still unwritable
    assert!(engine.overlay == ShelfOverlay::EjectFailed { row: 0 } && engine.game.is_some());
    engine.handle(Input::Key(97, true));
    assert!(engine.game.is_some());
    engine.handle(Input::Exit);
    engine.handle(Input::Key(19, true)); // wraps to EJECT WITHOUT SAVING
    engine.handle(Input::Key(96, true));
    assert!(engine.game.is_none() && !engine.inserted && !engine.discard_eject);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn select_b_save_eject_leaves_no_hotkey_held() {
    // Upstream's test for #139: Save and Eject on SELECT + B, let go on the shelf.
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.hk_mod_down = true;
    engine.hk_chorded = true;
    engine.hk_forwarded = true;
    engine.hk_releases.insert(97, crate::controls::Action::SaveEject);
    engine.handle(Input::Exit);
    assert!(!engine.hk_mod_down && !engine.hk_chorded && !engine.hk_forwarded);
    assert!(engine.hk_releases.is_empty(), "B's release is no hotkey in the next game");
}

#[test]
fn a_select_released_in_the_game_menu_is_not_left_held() {
    // #138 (upstream has no test of its own for it): changed hotkeys.
    use crate::controls::{Action, Combo};
    let _surface = slot_gfx::TestEgl::new();
    let dir = root("select");
    let mut engine = Engine::new(0, None).unwrap();
    engine.game = Some(crate::game::runahead_tests::plain_session(&dir));
    engine.controls.hotkeys.set(Action::Screen, Combo { modifier: true, key: 99 }).unwrap();
    assert!(!engine.controls.hotkeys.is_default());
    engine.overlay = ShelfOverlay::GameMenu { row: 0 };
    engine.handle(Input::Key(109, true));
    engine.handle(Input::Key(109, false));
    assert!(!engine.select_physical, "X would no longer open the menu, START would eject");
    engine.screen_hotkey_held = true;
    engine.handle(Input::Key(109, false));
    assert!(!engine.screen_hotkey_held);
    engine.game = None;
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn a_game_button_as_the_hotkey_button_still_reaches_the_game_when_tapped() {
    // Upstream's test (#158), adapted.
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.overlay = ShelfOverlay::None;
    assert!(engine.controls.hotkeys.set_button(108));
    assert!(engine.custom_hotkey(108, true));
    assert_eq!(engine.buttons & ButtonMask::START, 0, "held, it waits for a hotkey");
    assert!(engine.custom_hotkey(108, false));
    assert_ne!(engine.buttons & ButtonMask::START, 0, "the tap is the game's");
    assert_ne!(engine.held_releases & ButtonMask::START, 0, "let go after the frame");
    engine.buttons = 0; engine.unseen_presses = 0; engine.held_releases = 0;
    // START + C, no hotkey: both reach the game.
    assert!(engine.custom_hotkey(108, true));
    assert!(!engine.custom_hotkey(98, true));
    assert_ne!(engine.buttons & ButtonMask::START, 0);
    assert!(engine.custom_hotkey(108, false));
    assert!(engine.hk_releases.is_empty());
    engine.buttons = 0; engine.unseen_presses = 0; engine.held_releases = 0;
    // START + R1 is Save State: START never reaches the game.
    assert!(engine.custom_hotkey(108, true));
    assert!(engine.custom_hotkey(103, true));
    assert_eq!(engine.hk_releases.get(&103), Some(&crate::controls::Action::SaveState));
    assert!(engine.custom_hotkey(103, false));
    assert!(engine.custom_hotkey(108, false));
    assert_eq!(engine.buttons & ButtonMask::START, 0);
    // Y + SELECT, no hotkey: SELECT is only the game's button.
    assert!(engine.controls.hotkeys.set_button(100));
    assert!(engine.custom_hotkey(109, true));
    assert_ne!(engine.buttons & ButtonMask::SELECT, 0);
}

#[test]
fn start_select_saves_and_ejects_when_start_is_the_hotkey_button() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.overlay = ShelfOverlay::None;
    assert!(engine.controls.hotkeys.set_button(108));
    assert!(engine.custom_hotkey(108, true));
    assert!(engine.custom_hotkey(109, true), "SELECT is the hotkey's, not the game's");
    assert_eq!(engine.buttons & (ButtonMask::SELECT | ButtonMask::START), 0);
    assert!(!engine.hk_mod_down && engine.hk_releases.is_empty());
}
