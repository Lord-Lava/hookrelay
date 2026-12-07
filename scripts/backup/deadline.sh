# shellcheck shell=bash
# Sourced by the backup job scripts (PR #51 review, maintainer comment 2). For a scheduled job,
# deploy/bin/host-state.py sets HOOKRELAY_JOB_DEADLINE, the Unix time at which the job's budget ends.
# Killing the `docker compose exec` client on the host does not stop the process inside the container
# (a timed-out pgBackRest would keep its stanza lock), so every in-container command of a job runs
# under `timeout -k 60 <seconds left>`: TERM at the deadline, KILL 60 seconds later. Without the
# variable (a run by hand) nothing changes.
#
#   set_deadline   sets the array `deadline` (empty without HOOKRELAY_JOB_DEADLINE); exits 1 when the
#                  deadline has passed and 2 when the variable is not a Unix time
# shellcheck disable=SC2034 # deadline is read by the scripts that source this file
set_deadline() {
	deadline=()
	[ -n "${HOOKRELAY_JOB_DEADLINE:-}" ] || return 0
	if ! [[ $HOOKRELAY_JOB_DEADLINE =~ ^[0-9]+$ ]]; then
		echo "$(basename "$0"): HOOKRELAY_JOB_DEADLINE must be a Unix time" >&2
		exit 2
	fi
	local left=$((HOOKRELAY_JOB_DEADLINE - $(date +%s)))
	if [ "$left" -le 0 ]; then
		echo "$(basename "$0"): the job's deadline has passed" >&2
		exit 1
	fi
	deadline=(timeout -k 60 "$left")
}
