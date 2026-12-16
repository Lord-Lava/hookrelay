#!/usr/bin/env bash
# Rebuilds the shared typefaces of the brand registry (brand/assets/fonts/) from the pinned upstream
# files of SOURCES. Run from the repository root: brand/tools/fonts/build-fonts.sh [CACHE_DIR]
# The same pins, image, packages, subset script and fixed timestamp as the marketing site's MW.2
# subsets, so the output is byte for byte the files it admitted (decision 133).
#
# 1. Downloads each SOURCES file into CACHE_DIR (default: a new temporary directory) and stops unless
#    its SHA-256 equals the recorded one.
# 2. In the digest-pinned Debian 13 Python image, downloads Debian's fonttools and brotli packages
#    (build-time tools only; nothing of them ships) with apt, which verifies the signed archive
#    metadata, into CACHE_DIR/apt (the verified package lists and the package files).
# 3. In a second container of the same image, with no network, installs those packages and runs
#    subset.py (apt installs from CACHE_DIR/apt only): the variable sans is limited to weights
#    400-800 and the mono to 400-600, both are subset to unicode-ranges.txt and written as WOFF2, and
#    the code points each file maps go to brand/assets/fonts/coverage.txt. SOURCE_DATE_EPOCH fixes the
#    timestamps fontTools writes, so two runs give the same bytes.
# 4. Copies both licences and writes brand/assets/fonts/SHA256SUMS. Review the diff (sizes, sums)
#    before committing, then run python3 scripts/build-brand.py to copy the files to each surface.
set -euo pipefail
cd "$(dirname "$0")/../../.."
tools=brand/tools/fonts
out=brand/assets/fonts
cache="${1:-$(mktemp -d)}"
mkdir -p "$cache" "$out"
cache="$(cd "$cache" && pwd)"
while read -r sum url name; do
  case "$sum" in ''|'#'*) continue ;; esac
  if [ ! -f "$cache/$name" ]; then
    curl --fail --silent --show-error --location --retry 3 -H 'Accept: application/vnd.github.raw' -o "$cache/$name" "$url"
  fi
  actual="$(shasum -a 256 "$cache/$name" | cut -d' ' -f1)"
  if [ "$actual" != "$sum" ]; then
    echo "build-fonts: $name has SHA-256 $actual, expected $sum" >&2
    exit 1
  fi
done < "$tools/SOURCES"
(cd "$cache" && rm -rf jbm && unzip -q -o JetBrainsMono-2.304.zip -d jbm)
image='python@sha256:168d3a5d10f2152f8e8d77b6843ac82c22a846cfefeef7afdf9aa630404e82a7'
# A fixed instant (2026-12-15T00:00:00Z) for the timestamps in the files; any fixed value works.
epoch=1797292800
pkgs='python3-fonttools=4.57.0-1+deb13u1 python3-brotli=1.1.0-2+deb13u1'
rm -rf "$cache/apt" "$cache/coverage" && mkdir -p "$cache/apt/lists" "$cache/apt/debs" "$cache/coverage"
docker run --rm -e pkgs="$pkgs" -v "$cache/apt:/apt" "$image" sh -c '
  set -e
  apt-get -qq -o Dir::State::Lists=/apt/lists update
  apt-get -qq install -y --download-only --no-install-recommends -o Dir::State::Lists=/apt/lists \
    -o Dir::Cache::archives=/apt/debs $pkgs > /dev/null'
docker run --rm --network none -e pkgs="$pkgs" -e SOURCE_DATE_EPOCH="$epoch" -v "$cache:/src:ro" \
  -v "$PWD/$out:/out" -v "$PWD/$tools:/tools:ro" -v "$cache/coverage:/coverage" "$image" sh -c '
  set -e
  cp -R /src/apt /tmp/apt
  apt-get -qq install -y --no-download --no-install-recommends -o Dir::State::Lists=/tmp/apt/lists \
    -o Dir::Cache::archives=/tmp/apt/debs $pkgs > /dev/null
  /usr/bin/python3 /tools/subset.py /src /out /coverage/font-coverage.txt'
cp "$cache/coverage/font-coverage.txt" "$out/coverage.txt"
cp "$cache/AtkinsonHyperlegibleNext-OFL.txt" "$out/AtkinsonHyperlegibleNext-OFL.txt"
cp "$cache/jbm/OFL.txt" "$out/JetBrainsMono-OFL.txt"
{
  echo '# SHA-256 of the shared typefaces and their licences (brand/tools/fonts/build-fonts.sh writes this'
  echo '# file; sources and pins in brand/tools/fonts/SOURCES). Atkinson Hyperlegible Next 2.001 (commit'
  echo '# 7925f50f649b3813257faf2f4c0b381011f434f1 of googlefonts/atkinson-hyperlegible-next) and JetBrains'
  echo '# Mono 2.304 (release v2.304 of JetBrains/JetBrainsMono), SIL OFL 1.1, subset to Latin and Latin'
  echo '# Extended (brand/tools/fonts/unicode-ranges.txt).'
  (cd "$out" && shasum -a 256 ./*.woff2 ./*-OFL.txt | sed 's# \./# #')
} > "$out/SHA256SUMS"
cat "$out/SHA256SUMS"
ls -l "$out"
