# RESUME: tools/save-server

## UPDATE 2026-12-22 (turnkey sync WP5: watchdog and read-only check, branch onboard/wp5)
- Spec: `docs/onboarding/SPEC.md` section 4 (S1, S2) and 7.
- [x] step 1: `watchdog.py` + `test_watchdog.py` (23 tests).
- [x] step 2: `make-watchdog-task.ps1`, stop flag in `windows/`, boot task settings in `setup_server.py` (+ `test_setup_server.py`).
- [x] step 3: `check-server.ps1`, `check-fixtures/`, `test_powershell.ps1` (41 checks under pwsh 7.4.6); [x] step 4: Checks step; [x] step 5: docs, spec tick.
- Tests: `python3 -m unittest discover -s tools/save-server -p 'test_*.py'` = 212 OK; `tools/slot-roms` = 27 OK; vectors 0 failures; `test_powershell.ps1` 41 checks, 0 failures (pwsh 7.4.6 on Linux). Checks run 51134762093 (workflow_dispatch, at 459fe2dd): both jobs green, new PowerShell step included.
- NOT deployed. Not verified: anything on Windows (Windows PowerShell 5.1, the Scheduled Task cmdlets, real `netstat` / `powercfg` / `tailscale` output, the live `run-at-boot.bat` and `server-control.ps1`).
- Deploy (PC, live `D:\slot-save-server\`): copy `check-server.ps1` and run it first (read-only). Back up `run-at-boot.bat`, `server-control.ps1`, `setup_server.py` to `E:\Projects\_BACKUPS\slot-save-server\`; compare the two `windows/` files with the live ones; stop the server; copy `watchdog.py`, `make-watchdog-task.ps1`, `setup_server.py`, `windows/server-control.ps1`, `windows/run-at-boot.bat` (or add only the `config\stopped` line to the live bat); start with `schtasks /Run /TN "slot Save Server"`; run `check-server.ps1` again and apply its fixes; `make-watchdog-task.ps1`.
- Playtest: spec section 10, items 16 and 17.
- FOR CLAUDE / ANDREW: tracker row + Change log line, online sheet and the Project status doc: not reachable from this worktree (record "slot turnkey sync WP5: server watchdog and check-server.ps1 on onboard/wp5, not deployed"). Launchpad registry (`E:\Projects\_LAUNCHPAD\tools.json`): add the two scripts once deployed.

## UPDATE 2026-12-21 (next round WP PY, branch wp/py, not pushed, not deployed)
- Done: 2e replace retry, 2f prune by server time, 3c alias backstop, 2d 428 for bare save PUTs, 3a ROM root sentinel (`--roms-init`, `--roms-adopt`), 3f listings do not hash. Details: `docs/next-round-spec/changes/PY.md`.
- Tests: `cd tools/save-server && python3 -m unittest` = 186 OK; `cd tools/slot-roms && python3 -m unittest` = 27 OK.
- Next: review; deploy `save_server.py`, `romsync_common.py`, `prune_versions.py`, `snapshot.py`; check on the PC (2e, 3c, one sync with 3.1.0); Kotlin follow-up (fixtures/steps 19 and 21).
- FOR CLAUDE / ANDREW: tracker row + Change log line and the online sheet: not reachable from this worktree.

## UPDATE 2026-12-19 (ROM Sync, branch rs-wp16, not pushed)
- `save_server.py` now also serves `/slot-roms/` (ROM library) and `/roms/` (index.json, HTML page); new helper module `romsync_common.py` (hash, ignore, names, units, index). New options: `--roms-root --roms-max-gb --chunk-max-mb --no-roms --hash-workers` (README table). Endpoints: Range/If-Range GET, resumable PUT (`Slot-Upload-Id`, `Content-Range`), `GET /roms/index.json`, `PROPFIND Depth: infinity` under slot-roms, `POST /slot-roms/_requests/<device>.json`, `_devices/<device>/roms-status.json`, `GET /roms/`.
- **DEPLOY: copy `save_server.py` AND `romsync_common.py`** to the live folder (`D:\slot-save-server\`) and restart; the CLI `tools/slot-roms` also imports `romsync_common.py` from `../save-server/`.
- Tests: `python3 -m unittest discover -s tools/save-server -p 'test_*.py'` = 130 OK; `tools/slot-roms` = 16 OK; `python3 -I -W error docs/rom-sync-spec/reference/check_vectors.py` = ignore 38, hash 6, units 7, match 20, failures 0. CI runs all three (`checks.yml`, step "Test ROM Sync server, CLI and shared vectors").
- Docs: `docs/rom-sync.md` (plain / engineer / deep), `docs/rom-sync-spec/` (spec, `RESUME.md`, `device-checklist.md`).
- Not verified: the Android side on a device; the server against Andrew's real ROM folder over `tailscale serve`.
- FOR CLAUDE / ANDREW: tracker row + dated Change log line for ROM Sync (docs, CI step) and the online sheet: not reachable from this worktree.


## UPDATE 2026-12-13 (branch claude/3.0.18-snap, from claude/3.0.18-manual, not pushed)
- Added `snapshot.py` / `snapshot.bat` / `make-snapshot-task.ps1` / `test_snapshot.py` (nightly snapshot of data\ into snapshots\ beside it, `--dest` for another drive, keep newest 14 + first of each of 12 months, restore helper; README "Snapshots" + "Restoring from a snapshot").
- `save_server.py`: RFC 4331 `quota-used-bytes` (cached 60 s) / `quota-available-bytes` on root when requested and on `slot-saves/` Depth 0; fixture `10b-propfind-quota-root.http`; tests for quota and the RFC 7231 `Date` header (28 tests). The client uses quota (falls back to summing listed sizes) and `Date` for the clock-skew check.
- Live copy on Andrew's PC is D:\slot-save-server\ (moved from E:). Copy the new files there (snapshot.*, make-snapshot-task.ps1, updated save_server.py), restart the server, run `make-snapshot-task.ps1` once (asks y/n), then `snapshot.bat --dry-run`.
- Not verified: snapshot.bat and both .ps1 only reviewed by hand (no Windows/PowerShell here); Task Scheduler cmd quoting `/c "set SLOT_SNAP_QUIET=1&& "<bat>""` is the thing to check first (Start-ScheduledTask, look for exit code 0).
- FOR CLAUDE / ANDREW: tracker row + Change log line (slot AJ 3.0.18 save-server snapshot + quota) and online sheet: not reachable from this worktree.

## STATE
- Date: 2026-12-13. Work group WG6 of the slot AJ 3.0.17 plan. Branch `claude/3.0.17-wg6`, not pushed.
- Done: `save_server.py` (stdlib WebDAV), `test_save_server.py` (24 tests pass), `fixtures/*.http` (26 requests + format doc), `docker-compose.yml`, `start-save-server.bat`, `make-desktop-shortcut.ps1`, `README.md` (3 levels), `AGENTS.md`.
- Not verified: rclone image tag, `--etag-hash sha256` spelling, `{SHA}` htpasswd acceptance, rclone's conditional-PUT behaviour (no Docker daemon here); the .bat/.ps1 were only read, never run (no Windows/PowerShell here).
- Not delivered to `E:\Projects\slot-for-kpa\tooling\save-server\`: the caller does that.

## HOW TO RESUME
- Repo path: `E:\Projects\slot-for-kpa\tooling\save-server\` (`/mnt/e/Projects/slot-for-kpa/tooling/save-server/`); in the repo `tools/save-server/`.
- Setup: Python 3.8+ only.
- Test: `python3 -I test_save_server.py`, `python3 -I test_snapshot.py`, `python3 -I test_roms_server.py`, `python3 -I test_romsync_common.py`, `python3 -I test_slotignore.py`, or everything: `python3 -m unittest discover -s tools/save-server -p 'test_*.py'` from the repo root; then `python3 -m py_compile *.py`.
- Snapshot: `snapshot.bat` (desktop shortcut "slot Save Server - Snapshot now"), nightly task via `make-snapshot-task.ps1`.
- Run: `python3 save_server.py data --htpasswd config/htpasswd` or `start-save-server.bat`; Docker: `docker compose up -d`.
- HTTPS: `tailscale serve --bg --https=443 http://127.0.0.1:8080`.
- Deliver: copy the folder (without `data/`, `config/`) to the E: path above when told. Live copy: copy `save_server.py` AND `romsync_common.py` (and restart).

## RULES AND DECISIONS
- Never deletes or moves (DELETE and MOVE 405), never overwrites by COPY (412). ETag = `"sha256-hex"`. Conditional PUT atomic. Binds 127.0.0.1. Basic auth, `{SHA}` htpasswd.
- `restart: unless-stopped`, never `always` without Andrew's word. Offline-friendly, stdlib only, no new dependencies.
- snapshot.py only reads data\, prunes only `data-YYYYMMDD-HHMMSS` folders directly in the snapshots folder, never nests dest in data. Stdlib only, offline.
- The fixtures are the contract with WG1 (Kotlin WebDavClient). Changing them means telling WG1/WG7.

## PROGRESS LOG
- 2026-12-13: server + tests + fixtures + compose committed; bat/ps1 + docs added.
- 2026-12-13 (review fixes, branch claude/3.0.17-wg7fix): MOVE -> 405, COPY never overwrites (412), fixtures 15a/16/17/17a/18/22a match the client's `_versions/<Core>/<stem>/<ts>-<device>.<ext>` layout, README Level 2/3 and the rclone claim corrected, probe test added (24 tests).

## KNOWN ISSUES / DEAD ENDS
- rclone behaviours above unverified; check with the commands in README "rclone details".
- Python server: no LOCK/PROPPATCH (the app does not need them); Range is supported since ROM Sync (WP-2); ETag cache keyed on (mtime_ns, size). The rclone/Docker variant has none of the ROM Sync features.
- MOVE answers 405 and COPY onto an existing file answers 412 (review fix M6, 2026-12-13); the app never calls MOVE and only COPYs to new names.

## CLAUDE-ONLY ITEMS
- Project tracker row + dated Change log line (`E:\Projects\_PROJECT-TRACKER.md`) and the online sheet: not reachable from this worktree. FOR CLAUDE / ANDREW: record "slot AJ 3.0.17 WG6 save-server tooling done on claude/3.0.17-wg6; rclone flags unverified".
- Ask Andrew: enable cleartext http for ts.net? (not enabled; `tailscale serve` HTTPS preferred).
