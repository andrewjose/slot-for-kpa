# AGENTS.md: tools/save-server

WebDAV save server for slot cloud saves (Docker/rclone or stdlib Python). Read `RESUME.md` first (state, commands, decisions), then `README.md`.
Test with `python3 -I test_save_server.py`. Keep it stdlib-only and offline. Never add DELETE support. `fixtures/*.http` are shared with the Kotlin client tests: do not change them silently.
Update `RESUME.md` and the project tracker before handing off.
