#!/usr/bin/env bash
# Restore drill with a measurable contract (remediation step R8.5, docs/operations/backup-restore.md).
#
#   restore-drill.sh --image <postgres image> (--dump FILE | --pitr "<UTC timestamp>" | --latest) \
#       (--expected MANIFEST | --lower MANIFEST --upper MANIFEST [--exact-tables a,b]) \
#       [--app-check <backend image>] [--secrets-dir DIR] [--repo-volume NAME] \
#       [--identity AGE_IDENTITY_FILE] [--report FILE] [--max-rto SECONDS] \
#       [--keycloak-dump FILE] [--expect-keycloak-realm]
#
# Starts a FRESH container of the same PostgreSQL image on the network hookrelay-restore and a new volume, restores
#   --dump: pg_restore of a pg_dump -Fc file (an .age file is decrypted with --identity first), or
#   --pitr: pgbackrest restore --type=time --target=<UTC> --target-action=promote from the repository
#           (posix volume --repo-volume for CI; for the Azure repository export the
#           HOOKRELAY_PGBACKREST_* settings of deploy/postgres/render-pgbackrest.sh, the account and
#           HOOKRELAY_PGBACKREST_REPO_PATH as deploy/.env.prod sets them, so that the drill reads the
#           repository the host writes to, and give
#           --secrets-dir with pgbackrest-repo1-cipher-pass and pgbackrest-repo1-azure-key), or
#   --latest: pgbackrest restore --type=default from the same repository: the newest backup plus every
#           archived WAL segment, promoted at the end of the archive. PostgreSQL ends a --pitr recovery
#           with "recovery ended before configured recovery target was reached" unless a transaction
#           committed after the target, so an idle host (no commit after its last backup) is drilled
#           with --latest.
# A repository restore (--pitr, --latest) keeps the cluster's own roles and passwords, so --secrets-dir
# needs only the two pgBackRest files; for --app-check the drill sets a throwaway password on the
# restored application role (as the superuser, never on a command line or in the server log). A dump
# drill initialises a fresh server with the passwords --secrets-dir holds and throwaway ones for the rest.
# (a <base>.sha256 written by pg-dump.sh next to the dump is verified first and a mismatch aborts),
# runs manifest.sql and verify-restore.sql, compares the manifest (compare-manifest.py), optionally
# starts the backend image (prod profile; fan-out, dispatcher and console off) against the restored database
# with a throwaway RabbitMQ and requires readiness 200 (proves Flyway validate-on-migrate accepts
# the restored schema), and writes drill-report.json: status, started_at, restored_at, rto_seconds,
# flyway_version, counts (never row contents). The restored server runs with archiving OFF so it can
# never write into the real repository. Everything it creates is removed on exit. Exit 0 = PASS.
#
# Keycloak (step A.1 of docs/AUTH_PLAN.md): with --dump, --keycloak-dump restores pg-dump.sh's
# keycloak-<UTC>.dump(.age) into the keycloak database that 20-keycloak-database.sh creates on the
# fresh server; with --pitr the keycloak database is part of the restored cluster. The report holds
# keycloak_realm_rows (SELECT count(*) FROM realm WHERE name = 'hookrelay', null without a Keycloak
# database), and --expect-keycloak-realm fails the drill unless it is 1.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
# The network of every container of the drill: bridge hr-restore, 172.35.0.0/24, filtered on the host
# by chain from_restore of deploy/egress/hookrelay-egress.nft (TCP 443 to the backup targets, the
# drill's containers among themselves). One drill or restore at a time.
# shellcheck source=scripts/backup/restore-network.sh
. "$here/restore-network.sh"

image='' dump='' pitr='' latest=0 expected='' lower='' upper='' exact_tables='' app_image='' secrets_dir='' repo_volume=''
identity='' report=./drill-report.json max_rto='' keycloak_dump='' expect_realm=0
while [ $# -gt 0 ]; do
	case $1 in
	--image) image=${2:?}; shift 2 ;;
	--dump) dump=${2:?}; shift 2 ;;
	--pitr) pitr=${2:?}; shift 2 ;;
	--latest) latest=1; shift ;;
	--expected) expected=${2:?}; shift 2 ;;
	--lower) lower=${2:?}; shift 2 ;;
	--upper) upper=${2:?}; shift 2 ;;
	--exact-tables) exact_tables=${2:?}; shift 2 ;;
	--app-check) app_image=${2:?}; shift 2 ;;
	--secrets-dir) secrets_dir=${2:?}; shift 2 ;;
	--repo-volume) repo_volume=${2:?}; shift 2 ;;
	--identity) identity=${2:?}; shift 2 ;;
	--report) report=${2:?}; shift 2 ;;
	--max-rto) max_rto=${2:?}; shift 2 ;;
	--keycloak-dump) keycloak_dump=${2:?}; shift 2 ;;
	--expect-keycloak-realm) expect_realm=1; shift ;;
	*) echo "restore-drill: unknown argument $1" >&2; exit 2 ;;
	esac
done
[ -n "$image" ] || { echo "restore-drill: --image is required" >&2; exit 2; }
sources=0
[ -z "$dump" ] || sources=$((sources + 1))
[ -z "$pitr" ] || sources=$((sources + 1))
[ "$latest" = 0 ] || sources=$((sources + 1))
if [ "$sources" != 1 ]; then
	echo "restore-drill: give exactly one of --dump, --pitr and --latest" >&2
	exit 2
fi
mode=dump
[ -z "$pitr" ] || mode=pitr
[ "$latest" = 0 ] || mode=latest
if [ -z "$expected" ] && { [ -z "$lower" ] || [ -z "$upper" ]; }; then
	echo "restore-drill: give --expected, or --lower and --upper" >&2
	exit 2
fi
if [ "$mode" != dump ] && [ -z "$secrets_dir" ]; then
	echo "restore-drill: --$mode needs --secrets-dir (the repository passphrase and credentials)" >&2
	exit 2
fi
if [ -n "$keycloak_dump" ] && [ "$mode" != dump ]; then
	echo "restore-drill: --keycloak-dump belongs to --dump; a --$mode restore holds the keycloak database already" >&2
	exit 2
fi
recovery_target=''
[ "$mode" != pitr ] || recovery_target=$pitr
[ "$mode" != latest ] || recovery_target=latest
suffix=$(date +%s)$$
name=hrdrill-$suffix
work=$(mktemp -d)
problems=()
app_readiness=''
actual_json="$work/actual.json"
started=$(date +%s)
started_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)
restored_at=''
rto=''
flyway_version=''
keycloak_realm_rows=''
# The application's login role: HOOKRELAY_DB_APP_ROLE and SPRING_DATASOURCE_USERNAME of deploy/compose.prod.yml.
app_role=hookrelay

secrets_work=''
teardown() {
	# -v: the anonymous volumes of the images' VOLUME declarations (RabbitMQ's /var/lib/rabbitmq) go too.
	docker rm -f -v "$name-app" "$name-rabbit" "$name-db" >/dev/null 2>&1 || true
	docker volume rm -f "$name-data" >/dev/null 2>&1 || true
	remove_restore_network
	[ -z "$secrets_work" ] || rm -rf "$secrets_work"
	rm -rf "$work"
}
finished=''
on_exit() {
	local status=$?
	if [ -z "$finished" ]; then
		problems+=("the drill script aborted unexpectedly (exit status $status)")
		write_report FAIL || true
		status=1
	fi
	teardown
	exit "$status"
}
trap on_exit EXIT

problem() { problems+=("$*"); echo "restore-drill: PROBLEM: $*" >&2; }

write_report() {
	local status=$1
	[ -n "$restored_at" ] || { restored_at=$(date -u +%Y-%m-%dT%H:%M:%SZ); rto=$(($(date +%s) - started)); }
	python3 - "$report" "$status" "$mode" "$recovery_target" "$started_at" "$restored_at" "$rto" "$flyway_version" \
		"$actual_json" "$app_readiness" "$keycloak_realm_rows" "${problems[@]+"${problems[@]}"}" <<'PY'
import json, os, sys
report, status, mode, target, started_at, restored_at, rto, flyway, actual, readiness, realm_rows, *problems = sys.argv[1:]
counts = {}
if os.path.exists(actual):
    try:
        counts = json.load(open(actual))['tables']
    except (ValueError, KeyError):
        pass
document = {'status': status, 'mode': mode, 'recovery_target': target or None, 'started_at': started_at, 'restored_at': restored_at,
            'rto_seconds': int(rto), 'flyway_version': flyway or None, 'counts': counts,
            'app_readiness_http_status': int(readiness) if readiness else None,
            'keycloak_realm_rows': int(realm_rows) if realm_rows else None, 'problems': problems}
with open(report, 'w', encoding='utf-8') as handle:
    json.dump(document, handle, indent=2, sort_keys=True)
    handle.write('\n')
print(f'restore-drill: {status} ({mode}), rto_seconds={rto}, report {report}')
PY
}

finish() {
	local status=PASS
	[ ${#problems[@]} -eq 0 ] || status=FAIL
	if [ -n "$max_rto" ] && [ -n "$rto" ] && [ "$rto" -gt "$max_rto" ]; then
		problems+=("rto_seconds $rto exceeds the limit $max_rto")
		status=FAIL
	fi
	finished=1
	write_report "$status"
	[ "$status" = PASS ] || exit 1
	exit 0
}

abort() { problem "$*"; finish; }

# http_status <container network> <host> <port> <path>: the status code of a plain HTTP GET, using
# bash's /dev/tcp inside the PostgreSQL image (no HTTP client is needed in any image).
http_status() {
	docker run --rm --network "$restore_network" --entrypoint bash "$image" -c \
		'exec 3<>"/dev/tcp/$0/$1" && printf "GET %s HTTP/1.0\r\nHost: x\r\n\r\n" "$2" >&3 && head -n1 <&3 | cut -d" " -f2' \
		"$1" "$2" "$3" 2>/dev/null || true
}

random_secret() { python3 -c 'import secrets; print(secrets.token_hex(24))'; }

create_restore_network || abort "cannot create the network $restore_network"
docker volume create "$name-data" >/dev/null

# The host's secrets directory is root-owned 0700, which the container's uid 999 cannot traverse
# through a directory bind mount. Copy only the files this container needs, with Compose's secret
# modes (0755 directory, 0444 files), into a 0700 directory .drill.XXXXXXXX next to --secrets-dir:
# on the host that is the tmpfs of the rendered secrets (ADR-025), never the work directory under
# /tmp, which is on disk on Ubuntu 24.04. Without --secrets-dir the drill holds throwaway values
# only. The teardown removes the copies. A repository drill copies no password: the restored
# cluster keeps its own.
secrets_work=$work
if [ -n "$secrets_dir" ]; then
	secrets_work=$(mktemp -d "$(dirname "${secrets_dir%/}")/.drill.XXXXXXXX") ||
		abort "cannot create the directory for the copies of the secrets next to $secrets_dir"
fi
secrets_mount="$secrets_work/secrets"
mkdir -m 0755 "$secrets_mount"
copied=(pgbackrest-repo1-cipher-pass pgbackrest-repo1-azure-key)
[ "$mode" != dump ] || copied+=(postgres-superuser-password spring.datasource.password keycloak-db-password)
if [ -n "$secrets_dir" ]; then
	for file in "${copied[@]}"; do
		if [ -f "$secrets_dir/$file" ]; then
			cp "$secrets_dir/$file" "$secrets_mount/$file"
			chmod 0444 "$secrets_mount/$file"
		fi
	done
fi
db_environment=(-e POSTGRES_DB=hookrelay -e POSTGRES_USER=postgres -e HOOKRELAY_ARCHIVE=off)
if [ "$mode" = dump ]; then
	# A fresh server: the official entrypoint and the initdb scripts create the superuser, the
	# application role and role keycloak (20-keycloak-database.sh) from these files. Throwaway
	# passwords fill whatever --secrets-dir does not hold; keycloak-db-password must be [A-Za-z0-9],
	# which hex is.
	for file in postgres-superuser-password spring.datasource.password keycloak-db-password; do
		if [ ! -s "$secrets_mount/$file" ]; then
			random_secret >"$secrets_mount/$file"
			chmod 0444 "$secrets_mount/$file"
		fi
	done
	db_environment+=(-e POSTGRES_PASSWORD_FILE=/run/secrets/postgres-superuser-password
		-e "HOOKRELAY_DB_APP_ROLE=$app_role" -e HOOKRELAY_DB_APP_PASSWORD_FILE=/run/secrets/spring.datasource.password
		-e HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE=/run/secrets/keycloak-db-password)
else
	# A restored cluster keeps its roles and starts without any password file. The official
	# entrypoint reads POSTGRES_PASSWORD_FILE even for an existing data directory, so it is not set:
	# a drill-only --secrets-dir holds just the repository files (docs/operations/backup-restore.md).
	[ -s "$secrets_mount/pgbackrest-repo1-cipher-pass" ] ||
		{ echo "restore-drill: $secrets_dir has no pgbackrest-repo1-cipher-pass" >&2; exit 1; }
	if [ -n "$app_image" ]; then
		# --app-check: the throwaway password that the application role gets once the server is up.
		random_secret >"$secrets_mount/spring.datasource.password"
		chmod 0444 "$secrets_mount/spring.datasource.password"
	fi
fi
for setting in HOOKRELAY_PGBACKREST_REPO_TYPE HOOKRELAY_PGBACKREST_REPO_PATH HOOKRELAY_PGBACKREST_AZURE_ACCOUNT HOOKRELAY_PGBACKREST_AZURE_CONTAINER; do
	[ -z "${!setting:-}" ] || db_environment+=(-e "$setting=${!setting}")
done
volumes=(-v "$name-data:/var/lib/postgresql" -v "$secrets_mount:/run/secrets:ro")
[ -z "$repo_volume" ] || volumes+=(-v "$repo_volume:/var/lib/pgbackrest:ro")
tmpfs=(--tmpfs /run/pgbackrest:uid=999,gid=999,mode=0700,size=8m --tmpfs /run/postgresql:uid=999,gid=999,size=1m)

if [ "$mode" != dump ]; then
	if [ "$mode" = pitr ]; then
		[[ $pitr =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}\ [0-9:.]+(\+00|Z|\ UTC)?$ ]] || abort "--pitr must be a UTC timestamp like '2026-12-04 10:15:00+00'"
		restore_options=(--type=time "--target=$pitr" --target-action=promote)
	else
		restore_options=(--type=default)
	fi
	docker run --rm --name "$name-restore" --network "$restore_network" --user 999:999 "${volumes[@]}" "${tmpfs[@]}" "${db_environment[@]}" \
		--entrypoint bash "$image" -c 'render-pgbackrest.sh && exec pgbackrest --stanza=hookrelay "$@" restore' \
		restore "${restore_options[@]}" >"$work/restore.log" 2>&1 || {
		tail -n 5 "$work/restore.log" >&2
		abort "pgbackrest restore failed"
	}
fi

docker run -d --name "$name-db" --network "$restore_network" --user 999:999 "${volumes[@]}" "${tmpfs[@]}" "${db_environment[@]}" \
	-v "$repo/deploy/postgres/initdb:/docker-entrypoint-initdb.d:ro" "$image" postgres >/dev/null
psql_db() { docker exec -i "$name-db" psql -h 127.0.0.1 -U postgres -d hookrelay -At -v ON_ERROR_STOP=1 "$@"; }
ready=0
for _ in $(seq 1 180); do
	if [ "$(docker inspect -f '{{.State.Running}}' "$name-db" 2>/dev/null)" != true ]; then
		docker logs --tail 15 "$name-db" >&2 || true
		abort "the restored PostgreSQL container stopped"
	fi
	if [ "$(psql_db -c 'SELECT NOT pg_is_in_recovery()' 2>/dev/null || true)" = t ]; then ready=1; break; fi
	sleep 1
done
[ "$ready" = 1 ] || abort "the restored server did not become ready within 180 s"

if [ "$mode" = dump ]; then
	file=$dump
	# pg-dump.sh writes <base>.sha256 next to the dump; when it is there, the dump must match it.
	checksums=${dump%.age}
	checksums=${checksums%.dump}.sha256
	if [ -f "$checksums" ]; then
		entry=$(grep -F -- "  $(basename "$dump")" "$checksums" || true)
		[ -n "$entry" ] || abort "$checksums does not list $(basename "$dump")"
		if command -v sha256sum >/dev/null 2>&1; then verify=(sha256sum -c -); else verify=(shasum -a 256 -c -); fi
		(cd "$(dirname "$dump")" && printf '%s\n' "$entry" | "${verify[@]}") >/dev/null 2>&1 ||
			abort "the checksum of $(basename "$dump") does not match $checksums"
	fi
	if [[ $dump == *.age ]]; then
		[ -n "$identity" ] || abort "an .age dump needs --identity"
		age -d -i "$identity" -o "$work/decrypted.dump" "$dump" || abort "cannot decrypt the dump"
		file="$work/decrypted.dump"
	fi
	docker cp "$file" "$name-db:/tmp/restore.dump"
	docker exec -u 0 "$name-db" chmod 0644 /tmp/restore.dump
	docker exec "$name-db" pg_restore --no-owner --no-acl "--role=$app_role" --exit-on-error -U postgres -d hookrelay /tmp/restore.dump \
		>"$work/pg_restore.log" 2>&1 || {
		tail -n 5 "$work/pg_restore.log" >&2
		abort "pg_restore failed"
	}
	docker exec -u 0 "$name-db" rm -f /tmp/restore.dump
	if [ -n "$keycloak_dump" ]; then
		file=$keycloak_dump
		if [ -f "$checksums" ]; then
			entry=$(grep -F -- "  $(basename "$keycloak_dump")" "$checksums" || true)
			[ -n "$entry" ] || abort "$checksums does not list $(basename "$keycloak_dump")"
			(cd "$(dirname "$keycloak_dump")" && printf '%s\n' "$entry" | "${verify[@]}") >/dev/null 2>&1 ||
				abort "the checksum of $(basename "$keycloak_dump") does not match $checksums"
		fi
		if [[ $keycloak_dump == *.age ]]; then
			[ -n "$identity" ] || abort "an .age dump needs --identity"
			age -d -i "$identity" -o "$work/keycloak.dump" "$keycloak_dump" || abort "cannot decrypt the Keycloak dump"
			file="$work/keycloak.dump"
		fi
		docker cp "$file" "$name-db:/tmp/keycloak.dump"
		docker exec -u 0 "$name-db" chmod 0644 /tmp/keycloak.dump
		docker exec "$name-db" pg_restore --no-owner --no-acl --role=keycloak --exit-on-error -U postgres -d keycloak /tmp/keycloak.dump \
			>"$work/pg_restore-keycloak.log" 2>&1 || {
			tail -n 5 "$work/pg_restore-keycloak.log" >&2
			abort "pg_restore of the Keycloak database failed"
		}
		docker exec -u 0 "$name-db" rm -f /tmp/keycloak.dump
	fi
fi

psql_db -f - <"$here/manifest.sql" >"$actual_json" || abort "manifest.sql failed on the restored database"
verify=$(psql_db -f - <"$here/verify-restore.sql") || abort "verify-restore.sql failed on the restored database"
python3 - "$verify" <<'PY' || problem "verify-restore.sql: the restored database is in recovery or has failed migrations"
import json, sys
checks = json.loads(sys.argv[1])
print('restore-drill: in-progress deliveries %s, in-flight outbox rows %s (recovered by lease expiry)'
      % (checks['in_progress_deliveries'], checks['in_flight_outbox_rows']))
sys.exit(1 if checks['in_recovery'] or checks['failed_migrations'] != 0 else 0)
PY
flyway_version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["flyway"]["version"])' "$actual_json")
# Keycloak's realm (step A.1): its row, signing keys and users come back with the keycloak database.
if [ "$(psql_db -c "SELECT count(*) FROM pg_database WHERE datname = 'keycloak'")" = 1 ] &&
	[ "$(docker exec -i "$name-db" psql -h 127.0.0.1 -U postgres -d keycloak -At -c "SELECT to_regclass('public.realm') IS NOT NULL")" = t ]; then
	keycloak_realm_rows=$(docker exec -i "$name-db" psql -h 127.0.0.1 -U postgres -d keycloak -At -v ON_ERROR_STOP=1 \
		-c "SELECT count(*) FROM realm WHERE name = 'hookrelay'") || abort "cannot count the hookrelay realm in database keycloak"
	echo "restore-drill: keycloak database restored; realm hookrelay rows: $keycloak_realm_rows"
fi
if [ "$expect_realm" = 1 ] && [ "$keycloak_realm_rows" != 1 ]; then
	problem "realm hookrelay is not in the restored keycloak database (rows: ${keycloak_realm_rows:-no keycloak database})"
fi
if [ -n "$expected" ]; then
	python3 "$here/compare-manifest.py" --expected "$expected" --actual "$actual_json" || problem "restored manifest differs from $expected"
else
	python3 "$here/compare-manifest.py" --lower "$lower" --upper "$upper" --exact-tables "$exact_tables" --actual "$actual_json" ||
		problem "restored manifest is outside the expected range"
fi

if [ -n "$app_image" ]; then
	if [ "$mode" != dump ]; then
		# The restored application role keeps the production password, which the drill never gets.
		# Give it the throwaway password from the mounted file, as 10-application-role.sh does: psql
		# reads the file itself (no command line or environment holds the value) and the session turns
		# statement logging off first. The cluster is deleted at teardown.
		docker exec -i "$name-db" psql --no-psqlrc -h 127.0.0.1 -U postgres -d hookrelay -v ON_ERROR_STOP=1 \
			--set app_role="$app_role" --set password_file=/run/secrets/spring.datasource.password >/dev/null <<'SQL' ||
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
SET log_min_duration_statement = -1;
\set app_password `cat :'password_file'`
ALTER ROLE :"app_role" WITH PASSWORD :'app_password';
\unset app_password
SQL
			abort "cannot set a throwaway password on the restored application role $app_role"
	fi
	app_secrets="$secrets_work/app-secrets"
	mkdir -m 0755 "$app_secrets" "$app_secrets/hookrelay.signing.decryption-keys"
	rabbit_password=$(random_secret)
	cp "$secrets_mount/spring.datasource.password" "$app_secrets/spring.datasource.password"
	printf '%s' "$rabbit_password" >"$app_secrets/spring.rabbitmq.password"
	python3 -c 'import base64,secrets,sys; sys.stdout.write(base64.b64encode(secrets.token_bytes(32)).decode())' \
		>"$app_secrets/hookrelay.signing.encryption-key"
	find "$app_secrets" -type f -exec chmod 0644 {} +
	rabbit_image=$(sed -n -E 's/^[[:space:]]*image:[[:space:]]*(rabbitmq:[^[:space:]]+).*$/\1/p' "$repo/deploy/compose.prod.yml" | head -n1)
	docker run -d --name "$name-rabbit" --network "$restore_network" -e RABBITMQ_DEFAULT_USER=hookrelay -e "RABBITMQ_DEFAULT_PASS=$rabbit_password" \
		"$rabbit_image" >/dev/null
	docker run -d --name "$name-app" --network "$restore_network" --read-only --tmpfs /tmp:rw,nosuid,nodev,noexec,size=64m \
		--cap-drop ALL --security-opt no-new-privileges:true -v "$app_secrets:/run/secrets:ro" \
		-e SPRING_PROFILES_ACTIVE=prod -e "SPRING_DATASOURCE_URL=jdbc:postgresql://$name-db:5432/hookrelay" \
		-e "SPRING_DATASOURCE_USERNAME=$app_role" -e "SPRING_RABBITMQ_HOST=$name-rabbit" -e SPRING_RABBITMQ_USERNAME=hookrelay \
		-e SIGNING_KEY_VERSION=drill -e FANOUT_ENABLED=false -e DELIVERY_DISPATCHER_ENABLED=false -e RETENTION_ENABLED=false \
		-e HOOKRELAY_CONSOLE_ENABLED=false -e HOOKRELAY_EMAIL_ENABLED=false -e HOOKRELAY_ENVIRONMENT=drill "$app_image" >/dev/null
	for _ in $(seq 1 120); do
		app_readiness=$(http_status "$name-app" 9090 /actuator/health/readiness)
		[ "$app_readiness" != 200 ] || break
		[ "$(docker inspect -f '{{.State.Running}}' "$name-app" 2>/dev/null)" = true ] || break
		sleep 1
	done
	if [ "$app_readiness" != 200 ]; then
		docker logs --tail 12 "$name-app" 2>&1 | cut -c1-240 >&2 || true
		problem "application readiness is '${app_readiness:-none}', not 200"
	fi
fi

restored_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)
rto=$(($(date +%s) - started))
finish
