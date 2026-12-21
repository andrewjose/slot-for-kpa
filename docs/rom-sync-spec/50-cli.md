# 50. `slot-roms`, the PC command line tool

For Andrew and for Claude/OpenCode agents on a PC: list the server library, fetch ROMs into a local folder, see what a handheld is doing, and post requests to a handheld. Same HTTPS API, same semantics (`30-operations.md`) as the app.

## 1. Shape
- Folder `tools/slot-roms/`: `slot_roms.py` (the tool), `romsync_common.py` (byte-identical copy of `tools/save-server/romsync_common.py`; a test compares them), `config.example.ini`, `slot-roms.bat` (Windows: `py -3 "%~dp0slot_roms.py" %*`), `slot-roms` (POSIX shell wrapper), `make-shortcut.ps1`, `test_slot_roms.py`, `README.md`, `RESUME.md`.
- Python 3.10+ standard library only (`urllib.request`, `ssl`, `json`, `hashlib`, `configparser`, `argparse`). Runs with no internet: it only talks to the server over the tailnet (standing rule: offline tooling).
- `config.ini` beside the script is gitignored (add `tools/slot-roms/config.ini` and `tools/slot-roms/*.password` to `.gitignore`).
- `make-shortcut.ps1` puts a desktop shortcut "slot-roms" that opens a PowerShell window in the tool folder and runs `slot-roms status` (standing rule: a desktop shortcut per tool). It is a script Andrew runs; nothing installs it automatically.

## 2. Config
`config.example.ini`:
```ini
[server]
url = https://pc-name.tailnet-name.ts.net      ; same address the handhelds use (no /slot-roms)
user = andrew
; password = ...                                ; or:
password_file = slot-roms.password             ; one line, beside this file, gitignored
timeout = 30                                   ; seconds per request (transfers stream; this is the idle timeout)
; ca_file = C:\path\to\ca.pem                   ; only for a self-signed server

[local]
dest = E:\ROMS\slot-roms                       ; default --to; laid out like the server: <dest>/<system>/<path>
device_name = pc                               ; used in conflict names "(from pc)" and as requests' "from"
track_removed = false                          ; true = keep a removed-here list for dest like a device (D13)
ignore =                                       ; extra device-layer rules, separated by ";"
```
- Lookup order for each value: command-line flag, environment (`SLOT_ROMS_URL`, `SLOT_ROMS_USER`, `SLOT_ROMS_PASSWORD`, `SLOT_ROMS_DEST`), then `config.ini` beside the script, then `--config PATH`.
- `url` must be `https://`, as in the app; plain `http://` is accepted only to `127.0.0.1` or `localhost` (exit 2 otherwise, with a separate message for `*.ts.net` names, which `tailscale serve` gives an https address).
- The password never appears in output or logs (redacted like `Redact.kt`); `--json` output never includes it.

## 3. Commands
Global flags: `--dry-run` (print the plan, change nothing, exit as if done), `--json` (machine output, one JSON document on stdout; messages go to stderr), `--to DIR`, `--config PATH`, `-q`/`-v`.

| Command | Does | Exit |
|---|---|---|
| `slot-roms list [SYSTEM] [--files] [--hidden] [--local]` | Units (or files) on the server with size and a marker against `--to` (`have`, `partial`, `update`, `conflict`, `removed`, `hidden`). `--local` lists what is in `--to` and whether the server has it. | 0 |
| `slot-roms status [--device NAME]` | Server summary (systems, counts, bytes, hashing progress) and `--to` summary. With `--device`: that device's `roms-status.json` (state, current transfer, queue, failures, requests) and its pending requests. Without `--device`: one line per device found under `_devices/`. | 0, 5, 6 |
| `slot-roms get QUERY [--all] [--pick N]` | Match (30 section 3) and download the unit(s) into `--to`. Ambiguous: prints numbered candidates, exit 3. | 0, 1, 3, 4, 7 |
| `slot-roms missing [SYSTEM] [--yes] [--include-removed]` | List units the server has and `--to` lacks, with sizes and total; asks `Fetch 14 games (7.9 GiB)? [y/N]`; `--yes` skips the question. Non-interactive (no TTY) without `--yes`: lists and exits 0 without fetching. | 0, 1, 7 |
| `slot-roms sync SYSTEM [--push] [--yes]` | Downloads missing, applies updates, keeps both on conflict. Uploads new local files only with `--push` (D13), with the first-push question unless `--yes`. Never deletes either side. | 0, 1, 7 |
| `slot-roms request DEVICE get QUERY` / `missing [SYSTEM]` / `sync SYSTEM` `[--yes]` | Posts to `_requests/DEVICE.json` (`10-server.md` 8). `get` is matched on the PC first: ambiguous -> exit 3 and nothing posted, so the device always receives one exact unit path. `--yes` marks `missing`/`sync` to run without a question on the device (D9). Prints the request id. | 0, 3, 4, 5, 6 |
| `slot-roms requests DEVICE` | Pending requests for that device and the outcomes in its status file. | 0 |
| `slot-roms ignore test PATH` | Which rule (layer, line, text) decides PATH, using built-in + server `.slotignore` + config `ignore`. Accepts `\` or `/`. | 0 |
| `slot-roms ignore show` | The three layers with line numbers and any parse errors. | 0 |

Exit codes are the table in `30-operations.md` section 9.

## 4. Output
- Plans print in the `30-operations.md` 2.4 format; transfers print one progress line per file (`\r`-updated on a TTY, one line per 10% otherwise, so agent logs stay short) and a summary line: `Fetched 3 files (1.1 GiB) in 2m14s. 0 failed.`
- `--json` documents: `list` -> `{"units":[...]}` (the index schema plus `local`), `status` -> `{"server":{...},"local":{...},"devices":[...]}`, `get`/`missing`/`sync` -> the plan JSON plus `"results":[{"path","op","ok","error"}]`, `request` -> `{"id": ...}`. Ambiguous -> `{"ambiguous":[{"unit","title","system","size"}]}` with exit 3.
- Agents: README has a short "For agents" section: always run with `--json`, use `--dry-run` first for `missing`/`sync`, resolve exit 3 with `--pick` or a longer query, never pass `--push` unless asked.

## 5. Local state
`<dest>/.slot-roms/` holds `state.json` (the local sync index, 30 section 5), `removed-here.json` when `track_removed = true`, and part files under `<dest>/.slot-roms/parts/` (not hidden beside the target, since Windows has no hidden-by-dot rule; they are named by the sha256 of the server path). Downloads, resume, verification and finishing follow 30 section 10 with these paths. `.slot-roms/` is matched by the built-in `.slot-*` rule, so pointing `dest` at a folder the server also serves would never upload it.

## 6. Safety rails
- Never deletes anything on the server (it has no DELETE/MOVE code at all) and never deletes local files except its own part files and the `.slot-old` step of a replace.
- Refuses a `--to` that resolves inside the server's own `--roms-root` when run on the same PC (compares the realpaths it can see; prints "this is the server's own ROM folder") so a local sync can never loop.
- Downloads stop with exit 7 when free space is under the file size + 256 MiB.

## 7. Tests (`tools/slot-roms/test_slot_roms.py`, stdlib `unittest`)
Run the real server (`tools/save-server/save_server.py`) on 127.0.0.1 with a temp root and HTTP (the server's existing test mode), seed files, and run the CLI's `main()` in-process:
1. config precedence (flag > env > file) and password redaction in `-v` output;
2. `list` / `list --local` markers for a seeded tree (have, partial, update, conflict, hidden);
3. `get` exact path, title-key match, ambiguous (exit 3, candidates in JSON), not found (exit 4);
4. `get` of an m3u unit fetches every member, sheet last;
5. interrupted download resumes with Range (kill after 1 MiB via a test hook), and a server-side change in between restarts from 0 (If-Range);
6. hash mismatch -> one retry -> failure, part removed;
7. `missing --dry-run` changes nothing; `missing` without TTY and without `--yes` only lists;
8. `sync` without `--push` uploads nothing; with `--push --yes` uploads create-only; a 412 race becomes a keep-both;
9. conflict naming for a single file and for a cue/bin set;
10. `request` posts, `requests` shows it, ambiguous `request ... get` posts nothing;
11. `ignore test` reports the deciding rule for each layer;
12. `romsync_common.py` in both folders are byte-identical;
13. `--to` inside the server root is refused;
14. `py_compile` of every `.py` in the folder (standing rule: syntax-check scripts before handing them over).
