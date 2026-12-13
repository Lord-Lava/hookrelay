"""Change an endpoint's description (PATCH /v1/endpoints/{endpointId}) with Python's standard
library. API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID the
endpoint's ID.
"""
import os
import urllib.error
import urllib.request

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/endpoints/{os.environ['ENDPOINT_ID']}",
    method="PATCH",
    headers={"X-Api-Key": os.environ["API_KEY"], "Content-Type": "application/json"},
    data=b'{"description":"Order events"}',
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
