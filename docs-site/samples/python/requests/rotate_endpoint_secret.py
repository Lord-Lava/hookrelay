"""Rotate an endpoint's signing secret (POST /v1/endpoints/{endpointId}/rotate-secret) with Python's
standard library. API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID
the endpoint's ID. The response shows the new signing secret once: store it in your secret
manager.
"""
import os
import urllib.error
import urllib.request

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/endpoints/{os.environ['ENDPOINT_ID']}/rotate-secret",
    method="POST",
    headers={"X-Api-Key": os.environ["API_KEY"]},
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
