use slot_store::Platform;

#[test]
fn every_platform_has_a_directory() {
    let names: Vec<&str> = Platform::ALL.iter().map(|p| p.dir_name()).collect();
    assert_eq!(names, vec!["GBA", "GB", "GBC", "NES", "SNES", "MD", "PSX", "TGCD", "PSP", "N64", "PS2", "NEOGEO", "FDS", "SATURN", "DREAMCAST", "NGP", "WS"]);
}

#[test]
fn every_platform_is_a_shelf_of_its_own() {
    assert_eq!(Platform::ALL, [Platform::Gba, Platform::Gb, Platform::Gbc,
        Platform::Nes, Platform::Snes, Platform::Md, Platform::Psx, Platform::Tgcd,
        Platform::Psp, Platform::N64, Platform::Ps2, Platform::NeoGeo, Platform::Fds, Platform::Saturn, Platform::Dreamcast,
        Platform::Ngp, Platform::Ws]);
    for (i, p) in Platform::ALL.iter().enumerate() {
        assert!(
            !Platform::ALL[..i].contains(p),
            "{p:?} is named twice in the ring, so two shelves would hold one platform"
        );
    }
}

#[test]
fn each_platform_takes_only_its_own_extensions() {
    assert!(Platform::Gba.accepts(std::path::Path::new("Metroid Fusion.gba")));
    assert!(!Platform::Gba.accepts(std::path::Path::new("Tetris.gb")));
    assert!(Platform::Gb.accepts(std::path::Path::new("Tetris.gb")));
    assert!(Platform::Gb.accepts(std::path::Path::new("Tetris.gbc")));
    assert!(!Platform::Gb.accepts(std::path::Path::new("Metroid Fusion.gba")));
    assert!(Platform::Gba.accepts(std::path::Path::new("Shrek.GBA")));
    assert!(Platform::Nes.accepts(std::path::Path::new("Zelda.nes")));
    assert!(Platform::Nes.accepts(std::path::Path::new("Mario.fc")));
    assert!(Platform::Snes.accepts(std::path::Path::new("Super Metroid.sfc")));
    assert!(Platform::Snes.accepts(std::path::Path::new("Super Metroid.SMC")));
    assert!(Platform::Md.accepts(std::path::Path::new("Sonic.md")));
    assert!(Platform::Md.accepts(std::path::Path::new("Sonic.gen")));
    assert!(!Platform::Snes.accepts(std::path::Path::new("Zelda.nes")));
    assert!(Platform::Psx.accepts(std::path::Path::new("Vagrant Story (USA).chd")));
    assert!(Platform::Psx.accepts(std::path::Path::new("Final Fantasy IX (USA) (Disc 1).PBP")));
    assert!(!Platform::Psx.accepts(std::path::Path::new("Crash Bandicoot (USA).cue")));
    assert!(Platform::Psx.disc() && !Platform::Md.disc());
    assert!(Platform::Tgcd.accepts(std::path::Path::new("Ys Book I & II (USA).chd")));
    assert!(!Platform::Tgcd.accepts(std::path::Path::new("Ys Book I & II (USA).cue")));
    assert!(Platform::Tgcd.disc() && !Platform::Tgcd.handheld());
    assert!(Platform::Psp.accepts(std::path::Path::new("Patapon (USA).cso")));
    assert!(Platform::Psp.external() && !Platform::Psx.external());
    assert!(Platform::N64.external() && !Platform::N64.disc());
    assert!(Platform::N64.accepts(std::path::Path::new("Super Mario 64 (USA).z64")));
    assert_eq!(Platform::parse("n64"), Some(Platform::N64));
    assert!(Platform::Ps2.external() && Platform::Ps2.disc());
}

#[test]
fn only_the_game_boys_draw_into_the_canvas() {
    assert!(Platform::Gba.handheld() && Platform::Gb.handheld() && Platform::Gbc.handheld());
    assert!(!Platform::Nes.handheld() && !Platform::Snes.handheld() && !Platform::Md.handheld());
    assert!(!Platform::Psx.handheld());
    for p in Platform::ALL {
        assert_eq!(Platform::parse(p.dir_name()), Some(p));
    }
}

#[test]
fn neo_geo_is_a_cart_run_by_geolith() {
    assert_eq!(Platform::parse("neogeo"), Some(Platform::NeoGeo));
    assert_eq!(Platform::parse("NEOGEO"), Some(Platform::NeoGeo));
    assert_eq!(Platform::NeoGeo.dir_name(), "NEOGEO");
    assert_eq!(Platform::NeoGeo.name(), "Neo Geo");
    assert_eq!(Platform::NeoGeo.picture(), (320, 224));
    assert!(Platform::NeoGeo.accepts(std::path::Path::new("mslug.neo")));
    assert!(!Platform::NeoGeo.accepts(std::path::Path::new("mslug.zip")));
    assert!(!Platform::NeoGeo.disc() && !Platform::NeoGeo.external() && !Platform::NeoGeo.handheld());
}

#[test]
fn fds_is_a_disk_shelf_run_by_the_nes_cores() {
    use slot_store::{default_key, Core};
    assert_eq!(Platform::parse("fds"), Some(Platform::Fds));
    assert_eq!(Platform::parse("FDS"), Some(Platform::Fds));
    assert_eq!(Platform::Fds.dir_name(), "FDS");
    assert_eq!(Platform::Fds.name(), "Famicom Disk System");
    assert_eq!(Platform::Fds.picture(), (256, 240));
    assert!(Platform::Fds.accepts(std::path::Path::new("Zelda no Densetsu - The Hyrule Fantasy.fds")));
    assert!(Platform::Fds.accepts(std::path::Path::new("Game.QD")));
    assert!(!Platform::Fds.accepts(std::path::Path::new("Zelda.nes")));
    assert!(!Platform::Nes.accepts(std::path::Path::new("Game.fds")));
    assert!(!Platform::Fds.disc() && !Platform::Fds.external() && !Platform::Fds.handheld());
    // The same two cores as the NES, FCEUmm first (the NES default; it also reads .qd).
    assert_eq!(Core::default_for(Platform::Fds), Core::Fceumm);
    assert_eq!(Core::alternate_for(Platform::Fds), Core::Nestopia);
    assert!(Core::Fceumm.runs(Platform::Fds) && Core::Nestopia.runs(Platform::Fds));
    assert!(!Core::single(Platform::Fds));
    assert_eq!(default_key(Platform::Fds), "fds");
}

#[test]
fn saturn_and_dreamcast_are_disc_launcher_shelves() {
    use std::path::Path;
    assert_eq!(Platform::parse("saturn"), Some(Platform::Saturn));
    assert_eq!(Platform::parse("DREAMCAST"), Some(Platform::Dreamcast));
    assert_eq!((Platform::Saturn.dir_name(), Platform::Dreamcast.dir_name()), ("SATURN", "DREAMCAST"));
    assert_eq!((Platform::Saturn.name(), Platform::Dreamcast.name()), ("Sega Saturn", "Sega Dreamcast"));
    for p in [Platform::Saturn, Platform::Dreamcast] {
        assert!(p.external() && p.disc() && !p.handheld());
    }
    // Saturn: cue sheet, CHD, ISO, bin, MDS/CCD; not a GDI or a CDI.
    for f in ["a.chd", "a.cue", "a.ISO", "a.bin", "a.mds", "a.ccd"] {
        assert!(Platform::Saturn.accepts(Path::new(f)), "{f}");
    }
    assert!(!Platform::Saturn.accepts(Path::new("a.gdi")) && !Platform::Saturn.accepts(Path::new("a.cdi")));
    // Dreamcast: GDI, CDI, CHD, cue, ISO, bin; not MDS/CCD.
    for f in ["a.chd", "a.gdi", "a.CDI", "a.cue", "a.iso", "a.bin"] {
        assert!(Platform::Dreamcast.accepts(Path::new(f)), "{f}");
    }
    assert!(!Platform::Dreamcast.accepts(Path::new("a.mds")) && !Platform::Dreamcast.accepts(Path::new("a.ccd")));
    // Neither takes cartridges or the other launchers' dumps.
    assert!(!Platform::Saturn.accepts(Path::new("a.z64")) && !Platform::Dreamcast.accepts(Path::new("a.zso")));
    // And no other shelf takes a GDI, CDI, MDS or CCD.
    for p in Platform::ALL {
        if p != Platform::Dreamcast {
            assert!(!p.accepts(Path::new("a.gdi")) && !p.accepts(Path::new("a.cdi")), "{p:?}");
        }
        if p != Platform::Saturn {
            assert!(!p.accepts(Path::new("a.mds")) && !p.accepts(Path::new("a.ccd")), "{p:?}");
        }
    }
    assert_eq!(Platform::Saturn.picture(), (320, 224));
    assert_eq!(Platform::Dreamcast.picture(), (640, 480));
}

#[test]
fn neo_geo_pocket_and_wonderswan_are_appended_shelves() {
    // Appended after the Dreamcast: every earlier index stays where it was.
    assert_eq!(Platform::ALL.len(), 17);
    assert_eq!(Platform::ALL[14], Platform::Dreamcast);
    assert_eq!((Platform::ALL[15], Platform::ALL[16]), (Platform::Ngp, Platform::Ws));
    assert_eq!(Platform::parse("ngp"), Some(Platform::Ngp));
    assert_eq!(Platform::parse("WS"), Some(Platform::Ws));
    assert_eq!((Platform::Ngp.dir_name(), Platform::Ws.dir_name()), ("NGP", "WS"));
    assert_eq!((Platform::Ngp.name(), Platform::Ws.name()), ("Neo Geo Pocket", "WonderSwan"));
    for f in ["a.ngp", "a.NGC", "a.ngpc"] {
        assert!(Platform::Ngp.accepts(std::path::Path::new(f)), "{f}");
        assert!(!Platform::Ws.accepts(std::path::Path::new(f)), "{f}");
    }
    for f in ["a.ws", "a.WSC"] {
        assert!(Platform::Ws.accepts(std::path::Path::new(f)), "{f}");
        assert!(!Platform::Ngp.accepts(std::path::Path::new(f)), "{f}");
    }
    assert_eq!((Platform::Ngp.picture(), Platform::Ws.picture()), ((160, 152), (224, 144)));
    for p in [Platform::Ngp, Platform::Ws] {
        assert!(!p.handheld() && !p.disc() && !p.external());
    }
}
