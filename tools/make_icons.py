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
    # Android TV icon guidelines: banner + launcher icon in mipmap-*
    # for every density (banner 160x90..640x360, icon 80..320).
    # A single 512px icon in drawable-xxxhdpi made Fire TV scale/crop
    # it in the home row and app list instead of using the banner.
    from PIL import Image as PILImage
    res = os.path.join(ROOT, "android-app/app/src/main/res")
    ext = os.path.join(ROOT, "chrome-extension/icons")
    os.makedirs(ext, exist_ok=True)
    dens = {
        "mdpi": ((160, 90), 80),
        "hdpi": ((240, 135), 120),
        "xhdpi": ((320, 180), 160),
        "xxhdpi": ((480, 270), 240),
        "xxxhdpi": ((640, 360), 320),
    }
    tmp_banner = os.path.join(res, "banner-master.png")
    tmp_icon = os.path.join(res, "icon-master.png")
    make_banner(tmp_banner)          # 320x180 master
    make_icon(tmp_icon, 512)         # 512x512 master
    banner = PILImage.open(tmp_banner)
    icon = PILImage.open(tmp_icon)
    for d, (bs, isz) in dens.items():
        out = os.path.join(res, f"mipmap-{d}")
        os.makedirs(out, exist_ok=True)
        banner.resize(bs, PILImage.LANCZOS).save(os.path.join(out, "banner.png"))
        icon.resize((isz, isz), PILImage.LANCZOS).save(os.path.join(out, "icon.png"))
    os.remove(tmp_banner)
    os.remove(tmp_icon)
    for s in (16, 32, 48, 128):
        make_icon(os.path.join(ext, f"icon{s}.png"), s)
    print("icons done")
