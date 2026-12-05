#!/usr/bin/env bash
# CI and local end-to-end backup drill on real containers (remediation step R8.5; nightly workflow).
#
#   drill-ci.sh --app-image <backend image> --postgres-image <hookrelay-postgres image> [--report-dir DIR] [--events N]
#
# Disposable Compose project: the custom PostgreSQL image with a posix pgBackRest repository (always
# encrypted), RabbitMQ and the backend (fan-out on, dispatcher off, so deliveries stay in the
# database). Sequence: seed batch 1 (N events through POST /v1/events to a subscribed endpoint) ->
# pgBackRest full backup -> manifest M1 and T1 = the database clock -> seed batch 2 -> switch and
# archive WAL -> manifest M2 -> pg-dump.sh (plaintext, local only) -> restore-drill.sh --dump with
# --app-check (expects batch 1 + 2 and application readiness 200) -> restore-drill.sh --pitr T1
# (expects batch 1 only). Both reports must say PASS with rto_seconds <= 600. Reports go to
# --report-dir (default ./drill-reports); they hold counts only. Everything is removed on exit.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)

app_image='' pg_image='' report_dir=./drill-reports events=40
while [ $# -gt 0 ]; do
	case $1 in
	--app-image) app_image=${2:?}; shift 2 ;;
	--postgres-image) pg_image=${2:?}; shift 2 ;;
	--report-dir) report_dir=${2:?}; shift 2 ;;
	--events) events=${2:?}; shift 2 ;;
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
for file in postgres-superuser-password spring.datasource.password spring.rabbitmq.password; do
	secret >"$secrets/$file"
done
python3 -c 'import secrets; print(secrets.token_urlsafe(48))' >"$secrets/pgbackrest-repo1-cipher-pass"
chmod 0600 "$secrets"/*
pg_secrets="$work/postgres-secrets"
mkdir -m 0755 "$pg_secrets"
for file in postgres-superuser-password spring.datasource.password pgbackrest-repo1-cipher-pass; do
	cp "$secrets/$file" "$pg_secrets/$file"
	chmod 0444 "$pg_secrets/$file"
done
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

compose=(docker compose -f "$work/compose.yml")
export HOOKRELAY_COMPOSE="${compose[*]}"
teardown() {
	local status=$?
	if [ $status -ne 0 ]; then
		"$here/pgbackrest.sh" info 2>&1 | cut -c1-200 >&2 || true
		"${compose[@]}" logs --tail 25 postgres 2>&1 | cut -c1-240 >&2 || true
	fi
	"${compose[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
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

echo "drill-ci: starting the stack ($project)"
"${compose[@]}" up -d --wait --wait-timeout 240
"$here/pgbackrest.sh" stanza-create
"$here/pgbackrest.sh" check
api_base="http://$("${compose[@]}" port backend 8080)"
management="http://$("${compose[@]}" port backend 9090)"
for _ in $(seq 1 90); do
	[ "$(curl --silent -o /dev/null -w '%{http_code}' "$management/actuator/health/readiness" || true)" = 200 ] && break
	sleep 1
done
[ "$(curl --silent -o /dev/null -w '%{http_code}' "$management/actuator/health/readiness")" = 200 ] || { echo "drill-ci: backend not ready" >&2; exit 1; }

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

echo "drill-ci: dump drill with application readiness"
dump_status=0
"$here/restore-drill.sh" --image "$pg_image" --dump "$dump" --lower "$base.manifest.json" --upper "$base.manifest-after.json" \
	--exact-tables events,deliveries --app-check "$app_image" --report "$report_dir/drill-report-dump.json" --max-rto 600 || dump_status=$?

echo "drill-ci: point-in-time drill to T1"
pitr_status=0
export HOOKRELAY_PGBACKREST_REPO_TYPE=posix
"$here/restore-drill.sh" --image "$pg_image" --pitr "$t1" --secrets-dir "$secrets" --repo-volume "${project}_repo" \
	--lower "$work/m1.json" --upper "$work/m2.json" --exact-tables events,deliveries \
	--report "$report_dir/drill-report-pitr.json" --max-rto 600 || pitr_status=$?

python3 - "$report_dir" "$events" "$dump_status" "$pitr_status" <<'PY'
import json, sys
directory, events, dump_status, pitr_status = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
problems = []
for name, expected_events in (('dump', 2 * events), ('pitr', events)):
    report = json.load(open(f'{directory}/drill-report-{name}.json'))
    counts = report['counts']
    print(f"drill-ci: {name}: status={report['status']} rto_seconds={report['rto_seconds']} "
          f"events={counts.get('events')} deliveries={counts.get('deliveries')} flyway={report['flyway_version']} "
          f"readiness={report['app_readiness_http_status']}")
    if report['status'] != 'PASS':
        problems.append(f'{name} drill status {report["status"]}: {report["problems"]}')
    if counts.get('events') != expected_events or counts.get('deliveries') != expected_events:
        problems.append(f'{name} drill restored events={counts.get("events")} deliveries={counts.get("deliveries")}, expected {expected_events}')
    if report['rto_seconds'] > 600:
        problems.append(f'{name} drill rto_seconds {report["rto_seconds"]} > 600')
    if name == 'dump' and report['app_readiness_http_status'] != 200:
        problems.append('dump drill: application readiness is not 200')
if dump_status or pitr_status:
    problems.append(f'restore-drill exit statuses: dump {dump_status}, pitr {pitr_status}')
for problem in problems:
    print('drill-ci: FAIL: ' + problem, file=sys.stderr)
sys.exit(1 if problems else 0)
PY
echo "drill-ci: PASS"
