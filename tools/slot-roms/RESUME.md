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
- `romsync_common.py` here is a byte-identical copy of `tools/save-server/romsync_common.py` (50-cli.md section 1), imported first
  (then `SLOT_ROMS_COMMON_DIR`, then `../save-server`). Regenerate with `cp ../save-server/romsync_common.py .`; test 12 fails on drift, 12b runs the folder alone.
- FIX-CLI (Round 2): downloads of MISSING files are create-only (link(), late file -> keep both); UPDATE re-checks local hash == base first;
  a partial index (`complete:false`) defers conflicts (SKIP "deferred") and never yields GONE; "fewer than half present" only stops recording
  removed-here, an unreadable system root skips the system (with `track_removed`); the GET ETag is stored for If-Range and a 206 with another ETag restarts.
- `--config PATH` replaces `config.ini` beside the script (instead of being searched after it).
- A server with no request queue: `request` exits 6 with "needs the newer save_server.py".
- `sync` of a system the server lacks proceeds when `<dest>/<system>` exists (so `--push` can create it); otherwise exit 4.

## PROGRESS LOG
- 2026-12-22: turnkey WP4 (branch onboard/wp4): other folder names per system (`SYSTEM_ALIASES`, `platform_of`); `sync md` finds `genesis`.
- 2026-12-19: FIX-CLI on branch rs-fix-cli: review items 1-5, tests T15a-h + 12/12b, 25 tests green.
- 2026-12-19: implementation + tests green (16 run, 1 skipped), docs, wrappers.

## KNOWN ISSUES / DEAD ENDS
- Loose files at the top of `slot-roms/` (system "") are not fetched by `get` (units only cover system folders).
- The request `dry_run` field is always false (global `--dry-run` posts nothing instead).
- Server index hash `null` (still hashing) gives SAME_UNVERIFIED for equal sizes, as the spec says; run again once the index is complete.
- Windows-invalid characters in server names are not rewritten.

## CLAUDE-ONLY ITEMS
- Project tracker row + online sheet for ROM Sync (WP-15) are the planner's to update (not reachable from this worktree).
