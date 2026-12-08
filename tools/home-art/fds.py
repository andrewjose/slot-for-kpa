#!/usr/bin/env python3
"""Draws the Famicom Disk System "Disk Card" mould:
assets/home/fds_{neutral,board,board_battery}.png, _shell.svg, _chip.svg.

Original art (no photo, logo or product art): a squarish disk shell with one
cut corner (top right, so it cannot go in backwards), the front cover in the
label well, a sliding shutter band along the bottom; opened, the brown
magnetic disc on its hub with the title printed on it and the two cores'
names on stickers below (the NES's footprint size, so the NES cores' chips,
shared with the NES shelf, fit). Logical 312 x 330; PNGs at 3x.

THE LABEL WELL follows a real FDS front cover (Akumajou Dracula, 512 x 520 =
0.985, supplied 2026-12-08): 250 x 254 is 0.984, so a cover shows whole.
Change WELL here, rerun, and update HomeMould::Fds's `art!` label in
crates/slot-ui/src/home_art.rs to match (a test pins the ratio).
The neutral front is grey (128 = the shell colour exactly) for the Overlay
blend the other moulds use. Run from the repository root:
    python3 tools/home-art/fds.py
"""
from PIL import Image, ImageDraw, ImageFilter
import math, os

W, H, K = 312, 330, 3
WELL = (31, 22, 250, 254)          # x, y, w, h: the label well, 0.984 = a real FDS cover (512x520)
CUT = 34                           # the cut corner's leg, top right
FOOT_L = (40.6, 234.6, 101.0, 46.5)  # the two core-name stickers below the disc: the NES's
FOOT_R = (170.4, 234.6, 101.0, 46.5)  # footprint size, so the NES cores' chips fit
TITLE = (91.0, 44.0, 130.0, 30.0)  # the title printed on the disc
DISC = (156, 118, 100)             # centre x, y and radius of the magnetic disc
OUT = "assets/home"


def rr(draw, box, r, **kw):
    draw.rounded_rectangle([v * K for v in box], radius=r * K, **kw)


def outline(inset=0):
    """The shell's silhouette, with the top-right corner cut, at 3x."""
    i = inset
    pts = [(i, i), (W - 1 - CUT + i, i), (W - 1 - i, CUT - i), (W - 1 - i, H - 1 - i), (i, H - 1 - i)]
    return [(x * K, y * K) for x, y in pts]


def neutral():
    im = Image.new("RGBA", (W * K, H * K), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.polygon(outline(0), fill=(128, 128, 128, 255), outline=(176, 176, 176, 255), width=2 * K)
    d.polygon(outline(3), outline=(104, 104, 104, 255), width=K)
    # The label well's rim (the label covers the well itself).
    x, y, w, h = WELL
    d.rectangle([(x - 2) * K, (y - 2) * K, (x + w + 2) * K, (y + h + 2) * K], outline=(150, 150, 150, 255), width=K)
    # The sliding shutter band along the bottom: a metal plate with a window.
    sy = y + h + 12
    rr(d, (14, sy, W - 15, H - 12), 3, fill=(150, 150, 150, 255), outline=(190, 190, 190, 255), width=K)
    rr(d, (W // 2 - 26, sy + 6, W // 2 + 26, H - 18), 2, fill=(96, 96, 96, 255), outline=(70, 70, 70, 255), width=1)
    # The write-protect notch, top left.
    rr(d, (8, 6, 22, 14), 2, fill=(96, 96, 96, 255), outline=(150, 150, 150, 255), width=1)
    # A soft diagonal gloss.
    gloss = Image.new("L", im.size, 0)
    ImageDraw.Draw(gloss).polygon([(0, 0), (110 * K, 0), (20 * K, H * K), (0, H * K)], fill=30)
    gloss = gloss.filter(ImageFilter.GaussianBlur(16 * K))
    alpha = im.split()[3]
    lit = Image.composite(Image.new("RGBA", im.size, (255, 255, 255, 255)), im, gloss)
    lit.putalpha(alpha)
    return lit


def board(battery):
    # A disk has no battery: the battery variant is the same picture.
    im = Image.new("RGBA", (W * K, H * K), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # The open shell: dark plastic, then its recessed floor.
    d.polygon(outline(0), fill=(26, 26, 28, 255))
    d.polygon(outline(6), fill=(34, 34, 37, 255))
    cx, cy, R = DISC
    # The magnetic disc: brown film, a ring of tracks, the metal hub.
    disc = Image.new("RGBA", im.size, (0, 0, 0, 0))
    dd = ImageDraw.Draw(disc)

    def circle(r, **kw):
        dd.ellipse([(cx - r) * K, (cy - r) * K, (cx + r) * K, (cy + r) * K], **kw)
    circle(R, fill=(70, 46, 30, 255))
    circle(R - 3, fill=(92, 62, 40, 255))
    for r in range(R - 8, 40, -7):
        circle(r, outline=(80, 54, 35, 255), width=1)
    circle(34, fill=(170, 172, 178, 255))
    circle(26, fill=(120, 122, 130, 255))
    circle(10, fill=(34, 34, 37, 255))
    for a in range(0, 360, 90):
        t = math.radians(a + 45)
        dd.line([(cx + math.cos(t) * 11) * K, (cy + math.sin(t) * 11) * K,
                 (cx + math.cos(t) * 24) * K, (cy + math.sin(t) * 24) * K], fill=(196, 198, 204, 255), width=K)
    shadow = Image.new("RGBA", im.size, (0, 0, 0, 0))
    ImageDraw.Draw(shadow).ellipse([(cx - R + 2) * K, (cy - R + 4) * K, (cx + R + 2) * K, (cy + R + 4) * K],
                                   fill=(0, 0, 0, 150))
    im = Image.alpha_composite(im, shadow.filter(ImageFilter.GaussianBlur(4 * K)))
    im = Image.alpha_composite(im, disc)
    d = ImageDraw.Draw(im)
    # The head window cut in the shell's lower edge.
    rr(d, (W // 2 - 30, H - 40, W // 2 + 30, H - 10), 3, fill=(16, 16, 18, 255), outline=(60, 60, 66, 255), width=K)
    # The sticker well the core's name sits on, and the title's outline.
    for x, y, w, h in (FOOT_L, FOOT_R):
        rr(d, (x, y, x + w, y + h), 4, fill=(24, 26, 32, 255), outline=(96, 100, 112, 255), width=K)
    tx, ty, tw, th = TITLE
    rr(d, (tx, ty, tx + tw, ty + th), 3, fill=(24, 26, 32, 255), outline=(96, 100, 112, 255), width=K)
    return im


def svg(path, body, w=W, h=H):
    with open(path, "w") as f:
        f.write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}">\n{body}</svg>\n')


def main():
    os.makedirs(OUT, exist_ok=True)
    neutral().save(f"{OUT}/fds_neutral.png", optimize=True)
    board(False).save(f"{OUT}/fds_board.png", optimize=True)
    board(True).save(f"{OUT}/fds_board_battery.png", optimize=True)

    def poly(i):
        return " ".join(f"{x / K:g},{y / K:g}" for x, y in outline(i))
    cx, cy, R = DISC
    svg(f"{OUT}/fds_shell.svg",
        f'  <polygon points="{poly(0)}" fill="#ff00ff"/>\n'
        f'  <polygon points="{poly(6)}" fill="#800080"/>\n'
        f'  <circle cx="{cx}" cy="{cy}" r="{R + 3}" fill="none" stroke="#400040" stroke-width="2"/>\n')
    fw, fh = FOOT_L[2], FOOT_L[3]
    svg(f"{OUT}/fds_chip.svg",
        f'  <rect x="0.5" y="0.5" width="{fw-1}" height="{fh-1}" rx="4" fill="#181a20" stroke="#606470" stroke-width="1"/>\n',
        fw, fh)
    print("label", WELL, "footprints", FOOT_L, FOOT_R, "title", TITLE)


if __name__ == "__main__":
    main()
