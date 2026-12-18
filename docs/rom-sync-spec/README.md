# ROM Sync + Server Library: build spec (slot AJ)

Status: **spec only, 2026-12-18**. Nothing here is built. No release without Andrew's go.
Extends `docs/rom-sync-plan.md` (the plan and Andrew's first decisions); it does not replace it.

## Read in this order
| File | What it holds |
|---|---|
| `01-decisions.md` | Every settled decision, Andrew's and the defaults this spec picked. **Wins over every other file.** |
| `10-server.md` | `save_server.py` changes: ROM root, caps, hashes and ETags, Range GET, resumable PUT, listing, `index.json`, `/roms/` page, request queue, device status. |
| `20-ignore.md` | The ignore engine: syntax, precedence, built-in list, the pattern-test line. |
| `30-operations.md` | One set of semantics for app and CLI: identity, names, units, plans, conflicts, removals, `get` / `missing` / `sync` / `status` / `list`, `--dry-run`. |
| `40-app.md` | Android: Settings > Library > ROM Sync, Server Library screen, transfer service, Clean Up ROMs ("No longer on the server"), requests, status. |
| `50-cli.md` | `slot-roms`, the offline stdlib Python CLI. |
| `60-work-packages.md` | 16 numbered work packages with files, tests and acceptance, plus the parallel plan. |
| `70-open-choices.md` | Choices Andrew may want to change, each with the default this spec uses. |
| `vectors/` | Shared test vectors (JSON): ignore (38 cases), hash (6), units (7), match (20). Every implementation runs them. |
| `reference/` | `romsync_ref.py`: executable reference of the shared rules; `check_vectors.py` proves the vectors agree with it. Not shipped. |
| `RESUME.md` | Where the spec work stands and how to pick it up. |

## Plain-language summary
Your PC keeps every ROM in one folder (for example `E:\ROMS`), served next to your saves by the same small server over your tailnet. Each handheld can:
- **Auto-sync** a system (keep its folder matching the PC, adding and updating only), **fetch on demand** (browse the PC's library and pull single games), or leave a system **off**.
- **Push up** ROMs you copy onto it, so your other handhelds pick them up.
- **Never delete anything on the PC.** If you remove a game on a handheld, that handheld remembers and does not download it again. If you delete a game on the PC, handhelds list it under Library > Clean Up ROMs ("No longer on the server") and you choose what to remove.
- **Skip files** by rules like `*.sav`, `ps2/` or `Thumbs.db`, set once on the PC (`.slotignore`) and added to per handheld.

On the PC, `slot-roms` does the same things from a command line (list, get, missing, sync, status) and can queue a request for a handheld ("Odin 3: get Metal Slug 3"). A read-only web page at `/roms/` lets any browser on your tailnet search and download.

## Engineer summary
- Server: `tools/save-server/save_server.py` gains a second root (`/slot-roms`, mapped to `--roms-root`), per-root upload caps, sampled content hashes for files over 64 MiB, `Range`/`If-Range`, a resumable PUT protocol (`Slot-Upload-Id` + `Content-Range`, parts outside the served tree, atomic finish), `PROPFIND Depth: infinity` under `/slot-roms`, a JSON index with server-side ignore filtering and unit grouping, a read-only HTML page, a per-device request queue with server-side append, and device status files. It still never deletes or moves; every ROM PUT is create-only.
- Shared semantics are pinned by JSON vectors so Kotlin, the server and the CLI agree.
- Android: new package `fyi.slot.konkr.roms` beside `saves/cloud/`, reusing `WebDavClient`/`MiniHttp`, a plain `Service` in the foreground plus `JobScheduler` (no new dependencies; targetSdk stays 32), SAF or direct-path writes, Rust menu rows 175-177 and UI actions 61-63.
- CLI: `tools/slot-roms/slot_roms.py`, stdlib only, gitignored `config.ini`, JSON output for agents.

## Deep-technical entry points
Start at `30-operations.md` section 2 (the plan algorithm), then `10-server.md` sections 4-6 (hash, Range, resumable PUT). The vectors are the contract: change a vector only with a matching change to the text, the reference and every implementation's test.

## Size and effort
16 work packages, at least 135 named tests plus 71 shared vector cases (ignore 38, hash 6, units 7, match 20) run by every implementation; 29 changeable defaults in `70-open-choices.md`. Three milestones, each usable alone: PC library online (server + CLI + browser page), handheld on demand, full sync.

About two 3.0.x releases: server (WP-1..WP-6), shared engines (WP-7, WP-8), client core (WP-9..WP-11), UI (WP-12..WP-14), CLI (WP-15), docs (WP-16). See `60-work-packages.md` for the parallel plan.
