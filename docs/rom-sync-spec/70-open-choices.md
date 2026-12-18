# 70. Choices Andrew may want to change

Each line: the choice, the default this spec uses, the main alternative, and what changing it touches. None of these reopen Andrew's decisions (A1-A16). Changing one means editing `01-decisions.md` (the D item), the page named, and any vector it affects.

| # | Choice | Default in this spec | Alternative | Changing it touches |
|---|---|---|---|---|
| 1 | Mode of each system on a new device (D3) | On demand: nothing downloads until asked | Auto-sync for systems that already have a local folder | `40-app.md` 3; one constant |
| 2 | Do on-demand systems push device additions? (D4) | Yes, in automatic passes, after the first-push question | Push only with Sync This System | `30-operations.md` 7.2 |
| 3 | First push question (30, 7.3) | Asked once per system, with "Keep them on this device only" | Never ask (push silently) | `30` 7.3, WP-10 tests |
| 4 | Full-hash threshold (D1) | 64 MiB; larger files use `samp1` | 16 MiB (faster first hashing) or 256 MiB (stronger) | `romsync_ref.FULL_HASH_MAX`, `vectors/hash.json` (regenerate), both implementations |
| 5 | Wi-Fi only / charging only defaults (D10) | Wi-Fi only ON, charging only OFF | Both ON (gentler on battery and heat) | `40-app.md` 3 |
| 6 | Pause transfers while a game runs (D10) | Always pause | Keep downloading at low priority while playing | `40-app.md` 6.2 |
| 7 | Background check period | Every 6 h (plus app start, Check Now, requests) | Every 1 h, or only at app start | `40-app.md` 6.1 |
| 8 | Free space margin | File size + 256 MiB must be free | 1 GiB, or a percentage | `30` 2.5, `50` 6 |
| 9 | Single plain Get starts without a confirmation | Yes (one unit, no conflict, enough space) | Always confirm | `40-app.md` 4.2 |
| 10 | Queued `missing`/`sync` from the PC (D9) | Run without asking only when posted with `--yes`; otherwise the device asks | Always run; or always ask | `40-app.md` 7, `50-cli.md` 3 |
| 11 | Conflict name | `<stem> (from <device>).<ext>`; sets move to `<title> (from <device>)/` | Date-stamped (`(odin3 2026-12-18)`) | `30` 6, WP-10 tests |
| 12 | Server part files kept for (D11) | 7 days | 1 day / 30 days | `10-server.md` 6 |
| 13 | Upload caps (D12) | Saves 80 MiB (unchanged), `slot-roms` 64 GB per file, 256 MiB per chunk, clients send 64 MiB chunks | Larger chunks on a fast LAN | `10-server.md` 3, `40-app.md` 6.3 |
| 14 | CLI pushes (D13) | Off; `--push` opts in | On, like a device | `50-cli.md` 3 |
| 15 | CLI removed-here list (D13) | Off (`track_removed = false`) | On | `50-cli.md` 2 |
| 16 | Device rules reaching the server | Not possible from a device; Andrew copies a rule into `.slotignore` on the PC | An "Add to Server" button that appends a commented line through a new endpoint | `10-server.md` 2 and 7.3, `40-app.md` 8, new tests in WP-6 and WP-12 |
| 17 | Ignore matching case (D8) | Case-insensitive | Case-sensitive like git | `romsync_ref`, `vectors/ignore.json`, both engines |
| 18 | Unknown server folders (not a slot system) | Listed on devices but off; the CLI fetches them | Map them by a user table (folder -> system) | `30` 1, `40-app.md` 3 |
| 19 | Clean Up listing freshness | Refresh if older than 24 h; never remove on stale or offline data | Always refresh first | `40-app.md` 5 |
| 20 | Server Library form | Full-screen activity with systems on the left, units on the right | A `SlotModalDialog` list like Cloud Saves (simpler, smaller) | `40-app.md` 4, WP-13 |
| 21 | Menu names | Library rows "ROM Sync", "Server Library", "Clean Up ROMs" | Other names | `40-app.md` 1 (`MENU_TEXT`) |
| 22 | Where the device puts ROMs for a system with no own folder | `<All Systems folder>/<existing matching folder or server spelling>` | Ask once per system | `30` 1 |
| 23 | Large-file ETag (D2) | `"samp1-<hex>-<size>-<mtime_ns>"`: any touch of the file restarts resumes | Hash only (resumes survive a touch, but a same-sample edit could splice a download) | `10-server.md` 4 |
| 24 | Update vs conflict (D5) | Three-way: a file unchanged here since its last sync is replaced by a newer server copy; anything else keeps both | Always keep both | `30` 2.2, WP-10 tests |
| 25 | Synced file gone from the server (D6) | Never re-uploaded; listed in Clean Up | Re-upload (would undo deletions on the PC) | `30` 2.2 and 8.2 |
| 26 | Removed here vs a changed server copy (D7) | Still skipped; only an explicit Get brings it back | Download again when the server copy changes | `30` 8.1 |
| 27 | Background work on Android (D14) | `JobScheduler` + plain foreground service, no new libraries | WorkManager (a new dependency) | `40-app.md` 6, WP-11 |
| 28 | Who groups server files into games (D15) | The server, in `index.json`; the device groups only its own files | Devices group the raw listing themselves | `10-server.md` 7, `40-app.md` 4 |
| 29 | Clean Up page (D16) | A new Library row "Clean Up ROMs" | A shared Clean Up page holding both Save Names and ROMs | `40-app.md` 1 and 5 |
