# T2 koko-core progress (branch koko-core, worktree /home/claude/wt-koko-core, base koko-api f7f43fe)
Plan: docs/koko-runner-plan.md sections 0-2, 6 (T2), 7. Owns crates/slot-gfx/src/koko/**, src/pipeline.rs, src/fbo.rs,
crates/slot-gfx/tests/koko_*.rs, tests/support/koko_frame.rs, tests/fixtures/koko-mini/**.

## Hand-offs
- MINI FIXTURE READY (for T1): /home/claude/wt-koko-core/crates/slot-gfx/tests/fixtures/koko-mini
- T1 sigs committed: tests/fixtures/koko-mini/expected/{light,bare,mini-nofb}-960x640.sig.json (from /home/claude/kbundle/mini-sigs)

## Status: ALL DONE
- [x] 1 mini fixture GLSL + manifest
- [x] 2 manifest full parse + validation + unit tests (koko::manifest::tests, caps, ubo, library, runner)
- [x] 3 GL core: caps, programs (UBO offsets from GL), targets, samplers, ubo, chain run
- [x] 4 runner state machine (build-then-swap, warm-up 32, black check, context loss) + Pixel AA present in pipeline.rs
- [x] 5 timer (EXT_disjoint_timer_query) + crt-pi baseline; KokoEvent::log_line()
- [x] 6 tests koko_runner.rs (18) + koko_golden.rs (3)
- [x] 7 golden vs T1 bundle: light/slotmask/tv-ntsc 960x640 match (max diff 0.0005/255 = sig rounding). PNGs /home/claude/kbundle/rust-out/

## Findings
- Mesa reports GL_UNIFORM_BLOCK_DATA_SIZE 1216 for the 1204-byte koko UBO (padded to 16): runner accepts size..=round16(size) and allocates the GL size.
- T1 manifest requires.texture_units=14 but final_pass binds 15 samplers: runner uses max(bindings, hint) for the caps check (ES3 guarantees 16).

## Commands
Test: KOKO_BUNDLE=/home/claude/kbundle/koko-c175a679-conv1 KOKO_SIGS=/home/claude/kbundle/sigs CARGO_TARGET_DIR=/tmp/slotgfx-target-core cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --lib --test koko_runner --test koko_golden --test context_recovery --test lcd_effect --test es_fixture --test curvature
Commit: git -c user.name=andrewjose -c user.email=9953619+andrewjose@users.noreply.github.com commit
