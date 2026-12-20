# ROM Sync (slot AJ, unreleased; planned for 3.1.0)

ROM Sync keeps your ROM library on your PC and lets slot on a handheld browse it, fetch games from it, and send new games back. This page has three levels: **Plain** (what you see), **Engineer** (how it works, for software engineers who do not know game development) and **Deep** (exact endpoints, formats and numbers). The design decisions are in `docs/rom-sync-spec/01-decisions.md` (they win over everything else); the full spec is `docs/rom-sync-spec/`.

**Status, honestly.** The server (`tools/save-server/`), the PC tool (`tools/slot-roms/`), the shared vectors and the pure Kotlin engines (`fyi.slot.konkr.roms`) are covered by tests that run locally and in CI (see Deep, section D9). The Android classes (`roms/android/*`, the status icon, the three menu entries' Kotlin side) were type-checked only against hand-written stubs and are **compiled by CI only**; nothing has been run on a KONKR or any other handheld yet. `docs/rom-sync-spec/device-checklist.md` is the list of things to try on a device. No release has been cut and no `versionName` was changed.

---

# Level 1: Plain

## What it is
Your games normally sit in folders on your PC and on each handheld, and you copy them by hand. ROM Sync does the copying for you. The PC is the boss: it holds the full library. Each handheld can see that library, ask for the games it wants, and hand back games you added on the handheld itself.

## What you see
- **Settings > Library > ROM Sync.** One card per system (PSX, GBA, ...) with a mode you tap to change: **Auto-sync** (the handheld keeps itself up to date), **On demand** (nothing downloads until you ask; this is where every system starts) or **Off**. Also Wi-Fi only (on by default), Only while charging (off by default), a place to write rules for files to skip, and two lists: games you removed on this device, and games you chose to keep on this device only.
- **Settings > Library > Server Library.** Browse everything on the PC by system, search by name (typos are forgiven), tick games, and press **Get**. It shows each game's size, whether it is already on the handheld, and how much space is free before anything downloads. **Fetch Missing** downloads every game of a system the handheld lacks; **Sync This System** also sends your new games up. Downloads run one at a time, can be paused, resumed or cancelled, and carry on in the background. They pause by themselves while you play a game.
- **Small games first.** When many files wait, the smallest games go first (a game's discs and tracks stay together, and a `.cue` never arrives before its tracks) (downloads before uploads). A big disc image that is already running steps aside now and then so small games are not stuck behind it ("Paused for smaller files"); it carries on from where it stopped.
- **Ignore from the Server Library.** Tick games and press **Ignore**: they stop syncing on this handheld (they show as HIDDEN; Show Hidden lists them). Save files (`.srm`), save states (`.state`, `.state1`, ...) and slot's `.before-slot` backups are never synced as ROMs.
- **Systems only on the handheld** (for example PS2 when the PC has no PS2 folder yet) appear in the Server Library with 0 games, so **Sync This System** can send them up.
- Tapping a system card on the ROM Sync page says what changed and offers **UNDO**. When the server is busy finishing an earlier upload of a file, the icon shows a pause, not a red cross, and it tries again.
- **Settings > Library > Clean Up ROMs.** Lists games on the handheld that the PC no longer has, so you can choose what to remove. Nothing is removed unless you tick it.
- **A small icon in the status bar** while something downloads or uploads.
- **On the PC:** a web page at `/roms/` on your server (search, direct download links, and what each handheld is doing), and a command line tool, `slot-roms`, that can list and fetch games to the PC and can ask a handheld to download a game.

## What it never does
- It never deletes anything on the PC. The PC copy is the master.
- Removing a game on a handheld does not remove it anywhere else, and sync will not download it again (you can still ask for it by name, or press Forget).
- If the same game differs on the PC and on a handheld, **both** are kept (`Game (from odin3).ext`). Nothing is overwritten without being the unchanged older copy of what the PC now has.
- It does not keep old versions of ROMs (saves still do).

## Setting it up
1. Set up Cloud Saves first (same server address, user and password; ROM Sync has no separate account). See `docs/cloud-saves.md`.
2. On the PC, start the server pointing at your ROM folder (`tools/save-server/README.md`).
3. In slot, open Settings > Library > ROM Sync, then Server Library.

---

# Level 2: Engineer

## The model in software terms
- **ROM**: a file holding a game (a cartridge dump or a disc image). Each **system** (console) has its own folder, such as `psx/` or `gba/`; the first path segment under `slot-roms/` is the system. Think of it as `bucket/key` in object storage. A "game" can be several files: a multi-disc game is `Game (Disc 1).chd` + `Game (Disc 2).chd`, and disc images often come with a text "sheet" (`.cue`, `.gdi`, `.m3u`) that names its data files. A **unit** is that set of files treated as one game (like a package with its manifest). The server groups files into units; the device groups its own files with the same rules.
- **Transport**: WebDAV over HTTP, the same server and auth as Cloud Saves (see `docs/cloud-saves.md`), now serving a second root `/slot-roms/` next to `/slot-saves/`. TLS comes from `tailscale serve` in front of the loopback-only Python server.
- **Master/replica**: it is closer to a one-way mirror with an upload lane than to rsync or Syncthing in "send & receive" mode. The server is authoritative. A device pulls what it wants, and pushes only files the server has never seen from that device. There is no delete in the protocol at all: the HTTP server answers 405 to DELETE and MOVE, so a client bug cannot lose a library.
- **Content-addressed ETags**: the ETag of a file is derived from its bytes, not its mtime (like S3's content ETags or git object ids). Files up to 64 MiB use `sha256`. Hashing a multi-gigabyte disc image fully would take minutes, so larger files use **`samp1`**: a sha256 over the size and 16 evenly spaced 64 KiB blocks (1 MiB read in total). It is a fingerprint, not a proof; an edit that keeps the size and misses all 16 blocks would go unseen (documented limit). The large-file ETag also includes size and mtime, so it changes if the file is merely touched; that is what makes resume safe.
- **Resumable download** is plain HTTP `Range` + `If-Range`: the client asks for bytes from where its partial file ends, but only if the file is still the version it started with; otherwise the server sends the whole file and the client restarts.
- **Resumable upload** is a small tus-like protocol: the client picks an upload id, can ask the server how many bytes it holds (`HEAD`), and sends 64 MiB chunks with `Content-Range`; the server appends to a part file and renames it into place atomically when the last chunk arrives. Create-only: it never replaces an existing file.
- **Ignore rules**: gitignore-style patterns (`*.sav`, `/ps2/`, `!keep.iso`), three layers applied in order: built-in, the server's `slot-roms/.slotignore` (edited on the PC), and the device's own list. Matching is case-insensitive (the SD cards and NTFS are). As in git, a file inside an ignored folder cannot be re-included. The same engine exists three times (Python server, Python CLI, Kotlin app) and all three run one shared set of 38 test cases.
- **Three-way decisions (like a VCS merge)**: for each file the device compares the server copy, its local copy, and the **base** (the hash it had when this device last synced it). Server changed, local unchanged: update in place. Local changed, or no base and they differ: **conflict**, keep both. Present locally, absent on the server, base exists: "no longer on the server" (listed in Clean Up, never re-uploaded). Present locally, absent on the server, no base: a new file, pushed (after a one-time question per system).
- **Conflicts keep both**: the device's copy is renamed `Name (from <device>).ext` (for a disc set, the whole set moves to a `Title (from <device>)/` folder so sheets keep working) and the server's copy takes the original path; the renamed copy is then uploaded so every machine ends up with both.
- **Removal on a device** is recorded in `removed-here.json` (a tombstone list that stays local) so the next sync does not fetch it again. A guard refuses to record anything when the folder looks unmounted (less than half of the files it knew are there).
- **Request queue**: the PC can post "get this game" for a named handheld by appending to a per-device JSON file on the server; the handheld polls it, runs the requests, and removes finished entries. The server only lets the handheld shrink the queue (append for callers, remove for the owner), so there are no lost updates.
- **Status**: each handheld writes `_devices/<name>/roms-status.json`; the web page and the CLI read it.
- **Background work on Android**: `JobScheduler` (every 6 h, plus app start and a manual Check Now) hands work to a foreground `Service` that downloads one file at a time on a low-priority thread and pauses while a game runs. No WorkManager or other new dependency.

- **Queue order and yielding (test4)**: the queue is a priority queue keyed on (downloads before uploads, then the summed size of the item's unit, then the unit's first queue position, then queue order inside the unit). Uploads carry no unit id, so they group by folder plus the file name without extension and `(Track N)` / `(Disc N)`. A sheet (`.cue/.gdi/.m3u/.ccd/.mds`) is never picked while a data file of its unit (or, without a unit, its folder) still waits. A transfer above 64 MiB checks between 1 MiB pieces whether a file below 64 MiB is waiting that would run first; if so it re-queues itself (cooperative pre-emption, like a scheduler time slice). Waiting files of the running item's own unit or folder, and sheets, never make it yield. Nothing is lost: a download keeps its part file and resumes with `Range` + `If-Range`, an upload keeps its upload id and the server's held bytes. To avoid starving the big file it yields at most 3 times in a row; the count restarts after it moved another 64 MiB in one go.
- **State files under one lock (test4)**: `index.json`, `removed-here.json` and `local-only.json` are changed by the transfer thread, the planner and the pages. Every change is now a read-modify-write of the current file under a per-folder lock that touches only the changed entries (no writer saves an older full copy over another's entries).

## Why these choices (trade-offs)
- *Create-only PUT, no MOVE/DELETE:* it makes the server safe by construction and removes the need for version history of ROMs, at the cost of "edit a ROM on the PC" being a replace on the PC side (devices then see an update).
- *`samp1` instead of a full hash for big files:* the first scan of a large library takes minutes instead of hours. Cost: the known blind spot above.
- *Pull by default (On demand):* a handheld never fills its SD card unprompted.
- *Server groups units:* one place defines what a "game" is; the device only needs the rule for its own local files.

## Reading order for the code
`tools/save-server/save_server.py` (HTTP handler, parts, queue, HTML page) -> `tools/save-server/romsync_common.py` (hash, ignore, names, units, index builder; also imported by the CLI) -> `tools/slot-roms/slot_roms.py` (CLI; the reference implementation of the plan) -> `android/app/src/main/java/fyi/slot/konkr/roms/` (pure Kotlin: `RomSyncPlan`, `RomTransfer`, `RomQueue`, `IgnoreRules`, `RomHash`, `RomNames`, `RomUnits`, `ServerLibraryModel`, `RomCleanUp`, ...) -> `roms/android/` (Android glue).

---

# Level 3: Deep

## D1. Layout and options
Server: `python3 save_server.py DATA_DIR --htpasswd config/htpasswd [--roms-root DIR] [--roms-max-gb 64] [--chunk-max-mb 256] [--max-mb 80] [--no-roms] [--hash-workers 1]`. `/slot-roms/...` maps to `--roms-root` (default `DATA_DIR/slot-roms`), everything else to `DATA_DIR`. `/roms` is a virtual prefix (a real `roms` folder in DATA_DIR is shadowed). **Deploy: copy `save_server.py` AND `romsync_common.py`** (the server imports it). Reserved: top-level `_requests/` and `_devices/` under `slot-roms/` are never content. Server-private (never served, any `.slot-*` segment is 403): `<roms-root>/.slot-server/{parts/,parts.json,hash-cache.json}`.

## D2. Write policy under `/slot-roms`
| Target | Rule |
|---|---|
| ROM content | `PUT` needs `If-None-Match: *` else **428**; existing file **412**; parent missing 409; low disk (size + 1 GiB) **507**; body over `--chunk-max-mb` **413**; total over `--roms-max-gb` **413** |
| `_devices/<device>/roms-status.json` | unconditional PUT, `<device>` = `[A-Za-z0-9._-]{1,40}`, cap 1 MiB |
| `_requests/<device>.json` | `POST` append; `PUT` only with `If-Match` and only removing entries (428 without, 412 stale or missing queue, 409 if anything other than removal, 400 invalid JSON) |
| `.slotignore` | GET/HEAD/PROPFIND only; PUT **403** |
| any segment starting `.slot-` | **403** |
DELETE and MOVE: **405** everywhere. COPY onto an existing file: **412**; COPY between `slot-saves` and `slot-roms` is refused. MKCOL allowed. `Allow` lists neither DELETE nor MOVE. Every response carries `Date`. Logs: method, path, status only.

## D3. Hash and ETag (`romsync_common.py`, `reference/romsync_ref.py`)
- size <= 67,108,864: `sha256:<hex>` of the whole file; ETag `"sha256-<hex>"` (the save server's format).
- larger: `samp1:<hex>` = sha256 over `b"slot-samp1\0"`, size (8 bytes big-endian), then 16 blocks of 65,536 bytes at offsets `floor(i*(size-65536)/15)`, `i = 0..15`. ETag `"samp1-<hex>-<size>-<mtime_ns>"`.
- Vectors: `vectors/hash.json` (6 cases, generator `byte(j) = j % 251`, 0 B to 8.5 GB).
- `hash-cache.json`: `{"version":1,"entries":{"<rel path>":[size, mtime_ns, "sha256:..."|"samp1:..."]}}`, atomic write (temp + `os.replace`), at most every 30 s while dirty and at shutdown. Stale keys (size or mtime_ns differ) are rehashed by `--hash-workers` background threads (small files first). Until hashed, listings report `"hash": null` and `"complete": false`; GET/HEAD/PROPFIND of one file hash it on demand.

## D4. Range and resumable PUT
- `Accept-Ranges: bytes` on GET/HEAD of every root. One range (`a-b`, `a-`, `-n`) -> **206** + `Content-Range: bytes a-b/size`; unsatisfiable -> **416** + `Content-Range: bytes */size`; multi-range -> 200 whole. `If-Range` as ETag (strong) or exact `Last-Modified`; mismatch -> 200 whole. `If-None-Match` (304) is evaluated first.
- Resumable PUT headers: `Slot-Upload-Id` (16-64 of `[A-Za-z0-9_-]`, one id = one path), `Content-Range: bytes first-last/total`, `If-None-Match: *`, optional `Slot-Content-Hash: sha256:|samp1:` on the last chunk (mismatch **422**, part removed).
- `HEAD <path>` + `Slot-Upload-Id` -> 200 with `Slot-Upload-Offset` and `Slot-Upload-Expires` (0 for an unknown id), or 412 if the destination exists.
- Chunk: `first` must equal the held offset else **409** + `Slot-Upload-Offset`; accepted chunk -> **202** + `Slot-Upload-Offset`; the chunk with `last+1 == total` finishes under `LOCK`: size check, hash check, existence check (412), `os.replace(part, dest)`, **201** + `ETag`. One chunk body <= 256 MiB; clients send 64 MiB.
- `parts.json`: `{"version":1,"sessions":{"<id>":{"path":"psx/x.chd","total":N,"offset":N,"started":epoch,"touched":epoch}}}`, rewritten atomically after each chunk. Sessions untouched for 7 days are swept at start and hourly (the server's own files only). A corrupt `parts.json` is dropped; clients restart from offset 0.

## D5. Listings
- `PROPFIND` `Depth: 0|1` as before; `Depth: infinity` only under `/slot-roms` (skips reserved folders, `.slot-*`, `.upload-*`; > 100,000 entries -> 403 "use /roms/index.json").
- `GET /roms/index.json?system=a,b&q=text&include_ignored=1&units=0&fields=min`. `200 application/json`, `ETag: "idx-<16 hex>"`, `If-None-Match` -> 304, `Cache-Control: no-cache`; body over 64 MiB -> **413** (ask per system). Schema:
```json
{"version":1,"generated":"<UTC ISO>","complete":true,
 "server_rules":{"path":"slot-roms/.slotignore","sha256":"...","text":"...","errors":[]},
 "systems":[{"name":"psx","files":412,"units":301,"bytes":211000000000}],
 "files":[{"path":"psx/Game (Disc 1).chd","system":"psx","size":0,"mtime":"<ISO>","mtime_ns":0,
           "hash":"samp1:...|sha256:...|null","etag":"\"...\"|null","unit":"<12 hex>","ignored":null}],
 "units":[{"id":"<12 hex>","system":"psx","title":"Game","kind":"m3u|cue|gdi|ccd|mds|discs|single","primary":"psx/...",
           "files":["psx/..."],"size":0,"missing":[]}]}
```
`fields=min` files carry only `path,size,hash`. `ignored` is `null` or `"<source>:<line> <rule>"` (`reserved` for reserved folders). `generated` only moves when the content changes, so an unchanged library keeps its ETag. Unit id = first 12 hex of sha256(`lower(system) + "\n" + lower(primary path)`). Files at the top level of `slot-roms/` have `"system": ""` and are never put in units.
- Units (`vectors/units.json`, 7 cases): claim order `.m3u` (<= 16 entries, no absolute or `..`), sheets (`.cue .gdi .ccd .mds`, <= 256 KiB read), `(Disc|Disk|CD) N [of M]` siblings, single files. Matching (`vectors/match.json`, 20 cases): six tiers (exact path, full key, title key, prefix, token-prefix/no-space substring, fuzzy with Damerau-Levenshtein <= 1 for 4-7 chars and <= 2 for 8+). One unit at the best tier is the match; several are ambiguous and never guessed.
- `GET /roms/`: read-only HTML (`?q=`, `?system=`, `?ignored=1`), inline CSS/JS, `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self'`, all names HTML-escaped, Devices table from `_devices/*/roms-status.json` and each device's queued requests.

## D6. Ignore engine (`vectors/ignore.json`, 38 cases)
Built-in list (24 lines, `built-in:2 Thumbs.db` ... `built-in:24 _to_delete/`), then `slot-roms/.slotignore` (UTF-8, BOM skipped, <= 64 KiB and 2,000 rules, reloaded when its mtime changes, checked at most every 5 s; bad lines skipped and listed in `server_rules.errors`), then the device list. Server-side the ignore set is applied to `index.json`, the HTML page and `Depth: infinity`; it does **not** hide files from GET or `Depth: 0/1`. Syntax: `#`, `!`, trailing `/`, `*`, `?`, `[..]`, `**`, `\` escapes; a pattern without a slash matches a name at any depth, with a slash it is anchored to `slot-roms/`. Precedence: reserved, then the last matching rule on each ancestor folder from the top (non-`!` ends the search as ignored), then the last matching rule on the path. Case-insensitive.

## D7. Requests and status
- Append: `POST /slot-roms/_requests/<device>.json`, body <= 16 KiB (413): `{"op":"get|missing|sync","args":{...},"yes":false,"dry_run":false,"from":"...","note":""}`; `args`: get `{"query","all"}`, missing `{"system"}`, sync `{"system"}`. Server sets `id` (`r-<UTC stamp>-<4 hex>`) and `at`; answers **201** `{"id": ...}` + file ETag. 200 queued per device else **507**; unknown `op` or bad args **400**; any other POST **405**.
- File: `{"version":1,"device":"odin3","requests":[...]}`; ETag `"sha256-<hex>"`.
- A queued `get` runs without asking; `missing`/`sync` run without asking only with `yes: true`, otherwise the device shows the plan. Wi-Fi-only and charging-only still gate them.
- `roms-status.json` (device writes at every state change, at most every 10 s while transferring): `version, device, updated, app_version, state (running|idle|paused|playing|waiting-wifi|waiting-charge|offline|waiting-server|error), reason, current{path,op,bytes_done,bytes_total,request_id}, queued[<=100], done[last 50], failed[last 50], requests[{id,state,summary}], free_bytes, systems{<DIR>:{mode,on_server,here,new_here,removed_here}}`.

## D8. The app (CI-compiled only, not run on a device)
- **Menu rows 175-177** ("ROM Sync", "Server Library", "Clean Up ROMs"): `MENU_TEXT` is 178 entries, `LIBRARY_ROWS` is 14 (`[6,24,7,8,79,9,150,170,171,173,174,175,176,177]`), mapping to **actions 61 (ROM Sync page), 62 (Server Library), 63 (Clean Up ROMs)** in `crates/slot-android/src/runtime.rs`; `MainActivity` routes them to `RomUi`.
- **Prefs** (SharedPreferences file `slot-roms`, not in SettingsBackup): `mode_<system lower case>` = `auto|on-demand|off` (default on-demand), `device_rules` (text), `wifi_only` (default true), `charging_only` (default false), `push_answered` (string set of lower-case system folders), `last_check_ms`.
- **State folder** `files/rom-sync/`: `index.json` (local sync index: key = lower-cased server path; `path, local, size, mtime, hash, base, origin(downloaded|uploaded|matched), synced`; cleared bases when the server address changes), `removed-here.json` (`{"version":1,"paths":{key:{path,size,hash,removed,how(app|detected)}}}`), `local-only.json`, `server-index.json` (`{"version":1,"etag","fetched","index"}` for offline browsing), `queue.json` (`op get|update|conflict|push`, `state queued|running|paused|failed|done`, `offset`, `upload_id`, `request_id`; written atomically, resume from the part's real size), `requests.json` (request tracker: each id handled once).
- **Transfers:** one file at a time, part file `.<name>.slot-part` (replace goes through `.<name>.slot-old`, repaired at next start), verified by size and hash before it becomes visible; backoff 30 s / 2 min / 10 min; 401 stops the queue; 404 drops the item; free space needs file + 256 MiB; `JobScheduler` job id `0x534c5254`, 6 h period, `NETWORK_TYPE_UNMETERED` when Wi-Fi-only; `RomTransferGate.playing` pauses transfers between 1 MiB chunks. Manifest adds `FOREGROUND_SERVICE` and two services; targetSdk stays 32.
- **Planner:** `RomSyncPlan` classifies per file (SAME, SAME_UNVERIFIED, MISSING, REMOVED_HERE, UPDATED_ON_SERVER, CHANGED_HERE, CONFLICT, GONE_FROM_SERVER, LOCAL_ONLY, NEW_HERE, IGNORED); conflict names `<stem> (from <device>).<ext>` then `... 2`; device name sanitised to `[A-Za-z0-9 ._-]`, 24 chars; a sheet set whose member lies outside the sheet's folder is NEEDS_YOU. Details in `docs/rom-sync-spec/30-operations.md`.
- Merge/wiring notes: `docs/rom-sync-spec/wp11-wiring.md`, `wp12-notes.md`, `wp13-notes.md`.
- **test4 (3.1.0-test4):** `RomQueue.next()` = per direction (downloads, then pushes) min by (unit total of QUEUED+RUNNING members, unit's first index, item index), sheets held back while a data file of the same `romSheetKey` (unit, else folder) is QUEUED/RUNNING; `romUnitKey` = unit id, else folder + stem without `(Track|Disc|Disk|CD N)`; `RomQueue.smallerWaiting(cur, limit)` compares unit totals and skips the running item's unit/folder and sheets; a cancel seen after a yield/interrupt ends the item Cancelled, an item missing from the queue is skipped or stopped; `RomRuntime.cancelItem` removes a non-running item; `RomTransferEngine(yieldBig = 64 MiB, yieldSmall = 64 MiB)`, `MAX_YIELDS = 3`, `YIELD_TEXT = "Paused for smaller files"` (item back to `queued` with that `error`), checked every `CHECK_STEP` (1 MiB) of a download and before every upload chunk, never once every byte is there. 409 busy retry -> `RomRunState.WAITING_SERVER` (`waiting-server`, pause glyph). Device-only ignore layer `IgnoreRules.DEVICE_DEFAULTS` (`*.srm`, `*.state*`, `*.before-slot`, source `device-default`) via `IgnoreRules.deviceLayered()` (built-in, device defaults, server, device); `layered()` and the vectors are unchanged. Server Library Ignore writes `IgnoreRules.exactRule(path)` (`/` + path, `* ? [ ] \` and a trailing space escaped) per unit member into `device_rules`. `ServerLibraryDevice.deviceSystems()` lists slot systems with a non-empty folder on the device. `RomSyncStore.editIndex/editRemoved/editLocalOnly` (one `ConcurrentHashMap` lock per state folder). `RomCancelFlags` (cancel by item id, Cancel All generation) shared by the service and the job fallback; `RomRuntime.cancelCurrent/cancelItem/cancelAll`. `RomJobSpec`: the 6 h job is rescheduled only when missing or different. `RomSyncCore.configured()` also needs Cloud Saves not Off. Clean Up runs on `slot-rom-ui`.

## D9. The CLI (`tools/slot-roms/slot_roms.py`)
Commands `list`, `status`, `get`, `missing`, `sync`, `request`, `requests`, `ignore test|show`; global `--dry-run --json --to --config --url --user --ignore -q -v`. Config precedence: flag, environment (`SLOT_ROMS_URL/USER/PASSWORD/DEST/SERVER_ROOT`), `config.ini`. Exit codes: 0 done, 1 partial, 2 usage, 3 ambiguous, 4 not found, 5 sign-in, 6 unreachable, 7 no space, 8 refused. Pushes only with `--push`. It imports `romsync_common.py` from `../save-server/` (or `SLOT_ROMS_COMMON_DIR`); it does not keep a copy.

## D10. Tests and commands
| What | Command (repo root) | Result when written |
|---|---|---|
| Server, saves + ROM (`test_save_server.py`, `test_roms_server.py`, `test_romsync_common.py`, `test_slotignore.py`, `test_snapshot.py`, `test_prune_versions.py`) | `python3 -m unittest discover -s tools/save-server -p 'test_*.py'` | 130 tests OK |
| CLI (real server on 127.0.0.1) | `python3 -m unittest discover -s tools/slot-roms -p 'test_*.py'` | 16 OK |
| Shared vectors (reference) | `python3 -I -W error docs/rom-sync-spec/reference/check_vectors.py` | `cases: ignore 38, hash 6, units 7, match 20; failures 0` |
| Rust menu rows | `cargo test --locked -p slot-android --features runtime-tests --lib library_rom_sync_rows_map_to_actions_61_to_63` (the whole lib suite ran 641 green when WP-12 landed) | rows 175-177 -> actions 61-63 |
| Kotlin | `gradle --no-daemon -p android :app:testDebugUnitTest` (CI) | pure-JVM tests were run locally with the Gradle-bundled kotlinc; Android classes CI-only |
`.github/workflows/checks.yml` runs the first three in the "Test ROM Sync server, CLI and shared vectors" step.

## D11. Dead ends, known issues, not verified
- `samp1` blind spot (same size, edit outside the 16 blocks), accepted; large-file ETags carry size + mtime so resumes are never fooled.
- A file whose size and mtime do not change but whose content does is not noticed until the hash cache entry is dropped (restart the server after editing files behind its back).
- The Docker/rclone server has none of this (no create-only, no Range semantics tested, no `/roms`); ROM Sync needs `save_server.py`.
- A device rule cannot be pushed to the server; copy it into `.slotignore` on the PC (open choice 16).
- WorkManager was rejected (new dependency); a persistent multi-range server was not needed.
- **Not verified:** everything under `roms/android/`, the status glyphs, `MainActivity` wiring, the manifest entries and the Server Library UI on a real device or in CI-compiled form; SAF (`content://`) renames and moves; foreground-service behaviour on the KONKR; the server on Andrew's live PC with a real ROM folder; `tailscale serve` with multi-GB Range and chunked PUTs; large (multi-GB) transfers end to end.
