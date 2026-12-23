//! Renders the NES / Famicom / Super Nintendo / Mega Drive carts the way the
//! shelf and the core picker draw them, one PNG per face, for previews.
//! usage: cargo run -p slot-ui --example home_preview -- OUT_DIR [SCALE]
use std::path::PathBuf;

use slot_store::{Cart, Platform, ShellChoice, ShellFinish};

fn save(dir: &std::path::Path, name: &str, face: &slot_ui::CartFace) {
    use slot_ui::Face as _;
    let (w, h) = face.texels();
    let file = std::io::BufWriter::new(std::fs::File::create(dir.join(name)).unwrap());
    let mut enc = png::Encoder::new(file, w, h);
    enc.set_color(png::ColorType::Rgba);
    enc.set_depth(png::BitDepth::Eight);
    enc.write_header().unwrap().write_image_data(&face.rgba).unwrap();
}

fn main() {
    let mut args = std::env::args().skip(1);
    let dir = PathBuf::from(args.next().expect("OUT_DIR"));
    let scale: f32 = args.next().map_or(1.0, |s| s.parse().unwrap());
    slot_ui::density::set_scale(scale);
    std::fs::create_dir_all(&dir).unwrap();
    let games: &[(&str, Platform, bool, &str, Option<&str>)] = &[
        ("Super Mario Bros. (World)", Platform::Nes, false, "", None),
        ("Legend of Zelda, The (Europe)", Platform::Nes, true, "", None),
        ("Super Mario Bros. 3 (Japan)", Platform::Nes, false, "", None),
        ("Dig Dug (Japan)", Platform::Nes, false, "", None),
        ("Ganbare Goemon Gaiden - Kieta Ougon Kiseru (Japan)", Platform::Nes, true, "", None),
        ("Super Mario World (USA)", Platform::Snes, true, "", None),
        ("Super Mario Kart (Europe)", Platform::Snes, true, "", None),
        ("Killer Instinct (Europe)", Platform::Snes, false, "", None),
        ("Super Metroid (Europe)", Platform::Snes, true, "", Some("snes 7c4fb8 clear")),
        ("Sonic The Hedgehog (USA, Europe)", Platform::Md, false, "(C)SEGA 1991.APR", None),
        ("Sonic The Hedgehog 2 (Japan)", Platform::Md, false, "(C)SEGA 1992.NOV", None),
        ("Road Rash (USA, Europe)", Platform::Md, true, "(C)T-50 1991.SEP", None),
        // Discs: the jewel case. HOME_PREVIEW_COVER=<png> puts a cover in it.
        ("Raiden Project, The (USA)", Platform::Psx, false, "", None),
        ("Ys Book I & II (USA)", Platform::Tgcd, false, "", None),
        ("Metal Slug (Japan)", Platform::NeoGeo, false, "", None),
        ("Super Mario 64 (USA)", Platform::N64, true, "", None),
        ("Gran Turismo 4 (USA)", Platform::Ps2, false, "", None),
        ("Zelda no Densetsu 1 (Japan)", Platform::Fds, false, "", None),
    ];
    for (i, (stem, platform, battery, maker, chosen)) in games.iter().enumerate() {
        let auto = slot_ui::home_shell(*platform, stem, "", maker);
        let shell = chosen.and_then(ShellChoice::parse).or(auto);
        let cart = Cart {
            platform: *platform,
            stem: stem.to_string(),
            rom: PathBuf::from(format!("{stem}.rom")),
            label: matches!(platform, Platform::Psx | Platform::Tgcd | Platform::NeoGeo | Platform::N64 | Platform::Ps2 | Platform::Fds)
                .then(|| std::env::var_os("HOME_PREVIEW_COVER").map(PathBuf::from)).flatten(),
            title: stem.to_string(),
            code: String::new(),
            shell,
            battery: *battery, copy_folder: None,
        };
        let closed = slot_ui::cart_face_with_material(&cart, None);
        save(&dir, &format!("{i:02}_closed.png"), &closed);
        save(&dir, &format!("{i:02}_open.png"), &slot_ui::board_face(&cart));
        let finish = shell.map_or(ShellFinish::Solid, |s| s.finish);
        println!("{i:02}\t{stem}\t{:?}\t{:?}\tbattery={battery}", slot_ui::body_of(&cart), finish);
    }
    // Disc art: HOME_PREVIEW_DISC=<png> (a disc scan on a transparent ground) gives each game
    // below a label with a `.kind` = disc sidecar, as Android once wrote it. Only a PSP game
    // wears the disc for it; the box-art systems (PS2, PlayStation, Saturn, Dreamcast) ignore
    // the stale scan and keep their case; the last one has no disc art (HOME_PREVIEW_COVER).
    // Prints the shelf box of each for the contact sheet.
    if let Some(disc) = std::env::var_os("HOME_PREVIEW_DISC").map(PathBuf::from) {
        let labels = dir.join("disc-labels");
        std::fs::create_dir_all(&labels).unwrap();
        let games: &[(&str, Platform, bool)] = &[
            ("Gran Turismo 4 (USA)", Platform::Ps2, true),
            ("Panzer Dragoon Saga (USA)", Platform::Saturn, true),
            ("Crash Bandicoot (USA)", Platform::Psx, true),
            ("Shenmue (USA)", Platform::Dreamcast, true),
            ("Ridge Racer (USA)", Platform::Psp, true),
            ("Sonic Adventure (USA)", Platform::Dreamcast, false),
        ];
        for (i, (stem, platform, has_disc)) in games.iter().enumerate() {
            let source = if *has_disc { Some(disc.clone()) } else { std::env::var_os("HOME_PREVIEW_COVER").map(PathBuf::from) };
            let label = source.map(|src| {
                let file = labels.join(format!("{i}.png"));
                std::fs::copy(src, &file).unwrap();
                if *has_disc { std::fs::write(labels.join(format!("{i}.kind")), "disc").unwrap(); }
                file
            });
            let mut cart = Cart {
                platform: *platform,
                stem: stem.to_string(),
                rom: PathBuf::from(format!("{stem}.chd")),
                label,
                title: stem.to_string(),
                code: String::new(),
                shell: None,
                battery: false, copy_folder: None,
            };
            slot_ui::refresh_disc_shell(&mut cart);
            save(&dir, &format!("disc_{i}_closed.png"), &slot_ui::cart_face_with_material(&cart, None));
            save(&dir, &format!("disc_{i}_open.png"), &slot_ui::board_face(&cart));
            let (sw, sh) = slot_ui::shelf_box_for(&cart);
            println!("disc_{i}\t{stem}\t{:?}\tshelf={sw:.1}x{sh:.1}", slot_ui::body_of(&cart));
        }
    }
    for (p, name) in [(Platform::Nes, "nes"), (Platform::Snes, "snes"), (Platform::Md, "md"), (Platform::Psx, "psx")] {
        let core = slot_store::Core::primary_for(p);
        save(&dir, &format!("chip_{name}.png"), &slot_ui::home_chip_face(p, Some(core)));
    }
}
