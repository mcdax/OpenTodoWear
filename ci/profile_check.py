#!/usr/bin/env python3
"""Checks that a release tells Android to compile the app's own code ahead of time (baseline profile).

Usage: profile_check.py <release apk or aab> [...]
Without such a profile, or with rules that match nothing, the build is green and only the watch is slow: after every
start its own code is interpreted first. So this reads the compiled profile in the finished file, with profgen from the
Android command line tools (on the PATH or in $ANDROID_HOME).
"""
import glob
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

# Kept by R8 with their names: the activity is in the manifest, the method overrides Android's.
HOT = re.compile(r"^H[SP]*Lde/mcdax/opentodowear/MainActivity;->onNewIntent\(", re.M)
PROFILES = ("assets/dexopt/baseline.prof", "BUNDLE-METADATA/com.android.tools.build.profiles/baseline.prof")


def profgen():
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    tool = shutil.which("profgen") or next(iter(sorted(glob.glob(f"{sdk}/cmdline-tools/*/bin/profgen"), reverse=True)), None)
    return tool or sys.exit("profgen not found; it is part of the Android command line tools")


def rules(path):
    """The compiled profile of an APK or app bundle as readable rules."""
    with zipfile.ZipFile(path) as z, tempfile.TemporaryDirectory() as tmp:
        name = next((n for n in PROFILES if n in z.namelist()), None)
        if not name:
            sys.exit(f"{path}: no baseline profile")
        prof, code, out = (os.path.join(tmp, n) for n in ("baseline.prof", "code.apk", "rules.txt"))
        with open(prof, "wb") as f:
            f.write(z.read(name))
        # profgen wants an APK. In a bundle the code is in base/dex.
        with zipfile.ZipFile(code, "w") as apk:
            for n in z.namelist():
                if m := re.fullmatch(r"(?:base/dex/)?(classes\d*\.dex)", n):
                    apk.writestr(m.group(1), z.read(n))
        subprocess.run([profgen(), "dumpProfile", "-p", prof, "-a", code, "-o", out], check=True)
        with open(out) as f:
            return f.read()


if not sys.argv[1:]:
    sys.exit(__doc__)
for release in sys.argv[1:]:
    text = rules(release)
    if not HOT.search(text):
        sys.exit(f"{release}: the baseline profile does not cover the app's own code")
    print(f"{release}: baseline profile with {len(re.findall(r'^H', text, re.M))} hot methods, the app's own among them")
