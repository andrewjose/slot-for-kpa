//! Mockups and measurements for docs/menu-unify (spec only, not product code).
//! Draws with slot-ui's own CPU text faces (quick_value_face, hint_face,
//! arrows_hint_face, quick_caret_face, text::fit) at the positions
//! runtime.rs uses (draw_menu_rows / draw_values / draw_controls).
//! Build: see docs/menu-unify/mockups/README.md (copied into
//! crates/slot-ui/examples/ for the build, never committed there).
//! usage: menu_unify_mockups OUT_DIR [CANVAS_W=854] [SCALE=2]
use std::path::Path;

use slot_ui::{Face as _, UndoFace};

struct Img { w: u32, h: u32, s: f32, px: Vec<u8> }

impl Img {
    fn new(lw: u32, lh: u32, s: f32) -> Self {
        let (w, h) = ((lw as f32 * s) as u32, (lh as f32 * s) as u32);
        Img { w, h, s, px: vec![0; (w * h * 4) as usize] }
    }
    fn rect(&mut self, x: f32, y: f32, w: f32, h: f32, c: [f32; 4]) {
        let (x0, y0) = ((x * self.s).round() as i32, (y * self.s).round() as i32);
        let (x1, y1) = (((x + w) * self.s).round() as i32, ((y + h) * self.s).round() as i32);
        for yy in y0.max(0)..y1.min(self.h as i32) {
            for xx in x0.max(0)..x1.min(self.w as i32) {
                let at = ((yy as u32 * self.w + xx as u32) * 4) as usize;
                for k in 0..3 {
                    let d = self.px[at + k] as f32 / 255.0;
                    self.px[at + k] = ((c[k] * c[3] + d * (1.0 - c[3])) * 255.0).round() as u8;
                }
                self.px[at + 3] = 255;
            }
        }
    }
    /// A face at logical (x, y), `scale` its logical size, bilinear.
    fn face(&mut self, f: &UndoFace, x: f32, y: f32, scale: f32, alpha: f32) {
        let (tw, th) = f.texels();
        if tw == 0 || th == 0 { return; }
        let (dw, dh) = (f.w as f32 * scale * self.s, f.h as f32 * scale * self.s);
        let (x0, y0) = (x * self.s, y * self.s);
        for yy in 0..dh.ceil() as i32 {
            for xx in 0..dw.ceil() as i32 {
                let (px, py) = (x0 as i32 + xx, y0 as i32 + yy);
                if px < 0 || py < 0 || px >= self.w as i32 || py >= self.h as i32 { continue; }
                let u = (xx as f32 + 0.5) / dw * tw as f32 - 0.5;
                let v = (yy as f32 + 0.5) / dh * th as f32 - 0.5;
                let (u0, v0) = (u.floor(), v.floor());
                let (fu, fv) = (u - u0, v - v0);
                let mut acc = [0f32; 4];
                for (dx, dy, wgt) in [(0, 0, (1.0 - fu) * (1.0 - fv)), (1, 0, fu * (1.0 - fv)),
                                      (0, 1, (1.0 - fu) * fv), (1, 1, fu * fv)] {
                    let sx = (u0 as i32 + dx).clamp(0, tw as i32 - 1) as u32;
                    let sy = (v0 as i32 + dy).clamp(0, th as i32 - 1) as u32;
                    let at = ((sy * tw + sx) * 4) as usize;
                    let a = f.rgba[at + 3] as f32 / 255.0;
                    for k in 0..3 { acc[k] += f.rgba[at + k] as f32 / 255.0 * a * wgt; }
                    acc[3] += a * wgt;
                }
                let a = acc[3] * alpha;
                if a <= 0.0 { continue; }
                let at = ((py as u32 * self.w + px as u32) * 4) as usize;
                for k in 0..3 {
                    let src = if acc[3] > 0.0 { acc[k] / acc[3] } else { 0.0 };
                    let d = self.px[at + k] as f32 / 255.0;
                    self.px[at + k] = ((src * a + d * (1.0 - a)) * 255.0).round() as u8;
                }
                self.px[at + 3] = 255;
            }
        }
    }
    fn save(&self, path: &Path) {
        let file = std::io::BufWriter::new(std::fs::File::create(path).unwrap());
        let mut enc = png::Encoder::new(file, self.w, self.h);
        enc.set_color(png::ColorType::Rgba);
        enc.set_depth(png::BitDepth::Eight);
        enc.write_header().unwrap().write_image_data(&self.px).unwrap();
    }
}

const PITCH: f32 = slot_ui::QUICK_PITCH;
const VISIBLE: usize = 6;

struct Row<'a> { label: &'a str, value: &'a str, cycles: bool, dim: bool }
fn row<'a>(label: &'a str, value: &'a str, cycles: bool) -> Row<'a> { Row { label, value, cycles, dim: false } }

/// One page the way draw_controls lays it out (heading 32/33 at .79 and .68
/// alpha, rows at x 37 on a 52 px pitch, bar full width, value right at
/// width - 34, legend at y 427).
fn page(cw: u32, s: f32, heading: &str, rows: &[Row], selected: usize, offset: usize,
        hints: &[UndoFace], note: Option<&[&str]>) -> Img {
    let mut img = Img::new(cw, 480, s);
    let width = cw as f32;
    img.rect(0.0, 0.0, width, 480.0, slot_ui::opening());
    let shown = rows.len().saturating_sub(offset).min(VISIBLE);
    let top = ((480.0 - PITCH * shown as f32) / 2.0).round();
    img.rect(0.0, top + (selected - offset) as f32 * PITCH + 4.0, width, PITCH - 8.0, slot_ui::edge());
    let h = slot_ui::quick_value_face(heading, true);
    img.face(&h, 32.0, 33.0, 0.79f32.min((width - 70.0) / h.w.max(1) as f32), 0.68);
    for (i, r) in rows.iter().enumerate().skip(offset).take(shown) {
        let y = top + (i - offset) as f32 * PITCH + 8.0;
        let chosen = i == selected;
        let right = width - 34.0;
        let mut room = width - 70.0;
        if !r.value.is_empty() {
            let v = slot_ui::quick_value_face(r.value, true);
            let carets = chosen && r.cycles;
            let scale = 0.79f32.min(width * 0.55 / v.w.max(1) as f32);
            let vw = v.w as f32 * scale;
            let x = right - vw - if carets { 22.0 } else { 0.0 };
            room = (x - 37.0 - 16.0 - if carets { 20.0 } else { 0.0 }).max(80.0);
            img.face(&v, x, y, scale, if chosen { 1.0 } else { 0.62 });
            if carets {
                let (l, rt) = (slot_ui::quick_caret_face(false), slot_ui::quick_caret_face(true));
                img.face(&l, x - l.w as f32 - 8.0, y, 1.0, 1.0);
                img.face(&rt, right - rt.w as f32, y, 1.0, 1.0);
            }
        }
        let l = slot_ui::quick_value_face(r.label, true);
        img.face(&l, 37.0, y, 0.79f32.min(room / l.w.max(1) as f32), if r.dim { 0.4 } else { 1.0 });
    }
    // Legend, centred with LEGEND_GAP as centred_hints does.
    let gap = slot_ui::LEGEND_GAP;
    let total: f32 = hints.iter().map(|h| h.w as f32).sum::<f32>() + gap * hints.len().saturating_sub(1) as f32;
    let mut x = ((width - total) / 2.0).round();
    for hint in hints {
        img.face(hint, x, 427.0, 1.0, 1.0);
        x += hint.w as f32 + gap;
    }
    if let Some(lines) = note { notice(&mut img, width, lines); }
    img
}

/// The proposed notice: slot's HUD plate (black at .72) across the top, one
/// or two centred lines in the HUD ink, 16 px, shrinking to 13.
fn notice(img: &mut Img, width: f32, lines: &[&str]) {
    let font = slot_ui::text::label_font().expect("label font");
    let line_h = 22.0;
    let plate_h = 18.0 + line_h * lines.len() as f32;
    img.rect(0.0, 0.0, width, plate_h, [0.0, 0.0, 0.0, 0.94]);
    for (i, text) in lines.iter().enumerate() {
        let room = (width - 64.0) as u32;
        let layout = slot_ui::text::fit(font, text, room as f32, 1, 16.0, 13.0);
        let mut c = slot_ui::density::Canvas::new(room, line_h as u32);
        c.text(&layout, if i == 0 { slot_ui::HUD_INK } else { [0xb9, 0xb6, 0xbf] });
        let f = c.into_undo();
        img.face(&f, 32.0, 9.0 + line_h * i as f32, 1.0, 1.0);
    }
}

fn main() {
    let mut args = std::env::args().skip(1);
    let dir = std::path::PathBuf::from(args.next().expect("OUT_DIR"));
    let cw: u32 = args.next().map_or(854, |s| s.parse().unwrap());
    let s: f32 = args.next().map_or(2.0, |s| s.parse().unwrap());
    std::fs::create_dir_all(&dir).unwrap();
    slot_gfx::set_canvas_for_panel((cw, 480));
    slot_ui::density::set_scale(s);
    let ab = || vec![slot_ui::hint_face("A", "Select"), slot_ui::hint_face("B", "Back")];

    // 1. Library today: 14 rows, six on screen (LIBRARY_ROWS, runtime.rs:1141).
    let today = ["Refresh Library", "Choose ROM Folder", "Choose BIOS Folder", "Choose Save Folder",
        "Choose Save State Folder", "Share Core Saves", "Redo All Labels", "Export Saves", "Import Saves",
        "Cloud Saves", "Clean Up Save Names", "ROM Sync", "Server Library", "Clean Up ROMs"];
    let rows: Vec<Row> = today.iter().map(|l| row(l, "", false)).collect();
    page(cw, s, "LIBRARY", &rows, 0, 0, &ab(), None).save(&dir.join("library-before-top.png"));
    page(cw, s, "LIBRARY", &rows, 11, 8, &ab(), None).save(&dir.join("library-before-scrolled.png"));

    // 2. Library regrouped (SPEC WP-R2).
    let rows = [row("Refresh Library", "", false), row("ROM Folder", "", false), row("BIOS Folder", "", false),
        row("Saves", "", false), row("ROM Sync", "", false), row("Redo All Labels", "", false)];
    page(cw, s, "LIBRARY", &rows, 0, 0, &ab(), None).save(&dir.join("library-after.png"));
    let rows = [row("Cloud Saves", "", false), row("Export Saves", "", false), row("Import Saves", "", false),
        row("Save Folder", "", false), row("Save State Folder", "", false), row("Share Core Saves", "ON", true),
        row("Clean Up Save Names", "", false)];
    page(cw, s, "SAVES", &rows, 0, 0, &ab(), None).save(&dir.join("library-saves-after.png"));

    // 3. Cloud Save Options as a slot page (today: SlotModalDialog buttons).
    let rows = [row("Sync Mode", "MANUAL", true), row("Wait For Cloud Check", "ON", true),
        row("Launch Check Wait", "10 S", true), row("Sync Timeout", "2 MIN", true),
        row("Sync Save States", "ON", true)];
    let change = || vec![slot_ui::hint_face("B", "Back"), slot_ui::arrows_hint_face("Change"),
        slot_ui::hint_face("Y", "Help")];
    page(cw, s, "CLOUD SAVE OPTIONS", &rows, 0, 0, &change(), None).save(&dir.join("cloud-options-after.png"));

    // 4. The same page with the proposed notice.
    page(cw, s, "CLOUD SAVE OPTIONS", &rows, 0, 0, &change(),
        Some(&["Sync mode: Manual", "Only Sync Now talks to the server"]))
        .save(&dir.join("notice-after.png"));
    page(cw, s, "CLOUD SAVES", &[row("Sync Now", "", false), row("Test Connection", "", false),
        row("Server And Login", "", false), row("Options", "", false), row("Choose Saves", "2", false)], 0, 0, &ab(),
        Some(&["Couldn't sync", "The server did not answer. Details: Sync Report"]))
        .save(&dir.join("notice-error-after.png"));

    // 5. Measurements (printed; copied into TOASTS.md).
    let font = slot_ui::text::label_font().expect("label font");
    println!("# HUD toasts: 240 px box, 16 px shrinking to 12 (toast.rs)");
    for t in slot_ui::Toast::all() {
        let l = slot_ui::text::fit(font, t.text(), 240.0, 1, 16.0, 12.0);
        let w16 = slot_ui::text::line_width(font, &t.text().to_uppercase(), 16.0, slot_ui::text::fit(font, "A", 9999.0, 1, 16.0, 16.0).tracking);
        if l.px < 16.0 || w16 > 240.0 { println!("SHRUNK\t{}\t{} px\t{:.0} px wide at 16", t.text(), l.px, w16); }
    }
    println!("# notice line capacity at 16 px (plate = canvas - 64)");
    let sample = "THE QUICK BROWN FOX JUMPS OVER THE LAZY DOG 0123456789";
    let tr = slot_ui::text::fit(font, "A", 9999.0, 1, 16.0, 16.0).tracking;
    let per = slot_ui::text::line_width(font, sample, 16.0, tr) / sample.chars().count() as f32;
    let tr13 = slot_ui::text::fit(font, "A", 9999.0, 1, 13.0, 13.0).tracking;
    let per13 = slot_ui::text::line_width(font, sample, 13.0, tr13) / sample.chars().count() as f32;
    for w in [480u32, 640, 720, 854] {
        println!("canvas {w}: room {} px, about {:.0} chars at 16 px, {:.0} at 13 px (avg {per:.2} / {per13:.2} px per char)",
            w - 64, (w - 64) as f32 / per, (w - 64) as f32 / per13);
    }
    println!("# menu row label room at scale .79 (canvas - 70), value column up to 55 % of the canvas");
    let mper = { let f = slot_ui::quick_value_face(sample, true); f.w as f32 * 0.79 / sample.chars().count() as f32 };
    for w in [480u32, 640, 720, 854] {
        println!("canvas {w}: bare row about {:.0} chars before it shrinks (avg {mper:.2} px per char)", (w - 70) as f32 / mper);
    }
    for label in std::env::args().skip(4) {
        let f = slot_ui::quick_value_face(&label, true);
        println!("LABEL\t{:.0} px at .79\t{label}", f.w as f32 * 0.79);
    }
}
