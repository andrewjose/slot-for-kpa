# AGENTS.md: tools/slot-roms

`slot-roms` is the stdlib-only, offline PC CLI of the ROM Sync spec (`docs/rom-sync-spec/50-cli.md`). Read `RESUME.md` first, then `README.md`.
Test: `python3 -I -m unittest discover -s tools/slot-roms -p 'test_*.py'` (repo root) and the save-server suite in `tools/save-server`.
Rules: no new dependencies, never print or log credentials, no DELETE/MOVE code, the CLI never pushes without `--push`. `romsync_common.py` here is a byte-identical copy of the save-server one (re-copy after changing it; test 12 checks). Update `RESUME.md` and the project tracker before handing off.
