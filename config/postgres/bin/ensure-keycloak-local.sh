#!/usr/bin/env bash
# LOCAL DEVELOPMENT ONLY. Creates or updates Keycloak's database and role in the PostgreSQL container
# of docker-compose.yml when its data volume already existed before step A.1 (init scripts run only
# on an empty data directory). Run it from anywhere, with the local stack's postgres service up:
#
#   docker compose up -d --wait postgres
#   config/postgres/bin/ensure-keycloak-local.sh
#   docker compose up -d keycloak
#
# It runs the mounted init script config/postgres/initdb-local/20-keycloak.sh inside the container,
# so the statements are exactly those of a fresh volume. The password is the container's
# KEYCLOAK_LOCAL_DB_PASSWORD: after changing it in .env, recreate postgres first
# (docker compose up -d --no-deps postgres), then run this script and recreate keycloak. The
# alternative, `docker compose down -v`, deletes every local volume, including all local events.
#
# Environment: HOOKRELAY_COMPOSE (default "docker compose -f <repository>/docker-compose.yml").
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../.." && pwd)
read -r -a compose <<<"${HOOKRELAY_COMPOSE:-docker compose -f $repo/docker-compose.yml}"

"${compose[@]}" exec -T postgres sh /docker-entrypoint-initdb.d/20-keycloak.sh
echo "ensure-keycloak-local: role keycloak and database keycloak are in place"
