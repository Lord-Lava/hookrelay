#!/usr/bin/env bash
# Rebuilds the self-hosted font subsets of the marketing site (public/fonts/) from the pinned upstream
# files of SOURCES. Run from marketing-site/: tools/fonts/build-fonts.sh [CACHE_DIR]
#
# 1. Downloads each SOURCES file into CACHE_DIR (default build/font-sources/) and stops unless its
#    SHA-256 equals the recorded one.
# 2. In the digest-pinned Debian 13 Python image, without network after apt, installs Debian's signed
#    fonttools and brotli packages (build-time tools only; nothing of them ships) and runs subset.py:
#    the variable sans is limited to weights 400-800 and the mono to 400-600, both are subset to the
#    Latin and Latin Extended ranges of subset.py and written as WOFF2.
# 3. Writes public/fonts/SHA256SUMS. Review the diff (sizes, sums) before committing.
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
docker run --rm -v "$PWD/$cache:/src:ro" -v "$PWD/public/fonts:/out" -v "$PWD/tools/fonts:/tools:ro" "$image" sh -c '
  set -e
  apt-get -qq update && apt-get -qq install -y --no-install-recommends python3-fonttools=4.57.0-1+deb13u1 python3-brotli=1.1.0-2+deb13u1 > /dev/null
  /usr/bin/python3 /tools/subset.py /src /out'
(cd public/fonts && shasum -a 256 ./*.woff2 | sed 's# \./# #' > SHA256SUMS)
cp "$cache/AtkinsonHyperlegibleNext-OFL.txt" legal/fonts/AtkinsonHyperlegibleNext-OFL.txt
cp "$cache/jbm/OFL.txt" legal/fonts/JetBrainsMono-OFL.txt
cat public/fonts/SHA256SUMS
ls -l public/fonts
