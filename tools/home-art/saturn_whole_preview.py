"""docs/img/saturn-whole-box-preview.png: Saturn cases with scans of three shapes.

Usage (repo root):
  python3 tools/home-art/saturn_whole_preview.py /tmp/sat docs/img/saturn-whole-box-preview.png
which makes the synthetic scans, runs
  cargo +stable run -q -p slot-ui --example saturn_whole_preview -- /tmp/sat
and lays them out: each scan, then the US (tall) and Japan (square) case with it.
The scans are drawn here (a frame, a face and a cross-hair), not game art.
"""
import subprocess
import sys

from PIL import Image, ImageDraw

SCANS = [("tall", 512, 864, "front + spine, the libretro shape"),
         ("square", 512, 512, "a Japanese cover"),
         ("wide", 1000, 600, "a whole box: back, spine, front")]


def scan(w, h):
    im = Image.new("RGB", (w, h), (236, 232, 214))
    d = ImageDraw.Draw(im)
    t = max(w, h) // 32
    d.rectangle([0, 0, w - 1, h - 1], outline=(200, 30, 30), width=t)
    d.line([0, 0, w, h], fill=(40, 90, 200), width=t // 2)
    d.line([0, h, w, 0], fill=(40, 90, 200), width=t // 2)
    r = min(w, h) // 5
    d.ellipse([w // 2 - r, h // 2 - r, w // 2 + r, h // 2 + r], fill=(250, 190, 40), outline=(20, 20, 20), width=t // 2)
    return im


def main(work, out):
    import os
    os.makedirs(work, exist_ok=True)
    for name, w, h, _ in SCANS:
        scan(w, h).save(f"{work}/scan-{name}.png")
    subprocess.run(["cargo", "+stable", "run", "-q", "-p", "slot-ui", "--example", "saturn_whole_preview", "--", work], check=True)
    cell = 300                       # height of every picture in the sheet
    pad = 20
    rows = []
    for name, w, h, note in SCANS:
        pics = [Image.open(f"{work}/scan-{name}.png").convert("RGBA")] + [
            Image.open(f"{work}/case-{name}-{tag}.png").convert("RGBA") for tag in ("us", "jp")]
        for p in pics:
            p.thumbnail((cell * 2, cell))
        rows.append((f"{name} scan {w}x{h} ({note}); then the US case, the Japan case", pics))
    width = max(sum(p.width + pad for p in pics) + pad for _, pics in rows)
    sheet = Image.new("RGB", (width, len(rows) * (cell + 36) + pad), (34, 34, 40))
    d = ImageDraw.Draw(sheet)
    for i, (title, pics) in enumerate(rows):
        y = pad // 2 + i * (cell + 36)
        d.text((pad, y), title, fill=(230, 230, 230))
        x = pad
        for p in pics:
            sheet.paste(p, (x, y + 18), p)
            x += p.width + pad
    sheet.save(out, optimize=True)
    print(out, sheet.size)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
