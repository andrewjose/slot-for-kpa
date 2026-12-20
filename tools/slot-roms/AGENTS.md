# AGENTS.md: tools/slot-roms

`slot-roms` is the stdlib-only, offline PC CLI of the ROM Sync spec (`docs/rom-sync-spec/50-cli.md`). Read `RESUME.md` first, then `README.md`.
Test: `python3 -I -m unittest discover -s tools/slot-roms -p 'test_*.py'` (repo root) and the save-server suite in `tools/save-server`.
Rules: no new dependencies, never print or log credentials, no DELETE/MOVE code, the CLI never pushes without `--push`. `romsync_common.py` is imported from `../save-server/` (do not copy it). Update `RESUME.md` and the project tracker before handing off.
