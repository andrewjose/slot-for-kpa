# T2 koko-core progress (branch koko-core, worktree /home/claude/wt-koko-core, base koko-api f7f43fe)
Plan: docs/koko-runner-plan.md sections 0-2, 6 (T2), 7. Owns crates/slot-gfx/src/koko/**, src/pipeline.rs, src/fbo.rs,
crates/slot-gfx/tests/koko_*.rs, tests/support/koko_frame.rs, tests/fixtures/koko-mini/**.

## Hand-offs
- MINI FIXTURE READY (for T1): /home/claude/wt-koko-core/crates/slot-gfx/tests/fixtures/koko-mini
  (manifest.json + glsl/std/{accum,up2,final}.{vert,frag}.glsl). T1 writes sigs to /home/claude/kbundle/mini-sigs/, T2 commits them to expected/.

## Status
- [x] 1 mini fixture GLSL + manifest (force list = 7 Mode S keys, files[] + sha256 filled)
- [ ] 2 manifest full parse + validation + unit tests
- [ ] 3 GL core: caps, programs, targets, samplers, ubo, chain run
- [ ] 4 runner state machine (build-then-swap, warm-up, black check, context loss) + pipeline/fbo present
- [ ] 5 timer + crt-pi baseline
- [ ] 6 tests koko_runner.rs + koko_golden.rs
- [ ] 7 golden run against T1 bundle

## Commands
Test: CARGO_TARGET_DIR=/tmp/slotgfx-target-core cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --lib --test koko_runner --test koko_golden --test context_recovery --test lcd_effect --test es_fixture --test curvature
Commit: git -c user.name=andrewjose -c user.email=9953619+andrewjose@users.noreply.github.com commit
