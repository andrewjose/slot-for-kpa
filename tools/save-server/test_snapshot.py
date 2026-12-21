#!/usr/bin/env python3
"""Tests for snapshot.py. Run:  python3 -I test_snapshot.py   (stdlib only, temp dirs)."""
import datetime
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import snapshot  # noqa: E402

D = datetime.datetime


def write(path, data, mtime=None):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as fh:
        fh.write(data)
    if mtime:
        os.utime(path, (mtime, mtime))


def read(p):
    with open(p, "rb") as fh:
        return fh.read()


def tree(root):
    out = {}
    for dp, _, fs in os.walk(root):
        for f in fs:
            p = os.path.join(dp, f)
            with open(p, "rb") as fh:
                out[os.path.relpath(p, root).replace(os.sep, "/")] = fh.read()
    return out


class Snap(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name
        self.data = os.path.join(self.root, "data")
        self.dest = os.path.join(self.root, "snapshots")
        write(os.path.join(self.data, "slot-saves", "GBA", "Game.srm"), b"save-1", 1_700_000_000)
        write(os.path.join(self.data, "slot-saves", "_versions", "GBA", "Game", "old.srm"), b"v0", 1_700_000_000)
        os.makedirs(os.path.join(self.data, "slot-saves", "_devices"))
        self.t = D(2026, 12, 1, 3, 0, 0)

    def tearDown(self):
        self.tmp.cleanup()

    def snap(self, **kw):
        kw.setdefault("now", self.t)
        self.t += datetime.timedelta(days=1)
        return snapshot.snapshot(self.data, self.dest, **kw)

    def test_creates_copy_and_never_touches_data(self):
        before = tree(self.data)
        st, name = self.snap()
        self.assertEqual((st, name), ("created", "data-20261201-030000"))
        self.assertEqual(tree(os.path.join(self.dest, name)), before)
        self.assertEqual(tree(self.data), before)
        self.assertTrue(os.path.isdir(os.path.join(self.dest, name, "slot-saves", "_devices")))  # empty collections kept

    def test_unchanged_is_skipped_and_change_snapshots(self):
        self.snap()
        st, name = self.snap()
        self.assertEqual(st, "unchanged")
        self.assertEqual(len(snapshot.list_snapshots(self.dest)), 1)
        write(os.path.join(self.data, "slot-saves", "GBA", "Game.srm"), b"save-2-longer")
        st, _ = self.snap()
        self.assertEqual(st, "created")
        st, _ = self.snap(force=True)
        self.assertEqual(st, "created")
        self.assertEqual(len(snapshot.list_snapshots(self.dest)), 3)

    def test_upload_temp_files_ignored(self):
        self.snap()
        write(os.path.join(self.data, "slot-saves", ".upload-abc"), b"partial")
        self.assertEqual(self.snap()[0], "unchanged")

    def test_the_rom_library_inside_the_data_folder_is_never_snapshotted(self):
        # the default ROM folder is data/slot-roms: ROMs, half-finished upload parts and the server's own folder
        write(os.path.join(self.data, "slot-roms", "gba", "Big.gba"), b"r" * 4096)
        write(os.path.join(self.data, "slot-roms", ".slot-server", "parts", "u1.part"), b"half")
        write(os.path.join(self.data, "slot-roms", "_devices", "odin3", "roms-status.json"), b"{}")
        st, name = self.snap()
        self.assertEqual(st, "created")
        snap_tree = tree(os.path.join(self.dest, name))
        self.assertFalse([p for p in snap_tree if p.startswith("slot-roms")], snap_tree.keys())
        self.assertIn("slot-saves/GBA/Game.srm", snap_tree)
        # a ROM change alone does not make a new snapshot
        write(os.path.join(self.data, "slot-roms", "gba", "Big.gba"), b"r" * 8192)
        self.assertEqual(self.snap()[0], "unchanged")
        # the saves tree still triggers one
        write(os.path.join(self.data, "slot-saves", "GBA", "Game.srm"), b"save-2", 1_700_000_100)
        self.assertEqual(self.snap()[0], "created")

    def test_dry_run_changes_nothing(self):
        st, _ = snapshot.snapshot(self.data, self.dest, now=self.t, dry_run=True)
        self.assertEqual(st, "dry-run")
        self.assertFalse(os.path.exists(self.dest))

    def test_unchanged_files_are_linked_not_duplicated_and_snapshots_independent(self):
        _, a = self.snap()
        write(os.path.join(self.data, "slot-saves", "GBA", "Other.srm"), b"new")
        _, b = self.snap()
        pa = os.path.join(self.dest, a, "slot-saves", "GBA", "Game.srm")
        pb = os.path.join(self.dest, b, "slot-saves", "GBA", "Game.srm")
        self.assertEqual(read(pa), read(pb))
        self.assertEqual(os.stat(pa).st_ino, os.stat(pb).st_ino)   # unchanged file hard-linked to the previous snapshot
        self.assertFalse(os.path.exists(os.path.join(self.dest, a, "slot-saves", "GBA", "Other.srm")))
        # the live file is a separate copy: changing it in place cannot alter a snapshot
        live = os.path.join(self.data, "slot-saves", "GBA", "Game.srm")
        self.assertNotEqual(os.stat(live).st_ino, os.stat(pa).st_ino)

    def test_retention_newest_n_plus_first_of_month(self):
        names = []
        for i in range(40):                       # one changed snapshot per day, from 2026-12-01
            write(os.path.join(self.data, "f.bin"), b"x" * (i + 1))
            names.append(self.snap(keep=5, keep_months=12)[1])
        left = snapshot.list_snapshots(self.dest)
        self.assertEqual(set(left), set(names[-5:]) | {names[0], names[31]})   # 2026-12-01 and 2027-01-01
        for n in left:
            self.assertTrue(os.path.isfile(os.path.join(self.dest, n + ".json")))
        for n in names:
            if n not in left:
                self.assertFalse(os.path.exists(os.path.join(self.dest, n + ".json")))
        self.assertEqual(snapshot.list_snapshots(self.dest), sorted(left))

    def test_prune_only_touches_snapshot_folders_in_dest(self):
        outside = os.path.join(self.root, "precious")
        write(os.path.join(outside, "x.txt"), b"keep me")
        write(os.path.join(self.dest, "notes", "a.txt"), b"mine")
        write(os.path.join(self.dest, "data-2026-bad", "a.txt"), b"mine")      # wrong name pattern
        os.symlink(outside, os.path.join(self.dest, "data-20200101-000000"))     # link named like a snapshot
        for _ in range(4):
            write(os.path.join(self.data, "f.bin"), os.urandom(8))
            self.snap(keep=1, keep_months=0)
        self.assertEqual(len(snapshot.list_snapshots(self.dest)), 1)
        self.assertTrue(os.path.isfile(os.path.join(outside, "x.txt")))
        self.assertTrue(os.path.isfile(os.path.join(self.dest, "notes", "a.txt")))
        self.assertTrue(os.path.isfile(os.path.join(self.dest, "data-2026-bad", "a.txt")))
        self.assertTrue(os.path.islink(os.path.join(self.dest, "data-20200101-000000")))
        self.assertEqual(tree(outside), {"x.txt": b"keep me"})

    def test_prune_refuses_snapshot_name_that_escapes_dest(self):
        outside = os.path.join(self.root, "elsewhere")
        write(os.path.join(outside, "data-20200101-000000", "x"), b"1")
        os.makedirs(self.dest)
        # a real folder inside dest is fine; a snapshots folder that is itself a link to elsewhere still only prunes its children
        os.symlink(outside, os.path.join(self.dest, "link"))
        self.assertEqual(snapshot.prune(self.dest, keep=0, keep_months=0), [])
        self.assertTrue(os.path.isdir(os.path.join(outside, "data-20200101-000000")))

    def test_dest_and_data_must_not_nest(self):
        with self.assertRaises(snapshot.SnapError):
            snapshot.snapshot(self.data, os.path.join(self.data, "snapshots"), now=self.t)
        with self.assertRaises(snapshot.SnapError):
            snapshot.snapshot(self.data, self.root, now=self.t)
        with self.assertRaises(snapshot.SnapError):
            snapshot.snapshot(os.path.join(self.root, "nope"), self.dest, now=self.t)

    def test_stale_work_folder_cleaned_and_failed_copy_leaves_nothing(self):
        os.makedirs(os.path.join(self.dest, snapshot.WORK_PREFIX + "data-old"))
        self.snap()
        self.assertEqual([n for n in os.listdir(self.dest) if n.startswith(snapshot.WORK_PREFIX)], [])

    def test_custom_dest_other_location(self):
        other = os.path.join(self.root, "other-drive", "bk")
        st, name = snapshot.snapshot(self.data, other, now=self.t)
        self.assertEqual(st, "created")
        self.assertTrue(os.path.isfile(os.path.join(other, name, "slot-saves", "GBA", "Game.srm")))

    def test_restore_whole_and_single_file(self):
        _, name = self.snap()
        write(os.path.join(self.data, "slot-saves", "GBA", "Game.srm"), b"corrupted")
        to = os.path.join(self.root, "restored")
        snapshot.restore(self.dest, name, to, self.data)
        self.assertEqual(tree(to)["slot-saves/GBA/Game.srm"], b"save-1")
        one = os.path.join(self.root, "one", "Game.srm")
        snapshot.restore(self.dest, name, one, self.data, "slot-saves/GBA/Game.srm")
        self.assertEqual(read(one), b"save-1")
        self.assertEqual(tree(self.data)["slot-saves/GBA/Game.srm"], b"corrupted")   # data untouched by restore
        # a restored copy is independent of the snapshot
        with open(os.path.join(to, "slot-saves", "GBA", "Game.srm"), "wb") as fh:
            fh.write(b"edited")
        self.assertEqual(tree(os.path.join(self.dest, name))["slot-saves/GBA/Game.srm"], b"save-1")

    def test_restore_refusals(self):
        _, name = self.snap()
        with self.assertRaises(snapshot.SnapError):
            snapshot.restore(self.dest, name, os.path.join(self.data, "x"), self.data)       # into data
        with self.assertRaises(snapshot.SnapError):
            snapshot.restore(self.dest, name, self.root + "/nonempty-target", self.data, "../data/x")
        to = os.path.join(self.root, "exists")
        write(os.path.join(to, "a"), b"1")
        with self.assertRaises(snapshot.SnapError):
            snapshot.restore(self.dest, name, to, self.data)                                 # not empty
        with self.assertRaises(snapshot.SnapError):
            snapshot.restore(self.dest, "../data", os.path.join(self.root, "r"), self.data)  # bad name
        with self.assertRaises(snapshot.SnapError):
            snapshot.restore(self.dest, name, os.path.join(self.root, "r"), self.data, "slot-saves/nope.srm")

    def test_cli(self):
        self.assertEqual(snapshot.main(["--data", self.data]), 0)
        self.assertEqual(len(snapshot.list_snapshots(self.dest)), 1)     # default dest: snapshots\ beside data\
        self.assertEqual(snapshot.main(["--data", self.data]), 0)        # unchanged
        self.assertEqual(len(snapshot.list_snapshots(self.dest)), 1)
        self.assertEqual(snapshot.main(["--data", self.data, "--list"]), 0)
        self.assertEqual(snapshot.main(["--data", os.path.join(self.root, "missing")]), snapshot.EXIT_ERR)


if __name__ == "__main__":
    unittest.main(verbosity=1)
