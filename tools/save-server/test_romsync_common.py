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


if __name__ == "__main__":
    unittest.main()
