"""Builds every OpenStream logo file from one definition of the mark.

    pip install fonttools uharfbuzz brotli resvg-py pillow
    python brand/build.py

Change the geometry or colours here, run it, and commit the results.
"""
import io
import json
import math
from pathlib import Path

import resvg_py
import uharfbuzz as hb
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
LOGO = ROOT / "brand" / "logo"
WEB = ROOT / "website"
RES = ROOT / "android" / "app" / "src" / "main" / "res"
FONT = RES / "font" / "instrument_sans.ttf"

ORANGE, INK, BONE = "#ef5a00", "#0b0b0c", "#f2f1ec"

# ── The mark ──────────────────────────────────────────────────────────────
# A lens and the two frames behind it. Every gap is the same width, and each
# frame shows less than the one before.
R, HOLE, GAP, SHOWN = 80, 32, 12, (32, 19)
MARK_W = 2 * R + sum(SHOWN) + GAP * len(SHOWN)
MARK_H = 2 * R


def n(value):
    return f"{value:.3f}".rstrip("0").rstrip(".") if "." in f"{value:.3f}" else str(value)


def disc(cx, cy, r):
    return f"M{n(cx - r)} {n(cy)}a{n(r)} {n(r)} 0 1 0 {n(2 * r)} 0a{n(r)} {n(r)} 0 1 0 {n(-2 * r)} 0Z"


def mark_paths(gap=GAP, frames=SHOWN, hole=HOLE):
    """Lens ring (even-odd), then one path per frame. Origin is top left."""
    paths, prev = [disc(R, R, R) + disc(R, R, hole)], R
    for shown in frames:
        d, wide = gap + shown, R + gap
        cx = prev + d
        a = (d * d + wide * wide - R * R) / (2 * d)
        y = math.sqrt(wide * wide - a * a)
        x, big = prev + a, int(a < d)
        paths.append(
            f"M{n(x)} {n(R - y)}A{R} {R} 0 {big} 1 {n(x)} {n(R + y)}"
            f"A{wide} {wide} 0 0 0 {n(x)} {n(R - y)}Z"
        )
        prev = cx
    return paths


LENS = disc(R, R, HOLE - 9)
MARK = "".join(mark_paths())
# Under 32px two frames blur together, so the small cut keeps one.
SMALL = "".join(mark_paths(20, (40,), 34))
SMALL_W = 2 * R + 20 + 40


def mark(x, y, h, color, live=None, d=MARK):
    lens = f'<path fill="{live}" d="{LENS}"/>' if live else ""
    return (
        f'<g transform="translate({n(x)} {n(y)}) scale({n(h / MARK_H)})">'
        f'<path fill="{color}" fill-rule="evenodd" d="{d}"/>{lens}</g>'
    )


# ── Lettering ─────────────────────────────────────────────────────────────
_faces = {}


def face(weight):
    if weight not in _faces:
        font = instantiateVariableFont(TTFont(FONT), {"wght": weight, "wdth": 100})
        buf = io.BytesIO()
        font.save(buf)
        _faces[weight] = (font, hb.Font(hb.Face(buf.getvalue())))
    return _faces[weight]


def text(string, x, y, size, color, weight=600, track=-0.03, anchor="start"):
    """Outlined text, so the files need no font. Returns (svg, width)."""
    font, shaper = face(weight)
    buf = hb.Buffer()
    buf.add_str(string)
    buf.guess_segment_properties()
    hb.shape(shaper, buf, {"kern": True})
    glyphs, order, s = font.getGlyphSet(), font.getGlyphOrder(), size / 1000
    width = sum(p.x_advance + track * 1000 for p in buf.glyph_positions) * s - track * size
    x -= {"start": 0, "middle": width / 2, "end": width}[anchor]
    pen = SVGPathPen(glyphs, ntos=lambda v: n(round(v, 2)))
    cursor = x
    for info, pos in zip(buf.glyph_infos, buf.glyph_positions):
        glyphs[order[info.codepoint]].draw(TransformPen(pen, (s, 0, 0, -s, cursor, y)))
        cursor += (pos.x_advance + track * 1000) * s
    return f'<path fill="{color}" d="{pen.getCommands()}"/>', width


# ── Output ────────────────────────────────────────────────────────────────
def svg(w, h, body, title="OpenStream"):
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {n(w)} {n(h)}" width="{n(w)}" height="{n(h)}" '
        f'role="img" aria-label="{title}">{body}</svg>\n'
    )


def write(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8", newline="\n")


def raster(source, width):
    data = bytes(resvg_py.svg_to_bytes(svg_string=source, width=width))
    return Image.open(io.BytesIO(data)).convert("RGBA")


def png(path, source, width, opaque=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    image = raster(source, width)
    (image.convert("RGB") if opaque else image).save(path, optimize=True)


def lockup(color, live):
    """Mark and name. The letters' x-height band sits on the mark's centre."""
    h = 160
    word, width = text("OpenStream", MARK_W + 44, 124, 128, color)
    return svg(MARK_W + 44 + width + 4, h, mark(0, 0, h, color, live) + word)


def tile(size, radius, mark_w=0.66, bg=ORANGE, fg=INK, small=False):
    h = size * mark_w * MARK_H / (SMALL_W if small else MARK_W)
    # Optical centring: the lens is heavier than the frames, so nudge right.
    x = (size - size * mark_w) / 2 + size * 0.008
    return svg(size, size, f'<rect width="{size}" height="{size}" rx="{n(radius)}" fill="{bg}"/>' + mark(x, (size - h) / 2, h, fg, d=SMALL if small else MARK))


def logos():
    looks = {
        "ink": (INK, None), "bone": (BONE, None), "orange": (ORANGE, None),
        "live-on-dark": (BONE, ORANGE), "live-on-light": (INK, ORANGE),
    }
    for name, (color, live) in looks.items():
        source = svg(MARK_W, MARK_H, mark(0, 0, MARK_H, color, live))
        write(LOGO / f"mark-{name}.svg", source)
        png(LOGO / "png" / f"mark-{name}.png", source, 1024)
        source = lockup(color, live)
        write(LOGO / f"openstream-{name}.svg", source)
        png(LOGO / "png" / f"openstream-{name}.png", source, 2048)
    source = tile(512, 116)
    write(LOGO / "icon.svg", source)
    png(LOGO / "png" / "icon-512.png", source, 512)
    png(LOGO / "png" / "icon-square-1024.png", tile(1024, 0), 1024, opaque=True)


def website():
    pub = WEB / "public"
    small = tile(64, 15, 0.8, small=True)
    write(pub / "favicon.svg", small)
    png(pub / "favicon.png", small, 96)
    png(pub / "apple-touch-icon.png", tile(180, 0, 0.68), 180, opaque=True)
    write(ROOT / "openstream-irl" / "web" / "favicon.svg", small)

    ico = [raster(small if s < 32 else tile(256, 56, 0.7), s) for s in (16, 24, 32, 48, 64, 128, 256)]
    ico[-1].save(
        ROOT / "tools" / "installer" / "openstream.ico",
        sizes=[i.size for i in ico], append_images=ico[:-1],
    )

    write(
        WEB / "src" / "mark.js",
        "/* Generated by brand/build.py. */\n"
        f'export const markViewBox = "0 0 {MARK_W} {MARK_H}";\n'
        f"export const markPath =\n  {json.dumps(MARK)};\n"
        f"export const lensPath =\n  {json.dumps(LENS)};\n",
    )

    font = TTFont(FONT)
    font.flavor = "woff2"
    font.save(pub / "fonts" / "instrument-sans.woff2")


def cards():
    # Link preview: the mark runs off the right edge, as a stream does.
    w, h = 1200, 630
    body = f'<rect width="{w}" height="{h}" fill="{ORANGE}"/>' + mark(590, 90, 450, INK)
    body += mark(64, 60, 50, INK) + text("OpenStream", 156, 99, 40, INK)[0]
    body += text("Your phone", 60, 424, 84, INK)[0] + text("is already", 60, 506, 84, INK)[0]
    body += text("a camera.", 60, 588, 84, INK)[0]
    source = svg(w, h, body)
    write(ROOT / "brand" / "social" / "social-card.svg", source)
    png(WEB / "public" / "social-card.png", source, w, opaque=True)

    # README header.
    w, h = 1280, 360
    body = f'<rect width="{w}" height="{h}" rx="28" fill="{INK}"/>'
    body += f'<clipPath id="c"><rect width="{w}" height="{h}" rx="28"/></clipPath><g clip-path="url(#c)">{mark(800, 40, 280, ORANGE)}</g>'
    body += text("OpenStream", 64, 190, 108, BONE)[0]
    body += text("Android cameras, live in OBS Studio.", 70, 248, 32, "#b3aea6", 500, -0.01)[0]
    source = svg(w, h, body, "OpenStream. Android cameras, live in OBS Studio.")
    write(ROOT / "brand" / "social" / "readme-header.svg", source)


def android():
    def vector(size, scale, dx, dy, layers):
        paths = "".join(
            f'\n        <path android:fillColor="{fill}" android:fillType="evenOdd"\n            android:pathData="{d}" />'
            for fill, d in layers
        )
        return (
            '<?xml version="1.0" encoding="utf-8"?>\n<!-- Generated by brand/build.py. -->\n'
            '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
            f'    android:width="{size}dp"\n    android:height="{size}dp"\n'
            f'    android:viewportWidth="{size}"\n    android:viewportHeight="{size}">\n'
            f'    <group android:scaleX="{n(scale)}" android:scaleY="{n(scale)}"\n'
            f'        android:translateX="{n(dx)}" android:translateY="{n(dy)}">{paths}\n    </group>\n</vector>\n'
        )

    def centred(size, width, layers, nudge=0.0):
        s = width / MARK_W
        return vector(size, s, (size - width) / 2 + nudge, (size - MARK_H * s) / 2, layers)

    up = lambda c: "#FF" + c[1:].upper()
    # The launcher only promises the middle 66dp of the 108dp canvas.
    write(RES / "drawable" / "ic_launcher_foreground.xml", centred(108, 58, [(up(INK), MARK)], 0.8))
    write(RES / "drawable" / "ic_launcher_monochrome.xml", centred(108, 58, [("#FFFFFFFF", MARK)], 0.8))
    write(RES / "drawable" / "ic_openstream_logo.xml", centred(72, 72, [(up(BONE), MARK), (up(ORANGE), LENS)]))
    write(RES / "drawable" / "ic_stat_openstream.xml", centred(24, 22, [("#FFFFFFFF", MARK)]))

    adaptive = lambda background: (
        '<?xml version="1.0" encoding="utf-8"?>\n<!-- Generated by brand/build.py. -->\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        f'    <background android:drawable="{background}" />\n'
        '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
        '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
        "</adaptive-icon>\n"
    )
    for name in ("ic_launcher", "ic_launcher_round"):
        write(RES / "mipmap-anydpi-v26" / f"{name}.xml", adaptive("@color/os_launcher_background"))
    for density, size in dict(mdpi=48, hdpi=72, xhdpi=96, xxhdpi=144, xxxhdpi=192).items():
        png(RES / f"mipmap-{density}" / "ic_launcher.png", tile(192, 42), size)
        png(RES / f"mipmap-{density}" / "ic_launcher_round.png", tile(192, 96, 0.62), size)

    # OpenStream-IRL flips the colours, so the two apps are easy to tell apart.
    irl = ROOT / "android" / "irl" / "src" / "main" / "res"
    write(irl / "drawable" / "ic_launcher_foreground.xml", centred(108, 58, [(up(ORANGE), MARK)], 0.8))
    write(irl / "drawable" / "ic_launcher_monochrome.xml", centred(108, 58, [("#FFFFFFFF", MARK)], 0.8))
    write(irl / "drawable" / "ic_launcher_background.xml",
          '<?xml version="1.0" encoding="utf-8"?>\n<!-- Generated by brand/build.py. -->\n'
          '<shape xmlns:android="http://schemas.android.com/apk/res/android">\n'
          f'    <solid android:color="{up(INK)}" />\n</shape>\n')
    write(irl / "mipmap-anydpi-v26" / "ic_launcher.xml", adaptive("@drawable/ic_launcher_background"))


if __name__ == "__main__":
    logos()
    website()
    cards()
    android()
    print("Brand files written.")
