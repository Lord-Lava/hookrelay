# Keycloak for HookRelay (ADR-028, step A.1 of docs/AUTH_PLAN.md). Build options are persisted in
# plain text in the image: no secrets here. The two-stage optimized build of the Keycloak container
# guide (https://www.keycloak.org/server/containers): the builder stage runs `kc.sh build` with the
# build options below, and the runtime starts with `start --optimized`, which cannot change them.
#   db=postgres              the PostgreSQL database of the existing cluster (deploy/postgres)
#   health-enabled=true      /health/ready on the management port 9000 (the Compose health check)
#   metrics-enabled=true     /metrics on 9000; never routed by Caddy and closed to other containers
#   http-relative-path=/     realms under /realms/... (the Caddy allowlist keys on it)
# The base is the official image pinned by tag and multi-platform index digest
# (`docker buildx imagetools inspect quay.io/keycloak/keycloak:26.8.2`, resolved 2026-12-05 and
# re-pinned on 2026-12-11 to Keycloak's rebuild of the same release; docs/stack-versions.md). Both stages use the same reference.
FROM quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43 AS builder
ENV KC_DB=postgres \
    KC_HEALTH_ENABLED=true \
    KC_METRICS_ENABLED=true \
    KC_HTTP_RELATIVE_PATH=/
RUN /opt/keycloak/bin/kc.sh build

FROM quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43
COPY --from=builder /opt/keycloak/ /opt/keycloak/
# Single-node caches: one Keycloak on one VM, no cluster discovery. In Keycloak 26.8.2 `cache` is a
# run time option (absent from `kc.sh build --help`, listed by `kc.sh start --help`; `kc.sh build`
# does not persist it), so it is the image's default environment rather than a build option.
ENV KC_CACHE=local
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
