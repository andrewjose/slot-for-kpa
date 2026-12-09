"""Shared helpers for the silhouette moulds (neogeo.py, n64.py, tgcd.py): a shape is drawn
as a mask at 6x, shrunk to the PNG's 3x for smooth edges, then given the same light
rim and dark inner line the other moulds have."""
from PIL import Image, ImageDraw, ImageChops, ImageFilter

S = 6  # supersample for masks


def mask(W, H, K, paint):
    """paint(draw, s) draws white (fill=255) / black (fill=0) shapes, coordinates times s."""
    m = Image.new("L", (W * S, H * S), 0)
    paint(ImageDraw.Draw(m), S)
    return m.resize((W * K, H * K), Image.LANCZOS)


def shell(m, K, base=128, rim=176, inner=104, rim_w=2, inner_w=1.5, inner_gap=2.5):
    """A grey shell cut to mask m, with a light rim and a dark line inside it."""
    im = Image.new("RGBA", m.size, (base, base, base, 255))
    def ring(w0, w1):
        a = m.filter(ImageFilter.MinFilter(1 + 2 * round(w0 * K))) if w0 else m
        b = m.filter(ImageFilter.MinFilter(1 + 2 * round(w1 * K)))
        return ImageChops.subtract(a, b)
    r = ring(0, rim_w)
    n = ring(inner_gap, inner_gap + inner_w)
    im.paste((inner, inner, inner, 255), mask=n)
    im.paste((rim, rim, rim, 255), mask=r)
    im.putalpha(m)
    return im


def gloss(im, K, poly, blur, strength):
    g = Image.new("L", im.size, 0)
    ImageDraw.Draw(g).polygon([(x * K, y * K) for x, y in poly], fill=strength)
    g = g.filter(ImageFilter.GaussianBlur(blur * K))
    alpha = im.split()[3]
    lit = Image.composite(Image.new("RGBA", im.size, (255, 255, 255, 255)), im, g)
    lit.putalpha(alpha)
    return lit
