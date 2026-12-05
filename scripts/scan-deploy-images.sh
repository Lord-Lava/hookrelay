#!/usr/bin/env bash
# Trivy gate for the third-party images HookRelay deploys but does not build (remediation step R8.3;
# docs/release-process.md, "Scan scope"): every digest-pinned image of deploy/compose.prod.yml and
# deploy/staging-receiver/compose.yml (Caddy, PostgreSQL, RabbitMQ, the receiver's Python), scanned by
# scripts/scan-containers.sh with its threshold (HIGH/CRITICAL fail, scanner errors fail). Their fixes
# come from upstream: a finding that is not fixed upstream yet needs a reviewed, version-scoped and
# expiring exception in deploy/trivyignore.yaml (AGENTS.md section 4.5), which only these scans load.
# Reports: backend/build/reports/trivy-deploy-<image>.json (suppressed findings included) and
# trivy-deploy-<image>-sbom.cdx.json.
#
#   scripts/scan-deploy-images.sh           pull and scan every image; exit 1 if any scan fails
#   scripts/scan-deploy-images.sh --list    print the image references only
set -euo pipefail
cd "$(dirname "$0")/.."

references=$(sed -n -E 's/^[[:space:]]*image:[[:space:]]*([a-z0-9./-]+:[A-Za-z0-9_.-]+@sha256:[0-9a-f]{64})[[:space:]]*$/\1/p' \
	deploy/compose.prod.yml deploy/staging-receiver/compose.yml | sort -u)
[ -n "$references" ] || { echo "scan-deploy-images: no pinned image found under deploy/" >&2; exit 1; }
if [ "${1:-}" = --list ]; then
	printf '%s\n' "$references"
	exit 0
fi

status=0
for reference in $references; do
	name=${reference%%:*}
	name=deploy-${name##*/}
	echo "scan-deploy-images: $reference -> trivy-$name.json"
	if docker pull --quiet "$reference" >/dev/null; then
		HOOKRELAY_IMAGE=$reference HOOKRELAY_SCAN_REPORT_NAME=$name \
			HOOKRELAY_TRIVY_IGNORE_FILE=deploy/trivyignore.yaml scripts/scan-containers.sh || status=1
	else
		echo "scan-deploy-images: could not pull $reference (not verified)" >&2
		status=1
	fi
done
exit "$status"
