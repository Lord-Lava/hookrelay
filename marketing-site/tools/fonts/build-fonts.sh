#!/usr/bin/env bash
# Rebuilds the self-hosted font subsets of the marketing site (public/fonts/) from the pinned upstream
# files of SOURCES. Run from marketing-site/: tools/fonts/build-fonts.sh [CACHE_DIR]
#
# 1. Downloads each SOURCES file into CACHE_DIR (default build/font-sources/) and stops unless its
#    SHA-256 equals the recorded one.
# 2. In the digest-pinned Debian 13 Python image, downloads Debian's fonttools and brotli packages
#    (build-time tools only; nothing of them ships) with apt, which verifies the signed archive
#    metadata, into CACHE_DIR/apt (the verified package lists and the package files).
# 3. In a second container of the same image, with no network, installs those packages and runs
#    subset.py (apt installs from CACHE_DIR/apt only): the variable sans is limited to weights 400-800 and the mono to 400-600, both are
#    subset to tools/fonts/unicode-ranges.txt and written as WOFF2, and the code points each file
#    maps go to tools/fonts/coverage.txt. SOURCE_DATE_EPOCH fixes the timestamps fontTools writes,
#    so two runs give the same bytes.
# 4. Writes public/fonts/SHA256SUMS. Review the diff (sizes, sums) before committing.
set -euo pipefail
cd "$(dirname "$0")/../.."
cache="${1:-build/font-sources}"
mkdir -p "$cache"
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
done < tools/fonts/SOURCES
(cd "$cache" && rm -rf jbm && unzip -q -o JetBrainsMono-2.304.zip -d jbm)
image='python@sha256:168d3a5d10f2152f8e8d77b6843ac82c22a846cfefeef7afdf9aa630404e82a7'
# A fixed instant (2026-12-15T00:00:00Z) for the timestamps in the files; any fixed value works.
epoch=1797292800
pkgs='python3-fonttools=4.57.0-1+deb13u1 python3-brotli=1.1.0-2+deb13u1'
rm -rf "$cache/apt" && mkdir -p "$cache/apt/lists" "$cache/apt/debs"
docker run --rm -e pkgs="$pkgs" -v "$PWD/$cache/apt:/apt" "$image" sh -c '
  set -e
  apt-get -qq -o Dir::State::Lists=/apt/lists update
  apt-get -qq install -y --download-only --no-install-recommends -o Dir::State::Lists=/apt/lists \
    -o Dir::Cache::archives=/apt/debs $pkgs > /dev/null'
docker run --rm --network none -e pkgs="$pkgs" -e SOURCE_DATE_EPOCH="$epoch" -v "$PWD/$cache:/src:ro" \
  -v "$PWD/public/fonts:/out" -v "$PWD/tools/fonts:/tools:ro" -v "$PWD/build:/coverage" "$image" sh -c '
  set -e
  cp -R /src/apt /tmp/apt
  apt-get -qq install -y --no-download --no-install-recommends -o Dir::State::Lists=/tmp/apt/lists \
    -o Dir::Cache::archives=/tmp/apt/debs $pkgs > /dev/null
  /usr/bin/python3 /tools/subset.py /src /out /coverage/font-coverage.txt'
cp build/font-coverage.txt tools/fonts/coverage.txt
(cd public/fonts && shasum -a 256 ./*.woff2 | sed 's# \./# #' > SHA256SUMS)
cp "$cache/AtkinsonHyperlegibleNext-OFL.txt" legal/fonts/AtkinsonHyperlegibleNext-OFL.txt
cp "$cache/jbm/OFL.txt" legal/fonts/JetBrainsMono-OFL.txt
cat public/fonts/SHA256SUMS
ls -l public/fonts
