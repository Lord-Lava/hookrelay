#!/usr/bin/env bash
# Usage: scripts/nvd-refresh.sh LOG_NAME
# The one live refresh of the cached OWASP Dependency-Check database, shared by
# .github/workflows/nvd-refresh.yml and the dependencies job of .github/workflows/verify.yml (every
# event except pull_request), so the two cannot drift. In HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR
# (default ~/.cache/hookrelay/nvd-data) it removes the stamp of the restored cache, runs
# dependencyCheckUpdate with HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE=true through scripts/gradle-ci.sh
# (log $RUNNER_TEMP/LOG_NAME.log). The Gradle update task disables Dependency-Check's four-hour
# skip window. The script then stamps the database and verifies it with
# --max-age-hours 1 (scripts/nvd-cache.py). Any failure exits non-zero before a stamp exists, so the
# workflow's cache-save step that follows never saves an unverified database. Requires NVD_API_KEY;
# its value is never printed. Saving the cache is left to the workflow (actions/cache/save).
set -euo pipefail
if [ "$#" -ne 1 ] || ! [[ $1 =~ ^[a-z0-9-]+$ ]]; then
  echo "usage: scripts/nvd-refresh.sh LOG_NAME (LOG_NAME matches [a-z0-9-]+)" >&2
  exit 2
fi
if [ -z "${NVD_API_KEY:-}" ]; then
  echo "NVD_API_KEY is required to refresh the NVD database." >&2
  exit 2
fi
scripts_dir=$(cd "$(dirname "$0")" && pwd)
data_dir="${HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR:-$HOME/.cache/hookrelay/nvd-data}"
mkdir -p "$data_dir"
data_dir=$(cd "$data_dir" && pwd)
# The restored stamp vouches for the restored database only; an update that fails must not leave it.
rm -f "$data_dir/hookrelay-nvd-meta.json"
export HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR="$data_dir"
export HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE=true
"$scripts_dir/gradle-ci.sh" "$1" dependencyCheckUpdate
python3 "$scripts_dir/nvd-cache.py" stamp --data-dir "$data_dir"
python3 "$scripts_dir/nvd-cache.py" verify --data-dir "$data_dir" --max-age-hours 1
