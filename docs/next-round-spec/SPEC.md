# slot AJ next round: review and implementation spec

Written 2026-12-21 on `spec/next-round` (base f71412b4: 3.1.0 + pocket title match + controller fix). No code is changed by this document. Scope is the ten items the owner named; nothing else.

Conventions
- `K/` = `android/app/src/main/java/fyi/slot/konkr/`, `KT/` = `android/app/src/test/java/fyi/slot/konkr/`, `R/` = `crates/slot-android/src/`.
- "Verified" = read in the code at this commit. "Hypothesis" = consistent with the code but not observed.
- Tests without a device: Rust `cargo +stable test -p slot-android --lib --offline`; Python `python3 -m unittest` in `tools/save-server`; Kotlin pure-JVM tests only (compiled and run by the CI Checks workflow, never locally).
- Model: haiku = mechanical, sonnet = normal, opus = hard or high-risk. Every package gets a separate Opus review before it is reported done (subagent standard).

---

## 1. NGP/NGPC carts can still show old box art

### Current behaviour (3.1.0 + title match)
- A pocket cart (WS/NGP) is looked at once per label bundle: `pocketQueue` clears its `real`/`state` entries and sets one flag (`K/HomeCartLabels.kt:379-393`). The pass then either replaces the old automatic label with a bundled scan (`:928-934`) or, on NOT_FOUND, deletes it (`:959-972`). Both only act when the label's bytes equal `home-real-labels/<crc>.png` (`K/PersonalLabels.kt:91-99`).
- The shelf reads `Labels/<fnv(uri)>.png` (`R/runtime.rs:1980-1983`) and caches the drawn face on disk under a key that hashes the cart plus the label file's size and mtime (`R/cart_disk_cache.rs:34-67`).

### Root cause
The exact path on the owner's device is **not proven** (no log of the NGP carts' outcomes exists). The code has five defects that each leave the old box art on screen; all are verified by reading, which one fired is a hypothesis. NGP and WS share every line of this code, so the NGP-only sighting is most likely chance (8 NGP carts, few or none with a bundled scan, so all took the delete path; WS carts with a scan took the replace path, which does notify the shelf).

| # | Defect | Evidence | Lasts |
|---|---|---|---|
| A | The delete path never tells the shelf. `onSaved(uri)` is called only after a write (`K/HomeCartLabels.kt:952`), not after `label.delete()` (`:968`). A face already drawn keeps the box art. | verified | until the app restarts |
| B | The face disk cache computes its key **before** it draws (`R/cart_render.rs:107` key, `:113` draw reads the label). If a label lands between the two, a box-art face is stored under the "no label" key. After the label is deleted the cart has exactly that key again, and the box-art face comes back from disk at every start. | verified ordering; that it happened is a hypothesis | forever (until the cache revision changes or a label is picked, which matches "a Cart Studio pick replaces it") |
| C | Per-game rescrape (R1) puts the old label back: `stash` moves it aside (`K/LabelRescrape.kt:63`), the pocket pass finds nothing, `settle`/`restore` renames it back (`:80-89`, `:118`; `K/AutoCartLabels.kt:492-505`). | verified | forever |
| D | `pocketQueue` is one-shot and trusts `games()`. If the library cache is missing, unreadable or does not yet list a cart at that moment (`K/HomeCartLabels.kt:286-289` returns an empty list), the flag is still set (`:391`) and that cart is never looked at again. | verified | forever |
| E | Two carts with the same dump: the first replacement overwrites `home-real-labels/<crc>.png` with the scan (`:933`), so the second cart's old label no longer equals the copy and is kept as "EXISTS" (`:935`). Same when a ROM read fails four times (outcome NETWORK_ERROR, label untouched). | verified | forever |

### Design
1. **Notify on delete (A).** In the NOT_FOUND branch, after a successful `label.delete()`, call `onSaved(rom.uri)` (rename the parameter to `onChanged` in `fill` only if it stays source-compatible with the two other passes; otherwise leave the name). `nativeLabelChanged` already handles "label gone" (`R/runtime.rs:5222-5245` marks the face stale; the redraw finds no file).
2. **Face cache key check (B).** In the render worker compute the key, draw, compute the key again; store the face on disk only when both keys are equal (the face is still sent to the GL thread either way; the pending `nativeLabelChanged` redraw corrects it). Bump the pocket tag in `DiskCache::key` from `:pocket-label-v1` to `:pocket-label-v2` so any poisoned WS/NGP face is dropped (other systems keep their faces).
3. **Rescrape (C).** In `AutoCartLabels.runRescrapes`, for a platform with `PersonalLabels.folder(platform) != null`: after the pass, when nothing new was saved and the stashed label is not picked and `isUnchangedAuto`, drop the stash instead of restoring it. Put the rule in `LabelRescrape.settle(filesDir, uri, dropOld: Boolean)` so it is JVM-testable.
4. **Per-cart reset instead of one flag (D).** Keep `_pocket_labels_<version>_<LOGIC>` as it is for carts listed now, and add: `known(state, rom)` returns false for a pocket cart whose state entry lacks `"pocket": <resetKey>`; the NOT_FOUND branch writes that field. A pocket cart that already has a label and `real` entry but no `"pocket"` field in `home-real-labels/done.json` (value `true` today; store the reset key string instead) is treated as missing once. Net effect: every pocket cart is looked at once per bundle version whenever it first appears.
5. **Shared dump (E).** Before `:933` overwrites an existing, different `<crc>.png`, keep the old bytes as `<crc>.auto0.png` (one generation). `isUnchangedAuto` accepts either file. `CartLabelReset` already deletes the whole folder.
6. **One log line** per pocket cart that keeps a label: `POCKET_LABEL kept reason=picked|differs|no-real-copy|unreadable [platform] title` (Debug Log), so the next sighting names its cause.

### Files
`K/HomeCartLabels.kt`, `K/PersonalLabels.kt`, `K/LabelRescrape.kt`, `K/AutoCartLabels.kt` (runRescrapes only), `R/cart_render.rs`, `R/cart_disk_cache.rs`, `docs/ws-ngp.md`, `CHANGELOG.md`.

### Tests (no device)
- JVM `PersonalLabelsTest`: `isUnchangedAuto` with `.auto0.png`; per-cart reset decision as a pure function (`needsPocketLook(entry, key)`).
- JVM `LabelRescrapeTest`: settle with `dropOld` drops an unchanged auto label, keeps a picked one, keeps one that differs.
- Rust `cart_disk_cache`: key changes when the label file disappears; new test in `cart_render`: a label written between key and draw is not persisted (inject the draw through the existing test seam or split `render_one(cache, cart, draw: impl Fn)`), and `pocket_faces_cached_before...` updated for `v2`.

### On-device checks
Personal build over 3.1.0 with NGP carts that show box art: after one launch plus one restart they show a scan or text; R1 on a text cart stays text; Debug Log has no `POCKET_LABEL kept reason=differs` for carts the owner never picked. A picked label stays.

### Risk and migration
Low. Bumping the pocket tag redraws WS/NGP faces once (about 60 carts). The `"pocket"` field causes one more look at each pocket cart (no network in the public build: `guessBundled` returns null without a bundle). No file is deleted that the 3.1.0 rule would not already delete.

### Model
sonnet (Kotlin + small Rust), Opus review. Size: small (about 150 lines + tests).

---

## 2. Save-sync review findings (open since 3.0.23)

Source: the six one-line findings of the save-sync review of 2026-12-20, recorded in `docs/rom-sync-spec/RESUME.md` ("test5 round 3b"), `CHANGELOG.md` (Known issues in 3.1.0) and the handoff file. **The full review text is in none of them** (the notes say "see the review"), so each finding below was located again in the code. Where my reading may differ from the reviewer's intent it is marked.

### 2a. Bookkeeping files are not fsynced before the rename (Kotlin)
- Current, verified: temp file written with `writeText`, then renamed, no `fd.sync()`: `K/saves/cloud/CloudSync.kt:604-610` (marks: stale, fresh, offers), `K/saves/cloud/CloudStates.kt:666-667`, `K/saves/cloud/CloudStateSlots.kt:340-342` (ROM identity cache; falls back to a non-atomic rewrite), `K/saves/SaveIndex.kt:90-91` (the three-way **base** of every save), `K/saves/SaveNameCleanup.kt:704-706`, `K/saves/cloud/AutosaveBackups.kt:147,286`. After a power cut the rename can survive with an empty file: an empty `SaveIndex` turns every synced save into "never synced" (asks, no loss); an empty marks file drops FRESH_START/stale marks (a guard is lost).
- Design: move `RomAtomicFile` (`K/roms/RomQueue.kt:111-132`: tmp, fsync, atomic move, folder fsync) to a shared `K/saves/AtomicText.kt` (`write(file, text)` and `write(file, bytes)`), keep `RomAtomicFile` as a one-line delegate, and use it at the seven sites. A zero-length marks or index file on load is logged (`SlotLog`) and treated as today.
- Files: new `K/saves/AtomicText.kt`; the seven files above; `K/roms/RomQueue.kt` (delegate only).
- Tests (JVM): `AtomicTextTest` (content, no `.tmp` left, replaces existing, parent created); existing suites stay green.
- Risk: low. fsync cost on the Odin was already accepted for ROM Sync. Model: **haiku** (mechanical), Opus review.

### 2b. Import "Overwrite older only" is decided by file time
- Current, verified: `K/saves/ImportPlan.kt:145-150`: a differing save is NEWER when `entry.mtime > dest.mtime`, and the default policy writes NEWER (`:38`, `:43`). The archive time is whatever the exporting device or the loose file carried; SAF providers report 0 or second precision; a copy tool resets it. An automatic "import" backup is made first (`K/saves/SaveImporter.kt:297-303`), so the replaced save is recoverable, but the choice is still made by a clock, which 3.0.20 removed everywhere else.
- Design (keeps the owner's decided default, see Open decisions D2): NEWER additionally requires (1) both times > 0 and the archive's at least 2 minutes newer, and (2) the replacement passes the existing content guards (`BlankGuard`, `ShrinkGuard`, `SizeGuard` in `K/saves/cloud/CloudGuards.kt`). Anything else that differs becomes a new class `DIFFERENT` ("different, date not trusted"): skipped by Skip and Overwrite older only, written by Overwrite all, listed by name in the plan with both sizes and dates. Summary text gains "N different (kept; choose Overwrite all to replace)".
- Files: `K/saves/ImportPlan.kt`, `K/saves/android/SaveUi.kt` (plan text only), `KT/saves/ImportPlanTest.kt`, `docs/saves-export-backups.md`.
- Tests (JVM): equal times, zero times, 1 minute newer, blank archive copy, shrunken copy, size change -> DIFFERENT; clean 1 hour newer -> NEWER.
- Risk: low; fewer automatic overwrites. Model: **sonnet**.

### 2c. Same-named ROMs: one cloud name for two games, two names for one game
- Current, verified: a save's cloud path is `<Core>/<save stem>.<ext>`. The stem comes from `R/save_names.rs`: the first game to launch with a stem keeps the plain name, a later one gets ` [8 hex of its URI's SHA-256]` (`:1-21`, `suffix` `:63`). Both inputs are per device: launch order and the SAF URI. So (i) the same second ROM gets a different suffix on each device (two cloud identities, never syncs), and (ii) device A's plain `Game.srm` can be ROM X while device B's is ROM Y: the three-way merge then pulls X's save over Y's (`L == B -> PULL`), with only the size/blank guards in the way. `docs/cloud-saves.md` 3.10 documents "first wins". Saves carry no ROM identity (states do: `RomIdentity`, `K/saves/cloud/CloudStateSlots.kt:204`).
- Design:
  1. **Owner record per cloud save**: `slot-saves/_ids/<Core>/<stem>.id`, text lines `rom=<RomIdentity>` (up to 16) + `v=1`. Written create-only with the first push of a key; appended with `If-Match`.
  2. **Check before any automatic action** on a key's primary file: fetch the record (one small GET per changed game, cached by ETag for the session). ROM identity listed -> as today. Record missing -> create it on the next push (pull is allowed: legacy cloud data). Listed ids do not include this ROM -> never PUSH/PULL automatically: `ASK` with a new `ConflictReason.DIFFERENT_ROM` ("The cloud copy belongs to a different ROM file with the same name"), choices: **SAME GAME** (a patched or updated ROM: append this id, continue the normal decision) or **DIFFERENT GAME** (this device gives the game a separate name, below). Nothing is uploaded or replaced until answered.
  3. **Device-independent suffix**: a new collision (and DIFFERENT GAME) assigns ` [8 hex of RomIdentity]` instead of the URI hash. Existing `SaveNames.tsv` rows are never rewritten (no save is renamed); Clean Up Save Names keeps working on both forms.
  4. `RomIdentity` is already cached by (uri, size, mtime) (`RomIdentityCache`); a ROM up to 64 MiB is hashed once.
- Files: `K/saves/cloud/CloudSync.kt` (plan + resolve), new `K/saves/cloud/CloudIds.kt` (record format, decisions; pure), `K/saves/cloud/CloudGuards.kt` or `CloudSync.kt` (reason order), `K/saves/cloud/android/CloudUi.kt` + `CloudUiLogic.kt` (card text, two buttons), `R/save_names.rs` (`decide` takes an optional content id for new suffixes), `K/RetroArchStorage.kt` (passes the id when known), `tools/save-server/save_server.py` only if `_ids` needs a reserved-name entry (check `RESERVED_TOP`), fixtures, `docs/cloud-saves.md`.
- Tests: JVM `CloudIdsTest` (parse, append, cap, malformed), `CloudSyncTest` two-device scenarios on the fake server: X/Y swap asks and replaces nothing; SAME GAME appends and syncs; DIFFERENT GAME renames locally and pushes under the new name; legacy cloud file without a record still pulls; old client (no record logic) keeps working. Rust `save_names` tests: content suffix is equal for two URIs, old rows untouched.
- On-device: two devices, two different ROMs named alike (e.g. a translation and the original); update a translated ROM in place and confirm one SAME GAME question, once.
- Risk: **high** (save data, mixed fleet). An old build ignores `_ids` and behaves as today, so both devices must update for the protection. A ROM that is re-patched asks once per new file. Migration: none on disk; records appear lazily.
- Model: **opus** implements, second Opus reviews.

### 2d. An unconditional PUT can replace a save (server)
- Current, verified: `tools/save-server/save_server.py:1015-1065`: under `/slot-saves` a PUT with neither `If-Match` nor `If-None-Match` skips `_check_preconditions` and `os.replace`s the file (no `_versions` copy: versions are made by the client's COPY). The app itself never does this for save content (every call site is `CreateOnly` or `IfMatch`; the only `Unconditional` puts are the two status files, `K/saves/cloud/CloudSync.kt:2120-2122`, `K/roms/RomStatus.kt:135`), so the exposure is any other client (curl, rclone copy, a future bug). Reading of the finding: hypothesis, the note names no file.
- Design: for `/slot-saves/**` except `_devices/**`, a PUT without a precondition answers **428** ("send If-Match or If-None-Match: *"). Flag `--allow-unconditional-saves` (off) restores the old behaviour. Kotlin: one test asserting no `Unconditional` put outside `_devices/` on the fake server.
- Files: `tools/save-server/save_server.py`, `test_save_server.py`, fixtures, `README.md`; `KT/saves/cloud/CloudSyncTest.kt` (assertion in the fake).
- Tests (Python): 428 on bare PUT new and existing; `_devices/x.json` still 201/204; conditional puts unchanged; fixture replay still green.
- On-device: one full sync and one state upload against the updated server with 3.1.0 (old client) and the new build.
- Risk: medium-low: an old client path I did not find would start failing loudly (428) instead of overwriting silently. Model: **sonnet**.

### 2e. Windows: `os.replace` needs a retry (server)
- Current, verified: six bare `os.replace` calls (`save_server.py:270, 462, 512, 1065, 1334, 1400`). On Windows it raises `PermissionError` (WinError 5/32) while another handle has the destination open (a GET streaming it, the nightly `snapshot.py`, antivirus, the indexer). The PUT then fails with 500 and the temp file is unlinked. Not reproducible on Linux.
- Design: `_replace(src, dst)`: try `os.replace`; on `PermissionError` retry up to 10 times with 50 ms sleeps (0.5 s worst case, under `LOCK` where the caller holds it), then re-raise. Same helper in `prune_versions.py`/`snapshot.py` only if they rename (check).
- Files: `tools/save-server/save_server.py`, `test_save_server.py`. Tests: patch `os.replace` to fail N times then succeed (success), and always fail (error surfaces, temp removed).
- On-device: Windows PC, download a 60 MiB state while uploading the same one (or run the snapshot during a sync).
- Risk: low. Model: **haiku**.

### 2f. Pruning orders versions by the device clock (server tool)
- Current, verified: `prune_versions.py:75-77` orders `_versions` files by the `yyyyMMdd-HHmmss` in the file name (`VERSION_RE` `:26`), which the uploading device's clock wrote (`CloudLayout.version`, `K/saves/cloud/CloudSync.kt:76`). A device with a wrong clock makes old copies look newest, so `--keep 10` can drop the real latest ones. Kept eject states already use the server's `st_mtime_ns` (`:101`).
- Design: order key `(st_mtime_ns, name)` for versions too (the server wrote the file, so it is server time). `README.md`: move the data folder with timestamps preserved (`robocopy /COPY:DAT`, `rsync -a`); when every file of a group has the same mtime second (a careless copy) fall back to the name order and print a note.
- Files: `tools/save-server/prune_versions.py`, `test_prune_versions.py`, `README.md`. Tests: a future-dated name with an old mtime is dropped first; equal mtimes fall back to names.
- Risk: low (dry run by default). Model: **haiku**.

---

## 3. ROM Sync gaps

Source: `docs/rom-sync-spec/RESUME.md` (round 3b "open from the re-review"), `CHANGELOG.md` Known issues in 3.1.0, handoff test4/test5 leftovers.

### 3a. An empty mount point passes `roms_lost` (the main one)
- Current, verified: `tools/save-server/save_server.py:195-205`: the ROM root counts as present when `os.path.isdir(roms_root)`. On Linux/Unraid an unmounted share leaves its empty mount-point folder, so the check passes. Effects: the index is "complete" and empty; a device then lists every synced game under Clean Up ROMs > "No longer on the server" (removal is manual, but the list is wrong), and new device ROMs upload into the mount-point folder on the system disk (`os.makedirs` for a new system folder, `:1041`). The server's own state (`.slot-server/hash-cache.json`, `:239`) is also recreated there.
- Design (server): a **sentinel pair**. On the first start with a ROM root that holds at least one entry, write `<roms_root>/.slot-server/root-id` (random 16 hex) and the same id in the data root (`<root>/.slot-server/roms-root-id`). From then on `roms_lost()` is true when the data-root record exists and the sentinel is missing or differs (checked at most every 5 s, cached). A first start with an **empty** explicit ROM root does not write the pair and serves 503 with the stderr line "ROM folder is empty: put a game in it, or start once with --roms-init"; `--roms-init` writes the pair for a genuinely new library. `--roms-adopt` rewrites the record after the owner moves the library on purpose. Default `<root>/slot-roms` (not explicit) keeps today's behaviour.
- Design (app, second line): Clean Up ROMs shows a blocking warning instead of the list when, for a system, at least 20 synced games and more than half of them are "no longer on the server" ("The server lists almost none of your <system> games. If its ROM drive is unplugged, fix that first." SHOW ANYWAY / BACK). Pure decision in `RomCleanUp`.
- Files: `tools/save-server/save_server.py`, `test_roms_server.py`, `README.md`, `tools/save-server/windows/*` only if a flag must be passed (no); `K/roms/RomCleanUp.kt`, `K/roms/android/RomCleanUpPage.kt`, `KT/roms/RomTest6Test.kt` (or a new `RomTest7Test.kt`).
- Tests (Python): record + missing sentinel -> 503 on `/slot-roms`, `/roms/`, index; no `.slot-server` created; sentinel back -> served within the wait; empty first start -> 503, `--roms-init` -> served; existing non-empty library upgrades silently. (JVM): the 20 / 50 % rule.
- On-device / server: on the PC, start the server with the ROM drive letter missing (already 503) and with an empty folder of the same name (new: 503). Linux check only when the Unraid move happens.
- Risk: medium (a wrong 503 blocks ROM Sync, never saves). Migration: existing servers get the pair at the next start if the library is non-empty; D:\slot-save-server needs `romsync_common.py` + `save_server.py` copied and a restart.
- Model: **sonnet**, Opus review.

### 3b. A `samp1` entry with mtime 0 stays Kept
- Current, verified: Clean Up and the planner trust a sampled hash only when size **and** mtime equal the index entry's, and an unknown mtime (0) never matches (`K/roms/RomCleanUp.kt:77`, `K/roms/RomSyncPlan.kt:577`). `romApplyHashNote` keeps the entry's old mtime when only the mtime moved (`RomSyncPlan.kt:131-140`), so an entry recorded with mtime 0 can never gain one; the game stays "kept" (and a server update is a keep-both conflict) until it is downloaded again.
- Design: in `romApplyHashNote`, an entry whose recorded mtime is `<= 0` adopts the observed mtime when size is equal and the sampled hash equals the base (first observation; there is no earlier date to protect). A local file whose own mtime is 0 (provider does not report one) stays as today; say so in `docs/rom-sync.md` D11.
- Files: `K/roms/RomSyncPlan.kt`, test in `KT/roms/RomTest6Test.kt`. Tests: 0 -> adopted once; non-zero old mtime still kept; size change not adopted.
- Risk: low. Model: **haiku**.

### 3c. NTFS 8.3 short name of `slot-roms`
- Current, verified: `_resolve` recognises the ROM branch by the first URL segment's text (`save_server.py:689-698`, with special cases for stream names and trailing dot/space). `/SLOT-R~1/x` is not caught, resolves through NTFS to the same folder when the ROM root is the default `<root>/slot-roms`, and is then handled by the saves rules (replace allowed, no `.slotignore`, no create-only).
- Design: after `real = os.path.realpath(fs)` (`:714`; on Windows it returns long names), a request that was **not** classified as ROM but whose real path is inside the ROM root is refused with 403. One rule replaces guessing alias spellings.
- Files: `save_server.py`, `test_roms_server.py`. Tests: a symlink in the data root that points at the ROM folder is the Linux stand-in for the alias (403 on GET/PUT/PROPFIND); normal saves paths unaffected. Not verified until run on the Windows PC (`dir /x` shows the short name; `curl -X PUT .../SLOT-R~1/x`).
- Risk: low. Model: **haiku**.

### 3d. "Not now" asks again at every Check Now
- Current, verified: the first-push question is raised for a system whenever it has new device files and no stored answer (`K/roms/RomSyncPlan.kt:639-646`); NOT_NOW stores nothing (`:367`, `K/roms/android/ServerLibraryActivity.kt:893`). This matches the original spec (`docs/rom-sync-spec/30-operations.md:124`), the owner later asked for a snooze (handoff, test4 queue).
- Design: NOT_NOW stores `push_snooze[system] = {until: now + 24 h, files: sha256 of the sorted paths}`. While the snooze holds and the file set is unchanged the question is not asked by Check Now / Auto-sync; **Sync This System** (an explicit action on that system) always asks. A changed file set or the end of the 24 h asks again. Open decision D4 (length).
- Files: `K/roms/RomSyncPlan.kt` (pure rule), `K/roms/RomSyncPrefs.kt`, `K/roms/android/ServerLibraryActivity.kt`, `K/roms/android/RomSyncCore.kt` if it builds the plan input. Tests (JVM): snoozed, expired, changed set, explicit action.
- Risk: low. Model: **sonnet**.

### 3e. Notification Cancel during a network-retry wait
- Current, verified: after a failed step the engine clears `currentId` (`K/roms/RomTransfer.kt:207`) and then sleeps the backoff (30 s / 2 min / 10 min, `:91`, `:273`). The notification's Cancel calls `RomRuntime.cancelCurrent`, which returns false when `currentId` is null (`K/roms/android/RomRuntime.kt:60-64`), and the sleep only watches `stopRequested()` (`K/roms/android/RomQueueRunner.kt:175-181`). So Cancel is **ignored** during the wait, not merely late.
- Design: the engine keeps a `waitingId` during the backoff; `cancelCurrent` uses `currentId ?: waitingId`. The backoff becomes `waitOrCancel(id, ms)`: 500 ms steps, ends early on `cancelRequested(id)`, Cancel All or stop; a cancel ends the item Cancelled (part kept, as elsewhere).
- Files: `K/roms/RomTransfer.kt`, `K/roms/android/RomRuntime.kt`, `K/roms/android/RomQueueRunner.kt`. Tests (JVM, fake sleep): cancel at 1 s of a 30 s wait ends within one step and marks Cancelled; no cancel waits the full time; Cancel All likewise.
- Risk: low. Model: **sonnet**.

### 3f. A listing hashes big files inside the request
- Current, verified: PROPFIND writes `getetag` through `etag_for` (`save_server.py:868`), which for a ROM calls `rom_entry` and hashes the file on the spot when it is not cached (`:285-298`); `index.json` already reports `hash: null` for unhashed files (`rom_hash_lookup`, `:300-307`). A Depth 1 or infinity PROPFIND over a fresh folder therefore blocks on hashing every file (full SHA-256 up to 64 MiB each).
- Design: in the PROPFIND response of a ROM file use `rom_hash_lookup`; when it is None omit `getetag` and queue the file for the background hasher. GET, HEAD and single-file PROPFIND (Depth 0 on a file) keep the exact hash (a download needs it). Check first that the app and `slot-roms` CLI accept a ROM listing entry without an ETag (the app plans from `index.json`, `K/roms/android/RomSyncCore.kt:154`; the WebDAV parser must not reject the entry).
- Files: `save_server.py`, `test_roms_server.py`, `tools/slot-roms` only if its parser needs the tolerance, fixtures. Tests: a listing of an unhashed 1 MiB file returns at once without `getetag` and the hash appears after the worker ran (use the existing hash-worker test hooks).
- Risk: low-medium (protocol shape). Model: **sonnet**.

---

## 4. Path-independent label cache

### Current behaviour (verified)
- Every label is `Labels/<FNV-1a 64 of the ROM's SAF URI>.png` (`K/CartLabelPaths.kt:10-17`, same hash as `R/core_selection.rs:6-14`); the shelf reads exactly that path (`R/runtime.rs:1980-1983`, `R/runtime/cart_library.rs:135-137`). Sidecars share the name: `.title` (borrowed label), `.kind` (disc/cart art), `.picked` (Cart Studio / Import Label pick).
- The three passes decide "missing" by that file (`K/AutoCartLabels.kt:209`, `K/HomeCartLabels.kt:665-668`, `K/DiscLabels.kt:361`) and keep their "already tried" state by URI. Disc covers are cached as `disc-covers/<same name>` (`K/DiscLabels.kt:191`).
- So a ROM that is moved, or whose folder is removed and added again (a new tree URI), has no label: it is fetched again (network, and ScreenScraper quota in keyed builds), a **picked** label is lost from view, and the old files stay behind as orphans. Home carts soften this a little: the pass finds `home-real-labels/<crc>.png` again only by redoing the lookup.
- Decided 2026-12-09 (handoff "NEXT RELEASE (queued)"): key by title key or checksum, keep Cart Studio picks tied to it, migrate old `Labels\` files.

### Design
Keep the URI-named file as the only thing the shelf reads (no Rust change, no risk to drawing) and add an **identity index** that lets a label follow its game:
1. **Identity** of a cart = `platform | file name, case-folded | size in bytes` (all three are already in `rom-library-cache-v1.json`: `K/HomeCartLabels.kt:286-301`). Cheap for discs (no hashing of a 4 GB image), exact for a move or a re-added folder. A renamed file is a new identity (it refetches, as today). Open decision D5 offers the looser title-key variant.
2. **Index** `Labels/index-v1.tsv`: `identity <TAB> key <TAB> uri` (written with the `AtomicFile` writer the label code already uses, `K/HomeCartLabels.kt:361-372`; no dependency on 2a). Rebuilt on the label worker before the passes run (`MainActivity.startAutoCartLabels`): every current cart that has a label file records its identity.
3. **Adopt**: a current cart with no label file whose identity is in the index under another key that still has a file: if no current cart uses that old key, **rename** the png and its `.title/.kind/.picked` sidecars and the `disc-covers/` file to the new key; if another current cart still uses it (the same ROM in two folders), **copy** them. Then each pass carries its state from the old URI to the new one (`HomeCartLabels` state + `home-real-labels/done.json`, `DiscLabels` state, the handheld pass's tried list) through a small `adopt(oldUri, newUri)` each, so nothing is looked up again. Adopted URIs are published with `nativeLabelChanged`.
4. **One-time salvage of existing orphans** (best effort): for URIs that the passes' state files still list but the library no longer holds, derive the file name from the URI's last path segment and adopt when exactly one current cart of that platform has that name and no label.
5. Pure planner `LabelAdopt.plan(index, carts, existingKeys) -> List<Move>`; the Android part only renames/copies.
6. Not in scope (same URI key, listed so nobody assumes otherwise): per-game core choice and emulation settings (`R/emulation.rs:327-331`), Cart Studio shell files, favourites, recents. They still reset when a ROM moves.

### Files
New `K/LabelAdopt.kt` + `KT/LabelAdoptTest.kt`; `K/CartLabelPaths.kt` (key helpers), `K/HomeCartLabels.kt`, `K/DiscLabels.kt`, `K/AutoCartLabels.kt` (`adopt`, call order), `K/MainActivity.kt` (one call on the label worker + publish), `K/CartLabelReset.kt` (Redo All Labels deletes the index), `docs/late-labels.md` or a new `docs/label-cache.md` (three levels), `CHANGELOG.md`.

### Tests (JVM)
Move (rename incl. sidecars), duplicate (copy), picked marker follows, no adopt when the target already has a label, two candidates with one identity (newest file wins, deterministic), renamed file is not adopted, salvage only on a unique name, index survives a torn line, Redo All Labels clears it. No Rust tests needed.

### On-device checks
Label a PS1 disc and pick a Cart Studio label for an N64 game; move both files to another folder (and separately remove and re-add the ROM folder); Refresh Library: both labels are there at once with no `HOME_ART_RESULT`/disc fetch lines in the Debug Log.

### Risk and migration
Medium-low. Failure mode is a wrong label on a cart when two different files share platform, name and size (practically the same dump). Nothing is deleted; renames only touch orphaned keys. First run only builds the index.

### Model
sonnet, Opus review. Size: medium (about 300 lines + tests). Must run **after item 1** (same files).

---

## 5. "Small fixes"

### What the queue entry refers to
The entry is in the handoff's 3.0.22 release block ("Approved queue not started: unified manual save states; RetroArch hand-off Saturn/Dreamcast + save sync; small fixes; path-independent label cache"). It points back to item 6 of the 3.0.21 work queue: **"Small known issues: sibling system roots in Clean Up, queued-run cancel, DNS wait, shared launch deadline"** (same four words in the 3.0.20 block, "minor: ..."; also in `tools/fork-dev/HANDOFF.md:26, 521`).

**No definition exists** for any of the four in the handoff, `CHANGELOG.md`, `docs/` or the repo: only these names. They come from the 3.0.20 review rounds, whose reports are not in the repo. The readings below are my reconstruction from the code and are marked as such; each needs the owner's confirmation (or the 3.0.20 review report) before it is built. Nothing else is added to this item. (The four low/medium leftovers of the 3.0.21 release review, M2/L1/L2/L6, are a different list and are not in scope.)

| # | Name | Reading (inference) | Evidence in code | Proposed fix | Model |
|---|---|---|---|---|---|
| 5a | Sibling system roots in Clean Up | Clean Up Save Names checks that the plain name is free in the cores of one save family (`K/saves/SaveNameCleanup.kt:582-588`), per save location. With saves kept "with the ROMs", GB, GBC and GBA each have their own system folder holding the same `mGBA/` core folder; the check probably looks only in the game's own system root, not its siblings'. | family table verified; the per-root gap is **not verified** | Build the place list over every system root of the family's platforms; test in `SaveNameCleanupTest`. | sonnet |
| 5b | Queued-run cancel | CANCEL SYNC cancels the tokens of runs in progress (`K/saves/cloud/CloudCancel.kt:155-159`); a run still waiting in the cloud executor has no token yet and starts afterwards. | `cancelAll` verified; the executor queue not traced | A cancel generation counter: a run created before the last cancel starts already cancelled. JVM test with two queued runs. | sonnet |
| 5c | DNS wait | The host lookup runs on a helper thread and is waited for up to the connect timeout or 10 s (`K/saves/cloud/MiniHttp.kt:309-335`); the wait is not tied to the cancel token (only sockets are registered), and a timed-out lookup thread is left running. | verified | Wait in 100 ms steps and stop on `CancelScope.stopped()`; cap live lookup threads at one per host (reuse the pending future). | sonnet |
| 5d | Shared launch deadline | At launch the "cloud first" check (`K/saves/cloud/android/CloudUi.kt:1340`) and the launch check (`K/saves/cloud/CloudSync.kt:1156`) each get the whole LAUNCH CHECK BUDGET, so a dead server can hold a launch for about twice the budget; the state check already subtracts time spent (`K/saves/cloud/android/CloudStatesUi.kt:680`). | verified that each takes the full budget; that they run back to back for one launch is **not traced** | One deadline object created in `beforeLaunch` and passed to all three. | sonnet |

Files (all four): `K/saves/SaveNameCleanup.kt`, `K/saves/cloud/CloudCancel.kt`, `K/saves/cloud/MiniHttp.kt`, `K/saves/cloud/CloudSync.kt` (launch budget parameter only), `K/saves/cloud/android/CloudUi.kt`, their tests. Risk: low each; 5d touches the launch path (never block a launch: on any doubt, proceed). On-device: dead-server launch timed with a stopwatch (5d), CANCEL SYNC with the server unplugged (5b, 5c).

---

## 6. Unified manual save states

### What was agreed
One line, repeated in the handoff (3.0.20 block, 3.0.21 queue item 4): **"Unify manual save states: slot number as metadata, same-slot pull, slot-level conflicts with the cards, per-slot history in Cloud Copies, choose slot on pull."** No longer text exists in the repo or the handoff; the owner's fuller decisions may be in the Project doc `claude/slot-aj-save-sync.md`, which this session could not read (no Projects tool). The design below implements those five clauses and nothing more; D7 lists what the owner must confirm.

### Current behaviour (verified, `docs/cloud-states.md` section 5)
- A manual state is an immutable object `slot-saves/_states/<Core>/<stem>.m-<sha24>.state` + `.meta` + `.png`, create-only (`K/saves/cloud/CloudStateSlots.kt:18`, `StateMeta` `K/saves/cloud/CloudStates.kt:110-136`: no slot field).
- Sync is a set union of the newest 10 (`ManualDecide.plan`); a pulled state goes into the first free RetroArch slot, else the oldest unchanged imported one (`ManualSlotPick.pick`). Slot numbers are deliberately ignored ("a per-device accident", section 5.2). There are no conflicts and no questions; a local delete sticks through the `known` list.
- Result: slot 3 on the Odin and slot 3 on the Thor are unrelated states, and overwriting a slot on one device leaves the old content on the other as an extra Polaroid.

### Design
Objects stay immutable and content-addressed (no server change, no DELETE/MOVE). A small mutable **slot table** per game adds the numbering:
1. **Slot number as metadata.** `slot-saves/_states/<Core>/<stem>.slots`: header `slot-state-slots 1`, then lines `slot <TAB> sha24 <TAB> made <TAB> device <TAB> set-at` , newest first per slot, at most 10 lines per slot (0..9). The first line of a slot is its **head**; the rest is its history. Written create-only the first time, afterwards only with `If-Match` (compare-and-swap; 412 = re-read and re-plan once). New sidecars also carry `slot=<n>` (informational).
2. **Three-way per slot.** The state index gains `S <TAB> core <TAB> stem <TAB> slot <TAB> sha` (the base: what both sides held in that slot at the last sync). Pure `SlotDecide.decide(local, base, head)`:

   | Local slot | Cloud head | Action |
   |---|---|---|
   | = head | | record base |
   | = base, head differs | | **same-slot pull**: the head's object replaces this slot (the old content is on the server and is also kept in the local state backups first) |
   | differs from base, head = base | | push the object (if missing), then CAS the head |
   | both differ, not equal | | **ASK** with the CHOOSE A SAVE STATE cards (pictures, time, device): KEEP CLOUD / KEEP THIS DEVICE / KEEP BOTH (only when a slot is free on both sides) / LATER |
   | empty, base set (deleted here) | any | nothing: deletes never propagate; the slot is marked "forgotten" until the head changes again |
   | set, no base, head empty | | push + CAS (a new state) |
   | empty, no base, head set | | pull into the same slot |
3. **Per-slot history in Cloud Copies.** The Cloud Copies page groups manual states by slot from the table (head + history, with pictures from the existing `.png`); objects no table mentions (uploaded by 3.1.0 or older) are listed under "Other states".
4. **Choose slot on pull.** Restoring any copy from Cloud Copies asks for the destination slot (default: its own). A replaced local state must be backed up on the device first (new requirement for manual slots; the eject state already does this). The restored slot becomes a local change and is pushed as the new head by the normal rule.
5. **First unified sync of a game (migration).** No table on the server: this device creates it from its own slots (CAS create-only). Table exists and this device has no bases: match by content first (same sha in the same slot = base; same sha in another slot = this device moves its slot file to the cloud's number when that number is free here, otherwise leaves it and treats it as a new local state in a free slot); remaining local-only states take free cloud slots; a clash with no free slot is the ASK above. Nothing is asked when a free slot exists.
6. **Mixed fleet.** A 3.1.0 device keeps doing the union and never writes the table: its uploads appear as "Other states" and are placed by the first updated device that pulls them (free slot, then table). Document "update every device" as in `docs/cloud-saves.md` 11.4.
7. Guards kept: same ROM (`rom=`), same core, never during play, clock-skew rule, 64 MiB per-game cap, ring guard, MANUAL mode and per-game pause. `prune_versions.py --states` must keep every object a `.slots` table names.

### Files
`K/saves/cloud/CloudStateSlots.kt` (table format, `SlotDecide`, plan), `K/saves/cloud/CloudStateSlotSync.kt` (push/pull/CAS), `K/saves/cloud/CloudStates.kt` (index `S` records, report, the ask queue), `K/saves/cloud/CloudCopies.kt`, `K/saves/cloud/android/CloudManualStatesUi.kt` (slot move, backup before replace), `K/saves/cloud/android/CloudStatesUi.kt` (cards), `K/saves/cloud/android/CloudUi.kt` + `CloudUiLogic.kt` (Cloud Copies page, slot picker), `K/ManualStateLinks.kt` (link follows a moved slot), `tools/save-server/prune_versions.py` + test, fixtures, `docs/cloud-states.md` (new section 8, three levels), `CHANGELOG.md`. No Rust change (the launch import already turns slot files into Polaroids).

### Tests (JVM, fake WebDAV)
`SlotDecide` table; table parse/format/cap/torn file; CAS race (two devices set one head: second re-plans and asks); same-slot pull replaces only an unchanged slot; both-changed asks and each answer resolves (stale answers re-ask); KEEP BOTH; local delete never clears the head and is not pulled back; migration by content incl. the move; old-client objects; ring guard and cap still hold; Cloud Copies grouping; restore to a chosen slot. Python: prune keeps table-named objects.

### On-device checks
Two devices: save in slot 2 on A, sync, B shows it in slot 2; overwrite slot 2 on B, sync, A's slot 2 follows and the old one is in Cloud Copies > slot 2 history; overwrite on both, get the cards; delete on A, B keeps it and A does not get it back; restore an old copy into slot 5.

### Risk and migration
**High**: user-visible save states are replaced automatically for the first time (same-slot pull). Mitigations: only an unchanged-since-sync slot is ever replaced; a local backup is taken before every replace; objects on the server are never removed. Migration is lazy per game and never asks while a free slot exists.

### Model
**opus** designs the final table and decision code and implements the engine; sonnet may do the Cloud Copies page and texts after the engine is reviewed. Two Opus reviews (engine, then UI). Size: large.

---

## 7. Fast-forward audio time-stretching

### Current behaviour (verified)
- While fast-forwarding, the core's PCM for every emulated frame is queued (`R/runtime.rs:9014-9040`) and the Java writer plays it faster: Android's own stretch first (`PlaybackParams.setSpeed`, pitch 1.0, `K/MainActivity.kt:2509-2521`); when the device refuses it (Odin 3: "arguments out of range") it falls back to a raised sample rate, which raises the pitch (`:2530-2543`); if that is refused too, FF is silent. A low-latency track never takes playback parameters, so FF recreates the track (`:2439`, `:2504-2506`).
- 3.0.22 made Fast Forward Sound default to Off on fresh installs because of the raised pitch (`docs/koko-parked.md`).

### Design
1. New `R/audio_stretch.rs`: a streaming **WSOLA** time compressor for interleaved stereo `i16`. Window about 20 ms, 50 % overlap (Hann), similarity search of +/-5 ms on a mono, 4x-decimated copy; input hop = output hop x speed; speed 1.25 to 6.0, changeable between calls; `process(&[i16], speed, &mut Vec<i16>)`, `reset()`. No allocation after start (fixed ring buffers). About 200 lines.
2. Mode flag from Kotlin: `nativeFastAudioMode(mode)` replaces the boolean `nativeFastAudioSupported` (kept as a wrapper): 0 muted, 1 Android stretch, 2 raised pitch, 3 **slot stretch**. When Android refuses the stretch, Kotlin selects mode 3, leaves the track at 1x (no `setPlaybackRate`), and reports the track's sample rate.
3. In mode 3 the runtime runs the committed PCM through the stretcher before `enqueue_pcm_bounded` (same place, same FIFO limit); when FF ends it calls `reset()` and the normal path continues. Mode 2 stays as the fallback if the stretcher reports an overrun (output late by more than the FIFO limit twice in a second).
4. Phase 2 (optional, same package if cheap): with mode 3 a low-latency track does not need to be recreated for FF.

### Files
New `R/audio_stretch.rs`; `R/lib.rs` (mod), `R/runtime.rs` (the queue block only), `R/runtime/jni_exports.rs` (mode export), `K/MainActivity.kt` (the FF audio block only), `docs/` (short three-level note, new `docs/ff-audio-stretch.md`), `CHANGELOG.md`.

### Tests (Rust, no device)
Output length = input / speed within one window for 1.5, 2, 3, 4, 6x; a 440 Hz sine keeps its frequency within 1 % (zero-crossing count) at each speed; no click: largest sample-to-sample step on a sine stays below a bound; stereo stays aligned (identical L/R in, identical out); chunking invariance (feeding 137-sample pieces gives the same output as one call); silence in, silence out; speed change mid-stream keeps continuity; `reset()` clears the tail.

### On-device checks
Odin 3 (the device that refuses Android's stretch): FF at 2x, 3x, 4x, 6x in a GBA and a SNES game with music: pitch normal, no crackle, no growing delay after 60 s; Debug Log line `FF audio: speed=..., slot stretch`. One device where Android's stretch works: unchanged (mode 1).

### Risk
Medium: real-time audio path; a bug is heard at once but touches nothing persistent. Quality falls above about 4x (documented). No migration; the Fast Forward Sound default stays Off (D8).

### Model
sonnet implements, **Opus reviews** (the handoff asked for an Opus review of this one). Size: medium.

---

## 8. koko parameter page

### Current behaviour (verified)
- A koko preset's values are resolved as pragma default -> preset -> user -> forced (`crates/slot-gfx/src/koko/manifest.rs:700-706`); the "user" list is `KokoSpec.params` (`crates/slot-gfx/src/koko/mod.rs:43-48`). The only source of user values today is the Curvature row (`Settings::koko_curve_params`, `R/settings.rs:254-258`, key 160), one setting for every system (`R/runtime.rs:5683`).
- The manifest already carries each parameter's default, min, max and step (`manifest.rs:162-166`). There is no page to change any other parameter.

### Design (from `docs/koko-parked.md`, "Parameter page")
- Pause > Screen, shader Custom: a row **Shader Settings** opens a page with a curated list: DO_VIGNETTE, V_SIZE, DO_SPOT, S_POWER, the PIXELGRID mask strength, HALO power, BLOOM power, GAMMA_OUT, TEMPERATURE, SATURATION, NTSC_MIX (exact ids taken from the bundle's manifest; a name the installed bundle lacks is not shown). Curvature (DO_CURVATURE, GEOM_WARP_X/Y) stays on its existing row (D9).
- Each row: value "Preset" (no override) or a number; left/right steps by the manifest step within min..max; a **Reset to Preset** row clears the page. Changes apply live (`apply_koko`; the runner keeps its programs and rewrites uniforms).
- Storage: `Settings.koko_params: BTreeMap<koko_key, BTreeMap<param id, f32>>` (`#[serde(default)]`), plus a per-game override beside `screen_custom` in `R/emulation.rs`. Order handed to the runner: Curvature row values, then the page's (the page wins when both name one id; with D9's default they never overlap).
- Values are stored by parameter id, so a newer bundle that drops an id simply ignores it (`resolve_values` already skips unknown ids).

### Files
`R/settings.rs`, `R/emulation.rs`, `R/runtime.rs` (+ a new `R/runtime/koko_page.rs` for the page, to keep `runtime.rs` edits small), `R/runtime/ui_feedback_tests.rs`, `crates/slot-gfx/src/koko/mod.rs` only if the preset list must expose parameter metadata to the UI (a read-only accessor), `docs/koko-mode-s.md`, `CHANGELOG.md`.

### Tests (Rust)
Settings round trip and old-file load; step and clamp per manifest; "Preset" removes the entry; per-game override beats per-system; unknown id ignored; the spec handed to the runner contains the merged list in order; page rows only for ids the fixture manifest has; the row is absent without a bundle (public build).

### On-device checks
Personal build, SNES game, Custom: change Saturation and Vignette, see it live; Reset to Preset; set a per-game value and confirm another game keeps the system's; frame time in the Debug Log `koko` lines unchanged.

### Risk
Low (personal builds only: the public APK has no bundle and never shows Custom). Model: **sonnet**. Size: medium.

---

## 9. Global default shader preset

### Current behaviour (verified)
A system with no stored koko preset uses the constant `KOKO_DEFAULT_PRESET = "tv-ntsc"`, else the bundle's first preset (`R/runtime.rs:473`, `:5659-5665`); presets are stored per system (`Settings.koko_presets`, `R/settings.rs:1013-1016`). The player cannot choose the fallback.

### Design
- `Settings.koko_default: Option<String>` (`#[serde(default)]`). `koko_index` order: the system's own pick -> `koko_default` -> `tv-ntsc` -> first.
- Set it from the Shader row while it shows Custom: **Y = Use for all systems** (hint text on the row; message "Default Custom preset: <title>"). It sets only the fallback; a system that has its own pick keeps it (D10).
- `cycle_koko` keeps writing the per-system pick as today.

### Files
`R/settings.rs`, `R/runtime.rs` (`koko_index`, the Y handler on the Shader row), `R/runtime/ui_feedback_tests.rs`, `docs/koko-mode-s.md`. Tests: order of the four fallbacks; a default that the bundle no longer has falls through; old settings file loads; Y sets it and the message reads right.

### On-device checks
Set a default on SNES, open a Mega Drive game that never had a pick: it uses the default; a system with its own pick is unchanged.

### Risk: low. Model: **sonnet** (small; same lane as item 10).

---

## 10. Preset name on the Shader row

### Current behaviour (verified)
The Shader row's value is an index into the static `SETTING_VALUE_NAMES`; for the koko chain it is always the word "Custom" (`R/runtime.rs:1014`, `:1164-1165`). The preset's name is shown only as a passing message when the row is changed or cycled (`:2874-2875`, `:5703`).

### Design
The row shows `Custom: <preset title>` (the title without a leading "koko ", upper-cased like the other values, shortened with an ellipsis to the row's width). Needs a dynamic value text for one row: add `setting_value_text(key) -> Option<String>` consulted before the static table by the row painter (check `slot_ui`'s menu API takes an owned string; if it only takes `&'static str`, add the owned variant there). L1/R1 cycling updates it at once; the message stays.

### Files
`R/runtime.rs` (value text), `crates/slot-ui/src/` menu row drawing only if the owned variant is missing, `R/runtime/ui_feedback_tests.rs`. Tests: row text for a stored preset, for the default, after cycling, without a bundle ("Custom" is not offered), a long title is shortened; the two existing tests that assert `SETTING_VALUE_NAMES[26] == "Custom"` keep passing.

### On-device checks
Pause > Screen on the 551 px Retroid Pocket Classic and the KONKR: the text fits; L1/R1 changes it.

### Risk: low. Model: **sonnet** (small).

---

## Rounds

Version numbers are a proposal (D1). Nothing is released without the owner's go; each release needs the versionName bump on `build/test-apk-v2.2.2`.

| Round | Version | Contents | Why together |
|---|---|---|---|
| 0 | **3.1.1** | Controller list fix (f71412b4, already on this branch, in test8, awaiting playtest). The pocket title match (b382fe62) rides along: it does nothing in the public APK. | Ships alone as soon as test8 passes; no dependency on anything below. |
| S | server only (no app release) | 2d, 2e, 2f, 3a (server part), 3c, 3f | `tools/save-server` deploys to D:\slot-save-server independently of the APK; works with 3.1.0 clients (check 2d and 3f against the old client first). |
| A | **3.1.2** | 1, 4 (labels); 2a, 2b (saves); 3a (app part), 3b, 3d, 3e (ROM Sync); 5 (after D6); 9, 10 (shader row) | Low and medium risk, all testable off-device, no cloud format change. |
| B | **3.2.0** | 2c (ROM identity for saves), 6 (unified manual states), 7 (FF stretch), 8 (koko parameter page) | New behaviour and cloud format additions; needs two-device playtests and "update every device". 2c before 6. |

## Work packages

Files do not overlap inside a round, so the packages of a round run in parallel; lanes marked "then" are sequential inside one package. Every package: own branch off the round's base, tests listed in its item, a changelog fragment `docs/next-round-spec/changes/<WP>.md` (the lead merges fragments into `CHANGELOG.md` and the docs index, so no two packages edit `CHANGELOG.md`), then an Opus review.

| WP | Round | Items | Owns (nobody else touches) | Model |
|---|---|---|---|---|
| PY | S | 2e, 2f, 3c (haiku) then 2d, 3a-server, 3f (sonnet) | `tools/save-server/**`, `tools/slot-roms/**`, server fixtures | haiku + sonnet |
| L | A | 1 then 4 | `K/HomeCartLabels.kt`, `PersonalLabels.kt`, `LabelRescrape.kt`, `AutoCartLabels.kt`, `DiscLabels.kt`, `CartLabelPaths.kt`, `CartLabelReset.kt`, new `LabelAdopt.kt`, `K/MainActivity.kt` (round A: label worker only), `R/cart_render.rs`, `R/cart_disk_cache.rs`, their tests | sonnet |
| SV | A | 2a (haiku) then 2b, 5a-5d (sonnet) | `K/saves/**` and `KT/saves/**`, `K/roms/RomQueue.kt` (the one delegate edit) | haiku + sonnet |
| RS | A | 3a-app, 3b, 3d, 3e | `K/roms/**` except `RomQueue.kt`, `KT/roms/**` | sonnet (3b haiku) |
| SH | A | 9 then 10 | `R/settings.rs`, `R/runtime.rs`, `R/runtime/ui_feedback_tests.rs`, `crates/slot-ui/**` | sonnet |
| CL | B | 2c then 6 | `K/saves/**`, `KT/saves/**`, `K/ManualStateLinks.kt`, `K/RetroArchStorage.kt`, `R/save_names.rs`, `tools/save-server/prune_versions.py` + fixtures | **opus** |
| RT | B | 7 then 8 | `R/runtime.rs`, `R/runtime/**`, `R/settings.rs`, `R/emulation.rs`, new `R/audio_stretch.rs`, `R/lib.rs`, `crates/slot-gfx/src/koko/**`, `K/MainActivity.kt` (round B: FF audio block only) | sonnet, Opus review |

Review: one Opus reviewer per round on the merged result (build in CI, tests, diff against this spec, decisions honoured), before any personal test APK. Round A and round S can run at the same time. Round B starts from the released round A.

Not verifiable off-device (all rounds): everything Android-side beyond pure-JVM tests, Windows/NTFS server behaviour (2e, 3c), an Unraid mount (3a), audio quality (7), shader looks (8-10).

## Open decisions (owner)

| # | Decision | Recommended default |
|---|---|---|
| D1 | Release split and numbers | 3.1.1 = controller fix alone, now; 3.1.2 = round A; 3.2.0 = round B; server round S deployed when ready. |
| D2 | Import "Overwrite older only" (2b): keep it as the default with content guards and a 2-minute margin, or stop deciding by date at all (differing saves always skipped unless Overwrite all)? | Keep the default, add the guards and margin (an "import" backup is already made first). |
| D3 | Same-named ROMs (2c): when the cloud save belongs to a different ROM file, ask SAME GAME / DIFFERENT GAME, or separate silently? Note: an updated translation asks once per new file. | Ask. |
| D4 | "Not now" snooze (3d) | 24 hours or until the set of new files changes; Sync This System always asks. |
| D5 | Label identity (4): exact (system + file name + size) or loose (title key, so a renamed or re-versioned file keeps its label but region variants can share one)? | Exact. |
| D6 | Small fixes (5): the four names have no written definition. Confirm the readings 5a-5d, or point to the 3.0.20 review text. | Build 5b, 5c, 5d as read (each is a verified code gap); build 5a only after it is confirmed. |
| D7 | Unified manual states (6): (a) is the five-clause reading right; (b) both changed in one slot: cards with KEEP BOTH when a slot is free; (c) first unified sync matches by content and never asks while a slot is free; (d) deleting a state on one device does not remove it elsewhere. | Yes to all four. |
| D8 | FF stretch (7): no new setting (slot's stretch simply replaces the raised pitch where Android cannot stretch); keep stretching above 4x although quality drops; Fast Forward Sound default stays Off until an on-device listen. | As stated. |
| D9 | Parameter page (8): the eleven parameters listed, curvature left on its own row; stored per system with a per-game override. | As stated. |
| D10 | Global default preset (9): Y on a Custom Shader row = "Use for all systems"; it sets the fallback only and leaves systems that have their own pick. | As stated. |
| D11 | Server strictness: 2d refuses a save PUT without a precondition (428); 3a answers 503 for an empty ROM folder at first start until `--roms-init`. | Enable both by default. |

## Sources not available to this spec
- Project docs `claude/slot-aj-next-release-decisions.md`, `claude/slot-aj-next-release-decisions-addendum.md`, `claude/slot-aj-save-sync.md`: not readable here (no Projects tool). Decisions were taken from the repo copies instead (`docs/saves-decisions.md`, `docs/rom-sync-spec/01-decisions.md`, the handoff). If those Project docs say more about items 2c, 5 or 6, they win over this spec.
- The full text of the 2026-12-20 save-sync review and of the 3.0.20 review rounds (items 2 and 5): only one-line summaries exist.
- The pre-scrape tool `tooling/label-prescrape` is on the PC, not in the repo (item 1 relied on `add_labels.py`, which packs only entries of kind "label").
