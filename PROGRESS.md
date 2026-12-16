# Stage 0 progress (branch shader-s0)
Toolchain (works offline): `CARGO_TARGET_DIR=/tmp/slotgfx-target cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --test es_fixture --test context_recovery --test lcd_effect --test fbdev --lib`
- [x] 1. glinfo.rs + `gl:` log (runtime.rs after set_enabled; jni_exports.rs after recovery)
- [x] 2. TestEgl::new_es + tests/es_fixture.rs (ran green)
- [x] 3. SlotPresenter.kt ES3 chooser/factory (uncompiled); fbdev.rs 3 -> 2 (compiles)
- [x] 4. checks.yml --test es_fixture
- [x] 5. CHANGELOG + spec status line
Not done (not in this pass): spec Stage 0 tasks 4-6.
