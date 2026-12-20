from PIL import Image, ImageDraw
import os, math

ROOT = "/downloads/peacock-mythos/android/app/src/main/res"
DENS = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}

def draw_feather(size, bg=True, glyph_scale=0.62):
    SS = 4
    W = size * SS
    img = Image.new("RGBA", (W, W), (0, 0, 0, 0))
    if bg:
        grad = Image.new("RGB", (1, W))
        top, bot = (20, 48, 58), (9, 13, 18)
        for y in range(W):
            t = y / (W - 1)
            grad.putpixel((0, y), tuple(int(top[i] + (bot[i] - top[i]) * t) for i in range(3)))
        grad = grad.resize((W, W))
        mask = Image.new("L", (W, W), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, W - 1, W - 1], radius=int(W * 0.22), fill=255)
        img.paste(grad, (0, 0), mask)
    d = ImageDraw.Draw(img)
    # مساحة الرسمة
    g = W * glyph_scale
    ox = (W - g) / 2
    oy = (W - g) / 2
    cx = W / 2
    stem_w = max(2, int(g * 0.022))
    d.line([(cx, oy + g * 0.98), (cx, oy + g * 0.40)], fill=(46, 140, 150, 255), width=stem_w)
    for i in range(12):
        t = i / 11
        y = oy + g * 0.44 + t * g * 0.48
        spread = g * (0.11 - 0.06 * t)
        col = (35, 110, 125, 200)
        d.line([(cx, y), (cx - spread, y + g * 0.035)], fill=col, width=max(2, int(g * 0.009)))
        d.line([(cx, y), (cx + spread, y + g * 0.035)], fill=col, width=max(2, int(g * 0.009)))
    ey = oy + g * 0.32
    rings = [
        (0.255, 0.215, (226, 180, 85, 255)),
        (0.205, 0.170, (34, 168, 146, 255)),
        (0.150, 0.122, (16, 58, 74, 255)),
        (0.090, 0.072, (12, 20, 28, 255)),
        (0.040, 0.032, (226, 180, 85, 255)),
    ]
    for rx, ry, col in rings:
        d.ellipse([cx - g * rx, ey - g * ry, cx + g * rx, ey + g * ry], fill=col)
    return img.resize((size, size), Image.LANCZOS)

def circle_mask(im):
    s = im.size[0]
    m = Image.new("L", (s, s), 0)
    ImageDraw.Draw(m).ellipse([0, 0, s - 1, s - 1], fill=255)
    out = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    out.paste(im, (0, 0), m)
    return out

count = 0
for name, k in DENS.items():
    folder = os.path.join(ROOT, "mipmap-" + name)
    os.makedirs(folder, exist_ok=True)
    legacy = int(48 * k)
    draw_feather(legacy).save(os.path.join(folder, "ic_launcher.png"))
    circle_mask(draw_feather(legacy)).save(os.path.join(folder, "ic_launcher_round.png"))
    fg = int(108 * k)
    draw_feather(fg, bg=False, glyph_scale=0.58).save(os.path.join(folder, "ic_launcher_foreground.png"))
    count += 3

# خلفية الأيقونة التكيفية: لون واحد دارك
bg_xml = '''<?xml version="1.0" encoding="utf-8"?>
<shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
    <solid android:color="#0b0f14" />
</shape>
'''
open(os.path.join(ROOT, "drawable/ic_launcher_background.xml"), "w", encoding="utf-8").write(bg_xml)
open(os.path.join(ROOT, "values/ic_launcher_background.xml"), "w", encoding="utf-8").write(
    '''<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="ic_launcher_background">#0b0f14</color>
</resources>
''')
print("icons:", count)
