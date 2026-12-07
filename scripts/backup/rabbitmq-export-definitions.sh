#!/usr/bin/env bash
# Informational export of RabbitMQ's definitions (remediation step R8.5): users, vhosts, queues,
# policies. The application redeclares its topology at start-up and queue contents are transient,
# so this file is a reference for a rebuild, not a backup that a restore depends on. It holds the
# application user's password HASH, so it is written with mode 0600 and must not leave the host
# unencrypted.   rabbitmq-export-definitions.sh [--out-dir DIR] [--keep-days 7]
# Exports older than --keep-days are deleted, as pg-dump.sh does for its own files.
# Environment: HOOKRELAY_COMPOSE (as pg-dump.sh), HOOKRELAY_RABBITMQ_SERVICE (rabbitmq),
# HOOKRELAY_JOB_DEADLINE (set by deploy/bin/host-state.py: scripts/backup/deadline.sh).
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=scripts/backup/deadline.sh
. "$repo/scripts/backup/deadline.sh"
out_dir=./backups keep_days=7
while [ $# -gt 0 ]; do
	case $1 in
	--out-dir) out_dir=${2:?}; shift 2 ;;
	--keep-days) keep_days=${2:?}; shift 2 ;;
	*) echo "rabbitmq-export-definitions: unknown argument $1" >&2; exit 2 ;;
	esac
done
[[ $keep_days =~ ^[0-9]+$ ]] || { echo "rabbitmq-export-definitions: --keep-days must be a number" >&2; exit 2; }
read -r -a compose <<<"${HOOKRELAY_COMPOSE:-docker compose --env-file $repo/deploy/.env.prod -f $repo/deploy/compose.prod.yml}"
service=${HOOKRELAY_RABBITMQ_SERVICE:-rabbitmq}
mkdir -p "$out_dir"
umask 077
target="$out_dir/rabbitmq-definitions-$(date -u +%Y%m%dT%H%M%SZ).json"
trap 'rm -f "$target.partial"' EXIT
set_deadline
"${compose[@]}" exec -T "$service" ${deadline[@]+"${deadline[@]}"} rabbitmqctl export_definitions - >"$target.partial"
[ -s "$target.partial" ] || { echo "rabbitmq-export-definitions: empty export" >&2; exit 1; }
mv "$target.partial" "$target"
find "$out_dir" -maxdepth 1 -name 'rabbitmq-definitions-*' -type f -mmin "+$((keep_days * 1440))" -delete
echo "rabbitmq-export-definitions: wrote $target"
