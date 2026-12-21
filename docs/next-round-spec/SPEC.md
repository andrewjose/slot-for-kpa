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
