#!/usr/bin/env bash
# Idempotent post-start configuration of realm hookrelay (step A.1 of docs/AUTH_PLAN.md, ADR-028).
# Run as root on the beta host after the first start of Keycloak, after every client-secret rotation
# and after a change of the SMTP settings (docs/runbooks/keycloak-operations.md):
#
#   sudo deploy/keycloak/bin/configure-realm.sh --admin-user NAME
#
# It signs in with a master-realm administrator and, through kcadm.sh inside the keycloak container:
#   - sets the client secrets of hookrelay-dashboard and hookrelay-backend-admin from the files
#     keycloak-dashboard-client-secret and hookrelay.console.keycloak-admin.client-secret of
#     HOOKRELAY_SECRETS_DIR, piped as a JSON document on standard input (never a command-line argument);
#   - grants the service account of hookrelay-backend-admin exactly realm-management/manage-users and
#     realm-management/view-users, removing any other realm-management role;
#   - disables direct access grants on realm hookrelay's built-in admin-cli client;
#   - removes offline_access from the default role default-roles-hookrelay (Keycloak's import adds
#     it back while it creates the built-in offline_access client scope, so the realm file cannot);
#   - sets the per-user cooldown between two emails of the Verify Email and Update Email required
#     actions to 120 seconds (config emailResendCooldownSeconds of Keycloak 26.8.2, default 30; AUTH_PLAN
#     D-A19, abuse path "verification resend" and "email change"), whatever the SMTP setting, so a realm
#     that predates the setting gets it too (the realm file carries it for a new realm);
#   - with KEYCLOAK_SMTP_ENABLED=true sets the realm's SMTP server from KEYCLOAK_SMTP_HOST, _PORT,
#     _FROM, _USER and the optional _REPLY_TO of deploy/.env.prod, and turns "Forgot password" on; with
#     false it clears the SMTP server and turns "Forgot password" off, because a reset email could not
#     be sent (question Q-A03: Resend's relay, decisions D-A19 to D-A26; SMTP on the beta and staging);
#   - sets the frontend URL of realm master, and of no other realm, to the operator's end of the SSH
#     tunnel, http://localhost:8081 (KC_HOSTNAME_ADMIN of deploy/compose.prod.yml). KC_HOSTNAME_ADMIN moves
#     only the admin console's files and API calls; its sign-in uses the frontend URL of realm master,
#     which was the public sign-in host, where Caddy answers 404 for that realm (R9.2-GD3-GA2-ADMIN-URL).
#     The issuer of realm master follows; realm hookrelay keeps its public URL and issuer.
#
# SMTP settings (Keycloak 26.8.2 smtpServer). The host and port must be the pinned relay below
# (smtp.resend.com, 465): implicit TLS (ssl=true, starttls=false), the only port the host policy allows
# Keycloak; authentication is always on. The password is the vault
# reference ${vault.smtp-password} (decision D-A22): Keycloak reads the key from the file
# /run/secrets/keycloak-vault/hookrelay_smtp-password that deploy/compose.smtp.yml mounts, so the key is
# in neither the realm, the database nor its backups; the script never reads it. Keycloak's SMTP client
# takes its TLS socket factory from Keycloak's trust store and verifies the server's host name unless
# the server option tls-hostname-verifier is ANY, which HookRelay never sets (scripts/verify-compose-prod.py
# refuses it). The script refuses SMTP while the running image still trusts eMudhra (decision D-A21).
# The sender's display name is senders.fromName of the brand registry (brand/brand.json,
# HOOKRELAY_BRAND_FILE), the same name the backend's email uses.
#
# Every kcadm.sh call passes --config /tmp/kcadm.config: the container's root file system is read-only
# and /tmp is its tmpfs. The file holds the administrator's tokens and is deleted on exit.
#
# The administrator's password. On a terminal, kcadm.sh itself prompts for it (docker compose exec
# with a TTY), so this script never sees it. Without a terminal (automation, the CI smoke of
# scripts/verify-compose-prod.py) it is read from standard input and handed to kcadm.sh in the exec
# environment as KC_CLI_PASSWORD, kcadm.sh's documented alternative: kcadm.sh 26.8.2 refuses a
# password on standard input without a console. It is never a command-line argument.
#
# Environment: HOOKRELAY_ENV_FILE (default deploy/.env.prod), HOOKRELAY_COMPOSE (default
# "docker compose --env-file <env file> -f deploy/compose.prod.yml"), HOOKRELAY_BRAND_FILE (default
# brand/brand.json of this checkout, the brand registry: its senders.fromName is the SMTP sender's
# display name). Prints names, never values.
set -euo pipefail
set +o xtrace

deploy_dir=$(cd "$(dirname "$0")/../.." && pwd)
env_file=${HOOKRELAY_ENV_FILE:-$deploy_dir/.env.prod}
read -r -a compose <<<"${HOOKRELAY_COMPOSE:-docker compose --env-file $env_file -f $deploy_dir/compose.prod.yml}"
config=/tmp/kcadm.config
realm=hookrelay
brand_file=${HOOKRELAY_BRAND_FILE:-$deploy_dir/../brand/brand.json}
scripts_dir=$deploy_dir/../scripts
# The only SMTP relay Keycloak may use (AUTH_PLAN D-A23) and its implicit-TLS port, the only one the host
# policy allows Keycloak (D-A25); deploy/bin/deploy.sh pins the same pair and
# scripts/verify-compose-prod.py requires the two pins to agree.
readonly smtp_relay_host=smtp.resend.com
readonly smtp_relay_port=465
# The file vault of deploy/compose.smtp.yml: KC_VAULT_DIR and the realm's file ${realm}_smtp-password.
vault_file=/run/secrets/keycloak-vault/hookrelay_smtp-password
admin_user=
# Seconds between two emails of one user's Verify Email and Update Email actions (the realm file and
# scripts/check-keycloak-realm.py carry the same value).
email_resend_cooldown=120
# The admin console through the SSH tunnel: KC_HOSTNAME_ADMIN of deploy/compose.prod.yml (the unit tests
# require the two to agree).
readonly admin_console_url=http://localhost:8081

fail() {
	echo "configure-realm: $*" >&2
	exit 1
}

note() {
	echo "configure-realm: $*"
}

while [ $# -gt 0 ]; do
	case "$1" in
	--admin-user)
		[ $# -ge 2 ] && [ -n "$2" ] || fail "--admin-user needs the name of a master-realm administrator"
		admin_user=$2
		shift 2
		;;
	*) echo "usage: configure-realm.sh --admin-user NAME" >&2; exit 2 ;;
	esac
done
[ -n "$admin_user" ] || { echo "usage: configure-realm.sh --admin-user NAME" >&2; exit 2; }
[[ $admin_user =~ ^[A-Za-z0-9._@-]{1,64}$ ]] || fail "--admin-user is not a user name"
[ -f "$env_file" ] || fail "$env_file is missing"

setting() { sed -n -E "s/^$1=(.*)$/\1/p" "$env_file" | tail -n 1; }
secrets_dir=$(setting HOOKRELAY_SECRETS_DIR)
smtp_enabled=$(setting KEYCLOAK_SMTP_ENABLED)
smtp_enabled=${smtp_enabled:-false}
[[ $smtp_enabled =~ ^(true|false)$ ]] || fail "KEYCLOAK_SMTP_ENABLED must be true or false"
[ -d "$secrets_dir" ] || fail "HOOKRELAY_SECRETS_DIR $secrets_dir is not a directory"
for name in keycloak-dashboard-client-secret hookrelay.console.keycloak-admin.client-secret; do
	LC_ALL=C grep -Eqx '[A-Za-z0-9_-]{43,}' "$secrets_dir/$name" 2>/dev/null ||
		fail "secret file $name is missing or not 43 or more base64url characters (render-secrets.sh)"
done

kcadm() { "${compose[@]}" exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@" --config "$config"; }
cleanup() { "${compose[@]}" exec -T keycloak rm -f "$config" >/dev/null 2>&1 || true; }
trap cleanup EXIT

# JSON documents built from secret files by python3, so no value passes through a shell variable or
# an argument list; kcadm.sh reads them on standard input (-f -). A client update needs --merge (kcadm.sh
# merges by default only without --file): the client policy of hookrelay-dashboard refuses a partial
# representation without its PKCE attribute.
secret_document() { # file -> {"secret": "<content>"}
	python3 -c 'import json, sys; print(json.dumps({"secret": open(sys.argv[1], encoding="utf-8").read().rstrip("\n")}))' "$1"
}

sign_in=(/opt/keycloak/bin/kcadm.sh config credentials --config "$config" --server http://localhost:8080
	--realm master --user "$admin_user")
if [ -t 0 ]; then
	"${compose[@]}" exec keycloak "${sign_in[@]}" || fail "sign-in as $admin_user failed"
else
	IFS= read -r KC_CLI_PASSWORD || true
	[ -n "$KC_CLI_PASSWORD" ] || fail "no administrator password on standard input"
	export KC_CLI_PASSWORD
	"${compose[@]}" exec -T -e KC_CLI_PASSWORD keycloak "${sign_in[@]}" </dev/null >/dev/null ||
		{ unset KC_CLI_PASSWORD; fail "sign-in as $admin_user failed"; }
	unset KC_CLI_PASSWORD
fi
note "signed in as $admin_user (master realm)"

client_id_of() { # clientId -> internal id
	local id
	id=$(kcadm get clients -r "$realm" -q "clientId=$1" --fields id --format csv --noquotes | tr -d '\r')
	[[ $id =~ ^[0-9a-f-]{36}$ ]] || fail "client $1 not found exactly once in realm $realm"
	printf '%s' "$id"
}

dashboard=$(client_id_of hookrelay-dashboard)
backend_admin=$(client_id_of hookrelay-backend-admin)
admin_cli=$(client_id_of admin-cli)

secret_document "$secrets_dir/keycloak-dashboard-client-secret" | kcadm update "clients/$dashboard" -r "$realm" --merge -f -
note "set the client secret of hookrelay-dashboard (keycloak-dashboard-client-secret)"
secret_document "$secrets_dir/hookrelay.console.keycloak-admin.client-secret" | kcadm update "clients/$backend_admin" -r "$realm" --merge -f -
note "set the client secret of hookrelay-backend-admin (hookrelay.console.keycloak-admin.client-secret)"

service_account=service-account-hookrelay-backend-admin
# Captured first, so a failing kcadm.sh stops the script (set -e) instead of reading as "no roles": a
# command substitution in a for list hides its status (PR #48 review, comment 23).
granted=$(kcadm get-roles -r "$realm" --uusername "$service_account" --cclientid realm-management --fields name --format csv --noquotes | tr -d '\r')
for role in $granted; do
	case "$role" in
	manage-users | view-users) ;;
	*)
		kcadm remove-roles -r "$realm" --uusername "$service_account" --cclientid realm-management --rolename "$role"
		note "removed realm-management/$role from $service_account"
		;;
	esac
done
kcadm add-roles -r "$realm" --uusername "$service_account" --cclientid realm-management \
	--rolename manage-users --rolename view-users
note "$service_account holds exactly realm-management/manage-users and realm-management/view-users"

kcadm update "clients/$admin_cli" -r "$realm" -s directAccessGrantsEnabled=false
note "admin-cli of realm $realm: direct access grants disabled"

# The same for the default roles: an if condition hides a failing kcadm.sh as well.
default_roles=$(kcadm get-roles -r "$realm" --rname "default-roles-$realm" --fields name --format csv --noquotes | tr -d '\r')
if grep -qx offline_access <<<"$default_roles"; then
	kcadm remove-roles -r "$realm" --rname "default-roles-$realm" --rolename offline_access
fi
note "default-roles-$realm grants no offline_access"

# -s merges into the action's existing config, so any other key of it stays.
for action in VERIFY_EMAIL UPDATE_EMAIL; do
	kcadm update "authentication/required-actions/$action/config" -r "$realm" \
		-s "config.emailResendCooldownSeconds=$email_resend_cooldown"
done
note "Verify Email and Update Email resend no sooner than ${email_resend_cooldown} s after the last email of a user"

if [ "$smtp_enabled" = true ]; then
	smtp_host=$(setting KEYCLOAK_SMTP_HOST)
	smtp_port=$(setting KEYCLOAK_SMTP_PORT)
	smtp_from=$(setting KEYCLOAK_SMTP_FROM)
	smtp_user=$(setting KEYCLOAK_SMTP_USER)
	smtp_reply_to=$(setting KEYCLOAK_SMTP_REPLY_TO)
	address='^[A-Za-z0-9._%+-]+@[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$'
	placeholder='(^|\.)(example\.(com|net|org)|invalid|example|localhost|test)$'
	[ "$smtp_host" = "$smtp_relay_host" ] || fail "KEYCLOAK_SMTP_HOST must be $smtp_relay_host, the pinned relay (decision D-A23)"
	[ "$smtp_port" = "$smtp_relay_port" ] ||
		fail "KEYCLOAK_SMTP_PORT must be $smtp_relay_port (implicit TLS): the host policy allows Keycloak no other port"
	[[ $smtp_from =~ $address ]] || fail "KEYCLOAK_SMTP_FROM is not an email address"
	[[ ! ${smtp_from#*@} =~ $placeholder ]] || fail "KEYCLOAK_SMTP_FROM is still a placeholder"
	if [ -n "$smtp_reply_to" ]; then
		[[ $smtp_reply_to =~ $address ]] || fail "KEYCLOAK_SMTP_REPLY_TO is not an email address"
		[[ ! ${smtp_reply_to#*@} =~ $placeholder ]] || fail "KEYCLOAK_SMTP_REPLY_TO is still a placeholder"
	fi
	[ -n "$smtp_user" ] || fail "KEYCLOAK_SMTP_USER is not set"
	[ -s "$secrets_dir/keycloak-smtp-password" ] || fail "secret file keycloak-smtp-password is missing"
	# The relay's key reaches Keycloak only as the vault file of deploy/compose.smtp.yml (decision D-A22):
	# the realm stores the reference ${vault.smtp-password}, never the key, so neither the database nor
	# its dumps and backups hold it. A Keycloak started without the overlay has no such file.
	"${compose[@]}" exec -T keycloak test -s "$vault_file" </dev/null ||
		fail "the running Keycloak has no vault file $vault_file: deploy with KEYCLOAK_SMTP_ENABLED=true first (deploy/bin/deploy.sh adds deploy/compose.smtp.yml)"
	# The running image must trust no eMudhra root (decision D-A21, CVE-2026-91403, the trust edit of
	# deploy/keycloak/Dockerfile, which also blocks the cross-certified eMudhra intermediates in the same
	# step): checked inside the container, so an older image never gets SMTP. A listing that fails or
	# holds no entry stops the script.
	truststore=$("${compose[@]}" exec -T keycloak keytool -list -v -cacerts -storepass changeit </dev/null) ||
		fail "cannot list the Java trust store of the running Keycloak"
	grep -q 'trustedCertEntry' <<<"$truststore" || fail "the Java trust store of the running Keycloak lists no certificate"
	if grep -q -i -E '^(Owner|Issuer): .*(emudhra|emsign)' <<<"$truststore"; then
		fail "the running Keycloak image still trusts eMudhra (CVE-2026-91403): deploy a release built with the trust edit of deploy/keycloak/Dockerfile before SMTP"
	fi
	note "the running Keycloak trusts no eMudhra root"
	# Port 465 is implicit TLS: TLS from the first byte, no STARTTLS step an on-path attacker could strip.
	# The sender's display name is the brand registry's senders.fromName (validated against
	# brand/brand.schema.json), the same name the backend's email uses.
	python3 - "$scripts_dir" "$brand_file" "$smtp_host" "$smtp_port" "$smtp_from" "$smtp_user" "$smtp_reply_to" <<'PY' |
import json, sys
scripts, brand_file, host, port, sender, user, reply_to = sys.argv[1:]
sys.path.insert(0, scripts)
import brand_registry
try:
    display_name = brand_registry.load_brand(brand_file)['senders']['fromName']
except brand_registry.BrandError as error:
    sys.exit(f'configure-realm: the brand registry is invalid: {error}')
server = {'host': host, 'port': port, 'from': sender, 'fromDisplayName': display_name, 'auth': 'true',
          'user': user, 'password': '${vault.smtp-password}', 'ssl': 'true', 'starttls': 'false'}
if reply_to:
    server['replyTo'] = reply_to
print(json.dumps({'smtpServer': server, 'resetPasswordAllowed': True}))
PY
		kcadm update "realms/$realm" -f -
	note "SMTP server of realm $realm set to $smtp_host:$smtp_port, implicit TLS (password: the vault reference \${vault.smtp-password}); forgot password on"
else
	printf '%s\n' '{"smtpServer": {}, "resetPasswordAllowed": false}' | kcadm update "realms/$realm" -f -
	note "SMTP is off (KEYCLOAK_SMTP_ENABLED=false): realm $realm sends no email; forgot password off"
fi
# Last: when the value changes, the issuer of realm master changes with it, and Keycloak refuses this
# session's token from then on (401). -s merges into the realm's attributes, so the others stay.
kcadm update realms/master -s "attributes.frontendUrl=$admin_console_url"
note "realm master: frontend URL $admin_console_url (the admin console through the SSH tunnel); realm $realm keeps its public URL"
note "realm $realm configured"
