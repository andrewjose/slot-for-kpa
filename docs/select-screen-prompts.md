# SELECT screen: button hints and "Rescrape label" (3.0.21)

## 1. Plain language

Press SELECT on a game in the shelf and the board with the two core chips opens. Until now it showed only three hints (Cancel, Swap, Choose), though X (show/hide the file name on the cart) and Y (Save Backups) also worked there. A second row now names them, with the current state: **X Names: On/Off**, **Y Backups**, and a new button, **R1 Rescrape**.

R1 fetches the label for THIS game again, only this game. A toast says "Rescraping label...", and then "Label updated." or "No new label found; the label is unchanged." If you picked the label yourself (Cart Studio, Import Label), nothing is replaced and the toast says so. If nothing better is found, your old label stays. The new label appears on the cart by itself a moment later.

## 2. Engineer level

Overlay `ShelfOverlay::Core` (runtime.rs, `draw_original_core_picker`). Row 1 (Cancel / Swap / Choose) kept its faces and ordering; both rows now sit at `core_legend::ROW_Y = [373, 397]` (the old single row was at 386; two 24 px rows end at 421, the slot's mouth starts at 422): the tallest board (Snes/Md/Psx/... `board_layout`) ends at 370 and the slot's mouth begins at 422. Row 2 is built by `core_legend::row(widths, left, right)`: centred in the board's span (174..546 on the 720 canvas, shifted for wider/narrower surfaces), 12 px gaps, shrinks uniformly (never grows) when it would not fit, so it cannot overlap or leave the span. Y is left out on launcher shelves (`platform.external()`: no slot-managed saves), as the key itself does nothing there.

The X face is redrawn (`refresh_picker_hints`: `update_face` on the same texture) when the menu opens and after each toggle; the state is `slot_ui::borrowed_label(label)` (the `.title` marker, as before).

R1 = key 103 (Android KEYCODE_BUTTON_R1). Free in this overlay (L1/R1 only switch shelves on the shelf, which the overlay swallows). `request_label_rescrape` stores `{"uri","platform"}` (platform = `Platform::dir_name()`, Kotlin's `Systems` string) in `RESCRAPE_REQUEST` and queues `UI_ACTION 60`. MainActivity `60 -> startLabelRescrape()` polls it (`nativePollRescrape`), checks `LabelRescrape.refusal` (user pick -> toast, unsupported -> toast), checks the network, calls `AutoCartLabels.rescrapeOne(context, uri, platform, force = false)` (queues; true when queued) and `startAutoCartLabels()`. The label worker runs `AutoCartLabels.runRescrapes` first in its pass and reports `saved` through a toast. The menu stays open; the new label reaches the lid and the shelf cart through the normal publish path (`nativeLabelChanged`).

No "force": a hold is not available in this overlay and a confirm dialog was not wanted, so a picked label is simply protected (`force` remains in the Kotlin API for later use). Labels picked before the `.picked` marker existed (fork.36) cannot be told apart and are replaced.

## 3. Deep technical

- Hint geometry tests (`core_legend.rs`): `the_extra_row_never_overlaps_or_leaves_the_span_even_when_narrow` (spans 372, 372 shifted, and a 290 px span; 1 to 3 hints; plus an over-wide set that forces the shrink), `the_two_rows_fit_between_the_tallest_board_and_the_slot`.
- Engine tests (`ui_feedback_tests.rs`): R1 sets payload + action 60 for a SNES cart and a PSP (launcher) cart and leaves the menu open; the X hint's width follows `.title`; `LabelChanged` marks a drawn face stale and drops that cart's queued render only.
- `picker_extra_hints(on)` builds the three faces (`hint_face("X"|"Y"|"R1", ...)`; `button_art::key_art` has all three). Labels: "Names: On/Off", "Backups", "Rescrape" (short on purpose: with longer texts the row measured 450 px against the board's 372 and was scaled to 82% of row 1).
- Late-label path shared with this feature (`nativeLabelChanged` -> `Input::LabelChanged` -> `Engine::refresh_cart_label`, `CartRender::invalidate_cart`, `stale_faces`): see `docs/late-labels.md`.
- Not verified: how the two rows look on a device (the geometry is bounded by the tests above, not seen), controller mapping of R1 on the Thor's and KPA's pads (it is the standard R1 code, not a remap target), Kotlin compile (CI).
