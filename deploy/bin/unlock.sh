#!/usr/bin/env bash
# Unlocks the beta host after a boot (remediation step R8.4b, ADR-025; docs/runbooks/host-unlock.md).
# The rendered secrets live in tmpfs and the host's age identity on no disk of the VM, so after every
# boot the stack stays down until the operator runs, from the workstation that holds the identity:
#
#   ssh <host> 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < hookrelay-host.agekey
#   <password manager CLI printing the identity> | ssh <host> 'sudo /opt/hookrelay/deploy/bin/unlock.sh'
#
#   unlock.sh                       render, deploy (deploy/bin/deploy.sh), then run every overdue job
#   unlock.sh --recreate-backend    the same with deploy.sh --recreate-backend (likewise
#   unlock.sh --recreate-postgres   --recreate-postgres and --recreate-keycloak): after a store change
#   unlock.sh --recreate-keycloak   (docs/secrets.md, "Rendering")
#   unlock.sh --render-only         render only and print the next commands; for runbook steps that must
#                                   run between the render and the recreate (docs/runbooks/secret-compromise.md)
#   unlock.sh --defer-overdue       render and deploy (with or without a --recreate-* option), but start no
#                                   overdue job: the first deployment of a new host, before the backup
#                                   stanza and the job units exist (deploy/README.md, Provisioning order,
#                                   steps 5 and 9); the jobs stay overdue and run at their next timer,
#                                   the next unlock or host-state.py run-overdue
#   --store FILE                    the SOPS store (default /etc/hookrelay/hookrelay.prod.enc.yaml)
#
# What it does, in this order:
#   1. refuses a terminal on standard input (the identity is piped, never typed: a terminal echoes it);
#   2. requires the caller to own deploy/.env.prod (HOOKRELAY_ENV_FILE; root on the host) and reads
#      HOOKRELAY_SECRETS_DIR from it; deploy.sh and host-state.py get the same file (exported
#      HOOKRELAY_ENV_FILE), and deploy.sh records it for the scheduled jobs;
#   3. runs deploy/bin/check-secret-storage.py on HOOKRELAY_SECRETS_DIR (tmpfs only, no unencrypted
#      swap, no age identity on disk): nothing is read or created before it passes. Then it takes the
#      unlock lock (one unlock at a time) and deploy.sh's deployment lock
#      (/run/lock/hookrelay-deploy.lock, refused while a deployment runs, held until the render ended:
#      a render never replaces the files a starting container reads), removes the identity and render directories that an unlock
#      killed by SIGKILL or the OOM killer left next to it (.unlock.*, .render-secrets.*), creates a
#      private directory (0700) there and checks that one as well;
#   4. copies standard input (at most 16 KiB) into a 0600 file in that directory and checks that it
#      holds a classic age identity (AGE-SECRET-KEY-1...; a post-quantum AGE-SECRET-KEY-PQ-1... is
#      refused with its own message), printing nothing of it;
#   5. runs deploy/bin/render-secrets.sh --provider sops with that file, then deletes the file and the
#      directory; a trap deletes them on every other exit as well, including a failure, an interrupt
#      and a closed SSH session (SIGHUP). Only SIGKILL or a power loss leaves it, in memory, until
#      the next unlock (step 3) or boot;
#   6. releases the unlock lock once render-only finishes or once the transient unit
#      hookrelay-unlock-deploy.service has been queued (or before spawning the phase locally), and
#      runs deploy/bin/unlock-deploy.sh detached from the SSH session (systemd-run; this session
#      follows its journal and waits for it; without systemd it runs in this session):
#      deploy/bin/deploy.sh, which takes the deployment lock and records the unlock
#      (deploy/bin/host-state.py mark-unlocked), then
#   7. deploy/bin/host-state.py run-overdue: every scheduled job that is overdue by its own
#      success record runs once, through its unit (systemctl start hookrelay-job@<job>.service, one
#      after another, each waited for): journaled, and a closed SSH session does not stop the job in
#      progress; a job it did not reach yet runs at its next timer or the next unlock
#      (docs/operations/backup-restore.md, "Schedules").
# Running it on an unlocked host renders again (in place) and redeploys: safe to repeat.
#
# The identity never appears in a shell variable, on a command line, in an environment or on the
# terminal: it goes from standard input to the file with head, and render-secrets.sh hands sops only
# its path. Tracing is off and core dumps are disabled for this process and its children.
# Exit status: 0 unlocked; 1 refused or failed (nothing deployed unless the message says so);
# 2 usage error; 3 unlocked and deployed, but an overdue job failed (host-state.py status).
set -euo pipefail
set +o xtrace
umask 077
ulimit -c 0

deploy_dir=$(cd "$(dirname "$0")/.." && pwd -P)
env_file=${HOOKRELAY_ENV_FILE:-$deploy_dir/.env.prod}
store=/etc/hookrelay/hookrelay.prod.enc.yaml
deploy_lock=/run/lock/hookrelay-deploy.lock
systemd_dir=/run/systemd/system
phase_unit=hookrelay-unlock-deploy.service
deploy_option=
render_only=false
defer_overdue=false
identity_limit=16384

usage() {
	echo "usage: unlock.sh [--store FILE] [--render-only | [--defer-overdue] [--recreate-backend | --recreate-postgres | --recreate-keycloak]] < identity" >&2
	exit 2
}

fail() {
	echo "unlock: $*" >&2
	exit 1
}

note() {
	echo "unlock: $*"
}

while [ $# -gt 0 ]; do
	case "$1" in
	--store)
		if [ $# -lt 2 ] || [ -z "$2" ]; then usage; fi
		store=$2
		shift 2
		;;
	--render-only)
		{ [ -z "$deploy_option" ] && ! $defer_overdue; } || usage
		render_only=true
		shift
		;;
	--defer-overdue)
		{ ! $defer_overdue && ! $render_only; } || usage
		defer_overdue=true
		shift
		;;
	--recreate-backend | --recreate-postgres | --recreate-keycloak)
		{ [ -z "$deploy_option" ] && ! $render_only; } || usage
		deploy_option=$1
		shift
		;;
	*) usage ;;
	esac
done

[ ! -t 0 ] || fail "pipe the age identity on standard input (ssh <host> 'sudo .../unlock.sh' < identity); refusing to read it from a terminal, which would echo it"

# "<owner uid> <octal mode>" of a path itself (GNU or BSD stat).
if stat -c '%u' / >/dev/null 2>&1; then
	owner_mode() { stat -c '%u %a' "$1"; }
else
	owner_mode() { stat -f '%u %Lp' "$1"; }
fi

if [ ! -f "$env_file" ] || [ -L "$env_file" ]; then
	fail "$env_file is missing (deploy/README.md, Provisioning order)"
fi
read -r owner mode < <(owner_mode "$env_file")
[ "$owner" = "$(id -u)" ] || fail "run as the owner of $env_file (root on the host: sudo)"
[ $((8#$mode & 8#022)) -eq 0 ] || fail "$env_file is writable by group or others"
# deploy.sh and host-state.py run-overdue use the same file (deploy.sh records it for the jobs).
export HOOKRELAY_ENV_FILE=$env_file
secrets_dir=$(sed -n -E 's/^HOOKRELAY_SECRETS_DIR=(.*)$/\1/p' "$env_file" | tail -n 1)
[[ $secrets_dir == /?* ]] || fail "HOOKRELAY_SECRETS_DIR in $env_file is not an absolute directory"
secrets_dir=${secrets_dir%/}
parent=$(dirname "$secrets_dir")

identity_dir=
follower=
cleanup() {
	# A signal that arrives while this runs must not end the shell before the deletion: its trap's
	# exit would stop the EXIT trap here (seen with bash 3.2, after a failing render's fail).
	trap '' HUP INT TERM
	if [ -n "$identity_dir" ]; then
		rm -rf "$identity_dir"
	fi
	# The journal follower of the detached deployment ends with this session; the deployment does not.
	if [ -n "$follower" ]; then
		kill "$follower" 2>/dev/null || true
	fi
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

# --unlock: an I/O log of sudo's standard input has recorded the identity already, so it is refused.
python3 "$deploy_dir/bin/check-secret-storage.py" --path "$secrets_dir" --unlock ||
	fail "refusing to read the identity or render secrets (above); nothing was rendered"
[ -d "$parent" ] || install -d -m 0755 "$parent"
# One unlock at a time until the render ended. The lock is flock(2) on file descriptor 8, which this
# shell keeps open (python3 takes it, the shell holds it). Under it, remove what an unlock or a render
# killed by SIGKILL or the OOM killer left in tmpfs (its EXIT trap never ran): identity directories
# (.unlock.*) and render-secrets.sh's decrypted work directories (.render-secrets.*). No other
# unlock can be using them, and render-secrets.sh runs on the host only through this script.
exec 8>>"$parent/unlock.lock"
python3 -c 'import fcntl; fcntl.flock(8, fcntl.LOCK_EX | fcntl.LOCK_NB)' 2>/dev/null ||
	fail "another unlock.sh is running on this host; wait until it ends, then run it again"
# Then deploy.sh's lock (always after the unlock lock): no render while a deployment reads the files,
# and no deployment while this render replaces them. deploy.sh takes it over on file descriptor 9.
exec 9>>"$deploy_lock"
python3 -c 'import fcntl; fcntl.flock(9, fcntl.LOCK_EX | fcntl.LOCK_NB)' 2>/dev/null ||
	fail "a deployment is running ($deploy_lock is held); wait until it ends, then run unlock.sh again; nothing was read or written"
has_systemd=false
if [ -d "$systemd_dir" ] && command -v systemd-run >/dev/null 2>&1; then
	has_systemd=true
fi
check_phase_unit_idle() {
	local suffix=$1
	local state
	state=$(systemctl show --property=ActiveState --value "$phase_unit" 2>/dev/null || true)
	case "$state" in
	active | activating | deactivating | reloading)
		fail "the deployment of an earlier unlock is still running ($phase_unit: journalctl --unit $phase_unit); $suffix" ;;
	esac
}
if ! $render_only && $has_systemd; then
	check_phase_unit_idle "nothing was read or rendered; run unlock.sh again once it ended"
elif $render_only && $has_systemd; then
	if [ "$(systemctl show --property=ActiveState --value "$phase_unit" 2>/dev/null || true)" = activating ]; then
		fail "the deployment of an earlier unlock is starting ($phase_unit: journalctl --unit $phase_unit); nothing was read or rendered; run unlock.sh again"
	fi
fi
find "$parent" -mindepth 1 -maxdepth 1 \( -name '.unlock.*' -o -name '.render-secrets.*' \) -exec rm -rf -- {} + ||
	fail "cannot remove what an interrupted unlock left in $parent"
identity_dir=$(mktemp -d "$parent/.unlock.XXXXXXXX")
python3 "$deploy_dir/bin/check-secret-storage.py" --path "$identity_dir" >/dev/null ||
	fail "refusing to read the identity: its private directory is not on tmpfs (above)"

identity=$identity_dir/age.key
head -c $((identity_limit + 1)) >"$identity"
[ "$(wc -c <"$identity" | tr -d ' ')" -le "$identity_limit" ] || fail "standard input is longer than an age identity file"
# A post-quantum identity (age-keygen's default since age 1.4.0) gets its own message: unlock.sh
# accepts only a classic X25519 identity (docs/secrets.md, "Key type"). Nothing of it is printed.
! LC_ALL=C grep -q '^AGE-SECRET-KEY-PQ-1' "$identity" ||
	fail "standard input holds a post-quantum age identity (AGE-SECRET-KEY-PQ-1...), which unlock.sh does not accept: the maintainer creates a classic X25519 host identity off the host with age-keygen -pq=false and makes it the store's host recipient (docs/runbooks/host-unlock.md, Action 4); nothing was rendered"
LC_ALL=C grep -Eq '^AGE-SECRET-KEY-1[0-9A-Z]{58}$' "$identity" ||
	fail "standard input holds no age identity (a line AGE-SECRET-KEY-1...); nothing was rendered"
note "age identity read into a private tmpfs file; rendering $secrets_dir"

"$deploy_dir/bin/render-secrets.sh" --provider sops --source "$store" --target "$secrets_dir" --age-key "$identity" ||
	fail "render-secrets.sh refused or failed (above); $secrets_dir is unchanged"
rm -rf "$identity_dir"
identity_dir=
note "the identity file is deleted"

if $render_only; then
	exec 9>&-
	exec 8>&-
	note "rendered only. The containers keep the values they read at start; continue with the runbook step"
	note "that follows the render, then $deploy_dir/bin/deploy.sh [--recreate-backend | --recreate-postgres |"
	note "--recreate-keycloak] and, if the host was locked, $deploy_dir/bin/host-state.py run-overdue (it starts the overdue jobs' units)"
	exit 0
fi

# The second phase, deploy.sh and the overdue jobs (deploy/bin/unlock-deploy.sh), must not depend on
# this SSH session: a session that drops in the middle of `compose up` would leave some services
# recreated and others not. With systemd it runs as the transient unit hookrelay-unlock-deploy.service
# (systemd-run without --wait: the private bus of PID 1 suffices), its output in the journal, which
# this session follows; a closed session stops the following, not the deployment. The unit cannot
# inherit the deployment lock, so unlock.sh holds unlock.lock until systemd-run queues the unit and
# releases deploy_lock immediately before systemd-run so deploy.sh can acquire it inside the unit.
# Without systemd the unlock lock is released right before spawning the phase, which inherits file
# descriptor 9 as deploy.sh does from a direct call.
phase=("$deploy_dir/bin/unlock-deploy.sh")
if $defer_overdue; then phase+=(--defer-overdue); fi
if [ -n "$deploy_option" ]; then phase+=("$deploy_option"); fi
status=0
if $has_systemd; then
	check_phase_unit_idle "the secrets are rendered, the identity is deleted; run unlock.sh again once it ended"
	systemctl reset-failed "$phase_unit" >/dev/null 2>&1 || true
	started=$(date +%s)
	exec 9>&-
	systemd-run --unit="$phase_unit" --quiet --description="HookRelay unlock: deploy.sh and the overdue jobs" \
		--setenv=HOOKRELAY_ENV_FILE="$env_file" --property=UMask=0077 --property=LimitCORE=0 "${phase[@]}" ||
		fail "systemd-run could not start $phase_unit (above); the secrets are rendered, the identity is deleted; run unlock.sh again"
	exec 8>&-
	note "deploying in $phase_unit: a closed SSH session no longer stops it (journalctl --unit $phase_unit)"
	journalctl --unit "$phase_unit" --follow --output=cat --since "@$started" &
	follower=$!
	while :; do
		case "$(systemctl show --property=ActiveState --value "$phase_unit" 2>/dev/null || true)" in
		active | activating | deactivating | reloading) sleep 2 ;;
		*) break ;;
		esac
	done
	# A failed transient unit keeps its exit status until reset-failed; a successful one may be
	# unloaded at once, and then reads 0.
	status=$(systemctl show --property=ExecMainStatus --value "$phase_unit" 2>/dev/null || echo 1)
	[[ $status =~ ^[0-9]+$ ]] || status=1
	sleep 1 # let the follower print the last lines
	kill "$follower" 2>/dev/null || true
	wait "$follower" 2>/dev/null || true
	systemctl reset-failed "$phase_unit" >/dev/null 2>&1 || true
else
	note "no systemd: deploying in this session (a closed SSH session can stop it; run unlock.sh again then)"
	exec 8>&-
	"${phase[@]}" &
	phase_pid=$!
	exec 9>&- # the phase holds the lock now and releases it before the overdue jobs
	wait "$phase_pid" || status=$?
fi
case "$status" in
0) ;;
3)
	echo "unlock: the host is unlocked and deployed, but an overdue job did not succeed (above):" \
		"$deploy_dir/bin/host-state.py status, docs/runbooks/host-unlock.md" >&2
	exit 3
	;;
*) fail "deploy.sh failed (above); the secrets are rendered, the identity is deleted; fix the cause and run unlock.sh again" ;;
esac
if $defer_overdue; then
	note "deployed; overdue jobs deferred (--defer-overdue): once the backup stanza and the job units of"
	note "deploy/systemd exist, run $deploy_dir/bin/host-state.py run-overdue (deploy/README.md, Provisioning order, step 9)"
fi
note "unlocked"
