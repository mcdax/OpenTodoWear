#!/usr/bin/env bash
# Compares a live sign-in page with a commit of this repository, byte for byte: every file of the page and the headers of
# _headers. Read-only, no secrets; needs curl and git with that commit.
#
# Usage: signin-page/verify.sh [<origin>] [<commit, by default the one the page names in version.txt>]
# The commit has to be on origin/main, unless it is given. It sees what the page serves to this computer.
set -euo pipefail
cd "$(dirname "$0")/.."

fail() { echo "error: $*" >&2; exit 1; }
origin=${1:-https://signin.opentodowear.mcdax.de}
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

get() {
  local status
  status=$(curl -sS --max-time 20 --path-as-is -D "$tmp/headers" -o "$tmp/body" -w '%{http_code}' "$origin/$1")
  [ "$status" = 200 ] || fail "$origin/$1: status $status"
}

get version.txt
commit=$(tr -d '\n' < "$tmp/body")
[[ "$commit" =~ ^[0-9a-f]{40}$ ]] || fail "version.txt names no commit"
if [ -n "${2:-}" ]; then
  [ "$commit" = "$2" ] || fail "the page is at $commit, not at $2"
else
  git merge-base --is-ancestor "$commit" origin/main 2> /dev/null || fail "the page is at $commit, which is not on main"
fi

page=app/src/main/assets/signin
files=$(git ls-tree --name-only "$commit" "$page/")
[ -n "$files" ] || fail "no page at $commit"
for file in $files; do
  name=${file#"$page/"}
  # Cloudflare sends /index.html on to /.
  [ "$name" != index.html ] || name=
  get "$name"
  git show "$commit:$file" | cmp -s - "$tmp/body" || fail "/$name is not the file of $commit"
  while IFS= read -r header; do
    tr -d '\r' < "$tmp/headers" | grep -qixF -- "$header" || fail "/$name: header missing: $header"
  done < <(git show "$commit:signin-page/_headers" | sed -n 's/^  //p')
done
echo "ok: $origin is the page of $commit"
