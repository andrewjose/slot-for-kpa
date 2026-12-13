# Cloud Saves: WebDAV sync over your tailnet (slot AJ 3.0.17, task G; save states 3.0.18)

Three levels in one file, as the project rule asks: (1) plain language for someone who just plays games, (2) for software engineers who do not know ROM hacking, (3) deep technical. Andrew's decisions are in `docs/saves-decisions.md`; the plan is `docs/plan-saves-3.0.17.md`; the save safety nets this builds on are in `docs/saves-export-backups.md`; the server is `tools/save-server/README.md`. Where the plan and the code differ, the code (and this file) is right.

Status: **not verified on device.** The Kotlin is never compiled where it was written; CI compiles it and runs the JVM tests. The device checklist is at the end (section 4). A few behaviours below are marked *intended 3.0.17 behaviour*: they are being finished in code by a parallel change (rclone probe with a new-files-only fallback, one 2 s launch deadline, password retype when the server changes, MOVE refused by `save_server.py`). If you read the code and it still differs, the code has not caught up yet.

---

## 1. Plain-language overview

**What it is for.** Your game progress (the "save") lives in files on the handheld. Cloud Saves keeps a second copy on **your own computer** (later your Unraid box), so a second device, a new phone, or a reinstall can get the saves back. Nothing goes to a company's cloud. The server runs at home and only your devices on Tailscale can reach it.

**What it does, in order:**
- When you **eject a game**, slot. uploads that game's save in the background.
- When you **start a game**, slot. takes a quick look (about 2 seconds, never longer) to see whether the cloud has a newer save from another device. If it does and this device's save has not changed, it downloads it first. If the server cannot be reached, you see "Cloud saves not checked" and the game starts anyway. A dead server never stops you playing.
- **Sync Now** (Settings > Library > Cloud Saves) does the same for every game in your library.
- It **never deletes** anything, on either side. If a save is missing on one side it is copied across, not removed on the other.
- It does nothing while a game is running.

**If two devices changed the same game.** The newer save wins, and the other one is kept: in the server's `_versions` folder, or in `_replaced` on the device, and you get a message saying where. If slot. cannot tell which is right (a save that was never synced and exists in both places, or an unchecked launch followed by a change), it **asks you**: **Keep cloud**, **Keep this device**, or **Keep both** (you then say which becomes the current one; the other is kept as an old version on both sides).

**First sync.** The first time, slot. shows a plan before it touches anything: "N saves on the server match games in your library. Restore N file(s) that are only on the server?" You confirm, then it runs.

**Settings > Library > Cloud Saves.** Server address, user, password, device name, Sync on/off, Wait for cloud check (off by default: with it off the launch never waits, the check runs in the background and a newer cloud save is offered at the *next* launch), Test Connection, Sync Now, and a status line.

**Safety rules you can rely on.**
- Only `https://` addresses work (the address `tailscale serve` gives your PC). A plain `http://` address is refused, except one that points at the device itself.
- Your password is kept in a private file, never in settings backups, exports or the debug log.
- Switching to a different server or user starts over with a fresh first-sync plan (the old "last synced" memory belongs to the old server), and you retype the password.
- Saves bigger than 2 MiB are skipped, as everywhere else in slot.

---

## 2. Engineer level

You do not need ROM-hacking knowledge for this. The concepts, as ordinary software:

- **A save is one small file.** A cartridge has battery-backed memory; the emulator exposes it as a blob and slot. stores it as `<game>.srm` (plus siblings such as `.rtc`, `.nv`, `.mcr`, `.flash`, `.ngf`). Think of each as the application's single data file, at most 2 MiB. A *save state* is a different thing, a VM-snapshot-like dump; since 3.0.18 the one resume state written on eject is synced by a separate engine (section 5, `docs/cloud-states.md`).
- **The design is "git without history"** or `rsync` with a conflict policy. The server is a dumb file store with optimistic concurrency. It speaks WebDAV (HTTP verbs `PROPFIND`, `PUT`, `MKCOL`, `COPY` over a folder tree). All the intelligence is in the client.
- **Why not mtime alone.** Last-write-wins on timestamps loses data when clocks differ or a file is copied with its old time. So every file has a **content hash** (SHA-256) and the client remembers, per file, the hash both sides had at the last successful sync: the **base**. That is a three-way merge exactly like `git merge` with a merge-base: compare *local*, *remote* and *base*.
  - local equals base, remote differs: only the cloud changed, so download.
  - remote equals base, local differs: only this device changed, so upload.
  - both differ from base: a real conflict. Only then does a timestamp get a say, and only to pick a winner when it is safe to; otherwise the player is asked.
  - no base at all (never synced) and both sides have different content: always ask.
- **Optimistic concurrency.** The server's ETag *is* the content hash (`"sha256-<hex>"`). An upload says `If-Match: <etag I last saw>`: it succeeds only if nobody changed the file since. If someone did, the server answers `412 Precondition Failed`, nothing is written, and the client re-plans once. This is compare-and-swap over HTTP, so two devices cannot silently overwrite each other. A brand-new file is uploaded with `If-None-Match: *` (create only).
- **Nothing is ever lost.** Before replacing the cloud copy, the client `COPY`s it to `_versions/` on the server. Before replacing a device copy, it makes a normal "cloud" backup (see Save Backups) and, if the cloud copy won over a changed local one, keeps the local one in `_replaced/`. The client has no `DELETE` and no `MOVE` call at all, so a bug cannot remove server data.
- **Deletes are never propagated.** A file missing on one side is treated as "not there yet", not "deleted". This trades tidiness for safety: an intentional delete on one device never removes the other copy.
- **Ports and adapters.** The sync engine (`CloudSync`) talks to an interface (`WebDavApi`); the real implementation is `WebDavClient` over a hand-written `MiniHttp`. Android's `HttpURLConnection` rejects `PROPFIND`/`MKCOL`/`COPY`, and the project has no OkHttp, so a small HTTP/1.1 client over `Socket`/`SSLSocket` is used. Because a raw `SSLSocket` does not check the certificate's hostname, the client checks it explicitly. Tests use an in-memory fake of the interface.
- **The cloud is the last restore source.** The launch path already asks "local, then mirror, then backup" (see `docs/saves-export-backups.md`); the cloud is appended as the final `SaveSource`, so a fresh install or new device with no local save is offered the cloud copy.
- **Launch must never block.** The launch check has a hard 2-second budget (*intended 3.0.17 behaviour*: one single deadline for the whole check, connect, TLS and reads together, not 2 s per step). Failure or timeout means "launch anyway", and the game is *marked*: if you then play and save, the next sync **asks** instead of letting a newer timestamp overwrite a cloud save you never saw.
- **Offline-first and quiet.** Failures are silent apart from the status line and, for the launch check, one "Cloud saves not checked" toast. Sync does not run while a game runs. The exit upload goes to a background executor and swallows its errors.
- **Credentials.** Kept in the private SharedPreferences file `slot-cloud` (not the JSON settings that get backed up to the save folder, not Export). A redactor strips the password, `Authorization:` headers and `user:pass@` URLs from every log line.
- **Trade-offs.**
  - The cloud copy's "time" is the upload time the server records, not when the save was made on the device, so "both changed, newest wins" compares an upload time with a local file time. Good enough for the auto-pick; anything doubtful is asked.
  - One shared GBA save (Share Core Saves) is keyed by the game's own core folder; it is not specially merged.
  - Two devices need distinct device names so `_versions/` entries are attributable.
  - Server-side `_versions/` is never pruned automatically.

---

## 3. Deep technical

Code: `android/app/src/main/java/fyi/slot/konkr/saves/cloud/` (pure Kotlin/JDK + `org.json`, JVM-tested) and `cloud/android/` (glue, CI-compiled only). Server: `tools/save-server/`.

### 3.1 Classes

| Class / file | Role |
|---|---|
| `MiniHttp` (`HttpTransport`) | HTTP/1.1 over `Socket`/`SSLSocket`. Any method, `Connection: close`, `Content-Length` and chunked bodies, no redirects, no proxy, no compression, no cookies. Explicit hostname check with `HttpsURLConnection.getDefaultHostnameVerifier()` after the handshake. `http://` allowed only to loopback (`isLoopbackHost`), else `HttpRefusedException("http:// is only allowed to this device; use https")`. Response caps: header block 64 KiB, 100 headers, 8 KiB lines, body `HttpLimits.maxBody` (`DAV_MAX_BODY` 4 MiB). |
| `WebDavApi` / `WebDavClient` | `options`, `propfind(path, depth 0/1)`, `stat`, `head`, `get(path, maxBytes)`, `put(path, bytes, PutCondition)`, `mkcol`, `mkdirs`, `copy(from, to, overwrite)`, `withTimeouts`. No delete, no move. Paths are relative, "/"-joined, each segment percent-encoded by the client; `.`/`..`, backslash and control characters are refused before sending (`DavFailure.Refused`). `Authorization: Basic` only when a user is set. |
| `DavResult` / `DavFailure` | `DavOk` or `Unauthorized` 401, `Forbidden` 403, `NotFound` 404, `NotAllowed` 405, `Conflict` 409 (parent missing), `PreconditionFailed` 412, `TooLarge` 413 or over the client cap, `ServerError` 5xx (transient), `Network` (transient), `Tls`, `Refused`, `Protocol`, `Unexpected` (incl. 3xx). `detail` never holds credentials or headers. |
| `CloudLayout` | Server and `_replaced/` paths (3.2). `safeDevice(name)`: ASCII letters/digits/`-`/`_`, max 40, else `device`. `shaFromEtag` accepts `"sha256-<64 hex>"` (also `W/` prefix). `syncable(key)`: safe key, core non-empty and not starting with `_`. |
| `CloudDecide` | The pure decision function (3.3). |
| `CloudSync` | Engine: `syncAll(library, confirmedFirstSync)`, `syncGame`, `resolve(conflict, Resolution)`, `launchCheck(game, waitForCloud)`, `backgroundCheck`, `acceptOffer`/`declineOffer`, `refreshCloudFlags`, `isFirstSync`, `pendingConflicts`. One lock; `tryLock(LAUNCH_LOCK_WAIT_MS)` for the launch check. |
| `CloudMarks` | Per-game persistent "launched unchecked" (stale) mark and a pending offer, tab-separated file under `filesDir`, thread-safe. |
| `CloudSource` | `SaveSource` named `cloud`: `check(key)` = one `PROPFIND` depth 0 through `withTimeouts(DavTimeouts.LAUNCH_CHECK)`; `latest` only for the primary `.srm` and only when Sync is ON; empty or over-2 MiB files are not offered; `fetch` GETs each ext of the core (`SaveKinds.extsFor`). Candidate sha comes from the ETag when it is `sha256-...`, else empty (restore then skips its "changed since listed" check). |
| `CloudEvents` | `SaveEvents` listener in the composite bus: `gameExited` runs `sync.syncGame(game)` on the network executor, errors swallowed. |
| `CloudPrefs` / `KeyValueStore` | Settings in prefs file `slot-cloud`: `url` (trimmed, trailing `/` dropped), `user`, `password` (as typed), `deviceName` (falls back to the device model), `enabled` (default false), `waitBeforeLaunch` (default false), `lastStatus`. `configured` = enabled and url and user set. `exportableSettings()` omits the password. |
| `Redact` | Layers: `scheme://user:pass@` userinfo, `Authorization:` values (Basic/Bearer/Digest), and the exact secrets plus their URL-encoded forms (longest first). Never throws; on error returns `***`. |
| `cloud/android/CloudUiLogic` | Texts, `urlProblem`, re-entrant game-loader `LocalIo`, `CloudMissingSave` (cloud as last restore source at launch; records the base after a restore). |
| `cloud/android/CloudUi` | The Cloud Saves page and sub-screens, first-sync plan, Keep cloud/device/both, launch check and offer, exit push, sync after library scan, `saveAccount`, `applySecrets` (`SlotLog.setSecrets`). |

Tests (`android/app/src/test/java/fyi/slot/konkr/saves/cloud/`): `CloudSyncTest`, `WebDavClientTest` (replays `tools/save-server/fixtures/*.http`), `MiniHttpTest`, `CloudPrefsTest`, `RedactTest`, and `android/CloudUiLogicTest`. Server: `tools/save-server/test_save_server.py` (`python3 -I test_save_server.py`). Kotlin tests are for CI; they were not run locally.

### 3.2 Server layout (under the configured URL)

```
slot-saves/<Core>/<stem>.<ext>                                       current save
slot-saves/_versions/<Core>/<stem>/<yyyyMMdd-HHmmss>-<device>.<ext>  every replaced cloud copy (UTC stamp)
slot-saves/_devices/<device>.json                                    informational, last sync per device
```
`<Core>` is the RetroArch-style save folder name (`mGBA`, `Gambatte`, `Geolith`...), the same names as the local `saves/<Core>/` layout. A version name that already exists is retried at `+1 s` (up to 10 tries). Local counterpart when a device copy loses: `<save root>/_replaced/<Core>/<stem>.<yyyyMMdd-HHmmss>.<ext>` (app files fallback for a game with no save folder). Note this supersedes the older sketch `_versions/<Core>/<file>.<timestamp>.<device>` and root `_slot.json` in `docs/saves-decisions.md`: the shipped layout is the one above.

### 3.3 Decision table (`CloudDecide.decide`)

Inputs: `L` local sha (null = no non-empty local file), `R` remote present and `remoteSha`, `B` base sha (`cloudBaseSha` in SaveIndex, null = never synced), mtimes, `launchedUnchecked`. Evaluated top to bottom:

| Condition | Action | Effect |
|---|---|---|
| L null, R absent | NOTHING | |
| L null, R present | PULL_NEW | download; never read as "deleted here" |
| R absent | PUSH_NEW | `PUT If-None-Match: *` (create only) |
| remote sha unknown | NOTHING | never guess |
| L == R | RECORD_BASE | remember the base, transfer nothing |
| B null (never synced, both differ) | ASK | Keep cloud / this device / both |
| L == B | PULL | backup `cloud`, write, adopt marker |
| R == B | PUSH | `COPY` old to `_versions/` (Overwrite: F), then `PUT If-Match` |
| both differ from B, `launchedUnchecked` | ASK | never auto-pick |
| both differ, an mtime is 0 or they are equal | ASK | |
| both differ, local newer | LOCAL_WINS | as PUSH; toast says the cloud's older copy is in `_versions/` |
| both differ, remote newer | REMOTE_WINS | keep local copy in `_replaced/` first (if that fails, no download), then pull; toast says where |

Execution details: uploads are skipped in the launch check (they wait for the game's exit). A `412` on upload marks the file *raced*: the game is re-planned once; a second race leaves it for the next sync ("changed on the server during the sync"). A `409` on `PUT` creates the core folder (`mkdirs`) and retries once. If the server sends no ETag for an existing file, the file is not replaced ("the server sent no ETag"). Downloads go through `SaveRestore` (backup reason `cloud`, write `.srm` first then extras, adopt marker, `restoreDone`), so a pulled save is adopted at the next launch without the "folder changed" question. After a successful upload the base is the local sha and the response ETag (or a `stat` if absent). Remote saves in synced core folders that match no library game are counted and left alone. `refreshCloudFlags` runs one `PROPFIND` depth 1 per core folder after a library scan to set the "has cloud save" flags.

Resolutions (`resolve`): `KeepCloud` replaces this device's (backed up, reason `cloud`); `KeepDevice` replaces the cloud's (kept in `_versions/`); `KeepBoth(winner)` makes `winner` current on both sides and keeps the loser on both: `_versions/` on the server and `_replaced/` locally. If either side changed since the question was asked the result is `Stale` and the next sync asks again.

First sync: while no SaveIndex entry has a `cloudBaseSha`, `syncAll` returns `NeedsFirstSyncConfirmation(FirstSyncPlan)` with `restore` (server only), `upload` (device only), `same`, `conflicts`, `remoteWithoutGame`. Nothing is written until the player confirms. Exit pushes return `NotStarted` until then. Launch checks `Proceed` during first sync.

### 3.4 Launch check

`launchCheck(game, waitForCloud)` is for a game that **has** a local save (a game with none goes through `LaunchRestore`, where the cloud is the last `SaveSource`; precedence local, mirror, backup, cloud). Runs on `gameLoader` after `SaveUi.restoreOnLaunch`, before the normal import. `LocalIo` is re-entrant so it does not deadlock on that thread.
- **Wait ON:** one `PROPFIND` depth 0 within `DavTimeouts.LAUNCH_CHECK` (connect 2 s, read 2 s, total 2 s). Remote unchanged vs base: proceed. Remote changed and local equals base: sync that one game now (download; `Pulled`). Both changed: proceed, mark stale (next sync asks). Unreachable or lock not obtained: `NotChecked`, mark stale if there was a base. *Intended 3.0.17 behaviour:* one 2 s deadline for the whole check including the lock wait and the download, rather than separate budgets.
- **Wait OFF (default):** no network on the launch path; returns a pending offer left by an earlier `backgroundCheck` only if this device's save still equals the base (`Offer`: "use the cloud copy?"), else proceeds. `backgroundCheck` then runs off the game thread, writes nothing local, and either stores an offer (cloud changed, local unchanged), or marks the game stale (cloud changed, or the check failed).
- Normal sync timeouts: `DavTimeouts.DEFAULT` connect 3 s, read 10 s, no total.

### 3.5 Headers and conditional writes

| Call | Headers / semantics |
|---|---|
| PUT existing | `If-Match: <etag exactly as last seen, quotes included>`; 412 means raced |
| PUT new | `If-None-Match: *` (`PutCondition.CreateOnly`); 412 means someone else created it |
| COPY to `_versions/` | `Destination` absolute URL, `Overwrite: F`; 412 means that version name exists (next second) |
| PROPFIND | depth 0: `Depth: 0`, `Content-Type: application/xml` with a body naming four properties; depth 1: `Depth: 1`, no body; `infinity` never used |
| auth | `Authorization: Basic ...` (redacted in logs) |

ETags are treated as opaque strings (echoed back unchanged); the sha is read from them only when they have the form `"sha256-<hex>"`. With other ETags (rclone's), the client computes the remote sha by downloading the file when it needs to compare.

### 3.6 Server

Two interchangeable servers, same data folder (`data/slot-saves/...`):
- **Docker** (preferred): `rclone serve webdav /data --addr :8080 --htpasswd /config/htpasswd --etag-hash sha256`, image `rclone/rclone` pinned in `tools/save-server/docker-compose.yml`, bound to `127.0.0.1:8080`, `restart: unless-stopped`.
- **`save_server.py`** (stdlib, no Docker): the reference behaviour, strict conditional PUT under one lock with atomic temp-file rename, ETag `"sha256-<hex>"`, `DELETE` answers 405, `If-Match`/`If-None-Match: *` give 412, `COPY` with `Overwrite: F` gives 412 on an existing destination. *Intended 3.0.17 behaviour:* `MOVE` is also refused (405), because slot. never uses it and it is the only call that could remove a source file. (If `tools/save-server/README.md` still lists MOVE as implemented, it has not caught up.)

TLS is not in either server: `tailscale serve` terminates HTTPS with a `*.ts.net` certificate and proxies to loopback.

### 3.7 Redaction and storage of secrets

Password and URL live only in prefs file `slot-cloud` (MODE_PRIVATE); `CloudPrefs.secrets()` goes to `SlotLog.setSecrets` at start and after every account change; `Redact.apply` runs on log text. `DavFailure.detail`, status lines and toasts never include the password, request headers or URL user info (a URL containing `user:pass@` is refused by `MiniHttp`).

### 3.8 Tests, what they pin

`CloudSyncTest` drives the engine over a fake `WebDavApi`: every row of the decision table, raced PUT retry, `_versions` name collision, REMOTE_WINS keeping `_replaced`, first-sync plan and confirmation, KeepBoth on both sides, stale marks, launch check (unreachable, changed, both changed, offer), no sync while playing. `WebDavClientTest` replays the shared `fixtures/*.http` request shapes (percent-encoded names such as `Game%20%5B1a2b3c4d%5D.srm`) against a local fake. `MiniHttpTest` covers chunked/length bodies, caps, timeouts and refusal of http and bad hostnames. `RedactTest` covers the layers. `test_save_server.py` covers every method and status including a concurrent race with exactly one winner.

### 3.9 Dead ends and decisions

- `HttpURLConnection` for WebDAV: rejects `PROPFIND`, `MKCOL`, `COPY`; replaced by `MiniHttp`.
- Mtime-only conflict resolution: rejected (clock skew, copied files); kept only as a tie-break after the three-way compare.
- Propagating deletes: rejected outright; neither client nor server can delete.
- Cleartext `http://` over the tailnet (traffic is already WireGuard-encrypted): left **off**. `res/xml/ra_network_security_config.xml` still forbids cleartext except loopback and `MiniHttp` refuses it too. A `ts.net` exception needs Andrew's explicit yes; it is not enabled.
- A per-save `_slot.json` at the server root (earlier plan): replaced by `_devices/<device>.json`.
- Syncing backups: out of scope. States: only the eject/resume state, since 3.0.18 (section 5).

### 3.10 Known limits

- **rclone ETag/precondition behaviour is unverified.** No Docker daemon was available where this was written. Whether the pinned rclone honours `--etag-hash sha256`, `If-Match`, `If-None-Match: *` and `Overwrite: F` is unchecked. *Intended 3.0.17 behaviour:* the client probes the server on first use (does it return a content-hash ETag? does a conditional PUT fail with 412?) and, if rclone ignores preconditions, falls back to **new-files-only** uploads (create-only; an existing cloud file is never replaced blind, the player is asked instead). The Python server gives the strict guarantee.
- **Upload time vs local mtime.** The cloud copy's time is when it was uploaded; the local time is the file's mtime. Used only when both sides changed and a base exists; anything ambiguous (equal or zero mtimes, unchecked launch) asks.
- **Shared GBA saves** (mGBA and gpSP with Share Core Saves) follow the game's own core folder; not specially merged across cores.
- **mtime precision.** SAF providers vary (some report 0; ms vs s). A zero mtime means "unknown" and leads to ASK, never to an automatic win.
- A game with the same core and save stem as another shares a cloud file name (first wins), as for Export.
- Saves over 2 MiB, and empty saves, are skipped. `.m3u` sets use the ROM stem.
- `_versions/` on the server grows; prune by hand.
- Nothing is verified on a device; Kotlin is uncompiled locally.

---

## 4. Setup and device checklist

### 4.1 Server on your PC (Docker)

In `tools/save-server/` (also at `E:\Projects\slot-for-kpa\tooling\save-server\` once delivered):
1. Make the login file. Offline: `python3 save_server.py --make-htpasswd andrew > config/htpasswd`. If the pinned rclone rejects `{SHA}` lines, use bcrypt: `docker run --rm httpd:2 htpasswd -nbB andrew 'password' > config/htpasswd`.
2. `mkdir data`, then `docker compose up -d`. Logs: `docker compose logs -f`. The container listens on `127.0.0.1:8080` only.
3. Check the ETag is a content hash: `curl -si -u andrew:pass -X PROPFIND -H 'Depth: 0' http://127.0.0.1:8080/` and look for a hash-like `getetag` on any file. If rclone rejects `--etag-hash sha256`, see the server README.
4. No Docker? `start-save-server.bat` (desktop shortcut from `make-desktop-shortcut.ps1`) runs `save_server.py` with the same data layout.

### 4.2 HTTPS with `tailscale serve`

`tailscale serve --bg --https=443 http://127.0.0.1:8080`, then `tailscale serve status`. The address for slot. is `https://<pc>.<tailnet>.ts.net/` (your PC's MagicDNS name; `tailscale status`). The handheld must be on the same tailnet. HTTPS needs HTTPS certificates enabled for the tailnet in the Tailscale admin console.

**Plain `http://` is refused**: slot. says "Plain http:// is not allowed: slot. only talks to a save server over https." and shows the `tailscale serve` hint. Only an address that is the device itself (loopback) may be `http://`. Cleartext for `ts.net` stays off until you say yes.

### 4.3 Moving to Unraid later

Stop the container. Copy `data/` and `config/` to the Unraid share (for example `/mnt/user/appdata/slot-saves/`), put the same `docker-compose.yml` beside them (Compose Manager plugin, or create the container with the same image, command and volumes), and run `tailscale serve` on Unraid. If the machine name changes, so does the address: enter the new one in slot. (this counts as a new server, see the checklist). If you keep the MagicDNS name by moving the Tailscale node name, nothing changes on the devices. The data folder is the whole state. If the data goes between rclone and `save_server.py` ETag formats differ, so every file looks changed once: the next sync compares content hashes, records bases, and loses nothing.

### 4.4 Device checklist (Andrew)

Use a handheld with a few games that have real saves, and ideally a second device or a second install.
1. **Connect.** Settings > Library > Cloud Saves > SERVER AND LOGIN: address `https://<pc>.<tailnet>.ts.net/`, user, password, device name (unique per device). Try an `http://` address once: it must be refused with the tailscale hint. TEST CONNECTION should say it works.
2. **First sync plan.** Turn SYNC on, then SYNC NOW. Expect a plan dialog first ("N saves on the server match games in your library..."), nothing written yet. Confirm. Check `data/slot-saves/<Core>/` on the PC has your `.srm` files.
3. **Conflict dialog.** On device A and B (or A plus an edited copy on the server) change the same game's save without syncing in between, then sync both. If a base exists the newer one wins and a toast names `_versions`/`_replaced`. For a never-synced file that differs on both sides expect the **Keep cloud / Keep this device / Keep both** dialog; try KEEP BOTH and check the loser is in `_versions/` on the server and `_replaced/` on the device.
4. **Launch check with the server down.** Stop the container (or leave the tailnet). Start a game: it must start within about 2 seconds with "Cloud saves not checked". Then turn WAIT FOR CLOUD CHECK on and repeat: same, never longer. Save something, bring the server back, sync: expect a question rather than a silent overwrite.
5. **Pull before launch.** With WAIT ON, change a save on device B, sync it, start the game on A: it should download the newer save first (a `cloud` backup appears in Save Backups), then load it without the "folder save changed" question.
6. **Exit push.** Play, save, eject; within a few seconds the server file's modified time and ETag change. Status line shows the sync.
7. **Switching server clears baselines.** Change the server address or user: expect "New server or user: the first sync shows its plan first.", the password prompt (*intended 3.0.17 behaviour:* you must retype the password when the server or user changes, an empty field no longer keeps the old one), and a fresh first-sync plan on the next SYNC NOW.
8. **Password retype and redaction.** Enter a wrong password: status "the server refused the user or password". Export the debug log: it must not contain the password or an `Authorization` value.
9. **Not while playing.** SYNC NOW during a game: "Save and Eject first, then sync."

10. **States: hand-over (3.0.18).** SYNC SAVE STATES on (OPTIONS) on both devices. On device A play a game, Save and Eject. Within a few seconds `data/slot-saves/_states/<Core>/<stem>.state.auto` and `.state.auto.meta` appear on the PC (the save upload is not delayed by it). On device B open slot. (or SYNC NOW): the save and the state come down; starting the game resumes at A's exact moment. Check Save Backups on B has a `cloud` backup of B's old save.
11. **States: undo.** On B, Cloud Saves > OPTIONS shows UNDO CLOUD STATE (game). Tap it, start the game: it resumes from B's previous moment.
12. **States: pairing.** Make the saves differ (play on B without syncing, then pick KEEP THIS DEVICE in the save conflict). The cloud state must NOT be taken on B (the game resumes from B's own state or starts from its save); the status line counts it as left alone.
13. **States: launch offer.** WAIT FOR CLOUD CHECK on; eject on A, then on B start the game without syncing first: expect NEWER SAVE STATE with USE CLOUD STATE / KEEP THIS DEVICE'S, the question coming within the usual 2 s. With the server down the game starts within 2 s as before.
14. **States: big one.** A PlayStation game (about 1-2.5 MB compressed state) goes up and down; the debug log shows no out-of-memory and the transfer lines.
15. **States: failed load.** Hard to force on purpose (needs a state from a different core build); if it happens, expect the toast "The cloud save state didn't load here..." and PUT IT BACK at the eject. The save must be unchanged.

Report failures with the toast text and the debug log lines tagged for cloud saves.

---

## 5. Save states (3.0.18)

Full write-up at three levels, with exact files and code paths: `docs/cloud-states.md`. In short:

**Plain.** With SYNC SAVE STATES on (Cloud Saves > OPTIONS, on by default), the snapshot slot. makes when you Save and Eject also goes to your server, after the save and in the background, and your other device picks it up with the save so the game resumes at the same moment. A snapshot is only used with the save it was made with, on the same emulator, for the same game; a newer snapshot on the device is never replaced; the one replaced is kept and UNDO CLOUD STATE puts it back; a snapshot that does not load leaves the game starting from its save, untouched.

**Engineer.** A separate engine (`CloudStates`: own lock, thread, index, 64 MiB cap, 10 min transfer budget, streaming HTTP) syncs `<states folder>/<Core>/<stem>.state.auto` with `slot-saves/_states/<Core>/<stem>.state.auto` plus a `.meta` sidecar naming the state's hash, its ETag, when it was made, and the hash of the save it goes with. Three-way with a base; both changed: newer "made" time wins; pairing guards every pull and push; no `_versions/` (the save is versioned and is the source of truth), conditional PUTs, no delete. A one-shot marker tells the launch import to resume a cloud state that came with a just-restored save. MANUAL mode: automatic entry points take `automatic = true` and do nothing.

**Deep.** See `docs/cloud-states.md` section 3 (layout, sidecar format, decision table, index records, marker verdicts in `importBeforeLaunch`, the native `"state"` exit flag and `resume-failed.once` note, threads, tests).
