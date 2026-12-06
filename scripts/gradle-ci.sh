#!/usr/bin/env bash
# Usage: scripts/gradle-ci.sh LOG_NAME GRADLE_ARGUMENT...
# Runs ./gradlew --no-daemon GRADLE_ARGUMENT... in backend/ for the CI workflows and writes the
# output to the console and to $RUNNER_TEMP/LOG_NAME.log. Maven Central sometimes answers dependency
# resolution with HTTP 429; only then the build is retried, at most three attempts in all, 10 s and
# 20 s apart. Any other failure fails at once with Gradle's exit status reported (pipefail), never
# tee's. HOOKRELAY_GRADLE_DIR (default: backend/ of this checkout) and
# HOOKRELAY_GRADLE_RETRY_DELAY_SECONDS (default 10, the delay unit) exist for the script's tests.
set -uo pipefail
if [ "$#" -lt 2 ] || ! [[ $1 =~ ^[a-z0-9-]+$ ]]; then
  echo "usage: scripts/gradle-ci.sh LOG_NAME GRADLE_ARGUMENT... (LOG_NAME matches [a-z0-9-]+)" >&2
  exit 2
fi
log="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/$1.log"
shift
delay_unit="${HOOKRELAY_GRADLE_RETRY_DELAY_SECONDS:-10}"
cd "${HOOKRELAY_GRADLE_DIR:-$(dirname "$0")/../backend}" || exit 2
for attempt in 1 2 3; do
  if ./gradlew --no-daemon "$@" 2>&1 | tee "$log"; then
    exit 0
  fi
  if ! grep -q 'Received status code 429 from server' "$log"; then
    exit 1
  fi
  if [ "$attempt" -eq 3 ]; then
    echo "Gradle dependency resolution still received HTTP 429 after $attempt attempts."
    exit 1
  fi
  delay=$((attempt * delay_unit))
  echo "Gradle dependency resolution received HTTP 429; retrying in ${delay}s (attempt $((attempt + 1))/3)."
  sleep "$delay"
done
