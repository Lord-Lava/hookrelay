#!/usr/bin/env bash
# The second phase of deploy/bin/unlock.sh (remediation step R8.4b; PR #51 review, maintainer
# comment 5): deploy/bin/deploy.sh, then every overdue scheduled job (deploy/bin/host-state.py
# run-overdue). unlock.sh starts it, once the identity file is deleted, as the transient unit
# hookrelay-unlock-deploy.service, so a closed SSH session cannot stop a deployment halfway; its
# output is in the journal (journalctl --unit hookrelay-unlock-deploy.service). On a host without
# systemd unlock.sh runs it in its own session instead. It reads no secret and no identity; never
# run it by hand (deploy.sh and host-state.py are the commands for that).
#
#   unlock-deploy.sh [--defer-overdue] [--recreate-backend | --recreate-postgres | --recreate-keycloak]
#
# A file descriptor 9 inherited from unlock.sh (the deployment lock, without systemd) is handed to
# deploy.sh and closed before the overdue jobs, which may run for hours.
# Exit status: 0 deployed (the overdue jobs succeeded, or were deferred); 1 deploy.sh failed;
# 2 usage error; 3 deployed, but an overdue job did not succeed.
set -euo pipefail
set +o xtrace

deploy_dir=$(cd "$(dirname "$0")/.." && pwd -P)
deploy_option=
defer_overdue=false
usage() {
	echo "usage: unlock-deploy.sh [--defer-overdue] [--recreate-backend | --recreate-postgres | --recreate-keycloak]" >&2
	exit 2
}
while [ $# -gt 0 ]; do
	case "$1" in
	--defer-overdue)
		! $defer_overdue || usage
		defer_overdue=true
		;;
	--recreate-backend | --recreate-postgres | --recreate-keycloak)
		[ -z "$deploy_option" ] || usage
		deploy_option=$1
		;;
	*) usage ;;
	esac
	shift
done

"$deploy_dir/bin/deploy.sh" ${deploy_option:+"$deploy_option"} || exit 1
exec 9>&-
if $defer_overdue; then
	exit 0
fi
echo "unlock: deployed; running every overdue scheduled job"
python3 "$deploy_dir/bin/host-state.py" run-overdue || exit 3
