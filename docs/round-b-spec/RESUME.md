# Round B + guided setup: resume notes

## STATE (2026-12-23)
Proposed 3.3.0 (versionName still 3.2.0). Spec: SPEC.md. Integration branch: int/round-b.
Built and merged: B1, B2, B3 (unified manual states), C, D (RT), G1, G2 (guided setup), section A as save names by file name (changes/NAMES.md), extra save files (changes/EXTRAS.md). Documentation done: see below. Nothing has been run on a device.
Next: a personal test APK on the owner's go (the final review and its fixes are in, see REVIEW-final.md); the owner tests with PLAYTEST.txt. No release without the owner's go.
The larger same-named-ROM design is parked at e782059f (A1/A2 code on wp/rb-a1, wp/rb-a2).
Docs: ../save-names.md, ../guided-setup.md, ../cloud-states.md (section 8), ../saves-export-backups.md (section 5), ../ff-audio-stretch.md, ../koko-mode-s.md (section 4), ../turnkey-notices.md (3.3.0), ../../CHANGELOG.md (v3.3.0, not released), PLAYTEST.txt.

test21 (2026-12-24, spec ../test21-spec/SPEC.md): WP A (delete a ROM), B (compact Server Library), C (report names, footer), D (debug report, app), E (debug report, PC) are merged into int/round-b; F (integration docs, toast keys) is done. Not compiled by CI or run on a device as far as these notes know. Next: review of F, then a test build on the owner's go; the owner tests PLAYTEST.txt, NEW IN TEST21. The save server on the PC must be updated and restarted for the debug report. No release without the owner's go.

## HOW TO RESUME
- Rust: cargo +stable test -p slot-android --lib --offline (also --features runtime-tests, RUSTFLAGS="-L <egl stub dir>")
- Kotlin: runs in CI Checks (workflow checks.yml, dispatch on the branch).
- Toast list: python3 -I docs/menu-unify/tools/toast_inventory.py . --check (passes). Without --check it rewrites docs/menu-unify/TOASTS.md. Keys are file:line, so re-key tools/ann_*.txt after code moves lines.

## RULES AND DECISIONS
- B2 must follow the notes in changes/B1.md.
- Save names: SaveNames.tsv stays 4 columns (3.2.0 reads it). Same file name and same system = one save, in any folder on any device; different file name = separate save. Coded names ("Name [hash]") stay until Clean Up; never delete or overwrite them. Launches do not write SaveNames.tsv, except to take over a "Game (folder)" save.

## PROGRESS LOG
- 12-23: spec; A1 b941b6af; A2 4af91617; B1 f702f818; merged f411583d; review af48ad2d.
- 12-23: owner dropped the same-named-ROM design; section A replaced by the moved-ROM fix, implemented on int/round-b (changes/MOVE.md).
- 12-23: review 2 (moved-ROM fix, RT, G1): a moved ROM's private files (stale-state guard, own states, Polaroids) now go with its row, one write per batch; stretcher outside the audio lock; a restarted setup reads the list before it queues. G2 must be merged before a test build: until then Library > Set Up From Server does nothing.
- 12-23: review 3 (B2, high risk): restore into an empty slot fixed in the planner with a record of deletes (index line `E`), card pulled out and zero-filled writes in SlotMover; see the end of changes/B2.md. B3 may start. No test build with B2 before B3 is in.
- 12-23: section A built anew: save names follow the file name, one private id and one save folder for each name, identical copies show once, other versions with their folder on the label, Clean Up for all coded names (changes/NAMES.md). The moved-ROM fix is removed.
- 12-23: wp/rb-extras merged (changes/EXTRAS.md): a newer .nv/.mcr/.flash/.ngf in the save folder is used or asked about, and eject keeps a file it has not seen under a dated name. Its guard uses the private id, Clean Up forgets its records, and ROM Sync ignores the dated copies.
- 12-23: DOC: toast inventory annotations fixed (ae3fd023), docs, CHANGELOG, PLAYTEST.txt. Docs commits carry [skip ci].
- 12-23: a "Game (folder)" save of 3.2.0 is taken over by itself at the first scan or launch (save_names/takeover.rs, saves/TakenOver.kt; NAMES.md "Takeover"). keepOtherSaves keeps the .rtc with the save.
- 12-23: final review (REVIEW-final.md) and its fixes: the cloud waits for the first name pass (F1), uncompared copies wait (F2), PLAYTEST.txt completed (F3), F4, F6, the scan loop of F8, F9's sentence. Then Clean Up Save Names and ROM removal traced end to end, six more fixes (C1-C4, R1, R2, same file). Local harness: /home/claude/rbt-saf/go.sh (3104 checks, with cleaned.kt). Toast keys follow the code again.
- 12-23: M1 of the independent review: an older save in the folder a game's saves moved to is asked about, never uploaded over the newer one (NAMES.md, "When the home folder changes"; `m1...` tests in CloudSyncTest). Minor 2: in Manual the look for saves of downloaded games comes again after BUSY. Minor 1 is a known limit in NAMES.md.
- 12-23: review of the M1 fix: launches that are not looked at (Share Core Saves, paused, uncopied) note an older save of another folder too; the cloud's `.srm` brings its `.rtc`; the `.rtc` can be answered first. JVM tests 1657, local harness 3104 checks. Open: the older save under the other GBA core's name (NAMES.md, Known limits).
- 12-23: ROM Sync review R1-R6 (branch fix/rom-review from a04f935a): Needs You instead of unasked renames, more default ignore rules, new list before Sync, ETag check of big ROMs, temp sweep at server start. R5 (a ROM renamed on the PC) is only documented. Details: docs/rom-sync.md D11, "Review fixes of 3.3.0"; tests in RomReviewFixTest.
- 12-24: second review (REVIEW-sync.md, "Second review"): N1-N4 and N7 fixed, N5, N6, N8 are documented limits. A big ROM with only a new date on the PC is listed, never fetched unasked. Harness /home/claude/rbt-saf/go.sh with N1/N7 checks in a1.kt (3234 checks), JVM tests 1710 locally, plus OwnNewerTest in CI.
- 12-24: check of those fixes: R1 (regression of N3: an interrupted Resume went up unasked), R2, R5 fixed; REVIEW-sync.md, last table. Then R1's second half (importBeforeLaunch: shared GBA, read error, extra files), R3, R4, R6 as known limits. Harness 3306 checks, JVM 1714.

- 12-23: review of the save sync (REVIEW-sync.md): B1, A1, A2, S1, C1, D1, E1 and both known issues fixed, each with tests (`CloudSyncReviewTest`); S2 is a known limit. ../cloud-saves.md section 12, PLAYTEST.txt part 3B. JVM tests 1688, local harness 3190 checks. fix/rom-review is merged on top (6e741bb8): JVM tests 1705, local harness 3190 checks, server suite 219.

## KNOWN ISSUES (for the review)
- S2: the question pages know the device of the cloud's save only from its resume state (needs a description file beside each save on the server).
- A local tag v3.3.0 already exists from upstream (7cfc205a); origin has none. Mind it when tagging a release.
- Open from the final review: F5 (a takeover that can't be written always says "free some space"), F7 (same file name on GB and GBA before either was started), pairs without file dates are compared at every scan, Clean Up with a just downloaded coded save in another ROM folder.
