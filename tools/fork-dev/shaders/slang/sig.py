"""Image signature for golden comparison (Python reference and Rust share the definition).

sig(rgb) with rgb = uint8 array (H, W, 3), row 0 = image top, returns a dict (all values on the 0..255 scale):
  size       [W, H]
  blocks     768 entries [r, g, b], row-major over a 32 x 24 grid; block (bx, by) is the mean over
             x in [W*bx//32, W*(bx+1)//32), y in [H*by//24, H*(by+1)//24)
  row_luma   H floats: mean luma of each row over the centre 50 % of the columns, x in [W//4, W - W//4)
  col_luma   W floats: mean luma of each column over the centre 50 % of the rows,  y in [H//4, H - H//4)
  mean       mean of all R, G, B values
luma = 0.299 R + 0.587 G + 0.114 B.  Floats are rounded to 3 decimals.
Tolerances used by the Rust goldens: blocks 2/255, row/col profiles 3/255, mean 1/255 (docs/koko-runner-plan.md T2).
"""
import numpy as np

BX, BY = 32, 24


def luma(a):
    a = a.astype(np.float64)
    return a[..., 0] * 0.299 + a[..., 1] * 0.587 + a[..., 2] * 0.114


def sig(rgb):
    h, w, _ = rgb.shape
    a = rgb.astype(np.float64)
    blocks = []
    for by in range(BY):
        y0, y1 = h * by // BY, max(h * (by + 1) // BY, h * by // BY + 1)
        for bx in range(BX):
            x0, x1 = w * bx // BX, max(w * (bx + 1) // BX, w * bx // BX + 1)
            blocks.append([round(float(v), 3) for v in a[y0:y1, x0:x1].mean(axis=(0, 1))])
    lum = luma(rgb)
    row = lum[:, w // 4:w - w // 4].mean(axis=1)
    col = lum[h // 4:h - h // 4, :].mean(axis=0)
    return {"size": [w, h], "blocks": blocks, "row_luma": [round(float(v), 3) for v in row],
            "col_luma": [round(float(v), 3) for v in col], "mean": round(float(a.mean()), 3)}


def compare(a, b):
    """Max abs differences between two sigs: dict(blocks, rows, cols, mean). Raises on a size mismatch."""
    if a["size"] != b["size"]:
        raise ValueError(f"size {a['size']} != {b['size']}")
    return {"blocks": float(np.abs(np.array(a["blocks"]) - np.array(b["blocks"])).max()),
            "rows": float(np.abs(np.array(a["row_luma"]) - np.array(b["row_luma"])).max()),
            "cols": float(np.abs(np.array(a["col_luma"]) - np.array(b["col_luma"])).max()),
            "mean": abs(a["mean"] - b["mean"])}


TOL = {"blocks": 2.0, "rows": 3.0, "cols": 3.0, "mean": 1.0}


def within(diff, tol=TOL):
    return all(diff[k] <= tol[k] for k in tol)
