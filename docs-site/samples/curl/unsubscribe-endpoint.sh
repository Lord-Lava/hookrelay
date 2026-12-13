#!/bin/sh
# Remove an endpoint's subscription to an event type (DELETE
# /v1/endpoints/{endpointId}/subscriptions/{eventType}) with curl. API_BASE is the API's base URL,
# API_KEY your project API key, ENDPOINT_ID the endpoint's ID and EVENT_TYPE the event type, for
# example order.created.
set -eu
curl --fail-with-body --silent --show-error \
  --request DELETE "$API_BASE/v1/endpoints/$ENDPOINT_ID/subscriptions/$EVENT_TYPE" \
  --header "X-Api-Key: $API_KEY"
