#!/bin/sh
# List the deliveries of one event (GET /v1/events/{eventId}/deliveries) with curl. API_BASE is the
# API's base URL, API_KEY your project API key and EVENT_ID the event's ID.
set -eu
curl --fail-with-body --silent --show-error \
  --request GET "$API_BASE/v1/events/$EVENT_ID/deliveries?limit=20" \
  --header "X-Api-Key: $API_KEY"
