# RESUME: tools/slot-roms (WP-15)

## STATE
- 2026-12-19: WP-15 implemented on branch `rs-wp15`: `slot_roms.py` (list, status, get, missing, sync, request, requests, ignore),
  tests (`test_slot_roms.py`, 14 spec tests + 2 extras; one skips until the server has the request queue, WP-6), README, config example,
  wrappers, `make-shortcut.ps1`, `.gitignore` lines. Not pushed, no release.
- Not verified here: `make-shortcut.ps1` (no PowerShell on the build box), HTTPS against `tailscale serve`.

## HOW TO RESUME
- Repo: `/home/claude/wt-rs-wp15` (Linux) = `E:\Projects\slot-for-kpa` (`/mnt/e/Projects/slot-for-kpa`). Folder `tools/slot-roms/`.
- Setup: Python 3.8+, nothing to install. Copy `config.example.ini` to `config.ini`.
- Test: `python3 -I -m unittest discover -s tools/slot-roms -p 'test_*.py'`; `cd tools/save-server && python3 -I -m unittest discover -p 'test_*.py'`.
- Run: `python3 tools/slot-roms/slot_roms.py status` (or `slot-roms.bat`). Deliver: planner merges and pushes; no release.

## RULES AND DECISIONS
- `01-decisions.md` wins. D13: no push without `--push`; `track_removed = false`.
- `romsync_common.py` is imported from `../save-server/` instead of the byte-identical copy 50-cli.md section 1 describes (WP-15 brief);
  test 12 checks the import resolves there and that no copy exists here.
- `--config PATH` replaces `config.ini` beside the script (instead of being searched after it).
- A server with no request queue: `request` exits 6 with "needs the newer save_server.py".
- `sync` of a system the server lacks proceeds when `<dest>/<system>` exists (so `--push` can create it); otherwise exit 4.

## PROGRESS LOG
- 2026-12-19: implementation + tests green (16 run, 1 skipped), docs, wrappers.

## KNOWN ISSUES / DEAD ENDS
- Loose files at the top of `slot-roms/` (system "") are not fetched by `get` (units only cover system folders).
- The request `dry_run` field is always false (global `--dry-run` posts nothing instead).
- Server index hash `null` (still hashing) gives SAME_UNVERIFIED for equal sizes, as the spec says; run again once the index is complete.
- Windows-invalid characters in server names are not rewritten.

## CLAUDE-ONLY ITEMS
- Project tracker row + online sheet for ROM Sync (WP-15) are the planner's to update (not reachable from this worktree).
