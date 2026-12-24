#!/usr/bin/env python3
"""Tests for save_server.py. Run:  python3 -I test_save_server.py   (stdlib only, temp dir, loopback port)."""
import base64
import email.utils
import hashlib
import http.client
import io
import os
import re
import sys
import tempfile
import threading
import time
import unittest
import xml.etree.ElementTree as ET
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import save_server  # noqa: E402

AUTH = {"Authorization": "Basic " + base64.b64encode(b"test:secret").decode()}


def start(root, **kw):
    users = {"test": hashlib.sha1(b"secret").digest()}
    srv = save_server.SaveServer(("127.0.0.1", 0), root, users, kw.get("max_bytes", 1 << 20))
    srv.quiet = True
    # most tests here write saves without a precondition; SavePreconditions and Fixtures run strict
    srv.allow_unconditional_saves = not kw.get("strict", False)
    t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True)
    t.start()
    return srv


def etag(b):
    return '"sha256-%s"' % hashlib.sha256(b).hexdigest()


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.srv = start(self.tmp.name)
        self.port = self.srv.server_address[1]

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        self.tmp.cleanup()

    def req(self, method, path, body=None, headers=None, auth=True):
        h = dict(AUTH) if auth else {}
        h.update(headers or {})
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        c.request(method, path, body=body, headers=h)
        r = c.getresponse()
        data = r.read()
        c.close()
        return r, data

    def put(self, path, data, **h):
        return self.req("PUT", path, data, h)

    def mk(self, path):
        r, _ = self.req("MKCOL", path)
        self.assertEqual(r.status, 201)


class Methods(Base):
    def test_options(self):
        r, _ = self.req("OPTIONS", "/")
        self.assertEqual(r.status, 200)
        self.assertEqual(r.getheader("DAV"), "1")
        for m in ("PROPFIND", "PUT", "MKCOL", "COPY", "GET"):
            self.assertIn(m, r.getheader("Allow"))
        self.assertNotIn("DELETE", r.getheader("Allow"))
        self.assertNotIn("MOVE", r.getheader("Allow"))

    def test_auth(self):
        r, _ = self.req("GET", "/", auth=False)
        self.assertEqual(r.status, 401)
        self.assertIn("Basic", r.getheader("WWW-Authenticate"))
        r, _ = self.req("GET", "/", headers={"Authorization": "Basic " + base64.b64encode(b"test:wrong").decode()}, auth=False)
        self.assertEqual(r.status, 401)
        r, _ = self.req("GET", "/", headers={"Authorization": "Basic " + base64.b64encode(b"nobody:secret").decode()}, auth=False)
        self.assertEqual(r.status, 401)
        r, _ = self.req("GET", "/", headers={"Authorization": "Basic !!!"}, auth=False)
        self.assertEqual(r.status, 401)
        r, _ = self.req("OPTIONS", "/", auth=False)
        self.assertEqual(r.status, 401)

    def test_put_get_head_roundtrip_binary(self):
        data = bytes(range(256)) * 50
        r, _ = self.put("/a.srm", data)
        self.assertEqual((r.status, r.getheader("ETag")), (201, etag(data)))
        r, body = self.req("GET", "/a.srm")
        self.assertEqual((r.status, body, r.getheader("ETag")), (200, data, etag(data)))
        self.assertTrue(r.getheader("Last-Modified"))
        r, body = self.req("HEAD", "/a.srm")
        self.assertEqual((r.status, body, r.getheader("Content-Length")), (200, b"", str(len(data))))
        self.assertEqual(r.getheader("ETag"), etag(data))
        r, _ = self.req("GET", "/a.srm", headers={"If-None-Match": etag(data)})
        self.assertEqual(r.status, 304)
        r, _ = self.req("GET", "/missing")
        self.assertEqual(r.status, 404)

    def test_etag_follows_content_not_mtime(self):
        self.put("/a", b"one")
        e1 = self.req("HEAD", "/a")[0].getheader("ETag")
        self.put("/a", b"two")
        e2 = self.req("HEAD", "/a")[0].getheader("ETag")
        self.assertNotEqual(e1, e2)
        self.put("/b", b"two")
        self.assertEqual(self.req("HEAD", "/b")[0].getheader("ETag"), e2)

    def test_put_preconditions(self):
        r, _ = self.put("/a", b"1", **{"If-None-Match": "*"})
        self.assertEqual(r.status, 201)
        r, _ = self.put("/a", b"2", **{"If-None-Match": "*"})
        self.assertEqual(r.status, 412)
        self.assertEqual(self.req("GET", "/a")[1], b"1")
        r, _ = self.put("/a", b"2", **{"If-Match": etag(b"nope")})
        self.assertEqual(r.status, 412)
        r, _ = self.put("/a", b"2", **{"If-Match": etag(b"1")})
        self.assertEqual(r.status, 204)
        r, _ = self.put("/a", b"3", **{"If-Match": "W/" + etag(b"2") + ', "x"'})
        self.assertEqual(r.status, 204)
        r, _ = self.put("/a", b"4", **{"If-Match": "*"})
        self.assertEqual(r.status, 204)
        r, _ = self.put("/new", b"4", **{"If-Match": "*"})   # If-Match on a missing file fails
        self.assertEqual(r.status, 412)
        self.assertEqual(self.req("GET", "/new")[0].status, 404)
        r, _ = self.put("/a", b"5", **{"If-None-Match": etag(b"4")})
        self.assertEqual(r.status, 412)
        self.assertEqual(os.listdir(self.tmp.name), ["a"])  # no temp files left behind

    def test_put_race_only_one_wins(self):
        self.put("/a", b"base")
        results = []

        def go(i):
            r, _ = self.put("/a", b"w%d" % i, **{"If-Match": etag(b"base")})
            results.append(r.status)
        ts = [threading.Thread(target=go, args=(i,)) for i in range(8)]
        [t.start() for t in ts]
        [t.join() for t in ts]
        self.assertEqual(sorted(results), [204] + [412] * 7)

    def test_put_errors(self):
        r, _ = self.put("/no/parent.srm", b"x")
        self.assertEqual(r.status, 409)
        self.mk("/d/")
        r, _ = self.put("/d", b"x")
        self.assertEqual(r.status, 405)
        r, _ = self.put("/", b"x")
        self.assertEqual(r.status, 405)

    def test_put_too_large(self):
        # Announce an oversize body but do not send it: the server must answer 413 from the headers
        # alone. (Sending the whole body raced with the server closing the socket: BrokenPipe.)
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        c.putrequest("PUT", "/big")
        for k, v in AUTH.items():
            c.putheader(k, v)
        c.putheader("Content-Length", str((1 << 20) + 1))
        c.endheaders()
        r = c.getresponse()
        r.read()
        c.close()
        self.assertEqual(r.status, 413)
        self.assertEqual(self.req("GET", "/big")[0].status, 404)
        self.assertEqual(os.listdir(self.tmp.name), [])

    def test_default_cap_takes_a_64_mib_state(self):
        self.assertGreaterEqual(save_server.DEFAULT_MAX_MB << 20, 64 << 20)

    def test_large_state_put_streams_and_round_trips(self):
        # A save state far over the client's 4 MiB response cap: stored by streaming, ETag = content hash.
        srv = start(self.tmp.name, max_bytes=save_server.DEFAULT_MAX_MB << 20)
        try:
            port = srv.server_address[1]
            for p in ("/slot-saves", "/slot-saves/_states", "/slot-saves/_states/mGBA"):
                c = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
                c.request("MKCOL", p, headers=AUTH)
                self.assertIn(c.getresponse().status, (201, 405))
                c.close()
            body = os.urandom(1 << 20) * 9  # 9 MiB
            h = dict(AUTH)
            h["If-None-Match"] = "*"
            c = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
            c.request("PUT", "/slot-saves/_states/mGBA/Big.state.auto", body=body, headers=h)
            r = c.getresponse()
            r.read()
            c.close()
            self.assertEqual(r.status, 201)
            self.assertEqual(r.getheader("ETag"), etag(body))
            c = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
            c.request("GET", "/slot-saves/_states/mGBA/Big.state.auto", headers=AUTH)
            r = c.getresponse()
            got = r.read()
            c.close()
            self.assertEqual(got, body)
            # replacing it needs the right If-Match, as for saves
            h = dict(AUTH)
            h["If-Match"] = '"sha256-0"'
            c = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
            c.request("PUT", "/slot-saves/_states/mGBA/Big.state.auto", body=b"x" * 10, headers=h)
            r = c.getresponse()
            r.read()
            c.close()
            self.assertEqual(r.status, 412)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_put_chunked(self):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        c.request("PUT", "/chunk.srm", body=iter([b"hello ", b"chunked ", b"world"]), headers=AUTH, encode_chunked=True)
        r = c.getresponse()
        r.read()
        c.close()
        self.assertEqual(r.status, 201)
        self.assertEqual(self.req("GET", "/chunk.srm")[1], b"hello chunked world")

    def test_mkcol(self):
        self.mk("/slot-saves/")
        r, _ = self.req("MKCOL", "/slot-saves/")
        self.assertEqual(r.status, 405)
        r, _ = self.req("MKCOL", "/x/y/")
        self.assertEqual(r.status, 409)
        r, _ = self.req("MKCOL", "/z/", body=b"<x/>", headers={"Content-Type": "text/xml"})
        self.assertEqual(r.status, 415)

    def test_propfind(self):
        self.mk("/c/")
        self.put("/c/Game [1a2b3c4d].srm".replace(" ", "%20").replace("[", "%5B").replace("]", "%5D"), b"12345")
        self.put("/c/Tom%20%26%20Jerry.srm", b"xy")
        r, body = self.req("PROPFIND", "/c/", headers={"Depth": "1"})
        self.assertEqual(r.status, 207)
        ns = {"D": "DAV:"}
        root = ET.fromstring(body)
        hrefs = [e.text for e in root.findall("D:response/D:href", ns)]
        self.assertEqual(hrefs, ["/c/", "/c/Game%20%5B1a2b3c4d%5D.srm", "/c/Tom%20%26%20Jerry.srm"])
        resp = root.findall("D:response", ns)
        self.assertIsNotNone(resp[0].find(".//D:resourcetype/D:collection", ns))
        self.assertEqual(resp[1].find(".//D:getcontentlength", ns).text, "5")
        self.assertEqual(resp[1].find(".//D:getetag", ns).text, etag(b"12345"))
        self.assertTrue(resp[1].find(".//D:getlastmodified", ns).text.endswith("GMT"))
        r, body = self.req("PROPFIND", "/c/", headers={"Depth": "0"})
        self.assertEqual(len(ET.fromstring(body).findall("D:response", ns)), 1)
        r, _ = self.req("PROPFIND", "/c/nope", headers={"Depth": "0"})
        self.assertEqual(r.status, 404)
        r, _ = self.req("PROPFIND", "/c/", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 403)
        r, _ = self.req("PROPFIND", "/c/")
        self.assertEqual(r.status, 403)

    def test_propfind_hides_temp_files(self):
        self.mk("/c/")
        open(os.path.join(self.tmp.name, "c", ".upload-deadbeef"), "w").close()
        r, body = self.req("PROPFIND", "/c/", headers={"Depth": "1"})
        self.assertNotIn(b".upload-", body)
        r, _ = self.req("GET", "/c/.upload-deadbeef")
        self.assertEqual(r.status, 400)

    def test_copy(self):
        self.mk("/a/")
        self.mk("/v/")
        self.put("/a/f.srm", b"data")
        r, _ = self.req("COPY", "/a/f.srm", headers={"Destination": "http://host.ts.net/v/f.1.srm", "Overwrite": "F"})
        self.assertEqual(r.status, 201)
        self.assertEqual(self.req("GET", "/v/f.1.srm")[1], b"data")
        self.assertEqual(self.req("GET", "/a/f.srm")[1], b"data")
        r, _ = self.req("COPY", "/a/f.srm", headers={"Destination": "/v/f.1.srm", "Overwrite": "F"})
        self.assertEqual(r.status, 412)
        self.put("/a/f.srm", b"newer")
        # COPY never replaces a file, with Overwrite: T or without the header (M6)
        for hdrs in ({"Destination": "/v/f.1.srm"}, {"Destination": "/v/f.1.srm", "Overwrite": "T"}):
            r, _ = self.req("COPY", "/a/f.srm", headers=hdrs)
            self.assertEqual(r.status, 412)
            self.assertEqual(self.req("GET", "/v/f.1.srm")[1], b"data")
        r, _ = self.req("COPY", "/a/f.srm", headers={"Destination": "/v/f.2.srm", "Overwrite": "T"})
        self.assertEqual(r.status, 201)  # a new name is fine whatever Overwrite says
        self.assertEqual(self.req("GET", "/v/f.2.srm")[1], b"newer")
        r, _ = self.req("COPY", "/a/missing", headers={"Destination": "/v/x"})
        self.assertEqual(r.status, 404)
        r, _ = self.req("COPY", "/a/f.srm", headers={"Destination": "/nodir/x"})
        self.assertEqual(r.status, 409)
        r, _ = self.req("COPY", "/a/f.srm")
        self.assertEqual(r.status, 400)
        r, _ = self.req("COPY", "/a/f.srm", headers={"Destination": "/a/f.srm"})
        self.assertEqual(r.status, 403)
        r, _ = self.req("COPY", "/a/", headers={"Destination": "/a/inner/"})
        self.assertEqual(r.status, 403)

    def test_client_precondition_probe(self):
        # what CloudProbe sends: create-only twice; the second must be refused
        self.mk("/slot-saves/")
        self.mk("/slot-saves/_devices/")
        r, _ = self.put("/slot-saves/_devices/.probe", b"p", **{"If-None-Match": "*"})
        self.assertEqual(r.status, 201)
        r, _ = self.put("/slot-saves/_devices/.probe", b"p", **{"If-None-Match": "*"})
        self.assertEqual(r.status, 412)

    def test_move_refused(self):
        self.mk("/a/")
        self.put("/a/f", b"1")
        self.put("/a/g", b"2")
        for hdrs in ({"Destination": "/a/h", "Overwrite": "F"}, {"Destination": "/a/g"}, {"Destination": "/a/g", "Overwrite": "T"}, {}):
            r, _ = self.req("MOVE", "/a/f", headers=hdrs)
            self.assertEqual(r.status, 405)
            self.assertNotIn("MOVE", r.getheader("Allow"))
            self.assertNotIn("DELETE", r.getheader("Allow"))
        self.assertEqual(self.req("GET", "/a/f")[1], b"1")
        self.assertEqual(self.req("GET", "/a/g")[1], b"2")
        self.assertEqual(self.req("GET", "/a/h")[0].status, 404)

    def test_delete_refused(self):
        self.put("/a", b"keep")
        for p in ("/a", "/"):
            r, _ = self.req("DELETE", p)
            self.assertEqual(r.status, 405)
            self.assertNotIn("DELETE", r.getheader("Allow"))
        self.assertEqual(self.req("GET", "/a")[1], b"keep")
        r, _ = self.req("DELETE", "/a", auth=False)
        self.assertEqual(r.status, 401)

    def test_unknown_methods(self):
        for m in ("PROPPATCH", "LOCK", "POST", "PATCH"):
            r, _ = self.req(m, "/")
            self.assertEqual(r.status, 405, m)

    def test_traversal(self):
        outside = os.path.join(os.path.dirname(self.tmp.name), "outside-secret.txt")
        with open(outside, "w") as fh:
            fh.write("s")
        try:
            for p in ("/../outside-secret.txt", "/%2e%2e/outside-secret.txt", "/a/../../outside-secret.txt",
                      "/a/%2e%2e/%2e%2e/x", "/%2e%2e%2foutside-secret.txt", "/a%5c..%5cx", "/a%00b"):
                r, _ = self.req("GET", p)
                self.assertIn(r.status, (400, 403), p)
            r, _ = self.put("/../evil", b"x")
            self.assertIn(r.status, (400, 403))
            self.mk("/d/")
            r, _ = self.req("COPY", "/d/", headers={"Destination": "/../evil/"})
            self.assertIn(r.status, (400, 403))
            self.assertFalse(os.path.exists(os.path.join(os.path.dirname(self.tmp.name), "evil")))
        finally:
            os.unlink(outside)

    def test_symlink_escape_refused(self):
        outdir = tempfile.mkdtemp()
        try:
            with open(os.path.join(outdir, "f"), "w") as fh:
                fh.write("s")
            os.symlink(outdir, os.path.join(self.tmp.name, "link"))
            r, _ = self.req("GET", "/link/f")
            self.assertEqual(r.status, 403)
        finally:
            os.unlink(os.path.join(outdir, "f"))
            os.rmdir(outdir)

    def test_unicode_name(self):
        self.mk("/c/")
        self.put("/c/%E3%83%9D%E3%82%B1%E3%83%A2%E3%83%B3.srm", b"u")
        r, body = self.req("PROPFIND", "/c/", headers={"Depth": "1"})
        self.assertIn(b"/c/%E3%83%9D%E3%82%B1%E3%83%A2%E3%83%B3.srm", body)

    def test_keepalive_after_error(self):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        c.request("GET", "/x", headers=AUTH)
        r = c.getresponse()
        r.read()
        c.request("PUT", "/x", body=b"abc", headers=AUTH)
        r = c.getresponse()
        r.read()
        self.assertEqual(r.status, 201)
        c.close()


class ReplaceRetry(Base):
    """2e: on Windows os.replace raises PermissionError while the destination is open elsewhere."""

    def flaky(self, failures):
        real, calls = os.replace, []

        def fake(src, dst):
            calls.append(dst)
            if len(calls) <= failures:
                raise PermissionError(13, "in use")
            return real(src, dst)
        return calls, mock.patch.object(save_server.os, "replace", fake)

    def test_put_and_copy_succeed_after_retries(self):
        calls, patch = self.flaky(3)
        with patch:
            self.assertEqual(self.put("/a.srm", b"one")[0].status, 201)
        self.assertEqual(len(calls), 4)
        calls, patch = self.flaky(save_server.REPLACE_RETRIES)
        with patch:
            self.assertEqual(self.req("COPY", "/a.srm", headers={"Destination": "/b.srm"})[0].status, 201)
        self.assertEqual(len(calls), save_server.REPLACE_RETRIES + 1)
        self.assertEqual(self.req("GET", "/b.srm")[1], b"one")

    def test_error_surfaces_and_temp_is_removed(self):
        self.put("/a.srm", b"old")
        calls, patch = self.flaky(10 ** 6)
        with patch, mock.patch("sys.stderr", io.StringIO()):
            self.assertEqual(self.put("/a.srm", b"new")[0].status, 500)
        self.assertEqual(len(calls), save_server.REPLACE_RETRIES + 1)
        self.assertEqual(os.listdir(self.tmp.name), ["a.srm"])
        self.assertEqual(self.req("GET", "/a.srm")[1], b"old")


class SavePreconditions(Base):
    """2d: a PUT under slot-saves/ without If-Match / If-None-Match: * is refused with 428."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.srv = start(self.tmp.name, strict=True)
        self.port = self.srv.server_address[1]
        for d in ("/slot-saves", "/slot-saves/GBA", "/slot-saves/_devices"):
            self.mk(d)
        self.path = os.path.join(self.tmp.name, "slot-saves", "GBA", "a.srm")

    def test_bare_put_is_428_for_new_and_existing(self):
        self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"new")[0].status, 428)
        self.assertFalse(os.path.exists(self.path))
        self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"one", **{"If-None-Match": "*"})[0].status, 201)
        for h in ({}, {"If-None-Match": '"sha256-other"'}):
            self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"two", **h)[0].status, 428, h)
        with open(self.path, "rb") as fh:
            self.assertEqual(fh.read(), b"one")
        self.assertEqual(os.listdir(os.path.dirname(self.path)), ["a.srm"])

    def test_conditional_puts_are_unchanged(self):
        self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"one", **{"If-None-Match": "*"})[0].status, 201)
        self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"x", **{"If-None-Match": "*"})[0].status, 412)
        self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"x", **{"If-Match": etag(b"zzz")})[0].status, 412)
        self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"two", **{"If-Match": etag(b"one")})[0].status, 204)

    def test_other_spellings_are_saves_too(self):
        os.symlink("slot-saves", os.path.join(self.tmp.name, "SLOT-S~1"))
        for p in ("/SLOT-SAVES/GBA/a.srm", "/slot-saves./a", "/slot-saves%20/a", "/SLOT-S~1/GBA/a.srm",
                  "/slot-saves/_devices"):
            self.assertEqual(self.put(p, b"x")[0].status, 428, p)

    def test_device_files_and_paths_outside_slot_saves_need_none(self):
        for p in ("/slot-saves/_devices/odin.json", "/slot-saves/_devices/.probe", "/other.txt"):
            self.assertEqual(self.put(p, b"{}")[0].status, 201, p)
            self.assertEqual(self.put(p, b"[]")[0].status, 204, p)

    def test_flag_restores_the_old_behaviour(self):
        seen = []

        def fake_serve(srv_self, *a, **k):
            seen.append(srv_self.allow_unconditional_saves)
        with mock.patch.object(save_server.SaveServer, "serve_forever", fake_serve), \
                mock.patch("sys.stderr", io.StringIO()):
            for extra in ([], ["--allow-unconditional-saves"]):
                save_server.main([self.tmp.name, "--user", "u", "--password", "p", "--port", "0"] + extra)
        self.assertEqual(seen, [False, True])
        self.srv.allow_unconditional_saves = True
        self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"one")[0].status, 201)
        self.assertEqual(self.put("/slot-saves/GBA/a.srm", b"two")[0].status, 204)


class Htpasswd(unittest.TestCase):
    def test_make_and_load(self):
        line = save_server.make_htpasswd_line("andrew", "pw")
        self.assertEqual(line, "andrew:{SHA}" + base64.b64encode(hashlib.sha1(b"pw").digest()).decode())
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "htpasswd")
            with open(p, "w") as fh:
                fh.write("# c\n" + line + "\nbob:$2y$05$abcdefghijklmnopqrstuv\n")
            users = save_server.load_htpasswd(p)
        self.assertEqual(list(users), ["andrew"])
        self.assertEqual(users["andrew"], hashlib.sha1(b"pw").digest())

    def test_known_sha_vector(self):  # matches `htpasswd -nbs test secret`
        self.assertEqual(save_server.make_htpasswd_line("test", "secret"), "test:{SHA}5en6G6MezRroT3XKqkdPOmY/BfQ=")


class QuotaAndDate(Base):
    NS = {"D": "DAV:"}

    def props(self, path, depth, body=None):
        r, data = self.req("PROPFIND", path, body, {"Depth": depth})
        self.assertEqual(r.status, 207)
        return ET.fromstring(data).findall("D:response", self.NS)[0], data

    def test_quota_on_root_when_requested(self):
        self.mk("/slot-saves/")
        self.put("/slot-saves/a.srm", b"12345")
        self.put("/slot-saves/b.srm", b"xyz")
        body = b'<?xml version="1.0"?><propfind xmlns="DAV:"><prop><quota-used-bytes/><quota-available-bytes/></prop></propfind>'
        resp, _ = self.props("/", "0", body)
        self.assertEqual(resp.find(".//D:quota-used-bytes", self.NS).text, "8")
        free = int(resp.find(".//D:quota-available-bytes", self.NS).text)
        self.assertGreater(free, 0)
        self.assertEqual(free // (1 << 20), save_server.shutil.disk_usage(self.tmp.name).free // (1 << 20))
        resp, data = self.props("/", "0")   # not requested: not sent
        self.assertNotIn(b"quota-", data)

    def test_quota_always_on_slot_saves_depth0(self):
        self.mk("/slot-saves/")
        self.put("/slot-saves/a.srm", b"1234")
        resp, _ = self.props("/slot-saves/", "0")
        self.assertEqual(resp.find(".//D:quota-used-bytes", self.NS).text, "4")
        self.assertIsNotNone(resp.find(".//D:quota-available-bytes", self.NS))
        _, data = self.req("PROPFIND", "/slot-saves/", headers={"Depth": "1"})
        self.assertNotIn(b"quota-", data)                # Depth 1 listing without a request: unchanged
        _, data = self.req("PROPFIND", "/slot-saves/", b"<propfind xmlns='DAV:'><prop><quota-used-bytes/></prop></propfind>",
                           {"Depth": "1"})
        self.assertEqual(data.count(b"<D:quota-used-bytes>"), 1)   # only on the collection itself, not its children
        self.mk("/slot-saves/GBA/")
        _, data = self.req("PROPFIND", "/slot-saves/GBA/", headers={"Depth": "0"})
        self.assertNotIn(b"quota-", data)

    def test_start_removes_only_old_temp_files_of_its_own(self):
        root = os.path.join(self.tmp.name, "again")
        roms = os.path.join(self.tmp.name, "roms-elsewhere")
        old = time.time() - save_server.TMP_MAX_AGE - 60
        own = ".upload-0123456789abcdef"

        def mk(*parts, when=old):
            p = os.path.join(*parts)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "wb") as fh:
                fh.write(b"x")
            os.utime(p, (when, when))
            return p

        gone = [mk(root, "slot-saves", "GBA", own), mk(root, "slot-roms", "gba", own), mk(roms, "psx", own)]
        kept = [mk(root, "slot-saves", "GBA", ".upload-fedcba9876543210", when=time.time()),   # may still be written
                mk(root, "slot-saves", "GBA", ".upload-notes"), mk(root, "slot-saves", "GBA", own + ".srm"),
                mk(root, "slot-saves", "GBA", "Game.srm"), mk(roms, "psx", "Game.chd")]
        srv = save_server.SaveServer(("127.0.0.1", 0), root, {}, 1 << 20, roms_root=roms, hash_workers=0)
        try:
            srv.quiet = True
            end = time.time() + 5
            while time.time() < end and any(os.path.exists(p) for p in gone):
                time.sleep(0.02)
            self.assertEqual([p for p in gone if os.path.exists(p)], [])
            self.assertEqual([p for p in kept if not os.path.exists(p)], [])
        finally:
            srv.server_close()

    def test_quota_used_ignores_temp_files_and_is_cached(self):
        self.mk("/slot-saves/")
        self.put("/slot-saves/a.srm", b"1234")
        with open(os.path.join(self.tmp.name, "slot-saves", ".upload-x"), "wb") as fh:
            fh.write(b"9" * 100)
        self.assertEqual(self.srv.quota_used(), 4)
        self.put("/slot-saves/b.srm", b"123456")
        self.assertEqual(self.srv.quota_used(), 4)       # cached for QUOTA_TTL
        self.srv._quota = (self.srv._quota[0] - save_server.QUOTA_TTL - 1, 4)
        self.assertEqual(self.srv.quota_used(), 10)      # expired: recomputed

    def test_date_header_is_rfc7231_and_current(self):
        for method, path, auth in (("GET", "/", True), ("GET", "/", False), ("OPTIONS", "/", True),
                                   ("PROPFIND", "/", True), ("GET", "/missing", True)):
            r, _ = self.req(method, path, headers={"Depth": "0"}, auth=auth)
            d = r.getheader("Date")
            self.assertIsNotNone(d, (method, path, r.status))
            self.assertRegex(d, r"^(Mon|Tue|Wed|Thu|Fri|Sat|Sun), \d{2} (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) \d{4} \d{2}:\d{2}:\d{2} GMT$")
            t = email.utils.parsedate_to_datetime(d)
            self.assertLess(abs(t.timestamp() - time.time()), 5)
        self.put("/f.srm", b"x")
        r, _ = self.req("GET", "/f.srm", headers={"If-None-Match": etag(b"x")})
        self.assertEqual(r.status, 304)
        self.assertIsNotNone(r.getheader("Date"))


class Fixtures(Base):
    """Replays fixtures/*.http in name order against one fresh server."""

    def run_fixture(self, name, text):
        head, _, exp = text.partition("\n### EXPECT\n")
        head = head[:-1] if head.endswith("\n") else head
        req_head, _, body = head.partition("\n\n")
        lines = req_head.split("\n")
        method, path, _ = lines[0].split(" ")
        headers = {}
        for ln in lines[1:]:
            if ln.strip():
                k, _, v = ln.partition(":")
                headers[k.strip()] = v.strip()
        headers.pop("Host", None)
        data = body.encode() if body else None
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        c.putrequest(method, path, skip_host=False)
        for k, v in headers.items():
            c.putheader(k, v)
        c.endheaders(data)
        r = c.getresponse()
        got = r.read()
        c.close()
        for ln in exp.strip().split("\n"):
            key, _, val = ln.partition(": ")
            if key == "status":
                self.assertEqual(r.status, int(val), name)
            elif key == "header":
                if " = " in val:
                    hn, _, hv = val.partition(" = ")
                    self.assertEqual(r.getheader(hn), hv, name + " " + hn)
                else:
                    self.assertIsNotNone(r.getheader(val), name + " " + val)
            elif key == "body":
                self.assertEqual(got.decode(), val, name)
            elif key == "body-contains":
                self.assertIn(val, got.decode(), name)
            else:
                self.fail("bad expectation %r in %s" % (ln, name))

    def test_replay(self):
        # strict (the server default), except the two fixtures that are bare PUTs: the Kotlin client test
        # matches them header for header, so they stay as they are and replay with the legacy flag
        d = os.path.join(HERE, "fixtures")
        names = sorted(n for n in os.listdir(d) if n.endswith(".http"))
        self.assertGreaterEqual(len(names), 20)
        for n in names:
            with open(os.path.join(d, n), "r", encoding="utf-8", newline="") as fh:
                self.srv.allow_unconditional_saves = n.startswith(("19-", "21-"))
                self.run_fixture(n, fh.read())


class Test5SavesNames(Base):
    """test5 review: the trailing dot/space refusal belongs to /slot-roms only; saves behave as in 3.0.23."""

    def test_saves_accept_trailing_dot_and_space_like_3_0_23(self):
        self.mk("/slot-saves")
        self.mk("/slot-saves/_versions")
        r, _ = self.req("MKCOL", "/slot-saves/_versions/Game%20(USA).")
        self.assertEqual(r.status, 201)
        r, _ = self.put("/slot-saves/x.", b"a")
        self.assertEqual(r.status, 201)
        r, _ = self.put("/slot-saves/y%20", b"b")
        self.assertEqual(r.status, 201)
        r, _ = self.put("/slot-saves/c:d.srm", b"c")  # 3.0.23 had no colon rule for saves either
        self.assertNotEqual(r.status, 403)

    def test_rom_library_aliases_stay_refused(self):
        for p in ("/slot-roms./psx/a.bin", "/SLOT-ROMS%20/psx/a.bin", "/slot-roms/psx./a.bin",
                  "/slot-roms/psx/a.bin.", "/slot-roms/psx/a.bin%20", "/slot-roms/psx/a:b.bin"):
            r, _ = self.put(p, b"x", **{"If-None-Match": "*"})
            self.assertEqual(r.status, 403, p)


if __name__ == "__main__":
    unittest.main(verbosity=1)
