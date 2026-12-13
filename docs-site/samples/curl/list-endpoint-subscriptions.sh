#!/bin/sh
# List an endpoint's subscriptions (GET /v1/endpoints/{endpointId}/subscriptions) with curl.
# API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID the endpoint's ID.
set -eu
curl --fail-with-body --silent --show-error \
  --request GET "$API_BASE/v1/endpoints/$ENDPOINT_ID/subscriptions?page=0&size=20" \
  --header "X-Api-Key: $API_KEY"
