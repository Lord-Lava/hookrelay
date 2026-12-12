#!/usr/bin/env bash
# CI and local end-to-end backup drill on real containers (remediation step R8.5; nightly workflow).
#
#   drill-ci.sh --app-image <backend image> --postgres-image <hookrelay-postgres image> [--report-dir DIR] [--events N]
#               [--keycloak-image <hookrelay-keycloak image>]
#
# Disposable Compose project: the custom PostgreSQL image with a posix pgBackRest repository (always
# encrypted), RabbitMQ and the backend (fan-out on, dispatcher off, so deliveries stay in the
# database). Sequence: seed batch 1 (N events through POST /v1/events to a subscribed endpoint) ->
# pgBackRest full backup -> manifest M1 and T1 = the database clock -> seed batch 2 -> switch and
# archive WAL -> manifest M2 -> pg-dump.sh (plaintext, local only) -> restore-drill.sh --dump with
# --app-check (expects batch 1 + 2 and application readiness 200) -> restore-drill.sh --pitr T1
# (expects batch 1 only) -> backend stopped, WAL switched and archived, manifest M3 ->
# restore-drill.sh --latest with --app-check and a drill-only secrets directory that holds just the
# cipher passphrase (expects exactly M3, as an idle host's drill would, and application readiness 200:
# the backend logs in with the throwaway password the drill sets on the restored application role).
# Then the real restore (restore-host.sh, steps R8.5/R8.6): backend started again -> batch 3 -> batch 4 in
# the background while restore-point.sh creates restore point RP with its manifest M4 -> batch 5 ->
# restore-host.sh --target-name RP --expected M4 --stop-services --start-with compose against this
# project's own volume (expects exactly M4, so batch 5 and the part of batch 4 after RP are gone; the
# old data directory kept in a -pre-restore- volume; readiness 200 and Flyway validated).
# Every report must say PASS with rto_seconds <= 600. Reports go to --report-dir (default
# ./drill-reports); they hold counts only. Everything is removed on exit.
# With --keycloak-image (step A.1 of docs/AUTH_PLAN.md) a Keycloak of that image imports the local
# realm into the cluster's keycloak database before batch 1; pg-dump.sh then dumps it as well, and
# every drill must restore realm hookrelay (restore-drill.sh --expect-keycloak-realm).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)

app_image='' pg_image='' report_dir=./drill-reports events=40 keycloak_image=''
while [ $# -gt 0 ]; do
	case $1 in
	--app-image) app_image=${2:?}; shift 2 ;;
	--postgres-image) pg_image=${2:?}; shift 2 ;;
	--report-dir) report_dir=${2:?}; shift 2 ;;
	--events) events=${2:?}; shift 2 ;;
	--keycloak-image) keycloak_image=${2:?}; shift 2 ;;
	*) echo "drill-ci: unknown argument $1" >&2; exit 2 ;;
	esac
done
[ -n "$app_image" ] && [ -n "$pg_image" ] || { echo "drill-ci: --app-image and --postgres-image are required" >&2; exit 2; }
mkdir -p "$report_dir"
report_dir=$(cd "$report_dir" && pwd)

project=hrdrill-ci-$(date +%s)$$
work=$(mktemp -d)
secrets="$work/secrets"
# 0700 with 0600 files like the beta host's secrets directory, passed to restore-drill.sh --secrets-dir
# so a restore that mounts the caller's directory directly into the uid-999 container fails here
# instead of on the host. The drill's own postgres container mounts postgres-secrets below (0755 with
# 0444 files, as render-secrets.sh renders Compose secrets).
mkdir -m 0700 "$secrets"
secret() { python3 -c 'import secrets; print(secrets.token_hex(24))'; }
for file in postgres-superuser-password spring.datasource.password spring.rabbitmq.password keycloak-db-password; do
	secret >"$secrets/$file"
done
python3 -c 'import secrets; print(secrets.token_urlsafe(48))' >"$secrets/pgbackrest-repo1-cipher-pass"
chmod 0600 "$secrets"/*
pg_secrets="$work/postgres-secrets"
mkdir -m 0755 "$pg_secrets"
for file in postgres-superuser-password spring.datasource.password pgbackrest-repo1-cipher-pass keycloak-db-password; do
	cp "$secrets/$file" "$pg_secrets/$file"
	chmod 0444 "$pg_secrets/$file"
done
printf 'db-password=%s\n' "$(cat "$secrets/keycloak-db-password")" >"$pg_secrets/keycloak.conf"
chmod 0444 "$pg_secrets/keycloak.conf"
app_password=$(cat "$secrets/spring.datasource.password")
rabbit_password=$(cat "$secrets/spring.rabbitmq.password")
api_key="hr_live_drillaaa_$(secret)"
signing_key=$(python3 -c 'import base64,secrets,sys; sys.stdout.write(base64.b64encode(secrets.token_bytes(32)).decode())')
rabbit_image=$(sed -n -E 's/^[[:space:]]*image:[[:space:]]*(rabbitmq:[^[:space:]]+).*$/\1/p' "$repo/deploy/compose.prod.yml" | head -n1)

cat >"$work/compose.yml" <<YAML
name: $project
services:
  postgres:
    image: $pg_image
    read_only: true
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    tmpfs:
      - /run/postgresql:rw,nosuid,nodev,noexec,size=1m,uid=999,gid=999
      - /run/pgbackrest:rw,nosuid,nodev,noexec,size=16m,uid=999,gid=999,mode=0700
      - /tmp:rw,nosuid,nodev,noexec,size=64m
    environment:
      POSTGRES_DB: hookrelay
      POSTGRES_USER: postgres
      POSTGRES_PASSWORD_FILE: /run/secrets/postgres-superuser-password
      HOOKRELAY_DB_APP_ROLE: hookrelay
      HOOKRELAY_DB_APP_PASSWORD_FILE: /run/secrets/spring.datasource.password
      HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE: /run/secrets/keycloak-db-password
      HOOKRELAY_PGBACKREST_REPO_TYPE: posix
    volumes:
      - pgdata:/var/lib/postgresql
      - repo:/var/lib/pgbackrest
      - $pg_secrets:/run/secrets:ro
      - $repo/deploy/postgres/initdb:/docker-entrypoint-initdb.d:ro
    healthcheck:
      test: ["CMD", "pg_isready", "-h", "127.0.0.1", "-U", "postgres", "-d", "hookrelay"]
      interval: 2s
      timeout: 3s
      retries: 60
  rabbitmq:
    image: $rabbit_image
    environment:
      RABBITMQ_DEFAULT_USER: hookrelay
      RABBITMQ_DEFAULT_PASS: $rabbit_password
    healthcheck:
      test: ["CMD", "rabbitmq-diagnostics", "-q", "ping"]
      interval: 5s
      timeout: 5s
      retries: 30
  backend:
    image: $app_image
    ports: ["127.0.0.1::8080", "127.0.0.1::9090"]
    read_only: true
    tmpfs: ["/tmp:rw,nosuid,nodev,noexec,size=64m"]
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    environment:
      SPRING_PROFILES_ACTIVE: local
      HOOKRELAY_DEV_API_KEY: $api_key
      SIGNING_ENCRYPTION_KEY: $signing_key
      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/hookrelay
      SPRING_DATASOURCE_USERNAME: hookrelay
      SPRING_DATASOURCE_PASSWORD: $app_password
      SPRING_RABBITMQ_HOST: rabbitmq
      SPRING_RABBITMQ_USERNAME: hookrelay
      SPRING_RABBITMQ_PASSWORD: $rabbit_password
      FANOUT_ENABLED: "true"
      FANOUT_ROLLOUT_REVIEWED: "true"
      FANOUT_ACCEPT_EVENTS_FROM: "2000-01-01T00:00:00Z"
      DELIVERY_DISPATCHER_ENABLED: "false"
      RETENTION_ENABLED: "false"
    depends_on:
      postgres: {condition: service_healthy}
      rabbitmq: {condition: service_healthy}
volumes:
  pgdata:
  repo:
YAML
if [ -n "$keycloak_image" ]; then
	# Keycloak with its database in the drilled cluster: the local realm is imported at the first start.
	mkdir -m 0755 "$work/keycloak-import"
	cp "$repo/config/keycloak/hookrelay-realm.local.json" "$work/keycloak-import/hookrelay-realm.json"
	chmod 0644 "$work/keycloak-import/hookrelay-realm.json"
	cat >>"$work/compose.yml" <<YAML
  keycloak:
    image: $keycloak_image
    command: ["--config-file=/run/secrets/keycloak.conf", "start", "--optimized", "--import-realm"]
    environment:
      KC_DB_URL: jdbc:postgresql://postgres:5432/keycloak
      KC_DB_USERNAME: keycloak
      KC_HOSTNAME: http://localhost:8080
      KC_HTTP_ENABLED: "true"
    volumes:
      - $pg_secrets/keycloak.conf:/run/secrets/keycloak.conf:ro
      - $work/keycloak-import:/opt/keycloak/data/import:ro
    healthcheck:
      test: ["CMD-SHELL", "exec 3<>/dev/tcp/127.0.0.1/9000 && printf 'GET /health/ready HTTP/1.0\\r\\n\\r\\n' >&3 && head -n1 <&3 | grep -q ' 200 '"]
      interval: 5s
      timeout: 3s
      retries: 60
    depends_on:
      postgres: {condition: service_healthy}
YAML
	# The services block ends before "volumes:"; move the keycloak service above it.
	python3 - "$work/compose.yml" <<'PY'
import sys
path = sys.argv[1]
text = open(path).read()
head, tail = text.split('\nvolumes:\n', 1)
volumes, keycloak = tail.split('\n  keycloak:\n', 1)
open(path, 'w').write(head + '\n  keycloak:\n' + keycloak.rstrip('\n') + '\nvolumes:\n' + volumes.rstrip('\n') + '\n')
PY
fi

compose=(docker compose -f "$work/compose.yml")
export HOOKRELAY_COMPOSE="${compose[*]}"
teardown() {
	local status=$?
	if [ $status -ne 0 ]; then
		"$here/pgbackrest.sh" info 2>&1 | cut -c1-200 >&2 || true
		"${compose[@]}" logs --tail 25 postgres 2>&1 | cut -c1-240 >&2 || true
	fi
	"${compose[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
	# The volumes restore-host.sh created next to the project's (kept and scratch), which Compose does not own.
	docker volume ls -q --filter "label=com.hookrelay.restore.of=${project}_pgdata" | xargs -r docker volume rm -f >/dev/null 2>&1 || true
	rm -rf "$work"
	exit $status
}
trap teardown EXIT

psql_db() { "${compose[@]}" exec -T postgres psql -U postgres -d hookrelay -At -v ON_ERROR_STOP=1 "$@"; }
manifest() { psql_db -f - <"$here/manifest.sql" >"$1"; }
table_count() { psql_db -c "SELECT count(*) FROM $1"; }
wait_for_count() { # table expected
	for _ in $(seq 1 120); do
		[ "$(table_count "$1")" -ge "$2" ] && return 0
		sleep 1
	done
	echo "drill-ci: $1 never reached $2 rows" >&2
	return 1
}
api() { curl --silent --show-error --fail --max-time 20 -H "X-Api-Key: $api_key" -H 'Content-Type: application/json' "$@"; }
seed_batch() { # prefix
	for n in $(seq 1 "$events"); do
		api -X POST "$api_base/v1/events" -H "Idempotency-Key: $1-$n" \
			-d "{\"eventType\":\"drill.created\",\"data\":{\"synthetic\":true,\"n\":$n}}" >/dev/null
	done
}

# The backend's published ports change whenever its container starts again.
wait_ready() {
	api_base="http://$("${compose[@]}" port backend 8080)"
	management="http://$("${compose[@]}" port backend 9090)"
	for _ in $(seq 1 90); do
		[ "$(curl --silent -o /dev/null -w '%{http_code}' "$management/actuator/health/readiness" || true)" = 200 ] && return 0
		sleep 1
	done
	echo "drill-ci: backend not ready" >&2
	return 1
}

echo "drill-ci: starting the stack ($project)"
"${compose[@]}" up -d --wait --wait-timeout 240
"$here/pgbackrest.sh" stanza-create
"$here/pgbackrest.sh" check
wait_ready

endpoint_id=$(api -X POST "$api_base/v1/endpoints" -d '{"url":"https://8.8.8.8/drill"}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
api -X PUT "$api_base/v1/endpoints/$endpoint_id/subscriptions/drill.created" >/dev/null

echo "drill-ci: batch 1 ($events events)"
seed_batch b1
wait_for_count deliveries "$events"
"$here/pgbackrest.sh" backup full
# pgBackRest compares a recovery target with the backup's stop time in whole seconds and needs the
# target strictly later: wait out the second the backup stopped in.
sleep 2
manifest "$work/m1.json"
t1=$(psql_db -c "SELECT to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS.US') || '+00'")
echo "drill-ci: T1 = $t1"
sleep 1

echo "drill-ci: batch 2 ($events events)"
seed_batch b2
wait_for_count deliveries $((events * 2))
psql_db -c 'SELECT pg_switch_wal()' >/dev/null
"$here/pgbackrest.sh" check
manifest "$work/m2.json"

echo "drill-ci: logical dump"
"$here/pg-dump.sh" --plaintext-local-only --out-dir "$work/dumps"
dump=$(ls "$work"/dumps/hookrelay-*.dump)
base=${dump%.dump}
keycloak_options=()
if [ -n "$keycloak_image" ]; then
	keycloak_options=(--keycloak-dump "$(ls "$work"/dumps/keycloak-*.dump)" --expect-keycloak-realm)
fi

echo "drill-ci: dump drill with application readiness"
dump_status=0
"$here/restore-drill.sh" --image "$pg_image" --dump "$dump" --lower "$base.manifest.json" --upper "$base.manifest-after.json" \
	--exact-tables events,deliveries --app-check "$app_image" --report "$report_dir/drill-report-dump.json" --max-rto 600 \
	"${keycloak_options[@]+"${keycloak_options[@]}"}" || dump_status=$?

echo "drill-ci: point-in-time drill to T1"
pitr_status=0
export HOOKRELAY_PGBACKREST_REPO_TYPE=posix
"$here/restore-drill.sh" --image "$pg_image" --pitr "$t1" --secrets-dir "$secrets" --repo-volume "${project}_repo" \
	--lower "$work/m1.json" --upper "$work/m2.json" --exact-tables events,deliveries \
	--report "$report_dir/drill-report-pitr.json" --max-rto 600 \
	${keycloak_image:+--expect-keycloak-realm} || pitr_status=$?

# The newest backup plus every archived segment, as on an idle host: nothing writes to the hookrelay
# database once the backend is stopped, so the restore must equal M3 exactly. The drill-only secrets
# directory holds just the cipher passphrase (a posix repository has no token), as
# docs/operations/backup-restore.md prescribes for the Azure drill; with --app-check the drill gives
# the restored application role a throwaway password instead of a copy of the real one.
echo "drill-ci: latest drill (newest backup and all archived WAL)"
"${compose[@]}" stop backend >/dev/null
psql_db -c 'SELECT pg_switch_wal()' >/dev/null
"$here/pgbackrest.sh" check
manifest "$work/m3.json"
drill_secrets="$work/drill-secrets"
mkdir -m 0700 "$drill_secrets"
cp "$secrets/pgbackrest-repo1-cipher-pass" "$drill_secrets/"
latest_status=0
"$here/restore-drill.sh" --image "$pg_image" --latest --secrets-dir "$drill_secrets" --repo-volume "${project}_repo" \
	--expected "$work/m3.json" --app-check "$app_image" --report "$report_dir/drill-report-latest.json" --max-rto 600 \
	${keycloak_image:+--expect-keycloak-realm} || latest_status=$?

# The real restore of the deployment's own volume to a named restore point, taken under load.
echo "drill-ci: real restore to a named restore point (restore-host.sh)"
"${compose[@]}" start backend >/dev/null
wait_ready
seed_batch b3
wait_for_count deliveries $((events * 3))
restore_point=drill-rp-$project
seed_batch b4 &
load=$!
"$here/restore-point.sh" --name "$restore_point" --manifest "$work/m4.json"
wait "$load"
seed_batch b5
wait_for_count deliveries $((events * 5))
manifest "$work/m5.json"
# The deployment's settings that restore-host.sh reads: this machine's name and the secrets directory.
printf 'HOOKRELAY_HOST_NAME=%s\nHOOKRELAY_SECRETS_DIR=%s\n' "$(uname -n)" "$secrets" >"$work/restore.env"
chmod 0600 "$work/restore.env"
real_status=0
HOOKRELAY_DEPLOY_LOCK=$work/deploy.lock HOOKRELAY_JOBS_LOCK=$work/jobs.lock "$here/restore-host.sh" --env-file "$work/restore.env" \
	--target-name "$restore_point" --expected "$work/m4.json" --stop-services --start-with compose \
	--confirm-host "$(uname -n)" --report "$report_dir/restore-report-name.json" --ready-timeout 300 || real_status=$?
# A failed restore is reported by the summary below, so nothing here may end the script first.
wait_ready || true
table_count events >"$work/events-after-restore" 2>/dev/null || echo -1 >"$work/events-after-restore"
kept=$(docker volume ls -q --filter label=com.hookrelay.restore.role=kept --filter "label=com.hookrelay.restore.of=${project}_pgdata")
kept_pg_version=''
if [ -n "$kept" ]; then
	kept_pg_version=$(docker run --rm --network none -v "$kept:/var/lib/postgresql:ro" --entrypoint cat "$pg_image" \
		/var/lib/postgresql/18/docker/PG_VERSION 2>/dev/null || true)
fi

python3 - "$report_dir" "$events" "$dump_status" "$pitr_status" "$latest_status" "${keycloak_image:+1}" "$real_status" \
	"$work/m4.json" "$work/m5.json" "$(cat "$work/events-after-restore")" "$kept" "$kept_pg_version" <<'PY'
import json, sys
directory, events = sys.argv[1], int(sys.argv[2])
dump_status, pitr_status, latest_status = int(sys.argv[3]), int(sys.argv[4]), int(sys.argv[5])
with_keycloak = sys.argv[6] == '1'
real_status, m4, m5 = int(sys.argv[7]), json.load(open(sys.argv[8])), json.load(open(sys.argv[9]))
events_after, kept, kept_pg_version = int(sys.argv[10]), sys.argv[11], sys.argv[12].strip()
problems = []
for name, expected_events in (('dump', 2 * events), ('pitr', events), ('latest', 2 * events)):
    report = json.load(open(f'{directory}/drill-report-{name}.json'))
    counts = report['counts']
    print(f"drill-ci: {name}: status={report['status']} rto_seconds={report['rto_seconds']} "
          f"events={counts.get('events')} deliveries={counts.get('deliveries')} flyway={report['flyway_version']} "
          f"readiness={report['app_readiness_http_status']} keycloak_realm_rows={report.get('keycloak_realm_rows')}")
    if with_keycloak and report.get('keycloak_realm_rows') != 1:
        problems.append(f'{name} drill did not restore realm hookrelay (rows {report.get("keycloak_realm_rows")})')
    if report['status'] != 'PASS':
        problems.append(f'{name} drill status {report["status"]}: {report["problems"]}')
    if counts.get('events') != expected_events or counts.get('deliveries') != expected_events:
        problems.append(f'{name} drill restored events={counts.get("events")} deliveries={counts.get("deliveries")}, expected {expected_events}')
    if report['rto_seconds'] > 600:
        problems.append(f'{name} drill rto_seconds {report["rto_seconds"]} > 600')
    if name in ('dump', 'latest') and report['app_readiness_http_status'] != 200:
        problems.append(f'{name} drill: application readiness is not 200')
if dump_status or pitr_status or latest_status:
    problems.append(f'restore-drill exit statuses: dump {dump_status}, pitr {pitr_status}, latest {latest_status}')
try:
    real = json.load(open(f'{directory}/restore-report-name.json'))
except OSError:
    real = {'status': 'MISSING', 'problems': ['restore-host.sh wrote no report'], 'counts': {}}
real = {'rto_seconds': None, 'backup_label': None, 'app_readiness_http_status': None, 'flyway_validated': False,
        'repository_verified': False, 'backup_manifest_sha256': None, 'kept_volume': None, **real}
point_events, final_events = m4['tables']['events'], m5['tables']['events']
print(f"drill-ci: real restore: status={real['status']} rto_seconds={real['rto_seconds']} backup={real['backup_label']} "
      f"events={real['counts'].get('events')} (restore point {point_events}, before the restore {final_events}, "
      f"after the start {events_after}) readiness={real['app_readiness_http_status']} flyway_validated={real['flyway_validated']} "
      f"kept={real['kept_volume']} keycloak_realm_rows={real.get('keycloak_realm_rows')}")
if real_status != 0 or real['status'] != 'PASS':
    problems.append(f'real restore exit status {real_status}, status {real["status"]}: {real["problems"]}')
if real['counts'] != m4['tables'] or events_after != point_events:
    problems.append(f'real restore: counts differ from the restore point manifest (events {real["counts"].get("events")}, '
                    f'after the start {events_after}, expected {point_events})')
if not events * 3 <= point_events < final_events or final_events != events * 5:
    problems.append(f'real restore: the restore point holds {point_events} events of {final_events}; it must lie between batch 3 and batch 5')
if real['app_readiness_http_status'] != 200 or not real['flyway_validated'] or not real['repository_verified']:
    problems.append('real restore: readiness, Flyway validation or the repository verification missing from the report')
if not real['backup_manifest_sha256'] or not real['kept_volume'] or real['kept_volume'] != kept or kept_pg_version != '18':
    problems.append(f'real restore: the original data directory is not kept intact (kept {kept!r}, PG_VERSION {kept_pg_version!r})')
if with_keycloak and real.get('keycloak_realm_rows') != 1:
    problems.append(f'real restore did not restore realm hookrelay (rows {real.get("keycloak_realm_rows")})')
if (real['rto_seconds'] or 0) > 600:
    problems.append(f'real restore rto_seconds {real["rto_seconds"]} > 600')
for problem in problems:
    print('drill-ci: FAIL: ' + problem, file=sys.stderr)
sys.exit(1 if problems else 0)
PY
echo "drill-ci: PASS"
