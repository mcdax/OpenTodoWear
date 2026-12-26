#!/usr/bin/env bash
# Starts a throwaway OpenTodo server on http://localhost:8080 with the demo account (ci/seed_server.py) and one with
# end-to-end encryption (ci/seed_encrypted.mjs, needs Node). The emulator reaches it as http://10.0.2.2:8080.
#
# Usage: demo_server.sh
set -euo pipefail

version=1.29.0
docker rm -fv opentodowear-demo > /dev/null 2>&1 || true
docker run -d --name opentodowear-demo -p 8080:8080 -e TZ="$(date +%Z)" \
  -e OPENTODO_SETUP_CODE=off -e OPENTODO_BASE_URL=http://localhost:8080 \
  "ghcr.io/opentodoapp/opentodo:$version" > /dev/null
python3 "$(dirname "$0")/seed_server.py" http://localhost:8080
node "$(dirname "$0")/seed_encrypted.mjs" http://localhost:8080
