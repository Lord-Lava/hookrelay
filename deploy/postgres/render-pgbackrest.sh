#!/usr/bin/env bash
# Writes the pgBackRest configuration of this container to $PGBACKREST_CONFIG (remediation step R8.5).
#
# Secrets come from files, never from the environment or the image:
#   $HOOKRELAY_SECRETS_PATH/pgbackrest-repo1-cipher-pass   repository passphrase (required, 32+ characters)
#   $HOOKRELAY_SECRETS_PATH/pgbackrest-repo1-azure-key     service SAS of one container (azure only)
# Settings (not secret):
#   HOOKRELAY_PGBACKREST_REPO_TYPE       azure (default; the beta host) or posix (CI and local drills)
#   HOOKRELAY_PGBACKREST_REPO_PATH       path inside the repository (azure default /hookrelay) or the
#                                        directory of the posix repository (default /var/lib/pgbackrest):
#                                        an absolute path of 1 to 100 of [A-Za-z0-9._/-] after the slash,
#                                        without an empty, . or .. segment or a trailing slash (the rule
#                                        of deploy/bin/deploy.sh; restore drills pass the caller's value)
#   HOOKRELAY_PGBACKREST_AZURE_ACCOUNT   storage account name (azure)
#   HOOKRELAY_PGBACKREST_AZURE_CONTAINER container name (default hookrelay-backups)
# The repository is always encrypted (repo1-cipher-type=aes-256-cbc); there is no unencrypted mode.
# TLS to Azure is always verified (repo1-storage-verify-tls=y) against the image's Debian CA bundle,
# named explicitly (repo1-storage-ca-file) so that neither OpenSSL's default paths nor SSL_CERT_FILE
# decide the trust store; the container refuses to start when that bundle is unusable
# (check-ca-bundle.sh), because every archive-push would fail and WAL would fill the disk.
# Backups expire by time: pgBackRest keeps the newest full backup that is at least 21 days old, so
# with weekly fulls the oldest full is under 28 days old; with Blob soft delete (7 days) no backup
# outlives 35 days (the maximum backup lifetime of docs/operations/backup-restore.md). Differentials:
# the last 7 (a count, not days); they expire with their full backup in any case.
# File logging is off: the log path is a 16 MiB tmpfs that only a restart clears, and a full log would
# make archive-push fail. Warnings reach PostgreSQL's stderr log through log-level-console.
set -euo pipefail
umask 077

secrets=${HOOKRELAY_SECRETS_PATH:-/run/secrets}
type=${HOOKRELAY_PGBACKREST_REPO_TYPE:-azure}
config=${PGBACKREST_CONFIG:-/run/pgbackrest/pgbackrest.conf}
fail() {
	echo "render-pgbackrest: $*" >&2
	exit 1
}

[ -s "$secrets/pgbackrest-repo1-cipher-pass" ] || fail "missing secret file pgbackrest-repo1-cipher-pass (the repository is always encrypted)"
LC_ALL=C grep -Eqx '[A-Za-z0-9+/=_-]{32,}' "$secrets/pgbackrest-repo1-cipher-pass" ||
	fail "pgbackrest-repo1-cipher-pass must be 32 or more of [A-Za-z0-9+/=_-]"
cipher_pass=$(cat "$secrets/pgbackrest-repo1-cipher-pass")
repo_path=${HOOKRELAY_PGBACKREST_REPO_PATH:-}
if [ -n "$repo_path" ]; then
	[[ $repo_path =~ ^/[A-Za-z0-9._/-]{1,100}$ ]] && [[ $repo_path/ != *//* && $repo_path/ != */./* && $repo_path/ != */../* ]] ||
		fail "HOOKRELAY_PGBACKREST_REPO_PATH must be an absolute path of 1 to 100 of [A-Za-z0-9._/-] after the slash, without an empty, . or .. segment or a trailing slash"
fi

case $type in
azure)
	account=${HOOKRELAY_PGBACKREST_AZURE_ACCOUNT:?set HOOKRELAY_PGBACKREST_AZURE_ACCOUNT}
	container=${HOOKRELAY_PGBACKREST_AZURE_CONTAINER:-hookrelay-backups}
	[[ $account =~ ^[a-z0-9]{3,24}$ ]] || fail "HOOKRELAY_PGBACKREST_AZURE_ACCOUNT is not a storage account name"
	[[ $container =~ ^[a-z0-9][a-z0-9-]{2,62}$ ]] || fail "HOOKRELAY_PGBACKREST_AZURE_CONTAINER is not a container name"
	[ -s "$secrets/pgbackrest-repo1-azure-key" ] || fail "missing secret file pgbackrest-repo1-azure-key"
	check-ca-bundle.sh >/dev/null || fail "no usable CA bundle: TLS to Azure Blob Storage cannot be verified"
	sas=$(cat "$secrets/pgbackrest-repo1-azure-key")
	sas=${sas#\?}
	repo_lines="repo1-type=azure
repo1-path=${repo_path:-/hookrelay}
repo1-azure-account=$account
repo1-azure-container=$container
repo1-azure-key-type=sas
repo1-azure-key=$sas
repo1-storage-verify-tls=y
repo1-storage-ca-file=/etc/ssl/certs/ca-certificates.crt"
	;;
posix)
	repo_lines="repo1-type=posix
repo1-path=${repo_path:-/var/lib/pgbackrest}"
	;;
*) fail "HOOKRELAY_PGBACKREST_REPO_TYPE must be azure or posix" ;;
esac

mkdir -p "$(dirname "$config")"
tmp=$(mktemp "$config.XXXXXX")
cat >"$tmp" <<CONF
[global]
$repo_lines
repo1-cipher-type=aes-256-cbc
repo1-cipher-pass=$cipher_pass
repo1-retention-full-type=time
repo1-retention-full=21
repo1-retention-diff=7
start-fast=y
compress-type=zst
archive-async=n
process-max=2
log-level-console=warn
log-level-file=off
log-path=/run/pgbackrest/log
lock-path=/run/pgbackrest/lock
spool-path=/run/pgbackrest/spool

[hookrelay]
pg1-path=${PGDATA:-/var/lib/postgresql/18/docker}
pg1-socket-path=/var/run/postgresql
pg1-user=postgres
CONF
mkdir -p /run/pgbackrest/log /run/pgbackrest/lock /run/pgbackrest/spool
mv "$tmp" "$config"
