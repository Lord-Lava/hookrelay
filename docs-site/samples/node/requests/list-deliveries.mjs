// List the project's dead-lettered deliveries (GET /v1/deliveries) with Node.js's built-in fetch.
// API_BASE is the API's base URL and API_KEY your project API key.
const { API_BASE, API_KEY } = process.env;

const response = await fetch(`${API_BASE}/v1/deliveries?status=DEAD_LETTERED&limit=20`, {
  method: 'GET',
  headers: { 'X-Api-Key': API_KEY },
});
console.log(response.status, await response.text());
