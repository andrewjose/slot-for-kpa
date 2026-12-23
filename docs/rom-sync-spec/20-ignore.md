# 20. Ignore engine

One engine, three implementations that must agree: Kotlin (`fyi.slot.konkr.roms.IgnoreRules`, pure Kotlin, no Android types), Python on the server (`tools/save-server/romsync_common.py`) and Python in the CLI (a byte-identical copy of the same module, `tools/slot-roms/romsync_common.py`; a test fails when they differ). The contract is `vectors/ignore.json` (38 cases); the reference is `reference/romsync_ref.py` (`parse_rules`, `check`).

## 1. Where rules come from (layers, in order)
1. **Built-in** (always loaded first; shown read-only in Settings and on the server page):
```
Thumbs.db
ehthumbs.db
desktop.ini
.DS_Store
._*
~$*
*.tmp
*.temp
*.part
*.partial
*.crdownload
*.!qB
*.slot-part
.slot-*
.upload-*
$RECYCLE.BIN/
System Volume Information/
.Trashes/
.Spotlight-V100/
.fseventsd/
@eaDir/
\#recycle/
_to_delete/
```
   Line numbers for messages count the comment line above them in the reference (`built-in:2 Thumbs.db` ... `built-in:24 _to_delete/`).
2. **Server**: `slot-roms/.slotignore` on the PC (the server applies it; devices and the CLI download it with the index, `server_rules.text`).
3. **This device's list on the PC** (app only, 3.3.0): `slot-roms/_devices/<device>/.slotignore` (or `.slotignore.txt`), read with GET; the app keeps the last good copy (`round-b-spec/changes/DEVRULES.md`).
4. **Device** (app: Settings > Library > ROM Sync > Ignore Rules on this device; CLI: `ignore` in `config.ini` and `--ignore` options).

The device layer adds to the server layer (A4): it comes last, so a device rule can ignore more, and a device `!` rule can re-include something the server or built-in layer ignored (D8).

Reserved (not rules, cannot be overridden): `_requests/` and `_devices/` at the top of `slot-roms/` are always skipped.

## 2. Syntax (gitignore subset)
- One pattern per line, UTF-8. Trailing spaces are dropped unless escaped (`\ `). A line starting with `#` is a comment; blank lines are skipped. `\#` and `\!` at the start make the character literal.
- `!pattern` re-includes what an earlier rule ignored.
- `pattern/` matches directories only.
- A pattern **without** a slash (after removing a trailing one) matches a file or folder **name** at any depth (`Thumbs.db`, `*.sav`, `media/`).
- A pattern **with** a slash (leading or in the middle) is anchored to `slot-roms/` (the path starts with the system folder): `/ps2/`, `psx/bios`, `neogeo/**`.
- `*` any characters except `/`; `?` one character except `/`; `[abc]`, `[a-z]`, `[!a-z]` (or `[^a-z]`) one character; an unclosed `[` is literal.
- `**/x` any depth before; `x/**` everything inside; `a/**/b` zero or more folders between. Any other `**` acts as `*`.
- `\` escapes the next character. Backslashes are **not** path separators in patterns (write `/`). The test line (section 5) accepts either in the *path*.
- Matching is **case-insensitive** (Unicode simple case folding: Kotlin `equals(ignoreCase = true)` per character / regex `IGNORE_CASE or UNICODE_CASE`; Python `re.IGNORECASE`), because the devices' cards and Andrew's NTFS are case-insensitive (D8).

## 3. Precedence and the folder rule
For a path `p` (relative to `slot-roms/`, first segment the system folder):
1. If its first segment is `_requests` or `_devices`: ignored (reserved).
2. For each ancestor folder of `p`, from the top (`psx`, then `psx/sub`, ...): take the **last** rule in layer order (built-in, server, device; file order inside a layer) that matches the folder. If that rule is not a `!` rule, `p` is ignored **because of that folder**; stop.
3. Otherwise take the last rule that matches `p` itself (directory-only rules only for folders). Ignored if it exists and is not a `!` rule.

Consequence (as in git): a file inside an ignored folder cannot be re-included. Write `/ps2/*` plus `!/ps2/keep.iso`, not `/ps2/` plus `!/ps2/keep.iso`. The test line says so when it happens (section 5).

## 4. API (Kotlin; Python mirrors it with snake_case)
```kotlin
class IgnoreRule(val source: String, val line: Int, val text: String, val negate: Boolean, val dirOnly: Boolean, val anchored: Boolean)
class IgnoreParse(val rules: List<IgnoreRule>, val errors: List<String>)   // errors: "line 7: empty pattern after '!'"
object IgnoreRules {
    val BUILT_IN: String
    fun parse(text: String, source: String): IgnoreParse
    fun layered(server: String, device: String, builtIn: Boolean = true): IgnoreSet
}
class IgnoreSet(val rules: List<IgnoreRule>) {
    fun check(path: String, isDir: Boolean): IgnoreResult
}
data class IgnoreResult(val ignored: Boolean, val rule: IgnoreRule?, val via: String?, val reserved: Boolean)
```
- Patterns compile once to regexes (as in the reference); a set of 2,000 rules checks 50,000 paths in under 2 s on the device (test with a timing budget of 10 s to stay robust on CI).
- Results for folders are memoised per `check` batch so a tree walk does not recheck ancestors.
- `IgnoreResult.rule` is the deciding rule: an ignoring rule when `ignored`, the `!` rule that re-included the path when one did, else null.

## 5. The pattern-test line (UI and CLI)
- App: in Settings > Library > ROM Sync > Ignore Rules, a row **Test a path** opens the keyboard; the answer appears under it, one line, for example:
  - `psx/Game.sav: skipped by server rule line 2 (*.sav)`
  - `ps2/keep.iso: skipped because folder ps2 is skipped by server rule line 1 (ps2/). A ! rule cannot bring back a file inside a skipped folder; use ps2/* instead.`
  - `ps2/keep.iso: kept: device rule line 1 (!/ps2/*.iso) brings it back`
  - `gba/Game.gba: kept (no rule matches)`
  - `_devices/x: skipped (reserved for slot)`
  The test treats a path ending in `/` as a folder; backslashes become `/`; a leading `slot-roms/` is dropped.
- CLI: `slot-roms ignore test <path> [--dir]` prints the same sentence; `--json` prints the `IgnoreResult` fields.

## 6. Editing
- App: the device list is edited as one text field (one pattern per line) with Save; parse errors show under it with line numbers and do not block saving (bad lines are skipped, as on the server). The server rules are shown read-only with their source. A **Reset** row restores an empty device list.
- Server: Andrew edits `.slotignore` in any editor on the PC; the server reloads it within 5 s (mtime check). The README gives a starter file:
```
# slot-roms/.slotignore: rules for every device (one pattern per line)
*.sav
*.srm
*.state*
/bios/
**/_previews/
```

## 7. Tests
- `vectors/ignore.json`: every implementation loads it and asserts `ignored`, `rule` (`"<source>:<line> <text>"`) and `via` for all 38 cases.
- Kotlin `IgnoreRulesTest` adds: parse errors with line numbers, the timing budget, memoised folder checks give the same answers as single checks over a 1,000-path tree, CRLF input, a BOM at the start of the server text.
- Python `test_slotignore.py` adds: reload on mtime change, the 64 KiB / 2,000-rule caps, bad lines reported in `server_rules.errors`.
