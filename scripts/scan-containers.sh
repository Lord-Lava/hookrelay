#!/usr/bin/env bash
# Usage: scripts/scan-containers.sh [TOOL_IMAGE...]
# Scans the tracked files for secrets, the application image hookrelay-review:local
# (backend/build/reports/trivy-image.json) and every CI test-tool image given as an argument, for
# example the Newman image hookrelay-newman:ci (trivy-image-<reference>.json), all with the same
# HIGH/CRITICAL gate. No finding is ignored here: an exception needs the maintainer's approval of
# its record in docs/dependency-review.md before any ignore entry may be added.
set -euo pipefail
cd "$(dirname "$0")/.."
# Official multi-platform Trivy 0.76.2 image, pinned by digest.
scanner='aquasec/trivy:0.76.2@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb'
report_dir="$PWD/backend/build/reports"
scan_cache="${HOOKRELAY_TRIVY_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/hookrelay/trivy}"
mkdir -p "$report_dir" "$scan_cache"
scan_cache=$(cd "$scan_cache" && pwd)
rm -f "$report_dir"/trivy-image*.json "$report_dir/trivy-secrets.json"
scan_temp=$(mktemp -d)
trap 'rm -rf "$scan_temp"' EXIT
# Snapshot tracked files only: never scan a developer's untracked .env or local databases.
git ls-files -z | tar --null -T - -cf "$scan_temp/source.tar"
mkdir "$scan_temp/source"
tar -xf "$scan_temp/source.tar" -C "$scan_temp/source"
chmod -R a+rX "$scan_temp"
run_scanner() {
  docker run --rm --user "$(id -u):$(id -g)" \
    -e TRIVY_CACHE_DIR=/cache \
    -v "$scan_cache:/cache" -v "$scan_temp:/input:ro" -v "$report_dir:/reports" \
    "$scanner" "$@"
}
# Both checks run; either a finding or a scanner failure makes the script fail.
scan_status=0
run_scanner fs --scanners secret --timeout 5m --exit-code 1 \
  --format json --output /reports/trivy-secrets.json /input/source || scan_status=1
scan_image() {
  # $1: image reference; $2: report file name under backend/build/reports.
  rm -f "$scan_temp/image.tar"
  if docker image save "$1" -o "$scan_temp/image.tar"; then
    chmod a+r "$scan_temp/image.tar"
    # Cold Java DB downloads can exceed Trivy's default deadline. Keep auto-updates enabled.
    run_scanner image --input /input/image.tar --scanners vuln --timeout 20m \
      --severity HIGH,CRITICAL --exit-code 1 --format json --output "/reports/$2" \
      || scan_status=1
  else
    echo "scan-containers: image $1 could not be exported; not scanned" >&2
    scan_status=1
  fi
}
scan_image hookrelay-review:local trivy-image.json
for tool_image in "$@"; do
  scan_image "$tool_image" "trivy-image-${tool_image//[^A-Za-z0-9._-]/-}.json"
done
rm -f "$scan_temp/image.tar"
exit "$scan_status"
