#!/usr/bin/env bash
# Usage (from marketing-site/, after `npm run build` and `npm ci --ignore-scripts` in deploy/):
#   scripts/worker-integration-in-container.sh
#
# The waitlist Worker's integration suite (scripts/worker-integration.ts; MW.4 criteria 3, 4 and 6)
# on workerd through `wrangler dev --local`, in the digest-pinned Playwright image of
# scripts/e2e-in-container.sh (workerd ships glibc binaries only, so not on Alpine), with no network,
# a read-only root and repository, a /tmp of its own, no capabilities and no privilege gain. Wrangler
# runs from the deploy project's tree (deploy/node_modules, mounted read-only); nothing reaches
# Cloudflare: no account, no login, no token. Keys are generated inside the container and vanish with it.
#
# The installed deploy tree must be one for Linux with glibc on the machine's architecture: in CI it is
# the runner's `npm ci`; elsewhere pass one in MARKETING_DEPLOY_NODE_MODULES (README, "Waitlist Worker").
set -euo pipefail
cd "$(dirname "$0")/.."
image="$(sed -n "s/^image='\(.*\)'$/\1/p" scripts/e2e-in-container.sh)"
modules="${MARKETING_DEPLOY_NODE_MODULES:-$PWD/deploy/node_modules}"
if [ ! -x "$modules/.bin/wrangler" ] || [ ! -f dist/_headers ]; then
  echo "worker-integration: run 'npm run build' and 'npm ci --ignore-scripts' in deploy/ first" >&2
  exit 1
fi
repository="$(cd .. && pwd)"
# The mount point of the tree inside the read-only repository mount (ignored by git).
mkdir -p deploy/node_modules
docker image inspect "$image" > /dev/null 2>&1 || docker pull --quiet "$image" > /dev/null
exec docker run --rm --pull never --network none --read-only --tmpfs /tmp:exec \
  --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e CI=1 -e WRANGLER_SEND_METRICS=false \
  -v "$repository:/repo:ro" -v "$modules:/repo/marketing-site/deploy/node_modules:ro" -w /repo/marketing-site \
  "$image" node scripts/worker-integration.ts
