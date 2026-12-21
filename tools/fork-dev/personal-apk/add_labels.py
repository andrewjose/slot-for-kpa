"""Pack pre-scraped WonderSwan / Neo Geo Pocket cart labels into an APK under
assets/personal/labels/<ws|ngp>/<CRC32>.webp (+ version.txt).

PERSONAL APK ONLY: the scans come from ScreenScraper under a personal account and
are never committed to the repo or put in a CI artifact.

Source dir = the label-prescrape output folder: manifest.json (written by
tooling/label-prescrape/ws_ngp_label_prescrape.py) plus the PNG folders it names.
Only entries saved as real label scans (kind "label") with a crc are packed; the
Neo Geo folder is ignored (the app takes those from slot.'s own art set).
Each image is shrunk to at most MAX_SIDE px and stored as lossy WebP (stored, not
deflated). version.txt is a short hash of the packed set: the app re-looks at the
pocket carts once per version.

Usage: python3 add_labels.py <label-prescrape dir> <out dir>   (writes a tree to inspect)
Importable: load(src_dir) -> (entries {asset path: bytes}, version);
            inject(zout, names, entries, version)
"""
import hashlib
import io
import json
import os
import re
import sys
import zipfile

PREFIX = "assets/personal/labels/"
FIXED_DATE = (2026, 1, 1, 0, 0, 0)
MAX_SIDE = 640
PLATFORM = {"wonderswan": "ws", "wonderswancolor": "ws", "neogeopocket": "ngp", "neogeopocketcolor": "ngp"}


class LabelError(Exception):
    pass


def load(src):
    from PIL import Image
    try:
        with open(os.path.join(src, "manifest.json"), encoding="utf-8") as f:
            manifest = json.load(f)
    except (OSError, ValueError) as e:
        raise LabelError("cannot read manifest.json in %s: %s" % (src, e))
    entries, seen = {}, {}
    for key, v in sorted(manifest.items()):
        if v.get("status") != "saved" or v.get("kind") != "label":
            continue
        rel = (v.get("file") or "").replace("\\", "/")
        folder = rel.split("/", 1)[0].lower()
        crc = str(v.get("crc") or "").upper()
        plat = PLATFORM.get(folder)
        if not plat or not re.fullmatch(r"[0-9A-F]{8}", crc):
            continue
        path = os.path.realpath(os.path.join(src, *rel.split("/")))
        if not path.startswith(os.path.realpath(src) + os.sep) or not os.path.isfile(path):
            raise LabelError("manifest names a missing or unsafe file: %r" % rel)
        asset = "%s%s/%s.webp" % (PREFIX, plat, crc)
        if asset in entries:
            continue  # the same dump listed twice
        with Image.open(path) as im:
            im.load()
            im = im.convert("RGBA" if "A" in im.getbands() or im.mode == "P" else "RGB")
            k = min(1.0, MAX_SIDE / max(im.size))
            if k < 1.0:
                im = im.resize((max(1, round(im.width * k)), max(1, round(im.height * k))), Image.LANCZOS)
            buf = io.BytesIO()
            im.save(buf, "WEBP", quality=90, method=6)
        entries[asset] = buf.getvalue()
    if not entries:
        raise LabelError("no label scans to pack in %s" % src)
    digest = hashlib.sha256()
    for asset in sorted(entries):
        digest.update(asset.encode() + b"\0" + hashlib.sha256(entries[asset]).digest())
    return entries, digest.hexdigest()[:12]


def inject(zout, names, entries, version):
    for asset, data in sorted(entries.items()):
        assert asset not in names, asset
        info = zipfile.ZipInfo(asset, FIXED_DATE)
        info.compress_type = zipfile.ZIP_STORED
        zout.writestr(info, data)
        names.add(asset)
    info = zipfile.ZipInfo(PREFIX + "version.txt", FIXED_DATE)
    info.compress_type = zipfile.ZIP_STORED
    zout.writestr(info, version.encode())
    names.add(PREFIX + "version.txt")
    total = sum(len(d) for d in entries.values())
    print("added %d pocket labels (%.1f MB) as %s" % (len(entries), total / 1e6, PREFIX))
    return len(entries), total


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    try:
        ents, ver = load(sys.argv[1])
    except LabelError as e:
        sys.exit("add_labels: " + str(e))
    for a, d in ents.items():
        p = os.path.join(sys.argv[2], a)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        open(p, "wb").write(d)
    print(len(ents), "labels, version", ver)
