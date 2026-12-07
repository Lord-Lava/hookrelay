#!/usr/bin/env bash
# pgBackRest wrappers, executed inside the postgres service (remediation step R8.5).
#
#   pgbackrest.sh stanza-create        once, after the first start of a new data directory
#   pgbackrest.sh backup full|diff     (weekly full, daily differential)
#   pgbackrest.sh check                archive_command works and the stanza matches the cluster
#   pgbackrest.sh verify               repository integrity: checksums of backups and WAL segments
#   pgbackrest.sh info                 backups, WAL range, repository size
# Environment: HOOKRELAY_COMPOSE (default "docker compose --env-file deploy/.env.prod -f
# deploy/compose.prod.yml", resolved from this script's checkout), HOOKRELAY_PG_SERVICE (postgres). The repository settings and the
# passphrase are rendered inside the container from its secret files (deploy/postgres/render-pgbackrest.sh).
# HOOKRELAY_JOB_DEADLINE (set by deploy/bin/host-state.py): pgBackRest runs under timeout in the
# container and stops at the job's deadline (scripts/backup/deadline.sh).
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=scripts/backup/deadline.sh
. "$repo/scripts/backup/deadline.sh"
read -r -a compose <<<"${HOOKRELAY_COMPOSE:-docker compose --env-file $repo/deploy/.env.prod -f $repo/deploy/compose.prod.yml}"
service=${HOOKRELAY_PG_SERVICE:-postgres}
stanza=hookrelay
run() {
	set_deadline
	"${compose[@]}" exec -T "$service" ${deadline[@]+"${deadline[@]}"} pgbackrest --stanza="$stanza" "$@"
}
case ${1:-} in
stanza-create) run stanza-create ;;
backup)
	case ${2:-} in
	full | diff) run --type="$2" backup ;;
	*) echo "usage: pgbackrest.sh backup full|diff" >&2; exit 2 ;;
	esac
	;;
check) run check ;;
verify) run verify ;;
info) run info ;;
*) echo "usage: pgbackrest.sh stanza-create | backup full|diff | check | verify | info" >&2; exit 2 ;;
esac
