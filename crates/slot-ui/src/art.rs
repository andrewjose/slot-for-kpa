use std::path::Path;

pub fn cover(path: &Path, w: u32, h: u32) -> Option<Vec<u8>> {
    let (src, sw, sh) = decode(path)?;
    cover_rgba(&src, sw, sh, w, h)
}

pub fn cover_bytes(bytes: &[u8], w: u32, h: u32) -> Option<Vec<u8>> {
    let (src, sw, sh) = decode_png_bytes(bytes)?;
    cover_rgba(&src, sw, sh, w, h)
}

/// A NES / Super Nintendo / Mega Drive label for its well: the label is
/// printed at the well's shape and scans differ only by their margins, so a
/// scan is shown whole, squeezed up to LABEL_SQUEEZE one way to fit, instead
/// of losing its sides or top (US Super Nintendo scans such as Equinox are
/// wider than slot.'s well). Only what is left beyond that is cut, evenly.
pub fn fit_label(path: &Path, w: u32, h: u32) -> Option<Vec<u8>> {
    let (src, sw, sh) = decode(path)?;
    fit_label_rgba(&src, sw, sh, w, h)
}

const LABEL_SQUEEZE: f32 = 1.45;

/// A scan within this much of the well's shape is just fitted (the same
/// small squeeze as every other box); beyond it `fit_label_contain_rgba`
/// shows the whole picture instead.
pub(crate) const CONTAIN_TOLERANCE: f32 = 0.08;

/// Whether a scan of `sw` x `sh` is off its `w` x `h` well by more than
/// `CONTAIN_TOLERANCE` either way.
pub(crate) fn off_shape(sw: u32, sh: u32, w: u32, h: u32) -> bool {
    if sw == 0 || sh == 0 || w == 0 || h == 0 {
        return false;
    }
    let ratio = (sw as f32 / sh as f32) / (w as f32 / h as f32);
    !(1.0 / (1.0 + CONTAIN_TOLERANCE)..=1.0 + CONTAIN_TOLERANCE).contains(&ratio)
}

/// The whole scan in a `w` x `h` well, never cut and never stretched: it is
/// scaled to fit (a full box scan, front and spine and back, or a square
/// Japanese cover in a tall case) and the rest of the well is `bg` (the
/// case's own colour), opaque. Transparent parts of the scan show `bg` too.
pub(crate) fn fit_label_contain_rgba(src: &[u8], sw: u32, sh: u32, w: u32, h: u32, bg: [u8; 3]) -> Option<Vec<u8>> {
    if sw == 0 || sh == 0 || w == 0 || h == 0 || src.len() < (sw * sh * 4) as usize {
        return None;
    }
    let k = (w as f32 / sw as f32).min(h as f32 / sh as f32);
    let (iw, ih) = (((sw as f32 * k).round() as u32).clamp(1, w), ((sh as f32 * k).round() as u32).clamp(1, h));
    let scaled = crate::native_assets::resample(src, sw, sh, iw, ih);
    let (ox, oy) = ((w - iw) / 2, (h - ih) / 2);
    let mut out = Vec::with_capacity((w * h * 4) as usize);
    for _ in 0..w * h {
        out.extend_from_slice(&[bg[0], bg[1], bg[2], 255]);
    }
    for y in 0..ih {
        for x in 0..iw {
            let s = ((y * iw + x) * 4) as usize;
            let d = (((y + oy) * w + x + ox) * 4) as usize;
            let a = scaled[s + 3] as u32;
            for c in 0..3 {
                out[d + c] = ((scaled[s + c] as u32 * a + bg[c] as u32 * (255 - a) + 127) / 255) as u8;
            }
        }
    }
    Some(out)
}

pub(crate) fn fit_label_rgba(src: &[u8], sw: u32, sh: u32, w: u32, h: u32) -> Option<Vec<u8>> {
    if sw == 0 || sh == 0 || w == 0 || h == 0 {
        return None;
    }
    let ratio = (sw as f32 / sh as f32) / (w as f32 / h as f32);
    let keep = ratio.clamp(1.0 / LABEL_SQUEEZE, LABEL_SQUEEZE);
    // The part of the scan shown: centred, of aspect well * keep.
    let aspect = w as f32 / h as f32 * keep;
    let (cw, ch) = if sw as f32 / sh as f32 > aspect {
        (((sh as f32 * aspect).round() as u32).clamp(1, sw), sh)
    } else {
        (sw, ((sw as f32 / aspect).round() as u32).clamp(1, sh))
    };
    let (ox, oy) = ((sw - cw) / 2, (sh - ch) / 2);
    let mut part = Vec::with_capacity((cw * ch * 4) as usize);
    for y in oy..oy + ch {
        let row = ((y * sw + ox) * 4) as usize;
        part.extend_from_slice(&src[row..row + (cw * 4) as usize]);
    }
    Some(crate::native_assets::resample(&part, cw, ch, w, h))
}

pub(crate) fn cover_rgba(src: &[u8], sw: u32, sh: u32, w: u32, h: u32) -> Option<Vec<u8>> {
    if sw == 0 || sh == 0 {
        return None;
    }

    let scale = (w as f32 / sw as f32).max(h as f32 / sh as f32);
    if scale > 1.0 {
        return Some(enlarge(src, sw, sh, w, h, scale));
    }
    let ox = (sw as f32 - w as f32 / scale) / 2.0;
    let oy = (sh as f32 - h as f32 / scale) / 2.0;

    let mut out = vec![0u8; (w * h * 4) as usize];
    for y in 0..h {
        let y0 = oy + y as f32 / scale;
        let y1 = oy + (y + 1) as f32 / scale;
        for x in 0..w {
            let x0 = ox + x as f32 / scale;
            let x1 = ox + (x + 1) as f32 / scale;
            let px = box_average(src, sw, sh, x0, y0, x1, y1);
            out[((y * w + x) * 4) as usize..][..4].copy_from_slice(&px);
        }
    }
    Some(out)
}

/// Cover by enlarging: a box average would blend neighbouring source pixels
/// unweighted and soften the art, so crop the centre and Mitchell-filter it.
fn enlarge(src: &[u8], sw: u32, sh: u32, w: u32, h: u32, scale: f32) -> Vec<u8> {
    let cw = ((w as f32 / scale).round() as u32).clamp(1, sw);
    let ch = ((h as f32 / scale).round() as u32).clamp(1, sh);
    let (cx, cy) = ((sw - cw) / 2, (sh - ch) / 2);
    let mut crop = Vec::with_capacity((cw * ch * 4) as usize);
    for y in cy..cy + ch {
        let row = ((y * sw + cx) * 4) as usize;
        crop.extend_from_slice(&src[row..row + (cw * 4) as usize]);
    }
    crate::native_assets::resample(&crop, cw, ch, w, h)
}

fn box_average(src: &[u8], sw: u32, sh: u32, x0: f32, y0: f32, x1: f32, y1: f32) -> [u8; 4] {
    let xa = (x0.floor().max(0.0) as u32).min(sw - 1);
    let ya = (y0.floor().max(0.0) as u32).min(sh - 1);
    let xb = ((x1.ceil() as u32).max(xa + 1)).min(sw);
    let yb = ((y1.ceil() as u32).max(ya + 1)).min(sh);

    let mut acc = [0u32; 4];
    let mut n = 0u32;
    for y in ya..yb {
        for x in xa..xb {
            let i = ((y * sw + x) * 4) as usize;
            for c in 0..4 {
                acc[c] += src[i + c] as u32;
            }
            n += 1;
        }
    }
    let mut out = [0u8; 4];
    for c in 0..4 {
        out[c] = ((acc[c] + n / 2) / n) as u8;
    }
    out
}

pub(crate) fn decode(path: &Path) -> Option<(Vec<u8>, u32, u32)> {
    let bytes = std::fs::read(path).ok()?;
    decode_png_bytes(&bytes)
}

pub fn decode_png_bytes(bytes: &[u8]) -> Option<(Vec<u8>, u32, u32)> {
    let orientation = exif_chunk(bytes).and_then(exif_orientation).unwrap_or(1);
    let mut dec = png::Decoder::new(bytes);
    dec.set_transformations(png::Transformations::normalize_to_color8());
    dec.set_limits(png::Limits { bytes: 64 << 20 });

    let mut reader = dec.read_info().ok()?;
    let mut buf = vec![0u8; reader.output_buffer_size()];
    let info = reader.next_frame(&mut buf).ok()?;
    let src = &buf[..info.buffer_size()];
    let n = (info.width * info.height) as usize;

    let mut rgba = vec![255u8; n * 4];
    match info.color_type {
        png::ColorType::Rgba => rgba.copy_from_slice(src),
        png::ColorType::Rgb => {
            for i in 0..n {
                rgba[i * 4..i * 4 + 3].copy_from_slice(&src[i * 3..i * 3 + 3]);
            }
        }
        png::ColorType::Grayscale => {
            for i in 0..n {
                rgba[i * 4..i * 4 + 3].fill(src[i]);
            }
        }
        png::ColorType::GrayscaleAlpha => {
            for i in 0..n {
                rgba[i * 4..i * 4 + 3].fill(src[i * 2]);
                rgba[i * 4 + 3] = src[i * 2 + 1];
            }
        }
        png::ColorType::Indexed => return None,
    }
    Some(orient(rgba, info.width, info.height, orientation))
}

fn exif_chunk(png: &[u8]) -> Option<&[u8]> {
    let mut at = 8;
    loop {
        let len = u32::from_be_bytes(png.get(at..at + 4)?.try_into().ok()?) as usize;
        let kind = png.get(at + 4..at + 8)?;
        match kind {
            b"eXIf" => return png.get(at + 8..at + 8 + len),
            b"IDAT" | b"IEND" => return None,
            _ => at += 12 + len,
        }
    }
}

fn exif_orientation(exif: &[u8]) -> Option<u16> {
    let big = match exif.get(..2)? {
        b"MM" => true,
        b"II" => false,
        _ => return None,
    };
    let u16_at = |i: usize| {
        let b: [u8; 2] = exif.get(i..i + 2)?.try_into().ok()?;
        Some(if big {
            u16::from_be_bytes(b)
        } else {
            u16::from_le_bytes(b)
        })
    };
    let u32_at = |i: usize| {
        let b: [u8; 4] = exif.get(i..i + 4)?.try_into().ok()?;
        Some(if big {
            u32::from_be_bytes(b)
        } else {
            u32::from_le_bytes(b)
        })
    };
    let ifd = u32_at(4)? as usize;
    let count = u16_at(ifd)? as usize;
    (0..count)
        .map(|n| ifd + 2 + n * 12)
        .find(|&e| u16_at(e) == Some(0x0112))
        .and_then(|e| u16_at(e + 8))
}

fn orient(src: Vec<u8>, w: u32, h: u32, orientation: u16) -> (Vec<u8>, u32, u32) {
    if !(2..=8).contains(&orientation) {
        return (src, w, h);
    }
    let (dw, dh) = if orientation >= 5 { (h, w) } else { (w, h) };
    let mut out = vec![0u8; src.len()];
    for y in 0..dh {
        for x in 0..dw {
            let (sx, sy) = match orientation {
                2 => (w - 1 - x, y),
                3 => (w - 1 - x, h - 1 - y),
                4 => (x, h - 1 - y),
                5 => (y, x),
                6 => (y, h - 1 - x),
                7 => (w - 1 - y, h - 1 - x),
                _ => (w - 1 - y, x),
            };
            let s = ((sy * w + sx) * 4) as usize;
            let d = ((y * dw + x) * 4) as usize;
            out[d..d + 4].copy_from_slice(&src[s..s + 4]);
        }
    }
    (out, dw, dh)
}

pub(crate) fn render_svg(svg: &str, w: u32, h: u32) -> Option<Vec<u8>> {
    let tree = usvg::Tree::from_str(svg, &usvg::Options::default()).ok()?;
    let mut pixmap = resvg::tiny_skia::Pixmap::new(w, h)?;
    let size = tree.size();
    let scale =
        resvg::tiny_skia::Transform::from_scale(w as f32 / size.width(), h as f32 / size.height());
    resvg::render(&tree, scale, &mut pixmap.as_mut());
    let mut rgba = pixmap.data().to_vec();
    unpremultiply(&mut rgba);
    Some(rgba)
}

fn unpremultiply(rgba: &mut [u8]) {
    for px in rgba.chunks_exact_mut(4) {
        let a = px[3];
        if a == 0 || a == 255 {
            continue;
        }
        for c in &mut px[..3] {
            *c = ((*c as u32 * 255 + a as u32 / 2) / a as u32).min(255) as u8;
        }
    }
}

#[cfg(test)]
mod contain_tests {
    use super::*;

    /// A white scan with a red frame (a sixteenth of its long side wide), so
    /// a cut edge is visible and the frame survives the down-scale.
    fn framed(sw: u32, sh: u32) -> Vec<u8> {
        let t = sw.max(sh) / 16;
        let mut v = vec![255u8; (sw * sh * 4) as usize];
        for y in 0..sh {
            for x in 0..sw {
                if x < t || y < t || x >= sw - t || y >= sh - t {
                    let i = ((y * sw + x) * 4) as usize;
                    v[i..i + 3].copy_from_slice(&[200, 0, 0]);
                }
            }
        }
        v
    }

    /// Whether the red frame reaches each well edge (top, bottom, left,
    /// right): some strongly red pixel in the outer two rows / columns.
    fn frame_edges(out: &[u8], w: u32, h: u32) -> [bool; 4] {
        let red = |x: u32, y: u32| {
            let p = &out[((y * w + x) * 4) as usize..][..3];
            p[0] > 150 && p[1] < 80
        };
        // Middle stretch only: a frame's top rows would otherwise
        // count as its sides in the corners.
        let any_row = |y| (w / 4..w - w / 4).any(|x| red(x, y));
        let any_col = |x| (h / 4..h - h / 4).any(|y| red(x, y));
        [any_row(0) || any_row(1), any_row(h - 1) || any_row(h - 2),
         any_col(0) || any_col(1), any_col(w - 1) || any_col(w - 2)]
    }

    /// The Saturn well is 240 x 405 (0.5926). Whatever shape the scan has,
    /// all four edges of its frame survive; the bars are the case colour.
    #[test]
    fn the_whole_scan_shows_at_three_aspect_ratios() {
        let (w, h) = (240u32, 405u32);
        let bg = [34u8, 34, 38];
        // Full box scan (front + spine + back, wide), a square Japanese
        // cover, a very tall strip.
        for (sw, sh) in [(1000u32, 600u32), (512, 512), (200, 700)] {
            let out = fit_label_contain_rgba(&framed(sw, sh), sw, sh, w, h, bg).unwrap();
            assert_eq!(out.len(), (w * h * 4) as usize);
            assert!(out.chunks_exact(4).all(|p| p[3] == 255), "{sw}x{sh} opaque");
            let wide = sw as f32 / sh as f32 > w as f32 / h as f32;
            let e = frame_edges(&out, w, h);
            if wide {
                assert!(e[2] && e[3], "{sw}x{sh}: left and right edges kept {e:?}");
                // Letterbox bars above and below, in the case colour.
                assert_eq!(&out[0..3], &bg, "{sw}x{sh} top bar");
                assert_eq!(&out[(((h - 1) * w) * 4) as usize..][..3], &bg, "{sw}x{sh} bottom bar");
            } else {
                assert!(e[0] && e[1], "{sw}x{sh}: top and bottom edges kept {e:?}");
                assert_eq!(&out[((h / 2 * w) * 4) as usize..][..3], &bg, "{sw}x{sh} left bar");
            }
        }
    }

    /// The old fit cut the sides of the same wide scan; contain does not.
    #[test]
    fn the_old_fit_lost_what_contain_keeps() {
        let (sw, sh) = (512u32, 512u32);
        let old = fit_label_rgba(&framed(sw, sh), sw, sh, 240, 405).unwrap();
        let old_edges = frame_edges(&old, 240, 405);
        assert!(!old_edges[2] && !old_edges[3], "the old fit cut the square cover's sides: {old_edges:?}");
        let new = fit_label_contain_rgba(&framed(sw, sh), sw, sh, 240, 405, [34, 34, 38]).unwrap();
        let e = frame_edges(&new, 240, 405);
        assert!(e[2] && e[3]);
    }

    #[test]
    fn a_scan_of_the_wells_shape_is_left_to_the_plain_fit() {
        assert!(!off_shape(512, 864, 240, 405));
        assert!(!off_shape(512, 852, 240, 405));
        assert!(off_shape(512, 512, 240, 405));
        assert!(off_shape(1000, 600, 240, 405));
        assert!(off_shape(300, 864, 240, 405));
    }

    #[test]
    fn transparent_parts_of_a_scan_show_the_case_colour() {
        let src = vec![0u8; 100 * 100 * 4];
        let out = fit_label_contain_rgba(&src, 100, 100, 50, 80, [10, 20, 30]).unwrap();
        assert!(out.chunks_exact(4).all(|p| p == [10, 20, 30, 255]));
    }
}

#[cfg(test)]
mod fit_label_tests {
    use super::fit_label_rgba;

    /// A scan 1.4x wider than the well keeps its sides (squeezed, not cut).
    #[test]
    fn a_wide_scan_keeps_its_sides() {
        let (sw, sh) = (280u32, 100u32);
        let mut src = vec![255u8; (sw * sh * 4) as usize];
        for y in 0..sh { for x in [0u32, sw - 1] {
            let i = ((y * sw + x) * 4) as usize; src[i..i + 3].copy_from_slice(&[0, 0, 0]);
        } }
        let out = fit_label_rgba(&src, sw, sh, 200, 100).unwrap();
        let px = |x: u32| out[((50 * 200 + x) * 4) as usize];
        assert!(px(0) < 200 && px(199) < 200, "edges kept: {} {}", px(0), px(199));
    }

    /// Far wider than LABEL_SQUEEZE, only the excess is cut, evenly.
    #[test]
    fn a_very_wide_scan_is_cut_evenly() {
        let out = fit_label_rgba(&vec![128u8; 600 * 100 * 4], 600, 100, 200, 100).unwrap();
        assert_eq!(out.len(), 200 * 100 * 4);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn enlarged_labels_are_filtered_like_the_panel_upscale() {
        // A 264x136 GBA label at the KONKR's 4/3: what beta7 got by
        // Mitchell-filtering the whole 1x cart, not a softer box blend.
        let (sw, sh) = (264, 136);
        let src: Vec<u8> = (0..sw * sh)
            .flat_map(|i| {
                let (x, y) = (i % sw, i / sw);
                let v = if (x / 3 + y / 5) % 2 == 0 { 20 } else { 230 };
                [v, 255 - v, (x * 7) as u8, 255]
            })
            .collect();
        let covered = cover_rgba(&src, sw, sh, 352, 181).unwrap();
        assert_eq!(covered, crate::native_assets::resample(&src, sw, sh, 352, 181));
    }
}
