#!/usr/bin/env python3
"""Vector tests for the names / units / match part of romsync_common.py (WP-5).
Run:  python3 -I test_romsync_common.py   (stdlib only; reads docs/rom-sync-spec/vectors/)"""
import json
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import romsync_common as rc  # noqa: E402


def vectors_dir():
    d = HERE
    for _ in range(6):
        cand = os.path.join(d, "docs", "rom-sync-spec", "vectors")
        if os.path.isdir(cand):
            return cand
        d = os.path.dirname(d)
    raise unittest.SkipTest("spec vectors not found")


def load(name):
    with open(os.path.join(vectors_dir(), name), "r", encoding="utf-8") as fh:
        return json.load(fh)


class UnitVectors(unittest.TestCase):
    def test_every_units_vector(self):
        cases = load("units.json")["cases"]
        self.assertGreaterEqual(len(cases), 7)
        for c in cases:
            got = sorted(({k: u[k] for k in ("primary", "kind", "title", "files", "missing")}
                          for u in rc.group_units(c["files"], c["sheets"])), key=lambda u: u["primary"])
            want = sorted(c["units"], key=lambda u: u["primary"])
            self.assertEqual(got, want, c["name"])

    def test_unit_id_is_first_12_hex_of_sha256(self):
        import hashlib
        self.assertEqual(rc.unit_id("PSX", "PSX/A (Disc 1).chd"),
                         hashlib.sha256(b"psx\npsx/a (disc 1).chd").hexdigest()[:12])
        u = rc.group_units(["psx/A.bin"], {})[0]
        self.assertEqual(u["id"], rc.unit_id("psx", "psx/A.bin"))


class MatchVectors(unittest.TestCase):
    def test_every_match_vector(self):
        doc = load("match.json")
        self.assertGreaterEqual(len(doc["cases"]), 20)
        for c in doc["cases"]:
            tier, ids = rc.match_units(doc["library"], c["query"], doc["systems"])
            self.assertEqual((tier, ids), (c["tier"], sorted(c["ids"])), c["query"])

    def test_unit_tiers_best_tier_is_match_units(self):
        doc = load("match.json")
        for c in doc["cases"]:
            tiers = rc.unit_tiers(doc["library"], c["query"], doc["systems"])
            if c["tier"] == 0:
                self.assertEqual(tiers, {})
            else:
                self.assertEqual(min(tiers.values()), c["tier"], c["query"])

    def test_names(self):
        self.assertEqual(rc.move_article("Legend of Zelda, The - A Link (USA)"), "The Legend of Zelda - A Link (USA)")
        self.assertEqual(rc.move_article("Zelda, Thesaurus"), "Zelda, Thesaurus")
        self.assertEqual(rc.fold("Pok\u00e9mon & Friends\u2019 Day"), "pokemon and friends day")
        self.assertEqual(rc.title_key("Foo (USA) [!].gba"), "foo")
        self.assertEqual(rc.stem_of("a/b/.hidden"), ".hidden")


class TreeFullRescan(unittest.TestCase):
    def test_file_added_with_preserved_directory_mtime_is_found(self):
        import tempfile
        import time
        with tempfile.TemporaryDirectory() as root:
            d = os.path.join(root, "nes")
            os.mkdir(d)
            open(os.path.join(d, "a.nes"), "wb").close()
            old = time.time() - 3600
            os.utime(d, (old, old))
            os.utime(root, (old, old))
            tree = rc.RomTree(root, 0)
            self.assertEqual(tree.refresh(), ["nes/a.nes"])
            open(os.path.join(d, "b.zip"), "wb").close()
            os.utime(d, (old, old))  # a copy tool that keeps the directory time
            self.assertEqual(tree.refresh(), ["nes/a.nes"])  # the mtime shortcut alone misses it
            saved = rc.TREE_FULL_RESCAN
            rc.TREE_FULL_RESCAN = 0
            try:
                self.assertEqual(tree.refresh(), ["nes/a.nes", "nes/b.zip"])
            finally:
                rc.TREE_FULL_RESCAN = saved


class SystemNames(unittest.TestCase):
    def test_table_matches_the_vector_file_in_order(self):
        doc = load("systems.json")
        self.assertEqual({k: list(v) for k, v in rc.SYSTEM_ALIASES.items()}, doc["shelves"])

    def test_every_resolve_vector(self):
        for c in load("systems.json")["resolve"]:
            self.assertEqual(rc.platform_of(c["dir"]), c["shelf"], repr(c["dir"]))

    def test_no_name_is_in_two_shelves(self):
        names = [n for ns in rc.SYSTEM_ALIASES.values() for n in ns]
        self.assertEqual(len(names), len(set(names)))

    def test_the_cli_copy_is_identical(self):
        other = os.path.join(HERE, "..", "slot-roms", "romsync_common.py")
        if not os.path.isfile(other):
            self.skipTest("slot-roms folder not here")
        with open(other, "rb") as a, open(os.path.join(HERE, "romsync_common.py"), "rb") as b:
            self.assertEqual(a.read(), b.read())


if __name__ == "__main__":
    unittest.main()
