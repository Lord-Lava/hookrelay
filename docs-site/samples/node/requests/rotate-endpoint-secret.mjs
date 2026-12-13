// Rotate an endpoint's signing secret (POST /v1/endpoints/{endpointId}/rotate-secret) with
// Node.js's built-in fetch. API_BASE is the API's base URL, API_KEY your project API key and
// ENDPOINT_ID the endpoint's ID. The response shows the new signing secret once: store it in your
// secret manager.
const { API_BASE, API_KEY, ENDPOINT_ID } = process.env;

const response = await fetch(`${API_BASE}/v1/endpoints/${ENDPOINT_ID}/rotate-secret`, {
  method: 'POST',
  headers: { 'X-Api-Key': API_KEY },
});
console.log(response.status, await response.text());
