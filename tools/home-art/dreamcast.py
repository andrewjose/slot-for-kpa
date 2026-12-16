#!/usr/bin/env python3
"""Draws the Sega Dreamcast jewel-case mould:
assets/home/dreamcast_{neutral,board,board_battery}.png, _shell.svg, _chip.svg.

Original, generic art (no logo, no swirl, no mark, no photo or product art).
Real Dreamcast games (US/EU and Japan) came in ordinary clear CD jewel cases;
the white Dreamcast spine strip is printed on the cover art itself, and the
libretro "Sega - Dreamcast" Named_Boxart (about 516 x 512, ratio 1.008, 18
Wheeler sample supplied 2026-12-08) already includes it. So the mould is a thin,
white, near-clear jewel-case frame with the cover nearly filling it, like the
Japanese Saturn square case (boxsq in box.py): a 12 px border all round, 14 px
on the left where a subtle hinge ridge sits. Opened, the tray holds the disc,
the core's name on a sticker on it and the title printed above it.
Logical 312 x 308; PNGs at 3x.
THE WELL: WELL below, 286 x 284 = 1.007. If you change it, update
HomeMould::Dreamcast's `art!` label in crates/slot-ui/src/home_art.rs too.
The neutral front is grey (128 = the shell colour exactly) for the Overlay
blend the other moulds use; the shell colour in home_art.rs is near white
([0xe6, 0xe8, 0xea]), so the frame renders white. Run from the repository root:
    python3 tools/home-art/dreamcast.py
"""
from PIL import Image, ImageDraw, ImageFilter
import math, os

W, H, K = 312, 308, 3
WELL = (14, 12, 286, 284)         # x, y, w, h: the cover insert, 1.007 = the libretro Dreamcast box (516x512)
DISC = (156, 160, 80)            # cx, cy, r: the disc in the tray
FOOT = (81, 180, 150, 34)         # the core-name sticker on the disc
TITLE = (91.0, 30.0, 130.0, 30.0)  # the title printed above the disc
OUT = "assets/home"


def rr(draw, box, r, **kw):
    x0, y0, x1, y1 = box
    draw.rounded_rectangle([x0 * K, y0 * K, x1 * K, y1 * K], radius=r * K, **kw)


def neutral():
    im = Image.new("RGBA", (W * K, H * K), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # Case body: grey = the shell colour, thin rounded jewel-case frame.
    rr(d, (0, 0, W - 1, H - 1), 8, fill=(128, 128, 128, 255))
    rr(d, (0, 0, W - 1, H - 1), 8, outline=(176, 176, 176, 255), width=2 * K)
    rr(d, (3, 3, W - 4, H - 4), 6, outline=(104, 104, 104, 255), width=K)
    # A subtle hinge ridge in the 14 px left edge (2 px lines, close to the shell colour).
    for x in (5, 8):
        d.line([x * K, 16 * K, x * K, (H - 17) * K], fill=(112, 112, 112, 255), width=K)
        d.line([(x + 1) * K, 16 * K, (x + 1) * K, (H - 17) * K], fill=(140, 140, 140, 255), width=1)
    # The insert well's rim (the cover covers the well itself).
    x, y, w, h = WELL
    rr(d, (x - 1, y - 1, x + w + 1, y + h + 1), 2, outline=(150, 150, 150, 255), width=K)
    # A soft diagonal gloss across the clear sleeve's frame.
    gloss = Image.new("L", im.size, 0)
    ImageDraw.Draw(gloss).polygon([(0, 0), (130 * K, 0), (30 * K, H * K), (0, H * K)], fill=30)
    gloss = gloss.filter(ImageFilter.GaussianBlur(18 * K))
    alpha = im.split()[3]
    lit = Image.composite(Image.new("RGBA", im.size, (255, 255, 255, 255)), im, gloss)
    lit.putalpha(alpha)
    return lit


def board(battery):
    im = Image.new("RGBA", (W * K, H * K), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # The open tray: black plastic with a round bed for the disc and two
    # clips that hold the booklet lower down.
    rr(d, (0, 0, W - 1, H - 1), 8, fill=(26, 26, 28, 255))
    rr(d, (6, 6, W - 7, H - 7), 10, fill=(34, 34, 37, 255))
    cx, cy, r = DISC
    d.ellipse([(cx - r - 10) * K, (cy - r - 10) * K, (cx + r + 10) * K, (cy + r + 10) * K],
              fill=(30, 30, 33, 255), outline=(48, 48, 52, 255), width=2 * K)
    for x in (96, 216):
        rr(d, (x - 18, 284, x + 18, 294), 4, fill=(44, 44, 48, 255))
    for yy in range(270, 282, 10):
        d.line([30 * K, yy * K, (W - 30) * K, yy * K], fill=(38, 38, 42, 255), width=K)
    # The disc: silver rim, dark data side, hub; a soft shadow under it.
    shadow = Image.new("RGBA", im.size, (0, 0, 0, 0))
    ImageDraw.Draw(shadow).ellipse([(cx - r + 2) * K, (cy - r + 5) * K, (cx + r + 2) * K, (cy + r + 5) * K], fill=(0, 0, 0, 150))
    im = Image.alpha_composite(im, shadow.filter(ImageFilter.GaussianBlur(4 * K)))
    d = ImageDraw.Draw(im)
    def circle(rad, **kw):
        d.ellipse([(cx - rad) * K, (cy - rad) * K, (cx + rad) * K, (cy + rad) * K], **kw)
    circle(r, fill=(196, 198, 202, 255))
    circle(r - 3, fill=(86, 76, 64, 255))
    for rad in range(r - 8, 20, -6):
        circle(rad, outline=(74, 80, 98, 255), width=1)
    circle(18, fill=(160, 164, 172, 255))
    circle(10, fill=(196, 198, 204, 255))
    circle(4, fill=(34, 34, 37, 255))
    d.arc([(cx - r + 10) * K, (cy - r + 10) * K, (cx + r - 10) * K, (cy + r - 10) * K],
          200, 250, fill=(140, 146, 164, 255), width=2 * K)
    # The sticker well the core's name sits on.
    fx, fy, fw, fh = FOOT
    rr(d, (fx, fy, fx + fw, fy + fh), 4, fill=(24, 26, 32, 255), outline=(96, 100, 112, 255), width=K)
    return im


def svg(path, body, w=W, h=H):
    with open(path, "w") as f:
        f.write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}">\n{body}</svg>\n')


def main():
    os.makedirs(OUT, exist_ok=True)
    neutral().save(f"{OUT}/dreamcast_neutral.png", optimize=True)
    board(False).save(f"{OUT}/dreamcast_board.png", optimize=True)
    board(True).save(f"{OUT}/dreamcast_board_battery.png", optimize=True)
    cx, cy, r = DISC
    svg(f"{OUT}/dreamcast_shell.svg",
        f'  <rect x="0" y="0" width="{W}" height="{H}" rx="8" fill="#ff00ff"/>\n'
        f'  <rect x="6" y="6" width="{W-12}" height="{H-12}" rx="6" fill="#800080"/>\n'
        f'  <rect x="4" y="16" width="8" height="{H-33}" fill="#400040"/>\n'
        f'  <circle cx="{cx}" cy="{cy}" r="{r+10}" fill="none" stroke="#400040" stroke-width="2"/>\n')
    fw, fh = FOOT[2], FOOT[3]
    svg(f"{OUT}/dreamcast_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="4" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print("label", WELL, "footprint", FOOT, "title", TITLE)


if __name__ == "__main__":
    main()
