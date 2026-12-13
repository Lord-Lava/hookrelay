#!/bin/sh
# Send one event with the machine API. API_BASE is the API's base URL, API_KEY your project API key
# (shown once when you create it) and IDEMPOTENCY_KEY your own ID for this event, for example
# order-1234-created. Send the same IDEMPOTENCY_KEY again to repeat the request safely.
set -eu
: "${IDEMPOTENCY_KEY:?set it to your own ID for this event, for example order-1234-created}"
curl --fail-with-body --silent --show-error \
  --request POST "$API_BASE/v1/events" \
  --header "X-Api-Key: $API_KEY" \
  --header 'Content-Type: application/json' \
  --header "Idempotency-Key: $IDEMPOTENCY_KEY" \
  --data '{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}'
