// List the deliveries of one event (GET /v1/events/{eventId}/deliveries) with Node.js's built-in
// fetch. API_BASE is the API's base URL, API_KEY your project API key and EVENT_ID the event's ID.
const { API_BASE, API_KEY, EVENT_ID } = process.env;

const response = await fetch(`${API_BASE}/v1/events/${EVENT_ID}/deliveries?limit=20`, {
  method: 'GET',
  headers: { 'X-Api-Key': API_KEY },
});
console.log(response.status, await response.text());
