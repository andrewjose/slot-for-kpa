#!/usr/bin/env python3
"""Reference implementation of the ROM Sync shared semantics (spec docs/rom-sync-spec).

NOT production code. It exists so the spec's rules are executable and the test vectors in
../vectors/ are known to be self-consistent. The text of the spec is normative; where this
file and the text disagree, the text wins and this file is the bug.

Covers: the ignore engine (20-ignore.md), content identity hashes (10-server.md section 4),
name normalisation and matching (30-operations.md section 3) and unit grouping
(30-operations.md section 4). Stdlib only, offline, Python 3.8+.
"""
import hashlib
import re
import unicodedata

# --------------------------------------------------------------------------------------------
# Hashes (10-server.md section 4)
# --------------------------------------------------------------------------------------------
FULL_HASH_MAX = 64 * 1024 * 1024  # files of at most this many bytes get a full sha256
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


def content_hash(size, read_at, read_all):
    """'sha256:<hex>' for size <= FULL_HASH_MAX, else 'samp1:<hex>'."""
    if size <= FULL_HASH_MAX:
        return "sha256:" + hashlib.sha256(read_all()).hexdigest()
    return "samp1:" + samp1_hex(size, read_at)


def pattern_reader(size, modulus=251):
    """A virtual file whose byte j is j % modulus (the vectors' generator)."""
    def read_at(off, n):
        n = max(0, min(n, size - off))
        return bytes((j % modulus) for j in range(off, off + n))

    def read_all():
        return read_at(0, size)
    return read_at, read_all


# --------------------------------------------------------------------------------------------
# Ignore engine (20-ignore.md)
# --------------------------------------------------------------------------------------------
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

RESERVED_TOP = ("_requests", "_devices")  # never content, never matchable, never overridable


class Rule:
    def __init__(self, source, line, text, negate, dir_only, anchored, regex, basename_only):
        self.source, self.line, self.text = source, line, text
        self.negate, self.dir_only, self.anchored = negate, dir_only, anchored
        self.regex, self.basename_only = regex, basename_only

    def label(self):
        return "%s:%d %s" % (self.source, self.line, self.text)


def _glob_to_regex(pat):
    """gitignore glob (no leading/trailing slash) -> regex body, case handled by the caller."""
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


def parse_rules(text, source):
    rules = []
    for lineno, raw in enumerate(text.splitlines(), 1):
        line = raw.rstrip("\r")
        # trailing spaces are dropped unless escaped with a backslash
        stripped = re.sub(r"(?<!\\)\s+$", "", line)
        if not stripped or stripped.startswith("#"):
            continue
        pat = stripped
        negate = False
        if pat.startswith("!"):
            negate, pat = True, pat[1:]
        elif pat.startswith("\\!") or pat.startswith("\\#"):
            pat = pat[1:]
        dir_only = pat.endswith("/")
        pat = pat.rstrip("/")
        if not pat:
            continue
        anchored = "/" in pat
        pat = pat.lstrip("/")
        if not pat:
            continue
        body = _glob_to_regex(pat)
        regex = re.compile("^" + body + "$", re.IGNORECASE | re.DOTALL)
        rules.append(Rule(source, lineno, stripped, negate, dir_only, anchored, regex, not anchored))
    return rules


def _status(rules, path, is_dir):
    """Last matching rule for one path (no ancestor logic)."""
    base = path.rsplit("/", 1)[-1]
    hit = None
    for r in rules:
        if r.dir_only and not is_dir:
            continue
        subject = base if r.basename_only else path
        if r.regex.match(subject):
            hit = r
    return hit


class IgnoreResult:
    def __init__(self, ignored, rule=None, via=None, reserved=False):
        self.ignored, self.rule, self.via, self.reserved = ignored, rule, via, reserved

    def as_dict(self):
        return {"ignored": self.ignored,
                "rule": self.rule.label() if self.rule else None,
                "via": self.via, "reserved": self.reserved}


def check(rules, path, is_dir=False):
    """Ignore decision for `path` (relative to slot-roms/, '/'-joined, first segment = system)."""
    parts = [p for p in path.split("/") if p]
    if not parts:
        return IgnoreResult(False)
    if parts[0].lower() in RESERVED_TOP:
        return IgnoreResult(True, None, parts[0], reserved=True)
    for k in range(1, len(parts)):                  # every ancestor directory, top-down
        anc = "/".join(parts[:k])
        hit = _status(rules, anc, True)
        if hit is not None and not hit.negate:
            return IgnoreResult(True, hit, anc)
    hit = _status(rules, "/".join(parts), is_dir)
    if hit is not None and not hit.negate:
        return IgnoreResult(True, hit, None)
    return IgnoreResult(False, hit, None)           # hit is a '!' rule (or None)


def layered(server_text="", device_text="", builtin=True):
    rules = parse_rules(BUILTIN_RULES, "built-in") if builtin else []
    rules += parse_rules(server_text, "server")
    rules += parse_rules(device_text, "device")
    return rules


# --------------------------------------------------------------------------------------------
# Names (30-operations.md section 3)
# --------------------------------------------------------------------------------------------
_ARTICLE = re.compile(r"^(.*?),\s*(the|a|an)\b(.*)$", re.IGNORECASE)
_TAGS = re.compile(r"\s*[\(\[][^\)\]]*[\)\]]")


def _fold(s):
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
    # only when the article ends the title part (followed by nothing, ' -', ':' or a tag)
    if rest and not re.match(r"^\s*(?:[-:(\[]|$)", rest):
        return stem
    return "%s %s%s" % (art, head, rest)


def stem_of(name):
    base = name.rsplit("/", 1)[-1]
    return base.rsplit(".", 1)[0] if "." in base[1:] else base


def full_key(name):
    return _fold(move_article(stem_of(name)))


def title_key(name):
    return _fold(_TAGS.sub(" ", move_article(stem_of(name))))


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


def match_units(units, query, systems):
    """units: [{'id','system','title','files':[paths], 'primary': path}].
    Returns (tier, [unit ids]) for the best non-empty tier, (0, []) for no match.
    `systems`: names of system folders (to recognise a 'system/' prefix)."""
    q = query.strip().replace("\\", "/").strip("/")
    scope = None
    if "/" in q:
        first, rest = q.split("/", 1)
        if first.lower() in {s.lower() for s in systems}:
            scope = first.lower()
            # tier 1: exact path (with or without extension), case-insensitive
            ql = q.lower()
            exact = [u["id"] for u in units if any(
                f.lower() == ql or f.lower().rsplit(".", 1)[0] == ql for f in u["files"])]
            if exact:
                return 1, sorted(set(exact))
            q = rest
    cands = [u for u in units if scope is None or u["system"].lower() == scope]
    if not q:
        return 0, []
    qf, qt = full_key(q + ".x"), title_key(q + ".x")
    qtok = qt.split()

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
        qc = qt.replace(" ", "")
        if len(qc) >= 4 and any(qc in t.replace(" ", "") for t in tk):
            return 5
        if qtok and any(all(_fuzzy_token(x, t.split()) for x in qtok) for t in tk):
            return 6
        return 0

    best, ids = 0, []
    for u in cands:
        t = tier_of(u)
        if t == 0:
            continue
        if best == 0 or t < best:
            best, ids = t, [u["id"]]
        elif t == best:
            ids.append(u["id"])
    return best, sorted(ids)


# --------------------------------------------------------------------------------------------
# Units (30-operations.md section 4)
# --------------------------------------------------------------------------------------------
_DISC_TAG = re.compile(r"\s*[(\[]\s*(?:Disc|Disk|CD)\s*(\d+)(?:\s*of\s*\d+)?\s*[)\]]", re.IGNORECASE)
SHEET_EXTS = ("m3u", "cue", "gdi", "ccd", "mds")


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
    """Relative files a sheet names (paths joined to the sheet's folder); None entries dropped."""
    ext, d, out = _ext(path), _dir(path), []
    if ext == "m3u":
        for line in text.splitlines():
            line = line.strip().lstrip("\ufeff")
            if line and not line.startswith("#"):
                out.append(_join(d, line))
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


def group_units(files, sheets):
    """files: set of paths; sheets: {path: text} for every sheet file. -> list of units.

    Order of claiming: m3u first (it takes its discs and their own sheets' members), then the
    other sheets, then '(Disc N)' siblings, then single files. A file belongs to one unit.
    Members a sheet names that do not exist are reported in 'missing'."""
    lower = {f.lower(): f for f in files}
    claimed, units = set(), []

    def take(primary, kind, title, members):
        present = []
        missing = []
        for m in members:
            real = lower.get(m.lower())
            if real is None:
                missing.append(m)
            elif real not in claimed and real != primary:
                present.append(real)
        allf = [primary] + present
        claimed.update(allf)
        system = primary.split("/", 1)[0]
        uid = hashlib.sha256((system.lower() + "\n" + primary.lower()).encode("utf-8")).hexdigest()[:12]
        units.append({"id": uid, "system": system, "title": title, "kind": kind,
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
