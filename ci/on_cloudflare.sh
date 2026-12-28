#!/usr/bin/env bash
# Waits until an address is answered by Cloudflare: after a first deploy the name still leads to the maintainer's server
# for a while, where the checks would pass as well.
#
# Usage: ci/on_cloudflare.sh <url> [<body to wait for>]
set -euo pipefail
for try in $(seq 120); do
  answer=$(curl -sS --max-time 10 -i "$1" | tr -d '\r') || answer=
  if head -1 <<< "$answer" | grep -q ' 200' && grep -qix 'server: cloudflare' <<< "$answer" &&
    { [ -z "${2:-}" ] || [ "$(tail -1 <<< "$answer")" = "$2" ]; }; then
    echo "ok: $1"
    exit 0
  fi
  echo "waiting for $1 ($try): $(head -1 <<< "$answer")"
  sleep 5
done
echo "::error::$1 is not answered by Cloudflare"
exit 1
