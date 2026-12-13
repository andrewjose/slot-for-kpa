# RESUME: tools/save-server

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
- Test: `python3 -I test_save_server.py`, `python3 -I test_snapshot.py`, and `python3 -m py_compile *.py`.
- Snapshot: `snapshot.bat` (desktop shortcut "slot Save Server - Snapshot now"), nightly task via `make-snapshot-task.ps1`.
- Run: `python3 save_server.py data --htpasswd config/htpasswd` or `start-save-server.bat`; Docker: `docker compose up -d`.
- HTTPS: `tailscale serve --bg --https=443 http://127.0.0.1:8080`.
- Deliver: copy the folder (without `data/`, `config/`) to the E: path above when told.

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
- Python server: no Range, no LOCK/PROPPATCH (the app does not need them); ETag cache keyed on (mtime_ns, size).
- MOVE answers 405 and COPY onto an existing file answers 412 (review fix M6, 2026-12-13); the app never calls MOVE and only COPYs to new names.

## CLAUDE-ONLY ITEMS
- Project tracker row + dated Change log line (`E:\Projects\_PROJECT-TRACKER.md`) and the online sheet: not reachable from this worktree. FOR CLAUDE / ANDREW: record "slot AJ 3.0.17 WG6 save-server tooling done on claude/3.0.17-wg6; rclone flags unverified".
- Ask Andrew: enable cleartext http for ts.net? (not enabled; `tailscale serve` HTTPS preferred).
