"""The app's icons and pictures from the Movixio logo (logo.png next to this file: the lettering on a dark round).

Writes into app/src/movixio/res:
  drawable-<dpi>/ic_mx_fg.png       the adaptive icon's front: the lettering inside the 66dp safe circle (also the
                                    themed icon of Android 13+, which uses its shape)
  mipmap-<dpi>/ic_mx_launcher.png   the icon of Android before 8 (a rounded square), and its round one
  drawable-xhdpi/lampa_logo_round.png  the logo while the app starts (and the TV channel's picture)
  drawable[-xhdpi|-xxxhdpi]/lampa_banner.png  the Android TV banner
The adaptive icon's back is drawable/ic_mx_bg.xml (the logo's dark colour).

Run: python movixio/make_icons.py
"""
import os

from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(HERE, '..', 'app', 'src', 'movixio', 'res')
BG = (9, 8, 13)  # the logo's ground (#09080D)
SS = 4           # supersampling of the shapes
DPI = {'mdpi': 1, 'hdpi': 1.5, 'xhdpi': 2, 'xxhdpi': 3, 'xxxhdpi': 4}


def wordmark(path):
    """The logo's lettering alone: transparent where the logo's ground was, its edges kept soft."""
    src = Image.open(path).convert('RGB')
    w, h = src.size
    px = src.load()
    xs, ys = [], []
    for y in range(h):
        for x in range(w):
            if max(px[x, y]) > 60:
                xs.append(x)
                ys.append(y)
    crop = src.crop((min(xs) - 3, min(ys) - 3, max(xs) + 4, max(ys) + 4))
    out = Image.new('RGBA', crop.size)
    cp = crop.load()
    op = out.load()
    for y in range(crop.size[1]):
        for x in range(crop.size[0]):
            r, g, b = cp[x, y]
            m = max(r, g, b)
            a = 0.0 if m < 22 else min(1.0, (m - 14) / 238.0)
            if a <= 0:
                op[x, y] = (0, 0, 0, 0)
                continue
            col = [min(255, max(0, round((c - (1 - a) * bc) / a))) for c, bc in zip((r, g, b), BG)]
            op[x, y] = (col[0], col[1], col[2], round(a * 255))
    return out


WM = wordmark(os.path.join(HERE, 'logo.png'))


def shrink(img, size):
    """Resize with the transparency premultiplied (no dark fringes at soft edges)."""
    return img.convert('RGBa').resize(size, Image.LANCZOS).convert('RGBA')


def ground(size, shape, margin=0.0, radius=0.0):
    """The dark ground: 'full', 'circle' or 'rounded' (margin and radius in output pixels), drawn supersampled."""
    w, h = size
    big = Image.new('RGBA', (w * SS, h * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(big)
    m = margin * SS
    box = [m, m, w * SS - m - 1, h * SS - m - 1]
    if shape == 'full':
        d.rectangle([0, 0, w * SS, h * SS], fill=BG + (255,))
    elif shape == 'circle':
        d.ellipse(box, fill=BG + (255,))
    elif shape == 'rounded':
        d.rounded_rectangle(box, radius=radius * SS, fill=BG + (255,))
    return shrink(big, size)


def picture(size, width, shape=None, margin=0.0, radius=0.0):
    """The lettering, `width` pixels wide, in the middle of a picture of `size` (on the ground `shape`, or clear)."""
    w, h = size
    img = ground(size, shape, margin, radius) if shape else Image.new('RGBA', size, (0, 0, 0, 0))
    ww = round(width)
    wh = round(WM.size[1] * ww / WM.size[0])
    img.alpha_composite(shrink(WM, (ww, wh)), ((w - ww) // 2, (h - wh) // 2))
    return img


def save(img, *parts, rgb=False):
    path = os.path.join(RES, *parts)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    (img.convert('RGB') if rgb else img).save(path, optimize=True)
    print(os.path.relpath(path, os.path.join(HERE, '..')), img.size, os.path.getsize(path))


if __name__ == '__main__':
    for dpi, k in DPI.items():
        # adaptive front: 108dp, the lettering 62dp wide (its ends stay inside the 66dp circle every launcher shows)
        s = round(108 * k)
        save(picture((s, s), 62 * k), 'drawable-' + dpi, 'ic_mx_fg.png')
        # before Android 8: a rounded square and a round icon, 48dp with a 2dp clear edge
        s = round(48 * k)
        e = 2 * k
        save(picture((s, s), (s - 2 * e) * 0.80, 'rounded', e, (s - 2 * e) * 0.19), 'mipmap-' + dpi, 'ic_mx_launcher.png')
        save(picture((s, s), (s - 2 * e) * 0.76, 'circle', e), 'mipmap-' + dpi, 'ic_mx_launcher_round.png')
    # the start screen's logo (110dp at xhdpi): the round logo itself
    save(picture((220, 220), 202 * 0.86, 'circle', 9), 'drawable-xhdpi', 'lampa_logo_round.png')
    # Android TV banner (320x180dp)
    for folder, k in (('drawable', 1), ('drawable-xhdpi', 1), ('drawable-xxxhdpi', 2)):
        save(picture((320 * k, 180 * k), 320 * k * 0.66, 'full'), folder, 'lampa_banner.png', rgb=True)
