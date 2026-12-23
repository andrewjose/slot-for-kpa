# Round B + guided setup: resume notes

## STATE (2026-12-23)
Proposed 3.3.0 (versionName still 3.2.0). Spec: SPEC.md. Integration branch: int/round-b.
Built and merged: B1, B2, B3 (unified manual states), C, D (RT), G1, G2 (guided setup), section A as save names by file name (changes/NAMES.md), extra save files (changes/EXTRAS.md). Documentation done: see below. Nothing has been run on a device.
Next: review of the merged result (diff against SPEC.md, section 0 guarantees, mixed-version and rollback), then a personal test APK on the owner's go; the owner tests with PLAYTEST.txt. No release without the owner's go.
The larger same-named-ROM design is parked at e782059f (A1/A2 code on wp/rb-a1, wp/rb-a2).
Docs: ../save-names.md, ../guided-setup.md, ../cloud-states.md (section 8), ../saves-export-backups.md (section 5), ../ff-audio-stretch.md, ../koko-mode-s.md (section 4), ../turnkey-notices.md (3.3.0), ../../CHANGELOG.md (v3.3.0, not released), PLAYTEST.txt.

## HOW TO RESUME
- Rust: cargo +stable test -p slot-android --lib --offline (also --features runtime-tests, RUSTFLAGS="-L <egl stub dir>")
- Kotlin: runs in CI Checks (workflow checks.yml, dispatch on the branch).
- Toast list: python3 -I docs/menu-unify/tools/toast_inventory.py . --check (passes). Without --check it rewrites docs/menu-unify/TOASTS.md. Keys are file:line, so re-key tools/ann_*.txt after code moves lines.

## RULES AND DECISIONS
- B2 must follow the notes in changes/B1.md.
- Save names: SaveNames.tsv stays 4 columns (3.2.0 reads it). Same file name and same system = one save, in any folder on any device; different file name = separate save. Coded names ("Name [hash]") stay until Clean Up; never delete or overwrite them. Launches do not write SaveNames.tsv.

## PROGRESS LOG
- 12-23: spec; A1 b941b6af; A2 4af91617; B1 f702f818; merged f411583d; review af48ad2d.
- 12-23: owner dropped the same-named-ROM design; section A replaced by the moved-ROM fix, implemented on int/round-b (changes/MOVE.md).
- 12-23: review 2 (moved-ROM fix, RT, G1): a moved ROM's private files (stale-state guard, own states, Polaroids) now go with its row, one write per batch; stretcher outside the audio lock; a restarted setup reads the list before it queues. G2 must be merged before a test build: until then Library > Set Up From Server does nothing.
- 12-23: review 3 (B2, high risk): restore into an empty slot fixed in the planner with a record of deletes (index line `E`), card pulled out and zero-filled writes in SlotMover; see the end of changes/B2.md. B3 may start. No test build with B2 before B3 is in.
- 12-23: section A built anew: save names follow the file name, one private id and one save folder for each name, identical copies show once, other versions with their folder on the label, Clean Up for all coded names (changes/NAMES.md). The moved-ROM fix is removed.
- 12-23: wp/rb-extras merged (changes/EXTRAS.md): a newer .nv/.mcr/.flash/.ngf in the save folder is used or asked about, and eject keeps a file it has not seen under a dated name. Its guard uses the private id, Clean Up forgets its records, and ROM Sync ignores the dated copies.
- 12-23: DOC: toast inventory annotations fixed (ae3fd023), docs, CHANGELOG, PLAYTEST.txt. Docs commits carry [skip ci].

## KNOWN ISSUES (for the review)
- A game that was in two All Systems folders uses the plain name after the update until Clean Up: its latest save, resume point and Polaroids stay under "Game (folder)" meanwhile (save_names.rs decide / older_name). Not lost, but looks lost; consider whether to take them over automatically.
- RomFolders.kt's header still says such copies show twice (comment only).
- A local tag v3.3.0 already exists from upstream (7cfc205a); origin has none. Mind it when tagging a release.

