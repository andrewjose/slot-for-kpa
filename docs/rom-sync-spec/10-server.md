# 10. Server: `tools/save-server/save_server.py` (extended)

Stdlib only, offline, Python 3.8+, one process serving both roots. Every existing rule stays: binds 127.0.0.1, Basic auth from htpasswd, `tailscale serve` in front for HTTPS, DELETE and MOVE 405, COPY never overwrites (412), traversal refused, `LOCK` serialises every mutation. Existing `slot-saves/` behaviour is unchanged byte for byte unless a section below says so (the save tests must still pass untouched).

## 1. Roots and options
| Option | Default | Meaning |
|---|---|---|
| `root` (positional) | required | Data directory, as today. `slot-saves/` lives in it. |
| `--roms-root DIR` | `<root>/slot-roms` | The real folder served at `/slot-roms`. Andrew points it at his ROM folder (for example `E:\ROMS`, or a drive root `E:\`). Created if missing only when it is the default. A given folder that is missing at start (drive unplugged) does not stop the server: saves are served, `/slot-roms`, `/roms/` and `/roms/index.json` answer **503** with `Retry-After` (never an empty library), and the ROM library starts once the folder appears (checked every 30 s). While it is missing the server warns on stderr every 5 minutes. A given root that **vanishes while the server runs** (unmounted drive) gets the same 503 + `Retry-After`; nothing is then written under it (the hash cache and `parts.json` writes are skipped, uploads/MKCOL are refused), so the folder is never recreated on the underlying filesystem. A symlink/junction root that does not exist at start is resolved only when it appears. |
| `--roms-max-gb N` | 64 | Largest file accepted under `/slot-roms` (sum of a resumable upload). |
| `--chunk-max-mb N` | 256 | Largest body of one PUT request under `/slot-roms`. |
| `--max-mb N` | 80 | Unchanged: cap for everything outside `/slot-roms`. |
| `--no-roms` | off | Serve saves only (no `/slot-roms`, `/roms`). |
| `--hash-workers N` | 1 | Background hashing threads (10.4.3). |

`/slot-roms/...` maps to `--roms-root`; every other path maps to `root` as today. `_resolve` takes the root by first segment. Path rules for `/slot-roms` are the same as for saves plus: any segment starting with `.slot-` is refused (403); `.slotignore` is readable (GET/HEAD/PROPFIND) but not writable by clients (PUT -> 403 "edit .slotignore on the PC"). Containment checks compare with `commonpath` on `normcase`d paths, so a drive root (`E:\`, `/`) works as `--roms-root`; when the data root lies inside the roms root, saves stay reachable under their own paths (the "only under /slot-roms" refusal applies only to a roms root inside the data root).

Reserved top-level folders under `slot-roms/`: `_requests/` and `_devices/`. They are never content: the index, the HTML page and every sync plan skip them, whatever the ignore rules say.

Server-private state, never served: `<roms-root>/.slot-server/` holding `parts/` (resumable uploads), `hash-cache.json` (10.4.3) and `parts.json` (upload sessions). The built-in ignore rule `.slot-*` also hides it from any client that walks the tree.

## 2. Write policy under `/slot-roms`
| Target | PUT allowed when | Notes |
|---|---|---|
| Content (`slot-roms/<system>/...`) | `If-None-Match: *` present | Create-only. Any other PUT, or none of the two headers -> **428 Precondition Required** ("ROMs are create-only; the PC is the master"). An existing file -> 412. A device never replaces a server ROM (A1, D5). |
| `slot-roms/_devices/<device>/roms-status.json` | always (unconditional allowed) | Informational, written by its device. `<device>` must match `[A-Za-z0-9._-]{1,40}`. Cap 1 MiB. |
| `slot-roms/_requests/<device>.json` | `If-Match` required, and the new list removes entries only (10.8) | The device clears its own done entries. Cap 1 MiB. |
| `slot-roms/.slotignore` | never (403) | Edited on the PC only. |

MKCOL under `/slot-roms` is allowed (a device may push to a new system folder or subfolder). COPY under `/slot-roms` (as source or destination) answers **405** "COPY is not available under slot-roms", also when the destination exists (405, not 412: the method is refused before any destination check); ROM Sync never copies on the server. COPY between `/slot-saves` and `/slot-roms` is 403. Under `/slot-saves`, COPY onto an existing file stays 412.

## 3. Upload caps
`_read_body` takes the cap from the target: `--chunk-max-mb` for a PUT under `/slot-roms` (a plain PUT of a whole file is one chunk, so whole-file PUTs over 256 MiB must use the resumable protocol), `--max-mb` elsewhere. The total of a resumable upload is checked against `--roms-max-gb` when the session starts (from `Content-Range`'s total) and again at the finish. Free disk space is checked at session start: total + 1 GiB margin must be free on the roms volume, else **507 Insufficient Storage**.

## 4. Content hashes and ETags (`slot-roms/` only)
### 4.1 Hash
- Size <= 67,108,864 (64 MiB): `sha256:<hex>` of the whole file.
- Size > 64 MiB: `samp1:<hex>` = sha256 over: the 11 bytes `slot-samp1\0`, the size as 8 bytes big-endian, then 16 blocks of 65,536 bytes read at offsets `o_i = floor(i * (size - 65536) / 15)`, `i = 0..15` (first block at 0, last block ends at the last byte). Exactly 1 MiB is read per large file.
- Vectors: `vectors/hash.json` (generator `byte(j) = j % 251`, sizes 0 B to 8.5 GB). Reference: `reference/romsync_ref.py` `samp1_hex`.
- Known limit (accepted in the plan): an edit that keeps the size and touches no sampled block is not seen by `samp1`. Large-file ETags also carry size and mtime (4.2), so resumes are never fooled; only cross-device "same file?" checks can be.

### 4.2 ETag
- Small files: `"sha256-<hex>"` (the save server's format, unchanged).
- Large files: `"samp1-<hex>-<size>-<mtime_ns>"`. Strong ETag. Any change to the file (even a touch) changes it, which is what `If-Range` needs.
- `If-Match`/`If-None-Match` compare the whole string as today.

### 4.3 Cache and background hashing
- In memory as today (keyed by path, `mtime_ns`, size) and persisted to `.slot-server/hash-cache.json` (`{"version":1,"entries":{"<rel path>":[size, mtime_ns, "sha256:..."|"samp1:..."]}}`), written atomically (temp + `os.replace`) at most every 30 s while dirty and on shutdown.
- At start the server walks `--roms-root` and queues every file whose cached key is stale to `--hash-workers` background threads (lowest priority work; small files first). Until a file is hashed, listings report `"hash": null` and the index says `"complete": false`. GET, HEAD and PROPFIND on a single file hash it on demand (as today) so its ETag is always real.
- A first full pass over a large library reads every small file once plus 1 MiB of each large file. On Andrew's setup this is minutes, not hours; later starts only hash changed files.

## 5. GET and HEAD with Range
- Files under every root advertise `Accept-Ranges: bytes` on GET and HEAD (saves too: harmless and lets the save client resume later).
- `Range: bytes=a-b`, `bytes=a-`, `bytes=-n`: one range only. A multi-range request gets a normal 200 with the whole file (allowed by RFC 9110 14.2).
- Satisfiable -> **206** with `Content-Range: bytes a-b/size`, `Content-Length: b-a+1`, `ETag`, `Last-Modified`. Unsatisfiable (a >= size, or size 0) -> **416** with `Content-Range: bytes */size`.
- `If-Range: <etag>` (strong compare) or `If-Range: <HTTP-date>` (exact match with Last-Modified): if it does not match, ignore `Range` and send 200 with the whole file. The client then knows to restart.
- `If-None-Match` keeps its 304 behaviour and is evaluated before `Range`.
- Streaming stays 64 KiB at a time from the file; no whole-file reads.

## 6. Resumable PUT (`/slot-roms` content only)
Headers (all request headers are case-insensitive):
- `Slot-Upload-Id: <id>`: 16 to 64 characters of `[A-Za-z0-9_-]`, chosen by the client and kept until the upload finishes. One id is one destination path.
- `Content-Range: bytes <first>-<last>/<total>` on every chunk (RFC 9110 syntax, used here on PUT by agreement between this server and its clients).
- `If-None-Match: *` on every chunk (create-only, section 2).
- Optional on the last chunk: `Slot-Content-Hash: sha256:<hex>` or `samp1:<hex>`, the client's hash of the whole file. If present and different from the server's hash after assembly, the server answers **422** and keeps nothing (the part is removed).

Flow:
1. **Ask the offset**: `HEAD /slot-roms/<path>` with `Slot-Upload-Id`. Answers **200** with `Slot-Upload-Offset: <bytes held>` (0 for an unknown id) and `Slot-Upload-Expires: <HTTP-date>`. If the destination already exists the answer is **412** (nothing to resume; re-plan).
2. **Send a chunk**: `PUT` with the three headers. The server checks: the id is new or belongs to the same path and total; `first` equals the bytes it holds (else **409** with `Slot-Upload-Offset: <held>`, nothing written); `last < total`; total within `--roms-max-gb`; the destination does not exist (412); the parent collection exists (409 as today). It appends the body to `.slot-server/parts/<id>` (fsync at the end of each chunk) and answers **202 Accepted** with `Slot-Upload-Offset`.
3. **Finish**: the chunk whose `last + 1 == total` triggers the finish under `LOCK`: size check, optional hash check, create-only check again, then `os.replace(part, destination)` (same volume, so atomic) and the destination's mtime is left as the finish time. Answer **201 Created** with `ETag` (computed from the finished file). A whole small file may be sent as one chunk (`bytes 0-(n-1)/n`) or as a plain create-only PUT without the headers.
4. **Abandon**: there is no client call. Sessions untouched for 7 days are removed by the server (sweep at start and hourly), its own files only.

Sessions are recorded in `.slot-server/parts.json` (`id -> {path, total, offset, started, touched}`), rewritten atomically after each chunk, so a server restart resumes them. At start the server cuts every part file back to its recorded `offset` (bytes past it may be junk after a crash mid-chunk) and deletes part files that have no session; a chunk that starts a new session always writes into an emptied part file, never appending to bytes left by a lost session.

The finish never replaces anything: if another device created the same path meanwhile, the finish answers 412 and the part is kept until the session expires, so the client can re-plan (normally: upload again under the conflict name, 30 section 6).

## 7. Listings
### 7.1 PROPFIND
- `Depth: 0` and `1` unchanged everywhere.
- `Depth: infinity` is accepted **under `/slot-roms` only**, skipping reserved folders, `.slot-*`, `.upload-*` and parts; at most 100,000 entries, else **403** "too many entries; use /roms/index.json". Outside `/slot-roms` it stays 403.
- `getetag` follows section 4.2. While a large file is not hashed yet, PROPFIND hashes it on demand (1 MiB read).

### 7.2 `GET /roms/index.json`
`/roms` is a virtual prefix (a real folder named `roms` in the data root is shadowed; documented). Same auth. Query parameters:
| Param | Meaning |
|---|---|
| `system=psx,neogeo` | only these system folders (case-insensitive) |
| `q=text` | only units whose name matches `q` at any tier of 30 section 3 (the server uses the same matcher; the result keeps tier order) |
| `include_ignored=1` | also list files the server rules ignore, each with `"ignored": "<source>:<line> <rule>"` |
| `units=0` | omit the `units` array |
| `fields=min` | files carry only `path,size,hash` |

Response `200 application/json`, with `ETag: "idx-<sha256 of body, 16 hex>"` and support for `If-None-Match` (304), so devices poll cheaply:
```json
{
  "version": 1,
  "generated": "2026-12-18T17:00:00Z",
  "complete": true,
  "server_rules": {"path": "slot-roms/.slotignore", "sha256": "…", "text": "*.sav\n/ps2/\n"},
  "systems": [{"name": "psx", "files": 412, "units": 301, "bytes": 211000000000}],
  "files": [
    {"path": "psx/Fear Effect (USA) (Disc 1).chd", "system": "psx", "size": 612345678,
     "mtime": "2026-11-02T10:11:12Z", "mtime_ns": 1793614272000000000,
     "hash": "samp1:…", "etag": "\"samp1-…-612345678-1793614272000000000\"",
     "unit": "3f2a9c01be77", "ignored": null}
  ],
  "units": [
    {"id": "3f2a9c01be77", "system": "psx", "title": "Fear Effect (USA)", "kind": "discs",
     "primary": "psx/Fear Effect (USA) (Disc 1).chd",
     "files": ["psx/Fear Effect (USA) (Disc 1).chd", "psx/Fear Effect (USA) (Disc 2).chd"],
     "size": 1224691356, "missing": []}
  ]
}
```
- `path` is relative to `slot-roms/`, `/`-joined, not percent-encoded; first segment = system folder as spelled on disk.
- Files at the top level of `slot-roms/` (no system folder) are listed with `"system": ""` and never synced by devices (the CLI can still `get` them).
- `hash` may be `null` while `complete` is false (4.3).
- A folder the server cannot list (drive dropped, no permission; the roms root itself counts) makes `complete` false and is named in an optional `"unreadable": ["snes"]` array (`""` = the roms root). Its files are unknown, not gone: clients must not treat anything under it as removed from the server. PROPFIND `Depth: infinity` answers **503** in the same case instead of a listing that silently lacks the folder. **Exception:** an unreadable folder that the server ignore rules skip (built-ins such as `System Volume Information/`, `$RECYCLE.BIN/`, `lost+found`-style entries added in `.slotignore`) is left out of `unreadable`: it does not make `complete` false, does not force rescans and does not 503 infinity (which skips it anyway). Unreadable and not ignored still gives `complete: false`.
- Units follow `30-operations.md` section 4; the server reads sheet files (`.m3u .cue .gdi`, at most 256 KiB each) to group. Unit `id` = first 12 hex of sha256(`lower(system) + "\n" + lower(primary path)`).
- The whole index is built from an in-memory tree refreshed when any directory's mtime changed (checked at most every 5 s); a 50,000-file library answers in well under a second once hashed.
- Size guard: when the body would exceed 64 MiB, the server answers 413 and asks for `system=` (devices always ask per system when a full index is that large).

### 7.3 Server-side ignore
The server loads `slot-roms/.slotignore` (UTF-8; a BOM is skipped; at most 64 KiB and 2,000 rules) at start and whenever its mtime changes, with the built-in rules first (`20-ignore.md`). It applies them in `index.json` (excluded unless `include_ignored=1`), in the HTML page and in PROPFIND `Depth: infinity`. It does **not** hide ignored files from GET (a direct download of an ignored file still works) or from `Depth: 0/1` (WebDAV stays a plain file view). A parse problem in `.slotignore` never stops the server: bad lines are skipped and reported in the log and in `server_rules.errors` of the index.

## 8. Request queue: `slot-roms/_requests/<device>.json`
File format (UTF-8 JSON):
```json
{"version": 1, "device": "odin3",
 "requests": [
   {"id": "r-20261218T170102Z-3f2a", "op": "get", "args": {"query": "neogeo/Metal Slug 3"},
    "yes": false, "dry_run": false, "from": "pc-cli", "at": "2026-12-18T17:01:02Z", "note": ""}
 ]}
```
- `op` is `get`, `missing`, `sync` or `report`. `args`: `get` -> `{"query": str, "all": bool}`; `missing` -> `{"system": str|null}`; `sync` -> `{"system": str}`; `report` -> `{"logs": bool}` (default true; a non-boolean is 400). `yes` = run without asking on the device (D9). `dry_run` = only report the plan in the device status.
- **Append** (callers): `POST /slot-roms/_requests/<device>.json` with one request object (no `id`, `at`; the server sets them, `from` defaults to the auth user). The server appends under `LOCK`, creating the file if needed, and answers **201** with `{"id": "…"}` and the file's new ETag. Limits: 200 queued requests per device (else 507), body at most 16 KiB, unknown `op` -> 400.
- **Clear** (the device): `PUT` of the whole file with `If-Match: <etag>`. The server accepts it only if the new `requests` list is the old list with some entries removed, in the same order and unchanged (else **409** "the queue may only lose entries"). 412 on a stale ETag: the device re-reads and retries.
- `POST` is accepted only on these paths; every other POST stays 405.
- **`report`** (status and Debug Log, for debugging from the PC). The device answers only if Sync Settings > Answer Debug Requests is on. It writes, under `slot-saves/_logs/<device>/` (the device name as used for `_devices/`): `slot-log.txt`, `slot-log.1.txt` (both only when `logs` is true, the second only if it exists), then **`status.json` last**, whose `request_id` tells the caller that the answer is complete. The names are fixed and each answer replaces them. These are ordinary files under `slot-saves/`: the server needs no extra code, and the usual precondition rule applies (`If-Match`, or `If-None-Match: *` to create). Passwords and server names are masked by the device; game file names are not. Anyone with a login on the server can read them.
- A server without this op answers 400: copy the new `save_server.py` over the live one and restart it.

## 9. Device status: `slot-roms/_devices/<device>/roms-status.json`
Written by the device with an unconditional PUT (MKCOL the folder first) at every state change and at most every 10 s while transferring. Schema in `40-app.md` section 9. The server only stores it; the HTML page and the CLI read it.

## 10. `GET /roms/`: read-only HTML page
- One page, server-rendered, no external assets (inline CSS and about 60 lines of inline JS), `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self'`, every name HTML-escaped.
- Sections: a search box (filters rows as you type; `?q=` does the same server-side without JS), per-system headings with counts and total size, one row per unit (title, kind, size, file count) that expands to its files, each a direct link to `/slot-roms/<path>` (percent-encoded; downloads use Range automatically in browsers that resume), the server rules (read-only), and a "Devices" table from `_devices/*/roms-status.json` (state, current file and progress, queued count, last update) plus each device's queued requests.
- `?system=psx` limits to one system; `?ignored=1` shows ignored files greyed with their rule.
- Read-only: no forms, no POST from the page.

## 11. Logging and errors
Log lines stay method + path + status (never headers or credentials). New error bodies are one line of text. New statuses: 202, 206, 416, 422, 428, 507 as above.

## 12. Tests (`tools/save-server/test_save_server.py` stays; new `test_roms_server.py`, `test_slotignore.py`, `test_romsync_common.py`)
Listed per work package in `60-work-packages.md` (WP-1..WP-6). Fixtures follow the existing `fixtures/*.http` format, new files numbered from 40.
