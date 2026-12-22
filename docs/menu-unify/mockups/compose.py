#!/usr/bin/env python3
"""Lays the single renders side by side with captions. usage: compose.py REPO IN_DIR OUT_DIR"""
import os, sys
from PIL import Image, ImageDraw, ImageFont
REPO, IN, OUT = sys.argv[1:4]
F = ImageFont.truetype(os.path.join(REPO, "crates/slot-ui/assets/label.ttf"), 20)
W, H, PAD, CAP = 854, 480, 16, 34

def sheet(name, cells, cols):
    rows = (len(cells) + cols - 1) // cols
    im = Image.new("RGB", (PAD + cols * (W + PAD), PAD + rows * (H + CAP + PAD)), (40, 40, 44))
    d = ImageDraw.Draw(im)
    for i, (file, caption) in enumerate(cells):
        x = PAD + (i % cols) * (W + PAD); y = PAD + (i // cols) * (H + CAP + PAD)
        d.text((x, y + 6), caption, font=F, fill=(246, 244, 239))
        im.paste(Image.open(os.path.join(IN, file)).convert("RGB").resize((W, H), Image.LANCZOS), (x, y + CAP))
    im.save(os.path.join(OUT, name), optimize=True)

os.makedirs(OUT, exist_ok=True)
sheet("mockup-library.png", [
    ("library-before-top.png", "TODAY: Library, 14 rows (first six)"),
    ("library-before-scrolled.png", "TODAY: scrolled to ROM Sync (row 12 of 14)"),
    ("library-after.png", "PROPOSED: Library, six rows, no scrolling"),
    ("library-saves-after.png", "PROPOSED: Library > Saves"),
], 2)
sheet("mockup-cloud-options.png", [
    ("cloud-options-before.png", "TODAY (approximation from the layout constants): Android page"),
    ("cloud-options-after.png", "PROPOSED: the same page as a slot page (value column, left/right)"),
], 2)
sheet("mockup-notice.png", [
    ("notice-before-long.png", "TODAY (approximation): Android toast after changing Sync Mode"),
    ("notice-after.png", "PROPOSED: slot notice, two short lines, top plate"),
    ("notice-error-after.png", "PROPOSED: a problem notice (stays 6 s)"),
], 3)
