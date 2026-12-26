#!/usr/bin/env bash
# Usage (from marketing-site/, after npm ci --ignore-scripts):
#   scripts/run-in-container.sh <script>...     for example: scripts/run-in-container.sh lint test
#   scripts/run-in-container.sh --self-test     only the isolation probe below
#
# Runs package.json scripts the way `npm run` does (the script's command line under sh, with
# node_modules/.bin on PATH), but in the digest-pinned Playwright image of scripts/e2e-in-container.sh,
# as the caller's user, with the flags of scripts/run-samples.ts: no network, a read-only root file
# system with a /tmp of its own, no capabilities and no privilege gain. The repository (the checks read
# docs/ and backend/src/test/) and the installed tree are mounted read-only, so code running in the
# container can still change the results it prints but cannot write anything that later runs on the
# host: no script, no node_modules/.bin entry, no Git hook. The lint step and the unit tests run here
# in CI, so ESLint and its plugins (docs/dependency-review.md, decision D-DD32) never execute with
# network access, credentials or a writable checkout. npm itself is not run in the container. The
# image's Node.js is the one that runs e2e and Lighthouse (26.14.0), not the pinned 26.15.0.
# The container sets MARKETING_SITE_OFFLINE_CONTAINER=1, without which `npm run lint` and `npm test` stop
# (scripts/require-container.ts).
#
# Every run starts with an isolation probe in the same container configuration: writes into the
# mounted repository, the installed tree and the Git directory must fail, /tmp must be writable and no
# network may be reachable; otherwise the run stops before any script.
#
# The installed tree must be one for Linux with glibc on the machine's architecture: in CI it is the
# runner's `npm ci`. Elsewhere (macOS, or a musl tree), install one beside the host's and pass it in
# MARKETING_CONTAINER_NODE_MODULES, which is mounted over node_modules/ (README, "Checks in a container").
set -euo pipefail
cd "$(dirname "$0")/.."
image="$(sed -n "s/^image='\(.*\)'$/\1/p" scripts/e2e-in-container.sh)"
if [ -z "$image" ]; then
  echo "run-in-container: no image in scripts/e2e-in-container.sh" >&2
  exit 1
fi
if [ "$#" -eq 0 ]; then
  echo "usage: scripts/run-in-container.sh --self-test | <package.json script>..." >&2
  exit 2
fi
self_test_only=false
if [ "$1" = "--self-test" ]; then
  self_test_only=true
  shift
  if [ "$#" -ne 0 ]; then
    echo "usage: scripts/run-in-container.sh --self-test" >&2
    exit 2
  fi
fi
for name in "$@"; do
  if ! node -e 'process.exit(typeof require("./package.json").scripts[process.argv[1]] === "string" ? 0 : 1)' "$name"; then
    echo "run-in-container: package.json has no script '$name'" >&2
    exit 2
  fi
done
modules="${MARKETING_CONTAINER_NODE_MODULES:-$PWD/node_modules}"
if [ ! -d "$modules/eslint" ]; then
  echo "run-in-container: $modules has no installed tree; run 'npm ci --ignore-scripts' first" >&2
  exit 1
fi
repository="$(cd .. && pwd)"

# The image, pulled with bounded retries (as scripts/run-samples.ts pulls its images): three attempts,
# 10 and 30 seconds apart, so a transient registry error does not fail an unrelated pull request.
pull() {
  docker image inspect "$image" > /dev/null 2>&1 && return 0
  local attempt
  for attempt in 1 2 3; do
    if docker pull --quiet "$image" > /dev/null; then
      return 0
    fi
    echo "run-in-container: docker pull ${image%@*}: attempt $attempt of 3 failed" >&2
    case "$attempt" in
      1) sleep 10 ;;
      2) sleep 30 ;;
    esac
  done
  echo "run-in-container: could not pull $image after 3 attempts (not verified)" >&2
  return 1
}

container() {
  docker run --rm --pull never --network none --read-only --tmpfs /tmp:exec \
    --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
    -e HOME=/tmp -e CI=true -e ASTRO_TELEMETRY_DISABLED=1 -e MARKETING_SITE_OFFLINE_CONTAINER=1 \
    -v "$repository:/repo:ro" -v "$modules:/repo/marketing-site/node_modules:ro" -w /repo/marketing-site \
    "$image" "$@"
}

# The isolation probe: PASS or FAIL per property, exit status 1 on any FAIL. A directory is probed by
# creating a file in it, an existing file by opening it for appending (which changes nothing when it
# succeeds); a probe file that could be created is removed again.
probe='status=0
writable() {
  if [ -d "$1" ]; then
    if (: > "$1/.run-in-container-probe") 2> /dev/null; then rm -f "$1/.run-in-container-probe"; return 0; fi
  elif [ -e "$1" ]; then
    if (: >> "$1") 2> /dev/null; then return 0; fi
  fi
  return 1
}
for target in /repo /repo/marketing-site/scripts /repo/marketing-site/package.json /repo/marketing-site/node_modules/.bin /repo/.git /repo/.git/hooks; do
  [ -e "$target" ] || continue
  if writable "$target"; then echo "FAIL: $target is writable"; status=1; else echo "PASS: $target is read-only"; fi
done
if writable /tmp; then echo "PASS: /tmp is writable"; else echo "FAIL: /tmp is not writable"; status=1; fi
if node -e "require(\"node:net\").connect(443, \"1.1.1.1\").on(\"connect\", () => process.exit(0)).on(\"error\", () => process.exit(1))"; then
  echo "FAIL: the network is reachable"; status=1
else
  echo "PASS: no network"
fi
exit $status'

pull
echo "> isolation probe (read-only repository and tree, no network)"
if ! container sh -c "$probe"; then
  echo "run-in-container: the container is not isolated; no script was run" >&2
  exit 1
fi
if [ "$self_test_only" = true ]; then
  exit 0
fi
container sh -c 'export PATH="$PWD/node_modules/.bin:$PATH"
    for name do
      script=$(node -e "process.stdout.write(require(\"./package.json\").scripts[process.argv[1]])" "$name")
      printf "> %s (offline, read-only, in the pinned Playwright image)\n> %s\n" "$name" "$script"
      sh -c "$script" || exit $?
    done' sh "$@"
