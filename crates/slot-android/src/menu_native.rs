//! slot.'s colours and text faces for the pages Android draws (package M1 of
//! docs/menu-unify/SPEC.md). Kotlin side: `fyi.slot.konkr.ui.MenuNative`.
//!
//! CPU only and safe on any thread: the fonts are `OnceLock`s, the button art
//! cache is behind a mutex and the density override is thread-local, so the
//! renderer's own faces are not touched.
// Only the Android JNI entries call in; host builds run the tests alone.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use jni::objects::{JObject, JString};
use jni::sys::{jbyteArray, jfloat, jint, jintArray};
use jni::JNIEnv;
use slot_ui::{density, Face, UndoFace};

/// Heading, row label or value: `quick_value_face(text, true)`.
const KIND_TEXT: i32 = 0;
/// A dim value: `quick_value_face(text, false)`.
const KIND_DIM: i32 = 1;
/// A keycap and its word, the text given as `key\u{1f}label`. The key is drawn
/// as given: Kotlin applies Swap Menu A/B before the call.
const KIND_LEGEND: i32 = 2;
/// The left/right keys and a word.
const KIND_ARROWS: i32 = 3;
const KIND_CARET_LEFT: i32 = 4;
const KIND_CARET_RIGHT: i32 = 5;

const MAX_CHARS: usize = 200;
const KEY_SEPARATOR: char = '\u{1f}';

/// Ground, bar, ink and dim ink as ARGB. Ground and bar follow the theme.
fn palette() -> [i32; 4] {
    [
        argb(slot_ui::opening()),
        argb(slot_ui::edge()),
        opaque(slot_ui::MENU_INK),
        opaque(slot_ui::DIM_INK),
    ]
}

fn opaque([r, g, b]: [u8; 3]) -> i32 {
    i32::from_be_bytes([0xff, r, g, b])
}

fn argb(colour: [f32; 4]) -> i32 {
    let [r, g, b, a] = colour.map(|c| (c * 255.0).round().clamp(0.0, 255.0) as u8);
    i32::from_be_bytes([a, r, g, b])
}

/// The face for `text`, at the current density. None for a kind or a text
/// that is refused.
fn face(text: &str, kind: i32) -> Option<UndoFace> {
    if text.chars().nth(MAX_CHARS).is_some() {
        return None;
    }
    let face = match kind {
        KIND_TEXT => slot_ui::quick_value_face(text, true),
        KIND_DIM => slot_ui::quick_value_face(text, false),
        KIND_LEGEND => {
            let (key, label) = text.split_once(KEY_SEPARATOR)?;
            if key.is_empty() || label.is_empty() || label.contains(KEY_SEPARATOR) {
                return None;
            }
            slot_ui::hint_face(key, label)
        }
        KIND_ARROWS => slot_ui::arrows_hint_face(text),
        KIND_CARET_LEFT => slot_ui::quick_caret_face(false),
        KIND_CARET_RIGHT => slot_ui::quick_caret_face(true),
        _ => return None,
    };
    // A font that failed to load gives an empty face.
    (!face.rgba.is_empty()).then_some(face)
}

/// Width and height in texels (little-endian u32 each), then straight-alpha
/// RGBA. `scale` is texels per canvas pixel (the panel's density); zero or
/// less takes the density the engine set.
fn text_face(text: &str, kind: i32, scale: f32) -> Option<Vec<u8>> {
    let scale = if scale.is_finite() && scale > 0.0 {
        scale.clamp(1.0, 4.0)
    } else {
        density::scale()
    };
    density::with_scale(scale, || {
        let face = face(text, kind)?;
        let (w, h) = face.texels();
        let mut out = Vec::with_capacity(8 + face.rgba.len());
        out.extend_from_slice(&w.to_le_bytes());
        out.extend_from_slice(&h.to_le_bytes());
        out.extend_from_slice(&face.rgba);
        Some(out)
    })
}

/// MenuNative.palette()
#[unsafe(no_mangle)]
pub extern "system" fn Java_fyi_slot_konkr_ui_MenuNative_palette(
    env: JNIEnv<'_>,
    _class: JObject<'_>,
) -> jintArray {
    let Ok(array) = env.new_int_array(4) else { return std::ptr::null_mut() };
    if env.set_int_array_region(&array, 0, &palette()).is_err() {
        return std::ptr::null_mut();
    }
    array.into_raw()
}

/// MenuNative.textFace(text, kind, scale), null when refused.
#[unsafe(no_mangle)]
pub extern "system" fn Java_fyi_slot_konkr_ui_MenuNative_textFace(
    mut env: JNIEnv<'_>,
    _class: JObject<'_>,
    text: JString<'_>,
    kind: jint,
    scale: jfloat,
) -> jbyteArray {
    let Ok(text) = env.get_string(&text).map(|s| s.to_string_lossy().into_owned()) else {
        return std::ptr::null_mut();
    };
    // A panic must not cross into Java: it would end the app.
    let bytes = std::panic::catch_unwind(move || text_face(&text, kind, scale)).ok().flatten();
    bytes
        .and_then(|bytes| env.byte_array_from_slice(&bytes).ok())
        .map_or(std::ptr::null_mut(), |array| array.into_raw())
}

#[cfg(test)]
mod tests {
    use super::*;
    use slot_store::Theme;

    fn split(bytes: &[u8]) -> (u32, u32, &[u8]) {
        let w = u32::from_le_bytes(bytes[..4].try_into().unwrap());
        let h = u32::from_le_bytes(bytes[4..8].try_into().unwrap());
        (w, h, &bytes[8..])
    }

    fn sample(kind: i32) -> &'static str {
        match kind {
            KIND_LEGEND => "A\u{1f}Select",
            KIND_ARROWS => "Change",
            _ => "SNES ROM Folder",
        }
    }

    #[test]
    fn each_kind_gives_a_face_whose_header_matches_its_pixels() {
        for scale in [1.0, 4.0 / 3.0, 2.25] {
            for kind in KIND_TEXT..=KIND_CARET_RIGHT {
                let bytes = text_face(sample(kind), kind, scale).unwrap();
                let (w, h, rgba) = split(&bytes);
                assert!(w > 0 && h > 0, "kind {kind} at {scale}");
                assert_eq!(rgba.len(), (w * h * 4) as usize, "kind {kind} at {scale}");
                assert!(rgba.chunks_exact(4).any(|p| p[3] > 0), "kind {kind} is visible");
            }
        }
        assert!(text_face("x", 6, 1.0).is_none() && text_face("x", -1, 1.0).is_none());
    }

    #[test]
    fn rows_are_slots_own_quick_value_faces() {
        for scale in [1.0, 4.0 / 3.0] {
            for (kind, lit) in [(KIND_TEXT, true), (KIND_DIM, false)] {
                let ours = text_face("Cloud Saves", kind, scale).unwrap();
                let theirs = density::with_scale(scale, || slot_ui::quick_value_face("Cloud Saves", lit));
                assert_eq!(split(&ours).2, theirs.rgba.as_slice());
                assert_eq!(split(&ours).1, (40.0 * scale).round() as u32);
            }
        }
    }

    #[test]
    fn the_scale_sizes_the_texels_and_zero_takes_the_engines() {
        let at = |scale| split(&text_face("Back", KIND_TEXT, scale).unwrap()).1;
        assert_eq!((at(1.0), at(2.0)), (40, 80));
        assert_eq!((at(0.5), at(9.0)), (40, 160), "clamped like set_scale");
        density::with_scale(1.5, || {
            assert_eq!((at(0.0), at(-1.0), at(f32::NAN)), (60, 60, 60));
            at(2.0);
            assert_eq!(density::scale(), 1.5, "the caller's density is put back");
        });
    }

    #[test]
    fn over_long_text_is_refused_by_characters_not_bytes() {
        assert!(text_face(&"é".repeat(MAX_CHARS), KIND_TEXT, 1.0).is_some());
        for kind in KIND_TEXT..=KIND_CARET_RIGHT {
            assert!(text_face(&"a".repeat(MAX_CHARS + 1), kind, 1.0).is_none(), "kind {kind}");
        }
    }

    #[test]
    fn a_legend_needs_one_key_and_one_label() {
        for bad in ["", "A", "A Select", "\u{1f}Select", "A\u{1f}", "A\u{1f}Select\u{1f}Back"] {
            assert!(text_face(bad, KIND_LEGEND, 1.0).is_none(), "{bad:?}");
        }
        for good in ["B\u{1f}Back", "START\u{1f}Refresh", "L1 R1\u{1f}Page"] {
            assert!(text_face(good, KIND_LEGEND, 1.0).is_some(), "{good:?}");
        }
    }

    #[test]
    fn the_palette_is_the_shelfs_default_theme_or_theme_txt() {
        let rgb = |[r, g, b]: [u8; 3]| i32::from_be_bytes([0xff, r, g, b]);
        let parsed = Theme::parse("opening #102030\nedge a0b0c0\n");
        for theme in [parsed, Theme::default()] {
            // The theme is process-wide and engine tests set it too: retry
            // until a read was not overtaken.
            let got = (0..100).find_map(|_| {
                slot_ui::set_theme(theme);
                let got = (palette(), argb(slot_ui::opening()), argb(slot_ui::edge()));
                (got.1 == rgb(theme.opening) && got.0[0] == got.1 && got.0[1] == got.2).then_some(got.0)
            });
            let got = got.expect("the palette follows the theme");
            assert_eq!(got, [rgb(theme.opening), rgb(theme.edge), rgb([0xf6, 0xf4, 0xef]), rgb([0x9a, 0x9a, 0xa4])]);
        }
    }
}
