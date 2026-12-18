# ROM Sync: a built-in drop-in folder synced over the tailnet (PLAN, requested 2026-12-18, not started)

> **Version plan (Andrew, 2026-12-18):** ROM Sync ships as **3.1**, after **3.0.23** (Refresh Library first in the Library menu; Y stars apps in the Apps drawer). Build branch `romsync`; no release without Andrew's explicit go.

Status: design only. Builds on the Cloud Saves stack (`docs/cloud-saves.md`, `saves/cloud/CloudSync.kt`, `tools/save-server/save_server.py`). No release without Andrew's go.

## Andrew's decisions (2026-12-18)
- The **server is the master**, but ROMs added **directly on a device are pushed up** to the server and the other devices pick them up (two-way for additions).
- Removing a ROM on a device is **never pushed** as a delete. (He offered "treat it as a move to _to_delete on the server, or not push at all": we do the second, because the client has no DELETE/MOVE by design.)
- Ignore rules: file types, directories and file names, configurable, "similar to Syncthing, not as robust". Fewer versions and backups than saves.

## Assumptions I made (he did not answer these; change them freely)
1. **Ignore rules:** one `.slotignore` on the server (applies to every device) **plus** a per-device list in Settings. gitignore-style patterns: `*.sav`, `*.iso`, `ps2/`, `**/_to_delete/`, `Thumbs.db`, `!keepme.iso` (re-include). Device rules are added to the server rules.
2. **A ROM deleted on the PC:** nothing happens on devices. Library > Clean Up gets a "No longer on the server" list; you tick what to remove.
3. **A ROM removed on one device:** remembered in a small local `removed-here.json` so it is not re-downloaded; other devices keep theirs; the server copy stays.
4. **What each device fetches:** Settings lists the system folders found on the server (nes, snes, psx, ps2...) with a toggle each (default: on for systems the device has a shelf for), plus the ignore rules. Downloads run in the background, resume after a drop, and wait for the server to be reachable.

## Server layout
`slot-roms/<system>/<file or folder>` beside `slot-saves/`, same user/password and HTTPS (`tailscale serve`). `slot-roms/.slotignore`. A conflict (same path, different content on two devices) is kept, not overwritten: the second file is stored as `<name> (from <device>).<ext>`.

## What the saves server cannot do today (needs work in `save_server.py`)
- Upload cap is 80 MiB (`DEFAULT_MAX_MB`): ROM roots need a much higher cap (CHD/ISO are GB).
- No `Range` on GET, so no resume. Add `Range` + `If-Range` on GET.
- Resume for uploads: PUT to `<name>.part-<id>` with `Content-Range`, then an atomic server-side finish (still no DELETE/MOVE from the client: the server renames its own temp file, as `save_server.py` already does for uploads).
- Keep: never deletes, ETag = content hash (sha256 of a multi-GB file is slow: for ROMs use size + mtime + a cheap sampled hash as the ETag, hash fully only for files under ~64 MiB; document this).
- Optional `PROPFIND` depth listing with sizes/mtimes in one call (the sync plan needs a full listing).

## Client (Kotlin, new `roms/` package beside `saves/cloud/`)
- `RomSyncPlan`: list server tree, list local ROM roots (the folders in `RomFolders`), apply ignore rules, produce a plan: download / upload / skip, with sizes. First run shows the plan and asks before moving anything (same pattern as Cloud Saves).
- Identity of a file: relative path + size + mtime; same size and same sampled hash = same file. A file only on one side is copied to the other. A file on both with different content is a conflict (keep both, see above).
- Transfer: one at a time, streamed to `<name>.part`, `Range` resume, verify size (and hash for small files) before the rename into place, never partially visible to the library scan. Pause while a game runs; Wi-Fi/tailnet only; low priority.
- Settings > Library > ROM Sync: on/off, Sync Now, per-system toggles, ignore rules editor (one pattern per line, with a "test this path" line), status line and a cloud-icon state shared with Cloud Saves.
- Library scan is triggered when downloads finish; labels follow the existing rescan path.
- Never deletes anything. Clean Up (item 2/3 above) is the only place files are removed, and it asks.

## Phases
1. Server: Range GET, large/resumable PUT, `slot-roms` root and cap, tests (`test_save_server.py` style), README.
2. Ignore engine (pure Kotlin, unit-tested with a pattern table: wildcards, `**`, directory-only, negation, case, path separators).
3. Plan/diff and transfer client with resume, quotas and error handling; unit tests with a fake server.
4. Settings UI (Rust rows + Kotlin), status icon, Clean Up list.
5. Docs at three levels, device checklist, tracker.

## Effort
Large: roughly a normal 3.0.x release on its own (server + engine + client + UI). Phases 1 and 2 are independent and can run in parallel; 3 follows; 4 follows 3. Parallel agents with disjoint files, then an Opus review, as for 3.0.21/3.0.22.

## Risks
- Multi-GB transfers over Wi-Fi on a handheld: battery and heat; mitigated by one-at-a-time, background-only, pause on game start.
- Disk space: check free space before each download; stop with a clear message.
- Two devices adding the same ROM name: handled as a conflict (keep both).
- The sampled-hash ETag can miss a same-size edit that changes no sampled region: acceptable for ROMs, documented.

## Build spec (2026-12-18)
The build-ready spec that extends this plan is in `docs/rom-sync-spec/` (start with its `README.md`; `01-decisions.md` lists every decision above as A1-A16 plus the defaults it picked). 16 work packages, shared test vectors, a reference checker, and the choices Andrew may still change in `70-open-choices.md`. Docs only; nothing built.
