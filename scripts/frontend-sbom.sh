#!/usr/bin/env bash
# Usage: scripts/frontend-sbom.sh (from the repository root or from frontend/)
# Lock-file dependency inventory of the dashboard (step F.1 of docs/FRONTEND_PLAN.md, H.5; D-F14):
# a CycloneDX document written by the digest-pinned Trivy image of scripts/scan-containers.sh
# (`trivy fs --format cyclonedx` over frontend/, which runs no vulnerability scan and downloads no
# database) to frontend/build/reports/frontend-sbom.cdx.json. It lists the runtime entries of
# frontend/package-lock.json for every platform, including optional (@img/sharp-*, @next/swc-*) and
# dev-optional (Playwright) packages the image does not contain, so it is an inventory and is never
# attested; the released image's own SBOM is attested (F.3 H.5). Trivy reads licences from the
# installed tree, so `npm ci --ignore-scripts` must have run in frontend/ first.
# HOOKRELAY_TRIVY_CACHE_DIR selects the same cache directory as scripts/scan-containers.sh. The
# script fails when the inventory is missing, names no `next` component, or has a library component
# without licences.
set -euo pipefail
cd "$(dirname "$0")/.."
# Official multi-platform Trivy 0.76.2 image, pinned by digest; the same reference as
# scripts/scan-containers.sh (scripts/test_check_stack_versions.py requires them to be equal).
scanner='aquasec/trivy:0.76.2@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb'
if [ ! -d frontend/node_modules ]; then
  echo "frontend-sbom: frontend/node_modules is missing; run 'npm ci --ignore-scripts' in frontend/ first" >&2
  exit 1
fi
report_dir="$PWD/frontend/build/reports"
output="$report_dir/frontend-sbom.cdx.json"
scan_cache="${HOOKRELAY_TRIVY_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/hookrelay/trivy}"
mkdir -p "$report_dir" "$scan_cache"
scan_cache=$(cd "$scan_cache" && pwd)
rm -f "$output"
# node_modules/next/go holds the Go SDK sources of Next.js's experimental Go front server (go.mod
# "module next/go", no requirements): part of the MIT next package, not a dependency, and unused
# (next.config.ts enables no experimental flag). Trivy's Go analyser would list it as a component
# without version or licence.
docker run --rm --user "$(id -u):$(id -g)" \
  -v "$PWD/frontend:/input/frontend:ro" -v "$report_dir:/output" -v "$scan_cache:/cache" \
  "$scanner" fs --cache-dir /cache --format cyclonedx --skip-dirs /input/frontend/node_modules/next/go \
  --output /output/frontend-sbom.cdx.json /input/frontend
python3 - "$output" <<'PYTHON'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
if not path.is_file() or path.stat().st_size == 0:
    sys.exit(f'frontend-sbom: {path} was not written')
components = json.loads(path.read_text(encoding='utf-8')).get('components') or []
libraries = [c for c in components if c.get('type') == 'library']
if not any(c.get('name') == 'next' and not c.get('group') for c in libraries):
    sys.exit('frontend-sbom: the inventory lists no next component')
unlicensed = sorted(f"{c.get('group') + '/' if c.get('group') else ''}{c.get('name')}@{c.get('version')}"
                    for c in libraries if not c.get('licenses'))
if unlicensed:
    sys.exit('frontend-sbom: library components without licences: ' + ', '.join(unlicensed))
print(f'frontend-sbom: {path.name}: {len(libraries)} library components, all with licences')
PYTHON
