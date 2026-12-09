# Previous versions (stepping back a release)

Settings > Interface > Previous Versions lists the last releases of slot AJ and
installs the one you pick over the one you have. Three levels follow: what it
does for a player, how it works for an engineer new to Android packaging, and
the exact flows for someone who has to debug or extend it.

## 1. Plain language

- Open Settings > Interface > Previous Versions (A on the row). slot. fetches a
  short list from the fork's releases page and shows the versions you can go
  back to, with the date and one line about what that release changed. The
  newest entry is the current release again, so you can step forward after
  going back. Only releases from 3.0.12 on are listed: older versions have no
  Previous Versions screen and cannot take updates after a rollback, so going
  back to them would strand the app.
- Pick one. slot. tells you what is about to happen and asks. Choose "Back up
  settings, then install". slot. first copies your settings and controls
  (nothing of your games or saves is touched), downloads the older version,
  checks it, and then Android's own installer takes over. You press Install
  there. Nothing is ever installed without those two confirmations.
- Your games, saves, states and folders stay. Settings stay too, but a version
  older than the one you had may not know a newer setting, and drops it the
  next time it saves. The backup is the way back: copies are in the app's
  files and, when a save folder is chosen, in its `backups` folder, named by
  date and time.
- The list is remembered for 7 days; "Refresh list" fetches it again.
- If you run the personal build (your BIOS and wallpaper packed in), slot. no
  longer offers the public update by itself in the background. Check for
  Updates still works when you press it, and installing the public build asks
  first, because that build has no BIOS or wallpaper of its own. Copies
  already made into slot.'s folders stay.

## 2. For engineers new to Android packaging

- Android keeps one number per install, the **versionCode**, and refuses to
  install an APK whose number is lower than the installed one
  (`INSTALL_FAILED_VERSION_DOWNGRADE`). The human-readable **versionName** is
  decoration. So "install the old release" is impossible as published.
- Updates also need the same **signing key**: the installer compares the
  signer certificates of the old and new APK. The fork's CI signs every build
  with one committed test key (`.github/test-signing/debug.keystore`), so a
  re-signed copy with that key is a legitimate update.
- The trick: take the old release's APK, change only `versionCode` (and the
  displayed `versionName`) in its binary `AndroidManifest.xml`, and sign it
  again with the same key. The code (compiled app, cores, assets) is
  byte-identical to the old release. This is **re-stamping**, not rebuilding:
  it needs no toolchain, takes seconds, and cannot differ from what was
  tested. Rebuilding from the old tag was rejected: ~40 minutes and a NDK
  build per version, toolchain drift (the Rust/NDK/SDK pins change), and a
  result that is not the file people ran.
- CI (`tools/fork-dev/rollback/build_rollbacks.py`, run by the `rollbacks` job
  of `test-apk.yml` after each published release, and by hand through
  `rollback-apk.yml`) downloads the last N=5 previous releases and the latest,
  verifies each against its `SHA256SUMS.txt`, re-stamps, zip-aligns, signs
  (v2 and v3, as minSdk 31 needs), verifies the result with `apksigner` and
  `aapt`, and publishes the APKs plus `rollbacks.json` on the release
  `rollbacks`. That release is a prerelease with a non-version tag, so the
  in-app updater ignores it.
- **Which releases.** Only 3.0.12 and later (`MIN_STAMPABLE` in
  `build_rollbacks.py`). Older apps cannot parse the `(rollback from ...)`
  versionName (their update check would never offer anything again) and have no
  Previous Versions screen, so a rollback to them could not be undone except by
  a manual sideload or an uninstall.
- **Version codes.** A real release is `3000000 + 1000 x CI run`. The 999 codes
  above it are reserved for rollbacks: for each batch,
  `base = max(latest release code, highest code of the previous index) + 1`;
  with N previous releases the re-stamped latest gets the TOP code
  `base + N`, previous release k (1 = newest) gets `base + N - k`. Newer means
  higher, so after rolling back to an entry the latest and every newer entry
  still out-rank the installed code: "undo my rollback" always works. The next
  real release is at least 1000 above and outranks every rollback, so a
  rolled-back app can still take normal updates. (Builds before this scheme
  used `3000000 + run`; the new scheme is strictly above all of them.)
- **One-way ratchet.** Because Android never lets the code go down, after a
  rollback only entries with a higher code are installable (the newer
  versions). The app hides the rest. Going further back than the installed
  rollback needs a fresh, higher batch: run Rollback APKs with Force.
- **Updates after a rollback.** The re-stamped name looks like
  `3.0.12 (rollback from 3.0.14)`. `SlotUpdatePolicy.parse` reads the part
  before ` (`, so version comparison still works. The release that is "newer"
  by name may have a *lower* code than the installed rollback, so the updater
  swaps it for that release's own re-stamp from the index. If the cached index
  has no such re-stamp it fetches the index once more; if the index is older
  than the release, the release's own APK is used (its code is at least the
  next multiple of 1000, above every stamp); if no index can be loaded the
  check reports "failed", not "up to date". Logic in
  `PreviousVersions.updateChoice`.
- **Personal builds** are the CI APK plus `assets/bios/*` and
  `assets/personal/*` added outside CI (`tools/fork-dev/personal-apk`). The
  updater detects them from the asset list (like `BiosLibrary.hasBundled`),
  skips the automatic check and warns before installing the public APK.
- The app side is `PreviousVersions.kt` (pure helpers, unit tested),
  `SlotUpdater.kt` (index fetch with the same HTTP code, cache and installer
  path as updates), `SettingsBackup.kt`, and the dialogs in `MainActivity.kt`
  (`SlotModalDialog`, controller friendly: B backs out, first button is Cancel).

## 3. Deep technical

### Index (`rollbacks.json`, schema 1)

```json
{"schema": 1, "package": "fyi.slot.konkr.diag", "basedOn": "v3.0.13",
 "generated": "2026-12-09T01:02:03Z",
 "entries": [{"versionName": "3.0.12", "originalTag": "v3.0.12",
   "stampedName": "3.0.12 (rollback from 3.0.13)", "versionCode": 3061001,
   "latest": false, "apk": "slot-aj-3.0.12-rb3061001.apk",
   "sha256": "<64 hex>", "size": 48431372, "date": "2026-12-02",
   "note": "first changelog line of that release"}]}
```

`PreviousVersions.parseIndex` accepts an entry only if `originalTag` is a fork
tag (`SlotUpdatePolicy.tagVersion`) equal to `v<versionName>`, the APK name is
exactly `slot-aj-<versionName>-rb<versionCode>.apk`, the hash is 64 hex, the
size is 1 KiB to 150 MiB and the code fits an int. The download URL is always
built in the app as
`https://github.com/andrewjose/slot-for-kpa/releases/download/rollbacks/<apk>`;
the index cannot point anywhere else. At most 12 entries are read; the index
body is capped at 64 KiB.

### Re-stamping (`tools/fork-dev/rollback/restamp_apk.py`)

Binary XML: the `versionCode` attribute of `<manifest>` is a plain int
(`TYPE_INT_DEC`), overwritten in place (same file size). `versionName` is a
string-pool reference: the new text is appended to the pool and the attribute
(raw value and typed value) repointed at it, so no other attribute that shares
the old string changes; chunk and pool sizes are rewritten and the pool
re-padded to 4 bytes. UTF-8 and UTF-16 pools are handled. All other entries
are copied byte for byte with their compression method; v1 META-INF files, if
any, are dropped, and the old v2/v3 block disappears with the central-directory
rewrite. Then `zipalign -f -P 16 4` (resources.arsc 4-byte, `.so` 16 KiB) and
`apksigner sign` with the committed test key, v2+v3 on and v1 off. Checks in
`build_rollbacks.py`: the release APK's SHA-256 against its `SHA256SUMS.txt`
(no checksum means refuse), no `assets/bios` or `assets/personal` in the
source, the signer certificate of the new APK equals the original's (a
release signed by another key is skipped with a warning), `aapt dump badging`
reports package `fyi.slot.konkr.diag`, the new code and name.

### Install flow in the app (nothing automatic)

1. Row A: `UI_ACTION` 54 -> `MainActivity.showPreviousVersions`.
2. `SlotUpdater.previousVersions`: cached index (prefs `pv-index`, `pv-at`,
   7 days) or a fetch through `bytes()` (same allow-list, timeouts and size
   limit as the release check); the list is filtered to `versionCode >
   installed`. The re-stamped latest leads, then older versions newest first (highest code first).
3. Pick -> confirmation dialog (Cancel is first and focused).
4. `SettingsBackup.run` on a worker: `slot-konkr-settings.json` and
   `slot-konkr-controls.json` copied to `files/backups/<yyyyMMdd-HHmmss>-<name>`
   (never overwritten; newest 20 kept) and, with a chosen save folder, to its
   `backups/`. A failed private copy aborts the switch ("nothing was changed");
   a failed save-folder copy only logs.
5. `SlotUpdater.downloadRollback` -> `fetchVerified`: HTTPS GET with the
   asset allow-list, size cap, SHA-256 against the index, then
   `PackageManager.getPackageArchiveInfo`: same package, same signer set, code
   higher than installed **and equal to the index's code**.
6. `startInstaller` (the existing FileProvider `ACTION_VIEW` path). The user
   confirms in Android's installer. If "install unknown apps" is off, the
   same "Allow updates from slot." toast as updates appears.

### Settings compatibility (which way is safe)

`Settings` is read field by field (`lenient_from_slice`): a field that is
missing keeps its default, an unknown field is ignored, a value of an unknown
enum variant falls back to the default for that field. So both directions
load. Newer to older is **lossy on the next save** (the older build writes
back only the fields it knows, and a value it could not read is reset), which
is why the backup exists. Older to newer loses nothing. To undo, copy the
backup over `files/slot-konkr-settings.json` (or restore from the save
folder's `backups/`) with slot. closed.

### Failure modes

| Symptom | Cause | What to do |
|---|---|---|
| List says "could not be loaded" | no network, `rollbacks` release missing, index malformed | Refresh; check the release exists; the cached list (up to 7 days) is used when the fetch fails |
| List says "Nothing else can be installed" | every entry's code <= installed (you went back; only newer versions have higher codes), or no release from 3.0.12 on besides the current one | Run Rollback APKs with Force (new higher codes) or wait for a release |
| Download fails or "verify" toast | SHA mismatch, wrong code, other signer, interrupted | The index and the asset disagree: rerun the workflow with Force |
| Installer says "App not installed" | signer mismatch (APK signed with another key) | Only the committed test key is valid; a personal build re-signed with that key works |
| `INSTALL_FAILED_VERSION_DOWNGRADE` | an APK with a lower code reached the installer | should not happen: the app checks first; check the manually installed file |
| No update offered after rollback | the index covers the release but holds no installable re-stamp (you are already on it or above) | nothing to do; rerun Rollback APKs with Force for a new batch |
| versionCode room used up | more than 999 codes consumed above one release | publish a normal release (code jumps by 1000) |
| Workflow does not show in Actions | workflow_dispatch workflows are listed from the default branch (`main`) | the automatic job in `test-apk.yml` still runs; copy `rollback-apk.yml` to main for the button |

### Adding a rollback by hand

Any release APK of the fork can be re-stamped on a PC:

```bash
python3 tools/fork-dev/rollback/restamp_apk.py slot-aj-3.0.12-arm64.apk raw.apk \
  --code 3061010 --name "3.0.12 (rollback from 3.0.14)"      # code above what is installed
zipalign -f -P 16 4 raw.apk aligned.apk
apksigner sign --ks .github/test-signing/debug.keystore --ks-pass pass:android \
  --ks-key-alias androiddebugkey --key-pass pass:android \
  --v1-signing-enabled false --out slot-aj-3.0.12-rb3061010.apk aligned.apk
apksigner verify --print-certs slot-aj-3.0.12-rb3061010.apk   # same SHA-256 as the original
adb install -r slot-aj-3.0.12-rb3061010.apk
```

Without the Android build-tools, `tools/fork-dev/personal-apk/v2sign.py` (with
the PEM and DER derived from the keystore, as `make-personal-apk.sh` does) signs
a zip-aligned APK. For a personal build, run `add_bios.py` on the re-stamped
(unsigned) APK first. `python3 restamp_apk.py --show some.apk` prints the code
and name inside an APK. Keep manual codes inside the 999 above the latest
release, and never publish an APK that carries BIOS.

### Tests

`PreviousVersionsTest.kt` and `SlotUpdatePolicyTest.kt` (index parsing,
rejection of bad entries, which codes are offered, ordering, 7-day cache,
stamped-name handling, restamp choice, personal-build detection, backup
naming and pruning); `tools/fork-dev/rollback/test_rollback.py` (manifest
re-stamping on synthetic UTF-8 and UTF-16 manifests, release selection, code
assignment with the latest on top, the 999-code cap, the 3.0.12 minimum); the Rust row test in `runtime.rs`
(`the_debug_log_row_is_in_interface_with_save_and_clear`).
