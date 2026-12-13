# slot AJ 3.0.17: plan for Tasks F (save export/import, backups, private mirror) and G (WebDAV cloud sync)

Planner: Opus, 2026-12-13. Branch `claude/3.0.17-saves` (from `claude/3.0.16-fixes`, 77a247c).
Status: PLAN ONLY. Nothing implemented. No push, no build branch, no versionName change.

## 0. Inputs and what this plan rests on

- **Specs.** The planner had no Projects tool, so the Context docs `claude/slot-aj-save-export-import.md`,
  `claude/slot-aj-save-sync.md` and `claude/slot-aj-next-release-decisions-addendum.md` were NOT read.
  The decisions come from the caller's brief and from `tools/fork-dev/HANDOFF.md` (entries
  2026-12-11 16:20 to 17:05). The caller should diff this plan against those three docs before
  handing out packages. If a Context doc conflicts with this plan, the doc wins. Andrew's decisions are
  listed in the brief and are not reopened here.
- **Code facts found while planning.** These change the design, so implementers must know them:
  1. **The live save is private.** The core reads and writes `filesDir/Saves/<Core>/<stem>.srm` (`RetroArchStorage.Target.saveLocal`,
     plus `.rtc` and the extras `.nv/.mcr/.flash/.ngf`). `importBeforeLaunch` copies the folder's save in before a launch.
     `exportAfterSave` copies it back out after each save flush. The "save folder" (`savesTree`, which defaults to the
     ROM's system folder through `SaveFolders.WITH_ROMS` -> `romFolderRoot`) is a synced copy.
     When the folder file is missing, `importBeforeLaunch` keeps the private file and the next save re-exports it.
     So on one install, a wiped games folder already "restores" on the next save. The private mirror and
     restore-on-launch only matter once that private working copy is gone too (fresh install, a SaveNames stem
     change, a new device). Keep the mirror cheap.
  2. **Adoption hazard.** A save written into the folder from outside counts as "changed outside slot."
     (`FolderSync/<core>/<name>.seen` print). When a resume point exists, the next launch throws `FolderSaveChanged`
     and asks USE_FOLDER / RESUME. If the player picks RESUME, the auto-state (which holds the old SRAM) wins and
     the restored save is effectively undone. A restore or import must therefore mark the game so the next launch
     adopts the folder save without asking (see WP5).
  3. **Storage I/O is serialised** on `MainActivity.gameLoader` (single thread). Launches, exports and
     `transferToFolder` all run there. Export, import, backup and restore must run there too.
  4. **SaveNames.tsv** (`crates/slot-android/src/save_names.rs`, file `filesDir/Saves/SaveNames.tsv`, rows
     `family\turi\tstem\tassigned`) is keyed by ROM **URI**, and URIs differ between devices and installs. In the zip it is
     information only. Import never merges it into the local registry. Rust owns writes to it (under a mutex).
  5. **Rust -> Kotlin**: `UI_ACTION: Mutex<VecDeque<i32>>` (runtime.rs:156) polled by `nativePollUiAction`
     (MainActivity ~861). Payloads travel through separate `Mutex<Option<String>>` slots, for example `HANDOFF` /
     `nativePollHandoff`. Codes in use: 1-12, 15-23, 30, 32, 33, 40-43, 50-54. **55-59 are free** (re-grep before use).
  6. **Game exit**: the eject path (runtime.rs ~3870) pushes `{"uri","core","mirrored_core"}` to `SAVE_SYNC`
     after unloading the core. The pause-menu save (~3795) pushes the same shape. At present nothing tells "exited" apart.
  7. **Library rows**: `LIBRARY_ROWS: [usize; 7] = [6, 24, 7, 8, 79, 9, 150]` (runtime.rs:992). Their A handler is at
     runtime.rs ~4587 with a `_ => 50` catch-all. `MENU_TEXT: [&str; 170]`. The shelf "Select menu" is the
     **CorePicker** overlay (`ShelfOverlay::Core`, runtime.rs ~4740-4775). It uses Left/Right, A, X, and B/Select.
     **Y (100) is free there.** Pause rows are `enum PauseRow` (runtime.rs:9223).
  8. **Dependencies**: only `androidx.core`, `zstd-jni`, and junit/org.json in tests. There is **no OkHttp and no
     androidx.documentfile**, so use `DocumentsContract` the way `SettingsBackup`/`RetroArchStorage` do.
     `HttpURLConnection` **rejects PROPFIND/MKCOL/MOVE/COPY** (`setRequestMethod` throws ProtocolException).
     WebDAV therefore needs a small HTTP/1.1 client on `java.net.Socket`/`javax.net.ssl.SSLSocketFactory` (WG1).
  9. **Network security config** (`res/xml/ra_network_security_config.xml`) sets `cleartextTrafficPermitted="false"`
     except 127.0.0.1. Plain `http://100.x.y.z` or `http://pc.tailnet.ts.net` fails. HTTPS through `tailscale serve`
     (a real `*.ts.net` certificate) works with no config change. A cleartext exception for `ts.net` is an optional
     sub-step and needs Andrew's yes (WG5).
  10. JVM unit tests (`android/app/src/test`, `gradle :app:testDebugUnitTest`) get Android stubs that throw. Logic
      classes may use `java.io.File`, `java.util.zip`, `java.security`, `javax.xml.parsers`, `org.json` (test dep
      present) and `com.sun.net.httpserver` (JDK, tests only), and nothing from `android.*`.
  11. `SettingsBackup` already writes `backups/` into the save folder. The new folders are `_backups/`, `_replaced/`
      and `_versions/` (server), so names do not collide.

## 1. File and class layout

New code goes in the subpackage `fyi.slot.konkr.saves` (folder `android/app/src/main/java/fyi/slot/konkr/saves/`),
with tests in `android/app/src/test/java/fyi/slot/konkr/saves/`. Everything is `internal`.
The **core** files have no `android.*` imports, and all of them are unit-tested. The **android/** files are thin glue
and are checked only by the CI compile.

```
saves/
  SaveModel.kt        (core) SaveKey(core, stem, ext); SaveFile(key, bytes|size, sha256, mtime);
                      SaveKinds: which file names are saves (srm, rtc, + RetroArchStorage.extraSaveNames
                      per core), exclusion list (.state*, .folder-*, .before-transfer, .slot, " (1)" SAF
                      dupes, sync-conflict files, _backups/_replaced/backups/logs dirs);
                      MAX_SAVE = 2 MiB (same cap as RetroArchStorage); sha256 helper.
  SaveStore.kt        (core) interface SaveStore { list(dir): List<Entry(name,isDir,size,mtime)>;
                      read(path, limit): ByteArray?; write(path, bytes, createOnly=false);
                      mkdirs(dir); exists(path); deleteTree(path) }   paths are "/"-joined relative.
                      FileSaveStore(root: File) (app-private dirs + tests). deleteTree refuses any path that
                      does not start with "_backups/" (the only delete in the feature; backups Delete).
  SaveApis.kt         (core) the SEAMS, written first so packages can run in parallel:
                      interface SaveLocator { fun location(game: LibraryGame): SaveLocation? }
                        SaveLocation(store: SaveStore, coreDir: String /* "<Core>" or "" for loose */,
                                     privateDir: File, kind: FOLDER|WITH_ROMS|PRIVATE_ONLY)
                      interface SaveSource { val name: String; fun latest(key: SaveKey): Candidate?;
                                             fun fetch(c: Candidate): Map<String /*ext*/, ByteArray> }
                        precedence list: [Local, Mirror, Backup] now, [.., Cloud] in G
                      interface BackupsApi { fun before(game, reason): BackupId?; fun list(game); ... }
                      interface SaveEvents { gameExited(game); restoreDone(game, keys); importDone(keys);
                                             beforeLaunch(game): LaunchDecision }
                        CompositeSaveEvents(listeners) - Mirror (F), ExitSnapshot (F), Cloud push (G)
  LibraryGames.kt     (core) LibraryGame(uri, filename, romExt, platform, core, saveStem);
                      LibraryIndex(games): byStem (case-insensitive), byCoreStem; matchLoose(fileName);
                      SaveNamesTsv.parse(text) (Kotlin port of save_names.rs parse(), read-only).
  SaveIndex.kt        (core) persistent per-file record, filesDir/SaveIndex/index.tsv, atomic rewrite:
                      key -> mirrorSha, mirroredAt, cloudBaseSha, cloudEtag, cloudSyncedAt.
                      G's three-way base is cloudBaseSha (+ etag).
  SaveArchive.kt      (core) zip writer/reader (java.util.zip). Manifest v1 (JSON) + SaveNames.tsv +
                      <Core>/<file>. Guards: zip-slip, no manifest -> refuse, caps.
  ImportPlan.kt       (core) plan builder + policy (SKIP / OVERWRITE_OLDER default / OVERWRITE_ALL).
  SaveExporter.kt     (core) catalogue -> archive. Sources: every library game's location (core dir and
                      loose files beside ROMs) + private working copies for games whose folder copy is missing.
  SaveImporter.kt     (core) apply plan: BackupsApi.before(...,"import") per touched game, write to the
                      game's CURRENT location, never delete, then SaveEvents.importDone.
  SaveBackups.kt      (core) BackupsApi impl over a SaveStore:
                      _backups/<Core>/<stem>/<yyyyMMdd-HHmmss>-<reason>/{<stem>.<ext>..., meta.json}
                      meta: reason (manual|import|restore|reset|exit|cloud), label, manual flag, files+sha.
                      Retention: auto ones keep last 10 per game AND <= 64 MiB per game (oldest auto
                      first); manual never pruned. Rename = meta.label (folder name never changes).
  SaveMirror.kt       (core) filesDir/SaveMirror/<Core>/<stem>.<ext>, updates SaveIndex.mirrorSha;
                      MirrorSource + BackupSource (SaveSource impls).
  SaveRestore.kt      (core) restore(game, source candidate): backup current ("restore") -> write to
                      location -> AdoptMarker (WP5 contract) -> mirror update -> restoreDone.
  LaunchRestore.kt    (core) beforeLaunch decision: local folder file? private working copy? else
                      first SaveSource with a candidate -> OFFER(candidate) | NOTHING.
  SiblingSavesFolder.kt (core) "Use a saves folder next to my games": from the ROM tree document id(s)
                      -> proposed sibling ("<parent>/saves", or "<parent>/_saves" when the ROM root is the
                      synced parent itself); copy plan <system>/<Core>/<file> -> saves/<Core>/<file>
                      (copy only, same/different/new classification, never delete).
  android/
    SafSaveStore.kt   SaveStore over a SAF tree (DocumentsContract; exists-check before createDocument
                      because SAF renames duplicates to "name (1)"; write via "wt").
    AndroidSaves.kt   builds LibraryIndex from the ROM cache JSON (it has "uri","filename","rom_ext",
                      "platform") + nativeCoreForUri + nativeSaveStem; AndroidSaveLocator (mirrors the
                      loadGameFromSaf resolution: SaveFolders.resolve + WITH_ROMS -> romFolderRoot +
                      SlotBuildBehavior.storagePolicy); backups root choice (save folder set -> SAF
                      `_backups/`, else filesDir/SaveBackups).
    SaveUi.kt         every dialog (SlotModalDialog): Export, Import plan + policy, Save Backups list,
                      entry actions, restore-on-launch offer, sibling-folder plan, Reset pre-offer.
                      Runs work on the gameLoader passed in; latch pattern as askTransferConflict.
  cloud/  (G)
    MiniHttp.kt       (core) HTTP/1.1 client over Socket/SSLSocket: any method, Basic auth, Content-
                      Length + chunked, timeouts, EXPLICIT hostname verification
                      (HttpsURLConnection.getDefaultHostnameVerifier()), redirects not followed.
                      interface HttpTransport so tests swap it.
    WebDavClient.kt   (core) WebDavApi impl: propfind(path, depth) (javax.xml DOM, DAV: namespace),
                      get, put(ifMatch/ifNoneMatch), mkcol(-p), copy/move(dest, overwrite=F).
    CloudSync.kt      (core) three-way engine + plans (section 4 G rules) + CloudSource (SaveSource).
    CloudPrefs.kt     (core) settings model + Redact.apply(text, secrets) (password, Authorization
                      header, user:pass@ in URLs).
    android/CloudUi.kt  Cloud Saves page dialog, status, Sync Now, first-sync plan, Keep cloud/device/both.
tools/save-server/  (G) docker-compose.yml, .env.example, README.md, RESUME.md, AGENTS.md,
                      save_server.py (stdlib fallback), test_save_server.py, fixtures/*.http,
                      start-save-server.bat, make-desktop-shortcut.ps1
```

Existing files touched: `RetroArchStorage.kt` (WP5 only), `MainActivity.kt` (WP8, then WG5), `AndroidManifest.xml`
(WP8), `SlotLog.kt` (WG3), `crates/slot-android/src/runtime.rs` + `runtime/jni_exports.rs` +
`runtime/ui_feedback_tests.rs` (WP6, then WG4), `res/xml/ra_network_security_config.xml` (WG5, only if Andrew agrees).
`build.gradle.kts` is **not** touched (no new dependencies).

## 2. Rust <-> Kotlin interface (exact)

### 2.1 New menu text and rows (WP6)
- `MENU_TEXT` grows to `[&str; 173]`: `170 "Export Saves"`, `171 "Import Saves"`, `172 "Save Backups"`.
  G (WG4) adds `173 "Cloud Saves"` -> `[&str; 174]`.
- `LIBRARY_ROWS = [6, 24, 7, 8, 79, 9, 150, 170, 171]` (G: append 173). The A handler becomes an explicit match with
  no catch-all: `0=>1, 1=>4, 2=>5, 3=>6, 4=>17, 5=>2, 6=>50, 7=>55, 8=>56` (G: `9=>57`). Update the doc comment
  and every `LIBRARY_ROWS.len()` user. The scroll offset already handles longer lists, but this must be verified
  with a test.
- UI_ACTION codes: **55** Export Saves, **56** Import Saves, **57** Cloud Saves (G), **58** Save Backups (payload in SAVE_MENU).

### 2.2 Per-game Save Backups payload
- New `static SAVE_MENU: Mutex<Option<String>>` in runtime.rs, plus JNI
  `Java_fyi_slot_konkr_MainActivity_nativePollSaveMenu(env, this) -> jstring` (take() semantics, same as
  nativePollHandoff), and Kotlin `external fun nativePollSaveMenu(): String?`.
- Payload JSON: `{"uri": "<content uri>", "platform": "<Platform name as Systems uses>", "core": "<libretro key>",
  "file": "<rom file name>", "playing": true|false}`.
- **Shelf** (CorePicker overlay): **Y (100)** sets SAVE_MENU for the selected cart (core = `picker.seat()`),
  pushes 58 and closes the picker (`Press::Back`). This does not apply to `cart.platform.external()` (launcher shelves
  have no slot-managed saves). Add "Y Save Backups" to the picker's hint line if there is one; the implementer checks
  how hints are drawn.
- **Pause menu**: `PauseRow::SaveBackups` (text 172) in `SOLO_PAUSE_ROWS` and `SOLO_NO_CHEATS_ROWS`, placed
  before `Settings`. It is not in LINK or RELAUNCH rows. Pressing A sets SAVE_MENU with `playing: true` for
  `requested_uri` + `game.core_kind()` and pushes 58. The overlay stays on the GameMenu. Kotlin's dialog sits over the
  paused game, and on dismiss calls `nativeExternalReturn()` only if that is what other Kotlin dialogs opened from
  the pause menu do (check the RA dialog path, action 3).
- Kotlin, while `playing == true` (or `nativeIsPlaying()`): the list, **Back up now** (backs up the last
  flushed save, folder or private copy; the dialog says "as last saved"), Rename and Delete are allowed.
  **Restore** is blocked with the toast "Save and Eject first, then restore from the shelf (Select, then Y)." Import
  Saves is blocked the same way (decision: blocked while a game runs).

### 2.3 Game-exit signal
- runtime.rs eject path (~3870): add `"exited": true` to the SAVE_SYNC JSON. Other pushes are unchanged.
- Kotlin `drainPendingSaveFlush`: after `exportAfterSave` (on gameLoader), if `payload.optBoolean("exited")`,
  call `saveEvents.gameExited(game)`. That updates the mirror, takes the optional exit snapshot, and in G pushes to the cloud.

### 2.4 Kotlin -> Rust
- No new native calls in F. Results reach the player through `SlotToast` (Kotlin) and the dialogs. `nativeIsPlaying()`
  gates Import and Restore. Library rows close the overlay (`ShelfOverlay::None`) as the other Library actions do.
- Reset to Fresh Install (action 51, `askResetSettings`) gets a first button "EXPORT SAVES FIRST". It runs the
  export (2.5) and then shows the reset question again. The existing CANCEL / RESET stay, with CANCEL still first.
- Library > Save Folder (action 5 -> `chooseSharedFolder(false)`) gets the button "NEXT TO MY GAMES" in Kotlin.
  No Rust change.

### 2.5 Export and Import UX (Kotlin, SaveUi)
- Export: `ACTION_CREATE_DOCUMENT` (`application/zip`, default name `slot-saves-YYYYMMDD-HHMM.zip`). States stay off
  (states toggle on the first dialog, default OFF). Option "Include backups" defaults OFF. Work runs on gameLoader,
  and a toast gives the counts.
- Import: `ACTION_OPEN_DOCUMENT` (zip). Then a read-only plan dialog: "N new, N newer (will overwrite), N older
  (skip), N same, N no matching game". Policy buttons are SKIP EXISTING / OVERWRITE OLDER ONLY (focused default) /
  OVERWRITE ALL, plus CANCEL. Apply takes automatic backups first, writes, toasts, and fires importDone.
- request codes: 4760 export create, 4761 import open (check that they are free against existing `*_REQUEST` constants).

## 3. Work packages

Rules for every package:
- Work in an own worktree off `claude/3.0.17-saves`.
- Commit as `andrewjose <9953619+andrewjose@users.noreply.github.com>`.
- Never push, never touch `build/*` or versionName.
- Checkpoint after every step: commit, plus one line in `tools/fork-dev/HANDOFF.md` PROGRESS LOG, which **WP9b only** edits. Other packages put their progress line in their own commit message and final report.
- Rust tests: `RUSTFLAGS="-L /tmp/stubs -C link-arg=-Wl,--unresolved-symbols=ignore-all" RUSTUP_TOOLCHAIN=stable cargo +stable test -p slot-android --features runtime-tests --lib`. The known baseline failures are listed in HANDOFF.
- Kotlin is not compiled here: write the JVM tests, keep logic out of `android/`, and say plainly in the report that it is uncompiled.

### Phase F1: start in parallel immediately

**WP1 (Sonnet): seams and core model.** Owns `saves/SaveModel.kt`, `SaveStore.kt`, `SaveApis.kt`,
`LibraryGames.kt`, `SaveIndex.kt` and their tests.
- Interfaces exactly as in section 1.
- SaveKinds: classification of the file names that actually occur, as a table test: `Game.srm`, `.rtc`, `.nv`, `.mcr`,
  `.flash`, `.ngf`, `Game.state.auto`, `Game.state1`, `Game.srm.folder-20261201-101010`, `Game.srm.before-transfer`,
  `Game (1).srm`, `Game.sync-conflict-*.srm`.
- `SaveNamesTsv.parse`: 3- and 4-column rows, torn lines skipped (port of the Rust tests).
- SaveIndex: atomic write (tmp + rename), survives a corrupt line.
- Tests: `SaveModelTest`, `FileSaveStoreTest` (includes deleteTree refusing outside `_backups/`), `LibraryGamesTest`, `SaveIndexTest`.
- Done when: the files compile in your head against JDK 17 plus Kotlin stdlib only, and the interfaces are frozen. Later packages may add, never change.

**WP5 (Opus): launch adoption marker in RetroArchStorage.** Owns `RetroArchStorage.kt` and `FolderSaveChangeTest.kt`.
- Contract: a file `filesDir/Saves/<romIdentity>.<coreLower>.adopt-folder.once` means "the folder's save was put
  there by Restore or Import: use it". `romIdentity` = SHA-256 hex of the ROM URI, as in `target()`.
  Expose `internal fun adoptMarker(files: File, romUri: String, core: String): File` so core code can write it.
  Core code cannot call `target()`, which needs a Context, so the hash function becomes a pure `internal fun romIdentity(uri)`.
- In `importBeforeLaunch`, when the marker exists: treat it as `folderChoice = USE_FOLDER` if the action is ASK.
  If the action is KEEP_SLOT_SAVE, force the folder save as well (stage it over the private copy, set `state-stale.once`).
  Remember the print, then delete the marker.
- PRIVATE_ONLY (savesTree == null): the restore writes the private working copy directly and sets `state-stale.once`
  itself. Expose `internal fun markStateStale(files, romUri, core)`.
- Shared GBA (mGBA/gpSP, Share Core Saves ON): the marker must also make `importSharedGba` take the folder save.
  Trace `chooseGbaSource` and add a test.
- Tests: the pure decision helper (extract one, `adoptAction(action, markerPresent)`), marker consumed once, shared-GBA choice.
- Risk: this is the launch path that guards every save. Keep the diff minimal and do not reorder anything existing.

**WP6 (Sonnet): Rust rows, payload and exit flag.** Owns `crates/slot-android/src/runtime.rs`,
`runtime/jni_exports.rs`, `runtime/ui_feedback_tests.rs`.
- Implement section 2.1 (F part only), 2.2 and 2.3.
- Tests:
  - Library rows 7 and 8 push 55 and 56, and the rows before them keep their codes (0..6 -> 1,4,5,6,17,2,50).
  - The pause rows contain SaveBackups in solo and not when linked or relaunching, and `game_menu_ejects` still points at SaveEject.
  - Y on the CorePicker for a non-external cart sets SAVE_MENU JSON (parse it in the test) and pushes 58; Y on an external cart does nothing.
  - The eject event JSON has `exited: true` and the pause save event does not.
  - `MENU_TEXT[170..=172]` texts.
- Run the full runtime-tests suite and report pass/fail against the baseline.

**WG6 (Sonnet): save server tooling.** Owns `tools/save-server/**`. Independent; can run any time.
- `docker-compose.yml`: one service, image `rclone/rclone` (pin a version tag),
  `command: serve webdav /data --addr :8080 --htpasswd /config/htpasswd --etag-hash SHA256` (verify the flag name on the pinned
  version; the goal is content-hash ETags), and volumes `./data:/data`, `./config:/config:ro`.
  The same file runs under Docker Desktop/WSL now and Unraid later.
  Do not use `restart: always` without Andrew's word. Use `unless-stopped`.
- README:
  - htpasswd creation: `docker run --rm httpd:2 htpasswd -nbB user pass`, or offline with the Python
    script's `--make-htpasswd` (`{SHA}` format; verify the pinned rclone accepts it, else bcrypt via httpd).
  - `tailscale serve --bg --https=443 http://127.0.0.1:8080`.
  - The URL to type into slot (`https://<pc>.<tailnet>.ts.net/`).
  - Moving to Unraid: copy `data/` and `config/`, run the same compose, point `tailscale serve` there (or keep the
    MagicDNS name).
  - The server-side `_versions/` explained.
- `save_server.py` (stdlib only, ThreadingHTTPServer):
  - Methods: OPTIONS, PROPFIND (depth 0/1, RFC 4918 multistatus with getetag/getlastmodified/getcontentlength/resourcetype),
    GET, HEAD, PUT (If-Match / If-None-Match: * -> 412), MKCOL, COPY/MOVE (Destination, Overwrite F -> 412).
    DELETE returns 405 (the design never deletes).
  - Basic auth against the htpasswd `{SHA}` lines or `--user/--password`.
  - ETag = `"sha256-hex"`.
  - Path traversal refused; root dir is an argument; binds 127.0.0.1 by default.
- `test_save_server.py`: unittest over a temporary dir covering every method and status. It replays
  `fixtures/*.http`, the exact request shapes WG1 sends; WG1 uses the same fixtures in its Kotlin tests.
  Run it here.
- `start-save-server.bat` and `make-desktop-shortcut.ps1` (standing rule: desktop shortcut, offline).
- `RESUME.md` + `AGENTS.md` per the resume standard.
- Deliver to `E:\Projects\slot-for-kpa\tooling\save-server\` only when the caller says so (caller's job).

### Phase F2: after WP1 is committed; run in parallel

**WP2 (Sonnet): archive, plan, exporter, importer.** Owns `SaveArchive.kt`, `ImportPlan.kt`, `SaveExporter.kt`,
`SaveImporter.kt` and their tests (+ `MemorySaveStore` test helper under `saves/testutil/`, owned by WP2; WP3/WP4 may use it read-only).
- Manifest v1:
  `{"format":"slot-saves","version":1,"created":"ISO-8601","app":"<versionName>","device":"<name>",
  "states":false,"entries":[{"path":"mGBA/Game.srm","core":"mGBA","stem":"Game","ext":"srm","size":..,
  "sha256":"..","mtime":<ms>,"source":"folder|loose|private","platform":"GBA","rom":"Game.gba"}]}`.
- Zip layout: `manifest.json`, `SaveNames.tsv` (copy, informational), `<Core>/<file>`. Loose saves (beside ROMs,
  no core dir) are stored under the core the matching library game uses, with `source:"loose"`.
- Reader guards:
  - Entry names normalised and refused if they contain `..`, start with `/` or `\`, contain `\`, ':' or NUL, or the
    first segment is not a known core folder (or `manifest.json`/`SaveNames.tsv`).
  - Entry > 2 MiB or total > 512 MiB or > 20 000 entries -> refuse.
  - Missing or unparsable manifest -> refuse with a clear error.
  - sha256 mismatch -> entry rejected and listed.
- Plan, per entry. Match by (core, stem), else by stem against LibraryIndex (case-insensitive), and map a
  `" [xxxxxxxx]"` suffixed stem through the zip's SaveNames.tsv row back to its plain stem. Classification:
  NEW (no file at the destination), SAME (sha equal), NEWER (entry mtime > dest mtime), OLDER, NO_GAME (kept in the
  plan, never written). SKIP writes NEW only. OVERWRITE_OLDER writes NEW + NEWER. OVERWRITE_ALL writes NEW + NEWER + OLDER.
- Importer: for each game it will touch: `BackupsApi.before(game,"import")`. A failed backup means that game is
  skipped and reported. Then write to `SaveLocator.location(game)`, `.srm` first, then `.rtc`/extras. Then write the
  WP5 adopt marker (through an injected `(LibraryGame) -> Unit` callback; the core does not know the marker path),
  then `SaveEvents.importDone`.
- Exporter: catalogue = for each library game: its location's core dir file(s); else loose `<romdir>/<stem>.srm`;
  else the private working copy when the folder has none. Saves only; states only when asked (then `.state.auto`
  + `.state<N>` from the state location, under `states/<Core>/`, manifest `states:true`).
- Tests:
  - round trip;
  - each zip-slip vector;
  - no-manifest refusal;
  - caps;
  - the policy matrix (3 policies x 5 classes);
  - suffixed-stem mapping;
  - loose-save pickup and placement;
  - never-delete (a spy store asserts no `deleteTree`);
  - a backup is taken before each overwrite, and a failed backup skips the game;
  - import goes to the CURRENT location (change the locator between export and import).

**WP3 (Sonnet): backups, mirror, sources, events, restore, launch decision.** Owns `SaveBackups.kt`,
`SaveMirror.kt`, `SaveRestore.kt`, `LaunchRestore.kt`, `CompositeSaveEvents` (in a new `SaveEventsImpl.kt`; the
interface stays in WP1's SaveApis.kt) and their tests.
- Backups:
  - layout and meta as in section 1;
  - timestamps from an injected clock;
  - "Back up now" = reason manual;
  - an automatic backup is skipped when its content equals the newest backup (no duplicate spam on exit snapshots);
  - retention as in section 1, pruning only auto entries;
  - Rename edits meta.label only;
  - Delete = `deleteTree` of that one backup folder.
- Mirror: `update(game, files)` writes `SaveMirror/<Core>/<stem>.<ext>` and SaveIndex.mirrorSha. It is called by
  gameExited (from the private working copy, which is the authoritative bytes after an eject), restoreDone and importDone.
- Restore:
  - backup current ("restore");
  - write the candidate's files to the location;
  - adopt marker callback;
  - mirror update;
  - restoreDone.
  A restore is itself revertable through that "restore" backup.
- LaunchRestore.decide(game, hasFolderSave, hasPrivateCopy, sources): local wins. Otherwise the first source in
  precedence order (Mirror, then Backup newest, then Cloud in G) with a candidate gives `OFFER`, and nothing gives `NOTHING`.
- Exit snapshot (optional setting, default OFF): reason `exit`, through the same dedupe.
- Tests:
  - restore-then-revert round trip;
  - prune keeps manual;
  - size cap;
  - dedupe;
  - mirror updated on each event;
  - launch precedence (local > mirror > backup);
  - fallback location when no save folder (backups root = FileSaveStore on a temporary "filesDir");
  - Delete cannot escape `_backups/`.

**WP4 (Sonnet): sibling saves folder logic.** Owns `SiblingSavesFolder.kt` + test.
- Inputs: the ROM tree document ids (`RomFolders` roots, more than one possible), the system folder names and the
  existing per-core files found under `<system>/<Core>/`.
- Output: the proposed sibling id/name and a copy plan (new / same / different-kept-both as `.from-roms` beside it;
  never delete, never overwrite).
- Edge cases: the ROM root is the volume root (no parent: refuse with a message), several ROM roots on different
  volumes (one proposal per volume; the dialog picks the root that holds most games), a root that is already named `saves`.
- Tests are table-driven on document ids (`primary:ROMs/games`, `primary:ROMs`, `1234-ABCD:`, ...).

### Phase F3: after WP2, WP3 and WP4 (and WP5/WP6 for F4)

**WP7 (Sonnet): Android glue.** Owns `saves/android/SafSaveStore.kt`, `AndroidSaves.kt`, `SaveUi.kt`.
- SafSaveStore uses only `DocumentsContract`/ContentResolver.
  - Use the direct-document-id fast path the way `RetroArchStorage.directDocumentId` does for ExternalStorageProvider trees, and fall back to listing.
  - `write` = find, else `createDocument` (check the name returned: SAF may rename), then `openOutputStream(uri,"wt")`.
  - mtime from `COLUMN_LAST_MODIFIED`.
- AndroidSaveLocator is a straight extraction of the folder resolution in `loadGameFromSaf` (~1965-1985), with no
  behaviour change. It is a candidate for later reuse by loadGameFromSaf, but WP7 does not edit MainActivity.
- SaveUi: all dialogs from section 2.4/2.5 plus:
  - Save Backups list: header "Saves for <title> (<Core>)", rows "time - reason - label", buttons BACK UP NOW / RESTORE / RENAME / DELETE / BACK UP ON EXIT: ON/OFF, and the note "Backups are kept in slot.'s own storage; they are lost if slot. is uninstalled without keeping data" when the fallback root is used.
  - Restore-on-launch offer: "No save found for <game>. Use the copy from <slot.'s mirror | backup of <time>>?" with USE IT / START WITHOUT.
  - The sibling-folder plan (y/n).
- Constructor takes `(activity, gameLoader, uiHandler, isPlaying: () -> Boolean)` so MainActivity wiring is a few lines.

**WP8 (Opus): MainActivity and manifest wiring.** Owns `MainActivity.kt`, `AndroidManifest.xml`.
- `android:hasFragileUserData="true"` on `<application>`.
- `external fun nativePollSaveMenu(): String?`. Actions 55/56/58 -> SaveUi.
- `askResetSettings` gets "EXPORT SAVES FIRST". `chooseSharedFolder(false)` gets "NEXT TO MY GAMES". That button
  creates the sibling through SAF: `DocumentsContract.createDocument` in the parent tree needs a tree grant on the
  PARENT, and the ROM root grant does not cover its parent. So the flow is: open `ACTION_OPEN_DOCUMENT_TREE`
  pre-pointed at the parent (`EXTRA_INITIAL_URI`), the player taps "Use this folder", slot creates/uses `saves/` in
  it, sets SAVE_ROOT, and runs the copy plan. Say this one extra tap plainly in the dialog.
- `onActivityResult` for the export, import and parent-tree requests.
- `drainPendingSaveFlush` exited hook (2.3).
- `loadGameFromSaf`: just before `importBeforeLaunch`, if there is no folder save and no `shared.saveLocal`, call
  `LaunchRestore.decide`. On OFFER, ask (latch, like askFolderSave). On yes, run `SaveRestore` from that candidate
  into the location (this writes the adopt marker), then continue the normal import. Never block a launch on errors:
  log and continue.
- Reset to Fresh Install also takes an automatic "reset" backup of every library game that has a save? Decision
  says "automatic backups before ... reset". Do it as one pass on gameLoader before `nativeResetSettings()` (settings
  reset does not touch saves, so this is cheap insurance; cap the time, log the counts).
- Risk: the launch path. Keep each insertion behind a `try { } catch` that logs and continues, and change no existing branch.

**WP9a (Sonnet): docs.** Owns `docs/saves-export-backups.md` (three levels: plain, engineer, deep) and the README
link. It covers the zip format, the backup layout, the mirror, the adopt marker, restore-on-launch and the sibling
folder, and it records the RetroArch interop of `saves/<Core>/` (sort-by-core ON).

**WP9b (Haiku): bookkeeping.** Owns `tools/fork-dev/HANDOFF.md`, the 3.0.17 What's new draft and the playtest
checklist draft. It appends progress lines given to it by the caller. It does not edit code.

**WP10 (Opus, separate reviewer): F review.**
- Full diff `claude/3.0.16-fixes..HEAD`.
- Rust runtime-tests run.
- Read every Kotlin file for compile errors by eye: imports, `internal` visibility across the subpackage, nullability.
- Check every decision in the brief against the code (checklist in section 6).
- Confirm no `delete` outside `_backups/`, no write to a ROM file, no states in a default export.
- Kotlin verification route (caller's call; it needs a push to a non-build branch): `gh workflow run checks.yml --ref
  claude/3.0.17-saves -R andrewjose/slot-for-kpa`. That job compiles the app and runs the JVM tests **without**
  building or publishing an APK. Pushing to `build/test-apk-v2.2.2` publishes a release: never for this.

### Phase G: only after WP10 passes (seams exist and are reviewed)

**WG1 (Opus): MiniHttp + WebDavClient.** Owns `cloud/MiniHttp.kt`, `cloud/WebDavClient.kt`, and the tests
`MiniHttpTest` and `WebDavClientTest` (local `com.sun.net.httpserver.HttpServer` fake that replays
`tools/save-server/fixtures/*.http`).
- Write the `WebDavApi` interface first and commit it; WG2 codes against it.
- Security:
  - hostname verification on SSLSocket;
  - refuse `http://` unless the host is 127.0.0.1 (mirrors the network security config; WG5 may widen it);
  - never log headers;
  - read caps (a body > 4 MiB is refused).
- Timeouts: connect 3 s, read 10 s (launch check: 2 s total, see WG2).
- Tests:
  - every method;
  - chunked;
  - 401/403/404/412/5xx mapping;
  - PROPFIND XML with prefixes other than `D:`;
  - URL-encoding of names with spaces, brackets and `&` (save names like `Game [1a2b3c4d].srm`);
  - path traversal refused client-side.

**WG2 (Opus): CloudSync engine + CloudSource.** Owns `cloud/CloudSync.kt`, the test `CloudSyncTest`, and
`saves/testutil/FakeWebDav.kt` (in-memory WebDavApi with etags and failure injection).
- Server layout under the configured URL:
  - `slot-saves/<Core>/<stem>.<ext>`
  - `slot-saves/_versions/<Core>/<stem>/<yyyyMMdd-HHmmss>-<device>.<ext>`
  - `slot-saves/_devices/<device>.json` (last sync time; informational)
- Per file: L = local sha (location, else the private copy), R = remote etag/sha, B = SaveIndex base (sha + etag).
  - Missing on one side, present on the other: copy across (never propagate deletes).
  - L == B, R != B: pull (backup reason `cloud` first, then write + adopt marker).
  - R == B, L != B: push (COPY the old remote to `_versions/` first, then PUT with If-Match: the old etag; 412 -> re-plan).
  - Both changed with a base: newest by mtime wins; the loser goes to `_versions/` (remote) or `_replaced/` (local, `<save root>/_replaced/<Core>/<stem>.<ts>.<ext>`, or the app files fallback).
  - No base and both present and different: **ASK** (Keep cloud / Keep this device / Keep both). Keep both = the
    loser is kept in `_versions/` + `_replaced/` and the chosen one wins. Never auto-picked.
  - Equal content: record the base, no transfer.
- First sync (no SaveIndex cloud entries): build a plan ("N saves on the server match games in your library;
  restore?"), with remote-only entries restored on yes and conflicts listed for ASK. Remote saves with no library game stay put.
- Pull-before-launch:
  - `CloudSource.latest(key)`: a HEAD/PROPFIND depth 0 with a 2 s budget.
  - "Wait for cloud check before launching" ON: block up to 2 s, then the toast "Cloud saves not checked".
  - OFF: check async; if the remote is newer than the base and the local is unchanged, offer on the NEXT launch (never mid-game).
- After a library scan: one PROPFIND depth 1 per core dir, cached flags for "has cloud save".
- Push on gameExited (SaveEvents listener) and on Sync Now.
- Tests: the whole decision table, 412 race, network down at launch (then a new local save later must ASK, not
  overwrite: the risk in HANDOFF 16:45), first-sync plan, versions written before overwrite, no DELETE ever issued
  (FakeWebDav asserts).

**WG3 (Sonnet): CloudPrefs + redaction.** Owns `cloud/CloudPrefs.kt`, its test, and `SlotLog.kt`.
- Settings fields: url, user, password, deviceName (default `Build.MODEL`, set by glue), enabled, waitBeforeLaunch,
  lastStatus. Stored in a private SharedPreferences file `slot-cloud` (glue). Not in the settings JSON that
  SettingsBackup copies to the save folder, and not in Export.
- Redaction: `Redact.apply(text, secrets)` + `SlotLog.setSecrets(...)`, applied in `toFile` before `nativeLog`.
  logcat gets the redacted text too.
- Tests: the password in a message, `Authorization: Basic ...`, `https://u:p@host`.

**WG4 (Sonnet): Rust Cloud Saves row.** Owns the same three Rust files as WP6 (sequential after WP6).
- MENU_TEXT 173 "Cloud Saves", LIBRARY_ROWS append 173, row 9 pushes 57.
- Optional status face on the row: skip in 3.0.17, because the Kotlin page shows the status.
- Tests as in WP6.

**WG5 (Sonnet, Opus review): Android glue for G.** Owns `cloud/android/CloudUi.kt`, `MainActivity.kt` (after WP8),
and `res/xml/ra_network_security_config.xml` (only with Andrew's yes).
- Cloud Saves page (SlotModalDialog with `addInput`, `password = true` for the password field): Server address,
  User, Password, Device name, Sync ON/OFF, Wait for cloud check ON/OFF, SYNC NOW, status line (last sync time, counts, last error).
- Wire action 57, the first-sync plan, the ASK dialog, the launch check in `loadGameFromSaf` (in the same insertion
  point as WP8, through SaveSource precedence), background sync after `refreshLibrary`, and the push listener.
- The network runs on a separate single-thread executor. The final file writes go through gameLoader.

**WG7 (Opus, separate reviewer): G review.** This includes running `test_save_server.py` here, checking that the
fixtures match WebDavClient's requests, and the security pass (TLS hostname check, redaction, no deletes,
credentials not exported).

**WG8 (Sonnet docs, Haiku bookkeeping).** Covers `docs/cloud-saves.md` (three levels; Docker server, tailscale serve,
moving to Unraid) and the HANDOFF/What's new/checklist.

## 4. Order and parallelism

```
F1  WP1 | WP5 | WP6 | WG6           (parallel; disjoint files)
F2  WP2 | WP3 | WP4                 (after WP1; disjoint files)
F3  WP7                             (after WP2-4)
F4  WP8                             (after WP5, WP6, WP7)
F5  WP9a | WP9b  -> WP10 review     (F done when WP10 passes)
G1  WG1 (interface commit first) | WG2 | WG3     (after WP10)
G2  WG4 (after WP6/WP10) | WG5 (after WG1-3, WP8)
G3  WG8 -> WG7 review
```
Merge order onto `claude/3.0.17-saves`: WP1, WP5, WP6, WG6, WP2, WP3, WP4, WP7, WP8, WP9a, WP9b, then the G packages. Ownership is disjoint, so merges are fast-forward or trivially clean. Only the Rust trio (WP6 -> WG4) and MainActivity (WP8 -> WG5) are touched twice, and both are strictly sequential.

## 5. Risks and what cannot be verified here

- **Kotlin is not compiled here.** All Kotlin is checked by eye until CI (`checks.yml` workflow_dispatch) runs.
  Typical breakages are visibility across the new subpackage, `org.json` on device versus the test dep, and SAM conversions.
- **Adoption of restored saves** (WP5) changes the launch path, which guards every save. It needs a device test:
  restore a backup for a game with a resume state, and the game must come up with the restored SRAM and no question.
- **SAF behaviour** (duplicate renaming, mtime precision, providers other than ExternalStorageProvider, the parent-
  tree grant for the sibling folder) can only be checked on the device. "Overwrite older only" relies on mtimes:
  a file copied by Syncthing keeps its mtime, but some providers report 0. Treat 0 as "unknown -> OLDER" (never
  overwrite) and say so in the plan dialog.
- **SaveNames collisions:** importing a suffixed save onto a device where the plain stem's owner is another ROM.
  The plan maps by row and library, but a same-stem pair on a new device can still swap. Known limit, documented.
- **Shared saves** (GBA mGBA/gpSP journal, Share Core Saves `Saves/Shared/`) interact with restore. WP5 covers GBA.
  For the GB/NES/SNES/MD Share Core Saves records, the restore writes the folder save and the existing content-based
  resolution then carries it. Device-verify one such game.
- **PS1 Memory Card 2 / shared cards** and launcher-shelf games (PSP, N64, PS2, Saturn, Dreamcast saves live in the
  other apps) are out of scope. Say so in the docs.
- **hasFragileUserData:** keep-data on uninstall only works with the same signing key (the fixed test key is used).
  Verify on device: uninstall with keep data, reinstall, mirror still present.
- **WebDAV:** a hand-written HTTP client means TLS hostname verification must be explicit (WG1). The rclone etag
  flag, PROPFIND quirks and `tailscale serve` certificates are verified on Andrew's PC, not here. The Python fallback
  server and its tests ARE runnable here.
- **Cleartext:** without HTTPS the client refuses non-loopback http. The `ts.net` cleartext exception is Andrew's call.
- **Credentials** sit in private prefs in plain text (no androidx.security dependency allowed). They are redacted
  from logs and excluded from Export and settings backups.
- **Time cost:** the "Wait for cloud check" budget (2 s) and PROPFIND on large libraries are untested at scale.

## 6. Decision checklist for the reviewers (WP10 / WG7)

F: saves only, states off by default · zip name `slot-saves-YYYYMMDD-HHMM.zip` · manifest.json + SaveNames.tsv +
`<Core>/<file>` · import plan shown first · Skip / Overwrite older only (default) / Overwrite all · restores to the
CURRENT location · never deletes · zip-slip rejected · no-manifest refused · blocked while a game runs · loose
RetroArch saves beside ROMs matched by name · Export Saves / Import Saves rows in Settings > Library · "Export saves
first" before Reset to Fresh Install · Save Backups from the shelf Select menu (Y) and the pause menu · Back up now
(manual, never pruned) · automatic before import/restore/overwrite/reset, optional on exit, last 10 per game,
size-capped · Restore backs up current first · Delete / Rename · storage `<save folder>/_backups/<Core>/<stem>/<ts>-<reason>/`
else app files (said in the menu) · private mirror updated on exit/restore/import · restore-on-launch with
precedence local -> mirror -> (cloud) · `android:hasFragileUserData="true"` · "Use a saves folder next to my games"
one-tap (copy, never delete, not default) · seams: SaveStore/SaveLocator, SaveIndex, SaveSource, single SaveEvents.

G: WebDAV over HttpURLConnection-free MiniHttp (no new dependency) · Settings > Library > Cloud Saves page (server,
user, password, device, sync on/off, Sync Now, status) · three-way base logic · deletes never propagate ·
`_versions/` server, `_replaced/` local · first-sync plan · pull-before-launch · no-base conflicts ask Keep cloud /
Keep this device / Keep both · "Wait for cloud check before launching" · credentials private + redacted · HTTPS via
tailscale serve · Docker compose (one data volume, PC now and Unraid later) + stdlib Python fallback in tools/save-server/.
