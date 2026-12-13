"""Send one event (POST /v1/events) with Python's standard library. API_BASE is the API's base URL
and API_KEY your project API key. Send the same Idempotency-Key again to repeat the request
safely.
"""
import os
import urllib.error
import urllib.request
import uuid

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/events",
    method="POST",
    headers={
        "X-Api-Key": os.environ["API_KEY"],
        "Content-Type": "application/json",
        "Idempotency-Key": str(uuid.uuid4()),
    },
    data=b'{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}',
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
