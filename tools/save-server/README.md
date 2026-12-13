# slot cloud-saves server

A tiny WebDAV server that keeps your slot save files on your own PC (later Unraid), reachable only over your tailnet.
slot's Settings > Library > Cloud Saves talks to it. Two ways to run it, same behaviour, same data folder layout:

| | Docker (preferred) | `save_server.py` (no Docker) |
|---|---|---|
| What | `rclone serve webdav` in a container | stdlib Python, one file |
| Needs | Docker Desktop (WSL) now, Unraid later | Python 3.8+, nothing to install |
| Start | `docker compose up -d` | `start-save-server.bat` (desktop shortcut) |

Files here: `docker-compose.yml`, `save_server.py`, `test_save_server.py`, `fixtures/*.http`, `start-save-server.bat`,
`make-desktop-shortcut.ps1`, `RESUME.md`, `AGENTS.md`.

## Level 1: plain language

Your game saves normally live only on the phone. This is a small server on your own computer that holds a copy, so a
second device, or a new phone, can get your saves back. Nothing goes to a company's cloud: the server runs at home and
only your devices on Tailscale can reach it. It never deletes anything. If two devices changed the same save, the loser
is kept in a `_versions` folder on the server, so you can always get an old save back.

Quick start (Windows, no Docker):
1. Double-click `make-desktop-shortcut.ps1` (right-click > Run with PowerShell) once to get a desktop shortcut.
2. Run the shortcut. First time it asks for a user name and password. Leave the window open.
3. In a terminal: `tailscale serve --bg --https=443 http://127.0.0.1:8080`
4. In slot: Settings > Library > Cloud Saves. Server address `https://<pc>.<tailnet>.ts.net/`, your user, password, a device name, Sync on.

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
- Before every upload, a client does `COPY` of whatever is on the server into `_versions/` with `Overwrite: F` (a file that is not there yet just answers 404).
- No `DELETE` and no `MOVE`: both answer `405`. `COPY` onto an existing file answers `412` whatever `Overwrite` says. The design never propagates
  deletes, so the server cannot lose data on a client bug.
- The client probes the server once (Test Connection, first sync, or before it would replace a file): two `PUT slot-saves/_devices/.probe` with
  `If-None-Match: *`; the second must be `412`. A server that does not honour that (some proxies, some WebDAV servers) is detected, the page shows a
  warning and the client then only ADDS new files and never replaces a cloud copy. This server honours it, so it gets full sync.
- Known limitation (both-changed "newest wins"): the server's `Last-Modified` is when the file was UPLOADED, not when the save was made on the device.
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

**Save states (slot 3.0.18):** with "Sync save states" on, slot also uploads the resume state it writes on eject to
`slot-saves/_states/<Core>/<stem>.state.auto` (RetroArch rzip, the same bytes as the device's states folder), plus a small text
sidecar `<stem>.state.auto.meta` (content hash, size, the state file's ETag, when it was made, device, app version, core, and the hash
of the save it was taken with). States are NOT copied into `_versions/`: each eject supersedes the last, they can be tens of MB,
and the save beside them (which is versioned) is what matters. Uploads are still conditional (`If-Match` / `If-None-Match: *`)
and nothing is ever deleted. A state can be up to 64 MiB on the client; the server accepts up to 80 MiB by default and streams
bodies to a temp file (no memory growth). Behind rclone there is no body cap. `_states/` can be deleted by hand at any time:
slot then simply uploads the next state.

### Python fallback

`python3 save_server.py DATA_DIR --htpasswd config/htpasswd` (flags: `--bind`, `--port` 8080, `--user/--password`,
`--max-mb` 80 (constant `DEFAULT_MAX_MB`: room for a 64 MiB save state), `--no-auth` for tests only, `--make-htpasswd USER [--password P]`). Do not bind a non-loopback address without TLS in front.

## Level 3: deep technical

### Methods and status codes (`save_server.py`)

| Request | Result |
|---|---|
| any, no/invalid Basic | 401 + `WWW-Authenticate: Basic realm="slot-saves"` (constant-time compare, unknown user costs the same) |
| OPTIONS | 200, `DAV: 1`, `Allow: OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, COPY` |
| PROPFIND | `Depth: 0` or `1` -> 207 multistatus with `getlastmodified`, `resourcetype`, and for files `getcontentlength`, `getetag`. Missing -> 404, `infinity`/absent Depth -> 403. Request body ignored (fixed property set). Hrefs percent-encoded, collections end in `/`. In-flight `.upload-*` temp files hidden. |
| GET / HEAD | 200 with `ETag`, `Last-Modified`; `If-None-Match` match -> 304; collection -> 405; missing -> 404. No Range support. |
| PUT | 201 new / 204 replaced, `ETag` of the stored bytes in the response. Missing parent -> 409, target is a collection -> 405, `If-Match` fail (or file missing) -> 412, `If-None-Match` hit -> 412, no length -> 411, over `--max-mb` -> 413. Content-Length and chunked bodies both work. |
| MKCOL | 201; exists -> 405; missing parent -> 409; body -> 415 |
| COPY | `Destination` absolute URL or path; destination exists -> 412 (with `Overwrite: F`, `T` or no header: COPY never replaces a file); 201 for a new copy; missing source 404, missing destination parent 409, same path or into itself 403. |
| MOVE, DELETE, others | 405 (MOVE and DELETE are not in `Allow`; nothing is ever removed or replaced by a request other than a conditional PUT) |

Path handling: percent-decoded per segment; `.`/`..`, `/` or `\` inside a segment, NUL, control characters and the `.upload-` prefix are refused
(400/403); the resolved real path must stay inside the root (symlink escape -> 403).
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

`python3 -I test_save_server.py` (26 tests, about 0.6 s): every method and status, conditional PUT including a concurrent race (exactly one winner),
chunked upload, temp-file cleanup, traversal (including encoded and symlink), 413, keep-alive after an error, htpasswd round trip and a known `{SHA}` vector, fixture replay, a 9 MiB state PUT/GET round trip under the default cap.
`python3 -m py_compile save_server.py test_save_server.py`.
