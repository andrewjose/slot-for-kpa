# PY: save server (round S; works with the released 3.1.0 app)

## Plain
- The server no longer lets another tool overwrite a save blindly.
- If the drive with your games is not mounted, the server says so instead of showing an empty library.
- On Windows, an upload no longer fails just because something else had the file open for a moment.
- Cleaning up old save copies goes by the PC's clock, not the handheld's.
- Listing a folder of new games answers right away.
- **Deploy:** copy `save_server.py`, `romsync_common.py`, `prune_versions.py`, `snapshot.py` and restart. A brand new, empty
  `--roms-root` needs one start with `--roms-init` (or put a game in it).

## Engineer
- 2e: `_replace()` retries `os.replace` on `PermissionError` (10 x 50 ms) at all six sites; `snapshot.py`'s final rename too.
- 2f: `prune_versions.py` orders `_versions` by `(st_mtime_ns, name)`; a group whose files all share one mtime second falls
  back to name order with a note. Keep timestamps when moving `data\`.
- 3c: a path under an in-data-root ROM folder is also detected by file identity (`samefile`), not only by `realpath`.
- 2d: PUT under `slot-saves/` (except `_devices/`) without `If-Match` or `If-None-Match: *` -> 428.
  `--allow-unconditional-saves` restores the old behaviour.
- 3a: explicit `--roms-root` gets a sentinel pair; missing or different id -> 503, nothing written. New flags `--roms-init`,
  `--roms-adopt`. `<data>/.slot-server/` is refused (403), unlisted and not counted in the quota.
- 3f: ROM folder listings omit `getetag` for unhashed files and queue them.

## Deep
- Client audit at `d54618b8` (released 3.1.0; `v3.0.23` has the same two): saves and states PUT only `CreateOnly` or
  `IfMatch` (`CloudSync.push/uploadVersion`, `CloudStates`, `CloudStateSlotSync`, `CloudProbe`). `Unconditional` is used
  only for `slot-saves/_devices/<device>.json` (`CloudSync.writeDeviceFile`) and the slot-roms status file (`RomStatus`).
  `tools/slot-roms` writes only under `/slot-roms`.
- Sentinel: `<roms>/.slot-server/root-id` = `<data>/.slot-server/roms-root-id` (16 hex). Written when the record is absent and
  the folder holds an entry other than OS litter, `.slot-server`, `_devices`, `_requests`; or has a `root-id`; or
  `--roms-init`. `--roms-adopt` replaces a record only for a folder with content. Read cached 5 s, re-read before
  `hash-cache.json` / `parts.json` writes; the hash scan keeps its cache while the id is gone. If the pair cannot be written
  (read-only folder) and no record exists, the library is served unprotected, with a warning.
- Limit: a mount-point folder that already holds files at the first start with this version is accepted as the library.
- 3c: the existing check already refuses the alias whenever `realpath` expands it (CPython 3.8+ on Windows should); the
  identity walk is a backstop.
- Fixtures unchanged. `19-` and `21-` are bare save PUTs; the Python replay runs them with the legacy flag, all others strict.
- Follow-up (Kotlin, not in this package): make steps/fixtures 19 and 21 `CreateOnly`, and add the spec's assertion that no
  `Unconditional` put leaves `_devices/`.
- Not verified: anything on Windows/NTFS (2e, 3c, snapshot rename), a real Unraid unmount, a sync from a device against
  this server.
