// List an endpoint's subscriptions (GET /v1/endpoints/{endpointId}/subscriptions) with Node.js's
// built-in fetch. API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID the
// endpoint's ID.
const { API_BASE, API_KEY, ENDPOINT_ID } = process.env;

const response = await fetch(`${API_BASE}/v1/endpoints/${ENDPOINT_ID}/subscriptions?page=0&size=20`, {
  method: 'GET',
  headers: { 'X-Api-Key': API_KEY },
});
console.log(response.status, await response.text());
