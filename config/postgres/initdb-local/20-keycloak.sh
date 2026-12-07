#!/bin/sh
# LOCAL DEVELOPMENT ONLY. Keycloak's database and role for the local stack of docker-compose.yml
# (step A.1 of docs/AUTH_PLAN.md, ADR-028); the beta deployment uses
# deploy/postgres/initdb/20-keycloak-database.sh with a password file instead.
#
# The official PostgreSQL entrypoint runs this script once, when it initialises an empty data
# directory. An existing local volume gets the same statements from
# config/postgres/bin/ensure-keycloak-local.sh, which runs this file through `docker compose exec`
# (README.md "Local Keycloak"). The SQL is the same as the beta script's, except that the password
# comes from the container environment (KEYCLOAK_LOCAL_DB_PASSWORD, a local-only value of .env), so
# the role is created and its password updated by the same idempotent statements.
#
# Role keycloak: login, no superuser, no CREATEDB, CREATEROLE, REPLICATION or BYPASSRLS, at most 20
# connections; it owns database keycloak and its schema public, and nothing else.
set -eu

: "${KEYCLOAK_LOCAL_DB_PASSWORD:?KEYCLOAK_LOCAL_DB_PASSWORD must be set (docker-compose.yml sets a local default)}"

# psql reads the value itself (\getenv), so it never appears in a process argument list. The
# session turns statement logging off before the statement that carries it, including the
# error-statement and slow-statement logs; :'keycloak_password' is quoted as a literal by psql.
psql --no-psqlrc --set ON_ERROR_STOP=1 \
	--username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
SET log_min_duration_statement = -1;
\getenv keycloak_password KEYCLOAK_LOCAL_DB_PASSWORD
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
