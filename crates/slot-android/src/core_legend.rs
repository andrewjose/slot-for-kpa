//! Coordinates for the original three Slot core-selector hint faces.
//! Kept separate from OpenGL so the non-overlap guarantee is host-testable.

/// Where the two hint rows sit (the top of each 24 px band). The old single
/// row was at 386; the tallest board ends at 370 and the slot's mouth starts
/// at 422, so two rows fit between them (3.0.21: X File names / Y Backups /
/// R1 Rescrape under Cancel / Swap / Choose).
pub const ROW_Y: [f32; 2] = [373.0, 397.0];

/// A centred row of `widths` hint faces between `left` and `right`: each
/// entry is (x, scale). Gap 12 px; the row shrinks uniformly (never grows)
/// when it would not fit, so hints never overlap or leave the board's span.
pub fn row(widths: &[u32], left: f32, right: f32) -> Vec<(f32, f32)> {
    const GAP: f32 = 12.0;
    if widths.is_empty() { return Vec::new(); }
    let gaps = GAP * (widths.len() - 1) as f32;
    let sum: f32 = widths.iter().map(|&w| w as f32).sum();
    let scale = if sum > 0.0 { ((right - left - gaps) / sum).clamp(0.0, 1.0) } else { 1.0 };
    let total = sum * scale + gaps;
    let mut x = ((left + right) - total) / 2.0;
    widths.iter().map(|&w| {
        let at = (x, scale);
        x += w as f32 * scale + GAP;
        at
    }).collect()
}

/// Half the second row's span: four hints would shrink too much inside the
/// board's 372 px, so it may reach past the board, 10 px off the canvas edge.
fn extra_half(out_w: f32) -> f32 {
    266f32.min(out_w / 2.0 - 10.0)
}

/// The second row on a canvas `out_w` wide, centred.
fn extra_row_on(widths: &[u32], out_w: f32) -> Vec<(f32, f32)> {
    let half = extra_half(out_w);
    row(widths, out_w / 2.0 - half, out_w / 2.0 + half)
}

/// The second row on this canvas.
pub fn extra_row(widths: &[u32]) -> Vec<(f32, f32)> {
    extra_row_on(widths, slot_gfx::out_w() as f32)
}

pub fn positions(widths: [u32; 3]) -> [(f32, f32); 3] {
    // Slot's core board occupies X=174..546 in its native 720x480 canvas,
    // centred on wider or narrower ones.
    let dx = (slot_gfx::out_w() as f32 - slot_gfx::BASE_W as f32) / 2.0;
    let (left, right) = (174.0 + dx, 546.0 + dx);
    const GAP: f32 = 12.0;
    let original = widths.map(|w| w as f32);
    let sum: f32 = original.iter().sum();
    let scale = if sum > 0.0 {
        ((right - left - 2.0 * GAP) / sum).min(1.0)
    } else {
        1.0
    };
    let [a, b, c] = original.map(|w| w * scale);
    let first = left;
    let last = right - c;
    // Keep the original middle hint centred when space permits; otherwise
    // use the nearest non-overlapping position.
    let centre = (slot_gfx::out_w() as f32 - b) / 2.0;
    let middle = centre.max(first + a + GAP).min(last - b - GAP);
    [(first, scale), (middle, scale), (last, scale)]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compact_original_hints_are_spaced_within_board() {
        for widths in [[88, 112, 96], [130, 170, 150], [200, 300, 210], [1, 1, 1]] {
            let p = positions(widths);
            let a_end = p[0].0 + widths[0] as f32 * p[0].1;
            let b_end = p[1].0 + widths[1] as f32 * p[1].1;
            let c_end = p[2].0 + widths[2] as f32 * p[2].1;
            assert!(a_end + 11.9 <= p[1].0, "{widths:?} p={p:?}");
            assert!(b_end + 11.9 <= p[2].0, "{widths:?} p={p:?}");
            assert!(p[0].0 >= 174.0);
            assert!(c_end <= 546.001);
        }
    }

    #[test]
    fn the_extra_row_never_overlaps_or_leaves_the_span_even_when_narrow() {
        for (left, right) in [(174.0, 546.0), (54.0, 426.0), (10.0, 300.0)] {
            for widths in [vec![140u32, 100, 130], vec![140, 130], vec![130], vec![220, 200, 230]] {
                let p = row(&widths, left, right);
                assert_eq!(p.len(), widths.len());
                for i in 0..p.len() {
                    let end = p[i].0 + widths[i] as f32 * p[i].1;
                    assert!(p[i].0 >= left - 0.01 && end <= right + 0.01, "{widths:?} {left}..{right} p={p:?}");
                    if i + 1 < p.len() { assert!(end + 11.9 <= p[i + 1].0, "{widths:?} p={p:?}"); }
                }
            }
        }
        assert!(row(&[], 0.0, 100.0).is_empty());
    }

    #[test]
    fn four_extra_hints_do_not_overlap_and_stay_on_the_canvas() {
        for out_w in [480.0f32, 720.0, 853.0] {
            for widths in [vec![140u32, 100, 130, 100], vec![140, 130, 100], vec![220, 200, 230, 210]] {
                let p = extra_row_on(&widths, out_w);
                assert_eq!(p.len(), widths.len());
                for i in 0..p.len() {
                    let end = p[i].0 + widths[i] as f32 * p[i].1;
                    assert!(p[i].0 >= 9.99 && end <= out_w - 9.99, "{widths:?} on {out_w}: {p:?}");
                    if i + 1 < p.len() { assert!(end + 11.9 <= p[i + 1].0, "{widths:?} on {out_w}: {p:?}"); }
                }
            }
        }
        assert_eq!(2.0 * extra_half(720.0), 532.0);
        assert_eq!(2.0 * extra_half(480.0), 460.0);
    }

    #[test]
    fn the_two_rows_fit_between_the_tallest_board_and_the_slot() {
        // Tallest board bottom is 370 (slot-ui board_layout, checked there);
        // the slot's mouth begins at 480 - 58.
        assert!(ROW_Y[0] >= 370.0);
        assert!(ROW_Y[0] + 24.0 <= ROW_Y[1]);
        assert!(ROW_Y[1] + 24.0 <= 480.0 - 58.0 + 2.0);
    }

    #[test]
    fn centre_label_remains_centred_when_space_allows() {
        let p = positions([80, 90, 80]);
        let middle_centre = p[1].0 + 90.0 * p[1].1 / 2.0;
        assert!((middle_centre - 360.0).abs() < 0.01);
        assert_eq!(p[0].1, 1.0);
    }
}
