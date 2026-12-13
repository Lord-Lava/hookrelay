"""List the deliveries of one event (GET /v1/events/{eventId}/deliveries) with Python's standard
library. API_BASE is the API's base URL, API_KEY your project API key and EVENT_ID the event's
ID.
"""
import os
import urllib.error
import urllib.request

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/events/{os.environ['EVENT_ID']}/deliveries?limit=20",
    method="GET",
    headers={"X-Api-Key": os.environ["API_KEY"]},
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
