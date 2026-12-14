#!/usr/bin/env bash
# Renders the built site in the digest-pinned Playwright image (the image docs-site uses), offline:
# the site is served on the container's loopback by scripts/serve.ts. The browsers come from the
# image; never `npx playwright install`.
# Usage (from marketing-site/, after npm ci --ignore-scripts and npm run build):
#   scripts/render-in-container.sh OUT_DIR [--pages /,/beta/]
set -euo pipefail
cd "$(dirname "$0")/.."
image='mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5'
out="${1:?usage: render-in-container.sh OUT_DIR [--pages LIST]}"
shift
mkdir -p "$out"
out="$(cd "$out" && pwd)"
modules="${MARKETING_CONTAINER_NODE_MODULES:-$PWD/node_modules}"
exec docker run --rm --network none --shm-size=1g --user "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$PWD:/site:ro" -v "$modules:/site/node_modules:ro" -v "$out:/out" -w /site "$image" \
  sh -c 'node scripts/serve.ts --port 4322 > /tmp/serve.log 2>&1 & sleep 1; node scripts/render.ts --out /out "$@"' render "$@"
