# PostgreSQL for HookRelay with pgBackRest (remediation step R8.5, docs/operations/backup-restore.md).
#
# Debian (glibc) variant on purpose: pgBackRest must run next to PostgreSQL (archive_command), and
# Debian packages it. The previous Alpine (musl) image used another C library, so its collation
# order differs: NEVER reuse an Alpine data volume with this image (text indexes could be silently
# wrong). A database that exists on Alpine moves by pg_dump and pg_restore only
# (docs/operations/backup-restore.md, "Alpine to Debian").
#
# The base is pinned by tag and index digest; the pgBackRest package by exact Debian version from
# the PGDG repository that the base image already trusts (apt.postgresql.org). The container keeps
# the official image's non-root postgres user (uid 999), and deploy/compose.prod.yml runs it with a
# read-only root file system. gosu is removed: the official entrypoint uses it only to drop root
# privileges, this image never starts as root (USER postgres; compose user 999:999), and the base
# image's gosu binary carries a Go runtime with HIGH findings. A root start therefore fails closed.
FROM postgres:18.7@sha256:eb63372c1e05c755f55fa30cbd07aecc443676fc6c0fa90b9002d01537841e1a

ARG PGBACKREST_VERSION=2.60.1-1.pgdg13+1

RUN set -eux; \
    apt-get update; \
    apt-get install -y --no-install-recommends "pgbackrest=${PGBACKREST_VERSION}"; \
    rm -rf /var/lib/apt/lists/*; \
    rm -f /usr/local/bin/gosu; \
    install -d -o postgres -g postgres -m 0700 /run/pgbackrest

COPY --chmod=0755 hookrelay-entrypoint.sh render-pgbackrest.sh /usr/local/bin/

# The rendered configuration holds the repository credentials, so it lives on a tmpfs
# (/run/pgbackrest) and is written at every start from the mounted secret files.
ENV PGBACKREST_CONFIG=/run/pgbackrest/pgbackrest.conf

USER postgres
ENTRYPOINT ["hookrelay-entrypoint.sh"]
CMD ["postgres"]
