#!/usr/bin/env bash
# Fails unless the system CA bundle is usable by the calling user (v0.1.1).
#
# pgBackRest verifies the TLS certificate of Azure Blob Storage against this bundle
# (repo1-storage-ca-file, rendered by render-pgbackrest.sh). The official postgres:18.7 base has no
# CA bundle, and v0.1.0 shipped without one, so every archive-push and backup to Azure failed with
# "unable to verify certificate presented by ...: [20] unable to get local issuer certificate".
# Called by the Dockerfile while building (as root, before and after the apt clean-up, and as the
# postgres user) and by render-pgbackrest.sh at every start of an Azure repository.
#
# Checks: the bundle is a non-empty regular file, readable by the calling user and by everyone
# (mode o+r; the container runs as uid 999), holds at least 100 PEM certificates (Debian 13's
# ca-certificates 20250419+deb13u1 ships 148), and OpenSSL parses every one of them.
set -euo pipefail

bundle=/etc/ssl/certs/ca-certificates.crt
minimum=100

fail() {
	echo "check-ca-bundle: $*" >&2
	exit 1
}

[ -f "$bundle" ] && [ -s "$bundle" ] || fail "$bundle is missing or empty (Debian package ca-certificates)"
[ -r "$bundle" ] || fail "$bundle is not readable by uid $(id -u)"
[[ $(stat -L -c '%A' "$bundle") == -??????r?? ]] || fail "$bundle is not world-readable"
count=$(grep -c -e '-----BEGIN CERTIFICATE-----' "$bundle" || true)
[ "$count" -ge "$minimum" ] || fail "$bundle holds $count certificates, expected at least $minimum"
loaded=$(openssl storeutl -noout -certs "$bundle" 2>/dev/null | sed -n 's/^Total found: //p')
[ "$loaded" = "$count" ] || fail "OpenSSL loads ${loaded:-no} of the $count certificates in $bundle"
echo "check-ca-bundle: $bundle holds $count certificates, all loaded by OpenSSL"
