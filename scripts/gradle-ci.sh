#!/usr/bin/env bash
# Usage: scripts/gradle-ci.sh LOG_NAME GRADLE_ARGUMENT...
# Runs ./gradlew --no-daemon GRADLE_ARGUMENT... in backend/ for the CI workflows and writes the
# output to the console and to $RUNNER_TEMP/LOG_NAME.log. Maven Central sometimes answers dependency
# resolution with HTTP 429; only then the build is retried: at most five attempts in all, with an
# exponential back-off of 10, 20, 40 and 80 s, each with a random jitter of up to a quarter of the
# delay either way, so the jobs of one run do not retry in step. The waits add up to at most 187 s
# (15 delay units plus a quarter). Any other failure fails at once with Gradle's exit status
# reported (pipefail), never tee's.
#
# For the script's tests only: HOOKRELAY_GRADLE_DIR (default: backend/ of this checkout),
# HOOKRELAY_GRADLE_RETRY_DELAY_SECONDS (the delay unit, default 10),
# HOOKRELAY_GRADLE_RETRY_SEED (seeds the jitter) and HOOKRELAY_GRADLE_SLEEP (an executable called
# with the delay in seconds instead of sleep).
set -uo pipefail
if [ "$#" -lt 2 ] || ! [[ $1 =~ ^[a-z0-9-]+$ ]]; then
  echo "usage: scripts/gradle-ci.sh LOG_NAME GRADLE_ARGUMENT... (LOG_NAME matches [a-z0-9-]+)" >&2
  exit 2
fi
log="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/$1.log"
shift
attempts=5
delay_unit="${HOOKRELAY_GRADLE_RETRY_DELAY_SECONDS:-10}"
sleep_command="${HOOKRELAY_GRADLE_SLEEP:-sleep}"
if ! [[ $delay_unit =~ ^[0-9]+$ ]]; then
  echo "HOOKRELAY_GRADLE_RETRY_DELAY_SECONDS must be a whole number of seconds" >&2
  exit 2
fi
if [ -n "${HOOKRELAY_GRADLE_RETRY_SEED:-}" ]; then
  RANDOM=$HOOKRELAY_GRADLE_RETRY_SEED
fi
cd "${HOOKRELAY_GRADLE_DIR:-$(dirname "$0")/../backend}" || exit 2
for ((attempt = 1; attempt <= attempts; attempt++)); do
  if ./gradlew --no-daemon "$@" 2>&1 | tee "$log"; then
    exit 0
  fi
  if grep -q 'Received status code 429 from server' "$log"; then
    retry_reason='Gradle dependency resolution received HTTP 429'
    exhausted_reason='Gradle dependency resolution still received HTTP 429'
  elif grep -qE 'NVD Returned Status Code: (429|502|503|504)|NVD Update Failed: attempted to retrieve' "$log"; then
    retry_reason='Transient NVD API HTTP error'
    exhausted_reason='Transient NVD API HTTP error persisted'
  else
    exit 1
  fi
  if [ "$attempt" -eq "$attempts" ]; then
    echo "$exhausted_reason after $attempt attempts."
    exit 1
  fi
  nominal=$((delay_unit << (attempt - 1)))
  spread=$((nominal / 4))
  delay=$((nominal - spread + RANDOM % (2 * spread + 1)))
  echo "$retry_reason; retrying in ${delay}s (attempt $((attempt + 1))/$attempts)."
  "$sleep_command" "$delay"
done
