"""Tests for the ignore section of romsync_common.py (docs/rom-sync-spec/20-ignore.md, WP-4)."""
import json
import os
import shutil
import sys
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import romsync_common as rc  # noqa: E402


def _find_vectors():
    d = HERE
    for _ in range(8):
        cand = os.path.join(d, "docs", "rom-sync-spec", "vectors", "ignore.json")
        if os.path.isfile(cand):
            return cand
        d = os.path.dirname(d)
    return None


class VectorTests(unittest.TestCase):
    def test_all_vectors(self):
        path = _find_vectors()
        self.assertIsNotNone(path, "vectors/ignore.json not found above %s" % HERE)
        with open(path, "r", encoding="utf-8") as fh:
            cases = json.load(fh)["cases"]
        self.assertEqual(len(cases), 38)
        for c in cases:
            with self.subTest(c["name"]):
                rules = rc.layered_rules(c.get("server", ""), c.get("device", ""), c.get("builtin", True))
                got = rc.ignore_check(rules, c["path"], c["dir"]).as_dict()
                self.assertEqual({"ignored": got["ignored"], "rule": got["rule"], "via": got["via"]},
                                 {"ignored": c["ignored"], "rule": c["rule"], "via": c["via"]})


class ServerRulesTests(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.path = os.path.join(self.dir, ".slotignore")

    def tearDown(self):
        shutil.rmtree(self.dir, ignore_errors=True)

    def write(self, data, bump=0):
        mode = "wb" if isinstance(data, bytes) else "w"
        with open(self.path, mode) as fh:
            fh.write(data)
        t = time.time() + bump
        os.utime(self.path, (t, t))

    def test_reload_on_mtime_change(self):
        self.write("*.sav\n")
        sr = rc.ServerRules(self.path)
        self.assertTrue(sr.refresh())
        self.assertTrue(sr.check("psx/a.sav").ignored)
        self.assertFalse(sr.check("psx/a.chd").ignored)
        self.assertFalse(sr.refresh())            # unchanged -> no reload
        self.write("*.chd\n", bump=10)            # same-size-safe: mtime differs
        self.assertTrue(sr.refresh())
        self.assertFalse(sr.check("psx/a.sav").ignored)
        self.assertTrue(sr.check("psx/a.chd").ignored)
        os.remove(self.path)                      # deleted file -> built-ins only
        self.assertTrue(sr.refresh())
        self.assertEqual(sr.text, "")
        self.assertTrue(sr.check("psx/Thumbs.db").ignored)
        self.assertFalse(sr.check("psx/a.chd").ignored)

    def test_size_cap_64kib(self):
        n = 1200                                  # 1200 lines of 64 bytes > 64 KiB, < 2000 rules
        body = "".join("f%05d%s" % (i, "y" * 56 + "\n") for i in range(n))
        self.assertGreater(len(body), rc.IGNORE_MAX_BYTES)
        self.write(body + "tail-only-rule\n")
        sr = rc.ServerRules(self.path)
        sr.refresh()
        self.assertTrue(any("64 KiB" in e for e in sr.errors), sr.errors)
        self.assertFalse(sr.check("a/tail-only-rule").ignored)
        self.assertTrue(sr.check("a/f00000" + "y" * 56).ignored)
        self.assertLessEqual(len(sr.text.encode("utf-8")), rc.IGNORE_MAX_BYTES)

    def test_rule_cap_2000(self):
        self.write("".join("rule%d.bin\n" % i for i in range(2100)))
        sr = rc.ServerRules(self.path)
        sr.refresh()
        server_rules = [r for r in sr.rules if r.source == "server"]
        self.assertEqual(len(server_rules), rc.IGNORE_MAX_RULES)
        self.assertTrue(any("2000 rules" in e for e in sr.errors), sr.errors)
        self.assertTrue(sr.check("a/rule1999.bin").ignored)
        self.assertFalse(sr.check("a/rule2000.bin").ignored)

    def test_bad_lines_in_errors_with_line_numbers(self):
        self.write("*.sav\n!\n\n/\n*.srm\n")
        sr = rc.ServerRules(self.path)
        d = sr.as_index_dict()
        self.assertIn("line 2: empty pattern after '!'", d["errors"])
        self.assertIn("line 4: empty pattern", d["errors"])
        self.assertTrue(sr.check("a/x.sav").ignored)      # good lines still apply
        self.assertTrue(sr.check("a/x.srm").ignored)
        self.assertEqual(d["text"], "*.sav\n!\n\n/\n*.srm\n")
        self.assertEqual(len(d["sha256"]), 64)

    def test_crlf_and_bom(self):
        self.write(b"\xef\xbb\xbf*.sav\r\n# c\r\n!/ps2/keep.sav\r\n/ps2/*.iso \r\n")
        sr = rc.ServerRules(self.path)
        sr.refresh()
        self.assertEqual(sr.errors, [])
        self.assertFalse(sr.text.startswith("\ufeff"))
        self.assertTrue(sr.check("gba/a.sav").ignored)        # first line works despite BOM
        self.assertFalse(sr.check("ps2/keep.sav").ignored)
        self.assertTrue(sr.check("ps2/g.iso").ignored)        # trailing space + CR dropped
        r = sr.check("gba/a.sav").rule
        self.assertEqual((r.line, r.text), (1, "*.sav"))


class ParseTests(unittest.TestCase):
    def test_memoised_matches_single(self):
        rules = rc.layered_rules("/ps2/*\n!/ps2/keep.iso\n**/_previews/\n", "")
        memo = {}
        for p in ["ps2/a.iso", "ps2/keep.iso", "gba/_previews/x.png", "gba/g.gba", "snes/a/_previews/b/c"]:
            self.assertEqual(rc.ignore_check(rules, p, False, memo).as_dict(),
                             rc.ignore_check(rules, p, False).as_dict())

    def test_reserved(self):
        r = rc.ignore_check(rc.layered_rules("!_devices/\n", ""), "_devices/x/roms-status.json")
        self.assertTrue(r.ignored and r.reserved)


if __name__ == "__main__":
    unittest.main()
