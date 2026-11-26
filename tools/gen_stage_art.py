"""Mechanical resize/pad of the four stage faces (order = Ian's upload order, stage1 = default) into
launcher (adaptive + legacy + round), notification large-icon and in-app images. Run: python tools/gen_stage_art.py"""
from PIL import Image, ImageDraw
import os, sys
SRC = "D:/outputs/moms-suite-1125/2048-stages/"
FILES = ["stage1-7636.png", "stage2-7634.png", "stage3-7635.png", "stage4-7633.png"]
RES = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res")
WEB = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "web", "stage")
DENS = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
def out(path, im):
    os.makedirs(os.path.dirname(path), exist_ok=True); im.save(path, optimize=True)
for n, f in enumerate(FILES, 1):
    a = Image.open(SRC + f).convert("RGB")
    out(f"{RES}/drawable-nodpi/stage_face_{n}.png", a.resize((192, 192), Image.LANCZOS))      # notification large icon
    out(f"{WEB}/stage{n}.png", a.resize((160, 160), Image.LANCZOS))                           # in-app image
    fg = Image.new("RGBA", (432, 432), (0, 0, 0, 0))                                          # adaptive foreground: 108dp canvas,
    art = a.resize((264, 264), Image.LANCZOS)                                                 # badge = 61% = inside the 66dp safe zone
    fg.paste(art, (84, 84)); out(f"{RES}/drawable-nodpi/ic_fg_s{n}.png", fg)
    for d, px in DENS.items():
        out(f"{RES}/mipmap-{d}/ic_launcher_s{n}.png", a.resize((px, px), Image.LANCZOS))     # legacy
        r = a.resize((px, px), Image.LANCZOS).convert("RGBA")
        m = Image.new("L", (px * 4, px * 4), 0); ImageDraw.Draw(m).ellipse((0, 0, px * 4 - 1, px * 4 - 1), fill=255)
        r.putalpha(m.resize((px, px), Image.LANCZOS)); out(f"{RES}/mipmap-{d}/ic_launcher_round_s{n}.png", r)  # round
    for kind in ("ic_launcher", "ic_launcher_round"):
        p = f"{RES}/mipmap-anydpi-v26/{kind}_s{n}.xml"; os.makedirs(os.path.dirname(p), exist_ok=True)
        open(p, "w").write(f'<?xml version="1.0" encoding="utf-8"?>\n<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
          f'  <background android:drawable="@color/ic_stage_bg" />\n  <foreground android:drawable="@drawable/ic_fg_s{n}" />\n</adaptive-icon>\n')
print("ok")
