# AGENTS.md: tools/save-server

WebDAV save server for slot cloud saves (Docker/rclone or stdlib Python). Read `RESUME.md` first (state, commands, decisions), then `README.md`.
Test with `python3 -m unittest discover -s tools/save-server -p 'test_*.py'` (from the repo root; includes the ROM Sync tests). The server imports `romsync_common.py`: deploy both files. `snapshot.py` must only read `data/` and prune only `data-YYYYMMDD-HHMMSS` folders inside the snapshots folder. Quota props (RFC 4331) and the `Date` header are part of the client contract. Keep it stdlib-only and offline. Never add DELETE support. `fixtures/*.http` are shared with the Kotlin client tests: do not change them silently.
Update `RESUME.md` and the project tracker before handing off.
