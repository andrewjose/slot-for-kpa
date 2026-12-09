#!/usr/bin/env python3
"""Small per-system box-art lists from the LaunchBox Games Database.

    python3 build.py Metadata.xml OUTDIR

LaunchBox publishes its whole database as one XML file (Metadata.zip, about
190 MB, updated daily). slot. can't pull that onto a handheld, so this keeps
only what the disc labels need, for the systems libretro-thumbnails leaves
gaps in (Andrew, 2026-11-29: four of his PSP translations had no box):

    OUTDIR/launchbox-<system>.tsv
    name <TAB> alternate|names <TAB> Region=FileName;... <TAB> Region=FileName;...

Column 3: front boxes ("Box - Front", else "Box - Front - Reconstructed"), one
per region. Column 4 (optional, may be absent or empty; older readers ignore
it): the system's physical-media art, one per region: "Cart - Front" for the
cartridge systems (N64, Neo Geo, Disk System; the Disk System falls back to
"Disc"), "Disc" for the disc systems (PSP, PSX, PS2, TG-CD, Saturn,
Dreamcast). These are the exact LaunchBox GameImage Type strings (Image
Standards and Requirements, 2026): PNG with a transparent background.
A game with media art but no box has an empty column 3.
The images are https://images.launchbox-app.com/<FileName>.
"""
import collections
import os
import sys
import xml.etree.ElementTree as ET

SYSTEMS = {
    "Sony PSP": "PSP",
    "Sony Playstation": "PSX",
    "NEC TurboGrafx-CD": "TGCD",
    # LaunchBox keeps the AES (home) and MVS (arcade) carts apart; one list for
    # Geolith's .neo files, which are neither.
    "SNK Neo Geo AES": "NEOGEO",
    "SNK Neo Geo MVS": "NEOGEO",
    "Nintendo 64": "N64",
    "Sony Playstation 2": "PS2",
    "Nintendo Famicom Disk System": "FDS",
    "Sega Saturn": "SATURN",
    "Sega Dreamcast": "DREAMCAST",
}
FRONT = ("Box - Front", "Box - Front - Reconstructed")
CART = "Cart - Front"
DISC = "Disc"
# Which image types make column 4, best first, per system.
MEDIA = {
    "N64": (CART,),
    "NEOGEO": (CART,),
    "FDS": (CART, DISC),
    "PSP": (DISC,),
    "PSX": (DISC,),
    "PS2": (DISC,),
    "TGCD": (DISC,),
    "SATURN": (DISC,),
    "DREAMCAST": (DISC,),
}


def text(el, tag):
    child = el.find(tag)
    return (child.text or "").strip() if child is not None and child.text else ""


def clean(s):
    return s.replace("\t", " ").replace("\n", " ").replace("|", "/").replace(";", ",").strip()


def pick_media(system, by_region):
    """{region: {type: file}} -> {region: file}, the system's best type per region."""
    order = MEDIA.get(system, ())
    out = {}
    for region, types in by_region.items():
        for kind in order:
            if types.get(kind):
                out[region] = types[kind]
                break
    return out


def main(xml_path, out_dir):
    games = {}                                  # id -> (system, name)
    alts = collections.defaultdict(list)        # id -> [names]
    images = collections.defaultdict(dict)      # id -> {region: (rank, file)}
    media = collections.defaultdict(dict)       # id -> {region: (type, file)}
    seen = collections.Counter()
    for _, el in ET.iterparse(xml_path, events=("end",)):
        tag = el.tag
        if tag == "Game":
            seen[tag] += 1
            system = SYSTEMS.get(text(el, "Platform"))
            if system:
                games[text(el, "DatabaseID")] = (system, text(el, "Name"))
            el.clear()
        elif tag == "GameAlternateName":
            seen[tag] += 1
            name = text(el, "AlternateName")
            if name:
                alts[text(el, "DatabaseID")].append(name)
            el.clear()
        elif tag == "GameImage":
            seen[tag] += 1
            kind = text(el, "Type")
            gid = text(el, "DatabaseID")
            region = text(el, "Region") or "Any"
            if kind in FRONT:
                rank = FRONT.index(kind)
                have = images[gid].get(region)
                if have is None or rank < have[0]:
                    images[gid][region] = (rank, text(el, "FileName"))
            elif kind in (CART, DISC):
                media[gid].setdefault(region, {})[kind] = text(el, "FileName")
            el.clear()
    print("read:", dict(seen), "kept games:", len(games))
    if not games or not seen["GameImage"]:
        sys.exit("unexpected Metadata.xml layout (no games or images): nothing written")
    os.makedirs(out_dir, exist_ok=True)
    counts = collections.Counter()
    with_media = collections.Counter()
    rows = collections.defaultdict(list)
    for gid, (system, name) in games.items():
        boxes = images.get(gid) or {}
        art = pick_media(system, media.get(gid) or {})
        if not name or not (boxes or art):
            continue
        names = sorted({clean(a) for a in alts.get(gid, []) if clean(a) and clean(a) != clean(name)})
        regions = ";".join("%s=%s" % (clean(r), f) for r, (_, f) in sorted(boxes.items()) if f)
        extra = ";".join("%s=%s" % (clean(r), f) for r, f in sorted(art.items()) if f)
        rows[system].append("%s\t%s\t%s\t%s" % (clean(name), "|".join(names), regions, extra))
        counts[system] += 1
        if extra:
            with_media[system] += 1
    for system, lines in rows.items():
        path = os.path.join(out_dir, "launchbox-%s.tsv" % system.lower())
        with open(path, "w", encoding="utf-8") as f:
            f.write("\n".join(sorted(lines)) + "\n")
        print(path, counts[system], "games,", with_media[system], "with cart/disc art,", os.path.getsize(path), "bytes")
    for system, lines in rows.items():
        sample = [l for l in lines if "Gundam" in l][:3]
        for l in sample:
            print("sample", system, l[:200])


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
