#!/usr/bin/env bash
# Usage: scripts/docs-site-sbom.sh (from the repository root or from docs-site/)
# Lock-file dependency inventory of the developer documentation site (step DD.1 of
# docs/DEVELOPER_DOCS_PLAN.md, Section 7.5): a CycloneDX document written by the digest-pinned Trivy
# image of scripts/scan-containers.sh (`trivy fs --format cyclonedx` over docs-site/, which runs no
# vulnerability scan and downloads no database) to docs-site/build/reports/docs-site-sbom.cdx.json.
# Like scripts/frontend-sbom.sh it lists the runtime entries of docs-site/package-lock.json for every
# platform, including optional binaries that no build loads, so it is an inventory, never attested.
# The site's "runtime" entries are its build tools; what ships is listed in the third-party notices.
# Trivy reads licences from the installed tree, so `npm ci --ignore-scripts` must have run in
# docs-site/ first. HOOKRELAY_TRIVY_CACHE_DIR selects the same cache directory as
# scripts/scan-containers.sh. The script fails when the inventory is missing, names no `astro` or
# `@astrojs/starlight` component, or has a library component without licences.
set -euo pipefail
cd "$(dirname "$0")/.."
# Official multi-platform Trivy 0.76.2 image, pinned by digest; the same reference as
# scripts/scan-containers.sh (scripts/test_check_stack_versions.py requires them to be equal).
scanner='aquasec/trivy:0.76.2@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb'
if [ ! -d docs-site/node_modules ]; then
  echo "docs-site-sbom: docs-site/node_modules is missing; run 'npm ci --ignore-scripts' in docs-site/ first" >&2
  exit 1
fi
report_dir="$PWD/docs-site/build/reports"
output="$report_dir/docs-site-sbom.cdx.json"
scan_cache="${HOOKRELAY_TRIVY_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/hookrelay/trivy}"
mkdir -p "$report_dir" "$scan_cache"
scan_cache=$(cd "$scan_cache" && pwd)
rm -f "$output"
# dist/ and build/ are outputs, not dependencies; test/samples/go/go.mod is the Go sample harness's
# own module (no requirements), which Trivy's Go analyser would list as a component without licence.
docker run --rm --user "$(id -u):$(id -g)" \
  -v "$PWD/docs-site:/input/docs-site:ro" -v "$report_dir:/output" -v "$scan_cache:/cache" \
  "$scanner" fs --cache-dir /cache --format cyclonedx \
  --skip-dirs /input/docs-site/dist --skip-dirs /input/docs-site/build --skip-dirs /input/docs-site/test \
  --output /output/docs-site-sbom.cdx.json /input/docs-site
python3 - "$output" <<'PYTHON'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
if not path.is_file() or path.stat().st_size == 0:
    sys.exit(f'docs-site-sbom: {path} was not written')
components = json.loads(path.read_text(encoding='utf-8')).get('components') or []
libraries = [c for c in components if c.get('type') == 'library']
names = {(c.get('group') or '', c.get('name')) for c in libraries}
for group, name in (('', 'astro'), ('@astrojs', 'starlight')):
    if (group, name) not in names:
        sys.exit(f'docs-site-sbom: the inventory lists no {group + "/" if group else ""}{name} component')
unlicensed = sorted(f"{c.get('group') + '/' if c.get('group') else ''}{c.get('name')}@{c.get('version')}"
                    for c in libraries if not c.get('licenses'))
if unlicensed:
    sys.exit('docs-site-sbom: library components without licences: ' + ', '.join(unlicensed))
print(f'docs-site-sbom: {path.name}: {len(libraries)} library components, all with licences')
PYTHON
