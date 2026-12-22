# Mockups for the menu and notice spec

Pictures of the direction, not of a build. Made 2026-12-21 from `int/round-a` (78eeb111).

| File | Shows |
|---|---|
| `mockup-library.png` | Library today (14 rows, scrolling) and regrouped (six rows, a Saves page) |
| `mockup-cloud-options.png` | Cloud Save Options today (Android page) and as a slot page with a value column |
| `mockup-notice.png` | The Android toast today, and the proposed two-line notice and problem notice |

How they were made:

- **"Proposed" and the Library "today" pictures** are drawn with slot's own text code (`quick_value_face`, `hint_face`, `arrows_hint_face`, `quick_caret_face`, `text::fit`) at the positions `runtime.rs` uses, on an 854 x 480 canvas (16:9, the Odin 3) at twice the density. Source: `src/menu_unify_mockups.rs`. It is an example for the `slot-ui` crate and is kept here so no product crate changes:

  ```
  cp docs/menu-unify/mockups/src/menu_unify_mockups.rs crates/slot-ui/examples/
  cargo +stable build --offline -p slot-ui --example menu_unify_mockups
  rm crates/slot-ui/examples/menu_unify_mockups.rs
  target/debug/examples/menu_unify_mockups /tmp/mu-out 854 2
  ```

  It also prints the width measurements quoted in `TOASTS.md` section 3 (which HUD toasts shrink, characters per line).
- **The Android "today" pictures are approximations**, drawn by `before_android.py` from the sizes and colours in `SlotUi.kt`, `SlotModalDialog.kt` and `SlotToast.kt`. They are not device screenshots: Android lays text out a little differently. Replace them with real screenshots from the Odin when convenient.

  ```
  python3 docs/menu-unify/mockups/before_android.py . /tmp/mu-out 854 2
  python3 docs/menu-unify/mockups/compose.py . /tmp/mu-out docs/menu-unify/mockups
  ```

Known flaw: in `mockup-notice.png` the page heading shows faintly through the notice plate.
