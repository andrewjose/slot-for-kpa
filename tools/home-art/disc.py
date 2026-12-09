#!/usr/bin/env python3
"""Draws the bare optical-disc mould used for disc systems when a game has
printed disc art: assets/home/disc_{neutral,board,board_battery}.png, _shell.svg,
_chip.svg.

Original art (no photo or product art). A 120 mm disc, 312 x 312 logical px: a
silver rim, a hub hole (15 mm = 0.125 of the radius, transparent), a clear
stacking ring around it (to 34 mm / 0.283 of the radius, drawn at half opacity
so the shelf shows through it as it does through a real disc) and a soft sheen.
The label well is the whole printed face inside the rim (300 x 300); the app cuts
a disc scan to that circle and the hub hole (cart.rs, disc_face_mask), so any
square-ish scan fits. The neutral front is grey (128 = the shell colour exactly)
for the Overlay blend the other moulds use. Opened, the board is the data side:
a dark mirror with the concentric tracks, the core's name on a sticker and the
title printed above it. PNGs at 3x. Run from the repository root:
    python3 tools/home-art/disc.py
"""
from PIL import Image, ImageDraw, ImageFilter, ImageChops
import math, os, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import shape

W, H, K = 312, 312, 3
CX, CY = W / 2, H / 2
R = 154.0                          # outer radius (2 px margin)
HOLE = 0.125 * R                   # hub hole, 15 mm of a 120 mm disc
RING = 0.283 * R                   # clear stacking ring, 34 mm
RIM = 6                            # silver rim outside the printed face
WELL = (RIM, RIM, W - 2 * RIM, H - 2 * RIM)   # x, y, w, h: the printed face
FOOT = (81, 206, 150, 34)          # the core-name sticker on the data side
TITLE = (91.0, 76.0, 130.0, 30.0)  # the title printed above the sticker
COLOUR = (196, 200, 208)           # the plain shell's colour: silver
OUT = "assets/home"


def circle(d, s, r, cx=CX, cy=CY, **kw):
    d.ellipse([(cx - r) * s, (cy - r) * s, (cx + r) * s, (cy + r) * s], **kw)


def outer_mask():
    """The disc's silhouette: outer circle, hub hole cut out; the clear ring at half alpha."""
    def paint(d, s):
        circle(d, s, R, fill=255)
        circle(d, s, RING, fill=128)
        circle(d, s, HOLE, fill=0)
    return shape.mask(W, H, K, paint)


def neutral():
    m = outer_mask()
    im = shape.shell(m, K)               # grey shell, light rim, dark inner line (alpha = m)
    d = ImageDraw.Draw(im)
    # Faint track rings across the face and edges for the stacking ring and the hole.
    for rad in range(int(RING) + 8, int(R) - RIM, 9):
        circle(d, K, rad, outline=(122, 122, 122, 255), width=1)
    circle(d, K, RING, outline=(170, 170, 170, 255), width=K)
    circle(d, K, RING - 2, outline=(104, 104, 104, 255), width=1)
    circle(d, K, HOLE + 1.5, outline=(176, 176, 176, 255), width=K)
    # Two soft sheen wedges, as light on a real disc.
    sheen = Image.new("L", im.size, 0)
    g = ImageDraw.Draw(sheen)
    for a0, a1, s in ((200, 238, 70), (20, 58, 70)):
        g.pieslice([(CX - R) * K, (CY - R) * K, (CX + R) * K, (CY + R) * K], a0, a1, fill=s)
    sheen = sheen.filter(ImageFilter.GaussianBlur(6 * K))
    alpha = im.split()[3]
    lit = Image.composite(Image.new("RGBA", im.size, (255, 255, 255, 255)), im, sheen)
    lit.putalpha(alpha)
    return lit


def board(battery):
    # Data side: nothing in the corners, so the app's silhouette is the same circle.
    m = outer_mask()
    im = Image.new("RGBA", m.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    circle(d, K, R, fill=(176, 180, 190, 255))
    circle(d, K, R - 3, fill=(52, 58, 74, 255))
    for rad in range(int(R) - 8, int(RING) + 4, -6):
        circle(d, K, rad, outline=(70, 76, 96, 255), width=1)
    circle(d, K, RING, fill=(150, 154, 164, 255))
    circle(d, K, RING - 3, fill=(188, 190, 196, 255))
    # A coloured sheen across the data side.
    rainbow = Image.new("RGBA", im.size, (0, 0, 0, 0))
    g = ImageDraw.Draw(rainbow)
    for a0, a1, c in ((300, 330, (110, 90, 200, 70)), (330, 360, (70, 170, 190, 70)),
                      (120, 150, (110, 90, 200, 70)), (150, 180, (70, 170, 190, 70))):
        g.pieslice([(CX - R + 6) * K, (CY - R + 6) * K, (CX + R - 6) * K, (CY + R - 6) * K], a0, a1, fill=c)
    rainbow = rainbow.filter(ImageFilter.GaussianBlur(5 * K))
    im = Image.alpha_composite(im, rainbow)
    d = ImageDraw.Draw(im)
    fx, fy, fw, fh = FOOT
    d.rounded_rectangle([fx * K, fy * K, (fx + fw) * K, (fy + fh) * K], radius=4 * K,
                        fill=(24, 26, 32, 255), outline=(96, 100, 112, 255), width=K)
    im.putalpha(ImageChops.multiply(im.split()[3], m))
    return im


def svg(path, body, w=W, h=H):
    with open(path, "w") as f:
        f.write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}">\n{body}</svg>\n')


def main():
    os.makedirs(OUT, exist_ok=True)
    neutral().save(f"{OUT}/disc_neutral.png", optimize=True)
    board(False).save(f"{OUT}/disc_board.png", optimize=True)
    board(True).save(f"{OUT}/disc_board_battery.png", optimize=True)
    svg(f"{OUT}/disc_shell.svg",
        f'  <circle cx="{CX}" cy="{CY}" r="{R}" fill="#ff00ff"/>\n'
        f'  <circle cx="{CX}" cy="{CY}" r="{RING}" fill="#800080"/>\n'
        f'  <circle cx="{CX}" cy="{CY}" r="{HOLE}" fill="#400040"/>\n')
    fw, fh = FOOT[2], FOOT[3]
    svg(f"{OUT}/disc_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="4" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print("label", WELL, "footprint", FOOT, "title", TITLE, "hole r", HOLE, "ring r", RING)


if __name__ == "__main__":
    main()
