#!/bin/sh
# Delete an endpoint (DELETE /v1/endpoints/{endpointId}) with curl. API_BASE is the API's base URL,
# API_KEY your project API key and ENDPOINT_ID the endpoint's ID.
set -eu
curl --fail-with-body --silent --show-error \
  --request DELETE "$API_BASE/v1/endpoints/$ENDPOINT_ID" \
  --header "X-Api-Key: $API_KEY"
