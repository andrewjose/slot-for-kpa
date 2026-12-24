# 30. Operations: one set of semantics for the app and the CLI

The app (Kotlin, `fyi.slot.konkr.roms.RomSyncPlan`) and the CLI (`slot_roms.py`) implement exactly these rules. Pure planning code has no I/O: it takes the server index, the local tree, the local sync index, `removed-here`, the ignore set and the system modes, and returns a plan. Transfers execute a plan. `--dry-run` prints the plan and stops.

## 1. Terms
- **Server path**: a path relative to `slot-roms/`, `/`-joined, first segment = **system folder** (as spelled on the server). Compared case-insensitively segment by segment everywhere (D8, A14).
- **System**: a system folder whose name equals a slot platform folder name case-insensitively (`Platform::dir_name`: `GBA GB GBC NES SNES MD PSX TGCD PSP N64 PS2 NEOGEO FDS SATURN DREAMCAST NGP WS`). Other folders are **unknown systems**: listed, fetchable by the CLI, and off on devices (Settings shows them greyed "slot has no shelf for this folder").
- **Local root of a system** (device): the system's own ROM folder when set (`RomFolders.key(system)`), else `<All Systems folder>/<existing child folder matching the system name case-insensitively>`, else `<All Systems folder>/<server spelling>` (created on first download). The extra All Systems folders (Add Another Folder) are **read** for "already on the device" but never written.
- **Local path -> server path**: a file `<local root>/<rest>` is the server path `<system folder>/<rest>`. In a system's own folder the system is implied by the folder.
- **CLI dest**: the CLI's local tree is `--to DIR` (default `dest` in `config.ini`), laid out exactly like `slot-roms/` (`<dest>/<system>/<rest>`).
- **Unit**: a game as a set of files (section 4).
- **Hash**: `sha256:` or `samp1:` per `10-server.md` 4.1. The local side computes the same function.
- **Base**: in the local sync index, the hash a file had when this device last synced it (downloaded it, uploaded it, or found it identical). No base = never synced here.

## 2. The plan
### 2.1 Inputs
- Server index for the systems in scope (`/roms/index.json?system=...&include_ignored=1`), or a failure (a failed or incomplete listing plans **nothing destructive-looking**: no conflicts, no "no longer on the server"; downloads of files that are clearly missing locally are still allowed).
- Local tree for the same systems: every file under each system's local roots (and read-only extra roots), with size and mtime, skipping hidden temp files (`.*.slot-part`, `.*.slot-old`).
- Local sync index, `removed-here`, `local-only` (section 7.3), the ignore set (built-in + server text from the index + device rules), and the mode per system.

### 2.2 Per file classification
Let S be the server file (may be absent), L the local file (may be absent), B the base (may be absent). Files ignored by the ignore set are classed **IGNORED** first (shown with their rule, never transferred either way).

| S | L | Condition | Class | Action in `sync` |
|---|---|---|---|---|
| yes | no | path in `removed-here` | REMOVED_HERE | skip |
| yes | no | otherwise | MISSING | download |
| yes | yes | size and hash equal | SAME | record base = hash (if none, or another one); app: `samp1` with another ETag than stored: UPDATED_ON_SERVER, or CONFLICT when touched here |
| yes | yes | hash unknown on server (`null`), sizes equal | SAME_UNVERIFIED | nothing; recheck next run |
| yes | yes | differ; B exists and L's hash == B | UPDATED_ON_SERVER | download, replace local |
| yes | yes | differ; B exists and S's hash == B | CHANGED_HERE | the person decides; keep both when confirmed (section 6) |
| yes | yes | differ; otherwise (no B, or both moved off B) | CONFLICT | the person decides; keep both when confirmed (section 6) |
| no | yes | B exists | GONE_FROM_SERVER | nothing; listed in Clean Up "No longer on the server" (D6) |
| no | yes | no B, path in `local-only` | LOCAL_ONLY | nothing |
| no | yes | no B | NEW_HERE | upload (create-only), mode allowing (D4) |

Hashing local files is lazy: a local file's hash is computed only when its size equals the server's (otherwise it differs anyway) or when it is about to be uploaded, and cached in the local sync index keyed by (path, size, mtime).

### 2.3 Units
Classification then rolls up per unit (section 4): a unit is MISSING when all its files are MISSING, INCOMPLETE when some are, SAME when all are SAME. `get` and `missing` work on units; `sync` works on files but orders them by unit. Uploads of a local unit send member files first and the sheet (`.m3u`, `.cue`, `.gdi`) last, so the server never holds a sheet whose members are not there yet.

### 2.4 Plan output (`--dry-run` and the confirmation screens)
One line per action, then totals. Plain text format (the app renders the same data as a list):
```
GET      psx/Fear Effect (USA) (Disc 1).chd            584.0 MiB
GET      psx/Fear Effect (USA) (Disc 2).chd            583.9 MiB
UPDATE   snes/Hack - Super Metroid Redesign.sfc          4.0 MiB  (server copy changed)
PUSH     gba/My Hack v1.2.gba                           16.0 MiB
CONFLICT nes/Zelda (USA).nes                            keep both: server copy here, this device's copy as "Zelda (USA) (from odin3).nes"
SKIP     neogeo/mslug.neo                               removed on this device
SKIP     psx/Game.sav                                   ignored by server:1 *.sav
--
3 to download (1.1 GiB), 1 to upload (16.0 MiB), 1 conflict. Free on device: 22.4 GiB after: 21.3 GiB.
```
JSON form (`--json`, and the app's internal model): `{"actions":[{"op":"get|update|push|conflict|skip","path":...,"unit":...,"size":...,"reason":...}], "totals":{...}, "free_bytes":..., "needed_bytes":...}`.

### 2.5 Order and space
Downloads run smallest unit first within a request (so many games become playable quickly), units kept together; uploads after downloads. Before each file: free space >= remaining bytes of that file + 256 MiB margin, else the queue pauses with "Not enough space for <file> (needs X, Y free)". The plan totals show free space before and after.

## 3. Names and matching (`get`, Server Library search, `/roms/index.json?q=`)
Contract: `vectors/match.json` (20 cases); reference `match_units`.

### 3.1 Normalisation
- **stem**: file name without its last extension.
- **article move**: `Legend of Zelda, The - A Link (USA)` -> `The Legend of Zelda - A Link (USA)` when `, The|A|An` ends the title part (followed by end, ` -`, `:` or a bracket).
- **fold**: Unicode NFKD, drop combining marks, lower case, `&` -> ` and `, drop apostrophes (`'` `’` `` ` ``), every other non-alphanumeric run -> one space, trim.
- **full key** = fold(article-moved stem). **title key** = fold(article-moved stem with every `(...)` and `[...]` group removed).

### 3.2 Query forms
- `<system>/<rest>` when the first segment is a system folder on the server: the search is scoped to that system, and `<rest>` is first tried as an exact path.
- Anything else: all systems.

### 3.3 Tiers (best non-empty tier wins)
1. Exact server path, with or without extension (scoped queries only).
2. Query full key == a unit's full key (unit title or any member file stem).
3. Query title key == a unit's title key.
4. A unit's title key starts with the query title key followed by a space.
5. Every query token is a prefix of a different title-key token (any order), or the query title key with spaces removed (4+ characters) is a substring of the title key with spaces removed (`megaman zero 2` finds `Mega Man Zero 2`).
6. Fuzzy: every query token matches some title token: tokens under 4 characters by prefix; 4-7 characters by prefix or Damerau-Levenshtein (optimal string alignment) distance <= 1; 8+ characters by prefix or distance <= 2.
- One unit at the best tier: that is the match. Several: **ambiguous**. The app shows them as a pick list; the CLI prints them numbered and exits 3 (use a longer query, the exact path, `--pick N` or `--all`). Nothing is ever guessed (A12).
- `--all` (CLI) and multi-select (app) take every unit at the best tier on purpose.

## 4. Units (how files group into games)
Contract: `vectors/units.json` (7 cases); reference `group_units`. Same rules as the library scan's `DiscGroups` plus sheets:
1. **`.m3u`**: the playlist plus every file it lists (relative to its folder; blank and `#` lines skipped; at most 16 entries; absolute paths and `..` refused), plus the members of any sheet it lists (a `.cue` per disc pulls in its `.bin` files). Title = playlist stem.
2. **Sheets**: `.cue` + its `FILE` entries; `.gdi` + its track files; `.ccd` + same-stem `.img` and `.sub`; `.mds` + same-stem `.mdf`. Title = sheet stem. A sheet already taken by an `.m3u` is not its own unit.
3. **`(Disc N)` siblings**: two or more files in the same folder with the same game name after removing the disc tag (`DiscGroups.gameName` regex: `(Disc|Disk|CD) N` with optional `of M`, round or square brackets), not taken above. Title = game name. Ordered by disc number.
4. **Single file**: everything else (including a lone `(Disc 1)`, and members a sheet could not claim).
- A file belongs to exactly one unit; claim order m3u, sheets, disc siblings, singles.
- Members a sheet names that do not exist are the unit's `missing` list (the server shows the unit as incomplete; `get` fetches what exists and reports the rest).
- Unit id: first 12 hex of sha256(`lower(system) + "\n" + lower(primary path)`).

## 5. Identity and the local sync index
"Already on the device" (A14): same server path (case-insensitive), same size, same hash (full sha256 up to 64 MiB, `samp1` above). Equal size with an unknown server hash counts as SAME_UNVERIFIED (treated as present; rechecked when the hash is known).

Local sync index (app: `files/rom-sync/index.json`; CLI: `<dest>/.slot-roms/state.json`):
```json
{"version": 1, "server": "https://pc.tailnet.ts.net", "entries": {
  "psx/fear effect (usa) (disc 1).chd": {"path": "psx/Fear Effect (USA) (Disc 1).chd",
     "local": "content://…/document/…", "size": 612345678, "mtime": 1734541262000,
     "hash": "samp1:…", "base": "samp1:…", "origin": "downloaded", "synced": "2026-12-18T17:10:00Z"}}}
```
- Key = lower-cased server path. `hash` is the cached local hash for (size, mtime); `base` as section 1; `origin` is `downloaded`, `uploaded` or `matched`.
- Written atomically (temp + rename) after every finished file. A server address change (another server) clears every `base` (as Cloud Saves does on an account change), so nothing is treated as GONE_FROM_SERVER by mistake.

## 6. Conflicts (keep both, A13)
**App, since 3.3.0:** only a plan the person confirms in the Server Library (Get, Sync This System) does what follows. In automatic passes, requests and Set Up From Server the game is NEEDS_YOU and nothing of it is renamed, fetched, replaced or uploaded. The copy is uploaded only as the first-upload answer (section 7) allows.

A conflict keeps the server's copy at the original path on the device and keeps the device's copy under a new name, which is then pushed (create-only) so both exist everywhere:
- **Single-file unit**: device copy renamed to `<stem> (from <device>).<ext>` in the same folder. If that name is taken: `<stem> (from <device> 2).<ext>`, then 3, and so on. A `(Disc N)` tag stays where it was, so `DiscGroups` still groups the renamed discs (`Game (Disc 1) (from odin3).chd` groups as `Game (from odin3)`).
- **Sheet units** (cue/bin, gdi, m3u sets): renaming one file would break the sheet, so the device's whole set moves into a new folder beside it, `<folder>/<unit title> (from <device>)/`, keeping the members' relative layout (sheets reference relative paths, so nothing inside changes). If a member lies outside the sheet's folder, the conflict is not resolved automatically: the plan shows NEEDS_YOU ("move or rename this game's files by hand") and skips the unit.
- `<device>` is the device name from Cloud Saves (`CloudPrefs.deviceName`) sanitised to `[A-Za-z0-9 ._-]`, at most 24 characters; the CLI uses `device_name` from its config (default `pc`).
- Order: rename/move the local copy, download the server copy to the original path, upload the renamed copy. If the download fails, the renamed copy is still uploaded later; nothing is lost.
- A push that meets 412 (the same path appeared on the server since the listing) re-plans that file: SAME if the hashes match (record base), else conflict as above.

## 7. Pushing device additions (A2)
### 7.1 What is pushed
NEW_HERE files (section 2.2) of systems in auto-sync or on-demand mode (D4), not ignored, not in `local-only`, not hidden temp files. Never a file with a base (D6). Uploads use the resumable PUT for files over 64 MiB, a single create-only PUT otherwise, and send `Slot-Content-Hash`.

### 7.2 When
In auto-sync mode with each automatic run; in on-demand mode with each automatic run as well (D4), and always with **Sync this system**. In off mode never.

### 7.3 First push confirmation and `local-only`
The first time a device would push anything for a system (no upload recorded for that system yet), the plan stops and asks, showing the files and total size:
- **Upload them**: push now; later pushes for that system go without asking.
- **Not now**: nothing is pushed; asked again next time.
- **Keep them on this device only**: every listed file is added to `local-only.json` (server paths, case-insensitive) and is never pushed. Files added to the device after that answer push normally.
- Once a system has had any answer other than Not now, later new files for it push without asking. A `local-only` entry can be removed in Settings > ROM Sync > Kept on This Device Only (it is then pushed on the next run).
This prevents a device's existing library (for example, translations that only live on one handheld) from flooding the PC by surprise.

## 8. Removals
### 8.1 Removed on this device (`removed-here.json`)
```json
{"version": 1, "paths": {"neogeo/mslug.neo": {"path": "neogeo/mslug.neo", "size": 12582912, "hash": "sha256:…", "removed": "2026-12-18T17:20:00Z", "how": "detected"}}}
```
- **Recorded** when: (a) the app removes a ROM itself (a future in-app delete of a game the server still has; Clean Up ROMs records nothing, 8.2) -> `how: "app"`; (b) a sync run finds a file with a base missing locally -> `how: "detected"`, **only if** its local root is mounted, readable and still holds at least half of the files the index knew there (a missing SD card or an unmounted folder must never be read as "Andrew deleted everything"; if the guard trips, the run reports "ROM folder for PSX looks unavailable; nothing recorded" and skips that system).
- **Effect**: REMOVED_HERE files are skipped by `sync`, by automatic runs and by `missing` (which lists them separately, "removed on this device: 3", and `--include-removed` adds them).
- **Explicit get wins**: `get` (Server Library Get, or a queued `get`) of a removed path downloads it and deletes its `removed-here` entry, saying so in the result ("Fetched mslug.neo, which you removed on this device before").
- Settings > ROM Sync > **Removed on This Device** lists entries with **Forget** (the next sync downloads it again).
- The server copy is never touched (A3). Other devices are unaffected (P3).
- A changed server copy of a removed path is still skipped (D7).

### 8.2 No longer on the server
GONE_FROM_SERVER files (a base exists, the server path is gone, the listing was complete) appear in Library > **Clean Up ROMs** (the "No longer on the server" list, `40-app.md` 5), grouped by unit with sizes. Andrew ticks what to remove; removing deletes the local files of that unit (the only place ROM Sync deletes anything on a device) and their sync index entries. Nothing is recorded in `removed-here` (the server no longer has them). Untick-and-leave keeps them; they stay listed until removed or until the server has them again. Never re-uploaded (D6).

## 9. The operations
Every operation takes `--dry-run`. App equivalents in parentheses.
| Op | Scope | Does |
|---|---|---|
| `list [system] [--server\|--local] [--units]` (Server Library) | systems | Lists units (or files) with size and markers: on device, incomplete, removed here, ignored (with rule), local only, conflict. |
| `status [--device NAME]` (ROM Sync page status line, Server Library header) | all | Server: systems, counts, bytes, index complete or still hashing. Local: per system counts of SAME / MISSING / NEW_HERE / REMOVED_HERE / GONE / CONFLICT. Queue: current transfer, queued, failed. With `--device`: that device's `roms-status.json` and its request queue. |
| `get <query> [--all] [--pick N]` (Get) | one unit (or all at the best tier with `--all`) | Matches (section 3), then downloads the unit's MISSING, INCOMPLETE and UPDATED_ON_SERVER files; conflicts as section 6. Works in every mode, including off (an explicit request), except unknown systems on devices. Clears `removed-here` for the fetched paths (8.1). |
| `missing [system] [--include-removed] [--yes]` (Fetch missing) | one system or all non-off systems | Lists MISSING and INCOMPLETE units with sizes and the total, then asks; downloads on yes (`--yes` skips the question). Does not update, push or resolve conflicts. |
| `sync <system>` (Sync this system) | one system | Downloads MISSING, applies UPDATED_ON_SERVER, resolves conflicts, pushes NEW_HERE (with 7.3 on first push). Never deletes on either side (A12). In off mode: refused with "ROM Sync is off for PSX on this device". |
| `request <device> get\|missing\|sync ...` (CLI only) | one device | Posts to that device's queue (`10-server.md` 8). |

Results and exit codes (CLI; the app maps them to messages):
| Code | Meaning |
|---|---|
| 0 | done (or nothing to do) |
| 1 | partly done: some files failed (listed) |
| 2 | usage error |
| 3 | ambiguous match: candidates listed |
| 4 | no match / unknown system |
| 5 | sign-in failed (401) |
| 6 | server unreachable or TLS failure |
| 7 | not enough space |
| 8 | refused by mode or rule (off system, ignored path, reserved path) |

## 10. Transfers (shared rules)
- One file at a time; streamed; never held in memory.
- Download to a hidden part file beside the target, `.<name>.slot-part` (the library scan skips hidden files; the built-in ignore rule `*.slot-part` keeps it out of plans). Resume with `Range: bytes=<part size>-` and `If-Range: <etag from the plan>`; a 200 answer means the server file changed: truncate and start over (once per file per run).
- Verify before the file becomes visible: size equal; hash equal to the index hash (sha256 streamed while downloading; `samp1` computed after, 1 MiB of reads). A mismatch deletes the part and retries once from 0, then fails the file ("downloaded copy did not match the server").
- Finish: when the target does not exist, rename part -> target. When replacing (UPDATED_ON_SERVER or the server copy in a conflict): rename target -> `.<name>.slot-old`, rename part -> target, delete `.slot-old`. A crash between steps is repaired at the next start (a `.slot-old` with no target is renamed back).
- Upload: resumable PUT (`10-server.md` 6) for files over 64 MiB with 64 MiB chunks; plain create-only PUT otherwise. The upload id and offset are kept in the transfer queue so an interrupted upload resumes (HEAD for the offset first).
- Retries: network failures back off 30 s, 2 min, 10 min, then the file is marked failed for this run (the next run retries). 401 stops everything (sign-in problem). 404 on a download: the file left the server; dropped from the queue with "no longer on the server". 413/507: failed with the server's reason. 412 on upload: re-plan (section 6).
