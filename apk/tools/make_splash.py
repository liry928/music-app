# -*- coding: utf-8 -*-
"""make_splash.py: 把 apk/tools/splash/splash.html（设计源文件）渲染成启动背景图。

源文件是 1200x2664 的设计稿。这里用 headless Chrome 按 1200x2664 截图，
去掉预览用的圆角/阴影/灰底，输出到 apk/res/drawable-nodpi/splash_bg.png。

用法: python make_splash.py [chrome路径]
"""
import os, re, sys, subprocess, tempfile, shutil

HERE = os.path.dirname(os.path.abspath(__file__))
APK = os.path.normpath(os.path.join(HERE, ".."))
SRC = os.path.join(HERE, "splash", "splash.html")
OUT = os.path.join(APK, "res", "drawable-nodpi", "splash_bg.png")
W, H = 1200, 2664

CHROME_CANDIDATES = [
    r"C:\Program Files\Google\Chrome\Application\chrome.exe",
    r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
]


def find_chrome():
    if len(sys.argv) > 1 and os.path.exists(sys.argv[1]):
        return sys.argv[1]
    for p in CHROME_CANDIDATES:
        if os.path.exists(p):
            return p
    raise SystemExit("找不到 Chrome，请把路径作为参数传入")


def main():
    html = open(SRC, encoding="utf-8").read()
    # 全出血：去掉预览外框的圆角/阴影/灰底
    html = html.replace(
        "border-radius:56px;box-shadow:0 40px 120px rgba(0,0,0,.22);",
        "border-radius:0;box-shadow:none;")
    html = html.replace("background:#D9DAE0;", "background:#F3F3F3;")
    tmp = tempfile.mkdtemp(prefix="splash_render_")
    page = os.path.join(tmp, "splash.html")
    open(page, "w", encoding="utf-8").write(html)
    shot = os.path.join(tmp, "splash_bg.png")
    url = "file:///" + page.replace("\\", "/")
    cmd = [find_chrome(), "--headless=new", "--disable-gpu", "--hide-scrollbars",
           "--no-sandbox", "--force-device-scale-factor=1",
           "--window-size=%d,%d" % (W, H),
           "--screenshot=" + shot, "--virtual-time-budget=5000",
           "--user-data-dir=" + os.path.join(tmp, "profile"), url]
    r = subprocess.run(cmd, capture_output=True, timeout=120)
    if not os.path.exists(shot):
        raise SystemExit("截图失败: " + r.stderr.decode("utf-8", "replace")[-500:])
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    shutil.copyfile(shot, OUT)
    shutil.rmtree(tmp, ignore_errors=True)
    print("wrote", OUT, os.path.getsize(OUT))


if __name__ == "__main__":
    main()
