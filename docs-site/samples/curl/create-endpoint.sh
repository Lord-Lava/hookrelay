#!/bin/sh
# Create an endpoint (POST /v1/endpoints) with curl. API_BASE is the API's base URL and API_KEY your
# project API key. The response shows the endpoint's signing secret once: store it in your secret
# manager.
set -eu
curl --fail-with-body --silent --show-error \
  --request POST "$API_BASE/v1/endpoints" \
  --header "X-Api-Key: $API_KEY" \
  --header 'Content-Type: application/json' \
  --data '{"url":"https://receiver.example.com/webhooks","description":"Orders"}'
