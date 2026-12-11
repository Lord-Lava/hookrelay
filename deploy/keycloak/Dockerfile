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
# re-pinned on 2026-12-11 to Keycloak's rebuild of the same release; docs/stack-versions.md). Every stage uses the same reference.
FROM quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43 AS builder
ENV KC_DB=postgres \
    KC_HEALTH_ENABLED=true \
    KC_METRICS_ENABLED=true \
    KC_HTTP_RELATIVE_PATH=/
RUN /opt/keycloak/bin/kc.sh build

# The Java trust store without eMudhra (CVE-2026-91403 in deploy/keycloak/trivyignore.yaml: the JDK
# still trusts eMudhra intermediates that should be distrusted, and Red Hat will not fix it). Keycloak
# builds its system trust store from the JDK's default one ("The existing Java default truststore
# certs will always be trusted", https://www.keycloak.org/server/keycloak-truststore), and its SMTP
# client uses that store, so the only way to stop trusting eMudhra is to remove its roots from the
# file itself: $JAVA_HOME/lib/security/cacerts -> /etc/pki/java/cacerts ->
# /etc/pki/ca-trust/extracted/java/cacerts. Every entry whose owner names eMudhra or emSign is deleted
# (on 2026-12-12 one root, alias emsignrootca-g1, of 118), and the stage fails if one is left or the
# store lost anything else. The image has no awk; sed and keytool are part of it. Only the Java store
# changes: Keycloak opens no TLS connection through OpenSSL or the PEM bundles.
FROM quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43 AS truststore
USER root
RUN set -eu; \
    mkdir -p /opt/truststore; store=/opt/truststore/cacerts; \
    cp /etc/pki/ca-trust/extracted/java/cacerts "$store"; \
    chmod 0644 "$store"; \
    count() { keytool -list -keystore "$store" -storepass changeit | grep -c 'trustedCertEntry'; }; \
    before=$(count); \
    keytool -list -v -keystore "$store" -storepass changeit | \
        sed -n -e '/^Alias name: /h' -e '/^Owner: .*\(eMudhra\|emSign\)/I{x;s/^Alias name: //p}' >/opt/truststore/remove; \
    removed=0; \
    while IFS= read -r alias; do \
        keytool -delete -noprompt -alias "$alias" -keystore "$store" -storepass changeit </dev/null; \
        echo "truststore: removed $alias"; \
        removed=$((removed + 1)); \
    done </opt/truststore/remove; \
    if keytool -list -v -keystore "$store" -storepass changeit | grep -i -E '^(Owner|Issuer): .*(emudhra|emsign)'; then \
        echo "truststore: an eMudhra certificate is still trusted" >&2; exit 1; \
    fi; \
    after=$(count); \
    [ "$after" -eq $((before - removed)) ] && [ "$after" -ge 100 ] || \
        { echo "truststore: $before entries before, $after after removing $removed" >&2; exit 1; }; \
    chmod 0444 "$store"

FROM quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43
COPY --from=builder /opt/keycloak/ /opt/keycloak/
COPY --from=truststore /opt/truststore/cacerts /etc/pki/ca-trust/extracted/java/cacerts
# Single-node caches: one Keycloak on one VM, no cluster discovery. In Keycloak 26.8.2 `cache` is a
# run time option (absent from `kc.sh build --help`, listed by `kc.sh start --help`; `kc.sh build`
# does not persist it), so it is the image's default environment rather than a build option.
ENV KC_CACHE=local
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
