#!/usr/bin/env bash
# Records the review walkthrough (scripts/record.ts, or another recording script such as
# scripts/record-hero.ts or scripts/record-mw3.ts) in the digest-pinned Playwright image, offline.
# Usage (from marketing-site/, after npm ci --ignore-scripts and npm run build):
#   scripts/record-in-container.sh OUT_DIR [scripts/record-hero.ts | scripts/record-mw3.ts]
set -euo pipefail
cd "$(dirname "$0")/.."
image="$(sed -n "s/^image='\(.*\)'$/\1/p" scripts/e2e-in-container.sh)"
out="${1:?usage: record-in-container.sh OUT_DIR [SCRIPT]}"
script="${2:-scripts/record.ts}"
case "$script" in
  scripts/record.ts|scripts/record-hero.ts|scripts/record-mw3.ts) ;;
  *) echo "record-in-container: unknown recording script $script" >&2; exit 2 ;;
esac
mkdir -p "$out"
out="$(cd "$out" && pwd)"
modules="${MARKETING_CONTAINER_NODE_MODULES:-$PWD/node_modules}"
exec docker run --rm --network none --shm-size=1g --user "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$PWD:/site:ro" -v "$modules:/site/node_modules:ro" -v "$out:/out" -w /site "$image" \
  sh -c 'node scripts/serve.ts --port 4322 > /tmp/serve.log 2>&1 & sleep 1; node "$0" --out /out' "$script"
