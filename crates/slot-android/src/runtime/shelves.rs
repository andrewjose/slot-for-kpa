//! Settings > Interface > Shelves: show or hide a system's shelf on this
//! device. A hidden system's rack stays in place, emptied, and its carts wait
//! in `Engine::hidden_carts`. Nothing on disk changes but the setting: ROMs,
//! saves, stars, the recents history and ROM Sync modes are left alone.
use super::*;
use super::controls_ui::ControlsLine;

impl Engine {
    /// The systems the page lists: those with games here, and hidden ones.
    pub(super) fn shelf_rows(&self) -> Vec<Platform> {
        Platform::ALL.into_iter().enumerate()
            .filter(|&(i, p)| self.settings.system_hidden(p)
                || !self.hidden_carts[i].is_empty()
                || self.shelves.get(i).is_some_and(|s| !s.carts.is_empty()))
            .map(|(_, p)| p)
            .collect()
    }

    pub(super) fn shelves_lines(&self, row: usize)
        -> (String, Vec<ControlsLine>, usize, Vec<(&'static str, &'static str)>)
    {
        let mut lines: Vec<ControlsLine> = self.shelf_rows().into_iter().map(|platform| {
            let hidden = self.settings.system_hidden(platform);
            ControlsLine {
                label: platform.name().to_owned(),
                value: if hidden { "Hidden" } else { "Shown" }.to_owned(),
                cycles: true,
                lit: !hidden,
            }
        }).collect();
        let hints = if lines.is_empty() {
            lines.push(ControlsLine {
                label: "No games yet".to_owned(), value: String::new(), cycles: false, lit: false,
            });
            vec![("B", "Back")]
        } else {
            vec![("SWAP", "Change"), ("B", "Back")]
        };
        ("SHELVES".to_owned(), lines, row, hints)
    }

    pub(super) fn shelves_menu_key(&mut self, row: usize, code: i32) {
        let rows = self.shelf_rows();
        match code {
            19 | 20 => self.overlay = ShelfOverlay::Shelves {
                row: move_menu_row(row, code, rows.len().max(1)),
            },
            21 | 22 | 96 => if let Some(&platform) = rows.get(row) {
                self.set_system_hidden(platform, !self.settings.system_hidden(platform));
                // A hidden system with no games leaves the list once it is shown.
                let row = row.min(self.shelf_rows().len().saturating_sub(1));
                self.overlay = ShelfOverlay::Shelves { row };
            },
            97 => {
                let row = self.general_rows().iter().position(|&r| r == SHELVES_TEXT).unwrap_or(0);
                self.overlay = ShelfOverlay::GeneralSettings { row };
            }
            108 => self.overlay = ShelfOverlay::None,
            _ => {}
        }
    }

    /// Hides or shows one system's shelf at once. The library version is not
    /// bumped: nothing is scanned or read again.
    pub(super) fn set_system_hidden(&mut self, platform: Platform, hidden: bool) {
        if self.settings.system_hidden(platform) == hidden { return; }
        self.settings.set_system_hidden(platform, hidden);
        let rack = platform as usize;
        let carts = if hidden {
            self.hidden_carts[rack] = self.shelves[rack].carts.clone();
            Vec::new()
        } else {
            let mut carts = std::mem::take(&mut self.hidden_carts[rack]);
            // A label may have changed while the shelf was away.
            for cart in &mut carts { slot_ui::refresh_disc_shell(cart); }
            carts
        };
        self.replace_rack(rack, carts);
        // Both are built from the system racks; the second also redoes every star.
        self.rebuild_recents();
        self.rebuild_favorites();
        self.leave_empty_shelf();
        self.persist_settings();
    }

    /// Swaps a rack's carts, keeping the faces of those that stay.
    pub(super) fn replace_rack(&mut self, rack: usize, carts: Vec<slot_store::Cart>) {
        self.cart_render.invalidate_shelf(rack);
        let moves = self.shelves[rack].replace_carts_preserving_visuals(carts);
        self.rekey_rack_visuals(rack, &moves);
    }

    /// Never stand on a shelf that has just emptied while another has carts.
    pub(super) fn leave_empty_shelf(&mut self) {
        if self.shelves[self.active].carts.is_empty() {
            self.active = next_nonempty_shelf(&self.shelves, self.active, 1);
            self.platform_shown_at = Some(Instant::now());
        }
    }

    /// Every shelf is empty only because its systems are hidden.
    pub(super) fn all_hidden(&self) -> bool {
        self.shelves.iter().all(|s| s.carts.is_empty())
            && self.hidden_carts.iter().any(|carts| !carts.is_empty())
    }

    pub(super) fn draw_all_hidden(&self, out: &mut Vec<Draw>) {
        // Shrunk just enough to fit a narrow screen.
        let mut centred = |tex, w: u32, h: u32, y: f32| {
            let k = ((out_w() as f32 - 24.0) / w.max(1) as f32).min(1.0);
            let (w, h) = (w as f32 * k, h as f32 * k);
            out.push(Draw::Tex { x: (out_w() as f32 - w) / 2.0, y, w, h, tex, alpha: 1.0 });
        };
        let (tex, w, h) = self.all_hidden_title;
        centred(tex, w, h, 180.0);
        let (tex, w) = self.all_hidden_hint;
        centred(tex, w, HINT_H, 240.0);
    }

    /// Reads the APPS shelf's file again, in place.
    pub(super) fn rebuild_apps(&mut self) {
        let carts = storage_root().map(|root| crate::apps::load(&root)).unwrap_or_default();
        self.replace_rack(APPS_RACK, carts);
        // An icon can change under the same path: redraw the faces kept.
        for index in 0..self.shelves[APPS_RACK].carts.len() {
            if self.shelves[APPS_RACK].face(index).is_some() {
                self.stale_faces.insert((APPS_RACK, index));
            }
        }
        self.leave_empty_shelf();
    }

    /// Whether the cart in hand is a marked app rather than a game.
    pub(super) fn selected_is_app(&self) -> bool {
        self.shelves.get(self.active)
            .and_then(|shelf| shelf.carts.get(shelf.index))
            .is_some_and(crate::apps::is_app)
    }
}
