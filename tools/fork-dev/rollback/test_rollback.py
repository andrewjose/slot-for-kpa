"""python3 test_rollback.py. No network."""
import struct
import unittest

import build_rollbacks as b
import restamp_apk as r


def manifest(utf8):
    flags = r.UTF8_FLAG if utf8 else 0
    texts = ["versionCode", "versionName", "manifest", "package", "3.0.5", "fyi.slot.konkr.diag"]
    pool = r._build_pool([r._encode(t, flags) for t in texts], flags)

    def attr(name, raw, vtype, data):
        return struct.pack("<IIIHBBI", 0xFFFFFFFF, name, raw, 8, 0, vtype, data)
    attrs = (attr(0, 0xFFFFFFFF, r.TYPE_INT_DEC, 3000050) +
             attr(1, 4, r.TYPE_STRING, 4) + attr(3, 5, r.TYPE_STRING, 5))
    start = struct.pack("<HHIII", r.RES_XML_START_ELEMENT, 16, 16 + 20 + len(attrs), 1, 0xFFFFFFFF) + \
        struct.pack("<IIHHHHHH", 0xFFFFFFFF, 2, 20, 20, 3, 0, 0, 0) + attrs
    body = pool + start
    return struct.pack("<HHI", r.RES_XML, 8, 8 + len(body)) + body


class Restamp(unittest.TestCase):
    def check(self, utf8):
        m = manifest(utf8)
        self.assertEqual(r.read_version(m), (3000050, "3.0.5"))
        out = r.patch_manifest(m, 3000061, "3.0.5 (rollback from 3.0.7)")
        self.assertEqual(r.read_version(out), (3000061, "3.0.5 (rollback from 3.0.7)"))
        self.assertEqual(struct.unpack_from("<I", out, 4)[0], len(out))
        # package attribute untouched, and a second pass still reads.
        again = r.patch_manifest(out, 3000099, "x")
        self.assertEqual(r.read_version(again), (3000099, "x"))

    def test_utf8(self):
        self.check(True)

    def test_utf16(self):
        self.check(False)

    def test_code_only_keeps_length(self):
        m = manifest(True)
        self.assertEqual(len(r.patch_manifest(m, 5)), len(m))


class Index(unittest.TestCase):
    def rel(self, tag, when, body=""):
        v = tag[1:]
        return {"tag_name": tag, "published_at": when, "body": body, "draft": False,
                "assets": [{"name": "slot-aj-%s-arm64.apk" % v}]}

    def test_select_orders_and_filters(self):
        got = b.select_releases([
            self.rel("v3.0.4", "2026-12-01"), self.rel("v3.0.6", "2026-12-03"),
            self.rel("rollbacks", "2026-12-09"), self.rel("v2.2.3", "2026-12-04"),
            self.rel("v2.2.2-fork.9", "2026-11-01"),
            {"tag_name": "v3.0.5", "published_at": "2026-12-02", "assets": []}])
        self.assertEqual([v for v, _ in got], ["3.0.6", "3.0.4", "2.2.2-fork.9"])

    def test_latest_has_top_code_and_older_is_lower(self):
        base, codes = b.assign_codes(3061000, 0, 5)
        self.assertEqual(codes, [3061006, 3061005, 3061004, 3061003, 3061002, 3061001])
        base, codes = b.assign_codes(3061000, 3061006, 5)
        self.assertEqual(codes[0], 3061012)
        self.assertEqual(codes[-1], 3061007)
        self.assertTrue(all(codes[i] > codes[i + 1] for i in range(5)))
        with self.assertRaises(SystemExit):
            b.assign_codes(3061000, 3061995, 5)

    def test_old_scheme_latest(self):
        base, codes = b.assign_codes(3000060, 0, 5)
        self.assertEqual(codes[0], 3000066)
        self.assertEqual(min(codes), 3000061)
        self.assertTrue(codes[0] < 3000000 + 1000 * 61)

    def test_only_stamp_aware_releases(self):
        self.assertTrue(b.stampable("3.0.12"))
        self.assertTrue(b.stampable("3.1.0"))
        self.assertTrue(b.stampable("4.0.0"))
        self.assertFalse(b.stampable("3.0.11"))
        self.assertFalse(b.stampable("3.0.7"))
        self.assertFalse(b.stampable("2.2.2-fork.9"))

    def test_names_and_notes(self):
        self.assertEqual(b.stamped_name("3.0.5", "3.0.7", False), "3.0.5 (rollback from 3.0.7)")
        self.assertEqual(b.stamped_name("3.0.7", "3.0.7", True), "3.0.7 (re-stamped)")
        self.assertEqual(b.first_note("slot AJ\n\nChanges since v3.0.4:\n- Fix the thing\n- Other"), "Fix the thing")
        self.assertEqual(b.first_note(None), "")


if __name__ == "__main__":
    unittest.main()
