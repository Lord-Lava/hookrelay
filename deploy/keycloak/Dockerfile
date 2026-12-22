# Keycloak for HookRelay (ADR-028, step A.1 of docs/AUTH_PLAN.md). Build options are persisted in
# plain text in the image: no secrets here. The optimized build of the Keycloak container guide
# (https://www.keycloak.org/server/containers): the builder stage runs `kc.sh build` with the build
# options below, and the runtime starts with `start --optimized`, which cannot change them.
#   db=postgres              the PostgreSQL database of the existing cluster (deploy/postgres)
#   health-enabled=true      /health/ready on the management port 9000 (the Compose health check)
#   metrics-enabled=true     /metrics on 9000; never routed by Caddy and closed to other containers
#   http-relative-path=/     realms under /realms/... (the Caddy allowlist keys on it)
#   vault=file               the file vault (https://www.keycloak.org/server/vault, "Obtain the SMTP
#                            Mail server Password"): the realm's SMTP password is ${vault.smtp-password},
#                            read at run time from the file hookrelay_smtp-password of KC_VAULT_DIR,
#                            which only deploy/compose.smtp.yml sets, so the relay's API key never enters
#                            Keycloak's database or its backups (AUTH_PLAN decision D-A22)
# The base is the official image pinned by tag and multi-platform index digest
# (`docker buildx imagetools inspect quay.io/keycloak/keycloak:26.8.2`, resolved 2026-12-05 and
# re-pinned on 2026-12-11 to Keycloak's rebuild of the same release; docs/stack-versions.md). Both stages
# use the same reference (scripts/check-image-pins.py, rule keycloak-same-base): the runtime stage copies
# /opt/keycloak from the builder and edits its own trust store.
FROM quay.io/keycloak/keycloak:26.8.4-1@sha256:2fb894a2f22d48cecaf538fa7c552e6cbd8958dbd4f39f5c2718fbdf37778b17 AS builder
ENV KC_DB=postgres \
    KC_HEALTH_ENABLED=true \
    KC_METRICS_ENABLED=true \
    KC_HTTP_RELATIVE_PATH=/ \
    KC_VAULT=file
RUN /opt/keycloak/bin/kc.sh build

FROM quay.io/keycloak/keycloak:26.8.4-1@sha256:2fb894a2f22d48cecaf538fa7c552e6cbd8958dbd4f39f5c2718fbdf37778b17
COPY --from=builder /opt/keycloak/ /opt/keycloak/
# Java trust without eMudhra (AUTH_PLAN decision D-A21; CVE-2026-91403 in deploy/keycloak/trivyignore.yaml:
# the JDK still trusts eMudhra intermediates that should be distrusted, and Red Hat will not fix it).
# Keycloak's SMTP client validates with Keycloak's trust store, which always includes the JDK's default
# one (https://www.keycloak.org/server/keycloak-truststore), so this stage edits that store itself,
# $JAVA_HOME/lib/security/cacerts -> /etc/pki/java/cacerts -> /etc/pki/ca-trust/extracted/java/cacerts,
# and the JDK's list of blocked certificates, lib/security/blocked.certs (SHA-256 fingerprints; every
# PKIX validation refuses a chain that contains one):
#   - the one eMudhra root of the store (emsignrootca-g1, "emSign Root CA - G1"; 118 entries on
#     2026-12-12) is deleted, and exactly one deletion is required: a base that no longer ships it, or
#     ships another, stops the build for a re-review;
#   - the seven eMudhra-branded intermediates that Sectigo's USERTrust RSA and ECC roots certify, and
#     which those roots, still in the store, would otherwise keep valid, are blocked by fingerprint
#     (CCADB AllCertificateRecordsCSVFormatv4, read 2026-12-12: not revoked, valid to 2029-05-13);
#   - the 32 other eMudhra intermediates with a non-eMudhra parent are certified by AAA Certificate
#     Services (all revoked in the CCADB), whose root this store does not hold; the stage fails if a
#     base image trusts that root again, so that the CCADB check is repeated.
# The listing is checked to have parsed (one Owner line per entry), and the stage fails if an eMudhra
# certificate is still trusted. The image has no awk; sed, grep and keytool are part of it. Only the
# Java files change: Keycloak opens no TLS connection through OpenSSL or the PEM bundles.
# scripts/check-keycloak-trust.py checks the built image in CI (verify.yml).
USER root
RUN set -eu; \
    die() { echo "truststore: $*" >&2; exit 1; }; \
    store=/etc/pki/ca-trust/extracted/java/cacerts; \
    java=$(readlink -f "$(command -v java)"); \
    security=${java%/bin/java}/lib/security; \
    [ "$(readlink -f "$security/cacerts")" = "$store" ] || die "the JDK's cacerts is not $store"; \
    blocked=$(readlink -f "$security/blocked.certs"); \
    [ "$(head -n 1 "$blocked")" = Algorithm=SHA-256 ] || die "$blocked is not a SHA-256 list"; \
    listing() { keytool -list -v -keystore "$store" -storepass changeit; }; \
    count() { keytool -list -keystore "$store" -storepass changeit | grep -c trustedCertEntry; }; \
    before=$(count); \
    [ "$(listing | grep -c '^Owner: ')" -eq "$before" ] || die "the listing of $before entries did not parse"; \
    aliases=$(listing | sed -n -e '/^Alias name: /h' -e '/^Owner: .*\(eMudhra\|emSign\)/I{x;s/^Alias name: //p}'); \
    removed=0; \
    while IFS= read -r alias; do \
        [ -n "$alias" ] || continue; \
        keytool -delete -noprompt -alias "$alias" -keystore "$store" -storepass changeit </dev/null; \
        echo "truststore: removed $alias"; \
        removed=$((removed + 1)); \
    done <<<"$aliases"; \
    after=$(count); \
    [ "$removed" -eq 1 ] && [ "$after" -eq $((before - 1)) ] || \
        die "$before entries before, $after after removing $removed: exactly one eMudhra root was expected"; \
    if listing | grep -i -E '^(Owner|Issuer): .*(emudhra|emsign)'; then die "an eMudhra certificate is still trusted"; fi; \
    if listing | grep -E '^Owner: .*AAA Certificate Services'; then die "AAA Certificate Services is trusted again: re-run the CCADB check (its 32 revoked eMudhra intermediates chain to it)"; fi; \
    chmod 0444 "$store"; \
    [ -z "$(tail -c 1 "$blocked")" ] || echo >>"$blocked"; \
    for fingerprint in \
        18FCE092FA3DDE4554223AE79B0C499A20F4114C363079D23D8EAFDC96739369 \
        67BBD91446D3ADEF9B21C0576996DCD8E6668D6B0C133F076B91FA71CEE6B428 \
        742640AC67F8D71B2C47775074AD8C60BAE2C0123AB18354C24C171932D86183 \
        25B749D722B0FC884E69CF5A7EAA1B0B1FEF1E259D6D07F08B798E6FEF823E02 \
        5048DBABF41BD9EF7D5009405F41B6771AC888DE3EAC90B3058F555964B7E45F \
        45C28BE4342F072CD6219698C3EF2AC6DBA73F19E04DACF2044D2F6993E342B4 \
        57C0788E51D7BD14470CF9E4F37D33FBC104C77501EBD957166D14F44C516C30; do \
        grep -qx "$fingerprint" "$blocked" || echo "$fingerprint" >>"$blocked"; \
        [ "$(grep -cx "$fingerprint" "$blocked")" -eq 1 ] || die "$fingerprint is not blocked exactly once"; \
    done; \
    echo "truststore: $after roots trusted, none of eMudhra; 7 eMudhra intermediates blocked in $blocked"
USER 1000
# Single-node caches: one Keycloak on one VM, no cluster discovery. In Keycloak 26.8.2 `cache` is a
# run time option (absent from `kc.sh build --help`, listed by `kc.sh start --help`; `kc.sh build`
# does not persist it), so it is the image's default environment rather than a build option.
ENV KC_CACHE=local
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
