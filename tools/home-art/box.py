#!/usr/bin/env python3
"""Draws the plain game BOX moulds (Nintendo 64, FDS and Saturn games):
assets/home/box_* (N64 US/EU, landscape), boxfds_* (FDS, near-square),
boxjp_* (N64 Japan, portrait) and boxsq_* (Saturn Japan, square):
{neutral,board,board_battery}.png, _shell.svg, _chip.svg.

Original art (3.0.14: one box per system, each the shape of its own libretro
Named_Boxarts covers, measured by sampling the libretro-thumbnails repos):
  box     N64: covers are 512 x 357..374 (1.37-1.43, median 1.43). Box 312 x 230,
          well 288 x 206 = 1.398 (12 px border), so a cover is shown whole with a
          2-3% squeeze at most.
  boxfds  FDS: covers are 512 x 495..577 (0.89-1.03, median 0.98). Box 312 x 319,
          well 288 x 295 = 0.976.
Rounded corners, a thin darker rim, the box art filling the whole front. No
cartridge, disk or disc shell.
Opened, the box shows a dark inner tray with the core's name on a sticker and
the title printed above it. PNGs at 3x; the neutral front is grey (128) for the
Overlay blend the other moulds use. Run from the repository root:
    python3 tools/home-art/box.py
"""
from PIL import Image, ImageDraw, ImageFilter
import os

K = 3
OUT = "assets/home"
# name: (W, H, WELL x,y,w,h: the box art, nearly the whole front; FOOT: the core-name sticker;
#        TITLE: the title printed above it)
VARIANTS = {
    "box":    (312, 230, (12, 12, 288, 206), (81, 98, 150, 34), (91.0, 38.0, 130.0, 30.0)),
    "boxfds": (312, 319, (12, 12, 288, 295), (81, 160, 150, 34), (91.0, 60.0, 130.0, 30.0)),
    # 3.0.16: Japanese covers (measured 2026-12-11 on libretro art): N64 Japan 512 x 712 (0.719),
    # Saturn Japan 512 x 512 (1.0). Portrait box 312 x 425, well 288 x 401 = 0.718; square box 312 x 312, well 288 x 288.
    "boxjp":  (312, 425, (12, 12, 288, 401), (81, 215, 150, 34), (91.0, 80.0, 130.0, 30.0)),
    "boxsq":  (312, 312, (12, 12, 288, 288), (81, 156, 150, 34), (91.0, 60.0, 130.0, 30.0)),
}
W = H = WELL = FOOT = TITLE = None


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


def svg(path, body, w, h):
    # w and h are passed explicitly: a w=W default was bound at import time,
    # when W and H were still None, so shells were written as viewBox="0 0 None None".
    with open(path, "w") as f:
        f.write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}">\n{body}</svg>\n')


def main():
    os.makedirs(OUT, exist_ok=True)
    for name in VARIANTS:
        make(name)


def make(name):
    global W, H, WELL, FOOT, TITLE
    W, H, WELL, FOOT, TITLE = VARIANTS[name]
    neutral().save(f"{OUT}/{name}_neutral.png", optimize=True)
    board(False).save(f"{OUT}/{name}_board.png", optimize=True)
    board(True).save(f"{OUT}/{name}_board_battery.png", optimize=True)
    svg(f"{OUT}/{name}_shell.svg",
        f'  <rect x="0" y="0" width="{W}" height="{H}" rx="8" fill="#ff00ff"/>\n'
        f'  <rect x="6" y="6" width="{W-12}" height="{H-12}" rx="6" fill="#800080"/>\n',
        W, H)
    fw, fh = FOOT[2], FOOT[3]
    svg(f"{OUT}/{name}_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="4" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print(name, "label", WELL, "footprint", FOOT, "title", TITLE)


if __name__ == "__main__":
    main()
