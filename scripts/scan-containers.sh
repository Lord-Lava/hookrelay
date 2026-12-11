#!/usr/bin/env bash
# Usage: scripts/scan-containers.sh [TOOL_IMAGE[=IGNORE_FILE]...]
# Trivy gate: a secret scan of the tracked files, a HIGH/CRITICAL vulnerability scan of the
# application image plus its CycloneDX SBOM (remediation step R8.2, docs/release-process.md), and
# the same vulnerability gate for every CI test-tool image given as an argument, for example the
# Newman image hookrelay-newman:ci. HOOKRELAY_IMAGE selects the application image (default
# hookrelay-review:local, the image CI builds); the release workflow passes the exact image it is
# about to publish. The application image is always scanned with ignore files disabled. A tool
# image may name a tracked, reviewed Trivy ignore file (path relative to the repository root, e.g.
# hookrelay-newman:ci=postman/newman/trivyignore.yaml); every entry in it needs the maintainer's
# approval of its record in docs/dependency-review.md and an expiry. Reports go to
# backend/build/reports/: trivy-secrets.json, trivy-image.json, trivy-image-sbom.cdx.json and
# trivy-image-<reference>.json per tool image. HOOKRELAY_SCAN_REPORT_NAME replaces "image" in the
# two application-image report names ([a-z0-9-]+), so several images can be scanned in one run
# without overwriting each other (scripts/scan-deploy-images.sh, remediation step R8.3).
# HOOKRELAY_TRIVY_IGNORE_FILE names a tracked, reviewed Trivy ignore file (path from the repository
# root) for a third-party HOOKRELAY_IMAGE only: scan-deploy-images.sh passes deploy/trivyignore.yaml,
# and the workflows pass deploy/postgres/trivyignore.yaml and deploy/keycloak/trivyignore.yaml for the
# re-packaged database and sign-in images. A HookRelay application image is always scanned with
# ignore files disabled. Suppressed findings
# stay in the JSON reports (--show-suppressed). After each gate, scripts/trivy-summary.py prints one
# line per unsuppressed finding to the log (image, target, advisory, severity, package, installed ->
# fixed; for a secret only its rule ID and file path) and a count of the suppressed ones; a report the
# scanner did not write fails the scan as not verified.
set -euo pipefail
cd "$(dirname "$0")/.."
# Official multi-platform Trivy 0.76.2 image, pinned by digest.
scanner='aquasec/trivy:0.76.2@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb'
image="${HOOKRELAY_IMAGE:-hookrelay-review:local}"
report_name="${HOOKRELAY_SCAN_REPORT_NAME:-image}"
if ! [[ $report_name =~ ^[a-z0-9-]+$ ]]; then
  echo "HOOKRELAY_SCAN_REPORT_NAME must match [a-z0-9-]+" >&2
  exit 2
fi
image_ignore_file="${HOOKRELAY_TRIVY_IGNORE_FILE:-}"
if [ -n "$image_ignore_file" ]; then
  # A HookRelay image is never scanned with an ignore file, except two re-packaged official images:
  # hookrelay-postgres, the Debian PostgreSQL base plus pgBackRest, whose unfixed base-package
  # advisories are reviewed in deploy/postgres/trivyignore.yaml (remediation step R8.5), and
  # hookrelay-keycloak, the official Keycloak image after `kc.sh build`, whose advisories Keycloak
  # has not fixed yet are reviewed in deploy/keycloak/trivyignore.yaml (step A.1).
  repository="${image##*/}"
  repository="${repository%%@*}"
  repository="${repository%%:*}"
  case "$repository" in
  hookrelay-postgres | hookrelay-keycloak) ;;
  hookrelay*)
    echo "scan-containers: $image is a HookRelay image; it is never scanned with an ignore file" >&2
    exit 2
    ;;
  esac
  if ! git ls-files --error-unmatch -- "$image_ignore_file" >/dev/null 2>&1; then
    echo "scan-containers: HOOKRELAY_TRIVY_IGNORE_FILE $image_ignore_file is not a tracked file" >&2
    exit 2
  fi
fi
report_dir="$PWD/backend/build/reports"
scan_cache="${HOOKRELAY_TRIVY_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/hookrelay/trivy}"
mkdir -p "$report_dir" "$scan_cache"
scan_cache=$(cd "$scan_cache" && pwd)
tool_report() {
  # Report file name of a tool image reference.
  echo "trivy-image-${1//[^A-Za-z0-9._-]/-}.json"
}
# Remove only this run's reports: other scans of the same job keep theirs.
rm -f "$report_dir/trivy-$report_name.json" "$report_dir/trivy-secrets.json" \
  "$report_dir/trivy-$report_name-sbom.cdx.json"
for tool_argument in "$@"; do
  rm -f "$report_dir/$(tool_report "${tool_argument%%=*}")"
done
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
summarise() {
  # $1: what was scanned; $2: report file name under backend/build/reports. Prints the report's
  # unsuppressed findings; a finding or a missing or unreadable report makes the script fail.
  python3 scripts/trivy-summary.py --subject "$1" "$report_dir/$2" || scan_status=1
}
# Every check runs; a finding, a scanner failure or a missing SBOM makes the script fail.
scan_status=0
run_scanner fs --scanners secret --timeout 5m --exit-code 1 \
  --format json --output /reports/trivy-secrets.json /input/source || scan_status=1
summarise 'tracked files' trivy-secrets.json
scan_image() {
  # $1: image reference; $2: report file name under backend/build/reports;
  # $3 (optional): tracked ignore file relative to the repository root, already checked for the
  # main image; for a tool image it is checked here.
  # Returns non-zero when the image could not be scanned at all.
  local ignore_file=''
  if [ -n "${3:-}" ]; then
    if ! git ls-files --error-unmatch -- "$3" >/dev/null 2>&1; then
      echo "scan-containers: ignore file $3 for $1 is not a tracked file; $1 not scanned" >&2
      scan_status=1
      return 1
    fi
    ignore_file="/input/source/$3"
  fi
  echo "Scanning image $1"
  rm -f "$scan_temp/image.tar"
  if docker image save "$1" -o "$scan_temp/image.tar"; then
    chmod a+r "$scan_temp/image.tar"
    # Cold Java DB downloads can exceed Trivy's default deadline. Keep auto-updates enabled.
    # --show-suppressed records every finding an ignore entry suppressed in the JSON report.
    run_scanner image --input /input/image.tar --scanners vuln --timeout 20m \
      --severity HIGH,CRITICAL --exit-code 1 --ignorefile "$ignore_file" --show-suppressed \
      --format json --output "/reports/$2" \
      || scan_status=1
    summarise "$1" "$2"
  else
    echo "scan-containers: image $1 could not be exported; not scanned" >&2
    scan_status=1
    return 1
  fi
}
if scan_image "$image" "trivy-$report_name.json" "$image_ignore_file"; then
  # Inventory of the application image's contents (OS packages and the application's jars), a
  # release asset; written while image.tar still holds the application image.
  run_scanner image --input /input/image.tar --timeout 20m \
    --format cyclonedx --output "/reports/trivy-$report_name-sbom.cdx.json" \
    || scan_status=1
  [ -s "$report_dir/trivy-$report_name-sbom.cdx.json" ] || scan_status=1
fi
for tool_argument in "$@"; do
  tool_image=${tool_argument%%=*}
  tool_ignore_file=''
  [[ $tool_argument == *=* ]] && tool_ignore_file=${tool_argument#*=}
  scan_image "$tool_image" "$(tool_report "$tool_image")" "$tool_ignore_file" || true
done
rm -f "$scan_temp/image.tar"
exit "$scan_status"
