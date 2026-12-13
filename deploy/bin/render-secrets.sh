#!/usr/bin/env bash
# Renders the secret files of deploy/compose.prod.yml from the secret store into
# HOOKRELAY_SECRETS_DIR (remediation steps R8.4 and R8.4b, ADR-025; procedure in docs/secrets.md). Run
# as root on the host; the files are then owned by root, which deploy/bin/deploy.sh requires. On the
# beta host deploy/bin/unlock.sh runs it, with the age identity it read from standard input into a
# private tmpfs file, and the target is the tmpfs directory /run/hookrelay/secrets.
#
#   render-secrets.sh --provider sops --source /etc/hookrelay/hookrelay.prod.enc.yaml \
#     --target /run/hookrelay/secrets --age-key /run/hookrelay/.unlock.XXXXXXXX/age.key
#   render-secrets.sh --provider file --source DIRECTORY --target /run/hookrelay/secrets
#
#   --provider sops   decrypts a SOPS file (YAML or JSON, one flat map of the names below) with
#                     the host's age identity, --age-key FILE (required: there is no default, because
#                     the identity is never stored on a disk of the host, ADR-025)
#   --provider file   reads a plain directory holding one file per name below; for tests and as
#                     the hand-off point of a vendor secret-manager CLI
#   --source must be owned by the caller and closed to group and others (a SOPS file: not writable
#   by them); the age identity must be owned by the caller and closed to group and others.
#
# Store names (docs/secrets.md, inventory). Each becomes one file named as the property or
# Compose secret it feeds; a value may end with one newline, which is dropped:
#   hookrelay.signing.encryption-key       required  standard base64 of 32 bytes: the master key
#   hookrelay.signing.decryption-keys.<v>  optional  a retired master key of version <v> (1 to 32 of
#                                                    [A-Za-z0-9_-], a letter or digit first: the
#                                                    binding drops a leading dash), rendered as the
#                                                    file <v> of the directory
#                                                    hookrelay.signing.decryption-keys (one Compose
#                                                    secret; the backend binds it as
#                                                    hookrelay.signing.decryption-keys.<v>)
#   spring.datasource.password             required  32 or more letters or digits
#   spring.rabbitmq.password               required  32 or more letters or digits
#   postgres-superuser-password            required  32 or more letters or digits, not the application's
#   pgbackrest-repo1-azure-key             required  backups (step R8.5): a service SAS of one Blob
#                                                    container (sr=c) with an expiry (se=) or a stored
#                                                    access policy (si=)
#   pgbackrest-repo1-cipher-pass           required  backups (step R8.5): repository passphrase, 32 or
#                                                    more of [A-Za-z0-9+/=_-]
#   keycloak-db-password                   required  Keycloak (step A.1): the password of PostgreSQL role
#                                                    keycloak, 32 or more of [A-Za-z0-9] ONLY (40 are
#                                                    generated): keycloak.conf is read by SmallRye
#                                                    configuration, which interprets ${...} and
#                                                    backslashes, and the psql literal of the role script
#                                                    must need no escaping
#   keycloak-dashboard-client-secret       required  Keycloak: the client secret of hookrelay-dashboard,
#                                                    base64url of 32 random bytes (43 or more of
#                                                    [A-Za-z0-9_-]); configure-realm.sh sets it, the
#                                                    frontend (F.3) sends it
#   hookrelay.console.keycloak-admin.client-secret
#                                          required  Keycloak: the client secret of hookrelay-backend-admin,
#                                                    same format; configure-realm.sh sets it, the backend
#                                                    (A.7) binds it as this property
#   keycloak-smtp-password                 optional  Keycloak: the SMTP relay password, one line, only with
#                                                    KEYCLOAK_SMTP_ENABLED=true (configure-realm.sh)
#   grafana-admin-password                 required  monitoring (ADR-040): Grafana's administrator password,
#                                                    32 or more letters or digits; Grafana reads it on its
#                                                    first start (GF_SECURITY_ADMIN_PASSWORD__FILE)
#   alertmanager-smtp-password             optional  monitoring (ADR-040): the SMTP relay password of the
#                                                    alert email, one line of 8 or more printable
#                                                    characters; deploy.sh requires it with
#                                                    HOOKRELAY_ALERT_RECEIVER=email (the beta host and
#                                                    production), the staging host's private receivers
#                                                    need none
#   alertmanager-heartbeat-url             optional  monitoring (ADR-040): the Healthchecks.io ping URL of
#                                                    the host's dead man's switch, one https:// URL on the
#                                                    default port without query or credentials (it holds
#                                                    the check's secret UUID), the ping URL itself and not
#                                                    one of its signal URLs (no trailing /, /fail, /start,
#                                                    /log or exit status); deploy.sh requires it with
#                                                    HOOKRELAY_ALERT_RECEIVER=email
#   resend-api-key                         optional  the backend's Resend API key (sending access,
#                                                    restricted to the sending domain): re_ and 20 or more
#                                                    of [A-Za-z0-9_], not Keycloak's or Alertmanager's
#                                                    SMTP password;
#                                                    required by deploy.sh with HOOKRELAY_EMAIL_ENABLED=true,
#                                                    mounted by deploy/compose.email.yml (docs/EMAIL_PLAN.md)
# The script derives rabbitmq-application-password.conf ("default_pass = <spring.rabbitmq.password>"),
# keycloak.conf (the single line "db-password=<keycloak-db-password>", Keycloak's --config-file) and,
# when the store holds alertmanager-heartbeat-url, alertmanager-heartbeat-fail-url: that URL with /fail
# appended, the check's failure signal, which Alertmanager sends while alert email fails (decision 47
# of ADR-040). Derived files are refused in the store.
# The key version is SIGNING_KEY_VERSION in deploy/.env.prod and never a file here: an imported
# hookrelay.signing.key-version file would override it (SigningPropertiesBindingTest).
#
# Output. The whole store is decrypted and checked in a private directory next to --target first;
# a refusal changes nothing. The target is then updated in place: every new file is written next to
# its final name and renamed over it, and names the store no longer holds are removed. The two
# directories keep their identity, because Docker resolves a bind mount's source path when a
# container starts (a replaced directory leaves Docker Desktop's file sharing, and running
# containers, holding the deleted one). The target directory is mode 0700, every file 0444 and the
# key-ring directory 0555: Compose bind-mounts the files into containers that run as different
# non-root users and ignores uid, gid and mode, so the 0700 directory is what keeps other host users
# out (deploy/README.md). Running containers keep the values they read at startup; recreate the
# backend to apply a change.
#
# The script prints names, never values, holds no secret in a shell variable (tracing is switched
# off as well) and exits 1 on any refusal, 2 on a usage error.
set -euo pipefail
set +o xtrace

deploy_dir=$(cd "$(dirname "$0")/.." && pwd -P)
repository=$(dirname "$deploy_dir")
provider=
source_path=
target=
age_key=

usage() {
	echo "usage: render-secrets.sh --provider sops --source FILE --target DIRECTORY --age-key FILE" >&2
	echo "       render-secrets.sh --provider file --source DIRECTORY --target DIRECTORY" >&2
	exit 2
}

fail() {
	echo "render-secrets: $*" >&2
	exit 1
}

note() {
	echo "render-secrets: $*"
}

while [ $# -gt 0 ]; do
	case "$1" in
	--provider | --source | --target | --age-key)
		if [ $# -lt 2 ] || [ -z "$2" ]; then usage; fi
		case "$1" in
		--provider) provider=$2 ;;
		--source) source_path=$2 ;;
		--target) target=$2 ;;
		--age-key) age_key=$2 ;;
		esac
		shift 2
		;;
	*) usage ;;
	esac
done
case "$provider" in
sops | file) ;;
*) usage ;;
esac
if [ -z "$source_path" ] || [ -z "$target" ]; then usage; fi
if [ "$provider" = sops ] && [ -z "$age_key" ]; then usage; fi
[[ $target == /* ]] || fail "--target must be an absolute path"
target=${target%/}
[ -n "$target" ] || fail "--target must not be /"

required=(hookrelay.signing.encryption-key spring.datasource.password spring.rabbitmq.password
	postgres-superuser-password pgbackrest-repo1-azure-key pgbackrest-repo1-cipher-pass
	keycloak-db-password keycloak-dashboard-client-secret hookrelay.console.keycloak-admin.client-secret
	grafana-admin-password)
optional=(keycloak-smtp-password alertmanager-smtp-password alertmanager-heartbeat-url resend-api-key)
keyring=hookrelay.signing.decryption-keys
derived=rabbitmq-application-password.conf
keycloak_conf=keycloak.conf
heartbeat_fail=alertmanager-heartbeat-fail-url

# Standard library helpers; none prints a value: "explode" writes a decrypted SOPS map read from
# stdin into one file per name, "copy" copies a value without its trailing newline, "key" checks a
# 32-byte standard base64 key, "fail-url" writes a checked ping URL with /fail appended.
# shellcheck disable=SC2016 # the program is Python, not shell
helper='
import base64, binascii, json, os, re, sys

def fail(message):
    print("render-secrets: " + message, file=sys.stderr)
    sys.exit(1)

def value_bytes(data, where):
    if data.endswith(b"\n"):
        data = data[:-1]
    if b"\n" in data or b"\r" in data or not data:
        fail(where + " must be one non-empty line")
    return data

command, *arguments = sys.argv[1:]
if command == "explode":
    try:
        store = json.load(sys.stdin)
    except ValueError:
        fail("the decrypted store is not a JSON object")
    if not isinstance(store, dict):
        fail("the decrypted store is not a map")
    for name, value in store.items():
        if not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", name):
            fail("the store holds a name that is not a file name")
        if not isinstance(value, str):
            fail(name + " is not a string in the store")
        with open(os.path.join(arguments[0], name), "xb") as file:
            file.write(value_bytes(value.encode("utf-8"), name))
elif command == "copy":
    with open(arguments[0], "rb") as file:
        data = value_bytes(file.read(), arguments[2])
    with open(arguments[1], "xb") as file:
        file.write(data)
elif command == "fail-url":
    with open(arguments[0], "rb") as file:
        data = value_bytes(file.read(), arguments[2])
    with open(arguments[1], "xb") as file:
        file.write(data + b"/fail")
elif command == "key":
    with open(arguments[0], "rb") as file:
        data = file.read()
    try:
        valid = len(base64.b64decode(data, validate=True)) == 32
    except (binascii.Error, ValueError):
        valid = False
    sys.exit(0 if valid else 1)
'

py() { python3 -c "$helper" "$@"; }

# "<owner uid> <octal mode>" of a path itself, never of a symbolic link's target (GNU or BSD stat).
if stat -c '%u' / >/dev/null 2>&1; then
	owner_mode() { stat -c '%u %a' "$1"; }
else
	owner_mode() { stat -f '%u %Lp' "$1"; }
fi

kind_of() {
	if [ -L "$1" ]; then echo link; elif [ -d "$1" ]; then echo dir; elif [ -f "$1" ]; then echo file; else echo other; fi
}

# Refuses a path that is not of the expected kind (a symbolic link never is), not owned by the
# caller, or carries any permission bit of the forbidden octal mask.
check_path() { # path, expected kind, forbidden octal mask, label
	local kind owner mode
	[ -e "$1" ] || [ -L "$1" ] || fail "$4 does not exist: $1"
	kind=$(kind_of "$1")
	[ "$kind" = "$2" ] || fail "$4 must be a $2, not a $kind: $1"
	read -r owner mode < <(owner_mode "$1")
	[ "$owner" = "$(id -u)" ] || fail "$4 must be owned by uid $(id -u): $1"
	[ $((8#$mode & 8#$3)) -eq 0 ] || fail "$4 has loose permissions ($mode): $1"
}

[ -d "$(dirname "$target")" ] || fail "the parent of --target does not exist: $(dirname "$target")"
parent=$(cd "$(dirname "$target")" && pwd -P)
target=$parent/$(basename "$target")
read -r owner mode < <(owner_mode "$parent")
{ [ "$owner" = "$(id -u)" ] || [ "$owner" = 0 ]; } || fail "the parent of --target must be owned by root or uid $(id -u): $parent"
[ $((8#$mode & 8#022)) -eq 0 ] || fail "the parent of --target is writable by group or others: $parent"
case "$target/" in
"$repository"/*) fail "--target is inside the repository checkout; secrets are never written there" ;;
esac
if command -v git >/dev/null 2>&1 &&
	[ "$(git -C "$parent" rev-parse --is-inside-work-tree 2>/dev/null || true)" = true ]; then
	fail "--target is inside a Git work tree; secrets are never written there"
fi
if [ -e "$target" ] || [ -L "$target" ]; then
	check_path "$target" dir 077 "the existing --target"
	[ "$(owner_mode "$target" | cut -d ' ' -f 2)" = 700 ] || fail "the existing --target must have mode 0700: $target"
fi

umask 077
work=$(mktemp -d "$parent/.render-secrets.XXXXXXXX")
installing=false
cleanup() {
	if $installing; then
		find "$target" -name '*.render-new' -type f -exec rm -f {} + 2>/dev/null || true
		chmod 0555 "$target/$keyring" 2>/dev/null || true
	fi
	find "$work" -type d -exec chmod u+w {} + 2>/dev/null || true
	rm -rf "$work"
}
trap cleanup EXIT
store=$work/store
render=$work/render
mkdir "$store" "$render"

if [ "$provider" = sops ]; then
	command -v sops >/dev/null 2>&1 || fail "sops is not installed (docs/secrets.md, host tools)"
	check_path "$source_path" file 022 "the SOPS file"
	check_path "$age_key" file 077 "the age identity"
	mkdir "$work/home"
	# A clean environment: only this age identity decrypts, and no token or cloud credential of the
	# caller's environment or home directory is visible to sops (advisory GHSA-jgf3-f6rg-8x3h).
	env -i PATH="$PATH" HOME="$work/home" SOPS_AGE_KEY_FILE="$age_key" \
		sops --decrypt --output-type json "$source_path" | py explode "$store" ||
		fail "could not decrypt $source_path with the age identity $age_key"
else
	check_path "$source_path" dir 077 "the source directory"
	for path in "$source_path"/* "$source_path"/.[!.]*; do
		[ -e "$path" ] || [ -L "$path" ] || continue
		check_path "$path" file 077 "the source file"
		py copy "$path" "$store/$(basename "$path")" "$(basename "$path")"
	done
fi

# Every name must be known; the content of each is checked before anything is written.
retired=0
for path in "$store"/* "$store"/.[!.]*; do
	[ -e "$path" ] || continue
	name=$(basename "$path")
	case "$name" in
	"$keyring".*)
		version=${name#"$keyring".}
		[[ $version =~ ^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$ ]] ||
			fail "$name: the version must be 1 to 32 of [A-Za-z0-9_-] and start with a letter or digit"
		py key "$path" || fail "$name must be standard base64 of 32 bytes"
		retired=$((retired + 1))
		;;
	hookrelay.signing.encryption-key)
		py key "$path" || fail "$name must be standard base64 of 32 bytes (openssl rand -base64 32)"
		;;
	spring.datasource.password | spring.rabbitmq.password | postgres-superuser-password)
		LC_ALL=C grep -Eqx '[A-Za-z0-9]{32,}' "$path" || fail "$name must be 32 or more letters or digits (openssl rand -hex 32)"
		;;
	pgbackrest-repo1-azure-key)
		LC_ALL=C grep -Eqx '\??[A-Za-z0-9%._~+/=&-]+' "$path" || fail "$name is not a SAS token"
		LC_ALL=C grep -Eq '(^|[?&])sr=c(&|$)' "$path" || fail "$name must be a service SAS of one container (sr=c)"
		LC_ALL=C grep -Eq '(^|[?&])sig=' "$path" || fail "$name has no signature (sig=)"
		LC_ALL=C grep -Eq '(^|[?&])(se|si)=' "$path" || fail "$name needs an expiry (se=) or a stored access policy (si=)"
		if LC_ALL=C grep -Eq '(^|[?&])(ss|srt)=' "$path"; then
			fail "$name is an account SAS; use a service SAS of the backup container"
		fi
		;;
	pgbackrest-repo1-cipher-pass)
		LC_ALL=C grep -Eqx '[A-Za-z0-9+/=_-]{32,}' "$path" || fail "$name must be 32 or more of [A-Za-z0-9+/=_-] (openssl rand -base64 48)"
		;;
	keycloak-db-password)
		# Letters and digits only: keycloak.conf is SmallRye configuration (${...} and backslashes are
		# interpreted) and the role script's psql literal must need no escaping (docs/AUTH_PLAN.md A.1 G.4).
		LC_ALL=C grep -Eqx '[A-Za-z0-9]{32,}' "$path" ||
			fail "$name must be 32 or more letters or digits (LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 40)"
		;;
	keycloak-dashboard-client-secret | hookrelay.console.keycloak-admin.client-secret)
		LC_ALL=C grep -Eqx '[A-Za-z0-9_-]{43,}' "$path" ||
			fail "$name must be base64url of 32 or more random bytes (openssl rand -base64 32 | tr '+/' '-_' | tr -d '=')"
		;;
	keycloak-smtp-password | alertmanager-smtp-password)
		LC_ALL=C grep -Eqx '[[:print:]]{8,}' "$path" || fail "$name must be one line of 8 or more printable characters"
		;;
	alertmanager-heartbeat-url)
		# Port 443 only (the host policy admits no other for it), no credentials, no query.
		LC_ALL=C grep -Eqx 'https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:443)?/[A-Za-z0-9._~/-]+' "$path" ||
			fail "$name must be one https:// URL on port 443 without credentials or query (the Healthchecks.io ping URL of the check)"
		# The check's ping URL itself: alertmanager-heartbeat-fail-url appends /fail to it (decision 47).
		if LC_ALL=C grep -Eq '/(fail|start|log|[0-9]+)?$' "$path"; then
			fail "$name must be the check's ping URL itself, not one of its signal URLs: no trailing /, /fail, /start, /log or exit status"
		fi
		;;
	grafana-admin-password)
		LC_ALL=C grep -Eqx '[A-Za-z0-9]{32,}' "$path" || fail "$name must be 32 or more letters or digits (openssl rand -hex 32)"
		;;
	resend-api-key)
		# The shape of the documented key format (re_ followed by letters, digits and underscores);
		# Resend shows a key once, at creation (docs/EMAIL_PLAN.md Section 12.1).
		LC_ALL=C grep -Eqx 're_[A-Za-z0-9_]{20,}' "$path" || fail "$name must be a Resend API key (re_ and 20 or more of [A-Za-z0-9_])"
		;;
	hookrelay.signing.key-version)
		fail "$name is not a secret: set SIGNING_KEY_VERSION in deploy/.env.prod (a file would override it)"
		;;
	"$derived")
		fail "$name is derived from spring.rabbitmq.password; remove it from the store"
		;;
	"$keycloak_conf")
		fail "$name is derived from keycloak-db-password; remove it from the store"
		;;
	"$heartbeat_fail")
		fail "$name is derived from alertmanager-heartbeat-url; remove it from the store"
		;;
	*) fail "unknown name in the store: $name (docs/secrets.md, inventory)" ;;
	esac
done
for name in "${required[@]}"; do
	[ -f "$store/$name" ] || fail "required secret $name is missing from the store"
done
if cmp -s "$store/spring.datasource.password" "$store/postgres-superuser-password"; then
	fail "postgres-superuser-password must differ from spring.datasource.password"
fi
for other in spring.datasource.password postgres-superuser-password; do
	if cmp -s "$store/keycloak-db-password" "$store/$other"; then
		fail "keycloak-db-password must differ from $other (role keycloak is a role of its own)"
	fi
done
if cmp -s "$store/keycloak-dashboard-client-secret" "$store/hookrelay.console.keycloak-admin.client-secret"; then
	fail "the two Keycloak client secrets must differ"
fi
# Every other password, the optional SMTP passwords included (CodeRabbit review of PR #95, comment
# 4897865840): their own check admits any 8 or more printable characters, a Grafana value too.
for other in spring.datasource.password spring.rabbitmq.password postgres-superuser-password keycloak-db-password \
	keycloak-smtp-password alertmanager-smtp-password; do
	[ -f "$store/$other" ] || continue
	if cmp -s "$store/grafana-admin-password" "$store/$other"; then
		fail "grafana-admin-password must differ from $other"
	fi
done
# Each sender has its own Resend key (docs/EMAIL_PLAN.md Section 12.1): the backend's, Keycloak's
# SMTP password and Alertmanager's SMTP password (ADR-040) are separate keys, so one can be revoked
# without stopping the others.
for other in keycloak-smtp-password alertmanager-smtp-password; do
	if [ -f "$store/resend-api-key" ] && [ -f "$store/$other" ] && cmp -s "$store/resend-api-key" "$store/$other"; then
		fail "resend-api-key must differ from $other: use separate Resend keys for the backend, Keycloak and Alertmanager"
	fi
done
for path in "$store/$keyring".*; do
	[ -e "$path" ] || continue
	if cmp -s "$path" "$store/hookrelay.signing.encryption-key"; then
		fail "$(basename "$path") is the current master key; a retired key must be the previous one"
	fi
done

# The new file set, complete, in the private directory.
for name in "${required[@]}" "${optional[@]}"; do
	[ -f "$store/$name" ] || continue
	cp "$store/$name" "$render/$name"
done
mkdir "$render/$keyring"
for path in "$store/$keyring".*; do
	[ -e "$path" ] || continue
	cp "$path" "$render/$keyring/${path##*/"$keyring".}"
done
{
	printf 'default_pass = '
	cat "$store/spring.rabbitmq.password"
	printf '\n'
} >"$render/$derived"
{
	printf 'db-password='
	cat "$store/keycloak-db-password"
	printf '\n'
} >"$render/$keycloak_conf"
if [ -f "$store/alertmanager-heartbeat-url" ]; then
	py fail-url "$store/alertmanager-heartbeat-url" "$render/$heartbeat_fail" alertmanager-heartbeat-url
fi

# Update the target in place (see Output above). Only regular files and the key-ring directory may
# be in it, owned by the caller and writable by nobody else.
if [ -e "$target" ]; then
	for path in "$target"/* "$target"/.[!.]*; do
		[ -e "$path" ] || [ -L "$path" ] || continue
		if [ "$(basename "$path")" = "$keyring" ]; then
			check_path "$path" dir 022 "the existing key-ring directory"
			for entry in "$path"/* "$path"/.[!.]*; do
				[ -e "$entry" ] || [ -L "$entry" ] || continue
				check_path "$entry" file 022 "an existing retired key"
			done
		else
			check_path "$path" file 022 "an existing secret file"
		fi
	done
else
	mkdir -m 0700 "$target"
fi
installing=true
[ -d "$target/$keyring" ] || mkdir -m 0700 "$target/$keyring"
chmod 0700 "$target/$keyring"
staged=()
for path in "$render"/* "$render/$keyring"/*; do
	[ -f "$path" ] || continue
	final=$target/${path#"$render"/}
	cp "$path" "$final.render-new"
	chmod 0444 "$final.render-new"
	staged+=("$final")
done
for final in "${staged[@]}"; do
	mv -f "$final.render-new" "$final"
done
for path in "$target"/* "$target/$keyring"/*; do
	[ -f "$path" ] || continue
	[ -e "$render/${path#"$target"/}" ] || rm -f "$path"
done
chmod 0555 "$target/$keyring"
chmod 0700 "$target"
installing=false

for path in "$target"/*; do
	name=$(basename "$path")
	[ "$name" = "$keyring" ] || note "rendered $name"
done
for path in "$target/$keyring"/*; do
	[ -e "$path" ] || continue
	note "rendered $keyring/$(basename "$path") (retired signing key $(basename "$path"))"
done
note "$target holds $(find "$target" -type f | wc -l | tr -d ' ') secret files, $retired of them retired signing keys;" \
	"containers read them when they start (deploy/bin/deploy.sh; deploy.sh --recreate-backend or --recreate-postgres when only secrets changed)"
