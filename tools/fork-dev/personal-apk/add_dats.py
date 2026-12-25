"""Pack the No-Intro lists of the pocket systems into an APK under assets/personal/dats/<KEY>.dat,
so a personal build matches a translated or hacked WonderSwan / Neo Geo Pocket cart to its bundled
label without downloading anything.

PERSONAL APK ONLY (the public APK downloads the lists as before); the files are never committed.
Lists the APK already holds are kept. In place, before zip-align and signing.

Usage: python3 add_dats.py <building.apk> [--from DIR]
--from: a folder holding WS.dat, WSC.dat, NGP.dat and NGPC.dat (or the files under their libretro
names) instead of downloading them from libretro-database.
"""
import os
import sys
import time
import urllib.parse
import urllib.request
import zipfile

PREFIX = "assets/personal/dats/"
BASE = "https://raw.githubusercontent.com/libretro/libretro-database/master/metadat/no-intro/"
# Catalog key (ArtCatalogs) -> libretro file name.
DATS = {
    "WS": "Bandai - WonderSwan.dat",
    "WSC": "Bandai - WonderSwan Color.dat",
    "NGP": "SNK - Neo Geo Pocket.dat",
    "NGPC": "SNK - Neo Geo Pocket Color.dat",
}
MAX_BYTES = 6 * 1024 * 1024  # the app's own limit (ArtCatalogs.MAX_BYTES)


class DatError(Exception):
    pass


def check(data, where):
    if not data.startswith(b"clrmamepro (") or b"\ngame (" not in data or len(data) > MAX_BYTES:
        raise DatError("not a No-Intro list: %s" % where)
    return data


def download(url, tries=4, pause=5.0, opener=urllib.request.urlopen):
    for attempt in range(1, tries + 1):
        try:
            with opener(urllib.request.Request(url, headers={"User-Agent": "slot-personal-apk"}), timeout=30) as r:
                return r.read(MAX_BYTES + 1)
        except OSError as e:  # URLError and HTTPError are OSErrors
            if attempt == tries:
                raise DatError("could not download %s: %s" % (url, e))
            time.sleep(pause * attempt)


def load(key, src=None):
    name = DATS[key]
    if src:
        for candidate in (key + ".dat", name):
            path = os.path.join(src, candidate)
            if os.path.isfile(path):
                with open(path, "rb") as f:
                    return check(f.read(), path)
        raise DatError("%s holds no %s.dat" % (src, key))
    url = BASE + urllib.parse.quote(name)
    return check(download(url), url)


def add(apk, src=None):
    """Appends the lists the APK lacks; returns their keys. Nothing is written unless all can be had."""
    with zipfile.ZipFile(apk) as z:
        have = set(z.namelist())
    missing = {key: load(key, src) for key in DATS if PREFIX + key + ".dat" not in have}
    if missing:
        with zipfile.ZipFile(apk, "a") as z:
            for key, data in sorted(missing.items()):
                z.writestr(PREFIX + key + ".dat", data, compress_type=zipfile.ZIP_DEFLATED)
    return sorted(missing)


if __name__ == "__main__":
    args = sys.argv[1:]
    src = None
    if len(args) == 3 and args[1] == "--from":
        src = args[2]
    elif len(args) != 1:
        sys.exit(__doc__)
    try:
        added = add(args[0], src)
    except DatError as e:
        sys.exit("add_dats: " + str(e))
    print("added %d No-Intro lists as %s" % (len(added), PREFIX))
