#!/usr/bin/env python3
"""Checks ../vectors/*.json against the reference (romsync_ref.py). Stdlib only, offline.

Run:  python3 -I docs/rom-sync-spec/reference/check_vectors.py
Exit 0 when every vector passes. The implementations (Kotlin, server, CLI) carry their own
tests over the same JSON files; this script only proves the vectors agree with the spec.
The reference has no system folder names, so systems.json is checked against the Python table in
tools/save-server/romsync_common.py.
"""
import hashlib
import importlib.util
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import romsync_ref as r  # noqa: E402

VEC = os.path.join(os.path.dirname(HERE), "vectors")
COMMON = os.path.join(HERE, "..", "..", "..", "tools", "save-server", "romsync_common.py")


def load(name):
    with open(os.path.join(VEC, name), "r", encoding="utf-8") as fh:
        return json.load(fh)


def check_ignore():
    bad = 0
    for c in load("ignore.json")["cases"]:
        rules = r.layered(c.get("server", ""), c.get("device", ""), c.get("builtin", True))
        got = r.check(rules, c["path"], c["dir"]).as_dict()
        want = {"ignored": c["ignored"], "rule": c["rule"], "via": c["via"]}
        if {k: got[k] for k in want} != want:
            bad += 1
            print("IGNORE FAIL %-50s got %s want %s" % (c["name"], got, want))
    return bad


def check_hash():
    bad = 0
    for c in load("hash.json")["cases"]:
        size = c["size"]
        if size <= r.FULL_HASH_MAX:
            pat = bytes(range(251))
            data = (pat * (size // 251 + 1))[:size]
            got = "sha256:" + hashlib.sha256(data).hexdigest()
        else:
            read_at, _ = r.pattern_reader(size)
            got = "samp1:" + r.samp1_hex(size, read_at)
            if r.samp1_offsets(size) != c["offsets"]:
                bad += 1
                print("HASH OFFSETS FAIL size %d" % size)
        if got != c["hash"]:
            bad += 1
            print("HASH FAIL size %d got %s" % (size, got))
    return bad


def check_units():
    bad = 0
    for c in load("units.json")["cases"]:
        units = r.group_units(set(c["files"]), c["sheets"])
        got = sorted(({k: u[k] for k in ("primary", "kind", "title", "files", "missing")} for u in units),
                     key=lambda u: u["primary"])
        want = sorted(c["units"], key=lambda u: u["primary"])
        if got != want:
            bad += 1
            print("UNITS FAIL %s\n  got  %s\n  want %s" % (c["name"], got, want))
    return bad


def check_match():
    doc = load("match.json")
    bad = 0
    for c in doc["cases"]:
        tier, ids = r.match_units(doc["library"], c["query"], doc["systems"])
        if (tier, ids) != (c["tier"], sorted(c["ids"])):
            bad += 1
            print("MATCH FAIL %-45r got tier %d %s want tier %d %s" % (c["query"], tier, ids, c["tier"], c["ids"]))
    return bad


def load_common():
    spec = importlib.util.spec_from_file_location("romsync_common", COMMON)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def check_systems():
    rc = load_common()
    doc = load("systems.json")
    bad = 0
    want = dict((shelf, list(names)) for shelf, names in rc.SYSTEM_ALIASES.items())
    if doc["shelves"] != want:            # list order counts: table order decides bindings
        bad += 1
        print("SYSTEMS FAIL shelves\n  got  %s\n  want %s" % (want, doc["shelves"]))
    names = [n for ns in doc["shelves"].values() for n in ns]
    if len(names) != len(set(names)) or any(n != n.lower() for n in names) \
            or any(ns[:1] != [shelf] for shelf, ns in doc["shelves"].items()):
        bad += 1
        print("SYSTEMS FAIL a name is repeated or not lower case, or a shelf does not list itself first")
    for c in doc["resolve"]:
        got = rc.platform_of(c["dir"])
        if got != c["shelf"]:
            bad += 1
            print("SYSTEMS FAIL %r got %s want %s" % (c["dir"], got, c["shelf"]))
    return bad


def main():
    total = check_ignore() + check_hash() + check_units() + check_match() + check_systems()
    counts = [len(load(n)["cases"]) for n in ("ignore.json", "hash.json", "units.json", "match.json")]
    print("cases: ignore %d, hash %d, units %d, match %d, systems %d; failures %d"
          % (*counts, len(load("systems.json")["resolve"]), total))
    return 1 if total else 0


if __name__ == "__main__":
    sys.exit(main())
