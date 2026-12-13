#!/bin/sh
# Rotate an endpoint's signing secret (POST /v1/endpoints/{endpointId}/rotate-secret) with curl.
# API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID the endpoint's ID.
# The response shows the new signing secret once: store it in your secret manager.
set -eu
curl --fail-with-body --silent --show-error \
  --request POST "$API_BASE/v1/endpoints/$ENDPOINT_ID/rotate-secret" \
  --header "X-Api-Key: $API_KEY"
