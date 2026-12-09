#!/usr/bin/env python3
"""SUPERSEDED in 3.0.13: the shelf now uses upstream slot.'s own Neo Geo AES cart (assets/home/neogeo_*,
from Siham's kit and previews), which this script no longer draws. Kept for reference only: running
it would overwrite those assets with the old drawing.

Draws the (old) Neo Geo AES cartridge mould:
assets/home/neogeo_{neutral,board,board_battery}.png, _shell.svg, _chip.svg.

Original art (no photo, logo or product art), proportioned from a photo of a real
AES cart: a wide, low black shell, 1.39 wide over tall (312 x 224 logical), with a
SMALL landscape label (about half the width, 1.9:1) near the top and right of centre,
a stepped top lip, a block of horizontal ribs low on the face split by a vertical
divider, and the cart's PCB edge exposed in a narrower strip along the bottom.
Opened: the board with the gold edge connector in that strip, the title chip above
and the two big-chip footprints the cores' names sit on. PNGs at 3x.
The label well is 164 x 86 (1.907): a cover is fitted inside it, so it no longer
fills the face. The neutral front is grey (128 = the shell colour exactly) for the
Overlay blend the other moulds use. Run from the repository root:
    python3 tools/home-art/neogeo.py
"""
import os
import sys
from PIL import Image, ImageDraw
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import shape

W, H, K = 312, 224, 3
WELL = (84, 18, 164, 86)           # x, y, w, h: the label well (1.907, a real AES label)
FOOT_L = (36.0, 70.0, 110.0, 56.0)  # the two big-chip footprints
FOOT_R = (166.0, 70.0, 110.0, 56.0)
TITLE = (91.0, 24.0, 130.0, 30.0)  # the title printed on the title chip
BODY_B = 206                       # the body's bottom; below it the PCB-edge strip
OUT = "assets/home"


def rr(draw, box, r, **kw):
    draw.rounded_rectangle([v * K for v in box], radius=r * K, **kw)


def paint(d, s):
    d.rounded_rectangle([0, 0, W * s - 1, BODY_B * s], radius=6 * s, fill=255)
    d.rounded_rectangle([10 * s, (BODY_B - 8) * s, (W - 10) * s, H * s - 1], radius=2 * s, fill=255)


def silhouette():
    return shape.mask(W, H, K, paint)


def neutral():
    im = shape.shell(silhouette(), K)
    d = ImageDraw.Draw(im)
    # The stepped top lip: a raised band across the top, a line under it.
    d.line([8 * K, 11 * K, (W - 8) * K, 11 * K], fill=(100, 100, 100, 255), width=K)
    d.line([8 * K, 12 * K + 1, (W - 8) * K, 12 * K + 1], fill=(150, 150, 150, 255), width=1)
    # Vertical grooves down both sides.
    for gx in (9, W - 10):
        d.line([gx * K, 16 * K, gx * K, 192 * K], fill=(100, 100, 100, 255), width=K)
        d.line([(gx + 1) * K, 16 * K, (gx + 1) * K, 192 * K], fill=(150, 150, 150, 255), width=1)
    # The label well's rim; the label covers the well itself.
    x, y, w, h = WELL
    rr(d, (x - 4, y - 4, x + w + 4, y + h + 4), 3, fill=(98, 98, 98, 255), outline=(150, 150, 150, 255), width=K)
    rr(d, (x, y, x + w, y + h), 1.5, fill=(128, 128, 128, 255))
    # The rib block: six horizontal ridges, each a dark groove over a light edge,
    # split by one vertical divider.
    for i in range(6):
        ry = 140 + i * 10
        d.line([14 * K, ry * K, (W - 14) * K, ry * K], fill=(92, 92, 92, 255), width=2 * K)
        d.line([14 * K, (ry + 2) * K, (W - 14) * K, (ry + 2) * K], fill=(160, 160, 160, 255), width=1)
    d.line([156 * K, 134 * K, 156 * K, 198 * K], fill=(88, 88, 88, 255), width=2 * K)
    # The PCB edge in the narrower strip at the bottom: a dark bed, light contact teeth.
    d.rectangle([12 * K, (BODY_B + 2) * K, (W - 12) * K, (H - 3) * K], fill=(96, 96, 96, 255))
    for fx in range(15, W - 17, 7):
        d.rectangle([fx * K, (BODY_B + 4) * K, (fx + 4) * K, (H - 5) * K], fill=(168, 168, 168, 255))
    return shape.gloss(im, K, [(0, 0), (110, 0), (20, H), (0, H)], 16, 24)


def board(battery):
    m = silhouette()
    im = Image.new("RGBA", m.size, (26, 26, 28, 255))
    d = ImageDraw.Draw(im)
    rr(d, (6, 6, W - 7, BODY_B - 6), 4, fill=(34, 34, 37, 255))
    rr(d, (10, 9, W - 11, BODY_B + 8), 4, fill=(22, 84, 52, 255), outline=(40, 120, 80, 255), width=K)
    for yy in range(66, 200, 9):
        d.line([20 * K, yy * K, (W - 20) * K, yy * K], fill=(30, 100, 64, 255), width=1)
    # Gold edge connector fingers along the bottom strip.
    d.rectangle([12 * K, (BODY_B + 2) * K, (W - 12) * K, (H - 3) * K], fill=(24, 24, 26, 255))
    for fx in range(15, W - 17, 7):
        d.rectangle([fx * K, (BODY_B + 4) * K, (fx + 4) * K, (H - 5) * K], fill=(196, 160, 70, 255))
    for fx, fy, fw, fh in (FOOT_L, FOOT_R):
        rr(d, (fx, fy, fx + fw, fy + fh), 3, fill=(18, 20, 24, 255), outline=(70, 74, 84, 255), width=K)
    tx, ty, tw, th = TITLE
    rr(d, (tx, ty, tx + tw, ty + th), 3, fill=(18, 20, 24, 255), outline=(70, 74, 84, 255), width=K)
    for px_ in (30, 52, 74, 238, 260, 282):
        rr(d, (px_, 140, px_ + 10, 152), 2, fill=(60, 60, 66, 255), outline=(100, 100, 108, 255), width=1)
    if battery:
        rr(d, (226, 160, 280, 190), 4, fill=(170, 170, 176, 255), outline=(220, 220, 224, 255), width=K)
        d.ellipse([240 * K, 163 * K, 266 * K, 187 * K], fill=(190, 190, 196, 255), outline=(120, 120, 128, 255), width=K)
    im.putalpha(m)
    return im


def svg(path, body, w=W, h=H):
    with open(path, "w") as f:
        f.write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}">\n{body}</svg>\n')


def main():
    os.makedirs(OUT, exist_ok=True)
    neutral().save(f"{OUT}/neogeo_neutral.png", optimize=True)
    board(False).save(f"{OUT}/neogeo_board.png", optimize=True)
    board(True).save(f"{OUT}/neogeo_board_battery.png", optimize=True)
    svg(f"{OUT}/neogeo_shell.svg",
        f'  <rect x="0" y="0" width="{W}" height="{BODY_B}" rx="6" fill="#ff00ff"/>\n'
        f'  <rect x="10" y="{BODY_B-8}" width="{W-20}" height="{H-BODY_B+8}" rx="2" fill="#ff00ff"/>\n'
        f'  <rect x="6" y="6" width="{W-12}" height="{BODY_B-12}" rx="4" fill="#800080"/>\n'
        f'  <rect x="10" y="9" width="{W-21}" height="{BODY_B-1}" rx="4" fill="none" stroke="#400040" stroke-width="2"/>\n')
    fw, fh = FOOT_L[2], FOOT_L[3]
    svg(f"{OUT}/neogeo_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="3" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print("size", W, H, "label", WELL, "footprints", FOOT_L, FOOT_R, "title", TITLE)


if __name__ == "__main__":
    main()
