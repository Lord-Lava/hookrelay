# PostgreSQL for HookRelay with pgBackRest (remediation step R8.5, docs/operations/backup-restore.md).
#
# Debian (glibc) variant on purpose: pgBackRest must run next to PostgreSQL (archive_command), and
# Debian packages it. The previous Alpine (musl) image used another C library, so its collation
# order differs: NEVER reuse an Alpine data volume with this image (text indexes could be silently
# wrong). A database that exists on Alpine moves by pg_dump and pg_restore only
# (docs/operations/backup-restore.md, "Alpine to Debian").
#
# The base is pinned by tag and index digest; the pgBackRest package by exact Debian version from
# the PGDG repository that the base image already trusts (apt.postgresql.org), and ca-certificates
# by exact Debian version from Debian 13 (v0.1.1: the base has no CA bundle and pgBackRest does not
# depend on one, so v0.1.0 could not verify Azure Blob Storage's TLS certificate). The container keeps
# the official image's non-root postgres user (uid 999), and deploy/compose.prod.yml runs it with a
# read-only root file system. gosu is removed: the official entrypoint uses it only to drop root
# privileges, this image never starts as root (USER postgres; compose user 999:999), and the base
# image's gosu binary carries a Go runtime with HIGH findings. A root start therefore fails closed.
FROM postgres:18.7@sha256:eb63372c1e05c755f55fa30cbd07aecc443676fc6c0fa90b9002d01537841e1a

ARG PGBACKREST_VERSION=2.60.1-1.pgdg13+1
# The Mozilla CA bundle (/etc/ssl/certs/ca-certificates.crt) that pgBackRest verifies Azure Blob
# Storage against (repo1-storage-ca-file, render-pgbackrest.sh). An exact version like pgBackRest:
# when Debian supersedes it the build fails, and the bump is reviewed (docs/dependency-review.md).
ARG CA_CERTIFICATES_VERSION=20250419+deb13u1

COPY --chmod=0755 check-ca-bundle.sh /usr/local/bin/

RUN set -eux; \
    apt-get update; \
    apt-get install -y --no-install-recommends "pgbackrest=${PGBACKREST_VERSION}" \
        "ca-certificates=${CA_CERTIFICATES_VERSION}"; \
    # Installed by name, so apt already marks it manual; marked again so that no --auto-remove below
    # can ever take it with the build-only packages. Its postinst generates the bundle.
    apt-mark manual ca-certificates; \
    check-ca-bundle.sh; \
    # Debian security fixes newer than the pinned base (Trivy on hookrelay-postgres, CI runs
    # 47349090431 and 48321442765): Kerberos, OpenSSL, zlib, zstd, glibc (CVE-2026-136270 /
    # DSA-6693-1), and shadow's login.defs and passwd (CVE-2026-150246 / DSA-6714-1, CI run
    # 49756461568). The floors make the build fail rather than ship an unfixed package.
    apt-get install -y --no-install-recommends --only-upgrade libc-bin libc-l10n libc6 \
        libgssapi-krb5-2 libk5crypto3 libkrb5-3 libkrb5support0 libssl3t64 locales openssl \
        openssl-provider-legacy zlib1g libzstd1 zstd login.defs passwd; \
    for floor in libc-bin=2.41-12+deb13u6 libc-l10n=2.41-12+deb13u6 libc6=2.41-12+deb13u6 \
        locales=2.41-12+deb13u6 libkrb5-3=1.21.3-5+deb13u2 libgssapi-krb5-2=1.21.3-5+deb13u2 \
        libk5crypto3=1.21.3-5+deb13u2 libkrb5support0=1.21.3-5+deb13u2 \
        libssl3t64=3.5.10-1~deb13u1 openssl=3.5.10-1~deb13u1 \
        openssl-provider-legacy=3.5.10-1~deb13u1 zlib1g=1:1.3.dfsg+really1.3.1-1+deb13u1 \
        libzstd1=1.5.7+dfsg-1+deb13u1 zstd=1.5.7+dfsg-1+deb13u1 \
        login.defs=1:4.17.5-0+deb13u1 passwd=1:4.17.5-0+deb13u1; do \
        installed=$(dpkg-query -W -f='${Version}' "${floor%%=*}"); \
        dpkg --compare-versions "$installed" ge "${floor#*=}" || { echo "${floor%%=*} $installed is below ${floor#*=}" >&2; exit 1; }; \
    done; \
    # GnuPG is needed only to verify the apt sources while building; PostgreSQL never uses it.
    apt-get purge -y --auto-remove gnupg dirmngr gpg gpg-agent gpgconf gpgsm gnupg-l10n; \
    rm -rf /var/lib/apt/lists/*; \
    # The clean-up must leave the CA bundle and its package in place.
    [ "$(dpkg-query -W -f='${db:Status-Abbrev}${Version}' ca-certificates)" = "ii ${CA_CERTIFICATES_VERSION}" ]; \
    check-ca-bundle.sh; \
    rm -f /usr/local/bin/gosu; \
    install -d -o postgres -g postgres -m 0700 /run/pgbackrest

COPY --chmod=0755 hookrelay-entrypoint.sh render-pgbackrest.sh /usr/local/bin/

# The rendered configuration holds the repository credentials, so it lives on a tmpfs
# (/run/pgbackrest) and is written at every start from the mounted secret files.
ENV PGBACKREST_CONFIG=/run/pgbackrest/pgbackrest.conf

USER postgres
# The bundle as the runtime user (uid 999) sees it.
RUN ["check-ca-bundle.sh"]
ENTRYPOINT ["hookrelay-entrypoint.sh"]
CMD ["postgres"]
