"""Add a converted koko-aio shader bundle to an APK under assets/shaders/koko/.

PERSONAL APK ONLY: the bundle is GPL-3.0 derived work and is never committed
to the public repo or put in a CI artifact. See docs/koko-runner-plan.md 4.2.

Usage: python3 add_koko.py <in.apk> <out.apk> <bundle dir>
Importable: inject(zout, names, bundle_dir) -> (file count, bytes)

The bundle dir must hold manifest.json (schema 1), LICENSE and NOTICE.txt,
every file listed in manifest "files" (with matching sha256 and bytes), and
optionally src/** (the corresponding source). The top-level manifest "sha256"
is recomputed (sha256 over the lines "path\\0sha256\\n" sorted by path) and
must match. Images are stored uncompressed (they are already compressed, and
a STORED entry can be read straight from the APK); text is deflated.
Exits non-zero on any failure; the output is unaligned and unsigned.
"""
import hashlib
import json
import os
import sys
import zipfile

PREFIX = "assets/shaders/koko/"
STORED_EXT = (".png", ".jpg", ".jpeg", ".webp", ".gif", ".ktx", ".astc")
FIXED_DATE = (2026, 1, 1, 0, 0, 0)
REQUIRED = ("manifest.json", "LICENSE", "NOTICE.txt")


class BundleError(Exception):
    pass


def _safe(path):
    parts = path.split("/")
    if (not path or path.startswith("/") or "\\" in path or ":" in path
            or any(p in ("", ".", "..") for p in parts)):
        raise BundleError("unsafe path in bundle: %r" % path)
    if "duimon" in path.lower():
        raise BundleError("Duimon content is not allowed in the koko bundle: %r" % path)
    return path


def _read(path):
    with open(path, "rb") as f:
        return f.read()


def _sha(data):
    return hashlib.sha256(data).hexdigest()


def top_sha(files):
    lines = "".join("%s\0%s\n" % (f["path"], f["sha256"]) for f in sorted(files, key=lambda f: f["path"]))
    return _sha(lines.encode("utf-8"))


def load_bundle(bundle_dir):
    """Validate the bundle and return (manifest dict, [(relative path, bytes)])."""
    if not os.path.isdir(bundle_dir):
        raise BundleError("bundle dir not found: %s" % bundle_dir)
    mpath = os.path.join(bundle_dir, "manifest.json")
    if not os.path.isfile(mpath):
        raise BundleError("no manifest.json in %s (not a koko bundle)" % bundle_dir)
    for name in REQUIRED:
        if not os.path.isfile(os.path.join(bundle_dir, name)):
            raise BundleError("bundle is missing %s (licence files must ship with the shaders)" % name)
    try:
        manifest = json.loads(_read(mpath).decode("utf-8"))
    except ValueError as e:
        raise BundleError("manifest.json does not parse: %s" % e)
    if manifest.get("schema") != 1:
        raise BundleError("manifest schema %r, expected 1" % manifest.get("schema"))
    files = manifest.get("files")
    if not isinstance(files, list) or not files:
        raise BundleError("manifest has no files[]")
    out = {}
    for f in files:
        rel = _safe(f.get("path", ""))
        if rel in REQUIRED:
            raise BundleError("files[] must not list %s" % rel)
        full = os.path.join(bundle_dir, *rel.split("/"))
        if os.path.islink(full) or not os.path.isfile(full):
            raise BundleError("listed file missing: %s" % rel)
        data = _read(full)
        if _sha(data) != f.get("sha256"):
            raise BundleError("sha256 mismatch: %s" % rel)
        if "bytes" in f and f["bytes"] != len(data):
            raise BundleError("size mismatch: %s" % rel)
        if rel in out:
            raise BundleError("duplicate path in files[]: %s" % rel)
        out[rel] = data
    if manifest.get("sha256") != top_sha(files):
        raise BundleError("manifest sha256 does not match files[]")
    for rel in REQUIRED:
        out[rel] = _read(os.path.join(bundle_dir, rel))
    src = os.path.join(bundle_dir, "src")
    if os.path.isdir(src):
        for root, dirs, names in os.walk(src):
            dirs.sort()
            for n in sorted(names):
                full = os.path.join(root, n)
                rel = _safe(os.path.relpath(full, bundle_dir).replace(os.sep, "/"))
                if os.path.islink(full):
                    raise BundleError("symlink in bundle: %s" % rel)
                if rel not in out:
                    out[rel] = _read(full)
    return manifest, sorted(out.items())


def inject(zout, names, bundle_dir):
    """Write the bundle into the open ZipFile zout; names = entry names already written."""
    manifest, entries = load_bundle(bundle_dir)
    count = total = 0
    for rel, data in entries:
        name = PREFIX + rel
        if name in names:
            raise BundleError("duplicate APK entry: %s" % name)
        info = zipfile.ZipInfo(name, FIXED_DATE)
        stored = rel.lower().endswith(STORED_EXT)
        info.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
        zout.writestr(info, data, compresslevel=None if stored else 9)
        names.add(name)
        count += 1
        total += len(data)
    print("added %d files (%d bytes) under %s, bundle %s" % (count, total, PREFIX, manifest.get("bundle_id", "?")))
    return count, total


def copy_without_koko(zin, zout, names):
    """Copy every entry except an older koko set (re-injecting replaces it)."""
    for info in zin.infolist():
        if info.filename.startswith(PREFIX):
            continue
        out = zipfile.ZipInfo(info.filename, info.date_time)
        out.compress_type = info.compress_type
        out.external_attr = info.external_attr
        out.create_system = info.create_system
        zout.writestr(out, zin.read(info))
        names.add(info.filename)


def main(src, dst, bundle_dir):
    # Validate before writing anything.
    load_bundle(bundle_dir)
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w") as zout:
        names = set()
        copy_without_koko(zin, zout, names)
        inject(zout, names, bundle_dir)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    try:
        main(*sys.argv[1:])
    except BundleError as e:
        sys.exit("add_koko: " + str(e))
