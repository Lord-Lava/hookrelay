#!/bin/sh
# Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with curl. API_BASE is
# the API's base URL, API_KEY your project API key and DELIVERY_ID the delivery's ID. Send the same
# Idempotency-Key and reason again to repeat the replay safely.
set -eu
curl --fail-with-body --silent --show-error \
  --request POST "$API_BASE/v1/deliveries/$DELIVERY_ID/replay" \
  --header "X-Api-Key: $API_KEY" \
  --header 'Content-Type: application/json' \
  --header "Idempotency-Key: $(uuidgen)" \
  --data '{"reason":"receiver fixed"}'
