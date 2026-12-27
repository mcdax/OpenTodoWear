#!/usr/bin/env python3
"""Checks that a release has none of the debug build's test hooks (DebugExtras in MainActivity.kt).

Usage: release_check.py <debug apk> <release apk or aab> [...]
Looks for the hooks' texts in the code. R8 renames classes but keeps such texts, so they show whether the code is in
there. The debug APK is the counterpart: a text that is missing there would prove nothing about the release, so that
fails too.
"""
import re
import sys
import zipfile

# The extra that stops syncing, the log lines of the sign-in without typing and of the button of a notification pressed
# from outside, and the file with the address in the code for the phone, which holds the key.
CODE = ("nosync", "debug sign-in", "debug press: ", "phone-code")


def contains(data, text):
    return text.encode() in data or text.encode("utf-16-le") in data


def traces(path):
    found = set()
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        dex = [n for n in names if re.search(r"(^|/)classes\d*\.dex$", n)]
        if not dex:
            sys.exit(f"{path}: no code found")
        for name in dex:
            data = z.read(name)
            found |= {text for text in CODE if contains(data, text)}
    return found


debug, *releases = sys.argv[1:]
if not releases:
    sys.exit(__doc__)
if missing := set(CODE) - traces(debug):
    sys.exit(f"{debug}: {sorted(missing)} not found, so this check would not notice them in a release either")
for release in releases:
    if found := traces(release):
        sys.exit(f"{release}: contains test hooks of the debug build: {sorted(found)}")
    print(f"{release}: no test hooks")
