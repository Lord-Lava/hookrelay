#!/usr/bin/env bash
# Usage (from marketing-site/, after npm ci --ignore-scripts): scripts/check-deployment-in-container.sh OUT_FILE [check-deployment.ts args]
# Runs the post-deploy check (scripts/check-deployment.ts) with its browser part in the digest-pinned
# Playwright image that e2e-in-container.sh uses (its Chromium, never `npx playwright install`), as the
# caller's user, with a read-only root file system and checkout, no capabilities and no privilege gain.
# Unlike the e2e suite it needs the network: it checks the deployed origin and loads the real Turnstile
# script. The check imports helpers of docs-site/scripts/lib, so that directory is mounted beside the
# site (test/deployment-container.test.ts). Nothing it reads holds a secret (the check jobs have none).
# Its output goes to OUT_FILE only, so marketing-deploy.yml can scan it (scripts/scan-deploy-output.ts)
# before it is printed; the exit status is the check's.
set -euo pipefail
cd "$(dirname "$0")/.."
if [ "$#" -lt 1 ]; then
  echo "check-deployment-in-container: usage: $0 OUT_FILE [check-deployment.ts args]" >&2
  exit 2
fi
out=$1
shift
image='mcr.microsoft.com/playwright:v1.65.2-noble@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5'
modules="${MARKETING_CONTAINER_NODE_MODULES:-$PWD/node_modules}"
if [ ! -d "$modules/playwright-core" ]; then
  echo "check-deployment-in-container: run 'npm ci --ignore-scripts' in marketing-site/ first" >&2
  exit 1
fi
work="${MARKETING_DEPLOY_CHECK_DIR:?set MARKETING_DEPLOY_CHECK_DIR to the unpacked artefact}"
status=0
docker run --rm --shm-size=1g --read-only --tmpfs /tmp:exec \
  --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e CI=true \
  -v "$PWD:/site:ro" -v "$modules:/site/node_modules:ro" -v "$work:/artefact:ro" -w /site \
  -v "$PWD/../docs-site/scripts/lib:/docs-site/scripts/lib:ro" \
  "$image" node scripts/check-deployment.ts "$@" > "$out" 2>&1 || status=$?
exit "$status"
