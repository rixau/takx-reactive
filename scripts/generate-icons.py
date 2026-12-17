#!/usr/bin/env python3
"""Draws the takx-reactive plugin icon: the same mark as rixau/atak-reactive's.

Usage: ./scripts/generate-icons.py

Writes the colour icon on its plate, in two sizes, for the example plugin
(example/src/main/resources/icons/example*.png) and for what `init` scaffolds
(cli/src/templates/plugin/src/main/resources/icons/plugin*.png):

    <name>.png      128px, @PluginSpecification(iconPath). TAKX scales it down
                    for its plugin list (stock GPS ships 160px), and Arsenal C2
                    shows it at 44-56px, 88-112 device px on a HiDPI screen:
                    the 32px it once was looked blurry there.
    <name>_tab.png  32px, the docked panel's tab icon: the size it always had,
                    so the tab doesn't change (TAKX's own plugins pair a 32px
                    *_Button.png with their large icon the same way).

The drawing (two elliptical orbits inside four corner targeting brackets, on a
dark plate) is copied from atak-reactive's scripts/generate-icons.py so the two
projects look the same; change it there first and copy it here. As there: two
orbits and phosphor green, never React's three orbits at 60 degrees or its cyan.

Requires Pillow (pip install Pillow). Committed output is what ships; rerun this
only when the art changes.
"""

import os
import sys

from PIL import Image, ImageDraw

# Supersampled canvas. Everything below is a fraction of this.
S = 2048

ORBIT = (0x3D, 0xF5, 0x7E, 255)  # phosphor green, the accent
BRACKET = (0xE8, 0xF5, 0xE9, 255)  # brackets on the colour plate
PLATE = (0x12, 0x18, 0x26, 255)  # plate behind the colour icon

SIZES = {"": 128, "_tab": 32}  # file suffix -> px; see the docstring


def blank():
    return Image.new("RGBA", (S, S), (0, 0, 0, 0))


def orbit(color, width, a, b, angle):
    """One elliptical orbit, rotated about the centre.

    Pillow cannot stroke a rotated ellipse, so each orbit gets its own layer
    that is drawn axis-aligned and then rotated bicubically.
    """
    layer = blank()
    c = S / 2
    ImageDraw.Draw(layer).ellipse([c - a, c - b, c + a, c + b],
                                  outline=color, width=width)
    return layer.rotate(angle, resample=Image.BICUBIC, center=(c, c))


def mark(orbit_color, bracket_color):
    """The logo itself, filling the full canvas.

    The stroke is deliberately light and there is no nucleus. Checked on a
    420dpi device, where ATAK draws the tool icon at 79px: at a heavier weight
    the two orbits and a centre dot fused into a solid four-lobe blob, which
    read as muddy next to ATAK's own open line art. Thinner strokes and a wider
    minor axis keep the two ellipses distinct all the way down to 24px. Verify
    at 24px before thickening any of this.
    """
    img = blank()
    for angle in (55, 125):
        img = Image.alpha_composite(
            img, orbit(orbit_color, int(S * 0.055), S * 0.320, S * 0.142, angle))

    draw = ImageDraw.Draw(img)

    # Four corner brackets. Straight lines survive downsampling far better than
    # the orbits do, which is what keeps the mark readable at 24-32px.
    width = int(S * 0.055)
    near, far, length = S * 0.062, S * 0.938, S * 0.225
    for x, y, sx, sy in ((near, near, 1, 1), (far, near, -1, 1),
                         (near, far, 1, -1), (far, far, -1, -1)):
        draw.line([x, y, x + sx * length, y], fill=bracket_color, width=width)
        draw.line([x, y, x, y + sy * length], fill=bracket_color, width=width)
    return img


def inset(img, pad):
    """Shrink the art and centre it, leaving transparent margin."""
    size = int(S * (1 - 2 * pad))
    out = blank()
    out.alpha_composite(img.resize((size, size), Image.LANCZOS),
                        (int(S * pad), int(S * pad)))
    return out


def launcher():
    plate = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(plate).rounded_rectangle([0, 0, S - 1, S - 1],
                                            radius=int(S * 0.22), fill=PLATE)
    return Image.alpha_composite(plate, inset(mark(ORBIT, BRACKET), 0.10))


def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    art = launcher()
    for stem in ("example/src/main/resources/icons/example",
                 "cli/src/templates/plugin/src/main/resources/icons/plugin"):
        for suffix, px in SIZES.items():
            rel = f"{stem}{suffix}.png"
            art.resize((px, px), Image.LANCZOS).save(os.path.join(root, rel))
            print(f"  {px}px -> {rel}")


if __name__ == "__main__":
    main()
