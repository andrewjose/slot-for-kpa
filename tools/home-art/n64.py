"""Draws the Nintendo 64 cartridge mould (a grey Game Pak):
assets/home/n64_{neutral,board,board_battery}.png, _shell.svg, _chip.svg.

Original art (no photo, logo or product art), proportioned from a photo of a real
Game Pak: 312 x 236 logical (1.32 wide over tall), a tall centre block with the
label bay flanked by two lower side blocks whose tops sweep down and outward, a
concave fillet where each shoulder meets the centre block, the side blocks' lower
outer corners stepped in, and small notches in the bottom edge. The label bay is a
rounded PORTRAIT rectangle (163 x 189, 0.862), as on the real cart (the photographed
label was 528 x 610). Opened: the board with the edge connector along the bottom,
the title chip above and the two big-chip footprints the cores' names sit on.
PNGs at 3x. The neutral front is grey (128 = the shell colour exactly) for the
Overlay blend the other moulds use. Run from the repository root:
    python3 tools/home-art/n64.py
"""
import math
import os
import sys
from PIL import Image, ImageDraw
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import shape

W, H, K = 312, 236, 3
WELL = (75, 28, 163, 189)          # x, y, w, h: the label bay (0.862, portrait like a real N64 label)
FOOT_L = (36.0, 76.0, 110.0, 56.0)
FOOT_R = (166.0, 76.0, 110.0, 56.0)
TITLE = (91.0, 30.0, 130.0, 30.0)  # the title printed on the title chip
SIDE = 56                          # width of each side block
OUT = "assets/home"


def rr(draw, box, r, **kw):
    draw.rounded_rectangle([v * K for v in box], radius=r * K, **kw)


def paint(d, s):
    def P(pts):
        return [(x * s, y * s) for x, y in pts]
    def arc(cx, cy, r, a0, a1, n=24):
        return [(cx + r * math.cos(math.radians(a0 + (a1 - a0) * i / n)),
                 cy + r * math.sin(math.radians(a0 + (a1 - a0) * i / n))) for i in range(n + 1)]
    # The centre block: tall, rounded top corners, bottom 6 up from the base.
    d.rounded_rectangle([(SIDE - 2) * s, 2 * s, (W - SIDE + 1) * s, (H - 7) * s], radius=9 * s, fill=255)
    # Left side block: the top sweeps in from the outer corner and meets the
    # centre block through a concave fillet.
    left = (arc(30, 54, 28, 180, 270) + [(SIDE - 14, 26)] + arc(SIDE - 14, 14, 12, 90, 0, 12)
            + [(SIDE + 4, 14), (SIDE + 4, H - 1), (12, H - 1), (12, 196), (0, 184)])
    d.polygon(P(left), fill=255)
    d.polygon(P([(W - x, y) for x, y in left]), fill=255)
    # Bottom notches in the centre block's lower corners.
    for nx in (SIDE + 6, W - SIDE - 16):
        d.rectangle([nx * s, (H - 13) * s, (nx + 10) * s, H * s], fill=0)


def silhouette():
    return shape.mask(W, H, K, paint)


def neutral():
    im = shape.shell(silhouette(), K)
    d = ImageDraw.Draw(im)
    # The seams between the centre block and the side blocks.
    for sx in (SIDE + 2, W - SIDE - 3):
        d.line([sx * K, 24 * K, sx * K, (H - 14) * K], fill=(96, 96, 96, 255), width=2 * K)
        d.line([(sx + (1 if sx < W / 2 else -1) * 2) * K, 24 * K,
                (sx + (1 if sx < W / 2 else -1) * 2) * K, (H - 14) * K], fill=(160, 160, 160, 255), width=1)
    # The label bay's rim; the label covers the bay itself.
    x, y, w, h = WELL
    rr(d, (x - 3, y - 3, x + w + 3, y + h + 3), 9, fill=(100, 100, 100, 255), outline=(152, 152, 152, 255), width=K)
    rr(d, (x, y, x + w, y + h), 7, fill=(128, 128, 128, 255))
    # The side blocks' lower step lines.
    for sx0, sx1 in ((14, 40), (W - 40, W - 14)):
        d.line([sx0 * K, (H - 24) * K, sx1 * K, (H - 24) * K], fill=(100, 100, 100, 255), width=K)
    return shape.gloss(im, K, [(0, 0), (110, 0), (20, H), (0, H)], 16, 26)


def board(battery):
    m = silhouette()
    im = Image.new("RGBA", m.size, (26, 26, 28, 255))
    d = ImageDraw.Draw(im)
    rr(d, (SIDE + 2, 10, W - SIDE - 2, H - 12), 5, fill=(34, 34, 37, 255))
    rr(d, (14, 40, W - 14, H - 30), 4, fill=(22, 84, 52, 255), outline=(40, 120, 80, 255), width=K)
    for yy in range(70, 190, 9):
        d.line([24 * K, yy * K, (W - 24) * K, yy * K], fill=(30, 100, 64, 255), width=1)
    # Gold edge connector fingers along the bottom.
    d.rectangle([(SIDE + 10) * K, (H - 30) * K, (W - SIDE - 10) * K, (H - 14) * K], fill=(24, 24, 26, 255))
    for fx in range(SIDE + 14, W - SIDE - 20, 7):
        d.rectangle([fx * K, (H - 28) * K, (fx + 4) * K, (H - 16) * K], fill=(196, 160, 70, 255))
    for fx, fy, fw, fh in (FOOT_L, FOOT_R):
        rr(d, (fx, fy, fx + fw, fy + fh), 3, fill=(18, 20, 24, 255), outline=(70, 74, 84, 255), width=K)
    tx, ty, tw, th = TITLE
    rr(d, (tx, ty, tx + tw, ty + th), 3, fill=(18, 20, 24, 255), outline=(70, 74, 84, 255), width=K)
    for px_ in (30, 52, 74, 238, 260, 282):
        rr(d, (px_, 150, px_ + 10, 162), 2, fill=(60, 60, 66, 255), outline=(100, 100, 108, 255), width=1)
    if battery:
        rr(d, (226, 168, 280, 194), 4, fill=(170, 170, 176, 255), outline=(220, 220, 224, 255), width=K)
        d.ellipse([240 * K, 170 * K, 264 * K, 192 * K], fill=(190, 190, 196, 255), outline=(120, 120, 128, 255), width=K)
    im.putalpha(m)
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
        f'  <rect x="0" y="22" width="{W}" height="{H-22}" rx="14" fill="#ff00ff"/>\n'
        f'  <rect x="{SIDE-2}" y="2" width="{W-2*SIDE+3}" height="{H-8}" rx="9" fill="#ff00ff"/>\n'
        f'  <rect x="{SIDE+2}" y="10" width="{W-2*SIDE-4}" height="{H-22}" rx="5" fill="#800080"/>\n'
        f'  <rect x="{SIDE+6}" y="14" width="{W-2*SIDE-12}" height="{H-44}" rx="4" fill="none" stroke="#400040" stroke-width="2"/>\n')
    fw, fh = FOOT_L[2], FOOT_L[3]
    svg(f"{OUT}/n64_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="3" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print("label", WELL, "footprints", FOOT_L, FOOT_R, "title", TITLE)


if __name__ == "__main__":
    main()
