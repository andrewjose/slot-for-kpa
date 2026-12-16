"""Composes docs/img/narrow-strips-preview.png from the strip overlays.

Usage:
  SLOT_OVERLAY_PREVIEW=/tmp/prev cargo +stable test -p slot-ui --lib \
      strip_preview -- --ignored          # writes strip-*.rgba + strip-picture.txt
  python3 strip_preview.py /tmp/prev docs/img/narrow-strips-preview.png

Each frame is a 1024x768 (4:3) panel: a stand-in test picture (no game art)
in the picture rect, the overlay over it, as the compositor draws them.
The first cell is the same screen without a strip, for comparison.
"""
import sys

import numpy as np
from PIL import Image, ImageDraw

W, H = 1024, 768
CELLS = [("PlayStation", "psx"), ("NES", "nes"), ("Super Nintendo", "snes"),
         ("TurboGrafx-16", "tg16"), ("PlayStation, Band Colour blue", "psx-blue")]


def test_picture(w, h):
    """A 4:3 colour-bar test card with a grid, so edges and shadows show."""
    y, x = np.mgrid[0:h, 0:w]
    img = np.zeros((h, w, 3), np.uint8)
    img[..., 0] = 40 + 170 * x // w
    img[..., 1] = 60 + 130 * y // h
    img[..., 2] = 200 - 120 * x // w
    bars = [(255, 255, 255), (255, 255, 0), (0, 255, 255), (0, 255, 0), (255, 0, 255), (255, 0, 0), (0, 0, 255)]
    for i, c in enumerate(bars):
        img[: h // 8, i * w // 7:(i + 1) * w // 7] = c
    img[::32, :] = 255
    img[:, ::32] = 255
    return Image.fromarray(img)


def frame(prev, name, pic):
    x, y, w, h = pic
    base = Image.new("RGBA", (W, H), (0, 0, 0, 255))
    base.paste(test_picture(w, h).convert("RGBA"), (x, y))
    if name is None:
        return base.resize((W, H))
    ov = Image.frombytes("RGBA", (W, H), open(f"{prev}/strip-{name}.rgba", "rb").read())
    return Image.alpha_composite(base, ov)


def main(prev, out):
    pic = [int(v) for v in open(f"{prev}/strip-picture.txt").read().split()]
    full = (0, 0, W, H)
    cells = [("Without a strip (picture fills the screen)", None, full)] + [(t, n, pic) for t, n in CELLS]
    cw, ch, pad, cap = 512, 384, 12, 26
    cols = 3
    rows = (len(cells) + cols - 1) // cols
    sheet = Image.new("RGB", (cols * (cw + pad) + pad, rows * (ch + cap + pad) + pad), (30, 30, 34))
    d = ImageDraw.Draw(sheet)
    for i, (title, name, p) in enumerate(cells):
        cx = pad + (i % cols) * (cw + pad)
        cy = pad + (i // cols) * (ch + cap + pad)
        d.text((cx, cy + 6), title, fill=(230, 230, 230))
        sheet.paste(frame(prev, name, p).convert("RGB").resize((cw, ch), Image.LANCZOS), (cx, cy + cap))
    sheet.save(out, optimize=True)
    print(out, sheet.size)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
