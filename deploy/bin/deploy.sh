#!/usr/bin/env bash
# Deploys deploy/compose.prod.yml on the beta host (remediation step R8.3, ADR-024; deploy/README.md).
#
#   sudo deploy/bin/deploy.sh            check everything, pull by digest, start, smoke, record
#   sudo deploy/bin/deploy.sh --check    check the environment file, the secrets and the host policy only
#   sudo HOOKRELAY_IMAGE=<reference> deploy/bin/deploy.sh
#                                        deploy another release: roll forward, or roll back (schema
#                                        rules: docs/runbooks/deploy-rollback-rollforward.md)
#
# Release records. A successful deployment writes its image to deploy/.last-good and moves the one
# before it to deploy/.last-good.previous: rolling back a successful deployment redeploys
# .last-good.previous. A failed deployment records nothing, so .last-good still names the release
# that was running before it; from the moment containers are replaced, every failure prints the
# exact command that redeploys it.
#
# Environment:
#   HOOKRELAY_ENV_FILE           the deployment variables (default deploy/.env.prod)
#   HOOKRELAY_IMAGE              overrides the file's image reference (rollback, roll-forward)
#   HOOKRELAY_REQUIRE_SIGNATURE  true: cosign must verify the image signature and SBOM attestation of
#                                the release workflow before anything starts (paid production)
# Every other deployment variable comes from the environment file only, and Compose uses exactly the
# values checked here:
#   - the file holds only comments and plain KEY=VALUE lines, each key one of deploy/.env.prod.example
#     and set at most once; export prefixes, indentation, "KEY: value", quotes, spaces, $ and inline
#     comments are refused, because Compose's env-file parser reads them differently;
#   - Compose runs with a scrubbed environment (PATH, HOME and the checked HOOKRELAY_IMAGE), because
#     it prefers exported shell variables over --env-file;
#   - before anything starts, Compose's interpolation environment must equal the checked values.
# DOCKER_HOST and DOCKER_CONTEXT are refused in the shell: the checks are of this host.
#
# Every check runs before the first container changes; a failure exits non-zero and prints what to
# fix, never a secret value. The script never edits the environment file or the secrets.
set -euo pipefail

deploy_dir=$(cd "$(dirname "$0")/.." && pwd)
repository=$(dirname "$deploy_dir")
env_file=${HOOKRELAY_ENV_FILE:-$deploy_dir/.env.prod}
compose_file=$deploy_dir/compose.prod.yml
last_good=$deploy_dir/.last-good
check_only=false
case "${1:-}" in
'') ;;
--check) check_only=true ;;
*) echo "usage: deploy.sh [--check]" >&2; exit 2 ;;
esac

# Secret files of compose.prod.yml; each is root-owned, mode 0444, inside a root-owned 0700 directory.
secret_files=(hookrelay.signing.encryption-key spring.datasource.password spring.rabbitmq.password
	postgres-superuser-password rabbitmq-application-password.conf)
required_settings=(HOOKRELAY_IMAGE HOOKRELAY_PUBLIC_HOST ACME_EMAIL HOOKRELAY_SECRETS_DIR SIGNING_KEY_VERSION
	FANOUT_ENABLED DELIVERY_DISPATCHER_ENABLED RETENTION_ENABLED HOOKRELAY_ENVIRONMENT)
# Rule CFG-08 of the production configuration guard refuses these passwords as well.
forbidden_passwords='^(local_only_change_me|guest|postgres|hookrelay)$'

fail() {
	echo "deploy: $*" >&2
	exit 1
}

note() {
	echo "deploy: $*"
}

mode_of() { stat -c '%a' "$1"; }
owner_of() { stat -c '%u' "$1"; }

# KEY=VALUE of the environment file (check_environment_syntax makes the line format unambiguous),
# read without shell evaluation; HOOKRELAY_IMAGE may be overridden by the caller's environment, and
# compose() passes exactly this value on.
setting() {
	if [ "$1" = HOOKRELAY_IMAGE ] && [ -n "${HOOKRELAY_IMAGE:-}" ]; then
		printf '%s' "$HOOKRELAY_IMAGE"
		return
	fi
	sed -n -E "s/^$1=(.*)$/\1/p" "$env_file" | tail -n 1
}

# Blank lines, comments from the first column, and KEY=VALUE lines whose key is a variable of
# deploy/.env.prod.example (so no COMPOSE_* or DOCKER_* setting), each key once, with a value of
# letters, digits and . _ : / @ + - only. Compose would read anything else differently from setting().
check_environment_syntax() {
	local allowed seen=' ' line number=0 key
	allowed=" $(sed -n -E 's/^([A-Z][A-Z0-9_]*)=.*$/\1/p' "$deploy_dir/.env.prod.example" | tr '\n' ' ')"
	while IFS= read -r line || [ -n "$line" ]; do
		number=$((number + 1))
		[[ $line =~ ^([[:blank:]]*|#.*)$ ]] && continue
		[[ $line =~ ^([A-Z][A-Z0-9_]*)=[A-Za-z0-9._:/@+-]*$ ]] ||
			fail "$env_file line $number is not a plain KEY=VALUE line (no export, indentation, quotes, spaces, \$ or inline comments)"
		key=${BASH_REMATCH[1]}
		[[ $allowed == *" $key "* ]] ||
			fail "$env_file line $number: $key is not a variable of deploy/.env.prod.example (Compose and Docker settings are refused)"
		[[ $seen != *" $key "* ]] || fail "$env_file line $number: $key is set a second time"
		seen="$seen$key "
	done <"$env_file"
}

check_environment_file() {
	[ -f "$env_file" ] && [ ! -L "$env_file" ] || fail "$env_file is missing (copy deploy/.env.prod.example and fill it in)"
	[ "$(owner_of "$env_file")" = 0 ] || fail "$env_file must be owned by root"
	[ $((8#$(mode_of "$env_file") & 8#022)) -eq 0 ] || fail "$env_file must not be writable by group or others (chmod 0600)"
	check_environment_syntax
	local name value
	for name in "${required_settings[@]}"; do
		value=$(setting "$name")
		[ -n "$value" ] || fail "$name is not set in $env_file"
	done
	for name in FANOUT_ENABLED DELIVERY_DISPATCHER_ENABLED RETENTION_ENABLED; do
		[[ $(setting "$name") =~ ^(true|false)$ ]] || fail "$name must be true or false"
	done
	if [ "$(setting FANOUT_ENABLED)" = true ]; then
		[ "$(setting FANOUT_ROLLOUT_REVIEWED)" = true ] || fail "FANOUT_ENABLED=true requires FANOUT_ROLLOUT_REVIEWED=true"
		[[ $(setting FANOUT_ACCEPT_EVENTS_FROM) =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+Z$ ]] ||
			fail "FANOUT_ENABLED=true requires FANOUT_ACCEPT_EVENTS_FROM, a UTC instant such as 2026-12-01T00:00:00Z"
	fi
	local host email image
	host=$(setting HOOKRELAY_PUBLIC_HOST)
	email=$(setting ACME_EMAIL)
	image=$(setting HOOKRELAY_IMAGE)
	[[ $host =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ ]] ||
		fail "HOOKRELAY_PUBLIC_HOST must be a lower-case DNS name"
	if [[ $host =~ (^|\.)(example\.(com|net|org)|invalid|example|localhost)$ ]]; then
		fail "HOOKRELAY_PUBLIC_HOST is still a placeholder"
	fi
	[[ $email =~ ^[^@[:space:]]+@[^@[:space:]]+\.[^@[:space:]]+$ ]] || fail "ACME_EMAIL is not an e-mail address"
	if [[ $email =~ @example\.(com|net|org)$ ]]; then
		fail "ACME_EMAIL is still a placeholder"
	fi
	if [[ $image =~ @sha256:0{64}$ ]]; then
		fail "HOOKRELAY_IMAGE is still the placeholder digest (use the release's image-digest.txt)"
	fi
	python3 "$repository/scripts/check-image-pins.py" --reference "$image" >/dev/null ||
		fail "HOOKRELAY_IMAGE is not pinned by digest: $image"
}

check_secrets() {
	local directory name path
	directory=$(setting HOOKRELAY_SECRETS_DIR)
	[ -d "$directory" ] && [ ! -L "$directory" ] || fail "HOOKRELAY_SECRETS_DIR $directory is not a directory"
	[ "$(owner_of "$directory")" = 0 ] || fail "$directory must be owned by root"
	[ "$(mode_of "$directory")" = 700 ] || fail "$directory must have mode 0700 (it is $(mode_of "$directory"))"
	for name in "${secret_files[@]}"; do
		path=$directory/$name
		[ -f "$path" ] && [ ! -L "$path" ] || fail "secret file $name is missing (deploy/README.md, Secrets)"
		[ -s "$path" ] || fail "secret file $name is empty"
		[ "$(owner_of "$path")" = 0 ] || fail "secret file $name must be owned by root"
		# Bind-mounted into containers that run as non-root users; the 0700 directory keeps other
		# host users out (Compose ignores uid, gid and mode for file secrets).
		[ "$(mode_of "$path")" = 444 ] || fail "secret file $name must have mode 0444 (it is $(mode_of "$path"))"
	done
	local key_bytes database broker superuser
	key_bytes=$(tr -d '\n' <"$directory/hookrelay.signing.encryption-key" | base64 -d 2>/dev/null | wc -c | tr -d ' ')
	[ "$key_bytes" = 32 ] || fail "hookrelay.signing.encryption-key must be standard base64 of 32 bytes (openssl rand -base64 32)"
	database=$(tr -d '\n' <"$directory/spring.datasource.password")
	broker=$(tr -d '\n' <"$directory/spring.rabbitmq.password")
	superuser=$(tr -d '\n' <"$directory/postgres-superuser-password")
	for name in spring.datasource.password spring.rabbitmq.password postgres-superuser-password; do
		local value
		value=$(tr -d '\n' <"$directory/$name")
		[[ $value =~ ^[A-Za-z0-9]{32,}$ ]] || fail "$name must be at least 32 letters or digits (openssl rand -hex 32)"
		if [[ $value =~ $forbidden_passwords ]]; then
			fail "$name is a local or default password"
		fi
	done
	[ "$database" != "$superuser" ] || fail "postgres-superuser-password must differ from spring.datasource.password"
	[ "$(cat "$directory/rabbitmq-application-password.conf")" = "default_pass = $broker" ] ||
		fail "rabbitmq-application-password.conf must be the single line 'default_pass = <spring.rabbitmq.password>'"
}

check_host_policy() {
	nft list table inet hookrelay_egress >/dev/null 2>&1 ||
		fail "the host firewall is not loaded (deploy/egress, systemctl status hookrelay-egress); refusing to deploy without it"
	if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
		systemctl is-active --quiet hookrelay-egress.service || fail "hookrelay-egress.service is not active"
	fi
}

verify_signature() {
	local image identity
	image=$(setting HOOKRELAY_IMAGE)
	command -v cosign >/dev/null 2>&1 || fail "HOOKRELAY_REQUIRE_SIGNATURE=true needs cosign (docs/release-process.md)"
	identity='^https://github\.com/Lord-Lava/hookrelay/\.github/workflows/release\.yml@refs/tags/v[0-9]+\.[0-9]+\.[0-9]+$'
	cosign verify --certificate-identity-regexp "$identity" \
		--certificate-oidc-issuer https://token.actions.githubusercontent.com "$image" >/dev/null ||
		fail "cosign could not verify the signature of $image"
	cosign verify-attestation --type cyclonedx --certificate-identity-regexp "$identity" \
		--certificate-oidc-issuer https://token.actions.githubusercontent.com "$image" >/dev/null ||
		fail "cosign could not verify the SBOM attestation of $image"
	note "signature and SBOM attestation of $image verified"
}

# Compose resolves an exported shell variable before the --env-file value, for every variable, so it
# runs with a scrubbed environment: the environment file and the checked image reference ($image,
# set after check_environment_file) are its only inputs.
compose() {
	env -i PATH="$PATH" HOME="${HOME:-/root}" HOOKRELAY_IMAGE="$image" \
		docker compose --env-file "$env_file" -f "$compose_file" "$@"
}

# Compose's interpolation environment must hold exactly the checked value of every setting of the
# environment file, the checked image reference and the project name of compose.prod.yml: no
# difference between setting() and Compose's own parsing can reach the deployment.
check_compose_environment() {
	local resolved name expected project
	resolved=$(compose config --environment) || fail "docker compose cannot read $compose_file with $env_file"
	project=$(sed -n -E 's/^name:[[:space:]]*([a-z0-9_-]+)[[:space:]]*$/\1/p' "$compose_file")
	[ -n "$project" ] || fail "$compose_file sets no project name"
	for name in $(sed -n -E 's/^([A-Z][A-Z0-9_]*)=.*$/\1/p' "$env_file") HOOKRELAY_IMAGE COMPOSE_PROJECT_NAME; do
		case $name in
		HOOKRELAY_IMAGE) expected=$image ;;
		COMPOSE_PROJECT_NAME) expected=$project ;;
		*) expected=$(setting "$name") ;;
		esac
		[ "$(printf '%s\n' "$resolved" | sed -n "s/^$name=//p")" = "$expected" ] ||
			fail "Compose resolves $name differently from the value checked in $env_file; refusing to deploy"
	done
}

# Prints, after a failure once containers were replaced, the command that redeploys the release
# recorded in deploy/.last-good (the one that was running before this deployment).
release_started=false
rollback_hint() {
	local status=$? recorded
	if [ "$status" -ne 0 ] && $release_started; then
		recorded=$(cat "$last_good" 2>/dev/null || true)
		if [ -n "$recorded" ]; then
			echo "deploy: $image was not recorded; redeploy the release that was running before it with:" >&2
			echo "deploy:   HOOKRELAY_IMAGE=$recorded $deploy_dir/bin/deploy.sh" >&2
		else
			echo "deploy: no earlier release is recorded in $last_good (first deployment): fix the cause and deploy again" >&2
		fi
	fi
}

smoke() { # the public edge answers 401 with HSTS for the API and 404 for Actuator
	local host deadline status headers
	host=$(setting HOOKRELAY_PUBLIC_HOST)
	deadline=$((SECONDS + 180))
	while :; do
		headers=$(curl --silent --show-error --max-time 10 --resolve "$host:443:127.0.0.1" \
			--dump-header - --output /dev/null "https://$host/v1/endpoints" 2>/dev/null || true)
		status=$(printf '%s\n' "$headers" | sed -n -E '1s#^HTTP/[0-9.]+ ([0-9]{3}).*#\1#p')
		[ "$status" = 401 ] && break
		[ $SECONDS -lt $deadline ] || fail "https://$host/v1/endpoints answered '${status:-no response}', expected 401 (certificate issuance, DNS, ports 80/443?)"
		sleep 3
	done
	printf '%s\n' "$headers" | grep -qi '^strict-transport-security: max-age=' || fail "no Strict-Transport-Security header at the edge"
	status=$(curl --silent --max-time 10 --resolve "$host:443:127.0.0.1" --output /dev/null \
		--write-out '%{http_code}' "https://$host/actuator/health" || true)
	[ "$status" = 404 ] || fail "https://$host/actuator/health answered $status, expected 404"
	note "smoke passed: https://$host/v1/endpoints 401 with HSTS (publicly trusted certificate), /actuator/health 404"
}

[ "$(id -u)" -eq 0 ] || fail "run as root: the secrets directory is readable by root only"
[ -z "${DOCKER_HOST:-}${DOCKER_CONTEXT:-}" ] ||
	fail "unset DOCKER_HOST and DOCKER_CONTEXT: deploy.sh checks this host's secrets and firewall and deploys to this host's Docker"
exec 9>/run/lock/hookrelay-deploy.lock
flock -n 9 || fail "another deployment is running"

check_environment_file
image=$(setting HOOKRELAY_IMAGE)
check_secrets
check_host_policy
compose config --quiet
check_compose_environment
note "environment, secrets, host firewall and Compose configuration are valid"
if $check_only; then
	exit 0
fi

if [ "${HOOKRELAY_REQUIRE_SIGNATURE:-false}" = true ]; then
	verify_signature
fi
compose pull --quiet
trap rollback_hint EXIT
release_started=true
compose up --detach --wait --wait-timeout 300 --remove-orphans ||
	fail "the stack did not become healthy; inspect 'docker compose ... ps' and the logs"

# Queue bounds of config/rabbitmq/definitions.json (ADR-021 addendum), imported through the Erlang
# cookie inside the container: the application user has no management permission.
compose exec -T rabbitmq rabbitmqctl -q import_definitions /etc/rabbitmq/definitions.json
policies=$(compose exec -T rabbitmq rabbitmqctl -q list_policies -p / --no-table-headers)
for policy in hookrelay-events hookrelay-dlq; do
	printf '%s\n' "$policies" | grep -q "$policy" || fail "broker policy $policy is not applied"
done
note "broker policies hookrelay-events and hookrelay-dlq applied"

smoke

running=$(docker inspect --format '{{.Image}}' "$(compose ps --quiet backend)")
previous=$(cat "$last_good" 2>/dev/null || true)
if [ -n "$previous" ] && [ "$previous" != "$image" ]; then
	printf '%s\n' "$previous" >"$last_good.previous"
fi
printf '%s\n' "$image" >"$last_good"
release_started=false
note "deployed $image (image $running); recorded in $last_good"
if [ -s "$last_good.previous" ]; then
	note "to roll this deployment back: HOOKRELAY_IMAGE=$(cat "$last_good.previous") $deploy_dir/bin/deploy.sh"
fi
