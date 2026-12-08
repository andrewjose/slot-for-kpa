#!/usr/bin/env python3
"""Draws the Sega Saturn jewel-case mould:
assets/home/saturn_{neutral,board,board_battery}.png, _shell.svg, _chip.svg.

Original, generic art (no logo, mark, photo or product art): a TALL case
with square corners and a heavy hinge on the left, the game's front cover
in the insert well. The libretro "Sega - Saturn" Named_Boxart is 512 x 864
(ratio 0.5926) and already includes its own left spine strip, so the well
has that ratio and shows the whole picture (sample supplied 2026-12-08).
Opened, the tray holds the disc, the core's name on a sticker on it and the
title printed above it. Logical 312 x 468; PNGs at 3x.
THE WELL: WELL below, 240 x 405 = 0.5926. If you change it, update
HomeMould::Saturn's `art!` label in crates/slot-ui/src/home_art.rs too.
The neutral front is grey (128 = the shell colour exactly) for the Overlay
blend the other moulds use. Run from the repository root:
    python3 tools/home-art/saturn.py
"""
from PIL import Image, ImageDraw, ImageFilter
import math, os

W, H, K = 312, 468, 3
WELL = (36, 24, 240, 405)         # x, y, w, h: the cover insert, 0.5926 = the libretro Saturn box (512x864)
DISC = (156, 250, 104)            # cx, cy, r: the disc in the tray
FOOT = (81, 286, 150, 34)         # the core-name sticker on the disc
TITLE = (91.0, 60.0, 130.0, 30.0)  # the title printed above the disc
OUT = "assets/home"


def rr(draw, box, r, **kw):
    x0, y0, x1, y1 = box
    draw.rounded_rectangle([x0 * K, y0 * K, x1 * K, y1 * K], radius=r * K, **kw)


def neutral():
    im = Image.new("RGBA", (W * K, H * K), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # Case body: grey = the shell colour, rounded like the real case.
    rr(d, (0, 0, W - 1, H - 1), 6, fill=(128, 128, 128, 255))
    rr(d, (0, 0, W - 1, H - 1), 6, outline=(176, 176, 176, 255), width=2 * K)
    rr(d, (3, 3, W - 4, H - 4), 5, outline=(104, 104, 104, 255), width=K)
    # The hinge on the left: a darker spine with ridges.
    d.rectangle([3 * K, 8 * K, 28 * K, (H - 9) * K], fill=(92, 92, 92, 255))
    for x in range(6, 27, 3):
        d.line([x * K, 12 * K, x * K, (H - 13) * K], fill=(80, 80, 80, 255), width=K)
        d.line([(x + 1) * K, 12 * K, (x + 1) * K, (H - 13) * K], fill=(110, 110, 110, 255), width=1)
    for y0 in (14, H // 2 - 22, H - 58):
        rr(d, (4, y0, 27, y0 + 44), 3, fill=(136, 136, 136, 255), outline=(84, 84, 84, 255), width=K)
    d.line([30 * K, 6 * K, 30 * K, (H - 7) * K], fill=(160, 160, 160, 255), width=K)
    # The latch on the right edge, half-way down.
    rr(d, (W - 8, H // 2 - 26, W - 2, H // 2 + 26), 3, fill=(110, 110, 110, 255), outline=(150, 150, 150, 255), width=K)
    # The insert well's rim (the cover covers the well itself).
    x, y, w, h = WELL
    rr(d, (x - 2, y - 2, x + w + 2, y + h + 2), 2, outline=(150, 150, 150, 255), width=K)
    # A soft diagonal gloss across the clear sleeve's frame.
    gloss = Image.new("L", im.size, 0)
    ImageDraw.Draw(gloss).polygon([(0, 0), (130 * K, 0), (30 * K, H * K), (0, H * K)], fill=36)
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
    rr(d, (0, 0, W - 1, H - 1), 6, fill=(26, 26, 28, 255))
    rr(d, (6, 6, W - 7, H - 7), 13, fill=(34, 34, 37, 255))
    cx, cy, r = DISC
    d.ellipse([(cx - r - 10) * K, (cy - r - 10) * K, (cx + r + 10) * K, (cy + r + 10) * K],
              fill=(30, 30, 33, 255), outline=(48, 48, 52, 255), width=2 * K)
    for x in (96, 216):
        rr(d, (x - 18, 420, x + 18, 434), 4, fill=(44, 44, 48, 255))
    for yy in range(386, 414, 10):
        d.line([30 * K, yy * K, (W - 30) * K, yy * K], fill=(38, 38, 42, 255), width=K)
    # The disc: silver rim, dark data side, hub; a soft shadow under it.
    shadow = Image.new("RGBA", im.size, (0, 0, 0, 0))
    ImageDraw.Draw(shadow).ellipse([(cx - r + 2) * K, (cy - r + 5) * K, (cx + r + 2) * K, (cy + r + 5) * K], fill=(0, 0, 0, 150))
    im = Image.alpha_composite(im, shadow.filter(ImageFilter.GaussianBlur(4 * K)))
    d = ImageDraw.Draw(im)
    def circle(rad, **kw):
        d.ellipse([(cx - rad) * K, (cy - rad) * K, (cx + rad) * K, (cy + rad) * K], **kw)
    circle(r, fill=(176, 180, 190, 255))
    circle(r - 3, fill=(64, 70, 86, 255))
    for rad in range(r - 8, 24, -6):
        circle(rad, outline=(74, 80, 98, 255), width=1)
    circle(22, fill=(160, 164, 172, 255))
    circle(12, fill=(196, 198, 204, 255))
    circle(5, fill=(34, 34, 37, 255))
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
    neutral().save(f"{OUT}/saturn_neutral.png", optimize=True)
    board(False).save(f"{OUT}/saturn_board.png", optimize=True)
    board(True).save(f"{OUT}/saturn_board_battery.png", optimize=True)
    cx, cy, r = DISC
    svg(f"{OUT}/saturn_shell.svg",
        f'  <rect x="0" y="0" width="{W}" height="{H}" rx="6" fill="#ff00ff"/>\n'
        f'  <rect x="6" y="6" width="{W-12}" height="{H-12}" rx="5" fill="#800080"/>\n'
        f'  <rect x="3" y="8" width="25" height="{H-17}" fill="#400040"/>\n'
        f'  <circle cx="{cx}" cy="{cy}" r="{r+10}" fill="none" stroke="#400040" stroke-width="2"/>\n')
    fw, fh = FOOT[2], FOOT[3]
    svg(f"{OUT}/saturn_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="4" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print("label", WELL, "footprint", FOOT, "title", TITLE)


if __name__ == "__main__":
    main()
