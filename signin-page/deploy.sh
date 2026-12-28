#!/usr/bin/env bash
# Uploads the page of the commit that is checked out to Cloudflare. Run by .github/workflows/deploy.yml. Needs
# `npm ci` in relay/, whose wrangler it uses, and CLOUDFLARE_API_TOKEN and CLOUDFLARE_ACCOUNT_ID.
#
# Usage: signin-page/deploy.sh [--dry-run]    --dry-run: checks the configuration, uploads nothing, needs no token
set -euo pipefail
cd "$(dirname "$0")/.."

commit=$(git rev-parse HEAD)
if [ "${1:-}" != --dry-run ]; then
  git merge-base --is-ancestor "$commit" origin/main || { echo "error: $commit is not on main" >&2; exit 1; }
fi
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# From the commit and not from the directory: a file that is not committed must not go online.
git archive "$commit" app/src/main/assets/signin signin-page | tar -x -C "$tmp"
site=$tmp/signin-page
mv "$tmp/app/src/main/assets/signin" "$site/public"
mv "$site/_headers" "$site/public/_headers"
echo "$commit" > "$site/public/version.txt"
relay/node_modules/.bin/wrangler deploy --config "$site/wrangler.jsonc" --message "$commit" "$@"
