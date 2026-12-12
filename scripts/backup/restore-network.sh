# shellcheck shell=bash
# The network of repository restores (scripts/backup/restore-host.sh, scripts/backup/restore-drill.sh;
# sourced by both and by deploy/egress/verify-egress.sh). Recovery reads WAL from the repository
# (archive-get), so the network cannot be internal; its fixed bridge name and subnet let the host
# firewall filter it like PostgreSQL's backup network: chain from_restore of
# deploy/egress/hookrelay-egress.nft admits TCP 443 to the backup targets, name resolution and the
# containers of one restore among themselves, and nothing else (scripts/verify-compose-prod.py checks
# that the two files agree). One restore or drill at a time: a second one finds the network and fails.
#
#   create_restore_network   creates it; fails while it exists (a restore or drill runs, or a killed
#                            one left it: `docker network rm hookrelay-restore` once none runs)
#   remove_restore_network   removes it if this shell created it
# shellcheck disable=SC2034 # the names are read by the scripts that source this file
restore_network=hookrelay-restore
restore_bridge=hr-restore
restore_subnet=172.35.0.0/24
restore_network_created=''

create_restore_network() {
	if docker network inspect "$restore_network" >/dev/null 2>&1; then
		echo "$(basename "$0"): the network $restore_network exists: another restore or drill runs, or a killed one left it (docker network rm $restore_network once none runs)" >&2
		return 1
	fi
	docker network create --driver bridge --subnet "$restore_subnet" \
		--opt "com.docker.network.bridge.name=$restore_bridge" --label com.hookrelay.restore.network=true \
		"$restore_network" >/dev/null || return 1
	restore_network_created=1
}

remove_restore_network() {
	[ -n "$restore_network_created" ] || return 0
	docker network rm "$restore_network" >/dev/null 2>&1 || true
	restore_network_created=''
}
