#!/usr/bin/env python3
"""Round display test: nothing the app draws may lie outside the round display, at any scroll position.

Usage: round_test.py <adb serial> <apk> <server> [output dir for failure images]
Needs Pillow. Uses the setup of ci/screens.py (fresh install, demo account, sync off, English UI).

Google Play rejects watch apps for content "cut off by the screen edges" on round watches, and a few fixed
screenshots do not show every scroll position. This test opens every scrolling screen on several display
configurations, scrolls it from top to bottom in small steps and checks every frame: the emulator renders the
whole square, so any pixel outside the display circle that is not background is content a real round watch cuts
off. A frame fails if such pixels lie outside the circle shrunk by MARGIN (a small safety band for watches
whose panel is a little smaller relative to the layout than the emulator's).
Exception: a plain surface (the corner of a card, the edge button) may run through that band and over the edge
(surface()), as Wear OS's own full-width buttons do; labels, icons and lines on it may not. (The emulator masks the
main window to a circle but not dialogs, so only there such corners show in the frames.)
Only the band of rows within BAND of the radius around the centre counts: at the top and bottom, list content
scrolls in and out through the edge, which every scrolling list does and the review accepts. What counts are
items cut off at the sides.
Failing frames are saved with the offending pixels in red.
Play also rejects pages that scroll without showing it: a page must have the scroll indicator at the right edge
(indicator()) in at least one frame if it scrolls.
"""
import io
import math
import os
import sys
import time

from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import screens  # noqa: E402

# Smallest common round watch (192 dp, e.g. Pixel Watch), the same with large font, and a large watch.
DISPLAYS = [
    {"name": "192 dp", "size": 384, "density": 320, "font": 1.0},
    {"name": "192 dp, 130 % font", "size": 384, "density": 320, "font": 1.3},
    {"name": "227 dp", "size": 454, "density": 320, "font": 1.0},
]
TASK = "--es task {task:Finish the slides for Monday's review}"
# "Sign in on phone" then offers its other way at once, and the test needs no relay.
NO_RELAY = "--es relay http://localhost:9"
LARGEST = "--es route look --es look textSize=LARGEST"
SCREENS = [
    {"name": "welcome", "signed_out": True, "steps": [], "shows": r"^Sign in on phone$"},
    {"name": "phone unreachable", "signed_out": True, "extras": NO_RELAY, "steps": [["tap_text", "^Sign in on phone$"]],
     "shows": r"^The sign-in service cannot be reached"},
    {"name": "phone code", "signed_out": True, "extras": NO_RELAY,
     "steps": [["tap_text", "^Sign in on phone$"], ["tap_text", "^Sign in over Wi-Fi$"]], "shows": r"^Scan with phone$"},
    {"name": "sign in", "signed_out": True, "steps": [["tap_text", "^Sign in on watch$"]], "shows": r"^Server$"},
    {"name": "start", "steps": [], "shows": r"^Menu$"},
    {"name": "menu", "extras": "--es route menu", "steps": [], "shows": r"^Inbox$"},
    {"name": "today", "extras": "--es list TODAY", "steps": [], "shows": r"^Today$"},
    {"name": "inbox", "extras": "--es list INBOX", "steps": [], "shows": r"^Inbox$"},
    {"name": "upcoming", "extras": "--es list UPCOMING", "steps": [], "shows": r"^Upcoming$"},
    {"name": "project", "extras": "--es list PROJECT --es id {project:Lisbon trip}", "steps": [], "shows": r"^Lisbon trip$"},
    {"name": "filters", "extras": "--es route browse/FILTERS", "steps": [], "shows": r"^Filters$"},
    {"name": "habits", "extras": "--es route habits", "steps": [], "shows": r"^Stretch$"},
    {"name": "habit", "extras": "--es route habit/{task:Read}", "steps": [], "shows": r"^Tiny version$"},
    {"name": "habit amount", "extras": "--es route habit/{task:Drink water}", "steps": [], "shows": r"^Drink water$"},
    {"name": "task", "extras": TASK, "steps": [], "shows": r"^Finish the slides"},
    {"name": "date", "extras": TASK, "steps": [["tap_text", "^Date & time$"]], "shows": r"^Speak$"},
    {"name": "priority", "extras": TASK, "steps": [["tap_text", "^Priority$"]], "shows": r"^Priority 1$"},
    {"name": "reminders", "extras": TASK, "steps": [["tap_text", "^Reminders$"]], "shows": r"^Fixed time$"},
    {"name": "reminder choices", "extras": "--es task {task:Team lunch}", "steps": [["tap_text", "^Reminders$"], ["tap_text", "^Add reminder$"]],
     "shows": r"^At the time"},
    {"name": "labels", "extras": TASK, "steps": [["tap_text", "^Labels$"]], "shows": r"^errand$"},
    {"name": "comments", "extras": "--es route comments/{task:Finish the slides for Monday's review}", "steps": [],
     "shows": r"^Comments$"},
    {"name": "delete comment", "extras": "--es route comments/{task:Finish the slides for Monday's review}",
     "steps": [["tap_text", "^Use the new template$"], ["tap_text", "^Delete$"]], "shows": r"^Delete comment\?$"},
    {"name": "start focus", "extras": "--es route startfocus/{task:Finish the slides for Monday's review}", "steps": [],
     "shows": r"^Start timer$"},
    {"name": "unlock", "extras": "--es route unlock", "steps": [], "shows": r"^Unlock$"},
    {"name": "new task", "extras": "--es add 1 --es line 'Buy milk tomorrow 6pm p1'", "steps": [["sleep", 2]],
     "shows": r"Buy milk"},
    {"name": "settings", "extras": "--es route settings", "steps": [], "shows": r"^Settings$"},
    {"name": "layout", "extras": "--es route settings", "steps": [["tap_text", "^Layout and shortcuts$"]],
     "shows": r"^Start with Today$"},
    {"name": "behaviour", "extras": "--es route settings", "steps": [["tap_text", "^Times and reminders$"]],
     "shows": r"^Reminders on the watch$"},
    {"name": "sign out", "extras": "--es route settings", "steps": [["tap_text", "^Sign out$"]], "shows": r"^Sign out\?$"},
    # In the largest text there is.
    {"name": "appearance", "extras": LARGEST, "steps": [], "shows": r"^Appearance$"},
    {"name": "colour strength", "extras": LARGEST, "steps": [["tap_text", "^Colour strength$"]], "shows": r"^Vivid$"},
    {"name": "font", "extras": LARGEST, "steps": [["tap_text", "^Font$"]], "shows": r"^Nunito$"},
    {"name": "app icon", "extras": LARGEST, "steps": [["tap_text", "^App icon$"]], "shows": r"^Green$"},
]
MARGIN = 0.01        # fraction of the radius
BAND = 0.6           # rows checked: |y - centre| <= BAND * radius
TOLERANCE = 28       # max channel difference that still counts as background (JPEG-free PNG, so only AA noise)
MIN_PIXELS = 4       # fewer offending pixels are rounding noise of an edge that just touches the band
SURFACE_AT = 0.98    # where surface() looks for the colour, fraction of the radius: outside the labels' reach
STEP = 0.25          # scroll step, fraction of the display
MAX_FRAMES = 30
INDICATOR = (0.955, 0.985)  # where the scroll indicator is, fractions of the radius


def background(img):
    """Background colour: the corners of the square framebuffer, far outside the circle."""
    w, h = img.size
    corners = [img.getpixel((x, y)) for x, y in ((2, 2), (w - 3, 2), (2, h - 3), (w - 3, h - 3))]
    return max(set(corners), key=corners.count)


def surface(px, x, y, cx, cy, radius, bg):
    """Whether the pixel only continues a plain surface: no colour that is not also there further in at the same
    angle (or between that and the background: the smoothed edge). A letter or line at the edge fails this."""
    dx, dy = x - cx, y - cy
    d = math.hypot(dx, dy)
    f = SURFACE_AT * radius / d
    inner = px[round(cx + dx * f), round(cy + dy * f)]
    return all(min(a, b) - TOLERANCE <= c <= max(a, b) + TOLERANCE for c, a, b in zip(px[x, y], inner, bg))


def outside(img):
    """Pixels outside the (shrunk) display circle that differ from the background, except surface()."""
    img = img.convert("RGB")
    w, h = img.size
    cx, cy, r = (w - 1) / 2, (h - 1) / 2, min(w, h) / 2 * (1 - MARGIN)
    bg = background(img)
    px = img.load()
    bad = []
    for y in range(h):
        dy = y - cy
        if abs(dy) > BAND * r:
            continue
        half = math.sqrt(r * r - dy * dy)
        xs = [x for x in range(w) if abs(x - cx) > half]
        for x in xs:
            p = px[x, y]
            if max(abs(p[0] - bg[0]), abs(p[1] - bg[1]), abs(p[2] - bg[2])) > TOLERANCE \
                    and not surface(px, x, y, cx, cy, min(w, h) / 2, bg):
                bad.append((x, y))
    return bad


def mark(img, bad):
    """Offending pixels in red, the checked band between two grey lines."""
    img = img.convert("RGB")
    w, h = img.size
    r = min(w, h) / 2 * (1 - MARGIN)
    for y in (int((h - 1) / 2 - BAND * r), int((h - 1) / 2 + BAND * r)):
        for x in range(0, w, 4):
            img.putpixel((x, y), (128, 128, 128))
    for x, y in bad:
        img.putpixel((x, y), (255, 0, 0))
    return img


def indicator(img):
    """Whether something is drawn where the scroll indicator is: in the middle of the right edge, further out than
    any button of a list."""
    img = img.convert("RGB")
    w, h = img.size
    cx, cy, r = (w - 1) / 2, (h - 1) / 2, min(w, h) / 2
    bg = background(img)
    px = img.load()
    found = [1 for y in range(int(cy - 0.2 * r), int(cy + 0.2 * r)) for x in range(int(cx + 0.9 * r), w)
             if INDICATOR[0] < math.hypot(x - cx, y - cy) / r < INDICATOR[1]
             and max(abs(a - b) for a, b in zip(px[x, y], bg)) > TOLERANCE]
    return len(found) >= 20


def main():
    serial, apk, server = sys.argv[1:4]
    out = sys.argv[4] if len(sys.argv) > 4 else "."
    os.makedirs(out, exist_ok=True)
    screens.SERIAL = serial
    screens.install(apk, server)
    failures, checked = [], 0
    try:
        for display in DISPLAYS:
            size = display["size"]
            screens.set_display(display)
            for screen in SCREENS:
                label = f"{display['name']} / {screen['name']}"
                try:
                    screens.open_screen(screen, size)
                except Exception as e:  # noqa: BLE001
                    failures.append(f"{label}: could not open ({e})")
                    print(f"FAIL {label}: could not open ({e})", flush=True)
                    continue
                if "shows" in screen and not screens.shows(screen["shows"]):
                    failures.append(f"{label}: {screen['shows']!r} is not on screen")
                    print(f"FAIL {label}: {screen['shows']!r} is not on screen", flush=True)
                    continue
                previous, worst, scrolls = None, 0, False
                for frame in range(MAX_FRAMES):
                    png = screens.screencap()
                    if png == previous:
                        break  # end of the list: the last swipe moved nothing
                    previous = png
                    img = Image.open(io.BytesIO(png))
                    bad = outside(img)
                    scrolls = scrolls or indicator(img)
                    checked += 1
                    if len(bad) >= MIN_PIXELS:
                        worst = max(worst, len(bad))
                        name = f"round-fail-{screens.slug(display['name'])}-{screens.slug(screen['name'])}-{frame:02d}.png"
                        mark(img, bad).save(os.path.join(out, name))
                        failures.append(f"{label}, scroll step {frame}: {len(bad)} pixels outside the display ({name})")
                    # Slow swipe without fling, so the list stops where the finger does.
                    screens.sh(f"input swipe {size // 2} {int(size * (0.5 + STEP / 2))} {size // 2 + 1}"
                               f" {int(size * (0.5 - STEP / 2))} 700")
                    time.sleep(0.9)
                if frame > 1 and not scrolls:
                    worst = 1
                    failures.append(f"{label}: scrolls without a scroll indicator")
                print(f"{'FAIL' if worst else 'ok  '} {label}: {frame + 1} frames", flush=True)
    finally:
        screens.reset_display()
    print(f"\n{checked} frames checked")
    if failures:
        print(f"{len(failures)} failures:")
        for f in failures:
            print("  " + f)
        sys.exit(1)
    print("All content inside the round display, with a scroll indicator where a page scrolls.")


if __name__ == "__main__":
    main()
