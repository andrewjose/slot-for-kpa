//! Settings > Interface > Band Colour > Custom: a hex colour typed on an
//! on-screen keypad, driven by the controller like Cart Studio's Search
//! keyboard (0-9 and A-F, DEL and OK). The typed digits are checked with
//! `settings::parse_hex_colour`; a bad entry stays on the page with a
//! message under the field instead of being applied.
use super::*;
use crate::settings::{format_hex_colour, parse_hex_colour};

/// Six keys a row: the sixteen digits, then delete and OK.
const KEYS: [char; 18] = [
    '0', '1', '2', '3', '4', '5',
    '6', '7', '8', '9', 'A', 'B',
    'C', 'D', 'E', 'F', '<', '>',
];
const COLS: usize = 6;
/// Most digits a colour has.
const DIGITS_MAX: usize = 6;
const TITLE: &str = "BAND COLOUR";
const PLACEHOLDER: &str = "#RRGGBB";

fn key_face(key: char) -> String {
    match key { '<' => "DEL".to_owned(), '>' => "OK".to_owned(), c => c.to_string() }
}

/// What a key did to the page.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum HexResult {
    Nothing,
    /// B: leave the page without a change.
    Cancel,
    /// OK on a valid colour.
    Done([u8; 3]),
}

/// The Custom colour page: the digits typed so far and the key chosen.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct HexEntry {
    pub(super) digits: String,
    pub(super) key: usize,
    pub(super) error: Option<&'static str>,
    /// The Interface row to return to.
    pub(super) row: usize,
    /// The band colour before Custom was stepped onto (restored on B when no
    /// custom colour exists yet).
    pub(super) previous: crate::settings::BandColour,
}

impl HexEntry {
    pub(super) fn new(current: Option<[u8; 3]>, row: usize, previous: crate::settings::BandColour) -> Self {
        let digits = current.map(|c| format_hex_colour(c)[1..].to_owned()).unwrap_or_default();
        Self { digits, key: 0, error: None, row, previous }
    }

    /// The text of the field.
    pub(super) fn field(&self) -> String {
        if self.digits.is_empty() { PLACEHOLDER.to_owned() } else { format!("#{}", self.digits) }
    }

    /// The colour typed so far, once it is a whole one: shown as a swatch.
    pub(super) fn preview(&self) -> Option<[u8; 3]> { parse_hex_colour(&self.digits).ok() }

    fn type_digit(&mut self, c: char) {
        self.error = None;
        if self.digits.len() < DIGITS_MAX { self.digits.push(c.to_ascii_uppercase()); }
    }

    fn delete(&mut self) { self.error = None; self.digits.pop(); }

    fn confirm(&mut self) -> HexResult {
        match parse_hex_colour(&self.digits) {
            Ok(rgb) => HexResult::Done(rgb),
            Err(message) => { self.error = Some(message); HexResult::Nothing }
        }
    }

    /// A key code (Android's): the pad moves over the keys, A presses one,
    /// X deletes, B leaves. A physical keyboard's digits, A-F, Backspace and
    /// Enter work too.
    pub(super) fn key(&mut self, code: i32) -> HexResult {
        match code {
            97 | 108 => return HexResult::Cancel,
            19 => self.key = (self.key + KEYS.len() - COLS) % KEYS.len(),
            20 => self.key = (self.key + COLS) % KEYS.len(),
            21 => self.key = (self.key / COLS) * COLS + (self.key % COLS + COLS - 1) % COLS,
            22 => self.key = (self.key / COLS) * COLS + (self.key % COLS + 1) % COLS,
            99 | 67 => self.delete(),
            66 | 160 => return self.confirm(),
            96 => match KEYS[self.key] {
                '<' => self.delete(),
                '>' => return self.confirm(),
                c => self.type_digit(c),
            },
            7..=16 => self.type_digit(char::from(b'0' + (code - 7) as u8)),
            29..=34 => self.type_digit(char::from(b'A' + (code - 29) as u8)),
            _ => {}
        }
        HexResult::Nothing
    }
}

impl Engine {
    /// Opens the Custom colour page over the Interface page's `row`.
    pub(super) fn open_hex_entry(&mut self, row: usize, previous: crate::settings::BandColour) {
        self.hex_entry = Some(HexEntry::new(self.settings.band_hex, row, previous));
        self.overlay = ShelfOverlay::HexEntry;
    }

    pub(super) fn hex_entry_key(&mut self, code: i32) {
        let Some(entry) = self.hex_entry.as_mut() else {
            self.overlay = ShelfOverlay::None;
            return;
        };
        let (row, previous) = (entry.row, entry.previous);
        match entry.key(code) {
            HexResult::Nothing => {}
            HexResult::Cancel => {
                // Backing out of a first try leaves the bars as they were:
                // the colour before Custom is back, and drawn again.
                if self.settings.band_hex.is_none() {
                    self.settings.band_colour = if previous == crate::settings::BandColour::Custom {
                        crate::settings::BandColour::Default
                    } else { previous };
                    self.apply_band_colour();
                    self.persist_settings();
                }
                self.hex_entry = None;
                self.overlay = ShelfOverlay::GeneralSettings { row };
            }
            HexResult::Done(rgb) => {
                self.settings.band_hex = Some(rgb);
                self.settings.band_colour = crate::settings::BandColour::Custom;
                self.refresh_band_hex_face();
                self.apply_band_colour();
                self.persist_settings();
                self.hex_entry = None;
                self.overlay = ShelfOverlay::GeneralSettings { row };
            }
        }
    }

    /// The Interface row's value: the chosen hex, in place of CUSTOM.
    pub(super) fn refresh_band_hex_face(&mut self) {
        let Some(rgb) = self.settings.band_hex else { return };
        let face = quick_value_face(&format_hex_colour(rgb), true);
        self.band_hex_face = Some(
            if let Some((tex, _, _)) = self.band_hex_face {
                self.gpu.update_face(tex, &face);
                (tex, face.w, face.h)
            } else {
                (self.gpu.create_face(&face), face.w, face.h)
            });
    }

    /// Before drawing: the faces of the page.
    pub(super) fn prepare_hex_entry(&mut self) {
        let Some(entry) = self.hex_entry.as_ref().filter(|_| matches!(self.overlay, ShelfOverlay::HexEntry)) else { return };
        let mut texts = vec![(TITLE.to_owned(), true), (entry.field(), !entry.digits.is_empty())];
        if let Some(error) = entry.error { texts.push((error.to_owned(), true)); }
        texts.push(("3 or 6 digits, with or without #".to_owned(), false));
        for key in KEYS { texts.push((key_face(key), true)); }
        for (text, lit) in texts { self.controls_face(&text, lit); }
        for (key, label) in [("B", "BACK"), ("X", "DELETE"), ("A", "TYPE")] { self.controls_hint(key, label); }
    }

    pub(super) fn draw_hex_entry(&self, out: &mut Vec<Draw>) {
        let Some(entry) = self.hex_entry.as_ref() else { return };
        self.draw_menu_ground(0.0, out);
        let width = out_w() as f32;
        let fade = slot_ui::ease((self.menu_opened.elapsed().as_secs_f32() / 0.16).clamp(0.0, 1.0));
        let face = |text: &str, lit: bool| self.controls_faces.get(&Self::face_key(text, lit)).copied();
        self.draw_page_title(out, TITLE, fade);
        let (x0, x1) = (60.0, width - 60.0);
        let col = x1 - x0;
        // The field and, beside it, the colour typed so far.
        let swatch = 44.0;
        let field_w = col - swatch - 12.0;
        out.push(Draw::Rect { x: x0 - 6.0, y: 78.0, w: field_w + 12.0, h: 44.0, colour: { let mut c = edge(); c[3] *= 0.6 * fade; c } });
        if let Some((tex, w, h)) = face(&entry.field(), !entry.digits.is_empty()) {
            let scale = 0.7f32.min((field_w - 8.0) / w.max(1) as f32);
            out.push(Draw::Tex { x: x0, y: 84.0, w: w as f32 * scale, h: h as f32 * scale, tex, alpha: fade });
        }
        let sx = x0 + field_w + 12.0;
        out.push(Draw::Rect { x: sx - 2.0, y: 76.0, w: swatch + 4.0, h: 48.0, colour: { let mut c = edge(); c[3] *= fade; c } });
        if let Some([r, g, b]) = entry.preview() {
            out.push(Draw::Rect { x: sx, y: 78.0, w: swatch, h: 44.0,
                colour: [f32::from(r) / 255.0, f32::from(g) / 255.0, f32::from(b) / 255.0, fade] });
        }
        // The message under the field: the mistake, or what is accepted.
        let (note, lit) = match entry.error {
            Some(error) => (error.to_owned(), true),
            None => ("3 or 6 digits, with or without #".to_owned(), false),
        };
        if let Some((tex, w, h)) = face(&note, lit) {
            let scale = 0.5f32.min(col / w.max(1) as f32);
            out.push(Draw::Tex { x: x0, y: 132.0, w: w as f32 * scale, h: h as f32 * scale, tex, alpha: fade });
        }
        // The keypad.
        let (key_w, key_h) = (col / COLS as f32, 46.0);
        for (k, key) in KEYS.iter().enumerate() {
            let (cx, cy) = (x0 + (k % COLS) as f32 * key_w, 180.0 + (k / COLS) as f32 * (key_h + 6.0));
            let chosen = k == entry.key;
            out.push(Draw::Rect { x: cx + 2.0, y: cy, w: key_w - 4.0, h: key_h,
                colour: { let mut c = edge(); c[3] *= if chosen { fade } else { 0.35 * fade }; c } });
            if let Some((tex, w, h)) = face(&key_face(*key), true) {
                let scale = 0.6f32.min((key_w - 8.0) / w.max(1) as f32);
                let (dw, dh) = (w as f32 * scale, h as f32 * scale);
                out.push(Draw::Tex { x: cx + (key_w - dw) / 2.0, y: cy + (key_h - dh) / 2.0, w: dw, h: dh, tex,
                    alpha: if chosen { fade } else { 0.7 * fade } });
            }
        }
        out.push(Draw::Rect { x: 0.0, y: 420.0, w: width, h: 60.0, colour: opening() });
        let hints: Vec<(slot_gfx::TexId, u32)> = [("B", "BACK"), ("X", "DELETE"), ("A", "TYPE")].iter()
            .filter_map(|key| self.controls_hint_faces.get(key).copied()).collect();
        for (tex, w, x) in centred_hints(&hints, LEGEND_GAP) {
            out.push(Draw::Tex { x, y: self.legend_y(), w: w as f32, h: HINT_H as f32, tex, alpha: fade });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn type_str(e: &mut HexEntry, s: &str) {
        for c in s.chars() {
            let i = KEYS.iter().position(|k| *k == c.to_ascii_uppercase()).unwrap();
            e.key = i;
            e.key(96);
        }
    }

    #[test]
    fn typing_then_ok_gives_the_colour() {
        let mut e = HexEntry::new(None, 3, crate::settings::BandColour::Default);
        assert_eq!(e.field(), "#RRGGBB");
        type_str(&mut e, "1a2B3c");
        assert_eq!(e.field(), "#1A2B3C");
        assert_eq!(e.preview(), Some([0x1a, 0x2b, 0x3c]));
        e.key = KEYS.iter().position(|k| *k == '>').unwrap();
        assert_eq!(e.key(96), HexResult::Done([0x1a, 0x2b, 0x3c]));
    }

    #[test]
    fn shorthand_is_accepted_and_a_seventh_digit_is_ignored() {
        let mut e = HexEntry::new(None, 0, crate::settings::BandColour::Default);
        type_str(&mut e, "f80");
        assert_eq!(e.key(66), HexResult::Done([0xff, 0x88, 0x00]));
        let mut e = HexEntry::new(None, 0, crate::settings::BandColour::Default);
        type_str(&mut e, "123456789");
        assert_eq!(e.digits, "123456");
    }

    #[test]
    fn a_bad_entry_stays_with_a_message_and_typing_clears_it() {
        let mut e = HexEntry::new(None, 0, crate::settings::BandColour::Default);
        assert_eq!(e.key(66), HexResult::Nothing);
        assert!(e.error.is_some());
        type_str(&mut e, "12");
        assert!(e.error.is_none());
        assert_eq!(e.key(66), HexResult::Nothing);
        assert!(e.error.unwrap().contains("3 or 6"));
        assert_eq!(e.digits, "12");
        assert_eq!(e.preview(), None);
    }

    #[test]
    fn delete_x_back_and_the_pad_work() {
        let mut e = HexEntry::new(Some([0xab, 0xcd, 0xef]), 2, crate::settings::BandColour::Default);
        assert_eq!(e.digits, "ABCDEF");
        assert_eq!(e.key(99), HexResult::Nothing);
        assert_eq!(e.digits, "ABCDE");
        e.key = KEYS.iter().position(|k| *k == '<').unwrap();
        e.key(96);
        assert_eq!(e.digits, "ABCD");
        // Up from the top row wraps to the bottom; right from OK wraps to its row's start.
        e.key = 0;
        e.key(19);
        assert_eq!(e.key, 12);
        e.key = KEYS.len() - 1;
        e.key(22);
        assert_eq!(e.key, 12);
        e.key(21);
        assert_eq!(e.key, 17);
        assert_eq!(e.key(97), HexResult::Cancel);
        assert_eq!(e.row, 2);
    }

    #[test]
    fn a_physical_keyboard_types_digits_and_letters() {
        let mut e = HexEntry::new(None, 0, crate::settings::BandColour::Default);
        for code in [7, 16, 29, 34] { e.key(code); }
        assert_eq!(e.digits, "09AF");
        e.key(67);
        assert_eq!(e.digits, "09A");
    }
}
