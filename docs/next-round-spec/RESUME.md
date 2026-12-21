# Next-round spec: RESUME

## STATE
- 2026-12-21: spec in progress on branch `spec/next-round` (worktree /home/claude/wt-labels, base f71412b4 = controller fix on next/pocket-title-match). No code changed.
- Scope (owner, 2026-12-21): 10 items: 1 NGP box art, 2 save-sync review findings, 3 ROM Sync gaps, 4 path-independent label cache, 5 small fixes, 6 unified manual save states, 7 FF audio time-stretch, 8 koko parameter page, 9 global default shader preset, 10 preset name on the Shader row.
- SPEC.md is COMPLETE (2026-12-21): items 1-10, Rounds, Work packages, Open decisions D1-D11, Sources not available. Committed on spec/next-round, not pushed.

- 2026-12-21: round A + S work packages (wp/py, l, sv, rs, small, sh, up, lint) integrated on branch `int/round-a` (worktree /home/claude/wp-int); CHANGELOG 3.1.2 and `docs/controller-list-fix.md` written. Host tests green; the Android Kotlin is not compiled (CI), nothing run on a device, no version bump. D1-D11 text below NEXT STEP predates this work.

## HOW TO RESUME
- Read `docs/next-round-spec/SPEC.md`. Items are written in order; a missing item = not specced yet. Re-run the spec for missing items only.
- Sources: PC handoff E:\Projects\slot-for-kpa\HANDOFF.md (/mnt/e/Projects/slot-for-kpa/HANDOFF.md), repo docs/, CHANGELOG.md.
- Tests without a device: `cargo +stable test -p slot-android --lib --offline`; `python3 -m unittest` in tools/save-server; pure-JVM Kotlin tests run in CI (Checks workflow).

## NEXT STEP
- Owner answers D1-D11 (SPEC.md, Open decisions). Then: 3.1.1 = controller fix after the test8 playtest; start round S (server) and round A work packages in parallel; round B after round A is released. No release without the owner's go.
- Not done here: PC handoff file, project tracker and online sheet updates (the coordinator session owns those).
