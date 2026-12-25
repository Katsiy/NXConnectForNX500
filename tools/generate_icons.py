#!/usr/bin/env python3
"""
Generate cohesive NXConnect app icons for Android, iOS, and Windows.
Renders at 2048x2048 (supersampled) with Pillow for razor-sharp anti-aliasing,
zero trademark text, and proper Android adaptive safe-zone math.
"""
from __future__ import annotations

import json
import math
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter

ROOT = Path(r"C:\DsNX")
ANDROID_RES = ROOT / "NXConnect" / "app" / "src" / "main" / "res"
IOS_APPICON = ROOT / "iosApp" / "NXConnect" / "Resources" / "Assets.xcassets" / "AppIcon.appiconset"
WIN_RES = ROOT / "NXConnect" / "desktop" / "src" / "main" / "resources"

S = 2048  # Master supersample size


def lerp(a: float, b: float, t: float) -> float:
    return a + (b - a) * t


def lerp_color(c1: tuple[int, int, int], c2: tuple[int, int, int], t: float) -> tuple[int, int, int]:
    return (
        int(lerp(c1[0], c2[0], t)),
        int(lerp(c1[1], c2[1], t)),
        int(lerp(c1[2], c2[2], t)),
    )


def make_vertical_gradient(w: int, h: int, top_rgb, bot_rgb, alpha: int = 255) -> Image.Image:
    grad = Image.new("RGBA", (w, h))
    px = grad.load()
    denom = max(h - 1, 1)
    for y in range(h):
        c = lerp_color(top_rgb, bot_rgb, y / denom)
        row_color = (c[0], c[1], c[2], alpha)
        for x in range(w):
            px[x, y] = row_color
    return grad


def make_horizontal_gradient(w: int, h: int, left_rgb, right_rgb) -> Image.Image:
    grad = Image.new("RGBA", (w, h))
    px = grad.load()
    denom = max(w - 1, 1)
    for x in range(w):
        c = lerp_color(left_rgb, right_rgb, x / denom)
        col_color = (c[0], c[1], c[2], 255)
        for y in range(h):
            px[x, y] = col_color
    return grad


def rounded_mask(size: tuple[int, int], radius: float) -> Image.Image:
    mask = Image.new("L", size, 0)
    d = ImageDraw.Draw(mask)
    d.rounded_rectangle([0, 0, size[0] - 1, size[1] - 1], radius=radius, fill=255)
    return mask


def render_background(size: int = S) -> Image.Image:
    """Matte obsidian base with a subtle warm studio radial lift at upper-left."""
    base = Image.new("RGBA", (size, size), (20, 20, 22, 255))
    glow = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    cx, cy = int(size * 0.34), int(size * 0.24)
    max_r = int(size * 0.85)
    steps = 40
    for i in range(steps, 0, -1):
        t = i / steps
        r = int(max_r * t)
        a = int(34 * ((1.0 - t) ** 2.1))
        gd.ellipse([cx - r, cy - r, cx + r, cy + r], fill=(64, 58, 54, a))
    base = Image.alpha_composite(base, glow)
    # Subtle warm terracotta ambient vignette near bottom-right
    glow2 = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    g2d = ImageDraw.Draw(glow2)
    cx2, cy2 = int(size * 0.72), int(size * 0.78)
    max_r2 = int(size * 0.65)
    for i in range(steps, 0, -1):
        t = i / steps
        r = int(max_r2 * t)
        a = int(20 * ((1.0 - t) ** 2.4))
        g2d.ellipse([cx2 - r, cy2 - r, cx2 + r, cy2 + r], fill=(179, 79, 34, a))
    return Image.alpha_composite(base, glow2)


def draw_camera_mark(canvas_size: int = S, scale: float = 0.68, monochrome: bool = False) -> Image.Image:
    """
    Draws an ultra-clean NX500-inspired mirrorless camera mark on a transparent RGBA canvas.
    `scale` sets the camera body width as a fraction of `canvas_size`.
    """
    layer = Image.new("RGBA", (canvas_size, canvas_size), (0, 0, 0, 0))
    cx = canvas_size / 2.0
    cy = canvas_size / 2.0 + canvas_size * 0.012

    bw = canvas_size * scale
    bh = bw * 0.635
    x0 = cx - bw / 2.0
    y0 = cy - bh / 2.0
    x1 = cx + bw / 2.0
    y1 = cy + bh / 2.0
    br = bw * 0.105

    top_h = bh * 0.255
    top_y1 = y0 + top_h

    # Mode dial on top-left (classic rangefinder/mirrorless step)
    dial_w = bw * 0.155
    dial_h = bh * 0.068
    dial_x0 = x0 + bw * 0.088
    dial_x1 = dial_x0 + dial_w
    dial_y0 = y0 - dial_h * 0.80
    dial_y1 = y0 + dial_h * 0.55

    # Shutter button on top-left-center (with signature terracotta ring)
    shut_w = bw * 0.115
    shut_h = bh * 0.048
    shut_x0 = x0 + bw * 0.275
    shut_x1 = shut_x0 + shut_w
    shut_y0 = y0 - shut_h * 0.62
    shut_y1 = y0 + shut_h * 0.55

    # Lens center shifted slightly right of center (authentic NX500 silhouette)
    lcx = cx + bw * 0.055
    lcy = cy + bh * 0.042
    r_outer = bh * 0.445
    r_bezel = bh * 0.398
    r_ring = bh * 0.348
    r_glass = bh * 0.285

    if monochrome:
        # Clean pure-white Material You monochrome silhouette with knocked-out lens core
        d = ImageDraw.Draw(layer)
        # Dial + shutter
        d.rounded_rectangle([dial_x0, dial_y0, dial_x1, dial_y1], radius=dial_h * 0.35, fill=(255, 255, 255, 255))
        d.rounded_rectangle([shut_x0, shut_y0, shut_x1, shut_y1], radius=shut_h * 0.4, fill=(255, 255, 255, 255))
        # Main body
        d.rounded_rectangle([x0, y0, x1, y1], radius=br, fill=(255, 255, 255, 255))
        # Knock out top seam + lens opening + AF lamp dot for unmistakable camera read
        seam_h = max(int(bh * 0.025), 6)
        d.line([(x0 + bw * 0.03, top_y1), (x1 - bw * 0.03, top_y1)], fill=(0, 0, 0, 0), width=seam_h)
        d.ellipse([lcx - r_outer * 1.03, lcy - r_outer * 1.03, lcx + r_outer * 1.03, lcy + r_outer * 1.03], fill=(0, 0, 0, 0))
        d.ellipse([lcx - r_bezel * 0.96, lcy - r_bezel * 0.96, lcx + r_bezel * 0.96, lcy + r_bezel * 0.96], fill=(255, 255, 255, 255))
        d.ellipse([lcx - r_glass * 0.92, lcy - r_glass * 0.92, lcx + r_glass * 0.92, lcy + r_glass * 0.92], fill=(0, 0, 0, 0))
        d.ellipse([lcx - r_glass * 0.38, lcy - r_glass * 0.38, lcx + r_glass * 0.38, lcy + r_glass * 0.38], fill=(255, 255, 255, 255))
        # AF dot knock-out
        af_x, af_y, af_r = x0 + bw * 0.24, y0 + top_h * 0.50, bh * 0.042
        d.ellipse([af_x - af_r, af_y - af_r, af_x + af_r, af_y + af_r], fill=(0, 0, 0, 0))
        return layer

    # ---- Soft ground drop shadow under camera body ----
    shadow = Image.new("RGBA", (canvas_size, canvas_size), (0, 0, 0, 0))
    sd = ImageDraw.Draw(shadow)
    sy_off = bh * 0.065
    sd.rounded_rectangle(
        [x0 + bw * 0.015, y0 + sy_off, x1 - bw * 0.015, y1 + sy_off],
        radius=br,
        fill=(0, 0, 0, 145),
    )
    sd.ellipse(
        [lcx - r_outer * 1.02, lcy - r_outer * 1.02 + sy_off * 0.85,
         lcx + r_outer * 1.02, lcy + r_outer * 1.02 + sy_off * 0.85],
        fill=(0, 0, 0, 120),
    )
    shadow = shadow.filter(ImageFilter.GaussianBlur(radius=canvas_size * 0.026))
    layer = Image.alpha_composite(layer, shadow)

    # ---- Top-left knurled mode dial ----
    d = ImageDraw.Draw(layer)
    dial_img = make_horizontal_gradient(
        int(dial_x1 - dial_x0) + 2,
        int(dial_y1 - dial_y0) + 2,
        (178, 178, 172),
        (238, 238, 233),
    )
    dial_mask = rounded_mask(dial_img.size, dial_h * 0.35)
    layer.paste(dial_img, (int(dial_x0), int(dial_y0)), dial_mask)
    # Subtle knurl ticks on dial
    kd = ImageDraw.Draw(layer)
    n_ticks = 9
    for i in range(1, n_ticks):
        tx = dial_x0 + (dial_x1 - dial_x0) * (i / n_ticks)
        kd.line([(tx, dial_y0 + dial_h * 0.14), (tx, y0 - dial_h * 0.02)], fill=(120, 120, 118, 145), width=max(int(bw * 0.004), 2))

    # ---- Shutter button with signature terracotta collar ----
    collar_pad = bw * 0.012
    kd.rounded_rectangle(
        [shut_x0 - collar_pad, shut_y0 + shut_h * 0.25, shut_x1 + collar_pad, y0 + shut_h * 0.35],
        radius=shut_h * 0.35,
        fill=(232, 141, 90, 255),
    )
    shut_img = make_horizontal_gradient(
        int(shut_x1 - shut_x0) + 2,
        int(shut_y1 - shut_y0) + 2,
        (215, 215, 210),
        (248, 248, 244),
    )
    shut_mask = rounded_mask(shut_img.size, shut_h * 0.48)
    layer.paste(shut_img, (int(shut_x0), int(shut_y0)), shut_mask)

    # ---- Main camera body (matte dark graphite leatherette + subtle grip shading) ----
    body_w = int(x1 - x0) + 2
    body_h = int(y1 - y0) + 2
    body_mask = rounded_mask((body_w, body_h), br)

    body = make_vertical_gradient(body_w, body_h, (49, 49, 54), (27, 27, 30))
    # Subtle grip highlight on left edge (ergonomic contour like NX500)
    grip = Image.new("RGBA", (body_w, body_h), (0, 0, 0, 0))
    gd = ImageDraw.Draw(grip)
    gx1 = int(body_w * 0.205)
    for x in range(gx1):
        t = x / max(gx1 - 1, 1)
        bell = math.sin(t * math.pi)
        a = int(34 * bell)
        gd.line([(x, int(top_h)), (x, body_h)], fill=(255, 255, 255, a))
    # Slight shadow trough separating grip
    trough_x = int(body_w * 0.215)
    for dx in range(-int(body_w * 0.02), int(body_w * 0.02)):
        tx = trough_x + dx
        if 0 <= tx < body_w:
            t = 1.0 - abs(dx) / (body_w * 0.02)
            gd.line([(tx, int(top_h)), (tx, body_h)], fill=(0, 0, 0, int(48 * t * t)))
    body = Image.alpha_composite(body, grip)

    # ---- Signature brushed warm-silver top plate ----
    plate_h = int(top_h) + 2
    plate = make_vertical_gradient(body_w, plate_h, (246, 246, 241), (206, 206, 200))
    # Fine horizontal metallic sheen across top plate
    sheen = Image.new("RGBA", (body_w, plate_h), (0, 0, 0, 0))
    shd = ImageDraw.Draw(sheen)
    for x in range(body_w):
        t = x / max(body_w - 1, 1)
        wave = math.exp(-((t - 0.30) / 0.24) ** 2) * 32 - math.exp(-((t - 0.88) / 0.18) ** 2) * 18
        if wave >= 0:
            shd.line([(x, 0), (x, plate_h)], fill=(255, 255, 255, int(wave)))
        else:
            shd.line([(x, 0), (x, plate_h)], fill=(40, 40, 42, int(-wave)))
    plate = Image.alpha_composite(plate, sheen)
    body.paste(plate, (0, 0), plate)

    # Thin crisp bottom silver trim rail (NX500 signature!)
    trim_h = max(int(body_h * 0.048), 4)
    trim = make_vertical_gradient(body_w, trim_h, (186, 186, 180), (144, 144, 140))
    body.paste(trim, (0, body_h - trim_h), trim)

    # Crisp horizontal parting line under top plate
    bd = ImageDraw.Draw(body)
    bd.line([(0, int(top_h)), (body_w, int(top_h))], fill=(18, 18, 20, 210), width=max(int(body_h * 0.008), 3))
    bd.line([(0, body_h - trim_h), (body_w, body_h - trim_h)], fill=(12, 12, 14, 175), width=max(int(body_h * 0.006), 2))

    # Hairline outer rim highlight on body (crisp separation on dark backgrounds)
    bd.rounded_rectangle(
        [1, 1, body_w - 2, body_h - 2],
        radius=br,
        outline=(255, 255, 255, 42),
        width=max(int(bw * 0.0045), 3),
    )

    # Composite masked body onto main layer
    layer.paste(body, (int(x0), int(y0)), body_mask)

    # ---- Top-plate accents: AF illuminator + terracotta wireless/record dot ----
    ld = ImageDraw.Draw(layer)
    # Left AF assist lamp
    af_x = x0 + bw * 0.242
    af_y = y0 + top_h * 0.50
    af_r = bh * 0.042
    ld.ellipse([af_x - af_r, af_y - af_r, af_x + af_r, af_y + af_r], fill=(42, 42, 46, 255), outline=(145, 145, 142, 255), width=max(int(bw * 0.004), 2))
    ld.ellipse([af_x - af_r * 0.48, af_y - af_r * 0.48, af_x + af_r * 0.48, af_y + af_r * 0.48], fill=(18, 18, 22, 255))

    # Iconic warm terracotta status / connect indicator dot (top right, like Leica red dot!)
    dot_x = x1 - bw * 0.105
    dot_y = y0 + top_h * 0.50
    dot_r = bh * 0.048
    ld.ellipse([dot_x - dot_r * 1.15, dot_y - dot_r * 1.15, dot_x + dot_r * 1.15, dot_y + dot_r * 1.15], fill=(130, 52, 20, 255))
    ld.ellipse([dot_x - dot_r, dot_y - dot_r, dot_x + dot_r, dot_y + dot_r], fill=(232, 141, 90, 255))
    ld.ellipse([dot_x - dot_r * 0.52, dot_y - dot_r * 0.62, dot_x + dot_r * 0.08, dot_y - dot_r * 0.02], fill=(255, 222, 198, 210))

    # ---- Central Lens Assembly ----
    # Lens drop shadow onto body
    lsh = Image.new("RGBA", (canvas_size, canvas_size), (0, 0, 0, 0))
    lshd = ImageDraw.Draw(lsh)
    lshd.ellipse(
        [lcx - r_outer * 1.07, lcy - r_outer * 1.03 + bh * 0.025,
         lcx + r_outer * 1.07, lcy + r_outer * 1.09 + bh * 0.025],
        fill=(0, 0, 0, 165),
    )
    lsh = lsh.filter(ImageFilter.GaussianBlur(radius=bw * 0.018))
    layer = Image.alpha_composite(layer, lsh)

    # Outer bayonet mount base (silver machined lip)
    ld = ImageDraw.Draw(layer)
    ld.ellipse(
        [lcx - r_outer, lcy - r_outer, lcx + r_outer, lcy + r_outer],
        fill=(218, 218, 212, 255),
        outline=(95, 95, 98, 255),
        width=max(int(bw * 0.004), 2),
    )
    # Dark anodized stepped barrel
    ld.ellipse(
        [lcx - r_outer * 0.945, lcy - r_outer * 0.945, lcx + r_outer * 0.945, lcy + r_outer * 0.945],
        fill=(26, 26, 30, 255),
    )
    # Outer metallic bevel ring
    ld.ellipse(
        [lcx - r_bezel, lcy - r_bezel, lcx + r_bezel, lcy + r_bezel],
        fill=(48, 48, 54, 255),
        outline=(118, 118, 124, 190),
        width=max(int(bw * 0.006), 3),
    )
    # Inner stepped matte ring
    ld.ellipse(
        [lcx - r_ring, lcy - r_ring, lcx + r_ring, lcy + r_ring],
        fill=(18, 18, 22, 255),
        outline=(74, 74, 80, 220),
        width=max(int(bw * 0.005), 3),
    )
    # Terracotta-accented focus-ring hairline arc (subtle signature touch)
    arc_r = (r_bezel + r_ring) * 0.50
    ld.arc(
        [lcx - arc_r, lcy - arc_r, lcx + arc_r, lcy + arc_r],
        start=215,
        end=295,
        fill=(232, 141, 90, 200),
        width=max(int(bw * 0.008), 4),
    )

    # Deep multi-coated optical glass element
    g_size = int(r_glass * 2) + 4
    glass = Image.new("RGBA", (g_size, g_size), (0, 0, 0, 0))
    gc = g_size / 2.0
    # Solid deep blue-charcoal optical cavity
    cavity = Image.new("RGBA", (g_size, g_size), (0, 0, 0, 0))
    ImageDraw.Draw(cavity).ellipse([2, 2, g_size - 3, g_size - 3], fill=(9, 13, 19, 255))
    glass = Image.alpha_composite(glass, cavity)

    # Smooth multi-coated lens AR sheen (real alpha_composite + Gaussian blur — never overlapping discs!)
    ar_teal = Image.new("RGBA", (g_size, g_size), (0, 0, 0, 0))
    rx, ry = gc - r_glass * 0.30, gc + r_glass * 0.28
    tr = r_glass * 0.58
    ImageDraw.Draw(ar_teal).ellipse([rx - tr, ry - tr, rx + tr, ry + tr], fill=(40, 152, 168, 128))
    ar_teal = ar_teal.filter(ImageFilter.GaussianBlur(radius=r_glass * 0.34))
    glass = Image.alpha_composite(glass, ar_teal)

    ar_amber = Image.new("RGBA", (g_size, g_size), (0, 0, 0, 0))
    ax, ay = gc + r_glass * 0.28, gc - r_glass * 0.24
    ar = r_glass * 0.50
    ImageDraw.Draw(ar_amber).ellipse([ax - ar, ay - ar, ax + ar, ay + ar], fill=(232, 134, 78, 118))
    ar_amber = ar_amber.filter(ImageFilter.GaussianBlur(radius=r_glass * 0.32))
    glass = Image.alpha_composite(glass, ar_amber)

    # Subtle 6-blade iris inside the lens
    iris_r = r_glass * 0.72
    inner_r = r_glass * 0.36
    iris_overlay = Image.new("RGBA", (g_size, g_size), (0, 0, 0, 0))
    idraw = ImageDraw.Draw(iris_overlay)
    for k in range(6):
        ang = math.radians(k * 60 + 20)
        p1 = (gc + math.cos(ang) * inner_r, gc + math.sin(ang) * inner_r)
        p2 = (gc + math.cos(ang) * iris_r, gc + math.sin(ang) * iris_r)
        idraw.line([p1, p2], fill=(220, 226, 232, 62), width=max(int(bw * 0.0045), 2))
    glass = Image.alpha_composite(glass, iris_overlay)

    # Dark optical pupil center + inner rim
    pupil = Image.new("RGBA", (g_size, g_size), (0, 0, 0, 0))
    pd = ImageDraw.Draw(pupil)
    pd.ellipse([gc - inner_r, gc - inner_r, gc + inner_r, gc + inner_r], fill=(5, 6, 9, 255), outline=(72, 92, 104, 150), width=max(int(bw * 0.004), 2))
    # Tiny inner pupil coating crescent
    pd.arc(
        [gc - inner_r * 0.76, gc - inner_r * 0.76, gc + inner_r * 0.76, gc + inner_r * 0.76],
        start=205, end=275,
        fill=(120, 198, 212, 120),
        width=max(int(bw * 0.006), 3),
    )
    glass = Image.alpha_composite(glass, pupil)

    # Soft studio softbox glint + tiny cyan secondary glint (properly alpha-composited)
    glints = Image.new("RGBA", (g_size, g_size), (0, 0, 0, 0))
    gld = ImageDraw.Draw(glints)
    hx1, hy1 = gc - r_glass * 0.31, gc - r_glass * 0.33
    hr1 = r_glass * 0.165
    gld.ellipse([hx1 - hr1, hy1 - hr1 * 0.68, hx1 + hr1, hy1 + hr1 * 0.68], fill=(255, 255, 255, 205))
    hx2, hy2 = gc + r_glass * 0.25, gc + r_glass * 0.30
    hr2 = r_glass * 0.072
    gld.ellipse([hx2 - hr2, hy2 - hr2, hx2 + hr2, hy2 + hr2], fill=(168, 232, 240, 170))
    glass = Image.alpha_composite(glass, glints)

    # Mask glass cleanly to circle
    gmask = Image.new("L", (g_size, g_size), 0)
    ImageDraw.Draw(gmask).ellipse([2, 2, g_size - 3, g_size - 3], fill=255)
    # Apply mask properly without wiping glass alpha
    masked_glass = Image.new("RGBA", (g_size, g_size), (0, 0, 0, 0))
    masked_glass.paste(glass, (0, 0), gmask)
    layer.alpha_composite(masked_glass, (int(lcx - gc), int(lcy - gc)))

    # Fine glass retaining ring
    ld = ImageDraw.Draw(layer)
    ld.ellipse(
        [lcx - r_glass, lcy - r_glass, lcx + r_glass, lcy + r_glass],
        outline=(110, 114, 122, 165),
        width=max(int(bw * 0.004), 2),
    )

    return layer


def compose_full_icon(size: int = S, rounded_ratio: float = 0.0) -> Image.Image:
    """Full icon = obsidian studio background + centered camera mark."""
    bg = render_background(size)
    fg = draw_camera_mark(size, scale=0.71, monochrome=False)
    out = Image.alpha_composite(bg, fg)
    if rounded_ratio > 0.0:
        mask = rounded_mask((size, size), size * rounded_ratio)
        rounded = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        rounded.paste(out, (0, 0), mask)
        return rounded
    return out


def compose_round_icon(size: int = S) -> Image.Image:
    bg = render_background(size)
    fg = draw_camera_mark(size, scale=0.66, monochrome=False)
    out = Image.alpha_composite(bg, fg)
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).ellipse([0, 0, size - 1, size - 1], fill=255)
    circ = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    circ.paste(out, (0, 0), mask)
    return circ


def main() -> None:
    print("Rendering master icons...")
    full_square = compose_full_icon(S, rounded_ratio=0.0)
    full_squircle = compose_full_icon(S, rounded_ratio=0.22)
    full_round = compose_round_icon(S)

    # Android adaptive foreground (safe circle is 66/108 = 61.1% diameter -> scale=0.50 keeps generous breathing room!)
    adaptive_fg = draw_camera_mark(1024, scale=0.52, monochrome=False)
    adaptive_mono = draw_camera_mark(1024, scale=0.52, monochrome=True)

    # 1) Android resources
    (ANDROID_RES / "drawable" / "ic_launcher_foreground.png").parent.mkdir(parents=True, exist_ok=True)
    adaptive_fg.resize((432, 432), Image.Resampling.LANCZOS).save(
        ANDROID_RES / "drawable" / "ic_launcher_foreground.png", format="PNG", optimize=True
    )
    adaptive_mono.resize((432, 432), Image.Resampling.LANCZOS).save(
        ANDROID_RES / "drawable" / "ic_launcher_monochrome.png", format="PNG", optimize=True
    )

    bg_xml = """<?xml version="1.0" encoding="utf-8"?>
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="rectangle">
    <solid android:color="#141416" />
</shape>
"""
    (ANDROID_RES / "drawable" / "ic_launcher_background.xml").write_text(bg_xml, encoding="utf-8")

    adaptive_xml = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
"""
    (ANDROID_RES / "mipmap-anydpi-v26" / "ic_launcher.xml").write_text(adaptive_xml, encoding="utf-8")
    (ANDROID_RES / "mipmap-anydpi-v26" / "ic_launcher_round.xml").write_text(adaptive_xml, encoding="utf-8")

    densities = {
        "mipmap-mdpi": 48,
        "mipmap-hdpi": 72,
        "mipmap-xhdpi": 96,
        "mipmap-xxhdpi": 144,
        "mipmap-xxxhdpi": 192,
    }
    for folder, px in densities.items():
        d = ANDROID_RES / folder
        d.mkdir(parents=True, exist_ok=True)
        full_squircle.resize((px, px), Image.Resampling.LANCZOS).save(d / "ic_launcher.png", format="PNG", optimize=True)
        full_round.resize((px, px), Image.Resampling.LANCZOS).save(d / "ic_launcher_round.png", format="PNG", optimize=True)

    # 2) iOS AppIcon (1024x1024 strictly opaque RGB — NO alpha!)
    IOS_APPICON.mkdir(parents=True, exist_ok=True)
    ios_1024 = full_square.resize((1024, 1024), Image.Resampling.LANCZOS).convert("RGB")
    ios_1024.save(IOS_APPICON / "AppIcon.png", format="PNG", optimize=True)

    ios_contents = {
        "images": [
            {
                "filename": "AppIcon.png",
                "idiom": "universal",
                "platform": "ios",
                "size": "1024x1024",
            }
        ],
        "info": {
            "author": "xcode",
            "version": 1,
        },
    }
    (IOS_APPICON / "Contents.json").write_text(json.dumps(ios_contents, indent=2) + "\n", encoding="utf-8")

    # 3) Windows / Linux / macOS Desktop (.ico + .png + .icns)
    WIN_RES.mkdir(parents=True, exist_ok=True)
    win_256 = full_squircle.resize((256, 256), Image.Resampling.LANCZOS)
    win_256.save(WIN_RES / "app_icon.png", format="PNG", optimize=True)
    full_squircle.save(
        WIN_RES / "app_icon.ico",
        format="ICO",
        sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)],
    )
    full_squircle.save(
        WIN_RES / "app_icon.icns",
        format="ICNS",
        sizes=[(16, 16), (32, 32), (64, 64), (128, 128), (256, 256), (512, 512), (1024, 1024)],
    )

    print("Done! Generated Android, iOS, and Desktop (Windows/Linux/macOS) icons.")


if __name__ == "__main__":
    main()
