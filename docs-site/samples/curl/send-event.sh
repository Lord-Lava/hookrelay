#!/bin/sh
# Send one event with the machine API. API_BASE is the API's base URL and API_KEY your project API key
# (shown once when you create it). Reusing the same Idempotency-Key repeats the request safely.
set -eu
curl --fail-with-body --silent --show-error \
  --request POST "$API_BASE/v1/events" \
  --header "X-Api-Key: $API_KEY" \
  --header 'Content-Type: application/json' \
  --header "Idempotency-Key: $(uuidgen)" \
  --data '{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}'
