#!/usr/bin/env python3
"""Prune old copies on the slot save server. Stdlib only, offline. DRY RUN unless --apply.

  python3 prune_versions.py                      dry run: data\\ beside this script, keep 10 per save
  python3 prune_versions.py --keep 5             keep the newest 5 DISTINCT copies (plus the largest)
  python3 prune_versions.py --states             also prune kept eject states (_states/<Core>/<stem>.a-<sha24>.state)
  python3 prune_versions.py --apply              really delete what the dry run lists

What it looks at (nothing else is ever touched, the live saves and states never):
  slot-saves/_versions/<Core>/<stem>/<yyyyMMdd-HHmmss>-<device>.<ext>   (one group per Core, stem and extension)
  slot-saves/_states/<Core>/<stem>.a-<24 hex>.state  (+ its .meta)       (with --states; one group per Core and stem)
  slot-saves/_states/<Core>/<stem>.p-<24 hex>.png                         (with --states; eject state pictures, one group per Core and stem)

"Newest" is the file's modification time on the server (not the device clock in the name): move or copy the data
folder with timestamps preserved (robocopy /COPY:DAT, rsync -a).

Per group it KEEPS: the newest --keep copies with DISTINCT content (sha-256; an older copy with the same content as
a kept one is a duplicate), plus the largest copy of the group (a blank or cut-short save is usually smaller, so the
biggest one is kept whatever its age). Everything else in the group is listed, and deleted only with --apply.
The slot app never runs this (the client cannot delete anything on the server); run it on the server's machine,
after a snapshot (snapshot.py) if you want a way back.
"""
import argparse
import hashlib
import os
import re
import sys

VERSION_RE = re.compile(r"^(\d{8}-\d{6})-.+\.([A-Za-z0-9]+)$")
KEPT_STATE_RE = re.compile(r"^(?P<stem>.+)\.a-[0-9a-f]{24}\.state$")
PICTURE_RE = re.compile(r"^(?P<stem>.+)\.p-[0-9a-f]{24}\.png$")
TMP_PREFIX = ".upload-"


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def plan_group(files, keep):
    """files: [(path, order_key, size)] newest first by order_key. Returns (keep_paths, drop_paths)."""
    files = sorted(files, key=lambda f: f[1], reverse=True)
    kept, seen = [], set()
    for path, _, _ in files:
        if len(seen) >= keep:
            break
        digest = sha256(path)
        if digest in seen:
            continue
        seen.add(digest)
        kept.append(path)
    if files:
        largest = max(files, key=lambda f: (f[2], f[1]))[0]
        if largest not in kept:
            kept.append(largest)
    drop = [p for p, _, _ in files if p not in kept]
    return kept, drop


def version_groups(root):
    base = os.path.join(root, "slot-saves", "_versions")
    groups = {}
    if not os.path.isdir(base):
        return groups
    for core in sorted(os.listdir(base)):
        cdir = os.path.join(base, core)
        if not os.path.isdir(cdir) or os.path.islink(cdir):
            continue
        for stem in sorted(os.listdir(cdir)):
            sdir = os.path.join(cdir, stem)
            if not os.path.isdir(sdir) or os.path.islink(sdir):
                continue
            for name in sorted(os.listdir(sdir)):
                full = os.path.join(sdir, name)
                m = VERSION_RE.match(name)
                if not m or name.startswith(TMP_PREFIX) or not os.path.isfile(full) or os.path.islink(full):
                    continue
                st = os.stat(full)
                groups.setdefault((core, stem, m.group(2)), []).append((full, (st.st_mtime_ns, name), st.st_size))
    return groups


def state_groups(root):
    base = os.path.join(root, "slot-saves", "_states")
    groups = {}
    if not os.path.isdir(base):
        return groups
    for core in sorted(os.listdir(base)):
        cdir = os.path.join(base, core)
        if not os.path.isdir(cdir) or os.path.islink(cdir):
            continue
        for name in sorted(os.listdir(cdir)):
            full = os.path.join(cdir, name)
            m = KEPT_STATE_RE.match(name)
            kind = "kept states"
            if not m:
                m = PICTURE_RE.match(name)
                kind = "state pictures"
            if not m or not os.path.isfile(full) or os.path.islink(full):
                continue
            st = os.stat(full)
            groups.setdefault((core, m.group("stem"), kind), []).append((full, (st.st_mtime_ns, name), st.st_size))
    return groups


def picture_sha(path):
    m = re.search(r"\.p-([0-9a-f]{24})\.png$", os.path.basename(path))
    return m.group(1) if m else None


def live_picture_shas(root):
    """(core, stem, sha24) of the live eject state (from its .meta sha256=) and of every kept .a- state."""
    out = set()
    base = os.path.join(root, "slot-saves", "_states")
    if not os.path.isdir(base):
        return out
    for core in os.listdir(base):
        cdir = os.path.join(base, core)
        if not os.path.isdir(cdir):
            continue
        for name in os.listdir(cdir):
            m = KEPT_STATE_RE.match(name)
            if m:
                out.add((core, m.group("stem"), name[len(m.group("stem")) + 3:][:24]))
            elif name.endswith(".state.auto.meta"):
                stem = name[: -len(".state.auto.meta")]
                try:
                    with open(os.path.join(cdir, name), "r", encoding="utf-8", errors="replace") as fh:
                        for line in fh:
                            if line.startswith("sha256="):
                                out.add((core, stem, line.strip()[7:31]))
                except OSError:
                    pass
    return out


def version_order(files, label, out):
    """Order keys for one _versions group: (server mtime, name). The name stamp is the uploading device's
    clock and can be wrong; the mtime is the server's. When every file has the same mtime second (a copy
    of the data folder that dropped timestamps) the mtimes say nothing, so the names decide."""
    if len(files) > 1 and len({f[1][0] // 1000000000 for f in files}) == 1:
        print("note: %s: all copies have the same file time; ordering by file name instead" % label, file=out)
        return [(p, (0, key[1]), size) for p, key, size in files]
    return files


def run(root, keep, states, apply, out=sys.stdout):
    if keep < 1:
        raise ValueError("--keep must be at least 1")
    to_drop = []
    for key, files in sorted(version_groups(root).items()):
        files = version_order(files, "_versions/%s/%s (.%s)" % key, out)
        kept, drop = plan_group(files, keep)
        if drop:
            print("_versions/%s/%s (.%s): keep %d, prune %d" % (key[0], key[1], key[2], len(kept), len(drop)), file=out)
            to_drop += drop
    if states:
        protected = live_picture_shas(root)
        for key, files in sorted(state_groups(root).items()):
            if key[2] == "state pictures":
                # E7: a picture of the live eject state or of a kept state is never pruned.
                files = [f for f in files if (key[0], key[1], picture_sha(f[0])) not in protected]
            kept, drop = plan_group(files, keep)
            if drop:
                print("_states/%s/%s %s: keep %d, prune %d" % (key[0], key[1], key[2], len(kept), len(drop)), file=out)
                for p in drop:
                    to_drop.append(p)
                    if os.path.isfile(p + ".meta"):
                        to_drop.append(p + ".meta")
    for p in to_drop:
        print(("DELETE " if apply else "would delete ") + os.path.relpath(p, root).replace(os.sep, "/"), file=out)
    if apply:
        for p in to_drop:
            os.remove(p)
    print("%s: %d file(s)%s." % ("Pruned" if apply else "Dry run", len(to_drop),
                                  "" if apply else " would be deleted; run again with --apply to delete them"), file=out)
    return to_drop


def main(argv=None):
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data", default=os.path.join(here, "data"), help="the save server's data folder")
    ap.add_argument("--keep", type=int, default=10, help="distinct copies kept per save (plus the largest)")
    ap.add_argument("--states", action="store_true", help="also prune kept eject states in _states/")
    ap.add_argument("--apply", action="store_true", help="delete (default: dry run, nothing is changed)")
    a = ap.parse_args(argv)
    if not os.path.isdir(os.path.join(a.data, "slot-saves")):
        print("No slot-saves folder in %s" % a.data, file=sys.stderr)
        return 2
    run(a.data, a.keep, a.states, a.apply)
    return 0


if __name__ == "__main__":
    sys.exit(main())
