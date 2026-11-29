#!/usr/bin/env python3
"""Bring a ZIP_STORED zip of a folder up to date without rebuilding it.

    python3 zipupdate.py <folder> <zip> [--prefix NAME/] [--budget 140] [--compact 0.4]

- New files are appended; changed files (size or time differ) are appended
  again; files gone from the folder are dropped from the zip's directory.
  Dropped / replaced data stays in the file as dead space until the dead
  space passes --compact of the zip (then the zip is rebuilt once).
- Works in rounds that fit a time budget (default 140 s): run it again until
  it prints "up to date". A round that is killed part-way is undone on the
  next run (the zip's old directory is kept beside it as <zip>.dir until the
  round finishes), so the zip is never left unreadable.
- Stateless: what is done is read from the zip itself.

Andrew, 2026-11-28: "just modify the zip, you don't have to rebuild it from
scratch every time."
"""
import argparse
import os
import struct
import sys
import time
import zipfile
import hashlib
import shutil

SKIP = {".dropin-manifest.json"}


def folder_files(top):
    out = {}
    for d, dirs, names in os.walk(top):
        dirs.sort()
        for n in sorted(names):
            if n in SKIP:
                continue
            p = os.path.join(d, n)
            out[os.path.relpath(p, top).replace(os.sep, "/")] = p
    return out


def zip_time(path):
    t = time.localtime(os.path.getmtime(path))
    # Zip times have 2-second steps and start in 1980.
    return (max(t.tm_year, 1980), t.tm_mon, t.tm_mday, t.tm_hour, t.tm_min, t.tm_sec // 2 * 2)


def same(info, path):
    return info.file_size == os.path.getsize(path) and tuple(info.date_time) == zip_time(path)


def sidecar(zp):
    """Where a round keeps the zip's old directory: outside the connected
    folders (/tmp), where files can be deleted again."""
    key = hashlib.sha1(os.path.abspath(zp).encode()).hexdigest()[:12]
    return os.path.join("/tmp" if os.path.isdir("/tmp") else os.environ.get("TMPDIR", "."), "zipupdate-%s.dir" % key)


def restore_if_broken(zp):
    """A round killed part-way left no directory: put the saved one back."""
    saved = sidecar(zp)
    if not os.path.exists(saved):
        return
    try:
        zipfile.ZipFile(zp).close()
        os.remove(saved)  # the round finished after all
        return
    except (zipfile.BadZipFile, OSError):
        pass
    with open(saved, "rb") as f:
        start = struct.unpack("<Q", f.read(8))[0]
        tail = f.read()
    with open(zp, "r+b") as z:
        z.truncate(start)
        z.seek(start)
        z.write(tail)
    zipfile.ZipFile(zp).close()  # raises if still broken
    os.remove(saved)
    print("restored the zip after an unfinished round")


def save_directory(zp):
    """Keep the zip's directory (from its start to the end) aside: an
    appending round writes over it."""
    with zipfile.ZipFile(zp) as z:
        start = z.start_dir
    with open(zp, "rb") as f:
        f.seek(start)
        tail = f.read()
    with open(sidecar(zp), "wb") as f:
        f.write(struct.pack("<Q", start) + tail)


def dead_fraction(zp):
    with zipfile.ZipFile(zp) as z:
        live = sum(i.compress_size + 30 + len(i.filename.encode()) + len(i.extra) for i in z.infolist())
        used = z.start_dir
    return 0.0 if used == 0 else max(0.0, 1 - live / used)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("folder")
    ap.add_argument("zip")
    ap.add_argument("--prefix", default=None, help="folder name inside the zip (default: SLOT-DROPIN/ for _SLOT-DROPIN)")
    ap.add_argument("--budget", type=float, default=140.0)
    ap.add_argument("--compact", type=float, default=0.4)
    ap.add_argument("--trash", default=None,
                    help="where a compacted zip's old copy goes (default: _to_delete beside the zip)")
    a = ap.parse_args()
    prefix = a.prefix if a.prefix is not None else os.path.basename(os.path.normpath(a.folder)).lstrip("_") + "/"
    t0 = time.time()

    files = folder_files(a.folder)
    if os.path.exists(a.zip):
        restore_if_broken(a.zip)
        if dead_fraction(a.zip) > a.compact:
            # Too much dead space: start again (in rounds, like any other).
            trash = a.trash or os.path.join(os.path.dirname(os.path.abspath(a.zip)), "_to_delete")
            os.makedirs(trash, exist_ok=True)
            dest = os.path.join(trash, time.strftime("%Y%m%d-%H%M%S-") + os.path.basename(a.zip))
            shutil.move(a.zip, dest)
            print("compacting: rebuilding the zip (old one moved to %s)" % dest)
    mode = "a" if os.path.exists(a.zip) else "w"

    have = {}
    if mode == "a":
        with zipfile.ZipFile(a.zip) as z:
            for i in z.infolist():
                have[i.filename] = i
    want = {prefix + rel: p for rel, p in files.items()}
    drop = [n for n, i in have.items() if n not in want or not same(i, want[n])]
    todo = [n for n in want if n not in have or n in drop]
    if not drop and not todo:
        print("up to date: %d files" % len(want))
        return 0

    if mode == "a":
        save_directory(a.zip)
    rate = 25e6  # bytes a second through the VM's file share (measured ~30 MB/s)
    added = 0
    with zipfile.ZipFile(a.zip, mode, allowZip64=True) as z:
        if drop:
            keep = [i for i in z.filelist if i.filename not in drop]
            z.filelist[:] = keep
            for n in drop:
                z.NameToInfo.pop(n, None)
            z._didModify = True  # write the shorter directory even with nothing added
        for n in todo:
            size = os.path.getsize(want[n])
            if added and time.time() - t0 + size / rate > a.budget:
                break
            z.write(want[n], n, compress_type=zipfile.ZIP_STORED)
            added += 1
    if os.path.exists(sidecar(a.zip)):
        os.remove(sidecar(a.zip))
    left = len(todo) - added
    print("dropped %d, added %d, %d left, %.0fs%s" % (len(drop), added, left, time.time() - t0,
          "" if left else " - up to date"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
