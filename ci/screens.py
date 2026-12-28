#!/usr/bin/env python3
"""Screenshots of the screens in ci/screens.json on every display configuration, for the /screens PR collage.

Usage: screens.py <adb serial> <apk> <server> <output dir> [screen names, comma-separated] [emulator]
                  [--reuse <dir>] [--store <dir>] [--env <text>]
<server> is the seeded OpenTodo server (ci/demo_server.sh) as the emulator's host sees it, e.g. http://localhost:8080.
Installs the APK fresh, signs in to the demo account, keeps a copy of the loaded lists and stores
<output>/<display>/<screen>.png. Every screen starts from that copy with syncing off, at 10:10 on the app's clock.
Without names all screens are taken. The emulator (ci/screens_config.py, default "round") selects the displays.
A screen that cannot be opened is tried once more from a fresh start; if that fails too, no screenshot is stored
(it would show some other page) but <output>/<display>/<screen>.failed with the error, which the collage shows as
"failed" (or as "new" if only the base branch's APK could not open it). The time of every screen (reset, start, steps,
capture) goes to the log and, on GitHub, to the step summary.

A screen's "extras" are added to the start command: hooks of the debug build (DebugExtras and read() in
MainActivity.kt) that open a page directly. {task:<title>}, {project:<name>}, {label:<name>} and {view:<name>} in them
stand for the id of that item. "expect" (a regex) must match a text on screen before the screenshot, otherwise the
attempt fails; it also catches an APK that does not know the extras.

Screens of one group that start alike (same extras) and whose steps continue those of another one are taken in one
sequence (e.g. "today", then "today scrolled" from there): the app starts once per sequence. If a screen of a sequence
fails, the screens of the sequence taken before it are discarded (they may show where things went wrong already) and
all of them are taken on their own from a fresh start.

Every screenshot has a key: a hash of everything it depends on (the APK file, the screen's entry in screens.json, the
display, the emulator, these scripts with the demo data, the date on the emulator, the screens captured before it in
its sequence and --env, which names the system image, emulator, emulator options and server). --store <dir> also
writes each screenshot as <dir>/<key>.png. --reuse <dir> copies a screenshot found there under its key instead of
taking it. A screen that could not be opened is not stored (the failure may have been a fluke), so a run that reuses
takes it again. Only the trusted warm-up workflow stores (.github/workflows/warm-up.yml: the "before" screenshots of
each commit of the default branch); screens.yml reuses them for the "before" side. Keys that match mean the same
inputs, so a reused screenshot is the one this run would take; anything that differs only means it is taken again.
"""
import argparse
import hashlib
import json
import os
import re
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, DEVICES, displays, slug  # noqa: E402
from seed_server import EMAIL, PASSWORD  # noqa: E402

SERIAL = None  # set by main() or by a script that imports this one (ci/round_test.py)
PKG = "de.mcdax.opentodowear"
LOG = "OpenTodoWear"  # log tag of the app
LISTS = None  # the demo account's lists as the app stored them, set by install()
# The screen counts as ready once it has not changed for this long (seconds) after the start. A screen still changing
# after START_MAX seconds fails the attempt.
SETTLE = 1.2
START_MAX = 8.0
# What a screenshot depends on besides the APK, the screen and the display (see shot_key).
SCRIPTS = ("screens.py", "screens_config.py", "seed_server.py", "seed_encrypted.mjs", "demo_server.sh", "emulator_clock.sh", "create_avd.sh",
           "boot_emulator.sh", "screens_env.sh")


def adb(*args, binary=False, input_text=None):
    r = subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True, text=not binary, timeout=120,
                       **({"input": input_text} if input_text is not None else {"stdin": subprocess.DEVNULL}))
    if r.returncode != 0:
        raise RuntimeError(f"adb {args!r}: {r.stderr!r}")
    return r.stdout


def sh(cmd):
    return adb("shell", cmd)


def dims(size):
    """(width, height) in px of a display dict, or of a plain number for a display with equal sides."""
    if isinstance(size, dict):
        return (size["width"], size["height"]) if "width" in size else (size["size"], size["size"])
    return size if isinstance(size, tuple) else (size, size)


def ui_dump(tries=3):
    """The current UI tree as XML text.
    The previous dump is removed first: if uiautomator fails (it can while something animates), reading the file
    would return the tree of an earlier screen, which tap_text would take for a swipe that moved nothing. A failed
    dump (error exit, no file or an incomplete one) is tried again after a short pause."""
    error = None
    for _ in range(tries):
        try:
            out = sh("rm -f /sdcard/screens.xml; uiautomator dump /sdcard/screens.xml")
            xml = sh("cat /sdcard/screens.xml")
            if "</hierarchy>" in xml:
                return xml
            error = f"incomplete dump ({out.strip()!r})"
        except RuntimeError as e:  # uiautomator exited with an error, or wrote no file
            error = e
        time.sleep(0.5)
    raise RuntimeError(f"uiautomator dump failed {tries} times: {error}")


def matches(node, pattern):
    return bool(re.search(pattern, node.get("text", "")) or re.search(pattern, node.get("content-desc", "")))


def find_bounds(xml, pattern):
    """Bounds (x1, y1, x2, y2) of the first node in a UI dump whose text or content description matches, or None."""
    for n in ET.fromstring(xml).iter("node"):
        if matches(n, pattern):
            return tuple(map(int, re.findall(r"\d+", n.get("bounds"))))
    return None


def in_list(xml, pattern):
    """Whether the first node in a UI dump whose text matches (see find_bounds) is inside something that scrolls."""
    def search(node, scrolls):
        if node.tag == "node" and matches(node, pattern):
            return scrolls
        scrolls = scrolls or node.get("scrollable") == "true"
        return next((r for r in (search(child, scrolls) for child in node) if r is not None), None)
    return bool(search(ET.fromstring(xml), False))


def node_bounds(pattern):
    """Bounds (x1, y1, x2, y2) of the first node on screen whose text matches, or None."""
    return find_bounds(ui_dump(), pattern)


def settled_bounds(pattern, tries=6):
    """(bounds or None, last UI dump): bounds like node_bounds, but only once the node stands still: a list still
    settling after a swipe would move another row under the tap."""
    xml = ui_dump()
    last = find_bounds(xml, pattern)
    for _ in range(tries):
        if last is None:
            return None, xml
        time.sleep(0.3)
        xml = ui_dump()
        now = find_bounds(xml, pattern)
        if now == last:
            return now, xml
        last = now
    return last, xml


def visible_texts(xml, limit=8):
    """The first texts of a UI dump, for error messages."""
    try:
        return [n.get("text") for n in ET.fromstring(xml).iter("node") if n.get("text")][:limit]
    except ET.ParseError:
        return []


def tap_text(pattern, size):
    """Taps the first node whose text matches; scrolls down a bit at a time until it shows up.
    Up to 25 steps: long settings pages with large font on a small watch need more than 10. Stops early when two
    swipes in a row changed nothing on screen (end of the list, or a page that does not scroll): the node is not
    there. One unchanged dump is not enough, since a list that is still loading may ignore a single swipe. The error
    names the texts on screen."""
    width, height = dims(size)
    previous, unchanged = None, 0
    for _ in range(25):
        found, xml = settled_bounds(pattern)
        if found:
            x1, y1, x2, y2 = found
            # A list row may be half outside the round display and takes no taps there: tap the part well inside, and
            # if there is none, scroll and look again. A node that is not in a list stays where it is: hit
            # its exact middle.
            top, bottom = max(y1, int(height * 0.15)), min(y2, int(height * 0.85))
            if not in_list(xml, pattern) and height * 0.05 <= (y1 + y2) / 2 <= height * 0.95:
                top, bottom = y1, y2
            # A row that only just looks in is missed at its edge: scroll on, unless its middle is well inside (a title of
            # one line) or the list ends here.
            if bottom - top >= min(y2 - y1, height * 0.08) or top < bottom and (unchanged or top <= (y1 + y2) / 2 <= bottom):
                sh(f"input tap {(x1 + x2) // 2} {(top + bottom) // 2}")
                return
        unchanged = unchanged + 1 if xml == previous else 0
        if unchanged == 2:
            raise RuntimeError(f"no node with text {pattern!r} to tap (two swipes in a row moved nothing;"
                               f" on screen: {', '.join(map(repr, visible_texts(xml)))})")
        previous = xml
        sh(f"input swipe {width // 2} {int(height * 0.7)} {width // 2} {int(height * 0.4)} 1000")
        time.sleep(0.8)
    raise RuntimeError(f"no node with text {pattern!r}")


def scroll_to_end(size):
    """Swipes up until two swipes in a row changed nothing on screen, so the same step works on every display."""
    width, height = dims(size)
    previous, unchanged = ui_dump(), 0
    for _ in range(40):
        sh(f"input swipe {width // 2} {int(height * 0.8)} {width // 2} {int(height * 0.35)} 700")
        time.sleep(0.6)
        now = ui_dump()
        unchanged = unchanged + 1 if now == previous else 0
        if unchanged == 2:
            return
        previous = now
    raise RuntimeError("the list never ends")


def run_step(step, size):
    kind, *a = step
    width, height = dims(size)
    x = lambda f: int(f * width)  # noqa: E731
    y = lambda f: int(f * height)  # noqa: E731
    if kind == "tap":
        sh(f"input tap {x(a[0])} {y(a[1])}")
    elif kind == "swipe":
        sh(f"input swipe {x(a[0])} {y(a[1])} {min(x(a[2]), width - 2)} {y(a[3])} {a[4]}")
    elif kind == "tap_text":
        tap_text(a[0], size)
    elif kind == "to_end":
        scroll_to_end(size)
    elif kind == "back":
        sh("input keyevent BACK")
    elif kind == "sleep":
        time.sleep(a[0])
        return
    else:
        raise ValueError(f"unknown step {kind}")
    time.sleep(1.2)


def device_url(server):
    """The server's address as the emulator sees it: its host's own addresses are 10.0.2.2 there."""
    return re.sub(r"//(localhost|127\.0\.0\.1)\b", "//10.0.2.2", server)


def start_app(extras):
    sh(f"input keyevent WAKEUP; am start -W -n {PKG}/.MainActivity {extras} >/dev/null")


def wait_for(what, check, timeout=60):
    """Polls check() until it returns something true, which is returned."""
    end = time.monotonic() + timeout
    while True:
        result = check()
        if result:
            return result
        if time.monotonic() > end:
            raise RuntimeError(f"{what}: nothing after {timeout} s")
        time.sleep(0.5)


def stored_lists():
    """What the app stored after its last sync (files/accounts/<key>/snapshot.json; files/snapshot.json before
    there was a folder per account), or None."""
    try:
        return json.loads(sh(f"run-as {PKG} sh -c 'cat files/accounts/*/snapshot.json || cat files/snapshot.json' 2>/dev/null"))
    except (RuntimeError, ValueError):
        return None


def online():
    """Whether Android has a network. "ip route" does not tell: Wear OS 3 keeps a route of its mobile data when offline."""
    return "none" not in sh("dumpsys connectivity | grep -m 1 'Active default network'")


def connect():
    """Emulators do not always join their virtual Wi-Fi by themselves (Wear OS 5 and later): asks until they have. Wear OS
    5 lets only root ask. Mobile data stays off, so that there is only this one network."""
    join = "cmd wifi connect-network AndroidWifi open"
    sh("svc data disable")
    for attempt in range(6):
        if attempt and attempt % 2 == 0:  # asking alone did not help
            sh("svc wifi disable; sleep 3")
        sh(f"svc wifi enable; ({join} || su 0 {join}) >/dev/null 2>&1; true")
        for _ in range(8):
            if online() and sh("ping -c 1 -W 1 10.0.2.2 >/dev/null 2>&1 && echo up; true").strip():
                return
            time.sleep(1)
    print("the emulator has no network", flush=True)


def sign_in(server):
    """Signs the installed app in to the demo account and waits for its first sync. Returns the stored lists."""
    def signed_in():
        log = sh(f"logcat -d -s {LOG}")
        if "debug sign-in: Done" in log:
            return True
        if "debug sign-in failed" in log:  # the network may need a moment after the boot
            sh("logcat -c")
            time.sleep(2)
            start_app(extras)
        return False

    extras = f"--es server {device_url(server)} --es email {EMAIL} --es password {PASSWORD}"
    connect()
    sh("logcat -c 2>/dev/null; true")
    start_app(extras)
    wait_for("sign-in", signed_in, 90)
    return wait_for("first sync", lambda: (lists := stored_lists()) and lists.get("syncedAt") and lists)


def install(apk, server):
    """Fresh install, signed in to the demo account, with English UI. Keeps a copy of the app's data (the lists,
    with every filter's result, and the account) that open_screen() starts from, so every run sees identical data."""
    global LISTS
    prepare(apk)
    LISTS = sign_in(server)
    # A filter that is not a favourite is evaluated when it is first opened.
    for view in LISTS["views"]:
        sh(f"am force-stop {PKG}")
        start_app(f"--es list VIEW --es id {view['id']}")
        LISTS = wait_for(f"filter {view['name']!r}",
                         lambda: (lists := stored_lists()) and view["id"] in lists.get("viewTasks", {}) and lists)
    sh(f"am force-stop {PKG}")
    sh(f"run-as {PKG} sh -c 'rm -rf saved && mkdir saved && cp -r files shared_prefs saved/'")


def allow_exact_alarms(yes=True):
    """Since Android 14 only the user can; before, it goes without saying."""
    if int(sh("getprop ro.build.version.sdk")) >= 31:
        sh(f"cmd appops set {PKG} SCHEDULE_EXACT_ALARM {'allow' if yes else 'deny'}")


def prepare(apk):
    """Installs the APK without any data, English UI, display on."""
    subprocess.run(["adb", "-s", SERIAL, "uninstall", PKG], capture_output=True)
    adb("install", "-r", apk)
    # Languages per app exist since Android 13; the older images are in English anyway.
    if int(sh("getprop ro.build.version.sdk")) >= 33:
        sh(f"cmd locale set-app-locales {PKG} --locales en-US")
        # Else the system asks for it above the lists as soon as the account has a reminder.
        sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
    allow_exact_alarms()
    # Keep the display fully on: otherwise it dims after a few seconds and the screenshots come out grey,
    # and the first tap would only wake it instead of reaching the app.
    sh("svc power stayon true; settings put system screen_off_timeout 1800000; input keyevent WAKEUP")
    # Plain Android (no Wear OS) starts behind a lock screen.
    sh("locksettings set-disabled true >/dev/null 2>&1; wm dismiss-keyguard >/dev/null 2>&1; true")
    # The keyboard of Wear OS 3 asks for the contacts in front of the first text field.
    sh("pm grant com.google.android.inputmethod.latin android.permission.READ_CONTACTS >/dev/null 2>&1; true")


def item_ids(extras):
    """Replaces {task:<title>}, {project:<name>}, {label:<name>} and {view:<name>} by ids of the demo account."""
    def item(m):
        kind, name = m.groups()
        for i in (LISTS or {}).get(kind + "s", []):
            if i.get("title" if kind == "task" else "name") == name:
                return i["id"]
        raise RuntimeError(f"no {kind} {name!r} in the demo account")
    return re.sub(r"\{(task|project|label|view):([^}]+)\}", item, extras)


def freeze_status_bar():
    """Plain Android has a status bar: SystemUI's demo mode gives it a fixed clock and fixed icons, otherwise
    every screenshot would differ from the one before (time, battery, notifications)."""
    demo = "am broadcast -a com.android.systemui.demo -e command"
    sh("settings put global sysui_demo_allowed 1")
    time.sleep(1)
    sh(f"{demo} enter >/dev/null; {demo} clock -e hhmm 1000 >/dev/null;"
       f" {demo} notifications -e visible false >/dev/null; {demo} battery -e level 100 -e plugged false >/dev/null;"
       f" {demo} network -e wifi show -e level 4 -e fully true >/dev/null; {demo} network -e mobile hide >/dev/null")


def set_display(display):
    """Sets size, density and font scale and checks that the emulator has the display's shape.

    The shape is a property of the emulator (its device profile), not of the size: the app asks
    Configuration.isScreenRound. A display taken on an emulator of the other shape would show the wrong layout.
    """
    width, height = dims(display)
    sh(f"wm size {width}x{height}; wm density {display['density']}; settings put system font_scale {display['font']}")
    time.sleep(2)
    config = sh("am get-config").splitlines()[0]
    is_round = "-round" in config
    if "round" not in config or is_round != display.get("round", True):
        raise RuntimeError(f"display {display['name']!r} expects a {'round' if display.get('round', True) else 'not round'}"
                           f" screen, the emulator reports: {config}")


def reset_display():
    sh("wm size reset; wm density reset; settings put system font_scale 1.0")


def effective(screen):
    """(start parameters, steps) of a screen."""
    return ({k: v for k, v in screen.items() if k not in ("name", "group", "steps", "expect")}, screen["steps"])


def blank(frame):
    """Whether a raw screencap (header, then 4 bytes per pixel) shows one colour only, e.g. a page still loading."""
    width, height = struct.unpack("<II", frame[:8]) if len(frame) >= 8 else (0, 0)
    if width * height == 0 or len(frame) < 12 + width * height * 4:
        return True  # not a complete screencap: does not count as settled either
    pixels = frame[len(frame) - width * height * 4:]
    return pixels == pixels[:4] * (width * height)


def wait_settled():
    """Waits until the screen has not changed for SETTLE seconds, at most START_MAX seconds.
    Instead of a fixed pause after the start: the app is usually ready long before. A screen of one
    colour never counts as ready. Compares raw screencaps, which are cheaper than PNGs."""
    start = time.monotonic()
    last, since = None, start
    while time.monotonic() - start < START_MAX:
        frame = adb("exec-out", "screencap", binary=True)
        now = time.monotonic()
        if frame != last or blank(frame):
            last, since = frame, now
        elif now - since >= SETTLE:
            return
        time.sleep(0.15)
    raise RuntimeError(f"screen still changing (or of one colour) after {START_MAX:.0f} s")


def shows(pattern):
    """Whether a text on screen matches the regex. Waits for it: a page that is still trying something looks settled."""
    if find_bounds(ui_dump(), pattern):
        return True
    end = time.monotonic() + START_MAX
    while time.monotonic() < end:
        time.sleep(0.5)
        if find_bounds(ui_dump(), pattern):
            wait_settled()
            return True
    return False


def check_expect(screen):
    """Fails unless the screen's "expect" (a regex) matches a text on screen, e.g. the title of the page."""
    if screen.get("expect") and not shows(screen["expect"]):
        raise RuntimeError(f"expected text {screen['expect']!r} is not on screen")


def open_screen(screen, size, times=None):
    """Starts the app fresh (the copy install() made; nothing with "signed_out") and runs the screen's steps; raises on
    failure. `times`, if given, collects the seconds of each phase. Returns (start parameters, steps) as run."""
    times = {} if times is None else times
    params, steps = effective(screen)
    extras = item_ids(params.get("extras", ""))
    start = time.monotonic()
    back = "" if params.get("signed_out") else " && cp -r saved/files saved/shared_prefs ."
    sh(f"am force-stop {PKG}; run-as {PKG} sh -c 'rm -rf files shared_prefs{back}'")
    times["reset"] = times.get("reset", 0) + time.monotonic() - start
    start = time.monotonic()
    start_app(f"--es clock 10:10 --es nosync 1 {extras}")
    wait_settled()
    times["start"] = times.get("start", 0) + time.monotonic() - start
    run_steps(steps, size, times)
    return params, steps


def run_steps(steps, size, times):
    start = time.monotonic()
    try:
        for step in steps:
            run_step(step, size)
    finally:
        times["steps"] = times.get("steps", 0) + time.monotonic() - start


def screencap():
    return adb("exec-out", "screencap", "-p", binary=True)


def file_hash(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def taken_how(params, steps, captured):
    """How a screen is taken, part of its key: start parameters and steps, and the step counts at which earlier
    screens of the same start were captured (each capture is a pause)."""
    return {"start": params, "steps": steps, "captured": list(captured)}


def shot_key(screen, display, base, how):
    """Hash of everything a screenshot depends on: `base` (main: emulator, APK, scripts, date, --env),
    the screen's entry and the display without their names (renaming one changes nothing on screen) and `how` it is
    taken (taken_how). The emulator's AVD (cache key, image, profile) is in DEVICES."""
    data = {"screen": {k: v for k, v in screen.items() if k not in ("name", "group")},
            "display": {k: v for k, v in display.items() if k != "name"}, "how": how, **base}
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


def write(path, data):
    """Writes a file completely or not at all: a run cut short leaves at most a <name>.part, which the workflows do
    not upload."""
    part = path + ".part"
    with open(part, "wb") as f:
        f.write(data)
    os.replace(part, path)


class Shots:
    """Where the results of one display go: <folder>/<screen>.png or .failed, and screenshots also <store>/<key>.png
    (`key(screen, how)`, see shot_key)."""

    def __init__(self, folder, store, key):
        self.folder, self.store, self.key = folder, store, key
        self.stored = {}  # screen name: the file in store written for it

    def save(self, screen, data, failed, how=None):
        self.discard(screen)
        write(os.path.join(self.folder, slug(screen["name"]) + (".failed" if failed else ".png")), data)
        if self.store and not failed:
            path = os.path.join(self.store, self.key(screen, how) + ".png")
            write(path, data)
            self.stored[screen["name"]] = path

    def discard(self, screen):
        """Removes what save() wrote for the screen before."""
        paths = [os.path.join(self.folder, slug(screen["name"]) + ext) for ext in (".png", ".failed")]
        for path in paths + [self.stored.pop(screen["name"], None)]:
            if path and os.path.exists(path):
                os.remove(path)


def take(screen, display, shots, attempts=2, times=None, error=None, tried=0, label="alone"):
    """One screenshot from a fresh start: <screen>.png, or <screen>.failed if the screen cannot be opened in
    `attempts` tries (`tried` were made before, `error` is the last one's). Returns (failed?, seconds per phase)."""
    times = {} if times is None else times
    run = None
    for attempt in range(tried + 1, tried + attempts + 1):
        try:
            run = open_screen(screen, display, times)
            check_expect(screen)
            error = None
            break
        except Exception as e:  # noqa: BLE001 - retried, then marked as failed
            error = e
            print(f"{display['name']} / {screen['name']}: attempt {attempt} ({label}): {e}", flush=True)
    start = time.monotonic()
    if error is None:
        shots.save(screen, screencap(), False, taken_how(*run, []))
    else:
        # No screenshot: it would show whatever page the steps got stuck on, looking like a result.
        shots.save(screen, f"{error}\n".encode(), True)
    times["capture"] = times.get("capture", 0) + time.monotonic() - start
    return error is not None, times


def sequences(screens):
    """The screens in sequences: in each, the screens belong to the same group and start alike, and every screen's
    steps begin with all steps of the one before, so they are taken one after the other from a single start. Only
    within a group, so a run of some groups (screens.yml) forms the same sequences as a run of all (the warm-up).
    Order of screens.json otherwise."""
    result = []
    # Fewest steps first, so a screen joins the sequence of the one whose steps it continues.
    for screen in sorted(screens, key=lambda s: len(s["steps"])):
        params, steps = effective(screen)
        for seq in result:
            last_params, last_steps = effective(seq[-1])
            if (seq[-1].get("group") == screen.get("group")
                    and last_params == params and steps[:len(last_steps)] == last_steps):
                seq.append(screen)
                break
        else:
            result.append([screen])
    order = [s["name"] for s in screens]
    return sorted(result, key=lambda seq: order.index(seq[0]["name"]))


def planned(seq):
    """How each screen of a sequence will be taken (taken_how)."""
    result, captured = [], []
    for screen in seq:
        params, steps = effective(screen)
        result.append(taken_how(params, steps, captured))
        captured = captured + [len(steps)]
    return result


def take_sequence(seq, display, shots):
    """Takes the screens of a sequence from one start. If one fails, the screens taken before it are discarded (the
    app may have been on a wrong page already) and every screen of the sequence is taken on its own from a fresh
    start; the failed one gets its second try. Returns {screen name: (failed?, seconds per phase)}."""
    results = {}
    times = {}
    run = None  # (start parameters, steps) as run up to the last capture
    captured = []
    for i, screen in enumerate(seq):
        try:
            if i == 0:
                run = open_screen(screen, display, times)
            else:
                params, steps = effective(screen)
                run_steps(steps[len(run[1]):], display, times)
                run = (params, steps)
            check_expect(screen)
        except Exception as e:  # noqa: BLE001 - the whole sequence is taken again, screen by screen
            print(f"{display['name']} / {screen['name']}: attempt 1{' (in a sequence)' if len(seq) > 1 else ''}: {e}",
                  flush=True)
            before = seq[:i]
            for s in before:
                shots.discard(s)
            if before:
                print(f"{display['name']}: discarded {', '.join(s['name'] for s in before)} (same sequence),"
                      " taking them again alone", flush=True)
            for s in before:
                results[s["name"]] = take(s, display, shots, times=results[s["name"]][1],
                                          label="alone, after a failure later in its sequence")
            results[screen["name"]] = take(screen, display, shots, attempts=1, times=times, error=e, tried=1)
            for s in seq[i + 1:]:
                results[s["name"]] = take(s, display, shots, label="alone, after a failure earlier in its sequence")
            return results
        start = time.monotonic()
        shots.save(screen, screencap(), False, taken_how(*run, captured))
        times["capture"] = time.monotonic() - start
        results[screen["name"]] = (False, times)
        captured = captured + [len(run[1])]
        times = {}
    return results


def report(rows, label):
    """Per-screen times in the log and, on GitHub, in the step summary (slowest first)."""
    phases = ("reset", "start", "steps", "capture")
    total = sum(sum(t.values()) for *_, t in rows)
    failed = sum(1 for _, _, r, _ in rows if r == "failed")
    reused = sum(1 for _, _, r, _ in rows if r == "reused")
    print(f"{label}: {len(rows)} screenshots in {total:.0f} s, {failed} failed, {reused} reused", flush=True)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary or not rows:
        return
    with open(summary, "a") as f:
        f.write(f"\n#### Screens {label}: {len(rows)} in {total:.0f} s, {failed} failed, {reused} reused from the"
                " warm-up\n\n| display | screen | " + " | ".join(phases) + " | total | result |\n"
                "|---|---|" + "---:|" * (len(phases) + 1) + "---|\n")
        for display, screen, result, t in sorted(rows, key=lambda r: -sum(r[3].values())):
            f.write(f"| {display} | {screen} | " + " | ".join(f"{t.get(p, 0):.1f}" for p in phases)
                    + f" | {sum(t.values()):.1f} | {'**failed**' if result == 'failed' else result} |\n")


def main():
    global SERIAL
    parser = argparse.ArgumentParser(description="Screenshots of ci/screens.json (see the top of this file).")
    parser.add_argument("serial")
    parser.add_argument("apk")
    parser.add_argument("server")
    parser.add_argument("out")
    parser.add_argument("only", nargs="?", default="")
    parser.add_argument("device", nargs="?", default="round")
    parser.add_argument("--reuse", help="directory with <key>.png screenshots to copy instead of taking them")
    parser.add_argument("--store", help="directory to write every screenshot to as <key>.png")
    parser.add_argument("--env", default="", help="system image, emulator, its options and the server (ci/screens_env.sh)")
    args = parser.parse_args()
    SERIAL = args.serial
    only = set(filter(None, args.only.split(",")))
    device = args.device
    here = os.path.dirname(os.path.abspath(__file__))
    today = sh("date +%F").strip()
    print(f"{today} on the emulator", flush=True)
    base = {"device": device, "emulator": DEVICES[device], "apk": file_hash(args.apk), "env": args.env,
            "scripts": {name: file_hash(os.path.join(here, name)) for name in SCRIPTS
                        if os.path.exists(os.path.join(here, name))},
            "day": today}
    if args.store:
        os.makedirs(args.store, exist_ok=True)
    installed = False  # only once a screenshot is really taken: nothing to install if all are reused
    rows = []
    # The timing table is written even if the run or the reset of the display fails.
    try:
        try:
            for display in displays(device):
                folder = os.path.join(args.out, slug(display["name"]))
                os.makedirs(folder, exist_ok=True)
                chosen = [s for s in CONFIG["screens"] if not only or s["name"] in only]
                shots = Shots(folder, args.store, lambda screen, how, d=display: shot_key(screen, d, base, how))
                todo = []
                for seq in sequences(chosen):
                    hows = planned(seq)
                    found = [os.path.join(args.reuse, shot_key(s, display, base, how) + ".png")
                             if args.reuse else None for s, how in zip(seq, hows)]
                    found = [path if path and os.path.isfile(path) else None for path in found]
                    # Up to the last screen not found the sequence is taken (from its start); the rest is copied.
                    last = max((i for i, path in enumerate(found) if path is None), default=-1)
                    for screen, how, path in list(zip(seq, hows, found))[last + 1:]:
                        with open(path, "rb") as f:
                            shots.save(screen, f.read(), False, how)
                        rows.append((display["name"], screen["name"], "reused", {}))
                    if last >= 0:
                        todo.append(seq[:last + 1])
                if not todo:
                    print("done", display["name"], "(all reused)", flush=True)
                    continue
                if not installed:
                    install(args.apk, args.server)
                    if DEVICES.get(device, {}).get("status_bar"):
                        freeze_status_bar()
                    installed = True
                set_display(display)
                for seq in todo:
                    results = take_sequence(seq, display, shots)
                    for screen in seq:
                        failed, times = results[screen["name"]]
                        rows.append((display["name"], screen["name"], "failed" if failed else "ok", times))
                        print(f"{display['name']} / {screen['name']}: {'FAILED' if failed else 'ok'} "
                              + " ".join(f"{k} {v:.1f}s" for k, v in times.items()), flush=True)
                print("done", display["name"], flush=True)
        finally:
            if installed:
                reset_display()
    finally:
        report(rows, os.path.basename(os.path.normpath(args.out)))


if __name__ == "__main__":
    main()
