#!/usr/bin/env python3
"""Tests for the slot-roms root of save_server.py (WP-1). Run:  python3 -I test_roms_server.py
stdlib only, temp dirs, loopback port. Large files are sparse (only the sampled blocks are written)."""
import base64
import hashlib
import http.client
import importlib.util
import json
import os
import re
import shutil
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import romsync_common  # noqa: E402
import save_server  # noqa: E402

AUTH = {"Authorization": "Basic " + base64.b64encode(b"test:secret").decode()}
MIB = 1 << 20


def find_spec_dir():
    d = HERE
    for _ in range(6):
        cand = os.path.join(d, "docs", "rom-sync-spec")
        if os.path.isdir(cand):
            return cand
        d = os.path.dirname(d)
    return None


def start(root, **kw):
    users = {"test": hashlib.sha1(b"secret").digest()}
    max_bytes = kw.pop("max_bytes", 1 << 20)
    kw.setdefault("hash_workers", 0)
    kw.setdefault("roms_init", True)  # most tests start on an empty --roms-root; RootSentinel does not
    strict = kw.pop("strict", False)  # saves preconditions are tested in test_save_server.py
    srv = save_server.SaveServer(("127.0.0.1", 0), root, users, max_bytes, **kw)
    srv.quiet = True
    srv.allow_unconditional_saves = not strict
    threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True).start()
    return srv


def stop(srv):
    srv.shutdown()
    srv.server_close()


def sha_etag(b):
    return '"sha256-%s"' % hashlib.sha256(b).hexdigest()


def pat(off, n):
    return bytes((j % 251) for j in range(off, off + n))


def write_sparse(path, size):
    """A file of `size` bytes holding the vector pattern only in the 16 sampled blocks (rest is a hole)."""
    with open(path, "wb") as fh:
        for off in romsync_common.samp1_offsets(size):
            fh.seek(off)
            fh.write(pat(off, romsync_common.SAMPLE_BLOCK))
        fh.truncate(size)


def wr(path, data, mode="wb"):
    with open(path, mode) as fh:
        fh.write(data)


def rd(path, mode="rb"):
    with open(path, mode) as fh:
        return fh.read()


def wait_complete(srv, timeout=10):
    end = time.time() + timeout
    while time.time() < end:
        if srv.rom_hash_state()["complete"]:
            return True
        time.sleep(0.02)
    return False


class RomsBase(unittest.TestCase):
    server_kw = {}

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = os.path.join(self.tmp.name, "data")
        self.roms = os.path.join(self.tmp.name, "roms")  # --roms-root elsewhere
        os.makedirs(self.data)
        os.makedirs(self.roms)
        self.srv = start(self.data, roms_root=self.roms, **self.server_kw)
        self.port = self.srv.server_address[1]

    def tearDown(self):
        stop(self.srv)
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

    def create(self, path, data, **h):
        h.setdefault("If-None-Match", "*")
        return self.req("PUT", path, data, h)

    def mk(self, path):
        r, _ = self.req("MKCOL", path)
        self.assertEqual(r.status, 201, path)


class Mapping(RomsBase):
    def test_root_mapping_and_listing(self):
        self.mk("/slot-roms/psx")
        r, _ = self.create("/slot-roms/psx/a.bin", b"rom")
        self.assertEqual(r.status, 201)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "a.bin")), b"rom")
        self.assertEqual(os.listdir(self.data), [".slot-server"])  # only the sentinel record
        self.mk("/slot-saves")
        self.assertEqual(self.req("PUT", "/slot-saves/a.srm", b"s")[0].status, 201)
        self.assertTrue(os.path.isfile(os.path.join(self.data, "slot-saves", "a.srm")))
        r, body = self.req("PROPFIND", "/", headers={"Depth": "1"})
        self.assertEqual(r.status, 207)
        self.assertIn(b"/slot-roms/", body)
        self.assertIn(b"/slot-saves/", body)
        r, body = self.req("GET", "/slot-roms/psx/a.bin")
        self.assertEqual((r.status, body), (200, b"rom"))

    def test_default_root_is_inside_data_dir(self):
        d = tempfile.TemporaryDirectory()
        os.mkdir(os.path.join(d.name, "slot-roms"))
        srv = start(d.name)
        try:
            self.assertEqual(srv.roms_root, os.path.realpath(os.path.join(d.name, "slot-roms")))
        finally:
            stop(srv)
            d.cleanup()

    def test_no_roms_switches_the_root_off(self):
        stop(self.srv)
        os.makedirs(os.path.join(self.data, "slot-roms"))  # even a real folder is not served
        self.srv = start(self.data, roms=False)
        self.port = self.srv.server_address[1]
        for m in ("GET", "PROPFIND", "MKCOL"):
            self.assertEqual(self.req(m, "/slot-roms/x")[0].status, 404, m)
        self.assertEqual(self.req("PUT", "/slot-roms/x", b"1", {"If-None-Match": "*"})[0].status, 404)
        self.mk("/slot-saves")
        self.assertEqual(self.req("PUT", "/slot-saves/a.srm", b"s")[0].status, 201)


class Policy(RomsBase):
    def test_slot_names_and_slotignore_are_403(self):
        self.mk("/slot-roms/psx")
        os.makedirs(os.path.join(self.roms, ".slot-server"), exist_ok=True)
        wr(os.path.join(self.roms, ".slot-server", "hash-cache.json"), "{}", "w")
        for m, p in (("GET", "/slot-roms/.slot-server/hash-cache.json"), ("PROPFIND", "/slot-roms/.slot-server"),
                     ("PUT", "/slot-roms/psx/.slot-x"), ("MKCOL", "/slot-roms/psx/.slot-parts"),
                     ("PUT", "/slot-roms/.slotignore"), ("MKCOL", "/slot-roms/.slotignore")):
            r, _ = self.req(m, p, b"x" if m == "PUT" else None, {"If-None-Match": "*"} if m == "PUT" else None)
            self.assertEqual(r.status, 403, m + " " + p)
        self.assertFalse(os.path.exists(os.path.join(self.roms, ".slotignore")))
        self.assertFalse(os.path.exists(os.path.join(self.roms, "psx", ".slot-x")))
        # the server's own state is hidden from a listing, and COPY cannot target it
        r, body = self.req("PROPFIND", "/slot-roms", headers={"Depth": "1"})
        self.assertEqual(r.status, 207)
        self.assertNotIn(b".slot-server", body)
        self.create("/slot-roms/psx/a", b"1")
        r, _ = self.req("COPY", "/slot-roms/psx/a", headers={"Destination": "/slot-roms/.slotignore"})
        self.assertEqual(r.status, 405)
        r, _ = self.req("PUT", "/slot-roms/.SlotIgnore", b"*", {"If-None-Match": "*"})
        self.assertEqual(r.status, 403)  # any spelling of the rules file
        r, _ = self.req("PUT", "/slot-roms/psx/a.gba:stream", b"x", {"If-None-Match": "*"})
        self.assertEqual(r.status, 403)  # NTFS alternate data streams and directory aliases

    def test_slotignore_is_readable(self):
        wr(os.path.join(self.roms, ".slotignore"), "*.sav\n", "w")
        r, body = self.req("GET", "/slot-roms/.slotignore")
        self.assertEqual((r.status, body), (200, b"*.sav\n"))
        r, _ = self.req("PROPFIND", "/slot-roms/.slotignore", headers={"Depth": "0"})
        self.assertEqual(r.status, 207)

    def test_a_device_ignore_list_under_devices_is_read_only_and_never_content(self):
        """What the app's RomPcRules relies on (also true of the 538813ce server)."""
        for dev in ("KPA", "AYN Thor"):
            os.makedirs(os.path.join(self.roms, "_devices", dev))
            wr(os.path.join(self.roms, "_devices", dev, ".slotignore"), "/ps2/\n", "w")
        for url in ("/slot-roms/_devices/KPA/.slotignore", "/slot-roms/_devices/AYN%20Thor/.slotignore"):
            r, body = self.req("GET", url)
            self.assertEqual((r.status, body), (200, b"/ps2/\n"), url)
            r, _ = self.req("PUT", url, b"*")
            self.assertEqual(r.status, 403, url)
        r, _ = self.req("GET", "/slot-roms/_devices/nobody/.slotignore")
        self.assertEqual(r.status, 404)
        r, body = self.req("GET", "/roms/index.json?include_ignored=1")
        self.assertEqual(r.status, 200)
        self.assertNotIn(b"_devices", body)

    def test_delete_and_move_are_405(self):
        self.mk("/slot-roms/psx")
        self.create("/slot-roms/psx/a", b"1")
        for m in ("DELETE", "MOVE"):
            r, _ = self.req(m, "/slot-roms/psx/a", headers={"Destination": "/slot-roms/psx/b"})
            self.assertEqual(r.status, 405, m)
            self.assertNotIn(m, r.getheader("Allow"))
        self.assertTrue(os.path.isfile(os.path.join(self.roms, "psx", "a")))

    def test_put_without_if_none_match_is_428(self):
        self.mk("/slot-roms/psx")
        for h in ({}, {"If-Match": "*"}, {"If-Match": sha_etag(b"1")}, {"If-None-Match": sha_etag(b"1")}):
            r, _ = self.req("PUT", "/slot-roms/psx/a", b"1", h)
            self.assertEqual(r.status, 428, str(h))
        self.assertEqual(os.listdir(os.path.join(self.roms, "psx")), [])  # nothing written, no temp files

    def test_create_only_put_and_copy_onto_existing_are_412(self):
        self.mk("/slot-roms/psx")
        r, _ = self.create("/slot-roms/psx/a", b"one")
        self.assertEqual((r.status, r.getheader("ETag")), (201, sha_etag(b"one")))
        r, _ = self.create("/slot-roms/psx/a", b"two")
        self.assertEqual(r.status, 412)
        r, _ = self.req("PUT", "/slot-roms/psx/a", b"two", {"If-Match": sha_etag(b"one")})
        self.assertEqual(r.status, 428)  # no replacing, even with a matching If-Match
        self.assertEqual(self.req("GET", "/slot-roms/psx/a")[1], b"one")
        self.create("/slot-roms/psx/b", b"bee")
        for ov in ("F", "T"):
            r, _ = self.req("COPY", "/slot-roms/psx/b", headers={"Destination": "/slot-roms/psx/a", "Overwrite": ov})
            self.assertEqual(r.status, 405)  # COPY is not available under slot-roms at all
        self.assertEqual(self.req("GET", "/slot-roms/psx/a")[1], b"one")
        r, _ = self.req("COPY", "/slot-roms/psx/b", headers={"Destination": "/slot-roms/psx/c"})
        self.assertEqual(r.status, 405)
        self.assertFalse(os.path.exists(os.path.join(self.roms, "psx", "c")))
        r, _ = self.req("COPY", "/slot-roms/psx/b", headers={"Destination": "/slot-saves/b"})
        self.assertEqual(r.status, 405)  # COPY is refused under slot-roms, in either direction

    def test_device_status_is_unconditional_and_capped(self):
        self.mk("/slot-roms/_devices")
        self.mk("/slot-roms/_devices/odin3")
        p = "/slot-roms/_devices/odin3/roms-status.json"
        self.assertEqual(self.req("PUT", p, b'{"a":1}')[0].status, 201)
        self.assertEqual(self.req("PUT", p, b'{"a":2}')[0].status, 204)
        self.assertEqual(self.req("GET", p)[1], b'{"a":2}')
        r, _ = self.req("PUT", "/slot-roms/_devices/bad%3Bname/roms-status.json", b"{}")
        self.assertEqual(r.status, 403)
        r, _ = self.req("PUT", "/slot-roms/_devices/odin3/other.json", b"{}")
        self.assertEqual(r.status, 403)
        self.assertEqual(save_server.STATUS_MAX_BYTES, 1 << 20)
        save_server.STATUS_MAX_BYTES = 1000  # a small cap: the server answers 413 without draining a 1 MiB body
        try:
            self.assertEqual(self.req("PUT", p, b"x" * 1001)[0].status, 413)
            self.assertEqual(self.req("PUT", p, b"x" * 1000)[0].status, 204)
        finally:
            save_server.STATUS_MAX_BYTES = 1 << 20


class Caps(RomsBase):
    server_kw = {"max_bytes": 100, "chunk_max_bytes": 1000, "roms_max_bytes": 5000}

    def test_per_root_caps(self):
        self.mk("/slot-saves")
        self.mk("/slot-roms/psx")
        self.assertEqual(self.req("PUT", "/slot-saves/a", b"x" * 100)[0].status, 201)
        self.assertEqual(self.req("PUT", "/slot-saves/b", b"x" * 101)[0].status, 413)  # saves keep their cap
        self.assertEqual(self.create("/slot-roms/psx/a", b"x" * 1000)[0].status, 201)  # roms: far above 100
        self.assertEqual(self.create("/slot-roms/psx/b", b"x" * 1001)[0].status, 413)  # one chunk cap
        self.assertFalse(os.path.exists(os.path.join(self.roms, "psx", "b")))
        self.assertEqual(os.listdir(os.path.join(self.roms, "psx")), ["a"])

    def test_roms_max_is_an_upper_bound_on_one_put(self):
        stop(self.srv)
        self.srv = start(self.data, roms_root=self.roms, chunk_max_bytes=10000, roms_max_bytes=300)
        self.port = self.srv.server_address[1]
        self.mk("/slot-roms/psx")
        self.assertEqual(self.create("/slot-roms/psx/a", b"x" * 300)[0].status, 201)
        self.assertEqual(self.create("/slot-roms/psx/b", b"x" * 301)[0].status, 413)


class Disk(RomsBase):
    def test_507_when_the_volume_is_nearly_full(self):
        self.mk("/slot-roms/psx")
        self.srv.roms_free = lambda: 1000 + self.srv.roms_margin - 1  # 1000-byte body needs 1000 + margin
        r, _ = self.create("/slot-roms/psx/a", b"x" * 1000)
        self.assertEqual(r.status, 507)
        self.assertEqual(os.listdir(os.path.join(self.roms, "psx")), [])
        self.srv.roms_free = lambda: 1000 + self.srv.roms_margin
        self.assertEqual(self.create("/slot-roms/psx/a", b"x" * 1000)[0].status, 201)


class Hashes(RomsBase):
    def test_hash_vectors(self):
        spec = find_spec_dir()
        if not spec:
            self.skipTest("docs/rom-sync-spec not found")
        with open(os.path.join(spec, "vectors", "hash.json"), encoding="utf-8") as fh:
            cases = json.load(fh)["cases"]
        self.assertEqual(len(cases), 6)
        for c in cases:
            size = c["size"]
            if c["offsets"]:
                self.assertEqual(romsync_common.samp1_offsets(size), c["offsets"], size)
            p = os.path.join(self.roms, "v%d" % size)
            if size <= romsync_common.FULL_HASH_MAX + 1 and size > 1 << 20:
                unit = pat(0, 251 * 4000)
                with open(p, "wb") as fh:
                    left = size
                    while left:
                        n = min(left, len(unit))
                        fh.write(unit[:n])  # 251 * 4000 is a multiple of 251: the pattern restarts cleanly
                        left -= n
            elif size > romsync_common.FULL_HASH_MAX:
                try:
                    write_sparse(p, size)
                except OSError as e:
                    self.skipTest("no sparse files here: %s" % e)
            else:
                with open(p, "wb") as fh:
                    fh.write(pat(0, size))
            digest, got_size, _ = romsync_common.hash_file(p)
            self.assertEqual((digest, got_size), (c["hash"], size), size)
            os.unlink(p)
            # the pure function over a virtual reader agrees too (no file at all)
            if size > romsync_common.FULL_HASH_MAX:
                self.assertEqual("samp1:" + romsync_common.samp1_hex(size, pat), c["hash"], size)

    def test_hash_matches_reference_module(self):
        spec = find_spec_dir()
        ref = os.path.join(spec or "", "reference", "romsync_ref.py")
        if not spec or not os.path.isfile(ref):
            self.skipTest("reference not found")
        s = importlib.util.spec_from_file_location("romsync_ref", ref)
        m = importlib.util.module_from_spec(s)
        s.loader.exec_module(m)
        for size in (67108865, 734003200, 8547991552):
            self.assertEqual(romsync_common.samp1_hex(size, pat), m.samp1_hex(size, pat))
        self.assertEqual(romsync_common.FULL_HASH_MAX, m.FULL_HASH_MAX)

    def test_small_file_etag_is_sha256_of_the_content(self):
        self.mk("/slot-roms/psx")
        data = bytes(range(256)) * 20
        r, _ = self.create("/slot-roms/psx/a.bin", data)
        self.assertEqual(r.getheader("ETag"), sha_etag(data))
        for m in ("GET", "HEAD"):
            r, _ = self.req(m, "/slot-roms/psx/a.bin")
            self.assertEqual(r.getheader("ETag"), sha_etag(data), m)
        r, body = self.req("PROPFIND", "/slot-roms/psx", headers={"Depth": "1"})
        self.assertIn(sha_etag(data).replace('"', "").encode(), body)
        r, _ = self.req("GET", "/slot-roms/psx/a.bin", headers={"If-None-Match": sha_etag(data)})
        self.assertEqual(r.status, 304)

    def test_saves_etag_unchanged(self):
        self.mk("/slot-saves")
        r, _ = self.req("PUT", "/slot-saves/a.srm", b"save")
        self.assertEqual(r.getheader("ETag"), sha_etag(b"save"))

    def test_large_file_etag_is_samp1_and_changes_with_mtime(self):
        size = romsync_common.FULL_HASH_MAX + 1 + 4096
        os.makedirs(os.path.join(self.roms, "ps2"))
        p = os.path.join(self.roms, "ps2", "big.iso")
        write_sparse(p, size)
        r, _ = self.req("HEAD", "/slot-roms/ps2/big.iso")
        e1 = r.getheader("ETag")
        st = os.stat(p)
        m = re.match(r'^"samp1-([0-9a-f]{64})-(\d+)-(\d+)"$', e1)
        self.assertIsNotNone(m, e1)
        self.assertEqual((int(m.group(2)), int(m.group(3))), (size, st.st_mtime_ns))
        want = "samp1:" + romsync_common.samp1_hex(size, pat)
        self.assertEqual("samp1:" + m.group(1), want)
        self.assertEqual(self.srv.rom_hash_lookup(p), want)
        os.utime(p, ns=(st.st_atime_ns, st.st_mtime_ns + 5_000_000_000))  # a touch, same content
        e2 = self.req("HEAD", "/slot-roms/ps2/big.iso")[0].getheader("ETag")
        self.assertNotEqual(e1, e2)
        self.assertEqual(e1.split("-")[1], e2.split("-")[1])  # the content hash itself did not change
        # a GET with the old ETag is not a 304 any more (If-Range relies on this)
        r, _ = self.req("GET", "/slot-roms/ps2/big.iso", headers={"If-None-Match": e1})
        self.assertEqual(r.status, 200)

    def test_put_of_a_file_over_the_threshold_gets_a_samp1_etag(self):
        old = romsync_common.FULL_HASH_MAX
        romsync_common.FULL_HASH_MAX = 1000  # small threshold so the test does not move 64 MiB
        try:
            os.makedirs(os.path.join(self.roms, "psx"))
            data = pat(0, 100000)
            r, _ = self.create("/slot-roms/psx/a", data)
            self.assertRegex(r.getheader("ETag"), r'^"samp1-[0-9a-f]{64}-100000-\d+"$')
            small = pat(0, 1000)
            self.assertEqual(self.create("/slot-roms/psx/b", small)[0].getheader("ETag"), sha_etag(small))
        finally:
            romsync_common.FULL_HASH_MAX = old

    def test_hash_cache_survives_restart(self):
        os.makedirs(os.path.join(self.roms, "psx"))
        a, b = os.path.join(self.roms, "psx", "a"), os.path.join(self.roms, "psx", "b")
        wr(a, b"alpha")
        wr(b, b"beta")
        self.assertEqual(self.req("HEAD", "/slot-roms/psx/a")[0].getheader("ETag"), sha_etag(b"alpha"))
        self.assertEqual(self.req("HEAD", "/slot-roms/psx/b")[0].getheader("ETag"), sha_etag(b"beta"))
        stop(self.srv)  # shutdown flushes the cache
        cache = os.path.join(self.roms, ".slot-server", "hash-cache.json")
        doc = json.loads(rd(cache, "r"))
        self.assertEqual(doc["version"], 1)
        self.assertEqual(doc["entries"]["psx/a"][2], "sha256:" + hashlib.sha256(b"alpha").hexdigest())
        self.assertEqual(doc["entries"]["psx/a"][0], 5)
        # change b behind the server's back, restart with background hashing on
        os.utime(b, ns=(1, 2))
        orig = romsync_common.hash_file
        calls = []
        romsync_common.hash_file = lambda p: (calls.append(os.path.basename(p)), orig(p))[1]
        try:
            self.srv = start(self.data, roms_root=self.roms, hash_workers=1)
            self.port = self.srv.server_address[1]
            self.assertTrue(wait_complete(self.srv))
            self.assertEqual(calls, ["b"])  # a came from the cache, only the changed file was hashed again
            self.assertEqual(self.srv.rom_hash_lookup(a), "sha256:" + hashlib.sha256(b"alpha").hexdigest())
            self.assertEqual(self.srv.rom_hash_lookup(b), "sha256:" + hashlib.sha256(b"beta").hexdigest())
        finally:
            romsync_common.hash_file = orig

    def test_cache_is_written_while_running_and_corrupt_cache_is_ignored(self):
        stop(self.srv)
        os.makedirs(os.path.join(self.roms, ".slot-server"), exist_ok=True)
        wr(os.path.join(self.roms, ".slot-server", "hash-cache.json"), "{not json", "w")
        os.makedirs(os.path.join(self.roms, "psx"))
        wr(os.path.join(self.roms, "psx", "a"), b"alpha")
        self.srv = \
            start(self.data, roms_root=self.roms, hash_flush_seconds=0.05)
        self.port = self.srv.server_address[1]
        self.req("HEAD", "/slot-roms/psx/a")
        cache = os.path.join(self.roms, ".slot-server", "hash-cache.json")
        end = time.time() + 5
        doc = None
        while time.time() < end and doc is None:
            try:
                doc = json.loads(rd(cache, "r"))
            except ValueError:
                time.sleep(0.05)
        self.assertIn("psx/a", doc["entries"])  # flushed by the timer, not only at shutdown


class Range(RomsBase):
    """GET/HEAD Range and If-Range (10-server.md 5), on both roots."""
    DATA = bytes(range(256)) * 4  # 1024 bytes

    def setUp(self):
        super().setUp()
        self.mk("/slot-roms/psx")
        self.assertEqual(self.create("/slot-roms/psx/r.bin", self.DATA)[0].status, 201)
        self.etag = sha_etag(self.DATA)

    def get(self, rng, **h):
        h["Range"] = rng
        return self.req("GET", "/slot-roms/psx/r.bin", headers=h)

    def test_single_range_is_206(self):
        r, body = self.get("bytes=10-19")
        self.assertEqual(r.status, 206)
        self.assertEqual(body, self.DATA[10:20])
        self.assertEqual(r.getheader("Content-Range"), "bytes 10-19/1024")
        self.assertEqual(r.getheader("Content-Length"), "10")
        self.assertEqual(r.getheader("ETag"), self.etag)
        self.assertIsNotNone(r.getheader("Last-Modified"))
        r, body = self.get("bytes=1000-5000")  # last is clamped to the end
        self.assertEqual((r.status, body, r.getheader("Content-Range")), (206, self.DATA[1000:], "bytes 1000-1023/1024"))
        r, body = self.get("bytes=0-1,5-6")  # multi-range: whole file
        self.assertEqual((r.status, len(body)), (200, 1024))

    def test_suffix_range(self):
        r, body = self.get("bytes=-100")
        self.assertEqual((r.status, body, r.getheader("Content-Range")), (206, self.DATA[-100:], "bytes 924-1023/1024"))
        r, body = self.get("bytes=-5000")  # longer than the file: all of it
        self.assertEqual((r.status, len(body), r.getheader("Content-Range")), (206, 1024, "bytes 0-1023/1024"))

    def test_open_range(self):
        r, body = self.get("bytes=1000-")
        self.assertEqual((r.status, body, r.getheader("Content-Range")), (206, self.DATA[1000:], "bytes 1000-1023/1024"))
        r, body = self.get("bytes=0-")
        self.assertEqual((r.status, len(body)), (206, 1024))

    def test_unsatisfiable_is_416(self):
        for rng in ("bytes=1024-", "bytes=5000-6000", "bytes=-0"):
            r, _ = self.get(rng)
            self.assertEqual(r.status, 416, rng)
            self.assertEqual(r.getheader("Content-Range"), "bytes */1024", rng)
        wr(os.path.join(self.roms, "psx", "empty.bin"), b"")
        r, _ = self.req("GET", "/slot-roms/psx/empty.bin", headers={"Range": "bytes=0-"})
        self.assertEqual((r.status, r.getheader("Content-Range")), (416, "bytes */0"))

    def test_if_range_match_gives_206(self):
        r, body = self.get("bytes=0-3", **{"If-Range": self.etag})
        self.assertEqual((r.status, body), (206, self.DATA[:4]))
        lm = self.req("HEAD", "/slot-roms/psx/r.bin")[0].getheader("Last-Modified")
        r, body = self.get("bytes=0-3", **{"If-Range": lm})
        self.assertEqual((r.status, body), (206, self.DATA[:4]))

    def test_if_range_mismatch_gives_full_200(self):
        r, body = self.get("bytes=0-3", **{"If-Range": '"sha256-' + "0" * 64 + '"'})
        self.assertEqual((r.status, body), (200, self.DATA))
        self.assertIsNone(r.getheader("Content-Range"))
        r, body = self.get("bytes=0-3", **{"If-Range": "Mon, 01 Jan 1990 00:00:00 GMT"})
        self.assertEqual((r.status, len(body)), (200, 1024))
        r, body = self.get("bytes=0-3", **{"If-Range": "W/" + self.etag})  # weak tags never match
        self.assertEqual((r.status, len(body)), (200, 1024))

    def test_head_and_saves_advertise_accept_ranges(self):
        r, body = self.req("HEAD", "/slot-roms/psx/r.bin")
        self.assertEqual((r.status, r.getheader("Accept-Ranges"), r.getheader("Content-Length")), (200, "bytes", "1024"))
        self.assertEqual(body, b"")
        r, _ = self.req("HEAD", "/slot-roms/psx/r.bin", headers={"Range": "bytes=0-9"})
        self.assertEqual((r.status, r.getheader("Content-Range"), r.getheader("Content-Length")), (206, "bytes 0-9/1024", "10"))
        self.mk("/slot-saves")
        self.assertEqual(self.req("PUT", "/slot-saves/a.srm", b"0123456789")[0].status, 201)
        r, _ = self.req("HEAD", "/slot-saves/a.srm")
        self.assertEqual(r.getheader("Accept-Ranges"), "bytes")
        r, body = self.req("GET", "/slot-saves/a.srm", headers={"Range": "bytes=2-4"})
        self.assertEqual((r.status, body), (206, b"234"))
        r, _ = self.req("GET", "/slot-roms/psx/r.bin", headers={"Range": "bytes=0-1", "If-None-Match": self.etag})
        self.assertEqual(r.status, 304)  # If-None-Match is evaluated before Range


class Upload(RomsBase):
    """Resumable PUT, parts folder and sweep (10-server.md 6)."""
    ID = "up-0123456789abcdef"
    URL = "/slot-roms/psx/big.bin"
    DATA = pat(0, 3000)

    def setUp(self):
        super().setUp()
        self.mk("/slot-roms/psx")

    def parts(self):
        return os.path.join(self.roms, ".slot-server", "parts")

    def chunk(self, a, b, total=None, uid=None, url=None, **h):
        total = len(self.DATA) if total is None else total
        h.setdefault("If-None-Match", "*")
        h["Slot-Upload-Id"] = uid or self.ID
        h["Content-Range"] = "bytes %d-%d/%d" % (a, b, total)
        return self.req("PUT", url or self.URL, self.DATA[a:b + 1], h)

    def restart(self, **kw):
        stop(self.srv)
        self.srv = start(self.data, roms_root=self.roms, **kw)
        self.port = self.srv.server_address[1]

    def test_session_start(self):
        r, _ = self.chunk(0, 999)
        self.assertEqual((r.status, r.getheader("Slot-Upload-Offset")), (202, "1000"))
        self.assertIsNotNone(r.getheader("Slot-Upload-Expires"))
        self.assertEqual(rd(os.path.join(self.parts(), self.ID)), self.DATA[:1000])
        doc = json.loads(rd(os.path.join(self.roms, ".slot-server", "parts.json"), "r"))
        sess = doc["sessions"][self.ID]
        self.assertEqual((sess["path"], sess["total"], sess["offset"]), ("psx/big.bin", 3000, 1000))
        self.assertFalse(os.path.exists(os.path.join(self.roms, "psx", "big.bin")))  # nothing visible yet
        r, _ = self.req("PUT", self.URL, b"x", {"Slot-Upload-Id": self.ID, "Content-Range": "bytes 0-0/1"})
        self.assertEqual(r.status, 428)  # still create-only: If-None-Match: * is required
        r, _ = self.req("PUT", self.URL, b"x", {"Slot-Upload-Id": "short", "Content-Range": "bytes 0-0/1",
                                                  "If-None-Match": "*"})
        self.assertEqual(r.status, 400)
        r, _ = self.req("PUT", self.URL, b"x", {"Slot-Upload-Id": self.ID, "If-None-Match": "*"})
        self.assertEqual(r.status, 400)  # an id needs its Content-Range

    def test_chunk_returns_202_and_offset(self):
        self.assertEqual(self.chunk(0, 999)[0].getheader("Slot-Upload-Offset"), "1000")
        r, _ = self.chunk(1000, 1999)
        self.assertEqual((r.status, r.getheader("Slot-Upload-Offset")), (202, "2000"))
        self.assertEqual(rd(os.path.join(self.parts(), self.ID)), self.DATA[:2000])

    def test_wrong_offset_is_409_with_held_offset(self):
        self.chunk(0, 999)
        r, _ = self.chunk(2000, 2999)
        self.assertEqual((r.status, r.getheader("Slot-Upload-Offset")), (409, "1000"))
        r, _ = self.chunk(500, 1499)  # overlapping resend is refused too
        self.assertEqual((r.status, r.getheader("Slot-Upload-Offset")), (409, "1000"))
        self.assertEqual(rd(os.path.join(self.parts(), self.ID)), self.DATA[:1000])  # nothing written
        r, _ = self.chunk(1000, 3000)  # last must be < total
        self.assertEqual(r.status, 400)
        r, _ = self.chunk(1, 10)  # a new session must start at 0
        self.assertEqual(r.status, 409)

    def test_head_returns_offset(self):
        h = {"Slot-Upload-Id": self.ID}
        r, _ = self.req("HEAD", self.URL, headers=h)
        self.assertEqual((r.status, r.getheader("Slot-Upload-Offset")), (200, "0"))
        self.assertIsNotNone(r.getheader("Slot-Upload-Expires"))
        self.chunk(0, 1499)
        r, _ = self.req("HEAD", self.URL, headers=h)
        self.assertEqual((r.status, r.getheader("Slot-Upload-Offset")), (200, "1500"))
        r, _ = self.req("HEAD", "/slot-roms/psx/other.bin", headers=h)  # one id is one path
        self.assertEqual(r.status, 409)
        r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": "bad"})
        self.assertEqual(r.status, 400)
        self.create("/slot-roms/psx/there.bin", b"x")
        r, _ = self.req("HEAD", "/slot-roms/psx/there.bin", headers={"Slot-Upload-Id": "up-fedcba9876543210"})
        self.assertEqual(r.status, 412)

    def test_finish_is_201_and_atomic(self):
        self.chunk(0, 1999)
        r, _ = self.chunk(2000, 2999, **{"Slot-Content-Hash": "sha256:" + hashlib.sha256(self.DATA).hexdigest()})
        self.assertEqual(r.status, 201)
        self.assertEqual(r.getheader("ETag"), sha_etag(self.DATA))
        self.assertEqual(rd(os.path.join(self.roms, "psx", "big.bin")), self.DATA)
        self.assertEqual(os.listdir(self.parts()), [])  # renamed away, not copied
        self.assertEqual([n for n in os.listdir(os.path.join(self.roms, "psx")) if n.startswith(".")], [])
        doc = json.loads(rd(os.path.join(self.roms, ".slot-server", "parts.json"), "r"))
        self.assertEqual(doc["sessions"], {})
        r, body = self.req("GET", self.URL)
        self.assertEqual((r.status, body), (200, self.DATA))
        # a whole small file as a single chunk
        small = b"tiny-rom"
        r, _ = self.req("PUT", "/slot-roms/psx/small.bin", small, {
            "Slot-Upload-Id": "up-single-chunk-0001", "Content-Range": "bytes 0-7/8", "If-None-Match": "*"})
        self.assertEqual((r.status, r.getheader("ETag")), (201, sha_etag(small)))

    def test_hash_mismatch_is_422_and_nothing_visible(self):
        self.chunk(0, 1999)
        r, _ = self.chunk(2000, 2999, **{"Slot-Content-Hash": "sha256:" + "0" * 64})
        self.assertEqual(r.status, 422)
        self.assertFalse(os.path.exists(os.path.join(self.roms, "psx", "big.bin")))
        self.assertEqual(os.listdir(self.parts()), [])  # the part is removed
        r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
        self.assertEqual(r.getheader("Slot-Upload-Offset"), "0")  # the session is gone: start over

    def test_destination_appeared_is_412_and_part_kept(self):
        self.chunk(0, 1999)
        wr(os.path.join(self.roms, "psx", "big.bin"), b"other device")
        r, _ = self.chunk(2000, 2999)
        self.assertEqual(r.status, 412)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "big.bin")), b"other device")  # never replaced
        self.assertTrue(os.path.exists(os.path.join(self.parts(), self.ID)))  # kept until it expires
        r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
        self.assertEqual(r.status, 412)
        # the destination appears between the last check and the finish: the finish itself answers 412
        self.chunk(0, 1999, uid="up-race-0123456789ab", url="/slot-roms/psx/race.bin")
        real = self.srv.part_size

        def sneaky(uid):
            wr(os.path.join(self.roms, "psx", "race.bin"), b"x")
            return real(uid)
        self.srv.part_size = sneaky
        try:
            r, _ = self.chunk(2000, 2999, uid="up-race-0123456789ab", url="/slot-roms/psx/race.bin")
        finally:
            self.srv.part_size = real
        self.assertEqual(r.status, 412)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "race.bin")), b"x")

    def test_total_over_cap_is_413(self):
        self.restart(roms_max_bytes=2000, chunk_max_bytes=1500)
        self.mk("/slot-roms/psx") if not os.path.isdir(os.path.join(self.roms, "psx")) else None
        r, _ = self.chunk(0, 999, total=2001)
        self.assertEqual(r.status, 413)
        self.assertFalse(os.path.exists(self.parts()) and os.listdir(self.parts()))
        r, _ = self.chunk(0, 1999, total=4000)  # chunk over --chunk-max-mb
        self.assertEqual(r.status, 413)
        self.srv.roms_free = lambda: 100  # the free-space check at session start
        r, _ = self.chunk(0, 999, total=1800)
        self.assertEqual(r.status, 507)

    def test_parts_older_than_7_days_are_swept(self):
        self.chunk(0, 999)
        self.chunk(0, 999, uid="up-second-0123456789", url="/slot-roms/psx/two.bin")
        orphan = os.path.join(self.parts(), "orphan-0123456789abcdef")
        wr(orphan, b"junk")
        keep = os.path.join(self.parts(), "recent-0123456789abcdef")
        wr(keep, b"recent")
        old = time.time() - 8 * 86400
        os.utime(orphan, (old, old))
        with self.srv._parts_lock:
            self.srv._parts[self.ID]["touched"] = old
        self.assertEqual(self.srv.sweep_parts(), 2)  # the old session and the old orphan
        self.assertFalse(os.path.exists(os.path.join(self.parts(), self.ID)))
        self.assertFalse(os.path.exists(orphan))
        self.assertTrue(os.path.exists(keep))  # a young unknown file is not ours to guess about
        self.assertTrue(os.path.exists(os.path.join(self.parts(), "up-second-0123456789")))
        r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
        self.assertEqual(r.getheader("Slot-Upload-Offset"), "0")
        # the sweep also runs at start
        with self.srv._parts_lock:
            self.srv._parts["up-second-0123456789"]["touched"] = old
            self.srv.parts_save()
        self.restart()
        self.assertFalse(os.path.exists(os.path.join(self.parts(), "up-second-0123456789")))
        # and hourly: a short interval proves the thread runs
        self.restart(parts_sweep_seconds=0.1, parts_max_age=0.2)
        self.chunk(0, 999)
        end = time.time() + 5
        while time.time() < end and os.path.exists(os.path.join(self.parts(), self.ID)):
            time.sleep(0.05)
        self.assertFalse(os.path.exists(os.path.join(self.parts(), self.ID)))

    def test_parts_json_survives_restart(self):
        self.chunk(0, 1499)
        self.restart()
        r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
        self.assertEqual((r.status, r.getheader("Slot-Upload-Offset")), (200, "1500"))
        r, _ = self.chunk(1500, 2999, **{"Slot-Content-Hash": "sha256:" + hashlib.sha256(self.DATA).hexdigest()})
        self.assertEqual(r.status, 201)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "big.bin")), self.DATA)

    def test_first_upload_creates_a_missing_system_folder(self):
        url = "/slot-roms/dreamcast/new.chd"
        r, _ = self.chunk(0, 999, url=url, uid="up-newfolder-0123456789")
        self.assertIn(r.status, (200, 201, 202, 204))
        r, _ = self.chunk(1000, 2999, url=url, uid="up-newfolder-0123456789")
        self.assertEqual(r.status, 201)
        self.assertTrue(os.path.isfile(os.path.join(self.roms, "dreamcast", "new.chd")))
        r, _ = self.req("PUT", "/slot-roms/ps2/plain.bin", b"abc", {"If-None-Match": "*"})
        self.assertEqual(r.status, 201)

    def test_device_name_with_a_space_can_make_its_status_folder(self):
        self.req("MKCOL", "/slot-roms/_devices/")
        r, _ = self.req("MKCOL", "/slot-roms/_devices/Odin3%20Portal/")
        self.assertEqual(r.status, 201)
        r, _ = self.req("PUT", "/slot-roms/_devices/Odin3%20Portal/roms-status.json", b"{}")
        self.assertIn(r.status, (200, 201, 204))

    def test_two_sessions_for_one_path_second_refused(self):
        self.chunk(0, 999)
        r, _ = self.chunk(0, 999, uid="up-other-0123456789ab")
        self.assertEqual(r.status, 409)
        self.assertFalse(os.path.exists(os.path.join(self.parts(), "up-other-0123456789ab")))
        # the first session is untouched and can finish
        r, _ = self.chunk(1000, 2999)
        self.assertEqual(r.status, 201)
        # the same id for another path or another total is refused as well
        self.chunk(0, 99, uid="up-third-0123456789ab", url="/slot-roms/psx/c.bin", total=500)
        r, _ = self.chunk(100, 199, uid="up-third-0123456789ab", url="/slot-roms/psx/d.bin", total=500)
        self.assertEqual(r.status, 409)
        r, _ = self.chunk(100, 199, uid="up-third-0123456789ab", url="/slot-roms/psx/c.bin", total=600)
        self.assertEqual(r.status, 409)

    def test_idle_session_of_a_path_is_replaced_by_a_new_upload_id(self):
        self.chunk(0, 999)
        with self.srv._parts_lock:
            self.srv._parts[self.ID]["touched"] = time.time() - 600  # cancelled or abandoned long ago (well past STALE_UPLOAD_SECONDS)
        r, _ = self.chunk(0, 999, uid="up-newid-0123456789abc")
        self.assertIn(r.status, (200, 201, 202, 204))
        self.assertNotIn(self.ID, self.srv._parts)
        self.assertFalse(os.path.exists(os.path.join(self.parts(), self.ID)))
        r, _ = self.chunk(1000, 2999, uid="up-newid-0123456789abc")
        self.assertEqual(r.status, 201)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "big.bin")), self.DATA)


class Background(RomsBase):
    def test_hash_is_null_and_incomplete_while_hashing(self):
        stop(self.srv)
        os.makedirs(os.path.join(self.roms, "psx"))
        files = [os.path.join(self.roms, "psx", n) for n in ("a", "b")]
        for f in files:
            wr(f, os.path.basename(f).encode() * 100)
        gate = threading.Event()
        orig = romsync_common.hash_file

        def gated(p):
            gate.wait(10)
            return orig(p)

        romsync_common.hash_file = gated
        try:
            self.srv = start(self.data, roms_root=self.roms, hash_workers=1)
            self.port = self.srv.server_address[1]
            time.sleep(0.2)
            state = self.srv.rom_hash_state()
            self.assertFalse(state["complete"])
            self.assertGreaterEqual(state["pending"], 1)
            self.assertIsNone(self.srv.rom_hash_lookup(files[0]))  # listings say "hash": null
            self.assertIsNone(self.srv.rom_hash_lookup(files[1]))
            gate.set()
            self.assertTrue(wait_complete(self.srv))
            self.assertEqual(self.srv.rom_hash_state(), {"complete": True, "pending": 0})
            for f in files:
                self.assertEqual(self.srv.rom_hash_lookup(f), "sha256:" + hashlib.sha256(rd(f)).hexdigest())
        finally:
            gate.set()
            romsync_common.hash_file = orig

    def test_listing_does_not_hash_inside_the_request(self):
        stop(self.srv)
        os.makedirs(os.path.join(self.roms, "_devices", "odin"))
        wr(os.path.join(self.roms, "_devices", "odin", "roms-status.json"), b"{}")
        os.makedirs(os.path.join(self.roms, "psx"))
        gate, started = threading.Event(), threading.Event()
        orig = romsync_common.hash_file

        def gated(p):
            if p.endswith("big.bin"):
                started.set()
                gate.wait(10)
            return orig(p)

        romsync_common.hash_file = gated
        try:
            self.srv = start(self.data, roms_root=self.roms, hash_workers=1)
            self.port = self.srv.server_address[1]
            self.assertTrue(wait_complete(self.srv))  # start-up walk over: the file below is new
            data = b"r" * MIB
            wr(os.path.join(self.roms, "psx", "big.bin"), data)

            def listing(path, depth):
                r, body = self.req("PROPFIND", path, headers={"Depth": depth})
                self.assertEqual(r.status, 207)
                return body.decode()

            for path, depth in (("/slot-roms/psx/", "1"), ("/slot-roms/", "infinity")):
                t = time.time()
                xml = listing(path, depth)
                self.assertLess(time.time() - t, 5, path)
                self.assertIn("big.bin", xml)
                self.assertNotIn(sha_etag(data).strip('"'), xml)
            self.assertIn(sha_etag(b"{}").strip('"'), listing("/slot-roms/_devices/odin/", "1"))
            self.assertTrue(started.wait(5))  # the listing queued it for the worker
            self.assertEqual(self.srv.rom_hash_state()["pending"], 1)
            gate.set()
            self.assertTrue(wait_complete(self.srv))
            self.assertIn(sha_etag(data).strip('"'), listing("/slot-roms/psx/", "1"))
        finally:
            gate.set()
            romsync_common.hash_file = orig

    def test_a_single_file_keeps_the_exact_etag(self):
        stop(self.srv)
        os.makedirs(os.path.join(self.roms, "psx"))
        self.srv = start(self.data, roms_root=self.roms, hash_workers=1)
        self.port = self.srv.server_address[1]
        self.assertTrue(wait_complete(self.srv))
        for n, method in (("a", "PROPFIND"), ("b", "HEAD"), ("c", "GET")):
            wr(os.path.join(self.roms, "psx", n), n.encode())
            r, body = self.req(method, "/slot-roms/psx/" + n, headers={"Depth": "0"})
            got = body.decode() if method == "PROPFIND" else r.getheader("ETag")
            self.assertIn(sha_etag(n.encode()).strip('"'), got, method)

    def test_reserved_and_private_folders_are_not_hashed(self):
        stop(self.srv)
        for d in (".slot-server", "_devices", "_requests", "psx"):
            os.makedirs(os.path.join(self.roms, d), exist_ok=True)
            wr(os.path.join(self.roms, d, "x"), b"1")
        wr(os.path.join(self.roms, "psx", ".upload-123"), b"1")
        self.srv = start(self.data, roms_root=self.roms, hash_workers=1)
        self.assertTrue(wait_complete(self.srv))
        self.assertEqual(sorted(self.srv._hash_mem), ["psx/x"])

    def test_on_demand_hash_works_with_workers_off(self):
        os.makedirs(os.path.join(self.roms, "psx"))
        wr(os.path.join(self.roms, "psx", "a"), b"abc")
        self.assertEqual(self.req("GET", "/slot-roms/psx/a")[0].getheader("ETag"), sha_etag(b"abc"))

    def test_quota_does_not_count_the_roms(self):
        os.makedirs(os.path.join(self.roms, "psx"))
        wr(os.path.join(self.roms, "psx", "a"), b"x" * 5000)
        self.assertEqual(self.srv.quota_used(), 0)


class Index(RomsBase):
    """WP-5: GET /roms/index.json and PROPFIND Depth: infinity."""

    def setUp(self):
        super().setUp()
        self.srv.roms_index_interval = 0  # re-check directory mtimes on every request (tests)

    def put_file(self, rel, data=b"rom"):
        p = os.path.join(self.roms, *rel.split("/"))
        os.makedirs(os.path.dirname(p), exist_ok=True)
        wr(p, data)
        return p

    def hash_all(self):
        for d, _, fns in os.walk(self.roms):
            for f in fns:
                if ".slot-" not in d:
                    self.srv.rom_entry(os.path.join(d, f))

    def index(self, query="", headers=None):
        r, body = self.req("GET", "/roms/index.json" + query, headers=headers)
        doc = json.loads(body) if r.status == 200 else None
        return r, doc

    def sample(self):
        self.put_file("psx/Fear Effect (USA) (Disc 1).chd", b"d1")
        self.put_file("psx/Fear Effect (USA) (Disc 2).chd", b"d22")
        self.put_file("snes/Legend of Zelda, The - A Link to the Past (USA).sfc", b"z" * 10)
        self.put_file("snes/Super Metroid (USA).sfc", b"m" * 20)
        self.put_file("gba/Game.gba", b"g")
        self.put_file("gba/Game.sav", b"s")
        self.put_file("top.txt", b"t")

    def test_schema_fields_and_auth(self):
        self.sample()
        r, _ = self.req("GET", "/roms/index.json", auth=False)
        self.assertEqual(r.status, 401)
        r, doc = self.index()
        self.assertEqual(r.status, 200)
        self.assertTrue(r.getheader("Content-Type").startswith("application/json"))
        self.assertRegex(r.getheader("ETag"), r'^"idx-[0-9a-f]{16}"$')
        self.assertEqual(doc["version"], 1)
        self.assertRegex(doc["generated"], r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$")
        self.assertEqual(sorted(doc["server_rules"]), ["path", "sha256", "text"])
        self.assertEqual(doc["server_rules"]["path"], "slot-roms/.slotignore")
        self.assertFalse(doc["complete"])  # nothing hashed yet (hash workers off)
        f = next(x for x in doc["files"] if x["path"] == "psx/Fear Effect (USA) (Disc 1).chd")
        self.assertEqual(sorted(f), ["etag", "hash", "ignored", "mtime", "mtime_ns", "path", "size", "system", "unit"])
        self.assertIsNone(f["hash"])
        self.assertEqual((f["system"], f["size"], f["ignored"]), ("psx", 2, None))
        self.assertEqual(f["mtime_ns"], os.stat(os.path.join(self.roms, "psx", "Fear Effect (USA) (Disc 1).chd")).st_mtime_ns)
        self.hash_all()
        r, doc = self.index()
        self.assertTrue(doc["complete"])
        f = next(x for x in doc["files"] if x["path"] == "psx/Fear Effect (USA) (Disc 1).chd")
        self.assertEqual(f["hash"], "sha256:" + hashlib.sha256(b"d1").hexdigest())
        self.assertEqual(f["etag"], sha_etag(b"d1"))
        paths = [x["path"] for x in doc["files"]]
        self.assertIn("top.txt", paths)
        self.assertEqual(next(x for x in doc["files"] if x["path"] == "top.txt")["system"], "")
        self.assertEqual([s["name"] for s in doc["systems"]], ["gba", "psx", "snes"])
        psx = next(s for s in doc["systems"] if s["name"] == "psx")
        self.assertEqual((psx["files"], psx["units"], psx["bytes"]), (2, 1, 5))
        u = next(x for x in doc["units"] if x["system"] == "psx")
        self.assertEqual(sorted(u), ["files", "id", "kind", "missing", "primary", "size", "system", "title"])
        self.assertEqual((u["kind"], u["title"], u["size"], u["missing"]), ("discs", "Fear Effect (USA)", 5, []))
        self.assertEqual(u["id"], romsync_common.unit_id("psx", u["primary"]))
        self.assertEqual(f["unit"], u["id"])

    def test_system_filter(self):
        self.sample()
        _, doc = self.index("?system=PSX,gba")
        self.assertEqual(sorted(set(x["system"] for x in doc["files"])), ["gba", "psx"])
        self.assertEqual([s["name"] for s in doc["systems"]], ["gba", "psx"])
        _, doc = self.index("?system=nes")
        self.assertEqual((doc["files"], doc["systems"], doc["units"]), ([], [], []))

    def test_q_filter_keeps_tier_order(self):
        self.sample()
        self.put_file("snes/Metroid Fusion Fan Hack.sfc", b"x")
        _, doc = self.index("?q=super%20metroid")
        self.assertEqual([u["title"] for u in doc["units"]], ["Super Metroid (USA)"])
        self.assertEqual([x["path"] for x in doc["files"]], ["snes/Super Metroid (USA).sfc"])
        _, doc = self.index("?q=metroid")
        self.assertEqual(sorted(u["title"] for u in doc["units"]),
                         ["Metroid Fusion Fan Hack", "Super Metroid (USA)"])
        # tier 4 (title starts with the query) comes before tier 5 (token inside the title)
        self.assertEqual(doc["units"][0]["title"], "Metroid Fusion Fan Hack")
        _, doc = self.index("?q=zelda%20link%20past&system=snes")
        self.assertEqual([u["title"] for u in doc["units"]], ["Legend of Zelda, The - A Link to the Past (USA)"])
        _, doc = self.index("?q=zzzzqqqq")
        self.assertEqual((doc["files"], doc["units"]), ([], []))

    def test_ignored_files_are_excluded_unless_asked(self):
        self.sample()
        self.put_file("psx/junk.tmp", b"j")
        self.put_file(".slotignore", b"*.sav\n/snes/\n")
        _, doc = self.index()
        paths = [x["path"] for x in doc["files"]]
        self.assertNotIn("gba/Game.sav", paths)
        self.assertNotIn("psx/junk.tmp", paths)
        self.assertFalse([p for p in paths if p.startswith("snes/")])
        self.assertNotIn(".slotignore", paths)
        self.assertIn("*.sav", doc["server_rules"]["text"])
        self.assertEqual([s["name"] for s in doc["systems"]], ["gba", "psx"])
        _, doc = self.index("?include_ignored=1")
        by = dict((x["path"], x) for x in doc["files"])
        self.assertEqual(by["gba/Game.sav"]["ignored"], "server:1 *.sav")
        self.assertEqual(by["psx/junk.tmp"]["ignored"], "built-in:8 *.tmp")
        self.assertEqual(by["snes/Super Metroid (USA).sfc"]["ignored"], "server:2 /snes/")
        self.assertIsNone(by["gba/Game.sav"]["unit"])
        self.assertIsNone(by["gba/Game.gba"]["ignored"])
        self.assertNotIn("snes", [s["name"] for s in doc["systems"]])  # ignored files are not counted
        # reserved folders and server-private state never show, whatever the flags
        self.put_file("_requests/odin3.json", b"{}")
        self.put_file(".slot-server/parts/x", b"p")
        _, doc = self.index("?include_ignored=1")
        self.assertFalse([x for x in doc["files"] if x["path"].startswith(("_requests", ".slot-"))])

    def test_units_and_fields_options(self):
        self.sample()
        _, doc = self.index("?units=0")
        self.assertNotIn("units", doc)
        self.assertIn("unit", doc["files"][0])
        _, doc = self.index("?fields=min&system=gba")
        self.assertEqual([sorted(x) for x in doc["files"]], [["hash", "path", "size"]] * 2)
        self.assertIn("units", doc)

    def test_etag_and_304(self):
        self.sample()
        r, doc = self.index()
        etag = r.getheader("ETag")
        r2, body = self.req("GET", "/roms/index.json", headers={"If-None-Match": etag})
        self.assertEqual((r2.status, body), (304, b""))
        self.assertEqual(r2.getheader("ETag"), etag)
        time.sleep(1.1)  # a rebuild must not move `generated` while nothing changed
        r3, doc3 = self.index()
        self.assertEqual(r3.getheader("ETag"), etag)
        self.assertEqual(doc3["generated"], doc["generated"])
        r4, _ = self.req("GET", "/roms/index.json?system=gba", headers={"If-None-Match": etag})
        self.assertEqual(r4.status, 200)  # another query has another ETag
        self.put_file("gba/New.gba", b"n")
        r5, body = self.req("GET", "/roms/index.json", headers={"If-None-Match": etag})
        self.assertEqual(r5.status, 200)
        self.assertNotEqual(r5.getheader("ETag"), etag)
        self.assertIn(b"gba/New.gba", body)
        self.hash_all()
        r6, _ = self.req("GET", "/roms/index.json", headers={"If-None-Match": r5.getheader("ETag")})
        self.assertEqual(r6.status, 200)  # hashes arriving change the content

    def test_over_size_listing_is_413(self):
        self.sample()
        self.srv.roms_index_max_bytes = 3000
        for i in range(30):
            self.put_file("psx/Filler Game %02d.chd" % i, b"f")
        r, body = self.req("GET", "/roms/index.json")
        self.assertEqual(r.status, 413)
        self.assertIn(b"system=", body)
        r, doc = self.index("?system=gba&fields=min&units=0")
        self.assertEqual(r.status, 200)
        self.assertEqual(len(doc["files"]), 2)

    def test_incomplete_unit_reports_missing(self):
        self.put_file("psx/Crash (USA).cue",
                      b'FILE "Crash (USA) (Track 1).bin" BINARY\nFILE "Crash (USA) (Track 2).bin" BINARY\n')
        self.put_file("psx/Crash (USA) (Track 1).bin", b"1")
        self.put_file("psx/Pair (Disc 1).chd", b"a")
        _, doc = self.index()
        u = next(x for x in doc["units"] if x["title"] == "Crash (USA)")
        self.assertEqual(u["kind"], "cue")
        self.assertEqual(u["missing"], ["psx/Crash (USA) (Track 2).bin"])
        self.assertEqual(u["files"], ["psx/Crash (USA) (Track 1).bin", "psx/Crash (USA).cue"])
        lone = next(x for x in doc["units"] if x["title"].startswith("Pair"))
        self.assertEqual((lone["kind"], lone["missing"]), ("single", []))

    def test_depth_infinity_only_under_slot_roms(self):
        self.mk("/slot-saves")
        r, _ = self.req("PROPFIND", "/slot-saves", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 403)
        r, _ = self.req("PROPFIND", "/", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 403)
        self.put_file("psx/sub/Deep.chd", b"deep")
        self.put_file("psx/skip.tmp", b"x")
        self.put_file("_requests/a.json", b"{}")
        self.put_file(".slot-server/parts/p", b"p")
        self.put_file(".slotignore", b"*.sav\n")
        self.put_file("gba/a.sav", b"s")
        r, body = self.req("PROPFIND", "/slot-roms", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 207)
        text = body.decode()
        self.assertIn("/slot-roms/psx/sub/Deep.chd", text)
        self.assertIn(sha_etag(b"deep").replace('"', ""), text)
        for hidden in ("skip.tmp", "_requests", ".slot-server", "a.sav", ".slotignore"):
            self.assertNotIn(hidden, text)
        r, body = self.req("PROPFIND", "/slot-roms/psx", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 207)
        self.assertIn(b"/slot-roms/psx/sub/Deep.chd", body)
        self.assertNotIn(b"/slot-roms/gba", body)
        # Depth 0 and 1 still show everything the plain file view shows (ignored files included)
        r, body = self.req("PROPFIND", "/slot-roms/gba", headers={"Depth": "1"})
        self.assertIn(b"a.sav", body)

    def test_depth_infinity_entry_limit_is_403(self):
        for i in range(6):
            self.put_file("psx/G%d.chd" % i, b"x")
        self.srv.propfind_infinity_limit = 5
        r, body = self.req("PROPFIND", "/slot-roms", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 403)
        self.assertIn(b"/roms/index.json", body)
        self.srv.propfind_infinity_limit = 7  # psx + 6 files
        r, _ = self.req("PROPFIND", "/slot-roms", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 207)


class ReportLogs(RomsBase):
    """test21: the device writes its answer under slot-saves/_logs/<device>/, an ordinary save-side folder."""
    server_kw = {"strict": True}

    def test_logs_folder_needs_a_precondition_and_is_replaced_in_place(self):
        for d in ("/slot-saves", "/slot-saves/_logs", "/slot-saves/_logs/odin3"):
            self.assertEqual(self.req("MKCOL", d)[0].status, 201, d)
        p = "/slot-saves/_logs/odin3/status.json"
        self.assertEqual(self.req("PUT", p, b"{}")[0].status, 428)
        self.assertEqual(self.req("PUT", p, b"1", {"If-None-Match": "*"})[0].status, 201)
        self.assertEqual(self.req("PUT", p, b"2", {"If-None-Match": "*"})[0].status, 412)
        etag = self.req("GET", p)[0].getheader("ETag")
        self.assertEqual(self.req("PUT", p, b"2", {"If-Match": etag})[0].status, 204)
        self.assertEqual(self.req("GET", p)[1], b"2")
        self.assertEqual(os.listdir(os.path.join(self.data, "slot-saves", "_logs", "odin3")), ["status.json"])


class Requests(RomsBase):
    """WP-6: the per-device request queue (10.8) and _devices (10.9)."""
    P = "/slot-roms/_requests/odin3.json"

    def post(self, obj, path=None, raw=None, **h):
        body = raw if raw is not None else json.dumps(obj).encode()
        h.setdefault("Content-Type", "application/json")
        return self.req("POST", path or self.P, body, h)

    def queue(self):
        return json.loads(rd(os.path.join(self.roms, "_requests", "odin3.json")))

    def seed(self, n=3):
        etag = None
        for i in range(n):
            r, _ = self.post({"op": "get", "args": {"query": "neogeo/Game %d" % i}})
            self.assertEqual(r.status, 201)
            etag = r.getheader("ETag")
        return etag

    def test_post_appends_with_id_and_201(self):
        r, body = self.post({"op": "get", "args": {"query": "neogeo/Metal Slug 3"}, "note": "hi"})
        self.assertEqual(r.status, 201)
        rid = json.loads(body)["id"]
        self.assertRegex(rid, r"^r-\d{8}T\d{6}Z-[0-9a-f]{4}$")
        etag = r.getheader("ETag")
        self.assertEqual(r.getheader("Content-Type").split(";")[0], "application/json")
        r2, body2 = self.post({"op": "sync", "args": {"system": "psx"}, "yes": True, "from": "pc-cli",
                               "id": "forged", "at": "1999"})
        self.assertEqual(r2.status, 201)
        self.assertNotEqual(r2.getheader("ETag"), etag)
        q = self.queue()
        self.assertEqual((q["version"], q["device"]), (1, "odin3"))
        self.assertEqual([x["op"] for x in q["requests"]], ["get", "sync"])
        first, second = q["requests"]
        self.assertEqual(first["id"], rid)
        self.assertEqual(first["from"], "test")          # defaults to the auth user
        self.assertEqual((first["yes"], first["dry_run"], first["note"]), (False, False, "hi"))
        self.assertEqual(first["args"], {"query": "neogeo/Metal Slug 3", "all": False})
        self.assertEqual((second["from"], second["yes"]), ("pc-cli", True))
        self.assertEqual(second["id"], json.loads(body2)["id"])
        self.assertNotEqual(second["id"], "forged")
        self.assertRegex(second["at"], r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$")
        # the ETag handed back is the one GET reports, and nothing else was left in the folder
        self.assertEqual(self.req("GET", self.P)[0].getheader("ETag"), r2.getheader("ETag"))
        self.assertEqual(os.listdir(os.path.join(self.roms, "_requests")), ["odin3.json"])

    def test_limits_200_requests_and_16_kib(self):
        os.makedirs(os.path.join(self.roms, "_requests"))
        seed = {"version": 1, "device": "odin3", "requests": [
            {"id": "r-%d" % i, "op": "get", "args": {"query": "x"}, "yes": False, "dry_run": False,
             "from": "t", "at": "2026-12-19T00:00:00Z", "note": ""} for i in range(199)]}
        wr(os.path.join(self.roms, "_requests", "odin3.json"), json.dumps(seed), "w")
        self.assertEqual(self.post({"op": "missing", "args": {}})[0].status, 201)  # the 200th
        r, _ = self.post({"op": "missing", "args": {}})
        self.assertEqual(r.status, 507)
        self.assertEqual(len(self.queue()["requests"]), 200)
        big = {"op": "get", "args": {"query": "x"}, "note": "n" * (16 * 1024)}
        self.assertEqual(self.post(big, path="/slot-roms/_requests/pad.json")[0].status, 413)
        self.assertFalse(os.path.exists(os.path.join(self.roms, "_requests", "pad.json")))
        ok = {"op": "get", "args": {"query": "x"}, "note": "n" * 400}
        self.assertEqual(self.post(ok, path="/slot-roms/_requests/pad.json")[0].status, 201)

    def test_unknown_op_and_bad_bodies_are_400(self):
        for bad in ({"op": "delete", "args": {}}, {"args": {}}, {"op": "get", "args": {}},
                    {"op": "get", "args": {"query": ""}}, {"op": "sync", "args": {}},
                    {"op": "missing", "args": {"system": 5}}, {"op": "get", "args": {"query": "a"}, "yes": "yes"},
                    [1, 2], "get"):
            self.assertEqual(self.post(bad)[0].status, 400, str(bad))
        self.assertEqual(self.post(None, raw=b"{nope")[0].status, 400)
        self.assertFalse(os.path.exists(os.path.join(self.roms, "_requests")))  # nothing created

    def test_report_is_accepted_and_logs_defaults_to_true(self):
        for args in ({}, {"logs": True}, {"logs": False}, {"logs": False, "other": 1}):
            self.assertEqual(self.post({"op": "report", "args": args})[0].status, 201, str(args))
        self.assertEqual(self.post({"op": "report"})[0].status, 201)
        self.assertEqual([x["args"] for x in self.queue()["requests"]],
                         [{"logs": True}, {"logs": True}, {"logs": False}, {"logs": False}, {"logs": True}])
        self.assertEqual({x["op"] for x in self.queue()["requests"]}, {"report"})

    def test_report_with_bad_logs_is_400(self):
        for bad in ("yes", 1, 0, None, [], {}):
            r, body = self.post({"op": "report", "args": {"logs": bad}})
            self.assertEqual(r.status, 400, repr(bad))
            self.assertIn(b"args.logs", body)
        self.assertFalse(os.path.exists(os.path.join(self.roms, "_requests")))

    def test_missing_args_are_unchanged(self):
        self.assertEqual(self.post({"op": "missing", "args": {"logs": True}})[0].status, 201)
        self.assertEqual(self.queue()["requests"][0]["args"], {"system": None})

    def test_post_only_on_request_files(self):
        for p in ("/slot-roms/psx/a.json", "/slot-roms/_requests", "/slot-roms/_requests/bad%3Bname.json",
                  "/slot-roms/_requests/x.txt", "/slot-roms/_devices/odin3/roms-status.json",
                  "/slot-saves/a.srm", "/", "/roms/index.json"):
            r, _ = self.post({"op": "get", "args": {"query": "a"}}, path=p)
            self.assertEqual(r.status, 405, p)
        self.assertEqual(self.post({"op": "get", "args": {"query": "a"}}, path=None)[0].status, 201)
        r, _ = self.req("POST", self.P, b"{}", auth=False)
        self.assertEqual(r.status, 401)

    def test_put_that_only_removes_entries_is_204(self):
        etag = self.seed(3)
        q = self.queue()
        keep = {"version": 1, "device": "odin3", "requests": [q["requests"][0], q["requests"][2]]}
        r, _ = self.req("PUT", self.P, json.dumps(keep).encode(), {"If-Match": etag})
        self.assertEqual(r.status, 204)
        self.assertEqual([x["id"] for x in self.queue()["requests"]], [q["requests"][0]["id"], q["requests"][2]["id"]])
        etag2 = r.getheader("ETag")
        self.assertEqual(self.req("GET", self.P)[0].getheader("ETag"), etag2)
        empty = {"version": 1, "device": "odin3", "requests": []}
        r, _ = self.req("PUT", self.P, json.dumps(empty).encode(), {"If-Match": etag2})
        self.assertEqual(r.status, 204)
        self.assertEqual(self.queue()["requests"], [])

    def test_put_that_adds_edits_or_reorders_is_409(self):
        etag = self.seed(3)
        before = rd(os.path.join(self.roms, "_requests", "odin3.json"))
        q = self.queue()
        r0, r1, r2 = q["requests"]
        edited = dict(r1, note="changed")
        added = {"id": "r-new", "op": "get", "args": {"query": "z"}, "yes": True, "dry_run": False,
                 "from": "x", "at": "2026-12-19T00:00:00Z", "note": ""}
        for name, reqs, extra in (("edit", [r0, edited, r2], {}), ("add", [r0, r1, r2, added], {}),
                                  ("reorder", [r1, r0, r2], {}), ("dup", [r0, r0], {}),
                                  ("device", [r0], {"device": "other"})):
            doc = {"version": 1, "device": "odin3", "requests": reqs}
            doc.update(extra)
            r, _ = self.req("PUT", self.P, json.dumps(doc).encode(), {"If-Match": etag})
            self.assertEqual(r.status, 409, name)
        for bad in (b"[]", b'{"version":1,"device":"odin3"}'):
            self.assertEqual(self.req("PUT", self.P, bad, {"If-Match": etag})[0].status, 409)
        self.assertEqual(self.req("PUT", self.P, b"{nope", {"If-Match": etag})[0].status, 400)
        self.assertEqual(rd(os.path.join(self.roms, "_requests", "odin3.json")), before)

    def test_stale_or_missing_if_match(self):
        etag = self.seed(2)
        q = self.queue()
        keep = json.dumps({"version": 1, "device": "odin3", "requests": q["requests"][:1]}).encode()
        r, _ = self.req("PUT", self.P, keep, {"If-Match": '"sha256-' + "0" * 64 + '"'})
        self.assertEqual(r.status, 412)
        self.assertEqual(r.getheader("ETag"), etag)  # the fresh ETag rides along on the 412
        self.assertEqual(self.req("PUT", self.P, keep)[0].status, 428)           # If-Match is required
        self.assertEqual(self.req("PUT", self.P, keep, {"If-None-Match": "*"})[0].status, 428)
        self.assertEqual(len(self.queue()["requests"]), 2)
        # a queue that does not exist cannot be changed
        r, _ = self.req("PUT", "/slot-roms/_requests/ghost.json", keep, {"If-Match": etag})
        self.assertEqual(r.status, 412)
        self.assertEqual(self.req("PUT", "/slot-roms/_requests/bad%3Bname.json", keep, {"If-Match": etag})[0].status, 403)
        # a device that read the queue, then lost a race with a POST, gets 412 and retries
        self.assertEqual(self.post({"op": "missing", "args": {}})[0].status, 201)
        self.assertEqual(self.req("PUT", self.P, keep, {"If-Match": etag})[0].status, 412)

    def test_concurrent_posts_all_land(self):
        results = []

        def go(i):
            r, _ = self.post({"op": "get", "args": {"query": "g%d" % i}})
            results.append(r.status)
        ts = [threading.Thread(target=go, args=(i,)) for i in range(12)]
        for t in ts:
            t.start()
        for t in ts:
            t.join()
        self.assertEqual(results, [201] * 12)
        ids = [x["id"] for x in self.queue()["requests"]]
        self.assertEqual((len(ids), len(set(ids))), (12, 12))

    def test_devices_status_put_is_unconditional(self):
        self.mk("/slot-roms/_devices")
        self.mk("/slot-roms/_devices/odin3")
        p = "/slot-roms/_devices/odin3/roms-status.json"
        self.assertEqual(self.req("PUT", p, b'{"state":"idle"}')[0].status, 201)
        self.assertEqual(self.req("PUT", p, b'{"state":"running"}')[0].status, 204)
        self.assertEqual(self.req("PUT", p, b'{"state":"done"}')[0].status, 204)
        self.assertEqual(self.req("GET", p)[1], b'{"state":"done"}')


class Page(RomsBase):
    """WP-6: GET /roms/ read-only HTML page (10.10)."""

    def setUp(self):
        super().setUp()
        self.srv.roms_index_interval = 0

    def put_file(self, rel, data=b"rom"):
        p = os.path.join(self.roms, *rel.split("/"))
        os.makedirs(os.path.dirname(p), exist_ok=True)
        wr(p, data)

    def page(self, query="", **kw):
        r, body = self.req("GET", "/roms/" + query, **kw)
        return r, body.decode("utf-8")

    def sample(self):
        self.put_file("psx/Fear Effect (USA) (Disc 1).chd", b"d1")
        self.put_file("psx/Fear Effect (USA) (Disc 2).chd", b"d22")
        self.put_file("snes/Super Metroid (USA).sfc", b"m" * 20)
        self.put_file("snes/Mario & Wario (USA).sfc", b"w" * 5)

    def test_page_needs_auth(self):
        self.sample()
        for p in ("/roms/", "/roms", "/roms/?q=metroid"):
            r, _ = self.req("GET", p, auth=False)
            self.assertEqual(r.status, 401, p)
        r, html_ = self.page()
        self.assertEqual(r.status, 200)
        self.assertTrue(r.getheader("Content-Type").startswith("text/html"))
        self.assertIn("<h1>slot-roms library</h1>", html_)
        self.assertEqual(self.req("GET", "/roms")[0].status, 200)
        self.assertEqual(self.req("HEAD", "/roms/")[0].status, 200)

    def test_csp_header_and_no_forms_posting(self):
        self.sample()
        r, html_ = self.page()
        self.assertEqual(r.getheader("Content-Security-Policy"),
                         "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self'")
        self.assertNotIn("http://", html_)   # no external assets
        self.assertNotIn("https://", html_)
        self.assertNotRegex(html_, r"(?i)method=.?post")
        self.assertEqual(self.req("POST", "/roms/", b"x")[0].status, 405)

    def test_search_filters_server_side(self):
        self.sample()
        _, all_ = self.page()
        for t in ("Fear Effect (USA)", "Super Metroid (USA)", "Mario &amp; Wario (USA)"):
            self.assertIn(t, all_)
        _, one = self.page("?q=metroid")
        self.assertIn("Super Metroid (USA)", one)
        self.assertNotIn("Fear Effect", one)
        self.assertNotIn("Wario", one)
        self.assertIn('value="metroid"', one)
        _, none = self.page("?q=zzzznothing")
        self.assertNotIn("Super Metroid (USA)", none)
        _, sysonly = self.page("?system=psx")
        self.assertIn("Fear Effect (USA)", sysonly)
        self.assertNotIn("Super Metroid (USA)", sysonly)
        self.assertIn('id="q"', all_)       # the live filter box and its script are there
        self.assertIn("addEventListener('input'", all_)

    def test_download_links_carry_the_path_and_support_range(self):
        self.sample()
        _, html_ = self.page()
        self.assertIn('href="/slot-roms/psx/Fear%20Effect%20%28USA%29%20%28Disc%201%29.chd"', html_)
        self.assertIn('href="/slot-roms/snes/Mario%20%26%20Wario%20%28USA%29.sfc"', html_)
        link = re.search(r'href="(/slot-roms/snes/Super[^"]+)"', html_).group(1)
        from urllib.parse import unquote
        self.assertEqual(unquote(link), "/slot-roms/snes/Super Metroid (USA).sfc")
        r, body = self.req("GET", link, headers={"Range": "bytes=2-4"})
        self.assertEqual((r.status, body), (206, b"mmm"))
        self.assertEqual(r.getheader("Content-Range"), "bytes 2-4/20")
        r, body = self.req("GET", link)
        self.assertEqual((r.status, len(body)), (200, 20))

    def test_names_are_html_escaped(self):
        evil = "<script>alert(1)</script>"
        self.put_file("snes/%s.sfc" % evil, b"x")
        self.put_file("snes/Quote \"x\" & 'y'.sfc", b"y")
        self.put_file("<b>sys</b>/Game.gb", b"z")
        os.makedirs(os.path.join(self.roms, "_devices", "<i>dev"), exist_ok=True)
        os.makedirs(os.path.join(self.roms, "_devices", "odin3"))
        wr(os.path.join(self.roms, "_devices", "odin3", "roms-status.json"),
           json.dumps({"state": "<script>x</script>", "reason": "<img src=x onerror=1>",
                       "current": {"path": "<script>y</script>", "bytes_done": 5, "bytes_total": 10},
                       "queued": [1, 2], "updated": "<u>now</u>"}), "w")
        wr(os.path.join(self.roms, ".slotignore"), "# <script>rule</script>\n", "w")
        _, html_ = self.page()
        self.assertNotIn("<script>alert", html_)
        self.assertIn("&lt;script&gt;alert(1)&lt;/script&gt;", html_)
        self.assertNotIn("<b>sys", html_)
        self.assertIn("&lt;b&gt;sys&lt;/b&gt;", html_)
        self.assertIn("Quote &quot;x&quot; &amp; &#x27;y&#x27;", html_)
        self.assertNotIn("<img", html_)
        self.assertNotIn("<script>x<", html_)
        self.assertNotIn("<script>y<", html_)
        self.assertNotIn("<script>rule", html_)
        self.assertIn("&lt;script&gt;rule&lt;/script&gt;", html_)
        self.assertEqual(html_.count("<script"), 1)  # only the page's own inline script
        self.assertIn("50%", html_)                   # progress rendered from the status file

    def test_devices_table_ignored_and_rules(self):
        self.sample()
        self.put_file("gba/Game.gba", b"g")
        self.put_file("gba/Game.sav", b"s")
        wr(os.path.join(self.roms, ".slotignore"), "*.sav\n", "w")
        os.makedirs(os.path.join(self.roms, "_devices", "odin3"))
        wr(os.path.join(self.roms, "_devices", "odin3", "roms-status.json"),
           json.dumps({"state": "running", "current": {"path": "psx/a.chd", "bytes_done": 25, "bytes_total": 100},
                       "queued": [{}, {}], "updated": "2026-12-19T10:00:00Z"}), "w")
        r, _ = self.req("POST", "/slot-roms/_requests/odin3.json",
                        json.dumps({"op": "get", "args": {"query": "neogeo/Metal Slug 3"}}).encode(),
                        {"Content-Type": "application/json"})
        self.assertEqual(r.status, 201)
        r, _ = self.req("POST", "/slot-roms/_requests/odin3.json", b'{"op":"get","args":{"query":"x"}}',
                        {"Content-Type": "text/plain"})
        self.assertEqual(r.status, 415)  # a cross-site form post cannot send JSON
        _, html_ = self.page()
        self.assertIn("Game.gba", html_)
        self.assertNotIn("Game.sav", html_)            # ignored files are hidden by default
        self.assertIn("*.sav", html_)                  # the server rules are shown
        for t in ("odin3", "running", "psx/a.chd (25%)", "get neogeo/Metal Slug 3", "2026-12-19T10:00:00Z"):
            self.assertIn(t, html_)
        _, ign = self.page("?ignored=1")
        self.assertIn("Game.sav", ign)
        self.assertIn("class=ign", ign)
        self.assertNotIn("_devices", html_)            # reserved folders are never listed as content
        self.assertNotIn("roms-status.json", html_)


class FixRound2(unittest.TestCase):
    """Round 2 fixes: path aliasing under a roms root inside the data root; wedged finish; no search form."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = os.path.join(self.tmp.name, "data")
        self.roms = os.path.join(self.data, "ROMS")  # roms root INSIDE the data root, not called slot-roms
        os.makedirs(os.path.join(self.roms, "psx"))
        wr(os.path.join(self.roms, "psx", "game.bin"), b"original")
        self.srv = start(self.data, roms_root=self.roms)
        self.port = self.srv.server_address[1]

    def tearDown(self):
        stop(self.srv)
        self.tmp.cleanup()

    def req(self, method, path, body=None, headers=None):
        h = dict(AUTH)
        h.update(headers or {})
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        c.request(method, path, body=body, headers=h)
        r = c.getresponse()
        data = r.read()
        c.close()
        return r, data

    def test_roms_root_not_reachable_outside_slot_roms(self):
        for m, extra in (("PUT", {}), ("GET", {}), ("MKCOL", {}), ("COPY", {"Destination": "/ROMS/psx/x.bin"})):
            r, _ = self.req(m, "/ROMS/psx/game.bin", b"evil" if m == "PUT" else None, extra)
            self.assertEqual(r.status, 403, m)
        r, _ = self.req("PUT", "/ROMS/psx/new.bin", b"evil")
        self.assertEqual(r.status, 403)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "game.bin")), b"original")
        self.assertFalse(os.path.exists(os.path.join(self.roms, "psx", "new.bin")))

    def test_case_variants_get_rom_rules(self):
        r, _ = self.req("PUT", "/SLOT-ROMS/psx/game.bin", b"evil")
        self.assertEqual(r.status, 428)  # create-only rules, not saves rules
        r, _ = self.req("PUT", "/Slot-Roms/psx/game.bin", b"evil", {"If-None-Match": "*"})
        self.assertEqual(r.status, 412)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "game.bin")), b"original")
        r, _ = self.req("PUT", "/slot-roms/.SLOT-SERVER/x", b"x", {"If-None-Match": "*"})
        self.assertEqual(r.status, 403)
        r, _ = self.req("GET", "/SLOT-ROMS/.Slot-Server/parts.json")
        self.assertEqual(r.status, 403)
        r, _ = self.req("PUT", "/slot-roms/_REQUESTS/x.json", b"{}")
        self.assertEqual(r.status, 428)  # canonicalised to _requests: the queue's If-Match rule, not content rules
        r, _ = self.req("PUT", "/slot-roms/_Devices/odin/roms-status.json", b"{}")
        self.assertEqual(r.status, 409)  # canonicalised to _devices; the device folder is missing

    def test_trailing_dot_and_space_refused(self):
        for p in ("/slot-roms./psx/a.bin", "/slot-roms/psx./a.bin", "/slot-roms/psx/a.bin.", "/slot-roms/psx/a.bin%20",
                  "/SLOT-ROMS./psx/a.bin", "/slot-roms%20/psx/a.bin"):
            r, _ = self.req("PUT", p, b"x", {"If-None-Match": "*"})
            self.assertEqual(r.status, 403, p)

    # ---- wedged finish ----
    ID = "up-0123456789abcdef"
    URL = "/slot-roms/psx/big.bin"
    DATA = pat(0, 3000)

    def chunk(self, a, b, uid=None, url=None, **h):
        h.setdefault("If-None-Match", "*")
        h["Slot-Upload-Id"] = uid or self.ID
        h["Content-Range"] = "bytes %d-%d/%d" % (a, b, len(self.DATA))
        return self.req("PUT", url or self.URL, self.DATA[a:b + 1], h)

    def fail_replace_once(self, times=1):
        real = os.replace
        left = [times]

        def fake(src, dst):
            if left[0] > 0 and os.path.basename(dst) == "big.bin":
                left[0] -= 1
                raise OSError("simulated")
            return real(src, dst)
        return mock.patch("os.replace", fake)

    def test_finish_failure_recovered_by_head(self):
        self.chunk(0, 1499)
        with self.fail_replace_once():
            r, _ = self.chunk(1500, 2999)
            self.assertEqual(r.status, 500)
            self.assertEqual(r.getheader("Slot-Upload-Offset"), "3000")
            dest = os.path.join(self.roms, "psx", "big.bin")
            self.assertFalse(os.path.exists(dest))
            r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
            self.assertEqual(r.status, 201)
        self.assertEqual(rd(dest), self.DATA)
        self.assertEqual(r.getheader("ETag"), sha_etag(self.DATA))
        self.assertEqual(self.req("HEAD", self.URL)[0].getheader("ETag"), sha_etag(self.DATA))
        self.assertEqual(self.srv._parts, {})

    def test_finish_failure_recovered_by_zero_length_put(self):
        self.chunk(0, 1499)
        with self.fail_replace_once():
            self.assertEqual(self.chunk(1500, 2999)[0].status, 500)
        r, _ = self.req("PUT", self.URL, b"", {"If-None-Match": "*", "Slot-Upload-Id": self.ID,
                                               "Content-Range": "bytes */3000"})
        self.assertEqual(r.status, 201)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "big.bin")), self.DATA)

    def test_resend_of_final_chunk_retries_finish(self):
        self.chunk(0, 1499)
        with self.fail_replace_once():
            self.assertEqual(self.chunk(1500, 2999)[0].status, 500)
        r, _ = self.chunk(1500, 2999)  # the client did not see the failure and resends
        self.assertEqual(r.status, 201)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "big.bin")), self.DATA)

    def test_stalled_chunk_times_out_and_frees_the_session(self):
        import socket
        self.assertGreaterEqual(save_server.Handler.timeout, 30)  # the shipped default is set
        with mock.patch.object(save_server.Handler, "timeout", 1):
            s = socket.create_connection(("127.0.0.1", self.port), timeout=10)
            hdr = ("PUT %s HTTP/1.1\r\nHost: x\r\nAuthorization: %s\r\nIf-None-Match: *\r\nSlot-Upload-Id: %s\r\n"
                   "Content-Range: bytes 0-1499/3000\r\nContent-Length: 1500\r\n\r\n" % (self.URL, AUTH["Authorization"], self.ID))
            s.sendall(hdr.encode() + self.DATA[:500])  # then go quiet without closing
            time.sleep(2.5)
            r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
            self.assertNotEqual(r.status, 409)
            r, _ = self.chunk(0, 1499)
            self.assertEqual(r.status, 202)
            s.close()

    def test_failed_finish_keeps_retrying_head_not_wedged(self):
        self.chunk(0, 1499)
        with self.fail_replace_once(times=3):
            self.assertEqual(self.chunk(1500, 2999)[0].status, 500)
            r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
            self.assertEqual((r.status, r.getheader("Slot-Upload-Offset")), (200, "3000"))
            # a new upload id for the same path is not blocked: the stuck session is dropped
            r, _ = self.chunk(0, 1499, uid="up-other-0123456789ab")
            self.assertEqual(r.status, 202)
        self.assertNotIn(self.ID, self.srv._parts)

    def test_new_id_after_old_finished(self):
        self.chunk(0, 1499)
        with self.fail_replace_once():
            self.chunk(1500, 2999)
        r, _ = self.chunk(0, 1499, uid="up-other-0123456789ab")
        self.assertEqual(r.status, 412)  # old session published meanwhile; ROMs are create-only, not 409
        self.assertEqual(rd(os.path.join(self.roms, "psx", "big.bin")), self.DATA)

    def test_hash_checked_on_retry(self):
        good = hashlib.sha256(self.DATA).hexdigest()
        self.chunk(0, 1499)
        with self.fail_replace_once():
            r, _ = self.chunk(1500, 2999, **{"Slot-Content-Hash": "sha256:" + good})
            self.assertEqual(r.status, 500)
        r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
        self.assertEqual(r.status, 201)

    def test_page_has_no_form(self):
        r, body = self.req("GET", "/roms/?q=abc")
        self.assertEqual(r.status, 200)
        t = body.decode("utf-8")
        self.assertNotIn("<form", t)
        self.assertIn('id="q"', t)
        self.assertIn("abc", t)


class Test5Upload(RomsBase):
    """test5 review: a stale part file must never be appended to by a new upload session."""
    ID = "up-test5-0123456789ab"
    URL = "/slot-roms/ps2/big.iso"

    def setUp(self):
        super().setUp()
        self.mk("/slot-roms/ps2")
        self._old = romsync_common.FULL_HASH_MAX
        romsync_common.FULL_HASH_MAX = 1000  # stands in for 64 MiB: the upload below is checked by samp1 only

    def tearDown(self):
        romsync_common.FULL_HASH_MAX = self._old
        super().tearDown()

    def parts(self):
        return os.path.join(self.roms, ".slot-server", "parts")

    def upload_following_offsets(self, data, step, want_hash):
        """Upload like the client: send `step`-byte chunks, and on a 409 continue at Slot-Upload-Offset."""
        off, total, last = 0, len(data), None
        for _ in range(200):
            end = min(off + step, total) - 1
            h = {"If-None-Match": "*", "Slot-Upload-Id": self.ID, "Content-Range": "bytes %d-%d/%d" % (off, end, total)}
            if end + 1 == total:
                h["Slot-Content-Hash"] = want_hash
            r, _ = self.req("PUT", self.URL, data[off:end + 1], h)
            last = r.status
            if r.status == 202:
                off = int(r.getheader("Slot-Upload-Offset"))
            elif r.status == 409 and r.getheader("Slot-Upload-Offset"):
                off = int(r.getheader("Slot-Upload-Offset"))
            else:
                return last
        return last

    def test_stale_part_without_session_is_not_appended_to(self):
        rnd = __import__("random").Random(5)
        data = bytes(rnd.getrandbits(8) for _ in range(4 * MIB))
        size = len(data)
        want = "samp1:" + romsync_common.samp1_hex(size, lambda o, n: data[o:o + n])
        step = 128 * 1024
        # an earlier attempt of the same upload got one chunk in, then the server was killed before
        # parts.json was written: the part file is there, the session is not
        os.makedirs(self.parts(), exist_ok=True)
        wr(os.path.join(self.parts(), self.ID), data[:step])
        status = self.upload_following_offsets(data, step, want)
        dest = os.path.join(self.roms, "ps2", "big.iso")
        if os.path.exists(dest):
            self.assertEqual(hashlib.sha256(rd(dest)).hexdigest(), hashlib.sha256(data).hexdigest(),
                             "a corrupt upload was published (status %s)" % status)
        self.assertEqual(status, 201)

    def test_load_trims_parts_to_recorded_offset_and_drops_orphans(self):
        data = pat(0, 3000)
        h = {"If-None-Match": "*", "Slot-Upload-Id": self.ID, "Content-Range": "bytes 0-999/3000"}
        self.assertEqual(self.req("PUT", self.URL, data[:1000], h)[0].status, 202)
        part = os.path.join(self.parts(), self.ID)
        wr(part, b"\0" * 500, "ab")  # power loss mid-chunk: size grew, bytes past the recorded offset are junk
        orphan = os.path.join(self.parts(), "up-orphan-0123456789")
        wr(orphan, b"junk")  # a part whose session was never saved
        stop(self.srv)
        self.srv = start(self.data, roms_root=self.roms)
        self.port = self.srv.server_address[1]
        self.assertEqual(os.path.getsize(part), 1000)
        self.assertFalse(os.path.exists(orphan))
        r, _ = self.req("HEAD", self.URL, headers={"Slot-Upload-Id": self.ID})
        self.assertEqual(r.getheader("Slot-Upload-Offset"), "1000")


class Test5Page(RomsBase):
    """test5 review: names read from cue/m3u/gdi contents reach the page escaped."""
    put_file, page = Page.put_file, Page.page

    def setUp(self):
        RomsBase.setUp(self)
        self.srv.roms_index_interval = 0

    def test_missing_names_from_cue_are_escaped(self):
        evil = 'x<script>alert("1")</script>\'.bin'
        self.put_file("psx/Evil (USA).cue", ('FILE "%s" BINARY\n  TRACK 01 MODE2/2352\n    INDEX 01 00:00:00\n' % evil).encode())
        self.put_file("psx/Evil (USA).m3u", ("%s\n" % evil.replace(".bin", ".chd")).encode())
        r, html_ = self.page()
        self.assertEqual(r.status, 200)
        self.assertNotIn("<script>alert", html_)
        self.assertNotIn('"1")', html_)
        self.assertIn("&lt;script&gt;alert(&quot;1&quot;)", html_)  # still shown, as text


class Test5Index(RomsBase):
    """test5 review: a folder that cannot be read must make the index incomplete, never an empty shelf."""
    put_file, hash_all, index, sample = Index.put_file, Index.hash_all, Index.index, Index.sample

    def setUp(self):
        RomsBase.setUp(self)
        self.srv.roms_index_interval = 0

    def unreadable(self, bad):
        real = os.scandir

        def fake(path="."):
            if os.path.normcase(os.path.abspath(path)) == os.path.normcase(os.path.abspath(bad)):
                raise PermissionError(13, "simulated: drive dropped", path)
            return real(path)
        return mock.patch("os.scandir", fake)

    def test_unreadable_system_folder_marks_index_incomplete(self):
        self.sample()
        self.hash_all()
        r, doc = self.index()
        self.assertTrue(doc["complete"])
        with self.unreadable(os.path.join(self.roms, "snes")):
            r, doc = self.index()
            self.assertEqual(r.status, 200)
            self.assertFalse(doc["complete"])
            self.assertEqual(doc.get("unreadable"), ["snes"])
            _, page = self.req("GET", "/roms/")
            self.assertIn("could not be read", page.decode("utf-8"))
        r, doc = self.index()
        self.assertTrue(doc["complete"])  # readable again: complete again
        self.assertNotIn("unreadable", doc)

    def age_dirs(self):
        old = time.time() - 3600
        for d, _, _ in os.walk(self.roms):
            os.utime(d, (old, old))

    def test_ignored_unreadable_folder_keeps_index_complete(self):
        self.sample()
        self.hash_all()
        svi = os.path.join(self.roms, "System Volume Information")
        os.makedirs(svi)
        self.age_dirs()
        with self.unreadable(svi):
            r, doc = self.index()
            self.assertTrue(doc["complete"])
            self.assertNotIn("unreadable", doc)
            tree = romsync_common.index_state(self.srv).tree
            self.assertFalse(tree._stale())
            v = tree.version
            self.index()
            self.index()
            self.assertEqual(tree.version, v)  # no repeated rescans

    def test_slotignore_ignored_unreadable_folder_keeps_index_complete(self):
        self.sample()
        self.hash_all()
        with open(os.path.join(self.roms, ".slotignore"), "w") as fh:
            fh.write("snes/private/\n")
        bad = os.path.join(self.roms, "snes", "private")
        os.makedirs(bad)
        self.age_dirs()
        with self.unreadable(bad):
            r, doc = self.index()
            self.assertTrue(doc["complete"])
            self.assertFalse(romsync_common.index_state(self.srv).tree._stale())

    def test_non_ignored_unreadable_folder_still_incomplete(self):
        self.sample()
        self.hash_all()
        bad = os.path.join(self.roms, "snes", "sub")
        os.makedirs(bad)
        self.age_dirs()
        with self.unreadable(bad):
            r, doc = self.index()
            self.assertFalse(doc["complete"])
            self.assertEqual(doc.get("unreadable"), ["snes/sub"])
            self.assertTrue(romsync_common.index_state(self.srv).tree._stale())

    def test_unreadable_roms_root_is_not_an_empty_library(self):
        self.sample()
        self.hash_all()
        with self.unreadable(self.roms):
            r, doc = self.index()
            self.assertFalse(doc["complete"])
            self.assertEqual(doc.get("unreadable"), [""])

    def test_unreadable_folder_fails_propfind_infinity(self):
        self.sample()
        real = os.listdir
        bad = os.path.join(self.roms, "snes")

        def fake(path="."):
            if os.path.abspath(path) == bad:
                raise PermissionError(13, "simulated", path)
            return real(path)
        with mock.patch("os.listdir", fake):
            r, _ = self.req("PROPFIND", "/slot-roms/", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 503)  # never a listing that silently lacks a folder
        r, _ = self.req("PROPFIND", "/slot-roms/", headers={"Depth": "infinity"})
        self.assertEqual(r.status, 207)


class Test5Durability(RomsBase):
    """test5 review: every file the server publishes with os.replace is fsynced first."""

    def record(self):
        events = []
        real_fsync, real_replace = os.fsync, os.replace

        def fsync(fd):
            events.append(("fsync", os.readlink("/proc/self/fd/%d" % fd) if os.path.exists("/proc/self/fd/%d" % fd) else fd))
            return real_fsync(fd)

        def replace(src, dst):
            events.append(("replace", src, dst))
            return real_replace(src, dst)
        return events, mock.patch("os.fsync", fsync), mock.patch("os.replace", replace)

    def check(self, events):
        reps = [i for i, e in enumerate(events) if e[0] == "replace"]
        self.assertTrue(reps)
        for i in reps:
            src = events[i][1]
            synced = [e for e in events[:i] if e[0] == "fsync" and e[1] == os.path.realpath(src)]
            self.assertTrue(synced, "%s published without fsync" % events[i][2])

    @unittest.skipUnless(os.path.isdir("/proc/self/fd"), "needs /proc to map fds to paths")
    def test_status_saves_rom_and_copy_writes_are_fsynced(self):
        self.mk("/slot-roms/_devices")
        self.mk("/slot-roms/_devices/odin3")
        self.mk("/slot-roms/psx")
        self.mk("/slot-saves")
        events, p1, p2 = self.record()
        with p1, p2:
            self.assertEqual(self.req("PUT", "/slot-roms/_devices/odin3/roms-status.json", b'{"a":1}')[0].status, 201)
            self.assertEqual(self.req("PUT", "/slot-saves/a.srm", b"save")[0].status, 201)
            self.assertEqual(self.create("/slot-roms/psx/a.bin", b"rom")[0].status, 201)
            self.assertEqual(self.req("COPY", "/slot-saves/a.srm", headers={"Destination": "/slot-saves/b.srm"})[0].status, 201)
        self.check(events)


class Test5DriveRoot(unittest.TestCase):
    """test5 review: a ROM folder that is a drive root (E:\\ or /) must pass the containment checks."""

    def test_within_handles_roots_with_a_trailing_separator(self):
        import ntpath
        import posixpath
        w = save_server._within
        self.assertTrue(w("E:\\psx\\a.bin", "E:\\", ntpath))
        self.assertTrue(w("e:\\PSX\\a.bin", "E:\\", ntpath))
        self.assertTrue(w("E:\\", "E:\\", ntpath))
        self.assertFalse(w("F:\\psx\\a.bin", "E:\\", ntpath))
        self.assertTrue(w("E:\\ROMS\\psx", "E:\\ROMS", ntpath))
        self.assertFalse(w("E:\\ROMS2\\psx", "E:\\ROMS", ntpath))
        self.assertTrue(w("/psx/a.bin", "/", posixpath))
        self.assertTrue(w("/", "/", posixpath))
        self.assertTrue(w("/srv/roms/psx", "/srv/roms/", posixpath))
        self.assertFalse(w("/srv/roms2/psx", "/srv/roms", posixpath))

    def test_resolve_under_a_root_roms_folder(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        srv = save_server.SaveServer(("127.0.0.1", 0), tmp.name, {}, 1 << 20, roms=False)
        self.addCleanup(srv.server_close)
        srv.roms_on, srv.roms_root = True, os.path.abspath(os.sep)  # "/" here, "C:\\" on Windows
        fake = mock.Mock(server=srv)
        fs, url = save_server.Handler._resolve(fake, "/slot-roms/psx/a.bin")
        self.assertEqual(fs, os.path.join(os.path.abspath(os.sep), "psx", "a.bin"))
        self.assertTrue(srv.in_roms(fs))
        # the data root lies inside a drive-root ROM folder: saves must still resolve (not "only under /slot-roms")
        fs, url = save_server.Handler._resolve(fake, "/slot-saves/a.srm")
        self.assertEqual(fs, os.path.join(srv.root, "slot-saves", "a.srm"))


class Test5MissingRomsRoot(unittest.TestCase):
    """test5 review: a missing ROM drive must not stop the server (the boot loop would take saves down too)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = os.path.join(self.tmp.name, "data")
        self.roms = os.path.join(self.tmp.name, "E-drive", "ROMS")  # not there yet: the drive is unplugged
        os.makedirs(self.data)
        self.srv = None

    def tearDown(self):
        if self.srv is not None:
            stop(self.srv)
        self.tmp.cleanup()

    req = RomsBase.req

    def test_main_does_not_exit_without_the_rom_folder(self):
        seen = {}

        def fake_serve(srv_self, *a, **k):
            seen["roms_on"], seen["missing"] = srv_self.roms_on, srv_self.roms_missing
        err = __import__("io").StringIO()
        with mock.patch.object(save_server.SaveServer, "serve_forever", fake_serve), mock.patch("sys.stderr", err):
            rc = save_server.main([self.data, "--user", "u", "--password", "p", "--port", "0",
                                   "--roms-root", self.roms])
        self.assertEqual(rc, 0)
        self.assertEqual(seen, {"roms_on": True, "missing": True})
        self.assertIn("not available", err.getvalue())
        self.assertFalse(os.path.exists(self.roms))  # never created: it is the user's drive, not ours

    def test_saves_work_and_roms_come_back_when_the_drive_appears(self):
        self.srv = start(self.data, roms_root=self.roms, roms_wait_seconds=0.05)
        self.port = self.srv.server_address[1]
        self.assertEqual(self.req("MKCOL", "/slot-saves")[0].status, 201)
        self.assertEqual(self.req("PUT", "/slot-saves/a.srm", b"save")[0].status, 201)
        for m, p in (("GET", "/roms/index.json"), ("GET", "/roms/"), ("PROPFIND", "/slot-roms/"),
                     ("GET", "/slot-roms/psx/a.bin")):
            r, _ = self.req(m, p, headers={"Depth": "1"})
            self.assertEqual(r.status, 503, (m, p))
            self.assertIsNotNone(r.getheader("Retry-After"))
        self.assertFalse(os.path.exists(self.roms))
        os.makedirs(self.roms)  # the drive is plugged in
        end = time.time() + 5
        while time.time() < end and self.srv.roms_missing:
            time.sleep(0.02)
        self.assertFalse(self.srv.roms_missing)
        self.assertEqual(self.req("MKCOL", "/slot-roms/psx")[0].status, 201)
        r, body = self.req("GET", "/roms/index.json")
        self.assertEqual(r.status, 200)

    def test_nit_missing_root_warns_repeatedly(self):
        err = __import__("io").StringIO()
        with mock.patch("sys.stderr", err):
            self.srv = start(self.data, roms_root=self.roms, roms_wait_seconds=0.02)
            self.srv.roms_warn_seconds = 0.1
            time.sleep(0.6)
        self.assertGreaterEqual(err.getvalue().count("not available"), 3)

    def test_nit_symlink_root_missing_at_start_resolves_when_it_appears(self):
        target = os.path.join(self.tmp.name, "real-drive")
        link = os.path.join(self.tmp.name, "link-root")
        # the link itself does not exist yet (junction on an unplugged drive)
        self.srv = start(self.data, roms_root=link, roms_wait_seconds=0.05)
        self.port = self.srv.server_address[1]
        self.assertEqual(self.req("GET", "/roms/index.json")[0].status, 503)
        os.makedirs(os.path.join(target, "psx"))
        os.symlink(target, link)
        end = time.time() + 5
        while time.time() < end and self.srv.roms_missing:
            time.sleep(0.02)
        self.assertFalse(self.srv.roms_missing)
        r, _ = self.req("GET", "/slot-roms/psx/")
        self.assertNotEqual(r.status, 403)
        self.assertEqual(self.req("PUT", "/slot-roms/psx/a.bin", b"x", {"If-None-Match": "*"})[0].status, 201)

    def test_roms_root_vanishing_at_runtime_is_503_and_not_recreated(self):
        os.makedirs(self.roms)
        self.srv = start(self.data, roms_root=self.roms, roms_wait_seconds=0.05)
        self.port = self.srv.server_address[1]
        self.assertEqual(self.req("MKCOL", "/slot-roms/psx")[0].status, 201)
        self.assertEqual(self.req("PUT", "/slot-roms/psx/a.bin", b"x", {"If-None-Match": "*"})[0].status, 201)
        shutil.rmtree(self.roms)  # the mountpoint went away
        for m, path, body in (("GET", "/roms/index.json", None), ("GET", "/slot-roms/psx/a.bin", None),
                              ("PROPFIND", "/slot-roms/", None), ("MKCOL", "/slot-roms/snes", None),
                              ("PUT", "/slot-roms/snes/a.bin", b"x")):
            r, _ = self.req(m, path, body, {"Depth": "1", "If-None-Match": "*"})
            self.assertEqual(r.status, 503, (m, path))
            self.assertIsNotNone(r.getheader("Retry-After"))
        with self.srv._hash_lock:
            self.srv._hash_mem["psx/a.bin"] = (1, 1, "sha256:" + "0" * 64)
            self.srv._hash_dirty = True
        self.srv._hash_flush()
        with self.srv._parts_lock:
            self.srv.parts_save()
        self.assertFalse(os.path.exists(self.roms))
        self.assertEqual(self.req("MKCOL", "/slot-saves")[0].status, 201)
        self.assertEqual(self.req("PUT", "/slot-saves/a.srm", b"s")[0].status, 201)  # saves unaffected

    def test_nit_ntfs_stream_alias_of_slot_roms_is_403(self):
        for p in ("/slot-roms::$INDEX_ALLOCATION/x.bin", "/Slot-ROMS:x/y"):
            self.srv = self.srv or start(self.data, roms_root=self.roms, roms_wait_seconds=0.05)
            self.port = self.srv.server_address[1]
            self.assertEqual(self.req("PUT", p, b"x")[0].status, 403, p)


class RomFolderAlias(unittest.TestCase):
    """3c: another spelling of the default ROM folder (NTFS "SLOT-R~1") never gets the saves rules.
    A symlink in the data root is the Linux stand-in for the short name."""

    req = RomsBase.req

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = os.path.join(self.tmp.name, "data")
        os.makedirs(os.path.join(self.data, "slot-roms", "psx"))
        wr(os.path.join(self.data, "slot-roms", "psx", "a.bin"), b"rom")
        os.symlink("slot-roms", os.path.join(self.data, "SLOT-R~1"))
        self.srv = start(self.data)
        self.port = self.srv.server_address[1]

    def tearDown(self):
        stop(self.srv)
        self.tmp.cleanup()

    def check_refused(self):
        for method, path in (("GET", "/SLOT-R~1/psx/a.bin"), ("PUT", "/SLOT-R~1/psx/a.bin"),
                             ("PUT", "/SLOT-R~1/psx/new.bin"), ("PROPFIND", "/SLOT-R~1/"),
                             ("MKCOL", "/SLOT-R~1/psx/dir")):
            r, _ = self.req(method, path, b"x" if method == "PUT" else None, {"Depth": "1", "If-Match": "*"})
            self.assertEqual(r.status, 403, (method, path))
        self.assertEqual(rd(os.path.join(self.data, "slot-roms", "psx", "a.bin")), b"rom")
        self.assertEqual(os.listdir(os.path.join(self.data, "slot-roms", "psx")), ["a.bin"])
        self.assertEqual(self.req("MKCOL", "/slot-saves")[0].status, 201)
        self.assertEqual(self.req("PUT", "/slot-saves/a.srm", b"s", {"If-None-Match": "*"})[0].status, 201)

    def test_alias_is_403(self):
        self.check_refused()

    def test_alias_is_403_when_realpath_does_not_expand_it(self):
        with mock.patch.object(save_server.os.path, "realpath", os.path.abspath):
            self.check_refused()


class RootSentinel(unittest.TestCase):
    """3a: an unmounted share leaves an empty folder behind; it must not be served as an empty library."""

    req = RomsBase.req

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = os.path.join(self.tmp.name, "data")
        self.roms = os.path.join(self.tmp.name, "roms")
        self.away = os.path.join(self.tmp.name, "away")
        os.makedirs(self.data)
        os.makedirs(self.roms)
        self.srv = None
        self.err = __import__("io").StringIO()
        patch = mock.patch("sys.stderr", self.err)
        patch.start()
        self.addCleanup(patch.stop)

    def tearDown(self):
        self.stop()
        self.tmp.cleanup()

    def stop(self):
        if self.srv is not None:
            stop(self.srv)
            self.srv = None

    def serve(self, **kw):
        self.stop()
        kw.setdefault("roms_init", False)
        self.srv = start(self.data, roms_root=self.roms, roms_wait_seconds=0.02, **kw)
        self.srv.roms_check_seconds = 0
        self.port = self.srv.server_address[1]

    def game(self):
        os.makedirs(os.path.join(self.roms, "psx"))
        wr(os.path.join(self.roms, "psx", "a.bin"), b"rom")

    def status(self, path="/roms/index.json", method="GET", body=None):
        h = {"Depth": "1", "If-None-Match": "*"} if method in ("PUT", "MKCOL") else {"Depth": "1"}
        return self.req(method, path, body, h)[0].status

    def until(self, want):
        end = time.time() + 5
        while time.time() < end and self.status() != want:
            time.sleep(0.02)
        self.assertEqual(self.status(), want)

    def ids(self):
        out = []
        for p in (os.path.join(self.roms, ".slot-server", "root-id"),
                  os.path.join(self.data, ".slot-server", "roms-root-id")):
            out.append(rd(p, "r").strip() if os.path.exists(p) else None)
        return out

    def test_existing_library_gets_the_pair_silently(self):
        self.game()
        self.serve()
        self.assertEqual(self.status(), 200)
        a, b = self.ids()
        self.assertRegex(a, "^[0-9a-f]{16}$")
        self.assertEqual(a, b)
        self.assertEqual(self.err.getvalue(), "")
        self.serve()
        self.assertEqual((self.status(), self.ids()), (200, [a, a]))

    def test_an_emptied_mount_point_is_503_and_nothing_is_written(self):
        self.game()
        self.serve()
        os.rename(self.roms, self.away)   # the share is unmounted: ...
        os.makedirs(self.roms)            # ... its empty mount-point folder stays
        for method, path, body in (("GET", "/roms/index.json", None), ("GET", "/roms/", None),
                                   ("PROPFIND", "/slot-roms/", None), ("GET", "/slot-roms/psx/a.bin", None),
                                   ("PUT", "/slot-roms/snes/b.bin", b"x"), ("MKCOL", "/slot-roms/snes", None)):
            self.assertEqual(self.status(path, method, body), 503, (method, path))
        with self.srv._hash_lock:
            self.srv._hash_dirty = True
        self.srv._hash_flush()
        with self.srv._parts_lock:
            self.srv.parts_save()
        self.assertEqual(os.listdir(self.roms), [])
        self.assertIn("sentinel", self.err.getvalue())
        self.serve()                      # a restart while unmounted stays refused
        self.assertEqual(self.status(), 503)
        self.assertEqual(os.listdir(self.roms), [])
        self.assertIn("--roms-adopt", self.err.getvalue())
        os.rmdir(self.roms)
        os.rename(self.away, self.roms)   # mounted again
        self.until(200)

    def test_empty_first_start_is_503_until_a_game_or_roms_init(self):
        self.serve()
        self.assertEqual(self.status(), 503)
        self.assertEqual(self.ids(), [None, None])
        self.assertEqual(os.listdir(self.roms), [])
        self.assertIn("ROM folder is empty: put a game in it, or start once with --roms-init", self.err.getvalue())
        self.assertEqual(self.req("MKCOL", "/slot-saves")[0].status, 201)  # saves are unaffected
        self.game()
        self.until(200)
        self.assertIsNotNone(self.ids()[0])

    def test_roms_init_serves_a_new_library(self):
        self.serve(roms_init=True)
        self.assertEqual(self.status(), 200)
        self.assertEqual(self.ids()[0], self.ids()[1])
        self.serve()
        self.assertEqual(self.status(), 200)

    def test_adopt_accepts_a_moved_library_but_not_an_empty_folder(self):
        self.game()
        self.serve()
        os.rename(self.roms, self.away)
        os.makedirs(self.roms)
        self.serve(roms_init=True)        # --roms-init never overrides a record
        self.assertEqual(self.status(), 503)
        self.serve(roms_adopt=True)
        self.assertEqual(self.status(), 503)
        os.makedirs(os.path.join(self.roms, "snes"))  # a moved library copied without .slot-server
        self.serve(roms_adopt=True)
        self.assertEqual(self.status(), 200)
        self.assertEqual(self.ids()[0], self.ids()[1])

    def test_data_record_is_not_reachable_and_default_root_has_no_pair(self):
        self.game()
        self.serve()
        for method in ("GET", "PUT", "PROPFIND"):
            self.assertEqual(self.status("/.slot-server/roms-root-id", method, b"x" if method == "PUT" else None),
                             403, method)
        self.assertNotIn(b".slot-server", self.req("PROPFIND", "/", headers={"Depth": "1"})[1])
        self.assertEqual(self.srv.quota_used(), 0)
        self.stop()
        other = os.path.join(self.tmp.name, "data2")
        os.makedirs(os.path.join(other, "slot-roms"))
        self.srv = start(other, roms_init=False)
        self.port = self.srv.server_address[1]
        self.assertEqual(self.status(), 200)
        self.assertFalse(os.path.exists(os.path.join(other, ".slot-server")))


class Test5Copy(RomsBase):
    """test5: COPY under /slot-roms is 405 even onto an existing destination (spec text updated); saves keep 412."""

    def test_copy_status_codes(self):
        self.mk("/slot-roms/psx")
        self.create("/slot-roms/psx/a.bin", b"a")
        self.create("/slot-roms/psx/b.bin", b"b")
        r, _ = self.req("COPY", "/slot-roms/psx/a.bin", headers={"Destination": "/slot-roms/psx/b.bin"})
        self.assertEqual(r.status, 405)
        r, _ = self.req("COPY", "/slot-roms/psx/a.bin", headers={"Destination": "/slot-roms/psx/c.bin"})
        self.assertEqual(r.status, 405)
        self.assertEqual(rd(os.path.join(self.roms, "psx", "b.bin")), b"b")
        self.mk("/slot-saves")
        self.req("PUT", "/slot-saves/a.srm", b"1")
        self.req("PUT", "/slot-saves/b.srm", b"2")
        r, _ = self.req("COPY", "/slot-saves/a.srm", headers={"Destination": "/slot-saves/b.srm"})
        self.assertEqual(r.status, 412)


if __name__ == "__main__":
    unittest.main(verbosity=1)
