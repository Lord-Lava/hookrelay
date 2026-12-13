// Create an endpoint (POST /v1/endpoints) with Node.js's built-in fetch. API_BASE is the API's base
// URL and API_KEY your project API key. The response shows the endpoint's signing secret once:
// store it in your secret manager.
const { API_BASE, API_KEY } = process.env;

const response = await fetch(`${API_BASE}/v1/endpoints`, {
  method: 'POST',
  headers: { 'X-Api-Key': API_KEY, 'Content-Type': 'application/json' },
  body: '{"url":"https://receiver.example.com/webhooks","description":"Orders"}',
});
console.log(response.status, await response.text());
