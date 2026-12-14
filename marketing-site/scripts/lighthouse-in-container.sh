#!/usr/bin/env bash
# Usage (from marketing-site/, after npm ci --ignore-scripts and npm run build): scripts/lighthouse-in-container.sh
# Runs scripts/lighthouse.ts in the digest-pinned Playwright image of scripts/e2e-in-container.sh,
# offline (--network none), as the caller's user: first the self-test, which must find the
# over-budget fixture page over the budget, then every page of the build. Lighthouse audits the
# image's own Chromium; no browser is downloaded and no result leaves the container (reports:
# build/lighthouse/).
set -euo pipefail
cd "$(dirname "$0")/.."
image="$(sed -n "s/^image='\(.*\)'$/\1/p" scripts/e2e-in-container.sh)"
modules="${MARKETING_CONTAINER_NODE_MODULES:-$PWD/node_modules}"
if [ ! -d "$modules/lighthouse" ] || [ ! -f dist/_headers ]; then
  echo "lighthouse-in-container: run 'npm ci --ignore-scripts' and 'npm run build' in marketing-site/ first" >&2
  exit 1
fi
mkdir -p build
run() {
  # Read-only root file system and checkout (build/ and /tmp writable), no capabilities, no
  # privilege gain, no network, as in scripts/e2e-in-container.sh.
  docker run --rm --network none --shm-size=1g --read-only --tmpfs /tmp:exec \
    --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
    -e HOME=/tmp -e CI=true -v "$PWD:/site:ro" -v "$PWD/build:/site/build" -v "$modules:/site/node_modules:ro" \
    -w /site "$image" node scripts/lighthouse.ts "$@"
}
run --self-test
run
