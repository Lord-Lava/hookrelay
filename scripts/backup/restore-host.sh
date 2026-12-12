#!/usr/bin/env bash
# Real restore of the deployment's PostgreSQL from pgBackRest into a FRESH volume (remediation steps
# R8.5 and R8.6; procedure: docs/runbooks/restore-from-backup.md, contract:
# docs/operations/backup-restore.md, "Real restore on the host"). Unlike restore-drill.sh, which always
# restores into a throwaway volume and removes it, this replaces the database of the deployment.
#
#   restore-host.sh (--latest | --target-time '<UTC timestamp>' | --target-name NAME) [--set LABEL]
#                   [--target-timeline N]
#                   [--expected MANIFEST | --lower MANIFEST --upper MANIFEST [--exact-tables a,b]]
#                   [--confirm-host HOST] [--stop-services] [--no-start] [--start-with deploy|compose]
#                   [--env-file FILE] [--secrets-dir DIR] [--report FILE]
#                   [--recovery-timeout SECONDS] [--ready-timeout SECONDS]
#   (--option=value and --option value are equivalent)
#
# Targets, exactly one: --latest (pgBackRest --type=default: the newest backup plus every archived WAL
# segment, promoted at the end of the archive), --target-time '2026-12-12 10:15:00+00' (--type=time,
# a UTC timestamp with its +00, Z or UTC suffix), --target-name NAME (--type=name, a restore point
# that scripts/backup/restore-point.sh created). The time and name targets end with
# --target-action=promote. --set picks the backup to start from (default: pgBackRest's choice, the
# newest backup, or for a time target the newest one before it); a named restore point must lie after
# the end of that backup. --target-timeline (a number, current or latest) passes pgBackRest's option:
# recovery follows the newest timeline by default, so returning to a point of the timeline before an
# earlier restore needs the old timeline's number (`pgbackrest.sh info`, docs/operations/backup-restore.md).
#
# Guards. Nothing changes, and the script exits 3, unless all of these hold:
#   1. the environment file (--env-file, else HOOKRELAY_ENV_FILE, else deploy/.env.prod) is a regular
#      file owned by the caller (root on the host) and not writable by group or others, and its
#      HOOKRELAY_HOST_NAME equals this machine's name (uname -n; its first label also counts);
#   2. the operator confirms the host: --confirm-host HOST equal to HOOKRELAY_HOST_NAME, or, without
#      it and with a terminal on standard input, the exact phrase "restore <HOOKRELAY_HOST_NAME>"
#      typed at the prompt that follows the printed plan; without either the script refuses;
#   3. Caddy, the dashboard (frontend), the backend and Keycloak are stopped, or --stop-services is
#      given and the script stops them, in this order: caddy (no new client reaches the API), frontend,
#      backend (the writer; it drains its in-flight work within its stop_grace_period), keycloak (it
#      uses the same cluster). RabbitMQ keeps running: its queued notifications matter to the outbox
#      reconciliation of the runbook. The script then stops postgres itself;
#   4. no deployment or unlock runs (the deployment lock) and no scheduled backup job runs (the jobs
#      lock); both are held until the script ends, and deploy.sh takes the deployment lock over;
#   5. the backup secrets are rendered (the host is unlocked: deploy/bin/unlock.sh, --render-only after
#      a boot), the repository answers and holds a backup, and the Docker data root has room for a
#      second copy of the database (the old volume is kept).
#
# What it does, in this order (one line "restore-host: ..." per step):
#   a. stops the services (guard 3), switches and archives the current WAL segment when postgres still
#      runs and answers (a --latest restore would lose that segment; a failure is a warning), stops
#      postgres;
#   b. restores into a new volume <volume>-restore-<UTC> with pgBackRest, in a container of the
#      deployment's PostgreSQL image on a dedicated non-internal network (archive-get fetches WAL from
#      the repository; never --network none) with archiving off;
#   c. starts that data directory in a second container on the same network with archiving off, waits
#      (--recovery-timeout, default 7200 s) until recovery has promoted it, runs manifest.sql and
#      verify-restore.sql, compares the counts with --expected (exact) or --lower/--upper
#      (compare-manifest.py), and shuts it down cleanly;
#   d. runs `pgbackrest verify` on the repository and records the SHA-256 of the restored backup's
#      backup.manifest as stored in the repository (encrypted; pgbackrest repo-get --raw);
#   e. only when every check passed: renames the old data directory into the new volume
#      <volume>-pre-restore-<UTC> (kept, never deleted by this script) and the restored one into the
#      deployment's volume. Both are rename(2) calls inside the Docker data root, in a short-lived
#      container that mounts <DockerRootDir>/volumes: no copy, no extra space, no data deleted. A
#      deployment volume that is absent (lost) is created with Compose's labels, and one that is
#      empty is filled; neither leaves a volume to keep. A failure before this step leaves the
#      deployment's volume untouched;
#   f. starts postgres under the deployment's project with WAL archiving on, sets the application's and
#      the superuser's passwords from the mounted secret files (a restored cluster has the passwords of
#      its backup), then `pgbackrest.sh check` and `pgbackrest.sh backup full` (the restore opened a new
#      timeline; this backup is its first recoverable point);
#   g. unless --no-start: starts the stack (deploy/bin/deploy.sh, or `compose up --wait` with
#      --start-with compose for a disposable project such as the CI drill's) and waits, at most
#      --ready-timeout seconds (default 600), until the backend's readiness answers 200 and its log
#      since the start shows Flyway's "Successfully validated".
#
# Outputs: the report (--report, default ./restore-report-<UTC>.json; the keys of restore-drill.sh's
# drill-report.json where they mean the same): status PASS, FAIL or REFUSED, mode (latest, time or
# name), recovery_target (latest, the timestamp or the name), set, backup_label, backup_manifest_sha256, repository_verified, volume, kept_volume, started_at,
# restored_at, finished_at, rto_seconds (from the first stop to readiness, or to the full backup with
# --no-start), flyway_version, counts (row counts per table, never contents), comparison,
# keycloak_realm_rows, app_readiness_http_status, flyway_validated, started, problems. On failure the
# tail of the failing step's log is printed to standard error, and a line says which volume holds what.
#
# Exit status: 0 PASS; 1 FAIL (a step failed; see the report and the state line); 2 usage error;
# 3 refused by a guard (nothing was stopped or changed).
#
# Secrets (ADR-025). The only secret files read are the two pgBackRest files of --secrets-dir (default
# HOOKRELAY_SECRETS_DIR of the environment file, rendered into tmpfs by deploy/bin/unlock.sh): they are
# copied into a 0700 work directory next to that directory (the same tmpfs), mounted read-only into the
# restore containers and deleted on every exit. The passwords of step f are read by psql inside the
# postgres container from its mounted secret files, with statement logging off. Nothing is stored
# elsewhere, no secret is printed, and tracing is off.
#
# Environment (tests and the CI drill): HOOKRELAY_COMPOSE replaces the Compose command (default: env -i
# PATH HOME docker compose --env-file <env file> -f deploy/compose.prod.yml, plus compose.smtp.yml
# with KEYCLOAK_SMTP_ENABLED=true); HOOKRELAY_DEPLOY_LOCK (default /run/lock/hookrelay-deploy.lock)
# and HOOKRELAY_JOBS_LOCK (default /run/hookrelay/state/jobs.lock) name the two locks.
set -euo pipefail
set +o xtrace
umask 077
ulimit -c 0

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
deploy_dir=$repo/deploy

usage() {
	echo "restore-host: $*" >&2
	echo "usage: restore-host.sh (--latest | --target-time '<UTC timestamp>' | --target-name NAME) [--set LABEL] [--target-timeline N] [--expected MANIFEST | --lower MANIFEST --upper MANIFEST [--exact-tables a,b]] [--confirm-host HOST] [--stop-services] [--no-start] [--start-with deploy|compose] [--env-file FILE] [--secrets-dir DIR] [--report FILE] [--recovery-timeout SECONDS] [--ready-timeout SECONDS]" >&2
	exit 2
}
refuse() {
	echo "restore-host: REFUSED: $*" >&2
	echo "restore-host: nothing was stopped or changed" >&2
	exit 3
}
say() { echo "restore-host: $*"; }

mode='' target='' targets=0 backup_set='' timeline='' expected='' lower='' upper='' exact_tables='' stop_services=false start=true
start_with=deploy confirm_host='' env_file=${HOOKRELAY_ENV_FILE:-$deploy_dir/.env.prod} secrets_dir=''
stamp=$(date -u +%Y%m%dT%H%M%SZ)
report=./restore-report-$stamp.json recovery_timeout=7200 ready_timeout=600
while [ $# -gt 0 ]; do
	case $1 in
	--*=*) set -- "${1%%=*}" "${1#*=}" "${@:2}"; continue ;;
	esac
	case $1 in
	--latest) mode='latest'; target='latest'; targets=$((targets + 1)); shift; continue ;;
	--stop-services) stop_services=true; shift; continue ;;
	--no-start) start=false; shift; continue ;;
	--target-time | --target-name | --set | --target-timeline | --expected | --lower | --upper | --exact-tables | --confirm-host | --start-with | \
		--env-file | --secrets-dir | --report | --recovery-timeout | --ready-timeout)
		[ $# -ge 2 ] || usage "$1 needs a value" ;;
	*) usage "unknown argument $1" ;;
	esac
	value=$2
	case $1 in
	--target-time) mode='time'; target=$value; targets=$((targets + 1)) ;;
	--target-name) mode='name'; target=$value; targets=$((targets + 1)) ;;
	--set) backup_set=$value ;;
	--target-timeline) timeline=$value ;;
	--expected) expected=$value ;;
	--lower) lower=$value ;;
	--upper) upper=$value ;;
	--exact-tables) exact_tables=$value ;;
	--confirm-host) confirm_host=$value ;;
	--start-with) start_with=$value ;;
	--env-file) env_file=$value ;;
	--secrets-dir) secrets_dir=$value ;;
	--report) report=$value ;;
	--recovery-timeout) recovery_timeout=$value ;;
	--ready-timeout) ready_timeout=$value ;;
	esac
	shift 2
done

# ==================== USAGE ====================
[ "$targets" = 1 ] || usage "give exactly one of --latest, --target-time and --target-name"
case $mode in
time)
	[[ $target =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}\ [0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,6})?(\+00|Z|\ UTC)$ ]] ||
		usage "--target-time needs a UTC timestamp with its zone, for example '2026-12-12 10:15:00+00'" ;;
name)
	[[ $target =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,62}$ ]] ||
		usage "--target-name needs a restore point name: 1 to 63 of [A-Za-z0-9._-], a letter or digit first" ;;
esac
[ -z "$backup_set" ] || [[ $backup_set =~ ^[0-9]{8}-[0-9]{6}F(_[0-9]{8}-[0-9]{6}[DI])?$ ]] ||
	usage "--set must be a pgBackRest backup label such as 20261212-013000F or 20261212-013000F_20261213-013000D"
[ -z "$timeline" ] || [[ $timeline =~ ^([1-9][0-9]{0,7}|current|latest)$ ]] ||
	usage "--target-timeline must be a timeline number, current or latest"
if [ -n "$expected" ] && { [ -n "$lower" ] || [ -n "$upper" ]; }; then usage "give --expected or --lower and --upper, not both"; fi
if { [ -n "$lower" ] || [ -n "$upper" ]; } && { [ -z "$lower" ] || [ -z "$upper" ]; }; then usage "--lower and --upper go together"; fi
[ -z "$exact_tables" ] || [ -n "$lower" ] || usage "--exact-tables belongs to --lower and --upper"
for file in "$expected" "$lower" "$upper"; do
	[ -z "$file" ] || [ -r "$file" ] || usage "cannot read $file"
done
case $start_with in deploy | compose) ;; *) usage "--start-with must be deploy or compose" ;; esac
[[ $recovery_timeout =~ ^[1-9][0-9]*$ ]] || usage "--recovery-timeout must be a positive number of seconds"
[[ $ready_timeout =~ ^[1-9][0-9]*$ ]] || usage "--ready-timeout must be a positive number of seconds"
case $mode in
latest) restore_type=default ;;
*) restore_type=$mode ;;
esac
target_label=$mode${target:+ $target}
[ "$mode" != latest ] || target_label=latest
target_label=$target_label${timeline:+ on timeline $timeline}${backup_set:+ from backup $backup_set}

# ==================== GUARDS (nothing changes before the confirmation) ====================
[ -z "${DOCKER_HOST:-}${DOCKER_CONTEXT:-}" ] ||
	refuse "unset DOCKER_HOST and DOCKER_CONTEXT: the restore checks and changes this host's Docker"
if stat -c '%u' / >/dev/null 2>&1; then
	owner_mode() { stat -c '%u %a' "$1"; }
else
	owner_mode() { stat -f '%u %Lp' "$1"; }
fi
{ [ -f "$env_file" ] && [ ! -L "$env_file" ]; } || refuse "$env_file is missing or a symbolic link (give --env-file)"
read -r owner env_mode < <(owner_mode "$env_file")
[ "$owner" = "$(id -u)" ] || refuse "run as the owner of $env_file (root on the host: sudo)"
[ $((8#$env_mode & 8#022)) -eq 0 ] || refuse "$env_file is writable by group or others"
setting() { sed -n -E "s/^$1=(.*)$/\1/p" "$env_file" | tail -n 1; }
host_name=$(setting HOOKRELAY_HOST_NAME)
[[ $host_name =~ ^[A-Za-z0-9][A-Za-z0-9.-]{0,62}$ ]] ||
	refuse "HOOKRELAY_HOST_NAME in $env_file is missing or not a host name: set it to this host's name (uname -n)"
node=$(uname -n)
[ "$host_name" = "$node" ] || [ "$host_name" = "${node%%.*}" ] ||
	refuse "this machine is '$node', but $env_file is configured for host '$host_name'"
phrase="restore $host_name"
if [ -n "$confirm_host" ]; then
	[ "$confirm_host" = "$host_name" ] || refuse "--confirm-host '$confirm_host' is not this host, '$host_name'"
elif [ ! -t 0 ]; then
	refuse "confirm the host: give --confirm-host $host_name, or run on a terminal and type '$phrase' at the prompt"
fi
[ -n "$secrets_dir" ] || secrets_dir=$(setting HOOKRELAY_SECRETS_DIR)
[[ $secrets_dir == /?* ]] || refuse "the secrets directory '$secrets_dir' is not an absolute path (HOOKRELAY_SECRETS_DIR or --secrets-dir)"
secrets_dir=${secrets_dir%/}
[ -s "$secrets_dir/pgbackrest-repo1-cipher-pass" ] ||
	refuse "$secrets_dir has no pgbackrest-repo1-cipher-pass: the host is locked (render with deploy/bin/unlock.sh --render-only, docs/runbooks/host-unlock.md) or the directory is wrong"

if [ -n "${HOOKRELAY_COMPOSE:-}" ]; then
	compose_string=$HOOKRELAY_COMPOSE
else
	compose_string="env -i PATH=$PATH HOME=${HOME:-/root} docker compose --env-file $env_file -f $deploy_dir/compose.prod.yml"
	[ "$(setting KEYCLOAK_SMTP_ENABLED)" != true ] || compose_string="$compose_string -f $deploy_dir/compose.smtp.yml"
fi
read -r -a compose <<<"$compose_string"

# The deployment as Compose resolves it: the postgres service's data volume, image, repository
# settings and secret-file environment, the services present and the project name.
config=$("${compose[@]}" config --format json 2>/dev/null) || refuse "docker compose cannot resolve the deployment's configuration (run deploy/bin/deploy.sh --check)"
while IFS='=' read -r key value; do
	case $key in
	project) project=$value ;;
	volume) data_volume=$value ;;
	image) image=$value ;;
	repo_volume) repo_volume=$value ;;
	superuser) superuser=$value ;;
	database) database=$value ;;
	app_role) app_role=$value ;;
	services) services=$value ;;
	repo_env) repo_env_line=$value ;;
	esac
done < <(python3 - "$config" <<'PY'
import json, sys
config = json.loads(sys.argv[1])
services = config.get('services', {})
postgres = services.get('postgres')
if not postgres:
    sys.exit('no postgres service')
volumes = config.get('volumes') or {}
def volume_name(target):
    for mount in postgres.get('volumes') or []:
        if mount.get('type') == 'volume' and mount.get('target') == target:
            key = mount.get('source')
            return (volumes.get(key) or {}).get('name') or f"{config['name']}_{key}"
    return ''
environment = postgres.get('environment') or {}
print('project=' + config['name'])
print('volume=' + volume_name('/var/lib/postgresql'))
print('repo_volume=' + volume_name('/var/lib/pgbackrest'))
print('image=' + postgres['image'])
print('superuser=' + (environment.get('POSTGRES_USER') or 'postgres'))
print('database=' + (environment.get('POSTGRES_DB') or 'hookrelay'))
print('app_role=' + (environment.get('HOOKRELAY_DB_APP_ROLE') or 'hookrelay'))
print('services=' + ' '.join(name for name in ('caddy', 'frontend', 'backend', 'keycloak') if name in services))
print('repo_env=' + ' '.join(f'{name}={environment[name]}' for name in (
    'HOOKRELAY_PGBACKREST_REPO_TYPE', 'HOOKRELAY_PGBACKREST_REPO_PATH', 'HOOKRELAY_PGBACKREST_AZURE_ACCOUNT',
    'HOOKRELAY_PGBACKREST_AZURE_CONTAINER') if environment.get(name)))
PY
)
[ -n "${data_volume:-}" ] || refuse "the postgres service mounts no named volume at /var/lib/postgresql"
[[ $data_volume =~ ^[A-Za-z0-9][A-Za-z0-9_.-]{0,180}$ ]] || refuse "unexpected volume name '$data_volume'"
read -r -a front_services <<<"$services"
repo_env=()
repo_type=azure
for assignment in $repo_env_line; do
	repo_env+=(-e "$assignment")
	[[ $assignment != HOOKRELAY_PGBACKREST_REPO_TYPE=* ]] || repo_type=${assignment#*=}
done
if [ "$repo_type" = azure ]; then
	[ -s "$secrets_dir/pgbackrest-repo1-azure-key" ] || refuse "$secrets_dir has no pgbackrest-repo1-azure-key"
fi
repo_mount=()
[ -z "$repo_volume" ] || repo_mount=(-v "$repo_volume:/var/lib/pgbackrest:ro")

# One restore, no deployment or unlock, and no scheduled job at a time (flock(2) through python3, as
# unlock.sh does; the shell keeps the descriptors open, and deploy.sh takes descriptor 9 over).
deploy_lock=${HOOKRELAY_DEPLOY_LOCK:-/run/lock/hookrelay-deploy.lock}
jobs_lock=${HOOKRELAY_JOBS_LOCK:-/run/hookrelay/state/jobs.lock}
exec 9>>"$deploy_lock" || refuse "cannot open the deployment lock $deploy_lock"
python3 -c 'import fcntl; fcntl.flock(9, fcntl.LOCK_EX | fcntl.LOCK_NB)' 2>/dev/null ||
	refuse "a deployment, an unlock or another restore is running ($deploy_lock is held); wait until it ends"
[ -d "$(dirname "$jobs_lock")" ] || install -d -m 0755 "$(dirname "$jobs_lock")"
exec 8>>"$jobs_lock" || refuse "cannot open the jobs lock $jobs_lock"
python3 -c 'import fcntl; fcntl.flock(8, fcntl.LOCK_EX | fcntl.LOCK_NB)' 2>/dev/null ||
	refuse "a scheduled backup job is running ($jobs_lock is held: deploy/bin/host-state.py status); wait until it ends"

running=$("${compose[@]}" ps --status running --services 2>/dev/null) || refuse "docker compose cannot list the running services"
running_front=()
for service in ${front_services[@]+"${front_services[@]}"}; do
	if grep -qx "$service" <<<"$running"; then running_front+=("$service"); fi
done
if [ ${#running_front[@]} -gt 0 ] && ! $stop_services; then
	refuse "running: ${running_front[*]}. Stop them first (docker compose ... stop ${front_services[*]}) or give --stop-services"
fi

docker_root=$(docker info --format '{{.DockerRootDir}}' 2>/dev/null) || refuse "docker info failed"
[[ $docker_root == /?* ]] || refuse "unexpected Docker data root '$docker_root'"
# A volume of the local driver without options lives in <DockerRootDir>/volumes/<name>/_data; the swap
# of step e renames those directories and refuses any other layout.
check_volume_layout() {
	local layout
	layout=$(docker volume inspect --format '{{.Driver}} {{len .Options}} {{.Mountpoint}}' "$1" 2>/dev/null) || return 1
	[ "$layout" = "local 0 $docker_root/volumes/$1/_data" ]
}
data_volume_exists=false
if docker volume inspect "$data_volume" >/dev/null 2>&1; then
	data_volume_exists=true
	check_volume_layout "$data_volume" ||
		refuse "volume $data_volume is not a plain local volume in $docker_root/volumes; this script cannot keep it by renaming"
fi
kept_volume=$data_volume-pre-restore-$stamp
scratch_volume=$data_volume-restore-$stamp
$data_volume_exists || kept_volume=''

# ==================== PRE-FLIGHT (scratch resources only) ====================
name=hrrestore-$(date +%s)$$
work=$(mktemp -d "$(dirname "$secrets_dir")/.restore.XXXXXXXX") || refuse "cannot create the work directory next to $secrets_dir"
secrets_mount=$work/secrets
mkdir -m 0755 "$secrets_mount"
problems=()
state=preflight
finished=''
last_log=''
started_at='' restored_at='' started_epoch='' backup_label='' manifest_sha='' repository_verified=false
flyway_version='' keycloak_realm_rows='' app_readiness='' flyway_validated=false stack_started=false comparison=none
actual_json=$work/actual.json

problem() { problems+=("$*"); echo "restore-host: PROBLEM: $*" >&2; }
# shellcheck disable=SC2317,SC2329 # run from the EXIT trap
show_log() { # the tail of a step's log, lines cut, to standard error
	[ -n "$1" ] && [ -s "$1" ] || return 0
	echo "restore-host: last lines of $(basename "$1"):" >&2
	tail -n "${2:-25}" "$1" | cut -c1-300 | sed 's/^/  | /' >&2
}

write_report() {
	local status=$1 finished_at rto=''
	finished_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)
	[ -z "$started_epoch" ] || rto=$(($(date +%s) - started_epoch))
	python3 - "$report" "$status" "$mode" "$target" "$backup_set" "$backup_label" "$manifest_sha" "$repository_verified" \
		"$data_volume" "$kept_volume" "$started_at" "$restored_at" "$finished_at" "$rto" "$flyway_version" "$actual_json" \
		"$comparison" "$keycloak_realm_rows" "$app_readiness" "$flyway_validated" "$stack_started" "$state" \
		"${problems[@]+"${problems[@]}"}" <<'PY'
import json, os, sys
(report, status, kind, target, backup_set, label, sha, verified, volume, kept, started_at, restored_at, finished_at,
 rto, flyway, actual, comparison, realm_rows, readiness, validated, started, state, *problems) = sys.argv[1:]
counts = {}
if os.path.exists(actual):
    try:
        counts = json.load(open(actual))['tables']
    except (ValueError, KeyError):
        pass
document = {'status': status, 'mode': kind, 'recovery_target': target or None, 'set': backup_set or None,
            'backup_label': label or None, 'backup_manifest_sha256': sha or None, 'repository_verified': verified == 'true',
            'volume': volume, 'kept_volume': kept or None, 'started_at': started_at or None,
            'restored_at': restored_at or None, 'finished_at': finished_at, 'rto_seconds': int(rto) if rto else None,
            'flyway_version': flyway or None, 'counts': counts, 'comparison': comparison,
            'keycloak_realm_rows': int(realm_rows) if realm_rows else None,
            'app_readiness_http_status': int(readiness) if readiness.isdigit() else None,
            'flyway_validated': validated == 'true', 'started': started == 'true', 'state': state, 'problems': problems}
with open(report, 'w', encoding='utf-8') as handle:
    json.dump(document, handle, indent=2, sort_keys=True)
    handle.write('\n')
PY
}

# What the volumes hold after a failure, so the operator knows where the data is.
# shellcheck disable=SC2317,SC2329 # run from the EXIT trap
state_line() {
	case $state in
	preflight) echo "restore-host: nothing was stopped or changed" >&2 ;;
	stopped | restored)
		echo "restore-host: the deployment's volume $data_volume is UNTOUCHED; the stopped services stay stopped. Fix the cause and run restore-host.sh again, or start the old database again with deploy/bin/deploy.sh" >&2 ;;
	swapping)
		echo "restore-host: the volume swap did not finish: inspect $docker_root/volumes/{$data_volume,$scratch_volume${kept_volume:+,$kept_volume}}/_data before anything starts (the restored data directory is in one of the first two, the original${kept_volume:+ in $kept_volume or} in $data_volume); escalate to the maintainer" >&2 ;;
	swapped)
		echo "restore-host: $data_volume holds the RESTORED database${kept_volume:+ and $kept_volume the original one}; the backend is not started. Fix the cause, finish what failed (postgres up with archiving on, the passwords, scripts/backup/pgbackrest.sh check and backup full: docs/runbooks/restore-from-backup.md, step 3), then deploy/bin/deploy.sh" >&2 ;;
	started)
		echo "restore-host: $data_volume holds the RESTORED database${kept_volume:+ and $kept_volume the original one}; the start did not reach readiness: docs/runbooks/backend-down.md" >&2 ;;
	esac
}

# shellcheck disable=SC2317,SC2329 # run from the EXIT trap
teardown() {
	docker rm -f "$name-pgbackrest" "$name-verify" "$name-space" "$name-empty" "$name-swap" >/dev/null 2>&1 || true
	case $state in
	preflight | stopped | restored) docker volume rm -f "$scratch_volume" >/dev/null 2>&1 || true ;;
	esac
	docker network rm "$name" >/dev/null 2>&1 || true
	rm -rf "$work"
}
# shellcheck disable=SC2317,SC2329 # run from the EXIT trap
on_exit() {
	local status=$? verdict=FAIL
	trap '' HUP INT TERM
	if [ -z "$finished" ]; then
		[ ${#problems[@]} -gt 0 ] || problems+=("the restore script stopped unexpectedly (exit status $status)")
		show_log "$last_log" || true
		# Before the first stop a failure is a refusal (guard 5): nothing changed.
		if [ "$state" = preflight ]; then verdict=REFUSED; status=3; else status=1; fi
		write_report "$verdict" || true
		echo "restore-host: $verdict ($target_label); report $report" >&2
		state_line
	fi
	teardown
	exit "$status"
}
trap on_exit EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

fail() { problem "$*"; exit 1; }

# The two pgBackRest files only, with Compose's secret modes for the uid-999 container (0755
# directory, 0444 files) inside the 0700 work directory; deleted with it.
copied=(pgbackrest-repo1-cipher-pass)
[ "$repo_type" != azure ] || copied+=(pgbackrest-repo1-azure-key)
for file in "${copied[@]}"; do
	cp "$secrets_dir/$file" "$secrets_mount/$file"
	chmod 0444 "$secrets_mount/$file"
done
# shellcheck disable=SC2054 # the commas belong to the tmpfs options
tmpfs=(--tmpfs /run/pgbackrest:uid=999,gid=999,mode=0700,size=16m --tmpfs /run/postgresql:uid=999,gid=999,size=1m
	--tmpfs /tmp:rw,nosuid,nodev,noexec,size=64m)
# A dedicated, non-internal network: archive-get and the repository need it; nothing else joins it.
docker network create "$name" >/dev/null

# in_pgbackrest LOG SCRIPT [DOCKER OPTION...] -- [ARGUMENT...]: SCRIPT runs in bash in a container of
# the deployment's PostgreSQL image after render-pgbackrest.sh wrote the configuration to its tmpfs.
in_pgbackrest() {
	local log=$1 script=$2 options=()
	shift 2
	while [ "$1" != -- ]; do options+=("$1"); shift; done
	shift
	last_log=$log
	docker run --rm --name "$name-pgbackrest" --network "$name" --user 999:999 --read-only --cap-drop ALL \
		--security-opt no-new-privileges:true "${tmpfs[@]}" -v "$secrets_mount:/run/secrets:ro" \
		${repo_mount[@]+"${repo_mount[@]}"} ${repo_env[@]+"${repo_env[@]}"} ${options[@]+"${options[@]}"} \
		--entrypoint bash "$image" -c "render-pgbackrest.sh && { $script; }" pgbackrest "$@" >"$log" 2>&1
}
pgbackrest_command='exec pgbackrest --stanza=hookrelay "$@"'

say "pre-flight: repository of $project ($repo_type), image $image"
in_pgbackrest "$work/info.log" "$pgbackrest_command" -- --output=json info ||
	fail "pgbackrest info failed: the repository cannot be read (credentials, network or stanza)"
backup_facts=$(python3 - "$work/info.log" "$backup_set" <<'PY'
import json, sys
path, wanted = sys.argv[1], sys.argv[2]
text = open(path).read()
try:
    stanza = json.loads(text[text.index('['):])[0]
except (ValueError, IndexError):
    sys.exit('pgbackrest info printed no stanza')
backups = stanza.get('backup') or []
if not backups:
    sys.exit('the repository holds no backup of stanza hookrelay')
chosen = [backup for backup in backups if backup['label'] == wanted] if wanted else backups[-1:]
if not chosen:
    sys.exit(f'backup {wanted} is not in the repository')
print(len(backups), backups[-1]['label'], chosen[0]['label'], chosen[0]['info']['size'])
PY
) || fail "pgbackrest info: $(tail -n 1 <<<"$backup_facts" 2>/dev/null || true)"
read -r backup_count newest_label chosen_label database_bytes <<<"$backup_facts"
last_log=''
# shellcheck disable=SC2016 # expanded by the container's bash, from its positional arguments
mover_script='set -euo pipefail
fail() { echo "volume swap: $*" >&2; exit 1; }
cd /volumes
case $1 in
space) df -P -B1 . | awk "NR == 2 { print \$4 }" ;;
empty)
	[ -d "$2/_data" ] || fail "$2/_data is not a directory"
	if [ -z "$(ls -A "$2/_data")" ]; then echo empty; else echo data; fi ;;
swap)
	data=$2 scratch=$3 kept=$4 device=$(stat -c %d .)
	paths=("$data/_data" "$scratch/_data")
	[ "$kept" = - ] || paths+=("$kept/_data")
	for path in "${paths[@]}"; do
		[ -d "$path" ] || fail "$path is not a directory"
		[ "$(stat -c %d "$path")" = "$device" ] || fail "$path is on another file system; a rename would copy"
	done
	[ -n "$(ls -A "$scratch/_data")" ] || fail "the restored volume $scratch is empty"
	if [ "$kept" = - ]; then
		[ -z "$(ls -A "$data/_data")" ] || fail "$data holds data, but no volume was given to keep it"
	else
		[ -z "$(ls -A "$kept/_data")" ] || fail "the volume $kept is not empty"
		mv -T -- "$data/_data" "$kept/_data"
	fi
	mv -T -- "$scratch/_data" "$data/_data"
	mkdir -m 0755 -- "$scratch/_data"
	sync
	echo swapped ;;
*) fail "unknown mode $1" ;;
esac'
in_docker_root() { # mode [argument...]: the mover above, as root, with only <DockerRootDir>/volumes mounted
	docker run --rm --name "$name-$1" --user 0:0 --network none --read-only --cap-drop ALL --cap-add DAC_OVERRIDE \
		--cap-add FOWNER --security-opt no-new-privileges:true -v "$docker_root/volumes:/volumes" \
		--entrypoint bash "$image" -c "$mover_script" mover "$@"
}
available=$(in_docker_root space) || fail "cannot read the free space of $docker_root"
# An empty deployment volume (for example recreated by `compose create` after a loss) has nothing to keep.
if $data_volume_exists; then
	contents=$(in_docker_root empty "$data_volume") || fail "cannot inspect the volume $data_volume"
	[ "$contents" != empty ] || kept_volume=''
fi
needed=$((database_bytes + database_bytes / 10 + 1073741824))
if ! [[ $available =~ ^[0-9]+$ ]] || [ "$available" -lt "$needed" ]; then
	fail "the Docker data root has ${available:-?} bytes free; the restore needs about $needed (the backup's $database_bytes bytes plus 10 % and 1 GiB) while $data_volume is kept: docs/runbooks/disk-full.md"
fi

if [ -n "$backup_set" ]; then
	from="backup set $backup_set"
elif [ "$mode" = time ]; then
	from="the newest backup before the target (pgBackRest's choice)"
else
	from="the newest backup, $chosen_label"
fi
stopping="postgres"
[ ${#running_front[@]} -eq 0 ] || stopping="${running_front[*]} (in this order), then postgres"
if [ -n "$kept_volume" ]; then
	keeping="keep the current data directory in the new volume $kept_volume"
elif $data_volume_exists; then
	keeping="fill $data_volume (it is empty; nothing to keep)"
else
	keeping="create $data_volume (it does not exist; nothing to keep)"
fi
say "plan: restore $target_label from $from (backups in the repository: $backup_count, the newest $newest_label)"
say "plan: stop $stopping; restore into the new volume $scratch_volume and verify it; then $keeping and make $data_volume the restored one"
if $start; then
	say "plan: start postgres with archiving on, pgbackrest check and a full backup, then the stack ($start_with) until readiness 200"
else
	say "plan: start postgres with archiving on, pgbackrest check and a full backup; the rest stays stopped (--no-start)"
fi
if [ -z "$confirm_host" ]; then
	read -r -p "restore-host: type '$phrase' to continue: " answer || answer=''
	[ "$answer" = "$phrase" ] || fail "the confirmation is not the exact phrase '$phrase'"
fi

# ==================== STOP ====================
started_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)
started_epoch=$(date +%s)
state=stopped
for service in ${running_front[@]+"${running_front[@]}"}; do
	say "stopping $service"
	"${compose[@]}" stop "$service" >/dev/null 2>&1 || fail "docker compose stop $service failed"
done
if grep -qx postgres <<<"$running"; then
	# The newest WAL into the repository first: --latest ends where the archive ends.
	if "${compose[@]}" exec -T postgres psql --no-psqlrc -U "$superuser" -d "$database" -At -c 'SELECT pg_switch_wal()' >/dev/null 2>&1 &&
		HOOKRELAY_COMPOSE=$compose_string "$here/pgbackrest.sh" check >"$work/precheck.log" 2>&1; then
		say "current WAL segment switched and archived"
	else
		echo "restore-host: WARNING: could not switch and archive the current WAL segment; what the archive does not hold is not restored" >&2
	fi
fi
say "stopping postgres"
"${compose[@]}" stop postgres >/dev/null 2>&1 || fail "docker compose stop postgres failed"
in_use=$(docker ps --filter "volume=$data_volume" --format '{{.Names}}')
[ -z "$in_use" ] || fail "volume $data_volume is still mounted by a running container: $in_use"

# ==================== RESTORE INTO A FRESH VOLUME ====================
docker volume create --label com.hookrelay.restore.role=scratch --label "com.hookrelay.restore.of=$data_volume" \
	"$scratch_volume" >/dev/null
check_volume_layout "$scratch_volume" || fail "the new volume $scratch_volume is not a plain local volume in $docker_root/volumes"
restore_options=(--log-level-console=info restore "--type=$restore_type")
[ "$mode" = latest ] || restore_options+=("--target=$target" --target-action=promote)
[ -z "$backup_set" ] || restore_options+=("--set=$backup_set")
[ -z "$timeline" ] || restore_options+=("--target-timeline=$timeline")
say "restoring ($target_label) into $scratch_volume"
in_pgbackrest "$work/restore.log" "$pgbackrest_command" -v "$scratch_volume:/var/lib/postgresql" -- "${restore_options[@]}" ||
	fail "pgbackrest restore failed"
backup_label=$(sed -n -E 's/.*restore backup set ([0-9]{8}-[0-9]{6}F(_[0-9]{8}-[0-9]{6}[DI])?).*/\1/p' "$work/restore.log" | tail -n 1)
[ -n "$backup_label" ] || fail "pgbackrest restore did not name the backup set it restored"
say "restored backup set $backup_label"

# ==================== VERIFY THE RESTORED CLUSTER (archiving off) ====================
last_log=$work/verify-server.log
docker run -d --name "$name-verify" --network "$name" --user 999:999 --read-only --cap-drop ALL --security-opt no-new-privileges:true \
	"${tmpfs[@]}" -v "$scratch_volume:/var/lib/postgresql" -v "$secrets_mount:/run/secrets:ro" ${repo_mount[@]+"${repo_mount[@]}"} \
	${repo_env[@]+"${repo_env[@]}"} -e HOOKRELAY_ARCHIVE=off -e "POSTGRES_DB=$database" -e "POSTGRES_USER=$superuser" \
	"$image" postgres -c log_parameter_max_length=0 -c log_parameter_max_length_on_error=0 >/dev/null
psql_verify() { docker exec -i "$name-verify" psql --no-psqlrc -h 127.0.0.1 -U "$superuser" -d "$database" -At -v ON_ERROR_STOP=1 "$@"; }
say "recovering (at most $recovery_timeout s)"
deadline=$((SECONDS + recovery_timeout))
until [ "$(psql_verify -c 'SELECT NOT pg_is_in_recovery()' 2>/dev/null || true)" = t ]; do
	if [ "$(docker inspect -f '{{.State.Running}}' "$name-verify" 2>/dev/null)" != true ]; then
		docker logs --tail 25 "$name-verify" >"$last_log" 2>&1 || true
		fail "the restored server stopped during recovery (a named or time target that the archive does not reach ends like this)"
	fi
	if [ $SECONDS -ge $deadline ]; then
		docker logs --tail 25 "$name-verify" >"$last_log" 2>&1 || true
		fail "recovery did not finish within $recovery_timeout s"
	fi
	sleep 2
done
restored_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)
say "recovery finished; the restored server is promoted"
last_log=''
psql_verify -f - <"$here/manifest.sql" >"$actual_json" || fail "manifest.sql failed on the restored database"
checks=$(psql_verify -f - <"$here/verify-restore.sql") || fail "verify-restore.sql failed on the restored database"
python3 - "$checks" <<'PY' || problem "verify-restore.sql: the restored database is in recovery or has failed migrations"
import json, sys
checks = json.loads(sys.argv[1])
print('restore-host: in-progress deliveries %s, in-flight outbox rows %s (recovered by lease expiry once the backend runs)'
      % (checks['in_progress_deliveries'], checks['in_flight_outbox_rows']))
sys.exit(1 if checks['in_recovery'] or checks['failed_migrations'] != 0 else 0)
PY
flyway_version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["flyway"]["version"] or "")' "$actual_json")
if [ "$(psql_verify -c "SELECT count(*) FROM pg_database WHERE datname = 'keycloak'")" = 1 ] &&
	[ "$(docker exec -i "$name-verify" psql --no-psqlrc -h 127.0.0.1 -U "$superuser" -d keycloak -At -c "SELECT to_regclass('public.realm') IS NOT NULL")" = t ]; then
	keycloak_realm_rows=$(docker exec -i "$name-verify" psql --no-psqlrc -h 127.0.0.1 -U "$superuser" -d keycloak -At -v ON_ERROR_STOP=1 \
		-c "SELECT count(*) FROM realm WHERE name = 'hookrelay'") || problem "cannot count realm hookrelay in database keycloak"
fi
say "restored: flyway version ${flyway_version:-none}, keycloak realm rows ${keycloak_realm_rows:-none}, $(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tables"]; print(len(t), "tables,", t.get("events", "no"), "events")' "$actual_json")"
if [ -n "$expected" ]; then
	comparison=exact
	python3 "$here/compare-manifest.py" --expected "$expected" --actual "$actual_json" || problem "the restored counts differ from $expected"
elif [ -n "$lower" ]; then
	comparison=range
	python3 "$here/compare-manifest.py" --lower "$lower" --upper "$upper" --exact-tables "$exact_tables" --actual "$actual_json" ||
		problem "the restored counts are outside $lower .. $upper"
fi
docker stop -t 120 "$name-verify" >/dev/null
[ "$(docker inspect -f '{{.State.ExitCode}}' "$name-verify")" = 0 ] || {
	docker logs --tail 25 "$name-verify" >"$work/verify-server.log" 2>&1 || true
	last_log=$work/verify-server.log
	fail "the restored server did not shut down cleanly"
}
docker rm "$name-verify" >/dev/null
state=restored

# ==================== THE REPOSITORY ====================
say "pgbackrest verify (repository checksums of backups and WAL)"
in_pgbackrest "$work/verify.log" "$pgbackrest_command" -- --log-level-console=info verify || fail "pgbackrest verify found errors"
repository_verified=true
# shellcheck disable=SC2016 # "$1" is the container's positional argument
in_pgbackrest "$work/manifest-sha.log" 'set -o pipefail; pgbackrest --stanza=hookrelay repo-get --raw "$1" | sha256sum' -- \
	"backup/hookrelay/$backup_label/backup.manifest" || fail "cannot read the backup.manifest of $backup_label"
manifest_sha=$(sed -n -E 's/^([0-9a-f]{64})  -$/\1/p' "$work/manifest-sha.log" | tail -n 1)
# The SHA-256 of no input at all would mean that repo-get printed nothing.
if [ -z "$manifest_sha" ] || [ "$manifest_sha" = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855 ]; then
	fail "no SHA-256 of the backup.manifest of $backup_label"
fi
say "backup.manifest of $backup_label (as stored, encrypted): sha256 $manifest_sha"
last_log=''
[ ${#problems[@]} -eq 0 ] || fail "the restored database did not pass its checks; nothing was swapped"

# ==================== SWAP: KEEP THE OLD DATA DIRECTORY, INSTALL THE RESTORED ONE ====================
if [ -n "$kept_volume" ]; then
	docker volume create --label com.hookrelay.restore.role=kept --label "com.hookrelay.restore.of=$data_volume" \
		--label "com.hookrelay.restore.at=$stamp" "$kept_volume" >/dev/null
	check_volume_layout "$kept_volume" || fail "the new volume $kept_volume is not a plain local volume in $docker_root/volumes"
elif ! $data_volume_exists; then
	# A lost volume: create it as Compose would, so that Compose adopts it without a warning.
	docker volume create --label "com.docker.compose.project=$project" \
		--label "com.docker.compose.volume=${data_volume#"${project}"_}" "$data_volume" >/dev/null
	check_volume_layout "$data_volume" || fail "the new volume $data_volume is not a plain local volume in $docker_root/volumes"
fi
say "swapping: ${kept_volume:+$data_volume -> $kept_volume, }$scratch_volume -> $data_volume (renames, no copy)"
state=swapping
last_log=$work/swap.log
in_docker_root swap "$data_volume" "$scratch_volume" "${kept_volume:--}" >"$last_log" 2>&1 || fail "the volume swap failed"
last_log=
state=swapped
docker volume rm "$scratch_volume" >/dev/null 2>&1 || echo "restore-host: WARNING: could not remove the emptied volume $scratch_volume" >&2
say "swapped${kept_volume:+; the original data directory is kept in $kept_volume}"

# ==================== POSTGRES UNDER THE DEPLOYMENT, ARCHIVING ON ====================
last_log=$work/postgres.log
say "starting postgres (archiving on)"
"${compose[@]}" up --detach --wait --wait-timeout 300 --no-deps postgres >"$last_log" 2>&1 || {
	"${compose[@]}" logs --no-color --tail 25 postgres >>"$last_log" 2>&1 || true
	fail "postgres did not become healthy on the restored data directory"
}
for file in spring.datasource.password postgres-superuser-password; do
	"${compose[@]}" exec -T postgres test -s "/run/secrets/$file" || fail "postgres has no mounted $file"
done
# The restored cluster has the passwords of its backup; the secret files are current. psql reads them
# (no command line or environment holds a value) and the session turns statement logging off first.
"${compose[@]}" exec -T postgres psql --no-psqlrc -U "$superuser" -d "$database" -v ON_ERROR_STOP=1 \
	--set app_role="$app_role" --set superuser="$superuser" --set app_file=/run/secrets/spring.datasource.password \
	--set superuser_file=/run/secrets/postgres-superuser-password >/dev/null 2>"$last_log" <<'SQL' ||
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
SET log_min_duration_statement = -1;
\set app_password `cat :'app_file'`
ALTER ROLE :"app_role" WITH PASSWORD :'app_password';
\unset app_password
\set superuser_password `cat :'superuser_file'`
ALTER ROLE :"superuser" WITH PASSWORD :'superuser_password';
\unset superuser_password
SQL
	fail "cannot set the passwords of roles $app_role and $superuser from the secret files"
say "passwords of roles $app_role and $superuser set from the current secret files"
last_log=$work/backup.log
HOOKRELAY_COMPOSE=$compose_string "$here/pgbackrest.sh" check >"$last_log" 2>&1 || fail "pgbackrest.sh check failed on the restored cluster"
say "pgbackrest check passed; taking a full backup (the first recoverable point of the new timeline)"
HOOKRELAY_COMPOSE=$compose_string "$here/pgbackrest.sh" backup full >>"$last_log" 2>&1 || fail "pgbackrest.sh backup full failed"
say "full backup taken"
last_log=''

# ==================== START AND WAIT ====================
finish() {
	finished=1
	write_report PASS
	say "PASS ($target_label): backup set $backup_label, rto_seconds=$(($(date +%s) - started_epoch)), report $report"
	if [ -n "$kept_volume" ]; then
		say "the original data directory is kept in volume $kept_volume; remove it only after the maintainer confirms the restore"
	fi
	exit 0
}
if ! $start; then
	say "postgres runs on the restored database; the rest stays stopped (--no-start). Next: the runbook's outbox reconciliation, then deploy/bin/deploy.sh"
	finish
fi
state=started
since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
last_log=$work/start.log
if [ "$start_with" = deploy ]; then
	say "starting the stack with deploy/bin/deploy.sh"
	HOOKRELAY_ENV_FILE=$env_file "$deploy_dir/bin/deploy.sh" 2>&1 | tee "$last_log" || fail "deploy.sh failed"
else
	say "starting the stack with docker compose up --wait"
	"${compose[@]}" up --detach --wait --wait-timeout 300 >"$last_log" 2>&1 || fail "docker compose up did not reach a healthy stack"
fi
stack_started=true
probe='exec 3<>/dev/tcp/127.0.0.1/9090 && printf "GET /actuator/health/readiness HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3 && head -n 1 <&3 | cut -d" " -f2'
deadline=$((SECONDS + ready_timeout))
while :; do
	app_readiness=$("${compose[@]}" exec -T backend bash -c "$probe" 2>/dev/null | tr -d '\r' || true)
	backend_log=$("${compose[@]}" logs --no-color --since "$since" backend 2>/dev/null || true)
	if [ "$app_readiness" = 200 ] && grep -q 'Successfully validated' <<<"$backend_log"; then
		flyway_validated=true
		break
	fi
	if [ $SECONDS -ge $deadline ]; then
		"${compose[@]}" logs --no-color --tail 40 backend >"$last_log" 2>&1 || true
		fail "within $ready_timeout s the backend's readiness was '${app_readiness:-none}' and its log since $since had no Flyway 'Successfully validated'"
	fi
	sleep 3
done
head=$("${compose[@]}" exec -T postgres psql --no-psqlrc -U "$superuser" -d "$database" -At -c \
	"SELECT count(*) FILTER (WHERE NOT success) || ' ' || coalesce(max(version::int) FILTER (WHERE success), 0) FROM flyway_schema_history") ||
	fail "cannot read flyway_schema_history"
read -r failed_migrations flyway_head <<<"$head"
[ "$failed_migrations" = 0 ] || fail "flyway_schema_history holds $failed_migrations failed migrations"
say "backend ready (readiness 200), Flyway validated; schema version $flyway_head (restored: ${flyway_version:-none})"
last_log=''
finish
