#!/usr/bin/env bash
# Usage: scripts/docker-build-ci.sh LOG_NAME DOCKER_BUILD_ARGUMENT...
# Runs docker build --progress=plain DOCKER_BUILD_ARGUMENT... for the release workflow's backend
# image, whose build stage resolves every dependency online from an empty Gradle home (the release
# image is never seeded; docs/testing.md, "Caches"), and writes the output to the console and to
# $RUNNER_TEMP/LOG_NAME.log. Only a build that Gradle's dependency resolution failed with HTTP 429
# is retried: a "> Could not GET 'https://...'." line directly followed by Gradle's
# "> Received status code 429 from server: Too Many Requests" (the lines of run 48635295532). At most
# three attempts in all, after 30 and 60 s, each with a random jitter of up to a quarter of the delay
# either way (at most 112 s of waiting). A build whose log reports a dependency verification
# failure is never retried, whatever else it reports, and every retry runs the whole verification
# again. Every failure that is not retried, and the last 429 failure, exits with docker's own status.
#
# For the script's tests only: HOOKRELAY_DOCKER (default: docker),
# HOOKRELAY_DOCKER_BUILD_RETRY_DELAY_SECONDS (the delay unit, default 30),
# HOOKRELAY_DOCKER_BUILD_RETRY_SEED (seeds the jitter) and HOOKRELAY_DOCKER_BUILD_SLEEP (an
# executable called with the delay in seconds instead of sleep).
set -uo pipefail
if [ "$#" -lt 2 ] || ! [[ $1 =~ ^[a-z0-9-]+$ ]]; then
  echo "usage: scripts/docker-build-ci.sh LOG_NAME DOCKER_BUILD_ARGUMENT... (LOG_NAME matches [a-z0-9-]+)" >&2
  exit 2
fi
log="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/$1.log"
shift
attempts=3
docker_command="${HOOKRELAY_DOCKER:-docker}"
delay_unit="${HOOKRELAY_DOCKER_BUILD_RETRY_DELAY_SECONDS:-30}"
sleep_command="${HOOKRELAY_DOCKER_BUILD_SLEEP:-sleep}"
if ! [[ $delay_unit =~ ^[0-9]+$ ]]; then
  echo "HOOKRELAY_DOCKER_BUILD_RETRY_DELAY_SECONDS must be a whole number of seconds" >&2
  exit 2
fi
if [ -n "${HOOKRELAY_DOCKER_BUILD_RETRY_SEED:-}" ]; then
  RANDOM=$HOOKRELAY_DOCKER_BUILD_RETRY_SEED
fi
for ((attempt = 1; attempt <= attempts; attempt++)); do
  "$docker_command" build --progress=plain "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  if [ "$status" -eq 0 ]; then
    exit 0
  fi
  if grep -qE 'Dependency verification failed|failed verification' "$log"; then
    echo "The image build failed dependency verification (exit $status); not retried."
    exit "$status"
  fi
  if ! awk 'BEGIN { get = -1 }
            /> Could not GET .https:\/\/[^ ]+.\.$/ { get = NR; next }
            get == NR - 1 && /> Received status code 429 from server: Too Many Requests$/ { found = 1 }
            END { exit !found }' "$log"; then
    exit "$status"
  fi
  if [ "$attempt" -eq "$attempts" ]; then
    echo "Gradle's dependency resolution in the image build still received HTTP 429 on attempt $attempt of $attempts (exit $status)."
    exit "$status"
  fi
  nominal=$((delay_unit << (attempt - 1)))
  spread=$((nominal / 4))
  delay=$((nominal - spread + RANDOM % (2 * spread + 1)))
  echo "Gradle's dependency resolution in the image build received HTTP 429; retrying in ${delay}s (attempt $((attempt + 1))/$attempts)."
  "$sleep_command" "$delay"
done
