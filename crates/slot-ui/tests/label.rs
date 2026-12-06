#[test]
fn tags_are_the_groups_clean_label_drops() {
    let stem = "Pokemon - LeafGreen Version (USA, Europe) (Rev 1)";
    assert_eq!(
        slot_ui::label_tags(stem),
        vec!["USA, Europe".to_string(), "Rev 1".to_string()],
        "one tag per bracketed group, in filename order"
    );
    assert_eq!(slot_ui::clean_label(stem), "Pokemon LeafGreen Version");
}

#[test]
fn a_cart_with_no_tags_gets_none() {
    assert!(slot_ui::label_tags("Metroid Fusion").is_empty());
}

#[test]
fn a_comma_inside_one_group_does_not_make_two_tags() {
    assert_eq!(slot_ui::label_tags("Game (USA, Europe)").len(), 1);
}

#[test]
fn name_band_keeps_the_tag_that_tells_hack_variants_apart() {
    let plain = slot_ui::band_text("Ghosts'n Goblins (USA) [Fair Knight NES v0.5.3]");
    let classic = slot_ui::band_text("Ghosts'n Goblins (USA) [Fair Knight NES v0.5.3 Classic]");
    assert_eq!(plain, "Ghosts'n Goblins [Fair Knight NES v0.5.3]");
    assert_eq!(classic, "Ghosts'n Goblins [Fair Knight NES v0.5.3 Classic]");
    assert_eq!(slot_ui::band_text("Pokemon - Emerald Version (USA, Europe) (Rev 1) [!]"),
        "Pokemon - Emerald Version");
    assert_eq!(slot_ui::band_text("Super Mario Land (World) (QoL v1.2)"),
        "Super Mario Land (QoL v1.2)");
    assert_eq!(slot_ui::band_text("(USA)"), "(USA)");
}
