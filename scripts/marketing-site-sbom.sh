#!/usr/bin/env bash
# Usage: scripts/marketing-site-sbom.sh (from the repository root or from marketing-site/)
# Lock-file dependency inventory of the marketing site (step MW.2 of the marketing website plan,
# SEC-13), as scripts/docs-site-sbom.sh does for the documentation: a CycloneDX document written by
# the digest-pinned Trivy image of scripts/scan-containers.sh (`trivy fs --format cyclonedx` over
# marketing-site/, which runs no vulnerability scan and downloads no database) to
# marketing-site/build/reports/marketing-site-sbom.cdx.json.
# Like scripts/frontend-sbom.sh it lists the runtime entries of marketing-site/package-lock.json for every
# platform, including optional binaries that no build loads, so it is an inventory, never attested.
# The site's "runtime" entries are its build tools; what ships (two fonts) is listed in the
# third-party notices.
# Trivy reads licences from the installed tree, so `npm ci --ignore-scripts` must have run in
# marketing-site/ first. HOOKRELAY_TRIVY_CACHE_DIR selects the same cache directory as
# scripts/scan-containers.sh. The script fails when the inventory is missing, names no `astro`
# component, or has a library component without licences.
set -euo pipefail
cd "$(dirname "$0")/.."
# Official multi-platform Trivy 0.76.2 image, pinned by digest; the same reference as
# scripts/scan-containers.sh (scripts/test_check_stack_versions.py requires them to be equal).
scanner='aquasec/trivy:0.76.2@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb'
if [ ! -d marketing-site/node_modules ]; then
  echo "marketing-site-sbom: marketing-site/node_modules is missing; run 'npm ci --ignore-scripts' in marketing-site/ first" >&2
  exit 1
fi
report_dir="$PWD/marketing-site/build/reports"
output="$report_dir/marketing-site-sbom.cdx.json"
scan_cache="${HOOKRELAY_TRIVY_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/hookrelay/trivy}"
mkdir -p "$report_dir" "$scan_cache"
scan_cache=$(cd "$scan_cache" && pwd)
rm -f "$output"
# dist/ and build/ are outputs, not dependencies (build/ also holds the Linux tree a workstation
# installs for the containers, which would list every package twice).
docker run --rm --user "$(id -u):$(id -g)" \
  -v "$PWD/marketing-site:/input/marketing-site:ro" -v "$report_dir:/output" -v "$scan_cache:/cache" \
  "$scanner" fs --cache-dir /cache --format cyclonedx \
  --skip-dirs /input/marketing-site/dist --skip-dirs /input/marketing-site/build \
  --output /output/marketing-site-sbom.cdx.json /input/marketing-site
python3 - "$output" <<'PYTHON'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
if not path.is_file() or path.stat().st_size == 0:
    sys.exit(f'marketing-site-sbom: {path} was not written')
components = json.loads(path.read_text(encoding='utf-8')).get('components') or []
libraries = [c for c in components if c.get('type') == 'library']
names = {(c.get('group') or '', c.get('name')) for c in libraries}
if ('', 'astro') not in names:
    sys.exit('marketing-site-sbom: the inventory lists no astro component')
unlicensed = sorted(f"{c.get('group') + '/' if c.get('group') else ''}{c.get('name')}@{c.get('version')}"
                    for c in libraries if not c.get('licenses'))
if unlicensed:
    sys.exit('marketing-site-sbom: library components without licences: ' + ', '.join(unlicensed))
print(f'marketing-site-sbom: {path.name}: {len(libraries)} library components, all with licences')
PYTHON
