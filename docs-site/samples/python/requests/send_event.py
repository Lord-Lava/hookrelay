"""Send one event (POST /v1/events) with Python's standard library. API_BASE is the API's base URL,
API_KEY your project API key and IDEMPOTENCY_KEY your own ID for this event, for example
order-1234-created. Send the same IDEMPOTENCY_KEY again to repeat the request safely.
"""
import os
import sys
import urllib.error
import urllib.request

idempotency_key = os.environ.get("IDEMPOTENCY_KEY")
if not idempotency_key:
    sys.exit("Set IDEMPOTENCY_KEY to your own ID for this event, for example order-1234-created.")

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/events",
    method="POST",
    headers={
        "X-Api-Key": os.environ["API_KEY"],
        "Content-Type": "application/json",
        "Idempotency-Key": idempotency_key,
    },
    data=b'{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}',
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
