# -*- coding: utf-8 -*-
"""make_icon.py: 用仓库里的 应用图标.png 生成五档 mipmap 图标和预览图。
源图是 2048 方图：外圈浅色底 + 中间一张白色圆角卡片（卡片约 x181..1868, y169..1856）。
只取卡片区域，裁成 1688x1688 的正方形，再按原圆角比例(0.13)套圆角、缩放。
"""
import os
from PIL import Image, ImageDraw, ImageFont, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.normpath(os.path.join(HERE, "..", "res"))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
SOURCE = os.path.join(ROOT, "应用图标.png")

SIZES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}

# 卡片在源图里的正方形范围（左、上、右、下）
CARD = (181, 169, 1869, 1857)
CORNER_RATIO = 0.13
SS = 4


def make_icon(px):
    """取源图的白色卡片区域，裁圆角后缩放到 px 像素。"""
    src = Image.open(SOURCE).convert("RGB")
    card = src.crop(CARD)
    S = px * SS
    big = card.resize((S, S), Image.LANCZOS).convert("RGBA")
    mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        (0, 0, S - 1, S - 1), radius=int(S * CORNER_RATIO), fill=255)
    big.putalpha(mask)
    return big.resize((px, px), Image.LANCZOS)


def make_preview(icon512, out_path):
    W, H = 900, 620
    canvas = Image.new("RGB", (W, H), (0xF5, 0xF5, 0xF7))
    d = ImageDraw.Draw(canvas)
    big = icon512.resize((360, 360), Image.LANCZOS)
    shadow = Image.new("RGBA", (360, 360), (0, 0, 0, 0))
    shadow.paste((0, 0, 0, 70), (0, 0), big.split()[3])
    shadow = shadow.filter(ImageFilter.GaussianBlur(18))
    canvas.paste(shadow, (150, 150), shadow)
    canvas.paste(big, (150, 130), big)
    small = icon512.resize((120, 120), Image.LANCZOS)
    canvas.paste(small, (620, 210), small)
    font = None
    for cand in ("msyh.ttc", "msyh.ttf", "simhei.ttf"):
        p = os.path.join(os.environ.get("WINDIR", r"C:\Windows"), "Fonts", cand)
        if os.path.exists(p):
            font = ImageFont.truetype(p, 34)
            break
    if font is None:
        font = ImageFont.load_default()
    label = "音乐"
    tw = d.textlength(label, font=font)
    d.text((620 + 60 - tw / 2, 345), label, fill=(0x1C, 0x1C, 0x1E), font=font)
    d.text((150, 520), "图标（各密度自动生成）", fill=(0x8E, 0x8E, 0x93), font=font)
    canvas.save(out_path)


def main():
    icon512 = make_icon(512)
    for folder, px in SIZES.items():
        out_dir = os.path.join(RES, folder)
        os.makedirs(out_dir, exist_ok=True)
        make_icon(px).save(os.path.join(out_dir, "ic_launcher.png"))
        print("wrote", os.path.join(folder, "ic_launcher.png"), px)
    preview = os.path.join(ROOT, "图标预览.png")
    make_preview(icon512, preview)
    print("wrote", os.path.basename(preview))


if __name__ == "__main__":
    main()