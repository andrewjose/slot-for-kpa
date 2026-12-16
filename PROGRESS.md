# T0 koko-api progress (branch koko-api, base shader-s0)
- [x] koko/{mod,error,manifest}.rs skeleton, koko_presets(), lib exports, serde deps (Cargo.lock +2 lines)
- [x] fbo.rs: 5 Compositor methods (+ upload_game_redraw/_sized_redraw), set_canvas_target in begin_frame
- [x] pipeline.rs: GamePass koko/canvas_fbo/canvas_size, draw(&mut self), upload split, draw_koko stub, abandon/restore/recovery_bytes
- [x] fixture tests/fixtures/koko-mini/manifest.json (+ placeholder glsl/std/*) and unit test koko_presets_lists_fixture_in_order
- [x] plan copy docs/koko-runner-plan.md
Acceptance: `CARGO_TARGET_DIR=/tmp/slotgfx-target cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --lib --test context_recovery --test lcd_effect --test es_fixture --test pipeline --test curvature` green; `cargo +stable check --locked --offline -p slot-android` ok.
Known: `--test blit no_shake_is_the_plain_centred_rect` fails on the base too (pre-existing).
Next: T2 (koko-core) branches from this commit.
