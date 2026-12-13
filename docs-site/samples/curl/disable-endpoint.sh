#!/bin/sh
# Disable delivery to an endpoint (POST /v1/endpoints/{endpointId}/disable) with curl. API_BASE is
# the API's base URL, API_KEY your project API key and ENDPOINT_ID the endpoint's ID.
set -eu
curl --fail-with-body --silent --show-error \
  --request POST "$API_BASE/v1/endpoints/$ENDPOINT_ID/disable" \
  --header "X-Api-Key: $API_KEY"
