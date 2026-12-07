#!/usr/bin/env bash
# Creates or updates Keycloak's database and least-privilege role on an EXISTING data directory
# (step A.1 of docs/AUTH_PLAN.md, ADR-028). deploy/bin/deploy.sh runs it after PostgreSQL is healthy
# and before Keycloak starts, on every deployment:
#
#   deploy/postgres/bin/ensure-keycloak-database.sh
#
# A fresh data directory gets the same statements from deploy/postgres/initdb/20-keycloak-database.sh;
# keep the two SQL texts identical (scripts/verify-compose-prod.py compares them). Every statement is
# idempotent: the role and the database are created only when missing, and ALTER ROLE ... PASSWORD
# runs every time, so a rotated keycloak-db-password takes effect at the next deployment
# (docs/runbooks/keycloak-operations.md). The password never appears on a command line or in the
# server log: psql reads it from the mounted secret file inside the container, and the session
# turns statement logging off first.
#
# Environment: HOOKRELAY_COMPOSE (default "docker compose --env-file deploy/.env.prod -f
# deploy/compose.prod.yml", both paths resolved from this script's checkout), HOOKRELAY_PG_SERVICE
# (postgres), HOOKRELAY_PG_SUPERUSER (postgres).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../.." && pwd)
read -r -a compose <<<"${HOOKRELAY_COMPOSE:-docker compose --env-file $repo/deploy/.env.prod -f $repo/deploy/compose.prod.yml}"
service=${HOOKRELAY_PG_SERVICE:-postgres}
superuser=${HOOKRELAY_PG_SUPERUSER:-postgres}

"${compose[@]}" exec -T "$service" psql --no-psqlrc --set ON_ERROR_STOP=1 -U "$superuser" \
	--set password_file=/run/secrets/keycloak-db-password -f - <<'SQL'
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
echo "ensure-keycloak-database: role keycloak and database keycloak are in place (password from keycloak-db-password)"
