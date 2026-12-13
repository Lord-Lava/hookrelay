#!/usr/bin/env bash
# Usage (from docs-site/, after npm ci --ignore-scripts): scripts/run-in-container.sh <script>...
#   for example: scripts/run-in-container.sh lint test
#
# Runs package.json scripts the way `npm run` does (the script's command line under sh, with
# node_modules/.bin on PATH), but in the digest-pinned Playwright image of scripts/e2e-in-container.sh,
# offline (--network none), as the caller's user, with the repository mounted (the checks read docs/
# and backend/src/test/). The lint step and the unit tests run here in CI, so ESLint and its plugins
# (docs/dependency-review.md, decision D-DD32) never execute with network access or credentials. npm
# itself is not run in the container.
#
# The installed tree must be one for Linux with glibc on the machine's architecture: in CI it is the
# runner's `npm ci`. Elsewhere (macOS, or a musl tree), install one beside the host's and pass it in
# DOCS_CONTAINER_NODE_MODULES, which is mounted over node_modules/ (README, "Checks in a container").
set -euo pipefail
cd "$(dirname "$0")/.."
image="$(sed -n "s/^image='\(.*\)'$/\1/p" scripts/e2e-in-container.sh)"
if [ -z "$image" ]; then
  echo "run-in-container: no image in scripts/e2e-in-container.sh" >&2
  exit 1
fi
if [ "$#" -eq 0 ]; then
  echo "usage: scripts/run-in-container.sh <package.json script>..." >&2
  exit 2
fi
for name in "$@"; do
  if ! node -e 'process.exit(typeof require("./package.json").scripts[process.argv[1]] === "string" ? 0 : 1)' "$name"; then
    echo "run-in-container: package.json has no script '$name'" >&2
    exit 2
  fi
done
modules="${DOCS_CONTAINER_NODE_MODULES:-$PWD/node_modules}"
if [ ! -d "$modules/eslint" ]; then
  echo "run-in-container: $modules has no installed tree; run 'npm ci --ignore-scripts' first" >&2
  exit 1
fi
repository="$(cd .. && pwd)"
docker run --rm --network none --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e CI=true -e ASTRO_TELEMETRY_DISABLED=1 \
  -v "$repository:/repo" -v "$modules:/repo/docs-site/node_modules" -w /repo/docs-site "$image" \
  sh -c 'export PATH="$PWD/node_modules/.bin:$PATH"
    for name do
      script=$(node -e "process.stdout.write(require(\"./package.json\").scripts[process.argv[1]])" "$name")
      printf "> %s (offline, in the pinned Playwright image)\n> %s\n" "$name" "$script"
      sh -c "$script" || exit $?
    done' sh "$@"
