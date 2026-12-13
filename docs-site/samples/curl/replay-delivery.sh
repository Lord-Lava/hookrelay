#!/bin/sh
# Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with curl. API_BASE is
# the API's base URL, API_KEY your project API key, DELIVERY_ID the delivery's ID and
# IDEMPOTENCY_KEY your own ID for this replay, for example incident-4711-replay. Send the same
# IDEMPOTENCY_KEY and reason again to repeat the replay safely.
set -eu
: "${IDEMPOTENCY_KEY:?set it to your own ID for this replay, for example incident-4711-replay}"
curl --fail-with-body --silent --show-error \
  --request POST "$API_BASE/v1/deliveries/$DELIVERY_ID/replay" \
  --header "X-Api-Key: $API_KEY" \
  --header 'Content-Type: application/json' \
  --header "Idempotency-Key: $IDEMPOTENCY_KEY" \
  --data '{"reason":"receiver fixed"}'
