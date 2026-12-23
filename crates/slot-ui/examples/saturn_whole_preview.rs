//! Saturn cases with scans of different shapes, the way the shelf draws them:
//! `scan-*.png` in DIR (any shape) go into a US (tall) and a Japan (square)
//! case; writes DIR/case-<scan>-us.png and -jp.png. See
//! tools/home-art/saturn_whole_preview.py, which makes the scans and the sheet.
//! usage: cargo run -p slot-ui --example saturn_whole_preview -- DIR
use std::path::PathBuf;

use slot_store::{Cart, Platform};

fn main() {
    let dir = PathBuf::from(std::env::args().nth(1).expect("DIR"));
    let mut scans: Vec<_> = std::fs::read_dir(&dir).unwrap().flatten().map(|e| e.path())
        .filter(|p| p.file_name().and_then(|n| n.to_str()).is_some_and(|n| n.starts_with("scan-") && n.ends_with(".png")))
        .collect();
    scans.sort();
    for scan in scans {
        let name = scan.file_stem().unwrap().to_str().unwrap().trim_start_matches("scan-").to_string();
        for (tag, stem) in [("us", "Game (USA)"), ("jp", "Game (Japan)")] {
            let cart = Cart {
                platform: Platform::Saturn,
                stem: stem.into(),
                rom: PathBuf::from(format!("{stem}.chd")),
                label: Some(scan.clone()),
                title: stem.into(),
                code: String::new(),
                shell: slot_ui::home_shell(Platform::Saturn, stem, "", ""),
                battery: false, copy_folder: None,
            };
            let face = slot_ui::cart_face_with_material(&cart, None);
            let file = std::io::BufWriter::new(std::fs::File::create(dir.join(format!("case-{name}-{tag}.png"))).unwrap());
            let mut enc = png::Encoder::new(file, face.w, face.h);
            enc.set_color(png::ColorType::Rgba);
            enc.set_depth(png::BitDepth::Eight);
            enc.write_header().unwrap().write_image_data(&face.rgba).unwrap();
        }
    }
}
