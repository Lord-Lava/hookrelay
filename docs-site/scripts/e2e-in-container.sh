#!/usr/bin/env bash
# Usage (from docs-site/, after npm ci --ignore-scripts and npm run build): scripts/e2e-in-container.sh [playwright args]
# Runs the Playwright suite (playwright.config.ts) in the digest-pinned Playwright image of the same
# version as @playwright/test, offline (--network none: the site is served on the container's
# loopback by scripts/serve.ts), as the caller's user. The browsers come from the image; never
# `npx playwright install`. scripts/check-stack-versions.py requires this reference to equal
# scripts/verify-dashboard-e2e.py's PLAYWRIGHT_IMAGE and the @playwright/test version.
set -euo pipefail
cd "$(dirname "$0")/.."
image='mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5'
if [ ! -d node_modules/@playwright/test ] || [ ! -f dist/_headers ]; then
  echo "e2e-in-container: run 'npm ci --ignore-scripts' and 'npm run build' in docs-site/ first" >&2
  exit 1
fi
exec docker run --rm --network none --shm-size=1g --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e CI=true -e ASTRO_TELEMETRY_DISABLED=1 \
  -v "$PWD:/site" -w /site "$image" node node_modules/@playwright/test/cli.js test "$@"
