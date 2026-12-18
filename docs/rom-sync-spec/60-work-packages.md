# 60. Work packages

16 packages, each small enough for one agent session, with disjoint files where they run in parallel. Every package: read `01-decisions.md` and the pages it names first; keep its RESUME notes (`docs/rom-sync-spec/RESUME.md` gets one line per finished WP: date, commit, tests); commit at each green milestone with the repo identity (`saves-decisions.md`); no new dependencies; never touch `versionName`/Gradle versions; Kotlin is compiled only by CI, so run the JVM tests through CI or a local Gradle if Andrew has one; Python and Rust tests run locally.

Test counts are the minimum named tests per package; the shared vectors add 71 data-driven cases (ignore 38, hash 6, units 7, match 20) that every implementation runs.

## Server (`tools/save-server/`), maps to plan phase 1
| WP | Scope | Files | Tests (min) | Needs |
|---|---|---|---|---|
| **WP-1** | `slot-roms` root, options, write policy, caps, hash and ETag, hash cache, background hashing | `save_server.py`, new `romsync_common.py` (hash part), `test_roms_server.py`, fixtures 40-45, README options table | 12: root mapping and `--no-roms`; `.slot-*` and `.slotignore` writes 403; DELETE/MOVE 405 under `slot-roms`; per-root caps (80 MiB saves, roms cap, 413); 507 on low disk; `hash.json` vectors; small-file ETag = sha256; large-file `samp1` ETag changes with mtime; hash cache survives restart; `hash: null` / `complete: false` while hashing; PUT under `slot-roms` without `If-None-Match: *` -> 428; create-only PUT and COPY onto existing -> 412 | - |
| **WP-2** | Range and If-Range GET (all roots) | `save_server.py`, `test_roms_server.py` (Range class), fixtures 46-48 | 7: single range 206; suffix range; open range; unsatisfiable 416 with `Content-Range: */size`; If-Range match -> 206; If-Range mismatch -> 200 full; HEAD shows `Accept-Ranges: bytes` | WP-1 |
| **WP-3** | Resumable PUT (`10-server.md` 6), parts folder, sweep | `save_server.py`, `test_roms_server.py` (Upload class), fixtures 49-52 | 11: session start; chunk -> 202 with offset; wrong offset -> 409 and held offset; HEAD returns offset; finish -> 201 atomic rename; hash mismatch -> 422, nothing visible; destination appeared -> 412; total over cap -> 413; part older than 7 days swept; `parts.json` survives restart; two sessions for one path: second refused | WP-1 |
| **WP-4** | Ignore engine (Python), `.slotignore` load and reload | `romsync_common.py` (ignore part), `test_slotignore.py` | 5 + 38 vectors: vectors; reload on mtime change; 64 KiB / 2,000-rule caps; bad lines in `server_rules.errors`; CRLF and BOM | - |
| **WP-5** | Units, `/roms/index.json`, PROPFIND `Depth: infinity` | `save_server.py`, `romsync_common.py` (names, units), `test_roms_server.py` (Index class), `test_romsync_common.py` | 10 + 27 vectors: units vectors; match vectors (`q=`); schema fields; `system` / `q` / `include_ignored` / `units` / `fields` filters; ETag and 304; over-size listing 413; ignored files excluded by default; incomplete unit reports `missing`; Depth infinity only under `slot-roms`; Depth infinity limit | WP-1, WP-4 |
| **WP-6** | Request queue, `_devices`, read-only HTML page | `save_server.py`, `test_roms_server.py` (Requests and Page classes), fixtures 53-56 | 12: POST appends with id and 201; 200-request and 16 KiB limits; unknown op 400; PUT that only removes entries with matching If-Match -> 204; PUT that adds or edits -> 409; stale If-Match -> 412; `_devices` unconditional PUT; page needs auth (401); page search filters; page download links carry the path and support Range; CSP header present; file names are HTML-escaped (a `<script>` named ROM renders as text) | WP-1, WP-5 |

## Shared Kotlin engines (`fyi.slot.konkr.roms`), maps to phase 2
| WP | Scope | Files | Tests (min) | Needs |
|---|---|---|---|---|
| **WP-7** | `IgnoreRules` (`20-ignore.md` 4) | `roms/IgnoreRules.kt`, `test/.../roms/IgnoreRulesTest.kt` | 6 + 38 vectors: vectors; parse errors with line numbers; timing budget; memoised folder checks equal single checks over 1,000 paths; CRLF; BOM | - |
| **WP-8** | `RomHash` (sha256 / `samp1` over a random-access source), `RomNames` (stem, article move, fold, keys, `match`), `RomUnits` (grouping, unit id) | `roms/RomHash.kt`, `roms/RomNames.kt`, `roms/RomUnits.kt`, three tests | 6 + 33 vectors: hash vectors; units vectors; match vectors; article and fold edge cases (Unicode, `&`, apostrophes); unit id matches the Python reference; `samp1` reads only 16 blocks (counting source) | - |

Kotlin tests load the vectors from `docs/rom-sync-spec/vectors/` by walking up from `user.dir` to the folder that has `docs/` (no copies to drift).

## Client core, maps to phase 3
| WP | Scope | Files | Tests (min) | Needs |
|---|---|---|---|---|
| **WP-9** | `WebDavApi` / `MiniHttp` additions: `getRange` with If-Range, resumable upload client, `index()` with If-None-Match, `post`, failure mapping (`DavFailure` gains `PreconditionRequired`, `OffsetMismatch`, `HashMismatch`, `TooLarge`, `NoSpace`) | `saves/cloud/WebDavApi.kt`, `WebDavClient.kt`, `MiniHttp.kt` (additions only; no change to existing calls), `RomDavTest.kt` | 9: range resume; If-Range 200 restarts; chunked upload start/continue/finish; 409 offset recovery via HEAD; 422 surfaces as `HashMismatch`; index 304 keeps cache; POST request returns id; 428 and 412 mapping; download streams with bounded memory | WP-2, WP-3 (protocol only; tests use fakes) |
| **WP-10** | `RomSyncPlan` (30 section 2) and local state (`RomSyncState`: index, removed-here, local-only, server-index cache) | `roms/RomSyncPlan.kt`, `roms/RomSyncState.kt`, two tests | 14: every row of the 30 2.2 table; unit roll-up (MISSING, INCOMPLETE, SAME); incomplete listing plans nothing destructive; removed-here detection guard (unmounted root records nothing); explicit get clears removed-here; conflict name for a single file (and the ` 2` suffix); conflict move for a cue/bin set; member outside the sheet folder -> NEEDS_YOU; first push asks, local-only never pushes; smallest unit first, sheet last on upload; space check stops the plan; server address change clears bases; state files round-trip; corrupt state file is moved aside and rebuilt | WP-7, WP-8 |
| **WP-11** | Transfers: queue, `RomTransferService`, `RomSyncJobs`, `LocalSink` (File and SAF), requests, status file | `roms/RomQueue.kt`, `roms/RomRequests.kt`, `roms/RomStatus.kt`, `roms/android/RomTransferService.kt`, `roms/android/RomSyncJobService.kt`, `roms/android/LocalSink.kt`, manifest entries (service, job service with `BIND_JOB_SERVICE`, `FOREGROUND_SERVICE`, `ACCESS_WIFI_STATE`), tests | 12: queue persistence and resume from the part's real size; `.slot-old` repair after a crash; pause while playing and resume after; backoff 30 s / 2 min / 10 min; 401 stops the queue; 404 drops the item; queued get matched exactly once; ambiguous request fails with candidates; missing without `yes` waits for confirmation; request removal PUT; status JSON schema and 10 s throttle; File `LocalSink` append, finish and replace | WP-9, WP-10 |

## UI, maps to phase 4
| WP | Scope | Files | Tests (min) | Needs |
|---|---|---|---|---|
| **WP-12** | Rust rows 175-177 and actions 61-63; `RomUi`; ROM Sync settings page; status icon | `crates/slot-android/src/runtime.rs`, `MainActivity.kt` (three action lines), `roms/android/RomUi.kt`, `roms/android/RomSettingsPage.kt`, `roms/RomUiText.kt`, `SlotStatusIndicators.kt` + `StatusGlyph`, `roms/RomStatusHub.kt` | 6: Rust: `MENU_TEXT` and `LIBRARY_ROWS` counts; rows 175-177 -> actions 61-63. Kotlin `RomUiTextTest`: status line texts; system card text; mode cycle order; not-configured message | WP-10 (page data), WP-11 (status hub) |
| **WP-13** | Server Library screen | `roms/android/ServerLibraryActivity.kt`, `roms/ServerLibraryModel.kt`, manifest activity, test | 6: markers per unit state; live search uses the match tiers; selection totals and free space; Get allowed in off mode, Fetch Missing / Sync disabled; single plain unit starts without confirmation; not-enough-space disables Get | WP-10, WP-11 |
| **WP-14** | Library > Clean Up ROMs | `roms/android/RomCleanUpPage.kt`, `roms/RomCleanUp.kt`, test | 4: list built only from a complete listing; stale listing (>24 h) refreshes first, offline shows nothing to remove; removal deletes files and index entries; removal adds nothing to removed-here | WP-10 |

## CLI
| WP | Scope | Files | Tests (min) | Needs |
|---|---|---|---|---|
| **WP-15** | `slot-roms` (`50-cli.md`) | `tools/slot-roms/*`, `.gitignore` lines | 14 (`50-cli.md` 7) | WP-4, WP-5; WP-1..WP-6 for its server-backed tests |

## Docs and checks, maps to phase 5
| WP | Scope | Files | Tests (min) | Needs |
|---|---|---|---|---|
| **WP-16** | Docs at three levels (plain, engineer, deep) in `docs/rom-sync.md`; server README and RESUME; device test checklist; CI step for the Python tests and the vector checker; tracker | `docs/rom-sync.md`, `tools/save-server/README.md`, `tools/save-server/RESUME.md`, `docs/rom-sync-spec/device-checklist.md`, `.github/workflows/checks.yml` (one step: `python3 -m unittest discover -s tools/save-server -p 'test_*.py'`, the same for `tools/slot-roms`, and `python3 -I docs/rom-sync-spec/reference/check_vectors.py`) | 1: the CI step itself runs green | all |

Totals: 16 packages, at least 135 named tests plus the 71 vector cases in each of three implementations (Python server/CLI module, Kotlin, and the reference checker).

## Parallel plan
- **Round 1** (no dependencies, disjoint files): WP-1, WP-4, WP-7, WP-8.
- **Round 2**: WP-2 and WP-3 (both edit `save_server.py`: run them one after the other, or give WP-3 its own handler functions and merge after WP-2), WP-5, WP-9 (against the spec with fakes).
- **Round 3**: WP-6, WP-10, WP-15.
- **Round 4**: WP-11, WP-14.
- **Round 5**: WP-12, WP-13.
- **Round 6**: WP-16, then an Opus review of the whole branch against `01-decisions.md` and the vectors.

## Milestones (each one usable on its own)
1. **PC library online** (WP-1..WP-6, WP-15): the browser page lists and downloads ROMs with resume; `slot-roms list/get/missing` fetch to any PC; uploads are possible from the CLI. Restart the live server copy at `D:\slot-save-server\` with the new `save_server.py` (Andrew's step; `tools/save-server/RESUME.md` has the commands).
2. **Handheld on demand** (WP-7..WP-13 without pushes enabled): Server Library, Get, Fetch Missing, requests from the PC.
3. **Full sync** (pushes, auto-sync, Clean Up, WP-14, WP-16): what `rom-sync-plan.md` describes.

## Device checklist (WP-16 writes it out; summary)
On the KONKR and one other handheld: Get one small ROM; Get a two-disc PSX game and launch disc 2; pull the Wi-Fi mid-download and resume; launch a game mid-download (pauses) and exit (resumes); fill the SD card nearly full (clear message, nothing half-visible); remove a synced ROM on the device and run Sync (not re-downloaded, listed under Removed on This Device); delete a ROM on the server and check Clean Up; add a ROM on the device and see the first-push question; post `slot-roms request <device> get ...` from the PC and watch it arrive; check the browser page shows the device's status.
