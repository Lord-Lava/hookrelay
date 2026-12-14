#!/usr/bin/env bash
# Usage (from docs-site/, after npm ci --ignore-scripts):
#   DOCS_RELEASE_TAG=vX.Y.Z DOCS_COMMIT=<sha> DOCS_BUILD_DATE=<ISO UTC> \
#     scripts/build-release.sh [--older DIR --served-manifest FILE]
#
# The documentation build of one release R (docs/DEVELOPER_DOCS_PLAN.md Section 8.3, step DD.4), as
# the build job of docs-deploy.yml runs it (DD.5): the docs-site/ tree checked out at the docs commit
# C, the contract sources read at R (DOCS_CONTRACT_REF, R unless set), and the kept older versions'
# release artefacts in --older (docs-site-vX.Y.Z.tar and its .sha256, downloaded from their GitHub
# releases) with the served versions.json of the current deployment (--served-manifest, whenever one
# is served: it decides which older versions must be kept). It runs, in
# this order, and stops at the first failure:
#   1. R's archived copy (DOCS_ARCHIVE=1, served under /vX.Y/ once a later line is the latest), its
#      publication scan with its own module graph;
#   2. R's latest build at the root, every gate of npm run gates and the internal link check;
#   3. the link check of R's archived copy placed under its prefix next to the latest build;
#   4. the combined tree (scripts/assemble-versions.ts assemble: the older versions' artefacts checked
#      against their .sha256 files and the served versions.json) and R's own release artefact;
#   5. on the combined tree: the allowlist, the publication scanner, the link check and the version
#      checks; then it packs the combined tree as the upload (docs-dist.tar and its .sha256).
# Outputs in build/release/: site/ (the combined tree), docs-site-R.tar and .sha256 (R's release
# artefact), docs-dist.tar and .sha256 (the upload). Nothing here deploys, reads a credential or
# needs the network.
set -euo pipefail
cd "$(dirname "$0")/.."

older=''
served=''
while [ "$#" -gt 0 ]; do
  case "$1" in
    --older) older="$2"; shift 2 ;;
    --served-manifest) served="$2"; shift 2 ;;
    *) echo "build-release: unknown argument $1" >&2; exit 2 ;;
  esac
done
if [ -n "$older" ] && [ -z "$served" ]; then
  echo "build-release: --older needs --served-manifest (older artefacts are checked against it)" >&2
  exit 2
fi
: "${DOCS_RELEASE_TAG:?build-release: set DOCS_RELEASE_TAG to the release tag vX.Y.Z}"
: "${DOCS_COMMIT:?build-release: set DOCS_COMMIT to the docs commit}"
: "${DOCS_BUILD_DATE:?build-release: set DOCS_BUILD_DATE to the build date (ISO 8601 UTC)}"
export DOCS_RELEASE_TAG DOCS_COMMIT DOCS_BUILD_DATE
export DOCS_CONTRACT_REF="${DOCS_CONTRACT_REF:-$DOCS_RELEASE_TAG}"
export ASTRO_TELEMETRY_DISABLED=1
out=build/release
step() { printf '\n> build-release: %s\n' "$1"; }

rm -rf "$out"
mkdir -p "$out"

step "public projection of the contract at $DOCS_CONTRACT_REF"
npm run projection

step "1. the archived copy of $DOCS_RELEASE_TAG"
DOCS_ARCHIVE=1 npm run build
node scripts/scan-dist.ts --no-sources
cp -R dist "$out/archive"

step "2. the latest build of $DOCS_RELEASE_TAG and every gate"
npm run build
npm run gates
python3 ../scripts/check-docs-site-links.py --dist dist

step "3. the archived copy's links under its prefix"
prefix="$(node -e 'process.stdout.write(JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")).prefix)' "$out/archive/release.json")"
mkdir -p "$out/archive-check"
cp -R dist/. "$out/archive-check/"
cp -R "$out/archive" "$out/archive-check${prefix}"
python3 ../scripts/check-docs-site-links.py --dist "$out/archive-check"

step "4. the combined tree and the release artefact"
args=(assemble --latest dist --archive "$out/archive" --out "$out/site" --artefact "$out/docs-site-$DOCS_RELEASE_TAG.tar")
if [ -n "$older" ]; then args+=(--older "$older"); fi
if [ -n "$served" ]; then args+=(--served-manifest "$served"); fi
node scripts/assemble-versions.ts "${args[@]}"

step "5. checks of the combined tree, then the upload"
node scripts/check-allowlist.ts --dist "$out/site"
node scripts/scan-dist.ts --dist "$out/site" --no-sources
python3 ../scripts/check-docs-site-links.py --dist "$out/site"
node scripts/assemble-versions.ts check --dir "$out/site"
node scripts/assemble-versions.ts pack --dir "$out/site" --out "$out/docs-dist.tar"
printf '\nbuild-release: %s from %s: release artefact %s, upload %s\n' "$DOCS_RELEASE_TAG" "$DOCS_COMMIT" \
  "$(cut -d' ' -f1 "$out/docs-site-$DOCS_RELEASE_TAG.tar.sha256")" "$(cut -d' ' -f1 "$out/docs-dist.tar.sha256")"
