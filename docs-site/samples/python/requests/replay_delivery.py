"""Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with Python's standard
library. API_BASE is the API's base URL, API_KEY your project API key, DELIVERY_ID the delivery's
ID and IDEMPOTENCY_KEY your own ID for this replay, for example incident-4711-replay. Send the
same IDEMPOTENCY_KEY and reason again to repeat the replay safely.
"""
import os
import sys
import urllib.error
import urllib.request

idempotency_key = os.environ.get("IDEMPOTENCY_KEY")
if not idempotency_key:
    sys.exit("Set IDEMPOTENCY_KEY to your own ID for this replay, for example incident-4711-replay.")

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/deliveries/{os.environ['DELIVERY_ID']}/replay",
    method="POST",
    headers={
        "X-Api-Key": os.environ["API_KEY"],
        "Content-Type": "application/json",
        "Idempotency-Key": idempotency_key,
    },
    data=b'{"reason":"receiver fixed"}',
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
