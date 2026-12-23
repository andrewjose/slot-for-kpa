#!/usr/bin/env python3
"""Tests for prune_versions.py. Run:  python3 -I test_prune_versions.py   (stdlib only, temp dirs)."""
import io
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import prune_versions  # noqa: E402


def write(path, data, mtime=None):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as fh:
        fh.write(data)
    if mtime:
        os.utime(path, (mtime, mtime))


class PruneTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name
        self.vdir = os.path.join(self.root, "slot-saves", "_versions", "mGBA", "Zelda")
        self.live = os.path.join(self.root, "slot-saves", "mGBA", "Zelda.srm")
        write(self.live, b"LIVE")

    def tearDown(self):
        self.tmp.cleanup()

    def v(self, stamp, data, ext="srm", mtime=None):
        p = os.path.join(self.vdir, "%s-Odin.%s" % (stamp, ext))
        write(p, data, mtime)
        return p

    def test_dry_run_changes_nothing_and_keeps_distinct_newest_plus_largest(self):
        big = self.v("20260101-000000", b"B" * 100)        # oldest, largest
        a1 = self.v("20260102-000000", b"a")
        dup = self.v("20260103-000000", b"b")              # same content as a newer copy
        b2 = self.v("20260104-000000", b"b")
        c3 = self.v("20260105-000000", b"c")
        out = io.StringIO()
        drop = prune_versions.run(self.root, 2, False, False, out)
        self.assertEqual(sorted(drop), sorted([a1, dup]))
        for p in (big, a1, dup, b2, c3, self.live):
            self.assertTrue(os.path.exists(p))       # dry run: nothing deleted
        self.assertIn("would delete", out.getvalue())

    def test_apply_deletes_only_the_listed_version_files(self):
        self.v("20260101-000000", b"x")
        self.v("20260102-000000", b"y")
        keep = self.v("20260103-000000", b"z")
        rtc = self.v("20260101-000000", b"r", ext="rtc")  # another group
        prune_versions.run(self.root, 1, False, True, io.StringIO())
        left = sorted(os.listdir(self.vdir))
        self.assertIn(os.path.basename(keep), left)
        self.assertIn(os.path.basename(rtc), left)
        self.assertTrue(os.path.exists(self.live))
        self.assertEqual(len(left), 2)  # z (newest; also the largest, ties go to the newest) and the .rtc group

    def test_states_only_with_flag_and_meta_goes_with_its_state(self):
        sdir = os.path.join(self.root, "slot-saves", "_states", "mGBA")
        live = os.path.join(sdir, "Zelda.state.auto")
        write(live, b"S" * 10)
        old = os.path.join(sdir, "Zelda.a-" + "0" * 24 + ".state")
        new = os.path.join(sdir, "Zelda.a-" + "1" * 24 + ".state")
        write(old, b"o", mtime=1000)
        write(old + ".meta", b"m", mtime=1000)
        write(new, b"n", mtime=2000)
        manual = os.path.join(sdir, "Zelda.m-" + "2" * 24 + ".state")
        write(manual, b"m")
        self.assertEqual(prune_versions.run(self.root, 1, False, True, io.StringIO()), [])
        drop = prune_versions.run(self.root, 1, True, True, io.StringIO())
        self.assertEqual(sorted(drop), sorted([old, old + ".meta"]))
        for p in (live, new, manual):
            self.assertTrue(os.path.exists(p))

    def test_everything_a_slot_table_names_is_kept(self):
        """Round B: <stem>.slots names manual states (heads and history); none of them may go, however old."""
        sdir = os.path.join(self.root, "slot-saves", "_states", "mGBA")
        table = os.path.join(sdir, "Zelda.slots")
        names, lines = [], ["slot-state-slots 1"]
        for slot in range(2):
            for n in range(3):
                sha = "%d%d" % (slot, n) + "e" * 22
                lines.append("%d\t%s\t1\tOdin\t%d" % (slot, sha, 9 - n))
                for ext in (".state", ".state.meta", ".state.png"):
                    p = os.path.join(sdir, "Zelda.m-" + sha + ext)
                    write(p, b"m", mtime=1000 + n)
                    names.append(p)
        write(table, ("\n".join(lines) + "\n").encode(), mtime=1000)
        kept_old = os.path.join(sdir, "Zelda.a-" + "0" * 24 + ".state")
        kept_new = os.path.join(sdir, "Zelda.a-" + "1" * 24 + ".state")
        write(kept_old, b"o", mtime=1000)
        write(kept_new, b"n", mtime=2000)
        drop = prune_versions.run(self.root, 1, True, True, io.StringIO())
        self.assertEqual(drop, [kept_old])
        for p in names + [table, kept_new]:
            self.assertTrue(os.path.exists(p), p)

    def test_state_pictures_are_pruned_with_states_only(self):
        sdir = os.path.join(self.root, "slot-saves", "_states", "mGBA")
        old = os.path.join(sdir, "Zelda.p-" + "0" * 24 + ".png")
        new = os.path.join(sdir, "Zelda.p-" + "1" * 24 + ".png")
        write(old, b"o", mtime=1000)
        write(new, b"n", mtime=2000)
        self.assertEqual(prune_versions.run(self.root, 1, False, True, io.StringIO()), [])
        self.assertEqual(prune_versions.run(self.root, 1, True, True, io.StringIO()), [old])
        self.assertTrue(os.path.exists(new))

    def test_live_and_kept_state_pictures_are_never_pruned(self):
        sdir = os.path.join(self.root, "slot-saves", "_states", "mGBA")
        live = "a" * 24
        kept = "b" * 24
        write(os.path.join(sdir, "Zelda.state.auto"), b"S")
        write(os.path.join(sdir, "Zelda.state.auto.meta"), ("slot-state-meta 1\nsha256=" + live + "c" * 40 + "\n").encode())
        write(os.path.join(sdir, "Zelda.a-" + kept + ".state"), b"K", mtime=500)
        p_live = os.path.join(sdir, "Zelda.p-" + live + ".png")
        p_kept = os.path.join(sdir, "Zelda.p-" + kept + ".png")
        p_old = os.path.join(sdir, "Zelda.p-" + "0" * 24 + ".png")
        p_new = os.path.join(sdir, "Zelda.p-" + "1" * 24 + ".png")
        write(p_live, b"l", mtime=100)
        write(p_kept, b"k", mtime=200)
        write(p_old, b"o", mtime=300)
        write(p_new, b"n", mtime=400)
        drop = prune_versions.run(self.root, 1, True, True, io.StringIO())
        self.assertEqual(drop, [p_old])
        for p in (p_live, p_kept, p_new):
            self.assertTrue(os.path.exists(p))

    def test_a_wrong_device_clock_does_not_make_an_old_copy_newest(self):
        future = self.v("20991231-000000", b"f", mtime=1000)   # device clock far ahead, uploaded first
        real = self.v("20260102-000000", b"r", mtime=2000)
        newest = self.v("20260101-000000", b"n", mtime=3000)   # device clock behind, uploaded last
        out = io.StringIO()
        drop = prune_versions.run(self.root, 2, False, False, out)
        # ties on size go to the newest, so only the future-named copy goes
        self.assertEqual(drop, [future])
        self.assertNotIn("same file time", out.getvalue())
        for p in (real, newest):
            self.assertNotIn(p, drop)

    def test_equal_file_times_fall_back_to_names(self):
        a = self.v("20260101-000000", b"a", mtime=5000)
        self.v("20260103-000000", b"c", mtime=5000)
        self.v("20260102-000000", b"b", mtime=5000)
        out = io.StringIO()
        self.assertEqual(prune_versions.run(self.root, 2, False, False, out), [a])
        self.assertIn("same file time", out.getvalue())

    def test_keep_must_be_positive(self):
        with self.assertRaises(ValueError):
            prune_versions.run(self.root, 0, False, False, io.StringIO())


if __name__ == "__main__":
    unittest.main()
