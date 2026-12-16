# Stage 0 progress (branch shader-s0)
Toolchain: `CARGO_TARGET_DIR=/tmp/slotgfx-target cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --test es_fixture --test context_recovery --test lcd_effect --lib` (works; pinned 1.96 does not download).
- [x] 1. glinfo.rs + `gl:` log (runtime.rs after set_enabled, and jni_exports.rs after context recovery)
- [x] 2. TestEgl::new_es + tests/es_fixture.rs
- [ ] 3. SlotPresenter.kt ES3 chooser/factory; fbdev.rs 3 -> 2
- [ ] 4. checks.yml --test es_fixture
- [ ] 5. CHANGELOG + spec status line
