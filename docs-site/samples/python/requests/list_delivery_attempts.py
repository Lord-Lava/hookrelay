"""List a delivery's attempts (GET /v1/deliveries/{deliveryId}/attempts) with Python's standard
library. API_BASE is the API's base URL, API_KEY your project API key and DELIVERY_ID the
delivery's ID.
"""
import os
import urllib.error
import urllib.request

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/deliveries/{os.environ['DELIVERY_ID']}/attempts?limit=50",
    method="GET",
    headers={"X-Api-Key": os.environ["API_KEY"]},
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
