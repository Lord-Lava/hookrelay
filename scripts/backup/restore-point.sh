#!/usr/bin/env bash
# Creates a named restore point and the manifest of exactly that point (remediation steps R8.5 and
# R9.2, criterion 7; docs/operations/backup-restore.md, "Real restore on the host").
#
#   restore-point.sh --name NAME --manifest FILE [--lock-timeout SECONDS]
#
# In one transaction of the superuser in the running postgres service it locks every table of schema
# public in SHARE mode (writers wait; readers do not), writes the manifest of scripts/backup/manifest.sql
# to FILE and creates the restore point NAME with pg_create_restore_point(). Every write that committed
# before the restore point's WAL record is in the manifest and no later one is, so a restore with
# `restore-host.sh --target-name NAME --expected FILE` must match FILE exactly, also under load. The
# locks are held for the counting only (about the time of manifest.sql); a lock that cannot be taken
# within --lock-timeout (default 30 s, for example behind a long transaction) fails the run and
# changes nothing. Then it switches the WAL segment and runs `pgbackrest.sh check`, so the record is
# in the repository when the script ends. The restore point must lie after the end of the backup a
# restore starts from (take the backup first).
#
# NAME: 1 to 63 of [A-Za-z0-9._-], a letter or digit first (PostgreSQL's limit is 63 bytes). Choose a
# new name each time: recovery stops at the FIRST restore point of that name in the WAL it replays.
# Output: one line "restore-point: created NAME at <LSN> (<UTC time>), manifest FILE". Exit status:
# 0 created and archived; 1 failed (no restore point when the transaction failed); 2 usage error.
# Environment: HOOKRELAY_COMPOSE and HOOKRELAY_PG_SERVICE as for pgbackrest.sh. Counts only, never row
# contents; no secret is read.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
read -r -a compose <<<"${HOOKRELAY_COMPOSE:-docker compose --env-file $repo/deploy/.env.prod -f $repo/deploy/compose.prod.yml}"
service=${HOOKRELAY_PG_SERVICE:-postgres}

usage() {
	echo "restore-point: $*" >&2
	echo "usage: restore-point.sh --name NAME --manifest FILE [--lock-timeout SECONDS]" >&2
	exit 2
}
name='' manifest='' lock_timeout=30
while [ $# -gt 0 ]; do
	case $1 in
	--name | --manifest | --lock-timeout) [ $# -ge 2 ] || usage "$1 needs a value" ;;
	*) usage "unknown argument $1" ;;
	esac
	case $1 in
	--name) name=$2 ;;
	--manifest) manifest=$2 ;;
	--lock-timeout) lock_timeout=$2 ;;
	esac
	shift 2
done
[[ $name =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,62}$ ]] || usage "--name must be 1 to 63 of [A-Za-z0-9._-], a letter or digit first"
[ -n "$manifest" ] || usage "--manifest is required"
[[ $lock_timeout =~ ^[1-9][0-9]*$ ]] || usage "--lock-timeout must be a positive number of seconds"

output=$(mktemp)
trap 'rm -f "$output"' EXIT
# The name is a psql variable, quoted by psql (:'point'), never spliced into the SQL text.
{
	printf '%s\n' "SET lock_timeout = '${lock_timeout}s';" 'BEGIN;' \
		"SELECT 'LOCK TABLE ' || string_agg(format('%I.%I', schemaname, tablename), ', ' ORDER BY tablename) || ' IN SHARE MODE' FROM pg_tables WHERE schemaname = 'public' \\gexec"
	cat "$here/manifest.sql"
	printf '%s\n' "SELECT pg_create_restore_point(:'point') || ' ' || to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"');" 'COMMIT;'
} | "${compose[@]}" exec -T "$service" psql --no-psqlrc -q -U postgres -d hookrelay -At -v ON_ERROR_STOP=1 \
	--set point="$name" -f - >"$output" || {
	echo "restore-point: FAILED: no restore point was created (a lock wait above --lock-timeout, or the database is not reachable)" >&2
	exit 1
}
[ "$(wc -l <"$output" | tr -d ' ')" = 2 ] || { echo "restore-point: FAILED: unexpected output from psql" >&2; exit 1; }
head -n 1 "$output" >"$manifest"
read -r lsn created_at < <(tail -n 1 "$output")
"${compose[@]}" exec -T "$service" psql --no-psqlrc -U postgres -d hookrelay -At -c 'SELECT pg_switch_wal()' >/dev/null ||
	{ echo "restore-point: FAILED: restore point $name was created at $lsn, but the WAL switch failed" >&2; exit 1; }
"$here/pgbackrest.sh" check >/dev/null ||
	{ echo "restore-point: FAILED: restore point $name was created at $lsn, but pgbackrest.sh check failed: it may not be archived yet" >&2; exit 1; }
echo "restore-point: created $name at $lsn ($created_at), manifest $manifest"
