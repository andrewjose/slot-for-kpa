#!/usr/bin/env python3
"""Tests for slot-roms (WP-15, docs/rom-sync-spec/50-cli.md section 7). Run:
    python3 -I -m unittest discover -s tools/slot-roms -p 'test_*.py'
Starts the real tools/save-server/save_server.py on 127.0.0.1 (HTTP, temp dirs) and runs the CLI's main()
in-process. stdlib only."""
import base64
import hashlib
import http.server
import io
import json
import os
import py_compile
import shutil
import sys
import tempfile
import threading
import unittest
import urllib.request
from contextlib import redirect_stderr, redirect_stdout

HERE = os.path.dirname(os.path.abspath(__file__))
SAVE_DIR = os.path.abspath(os.path.join(HERE, "..", "save-server"))
sys.path.insert(0, HERE)
sys.path.insert(0, SAVE_DIR)
import save_server  # noqa: E402
import slot_roms  # noqa: E402

PW = "s3cr3t-pw-Z9"
MIB = 1 << 20


class Killed(BaseException):
    pass


def blob(n, seed=1):
    out = bytearray()
    h = hashlib.sha256(str(seed).encode()).digest()
    while len(out) < n:
        h = hashlib.sha256(h).digest()
        out += h
    return bytes(out[:n])


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="slotroms-test-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.root = os.path.join(self.tmp, "srv")
        self.roms = os.path.join(self.root, "slot-roms")
        os.makedirs(self.roms)
        users = {"andrew": hashlib.sha1(PW.encode()).digest()}
        self.srv = save_server.SaveServer(("127.0.0.1", 0), self.root, users, 1 << 20, hash_workers=0)
        self.srv.quiet = True
        self.srv.handle_error = lambda *a: None
        self.srv.roms_index_interval = 0          # the index sees new files at once
        threading.Thread(target=self.srv.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True).start()
        self.addCleanup(self._stop)
        self.url = "http://127.0.0.1:%d" % self.srv.server_address[1]
        self.dest = os.path.join(self.tmp, "dest")
        self.cfgfile = os.path.join(self.tmp, "config.ini")
        self.write_config()
        slot_roms.BACKOFF = (0,)
        slot_roms.HOOKS.clear()
        self.addCleanup(slot_roms.HOOKS.clear)

    def _stop(self):
        self.srv.shutdown()
        self.srv.server_close()

    def write_config(self, extra_server="", extra_local="", url=None):
        with open(self.cfgfile, "w") as fh:
            fh.write("[server]\nurl = %s\nuser = andrew\npassword = %s\n%s\n[local]\ndest = %s\ndevice_name = pc\n%s\n" % (
                url or self.url, PW, extra_server, self.dest, extra_local))

    def seed(self, rel, data):
        p = os.path.join(self.roms, *rel.split("/"))
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "wb") as fh:
            fh.write(data)
        if not os.path.basename(p).startswith("."):
            self.srv.rom_entry(p, os.stat(p))    # hash now (no background workers in tests)
        return p

    def local(self, rel, data=None):
        p = os.path.join(self.dest, *rel.split("/"))
        if data is not None:
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "wb") as fh:
                fh.write(data)
        return p

    def read(self, p):
        with open(p, "rb") as fh:
            return fh.read()

    def run_cli(self, *argv, env=None):
        full = ["--config", self.cfgfile] + list(argv)
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = slot_roms.main(full, env=dict(env or {}))
        return code, out.getvalue(), err.getvalue()

    def jrun(self, *argv, env=None):
        code, out, err = self.run_cli("--json", *argv, env=env)
        try:
            doc = json.loads(out) if out.strip() else None
        except ValueError:
            self.fail("not JSON: %r" % out[:300])
        return code, doc, err


class T01Config(Base):
    def test_01_config_precedence_and_redaction(self):
        # file has a dead address; env a second dead one; the flag wins over both
        self.write_config(url="http://127.0.0.1:1")
        env = {"SLOT_ROMS_URL": "http://127.0.0.1:2"}
        code, _, _ = self.run_cli("status", env=env)
        self.assertEqual(code, 6)                      # env beats file (both dead)
        code, _, _ = self.run_cli("--url", self.url, "status", env=env)
        self.assertEqual(code, 0)                      # flag beats env and file
        # file only
        self.write_config()
        self.assertEqual(self.run_cli("status")[0], 0)
        # env beats file for the password
        self.write_config()
        with open(self.cfgfile) as fh:
            text = fh.read().replace(PW, "wrong-password-1")
        with open(self.cfgfile, "w") as fh:
            fh.write(text)
        self.assertEqual(self.run_cli("status")[0], 5)
        self.assertEqual(self.run_cli("status", env={"SLOT_ROMS_PASSWORD": PW})[0], 0)
        # the password never shows, also with -v and on a 401
        for pw in (PW, "wrong-password-1"):
            code, out, err = self.run_cli("-v", "status", env={"SLOT_ROMS_PASSWORD": pw})
            self.assertNotIn(pw, out + err)
            self.assertIn("password=(set)", err)
        code, out, err = self.run_cli("--json", "-v", "list", env={"SLOT_ROMS_PASSWORD": PW})
        self.assertNotIn(PW, out + err)
        self.assertNotIn(base64.b64encode(("andrew:" + PW).encode()).decode(), out + err)


class T02List(Base):
    def test_02_list_markers(self):
        self.seed(".slotignore", b"*.sav\n")
        self.seed("gba/Have.gba", blob(2000, 1))
        self.seed("psx/Fear (Disc 1).chd", blob(3000, 2))
        self.seed("psx/Fear (Disc 2).chd", blob(3100, 3))
        self.seed("snes/Upd.sfc", blob(4000, 4))
        self.seed("nes/Conf.nes", blob(1000, 5))
        self.seed("gb/Missing.gb", blob(500, 6))
        self.seed("gb/Hidden.sav", blob(500, 7))
        self.local("gba/Have.gba", blob(2000, 1))
        self.local("psx/Fear (Disc 1).chd", blob(3000, 2))
        self.local("nes/Conf.nes", blob(1000, 99))        # differs, never synced -> conflict
        self.assertEqual(self.run_cli("get", "snes/Upd.sfc")[0], 0)
        self.seed("snes/Upd.sfc", blob(4100, 44))           # server changes after our sync -> update
        code, doc, _ = self.jrun("list")
        self.assertEqual(code, 0)
        marks = dict((u["title"], u["local"]) for u in doc["units"])
        self.assertEqual(marks["Have"], "have")
        self.assertEqual(marks["Fear"], "partial")
        self.assertEqual(marks["Upd"], "update")
        self.assertEqual(marks["Conf"], "conflict")
        self.assertIsNone(marks["Missing"])
        self.assertNotIn("Hidden", marks)
        code, doc, _ = self.jrun("list", "--hidden")
        self.assertEqual(dict((u["title"], u["local"]) for u in doc["units"])["Hidden"], "hidden")
        code, doc, _ = self.jrun("list", "gba")
        self.assertEqual([u["title"] for u in doc["units"]], ["Have"])
        self.assertEqual(self.run_cli("list", "nosuch")[0], 4)
        # --local: what is here and whether the server has it
        self.local("gba/OnlyHere.gba", blob(100, 8))
        code, doc, _ = self.jrun("list", "--local")
        lm = dict((u["title"], u["server"]) for u in doc["units"])
        self.assertEqual(lm["Have"], "on server")
        self.assertEqual(lm["OnlyHere"], "new")
        self.assertEqual(lm["Conf"], "conflict")
        code, out, _ = self.run_cli("list", "--files")
        self.assertIn("Fear (Disc 1).chd", out)


class T03Get(Base):
    def test_03_get_match_tiers(self):
        self.seed("gba/Zelda Minish.gba", blob(1500, 1))
        self.seed("snes/Super Mario World.sfc", blob(1500, 2))
        self.seed("nes/Super Mario Bros.nes", blob(1500, 3))
        code, out, _ = self.run_cli("get", "gba/Zelda Minish.gba")          # exact path
        self.assertEqual(code, 0)
        self.assertEqual(self.read(self.local("gba/Zelda Minish.gba")), blob(1500, 1))
        code, out, _ = self.run_cli("get", "snes/super mario world")        # title key, scoped
        self.assertEqual(code, 0)
        self.assertTrue(os.path.exists(self.local("snes/Super Mario World.sfc")))
        # ambiguous: two Mario units, nothing guessed, nothing fetched
        os.remove(self.local("snes/Super Mario World.sfc"))
        code, doc, _ = self.jrun("get", "mario")
        self.assertEqual(code, 3)
        self.assertEqual(sorted(c["title"] for c in doc["ambiguous"]), ["Super Mario Bros", "Super Mario World"])
        self.assertFalse(os.path.exists(self.local("snes/Super Mario World.sfc")))
        self.assertFalse(os.path.exists(self.local("nes/Super Mario Bros.nes")))
        code, _, _ = self.run_cli("get", "mario", "--pick", "1")
        self.assertEqual(code, 0)
        code, _, _ = self.run_cli("get", "mario", "--all")
        self.assertEqual(code, 0)
        self.assertTrue(os.path.exists(self.local("snes/Super Mario World.sfc")))
        self.assertEqual(self.run_cli("get", "no such game anywhere")[0], 4)
        self.assertEqual(self.run_cli("get", "mario", "--pick", "9")[0], 2)


class T04M3u(Base):
    def test_04_m3u_unit_sheet_last(self):
        cue = 'FILE "%s" BINARY\n  TRACK 01 MODE2/2352\n    INDEX 01 00:00:00\n'
        self.seed("psx/Multi/Multi.m3u", b"Multi (Disc 1).cue\nMulti (Disc 2).cue\n")
        for n in (1, 2):
            self.seed("psx/Multi/Multi (Disc %d).cue" % n, (cue % ("Multi (Disc %d).bin" % n)).encode())
            self.seed("psx/Multi/Multi (Disc %d).bin" % n, blob(5000 + n, n))
        order = []
        orig = slot_roms.Engine.download

        def spy(eng, sf, fs, *rest):
            order.append(sf["path"])
            return orig(eng, sf, fs, *rest)
        slot_roms.Engine.download = spy
        self.addCleanup(setattr, slot_roms.Engine, "download", orig)
        code, _, _ = self.run_cli("get", "psx/Multi")
        self.assertEqual(code, 0)
        self.assertEqual(len(order), 5)
        self.assertEqual(order[-1], "psx/Multi/Multi.m3u")
        self.assertEqual(set(order[:2]), set(["psx/Multi/Multi (Disc 1).bin", "psx/Multi/Multi (Disc 2).bin"]))
        self.assertEqual(set(order[2:4]), set(["psx/Multi/Multi (Disc 1).cue", "psx/Multi/Multi (Disc 2).cue"]))
        self.assertEqual(self.read(self.local("psx/Multi/Multi (Disc 2).bin")), blob(5002, 2))


class T05Resume(Base):
    def spy_http(self):
        log = []
        orig = slot_roms.Http.open

        def spy(h, method, path, headers=None, body=None, query="", check_auth=True):
            conn, resp = orig(h, method, path, headers, body, query, check_auth)
            if method == "GET" and "/slot-roms/" in path:
                log.append((dict(headers or {}), resp.status))
            return conn, resp
        slot_roms.Http.open = spy
        self.addCleanup(setattr, slot_roms.Http, "open", orig)
        return log

    def test_05_resume_with_range_and_restart_on_change(self):
        data = blob(3 * MIB, 11)
        self.seed("snes/Big.sfc", data)
        log = self.spy_http()
        slot_roms.HOOKS["after_bytes"] = (MIB, Killed())
        with self.assertRaises(Killed):
            self.run_cli("get", "snes/Big.sfc")
        slot_roms.HOOKS.clear()
        parts = os.path.join(self.dest, ".slot-roms", "parts")
        pf = [n for n in os.listdir(parts) if n.endswith(".part")]
        self.assertEqual(len(pf), 1)
        held = os.path.getsize(os.path.join(parts, pf[0]))
        self.assertTrue(MIB <= held < 3 * MIB)
        self.assertFalse(os.path.exists(self.local("snes/Big.sfc")))
        del log[:]
        self.assertEqual(self.run_cli("get", "snes/Big.sfc")[0], 0)
        self.assertEqual(log[0][0].get("Range"), "bytes=%d-" % held)
        self.assertIn("If-Range", log[0][0])
        self.assertEqual(log[0][1], 206)
        self.assertEqual(self.read(self.local("snes/Big.sfc")), data)
        self.assertEqual(os.listdir(parts), [])
        # interrupt again, then the server file changes: If-Range fails -> 200 -> restart from 0
        os.remove(self.local("snes/Big.sfc"))
        self.local("x")  # no-op
        slot_roms.HOOKS["after_bytes"] = (MIB, Killed())
        with self.assertRaises(Killed):
            self.run_cli("get", "snes/Big.sfc")
        slot_roms.HOOKS.clear()
        new = blob(3 * MIB, 12)
        self.seed("snes/Big.sfc", new)
        del log[:]
        self.assertEqual(self.run_cli("get", "snes/Big.sfc")[0], 0)
        self.assertIn("If-Range", log[0][0])
        self.assertEqual(log[0][1], 200)
        self.assertEqual(self.read(self.local("snes/Big.sfc")), new)


class T06Hash(Base):
    def test_06_hash_mismatch_retry_then_fail(self):
        self.seed("gba/H.gba", blob(4000, 5))
        cfg = slot_roms.load_config(self._args(), {}, slot_roms.Out())
        cfg["dest"] = self.dest
        out = slot_roms.Out()
        out.quiet = True
        eng = slot_roms.Engine(cfg, out, slot_roms.Http(cfg, out), self.dest)
        os.makedirs(self.dest)
        sf = [f for f in eng.fetch_index()["files"] if f["path"] == "gba/H.gba"][0]
        sf = dict(sf, hash="sha256:" + "0" * 64)
        gets = []
        orig = slot_roms.Http.open

        def spy(h, method, path, *a, **k):
            if method == "GET" and "/slot-roms/" in path:
                gets.append(path)
            return orig(h, method, path, *a, **k)
        slot_roms.Http.open = spy
        self.addCleanup(setattr, slot_roms.Http, "open", orig)
        target = os.path.join(self.dest, "gba", "H.gba")
        with self.assertRaises(slot_roms.FileFail) as cm:
            eng.download(sf, target)
        self.assertIn("did not match", str(cm.exception))
        self.assertEqual(len(gets), 2)                       # one retry from 0
        self.assertFalse(os.path.exists(target))
        self.assertEqual(os.listdir(os.path.join(self.dest, ".slot-roms", "parts")), [])

    def _args(self):
        return slot_roms.build_parser().parse_args(["--config", self.cfgfile, "list"])


class T07Missing(Base):
    def test_07_missing_dry_run_and_no_tty(self):
        self.seed("gba/A.gba", blob(1000, 1))
        self.seed("gba/B.gba", blob(1100, 2))
        code, out, _ = self.run_cli("--dry-run", "missing")
        self.assertEqual(code, 0)
        self.assertIn("A", out)
        self.assertFalse(os.path.exists(self.dest))              # nothing created
        code, out, _ = self.run_cli("missing")                   # no TTY, no --yes: list only
        self.assertEqual(code, 0)
        self.assertIn("not fetching", out)
        self.assertFalse(os.path.exists(self.local("gba/A.gba")))
        code, out, _ = self.run_cli("missing", "--yes")
        self.assertEqual(code, 0)
        self.assertEqual(self.read(self.local("gba/B.gba")), blob(1100, 2))
        self.assertIn("Fetched 2 files", out)
        code, out, _ = self.run_cli("--dry-run", "sync", "gba")
        self.assertEqual(code, 0)
        self.assertIn("Nothing to do", out)


class T08Sync(Base):
    def test_08_push_only_with_flag_and_412_race(self):
        self.seed("gba/Srv.gba", blob(1000, 1))
        self.local("gba/New.gba", blob(800, 2))
        self.assertEqual(self.run_cli("sync", "gba")[0], 0)
        self.assertEqual(self.read(self.local("gba/Srv.gba")), blob(1000, 1))
        self.assertFalse(os.path.exists(os.path.join(self.roms, "gba", "New.gba")))   # no --push: nothing up
        code, out, _ = self.run_cli("--dry-run", "sync", "gba", "--push")
        self.assertIn("PUSH", out)
        self.assertFalse(os.path.exists(os.path.join(self.roms, "gba", "New.gba")))
        code, out, _ = self.run_cli("sync", "gba", "--push")                    # no TTY, no --yes: no first push
        self.assertFalse(os.path.exists(os.path.join(self.roms, "gba", "New.gba")))
        self.assertIn("not pushing", out)
        self.assertEqual(self.run_cli("sync", "gba", "--push", "--yes")[0], 0)
        self.assertEqual(self.read(os.path.join(self.roms, "gba", "New.gba")), blob(800, 2))
        self.assertEqual(self.run_cli("sync", "gba", "--push", "--yes")[0], 0)  # create-only: second run is a no-op
        # 412 race: the same path appears on the server between the plan and the upload
        self.local("gba/Race.gba", blob(700, 3))
        raced = []

        def before(path):
            if path == "gba/Race.gba" and not raced:
                raced.append(1)
                self.seed("gba/Race.gba", blob(710, 4))
        slot_roms.HOOKS["before_push"] = before
        code, out, _ = self.run_cli("sync", "gba", "--push", "--yes")
        self.assertEqual(code, 0, out)
        self.assertEqual(self.read(self.local("gba/Race.gba")), blob(710, 4))              # server copy here
        self.assertEqual(self.read(self.local("gba/Race (from pc).gba")), blob(700, 3))    # ours kept
        self.assertEqual(self.read(os.path.join(self.roms, "gba", "Race (from pc).gba")), blob(700, 3))
        self.assertEqual(self.read(os.path.join(self.roms, "gba", "Race.gba")), blob(710, 4))

    def test_08b_push_large_file_resumable(self):
        size = 65 * MIB + 5
        p = self.local("ps2/Huge.iso", b"")
        with open(p, "wb") as fh:
            fh.truncate(size)
            fh.seek(12345)
            fh.write(b"hello")
        self.assertEqual(self.run_cli("sync", "nosuch", "--push", "--yes")[0], 4)   # on neither side
        code, out, _ = self.run_cli("sync", "ps2", "--push", "--yes")
        self.assertEqual(code, 0, out)
        sp = os.path.join(self.roms, "ps2", "Huge.iso")
        self.assertEqual(os.path.getsize(sp), size)
        with open(sp, "rb") as fh:
            fh.seek(12345)
            self.assertEqual(fh.read(5), b"hello")


class T09Conflicts(Base):
    def test_09_conflict_names_single_and_set(self):
        self.seed("nes/Zelda (USA).nes", b"SERVER")
        self.local("nes/Zelda (USA).nes", b"LOCAL1")
        self.assertEqual(self.run_cli("sync", "nes")[0], 0)
        self.assertEqual(self.read(self.local("nes/Zelda (USA).nes")), b"SERVER")
        self.assertEqual(self.read(self.local("nes/Zelda (USA) (from pc).nes")), b"LOCAL1")
        # the name is taken: (from pc 2)
        self.seed("nes/Zelda (USA).nes", b"SERVER-v2-longer")
        self.local("nes/Zelda (USA).nes", b"LOCAL2")      # never synced as such (base differs) -> conflict
        code, out, _ = self.run_cli("--dry-run", "sync", "nes")
        self.assertIn("CONFLICT", out)
        self.assertIn("(from pc 2).nes", out)
        # cue/bin set: the whole local set moves into a folder
        cue = 'FILE "Game.bin" BINARY\n  TRACK 01 MODE2/2352\n    INDEX 01 00:00:00\n'
        self.seed("psx/Game/Game.cue", cue.encode())
        self.seed("psx/Game/Game.bin", blob(3000, 1))
        self.local("psx/Game/Game.cue", (cue + "REM mine\n").encode())
        self.local("psx/Game/Game.bin", blob(3000, 2))
        code, out, _ = self.run_cli("sync", "psx")
        self.assertEqual(code, 0, out)
        self.assertEqual(self.read(self.local("psx/Game/Game.bin")), blob(3000, 1))
        self.assertEqual(self.read(self.local("psx/Game/Game.cue")), cue.encode())
        self.assertEqual(self.read(self.local("psx/Game/Game (from pc)/Game.bin")), blob(3000, 2))
        self.assertEqual(self.read(self.local("psx/Game/Game (from pc)/Game.cue")), (cue + "REM mine\n").encode())


class FakeServer(object):
    """Just enough of the server for the request commands (the real queue is WP-6)."""

    def __init__(self):
        self.posts = []
        self.queue = {}
        outer = self

        class H(http.server.BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def _send(self, code, body=b"", ctype="application/json"):
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                path = self.path.split("?")[0]
                if path == "/roms/index.json":
                    names = [("psx", "Metal Slug.chd"), ("psx", "Super Mario Kart.chd"), ("psx", "Super Mario Bros.chd")]
                    files = [{"path": "%s/%s" % (s, n), "system": s, "size": 1000 + i, "hash": None, "etag": None,
                              "unit": "u%d" % i, "ignored": None} for i, (s, n) in enumerate(names)]
                    units = [{"id": "u%d" % i, "system": s, "title": n[:-4], "kind": "single",
                              "primary": "%s/%s" % (s, n), "files": ["%s/%s" % (s, n)], "size": 1000 + i, "missing": []}
                             for i, (s, n) in enumerate(names)]
                    doc = {"version": 1, "complete": True, "server_rules": {"text": ""},
                           "systems": [{"name": "psx", "files": 3, "units": 3, "bytes": 3003}],
                           "files": files, "units": units}
                    return self._send(200, json.dumps(doc).encode())
                if path.startswith("/slot-roms/_requests/"):
                    dev = path.rsplit("/", 1)[1][:-5]
                    reqs = outer.queue.get(dev)
                    if reqs is None:
                        return self._send(404)
                    return self._send(200, json.dumps({"version": 1, "device": dev, "requests": reqs}).encode())
                self._send(404)

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(n))
                dev = self.path.rsplit("/", 1)[1][:-5]
                rid = "r-test-%d" % (len(outer.posts) + 1)
                outer.posts.append((dev, body))
                outer.queue.setdefault(dev, []).append(dict(body, id=rid, at="2026-12-19T10:00:00Z"))
                self._send(201, json.dumps({"id": rid}).encode())

        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=self.httpd.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True).start()
        self.url = "http://127.0.0.1:%d" % self.httpd.server_address[1]

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class T10Request(Base):
    def test_10_request_posts_requests_shows_ambiguous_posts_nothing(self):
        fake = FakeServer()
        self.addCleanup(fake.close)
        self.write_config(url=fake.url)
        code, doc, _ = self.jrun("request", "odin3", "get", "metal slug")
        self.assertEqual(code, 0)
        self.assertTrue(doc["id"].startswith("r-"))
        dev, body = fake.posts[0]
        self.assertEqual(dev, "odin3")
        self.assertEqual(body["op"], "get")
        self.assertEqual(body["args"]["query"], "psx/Metal Slug.chd")      # one exact unit path
        self.assertFalse(body["yes"])
        n = len(fake.posts)
        code, doc, _ = self.jrun("request", "odin3", "get", "mario")       # ambiguous: nothing posted
        self.assertEqual(code, 3)
        self.assertEqual(len(doc["ambiguous"]), 2)
        self.assertEqual(len(fake.posts), n)
        self.assertEqual(self.run_cli("request", "odin3", "get", "zzzz nothing")[0], 4)
        code, doc, _ = self.jrun("request", "odin3", "missing", "psx", "--yes")
        self.assertEqual(code, 0)
        self.assertEqual(fake.posts[-1][1]["args"], {"system": "psx"})
        self.assertTrue(fake.posts[-1][1]["yes"])
        self.assertEqual(self.run_cli("request", "odin3", "sync", "nosuch")[0], 4)
        self.assertEqual(self.run_cli("request", "bad device!", "missing")[0], 2)
        self.assertEqual(self.run_cli("--dry-run", "request", "odin3", "sync", "psx")[0], 0)
        code, doc, _ = self.jrun("requests", "odin3")
        self.assertEqual(code, 0)
        self.assertEqual([r["op"] for r in doc["pending"]], ["get", "missing"])
        code, out, _ = self.run_cli("requests", "odin3")
        self.assertIn("2 pending", out)

    def test_10b_request_against_real_server(self):
        """Needs the WP-6 request queue on the server; skipped while POST is not accepted there."""
        req = urllib.request.Request(self.url + "/slot-roms/_requests/probe1.json", data=b'{"op":"missing","args":{"system":null}}',
                                     method="POST", headers={
                                         "Authorization": "Basic " + base64.b64encode(("andrew:%s" % PW).encode()).decode(),
                                         "Content-Type": "application/json"})
        try:
            urllib.request.urlopen(req, timeout=5)
        except urllib.error.HTTPError as e:
            if e.code in (404, 405, 501):
                self.skipTest("server has no request queue yet (WP-6)")
        self.seed("gba/A.gba", blob(100, 1))
        self.assertEqual(self.run_cli("request", "odin3", "sync", "gba", "--yes")[0], 0)
        code, doc, _ = self.jrun("requests", "odin3")
        self.assertEqual(len(doc["pending"]), 1)


class T11Ignore(Base):
    def test_11_ignore_test_reports_deciding_rule_per_layer(self):
        self.seed(".slotignore", b"*.sav\n/ps2/\n")
        self.seed("gba/x.gba", b"1")                      # makes the roms root non-empty; rules come with the index
        self.write_config(extra_local="ignore = *.bak;!keep.sav")
        code, out, _ = self.run_cli("ignore", "test", "gba\\Thumbs.db")
        self.assertIn("built-in rule line 2 (Thumbs.db)", out)
        code, out, _ = self.run_cli("ignore", "test", "slot-roms/psx/Game.sav")
        self.assertIn("psx/Game.sav: skipped by server rule line 1 (*.sav)", out)
        code, out, _ = self.run_cli("ignore", "test", "gba/x.bak")
        self.assertIn("skipped by device rule line 1 (*.bak)", out)
        code, out, _ = self.run_cli("ignore", "test", "psx/keep.sav")
        self.assertIn("kept: device rule line 2 (!keep.sav) brings it back", out)
        code, out, _ = self.run_cli("ignore", "test", "ps2/keep.iso")
        self.assertIn("skipped because folder ps2 is skipped by server rule line 2 (/ps2/)", out)
        self.assertIn("use ps2/* instead", out)
        code, out, _ = self.run_cli("ignore", "test", "gba/Game.gba")
        self.assertIn("gba/Game.gba: kept (no rule matches)", out)
        code, out, _ = self.run_cli("ignore", "test", "_devices/x")
        self.assertIn("reserved for slot", out)
        code, doc, _ = self.jrun("ignore", "test", "psx/Game.sav")
        self.assertTrue(doc["ignored"])
        self.assertEqual(doc["rule"], "server:1 *.sav")
        code, doc, _ = self.jrun("ignore", "show")
        layers = dict((d["layer"], d) for d in doc["layers"])
        self.assertEqual(layers["server"]["rules"][0], {"line": 1, "text": "*.sav"})
        self.assertEqual(layers["device"]["rules"][1]["text"], "!keep.sav")
        code, out, _ = self.run_cli("ignore", "show")
        self.assertIn("[server]", out)


class T12Common(unittest.TestCase):
    def test_12_romsync_common_copy_is_byte_identical(self):
        # 50-cli.md section 1: the CLI folder carries a byte-identical copy of the server module,
        # so a tool folder copied on its own works and drift is caught here.
        with open(os.path.join(HERE, "romsync_common.py"), "rb") as a, \
                open(os.path.join(SAVE_DIR, "romsync_common.py"), "rb") as b:
            self.assertEqual(a.read(), b.read(), "tools/slot-roms/romsync_common.py differs from "
                             "tools/save-server/romsync_common.py; copy it again")

    def test_12b_tool_folder_works_on_its_own(self):
        # copy only the CLI folder files somewhere else: it must start without ../save-server
        import subprocess
        tmp = tempfile.mkdtemp(prefix="slotroms-alone-")
        self.addCleanup(shutil.rmtree, tmp, True)
        for n in ("slot_roms.py", "romsync_common.py"):
            shutil.copy(os.path.join(HERE, n), os.path.join(tmp, n))
        r = subprocess.run([sys.executable, "-I", os.path.join(tmp, "slot_roms.py"), "--help"],
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
        self.assertEqual(r.returncode, 0, r.stderr.decode("utf-8", "replace"))
        os.remove(os.path.join(tmp, "romsync_common.py"))      # and fails clearly without it
        r = subprocess.run([sys.executable, "-I", os.path.join(tmp, "slot_roms.py"), "--help"],
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
        self.assertEqual(r.returncode, 2)


class T13Dest(Base):
    def test_13_dest_inside_server_root_refused(self):
        self.seed("psx/G.chd", b"x")
        inside = os.path.join(self.roms, "psx")
        self.write_config(extra_server="roms_root = %s" % self.roms)
        code, out, err = self.run_cli("--to", inside, "get", "G")
        self.assertEqual(code, 2)
        self.assertIn("server's own ROM folder", err)
        code, out, err = self.run_cli("--to", self.roms, "missing", "--yes")
        self.assertEqual(code, 2)
        # without a configured root the .slot-server folder gives it away
        self.write_config()
        os.makedirs(os.path.join(self.roms, ".slot-server"), exist_ok=True)
        code, out, err = self.run_cli("--to", self.roms, "missing", "--yes")
        self.assertEqual(code, 2)
        self.assertEqual(os.listdir(os.path.join(self.roms, "psx")), ["G.chd"])


class T15Round2(Base):
    """FIX-CLI: late local files, partial listings, removed-here guard, ETag resume."""

    def patch(self, owner, name, fn):
        raw = owner.__dict__[name]            # keeps staticmethod wrappers intact
        orig = getattr(owner, name)
        setattr(owner, name, fn(orig))
        self.addCleanup(setattr, owner, name, raw)

    def test_15a_missing_download_never_replaces_a_file_that_appeared_late(self):
        self.seed("nes/Late.nes", b"SERVER-COPY")

        def wrap(orig):
            def dl(eng, sf, fs, create_only=False):
                self.local("nes/Late.nes", b"MINE-APPEARED")     # appears after planning, before the finish
                return orig(eng, sf, fs, create_only)
            return dl
        self.patch(slot_roms.Engine, "download", wrap)
        self.assertEqual(self.run_cli("missing", "nes", "--yes")[0], 0)
        names = sorted(n for n in os.listdir(os.path.join(self.dest, "nes")))
        self.assertEqual(names, ["Late (from pc).nes", "Late.nes"])
        self.assertEqual(self.read(self.local("nes/Late (from pc).nes")), b"MINE-APPEARED")
        self.assertEqual(self.read(self.local("nes/Late.nes")), b"SERVER-COPY")

    def test_15b_missing_download_checks_before_starting_too(self):
        self.seed("nes/Early.nes", b"SERVER-COPY")

        def wrap(orig):
            def order(acts):
                self.local("nes/Early.nes", b"MINE-EARLY")      # after the plan was made
                return orig(acts)
            return order
        self.patch(slot_roms.Engine, "order_actions", lambda orig: staticmethod(wrap(orig)))
        self.assertEqual(self.run_cli("missing", "nes", "--yes")[0], 0)
        self.assertEqual(self.read(self.local("nes/Early (from pc).nes")), b"MINE-EARLY")
        self.assertEqual(self.read(self.local("nes/Early.nes")), b"SERVER-COPY")

    def test_15c_update_rechecks_the_local_hash_against_the_base(self):
        self.seed("nes/Up.nes", b"V1-SERVER")
        self.assertEqual(self.run_cli("missing", "nes", "--yes")[0], 0)
        self.seed("nes/Up.nes", b"V2-SERVER-LONGER")
        # untouched local copy: a plain update
        self.assertEqual(self.run_cli("get", "Up")[0], 0)
        self.assertEqual(self.read(self.local("nes/Up.nes")), b"V2-SERVER-LONGER")
        self.assertFalse(os.path.exists(self.local("nes/Up (from pc).nes")))
        # the server changes again; the local file is edited after planning
        self.seed("nes/Up.nes", b"V3-SERVER-EVEN-LONGER")

        def wrap(orig):
            def order(acts):
                self.local("nes/Up.nes", b"MY-EDIT")
                return orig(acts)
            return order
        self.patch(slot_roms.Engine, "order_actions", lambda orig: staticmethod(wrap(orig)))
        self.assertEqual(self.run_cli("get", "Up")[0], 0)
        self.assertEqual(self.read(self.local("nes/Up (from pc).nes")), b"MY-EDIT")
        self.assertEqual(self.read(self.local("nes/Up.nes")), b"V3-SERVER-EVEN-LONGER")

    def partial_index(self):
        def wrap(orig):
            def fetch(eng, *a, **k):
                doc = orig(eng, *a, **k)
                doc["complete"] = False
                return doc
            return fetch
        self.patch(slot_roms.Engine, "fetch_index", wrap)

    def test_15d_partial_listing_defers_conflicts_and_gone_but_fetches_missing(self):
        self.seed("nes/Clash.nes", b"SERVER-CLASH")
        self.local("nes/Clash.nes", b"LOCAL-CLASH")
        self.seed("nes/Fresh.nes", b"FRESH")
        # a file we synced once that the server (partial listing) does not show
        self.local("nes/Old.nes", b"OLD")
        self.partial_index()
        code, out, _ = self.run_cli("sync", "nes")
        self.assertEqual(code, 0, out)
        self.assertEqual(self.read(self.local("nes/Clash.nes")), b"LOCAL-CLASH")       # nothing renamed
        self.assertFalse(os.path.exists(self.local("nes/Clash (from pc).nes")))
        self.assertIn("deferred", out)
        self.assertEqual(self.read(self.local("nes/Fresh.nes")), b"FRESH")              # MISSING still runs
        self.assertNotIn("no longer on the server", out)

    def test_15e_partial_listing_never_calls_a_known_file_gone(self):
        self.seed("nes/Keep.nes", b"KEEP")
        self.assertEqual(self.run_cli("missing", "nes", "--yes")[0], 0)
        os.remove(os.path.join(self.roms, "nes", "Keep.nes"))
        self.seed("nes/Other.nes", b"OTHER")
        code, out, _ = self.run_cli("sync", "nes")
        self.assertIn("no longer on the server", out)             # complete listing: said
        self.partial_index()
        code, out, _ = self.run_cli("sync", "nes")
        self.assertNotIn("no longer on the server", out)          # partial listing: not said
        self.assertEqual(self.read(self.local("nes/Keep.nes")), b"KEEP")

    def known_system(self, n=4):
        self.write_config(extra_local="track_removed = true")
        for i in range(n):
            self.seed("nes/G%d.nes" % i, blob(500 + i, i))
        self.assertEqual(self.run_cli("missing", "nes", "--yes")[0], 0)

    def test_15f_fewer_than_half_present_records_nothing_but_still_syncs(self):
        self.known_system(4)
        for i in range(3):
            os.remove(self.local("nes/G%d.nes" % i))
        self.seed("nes/New.nes", b"NEW-ON-SERVER")
        code, out, _ = self.run_cli("sync", "nes")
        self.assertEqual(code, 0, out)
        removed = slot_roms.read_json(os.path.join(self.dest, ".slot-roms", "removed-here.json"), {})
        self.assertFalse(removed.get("files") if isinstance(removed, dict) else removed, removed)
        self.assertEqual(self.read(self.local("nes/New.nes")), b"NEW-ON-SERVER")        # system not skipped
        for i in range(3):
            self.assertTrue(os.path.exists(self.local("nes/G%d.nes" % i)))             # missing ones come back

    def test_15g_unmounted_root_skips_the_system(self):
        self.known_system(3)
        shutil.rmtree(os.path.join(self.dest, "nes"))
        code, out, _ = self.run_cli("sync", "nes")
        self.assertEqual(code, 0, out)
        self.assertIn("unavailable", out)
        self.assertFalse(os.path.exists(os.path.join(self.dest, "nes")))                # nothing fetched

    def test_15h_resume_stores_the_get_etag_when_the_index_has_none(self):
        data = blob(3 * MIB, 21)
        self.seed("snes/Big.sfc", data)

        def wrap(orig):
            def fetch(eng, *a, **k):
                doc = orig(eng, *a, **k)
                for f in doc["files"]:
                    f["hash"] = None
                    f["etag"] = None
                return doc
            return fetch
        self.patch(slot_roms.Engine, "fetch_index", wrap)
        log = []
        orig_open = slot_roms.Http.open

        def spy(h, method, path, headers=None, body=None, query="", check_auth=True):
            conn, resp = orig_open(h, method, path, headers, body, query, check_auth)
            if method == "GET" and "/slot-roms/" in path:
                log.append((dict(headers or {}), resp.status))
            return conn, resp
        slot_roms.Http.open = spy
        self.addCleanup(setattr, slot_roms.Http, "open", orig_open)
        slot_roms.HOOKS["after_bytes"] = (MIB, Killed())
        with self.assertRaises(Killed):
            self.run_cli("get", "snes/Big.sfc")
        slot_roms.HOOKS.clear()
        parts = os.path.join(self.dest, ".slot-roms", "parts")
        meta = [n for n in os.listdir(parts) if n.endswith(".json")]
        etag = slot_roms.read_json(os.path.join(parts, meta[0]), {}).get("etag")
        self.assertTrue(etag and etag.startswith('"'), etag)
        del log[:]
        self.assertEqual(self.run_cli("get", "snes/Big.sfc")[0], 0)
        self.assertEqual(log[0][0].get("If-Range"), etag)
        self.assertEqual(log[0][1], 206)
        self.assertEqual(self.read(self.local("snes/Big.sfc")), data)
        # changed file: interrupt, change, resume -> clean restart with the new content
        os.remove(self.local("snes/Big.sfc"))
        slot_roms.HOOKS["after_bytes"] = (MIB, Killed())
        with self.assertRaises(Killed):
            self.run_cli("get", "snes/Big.sfc")
        slot_roms.HOOKS.clear()
        new = blob(3 * MIB, 22)
        self.seed("snes/Big.sfc", new)
        del log[:]
        self.assertEqual(self.run_cli("get", "snes/Big.sfc")[0], 0)
        self.assertEqual(log[0][1], 200)
        self.assertEqual(self.read(self.local("snes/Big.sfc")), new)


class T40Report(Base):
    """test21: `report` posts a request, waits for status.json, saves it with the logs. The device is simulated
    against the real server's files."""

    def setUp(self):
        Base.setUp(self)
        slot_roms.REPORT_POLL = 0.02
        self.addCleanup(setattr, slot_roms, "REPORT_POLL", 5)
        self.out = os.path.join(self.tmp, "reports")

    def queue(self, device="odin3"):
        p = os.path.join(self.roms, "_requests", device + ".json")
        if not os.path.exists(p):
            return []
        with open(p, "r", encoding="utf-8") as fh:
            return json.load(fh)["requests"]

    def put_log(self, name, data, device="odin3"):
        d = os.path.join(self.root, "slot-saves", "_logs", device)
        os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, name), "wb") as fh:
            fh.write(data)

    def status(self, rid, logs=("slot-log.txt", "slot-log.1.txt"), **extra):
        doc = {"version": 1, "request_id": rid, "device": "odin3", "model": "Test Model", "app_version": "3.3.0-test21",
               "generated": "2026-12-24T10:00:00Z",
               "cloud": {"known": True, "icon": "waiting", "why": "one save is not sent",
                         "waiting": [{"kind": "save", "game": "Zelda", "why": "no network"}]},
               "roms": {"state": "idle", "queue": {"open": 2, "failed": 1}, "needs_you": [{"path": "a", "reason": "b"}],
                        "modes": {"gba": "auto", "snes": "off"}},
               "logs": [{"name": n, "bytes": 1} for n in logs]}
        doc.update(extra)
        return json.dumps(doc).encode("utf-8")

    def answer(self, device="odin3", **kw):
        """A device that answers the queued request: logs first, status last, then the entry is cleared."""
        def hook():
            q = self.queue(device)
            if q:
                for n in kw.get("logs", ("slot-log.txt", "slot-log.1.txt")):
                    self.put_log(n, ("log " + n).encode(), device)
                self.put_log("status.json", self.status(q[-1]["id"], **kw), device)
                os.remove(os.path.join(self.roms, "_requests", device + ".json"))
        slot_roms.HOOKS["report_poll"] = hook

    def saved(self):
        dirs = os.listdir(self.out)
        self.assertEqual(len(dirs), 1, dirs)
        return os.path.join(self.out, dirs[0]), sorted(os.listdir(os.path.join(self.out, dirs[0])))

    def test_a_wrongly_spelled_device_is_refused_with_its_right_name(self):
        os.makedirs(os.path.join(self.roms, "_devices", "RG Rotate"))
        code, _, err = self.run_cli("report", "RG_Rotate", "--wait", "0")
        self.assertEqual(code, 2)
        self.assertIn("RG Rotate", err)
        self.assertEqual(self.queue("RG_Rotate"), [])
        code, out, _ = self.run_cli("report", "Nobody", "--wait", "0")
        self.assertEqual(code, 0)
        self.assertIn("Warning", out)
        self.assertEqual(self.run_cli("report", "RG Rotate", "--wait", "0")[0], 0)

    def test_post_only(self):
        code, doc, _ = self.jrun("report", "odin3", "--wait", "0")
        self.assertEqual(code, 0)
        q = self.queue()
        self.assertEqual([(x["id"], x["op"], x["args"], x["from"]) for x in q],
                         [(doc["id"], "report", {"logs": True}, "pc")])
        self.assertEqual(self.run_cli("report", "odin3", "--wait", "0", "--no-logs")[0], 0)
        self.assertEqual(self.queue()[-1]["args"], {"logs": False})

    def test_wait_saves_status_and_logs_and_prints_a_summary(self):
        self.answer()
        code, out, err = self.run_cli("report", "odin3", "--out", self.out)
        self.assertEqual(code, 0, err)
        folder, names = self.saved()
        self.assertTrue(os.path.basename(folder).startswith("odin3-"))
        self.assertEqual(names, ["slot-log.1.txt", "slot-log.txt", "status.json"])
        self.assertEqual(self.read(os.path.join(folder, "slot-log.txt")), b"log slot-log.txt")
        for text in ("app 3.3.0-test21", "icon waiting: one save is not sent", "save Zelda: no network",
                     "2 open, 1 failed; 1 need you", "gba=auto, snes=off", folder):
            self.assertIn(text, out)

    def test_no_logs_and_stale_logs_are_not_fetched(self):
        self.put_log("slot-log.1.txt", b"old")
        self.answer(logs=("slot-log.txt",))
        self.assertEqual(self.run_cli("report", "odin3", "--out", self.out)[0], 0)
        self.assertEqual(self.saved()[1], ["slot-log.txt", "status.json"])
        shutil.rmtree(self.out)
        self.answer()
        self.assertEqual(self.run_cli("report", "odin3", "--no-logs", "--out", self.out)[0], 0)
        self.assertEqual(self.saved()[1], ["status.json"])

    def test_names_from_the_answer_are_never_used_and_control_characters_are_escaped(self):
        self.put_log("status.json", self.status("r-x", logs=("../../evil", "slot-log.txt"), model="M\x1b[2J\u202e",
                                                cloud={"icon": "ok\nfake", "waiting": "nonsense"}))
        self.put_log("slot-log.txt", b"x")
        code, out, err = self.run_cli("report", "odin3", "--last", "--out", self.out)
        self.assertEqual(code, 0, err)
        self.assertEqual(self.saved()[1], ["slot-log.txt", "status.json"])
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "evil")))
        self.assertNotIn("\x1b", out)
        self.assertNotIn("\u202e", out)
        self.assertIn("\\x1b", out)
        self.assertIn("ok\\nfake", out)

    def test_last_posts_nothing_and_without_a_report_is_not_found(self):
        code, _, err = self.run_cli("report", "odin3", "--last", "--out", self.out)
        self.assertEqual(code, 4)
        self.assertIn("no report", err)
        self.put_log("status.json", self.status("r-old", logs=()))
        self.assertEqual(self.run_cli("report", "odin3", "--last", "--out", self.out)[0], 0)
        self.assertEqual(self.queue(), [])

    def test_a_report_to_an_older_request_is_not_taken_and_times_out(self):
        self.put_log("status.json", self.status("r-old"))
        code, _, err = self.run_cli("report", "odin3", "--wait", "1", "--out", self.out)
        self.assertEqual(code, 1)
        self.assertIn("Not answered yet. slot. answers while it is open on the shelf. Run again with --last.", err)
        self.assertFalse(os.path.exists(self.out))
        self.assertEqual(len(self.queue()), 1)

    def test_entry_cleared_without_a_report_means_off_or_old(self):
        def off():
            if self.queue():
                os.remove(os.path.join(self.roms, "_requests", "odin3.json"))
        slot_roms.HOOKS["report_poll"] = off
        code, _, err = self.run_cli("report", "odin3", "--out", self.out)
        self.assertEqual(code, 1)
        self.assertIn("answered without a report: Answer Debug Requests is off there, or its slot. is older than test21",
                      err)
        self.assertFalse(os.path.exists(self.out))

    def test_old_server_says_update_save_server(self):
        ops = save_server.REQUEST_OPS
        save_server.REQUEST_OPS = ("get", "missing", "sync")
        self.addCleanup(setattr, save_server, "REQUEST_OPS", ops)
        code, _, err = self.run_cli("report", "odin3")
        self.assertEqual(code, 6)
        self.assertIn("update save_server.py", err)

    def test_device_name_is_sanitized_like_the_app(self):
        long = "My Handheld (bedroom) number two"
        self.assertEqual(slot_roms.report_device(long), "My Handheld bedroom numb")
        self.assertEqual(slot_roms.report_device("Odin3 Portal"), "Odin3 Portal")
        for bad in ("", "..", "///"):
            self.assertEqual(self.run_cli("report", bad)[0], 2, bad)
        self.answer(device="Odin3 Portal")
        self.assertEqual(self.run_cli("report", "Odin3 Portal", "--out", self.out)[0], 0)

    def test_dry_run_posts_nothing(self):
        self.assertEqual(self.run_cli("--dry-run", "report", "odin3")[0], 0)
        self.assertEqual(self.queue(), [])


class T14Syntax(unittest.TestCase):
    def test_14_py_compile_every_script(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, tmp, True)
        names = [n for n in os.listdir(HERE) if n.endswith(".py")]
        self.assertIn("slot_roms.py", names)
        for n in names:
            py_compile.compile(os.path.join(HERE, n), cfile=os.path.join(tmp, n + "c"), doraise=True)


class Test5Cleartext(unittest.TestCase):
    """test5 review: plain http only to loopback, like the app; https for everything else, .ts.net included."""

    def http(self, url):
        cfg = {"url": url, "timeout": 5, "user": "u", "password": "p", "ca_file": ""}
        return slot_roms.Http(cfg, slot_roms.Out())

    def test_http_to_loopback_is_allowed(self):
        for u in ("http://127.0.0.1:8090", "http://localhost:8090", "http://LOCALHOST", "https://pc.tail1234.ts.net"):
            self.assertIsNotNone(self.http(u), u)

    def test_http_elsewhere_is_refused(self):
        for u in ("http://pc.tail1234.ts.net", "http://PC.TAIL1234.TS.NET:8090", "http://100.64.0.1:8090",
                  "http://192.168.1.10", "http://127.0.0.1.evil.com", "http://nas.local"):
            with self.assertRaises(slot_roms.CliError, msg=u) as cm:
                self.http(u)
            self.assertEqual(cm.exception.code, 2)
            self.assertIn("https", cm.exception.msg)
        with self.assertRaises(slot_roms.CliError) as cm:
            self.http("http://pc.tail1234.ts.net")
        self.assertIn("ts.net", cm.exception.msg)


class T30SystemNames(Base):
    def requests_for(self, device):
        req = urllib.request.Request("%s/slot-roms/_requests/%s.json" % (self.url, device))
        req.add_header("Authorization", "Basic " + base64.b64encode(("andrew:" + PW).encode()).decode())
        with urllib.request.urlopen(req) as r:
            return json.loads(r.read().decode())["requests"]

    def test_sync_under_another_name_of_the_shelf_uses_the_server_folder(self):
        self.seed("genesis/Sonic.md", b"SONIC")
        code, out, err = self.run_cli("sync", "md")
        self.assertEqual(code, 0, out + err)
        self.assertEqual(self.read(self.local("genesis/Sonic.md")), b"SONIC")
        self.assertFalse(os.path.exists(self.local("md")))
        self.assertNotIn("not synced", out)

    def test_exact_name_wins_over_the_other_names(self):
        self.seed("md/A.md", b"A")
        self.seed("genesis/B.md", b"B")
        code, out, err = self.run_cli("sync", "MD")
        self.assertEqual(code, 0, out + err)
        self.assertTrue(os.path.exists(self.local("md/A.md")))
        self.assertFalse(os.path.exists(self.local("genesis")))

    def test_several_other_names_exit_4_and_name_them(self):
        self.seed("genesis/A.md", b"A")
        self.seed("MegaDrive/B.md", b"B")
        self.local("md/Mine.md", b"MINE")
        for argv in (("sync", "md", "--push", "--yes"), ("list", "md"), ("missing", "md", "--yes"),
                     ("request", "thor", "sync", "md")):
            code, out, err = self.run_cli(*argv)
            self.assertEqual(code, 4, "%s: %s%s" % (argv, out, err))
            self.assertIn("genesis", err)
            self.assertIn("MegaDrive", err)
        self.assertFalse(os.path.exists(os.path.join(self.roms, "md")))

    def test_list_and_missing_find_the_server_folder(self):
        self.seed("sfc/Game.sfc", b"SNES")
        code, out, err = self.run_cli("list", "snes")
        self.assertEqual(code, 0, out + err)
        self.assertIn("sfc/Game", out)
        code, out, err = self.run_cli("missing", "snes", "--yes")
        self.assertEqual(code, 0, out + err)
        self.assertEqual(self.read(self.local("sfc/Game.sfc")), b"SNES")

    def test_a_folder_here_under_the_typed_name_is_left_alone_and_said(self):
        self.seed("genesis/Sonic.md", b"SONIC")
        self.local("md/Mine.md", b"MINE")
        code, out, err = self.run_cli("sync", "md", "--push", "--yes")
        self.assertEqual(code, 0, out + err)
        self.assertIn("md on this machine is not synced; the server uses genesis", out)
        self.assertFalse(os.path.exists(os.path.join(self.roms, "md")))
        self.assertFalse(os.path.exists(os.path.join(self.roms, "genesis", "Mine.md")))

    def test_requests_carry_the_server_folder_name(self):
        self.seed("Genesis/Sonic.md", b"SONIC")
        for op in ("sync", "missing"):
            code, out, err = self.run_cli("request", "thor", op, "megadrive")
            self.assertEqual(code, 0, out + err)
        self.assertEqual([r["args"]["system"] for r in self.requests_for("thor")], ["Genesis", "Genesis"])

    def test_a_name_without_a_shelf_is_only_itself(self):
        self.seed("genesis/Sonic.md", b"SONIC")
        code, out, err = self.run_cli("sync", "segacd")
        self.assertEqual(code, 4, out + err)

    def test_the_two_common_copies_are_identical(self):
        self.assertEqual(self.read(os.path.join(HERE, "romsync_common.py")),
                         self.read(os.path.join(SAVE_DIR, "romsync_common.py")))


if __name__ == "__main__":
    unittest.main()
