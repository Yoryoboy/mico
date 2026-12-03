"""Generate Mico logo assets (SVG + Android vector drawables) from one geometry.

Geometry lives in a 512x512 design space traced from the AI-generated reference
(branding/reference.jpg). Run from anywhere: python3 branding/generate.py
"""
import math
import sys
from pathlib import Path

OUT = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent.parent

NAVY = "#1A2531"
BROWN = "#B8733A"
EAR_IN = "#96562C"
CREAM = "#F7DFC0"
EYE = "#2A1810"
TEAL = "#16C2B4"

HEAD = (250, 245, 140, 148)          # cx, cy, rx, ry
EAR = (82, 238, 58)                  # cx, cy, r
EAR_INNER = (92, 238, 37)
LOBES = [(192, 228, 60), (308, 228, 60)]
JAW = (250, 318, 90, 64)
EYES = [(204, 248, 16), (296, 248, 16)]
NOSTRILS = [(239, 287, -30), (261, 287, 30)]  # cx, cy, rotation
WAVE_C = (388, 232)
WAVE_R = [36, 64, 92]
WAVE_SPAN = 58  # degrees each side
WAVE_W = 13


def ellipse_d(cx, cy, rx, ry, cw=True):
    s = 1 if cw else 0
    return (f"M{cx - rx},{cy} A{rx},{ry} 0 1,{s} {cx + rx},{cy} "
            f"A{rx},{ry} 0 1,{s} {cx - rx},{cy} Z")


def arc_d(r):
    cx, cy = WAVE_C
    a = math.radians(WAVE_SPAN)
    x0, y0 = cx + r * math.cos(-a), cy + r * math.sin(-a)
    x1, y1 = cx + r * math.cos(a), cy + r * math.sin(a)
    return f"M{x0:.2f},{y0:.2f} A{r},{r} 0 0,1 {x1:.2f},{y1:.2f}"


def nostril_d(cx, cy, rot):
    # small rotated ellipse approximated with two arcs
    rx, ry = 8, 5
    t = math.radians(rot)
    dx, dy = rx * math.cos(t), rx * math.sin(t)
    return (f"M{cx - dx:.2f},{cy - dy:.2f} A{rx},{ry} {rot} 1,1 {cx + dx:.2f},{cy + dy:.2f} "
            f"A{rx},{ry} {rot} 1,1 {cx - dx:.2f},{cy - dy:.2f} Z")


SMILE = "M227,326 Q250,342 274,321"

# --- layered color shapes: (fill|None, stroke, d) --------------------------------
def color_layers():
    L = []
    L.append((BROWN, None, ellipse_d(EAR[0], EAR[1], EAR[2], EAR[2])))
    L.append((EAR_IN, None, ellipse_d(EAR_INNER[0], EAR_INNER[1], EAR_INNER[2], EAR_INNER[2])))
    L.append((BROWN, None, ellipse_d(*HEAD)))
    face = " ".join([ellipse_d(x, y, r, r) for x, y, r in LOBES] + [ellipse_d(*JAW)])
    L.append((CREAM, None, face))
    L.append((EYE, None, " ".join(ellipse_d(x, y, r, r) for x, y, r in EYES)))
    L.append((BROWN, None, " ".join(nostril_d(*n) for n in NOSTRILS)))
    L.append((None, (BROWN, 8), SMILE))
    for r in WAVE_R:
        L.append((None, (TEAL, WAVE_W), arc_d(r)))
    return L


def glyph_fill_d():
    """Single-colour silhouette: head + ear, eyes punched out (non-zero winding)."""
    parts = [ellipse_d(*HEAD, cw=True), ellipse_d(EAR[0], EAR[1], EAR[2], EAR[2], cw=True)]
    parts += [ellipse_d(x, y, r, r, cw=False) for x, y, r in EYES]
    return " ".join(parts)


# --- SVG --------------------------------------------------------------------------
def svg_shape(fill, stroke, d):
    if fill:
        return f'  <path fill="{fill}" d="{d}"/>'
    c, w = stroke
    return (f'  <path fill="none" stroke="{c}" stroke-width="{w}" '
            f'stroke-linecap="round" d="{d}"/>')


def write_svgs():
    body = "\n".join(svg_shape(*l) for l in color_layers())
    icon = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512">\n'
            f'  <rect width="512" height="512" rx="112" fill="{NAVY}"/>\n'
            f'  <g transform="translate(256 256) scale(0.86) translate({-CENTER[0]} {-CENTER[1]})">\n'
            f'{body}\n  </g>\n</svg>\n')
    mark = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512">\n'
            f'{body}\n</svg>\n')
    waves = "\n".join(svg_shape(None, ("currentColor", WAVE_W), arc_d(r)) for r in WAVE_R)
    glyph = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512" '
             f'fill="currentColor">\n  <path d="{glyph_fill_d()}"/>\n{waves}\n</svg>\n')
    d = OUT / "branding"
    d.mkdir(parents=True, exist_ok=True)
    (d / "mico-icon.svg").write_text(icon)
    (d / "mico-mark.svg").write_text(mark)
    (d / "mico-glyph.svg").write_text(glyph)


# --- Android vector drawables -----------------------------------------------------
def vd_shape(fill, stroke, d, ind="        "):
    if fill:
        return f'{ind}<path android:fillColor="{fill}" android:pathData="{d}" />'
    c, w = stroke
    return (f'{ind}<path android:strokeColor="{c}" android:strokeWidth="{w}" '
            f'android:strokeLineCap="round" android:pathData="{d}" />')


CENTER = (254, 245)  # visual centre of the mark (ear .. outer wave)


def vector(size_dp, viewport, scale, shapes):
    tx = viewport / 2 - CENTER[0] * scale
    ty = viewport / 2 - CENTER[1] * scale
    inner = "\n".join(vd_shape(*s) for s in shapes)
    return f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Generated from branding/ (see branding/README.md). -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="{size_dp}dp"
    android:height="{size_dp}dp"
    android:viewportWidth="{viewport}"
    android:viewportHeight="{viewport}">
    <group
        android:translateX="{tx:.3f}"
        android:translateY="{ty:.3f}"
        android:scaleX="{scale}"
        android:scaleY="{scale}">
{inner}
    </group>
</vector>
'''


def glyph_shapes(color):
    return [(color, None, glyph_fill_d())] + [(None, (color, WAVE_W), arc_d(r)) for r in WAVE_R]


def write_android():
    res = OUT / "android/app/src/main/res"
    (res / "drawable").mkdir(parents=True, exist_ok=True)
    (res / "mipmap-anydpi-v26").mkdir(parents=True, exist_ok=True)
    (res / "values").mkdir(parents=True, exist_ok=True)
    # Adaptive icon: 108dp canvas, content kept inside the 66dp safe circle.
    s = 0.145
    (res / "drawable/ic_launcher_foreground.xml").write_text(vector(108, 108, s, color_layers()))
    (res / "drawable/ic_launcher_monochrome.xml").write_text(
        vector(108, 108, s, glyph_shapes("#FFFFFFFF")))
    # Status-bar notification icon: white glyph on 24dp, ~1dp padding.
    (res / "drawable/ic_stat_mico.xml").write_text(vector(24, 24, 0.048, glyph_shapes("#FFFFFFFF")))
    adaptive = '''<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
'''
    (res / "mipmap-anydpi-v26/ic_launcher.xml").write_text(adaptive)
    (res / "mipmap-anydpi-v26/ic_launcher_round.xml").write_text(adaptive)
    (res / "values/ic_launcher_background.xml").write_text(f'''<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="ic_launcher_background">{NAVY}</color>
</resources>
''')


write_svgs()
write_android()
print("ok")
