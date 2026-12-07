#!/usr/bin/env bash
# Nightly logical backup of the HookRelay database (remediation step R8.5, docs/operations/backup-restore.md).
#
#   pg-dump.sh --recipient <age public key> [--out-dir DIR] [--upload] [--keep-days 7]
#   pg-dump.sh --plaintext-local-only [--out-dir DIR]        (local development and CI drills only)
#
# Writes hookrelay-<UTC>.dump (pg_dump -Fc --no-owner --no-acl of the whole application database),
# hookrelay-<UTC>.manifest.json and .manifest-after.json (per-table row counts taken before and after
# the dump, counts only), keycloak-<UTC>.dump (the same of Keycloak's database, step A.1 of
# docs/AUTH_PLAN.md, when the cluster has one: users, credential hashes, sessions and the realm's
# signing keys) and hookrelay-<UTC>.sha256 (the checksums of all of them). A dump holds customer payloads and encrypted
# signing secrets, so ENCRYPTION IS REQUIRED: without --recipient the script refuses unless
# --plaintext-local-only is given, and --upload is refused without --recipient (the dump is then
# streamed through age and the plaintext is never written to disk). The dump never goes through a
# pipe that logs content.
#
# --upload sends the artefacts to the Azure Blob container of the pgBackRest repository under the
# prefix logical/ (HOOKRELAY_BACKUP_AZURE_ACCOUNT, HOOKRELAY_BACKUP_AZURE_CONTAINER, default
# hookrelay-backups; the SAS is read from $HOOKRELAY_SECRETS_DIR/pgbackrest-repo1-azure-key and handed
# to curl on stdin, never on a command line). Local artefacts older than --keep-days (default 7) are
# deleted; the container's lifecycle rule deletes uploaded ones after 21 days (Azure guide step 10;
# backup-restore.md, "Retention").
#
# Environment: HOOKRELAY_COMPOSE (default "docker compose --env-file deploy/.env.prod -f
# deploy/compose.prod.yml", with both paths resolved from this script's checkout so that cron and
# systemd units need no cd), HOOKRELAY_PG_SERVICE (postgres), HOOKRELAY_PG_SUPERUSER (postgres),
# HOOKRELAY_DB (hookrelay), HOOKRELAY_KEYCLOAK_DB (keycloak).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)

recipient='' out_dir=./backups upload=0 plaintext=0 keep_days=7
while [ $# -gt 0 ]; do
	case $1 in
	--recipient) recipient=${2:?--recipient needs an age public key}; shift 2 ;;
	--out-dir) out_dir=${2:?}; shift 2 ;;
	--keep-days) keep_days=${2:?}; shift 2 ;;
	--upload) upload=1; shift ;;
	--plaintext-local-only) plaintext=1; shift ;;
	*) echo "pg-dump: unknown argument $1" >&2; exit 2 ;;
	esac
done
if [ -n "$recipient" ] && [ "$plaintext" = 1 ]; then
	echo "pg-dump: --recipient and --plaintext-local-only exclude each other" >&2
	exit 2
fi
if [ "$upload" = 1 ] && [ -z "$recipient" ]; then
	echo "pg-dump: refusing to upload without encryption: give --recipient <age public key>" >&2
	exit 2
fi
if [ -z "$recipient" ] && [ "$plaintext" = 0 ]; then
	echo "pg-dump: refusing to write an unencrypted dump: give --recipient <age public key> (or --plaintext-local-only for a local drill)" >&2
	exit 2
fi
[[ $keep_days =~ ^[0-9]+$ ]] || { echo "pg-dump: --keep-days must be a number" >&2; exit 2; }
if [ -n "$recipient" ] && ! command -v age >/dev/null 2>&1; then
	echo "pg-dump: age is not installed (https://github.com/FiloSottile/age)" >&2
	exit 2
fi

repo=$(cd "$here/../.." && pwd)
read -r -a compose <<<"${HOOKRELAY_COMPOSE:-docker compose --env-file $repo/deploy/.env.prod -f $repo/deploy/compose.prod.yml}"
service=${HOOKRELAY_PG_SERVICE:-postgres}
superuser=${HOOKRELAY_PG_SUPERUSER:-postgres}
database=${HOOKRELAY_DB:-hookrelay}
keycloak_database=${HOOKRELAY_KEYCLOAK_DB:-keycloak}
# shellcheck source=scripts/backup/deadline.sh
. "$here/deadline.sh"
# Every in-container command stops at the job's deadline when deploy/bin/host-state.py set one.
in_container() { set_deadline; "${compose[@]}" exec -T "$service" ${deadline[@]+"${deadline[@]}"} "$@"; }
psql_manifest() { in_container psql -U "$superuser" -d "$database" -At -v ON_ERROR_STOP=1 -f - <"$here/manifest.sql"; }
sha256() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$@"; else shasum -a 256 "$@"; fi; }

mkdir -p "$out_dir"
umask 077
stamp=$(date -u +%Y%m%dT%H%M%SZ)
name=hookrelay-$stamp
base="$out_dir/$name"
keycloak_base="$out_dir/keycloak-$stamp"
trap 'rm -f "$base.dump.partial" "$base.dump.age.partial" "$keycloak_base.dump.partial" "$keycloak_base.dump.age.partial"' EXIT

# dump_database <database> <file base>: writes the artefact and sets $dumped to its path. Called
# directly, never in a command substitution: Bash clears errexit inside $(...), so a pg_dump that
# fails after writing output would otherwise still be renamed, checksummed and uploaded. Every
# failure therefore also exits explicitly, and the partial file is renamed only on success.
dump_database() {
	local command=(in_container pg_dump -Fc --no-owner --no-acl -U "$superuser" -d "$1")
	local partial final
	if [ -n "$recipient" ]; then
		# The plaintext dump never touches the disk: pg_dump streams into age, and pipefail fails the
		# pipeline when either side fails.
		partial=$2.dump.age.partial final=$2.dump.age
		"${command[@]}" | age -r "$recipient" -o "$partial" ||
			{ echo "pg-dump: the encrypted dump of $1 failed" >&2; exit 1; }
	else
		partial=$2.dump.partial final=$2.dump
		"${command[@]}" >"$partial" || { echo "pg-dump: the dump of $1 failed" >&2; exit 1; }
	fi
	[ -s "$partial" ] || { echo "pg-dump: the dump of $1 is empty" >&2; exit 1; }
	mv "$partial" "$final" || { echo "pg-dump: cannot rename the dump of $1" >&2; exit 1; }
	dumped=$final
}

psql_manifest >"$base.manifest.json"
dump_database "$database" "$base"
artefact=$dumped
psql_manifest >"$base.manifest-after.json"
artefacts=("$artefact" "$base.manifest.json" "$base.manifest-after.json")
# Keycloak's database (step A.1), in the same container, with the same encryption, when it exists.
set_deadline # here, not inside the command substitution: an exit there would not stop the script
has_keycloak=$("${compose[@]}" exec -T "$service" ${deadline[@]+"${deadline[@]}"} psql -U "$superuser" -d postgres -At -v ON_ERROR_STOP=1 \
	-c "SELECT count(*) FROM pg_database WHERE datname = '$keycloak_database'")
if [ "$has_keycloak" = 1 ]; then
	dump_database "$keycloak_database" "$keycloak_base"
	keycloak_artefact=$dumped
	artefacts+=("$keycloak_artefact")
	echo "pg-dump: wrote $keycloak_artefact ($(wc -c <"$keycloak_artefact" | tr -d ' ') bytes), database $keycloak_database"
fi
(cd "$out_dir" && sha256 "${artefacts[@]##*/}") >"$base.sha256"
echo "pg-dump: wrote $artefact ($(wc -c <"$artefact" | tr -d ' ') bytes) with manifests and checksums"

if [ "$upload" = 1 ]; then
	account=${HOOKRELAY_BACKUP_AZURE_ACCOUNT:?set HOOKRELAY_BACKUP_AZURE_ACCOUNT}
	container=${HOOKRELAY_BACKUP_AZURE_CONTAINER:-hookrelay-backups}
	sas_file=${HOOKRELAY_SECRETS_DIR:?set HOOKRELAY_SECRETS_DIR}/pgbackrest-repo1-azure-key
	[ -r "$sas_file" ] || { echo "pg-dump: cannot read $sas_file" >&2; exit 1; }
	sas=$(cat "$sas_file")
	sas=${sas#\?}
	for file in "${artefacts[@]}" "$base.sha256"; do
		# The URL (which carries the SAS) goes to curl on stdin; nothing secret is in argv or output.
		printf 'url = "https://%s.blob.core.windows.net/%s/logical/%s?%s"\n' \
			"$account" "$container" "$(basename "$file")" "$sas" |
			curl --silent --show-error --fail --config - --request PUT --header 'x-ms-blob-type: BlockBlob' \
				--header 'x-ms-version: 2023-11-03' --upload-file "$file" --output /dev/null
	done
	echo "pg-dump: uploaded to $container/logical/ (encrypted)"
fi

find "$out_dir" -maxdepth 1 \( -name 'hookrelay-*' -o -name 'keycloak-*' \) -type f -mmin "+$((keep_days * 1440))" -delete
