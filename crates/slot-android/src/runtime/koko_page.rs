//! Shader Settings: the Custom (koko) shader's own page, a short list of the
//! bundle's parameters. A row shows Preset until it is changed; left and right
//! step it by the bundle's step. Systems > [system] edits the system's values,
//! the paused game's Screen page the game's own. See docs/koko-mode-s.md.
use super::*;
use crate::settings::{koko_step, KOKO_PAGE_IDS};

/// Row labels and the line under the title, in `KOKO_PAGE_IDS` order.
const LABELS: [&str; KOKO_PAGE_IDS.len()] = ["Vignette", "Vignette Size", "Spotlight",
    "Spotlight Power", "Mask Strength", "Halo", "Bloom", "Gamma", "Temperature",
    "Saturation", "NTSC Artifacts"];
const NOTES: [&str; KOKO_PAGE_IDS.len()] = [
    "Darkens the corners: 1 on, 0 off",
    "The size of the vignette",
    "A light spot on the glass: 1 on, 0 off",
    "How strong the light spot is",
    "The phosphor mask's strength, 0 for none",
    "The strength of the halo",
    "The power of the bloom",
    "The gamma of the finished picture",
    "Colour temperature, 6500 changes nothing",
    "Colour saturation, 1.00 changes nothing",
    "How strong the NTSC colour artifacts are",
];

/// The page's text in the menu textures, from `KOKO_TEXT` on.
pub(super) const KOKO_TEXT: usize = SCAN_HEADING + 1;
/// The row that opens the page, on the two Screen pages.
pub(super) const KOKO_ROW_TEXT: usize = KOKO_TEXT;
const RESET_TEXT: usize = KOKO_TEXT + 1;
const CONFIRM_HEADING: usize = KOKO_TEXT + 2;
const RESET_NOTE: usize = KOKO_TEXT + 3;
const LABEL_TEXT: usize = KOKO_TEXT + 4;
const NOTE_TEXT: usize = LABEL_TEXT + KOKO_PAGE_IDS.len();
pub(super) fn texts() -> impl Iterator<Item = &'static str> {
    ["Shader Settings", "Reset to Preset", "RESET TO PRESET?",
        "Every row back to the preset's own value"].into_iter()
        .chain(LABELS).chain(NOTES)
}
/// "Cancel" in MENU_TEXT.
const CANCEL_TEXT: usize = 180;
/// The setting key of the row that opens the page: it has no value.
pub(super) const KOKO_PAGE_KEY: usize = usize::MAX - 1;

/// One parameter of the page that the installed bundle has.
#[derive(Clone, Debug)]
pub(super) struct PageRow {
    /// Index in `KOKO_PAGE_IDS`.
    at: usize,
    info: slot_gfx::KokoParamInfo,
}

impl PageRow {
    /// The page's rows for the bundle at `root`: its own list's order.
    pub(super) fn of_bundle(root: &Path) -> Vec<PageRow> {
        let params = slot_gfx::koko_params(root).unwrap_or_default();
        KOKO_PAGE_IDS.iter().enumerate().filter_map(|(at, &id)| {
            let info = params.iter().find(|p| p.id == id)?.clone();
            Some(PageRow { at, info })
        }).collect()
    }
}

/// `value` with as many decimals as the step needs.
fn number(value: f32, step: f32) -> String {
    let decimals = (0..4).find(|&d| {
        let scaled = f64::from(step) * 10f64.powi(d);
        (scaled - scaled.round()).abs() < 1e-3
    }).unwrap_or(4) as usize;
    format!("{value:.decimals$}")
}

impl Engine {
    /// Shader Settings has a row for this shader: Custom, and a bundle with at
    /// least one of the page's parameters.
    pub(super) fn koko_page_offered(&self, shader: crate::settings::Shader) -> bool {
        shader == crate::settings::Shader::Custom && !self.koko_page_rows.is_empty()
    }

    /// The rows of a system's page as shown: Shader Settings goes below
    /// Controls, so every other row keeps its place.
    pub(super) fn shown_system_rows(&self, platform: Platform) -> Vec<usize> {
        let mut rows = Self::system_page_rows(platform);
        if self.koko_page_offered(self.settings.shader_for(platform)) { rows.push(KOKO_ROW_TEXT); }
        rows
    }
    pub(super) fn shown_system_keys(&self, platform: Platform) -> Vec<usize> {
        let mut keys = Self::system_page_keys(platform);
        if self.koko_page_offered(self.settings.shader_for(platform)) { keys.push(KOKO_PAGE_KEY); }
        keys
    }

    fn koko_page_platform(&self, from: LcdFrom) -> Platform {
        match from {
            LcdFrom::Systems { platform, .. } => platform,
            LcdFrom::Pause { .. } => self.current_cart_platform(),
        }
    }

    /// The values the page edits: the system's, or the paused game's.
    fn koko_page_view(&self, from: LcdFrom) -> Settings {
        match from {
            LcdFrom::Systems { .. } => self.settings.clone(),
            LcdFrom::Pause { .. } => self.game_settings(),
        }
    }

    /// The preset's own value of a row.
    fn koko_preset_value(&self, row: &PageRow) -> f32 {
        self.koko_page_preset.iter().find(|(id, _)| *id == row.info.id)
            .map_or(row.info.default.clamp(row.info.min, row.info.max), |(_, v)| *v)
    }

    pub(super) fn open_koko_page(&mut self, from: LcdFrom) {
        let platform = self.koko_page_platform(from);
        let Some(root) = self.koko_refresh() else { return };
        let Some(preset) = self.koko_list.get(self.koko_index(platform)) else { return };
        self.koko_page_preset = slot_gfx::koko_preset_params(&root, &preset.id);
        self.lcd_preview = false;
        self.overlay = ShelfOverlay::KokoPage { from, row: 0, confirm: None };
        self.refresh_koko_values();
    }

    /// Each row's text: Preset, or the number set.
    pub(super) fn koko_page_texts(&self, from: LcdFrom) -> Vec<String> {
        let platform = self.koko_page_platform(from);
        let values = self.koko_page_view(from).koko_page_params(platform);
        self.koko_page_rows.iter().map(|row| {
            values.iter().find(|(id, _)| *id == row.info.id)
                .map_or_else(|| "Preset".to_string(), |(_, v)| number(*v, row.info.step))
        }).collect()
    }

    fn refresh_koko_values(&mut self) {
        let ShelfOverlay::KokoPage { from, .. } = self.overlay else { return };
        let texts = self.koko_page_texts(from);
        for (slot, text) in self.koko_value_faces.iter_mut().zip(texts) {
            let face = quick_value_face(&text, true);
            self.gpu.update_face(slot.0, &face);
            *slot = (slot.0, face.w, face.h);
        }
    }

    /// Keys on the page and on its Reset question.
    pub(super) fn koko_page_key(&mut self, code: i32, pressed: bool) {
        let ShelfOverlay::KokoPage { from, row, confirm } = self.overlay else { return };
        let in_game = matches!(from, LcdFrom::Pause { .. }) && self.game.is_some();
        let count = self.koko_page_rows.len();
        if code == 100 {
            // Hold Y: only the chosen row stays, over the paused game.
            self.lcd_preview = pressed && in_game && confirm.is_none() && row < count;
            return;
        }
        if !pressed { return; }
        let at = |row, confirm| ShelfOverlay::KokoPage { from, row, confirm };
        match (confirm, code) {
            (_, 108) if !in_game => {
                self.lcd_preview = false;
                self.overlay = ShelfOverlay::None;
            }
            (Some(choice), 19 | 20) => self.overlay = at(row, Some(1 - choice.min(1))),
            (Some(choice), 96) => {
                if choice == 1 { self.reset_koko_page(from); }
                self.overlay = at(row, None);
                self.refresh_koko_values();
            }
            (Some(_), 97) => self.overlay = at(row, None),
            (None, 19 | 20) => self.overlay = at(move_menu_row(row, code, count + 1), None),
            (None, 21 | 22) => self.step_koko_row(from, row, code == 22),
            // The question opens on Cancel.
            (None, 96) if row == count => self.overlay = at(row, Some(0)),
            (None, 97) => {
                self.lcd_preview = false;
                self.overlay = match from {
                    LcdFrom::Systems { platform, row } =>
                        ShelfOverlay::ScreenSystemSettings { platform, row },
                    LcdFrom::Pause { row } => ShelfOverlay::PauseScreenSettings { row },
                };
            }
            _ => {}
        }
    }

    fn step_koko_row(&mut self, from: LcdFrom, row: usize, right: bool) {
        let Some(page_row) = self.koko_page_rows.get(row).cloned() else { return };
        let platform = self.koko_page_platform(from);
        let id = KOKO_PAGE_IDS[page_row.at];
        let current = self.koko_page_view(from).koko_page_params(platform).into_iter()
            .find(|(i, _)| i == id).map(|(_, v)| v);
        let info = &page_row.info;
        let value = koko_step(current, self.koko_preset_value(&page_row),
            info.min, info.max, info.step, right);
        if value == current { return; }
        match from {
            LcdFrom::Systems { .. } => {
                self.settings.set_koko_param(platform, id, value);
                // Saved once the edits settle, as the LCD Effect's.
                self.lcd_dirty_since = Some(Instant::now());
            }
            LcdFrom::Pause { .. } => {
                if !self.edit_game_koko(|overrides, system| overrides.set(system, platform, id, value)) {
                    return;
                }
            }
        }
        self.refresh_koko_values();
        self.push_koko_params();
    }

    fn reset_koko_page(&mut self, from: LcdFrom) {
        let platform = self.koko_page_platform(from);
        match from {
            LcdFrom::Systems { .. } => {
                for id in KOKO_PAGE_IDS { self.settings.set_koko_param(platform, id, None); }
                self.lcd_dirty_since = None;
                self.persist_settings();
            }
            LcdFrom::Pause { .. } => {
                if !self.edit_game_koko(|overrides, system| {
                    for id in KOKO_PAGE_IDS { overrides.set(system, platform, id, None); }
                }) { return; }
            }
        }
        self.push_koko_params();
        notify(Notice::flash("Shader settings reset"));
    }

    /// Changes the game's own values and saves its profile; false when it
    /// can't be done now.
    fn edit_game_koko(&mut self,
        edit: impl FnOnce(&mut crate::emulation::KokoOverrides, &Settings)) -> bool {
        if self.game.as_ref().is_some_and(GameSession::requires_relaunch) {
            notify(text::not_during_multiplayer());
            return false;
        }
        let mut profile = self.game_profile_base();
        edit(&mut profile.koko_params, &self.settings);
        if let (Some(root), Some(uri)) = (storage_root(), self.selected_rom_uri()) {
            let core = self.selected_emulation_core();
            if let Err(error) = profile.save(&root, &uri, core) {
                set_error_message(text::game_settings(), &error);
                return false;
            }
        }
        self.game_emulation = Some(profile);
        true
    }

    /// A change reaches the paused game at once.
    fn push_koko_params(&mut self) {
        if self.game.is_none() || self.game_shader() != crate::settings::Shader::Custom { return; }
        self.apply_koko();
        self.redraw_paused_game();
    }

    /// The page's cursor: its kind, the chosen row and the rows drawn.
    pub(super) fn koko_page_cursor(&self, row: usize, confirm: Option<usize>) -> (u8, usize, usize) {
        match confirm {
            Some(choice) => (71, choice, 2),
            None => (70, row, self.koko_page_rows.len() + 1),
        }
    }

    pub(super) fn draw_koko_page(&self, from: LcdFrom, row: usize, confirm: Option<usize>,
        out: &mut Vec<Draw>) {
        if let Some(choice) = confirm {
            self.draw_original_style_menu(CONFIRM_HEADING, &[CANCEL_TEXT, RESET_TEXT], choice, out);
            return;
        }
        let count = self.koko_page_rows.len();
        let in_game = matches!(from, LcdFrom::Pause { .. }) && self.game.is_some();
        let hints = if in_game { &self.lcd_page_hints[..] } else { &self.settings_hints[..] };
        if in_game && self.lcd_preview && row < count {
            self.draw_koko_strip(row, hints, out);
            return;
        }
        let labels: Vec<usize> = self.koko_page_rows.iter().map(|r| LABEL_TEXT + r.at)
            .chain([RESET_TEXT]).collect();
        let room = out_w() as f32 - 34.0 - 22.0 - (self.setting_carets[0].1 as f32 + 8.0)
            - 12.0 - 37.0;
        let scales: Vec<(f32, f32)> = labels.iter().enumerate().map(|(i, &label)| {
            let width = if i < count { self.koko_value_faces[i].1 as f32 } else { 0.0 };
            self.fit_row(label, width, room)
        }).collect();
        self.draw_menu_rows(SCAN_HEADING, &labels, row, &scales, out);
        // The line under the title says what the row does.
        let note = self.koko_page_rows.get(row).map_or(RESET_NOTE, |r| NOTE_TEXT + r.at);
        self.text_scaled(note, 32.0, 56.0, 0.5, 0.6, out);
        let offset = crate::controls::scroll_offset(row, labels.len());
        let top = self.menu_rows_top(labels.len().min(crate::controls::VISIBLE_ROWS));
        for (index, face) in self.koko_value_faces.iter().enumerate().take(count)
            .skip(offset).take(crate::controls::VISIBLE_ROWS) {
            let y = top + (index - offset) as f32 * QUICK_PITCH + 8.0;
            self.draw_lcd_value(*face, y, index == row, scales[index].1, out);
        }
        // The Reset row keeps the menu's own Select / Back legend.
        if row < count { self.draw_lcd_legend(hints, out); }
    }

    /// The Y preview: the chosen row alone at the foot of the screen.
    fn draw_koko_strip(&self, row: usize, hints: &[(slot_gfx::TexId, u32)], out: &mut Vec<Draw>) {
        const ROW_TOP: f32 = 364.0;
        out.push(Draw::Rect {
            x: 0.0, y: ROW_TOP - 4.0, w: out_w() as f32, h: OUT_H as f32 - ROW_TOP + 4.0,
            colour: opening(),
        });
        out.push(Draw::Rect {
            x: 0.0, y: ROW_TOP + 4.0, w: out_w() as f32, h: QUICK_PITCH - 8.0,
            colour: edge(),
        });
        let value = self.koko_value_faces[row];
        let value_left = out_w() as f32 - 34.0 - value.1 as f32 * 0.79 - 22.0
            - self.setting_carets[0].1 as f32 - 8.0;
        self.text_fit(LABEL_TEXT + self.koko_page_rows[row].at, 37.0, ROW_TOP + 8.0,
            (value_left - 37.0 - 16.0).max(120.0), 1.0, out);
        self.draw_lcd_value(value, ROW_TOP + 8.0, true, 0.79, out);
        self.draw_lcd_legend(hints, out);
    }
}
