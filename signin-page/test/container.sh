#!/usr/bin/env bash
# Builds the page's image from the commit that is checked out, runs it as restricted as README.md says, and compares what
# it serves with the commit.
set -euo pipefail
cd "$(dirname "$0")/../.."

name=opentodowear-signin-test
commit=$(git rev-parse HEAD)
trap 'docker rm -f "$name" > /dev/null 2>&1 || true' EXIT
git archive "$commit" signin-page app/src/main/assets/signin |
  docker build -q -f signin-page/Dockerfile --build-arg COMMIT="$commit" -t "$name" -
docker run -d --name "$name" -p 127.0.0.1::8080 --read-only --tmpfs /tmp:size=8m,mode=1777 --cap-drop ALL \
  --security-opt no-new-privileges --memory 64m "$name" > /dev/null
timeout 60 sh -c "until [ \"\$(docker inspect -f '{{.State.Health.Status}}' $name)\" = healthy ]; do sleep 1; done" ||
  { docker logs "$name"; exit 1; }
origin=http://$(docker port "$name" 8080 | head -1)
signin-page/verify.sh "$origin" "$commit"

fail() { echo "error: $*" >&2; exit 1; }
# Scripts need a JavaScript type (nosniff), other paths do not exist, and an error has the headers too.
curl -sI "$origin/page.js" | grep -qiE '^content-type: (text|application)/javascript' || fail "page.js: wrong type"
for path in _headers nothing-here ../nginx.conf; do
  answer=$(curl -si --path-as-is "$origin/$path")
  grep -qE '^HTTP/1.1 40[04]' <<< "$answer" || fail "/$path is served"
done
curl -si "$origin/nothing-here" | grep -qi '^content-security-policy: ' || fail "an error has no headers"
[ -z "$(docker logs "$name" 2>&1)" ] || { docker logs "$name"; fail "the container logs requests"; }
echo "ok: container"
