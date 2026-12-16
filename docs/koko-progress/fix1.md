# fix1: koko review findings F1 + F5 (branch koko-fix1, worktree /home/claude/wt-koko-fix1, base 2c6e2c6)
Owns crates/slot-gfx/src/koko/** and crates/slot-gfx/tests/koko_*.rs. Review: docs/koko-review.md.

## Status
- [x] F1 regression test `koko_runner::failed_switch_to_other_bundle_then_resize` (fails on 2c6e2c6: chain.rs:98 index out of bounds, len 3 index 3)
- [x] F1 fix: chain + programs bound to the library they were built from
- [x] F1 hot-path hardening (no index panic from mismatched manifests)
- [x] F5 test `koko_runner::switch_refused_when_old_and_new_exceed_the_budget` (fails on 2c6e2c6: both chains applied, 2 x 132.6 MiB) + fix
- [x] full test run: lib 31, context_recovery 1, curvature 1, es_fixture 2, koko_golden 3, koko_runner 20, lcd_effect 1, all pass; clippy --tests clean (only the existing power.rs screen_rect warning)
## Status: ALL DONE

## Commands
Test: KOKO_BUNDLE=/home/claude/kbundle/koko-c175a679-conv1 KOKO_SIGS=/home/claude/kbundle/sigs CARGO_TARGET_DIR=/tmp/slotgfx-target-fix1 cargo +stable test --locked --offline -p slot-gfx --no-default-features --features test-support --lib --test koko_runner --test koko_golden --test context_recovery --test lcd_effect --test es_fixture --test curvature
Commit: git -c user.name=andrewjose -c user.email=9953619+andrewjose@users.noreply.github.com commit

## Log
- F1 test: bundle A = koko-mini (3 passes); bundle B = temp copy with a 4th pass (copy of `final`) and a broken final2.frag. Apply A, switch to B (Compile fails, A kept), change input 224->240 and V (fit 800x600): no panic, Resized, A's 3 programs, picture equals a fresh A-only run (mean diff < 0.5). Then a working 4-pass B applies and resizes cleanly.
- F1 fix:
  - `ProgramSet.lib: Arc<KokoLibrary>` replaces `lib_id`; `is_from(&lib)` = Arc::ptr_eq. Reuse check uses it.
  - `KokoChain.lib: Arc<KokoLibrary>`, taken from its programs. `KokoChain::new(spec)` no longer takes a `Checked`: the manifest is always the programs' own, so chain/programs of two bundles cannot be combined.
  - `fit_to` uses `chain.lib`, never `self.lib`; errors (not panics) if programs and chain differ.
  - `apply_statics(progs)` returns Result and refuses programs of another library.
  - Hardening: `KokoChain::new` checks pass count, sampler list lengths, sampler source indices and preset index and returns `KokoError::Manifest("internal: ...")`; `run()` checks Arc::ptr_eq + pass/bind counts once per run (one compare, no allocation) before any indexing; `GpuTimer::begin_pass/end_pass` ignore an out-of-range pass instead of indexing. The UBO `eval` indices (sizes[n], values[i]) are validated per manifest and now always see the chain's own manifest.
  - Behaviour after a failed switch to another bundle: the old look stays (also across resizes) until the spec changes. After a context loss the runner rebuilds the current spec (B), which fails again and falls back to the builtin picture (unchanged design).
- F5 fix: `ChainSpec.held_bytes` (= current chain's fbo_bytes in `build`, 0 in `fit_to`, which drops the old chain first); `manifest::check_budget_with(new, held)`; new error `KokoError::OverBudgetWithCurrent { new, current }`: "targets need X MiB while the current preset still holds Y MiB: over the 256 MiB budget (keeping the current preset; switch to a builtin shader first, or lower the screen size)". The old chain stays Active. Unit test in manifest::tests::budget_refuses_over_256_mib.
- F5 test: input 1600x1600, light applied (132.6 MiB), then mini-nofb refused with OverBudgetWithCurrent, light kept; after set_koko(None) mini-nofb applies.
- Goldens run with KOKO_SIGS=/tmp/fix1-golden/sigs (a copy) so the PNGs went to /tmp/fix1-golden/rust-out, not /home/claude/kbundle/rust-out.
