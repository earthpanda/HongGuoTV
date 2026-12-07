"""Single source of geometry for the HongGuoTV mark (tvOS-style).
Writes icon.svg, banner.svg and, with --android <res>, the adaptive-icon VectorDrawables."""
import math, os, sys

OUT = sys.argv[1]

# ---- palette ----
BG_STOPS = [(0, "#FF6B6B"), (0.5, "#F5303F"), (1, "#D40F33")]
SHADOW = "#6A0014"
WHITE = "#FFFFFF"

# ---- geometry, 108 x 108 viewport, glyph inside the 66dp safe circle ----
CX, CY, R = 54.0, 60.5, 18.5
GS, GP = 1.12, (54.0, 53.5)  # icon-only glyph scale about the glyph centre
STEM = "M54.6,42.6L56.2,36.4"
LEAF = "M56.2,37.2C58.6,30.4 64.6,27 71.6,28.4C69.2,35.2 63.2,38.8 56.2,37.2Z"

def rounded_triangle(pts, rc):
    """Path for a triangle with circular-ish rounded corners (quadratic joins)."""
    n = len(pts); d = ""
    for i in range(n):
        p0, p1, p2 = pts[i - 1], pts[i], pts[(i + 1) % n]
        def toward(a, b, t):
            L = math.dist(a, b); return (a[0] + (b[0] - a[0]) * t / L, a[1] + (b[1] - a[1]) * t / L)
        a = toward(p1, p0, rc); b = toward(p1, p2, rc)
        d += ("M" if i == 0 else "L") + f"{a[0]:.2f},{a[1]:.2f}Q{p1[0]:.2f},{p1[1]:.2f} {b[0]:.2f},{b[1]:.2f}"
    return d + "Z"

# play mark: optical centre nudged right of the fruit centre
H = 17.0; W_ = H * 0.88; ox = CX + 1.6
PLAY = rounded_triangle([(ox - W_/2, CY - H/2), (ox + W_/2, CY), (ox - W_/2, CY + H/2)], 2.4)

def circle(cx, cy, r):
    return f"M{cx-r:g},{cy:g}a{r:g},{r:g} 0 1,0 {2*r:g},0a{r:g},{r:g} 0 1,0 {-2*r:g},0Z"

FRUIT = circle(CX, CY, R) + PLAY  # evenOdd punches the play mark out

def svg_defs(prefix=""):
    stops = "".join(f'<stop offset="{o}" stop-color="{c}"/>' for o, c in BG_STOPS)
    return f'''<linearGradient id="{prefix}bg" x1="0" y1="0" x2="0" y2="1">{stops}</linearGradient>
    <linearGradient id="{prefix}sheen" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0" stop-color="#fff" stop-opacity="0.16"/><stop offset="0.55" stop-color="#fff" stop-opacity="0"/></linearGradient>
    <filter id="{prefix}soft" x="-40%" y="-40%" width="180%" height="180%">
      <feGaussianBlur in="SourceAlpha" stdDeviation="3.2"/>
      <feOffset dy="3.4" result="b"/>
      <feFlood flood-color="{SHADOW}" flood-opacity="0.42"/><feComposite in2="b" operator="in" result="s"/>
      <feMerge><feMergeNode in="s"/><feMergeNode in="SourceGraphic"/></feMerge>
    </filter>'''

def glyph_svg():
    return (f'<g filter="url(#soft)" fill="{WHITE}">'
            f'<path fill-rule="evenodd" d="{FRUIT}"/>'
            f'<path d="{STEM}" stroke="{WHITE}" stroke-width="3" stroke-linecap="round" fill="none"/>'
            f'<path d="{LEAF}"/></g>')

icon = f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" width="108" height="108">
  <defs>{svg_defs()}</defs>
  <rect width="108" height="108" fill="url(#bg)"/>
  <rect width="108" height="108" fill="url(#sheen)"/>
  <g transform="translate({GP[0]},{GP[1]}) scale({GS}) translate({-GP[0]},{-GP[1]})">{glyph_svg()}</g>
</svg>
'''

# ---- banner 320x180: tvOS-style centred lockup ----
WORD = [  # custom rounded lettering on a 100-unit em, 红 then 果
    "M26,6L10,30L28,30", "M34,22L9,60L35,54", "M10,86L36,76",
    "M46,16H90", "M68,16V82", "M42,84H94",
]
GUO = ["M20,6H82V50H20Z", "M51,6V50M20,28H82", "M8,64H94", "M51,50V96", "M46,68L14,92", "M56,68L88,92"]
def word_paths():
    a = "".join(f'<path d="{d}"/>' for d in WORD)
    b = "".join(f'<path d="{d}"/>' for d in GUO)
    t = "".join(f'<path d="{d}"/>' for d in TV)
    return a + f'<g transform="translate(112,0)">{b}</g><g transform="translate(224,0)">{t}</g>'

# lockup: glyph (scaled) | 红果TV, with TV drawn on the same em, stroke and size as the Chinese
TV = ["M4,10H60M32,10V94", "M74,10L105,94L136,10"]
WORD_W = 224 + 136               # 红 + 果 advance, then TV
gs = 1.8                         # glyph scale: glyph spans x 35.5..72.5, y 27.9..79 in icon units
gw, gh = (72.5 - 35.5) * gs, (79 - 27.9) * gs
ws = 0.44                        # wordmark scale on the 100-unit em
ww, wh = WORD_W * ws, 98 * ws
gap1 = 16
total = gw + gap1 + ww
x0 = (320 - total) / 2
gx, gy = x0 - 35.5 * gs, 90 - (27.9 + gh / gs / 2) * gs
wx, wy = x0 + gw + gap1, 90 - wh / 2 + 2

banner = f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 320 180" width="320" height="180">
  <defs>{svg_defs()}
    <filter id="tsoft" x="-20%" y="-40%" width="140%" height="180%">
      <feGaussianBlur in="SourceAlpha" stdDeviation="3"/><feOffset dy="3" result="b"/>
      <feFlood flood-color="{SHADOW}" flood-opacity="0.35"/><feComposite in2="b" operator="in" result="s"/>
      <feMerge><feMergeNode in="s"/><feMergeNode in="SourceGraphic"/></feMerge>
    </filter>
  </defs>
  <rect width="320" height="180" fill="url(#bg)"/>
  <rect width="320" height="180" fill="url(#sheen)"/>
  <g transform="translate({gx:.2f},{gy:.2f}) scale({gs})">{glyph_svg()}</g>
  <g filter="url(#tsoft)">
    <g fill="none" stroke="{WHITE}" stroke-width="11" stroke-linecap="round" stroke-linejoin="round"
       transform="translate({wx:.2f},{wy:.2f}) scale({ws})">{word_paths()}</g>
  </g>
</svg>
'''
open(os.path.join(OUT, "icon.svg"), "w").write(icon)
open(os.path.join(OUT, "banner.svg"), "w").write(banner)

# ---- Android VectorDrawables ----
if "--android" in sys.argv:
    res = sys.argv[sys.argv.index("--android") + 1]
    HDR = ('<?xml version="1.0" encoding="utf-8"?>\n'
           '<!-- Generated by design/brand/brand.py. Edit the script, then regenerate. -->\n'
           '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
           '    xmlns:aapt="http://schemas.android.com/aapt"\n'
           '    android:width="108dp" android:height="108dp"\n'
           '    android:viewportWidth="108" android:viewportHeight="108">\n')
    def argb(hexrgb, a=1.0): return f"#{round(a*255):02X}{hexrgb[1:]}"
    def grad(attr, kind, geo, stops):
        items = "".join(f'                <item android:offset="{o}" android:color="{c}" />\n' for o, c in stops)
        return (f'        <aapt:attr name="android:{attr}">\n'
                f'            <gradient android:type="{kind}" {geo}>\n{items}'
                f'            </gradient>\n        </aapt:attr>\n')
    bg = HDR + ('    <path android:pathData="M0,0H108V108H0Z">\n'
                + grad("fillColor", "linear", 'android:startX="54" android:startY="0" android:endX="54" android:endY="108"',
                       [(o, argb(c)) for o, c in BG_STOPS]) + '    </path>\n'
                '    <path android:pathData="M0,0H108V108H0Z">\n'
                + grad("fillColor", "linear", 'android:startX="54" android:startY="0" android:endX="54" android:endY="59.4"',
                       [(0, "#29FFFFFF"), (1, "#00FFFFFF")]) + '    </path>\n</vector>\n')
    # VectorDrawable has no blur: fake the soft drop shadow with a radial falloff under the fruit.
    sr = R + 5.5; edge = R / sr
    shadow = ('    <path android:pathData="' + circle(CX, CY + 3.4, sr) + '">\n'
              + grad("fillColor", "radial", f'android:centerX="{CX}" android:centerY="{CY+3.4}" android:gradientRadius="{sr}"',
                     [(0, argb(SHADOW, .40)), (round(edge - .12, 3), argb(SHADOW, .40)), (round(edge + .06, 3), argb(SHADOW, .16)), (1, argb(SHADOW, 0))])
              + '    </path>\n')
    leaf_shadow = (f'    <group android:translateY="2.4">\n'
                   f'        <path android:pathData="{LEAF}" android:fillColor="{argb(SHADOW, .22)}" />\n    </group>\n')
    def glyph(color):
        return (f'    <path android:pathData="{FRUIT}" android:fillColor="{color}" android:fillType="evenOdd" />\n'
                f'    <path android:pathData="{STEM}" android:strokeColor="{color}" android:strokeWidth="3" android:strokeLineCap="round" />\n'
                f'    <path android:pathData="{LEAF}" android:fillColor="{color}" />\n')
    G0 = f'<group android:pivotX="{GP[0]}" android:pivotY="{GP[1]}" android:scaleX="{GS}" android:scaleY="{GS}">\n'
    fg = HDR + G0 + shadow + leaf_shadow + glyph("#FFFFFFFF") + '</group>\n</vector>\n'
    mono = HDR + G0 + glyph("#FF000000") + '</group>\n</vector>\n'

    d = os.path.join(res, "drawable")
    open(os.path.join(d, "ic_launcher_background.xml"), "w").write(bg)
    open(os.path.join(d, "ic_launcher_foreground.xml"), "w").write(fg)
    open(os.path.join(d, "ic_launcher_monochrome.xml"), "w").write(mono)
print("ok")
