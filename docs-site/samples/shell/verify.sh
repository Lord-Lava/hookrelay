#!/bin/sh
# Verify a captured webhook request with OpenSSL, for example while debugging a receiver.
# Usage: verify.sh SECRET WEBHOOK_ID WEBHOOK_TIMESTAMP BODY_FILE SIGNATURE_HEADER [NOW]
# BODY_FILE holds the raw request body bytes. NOW is the current Unix time (default: date +%s).
# Exit status 0 when the signature is valid and the timestamp is fresh, 1 otherwise.
# A shell comparison is not constant-time: use this for offline checks, not inside a server.
set -eu
# No pathname expansion: the signature list is split on spaces below and must never match files.
set -f
secret=$1 id=$2 timestamp=$3 body_file=$4 signature_header=$5 now=${6:-$(date +%s)}

case "$timestamp" in '' | *[!0123456789]*) exit 1 ;; esac
case "$now" in '' | *[!0123456789]*) exit 1 ;; esac
age=$((now - timestamp))
if [ "$age" -gt 300 ] || [ "$age" -lt -300 ]; then
  exit 1
fi

# The key is the base64 after whsec_; legacy secrets use the URL-safe alphabet without padding.
encoded=$(printf '%s' "${secret#whsec_}" | tr -- '-_' '+/')
while [ $(( ${#encoded} % 4 )) -ne 0 ]; do encoded="$encoded="; done
hex_key=$(printf '%s\n' "$encoded" | openssl base64 -d -A | od -An -v -tx1 | tr -d ' \n')

expected=$({ printf '%s.%s.' "$id" "$timestamp"; cat "$body_file"; } \
  | openssl dgst -sha256 -mac HMAC -macopt "hexkey:$hex_key" -binary | openssl base64 -A)

IFS=' '
for item in $signature_header; do
  if [ "$item" = "v1,$expected" ]; then
    exit 0
  fi
done
exit 1
