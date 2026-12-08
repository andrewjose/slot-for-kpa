//! Band Colour: recolours the console bar's bitmaps (the slot a cartridge
//! goes into, with the clock and battery) while keeping their shading.
//!
//! Each opaque pixel keeps its brightness; its colour becomes the preset's,
//! so the bevels, the mouth and the shadows read as before. Bright pixels
//! (the Light theme) ease toward white so the bar stays a light bar.

/// Recolours `rgba` (straight alpha, 4 bytes a pixel) toward `rgb`. Alpha
/// is never touched.
pub fn tint_band(rgba: &mut [u8], rgb: [u8; 3]) {
    let c = rgb.map(|v| v as f32 / 255.0);
    for px in rgba.chunks_exact_mut(4) {
        let l = (0.2126 * px[0] as f32 + 0.7152 * px[1] as f32 + 0.0722 * px[2] as f32) / 255.0;
        // A dark bar becomes a dark shade of the colour; the preset itself
        // shows at a bar-grey brightness of about 0.5.
        let k = l / 0.5;
        for i in 0..3 {
            let base = if k <= 1.0 { c[i] * k } else { c[i] + (1.0 - c[i]) * (k - 1.0).min(1.0) };
            px[i] = (base.clamp(0.0, 1.0) * 255.0).round() as u8;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn alpha_is_untouched_and_the_hue_follows_the_preset() {
        let mut px = vec![0x24, 0x24, 0x29, 77, 0x80, 0x80, 0x80, 255];
        tint_band(&mut px, [0x2a, 0x5d, 0xd8]);
        assert_eq!((px[3], px[7]), (77, 255));
        assert!(px[2] > px[0], "a blue bar is bluer than red: {px:?}");
        for (got, want) in px[4..7].iter().zip([0x2a, 0x5d, 0xd8]) {
            assert!((*got as i32 - want as i32).abs() <= 3, "mid grey takes the preset: {px:?}");
        }
    }
    #[test]
    fn brightness_ordering_is_kept_and_light_bars_stay_light() {
        let mut px = vec![20, 20, 20, 255, 60, 60, 60, 255, 230, 230, 230, 255];
        tint_band(&mut px, [0xc8, 0x2b, 0x2b]);
        let l = |i: usize| px[i] as u32 + px[i + 1] as u32 + px[i + 2] as u32;
        assert!(l(0) < l(4) && l(4) < l(8));
        assert!(px[8] > 200 && px[9] > 150, "a light bar eases toward white: {px:?}");
    }
}
