"""Thin logo strips for narrow screens, cut from the band logos.

Usage: python3 strips.py <assets/watomsk dir>

Run bands.py (and export.py for the GBA / Genesis ones) first: every
<key>-band.png in the folder gets a <key>-strip.png next to it.

The band logo (a few hundred pixels tall, with the console's own glow behind
it) is made for a screen with a whole band under the picture. On a screen
that leaves only a sliver (4:3 handhelds, the lower screen of a dual-screen
device) slot. draws a thin strip instead (watomsk::fit_strip): the logo on
one line in a few percent of the screen's height. So the strip art is the
logo alone: cropped to the logo's own pixels, scaled to a fixed STRIP_H
pixels high including its padding, edges faded into the band's black, so the
runtime only ever scales it down (never up) on screens up to 1440 px high.

Only the logo's pixels set the crop (anything under THRESHOLD above the
band's colour is glow or hatching), so the crop is the same on every run:
the output is a pure function of the band PNGs.
"""
import glob
import os
import sys

import numpy as np
from PIL import Image, ImageFilter

STRIP_H = 96        # height of every strip PNG, padding included
LOGO_H = 62         # height of the logo inside it
PAD_X = 20          # room left and right of the logo
FADE = 7            # edge fade into the band's colour, in strip pixels
THRESHOLD = 90      # a pixel this far above the band colour is the logo
# Per band: a lower threshold where a dim part would be cut (the NES grey
# logo's subtitle peaks at 83 of 255). The bands with glow or hatching
# behind the logo (Genesis, Mega Drive, TurboGrafx, PC Engine) need the
# default or the glow would join the logo.
THRESHOLDS = {"nes-graylogo": 40}


def logo_box(rgb, bg, limit=THRESHOLD):
    d = np.abs(rgb.astype(np.int32) - np.array(bg, dtype=np.int32)).max(axis=2)
    ys, xs = np.nonzero(d > limit)
    if len(xs) == 0:
        raise SystemExit("no logo pixels")
    return xs.min(), ys.min(), xs.max() + 1, ys.max() + 1


def strip(path):
    im = Image.open(path).convert("RGB")
    rgb = np.asarray(im)
    bg = tuple(int(v) for v in rgb[0, 0])
    key = os.path.basename(path).replace("-band.png", "")
    x0, y0, x1, y1 = logo_box(rgb, bg, THRESHOLDS.get(key, THRESHOLD))
    # A little of what surrounds the logo (its own glow, a shadow) stays.
    m = 3
    logo = im.crop((max(x0 - m, 0), max(y0 - m, 0), min(x1 + m, im.width), min(y1 + m, im.height)))
    k = LOGO_H / logo.height
    logo = logo.resize((max(round(logo.width * k), 1), LOGO_H), Image.LANCZOS)
    w = logo.width + 2 * PAD_X
    out = Image.new("RGB", (w, STRIP_H), bg)
    mask = Image.new("L", logo.size, 0)
    mask.paste(255, (FADE, FADE, logo.width - FADE, logo.height - FADE))
    mask = mask.filter(ImageFilter.GaussianBlur(FADE / 2))
    out.paste(logo, (PAD_X, (STRIP_H - LOGO_H) // 2), mask)
    return out


def main(folder):
    for path in sorted(glob.glob(os.path.join(folder, "*-band.png"))):
        name = os.path.basename(path).replace("-band.png", "-strip.png")
        img = strip(path)
        assert img.getpixel((0, 0)) == Image.open(path).convert("RGB").getpixel((0, 0))
        img.save(os.path.join(folder, name), optimize=True)
        print(f"{name} {img.size}")


if __name__ == "__main__":
    main(sys.argv[1])
