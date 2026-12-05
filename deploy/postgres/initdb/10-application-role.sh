#!/bin/sh
# Least-privilege application role (remediation step R8.3, AGENTS.md section 13, ADR-024).
#
# The official PostgreSQL image runs the files of /docker-entrypoint-initdb.d exactly once, when it
# initialises an empty data directory, as the postgres OS user against its temporary local server.
# This script creates the application's login role as a non-superuser that owns the application
# database, so it can run the Flyway migrations but cannot read server files, run programs (COPY ...
# PROGRAM), change server settings or reach other databases. The superuser POSTGRES_USER is for
# operators only (docker compose exec postgres psql -U postgres, over the container's local socket).
#
# Environment (set by deploy/compose.prod.yml, never a secret value):
#   HOOKRELAY_DB_APP_ROLE            the role name, equal to the backend's SPRING_DATASOURCE_USERNAME
#   HOOKRELAY_DB_APP_PASSWORD_FILE   the mounted secret file with that role's password
# A changed password after initialisation is applied with ALTER ROLE (docs/runbooks/secret-compromise.md, case 3);
# this script never runs again on an existing data directory.
set -eu

: "${HOOKRELAY_DB_APP_ROLE:?HOOKRELAY_DB_APP_ROLE must name the application role}"
: "${HOOKRELAY_DB_APP_PASSWORD_FILE:?HOOKRELAY_DB_APP_PASSWORD_FILE must name the password file}"
if [ ! -s "$HOOKRELAY_DB_APP_PASSWORD_FILE" ]; then
	echo "10-application-role.sh: the application role password file is missing or empty" >&2
	exit 1
fi

# The password is read by psql itself (backquote command of \set), so it never appears in a
# process argument list or an environment variable. The session turns statement logging off before
# the statement that carries it, including the error-statement and slow-statement logs.
psql --no-psqlrc --set ON_ERROR_STOP=1 \
	--username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
	--set app_role="$HOOKRELAY_DB_APP_ROLE" \
	--set app_database="$POSTGRES_DB" \
	--set password_file="$HOOKRELAY_DB_APP_PASSWORD_FILE" <<'SQL'
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
SET log_min_duration_statement = -1;
\set app_password `cat :'password_file'`
CREATE ROLE :"app_role" WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
	PASSWORD :'app_password';
\unset app_password
ALTER DATABASE :"app_database" OWNER TO :"app_role";
-- Only the owner (and the superuser) may connect or create temporary tables.
REVOKE ALL ON DATABASE :"app_database" FROM PUBLIC;
REVOKE ALL ON DATABASE postgres FROM PUBLIC;
\connect :"app_database"
-- PostgreSQL 15 and later: schema public belongs to pg_database_owner, that is the application
-- role; PUBLIC keeps no privilege on it.
REVOKE ALL ON SCHEMA public FROM PUBLIC;
SQL
