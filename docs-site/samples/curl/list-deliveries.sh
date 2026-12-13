#!/bin/sh
# List the project's dead-lettered deliveries (GET /v1/deliveries) with curl. API_BASE is the API's
# base URL and API_KEY your project API key.
set -eu
curl --fail-with-body --silent --show-error \
  --request GET "$API_BASE/v1/deliveries?status=DEAD_LETTERED&limit=20" \
  --header "X-Api-Key: $API_KEY"
