#!/usr/bin/env bash
# Deploys deploy/compose.prod.yml on the beta host (remediation step R8.3, ADR-024; deploy/README.md).
#
#   sudo deploy/bin/deploy.sh            check everything, pull by digest, start, smoke, record
#   sudo deploy/bin/deploy.sh --check    check the environment file, the secrets and the host policy only
#   sudo deploy/bin/deploy.sh --recreate-backend
#                                        as the first form, but recreate the backend container even if
#                                        Compose sees no change: after deploy/bin/render-secrets.sh
#                                        changed only backend secret files, which a container reads when it
#                                        starts (docs/secrets.md, step R8.4)
#   sudo deploy/bin/deploy.sh --recreate-frontend
#                                        as the first form, but recreate the dashboard (frontend) container
#                                        even if Compose sees no change: after a rotation of
#                                        keycloak-dashboard-client-secret, which the dashboard reads when it
#                                        starts (docs/runbooks/keycloak-operations.md); waits for its /healthz
#                                        health check, and the smoke for /healthz through Caddy
#   sudo deploy/bin/deploy.sh --recreate-postgres
#                                        recreate only postgres and leave the backend release records
#                                        unchanged: after deploy/bin/render-secrets.sh
#                                        changed backup credentials (pgbackrest-repo1-azure-key or
#                                        pgbackrest-repo1-cipher-pass), which the container renders at
#                                        start into /run/pgbackrest/pgbackrest.conf (docs/secrets.md, R8.5)
#   sudo deploy/bin/deploy.sh --recreate-keycloak
#                                        recreate only keycloak (and update role keycloak's password first):
#                                        after deploy/bin/render-secrets.sh changed keycloak-db-password,
#                                        which Keycloak reads from keycloak.conf when it starts (step A.1,
#                                        docs/runbooks/keycloak-operations.md). Every other form refuses
#                                        while the running Keycloak started with another keycloak.conf
#   sudo deploy/bin/deploy.sh --rollback
#                                        redeploy the release before the current one
#                                        (deploy/.last-good.previous); refused when none is recorded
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
#   HOOKRELAY_REQUIRE_SIGNATURE  true: cosign must verify the signature and SBOM attestation of the
#                                release workflow for both HookRelay images, the backend and the
#                                dashboard (frontend), before anything starts (paid production)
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
# fix, never a secret value. The script never edits the environment file or the secrets. The PostgreSQL
# volume is the external volume HOOKRELAY_PG_VOLUME names, which must exist (deploy/README.md,
# Mandatory upgrade; scripts/backup/restore-host.sh switches it after a restore).
#
# Secrets in memory only (step R8.4b, ADR-025): HOOKRELAY_SECRETS_DIR must be on tmpfs, no unencrypted
# swap may be active and no age identity may be on a disk of the host (deploy/bin/check-secret-storage.py).
# After every boot the directory is empty and the host is locked: deploy/bin/unlock.sh renders it from
# the identity on standard input and then runs this script, which records the unlock on success
# (deploy/bin/host-state.py mark-unlocked; the scheduled jobs refuse to run until then).
#
# Keycloak (step A.1 of docs/AUTH_PLAN.md, ADR-028): before `up` the script renders the realm import
# file (deploy/keycloak/bin/render-realm.py, into HOOKRELAY_RUNTIME_DIR), starts PostgreSQL and runs
# deploy/postgres/bin/ensure-keycloak-database.sh (role and database keycloak; a rotated password takes
# effect). With KEYCLOAK_SMTP_ENABLED=true it adds deploy/compose.smtp.yml, unless a Trivy exception of
# deploy/keycloak/trivyignore.yaml still rests on Keycloak having no Internet egress or its SMTP
# re-review still awaits the maintainer's approval. The smoke also
# checks the sign-in host's discovery document and its 404 for the admin console.
#
# Transactional email (docs/EMAIL_PLAN.md Section 12): HOOKRELAY_EMAIL_ENABLED must be true or false;
# with true the script checks the sender, requires the secret file resend-api-key and adds
# deploy/compose.email.yml, which mounts it into the backend.
#
# The dashboard (FRONTEND_PLAN step F.3): HOOKRELAY_FRONTEND_IMAGE must equal the release asset
# deploy/frontend-image-digest.txt (root-owned, like the PostgreSQL and Keycloak digest files), and the
# smoke requires https://<HOOKRELAY_DASHBOARD_HOST>/healthz to answer 200 through Caddy.
#
# Host firewall: the loaded table inet hookrelay_egress must be this checkout's
# deploy/egress/hookrelay-egress.nft (its version marker, load-egress-policy.sh --verify-loaded); after
# an upgrade that changed the policy, `systemctl reload hookrelay-egress` comes first (deploy/README.md).
#
# Monitoring (ADR-040): Prometheus, Alertmanager and Grafana run in every environment. Alert email is
# required (HOOKRELAY_ALERT_RECEIVER=email) except on the staging host, which may route to receivers
# that send nothing (private, with deploy/compose.alert-private.yml; only with
# HOOKRELAY_ENVIRONMENT=staging and a HOOKRELAY_PUBLIC_HOST that is one label under
# staging_domain, api.staging.hook-relay.dev). For email the
# SMTP settings must be valid, the secret files alertmanager-smtp-password, alertmanager-heartbeat-url
# (the Healthchecks.io ping URL of the dead man's switch) and alertmanager-heartbeat-fail-url (that URL
# with /fail, derived by render-secrets.sh; decision 47) present, and the loaded firewall's chain
# alert_smtp_targets must admit the configured port (egress.conf HOOKRELAY_ALERT_SMTP_PORT) and
# alert_heartbeat_targets HTTPS (HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true); no address is resolved or
# compared, so a provider's address change never blocks a deployment or a rollback. The sender must be on
# the environment's notify domain (check_alert_sender). The staging host
# (private) has no dead man's switch: the secret files alertmanager-heartbeat-url and
# alertmanager-heartbeat-fail-url and the heartbeat's HTTPS rule are refused there. Before `up` the
# script renders Alertmanager's configuration
# (deploy/observability/bin/render-alertmanager.py, into HOOKRELAY_RUNTIME_DIR); after it, also after a
# --recreate-* mode, Prometheus and Alertmanager get SIGHUP so a changed configuration or rule file is
# loaded. The smoke requires both reloads to have succeeded after that signal, the three scrape targets
# up, Alertmanager active in Prometheus with the receivers of the selected mode, the always-firing
# HookRelayAlertingHeartbeat active in Alertmanager for the receiver heartbeat only (or, while alert
# email fails, inhibited by HookRelayAlertEmailFailing, which is then active for heartbeat-fail only),
# and Grafana healthy.
#
# Caddy (follow-up of R9.2-D2): after the stack has started, in every mode, the files the running Caddy has
# mounted must equal the checkout's deploy/caddy files (SHA-256); on a difference Caddy is recreated, as
# it reads its configuration only when it starts (apply_caddy_configuration).
#
# Sourced (scripts/test_deploy_script.py), the script defines its functions and returns before the
# main flow.
set -euo pipefail

deploy_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
repository=$(dirname "$deploy_dir")
env_file=${HOOKRELAY_ENV_FILE:-$deploy_dir/.env.prod}
compose_file=$deploy_dir/compose.prod.yml
smtp_file=$deploy_dir/compose.smtp.yml
email_file=$deploy_dir/compose.email.yml
alert_private_file=$deploy_dir/compose.alert-private.yml
# The staging host's DNS zone (ADR-040): HOOKRELAY_ALERT_RECEIVER=private needs a HOOKRELAY_PUBLIC_HOST
# that is exactly one label under it (api.staging.hook-relay.dev).
staging_domain=staging.hook-relay.dev
compose_files=(-f "$compose_file")
postgres_digest_file=$deploy_dir/postgres-image-digest.txt
keycloak_digest_file=$deploy_dir/keycloak-image-digest.txt
frontend_digest_file=$deploy_dir/frontend-image-digest.txt
last_good=$deploy_dir/.last-good
deploy_lock=/run/lock/hookrelay-deploy.lock
systemd_unit_dir=/etc/systemd/system
check_only=false
recreate_backend=false
recreate_frontend=false
recreate_postgres=false
recreate_keycloak=false
rollback=false
case "${1:-}" in
'') ;;
--check) check_only=true ;;
--recreate-backend) recreate_backend=true ;;
--recreate-frontend) recreate_frontend=true ;;
--recreate-postgres) recreate_postgres=true ;;
--recreate-keycloak) recreate_keycloak=true ;;
--rollback) rollback=true ;;
*) echo "usage: deploy.sh [--check | --recreate-backend | --recreate-frontend | --recreate-postgres | --recreate-keycloak | --rollback]" >&2; exit 2 ;;
esac

# Secret files of compose.prod.yml, rendered by render-secrets.sh; each is root-owned, mode 0444,
# inside a root-owned 0700 directory. The retired signing keys are the directory keyring_dir below.
secret_files=(hookrelay.signing.encryption-key spring.datasource.password spring.rabbitmq.password
	postgres-superuser-password rabbitmq-application-password.conf pgbackrest-repo1-azure-key pgbackrest-repo1-cipher-pass
	keycloak.conf keycloak-db-password keycloak-dashboard-client-secret hookrelay.console.keycloak-admin.client-secret
	grafana-admin-password)
keyring_dir=hookrelay.signing.decryption-keys
required_settings=(HOOKRELAY_IMAGE HOOKRELAY_POSTGRES_IMAGE HOOKRELAY_PG_VOLUME HOOKRELAY_BACKUP_AZURE_ACCOUNT HOOKRELAY_PUBLIC_HOST ACME_EMAIL HOOKRELAY_SECRETS_DIR SIGNING_KEY_VERSION
	FANOUT_ENABLED DELIVERY_DISPATCHER_ENABLED RETENTION_ENABLED HOOKRELAY_CONSOLE_ENABLED HOOKRELAY_ENVIRONMENT
	HOOKRELAY_AUTH_HOST HOOKRELAY_DASHBOARD_HOST HOOKRELAY_RUNTIME_DIR KEYCLOAK_IMAGE KEYCLOAK_SMTP_ENABLED
	HOOKRELAY_FRONTEND_IMAGE HOOKRELAY_ALERT_RECEIVER HOOKRELAY_EMAIL_ENABLED)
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

# PostgreSQL's volume is external and named by HOOKRELAY_PG_VOLUME (compose.prod.yml), so that a real
# restore (scripts/backup/restore-host.sh) can switch to a new volume and keep the previous one.
upgrade_hint="deploy/README.md, Mandatory upgrade: a host deployed before this setting uses the volume Compose created, HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data"
check_postgres_volume_setting() {
	local volume
	volume=$(setting HOOKRELAY_PG_VOLUME)
	[ -n "$volume" ] || fail "HOOKRELAY_PG_VOLUME is not set in $env_file: this release mounts PostgreSQL's data volume by name ($upgrade_hint)"
	[[ $volume =~ ^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$ ]] ||
		fail "HOOKRELAY_PG_VOLUME must be a Docker volume name: a letter or digit, then up to 127 of [A-Za-z0-9_.-]"
}

# The volume must exist: Compose does not create an external volume, and a missing one would start an
# empty database on a new volume of another name.
check_postgres_volume() {
	local volume
	volume=$(setting HOOKRELAY_PG_VOLUME)
	docker volume inspect "$volume" >/dev/null 2>&1 ||
		fail "the PostgreSQL volume $volume (HOOKRELAY_PG_VOLUME) does not exist. A new host creates it before the first deployment (docker volume create $volume, deploy/README.md, Provisioning order); an upgraded host names the volume it has ($upgrade_hint); after a restore it is the volume restore-host.sh reported"
}

check_environment_file() {
	[ -f "$env_file" ] && [ ! -L "$env_file" ] || fail "$env_file is missing (copy deploy/.env.prod.example and fill it in)"
	[ "$(owner_of "$env_file")" = 0 ] || fail "$env_file must be owned by root"
	[ $((8#$(mode_of "$env_file") & 8#022)) -eq 0 ] || fail "$env_file must not be writable by group or others (chmod 0600)"
	check_environment_syntax
	check_postgres_volume_setting
	local name value
	for name in "${required_settings[@]}"; do
		value=$(setting "$name")
		[ -n "$value" ] || fail "$name is not set in $env_file"
	done
	for name in FANOUT_ENABLED DELIVERY_DISPATCHER_ENABLED RETENTION_ENABLED HOOKRELAY_CONSOLE_ENABLED; do
		[[ $(setting "$name") =~ ^(true|false)$ ]] || fail "$name must be true or false"
	done
	# Optional one-shot jobs of a master-key rotation (Compose defaults them to false).
	for name in SIGNING_REENCRYPT_ON_STARTUP SIGNING_VERIFY_ON_STARTUP; do
		[[ $(setting "$name") =~ ^(true|false)?$ ]] || fail "$name must be true or false"
	done
	check_environment_name
	check_alert_receiver
	# ADR-010 allows [A-Za-z0-9_-]{1,32}; a letter or digit first as well, because the label becomes a
	# key-ring file name at the next rotation and the binding drops a leading dash (docs/secrets.md).
	[[ $(setting SIGNING_KEY_VERSION) =~ ^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$ ]] ||
		fail "SIGNING_KEY_VERSION must be 1 to 32 of [A-Za-z0-9_-] and start with a letter or digit (ADR-010)"
	if [ "$(setting FANOUT_ENABLED)" = true ]; then
		[ "$(setting FANOUT_ROLLOUT_REVIEWED)" = true ] || fail "FANOUT_ENABLED=true requires FANOUT_ROLLOUT_REVIEWED=true"
		[[ $(setting FANOUT_ACCEPT_EVENTS_FROM) =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+Z$ ]] ||
			fail "FANOUT_ENABLED=true requires FANOUT_ACCEPT_EVENTS_FROM, a UTC instant such as 2026-12-01T00:00:00Z"
	fi
	local host email image postgres_image account
	host=$(setting HOOKRELAY_PUBLIC_HOST)
	email=$(setting ACME_EMAIL)
	image=$(setting HOOKRELAY_IMAGE)
	local name_variable public_name
	for name_variable in HOOKRELAY_PUBLIC_HOST HOOKRELAY_AUTH_HOST HOOKRELAY_DASHBOARD_HOST; do
		public_name=$(setting "$name_variable")
		[[ $public_name =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ ]] ||
			fail "$name_variable must be a lower-case DNS name"
		if [[ $public_name =~ (^|\.)(example\.(com|net|org)|invalid|example|localhost)$ ]]; then
			fail "$name_variable is still a placeholder"
		fi
	done
	[ "$(printf '%s\n' "$host" "$(setting HOOKRELAY_AUTH_HOST)" "$(setting HOOKRELAY_DASHBOARD_HOST)" | sort -u | wc -l | tr -d ' ')" = 3 ] ||
		fail "HOOKRELAY_PUBLIC_HOST, HOOKRELAY_AUTH_HOST and HOOKRELAY_DASHBOARD_HOST must be three different names (decision D-A14)"
	[[ $email =~ ^[^@[:space:]]+@[^@[:space:]]+\.[^@[:space:]]+$ ]] || fail "ACME_EMAIL is not an e-mail address"
	if [[ $email =~ @example\.(com|net|org)$ ]]; then
		fail "ACME_EMAIL is still a placeholder"
	fi
	if [[ $image =~ @sha256:0{64}$ ]]; then
		fail "HOOKRELAY_IMAGE is still the placeholder digest (use the release's image-digest.txt)"
	fi
	python3 "$repository/scripts/check-image-pins.py" --reference "$image" >/dev/null ||
		fail "HOOKRELAY_IMAGE is not pinned by digest: $image"
	postgres_image=$(setting HOOKRELAY_POSTGRES_IMAGE)
	if [[ $postgres_image =~ @sha256:0{64}$ ]]; then
		fail "HOOKRELAY_POSTGRES_IMAGE is still the placeholder digest (use the release's postgres-image-digest.txt)"
	fi
	python3 "$repository/scripts/check-image-pins.py" --reference "$postgres_image" >/dev/null ||
		fail "HOOKRELAY_POSTGRES_IMAGE is not pinned by digest: $postgres_image"
	[ -f "$postgres_digest_file" ] && [ ! -L "$postgres_digest_file" ] ||
		fail "$postgres_digest_file is missing or not a regular file (install the release asset)"
	[ "$(owner_of "$postgres_digest_file")" = 0 ] ||
		fail "$postgres_digest_file must be owned by root"
	[ $((8#$(mode_of "$postgres_digest_file") & 8#022)) -eq 0 ] ||
		fail "$postgres_digest_file must not be writable by group or others"
	[ "$postgres_image" = "$(cat "$postgres_digest_file")" ] ||
		fail "HOOKRELAY_POSTGRES_IMAGE does not match the scanned release reference in $postgres_digest_file"
	account=$(setting HOOKRELAY_BACKUP_AZURE_ACCOUNT)
	[[ $account =~ ^[a-z0-9]{3,24}$ ]] || fail "HOOKRELAY_BACKUP_AZURE_ACCOUNT is not a storage account name"
	[ "$account" != examplebackups ] || fail "HOOKRELAY_BACKUP_AZURE_ACCOUNT is still the placeholder"
	check_dump_recipient_format
	check_repository_path
	check_keycloak_settings
	check_frontend_settings
	check_email_settings
}

# The dashboard's image (FRONTEND_PLAN step F.3): the release's hookrelay-frontend digest, recorded in a
# root-owned file like the PostgreSQL and Keycloak images'.
check_frontend_settings() {
	local frontend_image
	frontend_image=$(setting HOOKRELAY_FRONTEND_IMAGE)
	if [[ $frontend_image =~ @sha256:0{64}$ ]]; then
		fail "HOOKRELAY_FRONTEND_IMAGE is still the placeholder digest (use the release's frontend-image-digest.txt)"
	fi
	python3 "$repository/scripts/check-image-pins.py" --reference "$frontend_image" >/dev/null ||
		fail "HOOKRELAY_FRONTEND_IMAGE is not pinned by digest: $frontend_image"
	[ -f "$frontend_digest_file" ] && [ ! -L "$frontend_digest_file" ] ||
		fail "$frontend_digest_file is missing or not a regular file (install the release asset)"
	[ "$(owner_of "$frontend_digest_file")" = 0 ] || fail "$frontend_digest_file must be owned by root"
	[ $((8#$(mode_of "$frontend_digest_file") & 8#022)) -eq 0 ] ||
		fail "$frontend_digest_file must not be writable by group or others"
	[ "$frontend_image" = "$(cat "$frontend_digest_file")" ] ||
		fail "HOOKRELAY_FRONTEND_IMAGE does not match the scanned release reference in $frontend_digest_file"
}

# The recipient of the logical dump job (step R8.4b); empty until the dump identity exists off the
# host. A classic X25519 recipient only: the host's age (Ubuntu's 1.1.1) has no post-quantum
# recipient type, and age-keygen 1.4.0 and later create an age1pq1... key unless given -pq=false
# (docs/secrets.md, "Key type"), so that mistake gets its own message. The value is never printed.
check_dump_recipient_format() {
	local recipient
	recipient=$(setting HOOKRELAY_DUMP_RECIPIENT)
	[[ $recipient != age1pq1* ]] ||
		fail "HOOKRELAY_DUMP_RECIPIENT is a post-quantum age recipient (age1pq1...), which the host's age 1.1.1 cannot encrypt to: create a classic X25519 dump key off the host with age-keygen -pq=false (age 1.3.0 and later; an older age-keygen has no -pq flag and creates a classic key without it) and set its recipient (docs/secrets.md, Key type)"
	[[ $recipient =~ ^(age1[02-9ac-hj-np-z]{58})?$ ]] ||
		fail "HOOKRELAY_DUMP_RECIPIENT must be empty or an age recipient (age1 and 58 bech32 characters)"
}

# The path of the pgBackRest repository in the backup container (maintainer decision of 2026-12-09):
# optional, and compose.prod.yml gives postgres /hookrelay when it is empty or unset, the repository
# of every host deployed before the setting existed. A new path is a new repository that needs its
# own stanza (docs/secrets.md, "Rotating the backup cipher passphrase"). An absolute path of 1 to 100
# of [A-Za-z0-9._/-] after the slash, without an empty, . or .. segment or a trailing slash, and not
# under logical/: the logical dumps live there, and its lifecycle rule deletes blobs after 21 days
# (deploy/azure/README.md, step 10), which would corrupt a repository.
check_repository_path() {
	local path
	path=$(setting HOOKRELAY_PGBACKREST_REPO_PATH)
	[ -n "$path" ] || return 0
	[[ $path =~ ^/[A-Za-z0-9._/-]{1,100}$ ]] ||
		fail "HOOKRELAY_PGBACKREST_REPO_PATH must be empty (/hookrelay) or an absolute path of 1 to 100 of [A-Za-z0-9._/-] after the slash, such as /hookrelay-202612; it is $path"
	if [[ $path/ == *//* || $path/ == */./* || $path/ == */../* ]]; then
		fail "HOOKRELAY_PGBACKREST_REPO_PATH $path has an empty, . or .. segment or a trailing slash"
	fi
	if [[ $path == /logical || $path == /logical/* ]]; then
		fail "HOOKRELAY_PGBACKREST_REPO_PATH $path lies under logical/, the prefix of the logical dumps, whose lifecycle rule would delete the repository's files"
	fi
}

# Keycloak's deployment settings (step A.1): the release's hookrelay-keycloak digest, recorded like the
# PostgreSQL image's in a root-owned file; the runtime directory for the realm import; SMTP on or off.
check_keycloak_settings() {
	local keycloak_image runtime
	keycloak_image=$(setting KEYCLOAK_IMAGE)
	if [[ $keycloak_image =~ @sha256:0{64}$ ]]; then
		fail "KEYCLOAK_IMAGE is still the placeholder digest (use the release's keycloak-image-digest.txt)"
	fi
	python3 "$repository/scripts/check-image-pins.py" --reference "$keycloak_image" >/dev/null ||
		fail "KEYCLOAK_IMAGE is not pinned by digest: $keycloak_image"
	[ -f "$keycloak_digest_file" ] && [ ! -L "$keycloak_digest_file" ] ||
		fail "$keycloak_digest_file is missing or not a regular file (install the release asset)"
	[ "$(owner_of "$keycloak_digest_file")" = 0 ] || fail "$keycloak_digest_file must be owned by root"
	[ $((8#$(mode_of "$keycloak_digest_file") & 8#022)) -eq 0 ] ||
		fail "$keycloak_digest_file must not be writable by group or others"
	[ "$keycloak_image" = "$(cat "$keycloak_digest_file")" ] ||
		fail "KEYCLOAK_IMAGE does not match the scanned release reference in $keycloak_digest_file"
	runtime=$(setting HOOKRELAY_RUNTIME_DIR)
	[[ $runtime == /* ]] || fail "HOOKRELAY_RUNTIME_DIR must be an absolute directory"
	if [ -e "$runtime" ]; then
		[ -d "$runtime" ] && [ ! -L "$runtime" ] || fail "HOOKRELAY_RUNTIME_DIR $runtime is not a directory"
		[ "$(owner_of "$runtime")" = 0 ] || fail "$runtime must be owned by root"
		[ $((8#$(mode_of "$runtime") & 8#022)) -eq 0 ] || fail "$runtime must not be writable by group or others"
	fi
	check_smtp_settings
	check_smtp_premises
}

# Transactional email of the backend (docs/EMAIL_PLAN.md Section 12.3, decision D-E25): an explicit
# switch (rule CFG-18 of the backend refuses an unset one as well); with true, a sender address on
# the sending domain and whole-number budgets. The overlay and its secret file are added by
# add_compose_overlays and checked by check_email_secret.
check_email_settings() {
	[[ $(setting HOOKRELAY_EMAIL_ENABLED) =~ ^(true|false)$ ]] || fail "HOOKRELAY_EMAIL_ENABLED must be true or false"
	# The backend's rule CFG-21 (CFG-EMAIL-CONSOLE, docs/EMAIL_PLAN.md E3): invitations reach their
	# invitee by email only, so a console without email could invite nobody. Refused here first, with
	# the backend's message, before any container starts.
	if [ "$(setting HOOKRELAY_CONSOLE_ENABLED)" = true ] && [ "$(setting HOOKRELAY_EMAIL_ENABLED)" != true ]; then
		fail "CFG-21 hookrelay.console.enabled=true requires hookrelay.notification.email.enabled=true: set HOOKRELAY_EMAIL_ENABLED=true with HOOKRELAY_CONSOLE_ENABLED=true"
	fi
	[ "$(setting HOOKRELAY_EMAIL_ENABLED)" = true ] || return 0
	[[ $(setting HOOKRELAY_EMAIL_FROM_ADDRESS) =~ ^[A-Za-z0-9._+-]+@[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$ ]] ||
		fail "HOOKRELAY_EMAIL_ENABLED=true requires HOOKRELAY_EMAIL_FROM_ADDRESS, an address on the sending domain"
	[[ $(setting HOOKRELAY_EMAIL_REPLY_TO) =~ ^([A-Za-z0-9._+-]+@[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?)?$ ]] ||
		fail "HOOKRELAY_EMAIL_REPLY_TO must be empty or an email address"
	# The reply-to is a support mailbox on any domain, but the example.com values of
	# deploy/.env.prod.example are placeholders (decision D-E62), as every reserved name is (review M1).
	# The sender is on this environment's sending domain (check_notify_sender).
	local name value
	value=$(setting HOOKRELAY_EMAIL_REPLY_TO | LC_ALL=C tr '[:upper:]' '[:lower:]')
	if [[ $value =~ @(.+\.)?(example\.(com|net|org)|example|invalid|localhost|test)$ ]]; then
		fail "HOOKRELAY_EMAIL_REPLY_TO is still a placeholder (use a monitored support mailbox)"
	fi
	check_notify_sender HOOKRELAY_EMAIL_FROM_ADDRESS
	for name in HOOKRELAY_EMAIL_BUDGET_DAILY HOOKRELAY_EMAIL_BUDGET_MONTHLY; do
		[[ $(setting "$name") =~ ^[0-9]{0,9}$ ]] || fail "$name must be empty or a whole number (0 turns the window off)"
	done
	# A budget of 0 turns its window off, no limit (docs/EMAIL_PLAN.md Section 7.5). Every Resend plan
	# has a monthly quota, so with email enabled the monthly budget must be above 0 (review M2); empty
	# is the overlay's default, 500. A daily 0 stays legal: a paid plan has no daily quota. To send no
	# email, set HOOKRELAY_EMAIL_ENABLED=false.
	value=$(setting HOOKRELAY_EMAIL_BUDGET_MONTHLY)
	[ -z "$value" ] || [ $((10#$value)) -gt 0 ] ||
		fail "HOOKRELAY_EMAIL_BUDGET_MONTHLY must be greater than 0 while email is enabled: 0 turns the monthly window off (no limit), and every Resend plan has a monthly quota; to send no email set HOOKRELAY_EMAIL_ENABLED=false (docs/EMAIL_PLAN.md Section 7.5)"
}

# The SMTP settings that configure-realm.sh writes into the realm (AUTH_PLAN Q-A03, decisions D-A19,
# D-A23 and D-A24, each Accepted (maintainer, 2026-12-12)):
#   - SMTP on the beta and the staging host, never on production until it has the abuse controls of
#     D-A19 (open registration, password reset and email changes can make Keycloak send email to any
#     address; that risk on the beta and staging: Accepted (maintainer, 2026-12-12); production
#     waits for edge rate limits on the sign-in host or the edge allowlist of D-07);
#   - exactly the pinned relay below, Resend's smtp.resend.com on 465 (implicit TLS);
#   - the four required values, and a sender and optional reply-to that are addresses on no
#     placeholder domain of deploy/.env.prod.example; the sender's domain is the environment's notify
#     domain verified at the relay, notify.<environment>.<domain>: notify.beta.hook-relay.dev,
#     notify.staging.hook-relay.dev (check_notify_sender, the rule of Alertmanager's and the backend's
#     senders).
# The only SMTP relay Keycloak may use (D-A23) and its port, the only one the host policy allows
# Keycloak (D-A25, chain from_kc_egress of deploy/egress/hookrelay-egress.nft).
# deploy/keycloak/bin/configure-realm.sh pins the same pair, and scripts/verify-compose-prod.py
# requires both pins, the nft rule and deploy/.env.prod.example to agree. A change of provider edits
# both pins (and that rule for another port) in one reviewed change, with the trust re-review of D-A21.
readonly smtp_relay_host=smtp.resend.com
readonly smtp_relay_port=465
check_smtp_settings() {
	local name address
	[[ $(setting KEYCLOAK_SMTP_ENABLED) =~ ^(true|false)$ ]] || fail "KEYCLOAK_SMTP_ENABLED must be true or false"
	[ "$(setting KEYCLOAK_SMTP_ENABLED)" = true ] || return 0
	check_environment_name
	[ "$(setting HOOKRELAY_ENVIRONMENT)" != production ] ||
		fail "KEYCLOAK_SMTP_ENABLED=true is refused on production (HOOKRELAY_ENVIRONMENT=production) until it has the abuse controls of decision D-A19: edge rate limits on the sign-in host or the edge allowlist of D-07 (docs/AUTH_PLAN.md)"
	for name in KEYCLOAK_SMTP_HOST KEYCLOAK_SMTP_PORT KEYCLOAK_SMTP_FROM KEYCLOAK_SMTP_USER; do
		[ -n "$(setting "$name")" ] || fail "KEYCLOAK_SMTP_ENABLED=true requires $name"
	done
	[ "$(setting KEYCLOAK_SMTP_HOST)" = "$smtp_relay_host" ] ||
		fail "KEYCLOAK_SMTP_HOST must be $smtp_relay_host, the pinned relay (decision D-A23)"
	[ "$(setting KEYCLOAK_SMTP_PORT)" = "$smtp_relay_port" ] ||
		fail "KEYCLOAK_SMTP_PORT must be $smtp_relay_port (implicit TLS), the only port the host policy allows Keycloak (decision D-A25)"
	for name in KEYCLOAK_SMTP_FROM KEYCLOAK_SMTP_REPLY_TO; do
		address=$(setting "$name")
		[ -n "$address" ] || continue # the reply-to is optional
		[[ $address =~ ^[A-Za-z0-9._%+-]+@[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ ]] ||
			fail "$name is not an email address"
	done
	address=$(setting KEYCLOAK_SMTP_REPLY_TO)
	if [[ ${address#*@} =~ (^|\.)(example\.(com|net|org)|invalid|example|localhost|test)$ ]]; then
		fail "KEYCLOAK_SMTP_REPLY_TO is still a placeholder"
	fi
	# The sender's domain names its environment (decision 8 of 2026-12-12, D-A19), so a staging file
	# cannot send as the beta or production; production is refused above.
	check_notify_sender KEYCLOAK_SMTP_FROM
}

# A Trivy exception of the Keycloak image whose statement says "Re-review before SMTP is enabled" rests
# on Keycloak having no Internet egress (PR #48 review, comment 25; CVE-2026-91403, the JDK's eMudhra
# trust, until its SMTP re-review of 2026-12-12). A re-review stays refused until the maintainer
# approves it (AGENTS.md section 4.5). The check fails closed (independent reviews of 2026-12-12) and
# reads the file against a fixed layout, without a YAML library, and refuses whatever it cannot read
# with certainty (independent reviews of 2026-12-12; an allowlist, not a list of known tricks):
#   - a missing file, or an entry or the list of entries in flow style (- {...}, vulnerabilities: [...]),
#     is refused;
#   - the only line at indent 0 is "vulnerabilities:"; every entry is a list item that starts with
#     "- id: <id>" at one indent; its other keys are purls and paths (a block list or, for paths, a
#     one-line [...] list of plain names), statement (a block scalar header only, such as >- or >2-)
#     and expired_at (a date), each at most once; every entry has a statement. Anchors, aliases, tags,
#     merge keys, quoted scalars, other keys, whitespace other than spaces, a statement line indented
#     less than its first line (YAML ends the scalar there) and a statement with a character other
#     than ASCII (a zero-width space inside a word) are refused, so no statement is hidden, skipped,
#     cut short or merged into another entry;
#   - whole-line comments and " #" comments after a plain value are ignored (a statement keeps its
#     "#": there it is text);
#   - an entry is refused when its statement says "Re-review before SMTP", "pending", "proposed",
#     "not approved", "not yet approved" or "withdrawn" (any case, on any line, so a reworded or
#     wrapped marker cannot slip through), or mentions SMTP, egress, the Internet, outbound traffic,
#     a relay or mail (whole words, so the name HookRelay does not count) without the sentence
#     "APPROVED by the maintainer on <date>." (at the start of the statement or after a full stop or
#     semicolon, so "was APPROVED ..." does not count), whose date must be a real date and not in the
#     future. A word list cannot catch every paraphrase of "no egress": the review of each exception
#     (docs/dependency-review.md) stays the control, and this check is its backstop.
# The maintainer's approval rewrites the statement, never this check.
check_smtp_premises() {
	local ignore_file=$deploy_dir/keycloak/trivyignore.yaml entries program
	[ "$(setting KEYCLOAK_SMTP_ENABLED)" = true ] || return 0
	[ -f "$ignore_file" ] ||
		fail "KEYCLOAK_SMTP_ENABLED=true, but deploy/keycloak/trivyignore.yaml is missing: the SMTP re-review of the Keycloak image cannot be checked"
	# The reader, standard library only (a heredoc inside $(...) is avoided: bash 3.2 misparses one).
	# It prints FLOW, or LAYOUT and a reason, or the id of every refused entry.
	IFS= read -r -d '' program <<'PY' || true
import datetime, re, sys

UNREVIEWED = re.compile(r're-review\s+before\s+smtp|pending|proposed|not\s+(yet\s+)?approved|withdrawn', re.IGNORECASE)
EXPOSED = re.compile(r'\b(smtp|egress|internet|outbound|relays?|e-?mails?|mails?)\b', re.IGNORECASE)  # not HookRelay
APPROVED = re.compile(r'(?:^|[.;] )APPROVED by the maintainer on (\d{4}-\d{2}-\d{2})\.(?= |$)')
TOKEN = r'[A-Za-z0-9][A-Za-z0-9:@/._+%~=-]*'
ITEM = re.compile(r'^- id: (' + TOKEN + r')$')
KEY = re.compile(r'^([a-z_]+):(?: (.*))?$')
BLOCK = re.compile(r'^[>|]([1-9][+-]?|[+-][1-9]?)?$')
LIST_ITEM = re.compile(r'^- (' + TOKEN + r')$')
FLOW_LIST = re.compile(r'^\[ *' + TOKEN + r'( *, *' + TOKEN + r')* *\]$')
DATE = re.compile(r'^\d{4}-\d{2}-\d{2}$')


def layout(number, reason):
    print(f'LAYOUT line {number}: {reason}')
    sys.exit(0)


def approved(text):
    for match in APPROVED.finditer(text.replace('\n', ' ')):  # a folded statement's lines
        try:
            if datetime.date.fromisoformat(match.group(1)) <= datetime.datetime.now(datetime.timezone.utc).date():
                return True
        except ValueError:
            pass
    return False


entries, entry, block, content_indent, item_indent, key_indent, in_list, seen_root = [], None, None, None, None, None, None, False
lines = open(sys.argv[1], encoding='utf-8').read().splitlines()
for number, raw in enumerate(lines, 1):
    indent = len(raw) - len(raw.lstrip(' '))
    stripped = raw.strip(' ')
    if block is not None and (not stripped or indent > block):
        if stripped:
            # A line of the statement, where "#" is text. A line indented less than the first one ends
            # the scalar in YAML (a "#" there is a comment), so it is refused rather than guessed.
            content_indent = indent if content_indent is None else content_indent
            if indent < content_indent:
                layout(number, 'a statement line indented less than its first line')
            if not raw.isascii():
                layout(number, 'a statement with a character other than ASCII')
            entry['statement'].append(stripped)
        continue
    block = None
    if any(character.isspace() and character != ' ' for character in raw):
        layout(number, 'whitespace other than spaces')
    if not stripped or stripped.startswith('#'):
        continue
    line = re.sub(r' +#.*$', '', raw).rstrip(' ')
    body = line.strip(' ')
    if re.search(r'^\s*-\s*[\[{]|^\s*vulnerabilities\s*:\s*[\[{]', line):
        print('FLOW')
        sys.exit(0)
    if indent == 0:
        if body != 'vulnerabilities:' or seen_root:
            layout(number, 'the only top-level key is one "vulnerabilities:"')
        seen_root = True
        continue
    if not seen_root:
        layout(number, 'content before "vulnerabilities:"')
    if body.startswith('-') and (item_indent is None or indent <= item_indent):
        match = ITEM.match(body)
        if not match or (item_indent is not None and indent != item_indent):
            layout(number, 'every entry starts with "- id: <id>" at the indent of the first')
        item_indent, key_indent, in_list = indent, indent + 2, None
        entry = {'id': match.group(1), 'keys': {'id'}, 'statement': None}
        entries.append(entry)
        continue
    if entry is None:
        layout(number, 'content outside an entry')
    if in_list is not None and indent > key_indent:
        if in_list != indent and in_list != 0 or not LIST_ITEM.match(body):
            layout(number, 'a list item of purls or paths is "- <plain name>"')
        in_list = indent
        continue
    in_list = None
    match = KEY.match(body)
    if indent != key_indent or not match or match.group(1) in entry['keys']:
        layout(number, f'a key of the entry {entry["id"]} that is not id, purls, paths, statement or expired_at once each')
    key, value = match.group(1), match.group(2) or ''
    entry['keys'].add(key)
    if key in ('purls', 'paths') and value == '':
        in_list = 0
    elif key == 'paths' and FLOW_LIST.match(value):
        pass
    elif key == 'statement' and BLOCK.match(value):
        entry['statement'] = []
        block, content_indent = key_indent, None
    elif key == 'expired_at' and DATE.match(value):
        pass
    else:
        layout(number, f'{key}: {value[:20]!r} (statement takes a block scalar, such as >-)')
for entry in entries:
    if entry['statement'] is None:
        layout(len(lines), f'the entry {entry["id"]} has no statement')
for entry in entries:
    text = ' '.join(entry['statement'])  # folded, so a marker wrapped over two lines is one phrase
    if UNREVIEWED.search(text) or (EXPOSED.search(text) and not approved(text)):
        print(entry['id'])
PY
	entries=$(python3 -c "$program" "$ignore_file") ||
		fail "KEYCLOAK_SMTP_ENABLED=true, but deploy/keycloak/trivyignore.yaml could not be read"
	if [ "$entries" = FLOW ]; then
		fail "KEYCLOAK_SMTP_ENABLED=true, but deploy/keycloak/trivyignore.yaml has an entry in flow style ({...} or [...]), which the SMTP check does not read: write every entry in block style"
	fi
	if [[ $entries == LAYOUT* ]]; then
		fail "KEYCLOAK_SMTP_ENABLED=true, but the SMTP check cannot read deploy/keycloak/trivyignore.yaml with certainty (${entries#LAYOUT }): write every entry as \"- id: <id>\" with purls or paths, a block-scalar statement (statement: >-) and expired_at"
	fi
	entries=$(printf '%s\n' "$entries" | sort -u | xargs)
	[ -z "$entries" ] ||
		fail "KEYCLOAK_SMTP_ENABLED=true, but the Trivy exception(s) $entries of deploy/keycloak/trivyignore.yaml rest on Keycloak having no Internet egress or await the maintainer's approval of their SMTP re-review (a statement that says \"Re-review before SMTP\", \"pending\", \"proposed\" or \"not approved\", or mentions SMTP, egress, a relay or mail without \"APPROVED by the maintainer on <date>\"): re-review them and have the maintainer approve the rewritten statement first (docs/dependency-review.md, AGENTS.md section 4.5; docs/runbooks/keycloak-operations.md, SMTP settings)"
}

# The nightly logical dump (deploy/systemd, step R8.4b) needs its age recipient. Without it the job
# fails every night and every unlock ends with exit status 3, which teaches operators to ignore that
# status (PR #51 review, maintainer comment 9): refused once the dump's timer is installed. Before
# that (the first deployment of a new host, deploy/README.md steps 5 and 9) it may stay empty. The
# value is never printed: a pasted identity would be a secret.
check_dump_recipient() {
	local recipient
	recipient=$(setting HOOKRELAY_DUMP_RECIPIENT)
	if [ -z "$recipient" ]; then
		[ ! -e "$systemd_unit_dir/hookrelay-logical-dump.timer" ] ||
			fail "HOOKRELAY_DUMP_RECIPIENT is not set in $env_file, but the nightly dump is scheduled (hookrelay-logical-dump.timer): set the age recipient of the dumps (docs/operations/backup-restore.md, First setup)"
		return 0
	fi
	[[ $recipient =~ ^age1[0-9a-z]{58,}$ ]] ||
		fail "HOOKRELAY_DUMP_RECIPIENT in $env_file is not an age recipient (age1..., the public key; never the identity)"
}

check_secrets() {
	local directory name path
	directory=$(setting HOOKRELAY_SECRETS_DIR)
	[ -d "$directory" ] && [ ! -L "$directory" ] || fail "HOOKRELAY_SECRETS_DIR $directory is not a directory"
	[ "$(owner_of "$directory")" = 0 ] || fail "$directory must be owned by root"
	[ "$(mode_of "$directory")" = 700 ] || fail "$directory must have mode 0700 (it is $(mode_of "$directory"))"
	python3 "$deploy_dir/bin/check-secret-storage.py" --path "$directory" >/dev/null ||
		fail "refusing to deploy: the secrets must live in memory only (above; docs/secrets.md, ADR-025)"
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
	check_keycloak_secrets "$directory"
	check_email_secret "$directory"
	[ "$(cat "$directory/rabbitmq-application-password.conf")" = "default_pass = $broker" ] ||
		fail "rabbitmq-application-password.conf must be the single line 'default_pass = <spring.rabbitmq.password>'"
	check_keyring "$directory/$keyring_dir"
}

# Keycloak's secret files (step A.1, docs/AUTH_PLAN.md A.1 G.4): the database password is letters and
# digits only and is exactly the db-password line of keycloak.conf; the client secrets are base64url.
check_keycloak_secrets() {
	local directory=$1 value name
	value=$(tr -d '\n' <"$directory/keycloak-db-password")
	[[ $value =~ ^[A-Za-z0-9]{32,}$ ]] || fail "keycloak-db-password must be 32 or more letters or digits"
	if [[ $value =~ $forbidden_passwords ]]; then
		fail "keycloak-db-password is a local or default password"
	fi
	for name in spring.datasource.password postgres-superuser-password; do
		[ "$value" != "$(tr -d '\n' <"$directory/$name")" ] || fail "keycloak-db-password must differ from $name"
	done
	[ "$(cat "$directory/keycloak.conf")" = "db-password=$value" ] ||
		fail "keycloak.conf must be the single line 'db-password=<keycloak-db-password>' (render-secrets.sh)"
	for name in keycloak-dashboard-client-secret hookrelay.console.keycloak-admin.client-secret; do
		[[ $(tr -d '\n' <"$directory/$name") =~ ^[A-Za-z0-9_-]{43,}$ ]] || fail "$name must be base64url of 32 or more bytes"
	done
	if alert_email; then
		[ -f "$directory/alertmanager-smtp-password" ] && [ ! -L "$directory/alertmanager-smtp-password" ] &&
			[ -s "$directory/alertmanager-smtp-password" ] ||
			fail "HOOKRELAY_ALERT_RECEIVER=email requires the secret file alertmanager-smtp-password (docs/secrets.md)"
		# The dead man's switch (ADR-040): the host's Healthchecks.io ping URL, the check's ping URL
		# itself (not one of its signal URLs, render-secrets.sh). Checked, never printed.
		if ! { [ -f "$directory/alertmanager-heartbeat-url" ] && [ ! -L "$directory/alertmanager-heartbeat-url" ] &&
			[ "$(LC_ALL=C grep -c '' "$directory/alertmanager-heartbeat-url")" = 1 ] &&
			LC_ALL=C grep -Eqx 'https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:443)?/[A-Za-z0-9._~/-]+' "$directory/alertmanager-heartbeat-url" &&
			! LC_ALL=C grep -Eq '/(fail|start|log|[0-9]+)?$' "$directory/alertmanager-heartbeat-url"; }; then
			fail "HOOKRELAY_ALERT_RECEIVER=email requires the secret file alertmanager-heartbeat-url: the Healthchecks.io ping URL of this host's check, https:// on port 443 (docs/secrets.md)"
		fi
		# Its failure signal (decision 47): exactly that URL with /fail, which render-secrets.sh derives.
		# A host unlocked before this release has none until the secrets are rendered again. Compared
		# in Python, never printed.
		if ! { [ -f "$directory/alertmanager-heartbeat-fail-url" ] && [ ! -L "$directory/alertmanager-heartbeat-fail-url" ] &&
			python3 -c 'import sys
ping, signal = (open(path, "rb").read().removesuffix(b"\n") for path in sys.argv[1:3])
sys.exit(0 if b"\n" not in ping and signal == ping + b"/fail" else 1)' \
				"$directory/alertmanager-heartbeat-url" "$directory/alertmanager-heartbeat-fail-url"; }; then
			fail "HOOKRELAY_ALERT_RECEIVER=email requires the secret file alertmanager-heartbeat-fail-url, alertmanager-heartbeat-url with /fail, which render-secrets.sh derives: render the secrets with this checkout (deploy/bin/unlock.sh, or render-secrets.sh), then deploy again (docs/secrets.md)"
		fi
	fi
	if ! alert_email; then
		# The staging host pings nothing (ADR-040): a ping URL in its store would be a check of another
		# host, or one that alerts every night. Never printed.
		for name in alertmanager-heartbeat-url alertmanager-heartbeat-fail-url; do
			if [ -e "$directory/$name" ] || [ -L "$directory/$name" ]; then
				fail "HOOKRELAY_ALERT_RECEIVER=private (the staging host) has no dead man's switch: remove alertmanager-heartbeat-url from this host's secret store and render again ($name is rendered; deploy/README.md, Monitoring)"
			fi
		done
	fi
	if [ "$(setting KEYCLOAK_SMTP_ENABLED)" = true ]; then
		[ -f "$directory/keycloak-smtp-password" ] && [ -s "$directory/keycloak-smtp-password" ] ||
			fail "KEYCLOAK_SMTP_ENABLED=true requires the secret file keycloak-smtp-password"
	fi
}

# The backend's Resend API key (docs/EMAIL_PLAN.md Section 12): with email enabled add_compose_overlays
# adds it to secret_files, so check_secrets requires the file (root-owned, mode 0444, like every secret
# file); here it must have the Resend key shape (render-secrets.sh checks the same) and differ from
# Keycloak's and Alertmanager's SMTP passwords, their own Resend keys. Without email the file may
# exist (the store keeps it), but nothing mounts it.
check_email_secret() {
	local directory=$1 path other
	[ "$(setting HOOKRELAY_EMAIL_ENABLED)" = true ] || return 0
	path=$directory/resend-api-key
	[ -f "$path" ] && [ -s "$path" ] ||
		fail "HOOKRELAY_EMAIL_ENABLED=true requires the secret file resend-api-key (deploy/bin/render-secrets.sh)"
	[[ $(tr -d '\n' <"$path") =~ ^re_[A-Za-z0-9_]{20,}$ ]] || fail "resend-api-key must be a Resend API key (re_...)"
	for other in keycloak-smtp-password alertmanager-smtp-password; do
		if [ -f "$directory/$other" ] && [ "$(tr -d '\n' <"$path")" = "$(tr -d '\n' <"$directory/$other")" ]; then
			fail "resend-api-key must differ from $other: use separate Resend keys for the backend, Keycloak and Alertmanager"
		fi
	done
}

# The retired signing keys of a master-key rotation (docs/runbooks/signing-master-key-rotation.md):
# a root-owned 0555 directory, empty outside a rotation, of root-owned 0444 files named after their
# version. The backend binds each as hookrelay.signing.decryption-keys.<version>.
check_keyring() {
	local keyring=$1 path version current
	current=$(setting SIGNING_KEY_VERSION)
	if [ ! -d "$keyring" ] || [ -L "$keyring" ]; then
		fail "secret directory $keyring_dir is missing (deploy/bin/render-secrets.sh creates it, empty when no key is retired)"
	fi
	[ "$(owner_of "$keyring")" = 0 ] || fail "$keyring_dir must be owned by root"
	[ "$(mode_of "$keyring")" = 555 ] || fail "$keyring_dir must have mode 0555 (it is $(mode_of "$keyring"))"
	for path in "$keyring"/* "$keyring"/.[!.]*; do
		[ -e "$path" ] || [ -L "$path" ] || continue
		version=${path##*/}
		[[ $version =~ ^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$ ]] ||
			fail "retired signing key $version: a version is 1 to 32 of [A-Za-z0-9_-] and starts with a letter or digit"
		if [ ! -f "$path" ] || [ -L "$path" ]; then fail "retired signing key $version is not a regular file"; fi
		[ "$(owner_of "$path")" = 0 ] || fail "retired signing key $version must be owned by root"
		[ "$(mode_of "$path")" = 444 ] || fail "retired signing key $version must have mode 0444 (it is $(mode_of "$path"))"
		[ "$(tr -d '\n' <"$path" | base64 -d 2>/dev/null | wc -c | tr -d ' ')" = 32 ] ||
			fail "retired signing key $version must be standard base64 of 32 bytes"
		[ "$version" != "$current" ] ||
			fail "SIGNING_KEY_VERSION $current is also a retired key version; give the new key a new version"
		if cmp -s <(tr -d '\n' <"$path") <(tr -d '\n' <"$(dirname "$keyring")/hookrelay.signing.encryption-key"); then
			fail "retired signing key $version is the current key"
		fi
	done
}

# Monitoring (ADR-040): the alert receiver mode. email (required on the beta host and in production)
# needs valid SMTP settings; private only on the staging host, proved by two facts of the environment
# file: HOOKRELAY_ENVIRONMENT=staging, and a public API host that is exactly one label under
# staging_domain (api.staging.hook-relay.dev; anchored at the end, so neither
# api.hook-relay.dev.staging.example.org nor api.staging.hook-relay.dev.example.org passes). The second
# one is what Caddy's certificate and the DNS record are issued for, so a staging file copied to
# another host fails here even with HOOKRELAY_ENVIRONMENT edited.
# render-alertmanager.py --check then applies the render's own rules and writes nothing.
alert_email() { [ "$(setting HOOKRELAY_ALERT_RECEIVER)" = email ]; }

# The deployment name: service.environment of every log line, the alerts' environment label, and the
# receiver rule below.
check_environment_name() {
	[[ $(setting HOOKRELAY_ENVIRONMENT) =~ ^(beta|staging|production)$ ]] ||
		fail "HOOKRELAY_ENVIRONMENT must be beta, staging or production"
}

# A sender address on this environment's own sending domain, the one rule for every component that
# sends from a host (Keycloak's SMTP sender, decision 8 of 2026-12-12 with D-A19; Alertmanager's,
# ADR-040 decision 4 and the maintainer's decision 48; the backend's transactional email, decision
# D-E59; coordinator's decision 52): notify.<environment>.<domain> on the beta and the staging host
# (notify.beta.hook-relay.dev, notify.staging.hook-relay.dev), notify.<domain> in production
# (notify.hook-relay.dev), where a beta or staging subdomain is refused. So a file copied from another
# host cannot send as that host. Apex-agnostic, but the apex has at least two DNS labels (letters,
# digits and inner hyphens), and the address one @ with a part on each side; compared in lower case
# (domains are case-insensitive, review L8). Reserved names (example.com, .test, ...) are
# placeholders. check_environment_file checks HOOKRELAY_ENVIRONMENT (check_environment_name) first;
# the helper matches the three names explicitly as well and refuses any other, so it fails closed on
# its own. Nothing of a secret is involved or printed.
#   check_notify_sender SETTING
check_notify_sender() {
	local name=$1 environment address domain label='[a-z0-9]([a-z0-9-]*[a-z0-9])?'
	environment=$(setting HOOKRELAY_ENVIRONMENT)
	address=$(setting "$name" | LC_ALL=C tr '[:upper:]' '[:lower:]')
	# One @ with a part on each side, whatever the caller checked before.
	[[ $address =~ ^[^@]+@[^@]+$ ]] || fail "$name is not an email address (one @, with a part on each side)"
	domain=${address#*@}
	if [[ $domain =~ (^|\.)(example\.(com|net|org)|example|invalid|localhost|test)$ ]]; then
		fail "$name is still a placeholder (use an address on the environment's sending domain)"
	fi
	case "$environment" in
	production)
		[[ $domain =~ ^notify\.$label(\.$label)+$ && ! $domain =~ ^notify\.(beta|staging)\. ]] ||
			fail "$name must be on the sending domain of HOOKRELAY_ENVIRONMENT=production, notify.<domain> (such as notify.hook-relay.dev), never notify.beta.<domain> or notify.staging.<domain>"
		;;
	beta | staging)
		[[ $domain =~ ^notify\.$environment\.$label(\.$label)+$ ]] ||
			fail "$name must be on the sending domain of HOOKRELAY_ENVIRONMENT=$environment, notify.$environment.<domain> (such as notify.$environment.hook-relay.dev)"
		;;
	*) fail "HOOKRELAY_ENVIRONMENT must be beta, staging or production: $name has no sending domain otherwise" ;;
	esac
}

# The alert email's sender, verified at the relay (ADR-040, decision 4). The staging host (private)
# sends no mail and never gets here (check_alert_receiver).
check_alert_sender() {
	check_notify_sender HOOKRELAY_ALERT_SMTP_FROM
}

check_alert_receiver() {
	case "$(setting HOOKRELAY_ALERT_RECEIVER)" in
	email)
		# Alert email is sent from the beta host and production only (ADR-040): the staging host routes to
		# receivers that send nothing.
		[ "$(setting HOOKRELAY_ENVIRONMENT)" != staging ] ||
			fail "HOOKRELAY_ALERT_RECEIVER=email is refused on the staging host (HOOKRELAY_ENVIRONMENT=staging): it sends no alert email; set HOOKRELAY_ALERT_RECEIVER=private (deploy/README.md, Monitoring)"
		check_alert_sender
		;;
	private)
		[ "$(setting HOOKRELAY_ENVIRONMENT)" = staging ] ||
			fail "HOOKRELAY_ALERT_RECEIVER=private is for the staging host only (HOOKRELAY_ENVIRONMENT=staging): the beta host and production must send alert email (HOOKRELAY_ALERT_RECEIVER=email)"
		[[ $(setting HOOKRELAY_PUBLIC_HOST) =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?\.${staging_domain//./\\.}$ ]] ||
			fail "HOOKRELAY_ALERT_RECEIVER=private needs the staging host's own API name: HOOKRELAY_PUBLIC_HOST must be one label under $staging_domain (such as api.$staging_domain)"
		;;
	*) fail "HOOKRELAY_ALERT_RECEIVER must be email (the beta host and production) or private (the staging host only)" ;;
	esac
	python3 "$deploy_dir/observability/bin/render-alertmanager.py" --env-file "$env_file" --check >/dev/null ||
		fail "the alert receiver settings are invalid (render-alertmanager.py, above; deploy/README.md, Monitoring)"
}

# The overlays of compose.prod.yml that the environment file selects: compose.smtp.yml with
# KEYCLOAK_SMTP_ENABLED=true, compose.alert-private.yml with HOOKRELAY_ALERT_RECEIVER=private and
# compose.email.yml with HOOKRELAY_EMAIL_ENABLED=true.
add_compose_overlays() {
	if [ "$(setting KEYCLOAK_SMTP_ENABLED)" = true ]; then
		compose_files+=(-f "$smtp_file")
	fi
	if ! alert_email; then
		compose_files+=(-f "$alert_private_file")
	fi
	if [ "$(setting HOOKRELAY_EMAIL_ENABLED)" = true ]; then
		# The overlay mounts the backend's Resend key, so check_secrets checks that file as well.
		compose_files+=(-f "$email_file")
		secret_files+=(resend-api-key)
	fi
	return 0
}

# Alert email (ADR-040): the loaded firewall admits the relay's port, the environment file's
# HOOKRELAY_ALERT_SMTP_PORT: "tcp dport <port> accept" (public addresses), or the same rule restricted
# to the optional static addresses of HOOKRELAY_ALERT_SMTP_V4; and the dead man's switch's HTTPS
# ("tcp dport 443 accept" in alert_heartbeat_targets, egress.conf HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true).
# Nothing is resolved here: the relay's addresses may change at any time, which must never block a
# deployment or a rollback, and Alertmanager authenticates the relay by its certificate's host name.
# Healthchecks.io's dead man's switch reports a broken path from outside.
check_alert_egress() {
	local port targets heartbeat
	if ! alert_email; then
		# The staging host (private) has no dead man's switch and no alert-egress network: its egress.conf
		# leaves HOOKRELAY_ALERT_HEARTBEAT_EGRESS empty, so no HTTPS rule for Alertmanager is loaded.
		# Any rule in the chain counts, not only the loader's own "tcp dport 443 accept".
		heartbeat=$(nft list chain inet hookrelay_egress alert_heartbeat_targets 2>/dev/null || true)
		! grep -Evq '^[[:space:]]*((table|chain)[[:space:]].*\{|\})?[[:space:]]*$' <<<"$heartbeat" ||
			fail "HOOKRELAY_ALERT_RECEIVER=private (the staging host) has no dead man's switch, but the loaded firewall's chain alert_heartbeat_targets is not empty: leave HOOKRELAY_ALERT_HEARTBEAT_EGRESS empty in /etc/hookrelay/egress.conf and run 'systemctl reload hookrelay-egress' (deploy/README.md, Monitoring)"
		return 0
	fi
	port=$(setting HOOKRELAY_ALERT_SMTP_PORT)
	targets=$(nft list chain inet hookrelay_egress alert_smtp_targets 2>/dev/null || true)
	grep -Eq "^[[:space:]]*(ip daddr @alert_smtp_v4 )?tcp dport $port accept\$" <<<"$targets" ||
		fail "alert email: the loaded firewall does not admit the SMTP relay's port $port: set HOOKRELAY_ALERT_SMTP_PORT=$port in /etc/hookrelay/egress.conf and run 'systemctl reload hookrelay-egress' (deploy/README.md, Monitoring)"
	heartbeat=$(nft list chain inet hookrelay_egress alert_heartbeat_targets 2>/dev/null || true)
	grep -Eq '^[[:space:]]*tcp dport 443 accept$' <<<"$heartbeat" ||
		fail "dead man's switch: the loaded firewall does not admit Alertmanager's HTTPS to Healthchecks.io: set HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true in /etc/hookrelay/egress.conf and run 'systemctl reload hookrelay-egress' (deploy/README.md, Monitoring)"
}

check_host_policy() {
	nft list table inet hookrelay_egress >/dev/null 2>&1 ||
		fail "the host firewall is not loaded (deploy/egress, systemctl status hookrelay-egress); refusing to deploy without it"
	if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
		systemctl is-active --quiet hookrelay-egress.service || fail "hookrelay-egress.service is not active"
	fi
	# A policy loaded before this checkout (PR #48 review, comment 4): new rules, for example the A.1
	# chains of Keycloak's networks, apply only after a reload, and a bridge the old policy does not
	# know would be unfiltered.
	"$deploy_dir/egress/load-egress-policy.sh" --verify-loaded --policy "$deploy_dir/egress/hookrelay-egress.nft" >/dev/null ||
		fail "the loaded host firewall is not this checkout's deploy/egress/hookrelay-egress.nft: run 'systemctl reload hookrelay-egress', check it with deploy/egress/verify-egress.sh, then deploy again (deploy/README.md, Upgrades)"
	check_alert_egress
}

# Both HookRelay images, the backend and the dashboard, the same way: the keyless signature and the
# CycloneDX SBOM attestation of the release workflow on a vX.Y.Z tag (docs/release-process.md).
verify_signature() {
	local identity reference
	command -v cosign >/dev/null 2>&1 || fail "HOOKRELAY_REQUIRE_SIGNATURE=true needs cosign (docs/release-process.md)"
	identity='^https://github\.com/Lord-Lava/hookrelay/\.github/workflows/release\.yml@refs/tags/v[0-9]+\.[0-9]+\.[0-9]+$'
	for reference in "$(setting HOOKRELAY_IMAGE)" "$(setting HOOKRELAY_FRONTEND_IMAGE)"; do
		cosign verify --certificate-identity-regexp "$identity" \
			--certificate-oidc-issuer https://token.actions.githubusercontent.com "$reference" >/dev/null ||
			fail "cosign could not verify the signature of $reference"
		cosign verify-attestation --type cyclonedx --certificate-identity-regexp "$identity" \
			--certificate-oidc-issuer https://token.actions.githubusercontent.com "$reference" >/dev/null ||
			fail "cosign could not verify the SBOM attestation of $reference"
		note "signature and SBOM attestation of $reference verified"
	done
}

# Compose resolves an exported shell variable before the --env-file value, for every variable, so it
# runs with a scrubbed environment: the environment file and the checked image reference ($image,
# set after check_environment_file) are its only inputs.
compose() {
	env -i PATH="$PATH" HOME="${HOME:-/root}" HOOKRELAY_IMAGE="$image" \
		docker compose --env-file "$env_file" "${compose_files[@]}" "$@"
}

# The same command as one string, for the scripts that take HOOKRELAY_COMPOSE (ensure-keycloak-database.sh,
# configure-realm.sh). The deployment's paths contain no white space.
compose_string() {
	printf 'env -i PATH=%s HOME=%s HOOKRELAY_IMAGE=%s docker compose --env-file %s %s' \
		"$PATH" "${HOME:-/root}" "$image" "$env_file" "${compose_files[*]}"
}

# Renders the realm import file and brings role and database keycloak in line with keycloak-db-password,
# with PostgreSQL up (and healthy) first. Keycloak imports the file only when the realm does not exist.
prepare_keycloak() {
	python3 "$deploy_dir/keycloak/bin/render-realm.py" --env-file "$env_file" ||
		fail "the Keycloak realm import file could not be rendered"
	compose up --detach --wait --wait-timeout 300 --no-deps postgres ||
		fail "postgres did not become healthy; inspect 'docker compose ... ps' and the logs"
	HOOKRELAY_COMPOSE=$(compose_string) "$deploy_dir/postgres/bin/ensure-keycloak-database.sh" ||
		fail "role and database keycloak could not be ensured (deploy/postgres/bin/ensure-keycloak-database.sh)"
}

# Alertmanager's configuration for the selected receiver mode, into HOOKRELAY_RUNTIME_DIR/alertmanager
# (mounted read-only; no secret in it). A running Alertmanager loads a changed file on SIGHUP
# (reload_monitoring).
prepare_monitoring() {
	python3 "$deploy_dir/observability/bin/render-alertmanager.py" --env-file "$env_file" ||
		fail "Alertmanager's configuration could not be rendered (render-alertmanager.py, above)"
}

# Prometheus reads its configuration and rule files, Alertmanager its configuration, only at start or on
# SIGHUP; a new checkout or a re-rendered file changes neither container's Compose configuration, so
# `up` keeps them running with the old files. SIGHUP loads the current ones (a broken file is refused
# and logged, and the running configuration stays). smoke_monitoring then requires a successful
# reload after monitoring_reloaded_after, the signal's time.
monitoring_reloaded_after=0
reload_monitoring() {
	monitoring_reloaded_after=$(date +%s)
	compose kill -s SIGHUP prometheus alertmanager >/dev/null ||
		fail "Prometheus and Alertmanager could not be signalled to reload their configuration"
}

# Keycloak reads keycloak.conf only when it starts, while every deployment applies keycloak-db-password
# to role keycloak (prepare_keycloak). After a rotation a running Keycloak would keep the old password,
# and its new database connections would fail (PR #48 review, comment 13). Its mounted keycloak.conf
# is the file it started with: render-secrets.sh renames a new file over the host path, and a bind
# mount keeps the file it was created with. So a difference from the secrets directory means a
# rotation since Keycloak started; only --recreate-keycloak, which recreates it after the password
# change, may proceed. The files are compared through a pipe and never printed.
check_keycloak_password_rotation() {
	local running
	running=$(compose ps --status running --quiet keycloak 2>/dev/null || true)
	[ -n "$running" ] || return 0
	if compose exec -T keycloak cat /run/secrets/keycloak.conf 2>/dev/null |
		cmp -s - "$(setting HOOKRELAY_SECRETS_DIR)/keycloak.conf"; then
		return 0
	fi
	if $recreate_keycloak; then
		note "keycloak-db-password differs from the running Keycloak's: --recreate-keycloak applies it and recreates Keycloak"
		return 0
	fi
	fail "keycloak-db-password differs from the one the running Keycloak started with (or its keycloak.conf could not be read): this deployment would change role keycloak's password under it. Run deploy.sh --recreate-keycloak first (docs/runbooks/keycloak-operations.md, Database password rotation), then deploy again"
}

# Alertmanager reads its SMTP password (smtp_auth_password_file) and the dead man's switch's ping URL and
# failure signal URL (url_file) from Compose file secrets, which are bind mounts of single files.
# render-secrets.sh renames a new file over each host path, so a running Alertmanager keeps the file it
# was created with: neither a
# SIGHUP nor `up` (its Compose configuration is unchanged) gives it a rotated secret (CodeRabbit review of
# PR #95, comment 4897865838). The running container's mounted files are compared with the secrets
# directory through a pipe, never printed; on a difference start_stack recreates Alertmanager, in every
# mode. In private mode none is mounted.
alertmanager_secrets_changed=false
check_alertmanager_secret_rotation() {
	local running name
	alertmanager_secrets_changed=false
	alert_email || return 0
	running=$(compose ps --status running --quiet alertmanager 2>/dev/null || true)
	[ -n "$running" ] || return 0
	for name in alertmanager-smtp-password alertmanager-heartbeat-url alertmanager-heartbeat-fail-url; do
		compose exec -T alertmanager cat "/run/secrets/$name" 2>/dev/null |
			cmp -s - "$(setting HOOKRELAY_SECRETS_DIR)/$name" && continue
		alertmanager_secrets_changed=true
	done
	if $alertmanager_secrets_changed; then
		note "Alertmanager's mounted secret files differ from the secrets directory (a rotation, or unreadable): it is recreated after the stack, or the service of a --recreate-* option, starts"
	fi
	return 0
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
			echo "deploy: (when this deployment was itself a --rollback, that release is the one to deploy again)" >&2
		else
			echo "deploy: no earlier release is recorded in $last_good (first deployment): fix the cause and deploy again" >&2
		fi
	fi
}

# The host is unlocked once a deployment of this boot succeeded (step R8.4b): the scheduled jobs of
# deploy/systemd run from then on, and hookrelay_host_unlocked becomes 1. host-state.py records this
# deployment's environment file, so the scheduled jobs read the settings checked here.
record_unlocked() {
	python3 "$deploy_dir/bin/host-state.py" --env-file "$env_file" mark-unlocked ||
		fail "deployed, but the unlock could not be recorded (deploy/bin/host-state.py, above); the scheduled jobs refuse to run until it is"
}

# One deployment at a time, and no secret render while one runs (PR #51 review, comment 3):
# deploy/bin/unlock.sh takes this lock before it renders and runs this script with it open on file
# descriptor 9, so a file descriptor 9 open on the lock file is taken over (flock on the same open
# file description succeeds); otherwise the lock is opened and taken here. Refused while held.
take_deploy_lock() {
	if python3 -c 'import os, sys; sys.exit(0 if os.path.samestat(os.fstat(9), os.stat(sys.argv[1])) else 1)' \
		"$deploy_lock" 2>/dev/null; then
		flock -n 9 || fail "another deployment is running"
		return 0
	fi
	exec 9>"$deploy_lock"
	flock -n 9 || fail "another deployment is running"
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
	smoke_keycloak
	smoke_dashboard
	smoke_monitoring
}

smoke_keycloak() { # the sign-in host serves realm hookrelay's discovery document and hides the admin console
	local host issuer document status
	host=$(setting HOOKRELAY_AUTH_HOST)
	issuer="https://$host/realms/hookrelay"
	document=$(curl --silent --show-error --fail --max-time 10 --resolve "$host:443:127.0.0.1" \
		"$issuer/.well-known/openid-configuration") || fail "$issuer/.well-known/openid-configuration did not answer 200"
	python3 -c 'import json, sys; document = json.loads(sys.argv[1]); sys.exit(0 if document.get("issuer") == sys.argv[2] and "S256" in document.get("code_challenge_methods_supported", []) else 1)' \
		"$document" "$issuer" || fail "the discovery document of $issuer does not name that issuer and S256"
	for path in /admin/ /realms/master/.well-known/openid-configuration /metrics \
		/realms/hookrelay/clients-registrations/default/hookrelay-dashboard; do
		status=$(curl --silent --max-time 10 --resolve "$host:443:127.0.0.1" --output /dev/null \
			--write-out '%{http_code}' "https://$host$path" || true)
		[ "$status" = 404 ] || fail "https://$host$path answered $status, expected 404"
	done
	note "smoke passed: $issuer discovery 200 with S256; /admin/, /realms/master/, /metrics and client registration 404 at the sign-in host"
}

# Monitoring (ADR-040), read inside the containers (nothing is published): Prometheus and Alertmanager
# reloaded their configuration successfully after reload_monitoring's signal (each one's
# *_config_last_reload_successful is 1 and its success timestamp is not older than the signal), the
# three scrape targets are up (Alertmanager's feeds HookRelayAlertEmailFailing), Alertmanager is the only
# active Alertmanager of Prometheus with the receivers of the selected mode, the always-firing
# HookRelayAlertingHeartbeat is active in Alertmanager for the receiver heartbeat alone (rule
# evaluation, Prometheus to Alertmanager and the routing, end to end; whether its pings arrive is
# Healthchecks.io's to report, so a provider outage never fails a deployment), and Grafana is healthy.
# While alert email fails (decision 47) the heartbeat is inhibited instead, by HookRelayAlertEmailFailing
# active for heartbeat-fail alone: the routing works and the host's check is held down on purpose, so a
# relay outage does not fail a deployment or a rollback either; the smoke says so.
smoke_monitoring() {
	local deadline targets managers status alerts prometheus_metrics alertmanager_metrics mode outcome
	mode=$(setting HOOKRELAY_ALERT_RECEIVER)
	deadline=$((SECONDS + 180))
	while :; do
		targets=$(compose exec -T prometheus wget -q -T 5 -O- http://127.0.0.1:9090/api/v1/targets 2>/dev/null || true)
		managers=$(compose exec -T prometheus wget -q -T 5 -O- http://127.0.0.1:9090/api/v1/alertmanagers 2>/dev/null || true)
		prometheus_metrics=$(compose exec -T prometheus wget -q -T 5 -O- http://127.0.0.1:9090/metrics 2>/dev/null || true)
		status=$(compose exec -T alertmanager wget -q -T 5 -O- http://127.0.0.1:9093/api/v2/status 2>/dev/null || true)
		alerts=$(compose exec -T alertmanager wget -q -T 5 -O- http://127.0.0.1:9093/api/v2/alerts 2>/dev/null || true)
		alertmanager_metrics=$(compose exec -T alertmanager wget -q -T 5 -O- http://127.0.0.1:9093/metrics 2>/dev/null || true)
		outcome=$(python3 -c 'import json, sys
targets, managers, status, alerts, mode, prometheus_metrics, alertmanager_metrics, after = sys.argv[1:9]
def reloaded(metrics, prefix):
    values = {}
    for line in metrics.splitlines():
        name, _, value = line.partition(" ")
        if name in (prefix + "_successful", prefix + "_success_timestamp_seconds"):
            values[name] = float(value)
    return (values.get(prefix + "_successful") == 1
            and values.get(prefix + "_success_timestamp_seconds", 0) >= float(after))
def routed(name):
    return [(alert["status"]["state"], sorted(receiver["name"] for receiver in alert["receivers"]),
             alert["status"].get("inhibitedBy") or [], alert.get("fingerprint"))
            for alert in json.loads(alerts) if alert["labels"].get("alertname") == name]
health = {target["labels"]["job"]: target["health"] for target in json.loads(targets)["data"]["activeTargets"]}
active = [entry["url"] for entry in json.loads(managers)["data"]["activeAlertmanagers"]]
original = json.loads(status)["config"]["original"]
heartbeat = routed("HookRelayAlertingHeartbeat")
failing = [entry for entry in routed("HookRelayAlertEmailFailing") if entry[0] != "unprocessed"]
proven = (reloaded(prometheus_metrics, "prometheus_config_last_reload")
          and reloaded(alertmanager_metrics, "alertmanager_config_last_reload")
          and all(health.get(job) == "up" for job in ("hookrelay-backend", "rabbitmq", "alertmanager"))
          and active == ["http://172.33.0.20:9093/api/v2/alerts"]
          and ("email_configs" in original) == (mode == "email")
          and ("alertmanager-heartbeat-fail-url" in original) == (mode == "email"))
# Only the receiver heartbeat, never page or ticket (that would mail the heartbeat); the failure
# signal only to heartbeat-fail, which then inhibits the heartbeat.
if proven and [entry[:2] for entry in heartbeat] == [("active", ["heartbeat"])] and not failing:
    print("routed")
elif (proven and [entry[:2] for entry in failing] == [("active", ["heartbeat-fail"])]
      and [entry[:3] for entry in heartbeat] == [("suppressed", ["heartbeat"], [failing[0][3]])]):
    print("email-failing")' "$targets" "$managers" "$status" "$alerts" "$mode" \
			"$prometheus_metrics" "$alertmanager_metrics" "$monitoring_reloaded_after" 2>/dev/null || true)
		if [ -n "$outcome" ] &&
			compose exec -T grafana wget -q -T 5 -O /dev/null http://127.0.0.1:3000/api/health >/dev/null 2>&1; then
			break
		fi
		[ $SECONDS -lt $deadline ] ||
			fail "monitoring: within 180 s Prometheus or Alertmanager did not reload its configuration after the deployment's SIGHUP (their logs name the broken file), Prometheus did not scrape hookrelay-backend, rabbitmq and alertmanager, Alertmanager 172.33.0.20:9093 was not its active Alertmanager with the $mode receivers or had no active HookRelayAlertingHeartbeat for the receiver heartbeat alone (nor one inhibited by HookRelayAlertEmailFailing for heartbeat-fail alone), or Grafana was not healthy (docs/runbooks/README.md; the firewall's obs, edge and data rules?)"
		sleep 5
	done
	if [ "$outcome" = email-failing ]; then
		note "smoke passed: Prometheus and Alertmanager reloaded their configuration, Prometheus scrapes hookrelay-backend, rabbitmq and alertmanager, Alertmanager routes to the $mode receivers, Grafana is healthy; ALERT EMAIL IS FAILING: HookRelayAlertEmailFailing is active for heartbeat-fail and inhibits HookRelayAlertingHeartbeat, so this host's Healthchecks.io check stays down until alert email works (docs/runbooks/incident-response.md, Alert email failing)"
	else
		note "smoke passed: Prometheus and Alertmanager reloaded their configuration, Prometheus scrapes hookrelay-backend, rabbitmq and alertmanager, Alertmanager routes to the $mode receivers (HookRelayAlertingHeartbeat active for heartbeat), Grafana is healthy"
	fi
}

smoke_dashboard() { # the dashboard host answers its health route through Caddy (FRONTEND_PLAN F.3)
	local host deadline status
	host=$(setting HOOKRELAY_DASHBOARD_HOST)
	deadline=$((SECONDS + 180))
	while :; do
		status=$(curl --silent --max-time 10 --resolve "$host:443:127.0.0.1" --output /dev/null \
			--write-out '%{http_code}' "https://$host/healthz" 2>/dev/null || true)
		[ "$status" = 200 ] && break
		[ $SECONDS -lt $deadline ] || fail "https://$host/healthz answered '${status:-no response}', expected 200 (certificate issuance, the frontend container?)"
		sleep 3
	done
	note "smoke passed: https://$host/healthz 200 (the dashboard)"
}

# Starts the stack, or recreates the one service of a --recreate-* mode, and waits until it is healthy.
start_stack() {
	if $recreate_backend; then
		# Compose sees no configuration change when only the content of a secret file changed.
		compose up --detach --wait --wait-timeout 300 --no-deps --force-recreate backend ||
			fail "the backend did not become healthy; inspect 'docker compose ... ps' and the logs"
	elif $recreate_frontend; then
		# The dashboard reads its client secret file only when it starts; --wait waits for the image's
		# health check of /healthz. Through compose(), so only the checked HOOKRELAY_FRONTEND_IMAGE of the
		# environment file (equal to frontend-image-digest.txt) can be started.
		compose up --detach --wait --wait-timeout 300 --no-deps --force-recreate frontend ||
			fail "the dashboard did not become healthy; inspect 'docker compose ... logs frontend'"
	elif $recreate_postgres; then
		# Postgres renders /run/pgbackrest/pgbackrest.conf from mounted secret files only at startup.
		compose up --detach --wait --wait-timeout 300 --no-deps --force-recreate postgres ||
			fail "postgres did not become healthy; inspect 'docker compose ... ps' and the logs"
		HOOKRELAY_COMPOSE=$(compose_string) "$deploy_dir/postgres/bin/ensure-keycloak-database.sh" ||
			fail "role and database keycloak could not be ensured after recreating postgres"
	elif $recreate_keycloak; then
		# Keycloak reads keycloak.conf only when it starts; prepare_keycloak has applied the password.
		compose up --detach --wait --wait-timeout 300 --no-deps --force-recreate keycloak ||
			fail "keycloak did not become healthy; inspect 'docker compose ... logs keycloak'"
	else
		compose up --detach --wait --wait-timeout 300 --remove-orphans ||
			fail "the stack did not become healthy; inspect 'docker compose ... ps' and the logs"
	fi
	if $alertmanager_secrets_changed; then
		# Compose sees no configuration change when only the content of a secret file changed. In every
		# mode, a --recreate-* run included: its smoke tests no SMTP login, so it would pass while
		# Alertmanager kept the old key or ping URL (CodeRabbit review of PR #95, comment 4897865838).
		compose up --detach --wait --wait-timeout 300 --no-deps --force-recreate alertmanager ||
			fail "alertmanager did not become healthy after its recreation; inspect 'docker compose ... logs alertmanager'"
		note "alertmanager recreated with the rotated secret files"
	fi
	# Every mode re-rendered Alertmanager's configuration (prepare_monitoring), and a new checkout may
	# bring new rule files: load both into the running containers.
	reload_monitoring
}

# Caddy reads its configuration files only when it starts: its admin API is off (deploy/caddy/Caddyfile),
# so nothing reloads them in a running Caddy. Each file is a single-file bind mount, and a checkout
# replaces a changed file with a new one (a new inode), while the running container keeps the file it
# was created with (on Linux; Docker Desktop shows no file at all). `up` does not see such a change,
# because the caddy service of compose.prod.yml is unchanged (follow-up of R9.2-D2). So after the stack has
# started, the SHA-256 of every file the running Caddy has mounted is compared with the checkout's; on a
# difference, or when the mounted files cannot be read, Caddy is recreated, which mounts the current
# files and reads them as it starts. Then the comparison must hold, and the smoke proves that the edge
# answers with them. A file edited in place on the host (same inode) is not detected: the checkout must
# stay clean (deploy/README.md, Upgrades). Runs in every mode: a --recreate-* run after a checkout
# applies the checkout's edge as well.
caddy_configuration_mounts() { # "source<TAB>target" of every bind mount of the caddy service
	compose config --format json | python3 -c '
import json, os, sys
volumes = json.load(sys.stdin)["services"]["caddy"].get("volumes") or []
mounts = [(volume["source"], volume["target"]) for volume in volumes if volume.get("type") == "bind"]
if not mounts or not all(os.path.isfile(source) for source, _ in mounts):
    sys.exit("the caddy service mounts no configuration file, or a mount is not a file")
for source, target in mounts:
    if any(character.isspace() for character in source + target):
        sys.exit("a configuration mount of the caddy service contains white space")
    print(source + "\t" + target)
'
}

caddy_configuration_current() { # whether the running Caddy has mounted exactly the checkout's files
	local mounts source target expected actual
	mounts=$(caddy_configuration_mounts) || fail "the caddy service's configuration mounts could not be read from compose.prod.yml"
	expected=$(printf '%s\n' "$mounts" | while IFS=$'\t' read -r source target; do
		printf '%s  %s\n' "$(sha256sum <"$source" | cut -d ' ' -f 1)" "$target"
	done)
	# shellcheck disable=SC2046 # one word per target; the targets contain no white space (checked above)
	actual=$(compose exec -T caddy sha256sum $(printf '%s\n' "$mounts" | cut -f 2) 2>/dev/null) || return 1
	[ "$actual" = "$expected" ]
}

apply_caddy_configuration() {
	if caddy_configuration_current; then
		note "Caddy runs the checkout's configuration files (deploy/caddy)"
		return 0
	fi
	note "Caddy's mounted configuration files differ from the checkout's (deploy/caddy changed, or they could not be read): recreating Caddy, the edge is unreachable for a few seconds"
	# Past this point the edge may be down until Caddy starts with these files. A redeploy of an earlier
	# image (the rollback hint) does not change deploy/caddy: the cause is in the checkout's files.
	compose up --detach --wait --wait-timeout 300 --no-deps --force-recreate caddy ||
		fail "caddy did not start after its recreation, so the edge may be down: inspect 'docker compose ... logs caddy', then fix the checkout's deploy/caddy (or check out the previous release) and deploy again; redeploying an image alone does not change it"
	caddy_configuration_current ||
		fail "the recreated Caddy has not mounted the checkout's configuration files (deploy/caddy), so the edge may run other files: inspect 'docker compose ... logs caddy', then deploy again; redeploying an image alone does not change them"
	note "Caddy recreated with the checkout's configuration files (deploy/caddy)"
}

if [ "${BASH_SOURCE[0]}" != "$0" ]; then
	return 0
fi

# No step reads standard input, but Compose's exec -T forwards it: when the caller is a script piped into
# `bash -s`, deploy.sh would take the rest of that script (staging load trial of 2026-12-28).
exec </dev/null

[ "$(id -u)" -eq 0 ] || fail "run as root: the secrets directory is readable by root only"
[ -z "${DOCKER_HOST:-}${DOCKER_CONTEXT:-}" ] ||
	fail "unset DOCKER_HOST and DOCKER_CONTEXT: deploy.sh checks this host's secrets and firewall and deploys to this host's Docker"
take_deploy_lock

if $rollback; then
	# Remediation step R8.6: the previous release is the one recorded before the current one. Schema
	# rules for a rollback: docs/runbooks/deploy-rollback-rollforward.md ("no-rollback" releases).
	[ -z "${HOOKRELAY_IMAGE:-}" ] || fail "--rollback chooses the image itself: unset HOOKRELAY_IMAGE"
	previous_release=$(cat "$last_good.previous" 2>/dev/null || true)
	[ -n "$previous_release" ] ||
		fail "no earlier release is recorded in $last_good.previous: deploy a named release with HOOKRELAY_IMAGE=<reference>"
	note "rolling back from $(cat "$last_good" 2>/dev/null || echo 'an unrecorded release') to $previous_release"
	export HOOKRELAY_IMAGE=$previous_release
fi
check_environment_file
image=$(setting HOOKRELAY_IMAGE)
add_compose_overlays
check_dump_recipient
check_secrets
check_host_policy
check_postgres_volume
compose config --quiet
check_compose_environment
check_keycloak_password_rotation
check_alertmanager_secret_rotation
note "environment, secrets, host firewall and Compose configuration are valid"
if $check_only; then
	exit 0
fi

if [ "${HOOKRELAY_REQUIRE_SIGNATURE:-false}" = true ]; then
	verify_signature
fi
compose pull --quiet
if ! $recreate_postgres && ! $recreate_keycloak; then
	trap rollback_hint EXIT
	release_started=true
fi
prepare_keycloak
prepare_monitoring
start_stack
apply_caddy_configuration

# Queue bounds of config/rabbitmq/definitions.json (ADR-021 addendum), imported through the Erlang
# cookie inside the container: the application user has no management permission.
compose exec -T rabbitmq rabbitmqctl -q import_definitions /etc/rabbitmq/definitions.json
policies=$(compose exec -T rabbitmq rabbitmqctl -q list_policies -p / --no-table-headers)
for policy in hookrelay-events hookrelay-dlq; do
	printf '%s\n' "$policies" | grep -q "$policy" || fail "broker policy $policy is not applied"
done
note "broker policies hookrelay-events and hookrelay-dlq applied"

smoke
if $recreate_postgres || $recreate_keycloak; then
	note "recreated $($recreate_postgres && echo postgres || echo keycloak); backend release records unchanged"
	record_unlocked
	exit 0
fi

running=$(docker inspect --format '{{.Image}}' "$(compose ps --quiet backend)")
previous=$(cat "$last_good" 2>/dev/null || true)
if [ -n "$previous" ] && [ "$previous" != "$image" ]; then
	printf '%s\n' "$previous" >"$last_good.previous"
fi
printf '%s\n' "$image" >"$last_good"
release_started=false
note "deployed $image (image $running); recorded in $last_good"
note "with $(setting HOOKRELAY_POSTGRES_IMAGE) (image $(docker inspect --format '{{.Image}}' "$(compose ps --quiet postgres)"))"
note "with $(setting KEYCLOAK_IMAGE) (image $(docker inspect --format '{{.Image}}' "$(compose ps --quiet keycloak)"))"
note "with $(setting HOOKRELAY_FRONTEND_IMAGE) (image $(docker inspect --format '{{.Image}}' "$(compose ps --quiet frontend)"))"
if [ -s "$last_good.previous" ]; then
	note "to roll this deployment back: $deploy_dir/bin/deploy.sh --rollback (redeploys $(cat "$last_good.previous"))"
fi
record_unlocked
