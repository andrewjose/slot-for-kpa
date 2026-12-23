# Save names follow the file name (round B): progress

Spec: `NAMES-SPEC.md`. Branch `int/round-b`, worktree `/home/claude/wt-rb`.

Resume: read "Left", then `git log`. Rust tests: `CARGO_TARGET_DIR=/home/claude/slot-for-kpa/target CARGO_INCREMENTAL=0 cargo +stable test -p slot-android --lib --offline`
(also `--features runtime-tests` with `RUSTFLAGS="-L /tmp/egllib"`, about 8 minutes). Kotlin JVM tests: `/home/claude/rbn-kt/run.sh` (most, not the Android glue; that compiles in CI only).

Done:
- Steps 2, 3, 4 (Rust half), 5 (engine half): `save_names.rs`, `moved_files.rs`, JNI, `game.rs`.

Left:
- Kotlin callers (4, 5), save home and library (5b), delete the moved-ROM code (6), Clean Up (7), cloud ids (8), docs (9).
