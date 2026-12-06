#!/bin/sh
# Keycloak's own database and least-privilege role (step A.1 of docs/AUTH_PLAN.md, ADR-028).
#
# Runs once, after 10-application-role.sh, when the official PostgreSQL entrypoint initialises an
# empty data directory (as the postgres OS user against its temporary local server). An existing
# data directory gets the same statements from deploy/postgres/bin/ensure-keycloak-database.sh, which
# deploy/bin/deploy.sh runs before every `up`; keep the two SQL texts identical.
#
# Role keycloak: login, no superuser, no CREATEDB, CREATEROLE, REPLICATION or BYPASSRLS, at most 20
# connections; it owns database keycloak and its schema public, and nothing else. It cannot connect
# to the application database, because 10-application-role.sh revoked PUBLIC's privileges on it;
# the application role cannot connect to database keycloak, whose PUBLIC privileges are revoked here.
#
# Environment (set by deploy/compose.prod.yml, never a secret value):
#   HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE   the mounted secret file with role keycloak's password, 32 or
#                                         more of [A-Za-z0-9] (render-secrets.sh refuses anything else),
#                                         so the psql literal below needs no escaping
set -eu

: "${HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE:?HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE must name the password file}"
if [ ! -s "$HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE" ]; then
	echo "20-keycloak-database.sh: the Keycloak database password file is missing or empty" >&2
	exit 1
fi

# The password is read by psql itself (backquote command of \set), so it never appears in a
# process argument list or an environment variable. The session turns statement logging off before
# the statement that carries it, including the error-statement and slow-statement logs.
psql --no-psqlrc --set ON_ERROR_STOP=1 \
	--username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
	--set password_file="$HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE" <<'SQL'
-- Logging guard copied from deploy/postgres/initdb/10-application-role.sh (R8.3). psql interpolates
-- :'keycloak_password' into the statement text as a literal (it is not a bind parameter), so a slow
-- statement (log_min_duration_statement) or a failing one (log_min_error_statement) would otherwise
-- write the password to the server log. These settings apply to this session only.
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
SET log_min_duration_statement = -1;
\set keycloak_password `cat :'password_file'`
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'keycloak') THEN
    CREATE ROLE keycloak LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
      CONNECTION LIMIT 20;
  END IF;
END
$$;
ALTER ROLE keycloak WITH PASSWORD :'keycloak_password';
\unset keycloak_password
SELECT 'CREATE DATABASE keycloak OWNER keycloak ENCODING ''UTF8'''
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'keycloak') \gexec
REVOKE ALL ON DATABASE keycloak FROM PUBLIC;
GRANT CONNECT, TEMPORARY ON DATABASE keycloak TO keycloak;
\connect keycloak
ALTER SCHEMA public OWNER TO keycloak;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
SQL
