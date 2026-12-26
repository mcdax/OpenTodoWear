#!/usr/bin/env python3
"""Records app/src/main/baselineProfiles/startup-prof.txt from real cold starts of the debug build.

Usage: startup_profile.py <adb serial> <apk> <server> <output>
<server> as in flow_test.py. Run it after larger changes to the start; it is no check and not part of /test.
R8 places the classes and methods listed there together at the front of the app, and expands no wildcards, so they are
recorded instead of written by hand. Needs Android 13 or newer for "pm dump-profiles".
"""
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import screens  # noqa: E402
from screens import PKG, sh, start_app  # noqa: E402

HEADER = """\
# Startup profile: the app's own classes and methods that run in a cold start, up to today's tasks and the menu.
# Recorded by ci/startup_profile.py, do not edit. R8 lays the release out by it and expands no wildcards;
# baseline-prof.txt covers the rest of the app. H = hot, S = startup, P = used after the start, L = class.
"""
OWN = re.compile(r"^[HSP]*L" + PKG.replace(".", "/") + r"/")


def main():
    serial, apk, server, out = sys.argv[1:5]
    screens.SERIAL = serial
    screens.prepare(apk)
    screens.sign_in(server)
    sh(f"cmd package compile --reset {PKG}")  # forgets what signing in has run
    for extras in ("", "", "--es route menu"):
        sh(f"am force-stop {PKG}")
        start_app(extras)
        time.sleep(8)
        sh(f"am broadcast -a androidx.profileinstaller.action.SAVE_PROFILE {PKG}/androidx.profileinstaller.ProfileInstallReceiver")
        time.sleep(2)
    print(sh(f"pm dump-profiles --dump-classes-and-methods {PKG}").strip())
    lines = {line.strip() for line in sh(f"cat /data/misc/profman/{PKG}-primary.prof.txt").splitlines()}
    # Left out: the hooks of the debug build, which no release has.
    own = sorted(line for line in lines if OWN.match(line) and "/Debug" not in line)
    rules = {re.sub(r"^[HSP]+(?=L)", "HSP", line) for line in own}
    if not any("/MainActivity;" in r for r in rules):
        sys.exit(f"no profile of the start: {len(lines)} lines, {len(rules)} of the app")
    with open(out, "w", encoding="utf-8") as f:
        f.write(HEADER + "\n".join(sorted(rules, key=lambda r: (r.lstrip("HSP"), r))) + "\n")
    print(f"{len(rules)} rules")


if __name__ == "__main__":
    main()
