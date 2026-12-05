#!/usr/bin/env bash
# Entrypoint of the HookRelay PostgreSQL image (remediation step R8.5): renders the pgBackRest
# configuration from the mounted secret files, adds the WAL archiving settings to the server's
# command line, then hands over to the official entrypoint.
#
#   HOOKRELAY_ARCHIVE=on   (default) archive_mode=on, archive_command=pgbackrest ... archive-push; the
#                          container REFUSES to start without the repository secrets, because an
#                          archive_command that cannot work fills the disk with unarchived WAL.
#   HOOKRELAY_ARCHIVE=off  no archiving at all (archive_mode=off): used by restore drills, whose
#                          server must never write into the production repository (a promoted
#                          timeline would push its WAL there). The configuration is still rendered
#                          when the secrets exist, because recovery reads WAL through archive-get.
# Settings are passed to PostgreSQL as -c options, so they hold whatever command the container gets.
set -euo pipefail

archive=${HOOKRELAY_ARCHIVE:-on}
secrets=${HOOKRELAY_SECRETS_PATH:-/run/secrets}
case $archive in
on | off) ;;
*)
	echo "hookrelay-entrypoint: HOOKRELAY_ARCHIVE must be on or off" >&2
	exit 1
	;;
esac

if [ "$archive" = on ] || [ -s "$secrets/pgbackrest-repo1-cipher-pass" ]; then
	render-pgbackrest.sh
fi

if [ "${1:-}" = postgres ]; then
	shift
	if [ "$archive" = on ]; then
		set -- postgres -c wal_level=replica -c archive_mode=on \
			-c 'archive_command=pgbackrest --stanza=hookrelay archive-push %p' -c archive_timeout=60s "$@"
	else
		set -- postgres -c archive_mode=off "$@"
	fi
fi
exec docker-entrypoint.sh "$@"
