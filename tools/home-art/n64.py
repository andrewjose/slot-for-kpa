#!/usr/bin/env python3
"""Draws the Nintendo 64 cartridge mould (a grey Game Pak):
assets/home/n64_{neutral,board,board_battery}.png, _shell.svg, _chip.svg.

Original art (no photo, logo or product art): a wide cartridge with stepped
top shoulders, a landscape label well, a ribbed grip along the bottom;
opened, the board with the edge connector along the bottom, the title chip
above and the two big-chip footprints the cores' names sit on.
Logical 312 x 288; PNGs at 3x.

THE LABEL WELL SHAPE IS A GUESS: the libretro Named_Boxarts of "Nintendo -
Nintendo 64" could not be fetched when this was drawn (no sample). The well is
landscape, 4:3 (1.33 wide over tall), the shape of an N64 box front; change
WELL below once a real thumbnail's ratio is known, then rerun and update
HomeMould::N64's `art!` label in crates/slot-ui/src/home_art.rs to match.
The neutral front is grey (128 = the shell colour exactly) for the Overlay
blend the other moulds use. Run from the repository root:
    python3 tools/home-art/n64.py
"""
from PIL import Image, ImageDraw, ImageFilter
import os

W, H, K = 312, 288, 3
WELL = (36, 34, 240, 180)          # x, y, w, h: the label well. GUESS: landscape 4:3 (see above)
CHIP = (101, 112, 110, 56)         # one big-chip footprint size (w, h at 2 places below)
FOOT_L = (36.0, 108.0, 110.0, 56.0)
FOOT_R = (166.0, 108.0, 110.0, 56.0)
TITLE = (91.0, 52.0, 130.0, 30.0)  # the title printed on the title chip
OUT = "assets/home"


def rr(draw, box, r, **kw):
    draw.rounded_rectangle([v * K for v in box], radius=r * K, **kw)


def neutral():
    im = Image.new("RGBA", (W * K, H * K), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    rr(d, (0, 0, W - 1, H - 1), 10, fill=(128, 128, 128, 255))
    rr(d, (0, 0, W - 1, H - 1), 10, outline=(176, 176, 176, 255), width=2 * K)
    # Stepped top shoulders: two raised steps flanking the label.
    for sx in (8, W - 56):
        rr(d, (sx, 8, sx + 48, 24), 3, fill=(116, 116, 116, 255), outline=(160, 160, 160, 255), width=1)
    rr(d, (3, 3, W - 4, H - 4), 8, outline=(104, 104, 104, 255), width=K)
    # The label well's rim; the label covers the well itself.
    x, y, w, h = WELL
    rr(d, (x - 4, y - 4, x + w + 4, y + h + 4), 5, fill=(96, 96, 96, 255), outline=(150, 150, 150, 255), width=K)
    rr(d, (x, y, x + w, y + h), 3, fill=(128, 128, 128, 255))
    # A ribbed grip below the label: ten raised ribs.
    gy = y + h + 14
    for i in range(10):
        rx = 40 + i * 25
        rr(d, (rx, gy, rx + 14, H - 16), 3, fill=(112, 112, 112, 255), outline=(158, 158, 158, 255), width=1)
    # The corner screws.
    for cx, cy in ((12, 12), (W - 13, 12), (12, H - 13), (W - 13, H - 13)):
        d.ellipse([(cx - 4) * K, (cy - 4) * K, (cx + 4) * K, (cy + 4) * K], fill=(100, 100, 100, 255), outline=(150, 150, 150, 255), width=1)
        d.line([(cx - 3) * K, cy * K, (cx + 3) * K, cy * K], fill=(84, 84, 84, 255), width=K)
    # A soft diagonal gloss.
    gloss = Image.new("L", im.size, 0)
    ImageDraw.Draw(gloss).polygon([(0, 0), (110 * K, 0), (20 * K, H * K), (0, H * K)], fill=30)
    gloss = gloss.filter(ImageFilter.GaussianBlur(16 * K))
    alpha = im.split()[3]
    lit = Image.composite(Image.new("RGBA", im.size, (255, 255, 255, 255)), im, gloss)
    lit.putalpha(alpha)
    return lit


def board(battery):
    im = Image.new("RGBA", (W * K, H * K), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # The open shell's floor, then the board with the edge connector.
    rr(d, (0, 0, W - 1, H - 1), 10, fill=(26, 26, 28, 255))
    rr(d, (6, 6, W - 7, H - 7), 8, fill=(34, 34, 37, 255))
    rr(d, (14, 12, W - 15, H - 30), 5, fill=(22, 84, 52, 255), outline=(40, 120, 80, 255), width=K)
    # Traces.
    for yy in range(70, 240, 9):
        d.line([24 * K, yy * K, (W - 24) * K, yy * K], fill=(30, 100, 64, 255), width=1)
    # Gold edge connector fingers along the bottom.
    d.rectangle([14 * K, (H - 30) * K, (W - 15) * K, (H - 12) * K], fill=(24, 24, 26, 255))
    for fx in range(20, W - 22, 8):
        d.rectangle([fx * K, (H - 28) * K, (fx + 5) * K, (H - 14) * K], fill=(196, 160, 70, 255))
    # Footprints for the two big chips and the title chip's outline.
    for fx, fy, fw, fh in (FOOT_L, FOOT_R):
        rr(d, (fx, fy, fx + fw, fy + fh), 3, fill=(18, 20, 24, 255), outline=(70, 74, 84, 255), width=K)
    tx, ty, tw, th = TITLE
    rr(d, (tx, ty, tx + tw, ty + th), 3, fill=(18, 20, 24, 255), outline=(70, 74, 84, 255), width=K)
    # Small support parts.
    for px_ in (30, 52, 74, 238, 260, 282):
        rr(d, (px_, 190, px_ + 10, 202), 2, fill=(60, 60, 66, 255), outline=(100, 100, 108, 255), width=1)
    if battery:
        rr(d, (232, 76, 282, 100), 4, fill=(170, 170, 176, 255), outline=(220, 220, 224, 255), width=K)
        d.ellipse([250 * K, 78 * K, 270 * K, 98 * K], fill=(190, 190, 196, 255), outline=(120, 120, 128, 255), width=K)
    return im


def svg(path, body, w=W, h=H):
    with open(path, "w") as f:
        f.write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}">\n{body}</svg>\n')


def main():
    os.makedirs(OUT, exist_ok=True)
    neutral().save(f"{OUT}/n64_neutral.png", optimize=True)
    board(False).save(f"{OUT}/n64_board.png", optimize=True)
    board(True).save(f"{OUT}/n64_board_battery.png", optimize=True)
    svg(f"{OUT}/n64_shell.svg",
        f'  <rect x="0" y="0" width="{W}" height="{H}" rx="10" fill="#ff00ff"/>\n'
        f'  <rect x="6" y="6" width="{W-12}" height="{H-12}" rx="8" fill="#800080"/>\n'
        f'  <rect x="14" y="12" width="{W-29}" height="{H-42}" rx="5" fill="none" stroke="#400040" stroke-width="2"/>\n')
    fw, fh = FOOT_L[2], FOOT_L[3]
    svg(f"{OUT}/n64_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="3" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print("label", WELL, "footprints", FOOT_L, FOOT_R, "title", TITLE)


if __name__ == "__main__":
    main()
