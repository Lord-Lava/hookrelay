"""Disable delivery to an endpoint (POST /v1/endpoints/{endpointId}/disable) with Python's standard
library. API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID the
endpoint's ID.
"""
import os
import urllib.error
import urllib.request

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/endpoints/{os.environ['ENDPOINT_ID']}/disable",
    method="POST",
    headers={"X-Api-Key": os.environ["API_KEY"]},
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
