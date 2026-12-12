#!/usr/bin/env bash
# Loads the HookRelay host firewall (deploy/egress/hookrelay-egress.nft) with the host-specific set
# elements in one nftables transaction (remediation step R8.3, ADR-024). Run as root; the systemd
# unit hookrelay-egress.service runs it at boot and on reload.
#
#   load-egress-policy.sh                     prepare the kernel, check and apply the policy
#   load-egress-policy.sh --check             build and check only (nft -c), change nothing
#   load-egress-policy.sh --print             print the generated batch, change nothing
#   load-egress-policy.sh --verify-loaded     exit 0 only when the loaded table is this --policy file
#                                             (deploy/bin/deploy.sh and verify-egress.sh run it)
#   options: --config FILE (default /etc/hookrelay/egress.conf), --policy FILE,
#            --docker-daemon-config FILE (default /etc/docker/daemon.json): the Docker daemon
#            configuration whose "dns" override requires HOOKRELAY_DNS_RESOLVERS_V4; tests and CI
#            pass a file of their own so the machine's Docker configuration does not decide the result
#
# Version marker (PR #48 review, comment 4). The policy's table comment holds the placeholder
# "hookrelay-egress-policy sha256:@POLICY_SHA256@" exactly once; the batch carries the policy text
# with the placeholder replaced by the SHA-256 of the policy file, so the loaded table names the
# file it came from. --verify-loaded compares that comment with the file's current digest: a host
# whose loaded policy predates the checkout (new rules arrive with a release but apply only after
# `systemctl reload hookrelay-egress`) is refused before anything is deployed.
#
# The configuration file holds KEY=VALUE lines and is read, never sourced (egress.conf.example):
#   HOOKRELAY_SSH_ALLOW_V4    required unless _V6 is set: operator addresses or CIDRs for SSH
#   HOOKRELAY_SSH_ALLOW_V6    optional, IPv6 operator addresses or CIDRs
#   HOOKRELAY_DNS_RESOLVERS_V4  the DNS servers of a Docker "dns" override (daemon.json or a
#                             service's dns:), which Docker queries from the container's network
#                             namespace; only they may then receive DNS from the HookRelay networks.
#                             Without an override Docker's embedded resolver queries the host's own
#                             resolvers from the host's namespace, no container DNS leaves a bridge,
#                             and this stays empty. Required when daemon.json sets "dns".
#   HOOKRELAY_EDGE_SOURCES_V4 optional: the published IPv4 ranges of the WAF/CDN in front of the
#                             host; when set, only they may open connections to Caddy, on the
#                             forward and on the input path, and no IPv6 client may.
#   HOOKRELAY_ALERT_SMTP_PORT the port of the SMTP relay that sends alert email, 465 or 587 (ADR-040):
#                             Alertmanager (hr-alert-egress) may then open public addresses on that
#                             port only, like Keycloak on kc-egress; without it, nothing (the staging
#                             host's private receivers send nothing). deploy/bin/deploy.sh refuses
#                             alert email unless the loaded rule admits the environment file's port.
#   HOOKRELAY_ALERT_SMTP_V4   optional, with the port: the relay's static IPv4 addresses or CIDRs, for a
#                             provider that publishes them; Alertmanager may then open only those.
#   HOOKRELAY_ALERT_HEARTBEAT_EGRESS
#                             true or false/empty (ADR-040): true lets Alertmanager (hr-alert-egress)
#                             open TCP 443 on public addresses as well, for the dead man's switch's
#                             pings to Healthchecks.io; deploy/bin/deploy.sh requires it with alert
#                             email (the beta host and production). Without it, no HTTPS at all.
# Lists are separated by commas or spaces. Every failure exits non-zero before anything changes.
set -euo pipefail

config=/etc/hookrelay/egress.conf
docker_daemon_config=/etc/docker/daemon.json
policy="$(cd "$(dirname "$0")" && pwd)/hookrelay-egress.nft"
mode=apply
while [ $# -gt 0 ]; do
	case "$1" in
	--check) mode=check ;;
	--print) mode=print ;;
	--verify-loaded) mode=verify-loaded ;;
	--config) config=${2:?--config needs a file}; shift ;;
	--policy) policy=${2:?--policy needs a file}; shift ;;
	--docker-daemon-config) docker_daemon_config=${2:?--docker-daemon-config needs a file}; shift ;;
	*) echo "load-egress-policy: unknown argument: $1" >&2; exit 2 ;;
	esac
	shift
done

fail() {
	echo "load-egress-policy: $*" >&2
	exit 1
}

[ -r "$policy" ] || fail "policy file not readable: $policy"
placeholder='hookrelay-egress-policy sha256:@POLICY_SHA256@'
[ "$(grep -c -F "$placeholder" "$policy")" = 1 ] ||
	fail "$policy must hold the version marker \"$placeholder\" exactly once (the table's comment)"
digest=$(sha256sum "$policy" | cut -d ' ' -f 1)
[[ $digest =~ ^[0-9a-f]{64}$ ]] || fail "could not compute the SHA-256 of $policy"
marker="hookrelay-egress-policy sha256:$digest"

if [ "$mode" = verify-loaded ]; then
	listing=$(nft list table inet hookrelay_egress 2>/dev/null) ||
		fail "table inet hookrelay_egress is not loaded (systemctl status hookrelay-egress)"
	loaded=$(printf '%s\n' "$listing" | sed -n -E 's/^\tcomment "(hookrelay-egress-policy [^"]*)"$/\1/p' | head -n 1)
	[ "$loaded" = "$marker" ] ||
		fail "the loaded table inet hookrelay_egress is '${loaded:-a policy without a version marker}', not $policy ($marker): run 'systemctl reload hookrelay-egress' to load the checkout's policy (deploy/README.md, Upgrades)"
	echo "load-egress-policy: the loaded table inet hookrelay_egress is $policy ($marker)"
	exit 0
fi

[ -r "$config" ] || fail "configuration file not readable: $config (see egress.conf.example)"

# KEY=VALUE without shell evaluation; the last assignment of a key wins.
setting() {
	local value
	value=$(sed -n -E "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*\"?([^\"#]*)\"?[[:space:]]*(#.*)?$/\1/p" "$config" | tail -n 1)
	printf '%s' "$value" | tr ',' ' ' | xargs
}

ipv4_list() { # name, value: validates IPv4 addresses or CIDRs and prints them comma-separated
	local name=$1 item out=()
	for item in $2; do
		[[ $item =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}(/([0-9]|[12][0-9]|3[0-2]))?$ ]] ||
			fail "$name: not an IPv4 address or CIDR: $item"
		out+=("$item")
	done
	(IFS=,; printf '%s' "${out[*]:-}")
}

ipv6_list() {
	local name=$1 item out=()
	for item in $2; do
		[[ $item =~ ^[0-9A-Fa-f:]+(/([0-9]|[1-9][0-9]|1[01][0-9]|12[0-8]))?$ && $item == *:* ]] ||
			fail "$name: not an IPv6 address or CIDR: $item"
		out+=("$item")
	done
	(IFS=,; printf '%s' "${out[*]:-}")
}

ssh_v4=$(ipv4_list HOOKRELAY_SSH_ALLOW_V4 "$(setting HOOKRELAY_SSH_ALLOW_V4)")
ssh_v6=$(ipv6_list HOOKRELAY_SSH_ALLOW_V6 "$(setting HOOKRELAY_SSH_ALLOW_V6)")
[ -n "$ssh_v4$ssh_v6" ] || fail "HOOKRELAY_SSH_ALLOW_V4 or HOOKRELAY_SSH_ALLOW_V6 must name the operator addresses (the input chain drops SSH from everyone else)"
dns_v4=$(ipv4_list HOOKRELAY_DNS_RESOLVERS_V4 "$(setting HOOKRELAY_DNS_RESOLVERS_V4)")
if [ -z "$dns_v4" ] && [ -f "$docker_daemon_config" ] && grep -q '"dns"' "$docker_daemon_config"; then
	fail "$docker_daemon_config sets \"dns\": set HOOKRELAY_DNS_RESOLVERS_V4 to the same servers (containers query them from their own namespace)"
fi
edge_v4=$(ipv4_list HOOKRELAY_EDGE_SOURCES_V4 "$(setting HOOKRELAY_EDGE_SOURCES_V4)")
backup_v4=$(ipv4_list HOOKRELAY_BACKUP_EGRESS_V4 "$(setting HOOKRELAY_BACKUP_EGRESS_V4)")
alert_smtp_v4=$(ipv4_list HOOKRELAY_ALERT_SMTP_V4 "$(setting HOOKRELAY_ALERT_SMTP_V4)")
alert_smtp_port=$(setting HOOKRELAY_ALERT_SMTP_PORT)
if [ -n "$alert_smtp_port" ]; then
	[[ $alert_smtp_port =~ ^(465|587)$ ]] || fail "HOOKRELAY_ALERT_SMTP_PORT must be 465 or 587"
elif [ -n "$alert_smtp_v4" ]; then
	fail "HOOKRELAY_ALERT_SMTP_V4 needs HOOKRELAY_ALERT_SMTP_PORT (the alert email's SMTP relay port, 465 or 587)"
fi
alert_heartbeat=$(setting HOOKRELAY_ALERT_HEARTBEAT_EGRESS)
[[ $alert_heartbeat =~ ^(true|false)?$ ]] || fail "HOOKRELAY_ALERT_HEARTBEAT_EGRESS must be true or false"

workdir=$(mktemp -d)
trap 'rm -rf "$workdir"' EXIT
batch="$workdir/hookrelay-egress-load.nft"
{
	# The policy text itself (not an include), with its version marker filled in.
	sed "s/sha256:@POLICY_SHA256@/sha256:$digest/" "$policy"
	[ -z "$dns_v4" ] || printf 'add element inet hookrelay_egress dns_resolvers_v4 { %s }\n' "$dns_v4"
	[ -z "$ssh_v4" ] || printf 'add element inet hookrelay_egress ssh_allowed_v4 { %s }\n' "$ssh_v4"
	[ -z "$ssh_v6" ] || printf 'add element inet hookrelay_egress ssh_allowed_v6 { %s }\n' "$ssh_v6"
	if [ -n "$edge_v4" ]; then
		# Both paths into Caddy (forward and input chain) already jump to edge_admission.
		printf 'add element inet hookrelay_egress edge_sources_v4 { %s }\n' "$edge_v4"
		printf 'add rule inet hookrelay_egress edge_admission jump edge_sources_only\n'
	fi
	if [ -n "$backup_v4" ]; then
		printf 'add element inet hookrelay_egress backup_endpoints_v4 { %s }\n' "$backup_v4"
		printf 'add rule inet hookrelay_egress backup_targets jump backup_targets_only\n'
		printf 'add rule inet hookrelay_egress restore_targets jump restore_targets_only\n'
	fi
	if [ -n "$alert_smtp_v4" ]; then
		printf 'add element inet hookrelay_egress alert_smtp_v4 { %s }\n' "$alert_smtp_v4"
		printf 'add rule inet hookrelay_egress alert_smtp_targets ip daddr @alert_smtp_v4 tcp dport %s accept\n' "$alert_smtp_port"
	elif [ -n "$alert_smtp_port" ]; then
		# Public addresses only: from_alert_egress drops bogons and the platform before the jump.
		printf 'add rule inet hookrelay_egress alert_smtp_targets tcp dport %s accept\n' "$alert_smtp_port"
	fi
	if [ "$alert_heartbeat" = true ]; then
		# The dead man's switch: HTTPS to public addresses, the same drops before the jump.
		printf 'add rule inet hookrelay_egress alert_heartbeat_targets tcp dport 443 accept\n'
	fi
} >"$batch"

case "$mode" in
print)
	cat "$batch"
	exit 0
	;;
check)
	nft -c -f "$batch"
	echo "load-egress-policy: policy and host elements parse (nft -c); nothing was changed"
	exit 0
	;;
esac

[ "$(id -u)" -eq 0 ] || fail "run as root"
# Rules between two containers of one bridge (data, edge) need bridged IPv4 traffic to pass the
# IP netfilter hooks.
modprobe br_netfilter 2>/dev/null || [ -e /proc/sys/net/bridge/bridge-nf-call-iptables ] ||
	fail "br_netfilter is not available (rules between containers of one bridge would not apply)"
sysctl -q -w net.bridge.bridge-nf-call-iptables=1 net.bridge.bridge-nf-call-ip6tables=1 || true
[ "$(sysctl -n net.bridge.bridge-nf-call-iptables)" = 1 ] ||
	fail "net.bridge.bridge-nf-call-iptables could not be set to 1 (rules between containers of one bridge would not apply)"
nft -c -f "$batch"
nft -f "$batch"
echo "load-egress-policy: table inet hookrelay_egress loaded, $marker (DNS override servers: ${dns_v4:-none}; edge admission: ${edge_v4:-off}; backup targets: ${backup_v4:-public 443}; alert SMTP relay: ${alert_smtp_port:+${alert_smtp_v4:-public addresses} port $alert_smtp_port}${alert_smtp_port:-none}; dead man's switch HTTPS: ${alert_heartbeat:-false})"
