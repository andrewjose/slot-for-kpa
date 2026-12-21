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
