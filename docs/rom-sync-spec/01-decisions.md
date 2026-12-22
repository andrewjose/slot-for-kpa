# 01. Decisions (source of truth for this spec)

If anything in another file of this folder disagrees with this page, this page wins. "A" items are Andrew's own decisions (2026-12-18, from `docs/rom-sync-plan.md` and his spec request); do not reopen them. "D" items are defaults this spec picked; each is listed in `70-open-choices.md` with what changing it would cost.

## A. Andrew's decisions (settled)
- **A1** The server is the master.
- **A2** ROMs added on a device are pushed up to the server and picked up by the other devices.
- **A3** Removing a ROM on a device is never pushed. The client has no DELETE and no MOVE. A ROM removed on a device is remembered locally in `removed-here.json` so it is not downloaded again.
- **A4** Ignore rules for file types, directory names and file names, Syncthing-like but simpler, configurable: one server `.slotignore` plus a per-device list in Settings; the device list adds to the server list. gitignore-style patterns with negation and comments, a pattern-test line in the UI, defined precedence and a default list.
- **A5** Built into slot itself (not a separate app).
- **A6** ROMs live at `slot-roms/<system>/...` beside `slot-saves/`, same auth and HTTPS (`tailscale serve`).
- **A7** No version history and no per-file backups for ROMs (unlike saves).
- **A8** Server: never deletes; DELETE and MOVE answer 405; the ETag is a content hash; PUT is conditional; COPY onto an existing file answers 412 (under `/slot-roms` every COPY answers 405, see 10-server.md). It needs a raised or per-root upload cap, `Range` + `If-Range` on GET, resumable PUT with `.part` files, `Content-Range` and an atomic finish, a cheap ETag for multi-GB files (size + mtime + sampled hash), and a depth-listing PROPFIND.
- **A9** Server: JSON listing at `/roms/index.json` (system, path, size, etag, mtime) with filtering and ignore rules applied server-side; a read-only HTML page at `/roms/` with search and direct download links (Range supported), same auth.
- **A10** Server: per-device request queue `_requests/<device>.json`, append-only for callers; the device clears its own entries. Ops: get, missing, sync.
- **A11** Device status in `_devices/<device>/roms-status.json`: queued, running, done, failed.
- **A12** Operations, one set of semantics for app and CLI: `get <system>/<game>` (fuzzy; several matches are listed, never guessed), `missing [system]` (list, then fetch on confirmation), `sync <system>` (adds and updates only, never deletes on either side), `status`, `list`, and `--dry-run` on every operation.
- **A13** Conflicts keep both: `<name> (from <device>).<ext>`.
- **A14** "Already on the device" = path + size + hash for small files, path + size + sampled hash for large files.
- **A15** App: Settings > Library > ROM Sync with per-system modes (auto-sync, on-demand only, off), ignore rules, Wi-Fi-only and charging-only. A Server Library screen (browse by system, search, multi-select, Get, Fetch missing, Sync this system; size, on-device marker, hidden-by-ignore marker, free space before download; per-file progress with pause, resume, cancel). Downloads one at a time, streamed to disk, resumable, surviving the app in the background. Library > Clean Up > "No longer on the server" where Andrew chooses what to remove.
- **A16** CLI `slot-roms`: offline, stdlib-only Python, same HTTPS API and operations, plus posting a request for a named device; credentials from a local gitignored config file. Used by Andrew and by Claude agents to list and fetch ROMs to a PC.

## Earlier plan assumptions this spec keeps (Andrew may still change them; see 70)
- **P1** Ignore rules gitignore-style; device rules after server rules (A4 made this settled).
- **P2** A ROM deleted on the PC: nothing happens on devices; Clean Up lists it (A15 made this settled).
- **P3** A ROM removed on one device: other devices keep theirs; server copy stays (A3).
- **P4** Settings lists the system folders found on the server with a mode each. Default mode: **on-demand only** for systems the device has a shelf for, **off** for unknown folders (see D3).

## D. Defaults this spec picked
- **D1** Content hash threshold: files of at most 64 MiB (67,108,864 bytes) get a full sha256; larger files get `samp1` (16 blocks of 64 KiB, `10-server.md` 4). Only under `slot-roms/`; saves keep full sha256 always.
- **D2** Large-file ETag: `"samp1-<hash hex>-<size>-<mtime_ns>"`, so any touch of the file invalidates resumes (If-Range) while the `hash` field in listings stays comparable across machines.
- **D3** Default per-system mode on a new device: **on-demand only** (new games wait until asked). Andrew turns auto-sync on per system. Since turnkey sync (2026-12-22), on-demand also updates games already on the device (see E below).
- **D4** Device additions are pushed in auto-sync **and** on-demand modes (not in off). The first time a device would push, it shows the plan and asks (30 section 7).
- **D5** Three-way base: a file that this device synced before (recorded base hash) and that the server changed is **updated in place** (old content replaced, no backup, A7). A file that differs and has no base, or that changed on the device since its base, is a **conflict** (keep both, A13).
- **D6** A file that this device synced before and that is now gone from the server is **never re-uploaded**; it goes to "No longer on the server". Only files with no base are pushed.
- **D7** `removed-here.json` matches by path (case-insensitive). A changed server copy of a removed path is still not downloaded. An explicit `get` of it (from the app, or a queued request) downloads it and forgets the removal.
- **D8** Ignore matching is case-insensitive; device rules may re-include with `!` (they come last); a file inside an ignored folder cannot be re-included (git rule).
- **D9** Requests: the server appends (POST, atomic); the device clears with a conditional PUT that may only remove entries. A queued `get` runs without asking on the device; queued `missing` and `sync` run without asking only when posted with `--yes`, otherwise the device shows the plan the next time slot is in front.
- **D10** Transfers pause while a game runs. Wi-Fi-only defaults **on**, charging-only defaults **off**.
- **D11** Server parts live in `<roms-root>/.slot-server/parts/` (same volume as the ROMs, so the finish is an atomic rename, hidden by the built-in `.slot-*` rule); parts untouched for 7 days are removed by the server (its own temp files only).
- **D12** Upload caps: saves keep `--max-mb 80`; `slot-roms/` gets `--roms-max-gb 64` (a dual-layer PS2 DVD is 8.5 GB); one resumable chunk is at most 256 MiB, clients send 64 MiB chunks.
- **D13** The CLI does not push by default (`--push` opts in): an agent's scratch folder must not upload its contents. The CLI does not keep a removed-here list by default (`track_removed = false`).
- **D14** No new Android dependencies (no WorkManager): `JobScheduler` plus a plain foreground `Service`; targetSdk stays 32, so no foreground-service type or notification permission changes are needed (see 40 section 6).
- **D15** Unit grouping is computed by the server for `index.json`; the device groups its own local files with the same rules (`DiscGroups` plus sheets) only for uploads and for the on-device markers.
- **D16** A15's "Library > Clean Up" is a new Library row, **Clean Up ROMs** (slot has no shared Clean Up page; the existing row is Clean Up Save Names). Its only list is "No longer on the server".

## Process rules (from `docs/saves-decisions.md`, still in force)
- Commit as `git -c user.name=andrewjose -c user.email=9953619+andrewjose@users.noreply.github.com`. Never push a release or touch `versionName` without Andrew's go.
- Kotlin is compiled only by CI; read it as a compiler would. No new dependencies. Docs at three levels (plain, engineer, deep) in `docs/`. Checkpoint (commit) after each work package; keep `docs/rom-sync-spec/RESUME.md` and the top-level `RESUME.md` current.
- Server and CLI: stdlib only, offline, Python 3.8+. Test every script for syntax errors (`python3 -m py_compile`) before handing it over.

## E. Turnkey sync (Andrew, 2026-12-22)
"I basically want everything as turnkey as possible all the time, so that when I boot up Slot or just like start Slot on any installed device, I always get the latest and greatest. Definitely for saves. ROM's a little less of a priority, but I still expect syncing to always work."

Built as `docs/onboarding/SPEC.md` (summary: `docs/turnkey-sync.md`). For ROMs: checks at start, return and network change with retries (T4); on-demand updates what is here (T5, reverses part of D3); other folder names per system (F1); missing folder or space is said (F2). Reversible choices are C1 to C16 in the spec, section 5.
