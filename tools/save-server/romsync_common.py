"""Shared ROM Sync helpers (docs/rom-sync-spec) for the slot AJ save server and the slot-roms CLI.

Stdlib only, Python 3.8+, offline. Each work package keeps to its own delimited section:
  # ---- hash ----    WP-1: content hash (sha256 / samp1), 10-server.md section 4.1
  # ---- ignore ----  WP-4: the ignore engine, 20-ignore.md (vectors/ignore.json)
  # ---- names ----   WP-5: name normalisation and matching, 30-operations.md section 3
  # ---- units ----   WP-5: unit grouping, 30-operations.md section 4
  # ---- index ----   WP-5: /roms/index.json builder and the Depth: infinity walk, 10-server.md 7
  # ---- systems ----  folder names per shelf (turnkey spec F1; vectors/systems.json)
"""
import hashlib
import json
import os
import re
import threading
import time
import unicodedata
from urllib.parse import parse_qs

# ---- hash ----------------------------------------------------------------------------------
FULL_HASH_MAX = 64 * 1024 * 1024  # files of at most this many bytes get a full sha256 (D1)
SAMPLE_BLOCK = 65536
SAMPLE_COUNT = 16
SAMP1_TAG = b"slot-samp1\x00"


def samp1_offsets(size):
    """Offsets of the 16 sampled blocks of a file of `size` bytes (size > FULL_HASH_MAX)."""
    span = size - SAMPLE_BLOCK
    return [(i * span) // (SAMPLE_COUNT - 1) for i in range(SAMPLE_COUNT)]


def samp1_hex(size, read_at):
    """samp1 of a file: read_at(offset, n) -> bytes. Returns 64 hex chars."""
    h = hashlib.sha256()
    h.update(SAMP1_TAG)
    h.update(size.to_bytes(8, "big"))
    for off in samp1_offsets(size):
        block = read_at(off, SAMPLE_BLOCK)
        if len(block) != SAMPLE_BLOCK:
            raise ValueError("short read")
        h.update(block)
    return h.hexdigest()


def hash_open_file(fh, size):
    """Content hash of an open binary file of `size` bytes: 'sha256:<hex>' or 'samp1:<hex>'."""
    if size <= FULL_HASH_MAX:
        h = hashlib.sha256()
        fh.seek(0)
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
        return "sha256:" + h.hexdigest()

    def read_at(off, n):
        fh.seek(off)
        return fh.read(n)

    return "samp1:" + samp1_hex(size, read_at)


def hash_file(path):
    """Hash a file on disk. Returns (hash, size, mtime_ns), the size and mtime taken from the open
    handle before reading, so they describe the file the hash was computed from.
    Raises OSError (also for a file that shrank while being sampled)."""
    with open(path, "rb") as fh:
        st = os.fstat(fh.fileno())
        try:
            digest = hash_open_file(fh, st.st_size)
        except ValueError as e:
            raise OSError(str(e))
    return digest, st.st_size, st.st_mtime_ns


def rom_etag(digest, size, mtime_ns):
    """Strong ETag for a ROM file (D2): small = "sha256-<hex>", large = "samp1-<hex>-<size>-<mtime_ns>"."""
    algo, _, hexd = digest.partition(":")
    if algo == "sha256":
        return '"sha256-%s"' % hexd
    return '"samp1-%s-%d-%d"' % (hexd, size, mtime_ns)
# ---- end hash ------------------------------------------------------------------------------

# ---- ignore ----
# Ignore engine (20-ignore.md). Mirrors docs/rom-sync-spec/reference/romsync_ref.py and adds:
# parse errors with line numbers, the 64 KiB / 2,000-rule caps, BOM/CRLF handling and the
# .slotignore loader that reloads on mtime change.

IGNORE_MAX_BYTES = 64 * 1024
IGNORE_MAX_RULES = 2000

BUILTIN_RULES = r"""# slot ROM Sync built-in rules (always first; a later rule may override with !)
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
"""

RESERVED_TOP = ("_requests", "_devices")  # never content, never overridable


class IgnoreRule(object):
    def __init__(self, source, line, text, negate, dir_only, anchored, regex):
        self.source, self.line, self.text = source, line, text
        self.negate, self.dir_only, self.anchored = negate, dir_only, anchored
        self.regex = regex
        self.basename_only = not anchored

    def label(self):
        return "%s:%d %s" % (self.source, self.line, self.text)


class IgnoreParse(object):
    def __init__(self, rules, errors):
        self.rules, self.errors = rules, errors


class IgnoreResult(object):
    def __init__(self, ignored, rule=None, via=None, reserved=False):
        self.ignored, self.rule, self.via, self.reserved = ignored, rule, via, reserved

    def as_dict(self):
        return {"ignored": self.ignored,
                "rule": self.rule.label() if self.rule else None,
                "via": self.via, "reserved": self.reserved}


def _glob_to_regex(pat):
    """gitignore glob (no leading/trailing slash) -> regex body (case handled by the caller)."""
    out = []
    i, n = 0, len(pat)
    while i < n:
        c = pat[i]
        if c == "*":
            if pat.startswith("**", i):
                before_ok = i == 0 or pat[i - 1] == "/"
                after = pat[i + 2:i + 3]
                if before_ok and after == "/":          # '**/' : zero or more directories
                    out.append("(?:.*/)?")
                    i += 3
                    continue
                if before_ok and i + 2 == n:            # trailing '/**' : everything inside
                    out.append(".*")
                    i += 2
                    continue
                out.append("[^/]*")                     # any other '**' acts as '*'
                i += 2
                continue
            out.append("[^/]*")
        elif c == "?":
            out.append("[^/]")
        elif c == "[":
            j = i + 1
            if j < n and pat[j] in "!^":
                j += 1
            if j < n and pat[j] == "]":
                j += 1
            while j < n and pat[j] != "]":
                j += 1
            if j >= n:                                  # no closing ']': literal '['
                out.append(re.escape(c))
            else:
                body = pat[i + 1:j]
                if body[:1] in ("!", "^"):
                    body = "^" + body[1:]
                body = body.replace("\\", "\\\\")
                out.append("[" + body + "]")
                i = j + 1
                continue
        elif c == "\\" and i + 1 < n:
            out.append(re.escape(pat[i + 1]))
            i += 2
            continue
        else:
            out.append(re.escape(c))
        i += 1
    return "".join(out)


def parse_ignore(text, source, max_rules=None):
    """Parse rule text -> IgnoreParse(rules, errors). Never raises on bad lines.

    Bad lines are skipped and described in errors as "line N: reason". `max_rules` (when
    given) caps the number of rules; the rest are skipped with one error.
    """
    if text.startswith("\ufeff"):
        text = text[1:]
    rules, errors = [], []
    capped = False
    for lineno, raw in enumerate(text.split("\n"), 1):
        line = raw.rstrip("\r")
        # trailing spaces are dropped unless escaped with a backslash
        stripped = re.sub(r"(?<!\\)\s+$", "", line)
        if not stripped or stripped.startswith("#"):
            continue
        pat = stripped
        negate = False
        if pat.startswith("!"):
            negate, pat = True, pat[1:]
            if not pat:
                errors.append("line %d: empty pattern after '!'" % lineno)
                continue
        elif pat.startswith("\\!") or pat.startswith("\\#"):
            pat = pat[1:]
        dir_only = pat.endswith("/")
        pat = pat.rstrip("/")
        anchored = "/" in pat
        pat = pat.lstrip("/")
        if not pat:
            errors.append("line %d: empty pattern" % lineno)
            continue
        try:
            regex = re.compile("^" + _glob_to_regex(pat) + "$", re.IGNORECASE | re.DOTALL)
        except re.error as e:
            errors.append("line %d: bad pattern (%s)" % (lineno, e))
            continue
        if max_rules is not None and len(rules) >= max_rules:
            if not capped:
                errors.append("line %d: more than %d rules; the rest are skipped" % (lineno, max_rules))
                capped = True
            continue
        rules.append(IgnoreRule(source, lineno, stripped, negate, dir_only, anchored, regex))
    return IgnoreParse(rules, errors)


def parse_rules(text, source):
    """Reference-compatible: just the rules."""
    return parse_ignore(text, source).rules


def _status(rules, path, is_dir):
    """Last matching rule for one path (no ancestor logic)."""
    base = path.rsplit("/", 1)[-1]
    hit = None
    for r in rules:
        if r.dir_only and not is_dir:
            continue
        if r.regex.match(base if r.basename_only else path):
            hit = r
    return hit


def ignore_check(rules, path, is_dir=False, _memo=None):
    """Ignore decision for `path` (relative to slot-roms/, '/'-joined, first segment = system).

    `_memo` (a dict) may be shared across calls of one tree walk to memoise folder checks.
    """
    parts = [p for p in path.replace("\\", "/").split("/") if p]
    if not parts:
        return IgnoreResult(False)
    if parts[0].lower() in RESERVED_TOP:
        return IgnoreResult(True, None, parts[0], reserved=True)
    for k in range(1, len(parts)):                  # every ancestor directory, top-down
        anc = "/".join(parts[:k])
        if _memo is not None and anc in _memo:
            hit = _memo[anc]
        else:
            hit = _status(rules, anc, True)
            if _memo is not None:
                _memo[anc] = hit
        if hit is not None and not hit.negate:
            return IgnoreResult(True, hit, anc)
    hit = _status(rules, "/".join(parts), is_dir)
    if hit is not None and not hit.negate:
        return IgnoreResult(True, hit, None)
    return IgnoreResult(False, hit, None)           # hit is a '!' rule (or None)


def layered_rules(server_text="", device_text="", builtin=True):
    rules = parse_rules(BUILTIN_RULES, "built-in") if builtin else []
    rules += parse_rules(server_text, "server")
    rules += parse_rules(device_text, "device")
    return rules


def _decode_ignore_bytes(data):
    t = data.decode("utf-8", "replace")
    return t[1:] if t.startswith("\ufeff") else t


class ServerRules(object):
    """slot-roms/.slotignore, loaded at start and reloaded when its (mtime_ns, size) changes.

    Attributes after refresh(): text (UTF-8 text as served, BOM removed), sha256, errors
    (list of "line N: ..." strings, plus size-cap notes), rules (built-in + server layers).
    A missing, unreadable or oversized file never raises.
    """

    def __init__(self, path, min_interval=0.0):
        self.path = path
        self.min_interval = min_interval
        self._lock = threading.Lock()
        self._sig = "unset"
        self._last = 0.0
        self.text = ""
        self.sha256 = hashlib.sha256(b"").hexdigest()
        self.errors = []
        self.rules = parse_rules(BUILTIN_RULES, "built-in")

    def refresh(self, now=None):
        """Reload if the file changed. Returns True when the content was reloaded."""
        import time
        now = time.monotonic() if now is None else now
        with self._lock:
            if self.min_interval and self._sig != "unset" and now - self._last < self.min_interval:
                return False
            self._last = now
            try:
                st = os.stat(self.path)
                sig = (st.st_mtime_ns, st.st_size)
            except OSError:
                sig = None
            if sig == self._sig:
                return False
            self._sig = sig
            self._load(sig)
            return True

    def _load(self, sig):
        errors, data = [], b""
        if sig is not None:
            try:
                with open(self.path, "rb") as fh:
                    data = fh.read(IGNORE_MAX_BYTES + 1)
            except OSError as e:
                errors.append("cannot read .slotignore: %s" % e.strerror)
                data = b""
        if len(data) > IGNORE_MAX_BYTES:
            cut = data[:IGNORE_MAX_BYTES]
            nl = cut.rfind(b"\n")
            data = cut[:nl + 1] if nl >= 0 else b""
            errors.append("file is larger than %d KiB; the rest is ignored" % (IGNORE_MAX_BYTES // 1024))
        text = _decode_ignore_bytes(data)
        parsed = parse_ignore(text, "server", IGNORE_MAX_RULES)
        self.text = text
        self.sha256 = hashlib.sha256(data).hexdigest()
        self.errors = errors + parsed.errors
        self.rules = parse_rules(BUILTIN_RULES, "built-in") + parsed.rules

    def check(self, path, is_dir=False):
        self.refresh()
        return ignore_check(self.rules, path, is_dir)

    def as_index_dict(self, rel_path="slot-roms/.slotignore"):
        """The `server_rules` object of index.json."""
        self.refresh()
        d = {"path": rel_path, "sha256": self.sha256, "text": self.text}
        if self.errors:
            d["errors"] = list(self.errors)
        return d
# ---- end ignore ----


# ---- names ----
# Name normalisation and matching (30-operations.md section 3). Port of romsync_ref.py; the
# vectors in vectors/match.json are the test of truth. Unicode: NFKD + drop combining marks.
_ARTICLE = re.compile(r"^(.*?),\s*(the|a|an)\b(.*)$", re.IGNORECASE)
_TAGS = re.compile(r"\s*[\(\[][^\)\]]*[\)\]]")


def fold(s):
    s = unicodedata.normalize("NFKD", s)
    s = "".join(c for c in s if not unicodedata.combining(c))
    s = s.lower().replace("&", " and ")
    s = re.sub(r"['\u2019`]", "", s)
    s = re.sub(r"[^0-9a-z]+", " ", s)
    return " ".join(s.split())


def move_article(stem):
    """'Legend of Zelda, The - X (USA)' -> 'The Legend of Zelda - X (USA)'."""
    m = _ARTICLE.match(stem)
    if not m:
        return stem
    head, art, rest = m.group(1), m.group(2), m.group(3)
    if rest and not re.match(r"^\s*(?:[-:(\[]|$)", rest):
        return stem
    return "%s %s%s" % (art, head, rest)


def stem_of(name):
    base = name.rsplit("/", 1)[-1]
    return base.rsplit(".", 1)[0] if "." in base[1:] else base


def full_key(name):
    return fold(move_article(stem_of(name)))


def title_key(name):
    return fold(_TAGS.sub(" ", move_article(stem_of(name))))


def _edit_distance(a, b, limit):
    """Damerau-Levenshtein (optimal string alignment), early exit above limit."""
    if abs(len(a) - len(b)) > limit:
        return limit + 1
    prev2 = None
    prev = list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        cur = [i] + [0] * len(b)
        for j in range(1, len(b) + 1):
            cost = 0 if a[i - 1] == b[j - 1] else 1
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            if prev2 is not None and i > 1 and j > 1 and a[i - 1] == b[j - 2] and a[i - 2] == b[j - 1]:
                cur[j] = min(cur[j], prev2[j - 2] + 1)
        prev2, prev = prev, cur
    return prev[-1]


def _fuzzy_token(q, tokens):
    if len(q) < 4:
        return any(t.startswith(q) for t in tokens)
    limit = 1 if len(q) < 8 else 2
    return any(t.startswith(q) or _edit_distance(q, t, limit) <= limit for t in tokens)


def _prefix_tokens(qt, tt):
    """Each query token is a prefix of a distinct title token (any order)."""
    used = set()
    for q in qt:
        hit = next((i for i, t in enumerate(tt) if i not in used and t.startswith(q)), None)
        if hit is None:
            return False
        used.add(hit)
    return True


def unit_tiers(units, query, systems):
    """{unit id: tier} for every unit that matches `query` at any tier (1 exact path .. 6 fuzzy).

    units: [{'id','system','title','files':[paths]}]; systems: system folder names (to recognise a
    'system/' prefix). The best tier of the result is what match_units returns."""
    q = query.strip().replace("\\", "/").strip("/")
    scope = None
    exact_ids = set()
    if "/" in q:
        first, rest = q.split("/", 1)
        if first.lower() in {x.lower() for x in systems}:
            scope = first.lower()
            ql = q.lower()
            exact_ids = set(u["id"] for u in units if any(
                f.lower() == ql or f.lower().rsplit(".", 1)[0] == ql for f in u["files"]))
            if exact_ids:
                return dict((i, 1) for i in exact_ids)
            q = rest
    cands = [u for u in units if scope is None or u["system"].lower() == scope]
    if not q:
        return {}
    qf, qt = full_key(q + ".x"), title_key(q + ".x")
    qtok = qt.split()
    qc = qt.replace(" ", "")

    def tier_of(u):
        names = [u["title"]] + [stem_of(f) for f in u["files"]]
        fk = [full_key(n + ".x") for n in names]
        tk = [title_key(n + ".x") for n in names]
        if qf and qf in fk:
            return 2
        if qt and qt in tk:
            return 3
        if qt and any(t == qt or t.startswith(qt + " ") for t in tk):
            return 4
        if qtok and any(_prefix_tokens(qtok, t.split()) for t in tk):
            return 5
        if len(qc) >= 4 and any(qc in t.replace(" ", "") for t in tk):
            return 5
        if qtok and any(all(_fuzzy_token(x, t.split()) for x in qtok) for t in tk):
            return 6
        return 0

    out = {}
    for u in cands:
        t = tier_of(u)
        if t:
            out[u["id"]] = t
    return out


def match_units(units, query, systems):
    """(best tier, sorted unit ids at that tier); (0, []) for no match."""
    tiers = unit_tiers(units, query, systems)
    if not tiers:
        return 0, []
    best = min(tiers.values())
    return best, sorted(i for i, t in tiers.items() if t == best)
# ---- end names ----


# ---- units ----
# Unit grouping (30-operations.md section 4); port of romsync_ref.py group_units.
_DISC_TAG = re.compile(r"\s*[(\[]\s*(?:Disc|Disk|CD)\s*(\d+)(?:\s*of\s*\d+)?\s*[)\]]", re.IGNORECASE)
SHEET_EXTS = ("m3u", "cue", "gdi", "ccd", "mds")
SHEET_READ_EXTS = ("m3u", "cue", "gdi")   # sheets whose text the server reads
SHEET_MAX_BYTES = 256 * 1024
M3U_MAX_ENTRIES = 16


def disc_number(name):
    m = _DISC_TAG.search(name)
    return int(m.group(1)) if m else None


def disc_game_name(name):
    s = _DISC_TAG.sub(" ", stem_of(name))
    return re.sub(r"\s{2,}", " ", s).strip()


def _ext(p):
    b = p.rsplit("/", 1)[-1]
    return b.rsplit(".", 1)[1].lower() if "." in b[1:] else ""


def _dir(p):
    return p.rsplit("/", 1)[0] if "/" in p else ""


def _join(d, rel):
    rel = rel.replace("\\", "/")
    parts = [x for x in rel.split("/") if x and x != "."]
    if not parts or ".." in parts or rel.startswith("/"):
        return None
    return "/".join(([d] if d else []) + parts)


def sheet_members(path, text):
    """Files a sheet names, joined to the sheet's folder (refused names dropped)."""
    ext, d, out = _ext(path), _dir(path), []
    if ext == "m3u":
        for line in text.splitlines():
            line = line.strip().lstrip("\ufeff")
            if line and not line.startswith("#"):
                out.append(_join(d, line))
        out = out[:M3U_MAX_ENTRIES]
    elif ext == "cue":
        for line in text.splitlines():
            m = re.match(r'\s*FILE\s+"([^"]+)"', line, re.IGNORECASE) or \
                re.match(r"\s*FILE\s+(\S+)", line, re.IGNORECASE)
            if m:
                out.append(_join(d, m.group(1)))
    elif ext == "gdi":
        for line in text.splitlines()[1:]:
            m = re.match(r'\s*\d+\s+\d+\s+\d+\s+\d+\s+(?:"([^"]+)"|(\S+))', line)
            if m:
                out.append(_join(d, m.group(1) or m.group(2)))
    elif ext in ("ccd", "mds"):
        stem = path.rsplit(".", 1)[0]
        out = [stem + ".img", stem + ".sub"] if ext == "ccd" else [stem + ".mdf"]
    return [p for p in out if p]


def unit_id(system, primary):
    return hashlib.sha256((system.lower() + "\n" + primary.lower()).encode("utf-8")).hexdigest()[:12]


def group_units(files, sheets):
    """files: iterable of paths (first segment = system); sheets: {path: text}. -> list of unit dicts
    {id, system, title, kind, primary, files (sorted), missing}. Claim order: m3u, other sheets,
    '(Disc N)' siblings, singles; a file belongs to exactly one unit."""
    files = set(files)
    lower = {f.lower(): f for f in files}
    claimed, units = set(), []

    def take(primary, kind, title, members):
        present, missing = [], []
        for m in members:
            real = lower.get(m.lower())
            if real is None:
                missing.append(m)
            elif real not in claimed and real != primary:
                present.append(real)
        allf = [primary] + present
        claimed.update(allf)
        system = primary.split("/", 1)[0]
        units.append({"id": unit_id(system, primary), "system": system, "title": title, "kind": kind,
                      "primary": primary, "files": sorted(allf), "missing": missing})

    for p in sorted(files):
        if _ext(p) == "m3u" and p not in claimed:
            members = []
            for m in sheet_members(p, sheets.get(p, "")):
                members.append(m)
                real = lower.get(m.lower())
                if real and _ext(real) in SHEET_EXTS:
                    members += sheet_members(real, sheets.get(real, ""))
            take(p, "m3u", stem_of(p), members)
    for p in sorted(files):
        if _ext(p) in ("cue", "gdi", "ccd", "mds") and p not in claimed:
            take(p, _ext(p), stem_of(p), sheet_members(p, sheets.get(p, "")))
    groups = {}
    for p in sorted(files):
        if p in claimed or disc_number(p) is None:
            continue
        groups.setdefault((_dir(p).lower(), disc_game_name(p).lower()), []).append(p)
    for (_, _), ps in sorted(groups.items()):
        if len(ps) < 2:
            continue
        ps.sort(key=lambda x: (disc_number(x), x))
        take(ps[0], "discs", disc_game_name(ps[0]), ps[1:])
    for p in sorted(files):
        if p not in claimed:
            take(p, "single", stem_of(p), [])
    return units
# ---- end units ----


# ---- index ----
# GET /roms/index.json (10-server.md 7.2) and the PROPFIND Depth: infinity walk (7.1).
# The logic lives here so save_server.py only needs a route and a few hook lines.
INDEX_VERSION = 1
INDEX_MAX_BYTES = 64 * 1024 * 1024   # body size guard: over this the server answers 413 (7.2)
INFINITY_MAX_ENTRIES = 100000        # PROPFIND Depth: infinity entry limit (7.1)
TREE_FULL_RESCAN = 60.0              # seconds: rescan anyway (tools that keep directory mtimes, e.g. robocopy /DCOPY:T)
TREE_INTERVAL = 5.0                  # seconds between directory-mtime checks (7.2)
_RACY_NS = 2 * 10 ** 9               # a directory changed this recently is rescanned next time
_INDEX_CACHE_MAX = 64
_TMP_PREFIX = ".upload-"


def _private_name(name):
    return name.startswith(".slot-") or name.startswith(_TMP_PREFIX)


class RomTree(object):
    """In-memory list of the files under the roms root, refreshed when any directory's mtime changed
    (checked at most every `min_interval` seconds). Skips the reserved top folders, `.slot-*`,
    `.upload-*` and the top-level `.slotignore` (served as server_rules instead)."""

    def __init__(self, root, min_interval=TREE_INTERVAL):
        self.root = root
        self.min_interval = min_interval
        self._lock = threading.Lock()
        self._dirs = {}          # abs dir -> mtime_ns at scan time
        self._files = []         # sorted rel paths
        self._last = None        # monotonic time of the last check
        self._scanned = None     # monotonic time of the last full scan
        self._scan_ns = 0
        self.version = 0         # bumped on every rescan
        self._sheets = {}        # rel -> (size, mtime_ns, text)
        self._unreadable = []    # rel dirs ("" = the root) that could not be listed in the last scan
        self.ignore_dir = None   # optional callable(rel dir) -> True when the server ignore rules skip it

    @property
    def unreadable(self):
        """Unreadable rel dirs that count: a folder the server ignore rules skip (System Volume
        Information, $RECYCLE.BIN, a .slotignore'd folder) never makes the listing incomplete."""
        fn = self.ignore_dir
        if fn is None:
            return list(self._unreadable)
        return [d for d in self._unreadable if d == "" or not fn(d)]

    def _scan(self):
        dirs, files, bad = {}, [], []
        stack = [self.root]
        while stack:
            d = stack.pop()
            try:
                m = os.stat(d).st_mtime_ns
                entries = list(os.scandir(d))
            except OSError:
                # a folder that cannot be listed (drive dropped, no permission) is not an empty folder:
                # remember it so the index says complete: false instead of showing an empty shelf
                rel = os.path.relpath(d, self.root).replace(os.sep, "/")
                bad.append("" if rel == "." else rel)
                continue
            dirs[d] = m
            for e in entries:
                if _private_name(e.name):
                    continue
                try:
                    if e.is_dir(follow_symlinks=False):
                        if d == self.root and e.name in RESERVED_TOP:
                            continue
                        stack.append(e.path)
                    elif e.is_file(follow_symlinks=False):
                        if d == self.root and e.name == ".slotignore":
                            continue
                        files.append(os.path.relpath(e.path, self.root).replace(os.sep, "/"))
                except OSError:
                    continue
        files.sort()
        bad.sort()
        return dirs, files, bad

    def _stale(self):
        if self._last is None or self.unreadable:
            return True
        for d, m in self._dirs.items():
            try:
                cur = os.stat(d).st_mtime_ns
            except OSError:
                return True
            if cur != m or m >= self._scan_ns - _RACY_NS:
                return True
        return False

    def refresh(self):
        """Returns the current sorted list of rel paths."""
        with self._lock:
            now = time.monotonic()
            if self._last is not None and self.min_interval and now - self._last < self.min_interval:
                return self._files
            if self._stale() or self._scanned is None or now - self._scanned >= TREE_FULL_RESCAN:
                self._scanned = now
                self._scan_ns = time.time_ns()
                self._dirs, self._files, self._unreadable = self._scan()
                self.version += 1
            self._last = now
            return self._files

    def sheet_text(self, rel, size, mtime_ns):
        """Text of a sheet file (cached by size and mtime); '' when unreadable or over 256 KiB."""
        if size > SHEET_MAX_BYTES:
            return ""
        hit = self._sheets.get(rel)
        if hit and hit[0] == size and hit[1] == mtime_ns:
            return hit[2]
        try:
            with open(os.path.join(self.root, *rel.split("/")), "rb") as fh:
                text = fh.read(SHEET_MAX_BYTES).decode("utf-8", "replace")
        except OSError:
            text = ""
        if len(self._sheets) > 20000:
            self._sheets = {}
        self._sheets[rel] = (size, mtime_ns, text)
        return text


class IndexState(object):
    """Per-server state of the index: the tree, the .slotignore rules, the per-query 'generated' stamps."""

    def _ignores_dir(self, rel):
        return ignore_check(self.rules.rules, rel, True).ignored

    def __init__(self, server):
        root = server.roms_root
        self.tree = RomTree(root, getattr(server, "roms_index_interval", TREE_INTERVAL))
        self.rules = ServerRules(os.path.join(root, ".slotignore"),
                                 min_interval=getattr(server, "roms_index_interval", TREE_INTERVAL))
        self.tree.ignore_dir = self._ignores_dir
        self.stamps = {}         # canonical query -> (content digest, generated)
        self.lock = threading.Lock()


def index_state(server):
    st = getattr(server, "_romsync_index", None)
    if st is None:
        st = server._romsync_index = IndexState(server)
    return st


def _iso(ts):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ts))


def _truthy(v):
    return v is not None and v.strip().lower() in ("1", "true", "yes", "on")


def build_index(server, query):
    """The index document for `query` (a dict of lists as parse_qs gives it), as a dict whose
    'generated' is '' (the caller stamps it)."""
    st = index_state(server)
    systems_q = None
    if query.get("system"):
        systems_q = set(s.strip().lower() for v in query["system"] for s in v.split(",") if s.strip())
    q = (query.get("q") or [""])[0].strip()
    include_ignored = _truthy((query.get("include_ignored") or [None])[0])
    want_units = (query.get("units") or ["1"])[0].strip() != "0"
    minimal = (query.get("fields") or [""])[0].strip().lower() == "min"

    st.rules.refresh()
    rules = st.rules.rules
    memo = {}
    entries = []                    # dicts for every listed file (ignored ones only with include_ignored)
    for rel in st.tree.refresh():
        system = rel.split("/", 1)[0] if "/" in rel else ""
        if systems_q is not None and system.lower() not in systems_q:
            continue
        res = ignore_check(rules, rel, False, memo)
        if res.reserved or (res.ignored and not include_ignored):
            continue
        fs = os.path.join(server.roms_root, *rel.split("/"))
        try:
            stt = os.stat(fs)
        except OSError:
            continue
        digest = server.rom_hash_lookup(fs, stt)
        entries.append({"path": rel, "system": system, "size": stt.st_size, "mtime_ns": stt.st_mtime_ns,
                        "hash": digest, "ignored": res.rule.label() if res.ignored and res.rule else
                        ("reserved" if res.ignored else None)})
    # units: from kept (not ignored) files of real system folders only
    kept = [e for e in entries if not e["ignored"] and e["system"] != ""]
    sheets = {}
    for e in kept:
        if _ext(e["path"]) in SHEET_READ_EXTS:
            sheets[e["path"]] = st.tree.sheet_text(e["path"], e["size"], e["mtime_ns"])
    units = group_units([e["path"] for e in kept], sheets)
    by_path = dict((e["path"], e) for e in entries)
    for u in units:
        for f in u["files"]:
            by_path[f]["unit"] = u["id"]
        u["size"] = sum(by_path[f]["size"] for f in u["files"])
    order = None
    if q:
        sysnames = sorted(set(e["system"] for e in kept))
        tiers = unit_tiers(units, q, sysnames)
        units = [u for u in units if u["id"] in tiers]
        units.sort(key=lambda u: (tiers[u["id"]], u["title"].lower(), u["id"]))
        keep = set(f for u in units for f in u["files"])
        rank = {}
        for i, u in enumerate(units):
            for f in u["files"]:
                rank[f] = i
        entries = [e for e in entries if e["path"] in keep]
        entries.sort(key=lambda e: (rank[e["path"]], e["path"]))
        order = True
    systems = {}
    for e in entries:
        if e["ignored"] or e["system"] == "":
            continue
        s = systems.setdefault(e["system"], {"name": e["system"], "files": 0, "units": 0, "bytes": 0})
        s["files"] += 1
        s["bytes"] += e["size"]
    for u in units:
        if u["system"] in systems:
            systems[u["system"]]["units"] += 1
    unreadable = list(st.tree.unreadable)
    if systems_q is not None:
        unreadable = [d for d in unreadable if d == "" or d.split("/", 1)[0].lower() in systems_q]
    complete = (bool(server.rom_hash_state()["complete"]) and all(e["hash"] is not None for e in entries)
                and not unreadable)
    files_out = []
    for e in entries:
        if minimal:
            files_out.append({"path": e["path"], "size": e["size"], "hash": e["hash"]})
            continue
        etag = rom_etag(e["hash"], e["size"], e["mtime_ns"]) if e["hash"] else None
        files_out.append({"path": e["path"], "system": e["system"], "size": e["size"],
                          "mtime": _iso(e["mtime_ns"] // 10 ** 9), "mtime_ns": e["mtime_ns"],
                          "hash": e["hash"], "etag": etag, "unit": e.get("unit"), "ignored": e["ignored"]})
    doc = {"version": INDEX_VERSION, "generated": "", "complete": complete,
           "server_rules": st.rules.as_index_dict(),
           "systems": sorted(systems.values(), key=lambda s: s["name"].lower()),
           "files": files_out}
    if unreadable:
        doc["unreadable"] = unreadable  # folders that could not be listed: their files are unknown, not gone
    if want_units:
        doc["units"] = [{"id": u["id"], "system": u["system"], "title": u["title"], "kind": u["kind"],
                         "primary": u["primary"], "files": u["files"], "size": u["size"],
                         "missing": u["missing"]} for u in (units if order else sorted(
                             units, key=lambda u: (u["system"].lower(), u["title"].lower(), u["id"])))]
    return doc


def index_response(server, rawquery):
    """-> (status, headers, body, ctype). 200 with ETag "idx-<16 hex>", or 413 over the size guard.
    `generated` only moves when the content changed, so an unchanged library keeps its ETag (304)."""
    query = parse_qs(rawquery or "", keep_blank_values=True)
    doc = build_index(server, query)
    st = index_state(server)
    canon = "&".join(sorted("%s=%s" % (k, ",".join(v)) for k, v in query.items()))
    digest = hashlib.sha256(json.dumps(doc, ensure_ascii=False, sort_keys=True).encode("utf-8")).hexdigest()
    with st.lock:
        hit = st.stamps.get(canon)
        if hit and hit[0] == digest:
            generated = hit[1]
        else:
            generated = _iso(time.time())
            if len(st.stamps) >= _INDEX_CACHE_MAX:
                st.stamps.clear()
            st.stamps[canon] = (digest, generated)
    doc["generated"] = generated
    body = json.dumps(doc, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    limit = getattr(server, "roms_index_max_bytes", INDEX_MAX_BYTES)
    if len(body) > limit:
        return 413, {}, b"listing too large; ask per system with ?system=psx\n", "text/plain; charset=utf-8"
    etag = '"idx-%s"' % hashlib.sha256(body).hexdigest()[:16]
    return 200, {"ETag": etag, "Cache-Control": "no-cache"}, body, "application/json; charset=utf-8"


def walk_infinity(server, fs_dir):
    """Entries below `fs_dir` (a folder under the roms root) for PROPFIND Depth: infinity, as
    [(abs path, rel path below fs_dir)], dirs before their children. Skips reserved top folders,
    `.slot-*`, `.upload-*` and paths the server ignore rules ignore. Raises OverflowError past the
    entry limit (7.1), OSError when a folder cannot be listed."""
    limit = getattr(server, "propfind_infinity_limit", INFINITY_MAX_ENTRIES)
    root = server.roms_root
    st = index_state(server)
    st.rules.refresh()
    rules = st.rules.rules
    memo = {}
    out = []
    base_rel = os.path.relpath(fs_dir, root).replace(os.sep, "/")
    base_rel = "" if base_rel == "." else base_rel
    if base_rel.split("/", 1)[0] in RESERVED_TOP:
        return out

    def rec(d, rel):
        names = sorted(os.listdir(d))  # OSError propagates: an unreadable folder is not an empty one
        for name in names:
            if _private_name(name) or (rel == "" and name in RESERVED_TOP) or (rel == "" and name == ".slotignore"):
                continue
            child = os.path.join(d, name)
            crel = (rel + "/" + name) if rel else name
            is_dir = os.path.isdir(child)
            if ignore_check(rules, crel, is_dir, memo).ignored:
                continue
            out.append((child, crel[len(base_rel) + 1:] if base_rel else crel))
            if len(out) > limit:
                raise OverflowError("too many entries")
            if is_dir:
                rec(child, crel)

    rec(fs_dir, base_rel)
    return out
# ---- end index ----


# ---- systems ----
# Folder names per shelf (turnkey spec F1). The first name of a shelf is slot's own. A server
# folder's own name stays the identity of its files; this only says which names share a shelf.
# vectors/systems.json binds this table to the app's (RomSystems.kt). The server does not use it.
SYSTEM_ALIASES = {
    "gba": ("gba",),
    "gb": ("gb", "sgb"),
    "gbc": ("gbc",),
    "nes": ("nes", "famicom"),
    "snes": ("snes", "sfc", "snesna"),
    "md": ("md", "genesis", "megadrive", "megadrivejp"),
    "psx": ("psx", "ps1", "playstation"),
    "tgcd": ("tgcd", "tg-cd", "pcenginecd", "pcengine-cd", "pce-cd", "pcecd", "turbografx-cd",
             "turbografxcd"),
    "psp": ("psp",),
    "n64": ("n64",),
    "ps2": ("ps2",),
    "neogeo": ("neogeo",),
    "fds": ("fds",),
    "saturn": ("saturn", "saturnjp", "segasaturn"),
    "dreamcast": ("dreamcast", "segadreamcast", "dc"),
    "ngp": ("ngp", "ngpc"),
    "ws": ("ws", "wonderswan", "wonderswancolor", "wsc"),
}
_SHELF_OF = dict((name, shelf) for shelf, names in SYSTEM_ALIASES.items() for name in names)


def platform_of(folder):
    """The shelf of a system folder name (any case), or None when slot has no shelf for it."""
    return _SHELF_OF.get(folder.lower())
# ---- end systems ----
