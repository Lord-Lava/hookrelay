"""List the project's dead-lettered deliveries (GET /v1/deliveries) with Python's standard library.
API_BASE is the API's base URL and API_KEY your project API key.
"""
import os
import urllib.error
import urllib.request

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/deliveries?status=DEAD_LETTERED&limit=20",
    method="GET",
    headers={"X-Api-Key": os.environ["API_KEY"]},
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
