#!/usr/bin/env bash
# Trivy gate for the toolchain images that run the documentation site's verification samples
# (docs-site/scripts/run-samples.ts, step DD.1 of docs/DEVELOPER_DOCS_PLAN.md; maintainer decision
# of 2026-12-12): every image that `run-samples.ts --print-images` lists, scanned by
# scripts/scan-containers.sh with its threshold (HIGH/CRITICAL fail, scanner errors fail). A finding
# that no current upstream image fixes needs a reviewed, version-scoped and expiring exception in
# docs-site/sample-images.trivyignore.yaml (AGENTS.md section 4.5), which only this scan loads.
# Reports: backend/build/reports/trivy-docs-sample-<image>.json (suppressed findings included) and
# trivy-docs-sample-<image>-sbom.cdx.json.
#
#   scripts/scan-docs-sample-images.sh          pull (when absent) and scan every image; exit 1 if any scan fails
#   scripts/scan-docs-sample-images.sh --list   print the image references only
#
# A pull is tried three times (10 s and 30 s apart), as run-samples.ts does, so a registry rate
# limit or a transient network failure does not fail the gate; an image that still cannot be pulled
# fails it as not verified.
set -euo pipefail
cd "$(dirname "$0")/.."

ignore_file=docs-site/sample-images.trivyignore.yaml
pinned='^[a-z0-9./-]+:[A-Za-z0-9_.-]+@sha256:[0-9a-f]{64}$'
references=$(node docs-site/scripts/run-samples.ts --print-images)
[ -n "$references" ] || { echo "scan-docs-sample-images: run-samples.ts lists no image" >&2; exit 1; }
for reference in $references; do
	if ! [[ $reference =~ $pinned ]]; then
		echo "scan-docs-sample-images: $reference is not pinned by tag and digest" >&2
		exit 1
	fi
done
if [ "${1:-}" = --list ]; then
	printf '%s\n' "$references"
	exit 0
fi

pull() {
	# $1: image reference. Succeeds when the image is present locally or a pull succeeds.
	local attempt
	docker image inspect "$1" >/dev/null 2>&1 && return 0
	for attempt in 1 2 3; do
		docker pull --quiet "$1" >/dev/null && return 0
		case $attempt in 1) sleep "${HOOKRELAY_PULL_DELAY_1:-10}" ;; 2) sleep "${HOOKRELAY_PULL_DELAY_2:-30}" ;; esac
	done
	return 1
}

status=0
for reference in $references; do
	name=${reference%%:*}
	name=docs-sample-${name##*/}
	echo "scan-docs-sample-images: $reference -> trivy-$name.json"
	if pull "$reference"; then
		HOOKRELAY_IMAGE=$reference HOOKRELAY_SCAN_REPORT_NAME=$name \
			HOOKRELAY_TRIVY_IGNORE_FILE=$ignore_file scripts/scan-containers.sh || status=1
	else
		echo "scan-docs-sample-images: could not pull $reference after three attempts (not verified)" >&2
		status=1
	fi
done
exit "$status"
