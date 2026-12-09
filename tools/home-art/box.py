#!/usr/bin/env python3
"""Draws the plain game BOX mould (FDS and Nintendo 64 games on the shelf):
assets/home/box_{neutral,board,board_battery}.png, _shell.svg, _chip.svg.

Original art: a cardboard box front 312 x 262 logical (1.19), rounded corners,
a thin darker rim, and the game's box art filling the whole front: the well is
the box minus a 12 px border (288 x 238 = 1.21), so a libretro Named_Boxarts
cover is shown whole (fitted whole into the well; a landscape N64 box leaves a sliver of margin, a
squarish FDS one a little at the sides). No cartridge, disk or disc shell.
Opened, the box shows a dark inner tray with the core's name on a sticker and
the title printed above it. PNGs at 3x; the neutral front is grey (128) for the
Overlay blend the other moulds use. Run from the repository root:
    python3 tools/home-art/box.py
"""
from PIL import Image, ImageDraw, ImageFilter
import os

W, H, K = 312, 262, 3
WELL = (12, 12, 288, 238)          # x, y, w, h: the box art, nearly the whole front
FOOT = (81, 130, 150, 34)          # the core-name sticker
TITLE = (91.0, 50.0, 130.0, 30.0)  # the title printed above it
OUT = "assets/home"


def rr(draw, box, r, **kw):
    x0, y0, x1, y1 = box
    draw.rounded_rectangle([x0 * K, y0 * K, x1 * K, y1 * K], radius=r * K, **kw)


def neutral():
    im = Image.new("RGBA", (W * K, H * K), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    rr(d, (0, 0, W - 1, H - 1), 8, fill=(128, 128, 128, 255))
    rr(d, (0, 0, W - 1, H - 1), 8, outline=(176, 176, 176, 255), width=2 * K)
    rr(d, (3, 3, W - 4, H - 4), 6, outline=(104, 104, 104, 255), width=K)
    x, y, w, h = WELL
    rr(d, (x - 1, y - 1, x + w + 1, y + h + 1), 2, outline=(150, 150, 150, 255), width=K)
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
    rr(d, (0, 0, W - 1, H - 1), 8, fill=(40, 34, 30, 255))
    rr(d, (6, 6, W - 7, H - 7), 6, fill=(52, 45, 40, 255), outline=(70, 62, 55, 255), width=K)
    fx, fy, fw, fh = FOOT
    rr(d, (fx, fy, fx + fw, fy + fh), 4, fill=(24, 26, 32, 255), outline=(96, 100, 112, 255), width=K)
    return im


def svg(path, body, w=W, h=H):
    with open(path, "w") as f:
        f.write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}">\n{body}</svg>\n')


def main():
    os.makedirs(OUT, exist_ok=True)
    neutral().save(f"{OUT}/box_neutral.png", optimize=True)
    board(False).save(f"{OUT}/box_board.png", optimize=True)
    board(True).save(f"{OUT}/box_board_battery.png", optimize=True)
    svg(f"{OUT}/box_shell.svg",
        f'  <rect x="0" y="0" width="{W}" height="{H}" rx="8" fill="#ff00ff"/>\n'
        f'  <rect x="6" y="6" width="{W-12}" height="{H-12}" rx="6" fill="#800080"/>\n')
    fw, fh = FOOT[2], FOOT[3]
    svg(f"{OUT}/box_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="4" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print("label", WELL, "footprint", FOOT, "title", TITLE)


if __name__ == "__main__":
    main()
