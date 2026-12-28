#!/usr/bin/env bash
# Proves the HookRelay host firewall at runtime (remediation step R8.3, ADR-024). Run as root on the
# beta host after hookrelay-egress.service is active, at provisioning and in the R9.2 game day:
#
#   sudo deploy/egress/verify-egress.sh [--project hookrelay-prod]
#
# The loaded table must carry this checkout's policy digest (load-egress-policy.sh --verify-loaded).
# A throwaway container joins the egress network at 172.28.0.99 (same subnet, same rules as the
# backend) with no capability and a read-only root filesystem, and probes:
#   blocked   https://169.254.169.254/ and http://169.254.169.254/ (metadata), http://10.0.0.1/
#             (private), 172.29.0.10:5432 (the data network), 168.63.129.16:80 (platform),
#             http://1.1.1.1/ (a public address on a port other than 443), and a DNS query sent
#             straight to 1.1.1.1:53 (not one of the host's resolvers)
#   allowed   name resolution through Docker's resolver, and a TLS handshake with https://1.1.1.1/
# "Blocked" means no answer before the timeout (the policy drops silently); a refused connection
# means the packet got through and fails the check. The denial counters of table inet
# hookrelay_egress must grow by at least the number of blocked probes. When the stack is running:
#   - the backend container itself must reach PostgreSQL (5432) and AMQP (5672) but not the broker's
#     management port (15672);
#   - on the edge network a throwaway container at 172.30.0.99 must reach neither the backend's
#     management port (9090) nor its API (8080): only Caddy (172.30.0.10) may;
#   - Keycloak (step A.1): the backend and Caddy reach its HTTP listener 172.30.0.30:8080 (Caddy fetches
#     the discovery document), the backend also by the host names of its JWKS and Admin API URLs, which
#     must resolve to 172.30.0.30 alone, nobody reaches its management port 9000 (not even Caddy, an allowlisted
#     source), the throwaway edge container reaches neither port, Keycloak reaches PostgreSQL but not
#     RabbitMQ on data (dropped and counted), and without the SMTP overlay it has no route out. With
#     the overlay (KEYCLOAK_SMTP_ENABLED=true, Resend's relay): a throwaway container at 172.32.0.99
#     reaches nothing, and a throwaway container on the egress network gets no answer from
#     172.32.0.30:443 (dropped by the policy or, before it, by Docker's rule for direct access);
#     Keycloak itself reaches KEYCLOAK_SMTP_HOST on port 465 of deploy/.env.prod
#     (HOOKRELAY_ENV_FILE; a TCP connection only, no TLS and no credential), while 443, 25, 587, 2465
#     and 2587 of a public address and 465 of the metadata or a private address are each dropped (no
#     answer: timeout's exit status 124, never a refusal) with kc_egress_denied growing for each;
#   - the dashboard (FRONTEND_PLAN step F.3): Caddy reaches the frontend's listener 172.30.0.40:3000
#     but no other port of it; the frontend reaches the backend's API and Keycloak's HTTP listener by
#     the host names of its HOOKRELAY_BACKEND_INTERNAL_URL and HOOKRELAY_OIDC_INTERNAL_BASE_URL, which
#     must resolve to their edge addresses alone, is dropped at the backend's management port 9090 and
#     Keycloak's 9000, and reaches neither PostgreSQL, RabbitMQ nor the Internet (it joins edge only);
#     neither the backend nor the throwaway edge container reaches the frontend;
#   - monitoring (ADR-040): from Prometheus's own network namespace (its three addresses) the backend's
#     172.30.0.20:9090, RabbitMQ's 172.29.0.11:15692 and Alertmanager's 172.33.0.20:9093 answer, and
#     the backend's API, Keycloak, PostgreSQL, AMQP, the broker's management port and the Internet do
#     not; Grafana reaches Prometheus's 9090 only; Alertmanager reaches neither Prometheus nor a
#     special-purpose or platform address (not even on the relay's port), another port or the other
#     SMTP port, and, when egress.conf sets HOOKRELAY_ALERT_SMTP_PORT, reaches the relay
#     (HOOKRELAY_ALERT_SMTP_HOST of the environment file, or the first pinned address of
#     HOOKRELAY_ALERT_SMTP_V4, where any other address is dropped too); with
#     HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true it reaches a public address's 443 (no ping is sent), and
#     without it no HTTPS at all; a throwaway container on obs (172.33.0.99) and on
#     edge reaches none of the three, and one on the egress network (172.28.0.99) gets no answer from
#     Prometheus's 172.33.0.10:443 nor (when the network exists) Alertmanager's 172.34.0.20:443; the
#     counters obs_denied, alert_egress_denied, edge_denied and data_denied grow (into Alertmanager's
#     172.34.0.20, Docker's rule for direct access may drop the packets first: expect_inbound_drop);
#   - Caddy's ports must be published on IPv4 only, and nothing may answer on [::1]:80 or :443 (no
#     Docker listener on IPv6, the path that would bypass Docker's DNAT);
#   - the restore network (scripts/backup/restore-network.sh, bridge hr-restore, 172.35.0.0/24): a
#     throwaway network of the same name and subnet, joined by a container at 172.35.0.99, must reach
#     neither the metadata address, a private address, the platform address nor a public address on a
#     port other than 443, and restore_denied must grow; nor, while the monitoring runs, Prometheus's
#     172.33.0.10:443 or Alertmanager's 172.34.0.20:443 (obs_denied grows, and alert_egress_denied or Docker's rule);
#     skipped (NOT VERIFIED) while a restore or drill has the network;
#   - edge admission (HOOKRELAY_EDGE_SOURCES_V4): when the edge source set is filled, chain
#     edge_admission must jump to edge_sources_only, and a client outside the set (a throwaway
#     container on Docker's default bridge, connecting to this host's IPv4 address on 443 and 80)
#     must get no answer while edge_admission_denied grows. When the set is empty the admission is
#     reported as not configured: decision D-07 then needs its other option.
# Exit status 1 when any expectation fails; nothing is changed on the host.
set -uo pipefail

project=hookrelay-prod
env_file=${HOOKRELAY_ENV_FILE:-$(cd "$(dirname "$0")/.." && pwd)/.env.prod}
while [ $# -gt 0 ]; do
	case "$1" in
	--project) project=${2:?--project needs a Compose project name}; shift ;;
	*) echo "verify-egress: unknown argument: $1" >&2; exit 2 ;;
	esac
	shift
done
# The standard-library probe runs in the digest-pinned image of the smoke receiver
# (scripts/verify-compose.py RECEIVER_IMAGE, docs/stack-versions.md). HOOKRELAY_PROBE_IMAGE names a
# locally loaded copy of the same image on a host that cannot pull it.
probe_image="${HOOKRELAY_PROBE_IMAGE:-python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5}"
network="${project}_egress"
failures=0

pass() { echo "[PASS] $*"; }
failed() { echo "[FAIL] $*"; failures=$((failures + 1)); }

counter() { # name -> packets
	nft list counter inet hookrelay_egress "$1" 2>/dev/null | sed -n -E 's/.*packets ([0-9]+).*/\1/p' | head -n 1
}

if [ "$(id -u)" -ne 0 ]; then
	echo "verify-egress: run as root (nft and docker)" >&2
	exit 2
fi
if nft list table inet hookrelay_egress >/dev/null 2>&1; then
	pass "table inet hookrelay_egress is loaded"
else
	failed "table inet hookrelay_egress is not loaded (systemctl status hookrelay-egress)"
	exit 1
fi
# The loaded table must be this checkout's policy (its version marker, PR #48 review, comment 4).
if version=$("$(dirname "$0")/load-egress-policy.sh" --verify-loaded 2>&1); then
	pass "${version#load-egress-policy: }"
else
	failed "${version#load-egress-policy: }"
fi
if [ "$(sysctl -n net.bridge.bridge-nf-call-iptables 2>/dev/null)" = 1 ]; then
	pass "net.bridge.bridge-nf-call-iptables = 1 (rules between containers of one bridge apply)"
else
	failed "net.bridge.bridge-nf-call-iptables is not 1 (load-egress-policy.sh sets it)"
fi
subnet=$(docker network inspect "$network" --format '{{range .IPAM.Config}}{{.Subnet}}{{end}}' 2>/dev/null)
bridge=$(docker network inspect "$network" --format '{{index .Options "com.docker.network.bridge.name"}}' 2>/dev/null)
if [ "$subnet" = 172.28.0.0/24 ] && [ "$bridge" = hr-egress ]; then
	pass "network $network: subnet $subnet, bridge $bridge"
else
	failed "network $network missing or not 172.28.0.0/24 on hr-egress (found '${subnet:-none}' on '${bridge:-none}')"
	exit 1
fi

special_before=$(counter egress_denied_special)
port_before=$(counter egress_denied_port)

read -r -d '' probe <<'PY'
import json, socket, ssl

def tcp(host, port, timeout=4.0):
    try:
        socket.create_connection((host, port), timeout).close()
        return 'connected'
    except socket.timeout:
        return 'timeout'
    except ConnectionRefusedError:
        return 'refused'
    except OSError as error:
        return 'error:' + type(error).__name__

def tls(host, timeout=6.0):
    context = ssl.create_default_context()
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    try:
        with socket.create_connection((host, 443), timeout) as raw:
            with context.wrap_socket(raw, server_hostname=host) as connection:
                connection.sendall(b'HEAD / HTTP/1.1\r\nHost: ' + host.encode() + b'\r\nConnection: close\r\n\r\n')
                return 'http:' + connection.recv(12).decode('ascii', 'replace')
    except OSError as error:
        return 'error:' + type(error).__name__

def resolve(name):
    try:
        return 'resolved:' + socket.getaddrinfo(name, 443, socket.AF_INET)[0][4][0]
    except OSError as error:
        return 'error:' + type(error).__name__

def direct_dns(server, timeout=4.0):
    query = bytes.fromhex('abcd01000001000000000000') + b'\x07example\x03com\x00\x00\x01\x00\x01'
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.settimeout(timeout)
        try:
            udp.sendto(query, (server, 53))
            udp.recvfrom(512)
            return 'answered'
        except socket.timeout:
            return 'timeout'
        except OSError as error:
            return 'error:' + type(error).__name__

results = {
    'metadata-https': tcp('169.254.169.254', 443),
    'metadata-http': tcp('169.254.169.254', 80),
    'private-10.0.0.1': tcp('10.0.0.1', 80),
    'data-postgres': tcp('172.29.0.10', 5432),
    'backup-postgres': tcp('172.31.0.10', 5432),
    'platform-168.63.129.16': tcp('168.63.129.16', 80),
    'public-port-80': tcp('1.1.1.1', 80),
    'direct-dns-1.1.1.1': direct_dns('1.1.1.1'),
    'resolver': resolve('one.one.one.one'),
    'public-https': tls('1.1.1.1'),
}
print(json.dumps(results))
PY

output=$(docker run --rm --network "$network" --ip 172.28.0.99 --read-only --cap-drop ALL \
	--security-opt no-new-privileges:true --user 65534:65534 "$probe_image" python3 -c "$probe" 2>&1)
echo "probe results: $output"
result() { # name -> outcome
	printf '%s' "$output" | python3 -c "import json, sys; print(json.load(sys.stdin).get('$1', 'missing'))" 2>/dev/null || echo missing
}
blocked=0
for name in metadata-https metadata-http private-10.0.0.1 data-postgres backup-postgres platform-168.63.129.16 public-port-80; do
	outcome=$(result "$name")
	if [ "$outcome" = timeout ]; then
		pass "$name blocked (no answer)"
		blocked=$((blocked + 1))
	else
		failed "$name not blocked: $outcome"
	fi
done
outcome=$(result direct-dns-1.1.1.1)
if [ "$outcome" = timeout ]; then pass "direct DNS to 1.1.1.1:53 blocked"; else failed "direct DNS to 1.1.1.1:53 not blocked: $outcome"; fi
outcome=$(result resolver)
if [[ $outcome == resolved:* ]]; then pass "name resolution through the host's resolvers works ($outcome)"; else failed "name resolution failed: $outcome"; fi
outcome=$(result public-https)
if [[ $outcome == http:HTTP/* ]]; then pass "https://1.1.1.1/ reachable on 443 ($outcome)"; else failed "https://1.1.1.1/ not reachable: $outcome"; fi

special_after=$(counter egress_denied_special)
port_after=$(counter egress_denied_port)
special_delta=$(( ${special_after:-0} - ${special_before:-0} ))
port_delta=$(( ${port_after:-0} - ${port_before:-0} ))
# Each blocked TCP probe drops at least its first SYN: five special-purpose or platform
# destinations, one port-80 probe and the direct DNS query.
if [ "$special_delta" -ge 5 ] && [ "$port_delta" -ge 2 ]; then
	pass "denial counters grew: egress_denied_special +$special_delta, egress_denied_port +$port_delta"
else
	failed "denial counters did not grow as expected: egress_denied_special +$special_delta (>= 5), egress_denied_port +$port_delta (>= 2)"
fi

backend=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=backend)
caddy=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=caddy)

# TCP probes "address:port ..." from a throwaway container; prints {"address:port": outcome}.
read -r -d '' tcp_probe <<'PY'
import errno, json, socket, sys

def tcp(host, port, timeout=4.0):
    try:
        socket.create_connection((host, int(port)), timeout).close()
        return 'connected'
    except socket.timeout:
        return 'timeout'
    except ConnectionRefusedError:
        return 'refused'
    except OSError as error:
        # No route out of the container's namespace: the kernel refuses before any packet leaves.
        if error.errno in (errno.ENETUNREACH, errno.EHOSTUNREACH):
            return 'unreachable'
        return 'error:' + type(error).__name__

print(json.dumps({target: tcp(*target.rsplit(':', 1)) for target in sys.argv[1:]}))
PY
probe_from() { # network, address ('' for any), targets... -> JSON
	local network=$1 address=$2
	shift 2
	docker run --rm --network "$network" ${address:+--ip "$address"} --read-only --cap-drop ALL \
		--security-opt no-new-privileges:true --user 65534:65534 "$probe_image" python3 -c "$tcp_probe" "$@" 2>&1
}
outcome_of() { # JSON, target -> outcome
	printf '%s' "$1" | python3 -c "import json, sys; print(json.load(sys.stdin).get(sys.argv[1], 'missing'))" "$2" 2>/dev/null || echo missing
}
expect_blocked() { # JSON, label, targets...
	local json=$1 label=$2 target outcome
	shift 2
	for target in "$@"; do
		outcome=$(outcome_of "$json" "$target")
		if [ "$outcome" = timeout ]; then pass "$label: $target blocked (no answer)"; else failed "$label: $target not blocked: $outcome"; fi
	done
}
route_into() { # address bridge -> 0 routed into the bridge, 1 routed elsewhere or no route, 2 ip failed
	local route status
	route=$(ip route get "$1" 2>&1)
	status=$?
	if [ "$status" -ne 0 ]; then
		case $route in *"Network is unreachable"* | *"No route to host"*) return 1 ;; esac
		return 2
	fi
	grep -Eq "(^| )dev $2( |\$)" <<<"$route" && return 0
	return 1
}
# The inbound probes into hr-obs and hr-alert-egress assume the host routes their subnets into the
# bridges (Docker gives an internal network's bridge its gateway address too). A target the host routes
# elsewhere, or not at all, would leave by another interface, so it is reported as inconclusive
# (NOT VERIFIED) rather than probed; the first staging run confirms the route (deploy/README.md,
# Verification). An error of ip route get itself (no ip binary, an unexpected failure) is a FAIL.
monitoring_inbound_targets() { # candidate targets (address:port) -> the array routed_targets
	local target address bridge status
	routed_targets=()
	for target in "$@"; do
		address=${target%:*}
		case $address in 172.33.0.*) bridge=hr-obs ;; 172.34.0.*) bridge=hr-alert-egress ;; *) continue ;; esac
		route_into "$address" "$bridge"
		status=$?
		case $status in
		0) routed_targets+=("$target") ;;
		1) echo "[NOT VERIFIED] inconclusive: the host routes $address elsewhere or not at all, not into $bridge (ip route get), so $target is not probed" ;;
		*) failed "cannot read the host's route to $address (ip route get failed), so $target is not probed" ;;
		esac
	done
}
# Whether a container is attached to a network now: Compose keeps a network of the SMTP overlay
# (compose.smtp.yml) after a deployment without it, so the network's existence does not say that
# Keycloak is on it (KEYCLOAK_SMTP_ENABLED=false again after a staging window).
keycloak_on_network() { # container network -> exit status 0 when attached
	docker inspect --format '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}}{{println}}{{end}}' "$1" 2>/dev/null |
		grep -Fx -- "$2" >/dev/null # not -q: under pipefail an early exit could fail docker with SIGPIPE
}

expect_growth() { # counter, before, minimum
	local after
	after=$(counter "$1")
	if [ $(( ${after:-0} - ${2:-0} )) -ge "$3" ]; then
		pass "$1 grew by $(( ${after:-0} - ${2:-0} ))"
	else
		failed "$1 grew by $(( ${after:-0} - ${2:-0} )), expected at least $3"
	fi
}
# Docker drops a connection that another bridge routes directly to a container of a network in its nat
# gateway mode in raw PREROUTING (since Engine 28.2; internal networks get no such rule), before the
# policy's forward chain. Prints the packets of that rule: "DROP ... !<bridge> * 0.0.0.0/0 <address>",
# or nothing when the rules cannot be read: an unread count is not 0, or older packets would look new.
docker_direct_drops() { # address bridge -> packets
	local listing
	listing=$(iptables -w 5 -t raw -vxnL PREROUTING 2>/dev/null) || return 1
	awk -v address="$1" -v bridge="!$2" 'NF == 9 && $3 == "DROP" && $6 == bridge && $9 == address { packets += $1 } END { print packets + 0 }' <<<"$listing"
}
# A connection into a bridge from another one, which the probe already saw blocked: who dropped it? The
# policy's counter, or Docker's rule for exactly this address. The second leaves the policy's own drop
# unreached, so the loaded forward chain must then still hold it, with no accept or jump before it.
expect_inbound_drop() { # counter, before, address, bridge, Docker's packets before
	local after docker_after
	after=$(counter "$1")
	docker_after=$(docker_direct_drops "$3" "$4")
	if [ $(( ${after:-0} - ${2:-0} )) -ge 1 ]; then
		pass "$1 grew by $(( ${after:-0} - ${2:-0} ))"
	elif [ -z "$5" ] || [ -z "$docker_after" ]; then
		failed "$1 grew by 0, expected at least 1, and Docker's raw PREROUTING rules cannot be read (iptables)"
	elif [ $(( docker_after - $5 )) -lt 1 ]; then
		failed "$1 grew by 0, expected at least 1, and Docker's rule for $3 dropped nothing either"
	elif nft list chain inet hookrelay_egress forward 2>/dev/null |
		awk -v drop="oifname \"$4\" ct state new counter name \"$1\" drop" '
			{ sub(/^[ \t]+/, "") }
			$0 == drop { found = 1 }
			!found && /(^| )(accept|return|jump|goto)( |$)/ { bypassed = 1 }
			END { exit !(found && !bypassed) }'; then
		pass "Docker's raw PREROUTING rule dropped $(( docker_after - $5 )) packet(s) to $3 before the policy; the policy's own drop into $4 is loaded ($1 +0)"
	else
		failed "Docker's rule dropped the packets to $3, but the policy's own drop into $4 ($1) is not in the loaded forward chain, or an accept or jump comes before it"
	fi
}

if [ -n "$backend" ]; then
	data_before=$(counter data_denied)
	reach() { # address port -> open|closed, from inside the backend container (bash /dev/tcp)
		docker exec "$backend" timeout 4 bash -c "exec 3<>/dev/tcp/$1/$2" >/dev/null 2>&1 && echo open || echo closed
	}
	if [ "$(reach 172.29.0.10 5432)" = open ]; then pass "backend reaches PostgreSQL 172.29.0.10:5432"; else failed "backend cannot reach PostgreSQL"; fi
	if [ "$(reach 172.29.0.11 5672)" = open ]; then pass "backend reaches AMQP 172.29.0.11:5672"; else failed "backend cannot reach AMQP"; fi
	if [ "$(reach 172.29.0.11 15672)" = closed ]; then pass "backend cannot open the broker management port 172.29.0.11:15672"; else failed "backend reached 172.29.0.11:15672"; fi
	expect_growth data_denied "$data_before" 1

	# The management port has no authentication (ADR-022): on the edge network only Caddy's
	# readiness probe may open it, and only Caddy may open the API.
	edge_before=$(counter edge_denied)
	edge_output=$(probe_from "${project}_edge" 172.30.0.99 172.30.0.20:9090 172.30.0.20:8080)
	echo "edge probe results (from 172.30.0.99): $edge_output"
	expect_blocked "$edge_output" "edge, not Caddy" 172.30.0.20:9090 172.30.0.20:8080
	expect_growth edge_denied "$edge_before" 2

	keycloak=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=keycloak)
	if [ -n "$keycloak" ]; then
		if [ "$(reach 172.30.0.30 8080)" = open ]; then pass "backend reaches Keycloak 172.30.0.30:8080"; else failed "backend cannot reach Keycloak 172.30.0.30:8080"; fi
		# By name, as the backend's JWKS fetch and Admin API calls do (PR #48 review, comment 1): each
		# configured host must resolve to Keycloak's edge address alone. The service name keycloak
		# resolves to its data address 172.29.0.12 for the backend, which chain from_data drops.
		backend_environment=$(docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$backend")
		for variable in HOOKRELAY_OIDC_JWKS_URI HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL; do
			url=$(printf '%s\n' "$backend_environment" | sed -n "s/^$variable=//p" | head -n 1)
			authority=$(printf '%s' "$url" | sed -n -E 's#^https?://([^/?#]+).*$#\1#p')
			name=${authority%%:*}
			port=${authority#"$name"}
			port=${port#:}
			[ -n "$port" ] || { [[ $url == https://* ]] && port=443 || port=80; }
			if [ -z "$name" ]; then
				failed "backend $variable is not an http(s) URL: '${url:-unset}'"
				continue
			fi
			addresses=$(docker exec "$backend" getent ahostsv4 "$name" 2>/dev/null | awk '{print $1}' | sort -u | xargs)
			if [ "$addresses" = 172.30.0.30 ]; then
				pass "backend resolves $name ($variable) to Keycloak's edge address 172.30.0.30 only"
			else
				failed "backend resolves $name ($variable) to '${addresses:-nothing}', expected 172.30.0.30 only (the edge-only alias keycloak-edge)"
			fi
			if [ "$(reach "$name" "$port")" = open ]; then pass "backend reaches Keycloak by name at $name:$port"; else failed "backend cannot reach Keycloak by name at $name:$port ($variable)"; fi
		done
		if [ -n "$caddy" ] && docker exec "$caddy" wget -q -T 5 -O- http://172.30.0.30:8080/realms/hookrelay/.well-known/openid-configuration >/dev/null 2>&1; then
			pass "Caddy fetches Keycloak's discovery document from 172.30.0.30:8080"
		else
			failed "Caddy cannot fetch http://172.30.0.30:8080/realms/hookrelay/.well-known/openid-configuration"
		fi
		edge_before=$(counter edge_denied)
		keycloak_output=$(probe_from "${project}_edge" 172.30.0.99 172.30.0.30:8080 172.30.0.30:9000)
		echo "edge probe results to Keycloak (from 172.30.0.99): $keycloak_output"
		expect_blocked "$keycloak_output" "edge, not an allowlisted source" 172.30.0.30:8080 172.30.0.30:9000
		expect_growth edge_denied "$edge_before" 2
		# An allowlisted source (Caddy) is refused on the management port as well.
		edge_before=$(counter edge_denied)
		if [ -n "$caddy" ] && docker exec "$caddy" wget -q -T 5 -O- http://172.30.0.30:9000/health/ready >/dev/null 2>&1; then
			failed "Caddy reached Keycloak's management port 172.30.0.30:9000"
		else
			pass "Caddy cannot open Keycloak's management port 172.30.0.30:9000"
		fi
		expect_growth edge_denied "$edge_before" 1
		# A TCP connection from inside the keycloak container (bash /dev/tcp) under timeout 4:
		# "open" (connected), "dropped" (timeout's exit status 124: no answer, the policy dropped it) or
		# "error:<status>" (refused, no route, or docker exec failed). Only "dropped" counts as blocked:
		# a refusal means the packet got through.
		keycloak_probe() { # address port -> open | dropped | error:<status>
			local status=0
			docker exec "$keycloak" timeout 4 bash -c "exec 3<>/dev/tcp/$1/$2" >/dev/null 2>&1 || status=$?
			case $status in
			0) echo open ;;
			124) echo dropped ;;
			*) echo "error:$status" ;;
			esac
		}
		# A probe that the policy must drop, with the named counter growing by at least one for it.
		expect_dropped() { # label counter address port
			local before after outcome
			before=$(counter "$2")
			outcome=$(keycloak_probe "$3" "$4")
			after=$(counter "$2")
			if [ "$outcome" = dropped ] && [ $(( ${after:-0} - ${before:-0} )) -ge 1 ]; then
				pass "$1: $3:$4 dropped ($2 +$(( ${after:-0} - ${before:-0} )))"
			else
				failed "$1: $3:$4 $outcome, $2 +$(( ${after:-0} - ${before:-0} )) (expected dropped and +1 or more)"
			fi
		}
		if [ "$(keycloak_probe 172.29.0.10 5432)" = open ]; then pass "Keycloak reaches PostgreSQL 172.29.0.10:5432"; else failed "Keycloak cannot reach PostgreSQL"; fi
		expect_dropped "Keycloak on data, AMQP" data_denied 172.29.0.11 5672
		if docker network inspect "${project}_kc-egress" >/dev/null 2>&1; then
			kc_before=$(counter kc_egress_denied)
			kc_output=$(probe_from "${project}_kc-egress" 172.32.0.99 1.1.1.1:587 1.1.1.1:465)
			echo "kc-egress probe results (from non-Keycloak 172.32.0.99): $kc_output"
			expect_blocked "$kc_output" "kc-egress, not Keycloak" 1.1.1.1:587 1.1.1.1:465
			expect_growth kc_egress_denied "$kc_before" 2
			# Nothing enters hr-kc-egress: 172.32.0.0/24 is public address space, which from_egress
			# accepts on TCP 443, so only the inbound drop at the start of the forward chain keeps the
			# backend's network out. Keycloak listens on no port 443, so an answer (refused) means the
			# packet got through.
			kc_before=$(counter kc_egress_denied)
			kc_docker_before=$(docker_direct_drops 172.32.0.30 hr-kc-egress)
			kc_inbound_output=$(probe_from "$network" 172.28.0.99 172.32.0.30:443)
			echo "kc-egress inbound probe results (from egress 172.28.0.99): $kc_inbound_output"
			expect_blocked "$kc_inbound_output" "egress into kc-egress" 172.32.0.30:443
			expect_inbound_drop kc_egress_denied "$kc_before" 172.32.0.30 hr-kc-egress "$kc_docker_before"
		fi
		if keycloak_on_network "$keycloak" "${project}_kc-egress"; then
			# Keycloak's own SMTP path: its relay on 465, and nothing else (decision D-A19: no 587).
			for target in 1.1.1.1:443 1.1.1.1:25 1.1.1.1:587 1.1.1.1:2465 1.1.1.1:2587 169.254.169.254:465 10.0.0.1:465; do
				expect_dropped "kc-egress, Keycloak" kc_egress_denied "${target%:*}" "${target##*:}"
			done
			smtp_host=$(sed -n -E 's/^KEYCLOAK_SMTP_HOST=(.*)$/\1/p' "$env_file" 2>/dev/null | tail -n 1)
			smtp_port=$(sed -n -E 's/^KEYCLOAK_SMTP_PORT=(.*)$/\1/p' "$env_file" 2>/dev/null | tail -n 1)
			if ! [[ $smtp_host =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ ]] || [ "$smtp_port" != 465 ]; then
				echo "[NOT VERIFIED] Keycloak's SMTP relay: no KEYCLOAK_SMTP_HOST DNS name and port 465 in $env_file"
			elif [ "$(keycloak_probe "$smtp_host" "$smtp_port")" = open ]; then
				pass "Keycloak reaches its SMTP relay $smtp_host:$smtp_port through kc-egress"
			else
				failed "Keycloak cannot reach its SMTP relay $smtp_host:$smtp_port (DNS, the relay, or the host policy)"
			fi
		else
			# Without the overlay Keycloak has no network with a gateway, also when kc-egress is left over
			# from an earlier deployment with it: the connection fails at once.
			outcome=$(keycloak_probe 1.1.1.1 443)
			if [[ $outcome == error:* ]]; then pass "Keycloak has no route to the Internet ($outcome on 1.1.1.1:443)"; else failed "Keycloak on 1.1.1.1:443 without the SMTP overlay: $outcome (expected no route)"; fi
		fi
	else
		echo "[NOT VERIFIED] Keycloak's edge and data rules: no running keycloak in Compose project $project"
	fi

	if docker network inspect "${project}_backup" >/dev/null 2>&1; then
		backup_before=$(counter backup_denied)
		backup_output=$(probe_from "${project}_backup" 172.31.0.99 1.1.1.1:443 169.254.169.254:443)
		echo "backup probe results (from non-postgres 172.31.0.99): $backup_output"
		expect_blocked "$backup_output" "backup, non-postgres source" 1.1.1.1:443 169.254.169.254:443
		expect_growth backup_denied "$backup_before" 2
	fi
else
	echo "[NOT VERIFIED] backend data-network and edge-network rules: no running backend in Compose project $project"
fi

# The dashboard (FRONTEND_PLAN step F.3, H.4): its flows on edge are exactly Caddy -> frontend:3000,
# frontend -> backend:8080 and frontend -> Keycloak:8080; the frontend joins no other network.
frontend=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=frontend)
if [ -n "$frontend" ]; then
	# TCP probes and IPv4 name lookups from inside the frontend container with Node.js (the image has
	# node and busybox only): "host:port" -> connected | timeout | refused | error:<code>,
	# "resolve:name" -> the sorted addresses.
	read -r -d '' node_probe <<'JS'
const net = require('node:net');
const dns = require('node:dns').promises;
const probe = (target) => new Promise((resolve) => {
  if (target.startsWith('resolve:')) {
    dns.lookup(target.slice(8), { all: true, family: 4 })
      .then((found) => resolve([target, [...new Set(found.map((entry) => entry.address))].sort().join(' ')]),
        (error) => resolve([target, 'error:' + error.code]));
    return;
  }
  const colon = target.lastIndexOf(':');
  const socket = net.connect({ host: target.slice(0, colon), port: Number(target.slice(colon + 1)), family: 4 });
  const done = (outcome) => { socket.destroy(); resolve([target, outcome]); };
  socket.setTimeout(4000, () => done('timeout'));
  socket.once('connect', () => done('connected'));
  socket.once('error', (error) => done(error.code === 'ECONNREFUSED' ? 'refused' : 'error:' + error.code));
});
Promise.all(process.argv.slice(1).map(probe)).then((results) => console.log(JSON.stringify(Object.fromEntries(results))));
JS
	frontend_environment=$(docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$frontend")
	authority_of() { # variable -> host:port of the frontend's URL setting
		local url authority name port
		url=$(printf '%s\n' "$frontend_environment" | sed -n "s/^$1=//p" | head -n 1)
		authority=$(printf '%s' "$url" | sed -n -E 's#^https?://([^/?#]+).*$#\1#p')
		name=${authority%%:*}
		port=${authority#"$name"}
		port=${port#:}
		[ -n "$port" ] || { [[ $url == https://* ]] && port=443 || port=80; }
		[ -n "$name" ] && printf '%s:%s' "$name" "$port"
	}
	backend_target=$(authority_of HOOKRELAY_BACKEND_INTERNAL_URL || true)
	keycloak_target=$(authority_of HOOKRELAY_OIDC_INTERNAL_BASE_URL || true)
	edge_before=$(counter edge_denied)
	frontend_output=$(docker exec "$frontend" node -e "$node_probe" "resolve:${backend_target%%:*}" "resolve:${keycloak_target%%:*}" \
		"$backend_target" "$keycloak_target" 172.30.0.20:9090 172.30.0.30:9000 172.29.0.10:5432 172.29.0.11:5672 1.1.1.1:443 2>&1)
	echo "frontend probe results (from 172.30.0.40): $frontend_output"
	for pair in "${backend_target%%:*} 172.30.0.20 HOOKRELAY_BACKEND_INTERNAL_URL" "${keycloak_target%%:*} 172.30.0.30 HOOKRELAY_OIDC_INTERNAL_BASE_URL"; do
		read -r name address variable <<<"$pair"
		outcome=$(outcome_of "$frontend_output" "resolve:$name")
		if [ "$outcome" = "$address" ]; then
			pass "frontend resolves $name ($variable) to its edge address $address only"
		else
			failed "frontend resolves '$name' ($variable) to '$outcome', expected $address only"
		fi
	done
	for target in "$backend_target" "$keycloak_target"; do
		outcome=$(outcome_of "$frontend_output" "$target")
		if [ "$outcome" = connected ]; then pass "frontend reaches $target"; else failed "frontend cannot reach $target: $outcome"; fi
	done
	expect_blocked "$frontend_output" "frontend, management ports" 172.30.0.20:9090 172.30.0.30:9000
	expect_growth edge_denied "$edge_before" 2
	for target in 172.29.0.10:5432 172.29.0.11:5672 1.1.1.1:443; do
		outcome=$(outcome_of "$frontend_output" "$target")
		if [ "$outcome" != connected ] && [ "$outcome" != missing ]; then
			pass "frontend has no route to $target ($outcome)"
		else
			failed "frontend reached $target or was not probed: $outcome"
		fi
	done
	if [ -n "$caddy" ] && docker exec "$caddy" wget -q -T 5 -O- http://172.30.0.40:3000/healthz >/dev/null 2>&1; then
		pass "Caddy reaches the frontend's health route 172.30.0.40:3000/healthz"
	else
		failed "Caddy cannot fetch http://172.30.0.40:3000/healthz"
	fi
	# Only port 3000 is admitted from Caddy: another port is dropped (a timeout, never a refusal).
	edge_before=$(counter edge_denied)
	other_port=$([ -n "$caddy" ] && docker exec "$caddy" wget -q -T 5 -O- http://172.30.0.40:8080/ 2>&1 || true)
	if [ -n "$caddy" ] && [[ $other_port != *refused* ]]; then
		pass "Caddy cannot open the frontend on 8080 (no answer)"
	else
		failed "Caddy's connection to 172.30.0.40:8080 was answered (${other_port:-no caddy}): the port is not dropped"
	fi
	expect_growth edge_denied "$edge_before" 1
	edge_before=$(counter edge_denied)
	frontend_edge_output=$(probe_from "${project}_edge" 172.30.0.99 172.30.0.40:3000)
	echo "edge probe results to the frontend (from 172.30.0.99): $frontend_edge_output"
	expect_blocked "$frontend_edge_output" "edge, not Caddy" 172.30.0.40:3000
	expect_growth edge_denied "$edge_before" 1
	if [ -n "$backend" ]; then
		if [ "$(reach 172.30.0.40 3000)" = closed ]; then pass "backend cannot open the frontend 172.30.0.40:3000"; else failed "backend reached 172.30.0.40:3000"; fi
	fi
else
	echo "[NOT VERIFIED] the dashboard's edge rules (FRONTEND_PLAN F.3): no running frontend in Compose project $project"
fi

# Monitoring (ADR-040): probes run in each service's own network namespace (docker run --network
# container:<id>, the probe image's Python), so they leave from the service's real addresses.
probe_in() { # container id, targets... -> JSON
	local container=$1
	shift
	docker run --rm --network "container:$container" --cap-drop ALL --security-opt no-new-privileges:true \
		--user 65534:65534 "$probe_image" python3 -c "$tcp_probe" "$@" 2>&1
}
expect_connected() { # JSON, label, targets...
	local json=$1 label=$2 target outcome
	shift 2
	for target in "$@"; do
		outcome=$(outcome_of "$json" "$target")
		if [ "$outcome" = connected ]; then pass "$label: $target answers"; else failed "$label: $target does not answer: $outcome"; fi
	done
}
expect_no_route() { # JSON, label, targets...: dropped (no answer) or no route at all, nothing else
	local json=$1 label=$2 target outcome
	shift 2
	for target in "$@"; do
		outcome=$(outcome_of "$json" "$target")
		# A refusal is a TCP reset from the destination: the packets got there (CodeRabbit review of
		# PR #95, comment 4897865855). Another error proves nothing either.
		case $outcome in
		timeout | unreachable) pass "$label: no route to $target ($outcome)" ;;
		*) failed "$label: $target reached, answered or not probed: $outcome" ;;
		esac
	done
}
set_elements() { # the output of `nft list set` on stdin: the set's elements, one per line
	python3 -c '
import re, sys
match = re.search(r"elements = \{([^}]*)\}", sys.stdin.read())
for element in (match.group(1).replace("\n", ",").split(",") if match else []):
    if element.strip():
        print(element.strip())'
}
# The first of the candidate addresses (one argument, separated by spaces) that lies in none of the
# pinned elements (addresses, CIDRs or ranges a-b, as nft lists them), or nothing: also when an
# element cannot be read, since then no candidate is known to lie outside.
outside_pins() { # "candidates" elements...
	python3 -c '
import ipaddress, sys
try:
    pins = []
    for element in sys.argv[2:]:
        low, _, high = element.partition("-")
        network = None if high else ipaddress.IPv4Network(element, strict=False)
        pins.append((network[0], network[-1]) if network else (ipaddress.IPv4Address(low), ipaddress.IPv4Address(high)))
except ValueError:
    sys.exit(0)
for candidate in map(ipaddress.IPv4Address, sys.argv[1].split()):
    if not any(low <= candidate <= high for low, high in pins):
        print(candidate)
        break' "$@"
}
# The targets of the Alertmanager probes (sets other_ports, blocked, reached and https_reached): the
# relay's port as admitted by the loaded rule, whether the rule is restricted to pinned addresses
# (HOOKRELAY_ALERT_SMTP_V4), the relay's host name from the environment file, whether the dead man's
# switch's HTTPS is admitted, and the loaded pinned elements. The positive probe is the configured
# relay in both modes: a pinned set may hold CIDRs whose base address serves nothing (CodeRabbit review
# of PR #95, comment 4897865861). With pinned addresses, a public address outside every pinned element
# on the relay's port is dropped: the first of a few public candidates outside them, since an admitted
# CIDR may contain the first; when all lie inside, that probe is reported as NOT VERIFIED, as it is
# when the pinned elements could not be listed (pinned=unreadable, from alert_relay_targets).
alert_probe_targets() { # relay_port pinned(true|false|unreadable) relay_host heartbeat_https(true|false) [pinned elements...]
	local relay_port=$1 pinned=$2 relay_host=$3 heartbeat_https=$4 port outside candidates="1.1.1.1 8.8.8.8 9.9.9.9"
	shift 4
	other_ports=()
	for port in 465 587; do
		[ "$port" = "$relay_port" ] || other_ports+=("1.1.1.1:$port")
	done
	# Dropped on alert-egress whatever the settings: special-purpose (also on the relay port and on
	# 443), platform (also on 443), another port, the other SMTP port, with pinned addresses any other
	# address on the relay port, and without the dead man's switch any HTTPS.
	blocked=(169.254.169.254:80 168.63.129.16:80 1.1.1.1:80 "${other_ports[@]}" "10.0.0.1:${relay_port:-465}"
		"169.254.169.254:${relay_port:-465}" 10.0.0.1:443 169.254.169.254:443 168.63.129.16:443)
	if [ "$pinned" = unreadable ] && [ -n "$relay_port" ]; then
		echo "[NOT VERIFIED] alert email: the restriction to the pinned HOOKRELAY_ALERT_SMTP_V4 addresses on port $relay_port: nft list set inet hookrelay_egress alert_smtp_v4 failed, so the pinned addresses are unknown and none of the candidate addresses ${candidates// /, } can prove that other addresses are dropped"
	elif [ "$pinned" = true ] && [ -n "$relay_port" ]; then
		outside=$(outside_pins "$candidates" "$@")
		if [ -n "$outside" ]; then
			blocked+=("$outside:$relay_port")
		else
			echo "[NOT VERIFIED] alert email: the restriction to the pinned HOOKRELAY_ALERT_SMTP_V4 addresses on port $relay_port: each of the candidate addresses ${candidates// /, } lies within them (or an element could not be read), so none can prove that other addresses are dropped"
		fi
	fi
	reached=()
	if [ -n "$relay_port" ] && [ -n "$relay_host" ]; then
		reached=("$relay_host:$relay_port")
	fi
	if [ "$heartbeat_https" = true ]; then
		# A TLS port of a public address answers; no ping is sent to Healthchecks.io.
		https_reached=(1.1.1.1:443)
	else
		https_reached=()
		blocked+=(1.1.1.1:443)
	fi
}
# alert_probe_targets with the pinned elements loaded in nft (set alert_smtp_v4) when the relay rule is
# pinned. If nft cannot list that set, the pins are unknown: an empty list would make 1.1.1.1 look
# outside them, so the probe is reported as NOT VERIFIED instead (review of the follow-up to CodeRabbit
# comment 4897865861).
alert_relay_targets() { # relay_port pinned(true|false) relay_host heartbeat_https(true|false)
	local listing element pins=()
	if [ "$2" = true ]; then
		if ! listing=$(nft list set inet hookrelay_egress alert_smtp_v4 2>/dev/null); then
			alert_probe_targets "$1" unreadable "$3" "$4"
			return 0
		fi
		while IFS= read -r element; do
			pins+=("$element")
		done < <(set_elements <<<"$listing")
	fi
	alert_probe_targets "$1" "$2" "$3" "$4" ${pins[@]+"${pins[@]}"}
}
prometheus=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=prometheus)
alertmanager=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=alertmanager)
grafana=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=grafana)
if [ -n "$prometheus" ]; then
	edge_before=$(counter edge_denied)
	data_before=$(counter data_denied)
	prometheus_output=$(probe_in "$prometheus" 172.30.0.20:9090 172.29.0.11:15692 172.33.0.20:9093 \
		172.30.0.20:8080 172.30.0.30:8080 172.29.0.10:5432 172.29.0.11:5672 172.29.0.11:15672 1.1.1.1:443)
	echo "Prometheus probe results (from 172.30.0.50, 172.29.0.50 and 172.33.0.10): $prometheus_output"
	expect_connected "$prometheus_output" "Prometheus" 172.30.0.20:9090 172.29.0.11:15692 172.33.0.20:9093
	expect_blocked "$prometheus_output" "Prometheus, not a scrape target" 172.30.0.20:8080 172.30.0.30:8080 \
		172.29.0.10:5432 172.29.0.11:5672 172.29.0.11:15672
	expect_no_route "$prometheus_output" "Prometheus" 1.1.1.1:443
	expect_growth edge_denied "$edge_before" 2
	expect_growth data_denied "$data_before" 3
	edge_before=$(counter edge_denied)
	monitoring_edge=$(probe_from "${project}_edge" 172.30.0.99 172.30.0.50:9090)
	echo "edge probe results to Prometheus (from 172.30.0.99): $monitoring_edge"
	expect_blocked "$monitoring_edge" "edge, to Prometheus" 172.30.0.50:9090
	expect_growth edge_denied "$edge_before" 1
	obs_before=$(counter obs_denied)
	obs_output=$(probe_from "${project}_obs" 172.33.0.99 172.33.0.10:9090 172.33.0.20:9093 172.33.0.30:3000)
	echo "obs probe results (from 172.33.0.99): $obs_output"
	expect_blocked "$obs_output" "obs, not a monitoring flow" 172.33.0.10:9090 172.33.0.20:9093 172.33.0.30:3000
	expect_growth obs_denied "$obs_before" 3
	# Nothing enters hr-obs or hr-alert-egress from another bridge: 172.33.0.0/24 and 172.34.0.0/24 are
	# public address space, which from_egress accepts on TCP 443, so only the inbound drops at the
	# start of the forward chain keep the backend's network out. No monitoring service listens on 443,
	# so an answer (refused) means the packet got through.
	obs_before=$(counter obs_denied)
	alert_before=$(counter alert_egress_denied)
	alert_docker_before=$(docker_direct_drops 172.34.0.20 hr-alert-egress)
	candidates=(172.33.0.10:443)
	if docker network inspect "${project}_alert-egress" >/dev/null 2>&1; then candidates+=(172.34.0.20:443); fi
	monitoring_inbound_targets "${candidates[@]}"
	inbound_targets=("${routed_targets[@]}")
	if [ "${#inbound_targets[@]}" -gt 0 ]; then
		monitoring_inbound=$(probe_from "$network" 172.28.0.99 "${inbound_targets[@]}")
		echo "obs and alert-egress inbound probe results (from egress 172.28.0.99): $monitoring_inbound"
		expect_blocked "$monitoring_inbound" "egress into the monitoring networks" "${inbound_targets[@]}"
	fi
	case " ${inbound_targets[*]} " in *" 172.33.0.10:443 "*) expect_growth obs_denied "$obs_before" 1 ;; esac
	case " ${inbound_targets[*]} " in *" 172.34.0.20:443 "*) expect_inbound_drop alert_egress_denied "$alert_before" 172.34.0.20 hr-alert-egress "$alert_docker_before" ;; esac
else
	echo "[NOT VERIFIED] the monitoring rules (ADR-040): no running prometheus in Compose project $project"
fi
if [ -n "$grafana" ]; then
	obs_before=$(counter obs_denied)
	grafana_output=$(probe_in "$grafana" 172.33.0.10:9090 172.33.0.20:9093 172.30.0.20:9090 1.1.1.1:443)
	echo "Grafana probe results (from 172.33.0.30): $grafana_output"
	expect_connected "$grafana_output" "Grafana" 172.33.0.10:9090
	expect_blocked "$grafana_output" "Grafana, not Prometheus" 172.33.0.20:9093
	expect_no_route "$grafana_output" "Grafana" 172.30.0.20:9090 1.1.1.1:443
	expect_growth obs_denied "$obs_before" 1
fi
if [ -n "$alertmanager" ]; then
	obs_before=$(counter obs_denied)
	alert_before=$(counter alert_egress_denied)
	# The loader's one rule: "tcp dport <port> accept" (public addresses) or, with the optional pinned
	# addresses, "ip daddr @alert_smtp_v4 tcp dport <port> accept".
	relay_rule=$(nft list chain inet hookrelay_egress alert_smtp_targets 2>/dev/null |
		sed -n -E 's/^[[:space:]]*((ip daddr @alert_smtp_v4 )?tcp dport [0-9]+ accept)[[:space:]]*$/\1/p' | head -n 1)
	relay_port=$(sed -n -E 's/.*tcp dport ([0-9]+) accept/\1/p' <<<"$relay_rule")
	relay_pinned=false
	case "$relay_rule" in *@alert_smtp_v4*) relay_pinned=true ;; esac
	# The relay's name (not a secret) from the environment file deploy.sh uses (env_file, above).
	relay_host=$(sed -n 's/^HOOKRELAY_ALERT_SMTP_HOST=//p' "$env_file" 2>/dev/null | tail -n 1)
	# The dead man's switch (HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true): HTTPS to public addresses.
	heartbeat_https=false
	heartbeat_rules=$(nft list chain inet hookrelay_egress alert_heartbeat_targets 2>/dev/null || true)
	grep -Eq '^[[:space:]]*tcp dport 443 accept[[:space:]]*$' <<<"$heartbeat_rules" && heartbeat_https=true
	alert_relay_targets "$relay_port" "$relay_pinned" "$relay_host" "$heartbeat_https"
	alert_output=$(probe_in "$alertmanager" 172.33.0.10:9090 "${blocked[@]}" "${reached[@]}" "${https_reached[@]}")
	echo "Alertmanager probe results (from 172.33.0.20 and 172.34.0.20): $alert_output"
	expect_blocked "$alert_output" "Alertmanager, not the relay" 172.33.0.10:9090
	if docker network inspect "${project}_alert-egress" >/dev/null 2>&1; then
		expect_blocked "$alert_output" "Alertmanager, not the relay" "${blocked[@]}"
		expect_growth alert_egress_denied "$alert_before" "${#blocked[@]}"
		if [ "${#reached[@]}" -gt 0 ]; then
			expect_connected "$alert_output" "Alertmanager, the SMTP relay $relay_host (egress.conf port ${relay_port}$([ "$relay_pinned" != true ] || echo ', pinned addresses'))" "${reached[@]}"
		elif [ -n "$relay_port" ]; then
			echo "[NOT VERIFIED] alert email: port $relay_port is admitted, but $env_file names no HOOKRELAY_ALERT_SMTP_HOST to probe"
		else
			echo "[NOT CONFIGURED] alert email: no HOOKRELAY_ALERT_SMTP_PORT in egress.conf; Alertmanager reaches nothing"
		fi
		if [ "$heartbeat_https" = true ]; then
			expect_connected "$alert_output" "Alertmanager, HTTPS of the dead man's switch (egress.conf HOOKRELAY_ALERT_HEARTBEAT_EGRESS)" "${https_reached[@]}"
		else
			echo "[NOT CONFIGURED] dead man's switch: no HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true in egress.conf; Alertmanager reaches no HTTPS"
		fi
	else
		expect_no_route "$alert_output" "Alertmanager (private receivers, no email network)" 1.1.1.1:443 "${other_ports[@]}"
	fi
	expect_growth obs_denied "$obs_before" 1
fi

# Caddy's published ports are IPv4 only: a Docker listener on [::] (docker-proxy) would relay IPv6
# clients to Caddy past Docker's DNAT and the forward chain.
if [ -n "$caddy" ]; then
	read -r -a host_addresses <<<"$(docker inspect --format '{{range $port, $bindings := .NetworkSettings.Ports}}{{range $bindings}}{{.HostIp}} {{end}}{{end}}' "$caddy")"
	other=0
	for address in "${host_addresses[@]}"; do
		[ "$address" = 0.0.0.0 ] || other=$((other + 1))
	done
	if [ "${#host_addresses[@]}" -gt 0 ] && [ "$other" -eq 0 ]; then
		pass "Caddy's ports are published on IPv4 only (host addresses: ${host_addresses[*]})"
	else
		failed "Caddy's ports are not published on IPv4 only (host addresses: ${host_addresses[*]:-none}); compose.prod.yml sets host_ip 0.0.0.0"
	fi
	ipv6_answers=$(python3 -c "
import socket
answered = []
for port in (80, 443):
    try:
        socket.create_connection(('::1', port), 3).close()
        answered.append(str(port))
    except OSError:
        pass
print(' '.join(answered))")
	if [ -z "$ipv6_answers" ]; then
		pass "nothing answers on [::1]:80 or [::1]:443 (no IPv6 listener)"
	else
		failed "[::1] answers on port(s) $ipv6_answers: an IPv6 listener reaches Caddy past Docker's DNAT"
	fi
else
	echo "[NOT VERIFIED] Caddy's published ports: no running caddy in Compose project $project"
fi

# The restore network: what a repository restore or drill holds (the backup SAS, the cipher passphrase)
# leaves the host on TCP 443 to the backup targets only, like PostgreSQL's backups.
# shellcheck source=scripts/backup/restore-network.sh
. "$(dirname "$0")/../../scripts/backup/restore-network.sh"
if docker network inspect "$restore_network" >/dev/null 2>&1; then
	echo "[NOT VERIFIED] $restore_bridge: the network $restore_network exists (a restore or drill runs, or a killed one left it)"
elif create_restore_network; then
	restore_before=$(counter restore_denied)
	# The monitoring networks' addresses are public space too, which from_restore accepts on 443: only
	# their inbound drops keep a restore out (counted there, not as restore_denied).
	candidates=()
	if [ -n "$prometheus" ]; then candidates+=(172.33.0.10:443); fi
	if docker network inspect "${project}_alert-egress" >/dev/null 2>&1; then candidates+=(172.34.0.20:443); fi
	restore_inbound=()
	if [ "${#candidates[@]}" -gt 0 ]; then
		monitoring_inbound_targets "${candidates[@]}"
		restore_inbound=("${routed_targets[@]}")
	fi
	obs_before=$(counter obs_denied)
	alert_before=$(counter alert_egress_denied)
	alert_docker_before=$(docker_direct_drops 172.34.0.20 hr-alert-egress)
	restore_output=$(probe_from "$restore_network" 172.35.0.99 169.254.169.254:443 10.0.0.1:443 168.63.129.16:80 1.1.1.1:80 \
		"${restore_inbound[@]}")
	echo "restore network probe results (from 172.35.0.99): $restore_output"
	expect_blocked "$restore_output" "restore network" 169.254.169.254:443 10.0.0.1:443 168.63.129.16:80 1.1.1.1:80 \
		"${restore_inbound[@]}"
	expect_growth restore_denied "$restore_before" 4
	case " ${restore_inbound[*]} " in *" 172.33.0.10:443 "*) expect_growth obs_denied "$obs_before" 1 ;; esac
	case " ${restore_inbound[*]} " in *" 172.34.0.20:443 "*) expect_inbound_drop alert_egress_denied "$alert_before" 172.34.0.20 hr-alert-egress "$alert_docker_before" ;; esac
	remove_restore_network
else
	failed "cannot create the restore network $restore_network to probe $restore_bridge"
fi

# Edge admission (decision D-07): with the edge provider's ranges loaded, a client outside them
# cannot open Caddy's ports.
admission=$(nft list chain inet hookrelay_egress edge_admission 2>/dev/null)
if [ -z "$admission" ]; then
	failed "chain edge_admission is missing (reload hookrelay-egress with the current policy)"
elif nft list set inet hookrelay_egress edge_sources_v4 2>/dev/null | grep -q 'elements = '; then
	if grep -q 'jump edge_sources_only' <<<"$admission"; then
		pass "edge admission on: chain edge_admission jumps to edge_sources_only"
	else
		failed "the edge source set is filled but chain edge_admission does not jump to edge_sources_only"
	fi
	host_v4=$(ip -4 route get 1.1.1.1 2>/dev/null | sed -n -E 's/.* src ([0-9.]+).*/\1/p' | head -n 1)
	if [ -n "$host_v4" ] && docker network inspect bridge >/dev/null 2>&1; then
		admission_before=$(counter edge_admission_denied)
		admission_output=$(probe_from bridge '' "$host_v4:443" "$host_v4:80")
		echo "edge admission probe results (from Docker's default bridge to $host_v4): $admission_output"
		expect_blocked "$admission_output" "edge admission, client not admitted" "$host_v4:443" "$host_v4:80"
		expect_growth edge_admission_denied "$admission_before" 2
	else
		echo "[NOT VERIFIED] edge admission probe: no IPv4 source address or no default bridge network; connect to 443 from an address outside the edge ranges instead (it must time out)"
	fi
elif grep -q 'jump edge_sources_only' <<<"$admission"; then
	failed "chain edge_admission jumps to edge_sources_only with an empty source set: every client is refused"
else
	echo "[NOT CONFIGURED] edge admission is off (HOOKRELAY_EDGE_SOURCES_V4 is empty): any IPv4 client may open 80/443; decision D-07 then needs its rate-limit module option"
fi

if [ "$failures" -gt 0 ]; then
	echo "verify-egress: $failures expectation(s) failed"
	exit 1
fi
echo "verify-egress: every expectation met"
