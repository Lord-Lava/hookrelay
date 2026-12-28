#!/usr/bin/env bash
# Creates a named restore point and the manifest of exactly that point (remediation steps R8.5 and
# R9.2, criterion 7; docs/operations/backup-restore.md, "Real restore on the host").
#
#   restore-point.sh --name NAME --manifest FILE [--timeout SECONDS] [--lock-wait MS] [--env-file FILE]
#
# FILE gets the row counts of scripts/backup/manifest.sql that belong exactly to the restore point NAME,
# also while the application writes, so `restore-host.sh --target-name NAME --expected FILE` must match it.
#
# How (docs/operations/backup-restore.md, "Restore points"). One transaction of the superuser at
# REPEATABLE READ sends one query string, so no client round trip happens while it holds the locks:
#   1. LOCK TABLE every table of schema public IN SHARE MODE, after a savepoint. Then no transaction that
#      wrote to them is still running: PostgreSQL ends a commit in this order: its WAL record, its
#      visibility to others, its locks. So every such commit is both before the point and visible.
#      A snapshot without these locks would not do: a commit can have its WAL record before the point
#      and still be invisible, for as long as its WAL flush takes.
#   2. SELECT pg_create_restore_point(): the transaction's first query, so it also freezes the snapshot.
#      It inserts a WAL record and does not wait for a flush.
#   3. ROLLBACK TO the savepoint releases the locks; the WAL record and the snapshot stay.
# The counting runs afterwards, in that snapshot, with ACCESS SHARE locks only: writers do not wait for
# it, only DDL and TRUNCATE do, so do not run it during a deployment.
#
# What writers can notice. Waiting for the SHARE locks makes later writers queue behind this session, so
# each attempt may take at most --lock-wait (default 250 ms, at most 900): then it gives up, the writers
# go on, and it tries again a second later, for --timeout seconds in all (default 60). An attempt also
# ends in a deadlock with a transaction that takes its tables in another order. The limit is below
# PostgreSQL's default deadlock_timeout of 1 s, so a transaction that starts to wait during the attempt is
# not the deadlock's victim. Rare exception: a session that had already waited for another transaction's
# row for most of that second when the attempt began can reach its own check first and be cancelled. This
# session looks after 50 ms, which also stops an autovacuum that is in the way. When no attempt succeeds, no restore point exists: transactions run longer than
# --lock-wait. Try again when there is less load, raise --lock-wait to 900, or stop the writers.
#
# Then it switches the WAL segment, runs `pgbackrest.sh check`, and reads the segment that holds the
# restore point back from the repository (archive-get): the point is archived when the script ends. The
# restore point must lie after the end of the backup a restore starts from (take the backup first).
#
# NAME: 1 to 63 of [A-Za-z0-9._-], a letter or digit first (PostgreSQL's limit is 63 bytes). Choose a
# new name each time: recovery stops at the FIRST restore point of that name in the WAL it replays. Only
# after "no restore point was created" may the same name be used again.
# Output: one line "restore-point: created NAME at <LSN> (<UTC time>), manifest FILE". Exit status:
# 0 created and archived; 1 failed (go on only after 0); 2 usage error.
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
	echo "usage: restore-point.sh --name NAME --manifest FILE [--timeout SECONDS] [--lock-wait MS] [--env-file FILE]" >&2
	exit 2
}
failed() {
	echo "restore-point: FAILED: $*" >&2
	exit 1
}
name='' manifest='' timeout=60 lock_wait=250 env_file=${HOOKRELAY_ENV_FILE:-$deploy_dir/.env.prod}
while [ $# -gt 0 ]; do
	case $1 in
	--name | --manifest | --timeout | --lock-wait | --env-file) [ $# -ge 2 ] || usage "$1 needs a value" ;;
	*) usage "unknown argument $1" ;;
	esac
	case $1 in
	--name) name=$2 ;;
	--manifest) manifest=$2 ;;
	--timeout) timeout=$2 ;;
	--lock-wait) lock_wait=$2 ;;
	--env-file) env_file=$2 ;;
	esac
	shift 2
done
[[ $name =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,62}$ ]] || usage "--name must be 1 to 63 of [A-Za-z0-9._-], a letter or digit first"
[ -n "$manifest" ] || usage "--manifest is required"
[[ $timeout =~ ^[1-9][0-9]{0,3}$ ]] || usage "--timeout must be 1 to 9999 seconds"
if ! [[ $lock_wait =~ ^[1-9][0-9]{1,2}$ ]] || [ "$lock_wait" -gt 900 ]; then usage "--lock-wait must be 10 to 900 milliseconds"; fi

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
# Nothing here reads the caller's standard input, but `docker compose exec -T` would forward it.
exec </dev/null
psql_postgres() { "${compose[@]}" exec -T postgres psql --no-psqlrc -U "$superuser" -d "$database" "$@"; }

output=$(mktemp)
errors=$(mktemp)
trap 'rm -f "$output" "$errors"' EXIT
tables="SELECT string_agg(format('%I.%I', schemaname, tablename), ', ' ORDER BY tablename) AS tables FROM pg_tables WHERE schemaname = 'public'"
# The barrier is one query string (\;). Its LOCK and SET take no snapshot, the SELECT after them does.
# statement_timeout bounds the LOCK over all tables together (lock_timeout would count per table) and is
# off for the point itself, so a timeout always means that no point exists. The count's bound only stops a
# forgotten session. The last line is t when schema public still has exactly the locked tables.
# The name is a psql variable, quoted by psql (:'point'), never spliced into the SQL text.
session_sql() {
	printf '%s\n' '\set VERBOSITY sqlstate' "SET deadlock_timeout = '50ms';" "$tables \\gset" \
		'BEGIN ISOLATION LEVEL REPEATABLE READ;' "SET LOCAL statement_timeout = '${lock_wait}ms';" \
		'LOCK TABLE :tables IN ACCESS SHARE MODE;' \
		'SAVEPOINT barrier\; LOCK TABLE :tables IN SHARE MODE\; SET LOCAL statement_timeout = 0\;' \
		"SELECT pg_create_restore_point(:'point') || ' ' || to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')\\;" \
		'ROLLBACK TO SAVEPOINT barrier;' "SET LOCAL statement_timeout = '15min';"
	cat "$here/manifest.sql"
	printf '%s\n' "SELECT tables = :'tables' FROM ($tables) AS now;" 'COMMIT;'
}
deadline=$((SECONDS + timeout))
attempt=1
until session_sql | psql_postgres -q -At -v ON_ERROR_STOP=1 --set point="$name" -f - >"$output" 2>"$errors"; do
	if [ -s "$output" ]; then
		failed "restore point $name was created at $(head -n 1 "$output"), but its rows were not counted ($(tail -n 1 "$errors")): no manifest was written; choose a new name for the next run"
	fi
	# 57014 statement timeout, 40P01 deadlock, 55P03 lock not available: the LOCK failed, before the point.
	case $(sed -n -E 's/^.*ERROR:  ([0-9A-Z]{5})$/\1/p' "$errors" | tail -n 1) in
	57014) reason="a transaction kept a lock for more than ${lock_wait} ms" ;;
	40P01 | 55P03) reason="a deadlock with a running transaction" ;;
	*) failed "the database session failed ($(tail -n 1 "$errors")); choose a new name for the next run, the point may exist" ;;
	esac
	echo "restore-point: attempt $attempt: $reason; the writers were released" >&2
	[ "$SECONDS" -lt "$deadline" ] ||
		failed "no restore point was created: no attempt in $timeout s got its locks within $lock_wait ms (run it again with less load, with --lock-wait 900, or with the writers stopped)"
	attempt=$((attempt + 1))
	sleep 1
done
read -r lsn created_at < <(head -n 1 "$output")
[[ $lsn =~ ^[0-9A-F]{1,8}/[0-9A-F]{1,8}$ ]] || failed "unexpected restore point location; no manifest was written"
[ "$(wc -l <"$output" | tr -d ' ')" = 3 ] || failed "unexpected output from psql; no manifest was written; choose a new name for the next run"
[ "$(tail -n 1 "$output")" = t ] ||
	failed "restore point $name was created at $lsn, but the tables of schema public changed meanwhile (a migration?): no manifest was written; choose a new name for the next run"
sed -n 2p "$output" >"$manifest"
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
