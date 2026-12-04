#!/usr/bin/env bash
# Nightly logical backup of the HookRelay database (remediation step R8.5, docs/operations/backup-restore.md).
#
#   pg-dump.sh --recipient <age public key> [--out-dir DIR] [--upload] [--keep-days 7]
#   pg-dump.sh --plaintext-local-only [--out-dir DIR]        (local development and CI drills only)
#
# Writes hookrelay-<UTC>.dump (pg_dump -Fc --no-owner --no-acl of the whole application database),
# hookrelay-<UTC>.manifest.json and .manifest-after.json (per-table row counts taken before and after
# the dump, counts only), and hookrelay-<UTC>.sha256. A dump holds customer payloads and encrypted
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
# HOOKRELAY_DB (hookrelay).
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
psql_manifest() { "${compose[@]}" exec -T "$service" psql -U "$superuser" -d "$database" -At -v ON_ERROR_STOP=1 -f - <"$here/manifest.sql"; }
sha256() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$@"; else shasum -a 256 "$@"; fi; }

mkdir -p "$out_dir"
umask 077
name=hookrelay-$(date -u +%Y%m%dT%H%M%SZ)
base="$out_dir/$name"
trap 'rm -f "$base.dump.partial" "$base.dump.age.partial"' EXIT

dump_command=("${compose[@]}" exec -T "$service" pg_dump -Fc --no-owner --no-acl -U "$superuser" -d "$database")
psql_manifest >"$base.manifest.json"
if [ -n "$recipient" ]; then
	# The plaintext dump never touches the disk: pg_dump streams into age (pipefail fails the pipeline
	# when either side fails) and the partial file is renamed only on success.
	"${dump_command[@]}" | age -r "$recipient" -o "$base.dump.age.partial"
	psql_manifest >"$base.manifest-after.json"
	[ -s "$base.dump.age.partial" ] || { echo "pg-dump: the encrypted dump is empty" >&2; exit 1; }
	mv "$base.dump.age.partial" "$base.dump.age"
	artefact="$base.dump.age"
else
	"${dump_command[@]}" >"$base.dump.partial"
	psql_manifest >"$base.manifest-after.json"
	[ -s "$base.dump.partial" ] || { echo "pg-dump: the dump is empty" >&2; exit 1; }
	mv "$base.dump.partial" "$base.dump"
	artefact="$base.dump"
fi
(cd "$out_dir" && sha256 "$(basename "$artefact")" "$name.manifest.json" "$name.manifest-after.json") >"$base.sha256"
echo "pg-dump: wrote $artefact ($(wc -c <"$artefact" | tr -d ' ') bytes) with manifests and checksums"

if [ "$upload" = 1 ]; then
	account=${HOOKRELAY_BACKUP_AZURE_ACCOUNT:?set HOOKRELAY_BACKUP_AZURE_ACCOUNT}
	container=${HOOKRELAY_BACKUP_AZURE_CONTAINER:-hookrelay-backups}
	sas_file=${HOOKRELAY_SECRETS_DIR:?set HOOKRELAY_SECRETS_DIR}/pgbackrest-repo1-azure-key
	[ -r "$sas_file" ] || { echo "pg-dump: cannot read $sas_file" >&2; exit 1; }
	sas=$(cat "$sas_file")
	sas=${sas#\?}
	for file in "$artefact" "$base.manifest.json" "$base.manifest-after.json" "$base.sha256"; do
		# The URL (which carries the SAS) goes to curl on stdin; nothing secret is in argv or output.
		printf 'url = "https://%s.blob.core.windows.net/%s/logical/%s?%s"\n' \
			"$account" "$container" "$(basename "$file")" "$sas" |
			curl --silent --show-error --fail --config - --request PUT --header 'x-ms-blob-type: BlockBlob' \
				--header 'x-ms-version: 2023-11-03' --upload-file "$file" --output /dev/null
	done
	echo "pg-dump: uploaded to $container/logical/ (encrypted)"
fi

find "$out_dir" -maxdepth 1 -name 'hookrelay-*' -type f -mmin "+$((keep_days * 1440))" -delete
