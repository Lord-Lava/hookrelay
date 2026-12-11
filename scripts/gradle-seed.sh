#!/usr/bin/env bash
# Usage: scripts/gradle-seed.sh SEED_DIR
# Writes the dependency seed of the backend image build (backend/Dockerfile, stage gradle-seed):
# a copy of the Gradle module cache that the workflow has just restored,
# ${GRADLE_USER_HOME:-~/.gradle}/caches/modules-2 (downloaded modules and their metadata only),
# to SEED_DIR/modules-2 without its *.lock and gc.properties files
# (https://docs.gradle.org/9.9.3/userguide/dependency_caching.html, "Copying and reusing the cache").
# The build then takes it with docker build --build-context gradle-seed=SEED_DIR. A copy, not the
# live directory: a Gradle run on the runner may write to the live cache while the image builds.
# Nothing but modules-2 is copied (no build cache, transforms or compiled scripts), and the image's
# Gradle still checks every seeded artifact against gradle/verification-metadata.xml.
# A module cache holding anything but regular files and directories (a symlink, for example) is
# refused (exit 1, SEED_DIR left empty); backend/Dockerfile refuses such a seed too.
# Without a restored module cache SEED_DIR stays empty and the image build downloads everything.
# SEED_DIR must not exist yet, or be an empty directory.
set -euo pipefail
if [ "$#" -ne 1 ] || [ -z "$1" ]; then
  echo "usage: scripts/gradle-seed.sh SEED_DIR" >&2
  exit 2
fi
seed=$1
if [ -e "$seed" ] && { [ ! -d "$seed" ] || [ -n "$(ls -A "$seed")" ]; }; then
  echo "gradle-seed: $seed exists and is not an empty directory" >&2
  exit 2
fi
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2"
mkdir -p "$seed"
if [ ! -d "$cache" ]; then
  echo "gradle-seed: no module cache at $cache; the image build downloads every dependency"
  exit 0
fi
odd=$(find "$cache" ! -type f ! -type d -print -quit)
if [ -n "$odd" ]; then
  echo "gradle-seed: $odd is not a regular file or directory; no seed written" >&2
  exit 1
fi
cp -R "$cache" "$seed/modules-2"
find "$seed/modules-2" \( -name '*.lock' -o -name gc.properties \) -type f -delete
files=$(find "$seed/modules-2" -type f | wc -l)
size=$(du -sk "$seed/modules-2" | cut -f1)
echo "gradle-seed: $((files)) files, $((size / 1024)) MiB from $cache"
