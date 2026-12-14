# Cloud Saves: WebDAV sync over your tailnet (slot AJ 3.0.17, task G; Sync Mode, personal preset, status icon, save states and safeguards 3.0.18)

Three levels in one file, as the project rule asks: (1) plain language for someone who just plays games, (2) for software engineers who do not know ROM hacking, (3) deep technical. Andrew's decisions are in `docs/saves-decisions.md`; the plan is `docs/plan-saves-3.0.17.md`; the save safety nets this builds on are in `docs/saves-export-backups.md`; the server is `tools/save-server/README.md`. Where the plan and the code differ, the code (and this file) is right.

Status: **not verified on device.** The Kotlin is never compiled where it was written; CI compiles it and runs the JVM tests. The device checklist is at the end (section 4). A few behaviours below are marked *intended 3.0.17 behaviour*: they are being finished in code by a parallel change (rclone probe with a new-files-only fallback, one 2 s launch deadline, password retype when the server changes, MOVE refused by `save_server.py`). If you read the code and it still differs, the code has not caught up yet.

**3.0.18 changes** (Sync Mode, personal preset): the sections below describe the 3.0.17 behaviour as **AUTOMATIC** mode; section 1.1 (plain), 2.1 (engineer) and 3.11 (deep) say what MANUAL and the preset change, and section 4.5 has the extra checklist. **Safeguards** (3.0.18, G1-G6: shrink guard, RESTORE PREVIOUS, verify after upload, clock check, per-game pause, server size warning) are in section 6 at all three levels, with their checklist in 4.7.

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

**Settings > Library > Cloud Saves.** Server address, user, password, device name, Sync Mode (Off / Manual / Automatic, see 1.1), Wait for cloud check (off by default: with it off the launch never waits, the check runs in the background and a newer cloud save is offered at the *next* launch), Test Connection, Sync Now, and a status line.

**Safety rules you can rely on.**
- Only `https://` addresses work (the address `tailscale serve` gives your PC). A plain `http://` address is refused, except one that points at the device itself.
- Your password is kept in a private file, never in settings backups, exports or the debug log.
- Switching to a different server or user starts over with a fresh first-sync plan (the old "last synced" memory belongs to the old server), and you retype the password.
- Saves bigger than 2 MiB are skipped, as everywhere else in slot.

### 1.1 Sync Mode (3.0.18): Manual or Automatic

Settings > Library > Cloud Saves > OPTIONS > **SYNC MODE** is one row that cycles **OFF, MANUAL, AUTOMATIC**.
- **MANUAL (the default for a new setup).** slot. talks to the server only when you press **SYNC NOW**, **TEST CONNECTION**, or answer a **CHOOSE SAVES** question. It never looks at the cloud when you start a game, never uploads when you eject, never syncs by itself after a library scan, and never offers a cloud save at launch. Good when you want full control or the server is often off.
- **AUTOMATIC.** Everything in the list above: eject uploads, launch checks, restore offers, background sync.
- **OFF.** Nothing at all, not even SYNC NOW.
- **A safety difference in MANUAL.** Because nothing checks the cloud when you start a game, slot. cannot know whether another device changed the save while you played. So if **both** this device and the cloud changed a game's save since the last sync, MANUAL always **asks** (Keep cloud / Keep this device / Keep both) and never lets the newer time decide. A change on only one side still syncs by itself when you press SYNC NOW.
- Upgrading from 3.0.17: if Sync was ON you stay on AUTOMATIC; if it was OFF you stay OFF. Only new setups start on MANUAL.

### 1.3 The cloud icon in the status bar (3.0.18)

When sync mode is MANUAL or AUTOMATIC and a server is set, a small cloud shows in slot.'s status bar (the row with the clock, Wi-Fi and Bluetooth), left of the Wi-Fi icon. It tells you what the last sync did, so you do not have to open Cloud Saves to find out.
- **Cloud with dots filling in:** a sync is running (SYNC NOW, an upload after eject, the background sync). A very quick sync still shows this for about a second.
- **Cloud with a check:** the last sync finished with no problems. It stays until the next sync or until you close the app.
- **Cloud with a slash:** the server could not be reached, the login was refused, or some files failed. It stays until a later sync works, so a slash after you came home means "your saves are not safely in the cloud yet".
- **Cloud with an exclamation mark:** the sync worked but some saves are waiting for your choice (Settings > Library > Cloud Saves > CHOOSE SAVES). It goes away when you have chosen for all of them.
- **No cloud:** sync mode is OFF, no server is set, or nothing has synced since the app started.
- Save states (section 5) count too: dots while a state goes up or down, a slash if one failed.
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
- **Launch must never block.** The launch check has a hard 2-second budget (*intended 3.0.17 behaviour*: one single deadline for the whole check, connect, TLS and reads together, not 2 s per step). Failure or timeout means "launch anyway", and the game is *marked*: if you then play and save, the next sync **asks** instead of letting a newer timestamp overwrite a cloud save you never saw.
- **Offline-first and quiet.** Failures are silent apart from the status line and, for the launch check, one "Cloud saves not checked" toast. Sync does not run while a game runs. The exit upload goes to a background executor and swallows its errors.
- **Credentials.** Kept in the private SharedPreferences file `slot-cloud` (not the JSON settings that get backed up to the save folder, not Export). A redactor strips the password, `Authorization:` headers and `user:pass@` URLs from every log line.
- **Trade-offs.**
  - The cloud copy's "time" is the upload time the server records, not when the save was made on the device, so "both changed, newest wins" compares an upload time with a local file time. Good enough for the auto-pick; anything doubtful is asked.
  - One shared GBA save (Share Core Saves) is keyed by the game's own core folder; it is not specially merged.
  - Two devices need distinct device names so `_versions/` entries are attributable.
  - Server-side `_versions/` is never pruned automatically.

### 2.1 Sync Mode (3.0.18)

A tri-state setting replaces the boolean toggle: `OFF` (no network at all), `MANUAL` (request/response only: every network action starts from a user tap) and `AUTOMATIC` (also event-driven: launch hook, exit hook, post-scan job). It is the difference between a sync *tool* and a sync *daemon*. The reason for the conflict rule: the three-way merge normally trusts a "newest wins" tie-break only because the launch hook has just compared against the server. In MANUAL there is no such hook, so every play session is, in effect, the existing "launched unchecked" case, and that case already means "ask, never auto-pick". MANUAL therefore reuses it for all games rather than adding a new rule. Cost: more questions when two devices diverge; benefit: no silent overwrite of a save the player never saw.

### 2.2 The cloud status icon (3.0.18)

A small state machine (`CloudStatusMachine`) is the single source of truth: the sync code writes to it on the network thread, the status bar reads it every 100 ms on the UI thread, much like a progress property observed by a view. It holds three facts: how many syncs are running, the last result (none, done, error) and how many conflicts wait. The icon is derived from them: running gives SYNCING, otherwise an error shows ERROR, otherwise waiting conflicts show ATTENTION, otherwise DONE. A result is kept until the next sync replaces it, because a status light that fades hides exactly the failure you want to notice; an error is only replaced by a later success. Trade-off: no background reachability probe, so the icon says "the last attempt failed", not "the server is down now". In MANUAL mode that is the only honest answer, since nothing is allowed to talk to the server on its own.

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
| both differ from B, `launchedUnchecked` (or MANUAL) | ASK | never auto-pick |
| both differ from B, device clock skewed > 2 min (3.0.18, G4) | ASK (`CLOCK_SKEW`) | the times cannot be compared |
| both differ, an mtime is 0 or they are equal | ASK | |
| both differ, local newer | LOCAL_WINS | as PUSH; toast says the cloud's older copy is in `_versions/` |
| both differ, remote newer | REMOTE_WINS | keep local copy in `_replaced/` first (if that fails, no download), then pull; toast says where |
| any PULL / PUSH / LOCAL_WINS / REMOTE_WINS whose new copy is much smaller than the one it replaces (3.0.18, G1) | ASK (`SHRINKS`) | see 6.3 |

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

### 3.11 Sync Mode and the personal preset (3.0.18)

**Mode.** `SyncMode { OFF, MANUAL, AUTOMATIC }` in `CloudPrefs.kt`, stored as `syncMode` in the private `slot-cloud` file. Migration in the `mode` getter: no `syncMode` and a boolean `enabled` present (3.0.17) gives AUTOMATIC if true, OFF if false; neither present gives MANUAL. Writing `mode` removes the old `enabled` key. Derived: `enabled = mode != OFF`, `automatic = mode == AUTOMATIC`, `configured = enabled && url && user` (SYNC NOW, TEST CONNECTION, the engine, conflict dialogs), `autoConfigured = automatic && configured`. `exportableSettings()` now emits `syncMode` instead of `enabled`.

Gated on `autoConfigured` in `CloudUi`: `beforeLaunch` (launch check, restore-from-cloud offers, background check), `onGameExited` and the `CloudEvents` enabled callback (exit push), `afterLibraryScan` (refresh flags and background sync). Gated on `configured` only: `engine()`, `syncNow`, `testConnection`, conflict flows. The `SYNC NOW` toast for OFF is "Sync mode is OFF: choose MANUAL or AUTOMATIC (OPTIONS)." `CloudUiText.page` shows "Sync OFF." / "Sync MANUAL (only SYNC NOW)." / "Sync AUTOMATIC, wait for cloud check ON|OFF."; the wait row is only meaningful in AUTOMATIC.

**Conflicts in MANUAL.** `CloudSync` takes `manualMode: () -> Boolean` (CloudUi passes `{ !prefs.automatic }`, read each plan so a mode change applies at once). `buildPlan` passes `launchedUnchecked = stale || manualMode()` to `CloudDecide.decide`, so both-changed with a base always gives `ASK`. The conflict reason is `MANUAL_MODE` (3.0.18 review fix; worded "Sync mode is Manual: choose which to keep.", never the "times cannot say" text of `CHANGED_BOTH`) unless the game also has a real stale mark (`UNCHECKED`) or was never synced (`NEVER_SYNCED`). `marks` are not set in MANUAL (no launch check is attempted), which is why the rule is applied at decision time, not by marking. Tests: `CloudSyncTest.manualModeAlwaysAsks...`, `manualModeStillPushesAndPullsOneSidedChanges`, `CloudPrefsTest` (migration, derived flags, preset), `CloudUiLogicTest.syncModeTexts`.

**Personal build preset.** `assets/personal/cloud.json`: `{"url": "https://pc.example.ts.net", "user": "andrew", "deviceName": "Thor", "password": "..."}` (`deviceName` and `password` optional; `password` is for a personal APK that is never published, because anyone with the APK can read it; `CloudPreset.toString` hides it, `applyPreset` stores it in the private prefs and refreshes the log redactor). `CloudPreset.parse` (pure, `CloudPreset.kt`) returns null for non-JSON, a missing url or user, or an address that fails `WebDavClient.checkUrl` (https only; http only to loopback; no userinfo). `CloudUi.init` calls `prefs.applyPreset(...)` while `presetApplied` is false: it fills url, user and device name only if the address is still empty, and sets `presetApplied` in the private prefs (also when the address was already set), so clearing the account later is not re-filled. No asset (the GitHub build) is a no-op and does not set the flag. Nothing sensitive is logged ("personal preset applied" only). Build recipe: `tools/fork-dev/personal-apk/make-personal-apk.sh` takes an optional fourth argument or `PERSONAL_CLOUD_JSON`, default `E:\Projects\slot-for-kpa\personal\cloud.json` (`/mnt/e/Projects/slot-for-kpa/personal/cloud.json` under WSL) if that file exists, validates it (https; a password key is allowed and noted) and adds it as `assets/personal/cloud.json` before aligning and signing. The file is never committed (`personal/` is gitignored; the repo holds only example values).

### 3.12 Status bar cloud icon (3.0.18)

**Files.** `saves/cloud/CloudStatus.kt` (pure; `CloudIndicator { HIDDEN, SYNCING, DONE, ERROR, ATTENTION }`, `CloudStatusMachine`, `CloudStatusHub`), `SlotStatusIndicators.kt` (glyphs and drawing), small hooks in `CloudUi.kt` and `CloudEvents` (end of `CloudSync.kt`). Tests: `CloudStatusTest` (13 cases, injected clock). There is no Rust change: the shelf's Wi-Fi, Bluetooth and app icons are Android views (`StatusGlyph`, vector paths on a 24 grid) laid out over the GL surface, not drawn by `slot-ui`, so the cloud icon follows that path. The Thor has no separate lower-screen status bar in this code.

**Machine.** `begin()` (running++, remember start), `finish(outcome, pending)`, `abort()`, `tracked(pending, block)`, `checkFailed()`, `succeeded()`, `setPending(n)`, `reset()`, `indicator(enabled)`. `finish` maps `SyncOutcome`: `Done` with an empty `report.errors` is DONE, with errors ERROR; `Unreachable(any DavFailure)` is ERROR (Network, Tls, Unauthorized, Forbidden, ServerError and the rest all mean "not in sync"; the icon does not distinguish them, the toast and the Cloud Saves status line do); `NeedsFirstSyncConfirmation`, `GameRunning`, `AlreadyRunning`, `NotStarted` are not results and only end the running state. `tracked` also turns an exception into ERROR and rethrows. SYNCING lasts while `running > 0` and until `start + MIN_SYNCING_MS` (1200 ms), so a 50 ms sync is visible. `indicator(false)` is HIDDEN but the state is kept, so switching OFF then MANUAL again shows the old result. `ATTENTION` needs a good result and `pending > 0`; an ERROR is never hidden by pending conflicts.

**Where it is driven.** `CloudUi.syncAll` (SYNC NOW, first sync, background sync after a scan) wraps `e.sync.syncAll` in `tracked`, passing `sync.pendingConflicts().size`. `CloudEvents` (exit push, AUTOMATIC only) wraps `syncGame` the same way (new optional `status` parameter, default null so the existing tests are unchanged). `beforeLaunch` (AUTOMATIC only): `CloudMissingSave.Result.Unreachable` and `LaunchCheck.NotChecked` call `checkFailed()`, `LaunchCheck.Pulled` calls `succeeded()`; `Proceed` changes nothing because it does not prove the server answered. `resolve` calls `setPending`. `engine()` calls `reset()` when the server or login changed. `CloudUi.init` sets `CloudStatusHub.enabled = { prefs.configured }` (mode is not OFF, URL and user set), read on every status refresh (a SharedPreferences map lookup, no IO).

**Drawing.** One `StatusGlyph` (`cloud`) first in the right-hand group (before Wi-Fi), same 20 px square, stroke weight and shadow as its neighbours, white (black on a light bar like the others). Feather's cloud outline `M18 10h-1.26A8 8 0 1 0 9 20h9a5 5 0 0 0 0-10z` plus one mark: `CLOUD_SYNCING` three dots with minimum levels 1, 2, 3 (the existing Wi-Fi level mechanism: unlit parts drawn at 15%), the pulse sets `level = (elapsed / 250) % 4`; `CLOUD_DONE` a check; `CLOUD_ERROR` a slash `M3 3L21 21`; `CLOUD_ATTENTION` an exclamation mark. `StatusGlyph.glyph` became a settable property that invalidates. The group takes one more 20 + 5 px at the right; at the narrowest canvas (551 wide, 12 px edges) the clock, the app icons on the left and Wi-Fi, Bluetooth and battery on the right still leave room, but this was checked by arithmetic only.

**Save states.** `CloudStatesUi` wraps its `syncAll` (after a save sync) and `pushAfterExit` (eject) in `CloudStatusMachine.trackedPart(failed = errors not empty, skipped = notRun != null)`: SYNCING while it runs; errors give ERROR; skipped changes nothing (plain `abort`); a clean run only ends the running state and turns NONE into DONE, never ERROR into DONE (a state part is a follow-up of a save sync and must not hide that sync's failure). The launch check and the background prefetch are not tracked (they report no errors). Tests: five `CloudStatusTest` cases.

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
1. **Connect.** Settings > Library > Cloud Saves > SERVER AND LOGIN: address `https://<pc>.<tailnet>.ts.net/`, user, password, device name (unique per device). Try an `http://` address once: it must be refused with the tailscale hint. TEST CONNECTION should say it works.
2. **First sync plan.** Leave SYNC MODE on MANUAL (or AUTOMATIC), then SYNC NOW. Expect a plan dialog first ("N saves on the server match games in your library..."), nothing written yet. Confirm. Check `data/slot-saves/<Core>/` on the PC has your `.srm` files.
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

### 4.5 Checklist for 3.0.18 (Sync Mode and preset)

1. **Default.** Fresh setup: OPTIONS shows SYNC MODE: MANUAL. Press the row: OFF, then MANUAL, then AUTOMATIC (a toast says what each does).
2. **MANUAL is quiet.** With MANUAL, start and eject a game with the server running: no "Cloud saves not checked", no upload (server file unchanged), no restore offer at launch for a game with no local save. Library rescan: no network.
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
4. **Server off.** Stop the server, press SYNC NOW (or use AUTOMATIC and eject a game): the icon becomes a slashed cloud and stays. Start the server, SYNC NOW: dots, then the check.
5. **Wrong password.** Same slashed cloud; fixing the password and syncing clears it.
6. **Conflict.** Make a both-changed conflict, SYNC NOW, answer LATER: an exclamation mark cloud. Choose KEEP CLOUD for all of them: it becomes the check.
7. **AUTOMATIC.** Start a game with the server off: after "Cloud saves not checked" the icon is slashed; with it on again, a successful eject push turns it to the check.
8. **Narrow screen.** On the Retroid Pocket Classic (551 wide) the icon fits with Wi-Fi and Bluetooth on and shows no overlap with the battery or the clock.
9. **Light theme.** On a light console bar the icon is black like its neighbours.
10. **States.** AUTOMATIC with SYNC SAVE STATES on: eject a PlayStation game; the dots stay while the state uploads, then the check. Stop the server and eject again: slashed cloud.

---

## 5. Save states (3.0.18)

Full write-up at three levels, with exact files and code paths: `docs/cloud-states.md`. In short:

**Plain.** With SYNC SAVE STATES on (Cloud Saves > OPTIONS, on by default), the snapshot slot. makes when you Save and Eject also goes to your server, after the save and in the background, and your other device picks it up with the save so the game resumes at the same moment. A snapshot is only used with the save it was made with, on the same emulator, for the same game; a newer snapshot on the device is never replaced; the one replaced is kept and UNDO CLOUD STATE puts it back; a snapshot that does not load leaves the game starting from its save, untouched.

**Engineer.** A separate engine (`CloudStates`: own lock, thread, index, 64 MiB cap, 10 min transfer budget, streaming HTTP; it follows SYNC MODE and feeds the status icon and the SYNC NOW message) syncs `<states folder>/<Core>/<stem>.state.auto` with `slot-saves/_states/<Core>/<stem>.state.auto` plus a `.meta` sidecar naming the state's hash, its ETag, when it was made, and the hash of the save it goes with. Three-way with a base; both changed: newer "made" time wins; pairing guards every pull and push; no `_versions/` (the save is versioned and is the source of truth), conditional PUTs, no delete. A one-shot marker tells the launch import to resume a cloud state that came with a just-restored save. MANUAL mode: automatic entry points take `automatic = true` and do nothing.

**Deep.** See `docs/cloud-states.md` section 3 (layout, sidecar format, decision table, index records, marker verdicts in `importBeforeLaunch`, the native `"state"` exit flag and `resume-failed.once` note, threads, tests).

---

## 6. Safeguards (3.0.18, G1-G6)

Approved by Andrew for 3.0.18 (2026-12-13). Two related safety nets already existed before these: nightly server snapshots (`tools/save-server/snapshot.py`, "G7") and UNDO CLOUD STATE ("G8", section 5). Status: **not verified on device**; the pure logic is unit-tested, the Android glue is compiled by CI only.

### 6.1 Plain language

- **A suspiciously small save never replaces a real one by itself (G1).** If a sync would replace a save with one that is much smaller (less than half the size of a save of 1 KiB or more, or anything under 16 bytes), slot. does not do it. It asks you instead, in CHOOSE SAVES, and shows both sizes: "the newer one is much smaller than the other (it may be cut short or blank)". This works both ways: uploads and downloads, and also when "newest wins" would otherwise decide. Save states have a gentler rule (their size changes a lot by itself): a state under 1 KiB never replaces a bigger one.
- **RESTORE PREVIOUS (G2).** Before slot. ever downloads a cloud save over yours, it backs yours up (a "cloud" backup in Save Backups). Now there is a quick button for it: **RESTORE PREVIOUS** in the CHOOSE SAVES question, and in the SYNC NOW report when a sync downloaded over a save on this device. It asks first, then puts your previous save back. The save you have at that moment is backed up first, so even this can be undone. Nothing is deleted. If cloud sync is on for that game, the next sync uploads the restored save (the cloud copy goes to `_versions/`).
- **Every upload is checked (G3).** After slot. uploads a save, it makes sure the server really has that exact save (with your own save server this costs nothing extra; with other servers it reads the file back once). If not, the sync reports an error and slot. does not mark the game as synced; nothing is removed anywhere. Save states are checked without downloading them again.
- **Clock check (G4).** "Newest wins" only works if the clocks agree. slot. compares this device's clock with the server's at TEST CONNECTION and at the start of every sync. If they are more than 2 minutes apart, the Cloud Saves page and the SYNC NOW message warn you ("This device's clock is 10 min behind the server's: fix the date and time"), and until it is fixed, a save (or save state) changed on both sides is never decided by time: saves ask, states are left alone.
- **Pause one game (G5).** Save Backups (shelf Select menu, then Y; or the pause menu) has a new row **CLOUD SYNC: ON / PAUSED**. Paused means slot. leaves that game completely alone: SYNC NOW, the launch check, the upload after eject, the background sync and save states all skip it, and the sync report counts it as "paused". Pausing never deletes or resets anything; turn it back ON and the next sync compares it as usual.
- **Server size warning (G6).** At TEST CONNECTION and once per session at the first sync, slot. asks the server how full it is. If it holds more than 1 GiB, has less than 500 MiB free, or less than 10% of its space free, you get one message and a line on the Cloud Saves page telling you to prune old copies in `slot-saves/_versions` by hand on the server or move its data folder to a bigger disk. (slot. never deletes anything on the server itself.)

### 6.2 Engineer level

- **G1 shrink guard** is an invariant on the *transition*, not on either copy: the three-way merge decides *which* copy is newer, and the guard vetoes a decision that would replace substantial data by much less of it. It turns the action into the existing ASK path with a new `ConflictReason.SHRINKS`, so the player sees the usual Keep cloud / Keep this device / Keep both question, with both sizes. The rule is a pure function with named thresholds (`ShrinkGuard`). It needs both sizes: when a listing lacks a size, one GET fills it in; a download whose size changed after the listing is re-checked after the GET. Trade-off: a legitimate big shrink (a game that compacts its save, a deliberate new game) needs one tap.
- **G2 RESTORE PREVIOUS** reuses the "cloud" backup every download already takes (it is the same bytes `_replaced/` keeps for a REMOTE_WINS). It picks the newest such backup whose main save differs from the current one and restores it through `SaveRestore`, the same path as Save Backups > RESTORE (back up current first, write, adopt marker). It never deletes. It is local only: the cloud copy is not touched, and the normal three-way merge then sees "only this device changed" and uploads it (with the cloud copy kept in `_versions/`).
- **G3 verify after upload** is "read your writes": the PUT's 2xx says the server accepted bytes, not that it stored the right ones (proxy bugs, a full disk on a sloppy server, a concurrent writer). With `save_server.py` the ETag *is* `"sha256-<hex>"` of the stored file, so comparing it with the local hash is free; with opaque ETags (rclone) one GET (capped at 2 MiB) and a byte compare. Only a verified upload records the base (the "last synced" hash); a failed check leaves the base as it was, so the next sync re-compares instead of trusting the upload. For states (up to 64 MiB) the check is one PROPFIND of the file (size, ETag unchanged since the PUT, sha when the ETag carries one) and a read-back of the small sidecar; the sidecar is only written after the file checks out, so other devices never take an unverified state.
- **G4 clock check.** The server's `Date` header (every HTTP/1.1 server sends one) gives server time; the device time is the midpoint of the request (`ClockCheck.skewMs`, an injectable clock). Over 2 minutes apart, newest-wins is disabled for the run: both-changed saves ask (`ConflictReason.CLOCK_SKEW`), both-changed states are `UNDECIDED`. One-sided changes still sync, since they never use time. The launch check reuses the last measured skew (no extra request inside the 2 s budget).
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

**G4.** `ClockCheck.skewMs(serverDate, sentAt, receivedAt) = serverDate - (sentAt + (receivedAt - sentAt) / 2)`, null when `serverDate <= 0`. `skewed(s) = |s| > MAX_SKEW_MS (120 000)`. `measure(dav, clock)` = timed `options()`. `CloudSync.checkClock()` runs at the start of `syncAll` (after the lock, before the first-sync plan) and `syncGame`; a failed OPTIONS keeps the previous value, a server without `Date` sets it to null (no restriction). `clockSkewMs`/`clockSkewed()` are public; `SyncReport.clockSkewMs` is copied in and `summary()` adds ", device clock off by N min". `CloudDecide.decide(..., clockSkewed)` treats a skew like `launchedUnchecked`; the reason is `CLOCK_SKEW` (unless never synced, unchecked, or MANUAL, which keep their reasons: `NEVER_SYNCED`, `UNCHECKED`, `MANUAL_MODE`). States: `CloudStates(clockSkewed = { sync.clockSkewed() })`, `StateDecide.decide(..., clockSkewed)` -> `UNDECIDED` for both-changed. TEST CONNECTION measures around its own OPTIONS and pushes the value into the engine. The page warning is stored as `clockWarning` in `slot-cloud`, and (review fix) the skew itself as `clockSkewMs` while it is over 2 minutes: `CloudPrefs.rememberClockCheck(skew)` stores it (or removes it and the warning on a clean check or a server without `Date`), `CloudSync(initialClockSkewMs = prefs.clockSkewMs, onClockCheck = { prefs.rememberClockCheck(it) })` seeds a new engine with it, so the launch check (saves and states) refuses newest-wins after an app restart before any sync of the session has measured again.

**G5.** `CloudPrefs.isPaused(core, stem)` / `setPaused` / `pausedCount`, key `pausedGames`: `core<TAB>stem` lines (names with tab/newline refused, empty refused), exact case, not in `exportableSettings()`. Engines take `isPaused: (core, stem) -> Boolean`. `CloudSync`: `runAll` and `buildPlan` skip and list (`SyncReport.paused`, `FirstSyncPlan.paused` + message), `syncGame` returns `Done` with `paused` and no I/O, `launchCheck` -> `Proceed`, `backgroundCheck` returns; `resolve` (an explicit choice) is still allowed, deliberately (review item 7): a choice the player makes in CHOOSE SAVES for a game paused after the question was asked is carried out, because pausing means "do nothing by yourself", not "refuse what I tap". Two edges of the pause key: it is core folder + save stem, so a game is paused per core (pausing it under mGBA does not pause the same ROM under gpSP), and with Share GBA Saves the mirrored copy under the other core is not covered by the pause (the launch check already skips shared GBA saves). `CloudStates`: `syncAll` lists in `StateReport.paused`, `pushAfterExit` -> `notRun = "cloud sync paused for this game"`, `launchCheck` -> null, `prefetch` returns. Glue: `CloudUi.beforeLaunch` returns before `CloudMissingSave` and the launch check, `onGameExited` before the push. UI: `SaveUi.cloud: SaveBackupsCloud?` set by `CloudUi.hookSaveBackups()`; `backupsHome` adds a `stay` row `CLOUD SYNC: ON|PAUSED` when a server address is set; tapping toggles and toasts.

**G6.** `StorageCheck.measure(dav)`: `quota()` when it returns a usable value, else BFS from `slot-saves` with `propfind(dir, 1)`, summing `size > 0` of files, at most `MAX_LIST_FOLDERS` (400) folders (then `partial = true`); `slot-saves` missing -> 0. `warning(use)`: used > `USED_WARN_BYTES` (1 GiB), free < `AVAILABLE_MIN_BYTES` (500 MiB), or free < `AVAILABLE_MIN_PERCENT` (10) % of used + free. Glue: `checkStorageOnce` at the start of `CloudUi.syncAll` (SYNC NOW, first sync, background sync), once per session (`storageChecked`, reset on account change and when the measure failed), one toast; TEST CONNECTION always measures and prints `CloudUiText.storageText`. Stored as `storageWarning`; the page shows clock and size warnings (and "N games paused (Save Backups).") on one line.

**Tests.** `CloudGuardsTest` (thresholds, pick, ETag/state checks, skew math with an injected clock, quota and listing fallback with `FakeWebDav`, pause prefs, glue texts); `CloudSyncTest` `g1*` (pull, push, newest-wins both ways, resolve and a modest shrink, the launch check returns `Asks`), `g2*` (restore previous, refusal when the backups changed), `g3*` (GET after PUT on opaque ETags, none on sha ETags, mismatch with both styles: error, base kept, `_versions` kept), `g4*` (skew asks and reports, within 2 min or no Date keeps newest-wins, OPTIONS first), `g5*` (skipped everywhere, resumed later, first-sync plan); `CloudStatesTest` `g1g4DecisionTableAdditions`, `g5APausedGameMovesNoStateAnywhere`, `g3AStateUploadIsCheckedByPropfind...`, `g4ASkewedClockLeavesBothChangedStatesAlone`; `WebDavClientTest` fixture 01 reads `Date`. `FakeWebDav` gained `serverDate`, `mangle` (a server that stores other bytes) and `quotaReport`.

**Known limits.** The clock check measures this device against the server, not against the other device that wrote the cloud copy (that device's own syncs check its clock). A legitimate large shrink asks once. RESTORE PREVIOUS restores the local save only; an older *cloud* version is in `_versions/` (or the server snapshots). Pause state and the warnings live in the private preferences: an uninstall without keeping data forgets them.

## 7. Clean Up Save Names (slot AJ 3.0.19)

### 7.1 Plain language
If two ROM files of the same game (or two games) once had the same file name, slot. gave the first one the plain save name and the second one a name with a code in it, like `Game [1a2b3c4d]`. slot. never forgot that first ROM, so even after you moved or deleted it the second one kept the code name, and then its saves did not match the same game on another device. **Library > Clean Up Save Names** fixes that. It first shows which games would get their plain name back and which ROMs slot. has forgotten. On CLEAN UP it copies the saves, save states and state pictures to the plain name. Nothing is overwritten and nothing is deleted: the old files stay. A game whose plain name already has files (for any of the cores that share its saves, such as mGBA, gpSP and Gambatte) is listed as "needs your choice" and left alone, and so is a game whose folders slot. cannot read. It does nothing while a game is running. If it stops half way, run it again: the copies it already made are recognised and it carries on. After the cleanup, run SYNC NOW: slot. forgets what it knew about the plain name, so Cloud Saves asks before it replaces anything.

### 7.2 Engineer level
`SaveNames.tsv` is a small registry (family, ROM uri, stem, assigned name) that makes save file names unique per "save family" (cores whose saves meet, like the Game Boy and GBA cores). Rows are only ever added, so a ROM that is gone still owns its plain name. The planner (Rust `save_names::plan`) only proposes a fix when the game's own row is hashed AND every row that holds the plain name in its family belongs to a ROM that is not in the library, and never when two library games want the same plain name. `apply` re-reads the file under the registry lock, re-checks each fix, drops only those stale rows, points the game's row at the plain name and replaces the file atomically. Kotlin (`SaveNameCleanup`) does the file work around it: preview, copy create-only, then apply only for games whose every copy worked. The server is not touched: the old hashed names stay there. After a rename `SaveBackupsCloud.nameCleaned` clears the cloud base (hash, etag, time) of every save entry of the plain name in the family, marks it "launched unchecked" (`CloudMarks.markStale`) and calls `CloudStatesUi.forgetKey` (`StateIndex.forget`: eject base, pairing, hash, declined choice), so the next sync sees a key with no history: if the device and the server copies differ it asks (NEVER_SYNCED), and a one-sided change is not applied silently.

### 7.3 Deep technical
- JNI: `MainActivity.nativeSaveNamesPlan(storage, libraryJson)` (`[{core,uri,stem}]` in, `[{family,uri,stem,hashed,plain,stale[]}]` out, `[]` on any problem, never writes) and `nativeSaveNamesApply(storage, fixesJson)` (URIs changed). Menu action 59, Library row 10 (`MENU_TEXT[174]`).
- Planner rules: `same_family` includes legacy 3-column rows (empty family). Plain name wanted by two library games: skipped. A stale claimant row is removed only for the fix that needs it.
- Files copied, per game: `<hashed>.srm/.rtc` + core extras (`SaveKinds.extsFor` of the folder's core) in the save location and in private `Saves/<Core>/`; `<hashed>.state`, `.state.auto`, `.state1-9` and each one's `.png` in private `States/<Core>/` and the chosen states folder. The places are built for the game's core and every sibling of its save family (`SaveNameCleanup.familyFolders`, the same table as Rust `family()`): mGBA/gpSP/Gambatte, FCEUmm/Nestopia, Snes9x/bsnes, Genesis Plus GX/PicoDrive. Existence of the plain name is checked case-insensitively in every one of those places; a folder that cannot be resolved or listed (`AndroidSaveLocator.locationStrict` / `statesStoreStrict` throw instead of returning null, and a list error of any kind) counts as "exists" and blocks the game. Copies use `SaveStore.write(createOnly = true)`, the mtime is kept where the store allows it.
- Partial copies (review fix): `SaveStore` cannot delete, so a failed copy or a declined apply leaves the files it already made. A plain-name file that is byte-for-byte equal to its hashed twin in the same place is recognised as ours on the next preview (it neither blocks nor is copied again); any other content blocks. The result text says "copies already made are recognised, so running Clean Up again continues".
- Leftovers (rounds 2 and 3): the copy journal `filesDir/Saves/CleanupJournal.txt` (`FileCleanupJournal`, one `key<TAB>size<TAB>sha256` line per file) records every plain-name file Clean Up itself created and the size and sha-256 of the bytes it wrote. The key is `<store identity>|<dir>/<name>`, the store's REAL identity (`SaveStore.identity`: canonical path or tree URI), so a changed chosen folder never matches an old key. A plain-name file counts as our leftover (of a failed copy or a declined apply) ONLY while its content equals the recorded bytes, or is a strict prefix of them proven against the hashed twin while the twin still holds those bytes (a short SAF write; if the twin has moved on, the short file blocks and the player chooses). Anything else, a file the game has written to included, blocks. The refresh overwrite re-checks that condition right before writing. When write() fails or throws, the key is removed unless the file now holds exactly our bytes. After a successful rename every journal key of the game's plain names (all places, our copies included) is removed, and an `apply()` that throws counts all games as failed without throwing.
- Clean Up and cloud runs (round 3): the CLEAN UP execute runs inside `CloudRuns.control.exclusive { }` (a read-write lock: cloud runs share the read side, Clean Up takes the write side). A run in progress makes it refuse with the "cloud sync is running" text; a run that starts meanwhile waits until Clean Up has finished. Launch checks and ejects are outside runs and never wait.
- Clean Up is also refused up front while a cloud run is in progress (`SaveNameCleanupText.refusal`), in the menu action and in the CLEAN UP handler.
- Running game (review fix): `isPlaying` is checked in the CLEAN UP handler, at the start of `execute` and before every game; if a game runs nothing is copied or changed (`Result.gameRunning`).
- Rust (review fix): `plan` puts the game's own family (`family(core)`) in `Fix.family` (not its row's column, empty in a 3-column row) and `apply` matches the own row with `same_family`, so a legacy row can be fixed while a family-column claimant is stale.
- Not done on purpose: no deletion of old files or server objects, no run at scan time (button only), no matching of ROMs by hash. An unmounted SD card makes its ROMs look absent; the only protection is that a game is renamed only when nothing exists under the plain name.
- Tests: 9 Rust (`save_names::tests::cleanup_*`), 22 JVM (`SaveNameCleanupTest`: sibling-core folder, state pictures, unlistable folder, partial copy and retry, declined apply, running game, rename hook), the Library row test in `ui_feedback_tests`.


## 8. Sync timeout and CANCEL SYNC (slot AJ 3.0.19)

### 8.1 Plain language
Settings > Library > Cloud Saves > OPTIONS has a new row, **SYNC TIMEOUT**, that cycles 30 s, 1 min, 2 min (the default), 5 min, 10 min and NONE. It is the longest one sync run may take, whether you pressed SYNC NOW or slot. synced in the background; save states count too. When the time is up the sync stops between two games, tells you what it did and what is left ("Timed out after 2 min: 5 saves synced, 12 left, press SYNC NOW to continue."), and the next sync carries on from there. While a sync is running, the Cloud Saves page shows **CANCEL SYNC**, which stops it the same way at once. Nothing is lost or half written: a game that was not finished is simply not marked as synced. Starting a game or quitting one is never held up by this, and the setting stays on the device (it is not exported or backed up). The status bar icon takes no taps, so cancelling is done from the Cloud Saves page.

### 8.2 Engineer level
One cancellation token (like Go's `context.Context` or Kotlin's `Job`) represents a run. The time cap and the cancel button are the same thing: both just make the token say "stopped". The engines never get interrupted in the middle of a file: they ask the token between games and simply stop starting new ones. A request that is already on the wire is cut off by closing its socket (the thread blocked in a read gets an exception right away instead of waiting for its own timeout), which the engine sees as an ordinary failed request: the download goes to a temporary file that is deleted, and no "synced" record is written for that game, so the next run decides it again from scratch. The token travels in a thread-local, so nothing in the WebDAV code had to change shape, and code outside a run (the launch check, an eject) has no token and is never affected.

### 8.3 Deep technical
- `CloudCancel.kt`: `CancelToken(timeoutMs, nano)` (`reason()` = CANCELLED / TIMED_OUT / null, `cancel()` closes the sockets registered with `register`, `remainingNanos()`), `CancelScope` (thread-local current token, `stopped()`), `RunControl` (`run(timeoutMs){}` joins an enclosing run instead of nesting, `running`, `cancelAll()` which never blocks), `CloudRuns.control` (the app's one instance), `SyncTimeouts` (`CHOICES` 30 s / 60 s / 120 s / 300 s / 600 s / 0 = NONE, default 120 s, `text`, `stoppedText`).
- `MiniHttp.execute` / `executeStreaming`: read `CancelScope.current()`; refuse to start when stopped ("sync stopped"), pull the request deadline forward to the token's remaining time, register the raw socket (a TLS socket sits on it) and unregister it in `finally`. The streaming path's existing watchdog thread closes the socket at the deadline.
- Engines: `CloudSync.runAll` checks `CancelScope.stopped()` before each core folder and each game and returns `Done` with `SyncReport.stopped`, `left`, `timeoutMs` (`stopRun`); `Run.error` still counts a problem (so `afterGame` records nothing and no base is written) but does not list the cut-off request as an error. `CloudStates.syncAll` and `ManualStateSync` (push and pull loops) check likewise (`StateReport.stopped/left`). `syncGame` (the exit push) has no loop: a cut request is a failed request and the next sync redoes it.
- Wiring (`CloudUi`): `runCapped { }` = `CloudRuns.control.run(prefs.syncTimeoutMs)` around SYNC NOW, the first sync, the background sync after a library scan and the exit push; `CloudStatesUi.background` does the same for state transfers. The saves part and the states part of one SYNC NOW share ONE cap: the states run gets what is left of it (`CancelToken.remainingMs()` passed to `CloudStatesUi.background`; under 1 s left or a saves run that was stopped means no states run, `CloudUiText.statesFollow`), and a CANCEL during the saves part also skips the states ("press SYNC NOW to continue"). `CloudPrefs.syncTimeoutMs` (private `slot-cloud` file, key `syncTimeoutMs`, only the choices above are accepted, anything else reads as the default); `exportableSettings()` does not include it and the credential rules are unchanged. `CANCEL SYNC` is on the page only while `CloudRuns.control.running`.
- Messages: `CloudUiText.statusAfter` and `syncToast` give the "Timed out after ... / Cancelled: N saves synced, M left, press SYNC NOW to continue." text (also for background runs); a stop before the server was even listed says so and changes nothing.
- Limits: after a stop, state failures are counted (`StateReport.problems`, "N not finished") but not listed as errors (`StateReport.fail`). When the saves part used up the cap the states are skipped with "press SYNC NOW to continue". Sidecar writes (`putMeta`, `repairPending`) give up on a 412 and never overwrite a newer sidecar. Eject-state upload (round 2): `StateIndex.Pending` (`U` line: sha, size, made, pairing, previous ETag) is written BEFORE the PUT; if a stop lands between the PUT and its sidecar, the next run finds a server file without a sidecar, checks it against the record (ETag sha, else one download compared by sha-256, same size, ETag differs from the previous one) and writes the sidecar and base (`CloudStates.repairPending`); a file that is not the recorded content is never blessed (the record is dropped). A stop between the saves' `.srm` and `.rtc` downloads installs neither (`execute`: partial pulls are dropped when the run is stopped). Manual-state objects are create-only PUTs with the sidecar written last, so a cut upload leaves an object without sidecar that every device ignores until a device that holds the state completes it (below). Tests: `CloudCancelTest` (token, scope, run control, choices, prefs round trip and export), `CloudSyncTest` (timeout stops between games and the next run resumes, NONE disables it, cancel mid-download leaves no partial file and no base, a cut-off request is not listed or recorded, no token outside a run).
