#!/usr/bin/env bash
# Creates a named restore point and the manifest of exactly that point (remediation steps R8.5 and
# R9.2, criterion 7; docs/operations/backup-restore.md, "Real restore on the host").
#
#   restore-point.sh --name NAME --manifest FILE [--timeout SECONDS] [--env-file FILE]
#
# In one transaction of the superuser in the running postgres service it locks every table of schema
# public in SHARE mode (writers wait; readers do not), writes the manifest of scripts/backup/manifest.sql
# to FILE and creates the restore point NAME with pg_create_restore_point(). Every write that committed
# before the restore point's WAL record is in the manifest and no later one is, so a restore with
# `restore-host.sh --target-name NAME --expected FILE` must match FILE exactly, also under load.
#
# Bounded. The session sets lock_timeout, statement_timeout and transaction_timeout (PostgreSQL 17 and
# later) to --timeout (default 5 s), so writers wait behind the SHARE locks for at most that long, the
# whole lock-and-count included; a run that needs longer (a long transaction holding a lock, a very
# large table to count) fails and changes nothing, and is retried later. The session's deadlock_timeout
# is 50 ms: in a deadlock with an application transaction this session runs the deadlock check first
# and is the one cancelled, never the application's transaction. Then it switches the WAL segment,
# runs `pgbackrest.sh check`, and reads the segment that holds the restore point back from the
# repository (archive-get): the point is archived when the script ends. The restore point must lie after
# the end of the backup a restore starts from (take the backup first).
#
# NAME: 1 to 63 of [A-Za-z0-9._-], a letter or digit first (PostgreSQL's limit is 63 bytes). Choose a
# new name each time: recovery stops at the FIRST restore point of that name in the WAL it replays.
# Output: one line "restore-point: created NAME at <LSN> (<UTC time>), manifest FILE". Exit status:
# 0 created and archived; 1 failed (no restore point when the transaction failed); 2 usage error.
#
# The Compose command is the deployment's, as restore-host.sh builds it (env -i PATH HOME docker
# compose --env-file <env file> -f deploy/compose.prod.yml, plus compose.smtp.yml with
# KEYCLOAK_SMTP_ENABLED=true), and the superuser and database are the postgres service's
# POSTGRES_USER and POSTGRES_DB. HOOKRELAY_COMPOSE replaces the command (tests, the CI drill).
# Counts only, never row contents; no secret is read.
set -euo pipefail
set +o xtrace
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
deploy_dir=$repo/deploy

usage() {
	echo "restore-point: $*" >&2
	echo "usage: restore-point.sh --name NAME --manifest FILE [--timeout SECONDS] [--env-file FILE]" >&2
	exit 2
}
failed() {
	echo "restore-point: FAILED: $*" >&2
	exit 1
}
name='' manifest='' timeout=5 env_file=${HOOKRELAY_ENV_FILE:-$deploy_dir/.env.prod}
while [ $# -gt 0 ]; do
	case $1 in
	--name | --manifest | --timeout | --env-file) [ $# -ge 2 ] || usage "$1 needs a value" ;;
	*) usage "unknown argument $1" ;;
	esac
	case $1 in
	--name) name=$2 ;;
	--manifest) manifest=$2 ;;
	--timeout) timeout=$2 ;;
	--env-file) env_file=$2 ;;
	esac
	shift 2
done
[[ $name =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,62}$ ]] || usage "--name must be 1 to 63 of [A-Za-z0-9._-], a letter or digit first"
[ -n "$manifest" ] || usage "--manifest is required"
[[ $timeout =~ ^[1-9][0-9]{0,3}$ ]] || usage "--timeout must be 1 to 9999 seconds"

if [ -n "${HOOKRELAY_COMPOSE:-}" ]; then
	compose_string=$HOOKRELAY_COMPOSE
else
	[ -f "$env_file" ] || usage "$env_file is missing (give --env-file)"
	compose_string="env -i PATH=$PATH HOME=${HOME:-/root} docker compose --env-file $env_file -f $deploy_dir/compose.prod.yml"
	[ "$(sed -n -E 's/^KEYCLOAK_SMTP_ENABLED=(.*)$/\1/p' "$env_file" | tail -n 1)" != true ] ||
		compose_string="$compose_string -f $deploy_dir/compose.smtp.yml"
fi
read -r -a compose <<<"$compose_string"
read -r superuser database < <("${compose[@]}" config --format json 2>/dev/null | python3 -c '
import json, sys
environment = json.load(sys.stdin)["services"]["postgres"].get("environment") or {}
print(environment.get("POSTGRES_USER") or "postgres", environment.get("POSTGRES_DB") or "hookrelay")') ||
	failed "docker compose cannot resolve the deployment's configuration"
if ! [[ $superuser =~ ^[a-z_][a-z0-9_]{0,62}$ ]] || ! [[ $database =~ ^[a-z_][a-z0-9_]{0,62}$ ]]; then
	failed "unexpected POSTGRES_USER or POSTGRES_DB in the postgres service"
fi
psql_postgres() { "${compose[@]}" exec -T postgres psql --no-psqlrc -U "$superuser" -d "$database" "$@"; }

output=$(mktemp)
trap 'rm -f "$output"' EXIT
# The name is a psql variable, quoted by psql (:'point'), never spliced into the SQL text.
{
	printf '%s\n' "SET deadlock_timeout = '50ms';" "SET lock_timeout = '${timeout}s';" "SET statement_timeout = '${timeout}s';" \
		"SET transaction_timeout = '${timeout}s';" 'BEGIN;' \
		"SELECT 'LOCK TABLE ' || string_agg(format('%I.%I', schemaname, tablename), ', ' ORDER BY tablename) || ' IN SHARE MODE' FROM pg_tables WHERE schemaname = 'public' \\gexec"
	cat "$here/manifest.sql"
	printf '%s\n' "SELECT pg_create_restore_point(:'point') || ' ' || to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"');" 'COMMIT;'
} | psql_postgres -q -At -v ON_ERROR_STOP=1 --set point="$name" -f - >"$output" ||
	failed "no restore point was created (a lock or the count took longer than --timeout ${timeout} s, a deadlock, or the database is not reachable)"
[ "$(wc -l <"$output" | tr -d ' ')" = 2 ] || failed "unexpected output from psql; no manifest was written"
read -r lsn created_at < <(tail -n 1 "$output")
[[ $lsn =~ ^[0-9A-F]{1,8}/[0-9A-F]{1,8}$ ]] || failed "unexpected restore point location; no manifest was written"
head -n 1 "$output" >"$manifest"
walfile=$(psql_postgres -At -v ON_ERROR_STOP=1 -c "SELECT pg_walfile_name('$lsn')") ||
	failed "restore point $name was created at $lsn, but its WAL segment name could not be read"
[[ $walfile =~ ^[0-9A-F]{24}$ ]] || failed "restore point $name was created at $lsn, but its WAL segment name is unexpected"
psql_postgres -At -c 'SELECT pg_switch_wal()' >/dev/null ||
	failed "restore point $name was created at $lsn, but the WAL switch failed"
HOOKRELAY_COMPOSE=$compose_string "$here/pgbackrest.sh" check >/dev/null ||
	failed "restore point $name was created at $lsn, but pgbackrest.sh check failed: it may not be archived yet"
# shellcheck disable=SC2016 # expanded by the container's bash
"${compose[@]}" exec -T postgres bash -c 'check=/tmp/hookrelay-restore-point-check
rm -f "$check"
pgbackrest --stanza=hookrelay archive-get "$1" "$check"
status=$?
rm -f "$check"
exit $status' bash "$walfile" >/dev/null 2>&1 ||
	failed "restore point $name was created at $lsn, but its WAL segment $walfile cannot be read from the repository"
echo "restore-point: created $name at $lsn ($created_at), manifest $manifest; segment $walfile archived"
