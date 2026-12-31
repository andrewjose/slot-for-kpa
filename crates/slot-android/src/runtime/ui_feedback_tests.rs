use super::*;
use slot_store::Cart;

#[test]
fn updater_about_has_two_actions_in_all_statuses() {
    assert_eq!(about_primary_action(0), 19);
    assert_eq!(about_primary_action(1), 21);
    assert_eq!(about_primary_action(5), 21);
    for status in [2, 3, 4] {
        assert_eq!(about_primary_action(status), 19);
    }
    assert_eq!(move_menu_row(0, 19, 2), 1);
    assert_eq!(move_menu_row(1, 20, 2), 0);
    assert_eq!(about_row_top(), 270.0);
}

#[test]
fn gba_three_two_screen_hides_no_op_bezel_but_keeps_gb_gbc() {
    assert_eq!(Engine::screen_rows(Platform::Gba), &[34,29]);
    assert_eq!(Engine::screen_keys(Platform::Gba), &[0,22]);
    assert_eq!(Engine::screen_rows(Platform::Gbc), &[88,29,90]);
    // No Color Correction row on Game Boy (2026-11-04).
    assert_eq!(Engine::screen_rows(Platform::Gb), &[89,36,90]);
}
#[test]
fn ordinary_cart_scrolling_does_not_restart_name_fade() {
    // A no-name-transition title is drawn at alpha 1 immediately;
    // only a letter jump invokes slot_title_alpha().
    assert_eq!(slot_title_alpha(0), 0.0);
    assert_eq!(slot_title_alpha(2200), 1.0);
    assert!(!platform_name_running(2200));
}
#[test]
fn official_game_title_fades_after_name_and_then_remains_visible() {
    // The earlier U1 renderer incorrectly expired Game Titles after
    // 2200ms; upstream instead keeps a fully visible title at rest.
    assert_eq!(slot_title_alpha(0), 0.0);
    assert_eq!(slot_title_alpha(1399), 0.0);
    assert!((slot_title_alpha(1800) - 0.5).abs() < 0.0001);
    assert_eq!(slot_name_alpha(200), 1.0);
    assert_eq!(slot_name_alpha(1400), 1.0);
    assert!((slot_name_alpha(1800) - 0.5).abs() < 0.0001);
    assert_eq!(slot_title_alpha(2200), 1.0);
    assert_eq!(slot_title_alpha(100_000), 1.0);
}


#[test]
fn legacy_multiplayer_heading_helper_mode_and_footer_text_cannot_come_back() {
    // Our previous integration/konkr-rc4-next rendered indices 68..77
    // as extra MULTIPLAYER/CABLE/CHOOSE... overlays, together with an
    // arbitrary 60px black footer and LEFT/RIGHT text keycap.
    // They remain reserved index slots so unrelated menus are stable,
    // but no legacy Multiplayer string can be rendered from MENU_TEXT.
    assert!(MENU_TEXT[68..=77].iter().all(|label| label.is_empty()));
    assert_eq!(MENU_TEXT[66], "Multiplayer"); // still a game menu action
    assert_eq!(MENU_TEXT[67], "End Link");
    assert_eq!(MENU_TEXT[78], "Eject to play solo");
}

#[test]
fn original_slot_link_title_and_bottom_keycaps_use_exact_canvas_geometry() {
    assert_eq!(out_w(), 720);
    assert_eq!(OUT_H, 480);
    assert_eq!(LINK_TEXT_Y, 44.0);
    assert_eq!(LINK_LEGEND_Y + HINT_H as f32, OUT_H as f32 - 11.0);
    assert_eq!(LINK_LEGEND_Y - slot_ui::link_hardware::BAR_Y, 23.0);
    assert_eq!(LINK_LEGEND_GAP, 40.0);
    for width in [88, 100, 120, 216, 300] {
        let x = link_heading_x(width);
        assert!(((x + width as f32 * 0.5) - 360.0).abs() <= 0.5);
    }
    // The old HOST was hard-coded to x=300 regardless of typography;
    // this rule always centres both translated role title glyph widths.
    assert_eq!(link_heading_x(120), 300.0);
    assert_eq!(link_heading_x(216), 252.0);
}

#[test]
fn android_suspend_forces_eject_menu_when_a_live_link_ended_fullscreen() {
    assert!(!suspend_returns_to_eject_menu(false, false),
        "an ordinary solo game can resume without a modal");
    assert!(suspend_returns_to_eject_menu(false, true),
        "discovery interrupted onPause must leave Multiplayer");
    assert!(suspend_returns_to_eject_menu(true, false),
        "linked gameplay interrupted fullscreen must require Eject");
    assert!(suspend_returns_to_eject_menu(true, true));
}

#[test]
fn link_boot_failures_never_pretend_solo_recovery_succeeded() {
    let ok = link_boot_failure("gpSP Link", "cannot connect", Ok(()));
    assert!(ok.contains("back to solo"));
    let unsafe_state = link_boot_failure("mGBA Link", "invalid peer",
        Err("saved state was rejected".into()));
    assert!(unsafe_state.contains("Eject and reinsert"));
    assert!(!unsafe_state.contains("back to solo"));
}

#[test]
fn multiplayer_bottom_legends_match_all_original_slot_screen_states() {
    use LinkLegendProfile as H;
    assert_eq!(link_legend_profile(LinkMenu::Pick(LinkRow::Host), true),
        H::PickerWithMode);
    assert_eq!(link_legend_profile(LinkMenu::Pick(LinkRow::Join), true),
        H::PickerWithMode);
    assert_eq!(link_legend_profile(LinkMenu::Pick(LinkRow::Host), false),
        H::Picker);
    assert_eq!(link_legend_profile(LinkMenu::Working {
        role: LinkRow::Host, step: LinkStep::Waiting, since: 100,
    }, true), H::Searching);
    assert_eq!(link_legend_profile(LinkMenu::Linked {
        role: LinkRow::Host, worked: 100, since: 500, opened: false,
    }, true), H::None);
    assert_eq!(link_legend_profile(LinkMenu::Linked {
        role: LinkRow::Join, worked: 100, since: 500, opened: true,
    }, true), H::ConnectedMenu);
    assert_eq!(link_legend_profile(LinkMenu::Failed {
        role: LinkRow::Join, fail: LinkFail::PeerVanished,
        worked: 100, since: 500,
    }, true), H::Failed);
    assert_eq!(link_legend_profile(LinkMenu::Unplug {
        role: LinkRow::Join, since: 500, from: ReleaseFrom::Seated,
    }, true), H::None);
}

#[test]
fn paused_game_controls_inherit_globals_until_overridden() {
    let mut settings=crate::settings::Settings::default();
    settings.ff_speed=6;
    settings.turbo=true; // KONKR original X/Y Buttons
    let defaults=LiveGameOptions::from_profile(&settings,None,Platform::Gba);
    assert_eq!(defaults.ff_speed,6);
    assert!(defaults.turbo);
    let mut profile=EmulationProfile::from_settings(&settings);
    assert!(profile.change_visual_and_gameplay(&settings,Platform::Gba,7,true));
    assert!(profile.change_visual_and_gameplay(&settings,Platform::Gba,4,true));
    let scoped=LiveGameOptions::from_profile(&settings,Some(profile),Platform::Gba);
    assert_ne!(scoped.ff_speed,defaults.ff_speed);
    assert_eq!(scoped.turbo,!defaults.turbo);
    assert_eq!(settings.ff_speed,6);
    assert!(settings.turbo,"global X/Y Buttons must not be modified");
    // A reset immediately restores the current Settings globals.
    assert_eq!(LiveGameOptions::from_profile(&settings,None,Platform::Gba).ff_speed,6);
}

#[test]
fn eject_to_play_solo_is_an_action_not_a_noop() {
    assert_eq!(pause_rows(false,false),
        &[PauseRow::Resume,PauseRow::States,PauseRow::Multiplayer,
            PauseRow::Cheats,PauseRow::SaveBackups,PauseRow::Settings,PauseRow::SaveEject]);
    assert_eq!(pause_rows(true,false),
        &[PauseRow::Resume,PauseRow::Multiplayer,PauseRow::Settings,
            PauseRow::SaveEject]);
    assert_eq!(pause_rows(false,true),
        &[PauseRow::SaveEject,PauseRow::Multiplayer]);
    for (linked,needs_eject) in [(false,false),(true,false),(false,true),(true,true)] {
        for (index,item) in pause_rows(linked,needs_eject).iter().enumerate() {
            assert_eq!(game_menu_ejects(index,linked,needs_eject),
                *item==PauseRow::SaveEject,
                "never save/eject from States, Settings or Multiplayer");
        }
    }
    assert!(game_menu_ejects(0,true,true));
    assert!(!game_menu_ejects(0,true,false));
    assert_eq!(pause_row_text(PauseRow::SaveEject,true),78);
    assert_eq!(pause_row_text(PauseRow::Settings,false),25);
    assert!(!pause_rows(true,false).contains(&PauseRow::States));
    // Cheats belong to a solo game: none while linked.
    assert!(!pause_rows(true,false).contains(&PauseRow::Cheats));
    assert_eq!(MENU_TEXT[pause_row_text(PauseRow::Cheats,false)],"Cheats");
}

#[test]
fn slot_select_mode_only_allows_real_gpsp_serial_hardware_changes() {
    // Retail FireRed defaults to RFU. SELECT switches to real Cable
    // serial mode, which triggers a fresh gpSP boot before Join/Host.
    assert!(link_mode_can_switch(Core::Gpsp, LinkKind::Wireless,
        "BPRE", "POKEMON FIRE", true));
    assert!(link_mode_can_switch(Core::Gpsp, LinkKind::Cable,
        "BPRE", "POKEMON FIRE", true));
    assert_eq!(link_kind::serial_option(LinkKind::Wireless,
        LinkKind::Wireless, "BPRE", "POKEMON FIRE"), "auto");
    assert_eq!(link_kind::serial_option(LinkKind::Cable,
        LinkKind::Wireless, "BPRE", "POKEMON FIRE"), "mul_poke");
    assert!(!link_mode_can_switch(Core::Mgba, LinkKind::Cable,
        "BPRE", "POKEMON FIRE", true));
    assert!(!link_mode_can_switch(Core::Gpsp, LinkKind::Cable,
        "NONE", "UNKNOWN", false));
    assert!(!link_mode_can_switch(Core::Gpsp, LinkKind::Wireless,
        "BRBE", "MEGAMAN BN5", true),
        "gpSP RFU-only Battle Network must not offer a fake Cable mode");
}

#[test]
fn link_failures_use_upstream_toasts_not_invented_link_sounds() {
    use crate::link_play::LinkError;
    assert_eq!(link_fault_toast(LinkError::BiosMismatch), Toast::BiosMismatch);
    for fault in [LinkError::PeerEnded, LinkError::Disconnected,
                  LinkError::InvalidState, LinkError::Timeout] {
        assert_eq!(link_fault_toast(fault), Toast::PeerEnded);
    }
    assert_eq!(Toast::LinkEnded.text(), "Link ended");
}

#[test]
fn multiplayer_badges_match_original_host_join_broken_and_off() {
    assert_eq!(link_badge_for(LinkRow::Host, false), LinkBadge::Hosting);
    assert_eq!(link_badge_for(LinkRow::Join, false), LinkBadge::Joined);
    assert_eq!(link_badge_for(LinkRow::Host, true), LinkBadge::HostingLost);
    assert_eq!(link_badge_for(LinkRow::Join, true), LinkBadge::JoinedLost);
    for variant in LinkBadge::FACES {
        assert!(variant.badge().is_some());
        assert!(variant.colour().is_some());
        assert!(variant.face_index().is_some());
    }
    assert!(LinkBadge::Off.badge().is_none());
    assert!(LinkBadge::Off.face_index().is_none());
}

#[test]
fn linked_reopen_stays_visible_and_unplug_uses_original_timing() {
    let first = LinkMenu::Linked {
        role: LinkRow::Host, worked: 100, since: 200, opened: false,
    };
    let reopened = LinkMenu::Linked {
        role: LinkRow::Host, worked: 100, since: 200, opened: true,
    };
    assert!(!link_menu_auto_closes(first, 1199));
    assert!(link_menu_auto_closes(first, 1200));
    assert!(!link_menu_auto_closes(reopened, 20000));
    let unplug = LinkMenu::Unplug { role: LinkRow::Join, since: 500, from: ReleaseFrom::Seated };
    assert!(!link_unplug_complete(unplug, 919));
    assert!(link_unplug_complete(unplug, 920));
    assert!(!link_unplug_complete(first, 10000));
}

#[test]
fn connected_link_keycaps_fit_konkr_screen() {
    let linked_width = slot_ui::hint_width("B", "Back")
        + slot_ui::hint_width("A", "End Link");
    let failed_width = slot_ui::hint_width("A", "OK");
    for width in [linked_width, failed_width] {
        assert!((width as f32) + 15.0 < out_w() as f32 - 60.0);
    }
}

#[test]
fn multiplayer_b_restores_exactly_the_opening_context() {
    assert_eq!(LinkEntry::Shortcut.back(false,false), ShelfOverlay::None);
    assert_eq!(LinkEntry::GameMenu.back(false,false),
        ShelfOverlay::GameMenu { row: 2 });
    assert_eq!(LinkEntry::GameMenu.back(true,false),
        ShelfOverlay::GameMenu { row: 1 });
    assert_eq!(LinkEntry::GameMenu.back(true,true),
        ShelfOverlay::GameMenu { row: 1 });
}

#[test]
fn select_home_opens_link_once_then_consumes_repeat_and_release() {
    let mut consumed = false;
    assert_eq!(select_home_action(true, true, true, true, &mut consumed),
        SelectHomeAction::OpenLink);
    assert!(consumed);
    // Android may issue HOME auto-repeat while SELECT is still held.
    assert_eq!(select_home_action(true, true, true, true, &mut consumed),
        SelectHomeAction::Swallow);
    assert_eq!(select_home_action(false, false, true, true, &mut consumed),
        SelectHomeAction::Swallow);
    assert!(!consumed);
    assert_eq!(select_home_action(false, false, true, true, &mut consumed),
        SelectHomeAction::Pass);
}

#[test]
fn select_home_never_hijacks_shelf_menu_or_state_browser() {
    let mut consumed = false;
    for (select, playing, menu_allowed) in [
        (false, true, true),
        (true, false, true),
        (true, true, false),
    ] {
        assert_eq!(select_home_action(true, select, playing, menu_allowed,
            &mut consumed), SelectHomeAction::Pass);
        assert!(!consumed);
    }
}

#[test]
fn home_alone_keeps_original_quick_menu_and_long_eject_paths() {
    let mut consumed = false;
    assert_eq!(select_home_action(true, false, true, true, &mut consumed),
        SelectHomeAction::Pass);
    assert_eq!(select_home_action(false, false, true, true, &mut consumed),
        SelectHomeAction::Pass);
    assert!(!consumed);
}

#[test]
fn background_library_swap_waits_for_idle_carousel() {
    assert!(may_apply_library_update(false, false, false));
    assert!(!may_apply_library_update(true, false, false));
    assert!(!may_apply_library_update(false, true, false));
    assert!(!may_apply_library_update(false, false, true));
}

#[test]
fn rebuilding_an_empty_library_keeps_selection_safe() {
    let mut shelves: Vec<Shelf> = (0..3).map(|_| Shelf::new(Vec::new())).collect();
    assert_eq!(restore_shelf_focus(&mut shelves, 0, &[]), 0);
    assert_eq!(restore_shelf_focus(&mut shelves, 2, &[None, None, None]), 2);
}

#[test]
fn fresh_avd_without_roms_has_no_selected_artwork_to_prefetch() {
    let shelves: Vec<Shelf> = (0..3).map(|_| Shelf::new(Vec::new())).collect();
    assert_eq!(selected_prefetch_entry(&shelves, 0), None);
    assert_eq!(selected_prefetch_entry(&shelves, 2), None);
    assert_eq!(selected_prefetch_entry(&shelves, 3), None);
}

#[test]
fn in_game_shortcut_keycaps_fit_720x480_without_clipping() {
    let widths = [
        slot_ui::hint_width("B", "Back"),
        slot_ui::hint_width("SEL+R1", "Save"),
        slot_ui::hint_width("SEL+L1", "Load"),
    ];
    let visible = widths.iter()
        .map(|w| w.saturating_sub(HINT_EDGE) as f32)
        .sum::<f32>() + 2.0 * 15.0;
    assert!(visible < out_w() as f32 - 2.0 * 30.0,
        "original keycap hints must stay visible on the KONKR 3:2 screen");
}

#[test]
fn paused_game_menu_dpad_up_down_wrap_correctly() {
    assert_eq!(move_menu_row(0, 19, 3), 2);
    assert_eq!(move_menu_row(2, 20, 3), 0);
    assert_eq!(move_menu_row(1, 19, 3), 0);
    assert_eq!(move_menu_row(1, 20, 3), 2);
    assert_eq!(move_menu_row(1, 96, 3), 1);
}

#[test]
fn original_settings_menu_rows_are_on_screen_and_outside_footer() {
    for rows in [3, 5, 6, 7] {
        let top = settings_row_top(rows);
        assert!(top >= 32.0);
        assert!(top + rows as f32 * QUICK_PITCH < 427.0,
            "settings text must not overlap Slot keycap legend");
        assert_eq!(top + (rows - 1) as f32 * QUICK_PITCH,
            settings_row_top(rows) + (rows - 1) as f32 * QUICK_PITCH);
    }
}

#[test]
fn cartridge_timelines_match_upstream_seating_hold_and_ejection() {
    assert!((SCREEN_POWER_OFF_S - 0.16).abs() < 0.001);
    assert!((EJECT_HOLD_S - 0.35).abs() < 0.001);
    assert!((EJECT_S - 0.45).abs() < 0.001);
    assert!((SCREEN_POWER_OFF_S + EJECT_HOLD_S + EJECT_S - 0.96).abs() < 0.001);
    assert!(advance_cart(1.0, false, SCREEN_POWER_OFF_S) < 1.0);
    assert!(advance_cart(1.0, false, EJECT_S) < 0.0001);
    assert_eq!(advance_cart(0.0, true, SEATED_AT), 1.0);
    assert!((INSERT_S - SEATED_AT - 0.28).abs() < 0.001);
    // The original Slot lead is 97ms: sample impact should coincide
    // with the end of 450ms mechanical seating.
    assert!((SEATED_AT * INSERT_SOUND_PROGRESS + INSERT_SOUND_LEAD_S - SEATED_AT).abs() < 0.001);
    // The requested slightly later eject click must not alter mechanics.
    assert!((EJECT_S * (1.0 - EJECT_SOUND_PROGRESS) - 0.040).abs() < 0.001);
}

#[test]
fn cartridge_sound_thresholds_follow_motion_without_starting_early() {
    // Insertion click is silent at 210ms, unlike the old Android port.
    let mut seat = advance_cart(0.0, true, 0.210);
    assert!(seat < INSERT_SOUND_PROGRESS);
    let previous = seat;
    seat = advance_cart(seat, true, 0.145);
    assert!(previous < INSERT_SOUND_PROGRESS && seat >= INSERT_SOUND_PROGRESS);

    // Ejection keeps the original black hold and waits a few frames
    // of actual motion before handing off the original PCM clip.
    let mut eject = 1.0;
    for _ in 0..2 {
        eject = advance_cart(eject, false, 1.0 / 60.0);
        assert!(eject > EJECT_SOUND_PROGRESS);
    }
    eject = advance_cart(eject, false, 1.0 / 60.0);
    assert!(eject <= EJECT_SOUND_PROGRESS);
}

#[test]
fn ra_notice_bridge_removes_control_characters_and_bounds_payload() {
    let text = ra_notice_payload(&("X".repeat(200) + "\nsecret"), "Line\rTwo", true, None);
    let data: serde_json::Value = serde_json::from_str(&text).unwrap();
    assert_eq!(data["title"].as_str().unwrap().chars().count(), 100);
    assert!(!data["title"].as_str().unwrap().contains("secret"));
    assert_eq!(data["detail"], "LineTwo");
    assert_eq!(data["earned"], true);
    assert_eq!(data["badge"], "");
}

#[test]
fn ra_notice_bridge_never_builds_an_unbounded_queue() {
    let mut notices = VecDeque::new();
    for index in 0..32 { queue_ra_notice(&mut notices, index.to_string()); }
    assert_eq!(notices.len(), RA_NOTICE_LIMIT);
    assert_eq!(notices.front().map(String::as_str), Some("24"));
    assert_eq!(notices.back().map(String::as_str), Some("31"));
}

#[test]
fn select_chords_have_distinct_consumed_release_bits() {
    let mut combined = 0u16;
    for code in [96, 97, 100, 102, 103, 104, 105] {
        let bit = select_chord_bit(code);
        assert_ne!(bit, 0);
        assert_eq!(bit & combined, 0);
        combined |= bit;
    }
    assert_eq!(select_chord_bit(109), 0);
}

#[test]
fn platform_name_timing_matches_upstream_slot() {
    // Regression: a zero-alpha first frame must not cancel the animation.
    assert!(platform_name_running(0));
    assert!(platform_name_running(1));
    assert!(platform_name_running(199));
    assert!(platform_name_running(2199));
    assert!(!platform_name_running(2200));
    assert!(!platform_name_running(3500));
    assert_eq!(slot_name_alpha(0), 0.0);
    assert!(slot_name_alpha(100) > 0.0);
    // v1.7.0 SLOT_NAME_ALPHA is 1.0, not the old Android 0.4.
    assert!((slot_name_alpha(200) - 1.0).abs() < 0.001);
    assert!((slot_name_alpha(1400) - 1.0).abs() < 0.001);
    assert!(slot_name_alpha(2000) > 0.0);
    assert_eq!(slot_name_alpha(2200), 0.0);
    assert_eq!(slot_name_alpha(3500), 0.0);
    assert_eq!(Platform::Gba.name(), "Game Boy Advance");
    assert_eq!(Platform::Gb.name(), "Game Boy");
    assert_eq!(Platform::Gbc.name(), "Game Boy Color");
    for platform in Platform::ALL {
        let face = platform_name_face(platform.name());
        assert_eq!(face.h, HINT_H * slot_ui::PLATFORM_NAME_SCALE);
        // Original names must fit the Slot canvas at native scale.
        assert!(face.w > 0 && face.w < 720 * slot_ui::PLATFORM_NAME_SCALE);
        assert_eq!(face.rgba.len(), (face.w * face.h * 4) as usize);
    }
}

#[test]
fn empty_shelves_are_skipped_in_both_directions() {
    let mut shelves: Vec<Shelf> = (0..3).map(|_| Shelf::new(vec![])).collect();
    assert_eq!(next_nonempty_shelf(&shelves, 0, 1), 0);
    shelves[0].carts.push(Cart {
        platform: Platform::Gba, stem: "Test".into(), title: "Test".into(),
        code: String::new(), rom: PathBuf::new(), label: None, shell: None, battery: false, copy_folder: None,
    });
    assert_eq!(next_nonempty_shelf(&shelves, 0, 1), 0);
    assert_eq!(next_nonempty_shelf(&shelves, 0, -1), 0);
    shelves[2].carts.push(Cart {
        platform: Platform::Gbc, stem: "Color".into(), title: "Color".into(),
        code: String::new(), rom: PathBuf::new(), label: None, shell: None, battery: false, copy_folder: None,
    });
    assert_eq!(next_nonempty_shelf(&shelves, 0, 1), 2);
    assert_eq!(next_nonempty_shelf(&shelves, 0, -1), 2);
    assert_eq!(next_nonempty_shelf(&shelves, 2, 1), 0);
}

#[test]
fn console_connector_and_role_follow_the_inserted_cart_and_actual_link_state() {
    let face = |id, w, h| Sprite { tex: slot_gfx::TexId::from_raw(id), w, h };
    let marks = Marks {
        clicks:face(0,180,30), arrow_left:face(1,16,22), arrow_right:face(2,16,22),
        arcs_left:[face(3,16,56);3], arcs_right:[face(4,16,56);3]
    };
    for family in 0..7 {
        for radio in [false,true] {
            for theme in 0..3 {
                let key = Hardware::new(family,theme,radio);
                assert_eq!(key.wireless, family == 6 && radio);
                let w = if key.wireless {240} else if family==0 {244} else {120};
                let h = if key.wireless {151} else {244};
                let s = LinkSprites {
                    key, wall:face(5,720,58), front:face(6,720,58), socket:face(7,100,18),
                    rim:face(8,100,18), grips:[face(9,w,h),face(10,w,h)], nose:face(11,w,h),
                    contact:face(12,w,2), buttons:None,
                };
                for role in LinkRow::ALL {
                    let active = s.grips[role.index()].tex;
                    let all = |menu, now| {
                        let mut draws = Vec::new();
                        link_screen::draw_link_art(menu,now,&s,&marks,&mut draws);
                        draws.into_iter().filter_map(|d| match d {
                            Draw::Tex { tex,x,.. } => Some((tex,x)),
                            _ => None,
                        }).collect::<Vec<_>>()
                    };
                    let idle = all(LinkMenu::Pick(role),0);
                    let seated = all(LinkMenu::Linked { role, worked:0, since:200, opened:false },1000);
                    let dual = (1..=3).contains(&family);
                    let offset = if dual { if role==LinkRow::Host {-62.0} else {62.0} } else {0.0};
                    assert!(idle.contains(&(active,out_w() as f32/2.0 + offset - w as f32/2.0)));
                    assert_eq!(idle.iter().filter(|(t,_)|*t==s.socket.tex).count(),if dual {2} else {1});
                    assert!(idle.iter().any(|(t,_)|*t==s.nose.tex));
                    assert!(seated.iter().any(|(t,_)|*t==s.nose.tex));
                    for fixed in [s.wall.tex,s.front.tex,s.socket.tex,s.rim.tex] {
                        let positions = |draws: &Vec<(slot_ui::TexId,f32)>| draws.iter().copied()
                            .filter(|(t,_)|*t==fixed).collect::<Vec<_>>();
                        assert_eq!(positions(&idle),positions(&seated),
                            "the receiver must not disappear or move when seated");
                    }
                    let layer = |tex| seated.iter().position(|(t,_)|*t==tex).unwrap();
                    assert!(layer(s.socket.tex)<layer(s.nose.tex));
                    assert!(layer(s.nose.tex)<layer(s.front.tex));
                    assert!(layer(s.front.tex)<layer(s.rim.tex));
                    assert!(layer(s.rim.tex)<layer(active));
                    let mut draws = Vec::new();
                    link_screen::draw_link_art(LinkMenu::Linked { role, worked:0,
                        since:200, opened:false },1000,&s,&marks,&mut draws);
                    let y = draws.iter().find_map(|d| match d {
                        Draw::Tex {tex,y,..} if *tex==active => Some(*y), _=>None
                    }).unwrap();
                    assert_eq!(y+key.shoulder(),slot_ui::link_hardware::BAR_Y,
                        "only the shank passes into the receiver");
                    assert_eq!(seated.iter().any(|(t,_)|*t==marks.clicks.tex),!key.wireless);
                    assert_eq!(seated.iter().filter(|(t,_)|*t==marks.arcs_right[0].tex).count(),if key.wireless {3} else {0});
                    if dual {
                        assert!(seated.contains(&(s.socket.tex,out_w() as f32/2.0-offset-50.0)));
                    }
                }
            }
        }
    }
}

#[test]
fn playstation_pages_and_its_rewind_default() {
    // One core: no Default Core row; Screen Size, Shader, Frame Blending, Controls.
    // Wider than 4:3 (the test panel): Watomsk's overlay row too.
    assert_eq!(Engine::system_page_rows(Platform::Psx), vec![120, 124, 90, 126, 125]);
    assert_eq!(Engine::system_page_keys(Platform::Psx), vec![SCREEN_SIZE_KEY, 70, 72, 71, usize::MAX]);
    assert_eq!(Engine::screen_keys(Platform::Psx), &[SCREEN_SIZE_KEY, 70, 72]);
    assert_eq!(MENU_TEXT[135], "PlayStation");
    assert_eq!(SETTING_VALUE_NAMES[core_value(Core::PcsxRearmed)], "PCSX-ReARMed");
    // L2 / R2 are a PlayStation game's buttons, nobody else's.
    assert_eq!(game_controls(104, true), ButtonMask::L2);
    assert_eq!(game_controls(105, true), ButtonMask::R2);
    assert_eq!(game_controls(104, false), 0);
    assert_eq!(game_controls(96, true), ButtonMask::A);

    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.active = 0;
    engine.shelves[0].carts = vec![Cart {
        platform: Platform::Psx, stem: "Vagrant Story (USA)".into(), title: "Vagrant Story".into(),
        code: String::new(), rom: PathBuf::new(), label: None, shell: None, battery: false, copy_folder: None,
    }];
    engine.shelves[0].index = 0;
    engine.settings.rewind = true;
    assert!(!engine.game_settings().rewind, "a PlayStation game starts without Rewind");
    assert!(!engine.live_game_options().rewind);
    let mut profile = EmulationProfile::from_settings(&engine.settings);
    assert!(profile.change_visual_and_gameplay(&engine.settings, Platform::Psx, 6, true));
    engine.game_emulation = Some(profile);
    assert!(engine.game_settings().rewind, "turned on for this game");
    assert!(engine.live_game_options().rewind);
    // The shader row edits the PlayStation's own shader.
    assert!(engine.settings.change(70, true));
    assert_eq!(engine.settings.shader_psx, crate::settings::Shader::ZfastCrt);
    assert_eq!(engine.settings.shader_md, crate::settings::Shader::ZfastCrt, "untouched default");
}

#[test]
fn an_lcd_effect_does_not_force_integer() {
    use crate::settings::LcdEffect;
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let cart = |platform, stem: &str| Cart {
        platform, stem: stem.into(), title: stem.into(),
        code: String::new(), rom: PathBuf::new(), label: None, shell: None, battery: false, copy_folder: None,
    };
    engine.active = 0;
    engine.shelves[0].carts = vec![cart(Platform::Gbc, "Color")];
    engine.shelves[0].index = 0;
    engine.video_mode = VideoMode::Aspect;
    engine.settings.lcd_effect_gbc = LcdEffect::Off;
    let now = |engine: &Engine| engine.born.elapsed().as_millis() as u64;

    // Off: the game keeps its own size.
    assert!(!engine.lcd_effect_on());
    let chosen = engine.chosen_video_mode();
    assert_eq!(engine.lcd_video_mode(), (chosen != VideoMode::Aspect).then_some(chosen));

    // Pixel Transparency (or Sunlight Shimmer) runs at any size: the chosen
    // size stays, and the size can still be changed (Andrew, 2026-11-26).
    for effect in [LcdEffect::Transparency, LcdEffect::Sunlight] {
        engine.settings.lcd_effect_gbc = effect;
        engine.video_mode = engine.chosen_video_mode();
        assert_eq!(engine.lcd_video_mode(), None, "no forced Integer");
        let before = engine.video_mode;
        engine.step_screen_size(before == VideoMode::Actual);
        assert_ne!(engine.video_mode, before, "the size changes while it is on");
        assert_ne!(engine.hud.said(now(&engine)), Some(Toast::ScreenIntegerLcd));
    }
    // The game's own LCD Effect (changed in game) wins over the system's.
    let mut profile = EmulationProfile::from_settings(&engine.settings);
    profile.lcd_effect_override = Some(LcdEffect::Off);
    engine.game_emulation = Some(profile);
    assert!(!engine.lcd_effect_on(), "turned off for this game");
    engine.game_emulation = None;

    // Settings > Systems: with an effect on, the row shows the system's own
    // size, not Integer (Andrew, 2026-12-14).
    let at = Platform::Gbc as usize;
    engine.system_video_modes[at] = VideoMode::Stretch;
    engine.overlay = ShelfOverlay::ScreenSystemSettings { platform: Platform::Gbc, row: 0 };
    for effect in [LcdEffect::Transparency, LcdEffect::Sunlight, LcdEffect::Off] {
        engine.settings.lcd_effect_gbc = effect;
        assert_eq!(engine.setting_value(SCREEN_SIZE_KEY), Some(SCREEN_SIZE_VALUE + 2),
            "{effect:?}: the system's own size");
    }
}

#[test]
fn lcd_effect_menus_edit_the_shared_parameters() {
    use crate::lcd_params::{LcdPage, LcdSettings};
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let key = |engine: &mut Engine, code: i32| {
        engine.handle(Input::Key(code, true));
        engine.handle(Input::Key(code, false));
    };
    let draws = |engine: &Engine| {
        let mut out = Vec::new();
        engine.draw_overlay(&mut out);
        out.len()
    };
    // Settings > Systems > Game Boy Color, on its LCD Effect row.
    let platform = Platform::Gbc;
    engine.settings.lcd_effect_gbc = crate::settings::LcdEffect::Off;
    let row = Engine::system_page_keys(platform).iter().position(|k| *k == 67).unwrap();
    engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row };
    assert!(draws(&engine) > 0);
    key(&mut engine, 22);
    assert_eq!(engine.settings.lcd_effect_gbc, crate::settings::LcdEffect::Transparency,
        "Left/Right still pick the effect");
    key(&mut engine, 96);
    let from = LcdFrom::Systems { platform, row };
    assert_eq!(engine.overlay, ShelfOverlay::LcdEffect { from, page: None, row: 0 });
    assert_eq!(engine.settings.lcd_effect_gbc, crate::settings::LcdEffect::Transparency,
        "A opens, it does not switch");
    assert!(draws(&engine) > 0);

    // TRANSPARENCY, second row: 0.20 -> 0.21.
    key(&mut engine, 96);
    let page = Some(LcdPage::Transparency);
    assert_eq!(engine.overlay, ShelfOverlay::LcdEffect { from, page, row: 0 });
    key(&mut engine, 20);
    key(&mut engine, 22);
    assert_eq!(engine.settings.lcd_params.transparency, 21);
    assert!(engine.lcd_dirty_since.is_some(), "written once the edits settle");
    let shown = quick_value_face("0.21", true);
    assert_eq!(engine.lcd_value_faces[1].1, shown.w, "the value face is redrawn");
    assert!(draws(&engine) > 0);
    // Held Right repeats on a parameter page.
    engine.handle(Input::Key(22, true));
    assert!(engine.menu_held.is_some_and(|(code, _, _)| code == 22));
    engine.handle(Input::Key(22, false));
    assert!(engine.menu_held.is_none());
    // On the shelf, Y has nothing to preview.
    engine.handle(Input::Key(100, true));
    assert!(!engine.lcd_preview);

    // Every page draws, with every one of its values.
    for (index, page) in LcdPage::ALL.into_iter().enumerate() {
        engine.overlay = ShelfOverlay::LcdEffect { from, page: Some(page), row: 0 };
        engine.refresh_lcd_values();
        assert!(draws(&engine) > page.fields().len(), "{page:?}");
        assert_eq!(page.index(), index);
    }
    engine.overlay = ShelfOverlay::LcdEffect { from, page: Some(LcdPage::Transparency), row: 1 };

    // B back to the list (on the page's own row), then to Systems.
    key(&mut engine, 97);
    assert_eq!(engine.overlay,
        ShelfOverlay::LcdEffect { from, page: None, row: LcdPage::Transparency.index() });
    engine.tick_lcd_params();
    assert!(engine.lcd_dirty_since.is_none(), "leaving the page writes the edit");
    key(&mut engine, 97);
    assert_eq!(engine.overlay, ShelfOverlay::ScreenSystemSettings { platform, row });

    // Reset to Defaults is the list's last row.
    engine.open_lcd(from);
    for _ in 0..LcdPage::LCD.len() { key(&mut engine, 20); }
    key(&mut engine, 96);
    assert_eq!(engine.settings.lcd_params, LcdSettings::default());
    // START leaves every shelf menu.
    key(&mut engine, 108);
    assert_eq!(engine.overlay, ShelfOverlay::None);
    // Every label is loaded with the menu's own text.
    assert_eq!(engine.menu_textures.len(), MENU_TEXT.len() + lcd_texts().count());
}

#[test]
fn turbografx_cd_pages_keep_l2_and_r2_for_slot() {
    // One core: Screen Size, Shader, Frame Blending, Controls.
    // Wider than 4:3 (the test panel): Watomsk's overlay row too.
    assert_eq!(Engine::system_page_rows(Platform::Tgcd), vec![120, 124, 90, 126, 125]);
    assert_eq!(Engine::system_page_keys(Platform::Tgcd), vec![SCREEN_SIZE_KEY, 73, 75, 74, usize::MAX]);
    assert_eq!(Engine::screen_keys(Platform::Tgcd), &[SCREEN_SIZE_KEY, 73, 75]);
    assert_eq!(MENU_TEXT[136], "TurboGrafx-CD");
    assert_eq!(SETTING_VALUE_NAMES[core_value(Core::MednafenPceFast)], "Beetle PCE Fast");
    assert!(Core::single(Platform::Tgcd) && Platform::Tgcd.disc());
    // Its pad has no L2 / R2: they stay Fast Forward and Rewind.
    assert_eq!(game_controls(104, Platform::Tgcd == Platform::Psx), 0);
    assert!(!crate::controls::console_buttons("tgcd").iter().any(|b| b.name == "L2"));
    // Its in-game Shader row redraws the game, as the PlayStation's does.
    for platform in Platform::ALL {
        if let Some(key) = crate::settings::Settings::home_shader_key(platform) {
            assert!(game_look_key(key), "{platform:?}");
        }
    }
    let mut settings = crate::settings::Settings::default();
    assert!(settings.change(73, true));
    assert_eq!(settings.shader_tgcd, crate::settings::Shader::ZfastCrt);
    assert_eq!(settings.shader_psx, crate::settings::Shader::Off, "its own shader");
}

#[test]
fn neo_geo_pages_follow_the_turbografx_cd_pattern() {
    // One core: Screen Size, Shader, Bezel (where the screen leaves room),
    // the BIOS System and Region, Frame Blending, Controls.
    assert_eq!(Engine::system_page_rows(Platform::NeoGeo), vec![120, 124, 90, 157, 158, 126, 125]);
    assert_eq!(Engine::system_page_keys(Platform::NeoGeo), vec![SCREEN_SIZE_KEY, 103, 105, 106, 107, 104, usize::MAX]);
    assert_eq!(Engine::screen_keys(Platform::NeoGeo), &[SCREEN_SIZE_KEY, 103, 105]);
    let at = SYSTEM_ORDER.iter().position(|p| *p == Platform::NeoGeo).unwrap();
    assert_eq!(MENU_TEXT[SYSTEM_TITLES[at]], "Neo Geo");
    assert_eq!(SETTING_VALUE_NAMES[core_value(Core::Geolith)], "Geolith");
    assert!(Core::single(Platform::NeoGeo) && !Platform::NeoGeo.disc());
    assert_eq!(Engine::system_key(Platform::NeoGeo), "neogeo");
    assert!(game_look_key(103));
    let mut settings = crate::settings::Settings::default();
    assert!(settings.change(103, true));
    assert_eq!(settings.shader_neogeo, crate::settings::Shader::ZfastCrt);
    assert_eq!(settings.shader_tgcd, crate::settings::Shader::Off, "its own shader");
    assert!(settings.change(104, true));
    assert_ne!(settings.blending_for(Platform::NeoGeo), settings.blending_for(Platform::Tgcd));
}

#[test]
fn game_errors_name_the_step_that_failed() {
    assert!(game_error_text("rom: ROM exceeds 64 MiB").contains("game file"));
    assert!(game_error_text("saves: Permission denied").contains("save folder"));
    assert!(game_error_text("core: boom").contains("ROM and core"));
    assert!(game_error_text("Shared save selection cancelled").contains("ROM and core"));
}

#[test]
fn black_frame_insertion_needs_twice_the_games_rate() {
    // 60fps at 120Hz: one lit, one dark; at 240Hz up to three dark.
    assert_eq!(bfi_refreshes(120.0, 60.0988), Some(2));
    assert_eq!(bfi_refreshes(240.0, 59.73), Some(4));
    // A 60Hz panel, or a PAL game on a 120Hz one: no BFI.
    assert_eq!(bfi_refreshes(60.0, 60.0988), None);
    assert_eq!(bfi_refreshes(120.0, 50.0), None);
    let mut s = crate::settings::Settings::default();
    assert!(!s.bfi_for(Platform::Snes), "off by default");
    s.set_bfi_for(Platform::Snes, true);
    assert!(s.bfi_for(Platform::Snes) && !s.bfi_for(Platform::Nes));
    assert_eq!(s.bfi_plan(2), (1.0, 0.0, 1));
    s.bfi_boost = 150; s.bfi_dark = 20; s.bfi_frames = 3;
    assert_eq!(s.bfi_plan(2), (1.5, 0.2, 1));
    assert_eq!(s.bfi_plan(4), (1.5, 0.2, 3));
}

#[test]
fn oled_black_names_its_own_value() {
    assert_eq!(SETTING_VALUE_NAMES[OLED_BLACK_VALUE], "OLED Black");
}

#[test]
fn motion_games_get_a_sensitivity_row() {
    assert_eq!(MENU_TEXT[SENSITIVITY_TEXT], "Sensitivity");
    // The row's value is the number 1 to 10.
    for level in crate::emulation::MOTION_MIN..=crate::emulation::MOTION_MAX {
        assert_eq!(SETTING_VALUE_NAMES[54 + usize::from(level)], level.to_string());
    }
}

#[test]
fn start_pictures_come_back_from_their_cache() {
    let dir = std::env::temp_dir().join(format!("slot-start-cache-{}", std::process::id()));
    let cache = crate::cart_disk_cache::DiskCache::at(dir.clone());
    let job = StartJob::Bezel(false);
    let scale = slot_ui::density::scale();
    let StartPicture::Texture(made, w, h) = job.make_cached(Some(&cache), scale) else { panic!("a bezel is a texture") };
    assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 1, "kept on disk");
    let StartPicture::Texture(cached, cw, ch) = job.make_cached(Some(&cache), scale) else { panic!() };
    assert_eq!((cw, ch), (w, h));
    assert!(cached == made, "the cached picture is the one made");
    // A shadow is quick to make and never cached.
    assert!(StartJob::Shadow(None).cache_key(scale).is_none());
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn black_frame_insertion_on_sets_native_frame_pacing() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.settings.responsive_loop = true;
    engine.force_native_pacing();
    assert!(!engine.settings.responsive_loop, "BFI needs Native frame pacing");
}

#[test]
fn one_core_systems_open_the_select_menu_too() {
    use slot_store::{Core, Platform};
    for platform in [Platform::Psx, Platform::Tgcd] {
        assert!(Core::single(platform));
        let mut picker = crate::core_picker::CorePicker::open_between(
            Core::primary_for(platform), Core::primary_for(platform),
            Core::alternate_for(platform), 0);
        picker.start(0);
        // Its one core can't move: a nudge is refused, A keeps it.
        assert_eq!(picker.press(crate::core_picker::Press::Right, 1000),
            crate::core_picker::Outcome::Refused);
        assert_eq!(picker.press(crate::core_picker::Press::Keep, 2000),
            crate::core_picker::Outcome::Write(Core::primary_for(platform)));
    }
}

#[test]
fn orientation_is_an_interface_setting() {
    use crate::settings::Orientation;
    assert!(INTERFACE_ROWS.iter().any(|&row| MENU_TEXT[row] == "Orientation"));
    assert_eq!(MENU_TEXT[*INTERFACE_ROWS.last().unwrap()], "Screen Timeout");
    assert_eq!(SETTING_VALUE_NAMES[TIMEOUT_VALUE], "1 MIN");
    assert_eq!(SETTING_VALUE_NAMES[TIMEOUT_VALUE + 4], "30 MIN");
    assert_eq!(SETTING_VALUE_NAMES[ORIENTATION_VALUE], "LANDSCAPE");
    assert_eq!(SETTING_VALUE_NAMES[ORIENTATION_VALUE + 2], "FOLLOW DEVICE");
    let mut s = crate::settings::Settings::default();
    assert_eq!(s.orientation, Orientation::Landscape);
    s.change(91, true);
    assert_eq!(s.orientation, Orientation::Portrait);
    assert_eq!(serde_json::to_value(&s).unwrap()["orientation"], "portrait",
        "the Android side reads this name");
    s.change(91, false);
    s.change(91, false);
    assert_eq!(s.orientation, Orientation::Device);
}

#[test]
fn playstation_pad_and_cards_are_emulation_settings() {
    use crate::settings::PsxCard;
    let rows: Vec<&str> = EMULATION_ROWS.iter().map(|&r| MENU_TEXT[r]).collect();
    for row in ["PS1 Controller", "PS1 Vibration", "PS1 Memory Card 1", "PS1 Memory Card 2"] {
        assert!(rows.contains(&row), "{row} is in Emulation");
    }
    assert_eq!(SETTING_VALUE_NAMES[PSX_VALUE], "DUALSHOCK");
    assert_eq!(SETTING_VALUE_NAMES[PSX_VALUE + 4], "PER DISC");
    let mut s = crate::settings::Settings::default();
    assert!(s.psx_dualshock && s.psx_vibration);
    assert_eq!((s.psx_card1, s.psx_card2), (PsxCard::PerGame, PsxCard::Off));
    s.change(92, true);
    assert!(!s.psx_dualshock);
    s.change(94, true);
    assert_eq!(s.psx_card1, PsxCard::Shared);
    s.change(95, false);
    assert_eq!(s.psx_card2, PsxCard::PerDisc, "card 2 has no Per Game");
    s.change(95, true);
    assert_eq!(s.psx_card2, PsxCard::Off);
    // The core leaves the slots empty unless both are set explicitly.
    let options = crate::game::psx_pad_options(crate::game::PsxPad {
        dualshock: true, vibration: false, card1: PsxCard::PerGame.option(), card2: PsxCard::Off.option(),
    });
    assert!(options.contains(&("pcsx_rearmed_memcard1", "libretro")));
    assert!(options.contains(&("pcsx_rearmed_memcard2", "none")));
    assert!(options.contains(&("pcsx_rearmed_vibration", "disabled")));
    assert!(options.contains(&("slot_port1_device", "517")), "RETRO_DEVICE_SUBCLASS(ANALOG, 1)");
}

#[test]
fn curvature_is_a_setting_with_six_levels() {
    use crate::settings::Settings;
    assert_eq!(MENU_TEXT[CURVE_ROW], "Curvature");
    let names = ["OFF", "FAINT", "VERY LIGHT", "LIGHT", "MEDIUM", "STRONG"];
    let mut s = Settings::default();
    assert_eq!(s.curve(), 0.0, "flat unless asked");
    // Forward: every state in order, then wraps.
    let mut seen = vec![];
    for _ in 0..6 {
        seen.push(SETTING_VALUE_NAMES[curve_face(s.curvature)]);
        assert!(s.change(CURVE_KEY, true));
    }
    assert_eq!(seen, names);
    assert_eq!(s.curvature, 0, "wrapped to Off");
    // Backward visits them in reverse and wraps.
    let mut back = vec![];
    for _ in 0..6 {
        assert!(s.change(CURVE_KEY, false));
        back.push(SETTING_VALUE_NAMES[curve_face(s.curvature)]);
    }
    let mut rev = names.to_vec();
    rev.reverse();
    assert_eq!(back, rev);
    assert_eq!(s.curvature, 0);
    // The amounts strictly increase along the cycle; Medium is crt-pi's barrel.
    let amounts: Vec<f32> = Settings::CURVE_CYCLE.iter()
        .map(|&l| Settings { curvature: l, ..Settings::default() }.curve()).collect();
    assert!(amounts.windows(2).all(|w| w[0] < w[1]), "{amounts:?}");
    assert_eq!(amounts, [0.0, 0.2, 0.35, 0.5, 1.0, 1.6]);
    // Every level has a name, and the old saved values keep theirs.
    for l in 0..6u8 { assert!(curve_face(l) < SETTING_VALUE_NAMES.len()); }
    assert_eq!(SETTING_VALUE_NAMES[curve_face(1)], "LIGHT");
    assert_eq!(SETTING_VALUE_NAMES[curve_face(2)], "MEDIUM");
    assert_eq!(SETTING_VALUE_NAMES[curve_face(3)], "STRONG");
    // Out-of-range values are safe.
    let bad = Settings { curvature: 200, ..Settings::default() };
    assert_eq!(bad.curve(), 0.0);
    assert_eq!(SETTING_VALUE_NAMES[curve_face(200)], "OFF");
    assert_eq!(Settings::curve_step(200, true), 5);
}

#[test]
fn a_saved_curvature_loads_with_its_old_name_and_bad_values_clamp() {
    use crate::settings::Settings;
    let dir = std::env::temp_dir().join(format!("slot-curv-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    for (saved, name) in [(1, "LIGHT"), (2, "MEDIUM"), (3, "STRONG"), (4, "VERY LIGHT"), (5, "FAINT"), (9, "OFF")] {
        std::fs::write(dir.join("slot-konkr-settings.json"), format!(r#"{{"curvature":{saved}}}"#)).unwrap();
        let s = Settings::load(&dir);
        assert_eq!(SETTING_VALUE_NAMES[curve_face(s.curvature)], name, "saved {saved}");
    }
    std::fs::remove_dir_all(&dir).unwrap();
}

#[test]
fn settings_pages_place_the_bar_by_their_own_row_count() {
    // The Emulation page grew from 3 rows to 7 while the bar still counted
    // 3, so it sat between rows (KONKR, 2026-11-27).
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.overlay = ShelfOverlay::EmulationSettings { row: 6 };
    assert_eq!(engine.menu_cursor(), (8, 6, EMULATION_ROWS.len()));
    engine.overlay = ShelfOverlay::InterfaceSettings { row: 0 };
    assert_eq!(engine.menu_cursor().2, INTERFACE_ROWS.len());
    assert_eq!(EMULATION_ROWS.len(), EMULATION_KEYS.len());
    assert_eq!(INTERFACE_ROWS.len(), INTERFACE_KEYS.len());
}

#[test]
fn library_redo_all_labels_asks_android() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    assert_eq!(MENU_TEXT[LIBRARY_ROWS[5]], "Redo All Labels");
    engine.overlay = ShelfOverlay::Library { row: 4 };
    press(&mut engine, 20);
    assert_eq!(engine.overlay, ShelfOverlay::Library { row: 5 });
    assert_eq!(engine.menu_cursor(), (2, 5, LIBRARY_ROWS.len()));
    UI_ACTION.lock().unwrap().clear();
    press(&mut engine, 96);
    assert!(UI_ACTION.lock().unwrap().contains(&50), "Android asks: keep his picks or not");
    assert_eq!(engine.overlay, ShelfOverlay::None);
}

#[test]
fn settings_reset_to_fresh_install_asks_android() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    assert_eq!(MENU_TEXT[*SETTINGS_ROWS.last().unwrap()], "Reset to Fresh Install");
    engine.overlay = ShelfOverlay::Settings { row: 5 };
    engine.handle(Input::Key(20, true));
    engine.handle(Input::Key(20, false));
    assert_eq!(engine.overlay, ShelfOverlay::Settings { row: 6 });
    assert_eq!(engine.menu_cursor(), (4, 6, SETTINGS_ROWS.len()));
    UI_ACTION.lock().unwrap().clear();
    engine.handle(Input::Key(96, true));
    engine.handle(Input::Key(96, false));
    assert!(UI_ACTION.lock().unwrap().contains(&51), "Android asks before resetting");
    assert_eq!(engine.overlay, ShelfOverlay::None);
}

#[test]
fn the_first_pad_pressed_plays_when_android_lists_no_built_in_controls() {
    // Upstream's rule (the Thor / Odin 3 own pad listed as an "Xbox
    // controller"). The fork's auto-return to the built-in controls and its
    // in-game Port 1 takeover were dropped in 3.0.13: Port 1 stays put.
    use crate::controls::{Device, BUILTIN};
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.controls = Default::default();
    let xbox = Device { id: 5, name: "Xbox Wireless Controller".into(), fp: "xbox-fp".into(), sticks: true, cz: false };
    engine.controllers_changed(vec![xbox.clone()]);
    engine.pad_key(5, 96, true, false);
    engine.pad_key(5, 96, false, false);
    assert_eq!(engine.controls.on_port(0), Some("xbox-fp"), "the first pad pressed plays");
    let own = Device { id: 7, name: "gpio-keys".into(), fp: BUILTIN.into(), sticks: false, cz: false };
    engine.controllers_changed(vec![own, xbox]);
    assert_eq!(engine.controls.on_port(0), Some("xbox-fp"), "no automatic return");
}

#[test]
fn a_pad_pressed_on_the_shelf_follows_but_not_on_the_controls_pages() {
    use crate::controls::{Device, BUILTIN};
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.controls = Default::default();
    let own = Device { id: 7, name: "gpio-keys".into(), fp: BUILTIN.into(), sticks: false, cz: false };
    let pad = Device { id: 5, name: "Pad".into(), fp: "pad-fp".into(), sticks: true, cz: false };
    engine.controllers_changed(vec![own, pad]);
    assert_eq!(engine.controls.on_port(0), Some(BUILTIN), "a controller-list change never follows");
    // Settings > Controls (and a port's page): Port 2 is set up from the
    // Port 2 pad, so its presses move nobody.
    engine.controls.assign(1, "pad-fp");
    for overlay in [ShelfOverlay::ControlsSettings { row: 0 },
                    ShelfOverlay::ControlsPort { port: 1, row: 0 },
                    ShelfOverlay::Hotkeys { row: 0 }] {
        assert!(super::controls_ui::controls_page(&overlay));
        engine.overlay = overlay;
        engine.pad_key(5, 20, true, false);
        engine.pad_key(5, 20, false, false);
        assert_eq!(engine.controls.on_port(0), Some(BUILTIN), "no follow on {overlay:?}");
        assert_eq!(engine.controls.on_port(1), Some("pad-fp"));
    }
    // The shelf: the pad takes Port 1, the handheld's own swaps to Port 2.
    engine.overlay = ShelfOverlay::None;
    assert!(engine.game.is_none() && !super::controls_ui::controls_page(&engine.overlay));
    engine.pad_key(5, 20, true, false);
    engine.pad_key(5, 20, false, false);
    assert_eq!(engine.controls.on_port(0), Some("pad-fp"), "a shelf press follows");
    assert_eq!(engine.controls.on_port(1), Some(BUILTIN), "the old Port 1 owner keeps a port");
}

#[test]
fn one_handheld_listed_twice_does_not_swap_port_one_on_every_menu_press() {
    // The Thor's own pad as an "Xbox" controller plus its gpio keys.
    use crate::controls::{Device, BUILTIN, FOLLOW_COOLDOWN_MS};
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.controls = Default::default();
    let xbox = Device { id: 5, name: "Xbox Wireless Controller".into(), fp: "xbox-fp".into(), sticks: true, cz: false };
    let own = Device { id: 7, name: "gpio-keys".into(), fp: BUILTIN.into(), sticks: false, cz: false };
    engine.controllers_changed(vec![own, xbox]);
    let press = |engine: &mut Engine, device: i32| {
        engine.pad_key(device, 20, true, false);
        engine.pad_key(device, 20, false, false);
    };
    press(&mut engine, 5);
    assert_eq!(engine.controls.on_port(0), Some("xbox-fp"));
    let rev = engine.controls_rev;
    for _ in 0..3 {
        press(&mut engine, 7);
        press(&mut engine, 5);
    }
    assert_eq!(engine.controls.on_port(0), Some("xbox-fp"), "no flip-flop within 3 s");
    assert_eq!(engine.controls.on_port(1), Some(BUILTIN));
    assert_eq!(engine.controls_rev, rev, "nothing saved on those presses");
    // A fake clock: 3 s with no press from Port 1's controller.
    let later = std::time::Duration::from_millis(FOLLOW_COOLDOWN_MS + 1);
    engine.born = engine.born.checked_sub(later).expect("monotonic clock has room");
    press(&mut engine, 7);
    assert_eq!(engine.controls.on_port(0), Some(BUILTIN), "after 3 s the handheld's own keys follow");
    assert_eq!(engine.controls.on_port(1), Some("xbox-fp"));
}

#[test]
fn the_slot_button_from_an_unlisted_device_never_takes_port_one() {
    // The Thor in Xbox mode: its pad is listed as an Xbox controller and the
    // slot. key comes from gpio keys (unlisted here, so the built-in identity).
    use crate::controls::{Device, BUILTIN, FOLLOW_COOLDOWN_MS, MODE};
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.controls = Default::default();
    let xbox = Device { id: 5, name: "Xbox Wireless Controller".into(), fp: "xbox-fp".into(), sticks: true, cz: false };
    engine.controllers_changed(vec![xbox]);
    engine.controls.assign(0, "xbox-fp");
    // More than 3 s with no press from Port 1's controller.
    let later = std::time::Duration::from_millis(FOLLOW_COOLDOWN_MS + 1);
    engine.born = engine.born.checked_sub(later).expect("monotonic clock has room");
    engine.pad_key(99, MODE, true, false);
    engine.pad_key(99, MODE, false, false);
    assert_eq!(engine.controls.on_port(0), Some("xbox-fp"), "the slot. button never moves Port 1");
    assert_ne!(engine.controls.port_of(BUILTIN), Some(0));
}

#[test]
fn a_port_two_press_during_the_cartridge_insert_hold_does_not_take_port_one() {
    use crate::controls::{Device, BUILTIN};
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.controls = Default::default();
    let own = Device { id: 7, name: "gpio-keys".into(), fp: BUILTIN.into(), sticks: false, cz: false };
    let pad = Device { id: 5, name: "Pad".into(), fp: "pad-fp".into(), sticks: true, cz: false };
    engine.controllers_changed(vec![own, pad]);
    engine.controls.assign(1, "pad-fp");
    assert!(engine.game.is_none());
    // The cart is going in: no game session yet.
    engine.inserted = true;
    engine.awaiting_game = true;
    engine.pad_key(5, 20, true, false);
    engine.pad_key(5, 20, false, false);
    assert_eq!(engine.controls.on_port(0), Some(BUILTIN), "no follow while a game is being inserted");
    assert_eq!(engine.controls.on_port(1), Some("pad-fp"));
}

#[test]
fn shader_settings_open_from_a_home_consoles_shader_row() {
    use crate::lcd_params::{LcdPage, LcdSettings};
    use crate::settings::Shader;
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let key = |engine: &mut Engine, code: i32| {
        engine.handle(Input::Key(code, true));
        engine.handle(Input::Key(code, false));
    };
    let draws = |engine: &Engine| {
        let mut out = Vec::new();
        engine.draw_overlay(&mut out);
        out.len()
    };
    let platform = Platform::Md;
    let row = Engine::system_page_keys(platform).iter().position(|k| *k == 49).unwrap();
    engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row };
    // A shader without settings: A still changes the shader, as before.
    engine.settings.shader_md = Shader::ZfastCrt;
    key(&mut engine, 96);
    assert_ne!(engine.settings.shader_md, Shader::ZfastCrt);
    assert_eq!(engine.overlay, ShelfOverlay::ScreenSystemSettings { platform, row });
    // crt-1tap: A opens SHADER SETTINGS, two pages and Reset.
    engine.settings.shader_md = Shader::Crt1tap;
    key(&mut engine, 96);
    let from = LcdFrom::Systems { platform, row };
    assert_eq!(engine.overlay, ShelfOverlay::LcdEffect { from, page: None, row: 0 });
    assert_eq!(engine.settings.shader_md, Shader::Crt1tap, "A opens, it does not switch");
    assert_eq!(engine.menu_cursor().2, LcdPage::SCAN.len() + 1, "the bar counts the drawn rows");
    assert!(draws(&engine) > 0);
    // crt-1tap & crt-2tap, Vertical Smoothing: 1.00 -> 1.05.
    key(&mut engine, 20);
    key(&mut engine, 96);
    assert_eq!(engine.overlay, ShelfOverlay::LcdEffect { from, page: Some(LcdPage::Ntap), row: 0 });
    for _ in 0..4 { key(&mut engine, 20); }
    key(&mut engine, 22);
    assert_eq!(engine.settings.lcd_params.v_smooth, 105);
    assert!(engine.lcd_dirty_since.is_some(), "saved once the edits settle");
    // B back onto the page's own row of this list.
    key(&mut engine, 97);
    assert_eq!(engine.overlay, ShelfOverlay::LcdEffect { from, page: None, row: 1 });
    // Reset to Defaults resets these, not the LCD Effect's.
    engine.settings.lcd_params.transparency = 33;
    key(&mut engine, 20);
    key(&mut engine, 96);
    assert_eq!(engine.settings.lcd_params.v_smooth, LcdSettings::default().v_smooth);
    assert_eq!(engine.settings.lcd_params.transparency, 33);
}

#[test]
fn every_parameter_list_and_page_counts_the_rows_it_draws() {
    use crate::lcd_params::LcdPage;
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let mut ids = std::collections::HashSet::new();
    for platform in [Platform::Gbc, Platform::Md] {
        let from = LcdFrom::Systems { platform, row: 0 };
        let pages = engine.lcd_pages(from);
        engine.overlay = ShelfOverlay::LcdEffect { from, page: None, row: 0 };
        let (id, _, count) = engine.menu_cursor();
        assert_eq!(count, pages.len() + 1, "{platform:?}: each page, then Reset");
        assert!(ids.insert(id));
        for &page in pages {
            engine.overlay = ShelfOverlay::LcdEffect { from, page: Some(page), row: 0 };
            let (id, _, count) = engine.menu_cursor();
            assert_eq!(count, page.fields().len(), "{page:?}");
            assert!(count <= engine.lcd_value_faces.len(), "{page:?}: a face per row");
            assert!(ids.insert(id), "{page:?}: its own cursor id");
        }
    }
    // None of them is another page's id (Black Frames is 42).
    engine.overlay = ShelfOverlay::PauseBfiSettings { row: 0 };
    assert!(!ids.contains(&engine.menu_cursor().0));
}

#[test]
fn a_select_tap_reaches_the_game_as_long_as_it_was_held() {
    use std::time::Duration;
    // A quick tap: at least 6 frames (100 ms), not the old 3.
    assert_eq!(super::select_tap_frames_for(Duration::from_millis(20)), 6);
    // A longer press keeps its length; half a second at most.
    assert_eq!(super::select_tap_frames_for(Duration::from_millis(200)), 12);
    assert_eq!(super::select_tap_frames_for(Duration::from_secs(3)), 30);
}

#[test]
fn a_held_select_reaches_the_game_live_once_no_hotkey_came() {
    use std::time::{Duration, Instant};
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    // Just pressed: still waiting to see if a hotkey follows.
    engine.select_down_at = Some(Instant::now());
    engine.select_tap_held = Instant::now();
    engine.select_goes_live();
    assert!(engine.buttons & ButtonMask::SELECT == 0);
    // Held past the window: the game's, for as long as it stays down.
    engine.select_tap_held = Instant::now() - Duration::from_millis(100);
    engine.select_goes_live();
    assert!(engine.buttons & ButtonMask::SELECT != 0);
    assert!(engine.select_forwarded, "its release is a plain release, not a tap");
    // A hotkey within the window keeps it from the game.
    engine.buttons &= !ButtonMask::SELECT;
    engine.select_forwarded = false;
    engine.select_chorded = true;
    engine.select_goes_live();
    assert!(engine.buttons & ButtonMask::SELECT == 0);
}


#[test]
fn neo_geo_pocket_and_wonderswan_pages() {
    use crate::settings::*;
    let kpa = (960, 640);
    // The Neo Geo Pocket picks Beetle NeoPop or RACE; Screen Size, Shader,
    // Bezel (slot.'s own overlays), LCD Effect, Frame Blending, Language.
    let rows = |platform| {
        let mut rows = Engine::system_rows_on(platform, kpa).to_vec();
        rows.extend(Engine::look_rows(platform).0);
        rows.extend(Engine::extra_rows(platform).0);
        rows
    };
    let keys = |platform| {
        let mut keys = Engine::system_keys_on(platform, kpa).to_vec();
        keys.extend(Engine::look_rows(platform).1);
        keys.extend(Engine::extra_rows(platform).1);
        keys
    };
    assert_eq!(rows(Platform::Ngp), vec![118, 120, 124, 90, 131, 126, LANGUAGE_TEXT]);
    assert_eq!(keys(Platform::Ngp), vec![CORE_NGP_KEY, SCREEN_SIZE_KEY, SHADER_NGP_KEY,
        BEZEL_NGP_KEY, LCD_EFFECT_NGP_KEY, BLENDING_NGP_KEY, NGP_LANGUAGE_KEY]);
    // The WonderSwan has one core: no Default Core row. Its Bezel row is
    // there on 3:2 for the upright games' bars.
    assert_eq!(rows(Platform::Ws), vec![120, 124, 90, 131, 126, WS_PALETTE_TEXT, LANGUAGE_TEXT, AUDIO_FILTER_TEXT]);
    assert_eq!(keys(Platform::Ws), vec![SCREEN_SIZE_KEY, SHADER_WS_KEY, BEZEL_WS_KEY, LCD_EFFECT_WS_KEY,
        BLENDING_WS_KEY, WS_PALETTE_KEY, WS_LANGUAGE_KEY, WS_AUDIO_FILTER_KEY]);
    assert_eq!(Engine::screen_keys_on(Platform::Ws, kpa), &[SCREEN_SIZE_KEY, SHADER_WS_KEY, BEZEL_WS_KEY]);
    assert_eq!(Engine::screen_rows_on(Platform::Ngp, kpa), &[120, 124, 90]);
    // A square screen: the Neo Geo Pocket fills it, no Bezel row.
    assert_eq!(Engine::system_keys_on(Platform::Ngp, (720, 720)),
        &[CORE_NGP_KEY, SCREEN_SIZE_KEY, SHADER_NGP_KEY]);
    assert_eq!(Engine::system_rows_on(Platform::Ngp, (720, 720)), &[118, 120, 124]);
    for (platform, title) in [(Platform::Ngp, "Neo Geo Pocket"), (Platform::Ws, "WonderSwan")] {
        let at = SYSTEM_ORDER.iter().position(|p| *p == platform).unwrap();
        assert_eq!(MENU_TEXT[SYSTEM_TITLES[at]], title);
        assert_eq!(Engine::system_key(platform), if platform == Platform::Ngp { "ngp" } else { "ws" });
    }
    assert_eq!(Engine::core_key_platform(CORE_NGP_KEY), Some(Platform::Ngp));
    assert_eq!(SETTING_VALUE_NAMES[core_value(Core::Neopop)], "Beetle NeoPop");
    assert_eq!(SETTING_VALUE_NAMES[core_value(Core::Race)], "RACE");
    assert_eq!(SETTING_VALUE_NAMES[core_value(Core::BeetleCygne)], "Beetle WonderSwan");
    assert!(game_look_key(SHADER_WS_KEY) && game_look_key(LCD_EFFECT_NGP_KEY) && lcd_key(LCD_EFFECT_WS_KEY));
    assert!(!game_look_key(WS_PALETTE_KEY));
    // Every value the new rows show has a face.
    let s = Settings::default();
    let profile = crate::emulation::EmulationProfile::from_settings(&s);
    let cores = Platform::ALL.map(Core::default_for);
    for key in keys(Platform::Ngp).into_iter().chain(keys(Platform::Ws)) {
        let face = setting_face(key, &s, &s, &profile, Platform::Ws, VideoMode::Aspect, &cores);
        assert!(face.is_some_and(|f| f < SETTING_VALUE_NAMES.len()), "key {key}");
    }
    assert_eq!(SETTING_VALUE_NAMES[setting_face(WS_PALETTE_KEY, &s, &s, &profile, Platform::Ws,
        VideoMode::Aspect, &cores).unwrap()], "GRAYSCALE");
    assert_eq!(SETTING_VALUE_NAMES[setting_face(NGP_LANGUAGE_KEY, &s, &s, &profile, Platform::Ngp,
        VideoMode::Aspect, &cores).unwrap()], "ENGLISH");
    for key in [BEZEL_NGP_KEY, BEZEL_WS_KEY] {
        assert_eq!(SETTING_VALUE_NAMES[setting_face(key, &s, &s, &profile, Platform::Ngp,
            VideoMode::Aspect, &cores).unwrap()], "AUTO");
    }
    // The WonderSwan's 75.47 Hz takes the core's 60 Hz mode on a 60 Hz
    // panel, not on one that shows every frame (151 Hz).
    assert!(crate::runtime::handheld_core_60hz_for_display(75.47, 60.0));
    assert!(!crate::runtime::handheld_core_60hz_for_display(75.47, 150.94));
    assert!(crate::runtime::handheld_core_60hz_for_display(75.47, 0.0));
}

fn library_row_texts(rows: &[usize]) -> Vec<&'static str> {
    rows.iter().map(|&row| MENU_TEXT[row]).collect()
}

/// UI_ACTION is one queue for the process and tests run side by side: a test
/// that clears or reads it holds this for its whole length.
pub(super) fn lock_ui_actions() -> std::sync::MutexGuard<'static, ()> {
    static LOCK: Mutex<()> = Mutex::new(());
    LOCK.lock().unwrap_or_else(|e| e.into_inner())
}

/// Presses A on one row and returns what Android was asked to do.
fn library_a(engine: &mut Engine, overlay: ShelfOverlay) -> Vec<i32> {
    engine.overlay = overlay;
    UI_ACTION.lock().unwrap().clear();
    press(engine, 96);
    library_actions()
}

/// What waits for Android, without what other tests' engines may push.
fn library_actions() -> Vec<i32> {
    const LIBRARY: [i32; 16] = [1, 2, 4, 5, 6, 17, 50, 55, 56, 57, 59, 61, 62, 63, SET_UP_ACTION, SYNC_NOW_ACTION];
    UI_ACTION.lock().unwrap().iter().copied().filter(|a| LIBRARY.contains(a)).collect()
}

#[test]
fn library_pages_have_their_rows() {
    assert_eq!(library_row_texts(&LIBRARY_ROWS), ["Refresh Library", "ROM Folder",
        "BIOS Folder", "Saves", "ROM Sync", "Redo All Labels", "Set Up From Server"]);
    assert_eq!(library_row_texts(&SAVES_ROWS), ["Cloud Saves", "Export Saves", "Import Saves",
        "Save Folder", "Save State Folder", "Share Core Saves", "Clean Up Save Names"]);
    assert_eq!(library_row_texts(&ROM_SYNC_ROWS),
        ["Sync Settings", "Server Library", "Clean Up ROMs"]);
    assert_eq!(MENU_TEXT[SAVES_HEADING], "SAVES");
    assert_eq!(MENU_TEXT[ROM_SYNC_HEADING], "ROM SYNC");
    assert_eq!(MENU_TEXT[LIBRARY_ROWS[LIBRARY_SAVES_ROW]], "Saves");
    assert_eq!(MENU_TEXT[LIBRARY_ROWS[LIBRARY_ROM_SYNC_ROW]], "ROM Sync");
    assert_eq!(MENU_TEXT[SAVES_ROWS[SAVES_SHARE_ROW]], "Share Core Saves");
}

#[test]
fn every_library_row_sends_its_old_ui_action() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    for (row, action) in [(0, 2), (1, 1), (2, 4), (5, 50), (6, SET_UP_ACTION)] {
        assert_eq!(library_a(&mut engine, ShelfOverlay::Library { row }), [action]);
        assert_eq!(engine.overlay, ShelfOverlay::None);
    }
    for (row, action) in [(0, 57), (1, 55), (2, 56), (3, 5), (4, 6), (6, 59)] {
        assert_eq!(library_a(&mut engine, ShelfOverlay::LibrarySaves { row }), [action]);
        assert_eq!(engine.overlay, ShelfOverlay::None);
    }
    for (row, action) in [(0, 61), (1, 62), (2, 63)] {
        assert_eq!(library_a(&mut engine, ShelfOverlay::LibraryRomSync { row }), [action]);
        assert_eq!(engine.overlay, ShelfOverlay::None);
    }
}

#[test]
fn library_sub_pages_open_at_the_top_and_b_returns_to_their_row() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    for (row, page) in [(LIBRARY_SAVES_ROW, ShelfOverlay::LibrarySaves { row: 0 }),
        (LIBRARY_ROM_SYNC_ROW, ShelfOverlay::LibraryRomSync { row: 0 })] {
        assert!(library_a(&mut engine, ShelfOverlay::Library { row }).is_empty());
        assert_eq!(engine.overlay, page);
        press(&mut engine, 20);
        press(&mut engine, 97);
        assert_eq!(engine.overlay, ShelfOverlay::Library { row });
        // Select closes the whole menu, as on the Library page.
        engine.overlay = page;
        press(&mut engine, 108);
        assert_eq!(engine.overlay, ShelfOverlay::None);
    }
    engine.overlay = ShelfOverlay::Library { row: LIBRARY_SAVES_ROW };
    press(&mut engine, 97);
    assert_eq!(engine.overlay, ShelfOverlay::Menu { row: 0 });
}

#[test]
fn library_pages_wrap_up_and_down() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let pages: [(fn(usize) -> ShelfOverlay, u8, usize); 3] = [
        (|row| ShelfOverlay::Library { row }, 2, 7),
        (|row| ShelfOverlay::LibrarySaves { row }, 44, 7),
        (|row| ShelfOverlay::LibraryRomSync { row }, 45, 3),
    ];
    for (page, kind, rows) in pages {
        engine.overlay = page(0);
        press(&mut engine, 19);
        assert_eq!(engine.overlay, page(rows - 1));
        assert_eq!(engine.menu_cursor(), (kind, rows - 1, rows));
        press(&mut engine, 20);
        assert_eq!(engine.overlay, page(0));
    }
}

#[test]
fn share_core_saves_toggles_in_place_and_only_it_shows_the_change_legend() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let share = ShelfOverlay::LibrarySaves { row: SAVES_SHARE_ROW };
    for code in [21, 22, 96] {
        engine.overlay = share;
        UI_ACTION.lock().unwrap().clear();
        press(&mut engine, code);
        assert_eq!(library_actions(), [17]);
        assert_eq!(engine.overlay, share);
    }
    // Left and right do nothing on the other rows.
    UI_ACTION.lock().unwrap().clear();
    engine.overlay = ShelfOverlay::LibrarySaves { row: 0 };
    press(&mut engine, 21);
    press(&mut engine, 22);
    assert!(library_actions().is_empty());

    let change = engine.settings_hints.iter().map(|hint| hint.0).collect::<Vec<_>>();
    let select = engine.menu_hints.iter().map(|hint| hint.0).collect::<Vec<_>>();
    assert_ne!(change, select);
    let mut check = |overlay: ShelfOverlay| {
        engine.overlay = overlay;
        let mut out = Vec::new();
        engine.draw_overlay(&mut out);
        let drawn = |tex| out.iter().any(|d| matches!(d, Draw::Tex { tex: t, .. } if *t == tex));
        let changes = overlay == share;
        assert_eq!(change.iter().all(|&t| drawn(t)), changes, "{overlay:?}");
        assert_eq!(select.iter().all(|&t| drawn(t)), !changes, "{overlay:?}");
        // The ON / OFF value is on the Saves page only.
        let value = drawn(engine.setting_values[4].0) || drawn(engine.setting_values[5].0);
        assert_eq!(value, matches!(overlay, ShelfOverlay::LibrarySaves { .. }), "{overlay:?}");
    };
    for row in 0..LIBRARY_ROWS.len() { check(ShelfOverlay::Library { row }); }
    for row in 0..SAVES_ROWS.len() { check(ShelfOverlay::LibrarySaves { row }); }
    for row in 0..ROM_SYNC_ROWS.len() { check(ShelfOverlay::LibraryRomSync { row }); }
}

#[test]
fn menu_text_keeps_its_old_indices() {
    // The table is addressed by index: entries are appended, never moved.
    const OLD: [&str; 182] = [
        "MENU", "Library", "Cart Studio", "RetroAchievements", "A Select     B Back", "LIBRARY",
        "Choose ROM Folder", "Choose Save Folder", "Choose Save State Folder", "Refresh Library",
        "RetroArch core folders", "CART STUDIO", "A: Open Cart Studio", "RETROACHIEVEMENTS",
        "A: RA account / sign in", "SELECT CORE", "mGBA", "gpSP", "A Confirm     B Back",
        "GAME MENU", "Resume", "Save and Eject", "Save States", "A Select     B Back",
        "Choose BIOS Folder", "Settings", "SETTINGS", "Fast Forward", "Fast Forward Sound",
        "Color Correction", "Rumble", "About", "SCREEN", "GAMEPLAY", "GBA Shader",
        "GB / GBC Shader", "GB Palette", "Rewind", "X/Y Buttons", "Auto Save on Eject", "", "", "",
        "Import Wallpaper", "", "Delete Wallpaper", "", "", "Apps", "Emulation", "EMULATION",
        "Show Stats", "Frame pacing", "STANDARD", "RESPONSIVE", "Run-Ahead", "GAME EMULATION",
        "Reset to global", "Status Bar", "STATUS BAR", "Wi-Fi", "Bluetooth", "App Integrations",
        "Wi-Fi Icon", "Bluetooth Icon", "App Icons", "Multiplayer", "End Link", "", "", "", "", "",
        "", "", "", "", "", "Eject to play solo", "Share Core Saves", "", "Interface", "INTERFACE",
        "Wallpaper", "Wallpaper Tint", "Theme", "Recents", "Game Titles", "GBC Shader", "GB Shader",
        "Bezel", "Game Boy Advance", "Game Boy Color", "Game Boy", "SOFTWARE UPDATE",
        "Check for Updates", "Release Notes", "Download & Install", "Automatic Checks",
        "Up to date", "New update available", "Checking for updates", "Downloading update",
        "Unable to check", "OFF", "ON", "Update available", "SOFTWARE UPDATE  >",
        "INSTALLED VERSION", "AVAILABLE VERSION", "Install Update", "UP TO DATE", "CHECKING...",
        "CHECK FAILED", "DOWNLOADING...", "AVAILABLE", "Time Format", "SYSTEMS", "Default Core",
        "Sun", "Screen Size", "NES", "Super Nintendo", "Mega Drive", "Shader", "Controls",
        "Frame Blending", "Clock & Battery", "Icons", "Wi-Fi & Bluetooth", "Apps", "LCD Effect",
        "Dither Blending", "Shelf", "Cheats", "PlayStation", "TurboGrafx-CD", "Change Disc",
        "Black Frames", "BLACK FRAMES", "Brightness", "Dark Level", "Dark Frames", "Sensitivity",
        "Orientation", "PS1 Controller", "PS1 Vibration", "PS1 Memory Card 1", "PS1 Memory Card 2",
        "Curvature", "Redo All Labels", "Reset to Fresh Install", "Rewind Style",
        "Lower Screen (Thor)", "Screen Timeout", "Neo Geo", "Band Colour", "System", "Region",
        "Next Disk Side", "Switch Disk", "Debug Log", "Save Log", "Clear Log", "Previous Versions",
        "Neo Geo Pocket", "WonderSwan", "Language", "Palette", "Audio Filter", "Export Saves",
        "Import Saves", "Save Backups", "Cloud Saves", "Clean Up Save Names", "ROM Sync",
        "Server Library", "Clean Up ROMs", "SAVE FAILED", "Retry", "Cancel", "Eject Without Saving",
    ];
    assert_eq!(&MENU_TEXT[..182], &OLD[..]);
}

#[test]
fn pause_menu_offers_save_backups_in_solo_rows_only() {
    for no_cheats in [false, true] {
        let rows = pause_rows_for(false, false, no_cheats);
        let at = rows.iter().position(|r| *r == PauseRow::SaveBackups).expect("solo has it");
        assert_eq!(rows[at + 1], PauseRow::Settings, "just before Settings");
        assert_eq!(pause_row_text(PauseRow::SaveBackups, false), 172);
        assert_eq!(MENU_TEXT[172], "Save Backups");
    }
    assert!(!pause_rows_for(true, false, false).contains(&PauseRow::SaveBackups));
    assert!(!pause_rows_for(false, true, false).contains(&PauseRow::SaveBackups));
    for (linked, relaunch, no_cheats) in [(false, false, false), (false, false, true),
        (true, false, false), (false, true, false)] {
        let rows = pause_rows_for(linked, relaunch, no_cheats);
        let eject = rows.iter().position(|r| *r == PauseRow::SaveEject).unwrap();
        NO_CHEATS.store(no_cheats, Ordering::Release);
        assert!(game_menu_ejects(eject, linked, relaunch));
    }
    NO_CHEATS.store(false, Ordering::Release);
}

#[test]
fn y_on_the_select_menu_opens_save_backups_for_slot_managed_carts_only() {
    let _actions = lock_ui_actions();
    use slot_store::Core;
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let cart = |platform, uri: &str| Cart {
        platform, stem: "Game".into(), title: "Game".into(),
        code: String::new(), rom: PathBuf::from(uri), label: None, shell: None, battery: false, copy_folder: None,
    };
    let open = |engine: &mut Engine| {
        engine.picker = Some(crate::core_picker::CorePicker::open_between(
            Core::default_for(engine.shelves[0].carts[0].platform),
            Core::primary_for(engine.shelves[0].carts[0].platform),
            Core::alternate_for(engine.shelves[0].carts[0].platform), 0));
        engine.overlay = ShelfOverlay::Core;
    };
    engine.active = 0;
    engine.shelves[0].index = 0;
    engine.shelves[0].carts = vec![cart(Platform::Gba, "content://roms/doc/Game.gba")];
    open(&mut engine);
    SAVE_MENU.lock().unwrap().take();
    UI_ACTION.lock().unwrap().clear();
    engine.handle(Input::Key(100, true));
    engine.handle(Input::Key(100, false));
    let payload = SAVE_MENU.lock().unwrap().take().expect("payload set");
    let json: serde_json::Value = serde_json::from_str(&payload).unwrap();
    assert_eq!(json["uri"], "content://roms/doc/Game.gba");
    assert_eq!(json["platform"], Platform::Gba.name());
    assert_eq!(json["playing"], false);
    assert!(json["core"].as_str().is_some_and(|c| !c.is_empty()));
    assert!(json["file"].is_string());
    assert!(UI_ACTION.lock().unwrap().contains(&58));

    // A launcher shelf (PSP) keeps no slot-managed saves: Y does nothing.
    engine.shelves[0].carts = vec![cart(Platform::Psp, "content://roms/doc/Game.iso")];
    open(&mut engine);
    SAVE_MENU.lock().unwrap().take();
    UI_ACTION.lock().unwrap().clear();
    engine.handle(Input::Key(100, true));
    engine.handle(Input::Key(100, false));
    assert!(SAVE_MENU.lock().unwrap().is_none());
    assert!(!UI_ACTION.lock().unwrap().contains(&58));
}

#[test]
fn only_the_eject_event_says_exited() {
    let exited: serde_json::Value =
        serde_json::from_str(&save_sync_event("content://x", "mgba", "", true)).unwrap();
    assert_eq!(exited["exited"], true);
    assert_eq!(exited["uri"], "content://x");
    assert_eq!(exited["core"], "mgba");
    assert_eq!(exited["mirrored_core"], "");
    let paused: serde_json::Value =
        serde_json::from_str(&save_sync_event("content://x", "mgba", "gpsp", false)).unwrap();
    assert!(paused.get("exited").is_none());
    assert_eq!(paused["mirrored_core"], "gpsp");
}

// ---- koko Custom shader (personal builds) ----

const KOKO_FIXTURE: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/../slot-gfx/tests/fixtures/koko-mini");

/// Runs `f` with the three-preset fixture bundle installed as the koko
/// root, alone (the root, KOKO_AVAILABLE and the message are process-wide).
fn with_koko_fixture<R>(f: impl FnOnce() -> R) -> R {
    let _guard = crate::settings::tests::KOKO_FLAG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let before = koko_root();
    assert!(set_koko_root(Some(PathBuf::from(KOKO_FIXTURE))), "the fixture lists presets");
    while notify::take().is_some() {}
    let out = f();
    set_koko_root(before);
    out
}
/// The newest notice's text ("title", or "title / hint"), dropping the rest.
fn last_message() -> Option<String> {
    let wire = std::iter::from_fn(notify::take).last()?;
    let fields: Vec<&str> = wire.split('\u{1f}').collect();
    Some(if fields[3].is_empty() { fields[2].into() } else { format!("{} / {}", fields[2], fields[3]) })
}
fn press(engine: &mut Engine, code: i32) {
    engine.handle(Input::Key(code, true));
    engine.handle(Input::Key(code, false));
}
fn koko_engine(platform: Platform) -> Engine {
    let mut engine = Engine::new(0, None).unwrap();
    engine.active = 0;
    engine.shelves[0].carts = vec![Cart {
        platform, stem: "Test".into(), title: "Test".into(),
        code: String::new(), rom: PathBuf::new(), label: None, shell: None, battery: false, copy_folder: None,
    }];
    engine.shelves[0].index = 0;
    engine
}

#[test]
fn custom_shader_shows_custom() {
    use crate::settings::Shader;
    assert_eq!(SETTING_VALUE_NAMES[26], "Custom");
    let cores = Platform::ALL.map(Core::default_for);
    for (platform, key) in [(Platform::Snes, 48), (Platform::Nes, 47), (Platform::Md, 49),
        (Platform::Psx, 70), (Platform::Tgcd, 73), (Platform::NeoGeo, 103)] {
        let mut s = crate::settings::Settings::default();
        s.set_shader_for(platform, Shader::Custom);
        let profile = EmulationProfile::from_settings(&s);
        let face = setting_face(key, &s, &s, &profile, platform, VideoMode::Aspect, &cores).unwrap();
        assert_eq!(SETTING_VALUE_NAMES[face], "Custom", "{platform:?}");
    }
}

#[test]
fn l1_r1_on_a_custom_shader_row_cycles_koko_presets() {
    use crate::settings::Shader;
    with_koko_fixture(|| {
        let _surface = slot_gfx::TestEgl::new();
        let mut engine = koko_engine(Platform::Snes);
        engine.settings.set_shader_for(Platform::Snes, Shader::Custom);
        let ids = || -> Vec<String> {
            slot_gfx::koko_presets(std::path::Path::new(KOKO_FIXTURE)).unwrap().into_iter().map(|p| p.id).collect()
        };
        let ids = ids();
        assert!(ids.len() >= 3);
        // Settings > Systems > Super Nintendo, on its Shader row.
        let platform = Platform::Snes;
        let row = Engine::system_page_keys(platform).iter().position(|k| *k == 48).unwrap();
        engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row };
        let size_before = engine.video_mode;
        // R1 (103): the next preset, with its position in the message.
        press(&mut engine, 103);
        assert_eq!(engine.settings.koko_preset_for(platform), Some(ids[1].as_str()));
        assert_eq!(last_message().as_deref(), Some(&*format!("Custom: koko Bare (2/{})", ids.len())));
        press(&mut engine, 103);
        assert_eq!(engine.settings.koko_preset_for(platform), Some(ids[2].as_str()));
        // Wraps both ways.
        press(&mut engine, 103);
        assert_eq!(engine.settings.koko_preset_for(platform), Some(ids[0].as_str()));
        press(&mut engine, 102);
        assert_eq!(engine.settings.koko_preset_for(platform), Some(ids[ids.len() - 1].as_str()));
        assert_eq!(engine.video_mode, size_before, "L1 / R1 did not touch the screen size");
        assert_eq!(engine.settings.shader_for(Platform::Snes), Shader::Custom);
    });
}

#[test]
fn l1_r1_elsewhere_still_steps_screen_size() {
    use crate::settings::Shader;
    with_koko_fixture(|| {
        let _surface = slot_gfx::TestEgl::new();
        let mut engine = koko_engine(Platform::Snes);
        engine.settings.set_shader_for(Platform::Snes, Shader::Custom);
        let platform = Platform::Snes;
        // A Custom shader, but a row that is not the Shader row: no cycling.
        let keys = Engine::system_page_keys(platform);
        let other = keys.iter().position(|k| *k != 48 && *k != usize::MAX).unwrap();
        engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row: other };
        press(&mut engine, 103);
        assert_eq!(engine.settings.koko_preset_for(platform), None);
        // A Shader row that is not Custom: no cycling either.
        engine.settings.set_shader_for(Platform::Snes, Shader::ZfastCrt);
        let row = keys.iter().position(|k| *k == 48).unwrap();
        engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row };
        press(&mut engine, 103);
        press(&mut engine, 102);
        assert_eq!(engine.settings.koko_preset_for(platform), None);
        assert_eq!(engine.settings.shader_for(Platform::Snes), Shader::ZfastCrt);
        // The pause Screen page on a non-Custom shader: L1 / R1 never cycle
        // koko presets (they size the picture there, as before).
        engine.overlay = ShelfOverlay::PauseScreenSettings { row: 0 };
        press(&mut engine, 103);
        press(&mut engine, 102);
        assert_eq!(engine.settings.koko_preset_for(platform), None);
    });
}

#[test]
fn select_shortcut_on_custom_sets_a_message_not_a_toast() {
    use crate::settings::Shader;
    with_koko_fixture(|| {
        let _surface = slot_gfx::TestEgl::new();
        let mut engine = koko_engine(Platform::Snes);
        engine.settings.set_shader_for(Platform::Snes, Shader::XbrLv2);
        let now = engine.born.elapsed().as_millis() as u64;
        engine.shortcut(96);
        assert_eq!(engine.settings.shader_for(Platform::Snes), Shader::Custom);
        assert_eq!(last_message().as_deref(), Some("Custom: koko Light"));
        assert!(!engine.hud.toast_visible(now + 1), "Custom has no toast");
        // Off the end it is a toast again.
        engine.shortcut(96);
        assert_eq!(engine.settings.shader_snes, Shader::Off);
        assert!(engine.hud.toast_visible(engine.born.elapsed().as_millis() as u64));
    });
}

#[test]
fn the_default_preset_sits_between_a_systems_pick_and_tv_ntsc() {
    with_koko_fixture(|| {
        let _surface = slot_gfx::TestEgl::new();
        let mut engine = koko_engine(Platform::Snes);
        engine.koko_refresh();
        let ids: Vec<String> = engine.koko_list.iter().map(|p| p.id.clone()).collect();
        // No pick, no default, no TV NTSC in the fixture: the first.
        assert_eq!(engine.koko_index(Platform::Snes), 0);
        // TV NTSC when the bundle has it.
        engine.koko_list[2].id = KOKO_DEFAULT_PRESET.into();
        assert_eq!(engine.koko_index(Platform::Snes), 2);
        // The player's default beats it.
        engine.settings.koko_default = Some(ids[1].clone());
        assert_eq!(engine.koko_index(Platform::Snes), 1);
        // A system's own pick beats the default.
        engine.settings.set_koko_preset_for(Platform::Snes, &ids[0]);
        assert_eq!(engine.koko_index(Platform::Snes), 0);
        assert_eq!(engine.koko_index(Platform::Md), 1);
        // Ids the bundle no longer has fall through.
        engine.settings.set_koko_preset_for(Platform::Snes, "gone");
        assert_eq!(engine.koko_index(Platform::Snes), 1);
        engine.settings.koko_default = Some("gone".into());
        assert_eq!(engine.koko_index(Platform::Snes), 2);
    });
}

#[test]
fn y_on_a_custom_shader_row_sets_the_default_for_systems_without_a_pick() {
    use crate::settings::Shader;
    with_koko_fixture(|| {
        let _surface = slot_gfx::TestEgl::new();
        let mut engine = koko_engine(Platform::Snes);
        engine.settings.set_shader_for(Platform::Snes, Shader::Custom);
        engine.koko_refresh();
        let ids: Vec<String> = engine.koko_list.iter().map(|p| p.id.clone()).collect();
        let platform = Platform::Snes;
        engine.settings.set_koko_preset_for(platform, &ids[1]);
        engine.settings.set_koko_preset_for(Platform::Nes, &ids[2]);
        let keys = Engine::system_page_keys(platform);
        // Y on another row does nothing.
        let other = keys.iter().position(|k| *k != 48 && *k != usize::MAX).unwrap();
        engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row: other };
        press(&mut engine, 100);
        assert_eq!(engine.settings.koko_default, None);
        let row = keys.iter().position(|k| *k == 48).unwrap();
        engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row };
        press(&mut engine, 100);
        assert_eq!(engine.settings.koko_default.as_deref(), Some(ids[1].as_str()));
        assert_eq!(last_message().as_deref(), Some("Default Custom preset / koko Bare"));
        assert_eq!(engine.settings.koko_preset_for(Platform::Nes), Some(ids[2].as_str()));
        assert_eq!(engine.koko_index(Platform::Md), 1);
        // A Shader row that is not Custom: nothing.
        engine.settings.koko_default = None;
        engine.settings.set_shader_for(Platform::Snes, Shader::ZfastCrt);
        press(&mut engine, 100);
        assert_eq!(engine.settings.koko_default, None);
    });
}

#[test]
fn y_as_part_of_a_hotkey_does_not_set_the_custom_default_in_game() {
    use crate::settings::Shader;
    with_koko_fixture(|| {
        let _surface = slot_gfx::TestEgl::new();
        let dir = tempfile::tempdir().unwrap();
        let mut engine = koko_engine(Platform::Snes);
        engine.game = Some(crate::game::runahead_tests::plain_session(dir.path()));
        engine.settings.set_shader_for(Platform::Snes, Shader::Custom);
        let row = (0..engine.pause_screen_page_rows().len())
            .find(|&row| engine.pause_screen_page_key(row).is_some_and(is_home_shader_key)).unwrap();
        engine.overlay = ShelfOverlay::PauseScreenSettings { row };
        // Y is the Hotkey Button: pressing it only starts a hotkey.
        assert!(engine.controls.hotkeys.set_button(100));
        press(&mut engine, 100);
        assert_eq!(engine.settings.koko_default, None);
        // SELECT is, and Y is pressed while it is held for a hotkey that is not Screen's.
        assert!(engine.controls.hotkeys.set_button(109));
        engine.controls.hotkeys.set(crate::controls::Action::Screen,
            crate::controls::Combo { modifier: true, key: 108 }).unwrap();
        engine.handle(Input::Key(109, true));
        press(&mut engine, 100);
        engine.handle(Input::Key(109, false));
        assert_eq!(engine.settings.koko_default, None);
        // On its own it does what the legend says.
        press(&mut engine, 100);
        assert!(engine.settings.koko_default.is_some());
        engine.game = None;
    });
}

#[test]
fn the_shader_row_names_the_custom_preset() {
    use crate::settings::Shader;
    with_koko_fixture(|| {
        let _surface = slot_gfx::TestEgl::new();
        let mut engine = koko_engine(Platform::Snes);
        let platform = Platform::Snes;
        engine.settings.set_shader_for(platform, Shader::Custom);
        engine.prepare_koko_faces();
        let row = Engine::system_page_keys(platform).iter().position(|k| *k == 48).unwrap();
        engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row };
        let text = |engine: &Engine| engine.setting_value_text(48);
        // Nothing picked: the default preset's name.
        assert_eq!(text(&engine).as_deref(), Some("Custom: LIGHT"));
        assert_eq!(engine.value_face(48), Some(engine.koko_faces[0]));
        // A stored preset.
        let second = engine.koko_list[1].id.clone();
        engine.settings.set_koko_preset_for(platform, &second);
        assert_eq!(text(&engine).as_deref(), Some("Custom: BARE"));
        // Cycling updates it at once.
        press(&mut engine, 103);
        assert_eq!(text(&engine).as_deref(), Some("Custom: MINI (NO FEEDBACK)"));
        assert_eq!(engine.value_face(48), Some(engine.koko_faces[2]));
        // A Shader that isn't Custom keeps its static face.
        engine.settings.set_shader_for(platform, Shader::ZfastCrt);
        assert_eq!(text(&engine), None);
        assert_eq!(engine.value_face(48), Some(engine.setting_values[90]));
        // Without a bundle there is no dynamic text.
        engine.settings.set_shader_for(platform, Shader::Custom);
        set_koko_root(None);
        engine.prepare_koko_faces();
        assert_eq!(text(&engine), None);
        assert!(!engine.koko_faces.iter().any(|f| engine.value_face(48) == Some(*f)));
    });
}

#[test]
fn a_long_preset_name_is_shortened_with_an_ellipsis() {
    let long = "Custom: SLOTMASK (NO LAST FEEDBACK)".to_string();
    let full = quick_value_face(&long, true).w;
    assert_eq!(fit_value_text(long.clone(), full), long);
    let short = fit_value_text(long.clone(), full / 2);
    assert!(short.ends_with('…') && short.starts_with("Custom: "), "{short}");
    assert!(quick_value_face(&short, true).w <= full / 2);
}

fn picker_test_cart(platform: Platform, uri: &str, label: Option<PathBuf>) -> Cart {
    Cart {
        platform, stem: "Game".into(), title: "Game".into(), code: String::new(),
        rom: PathBuf::from(uri), label, shell: None, battery: false, copy_folder: None,
    }
}

fn open_picker_on(engine: &mut Engine, cart: Cart) {
    use slot_store::Core;
    engine.active = 0;
    engine.shelves[0].index = 0;
    engine.shelves[0].carts = vec![cart];
    let platform = engine.shelves[0].carts[0].platform;
    engine.picker = Some(crate::core_picker::CorePicker::open_between(
        Core::default_for(platform), Core::primary_for(platform), Core::alternate_for(platform), 0));
    engine.overlay = ShelfOverlay::Core;
}

#[test]
fn r1_on_the_select_menu_asks_android_to_rescrape_the_selected_games_label() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    open_picker_on(&mut engine, picker_test_cart(Platform::Snes, "content://roms/doc/Game.sfc", None));
    RESCRAPE_REQUEST.lock().unwrap().take();
    UI_ACTION.lock().unwrap().clear();
    engine.handle(Input::Key(103, true));
    engine.handle(Input::Key(103, false));
    let payload = RESCRAPE_REQUEST.lock().unwrap().take().expect("payload set");
    let json: serde_json::Value = serde_json::from_str(&payload).unwrap();
    assert_eq!(json["uri"], "content://roms/doc/Game.sfc");
    // Kotlin's Systems name, which AutoCartLabels.rescrapeOne takes.
    assert_eq!(json["platform"], "SNES");
    assert!(UI_ACTION.lock().unwrap().contains(&RESCRAPE_LABEL_ACTION));
    // The menu stays open (the toast tells the outcome).
    assert!(matches!(engine.overlay, ShelfOverlay::Core));

    // A launcher shelf's game has a label too: R1 applies there as well.
    open_picker_on(&mut engine, picker_test_cart(Platform::Psp, "content://roms/doc/Game.iso", None));
    UI_ACTION.lock().unwrap().clear();
    engine.handle(Input::Key(103, true));
    let json: serde_json::Value = serde_json::from_str(
        &RESCRAPE_REQUEST.lock().unwrap().take().expect("payload set")).unwrap();
    assert_eq!(json["platform"], "PSP");
    assert!(UI_ACTION.lock().unwrap().contains(&RESCRAPE_LABEL_ACTION));
}

#[test]
fn l1_on_the_select_menu_asks_android_to_delete_the_selected_game() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    // Launcher shelves (PSP) have files to delete as well.
    for (platform, uri, shelf) in [
        (Platform::Snes, "content://roms/doc/Game.sfc", "SNES"),
        (Platform::Psp, "content://roms/doc/Game.iso", "PSP"),
    ] {
        open_picker_on(&mut engine, picker_test_cart(platform, uri, None));
        DELETE_ROM_REQUEST.lock().unwrap().take();
        UI_ACTION.lock().unwrap().clear();
        engine.handle(Input::Key(102, true));
        engine.handle(Input::Key(102, false));
        let payload = DELETE_ROM_REQUEST.lock().unwrap().take().expect("payload set");
        let json: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(json["uri"], uri);
        assert_eq!(json["platform"], shelf);
        assert_eq!(UI_ACTION.lock().unwrap().iter().filter(|a| **a == DELETE_ROM_ACTION).count(), 1);
        // The menu goes away, and a second press while it does asks nothing.
        assert!(engine.picker.as_ref().unwrap().closing());
        DELETE_ROM_REQUEST.lock().unwrap().take();
        UI_ACTION.lock().unwrap().clear();
        engine.handle(Input::Key(102, true));
        engine.handle(Input::Key(102, false));
        assert!(DELETE_ROM_REQUEST.lock().unwrap().is_none());
        assert!(UI_ACTION.lock().unwrap().is_empty());
        // Rust deletes nothing: the cart is still there.
        assert_eq!(engine.shelves[0].carts.len(), 1);
    }
}

#[test]
fn l1_on_the_shelf_still_changes_the_system() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.active = 1;
    engine.shelves[0].carts = vec![picker_test_cart(Platform::Gba, "content://roms/doc/A.gba", None)];
    engine.shelves[1].carts = vec![picker_test_cart(Platform::Gbc, "content://roms/doc/B.gbc", None)];
    DELETE_ROM_REQUEST.lock().unwrap().take();
    UI_ACTION.lock().unwrap().clear();
    engine.handle(Input::Key(102, true));
    engine.handle(Input::Key(102, false));
    assert_eq!(engine.active, 0);
    assert!(DELETE_ROM_REQUEST.lock().unwrap().is_none());
    assert!(!UI_ACTION.lock().unwrap().contains(&DELETE_ROM_ACTION));
}

#[test]
fn the_x_hint_shows_whether_the_file_name_band_is_on() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let dir = std::env::temp_dir().join(format!("slot-xhint-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let label = dir.join("0123456789abcdef.png");
    open_picker_on(&mut engine, picker_test_cart(Platform::Gba, "content://roms/doc/Game.gba",
        Some(label.clone())));
    engine.refresh_picker_hints();
    let off = engine.core_legend_extra[0].1;
    assert_eq!(off, picker_extra_hints(false)[0].w);
    std::fs::write(label.with_extension("title"), b"").unwrap();
    engine.refresh_picker_hints();
    let on = engine.core_legend_extra[0].1;
    assert_eq!(on, picker_extra_hints(true)[0].w);
    assert_ne!(on, off, "On and Off read differently");
    std::fs::remove_dir_all(&dir).ok();
}

#[test]
fn a_new_label_marks_the_carts_face_stale_and_drops_its_queued_render() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    let uri = "content://roms/doc/Late.gba";
    engine.shelves[0] = Shelf::new(vec![
        picker_test_cart(Platform::Gba, uri, None),
        picker_test_cart(Platform::Gba, "content://roms/doc/Other.gba", None),
    ]);
    // Cart 0 has a drawn face; cart 1 only a render waiting on the workers.
    let face = slot_ui::CartFace { rgba: vec![255; 4], w: 1, h: 1 };
    let tex = engine.gpu.create_face(&face);
    engine.shelves[0].set_face(0, tex);
    engine.cart_render.request((0, 1), &engine.shelves[0].carts[1].clone(), false);
    engine.cart_render.request((0, 0), &engine.shelves[0].carts[0].clone(), false);
    assert!(engine.cart_render.queued((0, 0)));
    engine.handle(Input::LabelChanged { uri: uri.into() });
    assert!(engine.stale_faces.contains(&(0, 0)), "its drawn face is redrawn in place");
    assert!(!engine.stale_faces.contains(&(0, 1)));
    assert!(!engine.cart_render.queued((0, 0)), "an in-flight or queued render of the old state is dropped");
    assert!(engine.cart_render.queued((0, 1)), "other carts are untouched");
    // A cart with no drawn face is not marked: the next render reads the file.
    engine.handle(Input::LabelChanged { uri: "content://roms/doc/Other.gba".into() });
    assert!(!engine.stale_faces.contains(&(0, 1)));
    assert!(!engine.cart_render.queued((0, 1)));
    // An unknown cart is ignored.
    engine.handle(Input::LabelChanged { uri: "content://nope".into() });
}

#[test]
fn a_rack_shift_keeps_every_stale_face_flag() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.stale_faces = [(RECENTS_RACK, 2), (RECENTS_RACK, 3), (0, 3), (RECENTS_RACK, 7)].into_iter().collect();
    // Two carts moved down one place, one left the rack.
    engine.rekey_rack_visuals(RECENTS_RACK, &[(2, 3), (3, 4)]);
    let want: std::collections::HashSet<_> = [(RECENTS_RACK, 3), (RECENTS_RACK, 4), (0, 3)].into_iter().collect();
    assert_eq!(engine.stale_faces, want);
}

/// The engine sends the table's sentence (TOASTS.md section 7).
#[test]
fn refusals_reach_the_notice_queue() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    while notify::take().is_some() {}
    engine.change_disk(false);
    assert_eq!(notify::take(), Some(text::change_disk().wire()));
    engine.change_disc();
    assert_eq!(notify::take(), Some(text::change_disc().wire()));
    assert_eq!(notify::take(), None);
}

// ---- Shader Settings (runtime/koko_page.rs) ----

/// The fixture bundle with three of the page's parameters added; the "bare"
/// preset sets Saturation itself.
fn koko_page_bundle(dir: &Path) {
    let fixture = Path::new(KOKO_FIXTURE);
    fn copy(from: &Path, to: &Path) {
        std::fs::create_dir_all(to).unwrap();
        for entry in std::fs::read_dir(from).unwrap() {
            let entry = entry.unwrap();
            let target = to.join(entry.file_name());
            if entry.path().is_dir() { copy(&entry.path(), &target); }
            else { std::fs::copy(entry.path(), target).unwrap(); }
        }
    }
    copy(fixture, dir);
    let path = dir.join("manifest.json");
    let mut manifest: serde_json::Value =
        serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    let list = manifest["parameters"].as_array_mut().unwrap();
    for (id, default, min, max, step) in [("SATURATION", 1.0, 0.0, 2.0, 0.1),
        ("TEMPERATURE", 6500.0, 3000.0, 14000.0, 50.0), ("DO_VIGNETTE", 0.0, 0.0, 1.0, 1.0)] {
        list.push(serde_json::json!({"id": id, "label": "koko's own words",
            "default": default, "min": min, "max": max, "step": step}));
    }
    for preset in manifest["presets"].as_array_mut().unwrap() {
        if preset["id"] == "bare" { preset["params"]["SATURATION"] = serde_json::json!(0.9); }
    }
    std::fs::write(path, serde_json::to_vec(&manifest).unwrap()).unwrap();
}

/// A Super Nintendo cart on Custom "bare" with that bundle installed.
fn with_koko_page(f: impl FnOnce(&mut Engine)) {
    use crate::settings::Shader;
    with_koko_fixture(|| {
        let bundle = tempfile::tempdir().unwrap();
        koko_page_bundle(bundle.path());
        assert!(set_koko_root(Some(bundle.path().to_path_buf())));
        let _surface = slot_gfx::TestEgl::new();
        let mut engine = koko_engine(Platform::Snes);
        engine.settings.set_shader_for(Platform::Snes, Shader::Custom);
        engine.settings.set_koko_preset_for(Platform::Snes, "bare");
        engine.prepare_koko_faces();
        f(&mut engine);
        engine.game = None;
    });
}

fn draw_count(engine: &Engine) -> usize {
    let mut out = Vec::new();
    engine.draw_overlay(&mut out);
    out.len()
}

fn spec_params(engine: &Engine) -> Vec<(String, f32)> {
    // What apply_koko hands the chain runner.
    let mut params = engine.settings.koko_curve_params();
    params.extend(engine.game_settings().koko_page_params(engine.current_cart_platform()));
    params
}

#[test]
fn systems_shader_settings_edit_the_systems_values() {
    with_koko_page(|engine| {
        let platform = Platform::Snes;
        let rows = engine.shown_system_rows(platform);
        assert_eq!(last_row_text(&rows), "Shader Settings");
        let row = rows.len() - 1;
        engine.overlay = ShelfOverlay::ScreenSystemSettings { platform, row };
        assert_eq!(engine.menu_cursor().2, rows.len());
        assert!(draw_count(engine) > 0);
        // Left and right do nothing on the row, A opens the page.
        press(engine, 22);
        press(engine, 96);
        let from = LcdFrom::Systems { platform, row };
        assert_eq!(engine.overlay, ShelfOverlay::KokoPage { from, row: 0, confirm: None });
        // Only what the bundle has, in the page's order, then Reset.
        assert_eq!(engine.koko_page_texts(from), ["Preset", "Preset", "Preset"]);
        assert_eq!(engine.menu_cursor(), (70, 0, 4));
        assert!(draw_count(engine) > 0);
        // Vignette: the default is 0, one step is 1, left of it the preset.
        press(engine, 22);
        assert_eq!(engine.koko_page_texts(from)[0], "1");
        press(engine, 21);
        assert_eq!(engine.koko_page_texts(from)[0], "Preset");
        assert!(engine.settings.koko_params.is_empty(), "back on the preset removes the entry");
        // Temperature steps by the manifest's 50.
        press(engine, 20);
        press(engine, 21);
        assert_eq!(engine.koko_page_texts(from)[1], "6450");
        // Saturation starts from the preset's own 0.9.
        press(engine, 20);
        press(engine, 22);
        assert_eq!(engine.koko_page_texts(from)[2], "1.0");
        engine.settings.koko_curve = 1;
        assert_eq!(spec_params(engine), [("DO_CURVATURE".to_string(), 0.0),
            ("TEMPERATURE".to_string(), 6450.0), ("SATURATION".to_string(), 1.0)]);
        // Reset asks, on Cancel.
        press(engine, 20);
        press(engine, 96);
        assert_eq!(engine.overlay, ShelfOverlay::KokoPage { from, row: 3, confirm: Some(0) });
        assert_eq!(engine.menu_cursor(), (71, 0, 2));
        assert!(draw_count(engine) > 0);
        press(engine, 96);
        assert_eq!(engine.koko_page_texts(from)[2], "1.0", "Cancel keeps them");
        press(engine, 96);
        press(engine, 20);
        press(engine, 96);
        assert_eq!(engine.koko_page_texts(from), ["Preset", "Preset", "Preset"]);
        assert!(engine.settings.koko_params.is_empty());
        press(engine, 97);
        assert_eq!(engine.overlay, ShelfOverlay::ScreenSystemSettings { platform, row });
    });
}

fn last_row_text(rows: &[usize]) -> &'static str {
    let at = *rows.last().unwrap();
    MENU_TEXT.iter().copied().chain(lcd_texts()).nth(at).unwrap()
}

#[test]
fn the_paused_games_shader_settings_are_its_own() {
    with_koko_page(|engine| {
        let dir = tempfile::tempdir().unwrap();
        engine.game = Some(crate::game::runahead_tests::plain_session(dir.path()));
        engine.settings.set_koko_param(Platform::Snes, "SATURATION", Some(1.5));
        let rows = engine.pause_screen_page_rows();
        let row = (0..rows.len()).find(|&r| engine.pause_screen_page_key(r) == Some(KOKO_PAGE_KEY))
            .unwrap();
        // Right below Curvature.
        assert_eq!(rows[row - 1], CURVE_ROW);
        assert_eq!(engine.pause_screen_page_key(row - 1), Some(crate::settings::KOKO_CURVE_KEY));
        assert_eq!(engine.pause_screen_page_key(rows.len()), None);
        engine.overlay = ShelfOverlay::PauseScreenSettings { row };
        assert!(draw_count(engine) > 0);
        press(engine, 96);
        let from = LcdFrom::Pause { row };
        assert_eq!(engine.koko_page_texts(from), ["Preset", "Preset", "1.5"]);
        press(engine, 19);
        press(engine, 19);
        assert_eq!(engine.menu_cursor(), (70, 2, 4));
        press(engine, 22);
        assert_eq!(engine.koko_page_texts(from)[2], "1.6");
        assert_eq!(engine.settings.koko_page_params(Platform::Snes),
            [("SATURATION".to_string(), 1.5)], "the system's is not touched");
        assert_eq!(spec_params(engine), [("SATURATION".to_string(), 1.6)]);
        // Held Y shows the row alone over the game.
        engine.handle(Input::Key(100, true));
        assert!(engine.lcd_preview);
        assert!(draw_count(engine) > 0);
        engine.handle(Input::Key(100, false));
        assert!(!engine.lcd_preview);
        // Reset: the preset's own, whatever the system has.
        press(engine, 20);
        press(engine, 96);
        press(engine, 20);
        press(engine, 96);
        assert_eq!(engine.koko_page_texts(from), ["Preset", "Preset", "Preset"]);
        assert!(spec_params(engine).is_empty());
        assert_eq!(engine.settings.koko_page_params(Platform::Snes).len(), 1);
        press(engine, 97);
        assert_eq!(engine.overlay, ShelfOverlay::PauseScreenSettings { row });
    });
}

#[test]
fn shader_settings_need_custom_and_a_bundle_with_its_parameters() {
    use crate::settings::Shader;
    let has_row = |engine: &Engine| {
        engine.shown_system_keys(Platform::Snes).contains(&KOKO_PAGE_KEY)
    };
    with_koko_page(|engine| {
        assert!(has_row(engine));
        engine.settings.set_shader_for(Platform::Snes, Shader::ZfastCrt);
        assert!(!has_row(engine));
        engine.settings.set_shader_for(Platform::Snes, Shader::Custom);
        // The plain fixture has none of the page's parameters.
        set_koko_root(Some(PathBuf::from(KOKO_FIXTURE)));
        engine.prepare_koko_faces();
        assert!(!has_row(engine));
        // No bundle (the public build): no row anywhere.
        set_koko_root(None);
        engine.prepare_koko_faces();
        assert!(!has_row(engine));
        let dir = tempfile::tempdir().unwrap();
        engine.game = Some(crate::game::runahead_tests::plain_session(dir.path()));
        assert!((0..engine.pause_screen_page_rows().len())
            .all(|r| engine.pause_screen_page_key(r) != Some(KOKO_PAGE_KEY)));
    });
}

#[test]
fn the_menu_has_sync_now_second_and_scrolls_to_about() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    assert_eq!(MAIN_MENU_ROWS.map(|i| MENU_TEXT[i]),
        ["Library", "Sync Now", "Cart Studio", "RetroAchievements", "Apps", "Keep Screen On", "Settings", "About"]);
    engine.overlay = ShelfOverlay::Menu { row: 0 };
    press(&mut engine, 19);
    assert_eq!(engine.overlay, ShelfOverlay::Menu { row: 7 });
    assert_eq!(engine.menu_cursor(), (1, 7, 8));
    press(&mut engine, 20);
    press(&mut engine, 20);
    UI_ACTION.lock().unwrap().clear();
    press(&mut engine, 96);
    assert_eq!(library_actions(), [SYNC_NOW_ACTION]);
    assert_eq!(engine.overlay, ShelfOverlay::None);
}

#[test]
fn keep_screen_on_toggles_from_the_menu_and_closes_it() {
    let _actions = lock_ui_actions();
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    KEEP_SCREEN_ON.store(false, Ordering::Release);
    for expected in [true, false] {
        engine.overlay = ShelfOverlay::Menu { row: KEEP_SCREEN_ROW };
        press(&mut engine, 96);
        assert_eq!(KEEP_SCREEN_ON.load(Ordering::Acquire), expected);
        assert_eq!(engine.overlay, ShelfOverlay::None);
    }
}

#[test]
fn b_from_settings_and_about_returns_to_their_menu_rows() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    for (row, page) in [(6, ShelfOverlay::Settings { row: 0 }), (7, ShelfOverlay::About { row: 0 })] {
        engine.overlay = ShelfOverlay::Menu { row };
        press(&mut engine, 96);
        assert_eq!(engine.overlay, page);
        press(&mut engine, 97);
        assert_eq!(engine.overlay, ShelfOverlay::Menu { row });
    }
}

#[test]
fn the_update_mark_is_drawn_only_while_about_is_on_screen() {
    let _surface = slot_gfx::TestEgl::new();
    let mut engine = Engine::new(0, None).unwrap();
    engine.update_status = 1;
    let mark = engine.menu_textures[106].0;
    for row in 0..MAIN_MENU_ROWS.len() {
        engine.overlay = ShelfOverlay::Menu { row };
        let mut out = Vec::new();
        engine.draw_overlay(&mut out);
        let drawn = out.iter().any(|d| matches!(d, Draw::Tex { tex, .. } if *tex == mark));
        assert_eq!(drawn, row >= 4, "row {row}");
    }
}
