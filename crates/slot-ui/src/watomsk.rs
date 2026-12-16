//! Watomsk's overlays (github.com/Watomsk/Overlays, used with his
//! permission), recomposed for each screen shape by
//! tools/watomsk-overlays/export.py. Black only (his dark grey versions
//! were dropped, Siham 2026-11-04).

use crate::fit_overlay::{BandArt, OverlayArt};

/// One of his designs. The Game Boy ones are drawn beside the picture;
/// GBA and Mega Drive also have a logo for the band under the picture.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Hash)]
pub enum Design {
    Gb, Pocket, Color,
    GbaClassic, Gba, GbaSp, GbaAlt,
    Nes, NesGrayLogo,
    Snes, SnesAlt, SnesGrayLogo, SnesGrayLogoAlt,
    GenesisClassic, Genesis, MegaDrive,
    // His PSX and Turbografx16 packs: one PlayStation design, the
    // TurboGrafx-16 and the PC Engine (used for TurboGrafx-CD).
    Psx, Turbografx, PcEngine,
    // His Neo Geo pack (the black one): side frame and a band logo.
    NeoGeo,
}

/// The screen shape a side frame was drawn for.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Hash)]
pub enum Shape { ThreeTwo, FourThree, SixteenNine }

impl Shape {
    pub fn aspect(self) -> f32 {
        match self {
            Shape::ThreeTwo => 1.5,
            Shape::FourThree => 4.0 / 3.0,
            Shape::SixteenNine => 16.0 / 9.0,
        }
    }
}

macro_rules! files {
    ($($name:literal),* $(,)?) => {
        fn file(name: &str) -> Option<&'static [u8]> {
            match name {
                $($name => Some(include_bytes!(
                    concat!("../../../assets/watomsk/", $name, ".png")).as_slice()),)*
                _ => None,
            }
        }
    };
}

files!(
        "gb-16x9",
        "gb-3x2",
        "gb-4x3",
        "gba-16x9",
        "gba-alt-16x9",
        "gba-alt-band",
        "gba-band",
        "gba-classic-16x9",
        "gba-classic-band",
        "gbasp-16x9",
        "gbasp-band",
        "gbc-16x9",
        "gbc-3x2",
        "gbc-4x3",
        "gbp-16x9",
        "gbp-3x2",
        "gbp-4x3",
        "neogeo-16x9",
        "neogeo-3x2",
        "neogeo-band",
        "genesis-16x9",
        "genesis-3x2",
        "genesis-band",
        "genesis-classic-16x9",
        "genesis-classic-3x2",
        "genesis-classic-band",
        "megadrive-16x9",
        "megadrive-3x2",
        "megadrive-band",
        "nes-16x9",
        "nes-band",
        "nes-3x2",
        "nes-graylogo-16x9",
        "nes-graylogo-band",
        "nes-graylogo-3x2",
        "pcengine-16x9",
        "pcengine-band",
        "pcengine-3x2",
        "psx-16x9",
        "psx-band",
        "psx-3x2",
        "snes-16x9",
        "snes-band",
        "snes-3x2",
        "snes-alt-16x9",
        "snes-alt-band",
        "snes-alt-3x2",
        "snes-graylogo-16x9",
        "snes-graylogo-band",
        "snes-graylogo-3x2",
        "snes-graylogo-alt-16x9",
        "snes-graylogo-alt-band",
        "snes-graylogo-alt-3x2",
        "turbografx-16x9",
        "turbografx-band",
        "turbografx-3x2",
        "gba-alt-strip",
        "gba-strip",
        "gba-classic-strip",
        "gbasp-strip",
        "genesis-strip",
        "genesis-classic-strip",
        "megadrive-strip",
        "neogeo-strip",
        "nes-strip",
        "nes-graylogo-strip",
        "pcengine-strip",
        "psx-strip",
        "snes-strip",
        "snes-alt-strip",
        "snes-graylogo-strip",
        "snes-graylogo-alt-strip",
        "turbografx-strip",
);

fn key(design: Design) -> &'static str {
    use Design::*;
    match design {
        Gb => "gb", Pocket => "gbp", Color => "gbc",
        GbaClassic => "gba-classic", Gba => "gba", GbaSp => "gbasp", GbaAlt => "gba-alt",
        Nes => "nes", NesGrayLogo => "nes-graylogo",
        Snes => "snes", SnesAlt => "snes-alt", SnesGrayLogo => "snes-graylogo",
        SnesGrayLogoAlt => "snes-graylogo-alt",
        GenesisClassic => "genesis-classic", Genesis => "genesis", MegaDrive => "megadrive",
        Psx => "psx", Turbografx => "turbografx", PcEngine => "pcengine", NeoGeo => "neogeo",
    }
}

/// The files are <key>-<part>.png.
fn bytes(design: Design, part: &str) -> Option<&'static [u8]> {
    file(&format!("{}-{}", key(design), part))
}

fn part(shape: Shape) -> &'static str {
    match shape {
        Shape::ThreeTwo => "3x2",
        Shape::FourThree => "4x3",
        Shape::SixteenNine => "16x9",
    }
}

/// The shapes this design has a side frame for.
pub fn shapes(design: Design) -> &'static [Shape] {
    use Design::*;
    match design {
        Gb | Pocket | Color => &[Shape::ThreeTwo, Shape::FourThree, Shape::SixteenNine],
        GbaClassic | Gba | GbaSp | GbaAlt => &[Shape::SixteenNine],
        _ => &[Shape::ThreeTwo, Shape::SixteenNine],
    }
}

/// The side frame drawn for the shape nearest the panel's.
pub fn nearest_shape(design: Design, panel: (u32, u32)) -> Shape {
    let a = panel.0.max(1) as f32 / panel.1.max(1) as f32;
    *shapes(design).iter()
        .min_by(|x, y| (x.aspect() / a).ln().abs().total_cmp(&(y.aspect() / a).ln().abs()))
        .unwrap_or(&Shape::SixteenNine)
}

/// The window's shape in the side frames: the system's own picture.
fn window_aspect(design: Design) -> f32 {
    use Design::*;
    match design {
        Gb | Pocket | Color => 10.0 / 9.0,
        GbaClassic | Gba | GbaSp | GbaAlt => 1.5,
        _ => 4.0 / 3.0,
    }
}

/// A decoded side frame and where its window is.
pub struct Side {
    pub rgba: Vec<u8>,
    pub size: (u32, u32),
    window: [f32; 4],
}

impl Side {
    pub fn art(&self) -> OverlayArt<'_> {
        let (w, _) = self.size;
        let w = w as f32;
        OverlayArt {
            rgba: &self.rgba,
            size: self.size,
            window: self.window,
            column: [self.window[0], self.window[2]],
            plain: [[2.0, 12.0], [w - 12.0, w - 2.0]],
        }
    }
}

pub fn side(design: Design, shape: Shape) -> Option<Side> {
    let bytes = bytes(design, part(shape))?;
    let (rgba, w, h) = crate::art::decode_png_bytes(bytes)?;
    let ww = (h as f32 * window_aspect(design)).round();
    let x0 = ((w as f32 - ww) / 2.0).floor();
    Some(Side { rgba, size: (w, h), window: [x0, 0.0, x0 + ww, h as f32] })
}

/// A decoded band logo.
pub struct Band {
    pub rgba: Vec<u8>,
    pub size: (u32, u32),
}

impl Band {
    pub fn art(&self) -> BandArt<'_> {
        BandArt { rgba: &self.rgba, size: self.size }
    }
}

pub fn band(design: Design) -> Option<Band> {
    let bytes = bytes(design, "band")?;
    let (rgba, w, h) = crate::art::decode_png_bytes(bytes)?;
    Some(Band { rgba, size: (w, h) })
}

pub fn has_band(design: Design) -> bool {
    bytes(design, "band").is_some()
}

/// A decoded strip logo: the band logo alone, one line, at `STRIP_ART_H`
/// pixels high (tools/watomsk-overlays/strips.py).
pub struct Strip {
    pub rgba: Vec<u8>,
    pub size: (u32, u32),
}

/// Height of every strip PNG.
pub const STRIP_ART_H: u32 = 96;

pub fn strip(design: Design) -> Option<Strip> {
    let bytes = bytes(design, "strip")?;
    let (rgba, w, h) = crate::art::decode_png_bytes(bytes)?;
    Some(Strip { rgba, size: (w, h) })
}

/// Every design with a band logo has a strip logo.
pub fn has_strip(design: Design) -> bool {
    bytes(design, "strip").is_some()
}

/// A bar or band needs this much of the screen (4%, as video_mode::ROOM).
pub const ROOM: f32 = 0.04;
/// The strip's height, of the screen's.
pub const STRIP_FRAC: f32 = 0.065;
/// The logo fills this much of the strip's width at most.
const STRIP_WIDTH: f32 = 0.8;

/// Where the system logo goes for a picture of `aspect` on a panel, in
/// Original Ratio (the full-height / full-width picture, centred).
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Narrow {
    /// The side frame fits: room beside the picture (>= ROOM of the width).
    Side,
    /// A whole band fits under the picture at the top (>= ROOM of the height).
    Band,
    /// Neither does: the picture shrinks a little and a thin strip goes under it.
    Strip(StripFit),
}

/// The picture and the strip, in panel pixels (x, y, w, h).
#[derive(Clone, Copy, PartialEq, Debug)]
pub struct StripFit {
    pub picture: [f32; 4],
    pub strip: [f32; 4],
}

/// The layout decision: the side frame first, else the band under the
/// picture, else the strip. Mirrors video_mode::watomsk_fit's `side` and
/// `band` tests, so the strip appears exactly where it returns None.
pub fn narrow_plan(panel: (u32, u32), aspect: f32) -> Narrow {
    let (pw, ph) = (panel.0.max(1) as f32, panel.1.max(1) as f32);
    let aspect = aspect.max(0.01);
    // The picture at full size, centred.
    let (w, h) = if pw / ph > aspect { (ph * aspect, ph) } else { (pw, pw / aspect) };
    if (pw - w) / 2.0 >= ROOM * pw {
        return Narrow::Side;
    }
    if ph - h >= ROOM * ph {
        return Narrow::Band;
    }
    // Strip: the picture fitted above it, at the top, centred across.
    let sh = (STRIP_FRAC * ph).round().max(1.0);
    let avail = ph - sh;
    let (w, h) = if pw / avail > aspect { (avail * aspect, avail) } else { (pw, pw / aspect) };
    let x = ((pw - w) / 2.0).floor();
    Narrow::Strip(StripFit { picture: [x, 0.0, w, h], strip: [0.0, h, pw, ph - h] })
}

/// The overlay for a strip layout, panel-sized RGBA like fit_overlay::fit_band:
/// the band colour everywhere, the picture cut out with Watomsk's inner
/// shadow, the logo centred in the strip. `tint` is the Band Colour
/// setting's colour (band_tint::tint_band on the logo's pixels; the band's
/// black stays black, as it does on the console bar).
pub fn fit_strip(strip: &Strip, out: (u32, u32), fit: &StripFit, tint: Option<[u8; 3]>) -> Vec<u8> {
    let (ow, oh) = out;
    let mut art = strip.rgba.clone();
    if let Some(rgb) = tint {
        crate::band_tint::tint_band(&mut art, rgb);
    }
    let bg = [art[0], art[1], art[2], 255];
    let [px, py, pw, ph] = fit.picture;
    let [sx, sy, sw, sh] = fit.strip;
    let (lw, lh) = (strip.size.0 as f32, strip.size.1 as f32);
    // Fit the logo to the strip's height and 80% of the screen's width, at
    // most a quarter bigger than drawn; never a 0-pixel image.
    let k = (sh / lh).min(ow as f32 * STRIP_WIDTH / lw).min(1.25).max(1e-3);
    let (tw, th) = (((lw * k).round() as u32).max(1), ((lh * k).round() as u32).max(1));
    let logo = crate::native_assets::resample(&art, strip.size.0, strip.size.1, tw, th);
    let lx = (sx + (sw - tw as f32) / 2.0).round() as i32;
    let ly = (sy + (sh - th as f32) / 2.0).round() as i32;
    let base = (pw / 1440.0).max(1e-3);
    let mut rgba = vec![0u8; (ow * oh * 4) as usize];
    for oy in 0..oh {
        let y = oy as f32 + 0.5;
        for ox in 0..ow {
            let x = ox as f32 + 0.5;
            let px4 = if x >= px && x < px + pw && y >= py && y < py + ph {
                let d = (x - px).min(px + pw - x).min(y - py).min(py + ph - y) - 0.5;
                [0, 0, 0, crate::fit_overlay::shadow(d / base).round() as u8]
            } else if y >= sy && (ox as i32 - lx) >= 0 && (ox as i32 - lx) < tw as i32
                && (oy as i32 - ly) >= 0 && (oy as i32 - ly) < th as i32
            {
                let i = (((oy as i32 - ly) as u32 * tw + (ox as i32 - lx) as u32) * 4) as usize;
                [logo[i], logo[i + 1], logo[i + 2], 255]
            } else {
                bg
            };
            rgba[((oy * ow + ox) * 4) as usize..][..4].copy_from_slice(&px4);
        }
    }
    rgba
}

#[cfg(test)]
mod tests {
    use super::*;

    const ALL: [Design; 20] = [
        Design::Gb, Design::Pocket, Design::Color,
        Design::GbaClassic, Design::Gba, Design::GbaSp, Design::GbaAlt,
        Design::Nes, Design::NesGrayLogo,
        Design::Snes, Design::SnesAlt, Design::SnesGrayLogo, Design::SnesGrayLogoAlt,
        Design::GenesisClassic, Design::Genesis, Design::MegaDrive,
        Design::Psx, Design::Turbografx, Design::PcEngine, Design::NeoGeo,
    ];

    #[test]
    fn every_design_has_its_frames() {
        for design in ALL {
            {
                for &shape in shapes(design) {
                    let side = side(design, shape).expect("side frame decodes");
                    let [x0, y0, x1, y1] = side.window;
                    let (w, h) = side.size;
                    // The window is see-through in its middle.
                    let (cx, cy) = (((x0 + x1) / 2.0) as u32, ((y0 + y1) / 2.0) as u32);
                    assert_eq!(side.rgba[((cy * w + cx) * 4 + 3) as usize], 0, "{design:?}");
                    assert!((shape.aspect() - w as f32 / h as f32).abs() < 0.01, "{design:?}");
                }
                // Every design but the Game Boys' (they sit beside the picture).
                let wants_band = !matches!(design, Design::Gb | Design::Pocket | Design::Color);
                assert_eq!(band(design).is_some(), wants_band, "{design:?}");
            }
        }
    }

    #[test]
    fn the_nearest_shape_follows_the_panel() {
        assert_eq!(nearest_shape(Design::Gb, (960, 640)), Shape::ThreeTwo);
        assert_eq!(nearest_shape(Design::Gb, (1024, 768)), Shape::FourThree);
        assert_eq!(nearest_shape(Design::Gb, (1920, 1080)), Shape::SixteenNine);
        assert_eq!(nearest_shape(Design::Nes, (1280, 800)), Shape::ThreeTwo);
        assert_eq!(nearest_shape(Design::Snes, (2400, 1080)), Shape::SixteenNine);
        assert_eq!(nearest_shape(Design::Gba, (1920, 1080)), Shape::SixteenNine);
        assert_eq!(nearest_shape(Design::Psx, (960, 640)), Shape::ThreeTwo);
        assert_eq!(nearest_shape(Design::PcEngine, (1920, 1080)), Shape::SixteenNine);
    }

    const BAND_DESIGNS: [Design; 17] = [
        Design::GbaClassic, Design::Gba, Design::GbaSp, Design::GbaAlt,
        Design::Nes, Design::NesGrayLogo,
        Design::Snes, Design::SnesAlt, Design::SnesGrayLogo, Design::SnesGrayLogoAlt,
        Design::GenesisClassic, Design::Genesis, Design::MegaDrive,
        Design::Psx, Design::Turbografx, Design::PcEngine, Design::NeoGeo,
    ];

    #[test]
    fn every_band_logo_has_a_strip() {
        for design in ALL {
            assert_eq!(has_strip(design), has_band(design), "{design:?}");
        }
        for design in BAND_DESIGNS {
            let (strip, band) = (strip(design).expect("strip decodes"), band(design).unwrap());
            assert_eq!(strip.size.1, STRIP_ART_H, "{design:?}");
            assert!(strip.size.0 > strip.size.1, "{design:?}: one line, wider than tall");
            // The strip is the band's colour (black) with the logo on it.
            assert_eq!(strip.rgba[..4], band.rgba[..3].iter().copied().chain([255]).collect::<Vec<_>>()[..], "{design:?}");
            assert!(strip.rgba.chunks_exact(4).any(|p| p[0].max(p[1]).max(p[2]) > 150), "{design:?}: logo");
        }
    }

    const NES_ASPECT: f32 = 4.0 / 3.0;

    fn plan(w: u32, h: u32) -> Narrow {
        narrow_plan((w, h), NES_ASPECT)
    }

    /// Side frame where the bars are 4% wide or more, a band under the picture
    /// where that is 4% tall or more, a strip where neither is.
    #[test]
    fn the_layout_decision_follows_the_screen_shape() {
        assert_eq!(plan(1920, 1080), Narrow::Side, "16:9");
        assert_eq!(plan(960, 640), Narrow::Side, "3:2");
        assert_eq!(plan(1280, 800), Narrow::Side, "16:10");
        assert_eq!(plan(2400, 1080), Narrow::Side, "20:9");
        assert!(matches!(plan(1024, 768), Narrow::Strip(_)), "4:3");
        assert!(matches!(plan(1440, 1080), Narrow::Strip(_)), "4:3 big");
        assert!(matches!(plan(1120, 800), Narrow::Strip(_)), "1.4");
        assert!(matches!(plan(1280, 960), Narrow::Strip(_)), "4:3 again");
        assert_eq!(plan(720, 720), Narrow::Band, "1:1");
        assert_eq!(plan(1240, 1080), Narrow::Band, "Retroid Pocket Classic");
        assert_eq!(plan(1080, 1920), Narrow::Band, "portrait");
        assert_eq!(plan(720, 1600), Narrow::Band, "tall portrait");
        // The edge: bars of 4% of the width, exactly, are enough for a side frame.
        let w = (1080.0 * NES_ASPECT / (1.0 - 2.0 * ROOM)).ceil() as u32 + 4;
        assert_eq!(plan(w, 1080), Narrow::Side);
        assert!(matches!(plan(w - 40, 1080), Narrow::Strip(_)));
    }

    #[test]
    fn the_strip_layout_fits_the_screen_and_keeps_the_picture_shape() {
        for (w, h) in [(1024u32, 768u32), (1280, 960), (1440, 1080), (1120, 800), (800, 600), (640, 480)] {
            let Narrow::Strip(f) = plan(w, h) else { panic!("{w}x{h} is a strip case") };
            let [x, y, pw, ph] = f.picture;
            let [sx, sy, sw, sh] = f.strip;
            assert!(x >= 0.0 && y == 0.0 && x + pw <= w as f32 + 0.01, "{w}x{h} picture inside");
            assert!((pw / ph - NES_ASPECT).abs() < 0.01, "{w}x{h} still 4:3");
            assert!(ph <= h as f32 - (STRIP_FRAC * h as f32).round() + 0.01, "{w}x{h} leaves the strip its height");
            assert_eq!((sx, sw), (0.0, w as f32));
            assert!((sy - ph).abs() < 0.01 && (sy + sh - h as f32).abs() < 0.01, "{w}x{h} strip under the picture, to the edge");
            // Thin: about 6.5% of the height, never a band's 4%+ in the
            // band's place, never more than 8%.
            assert!(sh >= 0.06 * h as f32 && sh <= 0.08 * h as f32, "{w}x{h} thin: {sh}");
            // The picture lost under 8% of its height next to a full screen.
            assert!(ph >= 0.92 * h as f32, "{w}x{h} loses little: {ph}");
        }
    }

    fn lit(rgba: &[u8], w: u32, y0: u32, y1: u32) -> usize {
        (y0..y1).flat_map(|y| (0..w).map(move |x| (x, y)))
            .filter(|&(x, y)| rgba[((y * w + x) * 4) as usize..][..3].iter().any(|v| *v > 60))
            .count()
    }

    #[test]
    fn the_overlay_cuts_the_picture_and_draws_the_logo_in_the_strip() {
        let (w, h) = (1024u32, 768u32);
        let Narrow::Strip(f) = plan(w, h) else { panic!() };
        for design in [Design::Psx, Design::Nes, Design::Snes, Design::Turbografx] {
            let s = strip(design).unwrap();
            let out = fit_strip(&s, (w, h), &f, None);
            assert_eq!(out.len(), (w * h * 4) as usize);
            let at = |x: u32, y: u32| &out[((y * w + x) * 4) as usize..][..4];
            // The middle of the picture is see-through, the band colour is
            // opaque, the pillars beside the picture are the band colour.
            assert_eq!(at(w / 2, (f.picture[3] / 2.0) as u32)[3], 0, "{design:?} window");
            assert_eq!(at(1, h - 1), [0, 0, 0, 255], "{design:?} corner");
            assert_eq!(at(1, 100), [0, 0, 0, 255], "{design:?} pillar");
            let sy = f.strip[1] as u32;
            assert!(lit(&out, w, sy, h) > 400, "{design:?}: the logo is in the strip");
            assert_eq!(lit(&out, w, 0, sy), 0, "{design:?}: nothing lit above it");
            // Centred across, and inside the strip's own rows (a margin each side).
            let cols: Vec<u32> = (0..w).filter(|&x| (sy..h).any(|y| at(x, y)[..3].iter().any(|v| *v > 60))).collect();
            let (a, b) = (*cols.first().unwrap(), *cols.last().unwrap());
            assert!(((a + b) as i32 - w as i32).abs() <= 24, "{design:?} centred: {a}..{b}");
            assert!((b - a) as f32 <= 0.8 * w as f32, "{design:?} not wider than 80%");
        }
    }

    /// Band Colour recolours the logo's pixels and leaves alpha and black be.
    #[test]
    fn band_colour_tints_the_strip() {
        let (w, h) = (1024u32, 768u32);
        let Narrow::Strip(f) = plan(w, h) else { panic!() };
        let s = strip(Design::Psx).unwrap(); // white / grey text, a colourful mark
        let plain = fit_strip(&s, (w, h), &f, None);
        let blue = [0x2au8, 0x5d, 0xd8];
        let tinted = fit_strip(&s, (w, h), &f, Some(blue));
        assert_ne!(plain, tinted);
        assert!(tinted.chunks_exact(4).zip(plain.chunks_exact(4)).all(|(t, p)| t[3] == p[3]), "alpha untouched");
        let sy = f.strip[1] as u32;
        let (mut n, mut bluer) = (0, 0);
        for y in sy..h {
            for x in 0..w {
                let t = &tinted[((y * w + x) * 4) as usize..][..4];
                if t[..3].iter().any(|v| *v > 90) {
                    n += 1;
                    bluer += (t[2] > t[0]) as u32;
                }
            }
        }
        assert!(n > 300 && bluer * 10 > n * 9, "the logo follows the colour: {bluer}/{n}");
        assert_eq!(&tinted[((h - 1) * w * 4) as usize..][..4], [0, 0, 0, 255], "the band stays black");
    }

    #[test]
    fn a_tiny_screen_never_panics() {
        let s = strip(Design::Nes).unwrap();
        for panel in [(1u32, 1u32), (16, 12), (64, 48), (320, 240)] {
            if let Narrow::Strip(f) = narrow_plan(panel, NES_ASPECT) {
                assert_eq!(fit_strip(&s, panel, &f, None).len(), (panel.0 * panel.1 * 4) as usize);
            }
        }
    }
}

#[cfg(test)]
mod strip_preview {
    use super::*;

    /// SLOT_OVERLAY_PREVIEW=<dir> cargo test -p slot-ui strip_preview -- --ignored
    /// writes <name>.rgba (panel-sized overlay), composed by docs/img's script.
    #[test]
    #[ignore]
    fn write_strip_previews() {
        let Ok(dir) = std::env::var("SLOT_OVERLAY_PREVIEW") else { return };
        let panel = (1024u32, 768u32);
        let Narrow::Strip(f) = narrow_plan(panel, 4.0 / 3.0) else { panic!("4:3 is a strip case") };
        for (name, design, tint) in [("psx", Design::Psx, None), ("nes", Design::Nes, None),
            ("snes", Design::Snes, None), ("tg16", Design::Turbografx, None),
            ("psx-blue", Design::Psx, Some([0x2a, 0x5d, 0xd8]))]
        {
            let out = fit_strip(&strip(design).unwrap(), panel, &f, tint);
            std::fs::write(format!("{dir}/strip-{name}.rgba"), out).unwrap();
        }
        let p = f.picture.map(|v| v.round() as u32);
        std::fs::write(format!("{dir}/strip-picture.txt"), format!("{} {} {} {}\n", p[0], p[1], p[2], p[3])).unwrap();
    }
}
