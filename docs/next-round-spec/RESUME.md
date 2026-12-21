# Next-round spec: RESUME

## STATE
- 2026-12-21: spec in progress on branch `spec/next-round` (worktree /home/claude/wt-labels, base f71412b4 = controller fix on next/pocket-title-match). No code changed.
- Scope (owner, 2026-12-21): 10 items: 1 NGP box art, 2 save-sync review findings, 3 ROM Sync gaps, 4 path-independent label cache, 5 small fixes, 6 unified manual save states, 7 FF audio time-stretch, 8 koko parameter page, 9 global default shader preset, 10 preset name on the Shader row.
- Done in SPEC.md: (updated below as items land)

## HOW TO RESUME
- Read `docs/next-round-spec/SPEC.md`. Items are written in order; a missing item = not specced yet. Re-run the spec for missing items only.
- Sources: PC handoff E:\Projects\slot-for-kpa\HANDOFF.md (/mnt/e/Projects/slot-for-kpa/HANDOFF.md), repo docs/, CHANGELOG.md.
- Tests without a device: `cargo +stable test -p slot-android --lib --offline`; `python3 -m unittest` in tools/save-server; pure-JVM Kotlin tests run in CI (Checks workflow).

## NEXT STEP
- Finish remaining items, then rounds / work packages / open decisions. Then owner go per round. No release without the owner's go.
