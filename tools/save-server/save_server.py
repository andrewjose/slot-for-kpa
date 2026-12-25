#!/usr/bin/env python3
"""slot cloud-saves WebDAV server: stdlib-only fallback for the Docker (rclone) server.

Run:  python3 save_server.py DATA_DIR --htpasswd htpasswd            (127.0.0.1:8080)
      python3 save_server.py DATA_DIR --user andrew --password secret
      python3 save_server.py --make-htpasswd andrew > htpasswd         (prompts for the password)

Design rules (docs/saves-decisions.md): the server NEVER deletes (DELETE -> 405), ETag is the content
hash `"sha256-hex"`, conditional PUT (If-Match / If-None-Match: *) is checked atomically, path traversal
is refused, and nothing is ever removed or overwritten by a COPY (MOVE -> 405; COPY onto an existing file -> 412). Put `tailscale serve --bg --https=443 http://127.0.0.1:8080` in front for HTTPS.
"""
import argparse
import base64
import getpass
import hashlib
import heapq
import hmac
import html
import json
import os
import re
import secrets
import shutil
import stat
import sys
import threading
import time
from email.utils import formatdate
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, unquote, urlsplit
from xml.sax.saxutils import escape

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:  # python -I / embedded launchers do not put the script folder on sys.path
    sys.path.insert(0, HERE)
import romsync_common  # noqa: E402  (hash part: docs/rom-sync-spec/10-server.md section 4)

TMP_PREFIX = ".upload-"
TMP_RE = re.compile(r"^\.upload-[0-9a-f]{16}$")  # exactly the names this server gives its own temp files
TMP_MAX_AGE = 86400  # a temp file untouched this long was left by a killed server: removed at the next start
ALLOW = "OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, COPY"
REALM = "slot-saves"
STALE_UPLOAD_SECONDS = 45  # an upload session of a path idle this long is replaced by a new upload id of that path
HASH_RESCAN_SECONDS = 60  # seconds between walks that queue newly added ROMs for hashing
QUOTA_TTL = 60  # seconds the data-dir size is cached (walking a big tree on every PROPFIND would be wasteful)
QUOTA_URLS = ("/", "/slot-saves")
LOCK = threading.Lock()  # serialises every mutation so the conditional checks are atomic
# Largest accepted upload. Saves are at most 2 MiB; resume states (slot 3.0.18, under
# slot-saves/_states/) at most 64 MiB on the client (StateLimits.MAX_STATE_BYTES), so 80 MiB
# leaves headroom. Bodies are streamed to a temp file, never held in memory.
DEFAULT_MAX_MB = 80

# ---- ROM library root (docs/rom-sync-spec/10-server.md) ----------------------------------------
ROMS_URL = "/slot-roms"
DEFAULT_ROMS_MAX_GB = 64      # largest file accepted under /slot-roms (D12)
DEFAULT_CHUNK_MAX_MB = 256    # largest body of one PUT under /slot-roms (D12)
ROMS_FREE_MARGIN = 1 << 30    # free space that must remain after an upload (10.3)
STATUS_MAX_BYTES = 1 << 20    # cap for _devices/<device>/roms-status.json (10.2)
HASH_FLUSH_SECONDS = 30       # hash-cache.json is written at most this often while dirty (10.4.3)
SERVER_DIR = ".slot-server"   # server-private state under the roms root; never served
RESERVED_TOP = ("_requests", "_devices")
DEVICE_RE = re.compile(r"^[A-Za-z0-9._-](?:[A-Za-z0-9._ -]{0,38}[A-Za-z0-9._-])?$")  # spaces inside are fine ("Odin3 Portal")
# request queue (10.8) and HTML page (10.10)
REQUESTS_MAX = 200            # queued requests per device (else 507)
REQUEST_BODY_MAX = 16 * 1024  # one POST body
REQUESTS_FILE_MAX = 1 << 20   # a device's PUT that clears entries
REQUEST_OPS = ("get", "missing", "sync", "report")
PAGE_CSP = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self'"
# resumable PUT (10.6)
UPLOAD_ID_RE = re.compile(r"^[A-Za-z0-9_-]{16,64}$")
FINISH_RANGE_RE = re.compile(r"^\s*bytes\s+\*/(\d+)\s*$", re.I)
CONTENT_RANGE_RE = re.compile(r"^\s*bytes\s+(\d+)-(\d+)/(\d+)\s*$", re.I)
PARTS_MAX_AGE = 7 * 86400     # untouched upload sessions are swept after this long (D11)
ROMS_WARN_SECONDS = 300         # a still-missing --roms-root is warned about this often
ROMS_WAIT_SECONDS = 30          # how often a missing --roms-root is looked for again
PARTS_SWEEP_SECONDS = 3600    # sweep interval (also once at start)
# sentinel pair for an explicit --roms-root: an unmounted share leaves its empty mount-point folder behind
ROOT_ID_FILE = "root-id"            # <roms root>/.slot-server/root-id
ROOT_RECORD_FILE = "roms-root-id"   # <data root>/.slot-server/roms-root-id (the id this server expects)
ROOT_ID_RE = re.compile(r"^[0-9a-f]{16}$")
ROMS_CHECK_SECONDS = 5.0            # the sentinel is re-read at most this often
# entries that do not make an otherwise empty folder a library (OS litter and the server's own folders)
NOT_LIBRARY = (SERVER_DIR, "system volume information", "$recycle.bin", "lost+found", ".trashes",
               ".spotlight-v100", ".fseventsd", "@eadir", ".ds_store", "desktop.ini", "thumbs.db") + RESERVED_TOP
REPLACE_RETRIES = 10          # Windows: os.replace fails while another handle has the destination open
REPLACE_RETRY_SECONDS = 0.05


def _replace(src, dst):
    """os.replace, retried on PermissionError (Windows WinError 5/32: a GET streaming the destination,
    the snapshot, antivirus or the indexer). The last error is raised after 0.5 s."""
    for _ in range(REPLACE_RETRIES):
        try:
            return os.replace(src, dst)
        except PermissionError:
            time.sleep(REPLACE_RETRY_SECONDS)
    return os.replace(src, dst)


def make_htpasswd_line(user, password):
    if ":" in user or not user:
        raise ValueError("bad user name")
    digest = base64.b64encode(hashlib.sha1(password.encode("utf-8")).digest()).decode("ascii")
    return "%s:{SHA}%s" % (user, digest)


def load_htpasswd(path):
    """Return {user: sha1_bytes}. Only {SHA} lines are understood; others are skipped with a warning."""
    users = {}
    with open(path, "r", encoding="utf-8") as fh:
        for n, line in enumerate(fh, 1):
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            user, _, rest = line.partition(":")
            if rest.startswith("{SHA}"):
                try:
                    users[user] = base64.b64decode(rest[5:], validate=True)
                    continue
                except ValueError:
                    pass
            sys.stderr.write("htpasswd line %d (%s): unsupported format, skipped (use --make-htpasswd)\n" % (n, user))
    return users


def _within(path, base, pathmod=os.path):
    """True when `path` is `base` or below it. Works for a drive root (E:\\ or /), whose spelling already
    ends in a separator, and compares case-insensitively where the OS does (normcase)."""
    p, b = pathmod.normcase(pathmod.normpath(path)), pathmod.normcase(pathmod.normpath(base))
    try:
        return pathmod.commonpath([p, b]) == b
    except ValueError:  # different drives, or one relative and one absolute
        return False


def _below(path, base, folder):
    """True when `path` or one of its parents under `base` is the same directory as `folder`, however spelled."""
    while _within(path, base) and os.path.normcase(path) != os.path.normcase(base):
        try:
            if os.path.samefile(path, folder):
                return True
        except OSError:
            pass  # not there (yet): look at the parent
        path = os.path.dirname(path)
    return False


def _read_root_id(path):
    try:
        with open(path, "r", encoding="ascii") as fh:
            value = fh.read(64).strip()
    except (OSError, UnicodeDecodeError):
        return None
    return value if ROOT_ID_RE.match(value) else None


def _write_root_id(path, value):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    try:
        with open(tmp, "w", encoding="ascii") as fh:
            fh.write(value + "\n")
            fh.flush()
            os.fsync(fh.fileno())
        _replace(tmp, path)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)  # our own temp file only


def _has_library(folder):
    try:
        return any(n.lower() not in NOT_LIBRARY and not n.startswith(TMP_PREFIX) for n in os.listdir(folder))
    except OSError:
        return False


class SaveServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, root, users, max_bytes, roms_root=None, roms=True,
                 roms_max_bytes=DEFAULT_ROMS_MAX_GB << 30, chunk_max_bytes=DEFAULT_CHUNK_MAX_MB << 20,
                 hash_workers=1, hash_flush_seconds=HASH_FLUSH_SECONDS,
                 parts_max_age=PARTS_MAX_AGE, parts_sweep_seconds=PARTS_SWEEP_SECONDS,
                 roms_wait_seconds=ROMS_WAIT_SECONDS, roms_init=False, roms_adopt=False):
        super().__init__(addr, Handler)
        self.root = os.path.realpath(root)
        self.users = users          # {user: sha1 digest bytes}; empty dict + no_auth False means nobody gets in
        self.no_auth = False
        self.allow_unconditional_saves = False  # --allow-unconditional-saves: the pre-428 behaviour
        self.quiet = False
        self.max_bytes = max_bytes
        self._etags = {}            # path -> (mtime_ns, size, etag)
        self._etag_lock = threading.Lock()
        self._quota = None          # (monotonic time, bytes)
        self._quota_lock = threading.Lock()
        # ROM library root (slot-roms); everything below is inert when roms is False
        self.roms_on = bool(roms)
        self.roms_explicit = bool(roms_root)
        _rr = roms_root if roms_root else os.path.join(self.root, "slot-roms")
        # a symlink/junction that is not there yet is not resolved now (it is when it appears)
        self.roms_root = os.path.realpath(_rr) if (os.path.lexists(_rr) or not roms_root) else os.path.abspath(_rr)
        self.roms_init = roms_init      # --roms-init: accept an empty folder as a new library
        self.roms_adopt = roms_adopt    # --roms-adopt: the library was moved on purpose
        self.roms_check_seconds = ROMS_CHECK_SECONDS
        self._sentinel = None           # (monotonic time, ok)
        self._roms_reason = ""
        self.roms_warn_seconds = ROMS_WARN_SECONDS
        self._roms_warned = None
        self.roms_max_bytes = roms_max_bytes
        self.chunk_max_bytes = chunk_max_bytes
        self.roms_margin = ROMS_FREE_MARGIN
        self.hash_flush_seconds = hash_flush_seconds
        self._hash_mem = {}         # rel path -> (size, mtime_ns, "sha256:..."|"samp1:...")
        self._hash_lock = threading.Lock()
        self._hash_dirty = False
        self._hash_last_flush = time.monotonic()
        self._hash_cond = threading.Condition()
        self._hash_heap = []        # (size, rel) waiting for a worker, small files first
        self._hash_queued = set()
        self._hash_inflight = 0
        self._hash_scanning = False
        self._hash_stop = threading.Event()
        self._hash_threads = []
        # resumable uploads (10.6): sessions persisted in .slot-server/parts.json
        self.parts_max_age = parts_max_age
        self.parts_sweep_seconds = parts_sweep_seconds
        self._parts_lock = threading.Lock()
        self._parts = {}            # upload id -> {path, total, offset, started, touched}
        self._parts_busy = set()    # ids with a chunk being received right now
        # a --roms-root on a drive that is not there yet (USB disk unplugged at boot): saves are served
        # anyway, /slot-roms answers 503 and the library starts by itself once the folder appears
        self.roms_missing = False
        self.roms_wait_seconds = roms_wait_seconds
        self._hash_workers_n = hash_workers
        self._spawn(lambda: self.sweep_temps(self.root))
        if self.roms_on:
            # the default <root>/slot-roms may be made later; an explicit folder must be there and be the library
            if not roms_root or (os.path.isdir(self.roms_root) and self._roms_confirm()):
                self._roms_start()
            else:
                self.roms_missing = True
                self._roms_warn(True)
                self._spawn(self._roms_waiter)

    def _roms_start(self):
        hash_workers = self._hash_workers_n
        self._parts_load()
        self.sweep_parts()
        if not _within(self.roms_root, self.root):  # else the walk of the data root has it
            self._spawn(lambda: self.sweep_temps(self.roms_root))
        self._spawn(self._parts_sweeper)
        self._hash_load()
        if hash_workers > 0:
            self._hash_scanning = True
            self._spawn(self._hash_scan)
            for _ in range(hash_workers):
                self._spawn(self._hash_worker)
            self._spawn(self._hash_rescanner)
        self._spawn(self._hash_flusher)

    def _roms_warn(self, force=False):
        """Warn on stderr why the ROM folder is not served, at most every roms_warn_seconds."""
        now = time.monotonic()
        if force or self._roms_warned is None or now - self._roms_warned >= self.roms_warn_seconds:
            self._roms_warned = now
            if not os.path.isdir(self.roms_root):
                line = ("ROM library folder %s is not available (drive missing?): serving saves only; "
                        "the ROM library starts when the folder appears" % self.roms_root)
            else:
                line = "%s (%s); serving saves only" % (self._roms_reason, self.roms_root)
            sys.stderr.write(line + "\n")

    def _root_record_path(self):
        return os.path.join(self.root, SERVER_DIR, ROOT_RECORD_FILE)

    def _sentinel_path(self):
        return os.path.join(self.roms_root, SERVER_DIR, ROOT_ID_FILE)

    def _roms_confirm(self):
        """At start (and while waiting): may this existing explicit ROM folder be served? Writes the sentinel
        pair the first time, for a folder that holds something (or with --roms-init / --roms-adopt)."""
        record = _read_root_id(self._root_record_path())
        sentinel = _read_root_id(self._sentinel_path())
        library = sentinel is not None or _has_library(self.roms_root)
        if record is not None and not (self.roms_adopt and library):
            if sentinel == record:
                return True
            self._roms_reason = ("ROM folder is not the library this server knows (drive or share not mounted?); "
                                 "if you moved the library on purpose, start once with --roms-adopt")
            return False
        if record is None and not (library or self.roms_init):
            self._roms_reason = "ROM folder is empty: put a game in it, or start once with --roms-init"
            return False
        value = sentinel or secrets.token_hex(8)
        try:
            if sentinel != value:
                _write_root_id(self._sentinel_path(), value)
            _write_root_id(self._root_record_path(), value)
        except OSError as e:
            sys.stderr.write("ROM folder sentinel not written (%r): an unmounted drive may not be noticed\n" % (e,))
            return record is None
        self.roms_adopt = False
        self._sentinel = None
        return True

    def _sentinel_ok(self, fresh=False):
        """Read-only check while running; cached for roms_check_seconds unless `fresh` (before a write)."""
        now = time.monotonic()
        hit = self._sentinel
        if not fresh and hit is not None and now - hit[0] < self.roms_check_seconds:
            return hit[1]
        record = _read_root_id(self._root_record_path())
        ok = record is None or _read_root_id(self._sentinel_path()) == record
        self._sentinel = (now, ok)
        return ok

    def roms_lost(self, fresh=False):
        """True while ROM requests must be refused: the folder is not (yet) usable, or an explicitly
        configured --roms-root vanished or lost its sentinel while running (unmounted drive). Nothing may
        be written then."""
        if not self.roms_on:
            return False
        if self.roms_missing:
            return True
        if self.roms_explicit:
            if not os.path.isdir(self.roms_root):
                self._sentinel = None
                self._roms_warn()
                return True
            if not self._sentinel_ok(fresh):
                self._roms_reason = "ROM folder lost its sentinel (drive or share not mounted?)"
                self._roms_warn()
                return True
        return False

    def _roms_waiter(self):
        while not self._hash_stop.wait(max(self.roms_wait_seconds, 0.02)):
            if os.path.isdir(self.roms_root):
                self.roms_root = os.path.realpath(self.roms_root)
                if self._roms_confirm():
                    self._roms_start()
                    self.roms_missing = False
                    sys.stderr.write("ROM library folder %s is available: serving /slot-roms\n" % self.roms_root)
                    return
            self._roms_warn()

    def _spawn(self, fn):
        t = threading.Thread(target=fn, daemon=True)
        t.start()
        self._hash_threads.append(t)

    def server_close(self):
        self._hash_stop.set()
        with self._hash_cond:
            self._hash_cond.notify_all()
        for t in self._hash_threads:
            t.join(timeout=5)
        if self.roms_on and not self.roms_missing:
            self._hash_flush()  # only when something changed: never creates the folder for nothing
        super().server_close()

    # ---- ROM hash cache and background hashing (10.4) ----
    def in_roms(self, fs):
        return self.roms_on and _within(fs, self.roms_root)

    def _rel(self, fs):
        return os.path.relpath(fs, self.roms_root).replace(os.sep, "/")

    def _cache_path(self):
        return os.path.join(self.roms_root, SERVER_DIR, "hash-cache.json")

    def _hash_load(self):
        try:
            with open(self._cache_path(), "r", encoding="utf-8") as fh:
                doc = json.load(fh)
            entries = doc["entries"] if doc.get("version") == 1 else {}
            for rel, v in entries.items():
                if (isinstance(v, list) and len(v) == 3 and isinstance(v[0], int) and isinstance(v[1], int)
                        and isinstance(v[2], str) and v[2].split(":", 1)[0] in ("sha256", "samp1")):
                    self._hash_mem[rel] = (v[0], v[1], v[2])
        except (OSError, ValueError, KeyError, AttributeError):
            self._hash_mem = {}  # missing or corrupt cache: rebuilt by hashing again

    def _hash_flush(self):
        if self.roms_lost(fresh=True):
            return  # never recreate .slot-server on the filesystem under a vanished mount
        with self._hash_lock:
            if not self._hash_dirty:
                return
            snap = {rel: list(v) for rel, v in self._hash_mem.items()}
            self._hash_dirty = False
        path = self._cache_path()
        tmp = path + ".tmp"
        try:
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump({"version": 1, "entries": snap}, fh, separators=(",", ":"))
                fh.flush()
                os.fsync(fh.fileno())
            _replace(tmp, path)
            self._hash_last_flush = time.monotonic()
        except OSError as e:
            with self._hash_lock:
                self._hash_dirty = True
            sys.stderr.write("hash cache not written: %r\n" % (e,))
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)  # our own temp file only

    def _hash_flusher(self):
        while not self._hash_stop.wait(min(0.5, max(self.hash_flush_seconds, 0.01))):
            if self._hash_dirty and time.monotonic() - self._hash_last_flush >= self.hash_flush_seconds:
                self._hash_flush()

    def rom_entry(self, fs, st=None):
        """(size, mtime_ns, hash) of a ROM file, from the cache when its key is current, else hashed now."""
        st = st or os.stat(fs)
        rel = self._rel(fs)
        with self._hash_lock:
            hit = self._hash_mem.get(rel)
        if hit and hit[0] == st.st_size and hit[1] == st.st_mtime_ns:
            return hit
        digest, size, mtime_ns = romsync_common.hash_file(fs)
        ent = (size, mtime_ns, digest)
        with self._hash_lock:
            self._hash_mem[rel] = ent
            self._hash_dirty = True
        return ent

    def rom_hash_lookup(self, fs, st=None):
        """The cached hash of a ROM file, or None while it is not hashed yet (listings report null)."""
        st = st or os.stat(fs)
        with self._hash_lock:
            hit = self._hash_mem.get(self._rel(fs))
        if hit and hit[0] == st.st_size and hit[1] == st.st_mtime_ns:
            return hit[2]
        return None

    def queue_hash(self, rel, size):
        """Hand a ROM to the background hasher (once; smallest files first)."""
        with self._hash_cond:
            if rel not in self._hash_queued:
                self._hash_queued.add(rel)
                heapq.heappush(self._hash_heap, (size, rel))
                self._hash_cond.notify()

    def listing_etag(self, fs, st=None):
        """The getetag of a file inside a folder listing. A ROM that is not hashed yet gets None and is queued,
        so a listing never hashes inside the request. Device status and queue files, and a server with
        --hash-workers 0 (nothing would ever hash them), are hashed on the spot as before."""
        if not self.in_roms(fs) or not self._hash_workers_n:
            return self.etag_for(fs)
        rel = self._rel(fs)
        if rel.split("/", 1)[0].lower() in RESERVED_TOP:
            return self.etag_for(fs)
        st = st or os.stat(fs)
        digest = self.rom_hash_lookup(fs, st)
        if digest is None:
            self.queue_hash(rel, st.st_size)
            return None
        return romsync_common.rom_etag(digest, st.st_size, st.st_mtime_ns)

    def rom_hash_state(self):
        """{"complete": bool, "pending": int}: complete is False while the walk or the queue is running."""
        with self._hash_cond:
            pending = len(self._hash_heap) + self._hash_inflight
            return {"complete": not self._hash_scanning and pending == 0, "pending": pending}

    def _hash_skip_name(self, name):
        return name.startswith(".slot-") or name.startswith(TMP_PREFIX)

    def _hash_scan(self):
        """Walk the roms root once and queue every file whose cached key is stale; then drop dead entries."""
        seen = set()
        ok = True
        try:
            stack = [self.roms_root]
            while stack and not self._hash_stop.is_set():
                d = stack.pop()
                try:
                    it = list(os.scandir(d))
                except OSError:
                    ok = False
                    continue
                for e in it:
                    if self._hash_skip_name(e.name):
                        continue
                    try:
                        if e.is_dir(follow_symlinks=False):
                            if d == self.roms_root and e.name in RESERVED_TOP:
                                continue
                            stack.append(e.path)
                        elif e.is_file(follow_symlinks=False):
                            st = e.stat()
                            rel = self._rel(e.path)
                            seen.add(rel)
                            with self._hash_lock:
                                hit = self._hash_mem.get(rel)
                            if hit and hit[0] == st.st_size and hit[1] == st.st_mtime_ns:
                                continue
                            self.queue_hash(rel, st.st_size)
                    except OSError:
                        ok = False
            # an unmounted drive walks as an empty folder: keep the cache then
            if ok and not self._hash_stop.is_set() and not (self.roms_explicit and not self._sentinel_ok(True)):
                with self._hash_lock:
                    dead = [r for r in self._hash_mem if r not in seen
                            and r.split("/", 1)[0] not in RESERVED_TOP]
                    for r in dead:
                        del self._hash_mem[r]
                    if dead:
                        self._hash_dirty = True
        finally:
            with self._hash_cond:
                self._hash_scanning = False

    def _hash_rescanner(self):
        """Files added after start-up are queued by a periodic walk (and gone ones dropped)."""
        while not self._hash_stop.wait(HASH_RESCAN_SECONDS):
            with self._hash_cond:
                if self._hash_scanning:
                    continue
                self._hash_scanning = True
            self._hash_scan()

    def _hash_worker(self):
        while True:
            with self._hash_cond:
                while not self._hash_heap and not self._hash_stop.is_set():
                    self._hash_cond.wait(0.2)
                if self._hash_stop.is_set():
                    return
                _, rel = heapq.heappop(self._hash_heap)
                self._hash_inflight += 1
            try:
                fs = os.path.join(self.roms_root, *rel.split("/"))
                self.rom_entry(fs)
            except OSError:
                pass  # vanished or unreadable: it is simply not listed with a hash
            finally:
                with self._hash_cond:
                    self._hash_inflight -= 1
                    self._hash_queued.discard(rel)

    # ---- resumable upload sessions and parts folder (10.6) ----
    def _parts_dir(self):
        return os.path.join(self.roms_root, SERVER_DIR, "parts")

    def part_path(self, upload_id):
        return os.path.join(self._parts_dir(), upload_id)

    def part_size(self, upload_id):
        try:
            return os.stat(self.part_path(upload_id)).st_size
        except OSError:
            return 0

    def _parts_json(self):
        return os.path.join(self.roms_root, SERVER_DIR, "parts.json")

    def _parts_load(self):
        try:
            with open(self._parts_json(), "r", encoding="utf-8") as fh:
                doc = json.load(fh)
            sessions = doc["sessions"] if doc.get("version") == 1 else {}
            for uid, v in sessions.items():
                if (UPLOAD_ID_RE.match(uid) and isinstance(v, dict) and isinstance(v.get("path"), str)
                        and isinstance(v.get("total"), int) and isinstance(v.get("offset"), int)
                        and isinstance(v.get("started"), (int, float)) and isinstance(v.get("touched"), (int, float))):
                    self._parts[uid] = {k: v[k] for k in ("path", "total", "offset", "started", "touched")}
                    if isinstance(v.get("hash"), str):
                        self._parts[uid]["hash"] = v["hash"]
        except (OSError, ValueError, KeyError, AttributeError):
            self._parts = {}  # missing or corrupt: unknown parts are swept by age, clients restart from 0
        self._parts_trim()

    def _parts_trim(self):
        """At start (nothing in flight): cut every part file back to the offset parts.json recorded
        (bytes past it may be junk after a crash or power loss mid-chunk), and remove part files that
        have no session (their session was lost: a new upload with that id must start from an empty file)."""
        try:
            names = os.listdir(self._parts_dir())
        except OSError:
            return
        for n in names:
            p = os.path.join(self._parts_dir(), n)
            if not UPLOAD_ID_RE.match(n) or not os.path.isfile(p):
                continue  # not a part file of ours
            sess = self._parts.get(n)
            try:
                if sess is None:
                    os.unlink(p)  # our own part file only
                elif os.path.getsize(p) > sess["offset"]:
                    with open(p, "r+b") as fh:
                        fh.truncate(sess["offset"])
                        fh.flush()
                        os.fsync(fh.fileno())
            except OSError as e:
                sys.stderr.write("part %s not trimmed: %r\n" % (n, e))

    def parts_save(self):
        """Write parts.json atomically (caller holds _parts_lock)."""
        if self.roms_lost(fresh=True):
            return
        path = self._parts_json()
        tmp = path + ".tmp"
        try:
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump({"version": 1, "sessions": self._parts}, fh, separators=(",", ":"))
                fh.flush()
                os.fsync(fh.fileno())
            _replace(tmp, path)
        except OSError as e:
            sys.stderr.write("parts.json not written: %r\n" % (e,))
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)  # our own temp file only

    def drop_session(self, upload_id, remove_part=True):
        with self._parts_lock:
            if self._parts.pop(upload_id, None) is not None:
                self.parts_save()
        if remove_part:
            try:
                os.unlink(self.part_path(upload_id))  # our own part file only
            except OSError:
                pass

    def finish_session(self, uid):
        """Publish a complete upload session (10.6 step 3). Safe to call again after a failure.
        Returns (state, message): 'done', 'exists' (target appeared meanwhile; part kept until it expires),
        'bad' (size or hash wrong; session dropped), 'retry' (could not publish; part and session kept,
        the next HEAD or chunk request tries again), 'busy' or 'gone'."""
        with self._parts_lock:
            sess = self._parts.get(uid)
            if sess is None:
                return "gone", "no such upload"
            if uid in self._parts_busy:
                return "busy", "a chunk of this upload is being received"
            total, want, hashed = sess["total"], sess.get("hash", ""), sess.get("hash_ok", False)
            fs = os.path.join(self.roms_root, *sess["path"].split("/"))
        part = self.part_path(uid)
        if self.part_size(uid) != total:
            self.drop_session(uid)
            return "bad", "assembled size does not match the announced total"
        if want and not hashed:
            try:
                digest, _, _ = romsync_common.hash_file(part)
            except OSError as e:
                sys.stderr.write("upload hash failed: %r\n" % (e,))
                return "retry", "could not read the assembled upload; retry"
            if digest.lower() != want:
                self.drop_session(uid)
                return "bad", "content hash mismatch; upload discarded"
            with self._parts_lock:
                if uid in self._parts:
                    self._parts[uid]["hash_ok"] = True
        try:
            with LOCK:
                if os.path.exists(fs):
                    return "exists", "already exists; ROMs are create-only"
                _replace(part, fs)  # same volume as the destination: atomic
        except OSError as e:
            sys.stderr.write("upload publish failed (will retry): %r\n" % (e,))
            return "retry", "could not publish the upload; retry"
        self.drop_session(uid, remove_part=False)
        return "done", ""

    def sweep_parts(self, now=None):
        """Remove upload sessions untouched for parts_max_age, and orphan part files older than that
        (the server's own files under .slot-server/parts only). Returns the number of items removed."""
        now = time.time() if now is None else now
        removed = 0
        with self._parts_lock:
            dead = [u for u, v in self._parts.items()
                    if now - v["touched"] > self.parts_max_age and u not in self._parts_busy]
            for u in dead:
                del self._parts[u]
                try:
                    os.unlink(self.part_path(u))
                except OSError:
                    pass
                removed += 1
            if dead:
                self.parts_save()
            try:
                names = os.listdir(self._parts_dir())
            except OSError:
                names = []
            for n in names:
                if n in self._parts or n in self._parts_busy or not UPLOAD_ID_RE.match(n):
                    continue
                try:
                    if now - os.stat(os.path.join(self._parts_dir(), n)).st_mtime > self.parts_max_age:
                        os.unlink(os.path.join(self._parts_dir(), n))
                        removed += 1
                except OSError:
                    pass
        return removed

    def sweep_temps(self, top, now=None):
        """At start: remove this server's own `.upload-<16 hex>` temp files under `top` that a kill or a power cut left
        and nothing wrote to for TMP_MAX_AGE. Regular files only, links not followed. Returns the number removed."""
        now = time.time() if now is None else now
        removed = 0
        for dirpath, _dirs, files in os.walk(top):
            if self._hash_stop.is_set():
                break
            for n in files:
                if not TMP_RE.match(n):
                    continue
                fs = os.path.join(dirpath, n)
                try:
                    st = os.lstat(fs)
                    if stat.S_ISREG(st.st_mode) and now - st.st_mtime > TMP_MAX_AGE:
                        os.unlink(fs)
                        removed += 1
                except OSError:
                    pass
        if removed and not self.quiet:
            sys.stderr.write("removed %d upload temp file(s) left by an earlier stop\n" % removed)
        return removed

    def _parts_sweeper(self):
        while not self._hash_stop.wait(max(self.parts_sweep_seconds, 0.05)):
            self.sweep_parts()

    def quota_used(self):
        """Total bytes of regular files under the data root (upload temp files excluded), cached for QUOTA_TTL s."""
        now = time.monotonic()
        with self._quota_lock:
            if self._quota is not None and now - self._quota[0] < QUOTA_TTL:
                return self._quota[1]
        total = 0
        for dirpath, dirnames, filenames in os.walk(self.root):
            if dirpath == self.root and SERVER_DIR in dirnames:
                dirnames.remove(SERVER_DIR)
            if self.roms_on:  # the ROM library is not part of the saves quota (it may be TBs)
                dirnames[:] = [d for d in dirnames if os.path.realpath(os.path.join(dirpath, d)) != self.roms_root]
            for f in filenames:
                if f.startswith(TMP_PREFIX):
                    continue
                try:
                    total += os.stat(os.path.join(dirpath, f)).st_size
                except OSError:
                    pass
        with self._quota_lock:
            self._quota = (now, total)
        return total

    def quota_available(self):
        """Free bytes on the volume that holds the data root (what a new upload can still use)."""
        return shutil.disk_usage(self.root).free

    def roms_free(self):
        """Free bytes on the volume of the ROM library (a hook the tests replace)."""
        return shutil.disk_usage(self.roms_root).free

    def etag_for(self, path):
        st = os.stat(path)
        if self.in_roms(path):  # ROMs: sha256 up to 64 MiB, samp1 + size + mtime above (D1, D2)
            size, mtime_ns, digest = self.rom_entry(path, st)
            return romsync_common.rom_etag(digest, size, mtime_ns)
        key = (st.st_mtime_ns, st.st_size)
        with self._etag_lock:
            hit = self._etags.get(path)
            if hit and hit[0] == key:
                return hit[1]
        h = hashlib.sha256()
        with open(path, "rb") as fh:
            for chunk in iter(lambda: fh.read(1 << 20), b""):
                h.update(chunk)
        etag = '"sha256-%s"' % h.hexdigest()
        with self._etag_lock:
            self._etags[path] = (key, etag)
        return etag


class HttpError(Exception):
    def __init__(self, status, msg="", headers=None):
        super().__init__(msg)
        self.status, self.msg, self.headers = status, msg, headers or {}


def rfc1123(ts):
    return formatdate(ts, usegmt=True)


def parse_etags(value):
    """If-Match / If-None-Match header -> ('*', None) or ('list', set of opaque tags without W/)."""
    value = value.strip()
    if value == "*":
        return "*", None
    tags = set()
    for part in value.split(","):
        part = part.strip()
        if part.startswith("W/"):
            part = part[2:]
        if part:
            tags.add(part)
    return "list", tags


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    # A client that goes quiet mid-body (sleep, Wi-Fi switch, half-open link) must not hold a worker
    # and an upload session forever: the read times out and the finally-blocks release the session.
    timeout = 120
    server_version = "slot-save-server/1"

    # ---- plumbing -------------------------------------------------------------------------
    def log_message(self, fmt, *args):  # never log headers/credentials; method + path + status only
        sys.stderr.write("%s %s\n" % (self.log_date_time_string(), fmt % args))

    def log_request(self, code="-", size="-"):
        if self.server.quiet:
            return
        sys.stderr.write("%s %s %s -> %s\n" % (self.log_date_time_string(), self.command, self.path.split("?")[0], code))

    def _send(self, status, body=b"", headers=None, ctype=None):
        self.send_response(status)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        if ctype:
            self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        if not self._body_consumed:
            self.close_connection = True
            self.send_header("Connection", "close")
        self.end_headers()
        if body and self.command != "HEAD":
            self.wfile.write(body)

    def _authorized(self):
        if self.server.no_auth:
            return True
        h = self.headers.get("Authorization", "")
        if not h.lower().startswith("basic "):
            return False
        try:
            user, _, pw = base64.b64decode(h[6:].strip(), validate=True).decode("utf-8").partition(":")
        except (ValueError, UnicodeDecodeError):
            return False
        want = self.server.users.get(user)
        got = hashlib.sha1(pw.encode("utf-8")).digest()
        # compare against a dummy when the user is unknown so timing does not reveal valid names
        return hmac.compare_digest(want if want is not None else b"\0" * 20, got) and want is not None

    def _resolve(self, raw_path):
        """URL path -> (fs_path, normalised url path). Refuses traversal and odd names."""
        path = raw_path.split("?", 1)[0].split("#", 1)[0]
        if not path.startswith("/"):
            raise HttpError(400, "bad path")
        parts = []
        for seg in path.split("/"):
            if seg == "":
                continue
            seg = unquote(seg)
            if seg in (".", "..") or "/" in seg or "\\" in seg or "\x00" in seg or seg.startswith(TMP_PREFIX) \
                    or any(ord(c) < 32 for c in seg):
                raise HttpError(400 if seg not in (".", "..") else 403, "refused path segment")
            parts.append(seg)
        base = self.server.root
        in_roms = bool(parts) and parts[0].lower() == ROMS_URL[1:]  # NTFS is case-insensitive
        if parts and not in_roms and parts[0].lower().startswith(ROMS_URL[1:]) and ":" in parts[0]:
            # "slot-roms::$INDEX_ALLOCATION" and other NTFS stream names that alias the folder
            raise HttpError(403, "names with a colon are refused")
        if parts and not in_roms and parts[0].rstrip(". ").lower() == ROMS_URL[1:]:
            # "slot-roms." / "slot-roms " is the same folder on NTFS: never a way around the ROM rules
            raise HttpError(403, "names ending in a dot or space are refused")
        if in_roms and any(seg[-1] in ". " for seg in parts):
            # ROM library only: NTFS aliases "a.bin." to "a.bin" (saves keep their 3.0.23 behaviour)
            raise HttpError(403, "names ending in a dot or space are refused")
        if in_roms:
            if not self.server.roms_on:
                raise HttpError(404, "ROM library is switched off (--no-roms)")
            self._roms_available()
            parts[0] = ROMS_URL[1:]  # canonical spelling for every later comparison
            if any(seg.lower().startswith(".slot-") for seg in parts[1:]):
                raise HttpError(403, "reserved name")
            if any(":" in seg for seg in parts[1:]):
                raise HttpError(403, "names with a colon are refused")  # NTFS alternate streams and directory aliases
            if len(parts) > 1 and parts[1].lower() in RESERVED_TOP:
                parts[1] = parts[1].lower()
            base = self.server.roms_root
            fs = os.path.join(base, *parts[1:]) if len(parts) > 1 else base
        else:
            fs = os.path.join(base, *parts) if parts else base
        real = os.path.realpath(fs)
        if not _within(real, base):
            raise HttpError(403, "outside root")
        if not in_roms:
            private = os.path.join(base, SERVER_DIR)
            if (parts and parts[0].rstrip(". ").lower() == SERVER_DIR) or _within(real, private) \
                    or _below(real, base, private):
                raise HttpError(403, "reserved name")
        if not in_roms and self.server.roms_on:
            rr = self.server.roms_root
            # a roms root INSIDE the data root is reachable only through /slot-roms; when the data root
            # lies inside the roms root instead (ROM folder = a drive root such as E:\\), saves are fine
            # The identity walk covers an alias spelling realpath did not expand (NTFS 8.3 "SLOT-R~1").
            if _within(rr, base) and (_within(real, rr) or _below(real, base, rr)):
                raise HttpError(403, "the ROM library is only reachable under /slot-roms")
        return fs, "/" + "/".join(parts)

    def _roms_available(self):
        """503 while the --roms-root folder is missing: unknown, not empty (a device must not act on it)."""
        if self.server.roms_lost():
            raise HttpError(503, "ROM library folder is not available on the server (drive missing or folder empty?)",
                            {"Retry-After": str(max(1, int(self.server.roms_wait_seconds)))})

    @staticmethod
    def _rom_rel(url):
        """Path segments below /slot-roms (a list, maybe empty), or None when `url` is not under it."""
        parts = [p for p in url.split("/") if p]
        if parts and parts[0].lower() == ROMS_URL[1:]:
            return parts[1:]
        return None

    def _rom_write_target(self, rel, what):
        """403 for names clients may never write under /slot-roms; returns the kind of target:
        'status' (_devices/<device>/roms-status.json), 'requests' (_requests/<device>.json) or 'content'."""
        if len(rel) == 1 and rel[0].lower() == ".slotignore":
            raise HttpError(403, "edit .slotignore on the PC")
        if rel and rel[0] in RESERVED_TOP:
            if rel[0] == "_devices" and len(rel) == 3 and DEVICE_RE.match(rel[1]) and rel[2] == "roms-status.json":
                return "status"
            if rel[0] == "_requests" and len(rel) == 2 and rel[1].endswith(".json") \
                    and DEVICE_RE.match(rel[1][:-5] or "!"):
                return "requests"
            if what == "mkcol" and rel[0] == "_devices" and len(rel) == 2 and DEVICE_RE.match(rel[1]):
                return "content"  # a device makes its own folder before writing its status
            if what == "mkcol" and len(rel) == 1:
                return "content"
            raise HttpError(403, "reserved name")
        return "content"

    def _read_body(self, sink=None, cap=None):
        """Read the request body (Content-Length or chunked). Writes to `sink` or returns bytes. 413 over cap.
        `cap` is the per-target limit (10.3); the default is --max-mb (saves)."""
        cap = self.server.max_bytes if cap is None else cap
        total = 0
        out = bytearray()

        def put(chunk):
            nonlocal total
            total += len(chunk)
            if total > cap:
                raise HttpError(413, "body too large")
            if sink is not None:
                sink.write(chunk)
            else:
                out.extend(chunk)

        te = self.headers.get("Transfer-Encoding", "").lower()
        if "chunked" in te:
            while True:
                line = self.rfile.readline(1024).strip()
                try:
                    size = int(line.split(b";")[0], 16)
                except ValueError:
                    raise HttpError(400, "bad chunk")
                if size == 0:
                    while self.rfile.readline(1024).strip():  # trailers
                        pass
                    break
                left = size
                while left:
                    chunk = self.rfile.read(min(left, 1 << 16))
                    if not chunk:
                        raise HttpError(400, "short chunk")
                    put(chunk)
                    left -= len(chunk)
                self.rfile.readline(8)
        else:
            cl = self.headers.get("Content-Length")
            if cl is None:
                if self.command == "PUT":
                    raise HttpError(411, "length required")
                cl = "0"
            try:
                left = int(cl)
            except ValueError:
                raise HttpError(400, "bad length")
            if left < 0:
                raise HttpError(400, "bad length")
            if left > cap:
                raise HttpError(413, "body too large")
            while left:
                chunk = self.rfile.read(min(left, 1 << 16))
                if not chunk:
                    raise HttpError(400, "short body")
                put(chunk)
                left -= len(chunk)
        self._body_consumed = True
        return bytes(out)

    def _dispatch(self):
        self._body_consumed = False
        try:
            if not self._authorized():
                raise HttpError(401, "auth", {"WWW-Authenticate": 'Basic realm="%s", charset="UTF-8"' % REALM})
            if self.command == "DELETE":
                raise HttpError(405, "this server never deletes", {"Allow": ALLOW})
            if self.command == "MOVE":
                raise HttpError(405, "this server never moves or removes anything", {"Allow": ALLOW})
            handler = {
                "OPTIONS": self.h_options, "PROPFIND": self.h_propfind, "GET": self.h_get, "HEAD": self.h_get,
                "PUT": self.h_put, "MKCOL": self.h_mkcol, "COPY": self.h_copy, "POST": self.h_post,
            }.get(self.command)
            if handler is None:
                raise HttpError(405, "method not allowed", {"Allow": ALLOW})
            handler()
        except HttpError as e:
            self._send(e.status, (e.msg + "\n").encode("utf-8") if e.msg else b"", e.headers, "text/plain; charset=utf-8")
        except (ConnectionError, BrokenPipeError):
            self.close_connection = True
        except Exception as e:  # never leak internals
            sys.stderr.write("internal error: %r\n" % (e,))
            self.close_connection = True
            try:
                self._send(500, b"internal error\n", ctype="text/plain; charset=utf-8")
            except Exception:
                pass

    do_OPTIONS = do_PROPFIND = do_GET = do_HEAD = do_PUT = do_MKCOL = do_COPY = do_MOVE = _dispatch
    do_DELETE = do_PROPPATCH = do_LOCK = do_UNLOCK = do_POST = do_PATCH = _dispatch

    # ---- handlers -------------------------------------------------------------------------
    def h_options(self):
        self._read_body()
        self._send(200, headers={"DAV": "1", "Allow": ALLOW, "MS-Author-Via": "DAV"})

    def _prop_entry(self, fs, url, quota=False, exact=False):
        st = os.stat(fs)
        is_dir = os.path.isdir(fs)
        href = quote(url, safe="/")
        if is_dir and not href.endswith("/"):
            href += "/"
        props = ["<D:getlastmodified>%s</D:getlastmodified>" % rfc1123(st.st_mtime)]
        if is_dir:
            props.append("<D:resourcetype><D:collection/></D:resourcetype>")
            if quota:  # RFC 4331
                props.append("<D:quota-used-bytes>%d</D:quota-used-bytes>" % self.server.quota_used())
                props.append("<D:quota-available-bytes>%d</D:quota-available-bytes>" % self.server.quota_available())
        else:
            props.append("<D:resourcetype/>")
            props.append("<D:getcontentlength>%d</D:getcontentlength>" % st.st_size)
            etag = self.server.etag_for(fs) if exact else self.server.listing_etag(fs, st)
            if etag is not None:
                props.append("<D:getetag>%s</D:getetag>" % escape(etag))
        return ("<D:response><D:href>%s</D:href><D:propstat><D:prop>%s</D:prop>"
                "<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>") % (escape(href), "".join(props))

    def h_propfind(self):
        body = self._read_body()  # body (allprop/prop) is otherwise ignored: the fixed property set is always returned
        fs, url = self._resolve(self.path)
        depth = self.headers.get("Depth", "infinity").strip().lower()
        infinity = depth == "infinity" and self.server.in_roms(fs)  # 10.7.1: only under /slot-roms
        if depth not in ("0", "1") and not infinity:
            raise HttpError(403, "Depth must be 0 or 1")
        if not os.path.exists(fs):
            raise HttpError(404, "not found")
        # RFC 4331 quota properties, on the root collection when the request names them, and always on
        # Depth 0 of slot-saves/ (a client that sends no body, or rclone-style probing, still gets them).
        quota = os.path.isdir(fs) and (b"quota-" in body or (depth == "0" and url == "/slot-saves"))
        out = [self._prop_entry(fs, url, quota and url in QUOTA_URLS, exact=True)]
        if depth == "1" and os.path.isdir(fs):
            names = os.listdir(fs)
            if url == "/" and self.server.roms_on and "slot-roms" not in names:
                names.append("slot-roms")  # a --roms-root elsewhere still shows up beside slot-saves
            for name in sorted(names):
                if name.startswith(TMP_PREFIX) or (url == "/" and name == SERVER_DIR):
                    continue
                if self.server.in_roms(fs) and name.startswith(".slot-"):
                    continue  # server-private state
                child = os.path.join(fs, name)
                try:
                    if url == "/" and name == "slot-roms":
                        child = self.server.roms_root
                    out.append(self._prop_entry(child, url.rstrip("/") + "/" + name))
                except OSError:
                    continue
        if infinity and os.path.isdir(fs):
            try:
                kids = romsync_common.walk_infinity(self.server, fs)
            except OverflowError:
                raise HttpError(403, "too many entries; use /roms/index.json")
            except OSError:
                raise HttpError(503, "a folder could not be read; listing would be incomplete")
            for child, rel in kids:
                try:
                    out.append(self._prop_entry(child, url.rstrip("/") + "/" + rel))
                except OSError:
                    continue
        xml = '<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">%s</D:multistatus>' % "".join(out)
        self._send(207, xml.encode("utf-8"), ctype='application/xml; charset="utf-8"')

    def h_get(self):
        self._read_body()
        if self.server.roms_on and self.path.split("?", 1)[0] == "/roms/index.json":
            self._roms_available()
            return self._roms_index()
        if self.server.roms_on and self.path.split("?", 1)[0] in ("/roms", "/roms/"):
            self._roms_available()
            return self._roms_page()
        fs, url = self._resolve(self.path)
        if self.command == "HEAD" and self.headers.get("Slot-Upload-Id") is not None \
                and self._rom_rel(url) is not None:
            self._upload_head(fs, url)
            return
        if not os.path.exists(fs):
            raise HttpError(404, "not found")
        if os.path.isdir(fs):
            raise HttpError(405, "is a collection", {"Allow": ALLOW})
        etag = self.server.etag_for(fs)
        st = os.stat(fs)
        hdrs = {"ETag": etag, "Last-Modified": rfc1123(st.st_mtime), "Accept-Ranges": "bytes"}
        inm = self.headers.get("If-None-Match")
        if inm:
            kind, tags = parse_etags(inm)
            if kind == "*" or etag in tags:
                self._send(304, headers=hdrs)
                return
        first, last = 0, st.st_size - 1
        status = 200
        rng = self._range_for(st.st_size, etag, hdrs["Last-Modified"])
        if rng == "unsatisfiable":
            raise HttpError(416, "range not satisfiable", {"Content-Range": "bytes */%d" % st.st_size})
        if rng is not None:
            first, last = rng
            status = 206
            hdrs["Content-Range"] = "bytes %d-%d/%d" % (first, last, st.st_size)
        length = last - first + 1 if st.st_size else 0
        self.send_response(status)
        for k, v in hdrs.items():
            self.send_header(k, v)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(length))
        self.end_headers()
        if self.command != "HEAD" and length:
            with open(fs, "rb") as fh:
                fh.seek(first)
                left = length
                while left > 0:  # 64 KiB at a time, never the whole file in memory
                    chunk = fh.read(min(1 << 16, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)

    def _range_for(self, size, etag, last_modified):
        """Range / If-Range (10.5). None -> send the whole file (no Range, a multi-range or malformed
        header, or an If-Range that does not match); "unsatisfiable" -> 416; else (first, last)."""
        value = self.headers.get("Range")
        if not value:
            return None
        ir = self.headers.get("If-Range")
        if ir is not None:
            ir = ir.strip()
            if ir != etag and ir != last_modified:  # strong ETag compare (a W/ tag never matches) or exact date
                return None
        m = re.match(r"^\s*bytes\s*=\s*(\d*)\s*-\s*(\d*)\s*$", value, re.I)
        if not m or (m.group(1) == "" and m.group(2) == ""):
            return None  # one range only; a list (comma) or anything odd gets the whole file (RFC 9110 14.2)
        a, b = m.group(1), m.group(2)
        if a == "":  # suffix: the last n bytes
            n = int(b)
            if n == 0 or size == 0:
                return "unsatisfiable"
            return max(0, size - n), size - 1
        first = int(a)
        if b != "" and int(b) < first:
            return None  # first > last is invalid syntax: ignore the header
        if first >= size:
            return "unsatisfiable"
        last = size - 1 if b == "" else min(int(b), size - 1)
        return first, last

    def _check_preconditions(self, fs):
        """If-Match / If-None-Match against the current state of `fs` (caller holds LOCK). Raises 412."""
        exists = os.path.isfile(fs)
        cur = self.server.etag_for(fs) if exists else None
        im = self.headers.get("If-Match")
        if im is not None:
            kind, tags = parse_etags(im)
            if not exists or (kind == "list" and cur not in tags):
                raise HttpError(412, "If-Match failed")
        inm = self.headers.get("If-None-Match")
        if inm is not None:
            kind, tags = parse_etags(inm)
            if exists and (kind == "*" or cur in tags):
                raise HttpError(412, "If-None-Match failed")

    def _needs_precondition(self, fs, url):
        """True for a file under slot-saves/ (however the folder is spelled), except slot-saves/_devices/."""
        parts = [p for p in url.split("/") if p]
        saves = os.path.realpath(os.path.join(self.server.root, "slot-saves"))
        real = os.path.realpath(fs)
        if _within(real, saves):
            parts = ["slot-saves"] + os.path.relpath(real, saves).split(os.sep)
        elif not (parts and parts[0].rstrip(". ").lower() == "slot-saves") \
                and not _below(real, self.server.root, saves):
            return False
        return not (len(parts) > 2 and parts[1].lower() == "_devices")

    def h_put(self):
        fs, url = self._resolve(self.path)
        if url == "/":
            raise HttpError(405, "cannot PUT the root", {"Allow": ALLOW})
        rel = self._rom_rel(url)
        cap = None          # default: --max-mb
        create_only = False
        if rel is None and not self.server.allow_unconditional_saves and self._needs_precondition(fs, url):
            # a save is only ever created (If-None-Match: *) or replaced knowingly (If-Match)
            inm = self.headers.get("If-None-Match")
            if self.headers.get("If-Match") is None and (inm is None or parse_etags(inm)[0] != "*"):
                raise HttpError(428, "send If-Match or If-None-Match: * (saves are never replaced blindly)")
        if rel is not None:
            if not rel:
                raise HttpError(405, "is a collection", {"Allow": ALLOW})
            kind = self._rom_write_target(rel, "put")
            if kind == "status":
                cap = STATUS_MAX_BYTES
            elif kind == "requests":
                self._requests_put(fs)  # 10.8: the device clears its own entries
                return
            else:
                # ROM content is create-only: the PC is the master (A1, 10.2)
                inm = self.headers.get("If-None-Match")
                if inm is None or parse_etags(inm)[0] != "*":
                    raise HttpError(428, "ROMs are create-only; the PC is the master (send If-None-Match: *)")
                create_only = True
                cap = min(self.server.chunk_max_bytes, self.server.roms_max_bytes)
                if self.headers.get("Slot-Upload-Id") is not None or self.headers.get("Content-Range") is not None:
                    self._resumable_put(fs, rel)  # 10.6
                    return
        parent = os.path.dirname(fs)
        if not os.path.isdir(parent):
            if rel is not None and len(rel) >= 2 and rel[0] not in RESERVED_TOP:
                os.makedirs(parent, exist_ok=True)  # a new system folder: the first upload creates it
            else:
                raise HttpError(409, "parent collection missing")
        if os.path.isdir(fs):
            raise HttpError(405, "is a collection", {"Allow": ALLOW})
        if create_only:
            if os.path.exists(fs):  # cheap early check: do not make the client upload for nothing
                raise HttpError(412, "already exists; ROMs are create-only")
            cl = self.headers.get("Content-Length")
            if cl is not None and cl.isdigit():
                n = int(cl)
                if n > cap:
                    raise HttpError(413, "body too large")
                if self.server.roms_free() < n + self.server.roms_margin:
                    raise HttpError(507, "not enough free disk space")
        tmp = os.path.join(parent, TMP_PREFIX + secrets.token_hex(8))
        try:
            with open(tmp, "wb") as sink:
                self._read_body(sink, cap)
                sink.flush()
                os.fsync(sink.fileno())  # durable before it becomes visible (a crash never leaves an empty save)
            with LOCK:
                self._check_preconditions(fs)
                existed = os.path.isfile(fs)
                _replace(tmp, fs)
            etag = self.server.etag_for(fs)
            self._send(204 if existed else 201, headers={"ETag": etag})
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)  # our own temp file only

    # ---- resumable PUT (10.6) ----
    def _upload_id(self):
        uid = (self.headers.get("Slot-Upload-Id") or "").strip()
        if not UPLOAD_ID_RE.match(uid):
            raise HttpError(400, "Slot-Upload-Id must be 16 to 64 characters of A-Z a-z 0-9 _ -")
        return uid

    def _expires(self, touched):
        return rfc1123(touched + self.server.parts_max_age)

    def _upload_head(self, fs, url):
        """HEAD with Slot-Upload-Id: how many bytes of this upload the server holds (10.6 step 1)."""
        uid = self._upload_id()
        rel = "/".join(self._rom_rel(url)).lower()
        if os.path.exists(fs):
            raise HttpError(412, "already exists; nothing to resume")
        with self.server._parts_lock:
            sess = self.server._parts.get(uid)
            if sess is not None and sess["path"].lower() != rel:
                raise HttpError(409, "upload id belongs to another file")
            touched = sess["touched"] if sess is not None else time.time()
        held = self.server.part_size(uid) if sess is not None else 0
        if sess is not None and held == sess["total"]:
            # a complete session whose publish failed earlier: retry it now (never leave it wedged)
            state, msg = self.server.finish_session(uid)
            if state == "done":
                self._send(201, headers={"ETag": self.server.etag_for(fs), "Slot-Upload-Offset": str(held)})
                return
            if state == "exists":
                raise HttpError(412, msg)
            if state == "bad":
                held = 0
        self._send(200, headers={"Slot-Upload-Offset": str(held), "Slot-Upload-Expires": self._expires(touched)})

    def _resumable_put(self, fs, rel):
        """One chunk of a resumable create-only upload (10.6 steps 2 and 3). The caller already checked
        the target is ROM content and that If-None-Match: * is present."""
        srv = self.server
        uid = self._upload_id()
        crh = self.headers.get("Content-Range") or ""
        mz = FINISH_RANGE_RE.match(crh)
        if mz:  # zero-length final PUT "bytes */total": only (re)tries the publish of a complete session
            self._finish_only(uid, fs, rel, int(mz.group(1)))
            return
        m = CONTENT_RANGE_RE.match(crh)
        if not m:
            raise HttpError(400, "Content-Range: bytes first-last/total required with Slot-Upload-Id")
        first, last, total = int(m.group(1)), int(m.group(2)), int(m.group(3))
        if first > last or last >= total:
            raise HttpError(400, "bad Content-Range")
        n = last - first + 1
        if total > srv.roms_max_bytes:
            raise HttpError(413, "file larger than --roms-max-gb")
        if n > srv.chunk_max_bytes:
            raise HttpError(413, "chunk larger than --chunk-max-mb")
        cl = self.headers.get("Content-Length")
        if cl is not None and (not cl.isdigit() or int(cl) != n):
            raise HttpError(400, "Content-Length does not match Content-Range")
        if not os.path.isdir(os.path.dirname(fs)):
            if rel is not None and len(rel) >= 2 and rel[0] not in RESERVED_TOP:
                os.makedirs(os.path.dirname(fs), exist_ok=True)  # a new system folder: the first upload creates it
            else:
                raise HttpError(409, "parent collection missing")
        if os.path.isdir(fs):
            raise HttpError(405, "is a collection", {"Allow": ALLOW})
        if os.path.exists(fs):
            raise HttpError(412, "already exists; ROMs are create-only")
        rel_s = "/".join(rel)
        now = time.time()
        stale = []
        with srv._parts_lock:
            sess = srv._parts.get(uid)
            if sess is not None:
                if sess["path"].lower() != rel_s.lower() or sess["total"] != total:
                    raise HttpError(409, "upload id belongs to another file or size")
            else:
                stale = [u for u, o in srv._parts.items() if o["path"].lower() == rel_s.lower()]
        if sess is None and stale:
            # a finished-but-unpublished session of this path must not block a new id forever
            for u in stale:
                if srv.part_size(u) == srv._parts.get(u, {}).get("total", -1):
                    srv.finish_session(u)
                    with srv._parts_lock:
                        still = u in srv._parts
                    if still and not os.path.exists(fs):
                        srv.drop_session(u)  # could not publish: the new upload replaces it
            if os.path.exists(fs):
                raise HttpError(412, "already exists; ROMs are create-only")
            # a cancelled or abandoned upload of this path (idle, no chunk in flight) must not block a new id
            for u in stale:
                with srv._parts_lock:  # check and remove in one step: a chunk cannot start in between
                    o = srv._parts.get(u)
                    idle = o is not None and u not in srv._parts_busy and now - o["touched"] > STALE_UPLOAD_SECONDS
                    if idle:
                        srv._parts.pop(u, None)
                        srv.parts_save()
                if idle:
                    srv.drop_session(u)  # the session is already gone: this only removes the part file
            with srv._parts_lock:
                if any(o["path"].lower() == rel_s.lower() for o in srv._parts.values()):
                    raise HttpError(409, "another upload of this path is in progress")
        with srv._parts_lock:
            sess = srv._parts.get(uid)
            held = srv.part_size(uid) if sess is not None else 0
            if sess is not None and held == sess["total"] and uid not in srv._parts_busy:
                complete = True
            else:
                complete = False
        if complete:
            self._finish_upload(uid, fs, total)  # the final chunk was already received: retry the publish
            return
        with srv._parts_lock:
            sess = srv._parts.get(uid)
            held = srv.part_size(uid) if sess is not None else 0
            hdrs = {"Slot-Upload-Offset": str(held)}
            if uid in srv._parts_busy:
                raise HttpError(409, "a chunk of this upload is being received", hdrs)
            if first != held:
                raise HttpError(409, "offset mismatch; continue at Slot-Upload-Offset", hdrs)
            if sess is None:
                if srv.roms_free() < total + srv.roms_margin:
                    raise HttpError(507, "not enough free disk space")
                sess = srv._parts[uid] = {"path": rel_s, "total": total, "offset": 0, "started": now, "touched": now}
            srv._parts_busy.add(uid)
        part = srv.part_path(uid)
        try:
            os.makedirs(os.path.dirname(part), exist_ok=True)
            try:
                # never append blindly: a part left behind by a lost session (server killed before
                # parts.json was written) must not end up in front of this upload's bytes
                with open(part, "r+b" if os.path.exists(part) else "wb") as sink:
                    sink.truncate(held)
                    sink.seek(held)
                    try:
                        got = self._read_chunk(sink, n)
                        sink.flush()
                        os.fsync(sink.fileno())
                    except HttpError:
                        sink.truncate(held)  # nothing of a refused chunk stays
                        raise
                if got != n:
                    with open(part, "ab") as sink:
                        sink.truncate(held)
                    raise HttpError(400, "body length does not match Content-Range")
            except HttpError:
                if held == 0:
                    srv.drop_session(uid)
                raise
            with srv._parts_lock:
                sess["offset"] = last + 1
                sess["touched"] = time.time()
                if last + 1 == total:
                    sess["hash"] = (self.headers.get("Slot-Content-Hash") or "").strip().lower()
                    sess.pop("hash_ok", None)
                srv.parts_save()
                touched = sess["touched"]
        finally:
            with srv._parts_lock:
                srv._parts_busy.discard(uid)
        if last + 1 < total:
            self._send(202, headers={"Slot-Upload-Offset": str(last + 1), "Slot-Upload-Expires": self._expires(touched)})
            return
        self._finish_upload(uid, fs, total)

    def _finish_only(self, uid, fs, rel, total):
        """Zero-length final PUT (Content-Range: bytes */total): retry the publish of a complete session."""
        cl = self.headers.get("Content-Length")
        if (cl is not None and cl != "0") or self.headers.get("Transfer-Encoding"):
            raise HttpError(400, "a bytes */total request has no body")
        rel_s = "/".join(rel).lower()
        if os.path.exists(fs):
            raise HttpError(412, "already exists; ROMs are create-only")
        with self.server._parts_lock:
            sess = self.server._parts.get(uid)
            if sess is None or sess["path"].lower() != rel_s or sess["total"] != total:
                raise HttpError(409, "no such upload for this file and size", {"Slot-Upload-Offset": "0"})
        held = self.server.part_size(uid)
        if held != total:
            raise HttpError(409, "upload is not complete", {"Slot-Upload-Offset": str(held)})
        self._finish_upload(uid, fs, total)

    def _read_chunk(self, sink, expect):
        """Stream the request body into `sink`; returns the byte count. 413 if it exceeds `expect`."""
        before = sink.tell()
        self._read_body(sink, expect)
        return sink.tell() - before

    def _finish_upload(self, uid, fs, total):
        """The chunk with last + 1 == total arrived (or a retry): verify, then atomically publish (10.6 step 3)."""
        srv = self.server
        state, msg = srv.finish_session(uid)
        if state == "done":
            self._send(201, headers={"ETag": srv.etag_for(fs), "Slot-Upload-Offset": str(total)})
        elif state == "exists":
            raise HttpError(412, msg)
        elif state == "bad":
            raise HttpError(422, msg)
        elif state == "busy":
            raise HttpError(409, msg, {"Slot-Upload-Offset": str(total)})
        else:  # retry / gone: the session stays complete; HEAD or any chunk request tries again
            raise HttpError(500, msg + " (HEAD this upload or resend the final request)",
                            {"Slot-Upload-Offset": str(total)})

    def h_mkcol(self):
        body = self._read_body()
        if body:
            raise HttpError(415, "MKCOL body not supported")
        fs, url = self._resolve(self.path)
        rel = self._rom_rel(url)
        if rel:
            self._rom_write_target(rel, "mkcol")
        with LOCK:
            if os.path.exists(fs):
                raise HttpError(405, "already exists", {"Allow": ALLOW})
            if not os.path.isdir(os.path.dirname(fs)):
                raise HttpError(409, "parent collection missing")
            os.mkdir(fs)
        self._send(201)

    def h_copy(self):
        """COPY a file to a NEW name (how the client keeps a replaced save in _versions/).

        An existing destination is refused with 412 whatever Overwrite says: a COPY must never replace
        a file, because that would destroy a save without a copy in _versions/ (review finding M6).
        """
        self._read_body()
        src, surl = self._resolve(self.path)
        dest_hdr = self.headers.get("Destination")
        if not dest_hdr:
            raise HttpError(400, "Destination required")
        dpath = urlsplit(dest_hdr).path or dest_hdr
        dst, durl = self._resolve(dpath)
        if durl == "/" or surl == "/":
            raise HttpError(403, "root")
        if surl == durl:
            raise HttpError(403, "source equals destination")
        if durl.startswith(surl + "/"):
            raise HttpError(403, "destination inside source")
        srel, drel = self._rom_rel(surl), self._rom_rel(durl)
        if srel is not None or drel is not None:
            raise HttpError(405, "COPY is not available under slot-roms")  # ROM Sync never copies on the server
        if (srel is None) != (drel is None):
            raise HttpError(403, "COPY between slot-saves and slot-roms is not allowed")
        if drel is not None:
            if not drel:
                raise HttpError(403, "root")
            if self._rom_write_target(drel, "copy") != "content":
                raise HttpError(403, "reserved name")
        with LOCK:
            if not os.path.exists(src):
                raise HttpError(404, "source not found")
            if not os.path.isdir(os.path.dirname(dst)):
                raise HttpError(409, "destination parent missing")
            if os.path.exists(dst):
                raise HttpError(412, "destination exists; COPY never overwrites")
            tmp = os.path.join(os.path.dirname(dst), TMP_PREFIX + secrets.token_hex(8))
            try:
                if os.path.isdir(src):
                    shutil.copytree(src, dst)
                else:
                    shutil.copyfile(src, tmp)
                    _fsync_path(tmp)
                    _replace(tmp, dst)  # dst did not exist (checked under LOCK): nothing is replaced
            finally:
                if os.path.exists(tmp):
                    os.unlink(tmp)
        self._send(201)


def _roms_index(self):
    """GET /roms/index.json (10.7.2): the listing is built in romsync_common; ETag + 304 handled here."""
    status, hdrs, body, ctype = romsync_common.index_response(
        self.server, self.path.split("?", 1)[1] if "?" in self.path else "")
    if status == 200:
        kind, tags = parse_etags(self.headers.get("If-None-Match") or "")
        if kind == "*" or hdrs["ETag"] in tags:
            return self._send(304, headers=hdrs)
    self._send(status, body, hdrs, ctype)


Handler._roms_index = _roms_index


# ---- request queue (10.8) and read-only HTML page (10.10) ---------------------------------------
def _auth_user(self):
    """The Basic-auth user name of this (already authorised) request; 'anonymous' with --no-auth."""
    h = self.headers.get("Authorization", "")
    try:
        return base64.b64decode(h[6:].strip(), validate=True).decode("utf-8").partition(":")[0] or "anonymous"
    except (ValueError, UnicodeDecodeError):
        return "anonymous"


def _queue_etag(raw):
    return '"sha256-%s"' % hashlib.sha256(raw).hexdigest()


def _queue_read(fs):
    """-> (raw bytes, parsed dict) of an existing queue file; (None, None) when it does not exist."""
    try:
        with open(fs, "rb") as fh:
            raw = fh.read(REQUESTS_FILE_MAX + 1)
    except FileNotFoundError:
        return None, None
    try:
        doc = json.loads(raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise HttpError(500, "the queue file is not valid JSON; fix or remove it on the PC")
    if not isinstance(doc, dict) or not isinstance(doc.get("requests"), list):
        raise HttpError(500, "the queue file has no requests list; fix or remove it on the PC")
    return raw, doc


def _fsync_path(path):
    """flush a just-written file to disk before os.replace publishes it"""
    with open(path, "rb+") as fh:
        os.fsync(fh.fileno())


def _queue_write(fs, doc):
    """Atomic write (temp + os.replace in the same folder); returns the new bytes."""
    raw = json.dumps(doc, ensure_ascii=False, indent=1).encode("utf-8") + b"\n"
    tmp = os.path.join(os.path.dirname(fs), TMP_PREFIX + secrets.token_hex(8))
    try:
        with open(tmp, "wb") as fh:
            fh.write(raw)
            fh.flush()
            os.fsync(fh.fileno())
        _replace(tmp, fs)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)  # our own temp file only
    return raw


def _clean_request(obj, default_from):
    """Validate one POSTed request object (10.8) -> the stored fields (without id and at)."""
    if not isinstance(obj, dict):
        raise HttpError(400, "the body must be one JSON object")
    op = obj.get("op")
    if op not in REQUEST_OPS:
        raise HttpError(400, "unknown op (use get, missing, sync or report)")
    args = obj.get("args", {})
    if not isinstance(args, dict):
        raise HttpError(400, "args must be an object")
    if op == "get":
        q = args.get("query")
        if not isinstance(q, str) or not q.strip() or len(q) > 500:
            raise HttpError(400, "get needs args.query (1 to 500 characters)")
        if not isinstance(args.get("all", False), bool):
            raise HttpError(400, "args.all must be true or false")
        clean = {"query": q, "all": bool(args.get("all", False))}
    elif op == "sync":
        sysname = args.get("system")
        if not isinstance(sysname, str) or not sysname.strip() or len(sysname) > 200:
            raise HttpError(400, "sync needs args.system")
        clean = {"system": sysname}
    elif op == "report":  # status and, unless args.logs is false, the Debug Log
        if not isinstance(args.get("logs", True), bool):
            raise HttpError(400, "args.logs must be true or false")
        clean = {"logs": args.get("logs", True)}
    else:
        sysname = args.get("system")
        if sysname is not None and (not isinstance(sysname, str) or len(sysname) > 200):
            raise HttpError(400, "args.system must be a string or null")
        clean = {"system": sysname if sysname else None}
    for key in ("yes", "dry_run"):
        if not isinstance(obj.get(key, False), bool):
            raise HttpError(400, "%s must be true or false" % key)
    frm = obj.get("from", default_from)
    note = obj.get("note", "")
    if not isinstance(frm, str) or not isinstance(note, str) or len(frm) > 100 or len(note) > 500:
        raise HttpError(400, "from and note must be short strings")
    return {"op": op, "args": clean, "yes": bool(obj.get("yes", False)), "dry_run": bool(obj.get("dry_run", False)),
            "from": frm or default_from, "note": note}


def h_post(self):
    """POST /slot-roms/_requests/<device>.json appends one request (10.8). Every other POST is 405."""
    fs, url = self._resolve(self.path)
    rel = self._rom_rel(url) if self.server.roms_on else None
    kind = None
    if rel is not None and rel and rel[0] == "_requests":
        try:
            kind = self._rom_write_target(rel, "post")
        except HttpError:
            kind = None
    if kind != "requests":
        raise HttpError(405, "method not allowed", {"Allow": ALLOW})
    if not (self.headers.get("Content-Type") or "").lower().startswith("application/json"):
        raise HttpError(415, "send application/json")  # a browser form cannot: no cross-site request forgery
    body = self._read_body(cap=REQUEST_BODY_MAX)
    try:
        obj = json.loads(body.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise HttpError(400, "the body is not valid JSON")
    entry = _clean_request(obj, self._auth_user())
    device = rel[1][:-5]
    with LOCK:
        raw, doc = _queue_read(fs)
        if doc is None:
            doc = {"version": 1, "device": device, "requests": []}
        if len(doc["requests"]) >= REQUESTS_MAX:
            raise HttpError(507, "the queue already holds %d requests" % REQUESTS_MAX)
        now = time.time()
        rid = "r-%s-%s" % (time.strftime("%Y%m%dT%H%M%SZ", time.gmtime(now)), secrets.token_hex(2))
        item = {"id": rid, "op": entry["op"], "args": entry["args"], "yes": entry["yes"],
                "dry_run": entry["dry_run"], "from": entry["from"],
                "at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now)), "note": entry["note"]}
        doc["requests"].append(item)
        os.makedirs(os.path.dirname(fs), exist_ok=True)
        new_raw = _queue_write(fs, doc)
    out = json.dumps({"id": rid}).encode("utf-8")
    self._send(201, out, {"ETag": _queue_etag(new_raw)}, "application/json; charset=utf-8")


def _requests_put(self, fs):
    """PUT /slot-roms/_requests/<device>.json: the device clears entries; it may only remove (10.8)."""
    im = self.headers.get("If-Match")
    if im is None:
        raise HttpError(428, "send If-Match with the queue's ETag")
    body = self._read_body(cap=REQUESTS_FILE_MAX)
    try:
        new = json.loads(body.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise HttpError(400, "the body is not valid JSON")
    with LOCK:
        raw, old = _queue_read(fs)
        if raw is None:
            raise HttpError(412, "there is no queue to change")
        kind, tags = parse_etags(im)
        if not (kind == "*" or _queue_etag(raw) in tags):
            raise HttpError(412, "stale ETag; read the queue again", {"ETag": _queue_etag(raw)})
        ok = isinstance(new, dict) and isinstance(new.get("requests"), list)
        if ok:
            for key in set(old) | set(new):
                if key != "requests" and old.get(key) != new.get(key):
                    ok = False
        if ok:  # the new list must be the old list with some entries removed: same order, unchanged
            i = 0
            for item in new["requests"]:
                while i < len(old["requests"]) and old["requests"][i] != item:
                    i += 1
                if i == len(old["requests"]):
                    ok = False
                    break
                i += 1
        if not ok:
            raise HttpError(409, "the queue may only lose entries")
        new_raw = _queue_write(fs, new)
    self._send(204, headers={"ETag": _queue_etag(new_raw)})


Handler._auth_user = _auth_user
Handler.h_post = h_post
Handler._requests_put = _requests_put


_PAGE_CSS = """body{font:14px/1.45 system-ui,sans-serif;margin:0;padding:1rem 1.5rem;background:#fafafa;color:#222}
h1{font-size:1.4rem;margin:.2rem 0}h2{font-size:1.1rem;margin:1.4rem 0 .4rem;border-bottom:1px solid #ccc}
details{margin:.15rem 0}summary{cursor:pointer}ul{margin:.2rem 0 .4rem 1.2rem;padding:0}
.meta,.ign{color:#777}.ign a{color:#777}table{border-collapse:collapse}td,th{border:1px solid #ccc;padding:.2rem .5rem;text-align:left}
pre{background:#eee;padding:.5rem;overflow:auto}input[type=search]{padding:.3rem;width:20rem;max-width:90%}
@media(prefers-color-scheme:dark){body{background:#181818;color:#ddd}h2,td,th{border-color:#444}pre{background:#262626}a{color:#8ab4ff}}"""

_PAGE_JS = """(function(){var box=document.getElementById('q');if(!box)return;
var rows=document.querySelectorAll('details.unit');var secs=document.querySelectorAll('section.sys');
function run(){var t=box.value.toLowerCase().trim();
for(var i=0;i<rows.length;i++){rows[i].hidden=t!==''&&rows[i].getAttribute('data-q').indexOf(t)<0;}
for(var j=0;j<secs.length;j++){var any=false,r=secs[j].querySelectorAll('details.unit');
for(var k=0;k<r.length;k++){if(!r[k].hidden){any=true;break;}}secs[j].hidden=!any&&t!=='';}}
box.addEventListener('input',run);run();
function go(){var u=[],t=box.value.trim(),f=document.getElementById('sf');
if(t)u.push('q='+encodeURIComponent(t));
if(f&&f.getAttribute('data-system'))u.push('system='+encodeURIComponent(f.getAttribute('data-system')));
if(f&&f.getAttribute('data-ignored')==='1')u.push('ignored=1');
location.href='/roms/'+(u.length?'?'+u.join('&'):'');}
box.addEventListener('keydown',function(e){if(e.key==='Enter'){e.preventDefault();go();}});
var b=document.getElementById('go');if(b)b.addEventListener('click',go);})();"""


def _human_bytes(n):
    n = float(n)
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if n < 1024 or unit == "TiB":
            return ("%d %s" % (n, unit)) if unit == "B" else ("%.1f %s" % (n, unit))
        n /= 1024.0


def _e(v):
    return html.escape(str(v), quote=True)


def _read_json_file(path):
    try:
        if os.path.getsize(path) > REQUESTS_FILE_MAX:
            return None
        with open(path, "rb") as fh:
            return json.loads(fh.read().decode("utf-8"))
    except (OSError, ValueError, UnicodeDecodeError):
        return None


def _devices_html(roms_root):
    """The Devices table (state from _devices/*/roms-status.json) and each device's queued requests."""
    names = set()
    for sub, suffix in (("_devices", ""), ("_requests", ".json")):
        try:
            for n in os.listdir(os.path.join(roms_root, sub)):
                n = n[:-len(suffix)] if suffix and n.endswith(suffix) else n
                if DEVICE_RE.match(n):
                    names.add(n)
        except OSError:
            pass
    if not names:
        return "<p class=meta>No device has reported yet.</p>"
    rows = []
    for dev in sorted(names, key=str.lower):
        st = _read_json_file(os.path.join(roms_root, "_devices", dev, "roms-status.json"))
        st = st if isinstance(st, dict) else {}
        q = _read_json_file(os.path.join(roms_root, "_requests", dev + ".json"))
        reqs = q.get("requests") if isinstance(q, dict) and isinstance(q.get("requests"), list) else []
        cur = st.get("current") if isinstance(st.get("current"), dict) else None
        cur_txt = ""
        if cur:
            done, total = cur.get("bytes_done"), cur.get("bytes_total")
            pct = ""
            if isinstance(done, (int, float)) and isinstance(total, (int, float)) and total > 0:
                pct = " (%d%%)" % max(0, min(100, int(done * 100 / total)))
            cur_txt = "%s%s" % (cur.get("path", ""), pct)
        state = st.get("state", "")
        if st.get("reason"):
            state = "%s: %s" % (state, st.get("reason"))
        queued = st.get("queued") if isinstance(st.get("queued"), list) else []
        pending = []
        for r in reqs:
            if isinstance(r, dict):
                a = r.get("args") if isinstance(r.get("args"), dict) else {}
                pending.append("%s %s%s" % (r.get("op", "?"), a.get("query") or a.get("system") or "",
                                            " (yes)" if r.get("yes") else ""))
        rows.append("<tr><td>%s</td><td>%s</td><td>%s</td><td>%d</td><td>%s</td><td>%s</td></tr>" % (
            _e(dev), _e(state), _e(cur_txt), len(queued), _e("; ".join(pending)), _e(st.get("updated", ""))))
    return ("<table><tr><th>Device</th><th>State</th><th>Now</th><th>Queued</th><th>Requests waiting</th>"
            "<th>Updated</th></tr>%s</table>" % "".join(rows))


def render_roms_page(server, rawquery):
    """The whole /roms/ page as a str. Built from the same index objects as /roms/index.json."""
    qs = parse_qs(rawquery or "", keep_blank_values=True)
    text = (qs.get("q") or [""])[0].strip()
    show_ign = (qs.get("ignored") or [""])[0].strip().lower() in ("1", "true", "yes", "on")
    query = {}
    if text:
        query["q"] = [text]
    if qs.get("system"):
        query["system"] = qs["system"]
    if show_ign:
        query["include_ignored"] = ["1"]
    doc = romsync_common.build_index(server, query)
    size_of = dict((f["path"], f["size"]) for f in doc["files"])
    by_sys = {}
    for u in doc["units"]:
        by_sys.setdefault(u["system"], []).append(u)
    out = []
    sys_filter = (qs.get("system") or [""])[0]
    out.append("<h1>slot-roms library</h1>")
    out.append('<div id="sf" data-system="%s" data-ignored="%d"><input type="search" id="q" value="%s" '
               'placeholder="Search games (Enter searches the server)" autofocus> ' % (
                   _e(sys_filter), 1 if show_ign else 0, _e(text)))
    out.append('<button type="button" id="go">Search</button> <a href="/roms/%s">all systems</a> '
               '<a href="/roms/?ignored=%d%s">%s ignored files</a></div>' % (
                   "" if not text else "?q=" + _e(quote(text)), 0 if show_ign else 1,
                   ("&amp;q=" + _e(quote(text))) if text else "", "hide" if show_ign else "show"))
    if doc.get("unreadable"):
        out.append("<p class=meta>Some folders could not be read (drive missing or no permission), so this "
                   "listing is incomplete: %s</p>" % _e(", ".join(d or "(the ROM folder itself)" for d in doc["unreadable"])))
    elif not doc["complete"]:
        out.append("<p class=meta>Hashing is still in progress; listings are complete but hashes are not.</p>")
    for s in doc["systems"]:
        name = s["name"]
        out.append('<section class="sys"><h2><a href="/roms/?system=%s">%s</a> <span class=meta>%d files, %d games, %s</span></h2>' % (
            _e(quote(name)), _e(name), s["files"], s["units"], _e(_human_bytes(s["bytes"]))))
        for u in by_sys.get(name, []):
            files = u["files"]
            keys = " ".join([u["title"]] + [f.rsplit("/", 1)[-1] for f in files]).lower()
            out.append('<details class="unit" data-q="%s"><summary>%s <span class=meta>%s, %s, %d file%s%s</span></summary><ul>' % (
                _e(keys), _e(u["title"]), _e(u["kind"]), _e(_human_bytes(u["size"])), len(files),
                "" if len(files) == 1 else "s",
                _e(", incomplete: missing " + ", ".join(u["missing"])) if u["missing"] else ""))
            for f in files:
                out.append('<li><a href="/slot-roms/%s">%s</a> <span class=meta>%s</span></li>' % (
                    _e(quote(f, safe="/")), _e(f), _e(_human_bytes(size_of.get(f, 0)))))
            out.append("</ul></details>")
        out.append("</section>")
    top = [f for f in doc["files"] if f["system"] == "" and not f["ignored"]]
    if top:
        out.append("<h2>Top level</h2><ul>")
        for f in top:
            out.append('<li><a href="/slot-roms/%s">%s</a> <span class=meta>%s</span></li>' % (
                _e(quote(f["path"], safe="/")), _e(f["path"]), _e(_human_bytes(f["size"]))))
        out.append("</ul>")
    if show_ign:
        ign = [f for f in doc["files"] if f["ignored"]]
        out.append("<h2>Ignored files</h2>")
        if ign:
            out.append("<ul class=ign>")
            for f in ign:
                out.append('<li><a href="/slot-roms/%s">%s</a> %s</li>' % (
                    _e(quote(f["path"], safe="/")), _e(f["path"]), _e(f["ignored"])))
            out.append("</ul>")
        else:
            out.append("<p class=meta>None.</p>")
    rules = doc["server_rules"]
    out.append("<h2>Server rules <span class=meta>(%s, read-only)</span></h2><pre>%s</pre>" % (
        _e(rules["path"]), _e(rules["text"] or "(empty: built-in rules only)")))
    if rules.get("errors"):
        out.append("<ul>%s</ul>" % "".join("<li>%s</li>" % _e(x) for x in rules["errors"]))
    out.append("<h2>Devices</h2>")
    out.append(_devices_html(server.roms_root))
    body = "".join(out)
    return ("<!DOCTYPE html><html lang=en><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
            "<title>slot-roms library</title><style>%s</style></head><body>%s<script>%s</script></body></html>"
            % (_PAGE_CSS, body, _PAGE_JS))


def _roms_page(self):
    """GET /roms/ (10.10): read-only HTML, same auth, CSP header, every name escaped."""
    page = render_roms_page(self.server, self.path.split("?", 1)[1] if "?" in self.path else "")
    self._send(200, page.encode("utf-8"), {"Content-Security-Policy": PAGE_CSP, "X-Content-Type-Options": "nosniff",
                                           "Cache-Control": "no-cache"}, "text/html; charset=utf-8")


Handler._roms_page = _roms_page


def main(argv=None):
    ap = argparse.ArgumentParser(description="slot cloud-saves WebDAV server (stdlib)")
    ap.add_argument("root", nargs="?", help="data directory served as the WebDAV root (created if missing)")
    ap.add_argument("--bind", default="127.0.0.1", help="address (default 127.0.0.1; use tailscale serve for HTTPS)")
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--htpasswd", help="htpasswd file with {SHA} lines")
    ap.add_argument("--user")
    ap.add_argument("--password")
    ap.add_argument("--no-auth", action="store_true", help="testing only: accept anyone")
    ap.add_argument("--allow-unconditional-saves", action="store_true",
                    help="accept a PUT under slot-saves/ without If-Match / If-None-Match (default: 428)")
    ap.add_argument("--max-mb", type=int, default=DEFAULT_MAX_MB,
                    help="largest accepted upload in MiB (default %d: 64 MiB save states + headroom)" % DEFAULT_MAX_MB)
    ap.add_argument("--roms-root", metavar="DIR",
                    help="folder served at /slot-roms (default: <root>/slot-roms, created at start if missing)")
    ap.add_argument("--roms-max-gb", type=int, default=DEFAULT_ROMS_MAX_GB,
                    help="largest file accepted under /slot-roms in GiB (default %d)" % DEFAULT_ROMS_MAX_GB)
    ap.add_argument("--chunk-max-mb", type=int, default=DEFAULT_CHUNK_MAX_MB,
                    help="largest body of one PUT under /slot-roms in MiB (default %d)" % DEFAULT_CHUNK_MAX_MB)
    ap.add_argument("--roms-init", action="store_true",
                    help="accept an empty --roms-root as a new library (needed once)")
    ap.add_argument("--roms-adopt", action="store_true",
                    help="accept --roms-root as the library after you moved it on purpose (use once, then remove)")
    ap.add_argument("--no-roms", action="store_true", help="serve saves only (no /slot-roms)")
    ap.add_argument("--hash-workers", type=int, default=1,
                    help="background hashing threads for the ROM library (default 1; 0 = hash on demand only)")
    ap.add_argument("--make-htpasswd", metavar="USER", help="print an htpasswd {SHA} line for USER and exit")
    a = ap.parse_args(argv)
    if a.make_htpasswd:
        pw = a.password if a.password is not None else getpass.getpass("Password for %s: " % a.make_htpasswd)
        print(make_htpasswd_line(a.make_htpasswd, pw))
        return 0
    if not a.root:
        ap.error("root directory required")
    users = {}
    if a.htpasswd:
        users.update(load_htpasswd(a.htpasswd))
    if a.user is not None:
        if a.password is None:
            ap.error("--user needs --password")
        users[a.user] = hashlib.sha1(a.password.encode("utf-8")).digest()
    if not users and not a.no_auth:
        ap.error("no users: give --htpasswd, --user/--password, or --no-auth")
    os.makedirs(a.root, exist_ok=True)
    if not a.roms_root and not a.no_roms:
        os.makedirs(os.path.join(a.root, "slot-roms"), exist_ok=True)  # the default ROM folder (10.1)
    srv = SaveServer((a.bind, a.port), a.root, users, a.max_mb << 20, roms_root=a.roms_root, roms=not a.no_roms,
                     roms_max_bytes=a.roms_max_gb << 30, chunk_max_bytes=a.chunk_max_mb << 20,
                     hash_workers=max(0, a.hash_workers), roms_init=a.roms_init, roms_adopt=a.roms_adopt)
    srv.no_auth = a.no_auth
    srv.allow_unconditional_saves = a.allow_unconditional_saves
    if a.bind not in ("127.0.0.1", "::1", "localhost"):
        sys.stderr.write("WARNING: listening on %s without TLS. Prefer 127.0.0.1 + tailscale serve.\n" % a.bind)
    sys.stderr.write("serving %s on http://%s:%d/\n" % (srv.root, a.bind, srv.server_address[1]))
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()  # flushes the hash cache
    return 0


if __name__ == "__main__":
    sys.exit(main())
