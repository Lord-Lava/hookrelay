#!/usr/bin/env bash
# Informational export of RabbitMQ's definitions (remediation step R8.5): users, vhosts, queues,
# policies. The application redeclares its topology at start-up and queue contents are transient,
# so this file is a reference for a rebuild, not a backup that a restore depends on. It holds the
# application user's password HASH, so it is written with mode 0600 and must not leave the host
# unencrypted.   rabbitmq-export-definitions.sh [--out-dir DIR]
# Environment: HOOKRELAY_COMPOSE (as pg-dump.sh), HOOKRELAY_RABBITMQ_SERVICE (rabbitmq).
set -euo pipefail
out_dir=./backups
[ "${1:-}" != --out-dir ] || out_dir=${2:?}
read -r -a compose <<<"${HOOKRELAY_COMPOSE:-docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml}"
service=${HOOKRELAY_RABBITMQ_SERVICE:-rabbitmq}
mkdir -p "$out_dir"
umask 077
target="$out_dir/rabbitmq-definitions-$(date -u +%Y%m%dT%H%M%SZ).json"
"${compose[@]}" exec -T "$service" rabbitmqctl export_definitions - >"$target"
[ -s "$target" ] || { echo "rabbitmq-export-definitions: empty export" >&2; exit 1; }
echo "rabbitmq-export-definitions: wrote $target"
