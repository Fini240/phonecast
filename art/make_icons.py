#!/usr/bin/env python3
"""Builds every Pockdoor icon: a phone as an open door, light behind it = connected, dark = not connected.
Sources are art/pockdoor_on.svg and art/pockdoor_off.svg; art/src_on.png and art/src_off.png are those rendered at
1024 px (after changing an SVG: open it in headless Chrome at 1024x1024 and save the picture over the PNG).
Small monochrome glyphs (menu bar, status bar, themed Android icon) are drawn here to match.
Writes art/out/, then copies the files into the apps."""
import os
from PIL import Image, ImageDraw, ImageFilter, ImageEnhance
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, 'out'); os.makedirs(OUT, exist_ok=True)

def load(st):
    im = Image.open(os.path.join(HERE, f'src_{st}.png')).convert('RGB')
    return im
SRC = {st: load(st) for st in ('on', 'off')}

def rounded_mask(size, inset, radius):
    m = Image.new('L', (size * 4, size * 4), 0)
    ImageDraw.Draw(m).rounded_rectangle([inset * 4, inset * 4, (size - inset) * 4 - 1, (size - inset) * 4 - 1], radius * 4, fill=255)
    return m.resize((size, size), Image.LANCZOS)

def tile(st, size, inset_frac, radius_frac, shadow=False):
    inset = int(size * inset_frac); body = size - 2 * inset
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    mask = rounded_mask(size, inset, int(body * radius_frac))
    if shadow:
        sh = Image.new('RGBA', (size, size), (0, 0, 0, 0)); sh.putalpha(mask.point(lambda v: v * 110 // 255))
        img.alpha_composite(sh.filter(ImageFilter.GaussianBlur(size * 0.014)), (0, int(size * 0.01)))
    art = Image.new('RGBA', (size, size)); art.paste(SRC[st].resize((body, body), Image.LANCZOS), (inset, inset))
    art.putalpha(mask); img.alpha_composite(art)
    return img

def bleed(st, n, scale):
    """Full-bleed square for Android adaptive icons: the door scaled into the 66dp safe zone on its own green."""
    base = Image.new('RGB', (n, n), SRC[st].getpixel((4, 4)))
    k = int(n * scale); base.paste(SRC[st].resize((k, k), Image.LANCZOS), ((n - k) // 2, (n - k) // 2))
    return base

def glyph(size, lit, height=0.92):
    """Monochrome open door: lit = light behind the door (filled), not lit = empty. White on transparent."""
    N = 1024; m = Image.new('L', (N, N), 0); d = ImageDraw.Draw(m)
    h = N * height; w = h * 0.66; x0, y0 = (N - w) / 2, (N - h) / 2; x1, y1 = x0 + w, y0 + h; t = N * 0.085
    d.rounded_rectangle([x0, y0 + t * .5, x1, y1 - t * .5], radius=w * 0.2, fill=255)
    if not lit: d.rounded_rectangle([x0 + t, y0 + t * 1.5, x1 - t, y1 - t * 1.5], radius=w * 0.1, fill=0)
    mid = x0 + w * 0.58
    door = [(x0, y0 + t * .9), (mid, y0), (mid, y1), (x0, y1 - t * .9)]
    d.polygon(door, fill=255)
    d.polygon([(x0 + t, y0 + t * 1.7), (mid - t, y0 + t * 1.25), (mid - t, y1 - t * 1.25), (x0 + t, y1 - t * 1.7)], fill=0)
    out = Image.new('RGBA', (size, size), (255, 255, 255, 255)); out.putalpha(m.resize((size, size), Image.LANCZOS))
    return out

def save(img, *path):
    p = os.path.join(OUT, *path); os.makedirs(os.path.dirname(p), exist_ok=True); img.save(p); return p

# Mac: Apple grid (824 px body on 1024), .icns + Dock images
for st in SRC:
    big = tile(st, 1024, 100 / 1024, 0.225, shadow=True)
    save(big, 'mac', f'icon_{st}_1024.png')
    iconset = os.path.join(OUT, 'mac', f'AppIcon_{st}.iconset'); os.makedirs(iconset, exist_ok=True)
    for s in (16, 32, 128, 256, 512):
        big.resize((s, s), Image.LANCZOS).save(f'{iconset}/icon_{s}x{s}.png')
        big.resize((s * 2, s * 2), Image.LANCZOS).save(f'{iconset}/icon_{s}x{s}@2x.png')
    os.system(f'iconutil -c icns "{iconset}" -o "{OUT}/mac/AppIcon_{st}.icns"')
for s, name in ((16, 'MenuGlyph'), (32, 'MenuGlyph@2x')):
    for lit in (True, False):
        save(glyph(s, lit, 1.0), 'mac', f'{name.replace("Glyph", "Glyph" + ("On" if lit else "Off"))}.png')

# Windows .ico
os.makedirs(os.path.join(OUT, 'windows'), exist_ok=True)
for st in SRC:
    big = tile(st, 256, 0.02, 0.2)
    big.save(os.path.join(OUT, 'windows', f'phonecast_{st}.ico'), sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])

# Android: adaptive (art as background, empty foreground), legacy, themed mono, status bar
dens = {'mdpi': 1, 'hdpi': 1.5, 'xhdpi': 2, 'xxhdpi': 3, 'xxxhdpi': 4}
for d, k in dens.items():
    n = int(108 * k)
    for st in SRC:
        save(bleed(st, n, 0.66), 'android', f'mipmap-{d}', f'ic_launcher_{st}_bg.png')
        save(tile(st, int(48 * k), 0.04, 0.22), 'android', f'mipmap-{d}', f'ic_launcher_{st}.png')
    save(Image.new('RGBA', (n, n), (0, 0, 0, 0)), 'android', f'mipmap-{d}', 'ic_launcher_fg.png')
    k2 = int(n * 0.5); mono = Image.new('RGBA', (n, n), (255, 255, 255, 0)); mono.paste(glyph(k2, True), ((n - k2) // 2, (n - k2) // 2))
    save(mono, 'android', f'mipmap-{d}', 'ic_launcher_mono.png')
    save(glyph(int(24 * k), True), 'android', f'drawable-{d}', 'ic_stat_phonecast.png')
    save(glyph(int(24 * k), False), 'android', f'drawable-{d}', 'ic_stat_phonecast_off.png')

# into the apps
import shutil
ROOT = os.path.dirname(HERE)
def put(src, *dst): shutil.copyfile(os.path.join(OUT, src), os.path.join(ROOT, *dst))
put('mac/AppIcon_on.icns', 'mac/Resources/AppIcon.icns')
for st, S in (('on', 'On'), ('off', 'Off')):
    put(f'mac/icon_{st}_1024.png', f'mac/Resources/Dock{S}.png')
    for x in ('', '@2x'): put(f'mac/MenuGlyph{S}{x}.png', f'mac/Resources/MenuGlyph{S}{x}.png')
    put(f'windows/phonecast_{st}.ico', f'windows/PhoneCast/phonecast_{st}.ico')
    tile(st, 256, 0.02, 0.2).save(os.path.join(ROOT, f'linux/PhoneCast/Assets/icon_{st}.png'))
    glyph(32, st == 'on').save(os.path.join(ROOT, f'linux/PhoneCast/Assets/tray_{st}.png'))
for d in dens:
    for f in sorted(os.listdir(os.path.join(OUT, 'android', f'mipmap-{d}'))): put(f'android/mipmap-{d}/{f}', f'android/app/src/main/res/mipmap-{d}/{f}')
    for f in ('ic_stat_phonecast.png', 'ic_stat_phonecast_off.png'): put(f'android/drawable-{d}/{f}', f'android/app/src/main/res/drawable-{d}/{f}')
    put(f'android/mipmap-{d}/ic_launcher_on.png', f'android/quest/src/main/res/mipmap-{d}/ic_launcher.png')
    put(f'android/drawable-{d}/ic_stat_phonecast.png', f'android/quest/src/main/res/drawable-{d}/ic_stat_phonecast.png')
print('done')
