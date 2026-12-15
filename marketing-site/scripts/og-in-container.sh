#!/usr/bin/env bash
# Renders (or, with --check, verifies) the Open Graph image in the digest-pinned Playwright image of
# scripts/e2e-in-container.sh, offline, as the caller's user, with a read-only checkout: only
# public/og/ (when writing) and build/ are writable. Usage (from marketing-site/, after
# npm ci --ignore-scripts): scripts/og-in-container.sh [--check]
set -euo pipefail
cd "$(dirname "$0")/.."
image="$(sed -n "s/^image='\(.*\)'$/\1/p" scripts/e2e-in-container.sh)"
modules="${MARKETING_CONTAINER_NODE_MODULES:-$PWD/node_modules}"
mkdir -p build public/og
og_mode=ro
if [ "${1:-}" != --check ]; then og_mode=rw; fi
exec docker run --rm --network none --read-only --tmpfs /tmp:exec \
  --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$PWD:/site:ro" -v "$PWD/build:/site/build" -v "$PWD/public/og:/site/public/og:$og_mode" \
  -v "$modules:/site/node_modules:ro" -w /site "$image" node scripts/og.ts "$@"
