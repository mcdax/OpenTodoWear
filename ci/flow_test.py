#!/usr/bin/env python3
"""End-to-end test: drives the debug build on an emulator from outside and checks the result on the server.

Usage: flow_test.py <adb serial> <apk> <server> <relay> [step names, comma-separated]
<server> is the freshly seeded OpenTodo server (ci/demo_server.sh) and <relay> the one for the sign-in from the phone
(ci/demo_relay.sh) as this machine sees them, e.g. http://localhost:8080 and http://localhost:8787. ci/phone.mjs plays
the phone and needs Node, Chrome and the packages of signin-page (npm ci). Every step prints ok or FAIL; a
failed step leaves flow-fail-<step>.png and does not stop the others. With step names only those run, signed in
through the debug build's extras.
Checks use the UI tree (uiautomator dump) and the server's API, never screenshots.
"""
import datetime as dt
import gzip
import json
import os
import re
import select
import struct
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import screens  # noqa: E402
from screens import PKG, sh, start_app, tap_text  # noqa: E402
from seed_server import EMAIL, PASSWORD, Api  # noqa: E402

SERIAL, APK, SERVER, RELAY = sys.argv[1:5]
ONLY = set(filter(None, sys.argv[5].split(","))) if len(sys.argv) > 5 else set()
STEPS = []
in_vain = None  # the screen when something was last waited for in vain
UNDO_SECONDS = 7  # UNDO_MS in Repository.kt: a task ticked off is sent only after this

api = Api(SERVER)


def step(f):
    STEPS.append(f)
    return f


def wait_for(what, check, timeout=60):
    """As in screens.py, and keeps a picture of what is on screen when the time is up."""
    global in_vain
    try:
        return screens.wait_for(what, check, timeout)
    except RuntimeError:
        in_vain = screens.screencap()
        raise


def shown(pattern, timeout=15):
    """Waits until a text or content description on screen matches."""
    try:
        return wait_for(f"{pattern!r} on screen", lambda: screens.node_bounds(pattern), timeout)
    except RuntimeError as e:
        raise RuntimeError(f"{e}; on screen: {screens.visible_texts(screens.ui_dump())}") from e


def gone(pattern, timeout=10):
    wait_for(f"{pattern!r} still on screen", lambda: screens.node_bounds(pattern) is None, timeout)


def size():
    return tuple(map(int, re.findall(r"(\d+)x(\d+)", sh("wm size"))[-1]))


def tap(pattern):
    tap_text(pattern, size())


def whole_page():
    """Every text of the page on screen, from the top to its end."""
    width, height = size()
    seen, previous, unchanged = [], None, 0
    for _ in range(40):
        xml = screens.ui_dump()
        seen += [t for t in screens.visible_texts(xml, None) if t not in seen]
        unchanged = unchanged + 1 if xml == previous else 0
        if unchanged == 2:
            return seen
        previous = xml
        # Less than a screen, so that no entry is skipped.
        sh(f"input swipe {width // 2} {int(height * 0.7)} {width // 2} {int(height * 0.4)} 1000")
        time.sleep(0.8)
    raise RuntimeError("the page never ends")


def all_on_page(*entries):
    """Fails unless the page itself has all of these, in this order, and no "More" that hides the rest."""
    texts = whole_page()
    found = [t for t in texts if t in entries]
    if found != list(entries) or "More" in texts:
        raise RuntimeError(f"expected {list(entries)} without More, on the page: {texts}")


class Phone:
    """The phone: the address in the code on screen, opened in a browser (ci/phone.mjs). It is over with the with block."""

    def __init__(self):
        # The debug build keeps the address for us; nobody here can scan the code.
        self.url = wait_for("address in the code", lambda: sh(f"run-as {PKG} cat files/phone-code 2>/dev/null || true").strip(), 40)
        script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "phone.mjs")
        self.node = subprocess.Popen(["node", script, SERIAL, self.url, RELAY], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)

    def __enter__(self):
        self.expect("server|locked", "")
        return self

    def server(self):
        """Names the server, which the watch asks how one can sign in: this one only knows passwords and tokens."""
        self.do(server=screens.device_url(SERVER))
        self.expect("account", "")

    def __exit__(self, *_):
        self.node.stdin.close()
        try:
            self.node.wait(20)
        except subprocess.TimeoutExpired:
            self.node.kill()

    def do(self, **what):
        """Fills in and sends the page, or see ci/phone.mjs. Does not wait for what comes of it."""
        self.node.stdin.write(json.dumps(what) + "\n")
        self.node.stdin.flush()

    def expect(self, form, says):
        """Waits for the page: which part of the form it shows (None: it is over), and what it says."""
        if not select.select([self.node.stdout], [], [], 90)[0]:
            raise RuntimeError(f"nothing from the phone, expected {form} {says!r}")
        page = json.loads(self.node.stdout.readline() or '{"form": "crashed", "says": "see above"}')
        if not re.fullmatch(form or "None", str(page["form"])) or not re.search(says, page["says"]):
            raise RuntimeError(f"expected {form} {says!r}, the phone shows {page}")


def with_relay(url=None):
    """Extra of the debug build: the relay for the phone, by default the one of this test."""
    return f"--es relay {screens.device_url(url or RELAY)}"


def account(email=EMAIL, password=PASSWORD):
    return {"email": email, "password": password}


def watch_tokens(server):
    return [t for t in server.call("GET", "/tokens")["tokens"] if t["name"].startswith("OpenTodoWear")]


def tasks():
    """All tasks of the demo account on the server by title, completed ones included. A completed date of a repeating
    task is a task of its own with the same title: the open one counts."""
    return {t["title"]: t for t in sorted(api.call("GET", "/tasks")["tasks"], key=lambda t: not t.get("completed_at"))}


def on_server(title, check, timeout=30):
    """Waits until the server's copy of a task passes check()."""
    try:
        return wait_for(title, lambda: (t := tasks().get(title)) and check(t) and t, timeout)
    except RuntimeError as e:
        raise RuntimeError(f"{e}; on the server: {tasks().get(title)}") from e


def open_app(extras=""):
    """A fresh start; extras of the debug build open a page (MainActivity.kt)."""
    sh(f"am force-stop {PKG}")
    start_app(extras)


def covered():
    """Whether a screen of the system hides the app while it keeps running: Wear OS shows its charging screen some time
    after the boot. An app that has crashed or closed itself has no activity left and does not count."""
    if f'package="{PKG}"' in screens.ui_dump():
        return False
    return f"{PKG}/.MainActivity" in sh("dumpsys activity activities | grep 'Hist ' || true")


def open_until(pattern, extras="", timeout=60):
    """Opens the app and waits for [pattern]. The very first start takes a while, and the system may get in front of the
    app: some time after the boot, and with its charging screen when the size of the display changes."""
    def ready():
        if bounds := screens.node_bounds(pattern):
            return bounds
        if covered():
            print("     a screen of the system hides the app: brought back to the front", flush=True)
            open_app(extras)
        return False

    open_app(extras)
    return wait_for(f"{pattern!r} on screen", ready, timeout)


def forget():
    """Like freshly installed, but without the questions about notifications and alarms in front of what the step is about."""
    sh(f"pm clear {PKG}; pm grant {PKG} android.permission.POST_NOTIFICATIONS 2>/dev/null || true")
    screens.allow_exact_alarms()


def exact_alarm_page():
    """Whether the watch has a page of its settings on which to allow exact alarms."""
    if sdk() < 31:  # Before, every app was allowed to.
        return False
    there = sh(f"cmd package resolve-activity --brief -a android.settings.REQUEST_SCHEDULE_EXACT_ALARM -d package:{PKG}")
    return PKG not in there and "/" in there


def network(on):
    """Airplane mode: Wear OS turns Wi-Fi that was only switched off back on after a few seconds."""
    sh(f"cmd connectivity airplane-mode {'disable' if on else 'enable'}")
    if on:
        screens.connect()
    wait_for("the network to come back" if on else "the network to go", lambda: screens.online() == on, 30)


def today(days=0):
    """The emulator's date: that is the one the app counts from."""
    return (dt.date.fromisoformat(sh("date +%F").strip()) + dt.timedelta(days=days)).isoformat()


# --- Steps, in this order. Each starts the app itself. ---

@step
def phone_sign_in():
    """Over the internet: the app may be left while the phone is busy, the watch asks before it signs in anywhere, a wrong
    password is reported on the phone, and the right one signs in without a second question."""
    screens.connect()
    before = len(watch_tokens(api))
    open_until("^Sign in on phone$", with_relay())
    tap("^Sign in on phone$")
    shown("^Scan with phone$", 30)
    shown("^Works on any network$")
    with Phone() as phone:
        sh("input keyevent HOME")
        time.sleep(6)  # longer than the watch stays connected without a screen
        phone.do(server=screens.device_url(SERVER))
        time.sleep(3)
        start_app("")
        phone.expect("account", "")
        sh("input keyevent HOME")
        time.sleep(6)
        phone.do(**account(password="wrong"))
        time.sleep(3)
        start_app("")
        shown(r"^Sign in\?$", 30)
        shown(f"^{re.escape(EMAIL)} on ")
        tap("^Sign in$")
        phone.expect("account", "wrong")
        shown("^Continue on phone$")
        phone.do(**account())
        phone.expect(None, "^Done")
    shown("^Today$", 30)
    if len(watch_tokens(api)) != before + 1:
        raise RuntimeError(f"{before} tokens before, now: {watch_tokens(api)}")


def chip():
    """"Add task" above a list is a chip in the middle: unlike an entry of the list, whose text starts at the left."""
    x1, _, x2, _ = shown("^Add task$")
    middle = (x1 + x2) / 2 / size()[0]
    # The text is a little right of the middle, since the icon in front of it belongs to the chip.
    if not 0.5 <= middle <= 0.62:
        raise RuntimeError(f"\"Add task\" is centred at {middle:.2f} of the width")


@step
def offers_to_allow():
    """Right after signing in, one page offers whatever reminders need and the watch does not allow yet. Skipped, it does
    not come back; allowed, it goes by itself; and with nothing missing nobody sees it."""
    bell, alarm = "Allow notifications", "Allow exact alarms"
    missing = ([bell] if sdk() >= 33 else []) + ([alarm] if exact_alarm_page() else [])

    def notifications(yes):
        if sdk() >= 33:  # Before, there was no such permission.
            sh(f"pm {'grant' if yes else 'revoke'} {PKG} android.permission.POST_NOTIFICATIONS")

    def sign_in_anew():
        sh(f"pm clear {PKG}")
        notifications(False)
        screens.allow_exact_alarms(False)
        screens.sign_in(SERVER)

    def not_offered():
        shown("^Today$")
        time.sleep(3)
        if screens.node_bounds("^Later$") or screens.node_bounds(f"^({bell}|{alarm})$"):
            raise RuntimeError(f"offers to allow something; on screen: {screens.visible_texts(screens.ui_dump())}")

    try:
        sign_in_anew()
        if missing:
            shown(f"^{missing[0]}$", 30)
            all_on_page(*missing, "Later")
            tap("^Later$")
            gone("^Later$")
        not_offered()
        open_app("")
        not_offered()
        if missing:
            sign_in_anew()
            shown(f"^{missing[0]}$", 30)
            for allow, name in ((notifications, bell), (screens.allow_exact_alarms, alarm)):
                sh("input keyevent HOME; sleep 2")
                allow(True)
                start_app("")
                gone(f"^{name}$")
            not_offered()
    finally:
        forget()
    screens.sign_in(SERVER)
    not_offered()


@step
def menu():
    """The app starts with today's tasks; the menu is one tap away and leads to every list."""
    open_app()
    shown("^Overdue$")
    tap("^Menu$")
    shown("^Inbox$")
    all_on_page("Inbox", "Today", "Habits", "Upcoming", "Projects", "Labels", "Filters", "Settings")
    open_app("--es route menu")
    chip()
    inbox = shown("^Inbox$")
    if inbox[1] < shown("^Add task$")[3]:
        raise RuntimeError("\"Add task\" is not above the lists")
    tap("^Filters$")
    shown("^Errands$")
    for ref in "UPCOMING", "INBOX":
        open_app(f"--es list {ref}")
        chip()


@step
def tick_off_and_undo():
    """A task ticked off leaves the list; "Undo" brings it back and the server never hears of it."""
    open_app()
    shown("^Overdue$")
    tap("^Complete “Send invoice to Alex”$")
    # At once and without scrolling: the button is only there for a few seconds.
    x1, y1, x2, y2 = shown("^Undo “Send invoice to Alex”$")
    sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    gone("^Undo “")
    shown("^Send invoice to Alex$")
    time.sleep(UNDO_SECONDS + 3)
    if tasks()["Send invoice to Alex"].get("completed_at"):
        raise RuntimeError("completed on the server in spite of the undo")


@step
def tick_off():
    open_app("--es list TODAY")
    tap("^Complete “Send invoice to Alex”$")
    gone("^Send invoice to Alex$")
    on_server("Send invoice to Alex", lambda t: t.get("completed_at"))


@step
def tick_off_repeating():
    """A repeating task moves on to its next date instead of being completed."""
    open_app("--es list TODAY")
    before = tasks()["Water the plants"]["due"]["date"]
    tap("^Complete “Water the plants”$")
    gone("^Water the plants$")
    on_server("Water the plants", lambda t: not t.get("completed_at") and t["due"]["date"] > before)


@step
def add_task():
    """The text is read by the server: date, time and priority are shown before and stored after saving."""
    open_app("--es add 1 --es line 'Buy milk tomorrow 6pm p1'")
    shown("^Buy milk$", 30)
    tap("^Save$")
    task = on_server("Buy milk", lambda t: True)
    due = task["due"]
    if (task["priority"], due["date"], due.get("time")) != (1, today(1), "18:00"):
        raise RuntimeError(f"stored as {task}")


@step
def change_task():
    """Date and priority of a task, from the list and back with a swipe."""
    open_app("--es list INBOX")
    tap("^Compare phone plans$")
    tap("^Date & time$")
    tap("^Tomorrow$")
    tap("^Priority$")
    tap("^Priority 2$")
    on_server("Compare phone plans", lambda t: t["priority"] == 2 and (t.get("due") or {}).get("date") == today(1))
    shown("^Priority 2$")  # the open page follows the change
    time.sleep(1)
    if has_swipe():
        # Slow: the library decides by how far the page has moved, and a debug build on an emulator drops frames.
        screens.run_step(["swipe", 0.15, 0.5, 0.93, 0.5, 1000], size())
    else:
        sh("input keyevent BACK")
    shown("^Inbox$")


def changes():
    """The account's change log."""
    ops, cursor = [], 0
    while True:
        page = api.call("POST", "/sync", {"device": "flow-test", "cursor": cursor, "ops": []})
        ops += page["ops"]
        cursor = page["cursor"]
        if not page["hasMore"]:
            return ops


def dump(entity):
    """What the account's change log says about every reminder or comment, by id: field to value."""
    found = {}
    for op in changes():
        if op["entity"] == entity:
            found.setdefault(op["entityId"], {})[op["field"]] = op["value"]
    return found


def write(entity, entity_id, **fields):
    """Changes something the way another device of the account would: not the one of dump(), nobody is told his own changes.
    Stamped later than all there is, as the apps do it: the clock of the watch may be ahead, and the latest stamp wins."""
    now = max(int(time.time() * 1000), max((op["ts"] for op in changes()), default=0) + 1)
    answer = api.call("POST", "/sync", {"device": "flow-other", "cursor": 0, "ops": [
        {"id": str(uuid.uuid4()), "entity": entity, "entityId": entity_id, "field": f, "value": v, "ts": now, "device": "flow-other"}
        for f, v in fields.items()]})
    if answer.get("rejected"):
        raise RuntimeError(f"rejected: {answer['rejected']}")


def sdk():
    return int(sh("getprop ro.build.version.sdk"))


def keyboard_open():
    # Android 11 calls the keyboard ITYPE_IME.
    return bool(re.search(r"InsetsSource [^\n]*type=(?:ime|ITYPE_IME)[^\n]* visible=true", sh("dumpsys window displays")))


def close_keyboard():
    """One press has to do: Android 11 used to open the keyboard again by itself, see awaitKeyboardControl in Input.kt."""
    if not keyboard_open():
        return
    sh("input keyevent BACK")
    wait_for("the keyboard to go", lambda: not keyboard_open(), 10)
    time.sleep(3)
    if keyboard_open():
        raise RuntimeError("the keyboard has come back")


def field():
    """The text field that has the focus."""
    nodes = screens.ET.fromstring(screens.ui_dump()).iter("node")
    return next((n for n in nodes if n.get("focused") == "true" and n.get("class") == "android.widget.EditText"), None)


def typed():
    """What is in the text field that has the focus."""
    node = field()
    return None if node is None else node.get("text") or ""


def new_keyboard():
    """The keyboard of Wear OS 7 fills the display and shows itself what is typed. A field of the app gets nothing from the
    keys that `input` presses; what is tapped on the keyboard arrives key by key."""
    return int(sh("getprop ro.build.version.sdk").strip()) >= 37


# Where the keys of that keyboard are on a display of 454 px; it is not in the UI dump.
KEYS = {key: (x, y) for row, y, first, step in (("qwertyuiop", 200, 37, 42.1), ("asdfghjkl", 268, 44, 45.6), ("zxcvbnm", 336, 83, 47.8))
        for key, x in ((key, first + i * step) for i, key in enumerate(row))}
KEYS |= {" ": (227, 404), "shift": (130, 400), "delete": (323, 400)}


def tap_key(key):
    width, height = size()
    x, y = KEYS[key]
    sh(f"input tap {int(x * width / 454)} {int(y * height / 454)}; sleep 0.4")


def tap_check():
    """The tick beside the text on that keyboard, which sends it."""
    width, height = size()
    sh(f"input tap {int(width * 0.82)} {int(height * 0.28)}; sleep 3")


def type_with_taps(text):
    """Makes [text] the content of the text field that has the focus with taps on the keyboard of Wear OS 7."""
    wait_for("the keyboard", keyboard_open, 15)
    time.sleep(3)
    for _ in range(3):
        for _ in range(len(typed() or "")):
            tap_key("delete")
        for i, char in enumerate(text):
            if char.isupper() and i:
                tap_key("shift")
            tap_key(char.lower())
            # It starts a sentence with a capital by itself, but not every time.
            if i == 0 and typed() != char:
                tap_key("delete")
                tap_key("shift")
                tap_key(char.lower())
        time.sleep(1)
        if typed() == text:
            return
    raise RuntimeError(f"{text!r} cannot be typed, there is {typed()!r}")


def type_text(text):
    """Makes [text] the content of the text field that has the focus. Keys pressed while the keyboard is still opening
    get lost, and a keyboard that suggests words may put a word back while it is deleted: look at what is there."""
    for attempt in range(6):
        time.sleep(1 + attempt)
        there = typed()
        if there == text:
            return
        if there:
            sh("input keyevent MOVE_END; input keyevent " + " ".join(["DEL"] * (len(there) + 1)))
            time.sleep(1)
        sh(f"input text '{text.replace(' ', '%s')}'; sleep 1")
    if typed() != text:
        raise RuntimeError(f"{text!r} cannot be typed, there is {typed()!r}")


def rewrite(pattern, text):
    """Replaces what is in the text field [pattern] and saves it."""
    shown(pattern)
    type_with_taps(text) if new_keyboard() else type_text(text)
    # The keyboard of the watch covers the button.
    close_keyboard()
    shown(f"^{re.escape(text)}$")
    tap("^OK$")


def answer(prompt, text):
    """Types [text] where "Repeat" of the date page asks for it: on the watch's own screen, or in the app where there is none."""
    # Android 11 calls it mResumedActivity.
    front = lambda: "WearRemoteInputActivity" in sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' || true")
    try:
        wait_for("the keyboard of the watch", front, 8)
    except RuntimeError:
        return rewrite(prompt, text)
    width, height = size()
    if new_keyboard():
        # The watch listens, and only what is spoken counts there. The page's other button asks for the keyboard.
        for attempt in range(3):  # Where it has just given up listening ("Didn't catch that"), the first one gets lost.
            sh("input keyevent BACK")
            try:
                # Long enough for a slow machine: a second one that comes too early closes the page of the app behind it.
                wait_for("the watch to stop listening", lambda: not front(), 40)
                break
            except RuntimeError:
                if attempt == 2:
                    raise
        # The key that got lost may arrive together with the second one and close the page of the app too.
        try:
            wait_for("the page of the app", lambda: screens.node_bounds("^Repeat$"), 10)
        except RuntimeError:
            tap("^Date & time$")
            shown("^Speak$|^Type$")
        # That button is at the top of the page, and `tap` only looks further down.
        for _ in range(4):
            sh(f"input swipe {width // 2} {int(height * 0.35)} {width // 2} {int(height * 0.8)} 150; sleep 0.5")
        tap("^Type$")
        for _ in range(5):
            sh(f"sleep 3; input tap {int(width * 0.69)} {int(height * 0.487)}; sleep 3")
            if keyboard_open():
                break
        for key in text:
            tap_key(key)
        return tap_check()
    type_text(text)
    # Enter does not send on every version. The buttons that do are not in the UI dump: next to the keys, and below the
    # text where the watch listens first.
    for send in ("keyevent ENTER", f"tap {int(width * 0.82)} {int(height * 0.28)}", f"tap {int(width * 0.645)} {int(height * 0.753)}"):
        sh(f"input {send}")
        try:
            return wait_for("the keyboard of the watch to go", lambda: not front(), 6)
        except RuntimeError:
            pass
    raise RuntimeError(f"the watch does not take {text!r}")


@step
def time_and_repeat():
    """The time is on the first screen of the page, can be removed without the day, and a rule is typed there too."""
    title = "Call the dentist"
    api.call("POST", "/tasks", {"title": title, "due": {"date": today(1), "time": "09:00"}})
    task = lambda check: on_server(title, lambda t: check(t.get("due") or {}, t.get("recurrence")))
    open_app("--es list UPCOMING")
    tap(f"^{title}$")
    tap("^Date & time$")
    shown("^Speak$|^Type$")
    if not screens.node_bounds("^Pick time$"):
        raise RuntimeError("the time is not on the first screen of the page")
    tap("^Remove time$")
    task(lambda due, _: due.get("date") == today(1) and not due.get("time"))
    tap("^Date & time$")
    tap("^Repeat$")
    answer("every Monday 9am", "every day at noon")
    task(lambda due, rule: due.get("time") == "12:00" and rule == "every day")


@step
def edit_task():
    """Name, project, labels and description of a task that is already there."""
    api.call("POST", "/tasks", {"title": "Clean bike"})
    open_app("--es list INBOX")
    tap("^Clean bike$")
    shown("^Date & time$")
    tap("^Clean bike$")
    rewrite("^Name$", "Repair the bike")
    on_server("Repair the bike", lambda t: True)
    tap("^Project$")
    tap("^Home$")
    projects = {p["id"]: p["name"] for p in api.call("GET", "/projects")["projects"]}
    on_server("Repair the bike", lambda t: projects.get(t.get("project_id")) == "Home")
    tap("^Labels$")
    tap("^errand$")
    tap("^waiting$")
    tap("^OK$")
    labels = {x["id"]: x["name"] for x in api.call("GET", "/labels")["labels"]}
    on_server("Repair the bike", lambda t: {labels[i] for i in t.get("labels") or []} == {"errand", "waiting"})
    # Going back changes nothing.
    tap("^Labels$")
    tap("^errand$")
    sh("input keyevent BACK")
    shown("^errand, waiting$|^waiting, errand$")
    time.sleep(5)
    if len(tasks()["Repair the bike"]["labels"]) != 2:
        raise RuntimeError("going back has changed the labels")
    tap("^Description$")
    rewrite("^Description$", "Front brake")
    on_server("Repair the bike", lambda t: t.get("description") == "Front brake")


@step
def edit_reminders():
    """A reminder of a task is added, changed and deleted; the page says so if the watch may not remind."""
    task = api.call("POST", "/tasks", {"title": "Dress rehearsal", "due": {"date": today(1), "time": "12:00"}})["id"]

    def reminders():
        return [(r["kind"], r.get("offset_minutes")) for r in dump("reminder").values() if r.get("task_id") == task and not r.get("deleted_at")]

    def wait(*expected):
        wait_for(f"{expected}; there are {reminders()}", lambda: reminders() == list(expected), 30)

    open_app("--es list UPCOMING")
    tap("^Dress rehearsal$")
    # Without a reminder the choices come right away.
    tap("^Reminders$")
    tap("^30 min before$")
    wait(("relative", -30))
    tap("^Reminders$")
    tap("^30 min before$")
    tap("^1 hour before$")
    wait(("relative", -60))
    shown("^1 hour before$")
    tap("^Reminders$")
    tap("^1 hour before$")
    tap("^Delete$")
    confirm(r"^Delete reminder\?$")
    wait()
    shown("^Date & time$")
    if sdk() >= 33:  # Before, there was no such permission.
        sh(f"pm revoke {PKG} android.permission.POST_NOTIFICATIONS")
        try:
            open_app(f"--es task {task}")
            tap("^Reminders$")
            shown("^Allow notifications$")
        finally:
            sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
    open_app(f"--es task {task}")
    tap("^Reminders$")
    shown("^At the time$")
    if screens.node_bounds("^Allow notifications$"):
        raise RuntimeError("asks for what it has")


@step
def reminder_rings():
    """A reminder set elsewhere goes off while the app is closed; answering it reaches the server, answering it there takes
    it from the watch."""
    def told(title):
        return title in sh(f"dumpsys notification --noredact | grep -A60 'pkg={PKG} ' || true")

    def switch_titles():
        open_app("--es route settings")
        tap("^Times and reminders$")
        tap("^Task names in notifications$")

    def ring(title):
        task = api.call("POST", "/tasks", {"title": title})["id"]
        reminder = str(uuid.uuid4())
        # By the watch's clock: the one of this machine may differ a little.
        at = (int(sh("date +%s")) + 40) * 1000
        write("reminder", reminder, task_id=task, kind="absolute", offset_minutes=None, fire_at=at, created_at=at - 60_000)
        open_app("--es list INBOX")

        def alarm():
            """Its time may differ by what the clocks of server and watch do."""
            found = re.findall(rf" (?:origWhen|when) (\d+)(?: whenElapsed \d+)? {re.escape(PKG)}}}", sh("dumpsys alarm"))
            return any(abs(int(when) - at) < 10_000 for when in found)

        wait_for("the alarm", alarm, 25)
        if "triggerTime=" in sh("dumpsys alarm"):
            raise RuntimeError("the watch shows the reminder as its next alarm clock")
        sh("input keyevent HOME")
        if told(title):
            raise RuntimeError("reminds too early")
        wait_for("the reminder", lambda: told(title), 90)
        return task, reminder

    task, reminder = ring("Take the bread out")
    start_app("--es press Snooze")
    wait_for("the reminder put off", lambda: dump("reminder")[reminder]["fire_at"] > (int(sh("date +%s")) + 25 * 60) * 1000, 30)
    wait_for("the notification to go", lambda: not told("Take the bread out"), 15)
    task, reminder = ring("Turn off the oven")
    start_app("--es press Complete")
    on_server("Turn off the oven", lambda t: t.get("completed_at"))
    wait_for("the notification to go", lambda: not told("Turn off the oven"), 15)
    task, reminder = ring("Close the window")
    # Without the name of the task nobody can know what would be ticked off.
    switch_titles()
    try:
        wait_for("the name to go", lambda: not told("Close the window"), 15)
        if not told('"Snooze 30 min" ->') or told('"Complete" ->'):
            raise RuntimeError("the wrong buttons for a task that is not named")
    finally:
        switch_titles()
    wait_for("the name to return", lambda: told("Close the window") and told('"Complete" ->'), 15)
    write("reminder", reminder, dismissed_at=int(time.time() * 1000) + 5000)
    open_app()
    wait_for("the notification to go", lambda: not told("Close the window"), 30)


@step
def comments():
    """The comments of a task are shown; one is written, changed and deleted."""
    task = tasks()["Compare phone plans"]["id"]
    api.call("POST", f"/tasks/{task}/comments", {"body": "The old one ends in March"})

    def bodies():
        return [c["body"] for c in api.call("GET", f"/tasks/{task}/comments")["comments"] if not c.get("deleted_at")]

    def wait(*expected):
        wait_for(f"{expected}; there are {bodies()}", lambda: sorted(bodies()) == sorted(expected), 30)

    open_app(f"--es task {task}")
    tap("^Comments$")
    shown("^The old one ends in March$")
    # Without speech recognition there is only one button.
    tap("^Comment: Type$|^Add comment$")
    rewrite("^Add comment$", "Ask Kim")
    wait("The old one ends in March", "Ask Kim")
    tap("^Ask Kim$")
    tap("^Edit$")
    rewrite("^Edit comment$", "Ask Kim and Sam")
    wait("The old one ends in March", "Ask Kim and Sam")
    tap("^Ask Kim and Sam$")
    tap("^Delete$")
    confirm(r"^Delete comment\?$")
    wait("The old one ends in March")
    gone("^Ask Kim and Sam$")


def habits():
    """The habits of the demo account on the server by title."""
    return {h["untrusted_text"]["title"]: h for h in api.call("GET", "/habits?timezone=UTC")["habits"]}


def kept_today(title):
    """What the server has for a habit today: it closes that date with a task of its own, and moves the habit on."""
    found = habits()[title]
    return any(t.get("series_id") == found["id"] and (t.get("due") or {}).get("date") == today() and t.get("completed_at")
               for t in api.call("GET", "/tasks")["tasks"]) and found["current_date"] > today()


@step
def habits_kept():
    """A habit is kept and taken back with its circle and stays on the page; one with an amount counts up with every tap,
    and both are no longer among today's tasks but one tap away."""
    open_app("--es list TODAY")
    if "Read" in (texts := whole_page()):
        raise RuntimeError(f"a habit among today's tasks: {texts}")
    open_app("--es list TODAY")
    tap("^Habits$")
    shown("^Habits, 1 of 4 habits done today$")
    tap("^Complete “Read”$")
    shown("^15 days$")  # stays, with the streak the server counts
    wait_for("the habit on the server", lambda: kept_today("Read"), 30)
    tap("^Complete “Read”$")
    wait_for("the habit open again on the server", lambda: not kept_today("Read") and habits()["Read"]["current_date"] == today(), 30)
    shown("^14 days$", 30)
    tap("^Complete “Drink water”$")
    shown("^4 of 8 glasses$")
    tap("^Complete “Drink water”$")
    wait_for("two more on the server", lambda: habits()["Drink water"]["today_amount"] == 5, 30)
    tap("^Drink water$")
    tap("^Less$")
    wait_for("one less on the server", lambda: habits()["Drink water"]["today_amount"] == 4, 30)
    open_app("--es route habits")
    tap("^Read$")
    tap("^Tiny version$")
    shown("^Undo$")
    wait_for("the tiny version on the server", lambda: kept_today("Read"), 30)


@step
def habits_below_tasks():
    """The habits are above the tasks of today, and below them once that is set, also after a restart."""
    def order():
        open_app("--es list TODAY")
        page = whole_page()
        return [next((i for i, text in enumerate(page) if text.startswith(start)), None) for start in ("Habits", "Pay the rent")]

    def set_last(on):
        open_app("--es route settings")
        tap("^Layout and shortcuts$")
        tap("^Habits below the tasks$")
        stored("habitsLast", str(on).lower())

    api.call("POST", "/tasks", {"title": "Pay the rent", "due": {"date": today()}})
    wait_for("the habits above the task", lambda: None not in (at := order()) and at[0] < at[1], 180)  # reading the page takes a while
    set_last(True)
    try:
        habits, task = order()
        if None in (habits, task) or habits < task:
            raise RuntimeError(f"habits at {habits}, the task at {task}")
    finally:
        set_last(False)


@step
def in_thirty_minutes():
    """A task put off by half an hour has that time on the server."""
    api.call("POST", "/tasks", {"title": "Call the garage"})
    open_app("--es list INBOX")
    tap("^Call the garage$")
    tap("^Date & time$")
    put_off("Call the garage", 30)


def stored(option, value):
    """Waits until a setting is in the app's file. Android writes it shortly after the tap, and open_app() kills the app."""
    entry = f'name="{option}" value="{value}"'
    wait_for(f"{entry} in the settings", lambda: entry in sh(f"run-as {PKG} cat shared_prefs/settings.xml 2>/dev/null || true"), 15)


def content_top():
    """Where the app begins on screen: 0 on Wear OS, below the status bar on plain Android."""
    content = next(n for n in ET.fromstring(screens.ui_dump()).iter("node") if n.get("resource-id") == "android:id/content")
    return int(re.findall(r"\d+", content.get("bounds"))[1])


def put_off(title, minutes):
    """Uses the quick choice on the date page; the server must have the time so many minutes from now."""
    expected = dt.datetime.fromisoformat(sh("date +%FT%T").strip()) + dt.timedelta(minutes=minutes)
    tap(f"^In {minutes} minutes$")
    due = on_server(title, lambda t: (t.get("due") or {}).get("time"))["due"]
    late = dt.datetime.fromisoformat(f"{due['date']}T{due['time']}") - expected
    if abs(late) > dt.timedelta(minutes=2):
        raise RuntimeError(f"expected about {expected}, stored {due}")


def has_swipe():
    """Swiping back is the app's own gesture on Wear OS; plain Android has the back key instead."""
    return "android.hardware.type.watch" in sh("pm list features")


@step
def delete_task():
    """Deleting is the last entry of the page, with nothing hidden behind "More". "Undo" brings a deleted task back; without it, it is gone from the server too."""
    api.call("POST", "/tasks", {"title": "Old note"})
    for undo in (True, False):
        open_app("--es list INBOX")
        tap("^Old note$")
        shown("^Date & time$")
        if undo:
            all_on_page("Complete", "Highlight for today", "Date & time", "Reminders", "Deadline", "Priority", "Comments", "Start timer",
                        "Project", "Labels", "Description", "Add sub-task", "Delete")
        tap("^Delete$")
        x1, y1, x2, y2 = shown("^Bring back “Old note”$")
        if undo:
            sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
            shown("^Old note$")
        time.sleep(UNDO_SECONDS + 3)
        if ("Old note" in tasks()) != undo:
            raise RuntimeError("deleted in spite of the undo" if undo else "still on the server")


@step
def focus_timer():
    """A focus session started on the watch is the account's, so the other apps show it too; stopping it logs the time."""
    def runs():
        return [op["value"] for op in changes() if (op["entity"], op["field"]) == ("user_prefs", "focus_run") and op["value"]]

    def phase():
        run = json.loads((runs() or ["{}"])[-1])
        return run.get("taskId") == task and run["phase"]

    task = tasks()["Pick up the parcel"]["id"]
    open_app(f"--es route startfocus/{task}")
    tap("^Pomodoro$")
    shown("^Take a break$", 30)
    wait_for("the session on the server", lambda: phase() == "work", 30)
    # The task stays readable on a small watch with a large font: at full height above the buttons.
    small = {"name": "small, large font", "width": 384, "height": 384, "density": 320, "font": 1.3}
    screens.set_display(small)
    try:
        open_until("^Take a break$", "--es focus 1")
        if bar := content_top():  # no watch has a status bar: the app gets the whole 384 px as there
            screens.set_display({**small, "height": 384 + bar})
            open_until("^Take a break$", "--es focus 1")
        button, title = shown("^Take a break$"), shown("^Pick up the parcel$")
        if title[3] > button[1] or title[3] - title[1] < 12 * 1.3 * 2:
            raise RuntimeError(f"the task {title} is cut off by the buttons at {button}")
    finally:
        screens.reset_display()
    open_until("^Today$")
    tap("^Focus")  # the running session is on the start page and leads back to it
    x1, y1, x2, y2 = shown("^Stop$")
    sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    wait_for("the end of the session on the server", lambda: phase() == "done", 30)
    if api.call("GET", "/time-entries/running")["entry"]:
        raise RuntimeError("the time is still running")
    # Started elsewhere, it appears on a start page that is already open. What is at the top of that page stays in sight.
    running, over = next(run for run in reversed(runs()) if json.loads(run)["phase"] == "work"), runs()[-1]
    try:
        for extras, first in (("", "^Today$"), ("--es route menu", "^Add task$")):
            write("user_prefs", "me", focus_run=None)
            open_app(extras)
            shown(first)
            wait_for("the page without a session", lambda: not screens.node_bounds("^Focus"), 30)
            before = shown(first)
            write("user_prefs", "me", focus_run=running)
            sh("input keyevent HOME; sleep 2")
            start_app("")  # looks for news, with the page still open
            shown("^Focus", 30)
            wait_for(f"{first!r} where it was", lambda: screens.node_bounds(first) == before, 15)
    finally:
        write("user_prefs", "me", focus_run=over)


@step
def exact_alarms():
    """Not allowed to ring on the minute, the watch still reminds and offers to change that; allowed, the alarm that is
    already set becomes exact without the app being opened."""
    if sdk() < 31:  # Before, every app was.
        return
    task = api.call("POST", "/tasks", {"title": "Leave for the train"})["id"]
    # Only the next one has an alarm: before whatever the other steps have put off by half an hour.
    at = (int(sh("date +%s")) + 15 * 60) * 1000
    write("reminder", str(uuid.uuid4()), task_id=task, kind="absolute", offset_minutes=None, fire_at=at, created_at=at - 3600_000)

    def exact():
        """Whether the alarm for the reminder is, None if there is none."""
        found = re.search(rf"Alarm{{\S+ type 0 (?:origWhen|when) (\d+)[^\n]* {re.escape(PKG)}}}\s+tag=\*walarm\*:alarm\s[^\n]*?window=(\S+)", sh("dumpsys alarm"))
        return found[2] == "0" if found and abs(int(found[1]) - at) < 10_000 else None

    offer = "^Allow exact alarms$"
    page = exact_alarm_page()
    try:
        open_app("--es list INBOX")
        wait_for("the exact alarm", exact, 30)
        screens.allow_exact_alarms(False)
        open_app(f"--es task {task}")
        wait_for("the alarm that may be late", lambda: exact() is False, 30)
        tap("^Reminders$")
        if page:
            tap(offer)
            wait_for("the page of the system", lambda: f"{PKG}/" not in sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' || true"), 20)
        else:
            shown("^Add reminder$")
            if screens.node_bounds(offer):
                raise RuntimeError("offers a page the watch does not have")
    finally:
        screens.allow_exact_alarms()
    wait_for("the alarm to become exact", exact, 30)
    open_app(f"--es task {task}")
    tap("^Reminders$")
    shown("^Add reminder$")
    if screens.node_bounds(offer):
        raise RuntimeError("asks for what it has")


@step
def filter_opens():
    """A filter that is not a favourite is opened from the list of filters."""
    open_app("--es route browse/FILTERS")
    tap("^Errands$")
    shown("^Pick up the parcel$", 30)


def time_at_top():
    """Whether something is drawn in the top middle of the screen. The time is not in the UI dump."""
    top = content_top()  # The status bar of plain Android has a time of its own.
    # Compressed: the connection to the Wear OS 5 emulator repeatedly broke while it sent the 800 KB of the plain image.
    frame = gzip.decompress(screens.adb("exec-out", "screencap | gzip -c", binary=True))
    width, height = struct.unpack("<II", frame[:8])
    start = len(frame) - width * height * 4  # the length of the header depends on the Android version
    rows = (frame[start + (y * width + width // 3) * 4:start + (y * width + width * 2 // 3) * 4] for y in range(top, top + height // 11))
    return any(max(row[c::4]) > 100 for row in rows for c in range(3))


@step
def layout_options():
    """Starting on Today and the time at the top can be switched off, and that survives a restart."""
    def switch(on):
        open_app("--es route settings")
        tap("^Layout and shortcuts$")
        for label, option in options.items():
            tap(f"^{label}$")
            stored(option, str(on).lower())

    api.call("POST", "/tasks", {"title": "Sort the photos"})
    options = {"Start with Today": "startToday", "Show the time at the top": "showTime"}
    open_app()
    shown("^Today$")
    wait_for("the time at the top", time_at_top)
    switch(False)
    try:
        open_app()
        shown("^Inbox$")
        if screens.node_bounds("^Menu$"):
            raise RuntimeError("the app still starts with Today")
        # The app is in the UI dump while the page before it, with the time, still fades out. One look takes several seconds on
        # a slow machine, so there has to be time for more than one.
        wait_for("the time at the top to go", lambda: not time_at_top(), 30)
        tap("^Projects$")
        open_app("--es list INBOX")
        tap("^Sort the photos$")
        tap("^Delete$")
        x1, y1, x2, y2 = shown("^Bring back “Sort the photos”$")
        sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
        shown("^Sort the photos$")
    finally:
        switch(True)
    open_app()
    shown("^Menu$")


@step
def behaviour_options():
    """The minutes a task is put off by are the ones chosen in the settings."""
    def choose(minutes):
        open_app("--es route settings")
        tap("^Times and reminders$")
        tap("^Snooze and postpone by$")
        tap(f"^{minutes} minutes$")
        stored("putOffMinutes", minutes)

    choose(60)
    try:
        api.call("POST", "/tasks", {"title": "Call the bank"})
        open_app("--es list INBOX")
        tap("^Call the bank$")
        tap("^Date & time$")
        shown("^Speak$|^Type$")
        put_off("Call the bank", 60)
    finally:
        choose(30)


@step
def appearance():
    """A choice shows at once and is kept, its list stays open, and all of it can be undone."""
    stored = lambda: sh(f"run-as {PKG} cat shared_prefs/settings.xml 2>/dev/null || true")
    kept = lambda name, value: wait_for(f"{name} {value}", lambda: re.search(rf'name="{name}">{value}<', stored()), 15)
    open_app("--es route settings")
    tap("^Appearance$")
    tap("^Accent colour$")
    tap("^Blue$")
    kept("accentColour", "BLUE")
    tap("^Pink$")
    kept("accentColour", "PINK")
    sh("input keyevent BACK")
    shown("^Pink$")
    tap("^Colour strength$")
    tap("^Muted$")
    kept("strength", "MUTED")
    sh("input keyevent BACK")
    tap("^Text size$")
    tap("^Very large$")
    kept("textSize", "LARGEST")
    sh("input keyevent BACK")
    # The app stays open when its icon changes, and the launcher follows when the app is left.
    launcher = lambda: sh(f"cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER {PKG}")
    sh(f"am force-stop {PKG}; am start -W -n {PKG}/.icon.GREEN --es route look >/dev/null")
    tap("^App icon$")
    tap("^Blue$")
    kept("appIcon", "BLUE")
    time.sleep(3)
    shown("^Purple$")
    sh("input keyevent HOME")
    wait_for("the blue icon in the launcher", lambda: launcher().strip().endswith(".icon.BLUE"), 15)
    sh(f"am force-stop {PKG}")
    open_app("--es route look")
    shown("^Pink$")
    tap("^Reset appearance$")
    kept("accentColour", "GREEN")
    kept("strength", "VIVID")
    kept("textSize", "NORMAL")
    kept("appIcon", "GREEN")
    sh("input keyevent HOME")
    wait_for("the green icon in the launcher", lambda: launcher().strip().endswith(".icon.GREEN"), 15)


@step
def offline():
    """Without a connection the lists stay, a change waits, survives the end of the app and is sent later."""
    open_app("--es list INBOX")
    shown("^Inbox$")
    network(False)
    try:
        tap("^Complete “Gift idea for Kim”$")
        gone("^Gift idea for Kim$")
        time.sleep(UNDO_SECONDS + 2)
        open_app()
        tap("^Offline, 1 change waiting$")
        if tasks()["Gift idea for Kim"].get("completed_at"):
            raise RuntimeError("the emulator still has a connection")
        open_app("--es list INBOX")
        shown("^Inbox$")
        if screens.node_bounds("^Gift idea for Kim$"):
            raise RuntimeError("the task is back after a restart")
    finally:
        network(True)
    time.sleep(8)
    open_app()
    on_server("Gift idea for Kim", lambda t: t.get("completed_at"), 60)


@step
def sign_out():
    """Signing out removes the watch's token from the server and its lists from the watch."""
    tokens = len(api.call("GET", "/tokens")["tokens"])
    open_app("--es route settings")
    tap("^Sign out$")
    confirm(r"^Sign out\?$")
    shown("^Sign in on phone$")
    wait_for("token still on the server", lambda: len(api.call("GET", "/tokens")["tokens"]) == tokens - 1, 20)
    if screens.stored_lists():
        raise RuntimeError("the lists are still stored on the watch")
    token_choice_centred()


def token_choice_centred():
    """"Use an API token" has no surface of its own, so it has to stand in the middle between the row above and the
    edge button."""
    tap("^Sign in on watch$")
    shown("^Password$")
    screens.scroll_to_end(size())
    screens.settled_bounds("^Use an API token$")
    nodes = [(n.get("text"), n.get("clickable") == "true", tuple(map(int, re.findall(r"\d+", n.get("bounds")))))
             for n in ET.fromstring(screens.ui_dump()).iter("node")]

    def button(label):
        """Bounds of the button around the last text [label]: "Sign in" is also the title of the page."""
        x1, y1, x2, y2 = [b for text, _, b in nodes if text == label][-1]
        return next(b for _, clickable, b in nodes if clickable and b[0] <= x1 and b[1] <= y1 and b[2] >= x2 and b[3] >= y2)

    dp = int(re.findall(r"\d+", sh("wm density"))[-1]) / 160
    _, top, _, bottom = [b for text, _, b in nodes if text == "Use an API token"][-1]
    off = ((top + bottom) - (button("Password")[3] + button("Sign in")[1])) / 2 / dp
    if abs(off) > 3:
        raise RuntimeError(f"'Use an API token' is {abs(off):.1f} dp too {'low' if off > 0 else 'high'}")


@step
def access_removed():
    """A token removed on the server: the watch says so at the top of the start page, where it is seen without scrolling,
    and signing in again offers a code for the phone, as this server has no page for it."""
    screens.sign_in(SERVER)
    for token in api.call("GET", "/tokens")["tokens"]:
        if token["name"].startswith("OpenTodoWear"):
            api.call("DELETE", f"/tokens/{token['id']}", {})  # a write with the session cookie needs a JSON body
    open_app(with_relay())
    shown("^Sign in again$", 30)
    tap("^Sign in again$")
    tap("^Sign in on phone$")
    shown("^Scan with phone$", 30)


@step
def phone_on_wifi():
    """Without the relay the watch offers the way over the Wi-Fi. Whoever says no on the watch is not signed in; with a new
    code it works, also when the phone loads the page anew."""
    def wifi_code():
        tap("^Sign in on phone$")
        shown("^The sign-in service cannot be reached", 30)
        tap("^Sign in over Wi-Fi$")
        shown("^The phone must be on the same Wi-Fi$", 40)

    forget()
    before = len(watch_tokens(api))
    open_app(with_relay("http://localhost:9"))
    wifi_code()
    with Phone() as phone:
        phone.server()
        phone.do(**account())
        shown(r"^Sign in\?$", 30)
        tap("^Don't sign in$")
        phone.expect(None, "^Not signed in")
    shown("^New code$")
    if len(watch_tokens(api)) != before:
        raise RuntimeError("signed in although the watch said no")
    open_app(with_relay("http://localhost:9"))
    wifi_code()
    with Phone() as phone:
        phone.do(reload=True)
        phone.expect("server", "")
        phone.server()
        phone.do(**account())
        shown(r"^Sign in\?$", 30)
        tap("^Sign in$")
        phone.expect(None, "^Done")
    shown("^Today$", 30)


@step
def phone_other_way():
    """The code page has the other way below the code, and back."""
    forget()
    open_app(with_relay())
    tap("^Sign in on phone$")
    shown("^Works on any network$", 30)
    tap("^On the same Wi-Fi$")
    shown("^The phone must be on the same Wi-Fi$", 40)
    tap("^Over the internet$")
    shown("^Works on any network$", 30)


@step
def encrypted_account():
    """An end-to-end encrypted account (ci/seed_encrypted.mjs): unlocked with the passphrase, by phone; the lists and a
    filter work, and a new task reaches the server sealed."""
    email = "vault@example.com"
    vault = Api(SERVER)
    vault.call("POST", "/auth/login", {"email": email, "password": PASSWORD})

    def titles():
        return [t["title"] for t in vault.call("GET", "/tasks")["tasks"]]

    forget()
    open_app(with_relay())
    tap("^Sign in on phone$")
    with Phone() as phone:
        phone.server()
        phone.do(**account(email))
        shown(r"^Sign in\?$", 30)
        tap("^Sign in$")
        phone.expect("locked", "")
        phone.do(press="switch")  # Later
        phone.expect(None, "^Done")
    tap("^Unlock$")
    tap("^Enter on phone$")
    with Phone() as phone:
        phone.do(passphrase="grüne Birnen")
        phone.expect("locked", "wrong")
        phone.do(passphrase="grüne Äpfel im Winter")
        phone.expect(None, "^Done")
    shown("^Today$", 30)
    open_app("--es list TODAY")
    shown("^Call the lawyer$", 30)
    open_app("--es route browse/FILTERS")
    tap("^Errands$")
    shown("^Pick up the test results$")
    before = titles()
    open_app("--es add 1 --es line 'Buy flowers tomorrow 6pm #Home'")
    shown("^Buy flowers$", 30)
    tap("^Save$")
    wait_for("the new task on the server", lambda: len(titles()) == len(before) + 1, 30)
    if any(not t.startswith("enc:") for t in titles()):
        raise RuntimeError(f"readable on the server: {titles()}")
    open_app("--es list UPCOMING")
    tap("^Buy flowers$")
    shown("^Date & time$")
    # A new name, description and comment are sealed as well, and readable on the watch.
    before = vault.call("GET", "/tasks")["tasks"]
    tap("^Buy flowers$")
    rewrite("^Name$", "Buy tulips")
    tap("^Description$")
    rewrite("^Description$", "Two dozen red ones")

    def new():
        """The fields of the task that are not as before."""
        old = {t["id"]: t for t in before}
        return [t[f] for t in vault.call("GET", "/tasks")["tasks"] for f in ("title", "description") if t[f] != old[t["id"]][f]]

    wait_for("the new name and description on the server", lambda: len(new()) == 2, 30)
    task = next(t["id"] for t in vault.call("GET", "/tasks")["tasks"] if t["title"] in new())
    open_app(f"--es task {task}")
    shown("^Buy tulips$")
    tap("^Comments$")
    tap("^Comment: Type$|^Add comment$")
    rewrite("^Add comment$", "From the market")
    shown("^From the market$")
    comments = wait_for("the comment on the server", lambda: vault.call("GET", f"/tasks/{task}/comments")["comments"], 30)
    if any(not text.startswith("enc:") for text in new() + [c["body"] for c in comments]):
        raise RuntimeError(f"readable on the server: {new()} {comments}")
    open_app(f"--es task {task}")
    tap("^Comments$")
    shown("^From the market$")


def confirm(question):
    """Answers a dialog with yes. The button has only an icon: the right one of the two."""
    shown(question)
    x, y = clickable_right()
    sh(f"input tap {x} {y}")


def clickable_right():
    """Centre of the rightmost button on screen."""
    nodes = re.findall(r'clickable="true"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', screens.ui_dump())
    x1, y1, x2, y2 = max((tuple(map(int, n)) for n in nodes), key=lambda b: b[0])
    return (x1 + x2) // 2, (y1 + y2) // 2


def crashed():
    log = sh("logcat -d -b crash")
    return PKG in log and log[-1500:]


def main():
    global in_vain
    screens.SERIAL = SERIAL
    api.call("POST", "/auth/login", {"email": EMAIL, "password": PASSWORD})
    chosen = [s for s in STEPS if not ONLY or s.__name__ in ONLY]
    if ONLY - {s.__name__ for s in STEPS}:
        sys.exit(f"unknown steps; known: {', '.join(s.__name__ for s in STEPS)}")
    screens.prepare(APK)
    sh("logcat -G 16M || true")  # else only the last steps are in it at the end
    sh("logcat -b crash -c")
    if ONLY and "phone_sign_in" not in ONLY:
        screens.sign_in(SERVER)
    failed = 0
    for f in chosen:
        start = time.monotonic()
        in_vain = None
        try:
            f()
            if trace := crashed():
                sh("logcat -b crash -c")
                raise RuntimeError(f"the app crashed:\n{trace}")
            print(f"ok   {f.__name__} ({time.monotonic() - start:.0f} s)", flush=True)
        except Exception as e:  # noqa: BLE001 - reported, the next step starts afresh
            failed += 1
            front = sh("dumpsys activity activities | grep -m1 ResumedActivity || true").strip()
            print(f"FAIL {f.__name__} ({time.monotonic() - start:.0f} s): {e}\n     in front: {front}", flush=True)
            # Now, and when something was last waited for in vain: a step tidies up before it gets here.
            for name, picture in ((f.__name__, screens.screencap()), (f"{f.__name__}-waited", in_vain)):
                if picture:
                    with open(f"flow-fail-{name}.png", "wb") as image:
                        image.write(picture)
            if f is phone_sign_in:  # the others need an account
                screens.sign_in(SERVER)
    print(f"\n{len(chosen) - failed} passed, {failed} failed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
