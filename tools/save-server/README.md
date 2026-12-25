# slot cloud-saves server

A tiny WebDAV server that keeps your slot save files on your own PC (later Unraid), reachable only over your tailnet.
slot's Library > Saves > Cloud Saves talks to it. Two ways to run it, same behaviour, same data folder layout:

| | Docker (preferred) | `save_server.py` (no Docker) |
|---|---|---|
| What | `rclone serve webdav` in a container | stdlib Python, one file |
| Needs | Docker Desktop (WSL) now, Unraid later | Python 3.8+, nothing to install |
| Start | `docker compose up -d` | `start-save-server.bat` (desktop shortcut) |

Files here: `docker-compose.yml`, `save_server.py`, `romsync_common.py` (ROM Sync helpers, imported by `save_server.py` and by `tools/slot-roms`), `test_save_server.py`, `test_roms_server.py`, `test_romsync_common.py`, `test_slotignore.py`, `test_prune_versions.py`, `prune_versions.py`, `setup_server.py`, `fixtures/*.http`, `start-save-server.bat`,
`make-desktop-shortcut.ps1`, `watchdog.py`, `make-watchdog-task.ps1`, `check-server.ps1`, `check-fixtures/`, `test_powershell.ps1`, `test_watchdog.py`, `test_setup_server.py`, `snapshot.py`, `snapshot.bat`, `make-snapshot-task.ps1`, `test_snapshot.py`, `RESUME.md`, `AGENTS.md`.

## Watchdog and server check (Windows)

**Plain:** if the server freezes or disappears, a helper on the PC notices within about five minutes and starts it again. "slot Server - stop" still keeps it off. A second script looks over the PC (does the server start with Windows, is Tailscale up, will the PC go to sleep) and tells you what is wrong and what to type to fix it. It changes nothing itself.

**Engineer:**
- `make-watchdog-task.ps1` (asks y/n, administrator) registers `slot Save Server - Watchdog`: `watchdog.py` every 5 minutes as SYSTEM, 4-minute limit.
- `check-server.ps1` (read-only; best as administrator) prints OK / PROBLEM / UNKNOWN per item with fix commands. Exit code 0 / 1 / 2. It does not print the ts.net name.
- `setup_server.py` now gives the boot task no time limit (Windows' default ends a `schtasks` task, and with it the restart loop, after 72 hours) and lets it run on battery, offers the watchdog, and keeps an existing `run-at-boot.bat` that differs unless you say otherwise.
- `server-control.ps1 stop` writes `config\stopped`; `start`, `restart` and `run-at-boot.bat` remove it.

**Deep:**
- One run: stop flag, then `OPTIONS http://127.0.0.1:<port>/` (port read from `run-at-boot.bat`), 3 tries 10 s apart, 10 s each; any HTTP status is healthy. Else listeners from `netstat -ano` (a TCP line with far end `0.0.0.0:0` / `[::]:0`, because the state word is translated) and processes from `Win32_Process`.
- A listening `python*` whose command line names `save_server.py` is ended (that process only). Any other listener, or an unreadable one, is logged and left. With no listener, a `save_server.py` whose parent is the `run-at-boot.bat` shell is ended. After 40 s it asks again, and only with no loop running does `schtasks /Run /TN "slot Save Server"`.
- At most 3 repairs an hour (`logs\watchdog.json`; if it cannot be written, nothing is done). `logs\watchdog.log` rotates at 1 MB, one old copy, and never holds a command line. `--dry-run` prints the decision.
- `check-server.ps1 -FixtureDir <dir>` judges saved outputs (`check-fixtures/`); `test_powershell.ps1` runs them in Checks. `powercfg` is read by setting GUID and the last two hex numbers of its block (AC, DC); Tailscale's `ForceDaemon` is absent from `debug prefs` when off; an absent `KeyExpiry` on a running node means expiry is disabled.

## Level 1: plain language

Your game saves normally live only on the phone. This is a small server on your own computer that holds a copy, so a
second device, or a new phone, can get your saves back. Nothing goes to a company's cloud: the server runs at home and
only your devices on Tailscale can reach it. It never deletes anything. If two devices changed the same save, the loser
is kept in a `_versions` folder on the server, so you can always get an old save back.

Quick start (Windows, no Docker):
1. Double-click `make-desktop-shortcut.ps1` (right-click > Run with PowerShell) once to get a desktop shortcut.
2. Windows one-shot instead of the manual steps: run `setup-save-server.bat` (asks for administrator rights; login, start at boot, nightly snapshot, `tailscale serve`; `--dry-run` previews). Otherwise: run the shortcut. First time it asks for a user name and password. Leave the window open. (Started with `windows\server-control.ps1` or its desktop .cmd files, the server has no window: use "slot Server - status" to see that it runs and "slot Server - stop" to stop it.)
3. In a terminal: `tailscale serve --bg --https=443 http://127.0.0.1:8080`
4. Once: run `make-snapshot-task.ps1` (right-click > Run with PowerShell). It asks first, then sets up a nightly backup copy of your saves and a desktop shortcut "slot Save Server - Snapshot now".
5. In slot: Library > Saves > Cloud Saves. Server address `https://<pc>.<tailnet>.ts.net/`, your user, password, a device name. Sync Mode (Options) starts on MANUAL: press SYNC NOW to sync; switch to AUTOMATIC for sync on eject and launch checks.

Backups: every night at 03:00 the server's data folder is copied to a `snapshots` folder next to it (only if something changed). The newest 14 copies
are kept, plus the first one of each month. The ROM library is never part of a snapshot: the `slot-roms` folder directly inside `data\` (the default ROM folder) is skipped, so ROMs and their half-finished upload parts are not copied (a ROM folder you point somewhere else is not under `data\` at all). To get an old save back, see "Restoring from a snapshot" below.
The server also tells slot how much space the saves use and how much is free on the drive, and slot compares the PC's clock with your phone's (since slot AJ 3.0.20 nothing is decided by time: a save or save state changed on two devices is always asked about).

## Level 2: for software engineers

It is plain WebDAV (RFC 4918 subset): HTTP verbs over a folder tree. slot is the client; the server is a dumb
content-addressed file store with optimistic concurrency.

- Storage is one directory tree. Under the configured URL the client uses `slot-saves/<Core>/<stem>.<ext>` for the current save,
  `slot-saves/_versions/<Core>/<stem>/<yyyyMMdd-HHmmss>-<device>.<ext>` for every copy that was replaced, and
  `slot-saves/_devices/<device>.json` (plus a tiny `_devices/.probe`, see below) for informational files. The folder layout is owned by the
  client (`CloudLayout` in `CloudSync.kt`); the server only stores paths.
- ETag is the SHA-256 of the content, `"sha256-<hex>"`, never the mtime. This is what lets the client run a three-way merge
  (base hash from its last sync, local hash, remote ETag) instead of trusting clocks.
- Writes are conditional. `PUT` with `If-Match: <etag>` succeeds only if the file is still what the client last saw; otherwise
  `412 Precondition Failed` and the client re-plans. `If-None-Match: *` means "create only". The check and the swap happen
  under one lock and the file is replaced atomically (write temp, `rename`), so two devices cannot interleave.
- A `PUT` under `slot-saves/` with neither `If-Match` nor `If-None-Match: *` is refused with `428` (only
  `slot-saves/_devices/`, the small status files, is exempt), so `curl -T` or `rclone copy` cannot replace a save.
  `--allow-unconditional-saves` restores the old behaviour.
- Before every upload, a client does `COPY` of whatever is on the server into `_versions/` with `Overwrite: F` (a file that is not there yet just answers 404).
- No `DELETE` and no `MOVE`: both answer `405`. `COPY` onto an existing file answers `412` whatever `Overwrite` says. The design never propagates
  deletes, so the server cannot lose data on a client bug.
- The client probes the server once (Test Connection, first sync, or before it would replace a file): two `PUT slot-saves/_devices/.probe` with
  `If-None-Match: *`; the second must be `412`. A server that does not honour that (some proxies, some WebDAV servers) is detected, the page shows a
  warning and the client then only ADDS new files and never replaces a cloud copy. This server honours it, so it gets full sync.
- Historical limitation (slot AJ 3.0.19 and older, both-changed "newest wins"; 3.0.20 asks instead): the server's `Last-Modified` is when the file was UPLOADED, not when the save was made on the device.
  The client compares this device's file time with that upload time, so a save made earlier on another device but uploaded later can look newer.
  Nothing is lost (the older copy is always kept in `_versions/` or `_replaced/`), a tie or an unknown time asks the player, and a game played after an
  unchecked launch asks instead of guessing, but "newest" is only as good as that approximation.
- Auth is HTTP Basic. TLS is not in the server: `tailscale serve` terminates HTTPS (cert for `*.ts.net`) and proxies to 127.0.0.1:8080.
  The server binds loopback by default for that reason.

### Docker (rclone)

1. Make `config/htpasswd`. Offline: `python3 save_server.py --make-htpasswd andrew > config/htpasswd` (writes a `{SHA}` line).
   Or with bcrypt: `docker run --rm httpd:2 htpasswd -nbB andrew 'password' > config/htpasswd`.
2. `mkdir data` then `docker compose up -d`. Logs: `docker compose logs -f`.
3. `tailscale serve --bg --https=443 http://127.0.0.1:8080`. Check with `tailscale serve status`.
4. URL to type into slot: `https://<pc>.<tailnet>.ts.net/` (your PC's MagicDNS name; see `tailscale status`).
5. Backups: copy `data/`. That is the whole state.

**Moving to Unraid:** stop the container, copy `data/` and `config/` to the Unraid share (for example `/mnt/user/appdata/slot-saves/`),
put `docker-compose.yml` beside them (Compose Manager plugin, or create the container from the same image/command/volumes),
run `tailscale serve` on Unraid (or keep the old MagicDNS name by moving the Tailscale node name). The slot URL changes only
if the machine name does.

**Server-side `_versions/`:** whenever a device uploads a save, the client first copies the previous server copy to
`slot-saves/_versions/<Core>/<stem>/<timestamp>-<device>.<ext>`. Losers of a both-sides-changed conflict also land there. Nothing prunes it
automatically; delete old versions by hand in the `data/` folder if it grows. The restore path is: copy a version back over
the live file (rename it), and the next sync treats it as a normal change.

**Pruning (`prune_versions.py`, dry run unless `--apply`):** "newest" means the file's time on the server, not the
date in its name (that date comes from the uploading device's clock). If you move or copy `data\`, keep timestamps
(`robocopy <src> <dst> /E /COPY:DAT /DCOPY:T`, `rsync -a`). When every copy of a save has the same file time (a copy that
dropped them), the name order is used and a note is printed.

**Save states (slot 3.0.18):** with "Sync save states" on, slot also uploads the resume state it writes on eject to
`slot-saves/_states/<Core>/<stem>.state.auto` (RetroArch rzip, the same bytes as the device's states folder), plus a small text
sidecar `<stem>.state.auto.meta` (content hash, size, the state file's ETag, when it was made, device, app version, core, and the hash
of the save it was taken with). States are NOT copied into `_versions/`: each eject supersedes the last, they can be tens of MB,
and the save beside them (which is versioned) is what matters. Uploads are still conditional (`If-Match` / `If-None-Match: *`)
and nothing is ever deleted. A state can be up to 64 MiB on the client; the server accepts up to 80 MiB by default and streams
bodies to a temp file (no memory growth). Behind rclone there is no body cap. `_states/` can be deleted by hand at any time:
slot then simply uploads the next state.

### Snapshots (nightly backup)

`_versions/` keeps replaced saves, but it lives in the same folder as the live data, so a disk failure or a bad manual edit takes both. `snapshot.py` is
the second line of defence: a stdlib script that copies `data/` into `snapshots/data-YYYYMMDD-HHMMSS/` (think `rsync --link-dest`: files unchanged since the
previous snapshot are hard-linked, so ten snapshots of a mostly static 1 GB folder cost little more than 1 GB). Nothing changed since the last snapshot
-> nothing is made (a cheap hash of relative path + size + mtime, no file contents read). Retention: newest 14 plus the first snapshot of each of the last 12 months.
It only reads `data/`, and only ever deletes whole `data-YYYYMMDD-HHMMSS` folders directly inside the snapshots folder.

- Default snapshots folder: `snapshots\` beside `data\`. For a second drive: `snapshot.bat --dest E:\slot-snapshots` (a hard link cannot cross drives, so every file is simply copied there;
  to make the nightly task use another folder, edit the task action arguments or put `--dest` in `snapshot.bat` after `snapshot.py`).
- Flags: `--data`, `--dest`, `--keep 14`, `--keep-months 12`, `--force` (snapshot even if unchanged), `--dry-run`, `--list`, `--restore NAME --to DIR [--file REL]`.
- `make-snapshot-task.ps1` (no parameters, asks y/n first) registers the Task Scheduler task `slot Save Server - Snapshot` (daily 03:00, current user, only while logged on,
  runs at next login if the PC was off, one instance at a time) and creates the desktop shortcut `slot Save Server - Snapshot now`. Run it again to replace the task.
  Check: `Start-ScheduledTask -TaskName 'slot Save Server - Snapshot'` or Task Scheduler > Task Scheduler Library. Remove: `Unregister-ScheduledTask -TaskName 'slot Save Server - Snapshot'`.
- Safe while the server runs: uploads replace files atomically, so a snapshot sees each save either before or after an upload, never half of one; in-flight `.upload-*` files are skipped.
- `.upload-<16 hex>` files older than a day (left when the server was killed during an upload) are removed at the next server start, under the data folder and the ROM folder. No other file is touched.
- Moving to Unraid: use the same script with Python there, or a cron job around `rsync -a --link-dest`; the `data/` layout is the same.

#### Restoring from a snapshot

Restore never writes into `data\`. Stop the server first for a whole-folder restore (and restart it afterwards, so the ETag cache is rebuilt).

- List: `snapshot.bat --list` (or `python3 snapshot.py --list`).
- One save: `snapshot.bat --restore data-20261213-030000 --to restored\Game.srm --file slot-saves/GBA/Game.srm`, then copy `restored\Game.srm` over the live file in
  `data\slot-saves\GBA\` (or just copy it straight out of `snapshots\data-...\slot-saves\GBA\` in Explorer; the snapshot files are normal files, never edit them).
  The next sync sees an ordinary local change on the server side and the client's three-way merge handles it; the replaced copy is not in `_versions/`, so keep the old file if unsure.
- Whole data folder: stop the server; `snapshot.bat --restore data-20261213-030000 --to restored`; rename `data` to `data-broken` and `restored` to `data`; start the server.
  (`--to` must be a new or empty folder and may not be `data` itself.)

### Python fallback

`python3 save_server.py DATA_DIR --htpasswd config/htpasswd` (flags: `--bind`, `--port` 8080, `--user/--password`,
`--max-mb` 80 (constant `DEFAULT_MAX_MB`: room for a 64 MiB save state), `--no-auth` for tests only, `--make-htpasswd USER [--password P]`). Do not bind a non-loopback address without TLS in front.

#### ROM library options (`/slot-roms`, ROM Sync WP-1)

`save_server.py` also serves a second root, `/slot-roms/`, for the ROM library (docs/rom-sync-spec/10-server.md). It needs `romsync_common.py` next to `save_server.py`: **when you update the live copy (for example `D:\slot-save-server\`), copy `save_server.py` AND `romsync_common.py`, then restart the server.** Copying only `save_server.py` makes the server fail to start with an import error. The overview for all three levels is `docs/rom-sync.md`; the device test list is `docs/rom-sync-spec/device-checklist.md`.
Saves behave exactly as before. Stdlib only.

| Option | Default | Meaning |
|---|---|---|
| `--roms-root DIR` | `<root>/slot-roms` | Real folder served at `/slot-roms` (for example `E:\ROMS`, or a whole drive `E:\`). Only the default folder is created at start. If the folder is missing (drive unplugged) the server still starts and serves saves; `/slot-roms`, `/roms/` and `/roms/index.json` answer 503 with `Retry-After` until the folder appears (checked every 30 s), then the ROM library starts without a restart (a warning is logged every 5 minutes meanwhile). The same 503 applies if the folder vanishes while the server runs; nothing is written under it then. An empty folder is not a library either, see **Unmounted drives** below. |
| `--roms-init` | off | Start once with it to serve a new, still empty `--roms-root`. Ignored once the server knows its library. |
| `--roms-adopt` | off | Start once with it after moving the library to a folder without its `.slot-server\\root-id` (the folder must hold something). Remove it again afterwards. |
| `--roms-max-gb N` | 64 | Largest file accepted under `/slot-roms`. |
| `--chunk-max-mb N` | 256 | Largest body of one PUT under `/slot-roms` (a whole-file PUT is one chunk, so it is also bounded by `--roms-max-gb`). |
| `--max-mb N` | 80 | Unchanged: cap for everything outside `/slot-roms`. |
| `--no-roms` | off | Saves only: every `/slot-roms` path answers 404. |
| `--hash-workers N` | 1 | Background hashing threads; 0 = hash on demand only. |

**Unmounted drives (`--roms-root` only):** an unmounted share can leave its empty mount-point folder behind. The server
therefore writes the same random id to `<roms-root>/.slot-server/root-id` and `<data>/.slot-server/roms-root-id` the first
time it sees a folder with something in it (an existing library needs no action). While the id in the ROM folder is missing
or different, ROM requests answer 503 and nothing is written there; it is re-checked at most every 5 s. A first start on an
empty folder answers 503 until a game is put in it (noticed within 30 s) or the server is started once with `--roms-init`.
The default `<data>/slot-roms` has no such check.

Rules under `/slot-roms`: PUT of ROM content is create-only (needs `If-None-Match: *`, else 428; existing file 412; low disk 507 when the volume would keep less than 1 GiB free);
any path segment starting `.slot-` is 403; `.slotignore` can be read but not written (403); `_devices/<device>/roms-status.json` takes unconditional PUTs (1 MiB cap); `_requests/<device>.json` is the request queue (below);
DELETE and MOVE stay 405; COPY onto an existing file 412 and never between `slot-saves` and `slot-roms`.
ETag: files up to 64 MiB `"sha256-<hex>"`; larger files `"samp1-<hex>-<size>-<mtime_ns>"` (sha256 over 16 blocks of 64 KiB, so 1 MiB read per file).
Hashes are cached in `<roms-root>/.slot-server/hash-cache.json` (written at most every 30 s and on shutdown) and filled in by background threads after a start; the ROM folder is not counted in the saves quota. A folder listing (`PROPFIND`
Depth 1 / infinity) never hashes: a file that is not hashed yet is listed without `getetag` and queued. `GET`, `HEAD` and a
`PROPFIND` of the file itself still answer the exact ETag (with `--hash-workers 0` listings hash on the spot, as before).
Range: every GET/HEAD (both roots) sends `Accept-Ranges: bytes`; one `Range` (a-b, a-, -n) answers 206, unsatisfiable 416 with `Content-Range: bytes */size`, a multi-range or an `If-Range` that does not match (ETag or exact Last-Modified) answers the whole file (200).
Resumable PUT (large ROMs): HEAD with `Slot-Upload-Id` returns `Slot-Upload-Offset`; each chunk is a create-only PUT with `Slot-Upload-Id`, `Content-Range: bytes a-b/total` and `If-None-Match: *` (202 + new offset; a wrong offset is 409 with the held one; the last chunk answers 201 with the ETag, optional `Slot-Content-Hash` mismatch 422). If publishing the finished file fails (disk error), the session stays complete: the answer is 500 with `Slot-Upload-Offset` = total, and a later HEAD with the id, a resend of the last chunk or a zero-length `PUT` with `Content-Range: bytes */total` retries the publish (HEAD answers 201 + ETag when it works). A new upload id for that path is accepted once the stuck session is published or dropped. Under `/slot-roms` names are matched case-insensitively (`/SLOT-ROMS`, `.SLOT-SERVER`, `_Requests`), names ending in a dot or space are refused (under `/slot-roms` only; `/slot-saves` accepts them as 3.0.23 did, but `/slot-roms.` is refused as an alias), and a `--roms-root` inside the data root is reachable only through `/slot-roms` (anything else that lands in it is 403). Parts live in `<roms-root>/.slot-server/parts/`, sessions in `parts.json`; sessions untouched for 7 days are swept at start and hourly.
Request queue (WP-6): `POST /slot-roms/_requests/<device>.json` with one JSON object `{"op": "get|missing|sync|report", "args": {...}, "yes": false, "dry_run": false, "from": "...", "note": ""}` appends it (the server sets `id` and `at`; `from` defaults to the auth user) and answers 201 `{"id": "..."}` plus the file's ETag. Limits: body 16 KiB (413), 200 queued requests per device (507), unknown `op` or bad args 400. Every other POST is 405. The device clears entries with `PUT` of the whole file and `If-Match: <etag>` (428 without it, 412 when stale or the queue does not exist); the new list must be the old one with entries removed, same order, unchanged, else 409; invalid JSON 400. Queue files are written atomically under the server lock; the ETag is `"sha256-<hex>"` of the file.
HTML page (WP-6): `GET /roms/` (same auth) is a read-only page with a live search box (no form element; Enter or the Search button navigates to `?q=`, which also works without JavaScript when typed in the URL), `?system=psx`, `?ignored=1` for greyed ignored files, per-system headings, one expandable row per game with direct links to `/slot-roms/<path>` (Range works there), the server rules and a Devices table from `_devices/*/roms-status.json` plus each device's waiting requests. No external assets; `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self'`; every name and every value read from device files is HTML-escaped.
Index (WP-5): `GET /roms/index.json` (same auth) lists files and units. Query: `system=psx,neogeo`, `q=text` (same matcher as the app), `include_ignored=1`, `units=0`, `fields=min`. Answers 200 with `ETag: "idx-<16 hex>"` (`If-None-Match` -> 304) or 413 over 64 MiB (ask per system). `"complete": false` and `"hash": null` mean the background hashing is still running. `PROPFIND` with `Depth: infinity` works under `/slot-roms/` only (skips `_requests/`, `_devices/`, `.slot-*`; more than 100,000 entries -> 403).
Ignore rules (WP-4): put `slot-roms/.slotignore` in the ROM folder (gitignore-style, case-insensitive; reloaded within 5 s when it changes; at most 64 KiB / 2,000 rules; bad lines are skipped and listed in `server_rules.errors`). It hides files from `index.json`, the HTML page and `Depth: infinity` but not from a direct GET. Starter file:
```
# slot-roms/.slotignore: rules for every device (one pattern per line)
*.sav
*.srm
```
Status files (devices write them): `slot-roms/_devices/<device>/roms-status.json` (unconditional PUT, 1 MiB cap); the HTML page and `slot-roms status` read them.
Files and state the server keeps in `<roms-root>/.slot-server/`: `parts/`, `parts.json`, `hash-cache.json`. Never edit them while the server runs; deleting `hash-cache.json` only costs a rehash.
Tests: see "Tests" below (ROM tests are `test_roms_server.py`, 67 tests; fixtures 40-56).

### Quota and clock check for the client

- Quota: PROPFIND on the root `/` returns the RFC 4331 properties `quota-used-bytes` (total size of all files under the data folder, upload temp files excluded, cached for 60 s)
  and `quota-available-bytes` (free space on the volume holding the data folder) when the request body names them, and a PROPFIND `Depth: 0` of `/slot-saves/` returns
  them always. They appear on the collection itself only, not on its children, and never on a Depth 1 listing unless requested. The app's client can read them since 3.0.18
  (`WebDavClient.quota()`, fixture 10b; a property the server does not report comes back as unknown); the app does not show them anywhere yet. `docker-compose` (rclone) answers them its own way or not at all.
- Clock check: every response (including 401, 304 and errors) carries the standard `Date` header in RFC 7231 form (`Sun, 13 Dec 2026 03:00:00 GMT`, from the server's clock).
  It is there so a client can compare it with the phone's clock (slot AJ 3.0.18+ does, at TEST CONNECTION and every sync; since 3.0.20 time never decides a both-changed file). Make sure the PC's clock is set automatically.

#### Debug reports (`report` request)

A device can send its status and Debug Log to the server when the PC asks: `python slot_roms.py report <device>` (`tools/slot-roms`). The device answers only if Answer Debug Requests is on (ROM Sync > Sync Settings; off by default) and only while slot. is running. The answer lands in `data\slot-saves\_logs\<device>\`: `status.json`, `slot-log.txt`, `slot-log.1.txt`, replaced each time, so nothing piles up. Anyone with a login on this server can read them; passwords and server names are masked, game file names are not. They are part of the nightly snapshots.

**This needs the new `save_server.py`; a server that is already running answers 400.** Copy `save_server.py` and `romsync_common.py` over the live copy, then restart it: "slot Server - start or restart" (`windows\server-control.ps1 restart`), or close the server window and run `start-save-server.bat` again. A Docker (rclone) server has no request queue and cannot take `report`.

## Level 3: deep technical

### Methods and status codes (`save_server.py`)

| Request | Result |
|---|---|
| any, no/invalid Basic | 401 + `WWW-Authenticate: Basic realm="slot-saves"` (constant-time compare, unknown user costs the same) |
| OPTIONS | 200, `DAV: 1`, `Allow: OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, COPY` |
| PROPFIND | `Depth: 0` or `1` -> 207 multistatus with `getlastmodified`, `resourcetype`, and for files `getcontentlength`, `getetag`; the root (when the body names `quota-`) and `slot-saves/` at Depth 0 also get `quota-used-bytes` and `quota-available-bytes` (RFC 4331; see "Quota and clock check"). Missing -> 404, `infinity`/absent Depth -> 403 (`infinity` is accepted under `/slot-roms/` only). Request body ignored (fixed property set). Hrefs percent-encoded, collections end in `/`. In-flight `.upload-*` temp files hidden. |
| GET / HEAD | 200 with `ETag`, `Last-Modified`, `Accept-Ranges: bytes`; `If-None-Match` match -> 304; one `Range` -> 206 (416 when unsatisfiable), `If-Range` mismatch -> 200 whole file; collection -> 405; missing -> 404. |
| PUT | (under `slot-saves/` except `_devices/`: no `If-Match` / `If-None-Match: *` -> 428, see `--allow-unconditional-saves`) 201 new / 204 replaced, `ETag` of the stored bytes in the response. Missing parent -> 409, target is a collection -> 405, `If-Match` fail (or file missing) -> 412, `If-None-Match` hit -> 412, no length -> 411, over `--max-mb` -> 413. Content-Length and chunked bodies both work. |
| MKCOL | 201; exists -> 405; missing parent -> 409; body -> 415 |
| COPY | `Destination` absolute URL or path; destination exists -> 412 (with `Overwrite: F`, `T` or no header: COPY never replaces a file); 201 for a new copy; missing source 404, missing destination parent 409, same path or into itself 403. |
| MOVE, DELETE, others | 405 (MOVE and DELETE are not in `Allow`; nothing is ever removed or replaced by a request other than a conditional PUT) |

Path handling: percent-decoded per segment; `.`/`..`, `/` or `\` inside a segment, NUL, control characters and the `.upload-` prefix are refused
(400/403); the resolved real path must stay inside the root (symlink escape -> 403).
Every response has a `Date` header (RFC 7231 IMF-fixdate, GMT).
Logging records method, path and status only, never headers.
ETags are cached per path keyed on (mtime_ns, size) and recomputed on change, so they follow content, not time. Because a file
that changes without changing size within the same mtime tick is theoretically possible, edit data only through the server or
restart it after manual edits.

### rclone details (UNVERIFIED: no Docker daemon in the authoring environment)

- Image `rclone/rclone:1.68.2`. Confirm the tag exists, then pin deliberately and bump on purpose.
- `serve webdav /data --addr :8080 --htpasswd /config/htpasswd --etag-hash sha256`. `--etag-hash` is meant to make rclone emit a
  content-hash ETag (default is off: ETags are then mtime/size derived and a three-way merge cannot trust them). Check on first start
  with `curl -si -u user:pass -X PROPFIND -H 'Depth: 0' http://127.0.0.1:8080/somefile` and look for a `getetag` that is a hash. If rclone rejects
  `sha256`, try `SHA256` or run `docker run --rm rclone/rclone:1.68.2 serve webdav --help | grep -i etag`.
- Whether the htpasswd parser accepts `{SHA}` lines on the pinned version is unverified; bcrypt (`httpd:2 htpasswd -nbB`) is the documented-safe path.
- rclone's ETag value format differs from this server's `"sha256-hex"`. The client treats an ETag as an opaque string, so it works with either, but a data folder
  moved between the two servers makes every file look changed once (the first sync then compares content hashes and records bases; no data is lost).
- Compose binds `127.0.0.1:8080:8080`, so only the local `tailscale serve` can reach it. `restart: unless-stopped`, not `always`.
- rclone does not document a conditional-PUT contract; verify `If-Match` / `If-None-Match: *` on the pinned version (fixtures cover the shapes the app sends; the
  Python server is the reference behaviour). The app does not rely on rclone honouring them: it probes the server (Test Connection, first sync) with two create-only PUTs.
  If the second is not refused, slot shows a warning and only ADDS new saves; it never replaces a cloud copy (the pre-PUT `COPY` into `_versions/` still keeps what was on the server,
  but that alone is not a lost-update guarantee). For full two-way sync with rclone unverified, use `save_server.py`, which honours the preconditions.
  COPY onto an existing destination and MOVE behave differently on rclone (it may overwrite or move); slot only ever sends `COPY` with `Overwrite: F`.

### Fixtures

`fixtures/*.http` are the exact request shapes the app's WebDavClient must send (percent-encoded names such as `Game%20%5B1a2b3c4d%5D.srm`,
`Tom%20%26%20Jerry%20%28USA%29.srm`), each followed by `### EXPECT` checks. Format in `fixtures/00-README.txt`. They replay in name order against one fresh server
(credentials `test` / `secret`). The Kotlin tests replay the same files against a local fake.

### Tests

`python3 -I test_save_server.py` (30 tests, about 0.8 s): every method and status, conditional PUT including a concurrent race (exactly one winner),
chunked upload, temp-file cleanup, traversal (including encoded and symlink), 413, keep-alive after an error, htpasswd round trip and a known `{SHA}` vector, fixture replay, quota properties and the Date header, a 9 MiB state PUT/GET round trip under the default cap.
`python3 -I test_snapshot.py` (14 tests): snapshot copy, unchanged skip, change/force, temp files ignored, dry run, hard links and independence, retention (newest N + first of month), prune never leaves
the snapshots folder (links, odd names, other folders untouched), data/dest nesting refused, stale work folder cleanup, custom `--dest`, restore of one file and of the whole snapshot, restore refusals, CLI.
ROM Sync: `python3 -I test_roms_server.py` (77 tests: root mapping and caps, write policy, hash and ETag, hash cache, Range, resumable PUT, index, request queue, HTML page, fixtures 40-56), `python3 -I test_romsync_common.py` (the 27 hash/units/match vectors), `python3 -I test_slotignore.py` (ignore engine, 38 vectors plus reload, caps, CRLF/BOM).
Everything at once, from the repository root (this is what CI runs): `python3 -m unittest discover -s tools/save-server -p 'test_*.py'` (130 tests when written), then `python3 -m unittest discover -s tools/slot-roms -p 'test_*.py'` (16) and `python3 -I -W error docs/rom-sync-spec/reference/check_vectors.py`.
`python3 -m py_compile save_server.py romsync_common.py test_save_server.py test_roms_server.py snapshot.py test_snapshot.py`. `snapshot.bat` and the two `.ps1` scripts were reviewed by hand only (no Windows here); run
`snapshot.bat --dry-run` once before relying on the task.
