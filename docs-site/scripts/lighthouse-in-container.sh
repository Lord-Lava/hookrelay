#!/usr/bin/env bash
# Usage (from docs-site/, after npm ci --ignore-scripts and npm run build): scripts/lighthouse-in-container.sh
# Runs scripts/lighthouse.ts in the digest-pinned Playwright image of scripts/e2e-in-container.sh,
# offline (--network none), as the caller's user: first the self-test, which must find the
# over-budget fixture page over the budget, then every page of the build. Lighthouse audits the
# image's own Chromium (playwright-core launches it); no browser is downloaded and no result leaves
# the container (reports: build/lighthouse/).
set -euo pipefail
cd "$(dirname "$0")/.."
image="$(sed -n "s/^image='\(.*\)'$/\1/p" scripts/e2e-in-container.sh)"
if [ -z "$image" ]; then
  echo "lighthouse-in-container: no image in scripts/e2e-in-container.sh" >&2
  exit 1
fi
if [ ! -d node_modules/lighthouse ] || [ ! -f dist/release.json ]; then
  echo "lighthouse-in-container: run 'npm ci --ignore-scripts' and 'npm run build' in docs-site/ first" >&2
  exit 1
fi
run() {
  docker run --rm --network none --shm-size=1g --user "$(id -u):$(id -g)" \
    -e HOME=/tmp -e CI=true -v "$PWD:/site" -w /site "$image" node scripts/lighthouse.ts "$@"
}
run --self-test
run
