#!/bin/sh
# List the project's endpoints (GET /v1/endpoints) with curl. API_BASE is the API's base URL and
# API_KEY your project API key.
set -eu
curl --fail-with-body --silent --show-error \
  --request GET "$API_BASE/v1/endpoints?page=0&size=20" \
  --header "X-Api-Key: $API_KEY"
