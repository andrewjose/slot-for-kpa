# slot-roms

PC command line tool for the slot ROM Sync library: list the server's ROMs, fetch them into a folder,
see what a handheld is doing, and post requests to a handheld. Same HTTPS API and the same rules as the
app (`docs/rom-sync-spec/30-operations.md`); this folder implements `50-cli.md`.

Standard library only, Python 3.8+, no internet needed (it only talks to your own server over the tailnet).

## Plain-language overview
The server keeps your ROM library on the PC. `slot-roms` is the PC-side remote control: `slot-roms get "metal slug"`
copies that game from the server into a local folder (resuming if it was interrupted, and checking the copy is
exact); `slot-roms missing` fetches everything the folder lacks; `slot-roms request odin3 get "metal slug"` asks
a handheld to download it. It never deletes anything, on the server or locally (except its own part files).

## Setup
1. Python 3.8+ on the PC. This folder carries `romsync_common.py`, a byte-identical copy of
   `../save-server/romsync_common.py`, and imports it first, so the folder works when copied on its own. After changing the
   server module run `cp ../save-server/romsync_common.py romsync_common.py` (test 12 fails on drift). `SLOT_ROMS_COMMON_DIR`
   still overrides.
2. Copy `config.example.ini` to `config.ini` (gitignored) and fill in `url`, `user`, and a `password_file`
   (`slot-roms.password`, one line, gitignored) or set `SLOT_ROMS_PASSWORD`. With nothing configured and a terminal, it asks.
3. `slot-roms.bat status` (Windows) or `./slot-roms status`. `make-shortcut.ps1` puts a desktop shortcut (run it yourself once).

Value order: command-line flag, environment (`SLOT_ROMS_URL`, `SLOT_ROMS_USER`, `SLOT_ROMS_PASSWORD`, `SLOT_ROMS_DEST`,
`SLOT_ROMS_SERVER_ROOT`), then the config file (`--config PATH`, else `config.ini` beside the script). The password is
never printed or logged (replaced by `***`), and never appears in `--json` output.

## Commands
Global flags (before or after the command): `--dry-run`, `--json`, `--to DIR`, `--config PATH`, `--url`, `--user`,
`--ignore RULE` (repeatable), `-q`, `-v`.

| Command | Does |
|---|---|
| `list [SYSTEM] [--files] [--hidden] [--local]` | units on the server with a marker against `--to` (`have`, `partial`, `update`, `conflict`, `removed`, `hidden`; blank = not here). `--local`: what is in `--to` and whether the server has it |
| `status [--device NAME]` | server summary, `--to` summary; with `--device` that handheld's status and queue, without it one line per device |
| `get QUERY [--all] [--pick N]` | match (30 section 3) and download the game(s). Several matches: numbered list, exit 3 |
| `missing [SYSTEM] [--yes] [--include-removed]` | list what `--to` lacks, ask `Fetch 14 games (7.9 GiB)? [y/N]`. No terminal and no `--yes`: lists only |
| `sync SYSTEM [--push] [--yes]` | download missing, apply updates, keep both on conflict; uploads new local files only with `--push` |
| `request DEVICE get QUERY` / `missing [SYSTEM]` / `sync SYSTEM` `[--yes]` | post to `_requests/DEVICE.json`; `get` is matched here first, so the handheld receives one exact path |
| `report DEVICE [--no-logs] [--wait 600] [--out DIR] [--last]` | ask a handheld for its status and Debug Log, wait, save them to `DIR/<device>-<time>/` (default: current folder), print a summary |
| `requests DEVICE` | pending requests and the outcomes in the handheld's status file |
| `ignore test PATH [--dir]` / `ignore show` | which rule decides a path (built-in, server `.slotignore`, device) / the three layers |

`SYSTEM` is the server's folder name. Another name of the same system also works when exactly one server folder
matches (`sync md` finds `genesis`; the files stay under `genesis/`); with several, exit 4 lists them. Requests are
posted with the server's folder name.

Exit codes: 0 done, 1 partly done, 2 usage error, 3 ambiguous, 4 not found, 5 sign-in failed, 6 server unreachable
(also: the server has no request queue yet), 7 not enough space, 8 refused (ignored path).

Local files: `<dest>/<system>/<path>` (same layout as the server). `<dest>/.slot-roms/` holds `state.json`, `removed-here.json`
(only with `track_removed = true`) and `parts/` (resumable downloads, named by the sha256 of the server path, with a small
`.json` beside each holding the ETag the part was started under, which is what `If-Range` uses).

Safety: no DELETE or MOVE code at all; refuses a `--to` that is (or lies inside) the server's own ROM folder (configured
`roms_root`, or a folder holding `.slot-server`); a download needs file size + 256 MiB free (exit 7).

## Debug report
`slot-roms report odin3` posts a `report` request and looks for the answer every 5 s. The device answers only if
**Answer Debug Requests** is on there (ROM Sync > Sync Settings, off by default) and only while slot. is open (on the shelf,
not during a game). Saved: `status.json`, `slot-log.txt`, `slot-log.1.txt` (no logs with `--no-logs`). `--wait 0` only asks;
`--last` fetches the last answer without asking. Exit 1: not answered in time, or answered without a report (switched off,
or a slot. older than test21); 4: `--last` and no report yet; 6: the server is too old for `report` (copy the new
`save_server.py` over the running one and restart it, see `../save-server/README.md`). Passwords and server names are masked
by the device; game file names are not, so look before you pass the files on.

## For agents
- Always run with `--json` (one JSON document on stdout; messages go to stderr).
- Use `--dry-run` first for `missing` and `sync`.
- Exit 3 means ambiguous: resolve it with `--pick N`, `--all`, or a longer query / the exact `system/file` path.
- Never pass `--push` unless the user asked for uploads.
- Never print or store the password; use `SLOT_ROMS_PASSWORD` or the gitignored `password_file`.

## Tests
`python3 -I -m unittest discover -s tools/slot-roms -p 'test_*.py'` from the repository root. The tests start the real
`tools/save-server/save_server.py` on 127.0.0.1 and call `main()` in-process. The request-queue test against the real
server skips itself until the server accepts `POST /slot-roms/_requests/<device>.json` (WP-6).

## Notes (engineer level)
Everything is `http.client`, one connection per request (no pooling), downloads stream 64 KiB at a time to a part file,
resume with `Range` + `If-Range` using the part's recorded ETag (a `200` answer means the server file changed: restart at 0),
and are verified (size, then `sha256`/`samp1` via `romsync_common.hash_file`) before the atomic rename. Uploads are a
create-only PUT (`If-None-Match: *`, `Slot-Content-Hash`) or, over 64 MiB, a resumable PUT of 64 MiB chunks keyed by an
upload id derived from path, size and mtime (HEAD asks the offset first). A 412 re-plans the file: same hash = already
there, else keep both. Classification, units, matching and ignore rules are the shared `romsync_common` code.
