//! Neo Geo Pocket and WonderSwan carts wear the label Android saves for them:
//! a libretro-thumbnails box art, title screen or snap (HomeCartLabels'
//! guessThumbnail), none of which has the shape of those carts' wide label
//! strips. Such a picture used to be dropped (cart.rs `label_fits`), so every
//! saved NGP/WS label left the cart bare on the shelf (Andrew, 2026-12-20).

use slot_store::{Cart, Platform};
use slot_ui::density::px;
use slot_ui::{label_art_from_rgba, label_file_art, label_size};

fn write_png(path: &std::path::Path, w: u32, h: u32) {
    let mut rgb = Vec::with_capacity((w * h * 3) as usize);
    // Pure red: never the shell's own colour, so it is easy to find.
    for _ in 0..w * h {
        rgb.extend_from_slice(&[230, 20, 20]);
    }
    let f = std::fs::File::create(path).expect("create label");
    let mut enc = png::Encoder::new(std::io::BufWriter::new(f), w, h);
    enc.set_color(png::ColorType::Rgb);
    enc.set_depth(png::BitDepth::Eight);
    enc.write_header().expect("png header").write_image_data(&rgb).expect("png data");
}

fn cart(platform: Platform, label: Option<std::path::PathBuf>) -> Cart {
    Cart {
        platform,
        stem: "Test (Japan)".into(),
        rom: "content://x/Test (Japan).ws".into(),
        label,
        title: "Test".into(),
        code: String::new(),
        shell: None,
        battery: false, copy_folder: None,
    }
}

fn red_texels(rgba: &[u8]) -> usize {
    rgba.chunks_exact(4).filter(|p| p[0] > 200 && p[1] < 60 && p[2] < 60).count()
}

/// The shapes libretro-thumbnails serves for these systems (measured):
/// a WonderSwan box 512x749, a Pocket box 640x647, a Pocket title 160x152,
/// a WonderSwan title/snap 224x144.
const SHAPES: [(u32, u32); 4] = [(512, 749), (640, 647), (160, 152), (224, 144)];

#[test]
fn a_box_art_or_title_screen_label_is_drawn_on_pocket_and_wonderswan_carts() {
    let d = tempfile::tempdir().expect("tempdir");
    for platform in [Platform::Ngp, Platform::Ws] {
        for (sw, sh) in SHAPES {
            let file = d.path().join(format!("{platform:?}-{sw}x{sh}.png"));
            write_png(&file, sw, sh);
            let c = cart(platform, Some(file));
            let (lw, lh) = label_size(&c);
            // The shelf's path (the label file under Labels/).
            let art = label_file_art(&c)
                .unwrap_or_else(|| panic!("{platform:?}: a {sw}x{sh} label was dropped"));
            assert_eq!(art.len(), (px(lw) * px(lh) * 4) as usize);
            assert!(red_texels(&art) > 0, "{platform:?}: the {sw}x{sh} label is not on the well");
            // Far off the strip's shape, it is shown whole, not cut to a
            // slice: the rest of the strip is the cart's plastic. Near it
            // (within 1.6x), it is cut to fill the well as before.
            let ratio = (sw as f32 / sh as f32) / (lw as f32 / lh as f32);
            let fills = red_texels(&art) == (px(lw) * px(lh)) as usize;
            assert_eq!(fills, (1.0 / 1.6..=1.6).contains(&ratio),
                "{platform:?}: the {sw}x{sh} label (ratio {ratio:.2}) fitted the wrong way");
            // Cart Studio's path fits it the same way.
            let src: Vec<u8> = (0..sw * sh).flat_map(|_| [230u8, 20, 20, 255]).collect();
            assert!(label_art_from_rgba(&c, &src, sw, sh).is_some(),
                "{platform:?}: Cart Studio dropped a {sw}x{sh} label");
        }
    }
}

#[test]
fn a_strip_shaped_label_still_fills_the_pocket_and_wonderswan_wells() {
    let d = tempfile::tempdir().expect("tempdir");
    for platform in [Platform::Ngp, Platform::Ws] {
        let probe = cart(platform, None);
        let (lw, lh) = label_size(&probe);
        let file = d.path().join(format!("{platform:?}-strip.png"));
        write_png(&file, lw * 2, lh * 2);
        let art = label_file_art(&cart(platform, Some(file))).expect("a well-shaped label");
        assert_eq!(red_texels(&art), (px(lw) * px(lh)) as usize, "{platform:?}");
    }
}
