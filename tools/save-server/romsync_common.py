"""Shared ROM Sync helpers (docs/rom-sync-spec) for the slot AJ save server and the slot-roms CLI.

Stdlib only, Python 3.8+, offline. Each work package keeps to its own delimited section:
  # ---- hash ----    WP-1: content hash (sha256 / samp1), 10-server.md section 4.1
  # ---- ignore ----  WP-4: the ignore engine, 20-ignore.md (vectors/ignore.json)
"""
import hashlib
import os
import re
import threading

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
