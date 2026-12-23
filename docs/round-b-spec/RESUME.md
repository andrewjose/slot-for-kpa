# Round B + guided setup: resume notes

## STATE (2026-12-23)
Proposed 3.3.0. Spec: SPEC.md. Integration branch: int/round-b.
Done, merged, reviewed (GO), CI Checks green: A1, A2, B1 (review fixes af48ad2d). Nothing is wired into the app yet.
Owner accepted all defaults for Q1-Q8 (2026-12-23). Open: whether a differently named copy may ever take another name (SaveOwners.nameFor); recommended no.
Running: A3 (wp/rb-a3), A4 (wp/rb-a4), RT (wp/rb-rt), G1 (wp/rb-g1). Then review, rounds 3-5 per SPEC.md. No release without the owner's go.

## HOW TO RESUME
- Rust: cargo +stable test -p slot-android --lib --offline (also --features runtime-tests, RUSTFLAGS="-L <egl stub dir>")
- Kotlin: runs in CI Checks (workflow checks.yml, dispatch on the branch).

## RULES AND DECISIONS
- A3, A5, B2 must follow the notes in changes/A2.md and changes/B1.md. They override SPEC A5/A6 in one place: the owner record is written BEFORE a pull (rows 3, 5, 7), not after.
- A4: SaveNameCleanup.kt and CloudUiLogic.kt HASHED_NAME recognise 8 hex only; names can now be 12. Clean Up must not offer a rebound ROM the plain name back.
- A6: document the rollback edge case (retargeted ROM, back to 3.2.0, another same-named ROM at the old path shares the save).

## PROGRESS LOG
- 12-23: spec; A1 b941b6af; A2 4af91617; B1 f702f818; merged f411583d; review af48ad2d.
