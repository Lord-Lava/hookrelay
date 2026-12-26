#!/usr/bin/env bash
# Usage (from marketing-site/, after npm ci --ignore-scripts and npm run build): scripts/e2e-in-container.sh [playwright args]
# Runs the Playwright suite (playwright.config.ts) in the digest-pinned Playwright image of the same
# version as @playwright/test (the image docs-site uses), offline (--network none: the site is served
# on the container's loopback by scripts/serve.ts with dist/_headers applied), as the caller's user,
# with a read-only root file system and checkout (only build/, where results go, and /tmp are
# writable), no capabilities and no privilege gain.
# The browsers come from the image; never `npx playwright install`. The installed tree must be one
# for Linux with glibc: in CI the runner's `npm ci`; elsewhere pass MARKETING_CONTAINER_NODE_MODULES.
set -euo pipefail
cd "$(dirname "$0")/.."
image='mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5'
modules="${MARKETING_CONTAINER_NODE_MODULES:-$PWD/node_modules}"
if [ ! -d "$modules/@playwright/test" ] || [ ! -f dist/_headers ]; then
  echo "e2e-in-container: run 'npm ci --ignore-scripts' and 'npm run build' in marketing-site/ first" >&2
  exit 1
fi
mkdir -p build
exec docker run --rm --network none --shm-size=1g --read-only --tmpfs /tmp:exec \
  --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e CI=true -e ASTRO_TELEMETRY_DISABLED=1 \
  -v "$PWD:/site:ro" -v "$PWD/build:/site/build" -v "$modules:/site/node_modules:ro" -w /site \
  "$image" node node_modules/@playwright/test/cli.js test "$@"
