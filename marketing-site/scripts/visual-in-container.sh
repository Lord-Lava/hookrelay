#!/usr/bin/env bash
# Usage (from marketing-site/, after npm ci --ignore-scripts and npm run build):
#   scripts/visual-in-container.sh [playwright args]                     compare with e2e/visual/*.png
#   scripts/visual-in-container.sh --update-snapshots=changed [args]     rewrite changed baselines (review them)
# Runs the visual regression project (e2e/visual.spec.ts, MW.3) in the digest-pinned Playwright image
# of scripts/e2e-in-container.sh, always for linux/amd64: the CI runner's platform, so a baseline
# means the same pixels on every machine (on Apple silicon Docker emulates it, which is slower).
# Offline, as the caller's user, with a read-only root file system and checkout, no capabilities and
# no privilege gain, like the e2e run. Only build/ is writable, and e2e/visual/ as well when the
# arguments ask Playwright to update snapshots.
# The installed tree must be one for Linux with glibc on x86-64: in CI the runner's `npm ci`; elsewhere
# pass MARKETING_VISUAL_NODE_MODULES (README, "Visual regression").
set -euo pipefail
cd "$(dirname "$0")/.."
image="$(sed -n "s/^image='\(.*\)'$/\1/p" scripts/e2e-in-container.sh)"
if [ -z "$image" ]; then
  echo "visual-in-container: no image in scripts/e2e-in-container.sh" >&2
  exit 1
fi
modules="${MARKETING_VISUAL_NODE_MODULES:-$PWD/node_modules}"
if [ ! -d "$modules/@playwright/test" ] || [ ! -f dist/_headers ]; then
  echo "visual-in-container: run 'npm ci --ignore-scripts' and 'npm run build' in marketing-site/ first" >&2
  exit 1
fi
baselines=(-v "$PWD/e2e/visual:/site/e2e/visual:ro")
for argument in "$@"; do
  case "$argument" in
    -u|--update-snapshots|--update-snapshots=*) baselines=(-v "$PWD/e2e/visual:/site/e2e/visual") ;;
  esac
done
mkdir -p build e2e/visual
exec docker run --rm --platform linux/amd64 --network none --shm-size=1g --read-only --tmpfs /tmp:exec \
  --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e CI=true -e ASTRO_TELEMETRY_DISABLED=1 -e MARKETING_VISUAL=1 \
  -v "$PWD:/site:ro" -v "$PWD/build:/site/build" "${baselines[@]}" -v "$modules:/site/node_modules:ro" -w /site \
  "$image" node node_modules/@playwright/test/cli.js test --project visual "$@"
