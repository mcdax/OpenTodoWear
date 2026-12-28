#!/usr/bin/env bash
# Starts a throwaway relay for "Sign in on phone" (relay/selfhost) on http://localhost:8787, built from this checkout.
# The emulator reaches it as http://10.0.2.2:8787.
#
# Usage: demo_relay.sh
set -euo pipefail

relay=$(cd "$(dirname "$0")/../relay" && pwd)
docker build -q -f "$relay/selfhost/Dockerfile" -t opentodowear-relay "$relay"
docker rm -f opentodowear-relay > /dev/null 2>&1 || true
docker run -d --name opentodowear-relay --init --read-only --cap-drop ALL \
  --tmpfs /sessions:size=64m,mode=0700,uid=65532,gid=65532 -p 8787:8080 opentodowear-relay > /dev/null
for _ in $(seq 60); do
  curl -fsS http://localhost:8787/v1/health && exit
  sleep 0.5
done
docker logs opentodowear-relay
exit 1
