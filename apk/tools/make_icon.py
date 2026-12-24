# -*- coding: utf-8 -*-
"""生成「音乐」App 启动图标（各密度 mipmap）与预览图。

用法：python apk/tools/make_icon.py
依赖：Pillow（工作区自带 Python 环境已包含）
路径全部相对本文件推导，不写死绝对路径。
"""
import os
from PIL import Image, ImageDraw, ImageFont, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.normpath(os.path.join(HERE, "..", "res"))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))

SIZES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}

TOP_LEFT = (0x4F, 0x8E, 0xFF)     # 亮蓝
BOTTOM_RIGHT = (0x8B, 0x5C, 0xF6)  # 紫
SS = 4  # 超采样倍数


def gradient(size, c1, c2):
    """对角线性渐变。"""
    img = Image.new("RGB", (size, size), c1)
    px = img.load()
    for y in range(size):
        for x in range(size):
            t = (x + y) / (2.0 * (size - 1))
            px[x, y] = (
                int(c1[0] + (c2[0] - c1[0]) * t),
                int(c1[1] + (c2[1] - c1[1]) * t),
                int(c1[2] + (c2[2] - c1[2]) * t),
            )
    return img


def draw_note(size):
    """白色双八分音符，返回带透明通道的图层。"""
    S = size * SS
    layer = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    white = (255, 255, 255, 255)

    head_w, head_h = S * 0.20, S * 0.155
    stem_w = S * 0.045
    left_head = (S * 0.30, S * 0.70)
    right_head = (S * 0.66, S * 0.62)
    top_y_left = S * 0.27
    top_y_right = S * 0.19

    # 符头（旋转椭圆）
    for cx, cy in (left_head, right_head):
        head = Image.new("RGBA", (int(head_w * 1.6), int(head_w * 1.6)), (0, 0, 0, 0))
        hd = ImageDraw.Draw(head)
        box = (
            head.width / 2 - head_w / 2,
            head.height / 2 - head_h / 2,
            head.width / 2 + head_w / 2,
            head.height / 2 + head_h / 2,
        )
        hd.ellipse(box, fill=white)
        head = head.rotate(20, resample=Image.BICUBIC)
        layer.alpha_composite(head, (int(cx - head.width / 2), int(cy - head.height / 2)))

    # 符干
    for (cx, cy), top_y in ((left_head, top_y_left), (right_head, top_y_right)):
        x0 = cx + head_w * 0.36
        d.rectangle((x0, top_y, x0 + stem_w, cy), fill=white)

    # 符梁（连接两根符干顶部，略微倾斜）
    xl = left_head[0] + head_w * 0.36
    xr = right_head[0] + head_w * 0.36
    beam_h = S * 0.085
    d.polygon([
        (xl, top_y_left),
        (xr + stem_w, top_y_right),
        (xr + stem_w, top_y_right + beam_h),
        (xl, top_y_left + beam_h),
    ], fill=white)

    return layer.resize((size, size), Image.LANCZOS)


def make_icon(size):
    S = size * SS
    bg = gradient(S, TOP_LEFT, BOTTOM_RIGHT).convert("RGBA")
    mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, S - 1, S - 1), radius=int(S * 0.235), fill=255)
    mask = mask.resize((size, size), Image.LANCZOS)
    icon = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    icon.paste(bg.resize((size, size), Image.LANCZOS), (0, 0), mask)
    icon.alpha_composite(draw_note(size))
    return icon


def make_preview(icon512, out_path):
    W, H = 900, 620
    canvas = Image.new("RGB", (W, H), (0xF5, 0xF5, 0xF7))
    d = ImageDraw.Draw(canvas)
    # 左：圆角图标大图
    big = icon512.resize((360, 360), Image.LANCZOS)
    shadow = Image.new("RGBA", (360, 360), (0, 0, 0, 0))
    shadow.paste((0, 0, 0, 70), (0, 0), big.split()[3])
    shadow = shadow.filter(ImageFilter.GaussianBlur(18))
    canvas.paste(shadow, (150, 150), shadow)
    canvas.paste(big, (150, 130), big)
    # 右：桌面小图标 + 应用名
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
