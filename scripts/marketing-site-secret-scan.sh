#!/usr/bin/env bash
# Usage: scripts/marketing-site-secret-scan.sh DIR (from any directory)
# Trivy's secret scanner over the marketing site's built tree (step MW.2 of the marketing website
# plan, SEC-11 and COPY-4: the built-output secret scan), as scripts/docs-site-secret-scan.sh does for
# the documentation. The digest-pinned Trivy image of scripts/scan-containers.sh reads DIR mounted
# read-only (`trivy fs --scanners secret`, which downloads no vulnerability database) and writes
# marketing-site/build/reports/trivy-marketing-site-secrets.json; scripts/trivy-summary.py then prints
# each finding as its rule ID and file path only, never the match. HOOKRELAY_TRIVY_CACHE_DIR selects
# the same cache directory as scripts/scan-containers.sh. Exit status 0 without a finding, 1 with a
# finding or when the scan did not complete, 2 without exactly one existing directory.
set -euo pipefail
if [ "$#" -ne 1 ] || [ ! -d "$1" ]; then
  echo "marketing-site-secret-scan: usage: $0 DIR (an existing built tree)" >&2
  exit 2
fi
tree=$(cd "$1" && pwd -P)
cd "$(dirname "$0")/.."
# Official multi-platform Trivy 0.76.2 image, pinned by digest; the same reference as
# scripts/scan-containers.sh (scripts/test_check_stack_versions.py requires them to be equal).
scanner='aquasec/trivy:0.76.2@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb'
report_dir="$PWD/marketing-site/build/reports"
report=trivy-marketing-site-secrets.json
scan_cache="${HOOKRELAY_TRIVY_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/hookrelay/trivy}"
mkdir -p "$report_dir" "$scan_cache"
scan_cache=$(cd "$scan_cache" && pwd)
rm -f "$report_dir/$report"
status=0
docker run --rm --user "$(id -u):$(id -g)" -e TRIVY_CACHE_DIR=/cache \
  -v "$scan_cache:/cache" -v "$tree:/input/site:ro" -v "$report_dir:/reports" \
  "$scanner" fs --scanners secret --timeout 5m --exit-code 1 \
  --format json --output /reports/$report /input/site || status=1
python3 scripts/trivy-summary.py --subject 'marketing site build' "$report_dir/$report" || status=1
exit "$status"
