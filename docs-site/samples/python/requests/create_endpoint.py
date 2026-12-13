"""Create an endpoint (POST /v1/endpoints) with Python's standard library. API_BASE is the API's
base URL and API_KEY your project API key. The response shows the endpoint's signing secret once:
store it in your secret manager.
"""
import os
import urllib.error
import urllib.request

request = urllib.request.Request(
    f"{os.environ['API_BASE']}/v1/endpoints",
    method="POST",
    headers={"X-Api-Key": os.environ["API_KEY"], "Content-Type": "application/json"},
    data=b'{"url":"https://receiver.example.com/webhooks","description":"Orders"}',
)
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.status, response.read().decode())
except urllib.error.HTTPError as error:
    print(error.code, error.read().decode())
