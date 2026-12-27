# Cloud Saves: WebDAV sync over your tailnet (slot AJ 3.0.17, task G; Sync Mode, personal preset, status icon, save states and safeguards 3.0.18)

Three levels in one file, as the project rule asks: (1) plain language for someone who just plays games, (2) for software engineers who do not know ROM hacking, (3) deep technical. Andrew's decisions are in `docs/saves-decisions.md`; the plan is `docs/plan-saves-3.0.17.md`; the save safety nets this builds on are in `docs/saves-export-backups.md`; the server is `tools/save-server/README.md`. Where the plan and the code differ, the code (and this file) is right.

Status: **not verified on device.** The Kotlin is never compiled where it was written; CI compiles it and runs the JVM tests. The device checklist is at the end (section 4).

**Changed in 3.1.0-test13: [turnkey-sync.md](turnkey-sync.md)** describes automatic runs at start, return and network change, the new launch pages, the cloud icon and the notification. Where an older section here differs, that page wins.

**3.0.18 changes** (Sync Mode, personal preset): the sections below describe the 3.0.17 behaviour as **AUTOMATIC** mode; section 1.1 (plain), 2.1 (engineer) and 3.11 (deep) say what MANUAL and the preset change, and section 4.5 has the extra checklist. **Safeguards** (3.0.18, G1-G6: shrink guard, RESTORE PREVIOUS, verify after upload, clock check, per-game pause, server size warning) are in section 6 at all three levels, with their checklist in 4.7.

**ROM Sync** reuses this server address and account to sync your ROM library as well (`/slot-roms/` beside `/slot-saves/`). See [rom-sync.md](rom-sync.md). The server needs `romsync_common.py` copied next to `save_server.py`.

---

## 1. Plain-language overview

**What it is for.** Your game progress (the "save") lives in files on the handheld. Cloud Saves keeps a second copy on **your own computer** (later your Unraid box), so a second device, a new phone, or a reinstall can get the saves back. Nothing goes to a company's cloud. The server runs at home and only your devices on Tailscale can reach it.

**What it does, in order:**
- When you **eject a game**, slot. uploads that game's save in the background.
- When slot. **starts, comes back or gets a network** (AUTOMATIC), it fetches newer saves. When you **start a game**, it also takes a quick look (up to 10 seconds by default; OPTIONS > LAUNCH CHECK WAIT sets 2, 5, 10 or 20 s). If the server cannot be reached and something is at stake, a page asks; otherwise the game starts with a notice.
- **Sync Now** (Library > Saves > Cloud Saves) does the same for every game in your library.
- **Sync Now on the MENU** (second row) does the same and then checks ROMs, and ends with one line about both. It starts no ROM download that Wi-Fi Only, Only While Charging or Pause would hold back, and turns no system on. **X** cancels: parts that have not started are skipped, transfers that were already running go on, and nothing is deleted or rolled back.
- It **never deletes** anything, on either side. If a save is missing on one side it is copied across, not removed on the other.
- It does not fetch anything into a game that is running. It does send when the handheld sleeps in a game.

**If two devices changed the same game.** Since 3.0.20 slot. always **asks you** (until 3.0.19 the newer save won by itself; see section 9), and whichever copy loses is kept: in the server's `_versions` folder, or in `_replaced` on the device. The choices are **Keep cloud**, **Keep this device**, or **Keep both** (you then say which becomes the current one; the other is kept as an old version on both sides).

**First sync.** The first time, slot. shows a plan before it touches anything: "N saves on the server match games in your library. Restore N file(s) that are only on the server?" You confirm, then it runs.

**Library > Saves > Cloud Saves.** Server address, user, password, device name, Sync Mode (Off / Manual / Automatic, see 1.1), Wait for cloud check (on by default since 3.1.0-test13: with it off the launch never waits, the check runs in the background and a newer cloud save is offered at the *next* launch), Start Tailscale, Test Connection, Sync Now, and a status line.

**Safety rules you can rely on.**
- Only `https://` addresses work (the address `tailscale serve` gives your PC). A plain `http://` address is refused, except one that points at the device itself.
- Your password is kept in a private file, never in settings backups, exports or the debug log.
- Switching to a different server or user starts over with a fresh first-sync plan (the old "last synced" memory belongs to the old server), and you retype the password.
- Saves bigger than 2 MiB are skipped, as everywhere else in slot.

### 1.1 Sync Mode (3.0.18): Manual or Automatic

Library > Saves > Cloud Saves > OPTIONS > **SYNC MODE** is one row that cycles **OFF, MANUAL, AUTOMATIC**.
- **MANUAL.** slot. talks to the server when you press **SYNC NOW** or **TEST CONNECTION**, when you answer a **CHOOSE SAVES** question, when a game has just been downloaded (to get its save) and when you start a game that has no save here. It does not check the cloud before other launches, upload when you eject or sync by itself.
- **AUTOMATIC (the default for a new setup).** Runs by itself at start, return and network change, checks before a launch, uploads when you eject or sleep.
- **OFF.** Nothing at all, not even SYNC NOW.
- **A safety difference in MANUAL.** Because nothing checks the cloud when you start a game, slot. cannot know whether another device changed the save while you played. So if **both** this device and the cloud changed a game's save since the last sync, MANUAL always **asks** (Keep cloud / Keep this device / Keep both) and never lets the newer time decide. A change on only one side still syncs by itself when you press SYNC NOW.
- Upgrading: a stored mode is never changed. An install on Manual with a server set is asked once, **KEEP SAVES IN SYNC?**

### 1.3 The cloud icon in the status bar (3.0.18)

*Since 3.1.0-test13 the check means "nothing is owed", a plain cloud means something is not sent, and the slash shows as soon as the network is lost. Full order: [turnkey-sync.md](turnkey-sync.md) 3.5.*

When sync mode is MANUAL or AUTOMATIC and a server is set, a small cloud shows in slot.'s status bar (the row with the clock, Wi-Fi and Bluetooth), left of the Wi-Fi icon. It tells you what the last sync did, so you do not have to open Cloud Saves to find out.
- **Cloud with dots filling in:** a sync is running (SYNC NOW, an upload after eject, the background sync). A very quick sync still shows this for about a second.
- **Cloud with a check:** the last sync finished with no problems. It stays until the next sync or until you close the app.
- **Cloud with a cross (3.0.21):** the server answered but refused the login, or some files failed. It stays until a later sync works.
- **Cloud with a slash (3.0.21):** the server could not be reached at all (no answer, timeout, failed secure connection). It stays until a later sync works, so a slash after you came home means "your saves are not safely in the cloud yet". Before 3.0.21 both cases were the slash; see [cloud-unreachable-icon.md](cloud-unreachable-icon.md).
- **Cloud with an exclamation mark:** the sync worked but some saves are waiting for your choice (Library > Saves > Cloud Saves > CHOOSE SAVES). It goes away when you have chosen for all of them.
- **No cloud:** sync mode is OFF, no server is set, or nothing has synced since the app started.
- Save states (section 5) count too: dots while a state goes up or down, a cross (or the slashed cloud when the server could not be reached) if one failed.
The icon is only a status light: you cannot press it. It also needs the status bar itself to be on (Settings > Status Bar).

### 1.2 Personal build preset

A personal build (never published) can ship with the server address and user already filled in, so you only type the password. See "Personal build preset" in section 3.11.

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
- **Launch must never block.** The launch check has a hard time budget (10 s by default since 3.0.21, 2 s before; *intended 3.0.17 behaviour*: one single deadline for the whole check, connect, TLS and reads together, not 2 s per step). Failure or timeout means "launch anyway", and the game is *marked*: if you then play and save, the next sync **asks** instead of letting a newer timestamp overwrite a cloud save you never saw.
- **Offline-first and quiet.** Failures are silent apart from the status line and, for the launch check, one "Cloud saves not checked" toast. Sync does not run while a game runs. The exit upload goes to a background executor and swallows its errors.
- **Credentials.** Kept in the private SharedPreferences file `slot-cloud` (not the JSON settings that get backed up to the save folder, not Export). A redactor strips the password, `Authorization:` headers and `user:pass@` URLs from every log line.
- **Trade-offs.**
  - The cloud copy's "time" is the upload time the server records, not when the save was made on the device. Until 3.0.19 "both changed, newest wins" compared it with a local file time; since 3.0.20 times are only shown on the question, never used to pick.
  - One shared GBA save (Share Core Saves) is keyed by the game's own core folder; it is not specially merged.
  - Two devices need distinct device names so `_versions/` entries are attributable.
  - Server-side `_versions/` is never pruned automatically.

### 2.1 Sync Mode (3.0.18)

A tri-state setting replaces the boolean toggle: `OFF` (no network at all), `MANUAL` (request/response only: every network action starts from a user tap) and `AUTOMATIC` (also event-driven: launch hook, exit hook, post-scan job). It is the difference between a sync *tool* and a sync *daemon*. The reason for the conflict rule: the three-way merge normally trusts a "newest wins" tie-break only because the launch hook has just compared against the server. In MANUAL there is no such hook, so every play session is, in effect, the existing "launched unchecked" case, and that case already means "ask, never auto-pick". MANUAL therefore reuses it for all games rather than adding a new rule. Cost: more questions when two devices diverge; benefit: no silent overwrite of a save the player never saw.

### 2.2 The cloud status icon (3.0.18)

A small state machine (`CloudStatusMachine`) is the single source of truth: the sync code writes to it on the network thread, the status bar reads it every 100 ms on the UI thread, much like a progress property observed by a view. It holds three facts: how many syncs are running, the last result (none, done, error) and how many conflicts wait. The icon is derived from them: running gives SYNCING, otherwise an error shows ERROR (3.0.21: or UNREACHABLE when the last failure was a network one), otherwise waiting conflicts show ATTENTION, otherwise DONE. A result is kept until the next sync replaces it, because a status light that fades hides exactly the failure you want to notice; an error is only replaced by a later success. Trade-off: no background reachability probe, so the icon says "the last attempt failed", not "the server is down now". In MANUAL mode that is the only honest answer, since nothing is allowed to talk to the server on its own.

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
slot-saves/_logs/<device>/{status.json,slot-log.txt,slot-log.1.txt}  debug report a PC asked for (3.3.0, docs/debug-log.md)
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
| both differ from B (3.0.20 D: ALWAYS, whatever the times say) | ASK | reason `CONCURRENT` / `UNCHECKED` / `MANUAL_MODE` / `CLOCK_SKEW` / `CHANGED_BOTH`; never auto-picked |
| ~~both differ, newer mtime wins (LOCAL_WINS / REMOTE_WINS)~~ | removed in 3.0.20 | the enum values stay, `CloudDecide` no longer returns them |
| any PULL / PUSH whose new copy is much smaller than the one it replaces (3.0.18, G1) | ASK (`SHRINKS`) | see 6.3 |
| any PULL / PUSH whose new copy looks blank and the old one does not (3.0.20 B) | ASK (`BLANK`) | see 9.3 |
| any PULL / PUSH of the main `.srm` that changes its size, old >= 16 bytes (3.0.20 C) | ASK (`SIZE_CHANGED`) | see 9.3 |
| PUSH / PUSH_NEW (with a base) / ASK while the game carries the FRESH_START mark (3.0.20 A) | ASK (`FRESH_START`) | see 9.3 |

Execution details: uploads are skipped in the launch check (they wait for the game's exit). A `412` on upload marks the file *raced*: the game is re-planned once; a second race leaves it for the next sync ("changed on the server during the sync"). A `409` on `PUT` creates the core folder (`mkdirs`) and retries once. If the server sends no ETag for an existing file, the file is not replaced ("the server sent no ETag"). Downloads go through `SaveRestore` (backup reason `cloud`, write `.srm` first then extras, adopt marker, `restoreDone`), so a pulled save is adopted at the next launch without the "folder changed" question. After a successful upload the base is the local sha and the response ETag (or a `stat` if absent). Remote saves in synced core folders that match no library game are counted and left alone. `refreshCloudFlags` runs one `PROPFIND` depth 1 per core folder after a library scan to set the "has cloud save" flags.

Resolutions (`resolve`): `KeepCloud` replaces this device's (backed up, reason `cloud`); `KeepDevice` replaces the cloud's (kept in `_versions/`); `KeepBoth(winner)` makes `winner` current on both sides and keeps the loser on both: `_versions/` on the server and `_replaced/` locally. If either side changed since the question was asked the result is `Stale` and the next sync asks again.

First sync: while no SaveIndex entry has a `cloudBaseSha`, `syncAll` returns `NeedsFirstSyncConfirmation(FirstSyncPlan)` with `restore` (server only), `upload` (device only), `same`, `conflicts`, `remoteWithoutGame`. Nothing is written until the player confirms. Exit pushes return `NotStarted` until then. Launch checks `Proceed` during first sync.

### 3.4 Launch check

*3.1.0-test13: the launch flow gained the pages in [turnkey-sync.md](turnkey-sync.md) 3.3 to 3.6, Wait for Cloud Check defaults to ON, a missing save is asked about in MANUAL too, and the save lock wait is 50 % of the budget (15 % before). Save states no longer share the budget (ST5).*


`launchCheck(game, waitForCloud)` is for a game that **has** a local save (a game with none goes through `LaunchRestore`, where the cloud is the last `SaveSource`; precedence local, mirror, backup, cloud). Runs on `gameLoader` after `SaveUi.restoreOnLaunch`, before the normal import. `LocalIo` is re-entrant so it does not deadlock on that thread.
- **Wait ON:** one `PROPFIND` depth 0 within the LAUNCH CHECK WAIT (3.0.20 G: 2/5/10/20 s, 10 s default since 3.0.21; was the fixed `DavTimeouts.LAUNCH_CHECK`). Remote unchanged vs base: proceed. Remote changed and local equals base: sync that one game now (download; `Pulled`). Both changed: proceed, mark stale (next sync asks). Unreachable or lock not obtained: `NotChecked`, mark stale if there was a base. *Intended 3.0.17 behaviour:* one 2 s deadline for the whole check including the lock wait and the download, rather than separate budgets.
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

### 3.11 Sync Mode and the personal preset (3.0.18)

**Mode.** `SyncMode { OFF, MANUAL, AUTOMATIC }` in `CloudPrefs.kt`, stored as `syncMode` in the private `slot-cloud` file. Migration in the `mode` getter: no `syncMode` and a boolean `enabled` present (3.0.17) gives AUTOMATIC if true, OFF if false; neither present gives MANUAL. Writing `mode` removes the old `enabled` key. Derived: `enabled = mode != OFF`, `automatic = mode == AUTOMATIC`, `configured = enabled && url && user` (SYNC NOW, TEST CONNECTION, the engine, conflict dialogs), `autoConfigured = automatic && configured`. `exportableSettings()` now emits `syncMode` instead of `enabled`.

Gated on `autoConfigured` in `CloudUi`: `beforeLaunch` (launch check, restore-from-cloud offers, background check), `onGameExited` and the `CloudEvents` enabled callback (exit push), `afterLibraryScan` (refresh flags and background sync). Gated on `configured` only: `engine()`, `syncNow`, `testConnection`, conflict flows. The `SYNC NOW` toast for OFF is "Sync mode is OFF: choose MANUAL or AUTOMATIC (OPTIONS)." `CloudUiText.page` shows "Sync OFF." / "Sync MANUAL (only SYNC NOW)." / "Sync AUTOMATIC, wait for cloud check ON|OFF."; the wait row is only meaningful in AUTOMATIC.

**Conflicts in MANUAL.** `CloudSync` takes `manualMode: () -> Boolean` (CloudUi passes `{ !prefs.automatic }`, read each plan so a mode change applies at once). `buildPlan` passes `launchedUnchecked = stale || manualMode()` to `CloudDecide.decide`, so both-changed with a base always gives `ASK`. The conflict reason is `MANUAL_MODE` (3.0.18 review fix; worded "Sync mode is Manual: choose which to keep.", never the "times cannot say" text of `CHANGED_BOTH`) unless the game also has a real stale mark (`UNCHECKED`) or was never synced (`NEVER_SYNCED`). `marks` are not set in MANUAL (no launch check is attempted), which is why the rule is applied at decision time, not by marking. Tests: `CloudSyncTest.manualModeAlwaysAsks...`, `manualModeStillPushesAndPullsOneSidedChanges`, `CloudPrefsTest` (migration, derived flags, preset), `CloudUiLogicTest.syncModeTexts`.

**Personal build preset.** `assets/personal/cloud.json`: `{"url": "https://pc.example.ts.net", "user": "andrew", "deviceName": "Thor", "password": "..."}` (`deviceName` and `password` optional; `password` is for a personal APK that is never published, because anyone with the APK can read it; `CloudPreset.toString` hides it, `applyPreset` stores it in the private prefs and refreshes the log redactor). `CloudPreset.parse` (pure, `CloudPreset.kt`) returns null for non-JSON, a missing url or user, or an address that fails `WebDavClient.checkUrl` (https only; http only to loopback; no userinfo). `CloudUi.init` calls `prefs.applyPreset(...)` while `presetApplied` is false: it fills url, user and device name only if the address is still empty, and sets `presetApplied` in the private prefs (also when the address was already set), so clearing the account later is not re-filled. No asset (the GitHub build) is a no-op and does not set the flag. Nothing sensitive is logged ("personal preset applied" only). Build recipe: `tools/fork-dev/personal-apk/make-personal-apk.sh` takes an optional fourth argument or `PERSONAL_CLOUD_JSON`, default `E:\Projects\slot-for-kpa\personal\cloud.json` (`/mnt/e/Projects/slot-for-kpa/personal/cloud.json` under WSL) if that file exists, validates it (https; a password key is allowed and noted) and adds it as `assets/personal/cloud.json` before aligning and signing. The file is never committed (`personal/` is gitignored; the repo holds only example values).

### 3.12 Status bar cloud icon (3.0.18)

**Files.** `saves/cloud/CloudStatus.kt` (pure; `CloudIndicator { HIDDEN, SYNCING, DONE, ERROR, UNREACHABLE, ATTENTION }`, `CloudStatusMachine`, `CloudStatusHub`), `SlotStatusIndicators.kt` (glyphs and drawing), small hooks in `CloudUi.kt` and `CloudEvents` (end of `CloudSync.kt`). Tests: `CloudStatusTest` (30 cases, injected clock; 3.0.21 added the unreachable ones) and one end-to-end case in `CloudSyncTest` (`theRealOutcomesGiveTheRightIcon`). There is no Rust change: the shelf's Wi-Fi, Bluetooth and app icons are Android views (`StatusGlyph`, vector paths on a 24 grid) laid out over the GL surface, not drawn by `slot-ui`, so the cloud icon follows that path. The Thor has no separate lower-screen status bar in this code.

**Machine.** `begin()` (running++, remember start), `finish(outcome, pending)`, `abort()`, `tracked(pending, block)`, `checkFailed()`, `succeeded()`, `setPending(n)`, `reset()`, `indicator(enabled)`. `finish` maps `SyncOutcome`: `Done` with an empty `report.errors` is DONE, with errors ERROR; `Unreachable(failure)` is UNREACHABLE for `DavFailure.Network` and `DavFailure.Tls` (3.0.21: no answer) and ERROR for the rest (Unauthorized, Forbidden, ServerError, Protocol, Refused: the server answered and refused; the toast and the Cloud Saves status line give the detail); `checkFailed(why: NotCheckedWhy)` gives UNREACHABLE only for `NotCheckedWhy.UNREACHABLE`, `checkFailed(failure)` follows the same Network/Tls rule, the old `checkFailed()` stays ERROR; `NeedsFirstSyncConfirmation`, `GameRunning`, `AlreadyRunning`, `NotStarted` are not results and only end the running state. `tracked` also turns an exception into ERROR and rethrows. SYNCING lasts while `running > 0` and until `start + MIN_SYNCING_MS` (1200 ms), so a 50 ms sync is visible. `indicator(false)` is HIDDEN but the state is kept, so switching OFF then MANUAL again shows the old result. `ATTENTION` needs a good result and `pending > 0`; ERROR and UNREACHABLE are never hidden by pending conflicts and replace each other (the latest failure wins) until a success. Priority: SYNCING > UNREACHABLE/ERROR > ATTENTION > DONE.

**Where it is driven.** `CloudUi.syncAll` (SYNC NOW, first sync, background sync after a scan) wraps `e.sync.syncAll` in `tracked`, passing `sync.pendingConflicts().size`. `CloudEvents` (exit push, AUTOMATIC only) wraps `syncGame` the same way (new optional `status` parameter, default null so the existing tests are unchanged). `beforeLaunch` (AUTOMATIC only): `CloudMissingSave.Result.Unreachable` and `LaunchCheck.NotChecked` call `checkFailed()` (3.0.21: the machine also has `checkFailed(why)` and `checkFailed(failure)`; the two call sites in `CloudUi.kt` still use the argument-less one, i.e. ERROR, until they are switched, see cloud-unreachable-icon.md), `LaunchCheck.Pulled` calls `succeeded()`; `Proceed` changes nothing because it does not prove the server answered. `resolve` calls `setPending`. `engine()` calls `reset()` when the server or login changed. `CloudUi.init` sets `CloudStatusHub.enabled = { prefs.configured }` (mode is not OFF, URL and user set), read on every status refresh (a SharedPreferences map lookup, no IO).

**Drawing.** One `StatusGlyph` (`cloud`) first in the right-hand group (before Wi-Fi), same 20 px square, stroke weight and shadow as its neighbours, white (black on a light bar like the others). Feather's cloud outline `M18 10h-1.26A8 8 0 1 0 9 20h9a5 5 0 0 0 0-10z` plus one mark: `CLOUD_SYNCING` three dots with minimum levels 1, 2, 3 (the existing Wi-Fi level mechanism: unlit parts drawn at 15%), the pulse sets `level = (elapsed / 250) % 4`; `CLOUD_DONE` a check; `CLOUD_ERROR` a cross inside the cloud (3.0.21; it was the slash `M3 3L21 21`); `CLOUD_UNREACHABLE` (3.0.21) Feather's cloud-off outline with the slash `M1 1L23 23`; `CLOUD_ATTENTION` an exclamation mark. `StatusGlyph.glyph` became a settable property that invalidates. The group takes one more 20 + 5 px at the right; at the narrowest canvas (551 wide, 12 px edges) the clock, the app icons on the left and Wi-Fi, Bluetooth and battery on the right still leave room, but this was checked by arithmetic only.

**Save states.** `CloudStatesUi` wraps its `syncAll` (after a save sync) and `pushAfterExit` (eject) in `CloudStatusMachine.trackedPart(failed = errors not empty, skipped = notRun != null)`: SYNCING while it runs; errors give ERROR (but never turn UNREACHABLE into ERROR, 3.0.21: the save sync before it failed to connect, so the part failed for the same reason); skipped changes nothing (plain `abort`); a clean run only ends the running state and turns NONE into DONE, never ERROR or UNREACHABLE into DONE (a state part is a follow-up of a save sync and must not hide that sync's failure). The launch check and the background prefetch are not tracked (they report no errors). Tests: five `CloudStatusTest` cases.

**Not covered.** TEST CONNECTION does not change the icon (it is not a sync). The icon does not appear when the whole status bar is switched off. The machine lives in memory: after an app restart nothing shows until the next sync, and waiting conflicts (also in memory) are forgotten.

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
1. **Connect.** Library > Saves > Cloud Saves > SERVER AND LOGIN: address `https://<pc>.<tailnet>.ts.net/`, user, password, device name (unique per device). Try an `http://` address once: it must be refused with the tailscale hint. TEST CONNECTION should say it works.
2. **First sync plan.** Leave SYNC MODE on MANUAL (or AUTOMATIC), then SYNC NOW. Expect a plan dialog first ("N saves on the server match games in your library..."), nothing written yet. Confirm. Check `data/slot-saves/<Core>/` on the PC has your `.srm` files.
3. **Conflict dialog.** On device A and B (or A plus an edited copy on the server) change the same game's save without syncing in between, then sync both. If a base exists the newer one wins and a toast names `_versions`/`_replaced`. For a never-synced file that differs on both sides expect the **Keep cloud / Keep this device / Keep both** dialog; try KEEP BOTH and check the loser is in `_versions/` on the server and `_replaced/` on the device.
4. **Launch check with the server down.** Stop the container (or leave the tailnet). Start a game: it must start within the LAUNCH CHECK WAIT (10 s by default) with "Cloud saves not checked". Then turn WAIT FOR CLOUD CHECK on and repeat: same, never longer. Save something, bring the server back, sync: expect a question rather than a silent overwrite.
5. **Pull before launch.** With WAIT ON, change a save on device B, sync it, start the game on A: it should download the newer save first (a `cloud` backup appears in Save Backups), then load it without the "folder save changed" question.
6. **Exit push.** Play, save, eject; within a few seconds the server file's modified time and ETag change. Status line shows the sync.
7. **Switching server clears baselines.** Change the server address or user: expect "New server or user: the first sync shows its plan first.", the password prompt (*intended 3.0.17 behaviour:* you must retype the password when the server or user changes, an empty field no longer keeps the old one), and a fresh first-sync plan on the next SYNC NOW.
8. **Password retype and redaction.** Enter a wrong password: status "the server refused the user or password". Export the debug log: it must not contain the password or an `Authorization` value.
9. **Not while playing.** SYNC NOW during a game: "Save and Eject first, then sync."

10. **States: hand-over (3.0.18).** SYNC SAVE STATES on (OPTIONS) on both devices. On device A play a game, Save and Eject. Within a few seconds `data/slot-saves/_states/<Core>/<stem>.state.auto` and `.state.auto.meta` appear on the PC (the save upload is not delayed by it). On device B open slot. (or SYNC NOW): the save and the state come down; starting the game resumes at A's exact moment. Check Save Backups on B has a `cloud` backup of B's old save.
11. **States: undo.** On B, Cloud Saves > OPTIONS shows UNDO CLOUD STATE (game). Tap it, start the game: it resumes from B's previous moment.
12. **States: pairing.** Make the saves differ (play on B without syncing, then pick KEEP THIS DEVICE in the save conflict). The cloud state must NOT be taken on B (the game resumes from B's own state or starts from its save); the status line counts it as left alone.
13. **States: newer at launch.** Eject on A, then start the game on B: it resumes at A's moment and says `Resuming from <A>`, with no question. More cases: section 10 of [onboarding/SPEC.md](onboarding/SPEC.md).
14. **States: big one.** A PlayStation game (about 1-2.5 MB compressed state) goes up and down; the debug log shows no out-of-memory and the transfer lines.
15. **States: failed load.** Hard to force on purpose (needs a state from a different core build); if it happens, expect the toast "The cloud save state didn't load here..." and PUT IT BACK at the eject. The save must be unchanged.

Report failures with the toast text and the debug log lines tagged for cloud saves.

### 4.5 Checklist for 3.0.18 (Sync Mode and preset)

1. **Default.** Fresh setup: OPTIONS shows SYNC MODE: AUTOMATIC (3.1.0-test13). Press the row to change it.
2. **MANUAL is quiet.** With MANUAL, start and eject a game that has a save here, with the server running: no upload and no check. A game with no save here may ask `NO SAVE FOUND`.
3. **MANUAL sync.** SYNC NOW uploads the changed save and downloads a changed cloud one. TEST CONNECTION works. First sync plan still appears first.
4. **MANUAL conflict.** Change the same game on two devices (the other device newer), SYNC NOW on this one: it asks (never auto newest-wins); KEEP BOTH keeps the loser in `_versions/`/`_replaced/`.
5. **OFF.** SYNC MODE OFF: SYNC NOW says Sync mode is OFF; nothing else talks to the server either.
6. **AUTOMATIC** behaves as in 4.4 (launch check, exit push, background sync).
6a. **States follow the mode.** SYNC SAVE STATES on. MANUAL: eject a game, nothing appears in `_states/` on the PC; SYNC NOW uploads the state and the toast reads "Cloud saves: ... Save states: uploaded 1, ..." (one message). OFF: nothing moves. AUTOMATIC: the state goes up a few seconds after the eject, as in 4.4 item 10.
7. **Upgrade.** Installing over a 3.0.17 install with Sync ON keeps AUTOMATIC; with Sync OFF keeps OFF.
8. **Personal preset (personal APK only).** First open of Cloud Saves shows the server and user already filled (and the password too if cloud.json had one); otherwise type it; TEST CONNECTION works. Clear the account, reopen: it stays empty. The published GitHub build shows an empty address.

### 4.7 Checklist for the safeguards (3.0.18, section 6)

1. **Shrink guard.** On the server, replace a game's `.srm` (say 32 KiB) with a tiny file (`echo x > Game.srm` in `data/slot-saves/<Core>/`, which `save_server.py` serves as is), then SYNC NOW: no download; CHOOSE SAVES shows "much smaller" with both sizes. KEEP THIS DEVICE puts the real save back on the server (the tiny one is kept in `_versions/`).
2. **RESTORE PREVIOUS (conflict).** In that question, RESTORE PREVIOUS: it says there is nothing to put back if the game never had a cloud download; otherwise it asks, then restores; Save Backups shows a `restore` backup of the save it replaced.
3. **RESTORE PREVIOUS (report).** Change a game on device B, sync it, SYNC NOW on A: a SYNC REPORT lists the game with RESTORE PREVIOUS: <game>. Use it: A has its old save back; the next SYNC NOW uploads it (B's copy is in `_versions/`).
4. **Verify after upload.** Normal uploads show no change. With rclone (Docker) the debug log shows one extra GET after each upload; with `save_server.py` none.
5. **Clock.** Set the handheld's clock 10 minutes off (automatic time off), TEST CONNECTION: a WARNING line about the clock; the Cloud Saves page shows it; SYNC NOW's message ends with "device clock off by 10 min". Change a game on both sides: it asks (reason: clock). Set the clock back, TEST CONNECTION: "Clock: matches the server.", the warning is gone after the next sync.
6. **Pause.** Save Backups of a game > CLOUD SYNC: ON -> PAUSED (toast). SYNC NOW: the message counts "1 paused"; in AUTOMATIC, eject that game: the server file does not change; start it with WAIT ON: no cloud check; its state is not uploaded either. Set it back to ON: the next SYNC NOW syncs it. The Cloud Saves page says "1 game paused (Save Backups)."
6a. **Review fixes.** (a) Clock 10 min off, TEST CONNECTION, force-stop slot., reopen, AUTOMATIC with WAIT ON: a game changed on both sides is not decided by time at launch or by the eject sync's state check (it asks / leaves states alone); fix the clock, SYNC NOW: the page warning is gone. (b) MANUAL, change a game on two devices, SYNC NOW: the question says "Sync mode is Manual: choose which to keep". (c) AUTOMATIC, eject a game and switch SYNC MODE to MANUAL within a second (or pause the game): the server file does not change. (d) Neo Geo (Geolith) game played on device A, ejected and synced; on device B with a different `.nv` (another play session), SYNC NOW: the state is left alone ("left alone"), the game boots from its own save; with the same `.srm`/`.nv`/`.mcr` it resumes A's state.
7. **Server size.** TEST CONNECTION shows "Server size: ... used, ... free." (`save_server.py`) or "... (counted from the listing)." (rclone). To see the warning, put a file over 1 GiB under `data/slot-saves/_versions/` and restart slot.: the first SYNC NOW gives one toast about pruning `_versions` and the page shows it.

### 4.6 Checklist for the status bar cloud icon (3.0.18)

1. **OFF / not set up.** SYNC MODE OFF, or no server address: no cloud icon in the status bar (Settings > Status Bar must be on).
2. **During SYNC NOW.** MANUAL, server running: press SYNC NOW. A cloud with three dots filling in appears left of the Wi-Fi icon for at least a second.
3. **After success.** It turns into a cloud with a check and stays there (leave the app on the shelf for a minute; go into a game and back: still there).
4. **Server off.** Stop the server, press SYNC NOW (or use AUTOMATIC and eject a game): the icon becomes the slashed cloud-off glyph (3.0.21) and stays. Start the server, SYNC NOW: dots, then the check.
5. **Wrong password.** A cross inside the cloud (3.0.21), not the slashed one; fixing the password and syncing clears it.
6. **Conflict.** Make a both-changed conflict, SYNC NOW, answer LATER: an exclamation mark cloud. Choose KEEP CLOUD for all of them: it becomes the check.
7. **AUTOMATIC.** Start a game with the server off: after "Cloud saves not checked" the icon is the slashed cloud-off glyph; with it on again, a successful eject push turns it to the check.
8. **Narrow screen.** On the Retroid Pocket Classic (551 wide) the icon fits with Wi-Fi and Bluetooth on and shows no overlap with the battery or the clock.
9. **Light theme.** On a light console bar the icon is black like its neighbours.
10. **States.** AUTOMATIC with SYNC SAVE STATES on: eject a PlayStation game; the dots stay while the state uploads, then the check. Stop the server and eject again: slashed cloud-off glyph.

---

## 5. Save states (3.0.18)

Full write-up at three levels, with exact files and code paths: `docs/cloud-states.md`. In short:

**Plain.** With SYNC SAVE STATES on (Cloud Saves > OPTIONS, on by default), the snapshot slot. makes when you Save and Eject also goes to your server, after the save and in the background, and your other device picks it up with the save so the game resumes at the same moment. A snapshot is only used with the save it was made with, on the same emulator, for the same game; a snapshot on the device is never replaced when both changed (since 3.0.20 you choose); the one replaced is kept and UNDO CLOUD STATE puts it back; a snapshot that does not load leaves the game starting from its save, untouched.

**Engineer.** A separate engine (`CloudStates`: own lock, thread, index, 64 MiB cap, 10 min transfer budget, streaming HTTP; it follows SYNC MODE and feeds the status icon and the SYNC NOW message) syncs `<states folder>/<Core>/<stem>.state.auto` with `slot-saves/_states/<Core>/<stem>.state.auto` plus a `.meta` sidecar naming the state's hash, its ETag, when it was made, and the hash of the save it goes with. Three-way with a base; both changed (3.0.20): both paired with this device's save asks, only one paired syncs that one, neither is left alone (UNDECIDED), never by time; pairing guards every pull and push; no `_versions/` (the save is versioned and is the source of truth), conditional PUTs, no delete. A one-shot marker tells the launch import to resume a cloud state that came with a just-restored save. MANUAL mode: automatic entry points take `automatic = true` and do nothing.

**Deep.** See `docs/cloud-states.md` section 3 (layout, sidecar format, decision table, index records, marker verdicts in `importBeforeLaunch`, the native `"state"` exit flag and `resume-failed.once` note, threads, tests).

---

## 6. Safeguards (3.0.18, G1-G6)

Approved by Andrew for 3.0.18 (2026-12-13). Two related safety nets already existed before these: nightly server snapshots (`tools/save-server/snapshot.py`, "G7") and UNDO CLOUD STATE ("G8", section 5). Status: **not verified on device**; the pure logic is unit-tested, the Android glue is compiled by CI only.

### 6.1 Plain language

- **A suspiciously small save never replaces a real one by itself (G1).** If a sync would replace a save with one that is much smaller (less than half the size of a save of 1 KiB or more, or anything under 16 bytes), slot. does not do it. It asks you instead, in CHOOSE SAVES, and shows both sizes: "the newer one is much smaller than the other (it may be cut short or blank)". This works both ways: uploads and downloads, and also when "newest wins" would otherwise decide. Save states have a gentler rule (their size changes a lot by itself): a state under 1 KiB never replaces a bigger one.
- **RESTORE PREVIOUS (G2).** Before slot. ever downloads a cloud save over yours, it backs yours up (a "cloud" backup in Save Backups). Now there is a quick button for it: **RESTORE PREVIOUS** in the CHOOSE SAVES question, and in the SYNC NOW report when a sync downloaded over a save on this device. It asks first, then puts your previous save back. The save you have at that moment is backed up first, so even this can be undone. Nothing is deleted. If cloud sync is on for that game, the next sync uploads the restored save (the cloud copy goes to `_versions/`).
- **Every upload is checked (G3).** After slot. uploads a save, it makes sure the server really has that exact save (with your own save server this costs nothing extra; with other servers it reads the file back once). If not, the sync reports an error and slot. does not mark the game as synced; nothing is removed anywhere. Save states are checked without downloading them again.
- **Clock check (G4).** Comparing times only works if the clocks agree (since 3.0.20 nothing is picked by time; the check still warns, and the times shown on the questions need it). slot. compares this device's clock with the server's at TEST CONNECTION and at the start of every sync. If they are more than 2 minutes apart, the Cloud Saves page and the SYNC NOW message warn you ("This device's clock is 10 min behind the server's: fix the date and time"), and until it is fixed, a save changed on both sides is never decided by time: saves ask. Since 3.0.20 save states are never decided by time either, clock or not: both changed and both going with this device's save asks.
- **Pause one game (G5).** Save Backups (shelf Select menu, then Y; or the pause menu) has a new row **CLOUD SYNC: ON / PAUSED**. Paused means slot. leaves that game completely alone: SYNC NOW, the launch check, the upload after eject, the background sync and save states all skip it, and the sync report counts it as "paused". Pausing never deletes or resets anything; turn it back ON and the next sync compares it as usual.
- **Server size warning (G6).** At TEST CONNECTION and once per session at the first sync, slot. asks the server how full it is. If it holds more than 1 GiB, has less than 500 MiB free, or less than 10% of its space free, you get one message and a line on the Cloud Saves page telling you to prune old copies in `slot-saves/_versions` by hand on the server or move its data folder to a bigger disk. (slot. never deletes anything on the server itself.)

### 6.2 Engineer level

- **G1 shrink guard** is an invariant on the *transition*, not on either copy: the three-way merge decides *which* copy is newer, and the guard vetoes a decision that would replace substantial data by much less of it. It turns the action into the existing ASK path with a new `ConflictReason.SHRINKS`, so the player sees the usual Keep cloud / Keep this device / Keep both question, with both sizes. The rule is a pure function with named thresholds (`ShrinkGuard`). It needs both sizes: when a listing lacks a size, one GET fills it in; a download whose size changed after the listing is re-checked after the GET. Trade-off: a legitimate big shrink (a game that compacts its save, a deliberate new game) needs one tap.
- **G2 RESTORE PREVIOUS** reuses the "cloud" backup every download already takes (it is the same bytes `_replaced/` keeps for a REMOTE_WINS). It picks the newest such backup whose main save differs from the current one and restores it through `SaveRestore`, the same path as Save Backups > RESTORE (back up current first, write, adopt marker). It never deletes. It is local only: the cloud copy is not touched, and the normal three-way merge then sees "only this device changed" and uploads it (with the cloud copy kept in `_versions/`).
- **G3 verify after upload** is "read your writes": the PUT's 2xx says the server accepted bytes, not that it stored the right ones (proxy bugs, a full disk on a sloppy server, a concurrent writer). With `save_server.py` the ETag *is* `"sha256-<hex>"` of the stored file, so comparing it with the local hash is free; with opaque ETags (rclone) one GET (capped at 2 MiB) and a byte compare. Only a verified upload records the base (the "last synced" hash); a failed check leaves the base as it was, so the next sync re-compares instead of trusting the upload. For states (up to 64 MiB) the check is one PROPFIND of the file (size, ETag unchanged since the PUT, sha when the ETag carries one) and a read-back of the small sidecar; the sidecar is only written after the file checks out, so other devices never take an unverified state.
- **G4 clock check.** The server's `Date` header (every HTTP/1.1 server sends one) gives server time; the device time is the midpoint of the request (`ClockCheck.skewMs`, an injectable clock). Over 2 minutes apart, newest-wins is disabled for the run: both-changed saves ask (`ConflictReason.CLOCK_SKEW`). (Since 3.0.20 nothing is decided by time any more: both-changed saves always ask, and both-changed eject states that both go with this device's save ask too, clock or not; see `docs/cloud-states.md` section 7.) One-sided changes still sync, since they never use time. The launch check reuses the last measured skew (no extra request inside the 2 s budget).
- **G5 per-game pause** is a deny-list consulted at every entry point (engine and glue), stored in the private `slot-cloud` preferences next to the account (never exported, never in settings backups), keyed exactly like the save files (core folder + save stem). Skipping is the only effect, which is why it cannot lose data: no base is changed, no mark set, no conflict dropped.
- **G6 server size.** RFC 4331 `quota-used-bytes`/`quota-available-bytes` (one PROPFIND; `save_server.py` answers them) or, where unsupported (rclone), a bounded walk of `slot-saves/` summing file sizes (at most 400 folders; a stopped walk is a lower bound). Thresholds are named constants. Once per session so it is not a nag.

### 6.2a Review fixes (3.0.18, after the independent review)

**Plain.** A few more safety corners: if a save upload fails its check, the next sync asks you about that game instead of trusting the newer time; a device whose clock was found wrong keeps refusing "newest wins" after the app restarts, until a check finds the clock right again; in MANUAL mode, the question for a save changed on both sides now says "Sync mode is Manual: choose which to keep"; if you say USE CLOUD SAVE at launch and the game turns out to need a choice, you get the same "needs your choice" message as without the offer; switching to MANUAL or OFF (or pausing a game) cancels uploads still waiting in the queue, while SYNC NOW is not affected.

**Engineer.** (1) A failed read-your-writes check (G3) now also sets the game's "launched unchecked" mark, so the next plan goes to ASK (`UNCHECKED`) rather than letting newest-wins pull back the very copy that failed verification. (2) The clock skew is persisted like any cached health signal, with a clear-on-success rule, and injected into the engine at construction. (3) `ConflictReason.MANUAL_MODE` separates "the mode forbids auto-picking" from "the times are equal or unknown". (4) The automatic push is a queued job; queued jobs re-read the mode and the pause at execution time, the same "check at the point of use" rule the engines already follow.

**Deep.** `CloudSync.push`: `Verified.Bad` -> `marks.markStale(key.core, key.stem)` (unless retired) and `PushResult.Failed`; `afterGame` does not clear it because the run has a problem; test `g3AMismatchMarksTheGameSoTheNextSyncAsksInsteadOfPullingTheBadCopy`. `CloudPrefs.K_CLOCK_SKEW = "clockSkewMs"`, `clockSkewMs` (only values with `ClockCheck.skewed`), `rememberClockCheck`; tests `g4TheLastSkewIsKeptWhileOverTwoMinutesAndClearedByACleanCheck`, `g4AKeptSkewRefusesNewestWinsBeforeAnyCheckAndACleanCheckLiftsIt`. `planGame` reason order: `NEVER_SYNCED`, `UNCHECKED`, `MANUAL_MODE` (when `manualMode()`), `CLOCK_SKEW`, `CHANGED_BOTH`; `CloudUiText.conflict` words it "both changed since the last sync. Sync mode is Manual: choose which to keep." without the trailing question. `CloudUiText.needsChoiceToast(title)` is shown by `CloudUi.beforeLaunch` and by `offer()` when the follow-up `launchCheck` returns `Asks` (also updates the status icon's pending count). `CloudEvents(..., paused)` re-checks `enabled()` and `paused(game)` inside the queued task; `CloudUi.engine()`'s `runAsync` returns before the task when `!prefs.autoConfigured`; the background check and the post-scan background sync re-check `prefs.autoConfigured` (and the pause) inside their `network {}` blocks; SYNC NOW goes through `syncNow` -> `syncAll(interactive = true)` and is unaffected. Test `aQueuedPushIsCancelledByAModeChangeOrAPauseMadeWhileItWaited`.

### 6.3 Deep technical

**Files.** `saves/cloud/CloudGuards.kt` (new, pure): `ShrinkGuard`, `PreviousSave`, `UploadCheck`, `ClockCheck`, `StorageUse`/`StorageCheck`. Engine hooks in `CloudSync.kt` and `CloudStates.kt`; settings in `CloudPrefs.kt`; `DavServerInfo.serverDateMs` in `WebDavApi.kt` (filled by `WebDavClient.options()` from `Date`, `DavXml.parseHttpDate`); texts in `cloud/android/CloudUiLogic.kt`; glue in `CloudUi.kt`, `CloudStatesUi.kt`, `saves/android/SaveUi.kt` (`SaveBackupsCloud` row) and `MainActivity` (action 58 calls `cloudUi.hookSaveBackups()` first). No Rust change: Save Backups is a Kotlin dialog opened by UI action 58, so the row lives there. No server change: `save_server.py` already sends `Date` and answers quota (3.0.18 snapshots work).

**G1.** `ShrinkGuard.shrinks(old, new)`: false if either is <= 0 (unknown or no save); true if `old >= MIN_OLD_BYTES (1024)` and `new * 100 < old * MIN_PERCENT (50)`; else true if `new < TINY_BYTES (16)` and `old >= 16`. In `CloudSync.planGame`, after `CloudDecide.decide`, for actions in `REPLACING = {PUSH, LOCAL_WINS, PULL, REMOTE_WINS}` with both sides present: remote size = downloaded bytes, else `DavEntry.size`, else one GET; pulls check `shrinks(local, remote)`, pushes `shrinks(remote, local)`; a hit sets `action = ASK`, `reason = SHRINKS` and logs `held back`. `execute` re-checks PULL/REMOTE_WINS after `download` with the real byte count (`conflictOf(..., remoteSize)`). `resolve` re-plans, so it finds the same ASK and applies the player's choice normally (`KeepCloud` of a shrink conflict downloads the small copy, backed up first). `LaunchCheck.Asks(conflicts)` (new) is returned by the wait-on launch check when the only outcome was a question; the glue toasts "not used: it needs your choice" and updates the status icon's pending count. States: `StateDecide.decide` wraps the old table (`decideTimes`) and turns PULL/PUSH into `StateAction.SKIP_SMALLER` when `ShrinkGuard.stateShrinks(old, new)` (`new < STATE_TINY_BYTES (1024) <= old`); reported as "left alone". `PUSH_NEW`/`PULL_NEW` (nothing to replace) are never guarded.

**G2.** `PreviousSave.pick(list, currentSha)`: newest-first list, first `BackupReason.CLOUD`, not `privateCopy`, with an `srm` whose `sha256 != currentSha`. `currentSha` = `CurrentSave.read(..., preferPrivate = false, only = {srm})`. `restore(game, expected, backups, locator, restore, source)` re-runs `find` and refuses (`Failed("the saves changed meanwhile")`) if the pick is no longer `expected`, then `SaveRestore.restore(game, candidate(BackupSource.NAME, ref = info.id.path), BackupSource)`. `SyncReport.replaced` lists games whose existing local save was overwritten by a pull in that run (`pull()` when a planned key with a local copy was written). Glue: `conflictsFlow` adds RESTORE PREVIOUS (current sha from the conflict), `finished()` shows `reportPage` (SYNC REPORT, at most `REPORT_GAMES` = 4 buttons) after an interactive sync with `replaced` non-empty, then the conflicts. Confirmation text `CloudUiText.restorePreviousQuestion`; blocked while a game runs.

**G3.** `CloudSync.push` after a 2xx PUT: `etag = put ETag ?: stat ETag`; `verify`: `UploadCheck.byEtag(localSha, etag)` true -> base with that ETag; false -> `PushResult.Failed("uploaded, but the server reports other content for it (ETag); not recorded as synced, nothing removed")`; null (opaque/none) -> `GET` (cap `SaveKinds.MAX_SAVE`), `contentEquals` -> base with the GET's ETag (else the PUT's), mismatch or GET failure -> `Failed`. The `_versions/` COPY made before the PUT stays; `_replaced/` copies stay. Applies to every push path (PUSH, PUSH_NEW, LOCAL_WINS, Keep this device, Keep both). `CloudStates.push`: after `putFile`, `stat` the state; `UploadCheck.stateProblem(sha, size, putEtag, seen)` (size equal when known, ETag equal to the PUT's when both known, sha when the ETag carries one) -> error "state uploaded, but ...; not recorded", no sidecar written, no base. After `putMeta`, `GET` the sidecar and require `StateMeta.parse(bytes) == meta`, else error, no base.

**G4.** `ClockCheck.skewMs(serverDate, sentAt, receivedAt) = serverDate - (sentAt + (receivedAt - sentAt) / 2)`, null when `serverDate <= 0`. `skewed(s) = |s| > MAX_SKEW_MS (120 000)`. `measure(dav, clock)` = timed `options()`. `CloudSync.checkClock()` runs at the start of `syncAll` (after the lock, before the first-sync plan) and `syncGame`; a failed OPTIONS keeps the previous value, a server without `Date` sets it to null (no restriction). `clockSkewMs`/`clockSkewed()` are public; `SyncReport.clockSkewMs` is copied in and `summary()` adds ", device clock off by N min". `CloudDecide.decide(..., clockSkewed)` treats a skew like `launchedUnchecked`; the reason is `CLOCK_SKEW` (unless never synced, unchecked, or MANUAL, which keep their reasons: `NEVER_SYNCED`, `UNCHECKED`, `MANUAL_MODE`). States: `CloudStates(clockSkewed = { sync.clockSkewed() })`, `StateDecide.decide(..., clockSkewed)` -> `UNDECIDED` for both-changed (3.0.20: no longer; both-changed and both paired is `ASK`, time and skew decide nothing). TEST CONNECTION measures around its own OPTIONS and pushes the value into the engine. The page warning is stored as `clockWarning` in `slot-cloud`, and (review fix) the skew itself as `clockSkewMs` while it is over 2 minutes: `CloudPrefs.rememberClockCheck(skew)` stores it (or removes it and the warning on a clean check or a server without `Date`), `CloudSync(initialClockSkewMs = prefs.clockSkewMs, onClockCheck = { prefs.rememberClockCheck(it) })` seeds a new engine with it, so the launch check (saves and states) refuses newest-wins after an app restart before any sync of the session has measured again.

**G5.** `CloudPrefs.isPaused(core, stem)` / `setPaused` / `pausedCount`, key `pausedGames`: `core<TAB>stem` lines (names with tab/newline refused, empty refused), exact case, not in `exportableSettings()`. Engines take `isPaused: (core, stem) -> Boolean`. `CloudSync`: `runAll` and `buildPlan` skip and list (`SyncReport.paused`, `FirstSyncPlan.paused` + message), `syncGame` returns `Done` with `paused` and no I/O, `launchCheck` -> `Proceed`, `backgroundCheck` returns; `resolve` (an explicit choice) is still allowed, deliberately (review item 7): a choice the player makes in CHOOSE SAVES for a game paused after the question was asked is carried out, because pausing means "do nothing by yourself", not "refuse what I tap". Two edges of the pause key: it is core folder + save stem, so a game is paused per core (pausing it under mGBA does not pause the same ROM under gpSP), and with Share GBA Saves the mirrored copy under the other core is not covered by the pause (the launch check already skips shared GBA saves). `CloudStates`: `syncAll` lists in `StateReport.paused`, `pushAfterExit` -> `notRun = "cloud sync paused for this game"`, `launchCheck` -> null, `prefetch` returns. Glue: `CloudUi.beforeLaunch` returns before `CloudMissingSave` and the launch check, `onGameExited` before the push. UI: `SaveUi.cloud: SaveBackupsCloud?` set by `CloudUi.hookSaveBackups()`; `backupsHome` adds a `stay` row `CLOUD SYNC: ON|PAUSED` when a server address is set; tapping toggles and toasts.

**G6.** `StorageCheck.measure(dav)`: `quota()` when it returns a usable value, else BFS from `slot-saves` with `propfind(dir, 1)`, summing `size > 0` of files, at most `MAX_LIST_FOLDERS` (400) folders (then `partial = true`); `slot-saves` missing -> 0. `warning(use)`: used > `USED_WARN_BYTES` (1 GiB), free < `AVAILABLE_MIN_BYTES` (500 MiB), or free < `AVAILABLE_MIN_PERCENT` (10) % of used + free. Glue: `checkStorageOnce` at the start of `CloudUi.syncAll` (SYNC NOW, first sync, background sync), once per session (`storageChecked`, reset on account change and when the measure failed), one toast; TEST CONNECTION always measures and prints `CloudUiText.storageText`. Stored as `storageWarning`; the page shows clock and size warnings (and "N games paused (Save Backups).") on one line.

**Tests.** `CloudGuardsTest` (thresholds, pick, ETag/state checks, skew math with an injected clock, quota and listing fallback with `FakeWebDav`, pause prefs, glue texts); `CloudSyncTest` `g1*` (pull, push, newest-wins both ways, resolve and a modest shrink, the launch check returns `Asks`), `g2*` (restore previous, refusal when the backups changed), `g3*` (GET after PUT on opaque ETags, none on sha ETags, mismatch with both styles: error, base kept, `_versions` kept), `g4*` (skew asks and reports, within 2 min or no Date keeps newest-wins, OPTIONS first), `g5*` (skipped everywhere, resumed later, first-sync plan); `CloudStatesTest` `g1g4DecisionTableAdditions`, `g5APausedGameMovesNoStateAnywhere`, `g3AStateUploadIsCheckedByPropfind...`, `g4ASkewedClockLeavesBothChangedStatesAlone`; `WebDavClientTest` fixture 01 reads `Date`. `FakeWebDav` gained `serverDate`, `mangle` (a server that stores other bytes) and `quotaReport`.

**Known limits.** The clock check measures this device against the server, not against the other device that wrote the cloud copy (that device's own syncs check its clock). A legitimate large shrink asks once. RESTORE PREVIOUS restores the local save only; an older *cloud* version is in `_versions/` (or the server snapshots). Pause state and the warnings live in the private preferences: an uninstall without keeping data forgets them.

## 7. Clean Up Save Names (slot AJ 3.0.19)

*Rewritten for 3.3.0: the save name is the ROM's file name, wherever the file is ([round-b-spec/changes/NAMES.md](round-b-spec/changes/NAMES.md)).*

### 7.1 Plain language
Up to 3.2.0, a second ROM with the same file name (a copy in another folder, or the same ROM after you moved it) got a save name with a code in it, like `Game [1a2b3c4d]`. Such a save does not match the same game on another device. New ones are not made any more, and the old ones keep working. **Library > Saves > Clean Up Save Names** gives them the name of the ROM file. It copies the saves, save states and state pictures; nothing is overwritten without a copy and nothing is deleted. When the normal name already has a save, it asks which one to go on with. It does nothing while a game is running. If it stops half way, run it again. After the cleanup, run SYNC NOW: Cloud Saves asks before it replaces anything.

### 7.2 Engineer level
`SaveNames.tsv` is the old table (family, ROM uri, stem, assigned name). Launches do not write it any more; a row with a coded name keeps that game on its coded name. The planner (Rust `save_names::plan`) offers every library game with such a row, and every coded save of a ROM that is gone when a library game has its name and system. The target is the plain stem, or `Name [GBA]` when another system has the plain name in the same folders. `apply` re-reads the table under its lock, re-checks each fix and replaces the file atomically; when the coded save won, slot.'s own files of the game (resume state, guards, Polaroids) are renamed to the new name's id. Kotlin (`SaveNameCleanup`) does the file work around it: preview, copy create-only, then apply only for games whose every copy worked. The server is not touched: the old coded names stay there. After a rename `SaveBackupsCloud.nameCleaned` clears the cloud base of every save entry of the plain name in the family and marks it, so the next sync asks when the two sides differ.

With saves "with the ROMs", the coded and the plain save can be in two folders. The name saves in the folder of its first copy. A coded save that wins is put there at the next launch, after what was there is kept aside; one that is rejected is never copied to a plain name.

### 7.3 Deep technical
- JNI: `MainActivity.nativeSaveNamesPlan(storage, libraryJson)` (`[{core,system,uri,stem}]` in, every copy; `[{family,uri,row_uri,stem,hashed,plain,taken,coded_wins}]` out, `[]` on any problem, never writes) and `nativeSaveNamesApply(storage, fixesJson)` (URIs changed). Menu action 59, Library row 10 (`MENU_TEXT[174]`).
- Planner rules: one fix for each target name in a run, games in the library before ROMs that are gone; the next run finds the rest. `same_family` includes 3-column rows (empty family); of those, a ROM that is gone counts only with the same extension.
- `taken`: slot. has private files under the plain name's id. Such a game needs a choice even when no save file has the plain name.
- Files copied, per game: `<hashed>.srm/.rtc` + core extras (`SaveKinds.extsFor` of the folder's core) in the save location and in private `Saves/<Core>/`; `<hashed>.state`, `.state.auto`, `.state1-9` and each one's `.png` in private `States/<Core>/` and the chosen states folder. The places are built for the game's core and every sibling of its save family (`SaveNameCleanup.familyFolders`, the same table as Rust `family()`): mGBA/gpSP/Gambatte, FCEUmm/Nestopia, Snes9x/bsnes, Genesis Plus GX/PicoDrive. Existence of the plain name is checked case-insensitively in every one of those places; a folder that cannot be resolved or listed (`AndroidSaveLocator.locationStrict` / `statesStoreStrict` throw instead of returning null, and a list error of any kind) counts as "exists" and blocks the game. Copies use `SaveStore.write(createOnly = true)`, the mtime is kept where the store allows it.
- Partial copies (review fix): `SaveStore` cannot delete, so a failed copy or a declined apply leaves the files it already made. A plain-name file that is byte-for-byte equal to its hashed twin in the same place is recognised as ours on the next preview (it neither blocks nor is copied again); any other content blocks. The result text says "copies already made are recognised, so running Clean Up again continues".
- Leftovers (rounds 2 and 3): the copy journal `filesDir/Saves/CleanupJournal.txt` (`FileCleanupJournal`, one `key<TAB>size<TAB>sha256` line per file) records every plain-name file Clean Up itself created and the size and sha-256 of the bytes it wrote. The key is `<store identity>|<dir>/<name>`, the store's REAL identity (`SaveStore.identity`: canonical path or tree URI), so a changed chosen folder never matches an old key. A plain-name file counts as our leftover (of a failed copy or a declined apply) ONLY while its content equals the recorded bytes, or is a strict prefix of them proven against the hashed twin while the twin still holds those bytes (a short SAF write; if the twin has moved on, the short file blocks and the player chooses). Anything else, a file the game has written to included, blocks. The refresh overwrite re-checks that condition right before writing. When write() fails or throws, the key is removed unless the file now holds exactly our bytes. After a successful rename every journal key of the game's plain names (all places, our copies included) is removed, and an `apply()` that throws counts all games as failed without throwing.
- Known issue: a create-only SAF write that leaves a short plain file and then throws leaves that game in "Left alone" (needs your choice) until the player deletes the short file by hand: only an exact copy keeps a journal key after a failed create-only write, so the short file is not recognised as ours. The wait for the Clean Up gate keeps the cap's clock restarting on every poll, so only a cancel ends it early.
- Journal fallback (round 5): before an overwrite the journal holds the NEW entry with the OLD one as a fallback (`key<TAB>size<TAB>sha[<TAB>oldSize<TAB>oldSha]`), so a crash between the journal write and the file write leaves either file recognised; it collapses to the new entry once the write is confirmed. After a failed create-only write only exact equality keeps a key (the prefix rule is for overwrites, where the hashed twin can prove it).
- Stale previews (round 4): inside the exclusive section `execute` classifies each ready game AGAIN and fails the game (nothing copied, no rename) when it is now blocked or its copy set differs from the preview (a hashed state pulled meanwhile, a hashed file changed so a plain "twin" is no longer equal, a folder changed); the player runs Clean Up again. After a failed write the journal keeps the OLD entry when the file still holds the old bytes, and the NEW entry when the file is a prefix of the new bytes that the hashed twin can still prove. If `apply()` throws, `onRenamed` (clear cloud bases, mark stale) still runs for every game that may have been renamed (it only makes the next sync ask).
- Clean Up and cloud runs (round 3): the CLEAN UP execute runs inside `CloudRuns.control.exclusive { }` (a read-write lock: cloud runs share the read side, Clean Up takes the write side). A run in progress makes it refuse with the "cloud sync is running" text; a run that starts meanwhile waits until Clean Up has finished. The waiting run already has its token (round 4): CANCEL SYNC stops the wait and the run does nothing; the time cap starts only when the lock is taken (`CancelToken.restartClock`), so waiting for Clean Up never eats the SYNC TIMEOUT; an interrupted wait counts as cancelled and keeps the thread's interrupt flag. Queued exit pushes (`CloudEvents.resolve`, `CloudStatesUi.background`) re-resolve the game and the library when they run (`AndroidSaves.refreshed`), so they never push or pull under a stem that Clean Up renamed in between. Launch checks and ejects are outside runs and never wait.
- Clean Up is also refused up front while a cloud run is in progress (`SaveNameCleanupText.refusal`), in the menu action and in the CLEAN UP handler.
- Running game (review fix): `isPlaying` is checked in the CLEAN UP handler, at the start of `execute` and before every game; if a game runs nothing is copied or changed (`Result.gameRunning`).
- Not done on purpose: no deletion of old files or server objects, no run at scan time (button only), no matching of ROMs by content.
- Tests: `save_names::tests` (Rust), `SaveNameCleanupTest` (JVM).


### 7.4 Clean Up Save Names: choices and reasons on screen (slot AJ 3.0.20, K)
Andrew could not finish Clean Up on the Thor: every game there already had files under the plain name (synced from the Odin), so the screen showed only CANCEL, and the list of games was cut off by the dialog's 5-line message limit. Now: every refusal (a game running, a cloud sync running, a folder that cannot be read) is a screen with its reason and next step, not only a toast; when there is no CLEAN UP button the screen says why; each "needs your choice" game is a button (CHOOSE: title, or CANNOT READ: title) that opens a screen showing both copies (size and time, up to three files) with **USE THE CODE-NAME COPY** (each clashing plain file is first kept aside create-only as `<name>.kept-<yyyyMMdd-HHmmss>` and read back, then replaced by the code-name copy), **KEEP THE PLAIN COPY** (plain files stay, only files the plain name lacks are copied, the name is switched) and **KEEP BOTH** (as keep-plain, plus each clashing code-name file copied create-only to `<plain> (code 1a2b3c4d).<ext>`). Nothing is deleted. `SaveNameCleanup.choose` re-classifies the game under the same exclusive gate as `execute` and refuses when anything differs from the preview (signature now includes every clash with its sizes and times) or a game runs; the non-clashing copies go through `copyAll` (journal rules unchanged); `apply` and `onRenamed` (cloud bases cleared, stale mark) as before. Log lines (`SlotSaves`): planner count, each folder read with its file count, each game's verdict and block reasons. Tests: `SaveNameCleanupTest.k1`-`k6` (Thor layout: hashed saves and states, plain files from sync, a duplicate ROM with the same stem, a forgotten row; every choice; stale preview; running game; unreadable folder).

## 8. Sync timeout and CANCEL SYNC (slot AJ 3.0.19)

Since 3.1.0-test12 Cancel Sync is the **X** button of the Cloud Saves page while a sync runs, not a row, and it is not offered while your answer to CHOOSE A SAVE or CHOOSE A SAVE STATE is being applied.

### 8.1 Plain language
Library > Saves > Cloud Saves > OPTIONS has a new row, **SYNC TIMEOUT**, that cycles 30 s, 1 min, 2 min (the default), 5 min, 10 min and NONE. It is the longest one sync run may take, whether you pressed SYNC NOW or slot. synced in the background; save states count too. When the time is up the sync stops between two games, tells you what it did and what is left ("Timed out after 2 min: 5 saves synced, 12 left, press SYNC NOW to continue."), and the next sync carries on from there. While a sync is running, the Cloud Saves page shows **CANCEL SYNC**, which stops it the same way at once. Nothing is lost or half written: a game that was not finished is simply not marked as synced. Starting a game or quitting one is never held up by this, and the setting stays on the device (it is not exported or backed up). The status bar icon takes no taps, so cancelling is done from the Cloud Saves page.

### 8.2 Engineer level
One cancellation token (like Go's `context.Context` or Kotlin's `Job`) represents a run. The time cap and the cancel button are the same thing: both just make the token say "stopped". The engines never get interrupted in the middle of a file: they ask the token between games and simply stop starting new ones. A request that is already on the wire is cut off by closing its socket (the thread blocked in a read gets an exception right away instead of waiting for its own timeout), which the engine sees as an ordinary failed request: the download goes to a temporary file that is deleted, and no "synced" record is written for that game, so the next run decides it again from scratch. The token travels in a thread-local, so nothing in the WebDAV code had to change shape, and code outside a run (the launch check, an eject) has no token and is never affected.

### 8.3 Deep technical
- `CloudCancel.kt`: `CancelToken(timeoutMs, nano)` (`reason()` = CANCELLED / TIMED_OUT / null, `cancel()` closes the sockets registered with `register`, `remainingNanos()`), `CancelScope` (thread-local current token, `stopped()`), `RunControl` (`run(timeoutMs){}` joins an enclosing run instead of nesting, `running`, `cancelAll()` which never blocks), `CloudRuns.control` (the app's one instance), `SyncTimeouts` (`CHOICES` 30 s / 60 s / 120 s / 300 s / 600 s / 0 = NONE, default 120 s, `text`, `stoppedText`).
- `MiniHttp.execute` / `executeStreaming`: read `CancelScope.current()`; refuse to start when stopped ("sync stopped"), pull the request deadline forward to the token's remaining time, register the raw socket (a TLS socket sits on it) and unregister it in `finally`. The streaming path's existing watchdog thread closes the socket at the deadline.
- Engines: `CloudSync.runAll` checks `CancelScope.stopped()` before each core folder and each game and returns `Done` with `SyncReport.stopped`, `left`, `timeoutMs` (`stopRun`); `Run.error` still counts a problem (so `afterGame` records nothing and no base is written) but does not list the cut-off request as an error. `CloudStates.syncAll` and `ManualStateSync` (push and pull loops) check likewise (`StateReport.stopped/left`). `syncGame` (the exit push) has no loop: a cut request is a failed request and the next sync redoes it.
- Wiring (`CloudUi`): `runCapped { }` = `CloudRuns.control.run(prefs.syncTimeoutMs)` around SYNC NOW, the first sync, the background sync after a library scan and the exit push; `CloudStatesUi.background` does the same for state transfers. The saves part and the states part of one SYNC NOW share ONE cap: the states run gets what is left of it (`CancelToken.remainingMs()` passed to `CloudStatesUi.background`; under 1 s left or a saves run that was stopped means no states run, `CloudUiText.statesFollow`), and a CANCEL during the saves part also skips the states ("press SYNC NOW to continue"). `CloudPrefs.syncTimeoutMs` (private `slot-cloud` file, key `syncTimeoutMs`, only the choices above are accepted, anything else reads as the default); `exportableSettings()` does not include it and the credential rules are unchanged. `CANCEL SYNC` is on the page only while `CloudRuns.control.running`.
- Messages: `CloudUiText.statusAfter` and `syncToast` give the "Timed out after ... / Cancelled: N saves synced, M left, press SYNC NOW to continue." text (also for background runs); a stop before the server was even listed says so and changes nothing.
- Limits: after a stop, state failures are counted (`StateReport.problems`, "N not finished") but not listed as errors (`StateReport.fail`). When the saves part used up the cap the states are skipped with "press SYNC NOW to continue". Sidecar writes (`putMeta`, `repairPending`) give up on a 412 and never overwrite a newer sidecar. Eject-state upload (round 2): `StateIndex.Pending` (`U` line: sha, size, made, pairing, previous ETag) is written BEFORE the PUT; if a stop lands between the PUT and its sidecar, the next run finds a server file without a sidecar, checks it against the record (ETag sha, else one download compared by sha-256, same size, ETag differs from the previous one) and writes the sidecar and base (`CloudStates.repairPending`); a file that is not the recorded content is never blessed (the record is dropped). A stop between the saves' `.srm` and `.rtc` downloads installs neither (`execute`: partial pulls are dropped when the run is stopped). Manual-state objects are create-only PUTs with the sidecar written last, so a cut upload leaves an object without sidecar that every device ignores until a device that holds the state completes it (below). Tests: `CloudCancelTest` (token, scope, run control, choices, prefs round trip and export), `CloudSyncTest` (timeout stops between games and the next run resumes, NONE disables it, cancel mid-download leaves no partial file and no base, a cut-off request is not listed or recorded, no token outside a run).


## 9. Safety rules of slot AJ 3.0.20 (stage 1)

An independent review of 3.0.19 found two ways a real save could be replaced without the player seeing it: (1) the launch check is skipped (or the game starts without its synced save), the player plays a fresh game, and the exit upload makes that session the "newest"; (2) two devices both pass the launch check, both play, the first one uploads, and the second one's later exit wins by its newer time. 3.0.20 closes both.

### 9.1 Plain language
- **Started without your synced save?** When a game that was synced before starts on a device that does not have that save (no save there, an older copy from slot.'s own backup or mirror, or you said no to the cloud copy), slot. remembers it. When you exit, it does not upload; it asks in CHOOSE SAVES ("This device started without its synced save"). If the game has no save but slot. has an older copy, the cloud copy is now offered FIRST.
- **Both devices played?** slot. never picks by time any more. When both the cloud copy and this device's changed since they last matched, it always asks. If the cloud copy was replaced by another device while you played here, the question says so.
- **Blank or resized saves** never replace a real one by themselves: a save that is almost all one byte (a wiped or fresh save) or a main save whose size changed is asked about.
- **Save states wait for the save.** The resume state is not uploaded while its save has a question waiting, looks blank, or started without its synced save; and before a state replaces the cloud's, the cloud's is kept on the server under a name that is never overwritten.
- **Your autosaves are kept.** slot. keeps the last 3 automatic resume states of each game on this device (Save Backups > RESTORE AUTOSAVE). See `docs/cloud-states.md` section 6.
- **Launch check budget:** OPTIONS > LAUNCH CHECK WAIT (2 s default, 5, 10, 20 s) is how long a launch waits for the cloud with Wait for cloud check on. When the check is skipped a toast says so ("Cloud check skipped (server did not answer in 2 s); your save is compared when you exit"), and the Cloud Saves page shows the last launch check and why.
- Downloads are checked against the server's checksum; a folder that cannot be read is reported instead of quietly using slot.'s private copy; an upload that changes the cloud copy's size or blankness says so on the device that uploaded.
- Old copies on the server can be pruned with `tools/save-server/prune_versions.py` (dry run first).

### 9.2 Engineer level
The sync is a three-way merge per file (this device, the server, and the "base" both had at the last sync). 3.0.19 resolved "both changed" by newest modification time, which is exactly wrong for game saves: both sides hold real progress and the later eject is not better. 3.0.20 makes that case always a question. The other fixes are guards on the inputs of the merge:
- **FRESH_START** is a persisted per-game flag (like a "dirty, origin unknown" bit) set at launch when a synced game starts from something other than the synced save. While it is set, any upload becomes a question. It is cleared only by a decision (resolve), a download, or a moment where both sides provably hold the same main save (recorded base). The launch check, which only proves "the cloud did not change", does not clear it.
- **Content guards** (blank, size, shrink) look at the bytes and sizes of both copies before any replace, in both directions; a pull is checked again on the bytes actually downloaded.
- **CONCURRENT** wording: the engine remembers the remote ETag it saw at this session's launch check; a later both-changed with a different ETag means another device uploaded during the session.
- **State hold**: the eject state's upload runs on its own thread; it now waits for the same eject's save upload (a per-game "exit push queued" counter) and is held while the save is not clean (pending question, fresh/stale mark, blank). Before replacing the cloud's eject state, a server-side COPY (create-only) keeps it under a content-hash name.
- **Launch budget** replaces the fixed 2 s; the lock wait is 15% of it (300 ms at 2 s, as before).

### 9.3 Deep technical
- `ConflictReason` gained `FRESH_START`, `BLANK`, `SIZE_CHANGED`, `CONCURRENT`; `CloudConflict` gained `remoteMissing` (FRESH_START upload of a file the cloud lacks or holds empty: KEEP CLOUD fails, KEEP THIS DEVICE creates it), `localBlank`, `remoteBlank` (null = not downloaded) and `notes` (other reasons that also apply). `CloudSync.REASON_ORDER` picks the headline: FRESH_START, BLANK, SHRINKS, SIZE_CHANGED, CONCURRENT, UNCHECKED, MANUAL_MODE, CLOCK_SKEW, NEVER_SYNCED, CHANGED_BOTH.
- `CloudDecide.decide`: after `L == B -> PULL` and `R == B -> PUSH`, everything is `ASK` (the mtime, `launchedUnchecked` and `clockSkewed` parameters are kept for the reason wording and old call sites).
- `CloudMarks`: `F<TAB>core<TAB>stem` lines (`isFresh/markFresh/clearFresh`, `clearAll` clears them). Older builds ignore the line. Set by `CloudSync.noteLaunchStart(game, restoredLocalCopy, declinedCloud)` when the primary key has a base and (no local save, or a restored mirror/backup copy or a declined cloud copy whose sha differs from the base); a decline also marks stale. Cleared in `recordBase` of the primary key (push verified, RECORD_BASE, the skip-record "already in sync" case), in `pull` when the primary was installed, and in `resolve` (Done, no other question of the game left).
- Glue (`CloudUi`): `SaveBackupsCloud.cloudFirstAtLaunch` runs before SaveUi's mirror/backup question when the game has a base: `CloudMissingSave` with no local sources and the launch budget; USE CLOUD SAVE restores (base recorded) and SaveUi skips its question; NOT THIS ONE is remembered as `declinedCloud`. `restoredLocalCopyAtLaunch` is called after a mirror/backup restore. `beforeLaunch` hands both to `noteLaunchStart` for every outcome except a cloud restore.
- Guards in `planGame` (reasons collected, ordered, `notes` kept): FRESH (actions PUSH, LOCAL_WINS, PUSH_NEW with a base, ASK); for PUSH/PULL with both present: `ShrinkGuard.shrinks`, `SizeGuard.changes` (primary only; old >= 16 bytes, any difference), `BlankGuard.blanks(old, new)` (>= 98% one byte value, at least 16 bytes). A PUSH of a blank-looking local copy GETs the remote (capped) to compare. `execute` re-checks blank/shrink/size on the downloaded bytes of a PULL.
- F: `download()` compares the bytes with a `sha256-` ETag (the GET's, else the listing's): a mismatch is an error, nothing applied; the same check on the planning GETs and in `CloudMissingSave.fetch`. `pushNotice` adds "uploaded, and the cloud copy changed: its size changed from X to Y bytes / it now looks blank" to the report (toasted on the uploading device). "newer" wording removed from notices and the launch toasts/offer (CLOUD SAVE CHANGED). `FileSaveStore.list` throws for a directory it cannot list (was: empty), so `readLocal` reports Unreadable instead of falling back to the private copy. G6 text points at `tools/save-server/prune_versions.py`.
- G: `LaunchBudget` (`CHOICES` 2/5/10/20 s, `lockWaitMs` = 15%, `timeouts`); `CloudPrefs.launchBudgetMs` and `lastLaunchCheck` (private, not in `exportableSettings`); `CloudSync(launchBudgetMs = ...)`; `BudgetedDav` caps each request at what is left (no 2 s step cap). `LaunchCheck.NotChecked(why: NotCheckedWhy)` (UNREACHABLE, BUSY, ERROR; MANUAL and WAIT_OFF are set by the glue). `CloudUiText.notCheckedToast`, `launchResult`, `launchCheckLine`; the page's state line ends with "Last launch check <time>, <game>: <result>".
- E: `CloudSync.exitPushQueued/exitPushFinished` (CloudEvents brackets every queued exit push; the CloudUi executor always runs the task so the mark is released), `stateHold(game, waitMs = 60 s)`; `CloudStates(saveHold = ...)` skips PUSH/PUSH_NEW of the eject state with "state not uploaded: <why>". Kept states: `StateLayout.kept(core, stem, sha) = _states/<Core>/<stem>.a-<sha24>.state` (+ `.meta`), server-side `COPY Overwrite: F` before the If-Match PUT, verified by one PROPFIND (size, sha ETag); a failure stops the upload. Not read back by the app.
- `tools/save-server/prune_versions.py`: dry run by default; per `_versions/<Core>/<stem>/` and extension keeps the newest `--keep` (10) copies with distinct sha-256 plus the largest; `--states` does the same for kept eject states; `--apply` deletes only listed files. Tests: `test_prune_versions.py` (4).
- Tests: `CloudSyncTest` a1-a5, b1, c1, d1 (Andrew's scenario 2 with two devices on one fake server), e1, e2, f1, f2, g1, g2 and the updated both-changed tests; `CloudGuardsTest` b0, c0, g0; `CloudStatesTest` kept copy + hold; `CloudUiLogicTest` texts and prefs.
- Known limits: the CONCURRENT wording is memory-only (an app restart in a session falls back to CHANGED_BOTH, still a question); FRESH_START is per game, set from the main `.srm` only; the state hold waits at most 60 s for the save's exit push, then holds; kept eject states are never pruned by the app.

### 9.4 Device checklist (3.0.20 stage 1)
1. Odin and KPA both synced. Launch the same game on both (wait ON, check passes), save on both, exit Odin, then exit KPA: KPA must NOT upload; CHOOSE SAVES shows "Another device changed the cloud copy while you played here".
2. Delete the save on one device (or start a new device), launch: the cloud copy is offered (first, before slot.'s own copy). Say NOT THIS ONE / START WITHOUT, play, save, exit: CHOOSE SAVES asks with "This device started without its synced save"; the cloud copy is unchanged.
3. Turn the server off, launch with wait ON: one toast "Cloud check skipped (server did not answer in 2 s) ...", the Cloud Saves page shows the last launch check. Change OPTIONS > LAUNCH CHECK WAIT to 10 s and repeat.
4. While a save question is pending, eject a game with a state: the state is not uploaded (status line "left alone"); answer the question, SYNC NOW: the state goes up.
5. Replace an eject state on the server from a second device: `_states/<Core>/<stem>.a-<hash>.state` appears next to it.


## 10. CHOOSE A SAVE cards, touch, SYNC THIS GAME, CLOUD COPIES (slot AJ 3.0.20, stage 2/3)

### 10.1 Plain language
- **CHOOSE A SAVE** now shows the two copies side by side as cards: this device's and the cloud's, each with the picture of the moment it was saved (when the game's resume state was made with exactly that save), its size, when it was saved, which device made it (where known) and what is special about it ("looks blank", "started without the synced save", "changed by another device while you played"). Tap a card (or select it with the controller) to choose that copy; you are asked once more before anything happens. The rows underneath (KEEP CLOUD, KEEP THIS DEVICE, KEEP BOTH, RESTORE PREVIOUS, LATER) work as before.
- **Save Backups > SYNC THIS GAME** syncs only this game (save, then its save states), in every Sync Mode (OFF, MANUAL, AUTOMATIC) once a server is set, with the same questions as SYNC NOW. A paused game asks "sync it this once anyway?"; it stays paused.
- **Save Backups > CLOUD COPIES** shows what the server has for this game: the current cloud save, the older copies kept in `_versions`, its save states (with pictures), and this device's save. Choose one to put it on this device: your current save is backed up first (RESTORE PREVIOUS undoes it), and a copy that looks blank or has another size asks again. A cloud state goes into a free state slot (never over a state that exists only on this device). Nothing on the server is changed by this screen.
- Both are refused (with the reason on screen) while a game runs, while Clean Up Save Names works, and before the first sync was confirmed.

### 10.2 Engineer level
- Touch (I): the menus of the Cloud Saves pages are Android dialogs (`SlotModalDialog`), not the native (Rust) menu renderer; their rows are ordinary clickable views, so a tap already ran a row. The smallest sound change was a new view type in the same dialog: `addCard(lines, onClick)`, a clickable and focusable row with an image slot, placed in the scrolling body. The D-pad and A handling include cards (A on a focused card performs its click); the initial focus stays on the first button, so the controller flow is unchanged. No change to `crates/slot-ui` or `MainActivity.nativeTouchAction`.
- Pictures (H) are loaded after the screen is shown (game loader for this device's, a short-lived thread with 2 s / 4 s limits for the server's) and set into the card when they arrive; a failure leaves a text-only card. The server picture is a new immutable object `_states/<Core>/<stem>.p-<state sha24>.png`, uploaded create-only after an eject state upload; a card uses it only when the cloud eject state's sidecar says it was taken with exactly the cloud save shown (the pairing hash; cores with extra save files get no cloud picture).
- SYNC THIS GAME uses `CloudSync.syncGame(game, ignorePause)` and `CloudStates.syncAll(LibraryIndex(listOf(game)), automatic = false, ignorePause)` under `runCapped` (SYNC TIMEOUT, CANCEL SYNC, the read side of the Clean Up gate). The engines are built for any Sync Mode when a server and user are set (`engine(anyMode = true)`); the states engine's `enabled` is true only while such a hand run is in progress.
- CLOUD COPIES is read only on the server (stat, PROPFIND, GET). A save pull is `CloudSync.pullCopy`: GET with the `sha256-` ETag check, guards (blank, shrink, size) -> `NeedsConfirm` unless confirmed, `backups.before(CLOUD)`, `SaveRestore` with the one file; the base is recorded only for the current cloud file (an older copy is a local change afterwards). A state pull is `ManualStateSync.pullByHand`: same core, same ROM identity when the sidecar has one, sha and size checked against the sidecar, then `LocalManualStates.install` with the known set (a free slot, else the oldest Polaroid already on the server and unchanged; never an unsent one).

### 10.3 Deep technical
- `SlotModalDialog`: `messageLines` constructor parameter (default 5, before `onDismiss` so trailing lambdas still bind to it), `addCard`, `Card.setPicture(Bitmap)`, `Card.setLine(i, text)`; cards join `focusTargets` and `setBusy`.
- `CloudUi.conflictsFlow` -> `conflictCards` / `conflictHeadline` (CloudUiText), `confirmCard`, `loadCardPictures`; KEEP CLOUD and KEEP BOTH are hidden for a `remoteMissing` question.
- `LocalStates.picture(game)` (default null; Android: `<stem>.state.auto.png` from the states folder or private `States/`, max 512 KiB), `AndroidLocalStates.pairedPicture` (only when `stateMatchesSave`), `CloudStates.putPicture` (create-only, 412 = already there), `CloudStates.cloudCopyInfo(game, remoteSaveSha)`.
- `CloudCopies` (pure): `parseVersionName` ("yyyyMMdd-HHmmss-<device>.<ext>", UTC), `versions` (newest first; other extensions, empty files and folders left out), `states` (the eject state and `.m-` objects; `.a-` kept copies, sidecars and pictures are not states). `CloudSync.listCopies`, `pullCopy`; `CloudStates.listStateCopies` (at most 12), `pullStateCopy`, `statePicture`. `RunControl.exclusiveHeld`.
- SaveUi hook rows: SYNC THIS GAME and CLOUD COPIES (`SaveBackupsCloud.handActions/syncThisGame/cloudCopies`), shown when a server and user are set.
- Tests: `CloudSyncTest` s1, v1-v3 (read-only listing: only STAT/PROPFIND; pull backs up first, no PUT/COPY/MKCOL, base and marks unchanged for an older copy, base recorded for the current one, guards ask); `CloudManualStatesTest` c1 (listing is PROPFIND/GET only, no slot with an unsent state is used, picture kept, another ROM refused); `CloudStatesTest` h1 (picture upload create-only, pairing of the cloud card); `CloudUiLogicTest` h0, copies320Texts.
- Not done: choosing a specific slot for a pulled state (it takes the free / known-oldest slot, as a sync pull would); pictures for cores with extra save files on the cloud card; a picture for an older `_versions` copy (no state is kept with it).


## 11. Review fixes for 3.0.20 (three independent reviews of d724f47)

### 11.1 Group 1 (data-loss relevant)
- **S1:** with a `sha256-` ETag (save_server.py) a pull of the main save was planned without its bytes, so the BLANK question came only from `execute`, and `resolve()` re-planned a PULL and answered Stale for ever. Now `planGame` downloads the main save of every PULL (`download()` reuses it) and runs the blank / size / shrink checks there, so the question and the re-plan agree. Test `s1WithSha256EtagsABlankPullAsksAndBothAnswersResolve`.
- **S2:** `CloudStates.syncOne` re-reads the save's pairing hash after the hold (which may have waited for a save push that pulled another save) and does not push a state decided with the old one ("the save changed during this sync").
- **S3:** a blank-looking save holds the eject state only when it is NOT the synced save (its sha differs from the cloud base, or there is none): memory cards with one save and games played only through resume states look blank.
- **C1:** KEEP THE PLAIN COPY and KEEP BOTH never copy the code-name side's `.state.auto` (+ `.png`) or `.rtc` into the plain name (KEEP BOTH keeps them under the "(code ...)" name); USE THE CODE-NAME COPY is refused while a plain-only `.state.auto` or `.rtc` exists (the choice screen says so).
- **C2:** KEEP BOTH never reuses a name that holds something else (a partial copy of an earlier try): it reads back and moves on to "(code x) 2", "3", ... (at most 5); the failure text says what to do.
- **C3:** USE THE CODE-NAME COPY makes every new plain file first and overwrites existing plain files last (each kept aside first), with the running-game check before; a failure names what was kept aside. KEEP THE PLAIN COPY never reads the code-name copy.
- **C4:** autosave rotation never evicts the pinned "last good local" backup (the newest `launch` backup of this device taken without a "did not load" / "older than the save" marker; those are tagged `suspect`); a content already kept in ANY slot is not kept again; all games together stay under 256 MiB (oldest unpinned first); sets of games no longer in the library are dropped 30 days after the game was first seen missing (see D3 in 11.6).
- **C5:** a launch backup whose source changed size or mtime during the copy is dropped (torn copy); RESTORE AUTOSAVE reads the written state back and compares its sha (SAF included).
- **C6:** after a Clean Up rename the hashed stem's autosave backups follow the plain stem (renamed when the plain one has none, otherwise listed together through `<stem>.aliases`, never merged); backups record core and ROM file and RESTORE AUTOSAVE warns on a mismatch.

### 11.2 Group 2 (UI and robustness)
- **U1:** a CHOOSE A SAVE answer uses the engine in any Sync Mode, so a question from SYNC THIS GAME can be answered with Sync OFF.
- **U2:** SYNC THIS GAME's states part follows the same cap as SYNC NOW (`statesFollow`: nothing after a stop or with under 1 s left; the budget is never 0 = unlimited).
- **U3:** pictures are decoded bounds-first, refused above 2048 px, sampled down to the card, any failure (out of memory included) means no picture, and a picture arriving after the dialog closed is dropped.
- **U4:** a hand pull of a cloud state needs the same ROM: refused when this game's ROM cannot be read, when the sidecar names no ROM, or when it names another.
- **U5:** Save Backups keeps CLOSE on the 480-unit screen: RESTORE AUTOSAVE, SYNC THIS GAME and CLOUD COPIES are in one "CLOUD AND AUTOSAVES..." submenu. CHOOSE A SAVE and CLOUD COPIES scroll their rows together with the cards (`SlotModalDialog(scrollButtons = true)`; the focused row scrolls into view) and the CHOOSE A SAVE headline is one short line.
- **U6:** CLOUD COPIES sorts states newest first before it cuts the list at 12.
- **U7:** the state pull toast and the SYNC THIS GAME log line go through `Redact`.
- **U8:** pulling the CURRENT cloud copy is refused when its ETag changed since the list was shown ("open CLOUD COPIES again"); a successful pull of it also drops that file's question and the game's unchecked mark.
- **U9:** only a manual (`.m-`) state pulled by hand is remembered as "known on the server"; an eject state picture is uploaded only when it is not older than the state.
- **U10:** when the cloud has no copy, CHOOSE A SAVE opens with LATER focused.

### 11.3 Group 3 (small)
- `CloudSync.source` is built on use with the current LAUNCH CHECK WAIT.
- `prune_versions.py --states` also prunes the eject state pictures (`<stem>.p-<hash>.png`), newest `--keep` per game plus the largest.
- The cloud-first offer (before slot.'s mirror/backup question) and the normal launch check each have the full LAUNCH CHECK WAIT, so a launch that goes through both can wait up to twice the budget (plus the time the player takes to answer).

### 11.4 Mixed fleet: update every device
3.0.19 devices still decide "both changed" by the newer time and push blank or resized saves; a 3.0.20 device protects only its own uploads and downloads. Update ALL devices that sync to the server to 3.0.20 before relying on these rules.

### 11.5 Known issues kept (not fixed by decision)
- A kept eject state (`.a-<hash>.state`) is made by a server-side COPY of whatever the server holds at that moment; if it changed between the look and the COPY, the kept file's content does not match its name. The upload is then refused (the PROPFIND check), but the misnamed file stays (the client never deletes); `prune_versions.py --states` removes it.
- The CONCURRENT wording is memory-only; FRESH_START is keyed on the main `.srm`; the state hold waits at most 60 s for the save push.
- Autosave backups of games that left the library are dropped 30 days after the game was FIRST seen missing (a `<stem>.missing` marker, reset when the game is seen again; never with an empty library list). A card unmounted for longer than that loses those backups, not the games' own files.

### 11.6 Delta review fixes, group 1 (data loss / stuck)
- **D1:** every pull that replaces a file here is downloaded during planning, not only the `.srm`: Geolith `.nv`/`.mcr`, NeoPop `.flash` and RACE `.ngf` questions can be answered too (test with `.flash` and sha256 ETags).
- **D2:** USE THE CODE-NAME COPY is refused when a save file exists only under the plain name while the code-name side brings a resume state, picture or clock (that state would be resumed over the plain save). KEEP THE PLAIN COPY / KEEP BOTH: when the plain side has no `.srm` and the code-name `.srm` is copied in, its own `.state.auto`, picture and `.rtc` come with it (the pair stays together); if the plain side has a resume state or clock but no save, those two choices are refused with the reason.
- **D3:** autosave sets of games missing from the library are dropped only 30 days after the game was FIRST seen missing (a `<stem>.missing` marker, removed when it is seen again), never when the library list is empty, and a stem listed in an in-library stem's `.aliases` counts as present.
- **D4:** the autosave backups follow a Clean Up rename even without a cloud server (CloudUi before its early return, and SaveUi when no cloud hook is set).
- **D5:** the launch backup's origin and "suspect" flags are read in `beforeLaunch` before the launch deletes or uses up the markers, and passed to the queued backup.
- **D6:** a content already kept is refreshed (newest time, this run's origin/why/suspect) so the state in use is not evicted next. **D7:** the newest backup of every game is protected from the 256 MiB cap. **D8:** backUp / restore / rename / enforceLimits share one lock. **D9:** a slot is free only when none of its files exist (a state without its description is never reused); a rename that cannot move everything lists the old name as an alias instead. **D10:** the ROM is stored as the sha-256 of its file name (any length or script); old backups without it show no ROM warning.

### 11.7 Delta review fixes, group 2 (UI / robustness)
- **E1:** SYNC NOW and SYNC THIS GAME check the run's token as well as the saves report before starting the states part, so a CANCEL that lands right after the saves part still stops the states.
- **E2:** a hand pull of a cloud state whose game version cannot be checked (`.cue`/`.m3u`/`.gdi` games, large non-CHD images, a sidecar without a ROM identity) asks a second time ("slot. cannot check which version of the game this save state was made with ... PULL ANYWAY"); two known, different identities are still refused outright.
- **E3:** CHOOSE A SAVE and CLOUD COPIES (scrolling rows) open at their headline, and going back to the first row scrolls the headline into view again.
- **E4:** the CLOUD COPIES "changed since you looked" check compares ETags by their sha-256 when both carry one, else without `W/`, quotes and `-gzip` / `-br` (third-party WebDAV servers).
- **E5:** a CHOOSE A SAVE answer runs inside a cloud run (Clean Up gate, SYNC TIMEOUT, CANCEL SYNC) in every Sync Mode and is refused while Clean Up works.
- **E6:** the answer's log line and the "Couldn't sync" / "Couldn't read the cloud copies" toasts go through Redact.
- **E7:** `prune_versions.py --states` never drops the picture of the live eject state (its `.meta` sha) or of a kept `.a-` state.
- Device-only (compiled by CI, not unit-tested): D5 flag capture at launch, E3 scrolling, E5 refusal.

### 11.8 Final review fixes (F1-F8)
- **F1:** every writer of the autosave folder holds one lock, so while it is held a slot file without a complete description, or a `.<stem>....part` temp file, is always a leftover of a kill or a full disk: `backUp` and `enforceLimits` remove them first (the slot can be used again and its bytes no longer count). The "free only when no file exists" rule stays for a rename target.
- **F2:** when the plain name has only a resume state / picture / clock (no save) and the code-name save would come in, every choice gives one message: move that file out of its folder by hand, then run Clean Up again (the choice screen says it up front).
- **F3:** a dedupe hit keeps a `suspect` flag it already had; a good `launch` backup hit by another run (before-cloud, before-restore) only gets the new time and stays the good one.
- **F4:** a rename whose description cannot follow moves the state and picture back to the old slot.
- **F5:** a "missing since" time in the future or before 2024 starts the count again; the marker write cannot stop the cap; aliases are followed through (A -> B -> C).
- **F7:** a scrolling screen opens at its headline only when the focused row stays visible that way.
- **F8:** the unknown-ROM question says "has no ROM identity to compare".

### 11.9 Eject states ask too (S-ASK)
CHOOSE SAVES also lists eject-state questions (both resume states changed and both go with this device's save); they come after the save questions and count in the status bar. See `docs/cloud-states.md` section 7.

## 12. Review of the save sync (3.3.0)

The findings (B1, A1, S1 ...) are those of the independent review of a04f935a; status and commits: `round-b-spec/REVIEW-sync.md`. Nothing here has run on a device.

### 12.1 Plain language
- **Neo Geo and Neo Geo Pocket games** did not bring their saves down from the cloud. Now they do, on every way a save can arrive.
- **If slot. ends in the middle of a game** (the battery is empty, a crash), what you played up to the last half minute is still on the device. The next time you start that game, slot. puts it in your save folder first. If you played the game on another device in the meantime, you see "Two Versions of This Save" before the game starts. Until then the game waits in Cloud Saves with "The newest save isn't in your save folder yet".
- **If you left a game loaded and played it on another device,** coming back pauses the game and shows "Played on Another Device", with the device and the time when they are known.
  - *Eject and Use That One*: the game is ejected and the other device's save and resume point are put in place. Start the game again. What you had here is in Save Backups, the resume point in the autosave backups.
  - *Keep Playing Here*: nothing changes. After the eject slot. asks which one to keep, as before.
  - B, or no answer: the game stays in its menu, and the question comes at the next return.
- **You are never asked about a clock file** any more. It goes with the save.

### 12.2 Engineer level
- **What counts as "the save".** slot. treated one file, the `.srm`, as the game's save and everything else as an attachment. Some emulators write no `.srm` at all, so for them "is there a save?" was always answered with no. The rule is now a list per emulator, and the first file of it that exists is the main one. Think of a record whose primary key was assumed to be one column and is really one of several.
- **Two copies on the device.** The emulator writes slot.'s own copy (a working copy, saved every 30 seconds); your save folder gets it at the eject. The sync compares the folder with the server. After a crash the working copy is ahead of the folder, and the sync saw "nothing changed here" and downloaded over it. slot. already keeps a note of what it last saw in the folder and which working file that was. The sync now reads that note: a working copy that is newer than the note is an uncommitted change, and the game is left alone until it is committed.
- **Where a session starts from.** A three-way merge needs the common ancestor. When the folder has the downloaded save but the player goes on from the working copy, the recorded ancestor is wrong for that session. So after every launch, in every Sync Mode, the sync is told what the game really started from. If that was not made from the synced save, the next upload is a question.
- **Coming back to a loaded game.** One request compares the server's version tag with the one of the last sync. No lock is taken and nothing is written, so it can run beside an upload. The answer "eject and use that one" is carried out after the eject and behind its uploads, which by themselves never replace something another device made.
- **Trade-offs.** A game that crashed is not synced until it is started once (the alternative, writing to the folder in the background, could run into a folder that another program is changing). With the same save on both sides and two different clocks, this device's clock wins; the other one stays on the server in `_versions`.

### 12.3 Deep technical
- **B1.** `SaveKinds.mainExts(core)` = `srm` + `extraSaveExts`. Users: `SaveRestore.restore` (a set needs one of them; `Candidate.key.ext` names the listed one), `MirrorSource`, `BackupSource`, `BackupInfo.main` / `candidate`, `PreviousSave`, `LaunchRestoreEvents`, `SaveIndex.synced`, `CloudSource.checkSave`, `CloudMissingSave`. In `CloudSync`: `lookAtSave` (one stat, or one `PROPFIND` depth 1 of the core's folder when the core has more than one save file), `launchLook` per file, `noteKnown`, `updateFlags`, `pullOneMissing`, `offBase`, `listCopies` / `pullCopy` (every save file, the extension on the card). `pull` accepts a set without `.srm` when none is here. The fresh mark is per game; for a core with several save files it is lifted when all agree (`isWholeSave`, `afterGame`).
- **A failed download** of one file of a game installs none of it (`execute`, `cut`); before, only a cancel did that.
- **Adopted extras and the resume point.** `importBeforeLaunch` marks the state stale when a restored or downloaded extra file replaces another one and the state is not the one paired with it. Over progress that is nowhere but here (own file or own state newer than its print) it asks (`ExtraFile.use` = ASK).
- **A1.** `FolderCopies.ownNewer(own, print, tree)`: private file written since the print and with another hash than the print's. `AndroidSaves.ownNewer` adds that the folder has another content; it is false for the game that is loaded, and for GBA games with Share GBA Saves (their private copies stay behind on purpose). `CloudUi.isUncopied` = the stored ST10 flag or this; it is the engines' `isPaused`. `RetroArchStorage.copyOwnBack` runs before the cloud check of a launch: it copies the save files and the clock only while the folder still has exactly what the print says, no restore waits (adopt marker) and no takeover note is there. Just before its first write `CloudUi.copyingBack` marks the game unsent (`CloudSync.noteCopyBack`), so the mark is there when slot. ends or a copy fails half way; a failed copy throws nothing, and a clock that fails does not hold back the save. A file whose print says KEPT ("Resume where you left off", Clean Up's set-aside) was not made from the folder's: it is reported with the folder's content that is about to go, and when that is the synced save the game gets the FRESH_START mark as well, so its upload asks. This covers a launch that ended between the answer and `afterImport`. Where `copyOwnBack` does not run (Share GBA Saves, a folder that can't be read for a moment), `importBeforeLaunch` does the same: `StartedFile.seen` is null for a KEPT file, and its `keeping` callback tells the sync before a kept `.srm` is sent to the folder, because the write ends the note and the launch can still be cancelled (the mGBA / gpSP question). Why the unsent mark: the mirror is still at the base, and without the mark the file looks like an old private copy that was put into the folder (H1, OLD_COPY, "may be older"). `launchCheck` sees both sides: `Proceed` with nothing new in the cloud (the save goes up at the eject, or with the next sync when the launch is cancelled), else `Asks` with CHANGED_BOTH.
- **A save that was taken over** (`FolderSync/<core>/<stem>.taken-over`, from a "Game (folder)" name) is not "newer" for `RetroArchStorage.ownNewer`: it was not played on, so the game is synced like any other before its first launch, and that launch compares both. Until that launch and its eject, its latest save can be in slot.'s own storage only, and Cloud Saves does not say so.
- **Which working file a print means:** name, time and size (`FolderCopies.mark`), for `.srm` and `.rtc` and now also for `.nv`, `.mcr`, `.flash`, `.ngf` and `.sav`. Any other mark counts as written since, also when the device's clock was set back. A print of an earlier version has no mark for these; then the later time counts, until the next copy or launch.
- **After the import.** `importBeforeLaunch` returns a `StartedFile` for each save file: the last print's hash before this launch, the folder's bytes, the bytes the game starts from. `CloudSync.noteStartedFrom` sets the FRESH_START mark when the folder's file is the cloud base, the game starts from other content, and the print was not the base (so that content was not made from it).
- **Share Core Saves (GBA)** is noted there too, no longer before the import: the content counts as slot.'s latest when it equals (up to erased 0xFF padding, `SaveKinds.sameSave`) what the mirror has for one of the two cores and that was synced or is unsent. Otherwise, with the saves in another folder than at the last sync, the game is marked.
- **S1.** `CloudSync.movedOn` (base, then `seenAtLaunch`, then the sha of a `sha256-` ETag against the local file; device from the newest `_versions` name), `CloudStates.movedOn` (now also in MANUAL), `CloudUi.lookAtLoaded`, `ResumeLook` (one at a time; a look that did not reach the server is owed and repeated from `onNetwork`, at least 5 s later). `lookAtLoaded` runs only when the launch is over (`LaunchWindow.over`: the core plays and no check before a launch is open); a launch does its own look. The page is `CloudPages.movedOn`; the pause is `nativeAudioFocus(1)`, going on is `nativeAudioFocus(2)` (only out of the menu that the pause opened). EJECT sets `take` (60 s) and calls `nativeExitGame`; `onGameEjected` queues `CloudSync.takeCloud` and then `CloudStates.takeCloud` behind the eject's own uploads. If either fails, both sides are as they were and the usual question is there.
- **C1.** `CloudSync.clockFollows`, after the decisions of a plan: with an uploaded `.srm` the clock is uploaded, with a downloaded one downloaded, with an open question it waits, and `resolve` passes the answer. Same save on both sides: one-sided changes as before, both changed = upload (COPY to `_versions` first), OLD_COPY = download. No `.srm` on either side: left alone.
- **Known issue 2.** `resolve` and `pullCopy` lift the fresh and stale marks only when the answered file is the whole save or every save file is at its base (`saveSynced`).
- **D1.** `SaveRestore` does not write a file that is there already with that content; for `PRIVATE_ONLY` the marker callback gets only the changed keys, and `markStateStale` needs a save file among them.
- **E1.** `CloudMissingSave.source.fetch` and `CloudSource.fetch` throw on anything but 404 and "too large"; `SaveRestore` reports it and nothing is written.
- **A2.** `sav` is Nestopia's extra save file (Rust: `save_names/takeover.rs` `EXTS`). It is written only when the game unloads, so a crash loses it (as before). `StatePairing`: without a `.sav`, Nestopia pairs by the bare `.srm` hash, so the states of its cartridges still match. `LibraryIndex.matchLoose` ignores a file whose extension the game's core does not use: a GBA `Game.sav` beside a ROM is another emulator's.
- **Server.** No new kind of request; works with the server of `538813ce`. Nothing is deleted or moved there.
- **Tests:** `CloudSyncReviewTest` (all findings, each played through), `CloudStatesTraceTest.s1...` (16 ways of leaving and returning, five kinds of ETag), `CloudUiLogicTest`, `CloudPagesTest`. Local only: `/home/claude/rbt-saf/a1.kt` and `extras.kt` over the real `RetroArchStorage`.

### 12.4 Known limits
- **S2, not done:** the question pages show the device that made the cloud's save only when that is known from its resume state. The time is when it arrived on the server. A small description file beside every save would fix both; it is a change of the server's layout.
- After a crash, a game with Share GBA Saves is not held back from a sync; its next launch sorts out the copies by content.
- A game that crashed is synced again after its next launch, not before.
- **N5:** on a server whose ETags are not content hashes (rclone, other WebDAV; not `save_server.py`), a wake within the seconds in which this device's own sleep upload arrives can show "Played on Another Device" for its own save. Keep Playing Here is right then.
- **N8:** the "goes on from another save" mark is lifted by a sync that still finds the synced save in the folder. That could only happen in the moment between the end of a game and the copy of its save to the folder (about 0.1 s); the sync after a game waits longer than that.
- The look at a loaded game needs that the game was synced before. A first save that two devices made apart is asked about at the eject.

## 13. Sync Report and debug reports (3.3.0)

**Plain.** When a sync leaves something alone, the **Sync Report** now names it and says why, for example "Zelda.srm: another device changed it just now; the next sync takes it". Up to 10 are listed, then "... and N more.". Separately, if you turn on **ROM Sync > Sync Settings > Answer Debug Requests**, your PC can ask the handheld for its status and Debug Log; they are saved on your own server in `slot-saves/_logs/<device>/`.

**Engineer.** The engines already recorded one `who: why` line for each skipped item (they are log lines too, so they are not reworded). The report translates them at display time: a save's path becomes its file name, and the reason is looked up in a table; a reason that is not in the table is shown as it is, never dropped. The `_logs/` folder starts with `_`, so save sync, setup and Cloud Activity ignore it. Each answer replaces the last one, since the client cannot delete.

**Deep.** `CloudPages.reportText` adds "Left alone, nothing was changed:" after the failed lines, from `report.skipped + states.skipped`, one line each, at most 10 (`LEFT_ALONE_LINES`). `CloudPages.leftAlone` splits at the first ": " that starts a reason (lower case, or a manual save state count), so a colon in a title is passed over; table `LEFT_ALONE_WHY`, first match counts. Tests: `CloudPagesTest`. The debug report is not part of Cloud Saves' sync; it uses the ROM Sync request queue (`docs/debug-log.md`), and nothing is read or sent with Cloud Saves Off.

## 14. Sync Now on the MENU (3.3.0-test24)

Not tried on a device.

### 14.1 Plain language

**MENU > Sync Now** is the second row. It opens a page and starts at once: your saves and save states first, then your
games (ROM Sync). One line under the title says how it went, for example `Saves up to date. ROMs up to date.` A
message from your PC (a debug report, a request for a game) is added when there is room.

- **X** cancels. What has not started is skipped. Downloads that were already running before go on. Nothing is deleted
  or undone.
- **B** leaves the page and the sync goes on; a short message gives the result when it ends.
- **SYNC AGAIN** runs it once more. **DIDN'T SYNC** appears when something needs your attention.
- **DETAILS** (test25), while it runs and after, shows what slot is doing now (or why nothing moves), what is still
  queued, and the last sync lines of the log. It updates about once a second and changes nothing. Up and down scroll,
  **B** goes back. The server, your user name and your password are never shown there.
- **Up to date** is said only when everything was looked at and nothing is left over. If save states are on and could
  not be looked at, or something went to Didn't Sync, the line says so. A download or upload of a game that failed
  gives `ROMs: N failed, see Transfers` until you retry or clear it. If nothing moved but something will be tried again
  by itself (a file that changed while it was being looked at, say), it says `Saves: N left for later`.
- It respects **Wi-Fi Only**, **Only While Charging** and **Pause** for games, and turns no system on. ROM Sync's own
  **SYNC NOW** row (formerly "Check Now") is different: what it queues still downloads on mobile data and off the
  charger. Files queued by anything else wait, also while that download is going.
- If it can't start, the line says why: a game is loaded, Cloud Saves is not set up or is Off, the address is not
  accepted, or there is no network. If the server can't be reached, nothing is synced, games included.

The menu now has seven rows, so **About** is reached by scrolling.

### 14.2 Engineer level

Before this there were two separate buttons, one for save files and one for the game library. Sync Now is a
**coordinator** over the two existing jobs: it runs them one after the other, never side by side, and turns their
results into one sentence.

- **Order.** Saves and states, then ROMs. Both use the same server, so an unreachable server in the first part skips
  the second.
- **One run at a time**, like a mutex around the whole job. While it runs, the SYNC NOW rows of Cloud Saves and ROM
  Sync do nothing and show that a sync is running.
- **Nothing blocks on a question.** If the saves part needs your approval (the first-sync plan) or has a report to
  show, that opens in its own window over the page. The ROM part never asks: open questions are counted in the line.
- **"Manual" is not the same as "override".** The ROM part counts as an automatic run, so the data and power limits
  apply. ROM Sync's own row counts as a manual run, which skips Wi-Fi Only and Only While Charging (not Pause). The
  spec proposed making both rows obey the limits; the code keeps the old behaviour of ROM Sync's row.
- **The override belongs to the files, not to the run.** The transfer queue is shared, so "skip the data limits" is
  noted per file (a set in memory, keyed by operation and path), like a per-request flag rather than a global switch.
  Before this a global switch let a download that was already going carry other files over mobile data.
- **A summary must not default to success.** A part that did not run has no result, and no result is never read as
  "nothing to do". The end of the run is in a `finally`, so an error cannot leave the page "Running".
- **Cancel is cooperative.** It sets a flag that the next step checks, and stops the cloud save run through its usual
  cancel. A library listing already being read finishes, but starts no download.

**DETAILS** (test25) is a window onto the two jobs, like a status endpoint: it reads what is already in memory (the
current task, the transfer queue, the list of unsent saves and a short ring buffer of log lines) and never reads a
file. The log lines are redacted before they enter the buffer and again when shown, because a failure message from the
network layer can contain the server's name.

The line is at most 96 characters on two lines. When the three parts do not fit, the PC-request part is dropped.

### 14.3 Deep technical

**Native menu** (`crates/slot-android/src/runtime.rs`): `MENU_TEXT` has 192 entries (`191` = "Sync Now"),
`MAIN_MENU_ROWS = [1, 191, 2, 3, 48, 25, 31]`, `SYNC_NOW_ACTION = 67`. Row 1 pushes the action and closes the menu.
Back targets moved: Settings to row 5, About to row 6, Cart Studio to row 2 (`runtime/cart_library.rs`). The update
mark is drawn only when About is scrolled on screen (`scroll_offset == 1`). `MainActivity` routes 67 to
`SyncNowUi.open()`.

**Pure part** (`sync/SyncNow.kt`): `SavesPart`, `RomPart`, `RequestPart`, `SyncNowRefusal`, `SyncNowState`,
`SyncNowText` (`MAX = 96`), `SyncNowRun` (the coordinator, over the `SyncNowParts` port), `SyncNowPages` (page id
`sync-now`, at most four rows: SYNC AGAIN, DIDN'T SYNC, DETAILS, CLOSE; the SYNCING pulse row went in test25, the
`Running` value says it). **Android side** (`sync/android/SyncNowUi.kt`): re-renders once a second while running, and
while DETAILS is open.

**DETAILS** (test25, `sync/SyncDetails.kt`, page id `sync-details`): a `body()` page without rows, so up and down
scroll it. NOW is the cloud line of `SyncActivity`, then `RomRuntime.live` (file, percent, n of m) or the reason from
`RomRuntime.waitReason`. QUEUED is `CloudUi.pendingUploads()` (unsent save marks and unsent eject states, as last
counted by `countOwed`; opening the page asks for a recount; manual save states are not listed), then `RomQueue` items
that are not `DONE`, failed ones last; 20 lines, then `and N more`. RECENT is `SlotLog.recent` (`LogRing`, 15 lines):
INFO and above of the tags in `LogRing.TAGS`, so it works with the Debug Log off and starts empty with each app
process. `SyncDetailsText.clean` removes URLs, IP addresses, the password, the server's name and the user; short
names ("nas") and the first part of the server's name are replaced as whole words (`RemoteScrub`). New log lines per finished transfer: `cloud: uploaded|downloaded <file>` (saves),
`... the save state of <game>`, `... a manual save state of <game>`, and `RomQueueRunner`'s `uploaded|downloaded <file>`.

| Step | Call | Notes |
|---|---|---|
| Refusals, first match | `SyncNowRefusal.of` | playing, no url or user, mode Off, `CloudUiText.urlProblem`, no network |
| Saves and states | `CloudUi.syncForAll` | `startSync` with an `Asker` whose page is never shown; `Asker.result` carries the `SavesPart`; `handRuns > 0` gives `AlreadySyncing` |
| ROMs | `RomUi.syncNowPart` on `slot-rom-ui` | `refreshRequestsReport(start = false)`, `pass(manual = false, start = false)`, `follow(policy.ended(..))`, `startTransfers()` |
| Didn't Sync count | `CloudUi.recount()`, `didntSyncCount()`, `showProblems()` | |

`SavesPart.Unreachable` or a cancel gives `RomPart.NOT_CHECKED`. `cancelForAll()` returns false while a save-question
answer is being applied; the run is then not cancelled. X on the Cloud Saves page during the ROM part cancels the Sync
Now run.

| Part | Line, first match |
|---|---|
| Unreachable | replaces the whole line: `No network connection.` / `Tailscale isn't connected.` / `The server isn't answering.` / `The server can't be reached.`, each followed by `Nothing was synced.` |
| Saves | `First sync: answer its plan first`, `Saves were already syncing`, `Saves stopped: a game started`, `Saves cancelled, N left`, `Saves timed out, N left`, `Saves: N left for later`, `Saves up to date`, `Saves: N synced, K need your choice, P didn't sync`, `Saves didn't sync` |
| ROMs | `ROMs not checked`, `ROM list not read`, `ROM Sync is Off`, `ROMs: N failed, see Transfers`, `ROMs: N paused / wait for Wi-Fi / wait for the charger / queued`, `choose a ROM folder`, `a folder can't be read`, `not enough space`, `N need you`, `N questions in ROM Sync`, `ROM Sync is paused`, `ROMs up to date` |
| PC requests | `PC requests not read`, `Debug report sent`, `Debug report waits`, `N PC requests started` |

**Saves part** (`sync/SavesTally.kt`): game started, then stop reason, then (states on) no report = `Failed`, `busy` =
`AlreadySyncing`, `notRun` = `Failed`; games left without a stop or error = `Failed`. `P` counts both reports'
`errors`, the states' `problems`, and the `skipped` lines `ProblemText.parse` lists at once (not quiet, not retrying).
Retrying lines are `later`: not a failure, shown as `Saves: N left for later` only when
`synced`, `choose` and `failed` are all 0 (otherwise not mentioned). `SyncOutcome.NotStarted` (retired engine) is `Failed`. `ROMs: N failed` counts queue
items in `FAILED` whose error is not `Cancelled`.

**Wi-Fi and charger override** (`roms/RomQueue.kt`, `RomOwnRun` in `RomRuntime.own`): marked by `pass(manual = true)`
in `enqueue`, by Retry and Resume (every queued file of that game) and by the Server Library's Get.
`RomRuntime.waitReason` always uses `manual = false`; `RomTransferEngine` gets `own` and, while the reason is `WIFI` or
`CHARGING`, picks and continues only those files, then returns `WAITING`. Pause and a running game hold them too.
`RomQueueRunner` drops the marks when its run ends.

**Tests:** `sync/SavesTallyTest`, `roms/RomTransferTest`, `sync/SyncNowTextTest`, `SyncNowPagesTest`, `SyncNowRunTest`, `SyncDetailsTest`, `ui/MenuPathsTest`, Rust
`runtime/ui_feedback_tests.rs`. `SyncNowUi`, `CloudUi.syncForAll` and `RomUi.syncNowPart` are Android glue with no
JVM test.

**Known limits.** From reading the code, not from a device: the marks are in memory, so after slot is killed the
remaining files keep to Wi-Fi Only (as before). The PC's requests are acted on as they are every minute.

## 15. Timing of a save sync (3.3.0-test25)

**Plain.** The Debug Log now notes how long a save sync took and where the time went. Nothing about the sync changed.

**Engineer.** Each full or light run writes one `SAVES_PASS` line: how many server folder listings, how many save files
were read from the device, and how many other requests, each with its total time. A full run still reads every save
file; that line is what will say whether skipping unchanged ones is worth its risk.

**Deep.** `saves/cloud/SyncTiming.kt`: `PassTimer`, `SyncTiming.saves`, `TimedDav`. `CloudSync.Run` carries the timer and
wraps its client; `readLocal` counts `READ` when it calls `location.store.read`; `runAll` writes the line in a
`finally`. Launch checks, `syncGame` and `pushSnapshot` write none. Fields: [debug-log.md](debug-log.md), section 4.
