"""KONKR (3:2) fixes to the exported side frames. Run ONCE after export.py,
from the repository root: python3 tools/watomsk-overlays/fix_3x2.py

Andrew, 2026-11-28, from photos on the KPA:
* Genesis / Genesis Classic: the 90 px side panel cut the red POWER-ON
  strip down to a red bar with no words; the panel is plain black there.
* PlayStation: POWER ran to 7 px from the screen edge (hidden by the
  KPA's screen border) and the LED's bottom was cut flat. Label and LED at
  80%, centred in the panel; the LED's bottom mirrored from its top.
The 16:9 frames keep everything (their panels are wide enough).
"""
import numpy as np
from PIL import Image

D = "assets/watomsk/"

for n in ["genesis-3x2", "genesis-classic-3x2"]:
    a = np.array(Image.open(D + n + ".png").convert("RGBA")).astype(int)
    s = a[860:1050, :90]
    m = (s[..., :3].max(-1) > 3) & (s[..., 3] > 200)
    s[..., :3] = np.where(m[..., None], 0, s[..., :3])
    a[850:1060, :86, :3] = 0
    a = a.astype(np.uint8)
    Image.fromarray(a).save(D + n + ".png", optimize=True)

im = Image.open(D + "psx-3x2.png").convert("RGBA")
orig = np.array(im)
box = (0, 930, 90, 1078)
piece = im.crop(box)
small = piece.resize((round(piece.width * 0.8), round(piece.height * 0.8)), Image.LANCZOS)
a = np.array(im)
a[box[1]:box[3], box[0]:box[2], :3] = 0
im = Image.fromarray(a)
im.alpha_composite(small, (45 - small.width // 2, (952 + 1062) // 2 - 4 - small.height // 2))
a = np.array(im)
a[:, 90:] = orig[:, 90:]
a = a.astype(int)
g = (a[..., 1] > 120) & (a[..., 0] < 120) & (np.arange(a.shape[1])[None, :] < 90)
g[:1000] = False
ys, xs = np.nonzero(g)
x0, x1 = xs.min() - 12, xs.max() + 13
top, mid = ys.min() - 12, (ys.min() + ys.max()) // 2
upper = a[top:mid, x0:x1].copy()
body = np.concatenate([upper, upper[::-1]], axis=0)
a[top - 2:1080, x0:x1, :3] = 0
a[top:top + body.shape[0], x0:x1] = body
Image.fromarray(a.astype(np.uint8)).save(D + "psx-3x2.png", optimize=True)
