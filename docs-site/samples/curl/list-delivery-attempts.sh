#!/bin/sh
# List a delivery's attempts (GET /v1/deliveries/{deliveryId}/attempts) with curl. API_BASE is the
# API's base URL, API_KEY your project API key and DELIVERY_ID the delivery's ID.
set -eu
curl --fail-with-body --silent --show-error \
  --request GET "$API_BASE/v1/deliveries/$DELIVERY_ID/attempts?limit=50" \
  --header "X-Api-Key: $API_KEY"
