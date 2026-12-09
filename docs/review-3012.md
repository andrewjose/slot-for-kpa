# slot AJ 3.0.12 review (feature/neogeo-geolith, 981a6ff..7d97a89)

Independent Opus review, read-only. Commits: b346215, 0005aa4, ce8a029, c8c3acb, 48e67fa, 7d97a89 (+ RESUME-only commits).

## Verdict: NOT safe to push to build/test-apk-v2.2.2 yet

A push starts two workflows: test-apk.yml (build, publish a `--latest` release, then the rollbacks job) and launchbox-index.yml (its path filter matches `tools/launchbox-index/**`, so the art index is republished in the new 4-column format). Fix these first:
- **P0-1** versionName is still 3.0.11. CI fails safely at "Read app version", but it wastes a run number.
- **P0-2** The first rollbacks run would publish stamped 3.0.7–3.0.11 APKs. Anyone who installs one loses OTA updates for good.
- **P0-3** The face cache revision was not bumped. Existing N64, Neo Geo, PS2 and TG-CD carts would show the old mould art, stretched.

The P1s are strongly recommended in the same push. Without them the cart/disc art feature does nothing on existing installs, and a user who rolls back cannot get back to the latest version.

---

## P0 (fix before release)

### P0-1 versionName not bumped
`android/app/build.gradle.kts:28` still says `versionName = "3.0.11"`, and tag v3.0.11 exists on origin, so test-apk.yml exits at "Read app version" (`Tag v3.0.11 already exists`). Nothing is published, but the CI run number is spent.
**Fix:** set `versionName = "3.0.12"`. Also complete the CHANGELOG 3.0.12 entry (see P2-8).

### P0-2 Rollbacks to any release before 3.0.12 can never update over the air
`tools/fork-dev/rollback/build_rollbacks.py:93-96` (stamped_name) and `:208-209`. All rollback APKs get the versionName `"X (rollback from Y)"`. The APKs that exist today are 3.0.7–3.0.11, and each one contains that release's own `SlotUpdatePolicy.parse`. I checked v3.0.11 via the API: it has no `substringBefore(" (")`, so `parse("3.0.11 (rollback from 3.0.12)")` returns null. `eligible()` and `newer()` then return false for every candidate, so the installed rollback is never offered another update. Those builds also have no Previous Versions screen. The only ways out are a manual sideload of a later release with a higher code, or uninstalling (which loses app data). docs/previous-versions.md says "a rolled-back app can still take normal updates", which is false for every rollback the first run would publish (the default count of 5 gives 3.0.7..3.0.11).
**Fix (pick one):**
  a. Lowest risk for this release: in `select_releases`/`main`, offer only releases whose app understands stamped names. Skip `previous` entries older than 3.0.12, for example `MIN_STAMPABLE = (3,0,12)`. The first index then holds only the 3.0.12 re-stamp. Update the docs.
  b. Keep the plain versionName (`"3.0.10"`) for originals older than 3.0.12, and in the new app detect a stamp by code as well as name:
     `isStamped(name, code) = name has the marker || (code >= 3_001_000 && code % 1000 != 0)`.
     Old-scheme codes are all below 3_001_000, and real new-scheme releases are multiples of 1000. The old updater would then offer the raw latest release, and that install fails validPackage (lower code), so the user sees "failed". The next real release installs normally. Document this.
  Add a test_rollback.py case for whichever you choose.

### P0-3 Cart face disk cache not invalidated for the redrawn moulds
`crates/slot-android/src/cart_disk_cache.rs:37`: the key is `"KONKR-cart-r102-v8-hd3:{cart:?}"` plus the theme and the ROM/label length and mtime. ce8a029 redrew neogeo (312x396 -> 312x224), n64 (288 -> 236 tall, new label bay), dvd (420 -> 439) and gave TG-CD its own TgCd mould. None of that is in the key. `Cart`'s Debug is unchanged for these carts (their `shell` is None), so `cart_render.rs:100` reads the old faces from `Cache/cartridge-faces-qa102`. The shelf then draws them into the new `shelf_box_for` size, so they appear squashed or stretched and keep the old art. This lasts until the label changes or the user runs Redo All Labels.
**Fix:** bump the revision string, for example `...-hd4` (or add a mould-art version constant to the key). Optionally rename the directory too so the old cache gets trimmed.

## P1

### P1-1 The one-time cart/disc-art recheck runs against stale 3-column lists
`DiscLabels.kt:91-96, 290`. `LaunchBoxArt.index()` (`LaunchBoxArt.kt:107-112`) treats a cached TSV as fresh for 7 days. The published art-index is still 3-column: I fetched launchbox-n64.tsv and it has no column 4. On the first label pass after the update, `recheckCartMisses` clears the misses and sets `_cart_art_v2` for good. `Kind.MEDIA` then finds nothing in the cached 3-column list, so each game gets a box again or is recorded as a miss again. The recheck is used up, and those games never get cart or disc art. Games that already had a box label never get disc art either, because the recheck only covers misses; that is a product decision, but say so in the changelog.
**Fix:** (1) Republish art-index before or with the release. A push to build/test-apk-v2.2.2 does trigger launchbox-index.yml, but watch that it finishes green. (2) Only set `CART_ART_KEY` once the platform's parsed list has at least one `media` entry. Alternatively, treat a cached list with zero column-4 entries as stale once and refetch it.
Note: launchbox-index.yml says "weekly from the default branch", but origin/main has neither the workflow nor build.py, so the schedule never runs. The index only refreshes on pushes.

### P1-2 Cart Studio's label save leaves a stale `.kind` = disc
`crates/slot-android/src/runtime/cart_studio.rs:913-921` (`commit_cart`) writes `Labels/<key>.png` and `.picked` but does not remove `Labels/<key>.kind`. Example: a PS2 game that got disc art, where the player then picks a box label in Cart Studio with Shape left on Automatic. `refresh_disc_shell` / `label_is_disc` still say disc, so the box gets cut to a circle on a bare disc. The only Kotlin code that clears the sidecar is the DiscLabels pass.
**Fix:** in `commit_cart`, when `outcome.label.is_some()`, remove `Labels/{key}.kind`, ignoring NotFound. Or write `disc` only if the picked picture came from a disc source. Add a Rust test.

### P1-3 After a rollback the user cannot return to the latest version (latest re-stamp has the lowest code)
`build_rollbacks.py:80-90, 208`: `latest = base` and previous k = `base + k`. After rolling back to any entry, the latest's re-stamp is below the installed code, so neither Previous Versions nor `stampOf` (`PreviousVersions.kt:106-107`) can offer it. Only the next real release or a manual Force run of rollback-apk.yml frees the user, and that workflow can't be dispatched until it is on main. The docs admit this (the "One-way ratchet" section), but the code comments contradict it ("plus the latest, so a user who rolled back can step forward again").
**Fix:** give the latest re-stamp the top code (`base + count`) and the previous k `base + count - k`, or `base + k - 1` ordered by age. "Undo my rollback" is the escape hatch that matters most. Going further back from a rollback then needs a Force run, which is the rarer case. Update the docstrings, the docs and the test_rollback expectations.

### P1-4 A stale index hides updates from rolled-back users for up to 7 days
`SlotUpdater.kt:213-218` resolves through `indexEntries(false)`, which uses the 7-day cache. Once a new release N ships, the cached index has no re-stamp of N, so `stampOf` returns null and the user is shown CURRENT ("up to date"). If the index fetch fails with no cache, the result is null, which also shows CURRENT instead of FAILED.
**Fix:** when the cached lookup misses, retry with `indexEntries(true)`. If the index's newest version is older than `release.version`, return the raw release: its code is at least the next multiple of 1000, above every stamp, because of the 999 cap. Throw IOException when no index is available, so check() reports FAILED.

## P2

1. `tools/fork-dev/rollback/run-ci.sh:9`: `yes | sdkmanager` under `set -o pipefail` exits 141 (SIGPIPE on `yes`). It only matters when build-tools 35.0.0 is missing from the runner. Fix: `{ yes || true; } | ...` or `set +o pipefail` around it.
2. `hex_entry.rs:113-121`: backing out of the first Custom entry sets `band_colour = Default` and persists it, but never calls `apply_band_colour()`. Stepping from Black to Custom and pressing B leaves the bars black while the setting says Default, until the next apply or restart. Also, stepping left from Default lands on Custom and opens the keypad straight away. Fix: store the previous colour in `HexEntry`, restore it on Cancel and call `apply_band_colour()` if it changed.
3. `runtime.rs:5025` `reload_cart_label`: `refresh_disc_shell` changes `cart.shell`, but `Shelf::shells` (shelf.rs:75, a cached `body_of`) is not refreshed. Side carts then draw the old mould's backing shadow (a rectangle behind a round disc), and the star uses the old `shelf_grow`, until the shelves are rebuilt. The foot line is the same for all disc moulds, so the position is fine. Fix: add `Shelf::refresh_body(i)` and call it there.
4. `SlotUpdater.previousVersions` shares the `running` flag with check and download. While a check runs, the list says "could not be loaded". Fix: say "busy, try again" or queue the request.
5. A rollback APK deleted by a newer run while a device still has the 7-day cached index fails with "Couldn't download or verify". Fix: on failure, refresh the index once (`indexEntries(true)`) and re-show the list.
6. Personal builds: `make-personal-apk.sh` always takes the CI APK as-is, so after a rollback (higher, stamped code) the owner cannot install a personal build of the current release over it. Add an optional `--code/--name` restamp step that reuses restamp_apk.py. Today the manual path is only in the docs.
7. Saved shells: TG-CD games with an explicitly stored `jewelcase <hex> <finish>` (from a Cart Studio colour pick, since TG-CD had no auto shell) keep the PlayStation jewel case rather than the new TgCd case. Acceptable, since it respects the pick, but mention it in the changelog. Older builds (rollbacks) ignore the unknown `tgcd`/`disc` outlines (`ShellChoice::parse` returns None and the entry is skipped). They do not crash.
8. CHANGELOG.md v3.0.12 lists only Band Colour. Add Previous Versions, cart/disc art, the new moulds and the TG-CD case, the disc shelf item, the personal-build update guard and the versionCode scheme. GitHub release notes are generated from the git log, so this only affects the repo doc.
9. Rolling back across 3.0.10 (from 3.0.12 to 3.0.7–3.0.9) crosses the controls-file migration. Older builds load leniently, and the backup exists, but I have not verified that 3.0.9 reads a 3.0.10+ controls file sensibly.
10. `CartArt.WINDOWS` are estimates (the code says so). Check N64, Neo Geo and FDS crops on real LaunchBox renders once the index is published. A flat (non-cut-out) cart scan is used whole.

## Checked and OK
- **versionCode scheme.** gradle `3000000 + run*1000` and CI `code + SLOT_FORK_RUN*1000` agree, and Publish re-checks the code against badging. The last release (3.0.11) has code 3000058 (run 58). The next run, 59 or later, gives 3059000 or higher, above every old-scheme code. No int overflow until run ~2.1M. With the cap, rollback codes stay below the next real release. Old-scheme latest (`assign_codes(3000060…)`) is tested.
- **Nothing else depends on the code.** No other tool reads versionCode. The personal pipeline (add_bios.py, v2sign.py, make-personal-apk.sh, and the E:\ tooling copy) keeps the CI manifest untouched, and cert.der matches debug.keystore (SHA-256 D1:4B:EF:…:2C), so a personal build and a rollback share a signer.
- **restamp_apk.py on the real v3.0.11 APK.** An independent AXML walker (/tmp/rv-scripts/axml_dump.py) shows only versionCode and versionName changed: chunk sizes are consistent, the pool grows from 109 to 110 strings, and the resource map and other attributes are intact. All 222 zip entries are byte-identical with the same compression method. No aapt/apksigner here, so signing and install were not run.
- **Updater safety.** The `rollbacks` tag fails SlotUpdatePolicy.TAG in both old and new builds, so the in-app updater never picks it up. The release is created `--prerelease --latest=false`. `allowedAsset` accepts `/andrewjose/slot-for-kpa/releases/download/rollbacks/…`. `parseIndex` pins the apk name to `slot-aj-<ver>-rb<code>.apk`, the SHA, the size and the code range. `validPackage` checks the exact expected code, a higher code and the same signers.
- **Workflows.** All workflow YAML parses. Permissions are `contents: write`. continue-on-error on the rollbacks job cannot fail a published release. The shared `rollback-apk` concurrency group is fine. Assets are deleted only after the new APKs and index are uploaded, so the stale-delete is safe for fresh clients.
- **SettingsBackup** throws before any download if the private copy fails, and the caller aborts with a toast. A save-folder copy failure is logged only. A second backup in the same second throws (copyTo overwrite=false), which also aborts safely.
- **Band Colour serde.** Old files load: band_hex is skipped when None, and band_colour defaults. Builds from v3.0.2 to v3.0.11 use `lenient_from_slice` (checked v3.0.7 and v3.0.11 via the API), so `band_colour: "custom"` drops only that field (back to Default plus a load warning), and an unknown `band_hex` is ignored. No crash.
- **Index constants and keys.** SETTING_VALUE_NAMES: Neo Geo values pinned at 172.., CUSTOM at 179, with a test. MENU_TEXT is 165 entries (Previous Versions at 164), UI_ACTION 54 is unique (MainActivity 50–54), and overlay menu id 32 is unique. `keyboard_repeats` for HexEntry repeats 21/22/99.
- **Outline and moulds.** `Outline::NAMES` is 22, `HomeMould::ALL`/`ARTS` are 19, and all Rust matches compile (exhaustive). Every mould gets a home shadow (HomeMould::ALL). Disc mask maths are tested and idempotent.
- **LaunchBoxArt.parse** still reads 3-column rows. Older apps reading the 4-column TSV drop media-only rows (empty column 3) and ignore column 4, so no crash.
- **Kotlin static read.** Imports, the `SlotLog as Log` alias (no bare `SlotLog.` in aliasing files), nullability and smart casts (Kotlin 2.0.21/K2; `png ?: continue`), `Release(version, page, apk, sha)` argument order, SlotModalDialog API, `resumed`/`screenshotWorker`/`SAVE_ROOT` and the test-referenced symbols (including internal `pickRegion`; org.json is on the test classpath). I found no compile errors, but this is not a substitute for Gradle.

## Runs
- `cargo +stable check --offline -p slot-android`: OK (warnings only).
- `cargo +stable check --offline -p slot-ui --examples`: OK.
- `cargo +stable test --offline -p slot-ui --lib`: 54 passed, 1 failed. The failure is `toast::tests::every_toast_is_set_at_full_size`, the known one CI excludes.
- `cargo +stable test --offline -p slot-android --lib`: 440 passed, 0 failed, 2 ignored (includes the hex_entry, settings and runtime row tests).
- `cargo +stable test --offline -p slot-store --lib`: OK.
- `tools/fork-dev/rollback/test_rollback.py`: 7 OK.
- `tools/launchbox-index` unittest (also with `-I`, as the workflow runs it): 4 OK.
- restamp of the real v3.0.11 APK: structurally verified as above.

## Could not verify
- Kotlin compile and JVM unit tests (no Gradle offline), so the Kotlin review is static only.
- Signing, zipalign and install of a re-stamped APK (no build-tools or device), so Android has not actually accepted a rollback APK.
- The whole rollback-apk / rollbacks job against real GitHub (gh GraphQL is blocked here).
- The rollback dialogs and the HexEntry page on a device, and the look of the new moulds and disc faces on the shelf.
- LaunchBox "Cart - Front" and "Disc" crops (`CartArt.WINDOWS`), and whether the art-index workflow finishes green with build.py's column 4.
- Older builds (3.0.7–3.0.9) reading 3.0.12's controls file after a rollback.
