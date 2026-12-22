#!/usr/bin/env python3
"""Approximations of today's Android-drawn pages and toast, built ONLY from the
constants in SlotUi.kt, SlotModalDialog.kt and SlotToast.kt (int/round-a 78eeb111).
These are not device screenshots: Android's own text layout differs in detail.
Units: the Activity density override makes 1 dp = 480 / 426.67 = 1.125 canvas px
(SlotUi.panelDensityOverride); menuPixel(n) = n canvas px.
usage: before_android.py REPO OUT_DIR [CANVAS_W=854] [SCALE=2]
"""
import os, sys
from PIL import Image, ImageDraw, ImageFont

REPO, OUT = sys.argv[1], sys.argv[2]
CW = int(sys.argv[3]) if len(sys.argv) > 3 else 854
S = float(sys.argv[4]) if len(sys.argv) > 4 else 2.0
FONT = os.path.join(REPO, "crates/slot-ui/assets/label.ttf")
DP = 480 / 426.67
MENU_BG, SURFACE, SELECTED = (8, 8, 11), (37, 36, 43), (68, 66, 77)
BACKGROUND, INK, MUTED, RULE = (23, 22, 25), (246, 244, 239), (174, 171, 180), (91, 89, 96)

def font(sp): return ImageFont.truetype(FONT, max(1, round(sp * DP * S)))
def px(v): return round(v * S)

def text(d, xy, s, sp, fill, spacing=0.09, upper=True):
    f = font(sp); x, y = xy
    if upper: s = s.upper()
    for ch in s:
        d.text((x, y), ch, font=f, fill=fill)
        x += d.textlength(ch, font=f) + spacing * sp * DP * S
    return x

def width(d, s, sp, spacing=0.09, upper=True):
    f = font(sp)
    if upper: s = s.upper()
    return sum(d.textlength(ch, font=f) + spacing * sp * DP * S for ch in s)

def wrap(d, s, sp, room, upper=True):
    lines, cur = [], ""
    for w in s.split(" "):
        t = (cur + " " + w).strip()
        if width(d, t, sp, upper=upper) <= room: cur = t
        else: lines.append(cur); cur = w
    lines.append(cur)
    return lines

def keycap(d, x, y, key, word):
    r = px(12)
    d.ellipse((x, y, x + 2 * r, y + 2 * r), fill=(150, 148, 156))
    text(d, (x + r * 0.55, y + r * 0.3), key, 9, (40, 40, 44), spacing=0)
    return text(d, (x + 2 * r + px(8), y + px(3)), word, 12, INK)

def dialog(title, message, rows, focused, max_lines=5):
    """SlotModalDialog with scrollButtons = false: padding 32/33/32/9dp, heading box 32,
    spacer 19, body (weight 1), rows 52 each, legend 53."""
    im = Image.new("RGB", (px(CW), px(480)), MENU_BG); d = ImageDraw.Draw(im)
    text(d, (px(32), px(33)), title, 16, MUTED)            # SlotUi.label(title, 16f, muted)
    legend_h, bottom = 53, 9 * DP
    rows_h = 52 * len(rows)
    body_top = 33 + 32 + 19
    body_h = 480 - bottom - legend_h - rows_h - body_top   # what the weighted scroll area gets
    if body_h > 0:
        lh = 15 * DP * 1.33
        lines = wrap(d, message, 15, px(CW - 64 - 10), upper=False)[:max_lines]
        clip = Image.new("RGB", (px(CW), max(1, px(body_h))), MENU_BG); cd = ImageDraw.Draw(clip)
        for i, ln in enumerate(lines):
            text(cd, (px(37), px(i * lh)), ln, 15, MUTED, upper=False)
        im.paste(clip, (0, px(body_top)))
    y = 480 - bottom - legend_h - rows_h
    for i, r in enumerate(rows):
        if i == focused: d.rectangle((px(32), px(y), px(CW - 32), px(y + 52)), fill=SELECTED)
        text(d, (px(37), px(y + 52 / 2 - 9)), r, 16, INK if i == focused else MUTED)
        y += 52
    ly = 480 - bottom - legend_h + 14
    x = keycap(d, px(CW / 2 - 110), px(ly), "A", "SELECT")
    keycap(d, x + px(35 * DP), px(ly), "B", "BACK")
    return im, body_h

def toast(im, message):
    """SlotToast: bottom centre, 60 dp up; plate 17/9/19/9 dp, logo 32 dp + 12 dp, 12.5 sp upper, 3 lines max."""
    d = ImageDraw.Draw(im)
    room = px(CW) - px((17 + 19 + 32 + 12) * DP) - px(16 * DP)
    lines = wrap(d, message, 12.5, room)
    cut = len(lines) > 3
    lines = lines[:3]
    lh = 12.5 * DP * 1.33
    tw = max(width(d, l, 12.5) for l in lines)
    w = tw + px((17 + 19 + 32 + 12) * DP); h = px(max(32 * DP, len(lines) * lh) + 18 * DP)
    x = (px(CW) - w) / 2; y = px(480) - px(60 * DP) - h
    d.rounded_rectangle((x, y, x + w, y + h), radius=px(4 * DP), fill=BACKGROUND, outline=RULE, width=max(1, px(1 * DP)))
    lx, lyy = x + px(17 * DP), y + (h - px(32 * DP)) / 2
    logo = os.path.join(REPO, "android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png")
    if os.path.exists(logo):
        im.paste(Image.open(logo).convert("RGBA").resize((px(32 * DP),) * 2), (round(lx), round(lyy)),
                 Image.open(logo).convert("RGBA").resize((px(32 * DP),) * 2))
    else:
        d.rounded_rectangle((lx, lyy, lx + px(32 * DP), lyy + px(32 * DP)), radius=px(6), fill=(210, 188, 134))
    ty = y + (h - px(len(lines) * lh)) / 2
    for i, l in enumerate(lines):
        text(d, (lx + px((32 + 12) * DP), ty + px(i * lh)), l, 12.5, INK)
    return cut

if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    help_ = ("Sync mode: OFF does nothing. MANUAL syncs only when you press SYNC NOW. AUTOMATIC also checks the cloud "
             "before a launch and uploads when you eject. Wait for cloud check (AUTOMATIC only) makes a launch wait for "
             "the cloud, up to the LAUNCH CHECK BUDGET (10 s by default). Sync save states also sends the state slot. "
             "makes when you eject (AUTOMATIC) or on SYNC NOW, so another device can resume from that moment (with the "
             "save it goes with).")                                   # CloudUiText.OPTIONS_HELP, verbatim
    rows = ["SYNC MODE: MANUAL", "WAIT FOR CLOUD CHECK: ON", "LAUNCH CHECK BUDGET: 10 s", "SYNC TIMEOUT: 2 min",
            "SYNC SAVE STATES: ON", "BACK"]
    im, body = dialog("CLOUD SAVE OPTIONS", help_, rows, 0)
    print("cloud options: body height left for the message = %.0f canvas px" % body)
    im.save(os.path.join(OUT, "cloud-options-before.png"))
    cut = toast(im, "Sync MANUAL: only SYNC NOW talks to the server.")
    im.save(os.path.join(OUT, "notice-before.png"))
    im2, _ = dialog("CLOUD SAVE OPTIONS", help_, rows, 0)
    cut = toast(im2, "Sync AUTOMATIC: also checks before a launch and uploads after an eject. Use SYNC NOW for the first sync.")
    im2.save(os.path.join(OUT, "notice-before-long.png"))
