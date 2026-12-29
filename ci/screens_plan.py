#!/usr/bin/env python3
"""Which screens a /screens run takes: all, or the groups and screen names given after the command.

Usage: screens_plan.py "<comment or selection>" [--by-emulator]
       e.g. "/screens lists task", "/screens fresh lists"
Prints a JSON matrix for GitHub Actions, one entry per runner:
[{"name": "lists", "screens": "today,inbox,...", "device": "round", "fresh": false, "image": ..., ...}, ...]
The round displays get one runner per group. Every other emulator (ci/screens_config.py) has few displays and
takes all chosen screens on SHARDS runners (whole groups each, so screens taken in one sequence stay together), named
after the emulator ("square-1", "square-2"; just "square" if the chosen screens are in one group). The groups are
spread by their estimated time (start, steps and swipes per sequence, as ci/screens.py takes them), not their count.
--by-emulator: fewer runners (the warm-up's "before" screenshots, .github/workflows/warm-up.yml): the round displays
are split like that too, every other emulator gets one runner.
The word "fresh" sets "fresh" in every entry: the run takes all "before" screenshots itself instead of reusing the
warm-up's (e.g. when one of those is wrong).
Unknown words are reported on stderr and make the run fail, so typos do not silently take everything.
"""
import argparse
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import screens as shots  # noqa: E402  (how ci/screens.py forms sequences and which steps it runs)
from screens_config import CONFIG, DEVICES, displays, slug  # noqa: E402

parser = argparse.ArgumentParser(description="Runners of a /screens run (see the top of this file).")
parser.add_argument("selection")
parser.add_argument("--by-emulator", action="store_true")
args = parser.parse_args()

screens = CONFIG["screens"]
# screens.json comes from the pull request (possibly a fork). Its names end up in file names, artifact names, job
# names and the PR comment, so only plain names are accepted; the other jobs get this checked copy.
SCREEN_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9 .%()+-]{0,59}")  # no comma: the matrix lists screens with commas
DISPLAY_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9 ,.%()+-]{0,59}")
GROUP_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,29}")
SHARDS = 2
# Estimated seconds (ci/screens.py): a start with its reset and settling, a capture, an "expect" check, and steps.
START, CAPTURE, EXPECT = 3.0, 0.5, 1.0
STEP_SECONDS = {"tap": 1.3, "back": 1.3, "tap_text": 3.0}


problems = []


def valid_regex(pattern):
    try:
        re.compile(pattern)
        return True
    except re.error:
        return False


if not isinstance(screens, list) or not 0 < len(screens) <= 100:
    problems.append("screens must be a list of 1 to 100 screens")
    screens = []
for s in screens:
    if not isinstance(s, dict) or not isinstance(s.get("name"), str) or not SCREEN_NAME.fullmatch(s["name"]):
        problems.append(f"screen name {s.get('name') if isinstance(s, dict) else s!r} (allowed: {SCREEN_NAME.pattern})")
    elif not isinstance(s.get("group"), str) or not GROUP_NAME.fullmatch(s["group"]):
        problems.append(f"group {s.get('group')!r} of {s['name']!r} (allowed: {GROUP_NAME.pattern})")
    elif "fresh" in (s["group"], slug(s["name"])):
        problems.append(f"{s['name']!r}: \"fresh\" is reserved (it is a switch of /screens)")
    elif not isinstance(s.get("steps"), list):
        problems.append(f"steps of {s['name']!r} must be a list")
    elif not isinstance(s.get("extras", ""), str):
        problems.append(f"extras of {s['name']!r} must be a text")
    elif "expect" in s and not (isinstance(s["expect"], str) and 0 < len(s["expect"]) <= 100 and valid_regex(s["expect"])):
        problems.append(f"expect of {s['name']!r} must be a regular expression of at most 100 characters")
try:
    all_displays = displays()
except (KeyError, TypeError, AttributeError) as e:
    sys.exit(f"screens.json: invalid displays ({e!r})")
if not 0 < len(all_displays) <= 20:
    problems.append("1 to 20 displays")
for d in all_displays:
    if not isinstance(d.get("name"), str) or not DISPLAY_NAME.fullmatch(d["name"]):
        problems.append(f"display name {d.get('name')!r} (allowed: {DISPLAY_NAME.pattern})")
if not problems:
    for kind, items in (("screen", [s["name"] for s in screens]), ("display", [d["name"] for d in all_displays])):
        slugs = [slug(n) for n in items]
        if len(set(slugs)) != len(slugs):
            problems.append(f"two {kind}s with the same file name: {', '.join(sorted(items))}")
if problems:
    sys.exit("screens.json rejected: " + "; ".join(problems))

words = [w.lower() for w in args.selection.replace("/screens", " ").split()]
fresh = "fresh" in words
words = [w for w in words if w != "fresh"]
groups = sorted({s["group"] for s in screens}, key=[s["group"] for s in screens].index)
names = {s["name"].lower().replace(" ", "-"): s["name"] for s in screens}

chosen = set()
unknown = []
for w in words:
    if w in groups:
        chosen |= {s["name"] for s in screens if s["group"] == w}
    elif w.replace(" ", "-") in names:
        chosen.add(names[w.replace(" ", "-")])
    else:
        unknown.append(w)
if unknown:
    print(f"Unknown screens or groups: {', '.join(unknown)}. Groups: {', '.join(groups)}; "
          f"screens: {', '.join(names)}", file=sys.stderr)
    sys.exit(1)
if not chosen:
    chosen = {s["name"] for s in screens}
by_emulator = args.by_emulator
runners = [(g, "round", [s["name"] for s in screens if s["group"] == g and s["name"] in chosen]) for g in groups]


def step_seconds(step):
    """Estimated seconds of a step (screens.json is data from the pull request: anything odd counts as a tap)."""
    try:
        if step[0] == "swipe":
            return float(step[5]) / 1000 + 1.2
        if step[0] == "to_end":
            return 25.0
        if step[0] == "sleep":
            return float(step[1])
        return STEP_SECONDS.get(step[0], 1.3)
    except (IndexError, KeyError, TypeError, ValueError):
        return 1.3


def seconds(group):
    """Estimated time of a group's chosen screens on one display, in sequences as ci/screens.py takes them."""
    total = 0.0
    for seq in shots.sequences([s for s in screens if s["group"] == group and s["name"] in chosen]):
        total += START
        done = 0
        for screen in seq:
            steps = screen["steps"]
            total += sum(step_seconds(st) for st in steps[done:]) + CAPTURE + (EXPECT if screen.get("expect") else 0)
            done = len(steps)
    return total


def shards(device):
    """The chosen screens of one emulator, split by group into up to SHARDS runners of about equal time: the longest
    group first, each to the runner with the least so far."""
    taken = [g for g in groups if any(s["group"] == g and s["name"] in chosen for s in screens)]
    count = 1 if by_emulator and device != "round" else min(SHARDS, len(taken))
    cost = {g: seconds(g) for g in taken}
    parts, load = [[] for _ in range(count)], [0.0] * count
    for g in sorted(taken, key=lambda g: -cost[g]):
        i = min(range(count), key=lambda k: (load[k], k))
        parts[i].append(g)
        load[i] += cost[g]
    parts = sorted((p for p in parts if p), key=lambda p: min(groups.index(g) for g in p))
    result = []
    for i, part in enumerate(parts, 1):
        name = device if len(parts) == 1 else f"{device}-{i}"
        print(f"{name}: {', '.join(g for g in groups if g in part)} (about {sum(cost[g] for g in part):.0f} s per display)",
              file=sys.stderr)
        result.append((name, device, [s["name"] for s in screens if s["group"] in part and s["name"] in chosen]))
    return result


if by_emulator:
    runners = shards("round")
others = sorted({d["device"] for d in displays()} - {"round"}, key=list(DEVICES).index)
for device in others:
    runners += shards(device)
names_used = [name for name, _, _ in runners]
if len(set(names_used)) != len(names_used):
    twice = sorted({n for n in names_used if names_used.count(n) > 1})
    sys.exit(f"A group has the name of an emulator's runner: {', '.join(twice)}")
print(json.dumps([{"name": name, "screens": ",".join(taken), "device": device, "fresh": fresh,
                   **{key: DEVICES[device][key] for key in ("image", "profile", "cache", "config")}}
                  for name, device, taken in runners if taken]))
