#!/usr/bin/env python3
"""Generate StreamCast icon/banner PNGs (dark bg, play triangle + waves)."""
from PIL import Image, ImageDraw, ImageFont
import os

ROOT = os.path.join(os.path.dirname(__file__), "..")
BG = (13, 20, 36)
ACCENT = (56, 150, 255)
WHITE = (240, 245, 255)

FONT_CANDIDATES = [
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf",
]


def font(size):
    for p in FONT_CANDIDATES:
        if os.path.exists(p):
            return ImageFont.truetype(p, size)
    return ImageFont.load_default()


def draw_mark(d, cx, cy, r):
    # rounded square screen
    d.rounded_rectangle([cx - r, cy - r * 0.72, cx + r, cy + r * 0.72],
                        radius=r * 0.18, outline=ACCENT, width=max(3, int(r * 0.09)))
    # play triangle
    t = r * 0.42
    d.polygon([(cx - t * 0.55, cy - t), (cx - t * 0.55, cy + t), (cx + t * 0.95, cy)],
              fill=WHITE)
    # cast waves bottom-right
    for i, rr in enumerate((0.28, 0.5, 0.72)):
        d.arc([cx + r * 0.35 - r * rr, cy + r * 0.95 - r * rr,
               cx + r * 0.35 + r * rr, cy + r * 0.95 + r * rr],
              start=-95, end=5, fill=ACCENT, width=max(3, int(r * 0.08)))


def make_icon(path, size):
    img = Image.new("RGB", (size, size), BG)
    d = ImageDraw.Draw(img)
    draw_mark(d, size // 2, size // 2, int(size * 0.36))
    img.save(path)


def make_banner(path):
    w, h = 320, 180
    img = Image.new("RGB", (w, h), BG)
    d = ImageDraw.Draw(img)
    draw_mark(d, 78, h // 2, 52)
    d.text((150, h // 2 - 34), "Stream", font=font(34), fill=WHITE)
    d.text((150, h // 2 + 4), "Cast", font=font(34), fill=ACCENT)
    img.save(path)


if __name__ == "__main__":
    # Leanback banner (320x180) belongs in drawable-xhdpi: in plain
    # drawable/ (mdpi) Fire TV scales it 2x and crops it.
    # The 512x512 launcher icon goes in drawable-xxxhdpi.
    res = os.path.join(ROOT, "android-app/app/src/main/res")
    banner_dir = os.path.join(res, "drawable-xhdpi")
    icon_dir = os.path.join(res, "drawable-xxxhdpi")
    ext = os.path.join(ROOT, "chrome-extension/icons")
    os.makedirs(banner_dir, exist_ok=True)
    os.makedirs(icon_dir, exist_ok=True)
    os.makedirs(ext, exist_ok=True)
    make_icon(os.path.join(icon_dir, "icon.png"), 512)
    make_banner(os.path.join(banner_dir, "banner.png"))
    for s in (16, 32, 48, 128):
        make_icon(os.path.join(ext, f"icon{s}.png"), s)
    print("icons done")
