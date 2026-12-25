#!/usr/bin/env python3
"""slot-roms: PC command line tool for the slot ROM Sync library (docs/rom-sync-spec/50-cli.md).

Standard library only, offline (it only talks to the save server over the tailnet), Python 3.8+.
Shared logic (hash, ignore rules, names, units) comes from tools/save-server/romsync_common.py,
imported from the sibling save-server folder (see _load_common); nothing is copied.
Exit codes: 30-operations.md section 9 (0 ok, 1 partly done, 2 usage, 3 ambiguous, 4 not found,
5 sign-in failed, 6 server unreachable, 7 not enough space, 8 refused by rule).
"""
import argparse
import base64
import configparser
import hashlib
import http.client
import json
import os
import shutil
import socket
import ssl
import sys
import time
import unicodedata
import xml.etree.ElementTree as ET
from urllib.parse import quote, urlsplit, unquote

HERE = os.path.dirname(os.path.abspath(__file__))


def _load_common():
    """Import romsync_common. Search order: SLOT_ROMS_COMMON_DIR, this folder (a copy someone
    placed here), then ../save-server (the repository layout)."""
    cands = []
    if os.environ.get("SLOT_ROMS_COMMON_DIR"):
        cands.append(os.environ["SLOT_ROMS_COMMON_DIR"])
    cands += [HERE, os.path.join(HERE, "..", "save-server")]
    for d in cands:
        if os.path.isfile(os.path.join(d, "romsync_common.py")):
            d = os.path.abspath(d)
            if d not in sys.path:
                sys.path.insert(0, d)
            import romsync_common as mod
            return mod
    sys.stderr.write("error: romsync_common.py not found (looked beside slot_roms.py and in "
                     "../save-server; set SLOT_ROMS_COMMON_DIR)\n")
    raise SystemExit(2)


rc = _load_common()

MIB = 1 << 20
SPACE_MARGIN = 256 * MIB          # free space needed beyond the file itself (30 section 2.5)
CHUNK = 64 * MIB                  # resumable upload chunk (D12)
BACKOFF = (30, 120, 600)          # network retry waits in seconds (30 section 10); tests shorten it
REQ_DEVICE_RE = __import__("re").compile(r"^[A-Za-z0-9._-](?:[A-Za-z0-9._ -]{0,38}[A-Za-z0-9._-])?$")
HOOKS = {}                        # test hooks: after_bytes=(n, exc), before_push=fn(path)
SHEET_EXTS = ("m3u", "cue", "gdi", "ccd", "mds")
REPORT_POLL = 5                   # seconds between looks for a device's answer; tests shorten it
REPORT_LOGS = ("slot-log.txt", "slot-log.1.txt")   # the only names ever fetched and written


class CliError(Exception):
    def __init__(self, code, msg):
        Exception.__init__(self, msg)
        self.code, self.msg = code, msg


class AuthError(CliError):
    def __init__(self, msg="sign-in failed (401): check user and password"):
        CliError.__init__(self, 5, msg)


class NetError(CliError):
    def __init__(self, msg):
        CliError.__init__(self, 6, msg)


class SpaceError(CliError):
    def __init__(self, msg):
        CliError.__init__(self, 7, msg)


class FileFail(Exception):
    pass


class Exists412(Exception):
    pass


# ---------------------------------------------------------------------------------------------
# formatting and output
def fmt_size(n):
    n = float(n)
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if n < 1024.0 or unit == "TiB":
            return "%d B" % n if unit == "B" else "%.1f %s" % (n, unit)
        n /= 1024.0


def fmt_dur(sec):
    sec = int(sec)
    if sec < 60:
        return "%ds" % sec
    if sec < 3600:
        return "%dm%02ds" % (sec // 60, sec % 60)
    return "%dh%02dm" % (sec // 3600, (sec % 3600) // 60)


def iso_now():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


class Out(object):
    """Text goes to stdout (stderr in --json mode); the JSON document goes to stdout. A password is
    replaced by *** in anything printed."""

    def __init__(self, json_mode=False, quiet=False, verbose=False):
        self.json_mode, self.quiet, self.verbose = json_mode, quiet, verbose
        self.secrets = []
        self._line_open = False

    def add_secret(self, s):
        if s and s not in self.secrets:
            self.secrets.append(s)

    def red(self, text):
        text = str(text)
        for s in self.secrets:
            text = text.replace(s, "***")
        return text

    def say(self, text="", force=False):
        if self.quiet and not force:
            return
        self._end_line()
        stream = sys.stderr if self.json_mode else sys.stdout
        stream.write(self.red(text) + "\n")

    def err(self, text):
        self._end_line()
        sys.stderr.write(self.red(text) + "\n")

    def dbg(self, text):
        if self.verbose:
            self.err(text)

    def doc(self, obj):
        sys.stdout.write(self.red(json.dumps(obj, indent=2, ensure_ascii=False)) + "\n")

    def _end_line(self):
        if self._line_open:
            (sys.stderr if self.json_mode else sys.stdout).write("\n")
            self._line_open = False

    def progress(self, name, done, total, state):
        """One line per 10% when not on a TTY, a \\r updated line on a TTY."""
        if self.quiet:
            return
        stream = sys.stderr if self.json_mode else sys.stdout
        pct = 100 if total <= 0 else min(100, int(done * 100 / total))
        if _is_tty(stream):
            stream.write("\r%s  %3d%%  %s / %s" % (self.red(name)[:60], pct, fmt_size(done), fmt_size(total)))
            self._line_open = True
            if done >= total:
                self._end_line()
        else:
            last = state.get("last", -1)
            step = pct // 10
            if step > last:
                state["last"] = step
                stream.write("%s  %d%%  %s / %s\n" % (self.red(name), step * 10, fmt_size(done), fmt_size(total)))


def _is_tty(stream):
    try:
        return bool(stream.isatty())
    except Exception:
        return False


def is_interactive():
    return _is_tty(sys.stdin) and _is_tty(sys.stdout)


def ask(prompt, choices="yN"):
    """Ask on the terminal; the answer's first letter, lower case ('' = default). Patched by tests."""
    sys.stdout.write(prompt + " ")
    sys.stdout.flush()
    try:
        ans = sys.stdin.readline()
    except Exception:
        return ""
    return ans.strip().lower()[:1]


# ---------------------------------------------------------------------------------------------
# config
def _truthy(v):
    return str(v).strip().lower() in ("1", "true", "yes", "on")


def load_config(args, env, out):
    """flag > environment > config file (--config PATH, else config.ini beside the script)."""
    cp = configparser.ConfigParser(inline_comment_prefixes=(";",), interpolation=None)
    cfg_path = args.config or os.path.join(HERE, "config.ini")
    cfg_dir = os.path.dirname(os.path.abspath(cfg_path))
    if os.path.isfile(cfg_path):
        try:
            with open(cfg_path, "r", encoding="utf-8-sig") as fh:
                cp.read_file(fh)
        except (OSError, configparser.Error) as e:
            raise CliError(2, "cannot read config %s: %s" % (cfg_path, e))
    elif args.config:
        raise CliError(2, "config file not found: %s" % args.config)

    def fileval(sec, key, default=""):
        try:
            return cp.get(sec, key)
        except (configparser.NoSectionError, configparser.NoOptionError):
            return default

    cfg = {}
    cfg["url"] = (args.url or env.get("SLOT_ROMS_URL") or fileval("server", "url")).strip().rstrip("/")
    cfg["user"] = args.user or env.get("SLOT_ROMS_USER") or fileval("server", "user")
    cfg["timeout"] = float(fileval("server", "timeout", "30") or 30)
    cfg["ca_file"] = fileval("server", "ca_file")
    cfg["roms_root"] = env.get("SLOT_ROMS_SERVER_ROOT") or fileval("server", "roms_root")
    cfg["dest"] = args.to or env.get("SLOT_ROMS_DEST") or fileval("local", "dest")
    cfg["device_name"] = fileval("local", "device_name", "pc") or "pc"
    cfg["track_removed"] = _truthy(fileval("local", "track_removed", "false"))
    rules = [r.strip() for r in fileval("local", "ignore").split(";") if r.strip()]
    rules += list(args.ignore or [])
    cfg["ignore_text"] = "\n".join(rules)
    pw = env.get("SLOT_ROMS_PASSWORD") or fileval("server", "password")
    if not pw:
        pf = fileval("server", "password_file")
        if pf:
            pfp = pf if os.path.isabs(pf) else os.path.join(cfg_dir, pf)
            try:
                with open(pfp, "r", encoding="utf-8-sig") as fh:
                    pw = fh.readline().rstrip("\r\n")
            except OSError as e:
                raise CliError(2, "cannot read password_file %s: %s" % (pf, e.strerror or e))
    cfg["password"] = pw or ""
    cfg["_path"] = cfg_path if os.path.isfile(cfg_path) else None
    return cfg


def finish_password(cfg, out):
    """netrc, then a prompt on a terminal. Never echoes."""
    if not cfg["password"] and cfg["url"]:
        try:
            import netrc
            host = urlsplit(cfg["url"]).hostname
            auth = netrc.netrc().authenticators(host) if host else None
            if auth and (not cfg["user"] or auth[0] == cfg["user"]):
                cfg["user"] = cfg["user"] or auth[0]
                cfg["password"] = auth[2] or ""
        except Exception:
            pass
    if not cfg["password"] and is_interactive():
        import getpass
        cfg["password"] = getpass.getpass("Password for %s: " % (cfg["user"] or "server"))
    out.add_secret(cfg["password"])
    if cfg["password"] and cfg["user"]:
        out.add_secret(base64.b64encode(("%s:%s" % (cfg["user"], cfg["password"])).encode("utf-8")).decode("ascii"))


# ---------------------------------------------------------------------------------------------
# HTTP
class Resp(object):
    def __init__(self, status, headers, body=b""):
        self.status, self.headers, self.body = status, headers, body

    def h(self, name, default=None):
        return self.headers.get(name.lower(), default)


def is_loopback_host(host):
    """Mirrors MiniHttp.isLoopbackHost in the app: only 127.0.0.1 and localhost count."""
    h = (host or "").strip("[]").lower()
    return h in ("127.0.0.1", "localhost")


class Http(object):
    def __init__(self, cfg, out):
        if not cfg["url"]:
            raise CliError(2, "no server url (--url, SLOT_ROMS_URL or [server] url in config.ini)")
        u = urlsplit(cfg["url"])
        if u.scheme not in ("http", "https") or not u.hostname:
            raise CliError(2, "bad server url: %s" % cfg["url"])
        if u.scheme == "http" and not is_loopback_host(u.hostname):
            # same rule as the app: the password and ROMs never travel in clear text off this machine
            if u.hostname.lower().rstrip(".").endswith(".ts.net"):
                raise CliError(2, "refusing http:// to %s: Tailscale names need https:// "
                                  "(tailscale serve gives the PC an https address)" % u.hostname)
            raise CliError(2, "refusing http:// to %s: use https:// (plain http is only allowed to "
                              "127.0.0.1 or localhost)" % u.hostname)
        self.scheme, self.host, self.port = u.scheme, u.hostname, u.port
        self.base = u.path.rstrip("/")
        self.timeout, self.out = cfg["timeout"], out
        self.auth = None
        if cfg["user"] or cfg["password"]:
            self.auth = "Basic " + base64.b64encode(("%s:%s" % (cfg["user"], cfg["password"])).encode("utf-8")).decode("ascii")
        self.ctx = None
        if self.scheme == "https":
            self.ctx = ssl.create_default_context(cafile=cfg["ca_file"] or None)

    def url_path(self, path, query=""):
        p = self.base + "/" + quote(path.lstrip("/"), safe="/")
        return p + ("?" + query if query else "")

    def _conn(self):
        if self.scheme == "https":
            return http.client.HTTPSConnection(self.host, self.port, timeout=self.timeout, context=self.ctx)
        return http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)

    def open(self, method, path, headers=None, body=None, query="", check_auth=True):
        """Send a request; returns (conn, response) with the body unread. Caller closes conn."""
        hdrs = dict(headers or {})
        if self.auth:
            hdrs["Authorization"] = self.auth
        target = self.url_path(path, query)
        conn = self._conn()
        try:
            conn.request(method, target, body=body, headers=hdrs)
            resp = conn.getresponse()
        except (OSError, http.client.HTTPException, ssl.SSLError) as e:
            conn.close()
            raise NetError("cannot reach the server: %s" % self.out.red(getattr(e, "reason", None) or e))
        self.out.dbg("%s %s -> %d" % (method, target.split("?")[0], resp.status))
        if resp.status == 401 and check_auth:
            conn.close()
            raise AuthError()
        return conn, resp

    def call(self, method, path, headers=None, body=None, query="", check_auth=True):
        conn, resp = self.open(method, path, headers, body, query, check_auth)
        try:
            try:
                data = resp.read()
            except (OSError, http.client.HTTPException) as e:
                raise NetError("connection lost: %s" % e)
            heads = dict((k.lower(), v) for k, v in resp.getheaders())
            return Resp(resp.status, heads, data)
        finally:
            conn.close()

    def get_json(self, path, query=""):
        r = self.call("GET", path, query=query)
        return r


class _Slice(object):
    """Read at most `length` bytes of an open file (a lazily streamed PUT chunk)."""

    def __init__(self, fh, length):
        self.fh, self.left = fh, length

    def read(self, n=-1):
        if self.left <= 0:
            return b""
        if n is None or n < 0 or n > self.left:
            n = self.left
        data = self.fh.read(n)
        self.left -= len(data)
        return data


def err_text(r):
    t = (r.body or b"")[:200].decode("utf-8", "replace").strip().replace("\n", " ")
    return "HTTP %d%s" % (r.status, ": " + t if t else "")


# ---------------------------------------------------------------------------------------------
# local state
def atomic_write_json(path, doc):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(doc, fh, indent=1, ensure_ascii=False)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def read_json(path, default):
    try:
        with open(path, "r", encoding="utf-8-sig") as fh:
            doc = json.load(fh)
        return doc if isinstance(doc, dict) else default
    except (OSError, ValueError):
        return default


class State(object):
    """<dest>/.slot-roms/state.json (30 section 5) and removed-here.json."""

    def __init__(self, dest, server_url, track_removed):
        self.dir = os.path.join(dest, ".slot-roms")
        self.path = os.path.join(self.dir, "state.json")
        self.removed_path = os.path.join(self.dir, "removed-here.json")
        self.track_removed = track_removed
        doc = read_json(self.path, {})
        self.entries = doc.get("entries") if isinstance(doc.get("entries"), dict) else {}
        self.pushed = set(doc.get("pushed_systems") or [])
        self.local_only = set(x.lower() for x in (doc.get("local_only") or []))
        if doc.get("server") and doc.get("server") != server_url:
            for e in self.entries.values():       # another server: no base is trusted (30 section 5)
                e.pop("base", None)
        self.server = server_url
        rdoc = read_json(self.removed_path, {})
        self.removed = rdoc.get("paths") if isinstance(rdoc.get("paths"), dict) else {}

    def save(self):
        atomic_write_json(self.path, {"version": 1, "server": self.server, "entries": self.entries,
                                      "pushed_systems": sorted(self.pushed), "local_only": sorted(self.local_only)})

    def save_removed(self):
        if self.track_removed or self.removed:
            atomic_write_json(self.removed_path, {"version": 1, "paths": self.removed})

    def entry(self, path):
        return self.entries.get(path.lower())

    def set_entry(self, path, size, mtime, hash_, base=None, origin=None):
        e = self.entries.get(path.lower()) or {}
        e.update({"path": path, "size": size, "mtime": mtime, "hash": hash_})
        if base is not None:
            e["base"] = base
            e["synced"] = iso_now()
        if origin:
            e["origin"] = origin
        self.entries[path.lower()] = e
        return e

    def drop(self, path):
        self.entries.pop(path.lower(), None)


# ---------------------------------------------------------------------------------------------
# local tree
def _is_hidden_temp(name):
    return name.startswith(".") and (name.endswith(".slot-part") or name.endswith(".slot-old"))


def scan_local(dest, systems=None):
    """{lower server path: {path, fs, size, mtime_ns, mtime}} for dest/<system>/... (system '' = loose
    files at the top). systems: None = every folder (no loose files), or a list of folder names."""
    out = {}
    if not os.path.isdir(dest):
        return out
    top = []
    try:
        names = sorted(os.listdir(dest))
    except OSError:
        return out
    wanted = None if systems is None else set(s.lower() for s in systems)
    for n in names:
        full = os.path.join(dest, n)
        if os.path.isdir(full):
            if n == ".slot-roms" or n.lower() in rc.RESERVED_TOP:
                continue
            if wanted is None or n.lower() in wanted:
                top.append(n)
        elif wanted is not None and "" in wanted and os.path.isfile(full):
            _add_local(out, dest, [n], full)
    for n in top:
        for root, dirs, files in os.walk(os.path.join(dest, n)):
            dirs.sort()
            rel = os.path.relpath(root, dest).replace(os.sep, "/")
            for f in sorted(files):
                _add_local(out, dest, (rel + "/" + f).split("/"), os.path.join(root, f))
    return out


def _add_local(out, dest, parts, fs):
    name = parts[-1]
    if _is_hidden_temp(name):
        repair_old(fs)
        return
    try:
        st = os.stat(fs)
    except OSError:
        return
    p = "/".join(parts)
    out[p.lower()] = {"path": p, "fs": fs, "size": st.st_size, "mtime_ns": st.st_mtime_ns,
                      "mtime": st.st_mtime_ns // 1000000}


def repair_old(fs_old):
    """A '.<name>.slot-old' left by a crash during a replace: put it back when the target is gone,
    drop it when the target is there (30 section 10)."""
    d, n = os.path.split(fs_old)
    if not n.endswith(".slot-old"):
        return
    target = os.path.join(d, n[1:-len(".slot-old")])
    try:
        if os.path.exists(target):
            os.remove(fs_old)
        else:
            os.replace(fs_old, target)
    except OSError:
        pass


def resolve_local(dest, server_path):
    """The path on disk for a server path, reusing existing folders/files that differ only in case."""
    cur = dest
    for seg in server_path.split("/"):
        if seg in ("", ".", "..") or "\\" in seg or "\x00" in seg or ":" in seg or seg[-1] in ". ":
            raise FileFail("unsafe path from server: %r" % server_path)
        hit = None
        try:
            for n in os.listdir(cur):
                if n.lower() == seg.lower():
                    hit = n
                    if n == seg:
                        break
        except OSError:
            pass
        cur = os.path.join(cur, hit or seg)
    return cur


def free_bytes(path):
    p = os.path.abspath(path)
    while not os.path.exists(p):
        up = os.path.dirname(p)
        if up == p:
            break
        p = up
    try:
        return shutil.disk_usage(p).free
    except OSError:
        return None


# ---------------------------------------------------------------------------------------------
# the engine: index, classification, plans, transfers
SAME, SAME_UNVERIFIED, MISSING, REMOVED_HERE = "SAME", "SAME_UNVERIFIED", "MISSING", "REMOVED_HERE"
UPDATED, CHANGED_HERE, CONFLICT = "UPDATED_ON_SERVER", "CHANGED_HERE", "CONFLICT"
GONE, LOCAL_ONLY, NEW_HERE, IGNORED = "GONE_FROM_SERVER", "LOCAL_ONLY", "NEW_HERE", "IGNORED"


def _ext(p):
    return p.rsplit(".", 1)[-1].lower() if "." in p.rsplit("/", 1)[-1] else ""


def sheet_sort_key(path):
    e = _ext(path)
    return (1 if e in SHEET_EXTS else 0, 1 if e == "m3u" else 0, path.lower())


class Engine(object):
    def __init__(self, cfg, out, http_, dest=None):
        self.cfg, self.out, self.http = cfg, out, http_
        self.dest = dest
        self.state = State(dest, cfg["url"], cfg["track_removed"]) if dest else None
        self.rules = None
        self.server_rules = {"text": "", "errors": []}
        self.known_dirs = set()

    # ---- server ----
    def propfind(self, path, depth="1"):
        r = self.http.call("PROPFIND", path, headers={"Depth": depth, "Content-Type": "application/xml"},
                           body=b'<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/></prop></propfind>')
        if r.status == 404:
            return None
        if r.status not in (200, 207):
            raise CliError(6, "server answered %s for PROPFIND %s" % (err_text(r), path))
        names = []
        try:
            root = ET.fromstring(r.body)
        except ET.ParseError:
            return []
        for resp in root.findall("{DAV:}response"):
            href = resp.findtext("{DAV:}href") or ""
            is_dir = resp.find(".//{DAV:}collection") is not None
            seg = unquote(urlsplit(href).path).rstrip("/").rsplit("/", 1)[-1]
            names.append((seg, is_dir, unquote(urlsplit(href).path).rstrip("/")))
        return names

    def _one_index(self, systems, include_ignored=True, minimal=False, units=True):
        q = []
        if systems:
            q.append("system=" + quote(",".join(systems), safe=","))
        if include_ignored:
            q.append("include_ignored=1")
        if minimal:
            q.append("fields=min")
        if not units:
            q.append("units=0")
        return self.http.call("GET", "/roms/index.json", query="&".join(q))

    def fetch_index(self, systems=None, include_ignored=True, minimal=False, units=True):
        r = self._one_index(systems, include_ignored, minimal, units)
        if r.status == 413 and not systems:
            names = self.propfind("/slot-roms/", "1") or []
            base = self.http.base + "/slot-roms"
            merged = None
            for seg, is_dir, href in names:
                if not is_dir or seg.startswith((".", "_")) or href.rstrip("/") == base:
                    continue
                part = self.fetch_index([seg], include_ignored, minimal, units)
                if merged is None:
                    merged = part
                else:
                    for k in ("files", "units", "systems"):
                        merged[k] = merged.get(k, []) + part.get(k, [])
                    merged["complete"] = merged["complete"] and part["complete"]
            return merged or {"version": 1, "complete": True, "files": [], "units": [], "systems": [],
                              "server_rules": {"text": "", "errors": []}}
        if r.status == 404:
            raise CliError(6, "the server has no /roms/index.json (old save_server.py?)")
        if r.status == 413:
            raise CliError(6, "the listing is too large; name a system")
        if r.status != 200:
            raise CliError(6, "server answered %s for the index" % err_text(r))
        try:
            doc = json.loads(r.body.decode("utf-8"))
        except ValueError:
            raise CliError(6, "the server's index is not JSON")
        doc.setdefault("files", [])
        doc.setdefault("units", [])
        doc.setdefault("systems", [])
        doc.setdefault("server_rules", {"text": "", "errors": []})
        return doc

    def set_rules(self, index):
        sr = index.get("server_rules") or {}
        self.server_rules = {"text": sr.get("text") or "", "errors": sr.get("errors") or []}
        self.rules = rc.layered_rules(self.server_rules["text"], self.cfg["ignore_text"])

    def ignore_of(self, path, is_dir=False):
        return rc.ignore_check(self.rules, path, is_dir)

    # ---- local hashing ----
    def local_hash(self, lf):
        e = self.state.entry(lf["path"]) if self.state else None
        if e and e.get("size") == lf["size"] and e.get("mtime") == lf["mtime"] and e.get("hash"):
            return e["hash"]
        try:
            h, size, mtime_ns = rc.hash_file(lf["fs"])
        except OSError:
            return None
        if self.state:
            self.state.set_entry(lf["path"], size, mtime_ns // 1000000, h)
        return h

    def base_of(self, path):
        e = self.state.entry(path) if self.state else None
        return e.get("base") if e else None

    # ---- classification (30 section 2.2) ----
    def classify(self, sfile, lfile, path):
        """-> (class, rule label or None)"""
        res = self.ignore_of(path)
        if res.ignored:
            return IGNORED, (res.rule.label() if res.rule else "reserved")
        key = path.lower()
        if sfile and not lfile:
            if key in self.state.removed:
                return REMOVED_HERE, None
            return MISSING, None
        if sfile and lfile:
            sh = sfile.get("hash")
            if sfile["size"] == lfile["size"]:
                if sh is None:
                    return SAME_UNVERIFIED, None
                if self.local_hash(lfile) == sh:
                    if self.state.entry(path) and not self.base_of(path):
                        self.state.entry(path)["base"] = sh
                    elif not self.state.entry(path):
                        self.state.set_entry(path, lfile["size"], lfile["mtime"], sh, base=sh, origin="matched")
                    return SAME, None
            base = self.base_of(path)
            if base:
                if self.local_hash(lfile) == base:
                    return UPDATED, None
                if sh == base:
                    return CHANGED_HERE, None
            return CONFLICT, None
        if lfile and not sfile:
            if self.base_of(path):
                # a partial listing cannot say the file is gone (30 section 2.1)
                return (GONE, None) if getattr(self, "index_complete", True) else (LOCAL_ONLY, None)
            if key in self.state.local_only:
                return LOCAL_ONLY, None
            return NEW_HERE, None
        return SAME, None

    def build_model(self, index, systems, local_systems=None):
        """Classify every server file of `systems` plus the local files there."""
        self.set_rules(index)
        want = None if systems is None else set(s.lower() for s in systems)
        sfiles = {}
        for f in index["files"]:
            if want is None or f.get("system", "").lower() in want:
                sfiles[f["path"].lower()] = f
        locs = scan_local(self.dest, systems if local_systems is None else local_systems)
        self.index_complete = bool(index.get("complete", True))
        model = {"files": {}, "units": [], "sfiles": sfiles, "locals": locs, "index": index,
                 "complete": self.index_complete}
        for key in sorted(set(sfiles) | set(locs)):
            sf, lf = sfiles.get(key), locs.get(key)
            path = sf["path"] if sf else lf["path"]
            cls, rule = self.classify(sf, lf, path)
            model["files"][key] = {"path": path, "s": sf, "l": lf, "cls": cls, "rule": rule}
        # units: the server's, plus ignored-by-server files the device rules brought back, plus hidden ones
        units = []
        seen = set()
        for u in index["units"]:
            if want is not None and u["system"].lower() not in want:
                continue
            units.append(dict(u))
            seen.update(f.lower() for f in u["files"])
        orphans = [m["path"] for k, m in model["files"].items()
                   if m["s"] and k not in seen and m["path"].split("/")[0] != m["path"] and m["cls"] != IGNORED]
        for u in rc.group_units(orphans, {}):
            u["size"] = sum(sfiles[f.lower()]["size"] for f in u["files"] if f.lower() in sfiles)
            units.append(u)
        hidden = [m["path"] for k, m in model["files"].items()
                  if m["s"] and m["cls"] == IGNORED and "/" in m["path"]]
        hidden_units = rc.group_units(hidden, {})
        for u in hidden_units:
            u["size"] = sum(sfiles[f.lower()]["size"] for f in u["files"])
            u["hidden"] = True
        model["units"] = units
        model["hidden_units"] = hidden_units
        return model

    @staticmethod
    def unit_marker(model, unit, part_paths):
        classes = [model["files"][f.lower()]["cls"] for f in unit["files"] if f.lower() in model["files"]]
        if not classes:
            return ""
        if all(c == IGNORED for c in classes):
            return "hidden"
        classes = [c for c in classes if c != IGNORED]
        if any(c in (CONFLICT, CHANGED_HERE) for c in classes):
            return "conflict"
        if any(c == UPDATED for c in classes):
            return "update"
        present = [c for c in classes if c in (SAME, SAME_UNVERIFIED)]
        if len(present) == len(classes):
            return "have"
        if all(c == REMOVED_HERE for c in classes):
            return "removed"
        if present:
            return "partial"
        if any(f.lower() in part_paths for f in unit["files"]):
            return "partial"
        if any(c == REMOVED_HERE for c in classes):
            return "removed"
        return ""

    def part_paths(self):
        out = set()
        d = os.path.join(self.dest, ".slot-roms", "parts")
        try:
            for n in os.listdir(d):
                if n.endswith(".json"):
                    m = read_json(os.path.join(d, n), {})
                    if m.get("path"):
                        out.add(m["path"].lower())
        except OSError:
            pass
        return out

    # ---- removed-here detection (30 section 8.1b) ----
    def detect_removed(self, model, systems):
        if not self.cfg["track_removed"]:
            return
        changed = False
        self.unavailable = set()
        for system in systems:
            known = [e for e in self.state.entries.values() if e["path"].split("/")[0].lower() == system.lower()]
            if not known:
                continue
            present = [e for e in known if e["path"].lower() in model["locals"]]
            root_ok = any(n.lower() == system.lower() for n in _listdir(self.dest))
            if not root_ok:
                self.out.say("ROM folder for %s looks unavailable; skipping this system" % system.upper())
                self.unavailable.add(system.lower())
                continue
            if len(present) * 2 < len(known):
                # fewer than half present: do not RECORD removals, but the system still syncs
                self.out.say("Most %s files known here are missing; not recording removals" % system.upper())
                continue
            for e in known:
                k = e["path"].lower()
                m = model["files"].get(k)
                if m and m["l"] is None and m["s"] is not None and e.get("base") and k not in self.state.removed:
                    self.state.removed[k] = {"path": e["path"], "size": e.get("size"), "hash": e.get("base"),
                                             "removed": iso_now(), "how": "detected"}
                    m["cls"] = REMOVED_HERE
                    changed = True
        if changed:
            self.state.save_removed()

    # ---- conflicts (30 section 6) ----
    def device_tag(self):
        d = "".join(c if (c.isalnum() and c.isascii()) or c in " ._-" else "_" for c in self.cfg["device_name"])
        return d[:24] or "pc"

    def conflict_rename(self, model, path):
        """-> {'kind':'file'|'set', 'moves':[(old,new)], 'unit':primary} or {'needs_you': msg}."""
        dev = self.device_tag()
        system = path.split("/")[0]
        locs = [m["l"]["path"] for m in model["files"].values() if m["l"] and m["l"]["path"].split("/")[0].lower() == system.lower()]
        locs = locs or [model["files"][path.lower()]["l"]["path"]]
        sheets = {}
        for p in locs:
            if _ext(p) in rc.SHEET_READ_EXTS:
                lf = model["locals"].get(p.lower())
                try:
                    with open(lf["fs"], "rb") as fh:
                        sheets[p] = fh.read(rc.SHEET_MAX_BYTES).decode("utf-8", "replace")
                except OSError:
                    sheets[p] = ""
        lunit = None
        for u in rc.group_units(locs, sheets):
            if path.lower() in [f.lower() for f in u["files"]]:
                lunit = u
                break
        taken = set(model["locals"]) | set(model["sfiles"])
        real = model["files"][path.lower()]["l"]["path"]
        if lunit is None or lunit["kind"] in ("single", "discs"):
            d, _, name = real.rpartition("/")
            stem, dot, ext = name.rpartition(".") if "." in name else (name, "", "")
            n = 1
            while True:
                tag = "(from %s)" % dev if n == 1 else "(from %s %d)" % (dev, n)
                cand = ("%s %s%s%s" % (stem, tag, dot, ext)) if dot else "%s %s" % (name, tag)
                new = (d + "/" if d else "") + cand
                if new.lower() not in taken:
                    return {"kind": "file", "moves": [(real, new)], "unit": real}
                n += 1
        prim = lunit["primary"]
        pdir = prim.rpartition("/")[0]
        moves = []
        for f in lunit["files"]:
            if not f.lower().startswith(pdir.lower() + "/"):
                return {"needs_you": "move or rename this game's files by hand (%s lies outside %s)" % (f, pdir)}
        n = 1
        while True:
            tag = "(from %s)" % dev if n == 1 else "(from %s %d)" % (dev, n)
            folder = "%s/%s %s" % (pdir, lunit["title"], tag)
            if not any(k.startswith(folder.lower() + "/") for k in taken):
                break
            n += 1
        for f in lunit["files"]:
            moves.append((f, folder + "/" + f[len(pdir) + 1:]))
        return {"kind": "set", "moves": moves, "unit": prim}

    # ---- plan assembly ----
    def plan_actions(self, model, units, mode, push=False):
        """mode: 'get' (explicit; removed paths too), 'missing', 'sync'. -> list of action dicts."""
        acts = []
        handled = set()
        files = []
        if units is None:
            for k, m in model["files"].items():
                files.append((None, m))
        else:
            for u in units:
                for f in u["files"]:
                    m = model["files"].get(f.lower())
                    if m:
                        files.append((u, m))
        unavailable = getattr(self, "unavailable", set())
        for u, m in files:
            cls, path, sf = m["cls"], m["path"], m["s"]
            if unavailable and mode != "get" and path.split("/")[0].lower() in unavailable:
                continue
            uid = u["id"] if u else (sf or {}).get("unit")
            base = {"path": path, "unit": uid, "size": sf["size"] if sf else (m["l"]["size"] if m["l"] else 0)}
            if cls == MISSING:
                acts.append(dict(base, op="get", reason="missing here"))
            elif cls == REMOVED_HERE:
                if mode == "get":
                    acts.append(dict(base, op="get", reason="removed on this device before; explicit get"))
                elif mode == "missing" and getattr(self, "include_removed", False):
                    acts.append(dict(base, op="get", reason="removed on this device (included)"))
                else:
                    acts.append(dict(base, op="skip", reason="removed on this device"))
            elif cls == UPDATED and mode in ("get", "sync"):
                acts.append(dict(base, op="update", reason="server copy changed", base_hash=self.base_of(path)))
            elif cls in (CONFLICT, CHANGED_HERE) and mode in ("get", "sync"):
                key = m["path"].lower()
                if key in handled:
                    continue
                if not model.get("complete", True):
                    acts.append(dict(base, op="skip", reason="deferred: the server listing is still incomplete"))
                    continue
                cr = self.conflict_rename(model, path)
                if "needs_you" in cr:
                    acts.append(dict(base, op="skip", reason="NEEDS_YOU: " + cr["needs_you"]))
                    continue
                for o, _n in cr["moves"]:
                    handled.add(o.lower())
                acts.append(dict(base, op="conflict", reason="keep both", moves=cr["moves"], kind=cr["kind"]))
            elif cls == NEW_HERE and mode == "sync" and push:
                acts.append(dict(base, op="push", reason="new on this device"))
        # a conflict set also re-downloads the server's other unit members: handled in execute
        return acts

    @staticmethod
    def order_actions(acts):
        """Smallest unit first (units together), uploads last; sheets last inside a unit."""
        by_unit = {}
        for a in acts:
            by_unit.setdefault(a.get("unit") or a["path"], []).append(a)
        dl = [x for x in by_unit.values() if any(a["op"] != "push" for a in x)]
        ups = [a for x in by_unit.values() for a in x if a["op"] == "push"]
        dl.sort(key=lambda g: (sum(a["size"] for a in g if a["op"] in ("get", "update", "conflict")), g[0]["path"].lower()))
        out = []
        for g in dl:
            out += sorted([a for a in g if a["op"] != "push"], key=lambda a: sheet_sort_key(a["path"]))
        out += sorted(ups, key=lambda a: sheet_sort_key(a["path"]))
        return out

    def totals(self, acts):
        t = {"get": 0, "get_bytes": 0, "push": 0, "push_bytes": 0, "conflicts": 0, "skip": 0}
        for a in acts:
            if a["op"] in ("get", "update"):
                t["get"] += 1
                t["get_bytes"] += a["size"]
            elif a["op"] == "push":
                t["push"] += 1
                t["push_bytes"] += a["size"]
            elif a["op"] == "conflict":
                t["conflicts"] += 1
                t["get_bytes"] += a["size"]
            else:
                t["skip"] += 1
        return t

    def print_plan(self, acts, push_note=None):
        w = max([len(a["path"]) for a in acts] + [10]) if acts else 10
        w = min(w, 70)
        for a in acts:
            op = a["op"].upper()
            if a["op"] == "conflict":
                names = ", ".join('"%s"' % n.rsplit("/", 1)[-1] if a["kind"] == "file" else '"%s"' % n for _o, n in a["moves"][:1])
                text = "keep both: server copy here, this device's copy as %s" % names
                if a["kind"] == "set":
                    text = "keep both: server copy here, this device's set moved to %s" % names
                self.out.say("%-8s %-*s  %s" % (op, w, a["path"], text))
            elif a["op"] == "skip":
                self.out.say("%-8s %-*s  %s" % (op, w, a["path"], a["reason"]))
            else:
                self.out.say("%-8s %-*s %10s" % (op, w, a["path"], fmt_size(a["size"])))

    def plan_doc(self, acts):
        t = self.totals(acts)
        free = free_bytes(self.dest) if self.dest else None
        needed = t["get_bytes"]
        return {"actions": [{"op": a["op"], "path": a["path"], "unit": a.get("unit"), "size": a["size"],
                             "reason": a.get("reason")} for a in acts],
                "totals": t, "free_bytes": free, "needed_bytes": needed}

    def print_totals(self, acts):
        t = self.totals(acts)
        parts = []
        if t["get"]:
            parts.append("%d to download (%s)" % (t["get"], fmt_size(t["get_bytes"])))
        if t["push"]:
            parts.append("%d to upload (%s)" % (t["push"], fmt_size(t["push_bytes"])))
        if t["conflicts"]:
            parts.append("%d conflict%s" % (t["conflicts"], "" if t["conflicts"] == 1 else "s"))
        line = ", ".join(parts) if parts else "Nothing to do"
        free = free_bytes(self.dest) if self.dest else None
        if free is not None:
            line += ". Free here: %s after: %s." % (fmt_size(free), fmt_size(max(0, free - t["get_bytes"])))
        self.out.say("--")
        self.out.say(line)

    # ---- transfers ----
    def parts_dir(self):
        return os.path.join(self.dest, ".slot-roms", "parts")

    def part_names(self, path):
        h = hashlib.sha256(path.lower().encode("utf-8")).hexdigest()
        base = os.path.join(self.parts_dir(), h)
        return base + ".part", base + ".json"

    def download(self, sf, target_fs, create_only=False):
        """Fetch one server file to target_fs with resume, verification and an atomic finish.
        create_only: never replace a file that is there at the end (raises LateLocal and keeps the
        verified .part so a second call finishes without downloading again)."""
        path, total = sf["path"], sf["size"]
        part, meta_p = self.part_names(path)
        os.makedirs(self.parts_dir(), exist_ok=True)
        os.makedirs(os.path.dirname(target_fs), exist_ok=True)
        mismatch_retry = False
        net_tries = 0
        pstate = {}
        while True:
            have = os.path.getsize(part) if os.path.exists(part) else 0
            meta = read_json(meta_p, {})
            if have > total or (have and not meta.get("etag")):
                self._drop_part(part, meta_p)
                have = 0
            fr = free_bytes(self.dest)
            if fr is not None and fr < (total - have) + SPACE_MARGIN:
                raise SpaceError("Not enough space for %s (needs %s, %s free)" % (
                    path, fmt_size(total - have + SPACE_MARGIN), fmt_size(fr)))
            headers = {}
            if have and have < total:
                headers = {"Range": "bytes=%d-" % have, "If-Range": meta["etag"]}
            if have < total or total == 0:
                try:
                    conn, resp = self.http.open("GET", "/slot-roms/" + path, headers)
                except NetError as e:
                    if self._backoff(net_tries, path, e):
                        net_tries += 1
                        continue
                    raise FileFail(e.msg)
                try:
                    if resp.status == 404:
                        raise FileFail("no longer on the server")
                    if resp.status == 416:
                        self._drop_part(part, meta_p)
                        continue
                    if resp.status not in (200, 206):
                        raise FileFail("HTTP %d" % resp.status)
                    if resp.status == 206:
                        got_tag = resp.getheader("ETag")
                        if got_tag and got_tag != meta.get("etag"):
                            self._drop_part(part, meta_p)       # the file changed under us: start clean
                            continue
                    start = have
                    if resp.status == 200:
                        start = 0
                        atomic_write_json(meta_p, {"path": path, "etag": resp.getheader("ETag") or sf.get("etag") or "",
                                                   "size": total})
                    else:
                        cr = resp.getheader("Content-Range") or ""
                        if not cr.startswith("bytes %d-" % have):
                            self._drop_part(part, meta_p)
                            continue
                    try:
                        fh = open(part, "r+b" if (start and os.path.exists(part)) else "wb")
                    except OSError as e:
                        raise FileFail("cannot write %s: %s" % (part, e.strerror or e))
                    net_err = None
                    with fh:
                        fh.seek(start)
                        fh.truncate(start)
                        done = start
                        hook = HOOKS.get("after_bytes")
                        while True:
                            try:
                                chunk = resp.read(65536)
                            except (OSError, http.client.HTTPException) as e:
                                net_err = e
                                break
                            if not chunk:
                                break
                            try:
                                fh.write(chunk)
                            except OSError as e:
                                raise FileFail("cannot write %s: %s" % (part, e.strerror or e))
                            done += len(chunk)
                            self.out.progress(path, done, total, pstate)
                            if hook and done >= hook[0]:
                                fh.flush()
                                raise hook[1]
                    if net_err is None and done < total:
                        net_err = http.client.IncompleteRead(b"")
                    if net_err is not None:
                        if self._backoff(net_tries, path, net_err):
                            net_tries += 1
                            continue
                        raise FileFail("connection lost: %s" % net_err)
                finally:
                    conn.close()
            if os.path.getsize(part) != total:
                self._drop_part(part, meta_p)
                raise FileFail("size differs from the server (%d vs %d)" % (os.path.getsize(part), total))
            want = sf.get("hash")
            if want:
                try:
                    got, _s, _m = rc.hash_file(part)
                except OSError as e:
                    raise FileFail("cannot verify: %s" % e)
                if got != want:
                    self._drop_part(part, meta_p)
                    if not mismatch_retry:
                        mismatch_retry = True
                        self.out.err("hash mismatch for %s; retrying once from 0" % path)
                        continue
                    raise FileFail("downloaded copy did not match the server")
            self._finish(part, target_fs, create_only)
            try:
                os.remove(meta_p)
            except OSError:
                pass
            return want

    def _backoff(self, tries, path, err):
        if tries >= len(BACKOFF):
            return False
        wait = BACKOFF[tries]
        self.out.err("network problem on %s (%s); retry in %ss" % (path, self.out.red(err), wait))
        if wait:
            time.sleep(wait)
        return True

    @staticmethod
    def _drop_part(part, meta_p):
        for p in (part, meta_p):
            try:
                os.remove(p)
            except OSError:
                pass

    @staticmethod
    def _finish(part, target, create_only=False):
        d, n = os.path.split(target)
        if create_only:
            # link() fails when the name exists, so a file that appeared meanwhile is never replaced
            try:
                os.link(part, target)
            except FileExistsError:
                raise LateLocal()
            except OSError:
                if os.path.lexists(target):
                    raise LateLocal()
                os.replace(part, target)      # no hard links on this volume (FAT/exFAT)
                return
            try:
                os.remove(part)
            except OSError:
                pass
            return
        if os.path.exists(target):
            old = os.path.join(d, "." + n + ".slot-old")
            os.replace(target, old)
            os.replace(part, target)
            try:
                os.remove(old)
            except OSError:
                pass
        else:
            os.replace(part, target)

    def mkcols(self, path):
        parts = path.split("/")[:-1]
        cur = ""
        for seg in parts:
            cur = cur + "/" + seg if cur else seg
            if cur.lower() in self.known_dirs:
                continue
            r = self.http.call("MKCOL", "/slot-roms/" + cur)
            if r.status not in (201, 405):
                raise FileFail("cannot create folder %s on the server (%s)" % (cur, err_text(r)))
            self.known_dirs.add(cur.lower())

    def upload(self, lf):
        """Create-only upload of one local file. Raises Exists412 when the path exists on the server."""
        path, size = lf["path"], lf["size"]
        h = self.local_hash(lf)
        fn = HOOKS.get("before_push")
        if fn:
            fn(path)
        self.mkcols(path)
        hdrs = {"If-None-Match": "*"}
        if h:
            hdrs["Slot-Content-Hash"] = h
        pstate = {}
        if size <= rc.FULL_HASH_MAX:
            with open(lf["fs"], "rb") as fh:
                h2 = dict(hdrs, **{"Content-Length": str(size), "Content-Type": "application/octet-stream"})
                r = self.http.call("PUT", "/slot-roms/" + path, h2, body=_Slice(fh, size))
            self.out.progress(path, size, size, pstate)
            return self._upload_result(r)
        uid = hashlib.sha256(("%s|%d|%d" % (path.lower(), size, lf["mtime_ns"])).encode("utf-8")).hexdigest()[:32]
        net_tries = 0
        while True:
            try:
                r = self.http.call("HEAD", "/slot-roms/" + path, {"Slot-Upload-Id": uid})
                if r.status == 412:
                    raise Exists412()
                if r.status != 200:
                    raise FileFail(err_text(r))
                off = int(r.h("slot-upload-offset", "0") or 0)
                busy_tries = 0
                with open(lf["fs"], "rb") as fh:
                    while off < size:
                        n = min(CHUNK, size - off)
                        fh.seek(off)
                        ch = dict(hdrs, **{"Slot-Upload-Id": uid, "Content-Length": str(n),
                                           "Content-Range": "bytes %d-%d/%d" % (off, off + n - 1, size),
                                           "Content-Type": "application/octet-stream"})
                        r = self.http.call("PUT", "/slot-roms/" + path, ch, body=_Slice(fh, n))
                        if r.status == 409 and r.h("slot-upload-offset"):
                            new_off = int(r.h("slot-upload-offset"))
                            if new_off == off:
                                # the server did not move (a chunk of this upload is still being received): wait, do not spin
                                busy_tries += 1
                                if busy_tries > 20:
                                    raise FileFail("the server keeps answering that this upload is busy")
                                time.sleep(min(2 * busy_tries, 15))
                            else:
                                busy_tries = 0
                            off = new_off
                            fh.seek(off)
                            continue
                        if r.status in (201, 202):
                            off += n
                            self.out.progress(path, off, size, pstate)
                            if r.status == 201:
                                return self._upload_result(r)
                            continue
                        return self._upload_result(r)
                raise FileFail("upload ended without a final answer")
            except NetError as e:
                if self._backoff(net_tries, path, e):
                    net_tries += 1
                    continue
                raise FileFail(e.msg)

    @staticmethod
    def _upload_result(r):
        if r.status in (200, 201, 204):
            return True
        if r.status == 412:
            raise Exists412()
        if r.status == 413 or r.status == 507:
            raise FileFail("server refused: " + err_text(r))
        raise FileFail(err_text(r))


def _listdir(p):
    try:
        return os.listdir(p)
    except OSError:
        return []


# ---------------------------------------------------------------------------------------------
# executing a plan
def local_info(eng, path):
    fs = resolve_local(eng.dest, path)
    st = os.stat(fs)
    return {"path": path, "fs": fs, "size": st.st_size, "mtime_ns": st.st_mtime_ns, "mtime": st.st_mtime_ns // 1000000}


def record_downloaded(eng, sf, fs, hash_):
    st = os.stat(fs)
    h = hash_
    if not h:
        try:
            h = rc.hash_file(fs)[0]
        except OSError:
            h = None
    eng.state.set_entry(sf["path"], st.st_size, st.st_mtime_ns // 1000000, h, base=h, origin="downloaded")
    eng.state.save()


class LateLocal(Exception):
    """A local file exists at the target that the plan did not know about."""


def local_matches_base(fs, base):
    if not base:
        return False
    try:
        return rc.hash_file(fs)[0] == base
    except OSError:
        return False


def late_local(eng, a, model, results, stats, pending, sf):
    """The planned download found a local file it must not replace: keep both (30 section 6)."""
    path, key = a["path"], a["path"].lower()
    lf = local_info(eng, path)
    h = eng.local_hash(lf)
    if sf.get("hash") and h == sf["hash"]:
        record_downloaded(eng, sf, lf["fs"], h)       # the same file arrived by other means
        results.append({"path": path, "op": a["op"], "ok": True, "error": None})
        return
    model["locals"][key] = lf
    model["files"][key]["l"] = lf
    cr = eng.conflict_rename(model, path)
    if "needs_you" in cr:
        raise FileFail("NEEDS_YOU: " + cr["needs_you"])
    eng.out.say("%s appeared here after planning; keeping both" % path)
    do_conflict(eng, dict(a, op="conflict", moves=cr["moves"], kind=cr["kind"]), model, results, stats, pending)


def do_get(eng, a, model, results, stats, pending=None):
    key = a["path"].lower()
    sf = model["sfiles"][key]
    m = model["files"][key]
    fs = m["l"]["fs"] if m["l"] else resolve_local(eng.dest, sf["path"])
    pending = pending if pending is not None else []
    if a["op"] == "update":
        # replace only when the local copy still equals the base we planned from
        if os.path.exists(fs) and not local_matches_base(fs, a.get("base_hash")):
            return late_local(eng, a, model, results, stats, pending, sf)
        create_only = False
    else:
        if os.path.lexists(fs):
            return late_local(eng, a, model, results, stats, pending, sf)
        create_only = True
    if a["reason"].startswith("removed"):
        eng.out.say("Fetching %s, which you removed on this device before" % sf["path"])
    try:
        h = eng.download(sf, fs, create_only)
    except LateLocal:
        return late_local(eng, a, model, results, stats, pending, sf)
    record_downloaded(eng, sf, fs, h)
    if key in eng.state.removed:
        eng.state.removed.pop(key, None)
        eng.state.save_removed()
    stats["files"] += 1
    stats["bytes"] += sf["size"]
    results.append({"path": a["path"], "op": a["op"], "ok": True, "error": None})


def do_conflict(eng, a, model, results, stats, pending):
    """Rename the local copy (or set), download the server copy to the original path(s)."""
    for old, new in a["moves"]:
        src = model["locals"][old.lower()]
        dst = resolve_local(eng.dest, new)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        os.rename(src["fs"], dst)
        h = eng.local_hash(src)
        eng.state.drop(old)
        st = os.stat(dst)
        eng.state.set_entry(new, st.st_size, st.st_mtime_ns // 1000000, h, origin="local")
        pending.append(new)
        eng.out.say("Kept your copy as %s" % new)
    eng.state.save()
    sf0 = model["sfiles"][a["path"].lower()]
    if a["kind"] == "set" and sf0.get("unit"):
        todo = [s for s in model["sfiles"].values() if s.get("unit") == sf0["unit"]]
    else:
        todo = [sf0]
    for sf in sorted(todo, key=lambda s: sheet_sort_key(s["path"])):
        fs = resolve_local(eng.dest, sf["path"])
        if os.path.exists(fs):
            continue
        h = eng.download(sf, fs)
        record_downloaded(eng, sf, fs, h)
        stats["files"] += 1
        stats["bytes"] += sf["size"]
    results.append({"path": a["path"], "op": "conflict", "ok": True, "error": None})


def do_pushes(eng, paths, results, stats, model_system):
    for path in sorted(set(paths), key=sheet_sort_key):
        try:
            lf = local_info(eng, path)
        except (OSError, FileFail) as e:
            results.append({"path": path, "op": "push", "ok": False, "error": str(e)})
            continue
        try:
            try:
                eng.upload(lf)
            except Exists412:
                resolve_push_race(eng, lf, results, stats)
                continue
            h = eng.local_hash(lf)
            eng.state.set_entry(path, lf["size"], lf["mtime"], h, base=h, origin="uploaded")
            eng.state.pushed.add(path.split("/")[0])
            eng.state.save()
            stats["up_files"] += 1
            stats["up_bytes"] += lf["size"]
            results.append({"path": path, "op": "push", "ok": True, "error": None})
        except FileFail as e:
            results.append({"path": path, "op": "push", "ok": False, "error": str(e)})


def resolve_push_race(eng, lf, results, stats):
    """412 on a create-only PUT: the path appeared on the server since the listing (30 section 6)."""
    path = lf["path"]
    system = path.split("/")[0]
    idx = eng.fetch_index([system])
    model = eng.build_model(idx, [system])
    m = model["files"].get(path.lower())
    if not m or not m["s"]:
        results.append({"path": path, "op": "push", "ok": False, "error": "server answered 412 but lists no such file"})
        return
    if m["cls"] in (SAME, SAME_UNVERIFIED):
        h = eng.local_hash(lf)
        eng.state.set_entry(path, lf["size"], lf["mtime"], h, base=h, origin="matched")
        eng.state.save()
        results.append({"path": path, "op": "push", "ok": True, "error": "already on the server"})
        return
    cr = eng.conflict_rename(model, path)
    if "needs_you" in cr:
        results.append({"path": path, "op": "push", "ok": False, "error": "NEEDS_YOU: " + cr["needs_you"]})
        return
    pending = []
    a = {"path": path, "moves": cr["moves"], "kind": cr["kind"]}
    do_conflict(eng, a, model, results, stats, pending)
    for new in sorted(pending, key=sheet_sort_key):
        try:
            nl = local_info(eng, new)
            eng.upload(nl)
            h = eng.local_hash(nl)
            eng.state.set_entry(new, nl["size"], nl["mtime"], h, base=h, origin="uploaded")
            eng.state.save()
            stats["up_files"] += 1
            stats["up_bytes"] += nl["size"]
            results.append({"path": new, "op": "push", "ok": True, "error": None})
        except (FileFail, Exists412, OSError) as e:
            results.append({"path": new, "op": "push", "ok": False, "error": str(e) or "exists on the server"})


def execute(eng, acts, model, push_ok):
    """Run a plan. Returns (results, stats)."""
    results = []
    stats = {"files": 0, "bytes": 0, "up_files": 0, "up_bytes": 0, "t0": time.time()}
    pending = []
    for a in eng.order_actions(acts):
        op = a["op"]
        if op == "skip":
            continue
        if op == "push":
            pending.append(a["path"])
            continue
        try:
            if op in ("get", "update"):
                do_get(eng, a, model, results, stats, pending if push_ok else [])
            elif op == "conflict":
                do_conflict(eng, a, model, results, stats, pending if push_ok else [])
        except FileFail as e:
            eng.out.err("failed: %s: %s" % (a["path"], e))
            results.append({"path": a["path"], "op": op, "ok": False, "error": str(e)})
        except OSError as e:
            eng.out.err("failed: %s: %s" % (a["path"], e))
            results.append({"path": a["path"], "op": op, "ok": False, "error": str(e.strerror or e)})
    if pending and push_ok:
        do_pushes(eng, pending, results, stats, None)
    elif pending:
        pass
    return results, stats


def summarize(eng, results, stats):
    failed = [r for r in results if not r["ok"]]
    dur = fmt_dur(time.time() - stats["t0"])
    if stats["files"] or not stats["up_files"]:
        eng.out.say("Fetched %d file%s (%s) in %s. %d failed." % (
            stats["files"], "" if stats["files"] == 1 else "s", fmt_size(stats["bytes"]), dur, len(failed)))
    if stats["up_files"]:
        eng.out.say("Uploaded %d file%s (%s) in %s." % (
            stats["up_files"], "" if stats["up_files"] == 1 else "s", fmt_size(stats["up_bytes"]), dur))
    for r in failed:
        eng.out.say("  failed: %s: %s" % (r["path"], r["error"]), force=True)
    return 1 if failed else 0


# ---------------------------------------------------------------------------------------------
# commands
def check_dest(cfg, dest):
    real = os.path.realpath(dest)
    bad = os.path.isdir(os.path.join(real, ".slot-server"))
    root = cfg.get("roms_root")
    if root:
        rr = os.path.realpath(root)
        if real == rr or real.startswith(rr + os.sep):
            bad = True
    if bad:
        raise CliError(2, "this is the server's own ROM folder (%s); choose another --to" % dest)


def new_engine(args, cfg, out, need_dest=True):
    finish_password(cfg, out)
    dest = cfg["dest"] or None
    if need_dest and not dest:
        raise CliError(2, "no destination: use --to DIR, SLOT_ROMS_DEST or [local] dest in config.ini")
    if dest:
        dest = os.path.abspath(os.path.expanduser(dest))
        check_dest(cfg, dest)
        if not args.dry_run and need_dest:
            os.makedirs(dest, exist_ok=True)
    http_ = Http(cfg, out)
    eng = Engine(cfg, out, http_, dest)
    return eng


def system_names(index):
    return sorted(set([s["name"] for s in index.get("systems", [])] +
                      [u["system"] for u in index.get("units", []) if u.get("system")]))


def shelf_names(name):
    """`name` and every other folder name of its shelf: what to ask the server's index for."""
    shelf = rc.platform_of(name)
    others = rc.SYSTEM_ALIASES[shelf] if shelf else ()
    return [name] + [n for n in others if n != name.lower()]


def resolve_system(index, name):
    """The server's own folder name for `name`: the exact name first, else the only folder of the
    same shelf (`md` finds `genesis`). Several such folders: the user has to name one."""
    names = system_names(index)
    for s in names:
        if s.lower() == name.lower():
            return s
    shelf = rc.platform_of(name)
    same = [s for s in names if shelf and rc.platform_of(s) == shelf]
    if len(same) == 1:
        return same[0]
    if same:
        raise CliError(4, "several folders on the server match %s: %s; name one of them" % (name, ", ".join(same)))
    raise CliError(4, "unknown system: %s (on the server: %s)" % (name, ", ".join(names) or "none"))


def note_unsynced(eng, typed, system):
    """Say so when a folder here has the typed name but the server's folder is another one."""
    if system.lower() == typed.lower() or not eng.dest:
        return
    for n in _listdir(eng.dest):
        if n.lower() == typed.lower() and os.path.isdir(os.path.join(eng.dest, n)):
            eng.out.say("note: %s on this machine is not synced; the server uses %s" % (n, system))


def unit_line(u):
    return "%s/%s" % (u["system"], u["title"])


def cmd_list(args, cfg, out):
    eng = new_engine(args, cfg, out, need_dest=False)
    scope = None
    idx = eng.fetch_index(None if not args.system else shelf_names(args.system))
    if args.system:
        scope = resolve_system(idx, args.system) if system_names(idx) else None
        if scope is None:
            raise CliError(4, "unknown system: %s" % args.system)
        note_unsynced(eng, args.system, scope)
    if args.local:
        return list_local(args, eng, idx, scope, out)
    systems = [scope] if scope else system_names(idx)
    if eng.dest:
        model = eng.build_model(idx, systems)
        parts = eng.part_paths()
        eng.state.save() if os.path.isdir(eng.state.dir) else None
    else:
        eng.set_rules(idx)
        model = None
        parts = set()
    rows = []
    units = list(model["units"]) if model else [dict(u) for u in idx["units"]]
    if args.hidden:
        if model:
            units += model["hidden_units"]
        else:
            hid = [f["path"] for f in idx["files"] if eng.ignore_of(f["path"]).ignored and "/" in f["path"]]
            hs = dict((f["path"].lower(), f) for f in idx["files"])
            for u in rc.group_units(hid, {}):
                u["size"] = sum(hs[f.lower()]["size"] for f in u["files"])
                u["hidden"] = True
                units.append(u)
    for u in sorted(units, key=lambda x: (x["system"].lower(), x["title"].lower(), x["id"])):
        if u.get("hidden"):
            mark = "hidden"
        elif model:
            mark = eng.unit_marker(model, u, parts)
        else:
            mark = ""
        rows.append((u, mark))
    if args.json:
        docs = []
        for u, mark in rows:
            d = dict(u)
            d["local"] = mark or None
            if args.files:
                d["file_info"] = [{"path": f, "class": (model["files"][f.lower()]["cls"] if model and f.lower() in model["files"] else None),
                                   "size": (model["sfiles"][f.lower()]["size"] if model and f.lower() in model["sfiles"] else None)}
                                  for f in u["files"]]
            docs.append(d)
        out.doc({"units": docs})
        return 0
    for u, mark in rows:
        out.say("%-8s %10s  %s%s" % (mark, fmt_size(u.get("size", 0)), unit_line(u),
                                     "" if u.get("kind") in (None, "single") else "  [%s, %d files]" % (u.get("kind", ""), len(u["files"]))))
        if args.files:
            for f in u["files"]:
                m = model["files"].get(f.lower()) if model else None
                sz = (m["s"]["size"] if m and m["s"] else 0)
                out.say("    %-18s %10s  %s" % (m["cls"].lower() if m else "", fmt_size(sz), f))
    out.say("%d unit%s" % (len(rows), "" if len(rows) == 1 else "s"))
    return 0


def list_local(args, eng, idx, scope, out):
    if not eng.dest:
        raise CliError(2, "list --local needs --to DIR")
    systems = [scope] if scope else None
    model = eng.build_model(idx, systems if systems else system_names(idx), local_systems=systems)
    locs = [m["l"] for m in model["files"].values() if m["l"]]
    paths = [l["path"] for l in locs]
    sheets = {}
    for l in locs:
        if _ext(l["path"]) in rc.SHEET_READ_EXTS:
            try:
                with open(l["fs"], "rb") as fh:
                    sheets[l["path"]] = fh.read(rc.SHEET_MAX_BYTES).decode("utf-8", "replace")
            except OSError:
                sheets[l["path"]] = ""
    names = {"SAME": "on server", "SAME_UNVERIFIED": "on server", UPDATED: "update", CONFLICT: "conflict",
             CHANGED_HERE: "conflict", GONE: "gone", NEW_HERE: "new", LOCAL_ONLY: "local only", IGNORED: "ignored"}
    rows = []
    for u in sorted(rc.group_units(paths, sheets), key=lambda x: (x["system"].lower(), x["title"].lower())):
        cl = set(names.get(model["files"][f.lower()]["cls"], "?") for f in u["files"])
        mark = cl.pop() if len(cl) == 1 else "mixed"
        size = sum(model["locals"][f.lower()]["size"] for f in u["files"])
        rows.append((u, mark, size))
    if args.json:
        out.doc({"units": [dict(u, size=s, server=m) for u, m, s in rows]})
        return 0
    for u, mark, size in rows:
        out.say("%-10s %10s  %s" % (mark, fmt_size(size), unit_line(u)))
    out.say("%d local unit%s" % (len(rows), "" if len(rows) == 1 else "s"))
    return 0


def device_summary(eng, name):
    r = eng.http.call("GET", "/slot-roms/_devices/%s/roms-status.json" % name)
    if r.status != 200:
        return None
    try:
        return json.loads(r.body.decode("utf-8"))
    except ValueError:
        return None


def cmd_status(args, cfg, out):
    eng = new_engine(args, cfg, out, need_dest=False)
    idx = eng.fetch_index(None, include_ignored=False, minimal=True, units=False)
    server = {"systems": [{"name": s["name"], "files": s.get("files", 0), "units": s.get("units", 0),
                           "bytes": s.get("bytes", 0)} for s in idx["systems"]],
              "complete": bool(idx.get("complete"))}
    server["files"] = sum(s["files"] for s in server["systems"])
    server["bytes"] = sum(s["bytes"] for s in server["systems"])
    local = None
    if eng.dest:
        names = system_names(idx)
        model = eng.build_model(eng.fetch_index(None, units=False), names, local_systems=None)
        counts = {}
        for m in model["files"].values():
            sysn = m["path"].split("/")[0]
            c = counts.setdefault(sysn.lower(), {"system": sysn, "same": 0, "missing": 0, "update": 0, "conflict": 0,
                                                 "new_here": 0, "removed_here": 0, "gone": 0, "ignored": 0, "bytes_here": 0})
            key = {SAME: "same", SAME_UNVERIFIED: "same", MISSING: "missing", UPDATED: "update", CONFLICT: "conflict",
                   CHANGED_HERE: "conflict", NEW_HERE: "new_here", REMOVED_HERE: "removed_here", GONE: "gone",
                   IGNORED: "ignored"}.get(m["cls"])
            if key:
                c[key] += 1
            if m["l"]:
                c["bytes_here"] += m["l"]["size"]
        local = {"dest": eng.dest, "systems": sorted(counts.values(), key=lambda c: c["system"].lower()),
                 "free_bytes": free_bytes(eng.dest)}
        eng.state.save() if os.path.isdir(eng.state.dir) else None
    devices = []
    if args.device:
        if not REQ_DEVICE_RE.match(args.device):
            raise CliError(2, "bad device name: %s" % args.device)
        st = device_summary(eng, args.device)
        reqs = read_queue(eng, args.device)
        devices.append({"device": args.device, "status": st, "requests": reqs})
    else:
        names = eng.propfind("/slot-roms/_devices/", "1") or []
        for seg, is_dir, _h in names:
            if is_dir and seg and seg != "_devices":
                devices.append({"device": seg, "status": device_summary(eng, seg)})
    if args.json:
        out.doc({"server": server, "local": local, "devices": devices})
        return 0
    out.say("Server %s: %d system%s, %d files, %s; index %s" % (
        cfg["url"], len(server["systems"]), "" if len(server["systems"]) == 1 else "s", server["files"],
        fmt_size(server["bytes"]), "complete" if server["complete"] else "still hashing"))
    for s in server["systems"]:
        out.say("  %-12s %6d files %6d units %10s" % (s["name"], s["files"], s["units"], fmt_size(s["bytes"])))
    if local:
        out.say("Here %s (free %s):" % (local["dest"], fmt_size(local["free_bytes"] or 0)))
        for c in local["systems"]:
            out.say("  %-12s same %d, missing %d, update %d, conflict %d, new here %d, removed here %d, gone %d (%s here)" % (
                c["system"], c["same"], c["missing"], c["update"], c["conflict"], c["new_here"], c["removed_here"],
                c["gone"], fmt_size(c["bytes_here"])))
    if args.device:
        d = devices[0]
        st = d["status"]
        if st is None:
            out.say("Device %s: no status file on the server yet" % d["device"])
        else:
            cur = st.get("current")
            out.say("Device %s: %s%s (updated %s)" % (d["device"], st.get("state", "?"),
                                                      " - " + st["reason"] if st.get("reason") else "", st.get("updated", "?")))
            if cur:
                out.say("  now: %s %s %s / %s" % (cur.get("op"), cur.get("path"), fmt_size(cur.get("bytes_done", 0)),
                                                  fmt_size(cur.get("bytes_total", 0))))
            out.say("  queued %d, done %d, failed %d" % (len(st.get("queued") or []), len(st.get("done") or []),
                                                         len(st.get("failed") or [])))
            for f in (st.get("failed") or [])[:10]:
                out.say("  failed: %s %s: %s" % (f.get("op"), f.get("path"), f.get("error")))
            for r in st.get("requests") or []:
                out.say("  request %s: %s %s" % (r.get("id"), r.get("state"), r.get("summary", "")))
        for r in d["requests"] or []:
            out.say("  pending %s: %s %s" % (r.get("id"), r.get("op"), json.dumps(r.get("args"))))
    else:
        for d in devices:
            st = d["status"] or {}
            out.say("Device %-12s %s (updated %s)" % (d["device"], st.get("state", "no status"), st.get("updated", "?")))
    return 0


def pick_units(eng, args, idx, query, out):
    """Match `query` on the server index (30 section 3). Returns the chosen units, or raises CliError."""
    sysnames = system_names(idx)
    best, ids = rc.match_units(idx["units"], query, sysnames)
    if not ids:
        q = query.strip().replace("\\", "/").strip("/").lower()
        eng.set_rules(idx)
        for f in idx["files"]:
            fl = f["path"].lower()
            if fl == q or fl.rsplit(".", 1)[0] == q:
                res = eng.ignore_of(f["path"])
                if res.ignored:
                    raise CliError(8, "%s is ignored (%s)" % (f["path"], res.rule.label() if res.rule else "reserved"))
        raise CliError(4, "no match for %r" % query)
    byid = dict((u["id"], u) for u in idx["units"])
    cands = sorted([byid[i] for i in ids], key=lambda u: (u["title"].lower(), u["primary"].lower()))
    if args.pick is not None:
        if not 1 <= args.pick <= len(cands):
            raise CliError(2, "--pick %d is out of range (1-%d)" % (args.pick, len(cands)))
        return [cands[args.pick - 1]]
    if len(cands) > 1 and not args.all:
        if args.json:
            out.doc({"ambiguous": [{"unit": u["id"], "title": u["title"], "system": u["system"], "size": u["size"]}
                                   for u in cands]})
        else:
            out.say("%d games match %r; use a longer query, the exact path, --pick N or --all:" % (len(cands), query),
                    force=True)
            for i, u in enumerate(cands, 1):
                out.say("  %d. %-50s %10s  (%s)" % (i, u["primary"], fmt_size(u["size"]), u["title"]), force=True)
        raise _Ambiguous()
    return cands


class _Ambiguous(CliError):
    def __init__(self):
        CliError.__init__(self, 3, "")


def finish_run(eng, args, acts, model, push_ok, unit_notes=()):
    results, stats = execute(eng, acts, model, push_ok)
    eng.state.save() if os.path.isdir(eng.state.dir) or results else None
    code = summarize(eng, results, stats)
    if args.json:
        doc = eng.plan_doc(acts)
        doc["results"] = results
        out_doc = doc
        eng.out.doc(out_doc)
    return code


def cmd_get(args, cfg, out):
    eng = new_engine(args, cfg, out)
    query = " ".join(args.query)
    idx = eng.fetch_index()
    units = pick_units(eng, args, idx, query, out)
    systems = sorted(set(u["system"] for u in units))
    model = eng.build_model(idx, systems)
    acts = eng.plan_actions(model, units, "get")
    for u in units:
        if u.get("missing"):
            out.say("note: %s lists files that are not on the server: %s" % (u["title"], ", ".join(u["missing"])))
    todo = [a for a in acts if a["op"] != "skip"]
    if not todo:
        out.say("Nothing to fetch: already here.")
        if args.json:
            out.doc(dict(eng.plan_doc(acts), results=[]))
        return 0
    eng.print_plan(acts)
    eng.print_totals(acts)
    if args.dry_run:
        if args.json:
            out.doc(eng.plan_doc(acts))
        return 0
    return finish_run(eng, args, acts, model, False)


def cmd_missing(args, cfg, out):
    eng = new_engine(args, cfg, out)
    eng.include_removed = args.include_removed
    idx = eng.fetch_index(None if not args.system else shelf_names(args.system))
    systems = system_names(idx)
    if args.system:
        systems = [resolve_system(idx, args.system)]
        note_unsynced(eng, args.system, systems[0])
    model = eng.build_model(idx, systems)
    eng.detect_removed(model, systems)
    units = [u for u in model["units"]]
    chosen = []
    removed_units = 0
    for u in units:
        cl = [model["files"][f.lower()]["cls"] for f in u["files"] if f.lower() in model["files"]]
        if MISSING in cl or (args.include_removed and REMOVED_HERE in cl):
            chosen.append(u)
        elif REMOVED_HERE in cl:
            removed_units += 1
    acts = [a for a in eng.plan_actions(model, chosen, "missing") if a["op"] == "get"]
    total = sum(a["size"] for a in acts)
    if not chosen:
        out.say("Nothing missing.")
    for u in chosen:
        sz = sum(a["size"] for a in acts if a["unit"] == u["id"])
        out.say("%10s  %s" % (fmt_size(sz), unit_line(u)))
    if removed_units:
        out.say("removed on this device: %d (use --include-removed to fetch them)" % removed_units)
    doc = dict(eng.plan_doc(acts), units=[{"unit": u["id"], "system": u["system"], "title": u["title"]} for u in chosen])
    if not chosen or args.dry_run:
        if args.json:
            out.doc(doc)
        return 0
    prompt = "Fetch %d game%s (%s)?" % (len(chosen), "" if len(chosen) == 1 else "s", fmt_size(total))
    if not args.yes:
        if not is_interactive():
            out.say("(not fetching: no terminal; add --yes)")
            if args.json:
                out.doc(doc)
            return 0
        if ask(prompt + " [y/N]") != "y":
            return 0
    return finish_run(eng, args, acts, model, False)


def cmd_sync(args, cfg, out):
    eng = new_engine(args, cfg, out)
    idx = eng.fetch_index(shelf_names(args.system))
    if system_names(idx):
        system = resolve_system(idx, args.system)
        note_unsynced(eng, args.system, system)
    elif os.path.isdir(os.path.join(eng.dest, args.system)):
        system = args.system       # a new system folder: only --push can put something there
    else:
        raise CliError(4, "unknown system: %s" % args.system)
    model = eng.build_model(idx, [system])
    eng.detect_removed(model, [system])
    acts = eng.plan_actions(model, None, "sync", push=args.push)
    gone = [m for m in model["files"].values() if m["cls"] == GONE]
    shown = [a for a in acts]
    eng.print_plan(shown)
    eng.print_totals(shown)
    if gone:
        out.say("%d file%s no longer on the server (kept here)" % (len(gone), "" if len(gone) == 1 else "s"))
    if args.dry_run:
        if args.json:
            out.doc(eng.plan_doc(acts))
        return 0
    push_ok = False
    pushes = [a for a in acts if a["op"] == "push"]
    if args.push and (pushes or any(a["op"] == "conflict" for a in acts)):
        push_ok = True
        if system.lower() not in set(x.lower() for x in eng.state.pushed) and not args.yes:
            n = len(pushes)
            size = sum(a["size"] for a in pushes)
            if not is_interactive():
                out.say("(not pushing: first push for %s needs a terminal answer or --yes)" % system)
                push_ok = False
            else:
                ans = ask("First push for %s: upload %d file%s (%s)? [y/N/k = keep on this machine only]" % (
                    system, n, "" if n == 1 else "s", fmt_size(size)))
                if ans == "k":
                    for a in pushes:
                        eng.state.local_only.add(a["path"].lower())
                    eng.state.save()
                    push_ok = False
                elif ans != "y":
                    push_ok = False
    if not push_ok:
        acts = [a for a in acts if a["op"] != "push"]
    return finish_run(eng, args, acts, model, push_ok)


def check_device(eng, device, out):
    """A request for a name no device uses is never read. One that differs only in spaces, _ or case from a
    device that has reported is refused with its right name; any other unknown name is warned about."""
    try:
        listed = eng.propfind("/slot-roms/_devices/", "1") or []
    except CliError:
        return
    known = sorted(seg for seg, is_dir, _h in listed if is_dir and seg and seg != "_devices")
    if device in known or not known:
        return

    def plain(n):
        return n.replace("_", " ").strip().lower()

    near = [n for n in known if plain(n) == plain(device)]
    if near:
        raise CliError(2, "no device is called %r: it is %r" % (device, near[0]))
    out.say("Warning: no device called %r has reported yet (known: %s). The request waits until one does."
            % (device, ", ".join(known)))


def post_request(eng, device, op, rargs, yes):
    body = json.dumps({"op": op, "args": rargs, "yes": bool(yes), "dry_run": False,
                       "from": eng.cfg["device_name"], "note": ""}).encode("utf-8")
    r = eng.http.call("POST", "/slot-roms/_requests/%s.json" % device,
                      {"Content-Type": "application/json", "Content-Length": str(len(body))}, body=body)
    if r.status in (404, 405, 501):
        raise CliError(6, "the server has no request queue (needs the newer save_server.py)")
    if r.status == 400 and op == "report":
        raise CliError(6, "the server does not know the report request: update save_server.py "
                          "(copy the new one over the running one and restart it)")
    if r.status == 507:
        raise CliError(6, "the queue for %s is full (200 requests)" % device)
    if r.status not in (200, 201):
        raise CliError(6, "server refused the request: " + err_text(r))
    try:
        return json.loads(r.body.decode("utf-8")).get("id")
    except ValueError:
        raise CliError(6, "the server's answer to the request was not JSON")


def cmd_request(args, cfg, out):
    if not REQ_DEVICE_RE.match(args.device):
        raise CliError(2, "bad device name %r (letters, digits, . _ - up to 40)" % args.device)
    eng = new_engine(args, cfg, out, need_dest=False)
    posts = []
    if args.rop == "get":
        idx = eng.fetch_index()
        units = pick_units(eng, args, idx, " ".join(args.query), out)
        posts = [("get", {"query": u["primary"], "all": False}) for u in units]
    else:
        idx = eng.fetch_index(None, include_ignored=False, minimal=True, units=False)
        if args.rop == "sync":
            posts = [("sync", {"system": resolve_system(idx, args.system)})]
        else:
            posts = [("missing", {"system": resolve_system(idx, args.system) if args.system else None})]
    ids = []
    if not args.dry_run:
        check_device(eng, args.device, out)
    for op, rargs in posts:
        if args.dry_run:
            out.say("would post to %s: %s %s%s" % (args.device, op, json.dumps(rargs), " (yes)" if args.yes else ""))
            continue
        rid = post_request(eng, args.device, op, rargs, args.yes)
        ids.append(rid)
        out.say("Posted request %s to %s: %s %s" % (rid, args.device, op, json.dumps(rargs)))
    if args.json:
        out.doc({"id": ids[0] if len(ids) == 1 else None, "ids": ids})
    return 0


def read_queue(eng, device):
    r = eng.http.call("GET", "/slot-roms/_requests/%s.json" % device)
    if r.status != 200:
        return []
    try:
        return json.loads(r.body.decode("utf-8")).get("requests") or []
    except ValueError:
        return []


def cmd_requests(args, cfg, out):
    if not REQ_DEVICE_RE.match(args.device):
        raise CliError(2, "bad device name %r" % args.device)
    eng = new_engine(args, cfg, out, need_dest=False)
    pending = read_queue(eng, args.device)
    st = device_summary(eng, args.device)
    outcomes = (st or {}).get("requests") or []
    if args.json:
        out.doc({"device": args.device, "pending": pending, "outcomes": outcomes})
        return 0
    out.say("%d pending request%s for %s" % (len(pending), "" if len(pending) == 1 else "s", args.device))
    for r in pending:
        out.say("  %s  %s %s%s  (from %s at %s)" % (r.get("id"), r.get("op"), json.dumps(r.get("args")),
                                                     " yes" if r.get("yes") else "", r.get("from"), r.get("at")))
    for r in outcomes:
        out.say("  outcome %s: %s %s" % (r.get("id"), r.get("state"), r.get("summary", "")))
    return 0


# ---------------------------------------------------------------------------------------------
# report: a device's status and Debug Log (the device writes slot-saves/_logs/<device>/)
def report_device(name):
    """The device's folder and queue name, as the app derives it (RomSyncPlan.sanitizeDevice)."""
    dev = "".join(c for c in name if c.isascii() and (c.isalnum() or c in " ._-")).strip()[:24].strip()
    if not REQ_DEVICE_RE.match(dev) or not dev.strip("."):
        raise CliError(2, "bad device name %r (letters, digits, spaces, . _ -)" % name)
    return dev


def printable(v):
    """Text from the device, safe for a terminal: control and format characters are escaped."""
    return "".join(c.encode("unicode_escape").decode("ascii") if unicodedata.category(c)[0] == "C"
                   or c in "\u2028\u2029" else c for c in str(v))


def _dict(v):
    return v if isinstance(v, dict) else {}


def _list(v):
    return v if isinstance(v, list) else []


def read_report(eng, device):
    """(status document, its bytes), or None when there is no readable status.json."""
    r = eng.http.call("GET", "/slot-saves/_logs/%s/status.json" % device)
    if r.status == 404:
        return None
    if r.status != 200:
        raise NetError("cannot read the report: " + err_text(r))
    try:
        doc = json.loads(r.body.decode("utf-8"))
    except ValueError:
        return None
    return (doc, r.body) if isinstance(doc, dict) else None


def still_queued(eng, device, rid):
    """False only when the queue was read and no longer holds the request."""
    r = eng.http.call("GET", "/slot-roms/_requests/%s.json" % device)
    if r.status == 404:
        return False
    if r.status != 200:
        return True
    try:
        reqs = json.loads(r.body.decode("utf-8"))["requests"]
        return any(_dict(x).get("id") == rid for x in reqs)
    except (ValueError, KeyError, TypeError):
        return True


def wait_report(eng, device, rid, wait):
    """The answer to request `rid`, or None after `wait` seconds."""
    deadline = time.monotonic() + wait
    failed = None
    while True:
        if "report_poll" in HOOKS:
            HOOKS["report_poll"]()
        try:
            got = read_report(eng, device)
            if got and got[0].get("request_id") == rid:
                return got
            if not still_queued(eng, device, rid):
                got = read_report(eng, device)   # written just before the entry was cleared
                if got and got[0].get("request_id") == rid:
                    return got
                msg = ("The device answered without a report: Answer Debug Requests is off there, "
                       "or its slot. is older than test21.")
                try:
                    said = [x.get("summary") for x in _list(_dict(device_summary(eng, device)).get("requests"))
                            if _dict(x).get("id") == rid and x.get("summary")]
                except NetError:
                    said = []
                if said:
                    msg += " (The device says: %s)" % printable(said[-1])
                raise CliError(1, msg)
            failed = None
        except NetError as e:
            failed = e                           # a short outage does not end the wait
        left = deadline - time.monotonic()
        if left <= 0:
            if failed:
                raise failed
            return None
        time.sleep(min(REPORT_POLL, left))


def save_report(eng, device, doc, raw, out_dir, logs):
    """Write status.json and the logs it lists into a new <out_dir>/<device>-<time>/."""
    files = [("status.json", raw)]
    listed = [_dict(x).get("name") for x in _list(doc.get("logs"))]
    for name in REPORT_LOGS:
        if logs and name in listed:
            r = eng.http.call("GET", "/slot-saves/_logs/%s/%s" % (device, name))
            if r.status == 200:
                files.append((name, r.body))
            else:
                eng.out.err("warning: %s could not be fetched: %s" % (name, err_text(r)))
    stem = os.path.join(os.path.abspath(os.path.expanduser(out_dir or ".")),
                        "%s-%s" % (device, time.strftime("%Y%m%d-%H%M%S")))
    folder, n = stem, 1
    try:
        os.makedirs(os.path.dirname(stem), exist_ok=True)
        while True:
            try:
                os.mkdir(folder)
                break
            except FileExistsError:
                n += 1
                folder = "%s-%d" % (stem, n)
        for name, data in files:
            with open(os.path.join(folder, name), "xb") as fh:
                fh.write(data)
    except OSError as e:
        raise CliError(1, "cannot save the report under %s: %s" % (out_dir or ".", e.strerror or e))
    return folder, [name for name, _ in files]


def report_lines(device, doc):
    """A short summary of status.json (version 1); unknown or missing fields are left out."""
    cloud, roms = _dict(doc.get("cloud")), _dict(doc.get("roms"))
    lines = ["Report from %s (%s, app %s), written %s" % (
        device, doc.get("model", "?"), doc.get("app_version", "?"), doc.get("generated", "?"))]
    if cloud.get("known") is False:
        lines.append("Cloud Saves: slot. was not open, only stored values are given")
    lines.append("Cloud Saves: icon %s: %s" % (cloud.get("icon", "?"), cloud.get("why", "?")))
    if cloud.get("trouble"):
        lines.append("  trouble: %s" % cloud["trouble"])
    waiting = _list(cloud.get("waiting"))
    lines.append("Waiting: %d" % len(waiting) if waiting else "Waiting: nothing listed")
    for w in waiting[:10]:
        w = _dict(w)
        lines.append("  %s %s: %s" % (w.get("kind", "?"), w.get("game", "?"), w.get("why", "?")))
    if len(waiting) > 10:
        lines.append("  ... and %d more" % (len(waiting) - 10))
    queue = _dict(roms.get("queue"))
    state = "ROM Sync: %s" % roms.get("state", "?")
    for key in ("reason", "wait"):
        if roms.get(key):
            state += ", %s" % roms[key]
    lines.append(state)
    lines.append("Queue: %s open, %s failed; %d need you" % (
        queue.get("open", "?"), queue.get("failed", "?"), len(_list(roms.get("needs_you")))))
    modes = _dict(roms.get("modes"))
    lines.append("Modes: %s" % (", ".join("%s=%s" % (k, modes[k]) for k in sorted(modes)) or "none listed"))
    return [printable(x) for x in lines]


def cmd_report(args, cfg, out):
    device = report_device(args.device)
    if args.wait < 0:
        raise CliError(2, "--wait must be 0 or more seconds")
    logs = not args.no_logs
    eng = new_engine(args, cfg, out, need_dest=False)
    if args.dry_run:
        out.say("would %s %s" % ("fetch the last report of" if args.last else "post a report request to", device))
        return 0
    rid = None
    if args.last:
        got = read_report(eng, device)
        if not got:
            raise CliError(4, "there is no report from %s yet" % device)
    else:
        check_device(eng, device, out)
        rid = post_request(eng, device, "report", {"logs": logs}, False)
        out.say("Posted report request %s to %s." % (rid, device))
        if args.wait == 0:
            out.say("Fetch the answer later with --last.")
            if args.json:
                out.doc({"device": device, "id": rid})
            return 0
        out.say("Waiting up to %s for the answer..." % fmt_dur(args.wait))
        got = wait_report(eng, device, rid, args.wait)
        if not got:
            raise CliError(1, "Not answered yet. slot. answers while it is open on the shelf. "
                              "Run again with --last.")
    doc, raw = got
    folder, files = save_report(eng, device, doc, raw, args.out, logs)
    for line in report_lines(device, doc):
        out.say(line)
    out.say("Saved %s to %s" % (", ".join(files), folder), force=True)
    if args.json:
        out.doc({"device": device, "id": rid or doc.get("request_id"), "dir": folder, "files": files,
                 "status": doc})
    return 0


def server_rules_text(args, cfg, out):
    """The server layer for `ignore`; falls back to none (with a warning) when the server is not reachable."""
    try:
        finish_password(cfg, out)
        eng = Engine(cfg, out, Http(cfg, out), None)
        idx = eng.fetch_index(["-"], include_ignored=False, minimal=True, units=False)
        sr = idx.get("server_rules") or {}
        return sr.get("text") or "", sr.get("errors") or []
    except CliError as e:
        out.err("warning: server rules not loaded (%s); using built-in and device rules only" % e.msg)
        return "", []


def norm_ignore_path(p):
    p = p.replace("\\", "/")
    is_dir = p.endswith("/")
    p = p.strip("/")
    if p.lower().startswith("slot-roms/"):
        p = p[len("slot-roms/"):]
    return p, is_dir


def ignore_sentence(path, res):
    def where(rule):
        return "%s rule line %d (%s)" % (rule.source, rule.line, rule.text)
    if res.reserved:
        return "%s: skipped (reserved for slot)" % path
    if res.ignored and res.via:
        return ("%s: skipped because folder %s is skipped by %s. A ! rule cannot bring back a file inside a "
                "skipped folder; use %s/* instead." % (path, res.via, where(res.rule), res.via))
    if res.ignored:
        return "%s: skipped by %s" % (path, where(res.rule))
    if res.rule is not None:
        return "%s: kept: %s brings it back" % (path, where(res.rule))
    return "%s: kept (no rule matches)" % path


def cmd_ignore(args, cfg, out):
    text, errors = server_rules_text(args, cfg, out)
    if args.iop == "test":
        path, is_dir = norm_ignore_path(args.path)
        is_dir = is_dir or args.dir
        rules = rc.layered_rules(text, cfg["ignore_text"])
        res = rc.ignore_check(rules, path, is_dir)
        if args.json:
            d = res.as_dict()
            d["path"] = path
            d["sentence"] = ignore_sentence(path, res)
            out.doc(d)
        else:
            out.say(ignore_sentence(path, res), force=True)
        return 0
    layers = [("built-in", rc.BUILTIN_RULES), ("server", text), ("device", cfg["ignore_text"])]
    doc = []
    for name, body in layers:
        parsed = rc.parse_ignore(body, name)
        doc.append({"layer": name, "rules": [{"line": r.line, "text": r.text} for r in parsed.rules],
                    "errors": parsed.errors + (list(errors) if name == "server" else [])})
    if args.json:
        out.doc({"layers": doc})
        return 0
    for d in doc:
        out.say("[%s]" % d["layer"], force=True)
        for r in d["rules"]:
            out.say("  %3d  %s" % (r["line"], r["text"]), force=True)
        for e in d["errors"]:
            out.say("  error: %s" % e, force=True)
    return 0


# ---------------------------------------------------------------------------------------------
# command line
def add_globals(p, top):
    d = None if top else argparse.SUPPRESS
    p.add_argument("--dry-run", action="store_true", default=False if top else d, help="print the plan, change nothing")
    p.add_argument("--json", action="store_true", default=False if top else d, help="machine output (one JSON document on stdout)")
    p.add_argument("--to", default=None if top else d, metavar="DIR", help="local folder (default: [local] dest)")
    p.add_argument("--config", default=None if top else d, metavar="PATH", help="config file (default: config.ini beside the script)")
    p.add_argument("--url", default=None if top else d, help="server address (no /slot-roms)")
    p.add_argument("--user", default=None if top else d)
    p.add_argument("--ignore", action="append", default=None if top else d, metavar="RULE", help="extra device ignore rule (repeatable)")
    p.add_argument("-q", "--quiet", action="store_true", default=False if top else d)
    p.add_argument("-v", "--verbose", action="store_true", default=False if top else d)


def build_parser():
    ap = argparse.ArgumentParser(prog="slot-roms", description="list, fetch and request ROMs from the slot ROM Sync server")
    add_globals(ap, True)
    sub = ap.add_subparsers(dest="cmd")
    sub.required = True

    def sp(name, **kw):
        p = sub.add_parser(name, **kw)
        add_globals(p, False)
        return p
    p = sp("list", help="units on the server (or --local)")
    p.add_argument("system", nargs="?")
    p.add_argument("--files", action="store_true")
    p.add_argument("--hidden", action="store_true")
    p.add_argument("--local", action="store_true")
    p = sp("status", help="server, local and device status")
    p.add_argument("--device")
    p = sp("get", help="download a game")
    p.add_argument("query", nargs="+")
    p.add_argument("--all", action="store_true")
    p.add_argument("--pick", type=int)
    p = sp("missing", help="fetch what the server has and --to lacks")
    p.add_argument("system", nargs="?")
    p.add_argument("--yes", action="store_true")
    p.add_argument("--include-removed", action="store_true")
    p = sp("sync", help="download missing, apply updates, keep both on conflict")
    p.add_argument("system")
    p.add_argument("--push", action="store_true", help="also upload new local files")
    p.add_argument("--yes", action="store_true")
    p = sp("request", help="post a request to a device")
    p.add_argument("device")
    rs = p.add_subparsers(dest="rop")
    rs.required = True
    q = rs.add_parser("get")
    q.add_argument("query", nargs="+")
    q.add_argument("--all", action="store_true")
    q.add_argument("--pick", type=int)
    q.add_argument("--yes", action="store_true")
    q = rs.add_parser("missing")
    q.add_argument("system", nargs="?")
    q.add_argument("--yes", action="store_true")
    q = rs.add_parser("sync")
    q.add_argument("system")
    q.add_argument("--yes", action="store_true")
    for x in rs.choices.values():
        add_globals(x, False)
    p = sp("report", help="ask a device for its status and Debug Log")
    p.add_argument("device")
    p.add_argument("--no-logs", action="store_true", help="status only")
    p.add_argument("--wait", type=int, default=600, metavar="SECONDS", help="how long to wait (default 600; 0 only asks)")
    p.add_argument("--out", metavar="DIR", help="save into DIR/<device>-<time>/ (default: this folder)")
    p.add_argument("--last", action="store_true", help="fetch the last answer without asking again")
    p = sp("requests", help="pending requests and outcomes for a device")
    p.add_argument("device")
    p = sp("ignore", help="ignore rule tools")
    isub = p.add_subparsers(dest="iop")
    isub.required = True
    t = isub.add_parser("test")
    t.add_argument("path")
    t.add_argument("--dir", action="store_true")
    add_globals(t, False)
    s = isub.add_parser("show")
    add_globals(s, False)
    return ap


COMMANDS = {"list": cmd_list, "status": cmd_status, "get": cmd_get, "missing": cmd_missing, "sync": cmd_sync,
            "request": cmd_request, "requests": cmd_requests, "ignore": cmd_ignore,
            "report": cmd_report}


def main(argv=None, env=None):
    env = os.environ if env is None else env
    ap = build_parser()
    try:
        args = ap.parse_args(argv)
    except SystemExit as e:
        return 2 if e.code not in (0, None) else 0
    out = Out(args.json, args.quiet, args.verbose)
    try:
        cfg = load_config(args, env, out)
        out.add_secret(cfg["password"])
        if args.verbose:
            out.err("config: %s url=%s user=%s password=%s dest=%s" % (
                cfg["_path"] or "(none)", cfg["url"], cfg["user"], "(set)" if cfg["password"] else "(none)", cfg["dest"]))
        return COMMANDS[args.cmd](args, cfg, out)
    except _Ambiguous:
        return 3
    except CliError as e:
        if e.msg:
            out.err("error: %s" % e.msg)
        return e.code
    except KeyboardInterrupt:
        out.err("interrupted; part files are kept and the next run resumes")
        return 130


if __name__ == "__main__":
    sys.exit(main())
