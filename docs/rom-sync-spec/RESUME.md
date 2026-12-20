# RESUME: ROM Sync + Server Library spec (docs only)

## STATE (2026-12-18)
- Branch `spec/rom-sync`, based on `wip/3.0.21-queue` (da86e02, where `docs/rom-sync-plan.md` landed). Docs only: no app, server or CLI code changes.
- Spec complete: README, 01-decisions, 10-server, 20-ignore, 30-operations, 40-app, 50-cli, 60-work-packages, 70-open-choices, `vectors/` (4 files, 71 cases), `reference/` (romsync_ref.py, check_vectors.py).
- Waiting on: Andrew's read of `70-open-choices.md` (29 defaults). Nothing is blocked by it; WP round 1 can start on the defaults.

## HOW TO RESUME
- Clone: `git clone --depth 1 -b spec/rom-sync https://github.com/andrewjose/slot-for-kpa` (or fetch the branch into an existing clone).
- Check the reference + vectors: `python3 -I -W error docs/rom-sync-spec/reference/check_vectors.py` (stdlib only, offline). Expected: `cases: ignore 38, hash 6, units 7, match 20; failures 0`.
- Build: follow `60-work-packages.md` rounds. Add one line per finished WP under WORK LOG below (date, WP, commit, tests).

## CHECKLIST (spec)
- [x] 01-decisions, 10-server, 20-ignore, 30-operations
- [x] 40-app, 50-cli
- [x] 60-work-packages, 70-open-choices
- [x] vectors + reference checker pass
- [x] pointer added to docs/rom-sync-plan.md and top RESUME.md
- [x] pushed; tracker block written (in the report to Andrew)

## WORK LOG
- 2026-12-18: spec written and pushed (Claude).
- 2026-12-18: WP-1 done on branch rs-wp1: slot-roms root, caps, write policy, hash/ETag, hash cache, background hashing; test_roms_server.py 24 tests green, test_save_server.py 30 green (Claude).
- 2026-12-18: WP-4 ignore engine (romsync_common.py ignore section, test_slotignore.py) done on branch rs-wp4 (Claude).
- 2026-12-18: WP-7 IgnoreRules.kt + IgnoreRulesTest.kt written on branch rs-wp7 (Kotlin not compiled locally; logic cross-checked against the 38 vectors with a Python port; CI compile pending).
- 2026-12-18: WP-8 (RomHash, RomNames, RomUnits + 3 tests) on branch rs-wp8 (Claude). Not compiled locally; vectors cross-checked via a line-by-line Python port.
- 2026-12-19: WP-2 (Range/If-Range GET+HEAD, all roots) on branch rs-wp23; fixtures 46-48, Range class 7 tests; full suite 89 green (Claude).
- 2026-12-19: WP-3 (resumable PUT, parts folder, parts.json, 7-day sweep) on branch rs-wp23; fixtures 49-52, Upload class 11 tests; full suite 100 green (Claude).
- 2026-12-19: WP-5 step 1 (names/units/match in romsync_common.py + test_romsync_common.py, 27 vectors green) on branch rs-wp5 (Claude).
- 2026-12-19: WP-5 done on branch rs-wp5: /roms/index.json (filters, ETag/304, 413), PROPFIND Depth infinity under slot-roms, units+match in romsync_common; test_roms_server.py Index 10 tests, test_romsync_common.py 27 vectors (5 tests), all server tests + check_vectors green (Claude).
- 2026-12-19: WP-9 done on branch rs-wp9: WebDavApi/WebDavClient/MiniHttp additions (getRange+If-Range, resumable upload client, index/getIfChanged 304, post, romPut, 5 DavFailure cases) + RomDavTest.kt 9 tests; compiled and run locally with Gradle's bundled kotlinc 2.0.21 + JUnit (RomDavTest 9, WebDavClientTest 28, MiniHttpTest 24, RedactTest 18 all OK) (Claude).
- 2026-12-19: WP-6 done on branch rs-wp6: request queue (POST append, PUT clear-only with If-Match, limits), _devices status check, read-only HTML page /roms/ (CSP, escaping, search, ignored, devices); fixtures 53-56, test_roms_server.py Requests 8 + Page 6 tests (all server tests 67 roms/30 save/8 ignore/5 common green, check_vectors OK) (Claude).
- 2026-12-19: WP-10 done on branch rs-wp10: roms/RomSyncPlan.kt (pure planner: 2.2 table, unit roll-up, conflicts, first push, ordering, space check, planGet) + roms/RomSyncState.kt (RomJson codec, index/removed-here/local-only/server-index cache, atomic store, corrupt-file recovery) + RomSyncPlanTest 11 + RomSyncStateTest 3; compiled with Gradle-bundled kotlinc 2.0.21 + JUnit, 14 tests OK (Claude).
- 2026-12-19: WP-15 done on branch rs-wp15: tools/slot-roms (slot_roms.py, README, RESUME, AGENTS, config.example.ini, wrappers, make-shortcut.ps1, test_slot_roms.py 16 run/1 skipped until WP-6 queue), .gitignore lines; save-server suite 115 green (Claude).
- 2026-12-19: WP-14 done on branch rs-wp14: roms/RomCleanUp.kt (pure: complete+fresh listing only, >24 h refreshes first, offline shows nothing, removal deletes files + index entries, nothing to removed-here), roms/android/RomCleanUpPage.kt (SlotModalDialog wrapper, CI-unverified), RomCleanUpTest 4 tests; compiled with Gradle-bundled kotlinc 2.0.21 + JUnit, 4 OK (Claude).
- 2026-12-19: WP-11 step 1 (pure JVM): roms/RomQueue.kt, RomTransfer.kt (engine), LocalSink.kt (File backend, targets), RomRequests.kt, RomStatus.kt + 42 tests (RomQueueTest 7, RomTransferTest 14, RomRequestsTest 9, RomStatusTest 5, LocalSinkTest 5... see test files); compiled with Gradle-bundled kotlinc 2.0.21 + JUnit, 56 OK incl. WP-10's 14 (Claude).
- 2026-12-19: WP-11 done on branch rs-wp11: Android glue (roms/android: RomTransferService, RomSyncJobService+RomSyncJobs, SafLocalSink/AndroidRomFiles in LocalSink.kt, RomRuntime/RomSyncHooks), manifest (FOREGROUND_SERVICE, two services; ACCESS_WIFI_STATE already present), roms/RomLive.kt, docs/rom-sync-spec/wp11-wiring.md; 46 new JVM tests (RomQueueTest 7, RomTransferTest 15, RomRequestsTest 9, RomStatusTest 5, LocalSinkTest 4, RomLiveTest 3, ...) all green with kotlinc 2.0.21 + JUnit (60 incl. WP-10's 14). Android classes typechecked only against hand-written stubs, CI unverified (Claude).
- 2026-12-19: WP-13 step 1: roms/ServerLibraryModel.kt (pure: markers, filter/search tiers, totals/footer, buttons, decideGet, fetch-missing ids, queue items) + ServerLibraryModelTest 9 tests OK with Gradle-bundled kotlinc 2.0.21 + JUnit (Claude).
- 2026-12-19: WP-13 done on branch rs-wp13: roms/android/ServerLibraryActivity.kt + ServerLibraryDevice.kt + ServerLibraryHooks, manifest activity, docs/rom-sync-spec/wp13-notes.md; ServerLibraryModelTest 9 OK (kotlinc 2.0.21 + JUnit); Activity/Device type-checked only against hand-written stubs, CI unverified (Claude).
- 2026-12-19: WP-12 step 1 (Rust) on branch rs-wp12: MENU_TEXT 178, LIBRARY_ROWS 14 (rows 175-177), ROM_SYNC/SERVER_LIBRARY/CLEAN_UP_ROMS actions 61-63, runtime tests 641 green (library_ 8 incl. new library_rom_sync_rows_map_to_actions_61_to_63) (Claude).
- 2026-12-19: WP-12 step 2 (pure Kotlin): roms/RomUiText.kt, RomStatusHub.kt, RomSyncPrefs.kt + RomUiTextTest 5 tests; compiled with Gradle-bundled kotlinc 2.0.21 + JUnit, RomUiTextTest 5 + RomLiveTest 3 OK (Claude).
- 2026-12-19: WP-12 done on branch rs-wp12: RomUi, RomSettingsPage, RomLocal, status glyphs, MainActivity wiring, wp12-notes.md; RomUiTextTest 6 tests green (kotlinc 2.0.21 + JUnit); Rust 641 green. Android classes CI-unverified (Claude).
- 2026-12-19: WP-16 done on branch rs-wp16 (commit 166bf49): docs/rom-sync.md (plain/engineer/deep), save-server README+RESUME+AGENTS (deploy both files, new options/endpoints, test commands), device-checklist.md, checks.yml step 'Test ROM Sync server, CLI and shared vectors' (YAML parsed with ruby+yq), CHANGELOG v3.1.0 (unreleased), links in README.md and docs/cloud-saves.md; tests: save-server 130 OK, slot-roms 16 OK, check_vectors 71 cases 0 failures (Claude).
- 2026-12-19: FIX-SERVER on branch rs-fix-server: _resolve case-insensitive + roms-root alias refusal + trailing dot/space; resumable finish retry (HEAD / chunk / bytes */total, stuck session no longer wedges path); /roms/ search without <form>; test_roms_server 77 OK, test_save_server 30 OK, slot-roms 16 OK, check_vectors 0 failures (Claude).
- 2026-12-19: FIX-CLI done on branch rs-fix-cli: late-file create-only/update re-check, complete:false deferral, removed-here guard split, ETag resume, romsync_common.py copy + tests; slot-roms 25 OK, save-server 130 OK, check_vectors 0 failures (Claude).
- 2026-12-19: FIX-KOTLIN step 1 (pure JVM) on branch rs-fix-kotlin: confirmed upload finish (A), create-only/base re-check before a download finishes (B), Clean Up always refreshes + skips files synced after the listing (C), first-push answer only from prefs (D), ETag stored from the first answer + no splice without If-Range + hash from a changed ETag (F), layered ignore decides + safe server paths + case-insensitive File sink (G), removed-here guard only suppresses recording (H), 7-day part sweep helper (I); 127 roms JVM tests green with kotlinc 2.0.21 + JUnit 4.13.2 (Claude).
- 2026-12-19: FIX-KOTLIN done on branch rs-fix-kotlin: Android glue (E) RomSyncCore (application context only; planning/requests/page data moved out of RomUi), RomQueueRunner (shared by the service worker and the job's in-job fallback when startForegroundService is refused), RomTransferService stopSelfResult(lastStartId) + running cleared only in onDestroy, RomSyncJobService runs passes in a cold process; SAF names case-insensitive (G), unsafe server paths refused in RomSystemFolder.target (G), SAF/File part sweep (I), Server Library passes listingFetched (C). 127 roms JVM tests green (kotlinc 2.0.21 + JUnit 4.13.2); Android classes type-checked against hand-written stubs only, CI unverified (Claude).
