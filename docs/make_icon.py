"""Draws the launcher icon: a watch face whose rim is a progress ring, with a task list on it.

Usage: python3 docs/make_icon.py   (needs Pillow; writes docs/icon.png and the mipmaps)
"""
import math
from pathlib import Path

from PIL import Image, ImageDraw

S = 1024
ROOT = Path(__file__).resolve().parent.parent
TOP, BOTTOM = (255, 122, 104), (222, 52, 76)
FACE, LINE, DONE = (24, 25, 30), (241, 242, 244), (120, 124, 134)
GREEN = (94, 211, 137)


def background():
    im = Image.new("RGBA", (S, S))
    d = ImageDraw.Draw(im)
    for y in range(S):
        t = y / (S - 1)
        d.line((0, y, S, y), fill=tuple(round(a + (b - a) * t) for a, b in zip(TOP, BOTTOM)) + (255,))
    return im


def draw():
    im = background()
    d = ImageDraw.Draw(im)
    c = S / 2

    def circle(x, y, r, **kw):
        d.ellipse((x - r, y - r, x + r, y + r), **kw)

    circle(c, c, S * 0.405, fill=FACE)
    # Rim: three quarters of the day are done.
    r, w = S * 0.36, S * 0.05
    d.arc((c - r, c - r, c + r, c + r), 0, 360, fill=(58, 60, 68), width=round(w))
    d.arc((c - r, c - r, c + r, c + r), -90, 180, fill=GREEN, width=round(w))
    for a in (-90, 180):
        x, y = c + (r - w / 2) * math.cos(math.radians(a)), c + (r - w / 2) * math.sin(math.radians(a))
        circle(x, y, w / 2, fill=GREEN)
    # Two tasks, the first one ticked off.
    left, dot, h = c - S * 0.165, S * 0.062, S * 0.052
    for y, length, done in ((c - S * 0.088, 0.20, True), (c + S * 0.088, 0.25, False)):
        if done:
            circle(left, y, dot, fill=GREEN)
            d.line([(left - dot * 0.48, y + dot * 0.04), (left - dot * 0.1, y + dot * 0.42), (left + dot * 0.52, y - dot * 0.36)],
                   fill=FACE, width=round(S * 0.02), joint="curve")
        else:
            circle(left, y, dot, outline=TOP, width=round(S * 0.019))
        x = left + S * 0.12
        d.rounded_rectangle((x, y - h / 2, x + S * length, y + h / 2), radius=h / 2, fill=DONE if done else LINE)
    return im


def masked(im, shape):
    mask = Image.new("L", (S, S), 0)
    d = ImageDraw.Draw(mask)
    if shape == "round":
        d.ellipse((0, 0, S - 1, S - 1), fill=255)
    else:
        d.rounded_rectangle((0, 0, S - 1, S - 1), radius=S * 0.22, fill=255)
    out = im.copy()
    out.putalpha(mask)
    return out


if __name__ == "__main__":
    icon = draw()
    masked(icon, "round").resize((512, 512), Image.LANCZOS).save(ROOT / "docs/icon.png")
    for name, px in (("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)):
        folder = ROOT / f"app/src/main/res/mipmap-{name}"
        folder.mkdir(parents=True, exist_ok=True)
        masked(icon, "square").resize((px, px), Image.LANCZOS).save(folder / "ic_launcher.png")
        masked(icon, "round").resize((px, px), Image.LANCZOS).save(folder / "ic_launcher_round.png")
