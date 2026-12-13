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
import hmac
import os
import secrets
import shutil
import sys
import threading
import time
from email.utils import formatdate
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote, unquote, urlsplit
from xml.sax.saxutils import escape

TMP_PREFIX = ".upload-"
ALLOW = "OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, COPY"
REALM = "slot-saves"
QUOTA_TTL = 60  # seconds the data-dir size is cached (walking a big tree on every PROPFIND would be wasteful)
QUOTA_URLS = ("/", "/slot-saves")
LOCK = threading.Lock()  # serialises every mutation so the conditional checks are atomic
# Largest accepted upload. Saves are at most 2 MiB; resume states (slot 3.0.18, under
# slot-saves/_states/) at most 64 MiB on the client (StateLimits.MAX_STATE_BYTES), so 80 MiB
# leaves headroom. Bodies are streamed to a temp file, never held in memory.
DEFAULT_MAX_MB = 80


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


class SaveServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, root, users, max_bytes):
        super().__init__(addr, Handler)
        self.root = os.path.realpath(root)
        self.users = users          # {user: sha1 digest bytes}; empty dict + no_auth False means nobody gets in
        self.no_auth = False
        self.quiet = False
        self.max_bytes = max_bytes
        self._etags = {}            # path -> (mtime_ns, size, etag)
        self._etag_lock = threading.Lock()
        self._quota = None          # (monotonic time, bytes)
        self._quota_lock = threading.Lock()

    def quota_used(self):
        """Total bytes of regular files under the data root (upload temp files excluded), cached for QUOTA_TTL s."""
        now = time.monotonic()
        with self._quota_lock:
            if self._quota is not None and now - self._quota[0] < QUOTA_TTL:
                return self._quota[1]
        total = 0
        for dirpath, dirnames, filenames in os.walk(self.root):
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

    def etag_for(self, path):
        st = os.stat(path)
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
        fs = os.path.join(self.server.root, *parts) if parts else self.server.root
        real = os.path.realpath(fs)
        if real != self.server.root and not real.startswith(self.server.root + os.sep):
            raise HttpError(403, "outside root")
        return fs, "/" + "/".join(parts)

    def _read_body(self, sink=None):
        """Read the request body (Content-Length or chunked). Writes to `sink` or returns bytes. 413 over cap."""
        cap = self.server.max_bytes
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
                "PUT": self.h_put, "MKCOL": self.h_mkcol, "COPY": self.h_copy,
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

    def _prop_entry(self, fs, url, quota=False):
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
            props.append("<D:getetag>%s</D:getetag>" % escape(self.server.etag_for(fs)))
        return ("<D:response><D:href>%s</D:href><D:propstat><D:prop>%s</D:prop>"
                "<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>") % (escape(href), "".join(props))

    def h_propfind(self):
        body = self._read_body()  # body (allprop/prop) is otherwise ignored: the fixed property set is always returned
        fs, url = self._resolve(self.path)
        depth = self.headers.get("Depth", "infinity").strip().lower()
        if depth not in ("0", "1"):
            raise HttpError(403, "Depth must be 0 or 1")
        if not os.path.exists(fs):
            raise HttpError(404, "not found")
        # RFC 4331 quota properties, on the root collection when the request names them, and always on
        # Depth 0 of slot-saves/ (a client that sends no body, or rclone-style probing, still gets them).
        quota = os.path.isdir(fs) and (b"quota-" in body or (depth == "0" and url == "/slot-saves"))
        out = [self._prop_entry(fs, url, quota and url in QUOTA_URLS)]
        if depth == "1" and os.path.isdir(fs):
            for name in sorted(os.listdir(fs)):
                if name.startswith(TMP_PREFIX):
                    continue
                child = os.path.join(fs, name)
                try:
                    out.append(self._prop_entry(child, url.rstrip("/") + "/" + name))
                except OSError:
                    continue
        xml = '<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">%s</D:multistatus>' % "".join(out)
        self._send(207, xml.encode("utf-8"), ctype='application/xml; charset="utf-8"')

    def h_get(self):
        self._read_body()
        fs, _ = self._resolve(self.path)
        if not os.path.exists(fs):
            raise HttpError(404, "not found")
        if os.path.isdir(fs):
            raise HttpError(405, "is a collection", {"Allow": ALLOW})
        etag = self.server.etag_for(fs)
        st = os.stat(fs)
        hdrs = {"ETag": etag, "Last-Modified": rfc1123(st.st_mtime)}
        inm = self.headers.get("If-None-Match")
        if inm:
            kind, tags = parse_etags(inm)
            if kind == "*" or etag in tags:
                self._send(304, headers=hdrs)
                return
        self.send_response(200)
        for k, v in hdrs.items():
            self.send_header(k, v)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(st.st_size))
        self.end_headers()
        if self.command != "HEAD":
            with open(fs, "rb") as fh:
                shutil.copyfileobj(fh, self.wfile, 1 << 16)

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

    def h_put(self):
        fs, url = self._resolve(self.path)
        if url == "/":
            raise HttpError(405, "cannot PUT the root", {"Allow": ALLOW})
        parent = os.path.dirname(fs)
        if not os.path.isdir(parent):
            raise HttpError(409, "parent collection missing")
        if os.path.isdir(fs):
            raise HttpError(405, "is a collection", {"Allow": ALLOW})
        # cheap early check so a failing precondition does not make the client upload for nothing
        tmp = os.path.join(parent, TMP_PREFIX + secrets.token_hex(8))
        try:
            with open(tmp, "wb") as sink:
                self._read_body(sink)
            with LOCK:
                self._check_preconditions(fs)
                existed = os.path.isfile(fs)
                os.replace(tmp, fs)
            etag = self.server.etag_for(fs)
            self._send(204 if existed else 201, headers={"ETag": etag})
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)  # our own temp file only

    def h_mkcol(self):
        body = self._read_body()
        if body:
            raise HttpError(415, "MKCOL body not supported")
        fs, url = self._resolve(self.path)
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
                    os.replace(tmp, dst)  # dst did not exist (checked under LOCK): nothing is replaced
            finally:
                if os.path.exists(tmp):
                    os.unlink(tmp)
        self._send(201)


def main(argv=None):
    ap = argparse.ArgumentParser(description="slot cloud-saves WebDAV server (stdlib)")
    ap.add_argument("root", nargs="?", help="data directory served as the WebDAV root (created if missing)")
    ap.add_argument("--bind", default="127.0.0.1", help="address (default 127.0.0.1; use tailscale serve for HTTPS)")
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--htpasswd", help="htpasswd file with {SHA} lines")
    ap.add_argument("--user")
    ap.add_argument("--password")
    ap.add_argument("--no-auth", action="store_true", help="testing only: accept anyone")
    ap.add_argument("--max-mb", type=int, default=DEFAULT_MAX_MB,
                    help="largest accepted upload in MiB (default %d: 64 MiB save states + headroom)" % DEFAULT_MAX_MB)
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
    srv = SaveServer((a.bind, a.port), a.root, users, a.max_mb << 20)
    srv.no_auth = a.no_auth
    if a.bind not in ("127.0.0.1", "::1", "localhost"):
        sys.stderr.write("WARNING: listening on %s without TLS. Prefer 127.0.0.1 + tailscale serve.\n" % a.bind)
    sys.stderr.write("serving %s on http://%s:%d/\n" % (srv.root, a.bind, srv.server_address[1]))
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
