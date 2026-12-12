#!/usr/bin/env bash
# The release notes of a release tag (docs/release-process.md, "Release notes"): a vX.Y.Z tag needs a
# committed, non-empty, regular docs/release-notes/<tag>.md without the placeholder marker
# "**Placeholder". Run from the repository root by .github/workflows/release.yml twice: in the job
# release-notes, before Verify, and again in the release job before the build.
#   scripts/check-release-notes.sh TAG
# Exit 0 when the notes are usable, 1 otherwise, with a GitHub Actions error annotation.
set -euo pipefail

tag=${1-}
if ! [[ "$tag" =~ ^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]; then
	echo "::error::Release tags are vX.Y.Z without leading zeros or suffixes."
	exit 1
fi
notes="docs/release-notes/$tag.md"
if [ -L "$notes" ] || [ ! -f "$notes" ] || [ ! -s "$notes" ]; then
	echo "::error::Release $tag has no release notes: commit a non-empty $notes on main first (docs/release-process.md, Release notes)."
	exit 1
fi
if grep -qF '**Placeholder' "$notes"; then
	echo "::error::$notes still holds a placeholder (a line with **Placeholder): write the final text first (docs/release-process.md, Release notes)."
	exit 1
fi
echo "Release notes of $tag: $notes"
