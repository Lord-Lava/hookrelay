"""Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with Python's standard
library. API_BASE is the API's base URL, API_KEY your project API key and DELIVERY_ID the
delivery's ID. Send the same Idempotency-Key and reason again to repeat the replay safely.
"""
import os
import urllib.error
import urllib.request
import uuid

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/deliveries/{os.environ['DELIVERY_ID']}/replay",
    method="POST",
    headers={
        "X-Api-Key": os.environ["API_KEY"],
        "Content-Type": "application/json",
        "Idempotency-Key": str(uuid.uuid4()),
    },
    data=b'{"reason":"receiver fixed"}',
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
