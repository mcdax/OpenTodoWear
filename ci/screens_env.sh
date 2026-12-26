#!/usr/bin/env bash
# Prints what a /screens screenshot depends on besides the APK, the screen, the scripts and the date: the system image,
# the emulator and its options ($EMULATOR_OPTIONS of the workflow); sdkmanager installs the newest ones.
#
# Usage: screens_env.sh <system image package>
# Part of every screenshot's key (ci/screens.py --env): a "before" screenshot the warm-up stored is reused only if
# these are the same as in the run that reuses it. The server's version is in ci/demo_server.sh, one of the scripts.
set -euo pipefail

image=$1
revision() { sed -n 's/^Pkg.Revision=//p' "$1/source.properties"; }
image_revision=$(revision "$ANDROID_HOME/$(tr ';' '/' <<< "$image")")
echo "image $image $image_revision, emulator $(revision "$ANDROID_HOME/emulator"), options ${EMULATOR_OPTIONS:-}"
