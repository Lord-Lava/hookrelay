#!/usr/bin/env bash
# pgBackRest wrappers, executed inside the postgres service (remediation step R8.5).
#
#   pgbackrest.sh stanza-create        once, after the first start of a new data directory
#   pgbackrest.sh backup full|diff     (weekly full, daily differential)
#   pgbackrest.sh check                archive_command works and the stanza matches the cluster
#   pgbackrest.sh verify               repository integrity: checksums of backups and WAL segments
#   pgbackrest.sh info [--output=text|json] [--set=LABEL]
#                                      backups, WAL range, repository size; one backup's details
# Any other argument is a usage error (exit 2): it is never dropped silently.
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
run() { # exec -T would forward the caller's standard input, for example the rest of a script piped to bash -s
	set_deadline
	"${compose[@]}" exec -T "$service" ${deadline[@]+"${deadline[@]}"} pgbackrest --stanza="$stanza" "$@" </dev/null
}
usage() {
	echo "usage: pgbackrest.sh stanza-create | backup full|diff | check | verify | info [--output=text|json] [--set=LABEL]" >&2
	exit 2
}
command=${1:-}
[ $# -eq 0 ] || shift
case $command in
backup)
	case $*: in
	full: | diff:) run --type="$1" backup ;;
	*) usage ;;
	esac
	;;
stanza-create | check | verify)
	[ $# -eq 0 ] || usage
	run "$command"
	;;
info)
	for option in "$@"; do
		[[ $option =~ ^--(output=(text|json)|set=[0-9]{8}-[0-9]{6}F(_[0-9]{8}-[0-9]{6}[DI])?)$ ]] || usage
	done
	run info "$@"
	;;
*) usage ;;
esac
