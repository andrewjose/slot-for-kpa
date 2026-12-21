#!/usr/bin/env python3
"""Snapshot the slot save server's data folder. Stdlib only, offline.

  python3 snapshot.py                         data\\ beside this script -> snapshots\\ beside data\\
  python3 snapshot.py --data D --dest E:\\bk   custom locations (dest may be another drive)
  python3 snapshot.py --list                  show snapshots
  python3 snapshot.py --restore data-20261213-030000 --to restored        whole snapshot -> new folder
  python3 snapshot.py --restore NAME --to restored --file slot-saves/GBA/Game.srm   one file

Rules: data\\ is only ever READ. A snapshot is copied into a temp folder and renamed into place, so a half-made
snapshot never looks real. Nothing changed since the newest snapshot (cheap manifest hash of relative path, size,
mtime) -> no new snapshot. Files identical to the previous snapshot are hard-linked to it (snapshots are never
modified), otherwise copied. Retention: newest --keep (14) snapshots plus the first snapshot of each of the last
--keep-months (12) months. Pruning only removes folders named data-YYYYMMDD-HHMMSS that sit directly inside the
snapshots folder (real folders, not links); anything else there is left alone. Restore never writes into data\\.
"""
import argparse
import datetime
import hashlib
import json
import os
import re
import shutil
import sys
import time

TMP_PREFIX = ".upload-"      # save_server's in-flight upload temp files: never snapshotted
NAME_RE = re.compile(r"^data-(\d{8})-(\d{6})$")
WORK_PREFIX = ".snapshot-tmp-"
EXIT_ERR = 2


class SnapError(Exception):
    pass


def _real(p):
    return os.path.realpath(p)


def _inside(child, parent):
    child, parent = _real(child), _real(parent)
    return child == parent or child.startswith(parent.rstrip(os.sep) + os.sep)


SKIP_TOP = ("slot-roms",)


def walk_files(data):
    """Sorted [(relpath with '/', size, mtime_ns)] of regular files under data, skipping upload temp files."""
    out = []
    for dirpath, dirnames, filenames in os.walk(data):
        # the ROM library (the server's default ROM folder, data/slot-roms) is not saves: never copied, never counted
        top = os.path.normcase(dirpath) == os.path.normcase(data)
        dirnames[:] = sorted(d for d in dirnames if not d.startswith(TMP_PREFIX)
                             and not (top and d.lower() in SKIP_TOP))
        for f in sorted(filenames):
            if f.startswith(TMP_PREFIX):
                continue
            full = os.path.join(dirpath, f)
            try:
                st = os.stat(full)
            except OSError:
                continue
            rel = os.path.relpath(full, data).replace(os.sep, "/")
            out.append((rel, st.st_size, st.st_mtime_ns))
    out.sort()
    return out


def manifest_hash(files):
    h = hashlib.sha256()
    for rel, size, mt in files:
        h.update(("%s\0%d\0%d\n" % (rel, size, mt)).encode("utf-8", "surrogateescape"))
    return h.hexdigest()


def list_snapshots(dest):
    """Names (oldest first) of real snapshot folders directly inside dest."""
    if not os.path.isdir(dest):
        return []
    names = []
    for n in os.listdir(dest):
        p = os.path.join(dest, n)
        if NAME_RE.match(n) and os.path.isdir(p) and not os.path.islink(p):
            names.append(n)
    return sorted(names)


def _sidecar(dest, name):
    return os.path.join(dest, name + ".json")


def read_meta(dest, name):
    try:
        with open(_sidecar(dest, name), "r", encoding="utf-8") as fh:
            return json.load(fh)
    except (OSError, ValueError):
        return {}


def check_locations(data, dest):
    if not os.path.isdir(data):
        raise SnapError("data folder not found: %s" % data)
    if _inside(dest, data):
        raise SnapError("the snapshots folder must not be inside data\\ (%s)" % dest)
    if _inside(data, dest):
        raise SnapError("data\\ must not be inside the snapshots folder (%s)" % dest)


def _clean_stale_work(dest):
    for n in os.listdir(dest):
        p = os.path.join(dest, n)
        if n.startswith(WORK_PREFIX) and os.path.isdir(p) and not os.path.islink(p):
            shutil.rmtree(p)   # only our own leftover work folders, directly inside dest


def _copy_tree(data, files, work, prev_dir):
    for rel, size, mt in files:
        src = os.path.join(data, *rel.split("/"))
        dst = os.path.join(work, *rel.split("/"))
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        if prev_dir:
            old = os.path.join(prev_dir, *rel.split("/"))
            try:
                ost = os.stat(old)
                if ost.st_size == size and ost.st_mtime_ns == mt:
                    os.link(old, dst)
                    continue
            except OSError:
                pass
        shutil.copy2(src, dst)
    # empty folders matter too (the client's layout expects collections to exist)
    for dirpath, dirnames, _ in os.walk(data):
        dirnames[:] = [d for d in dirnames if not d.startswith(TMP_PREFIX)]
        for d in dirnames:
            rel = os.path.relpath(os.path.join(dirpath, d), data)
            os.makedirs(os.path.join(work, rel), exist_ok=True)


def prune(dest, keep=14, keep_months=12):
    """Delete old snapshots per retention. Returns the list of removed names. Only touches data-<ts> folders in dest."""
    dest_real = _real(dest)
    names = list_snapshots(dest)
    keep_set = set(names[-keep:]) if keep > 0 else set()
    firsts = {}
    for n in names:
        firsts.setdefault(NAME_RE.match(n).group(1)[:6], n)   # first snapshot of each month
    for month in sorted(firsts)[-keep_months:] if keep_months > 0 else []:
        keep_set.add(firsts[month])
    removed = []
    for n in names:
        if n in keep_set:
            continue
        p = os.path.join(dest, n)
        if os.path.dirname(_real(p)) != dest_real or not NAME_RE.match(os.path.basename(_real(p))):
            continue   # refuse anything that does not resolve to a direct child of dest
        shutil.rmtree(p)
        side = _sidecar(dest, n)
        if os.path.isfile(side):
            os.unlink(side)
        removed.append(n)
    return removed


def snapshot(data, dest, keep=14, keep_months=12, now=None, force=False, dry_run=False):
    """Make a snapshot if data changed. Returns (status, name) with status 'created', 'unchanged' or 'dry-run'."""
    check_locations(data, dest)
    files = walk_files(data)
    mh = manifest_hash(files)
    existing = list_snapshots(dest)
    prev = existing[-1] if existing else None
    if prev and not force and read_meta(dest, prev).get("manifest") == mh:
        return "unchanged", prev
    now = now or datetime.datetime.now()
    name = "data-" + now.strftime("%Y%m%d-%H%M%S")
    if dry_run:
        return "dry-run", name
    os.makedirs(dest, exist_ok=True)
    if os.path.exists(os.path.join(dest, name)):
        raise SnapError("snapshot %s already exists (two runs in the same second?)" % name)
    _clean_stale_work(dest)
    work = os.path.join(dest, WORK_PREFIX + name)
    os.mkdir(work)
    try:
        _copy_tree(data, files, work, os.path.join(dest, prev) if prev else None)
        for attempt in range(11):  # Windows: antivirus or the indexer may still hold a file in `work`
            try:
                os.rename(work, os.path.join(dest, name))
                break
            except PermissionError:
                if attempt == 10:
                    raise
                time.sleep(0.05)
    except BaseException:
        shutil.rmtree(work, ignore_errors=True)
        raise
    meta = {"created": now.isoformat(timespec="seconds"), "manifest": mh, "files": len(files),
            "bytes": sum(f[1] for f in files)}
    with open(_sidecar(dest, name), "w", encoding="utf-8") as fh:
        json.dump(meta, fh)
    prune(dest, keep, keep_months)
    return "created", name


def restore(dest, name, to, data=None, rel=None):
    """Copy a snapshot (or one file of it) to `to`. Never writes into the data folder; `to` must be new/empty (folder) or absent (file)."""
    if not NAME_RE.match(name or ""):
        raise SnapError("not a snapshot name: %r" % name)
    src_root = os.path.join(dest, name)
    if not os.path.isdir(src_root):
        raise SnapError("no such snapshot: %s" % src_root)
    if data and _inside(to, data):
        raise SnapError("refusing to restore into the data folder; restore to a new folder, then copy what you want back (see README)")
    if rel is None:
        if os.path.exists(to) and (not os.path.isdir(to) or os.listdir(to)):
            raise SnapError("target exists and is not empty: %s" % to)
        shutil.copytree(src_root, to, copy_function=shutil.copy2)
        return to
    parts = rel.replace("\\", "/").strip("/").split("/")
    if any(p in ("", ".", "..") for p in parts):
        raise SnapError("bad file path: %r" % rel)
    src = os.path.join(src_root, *parts)
    if not _inside(src, src_root) or not os.path.isfile(src):
        raise SnapError("file not in snapshot: %s" % rel)
    target = os.path.join(to, *parts[-1:]) if os.path.isdir(to) else to
    if os.path.exists(target):
        raise SnapError("target exists: %s" % target)
    os.makedirs(os.path.dirname(os.path.abspath(target)), exist_ok=True)
    shutil.copy2(src, target)
    return target


def main(argv=None):
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser(description="snapshot the slot save server data folder")
    ap.add_argument("--data", default=os.path.join(here, "data"), help="data folder (default: data\\ beside this script)")
    ap.add_argument("--dest", help="snapshots folder (default: snapshots\\ beside the data folder; may be another drive)")
    ap.add_argument("--keep", type=int, default=14, help="newest snapshots to keep (default 14)")
    ap.add_argument("--keep-months", type=int, default=12, help="also keep the first snapshot of each of this many months (default 12)")
    ap.add_argument("--force", action="store_true", help="snapshot even if nothing changed")
    ap.add_argument("--dry-run", action="store_true", help="say what would happen, change nothing")
    ap.add_argument("--list", action="store_true", help="list snapshots and exit")
    ap.add_argument("--restore", metavar="NAME", help="copy snapshot NAME to --to (a new folder), or one --file of it")
    ap.add_argument("--to", help="restore target")
    ap.add_argument("--file", help="with --restore: one file, path relative to the data root (e.g. slot-saves/GBA/Game.srm)")
    a = ap.parse_args(argv)
    data = os.path.abspath(a.data)
    dest = os.path.abspath(a.dest) if a.dest else os.path.join(os.path.dirname(data), "snapshots")
    try:
        if a.list:
            for n in list_snapshots(dest):
                m = read_meta(dest, n)
                print("%s  files=%s bytes=%s" % (n, m.get("files", "?"), m.get("bytes", "?")))
            return 0
        if a.restore:
            if not a.to:
                ap.error("--restore needs --to")
            print("restored to %s" % restore(dest, a.restore, os.path.abspath(a.to), data, a.file))
            return 0
        status, name = snapshot(data, dest, a.keep, a.keep_months, force=a.force, dry_run=a.dry_run)
    except SnapError as e:
        sys.stderr.write("snapshot: %s\n" % e)
        return EXIT_ERR
    if status == "unchanged":
        print("unchanged since %s, no new snapshot" % name)
    elif status == "dry-run":
        print("would create %s in %s" % (name, dest))
    else:
        print("created %s in %s" % (name, dest))
    return 0


if __name__ == "__main__":
    sys.exit(main())
