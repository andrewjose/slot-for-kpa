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
