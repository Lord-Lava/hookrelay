// Remove an endpoint's subscription to an event type (DELETE
// /v1/endpoints/{endpointId}/subscriptions/{eventType}) with Node.js's built-in fetch. API_BASE is
// the API's base URL, API_KEY your project API key, ENDPOINT_ID the endpoint's ID and EVENT_TYPE
// the event type, for example order.created.
const { API_BASE, API_KEY, ENDPOINT_ID, EVENT_TYPE } = process.env;

const response = await fetch(`${API_BASE}/v1/endpoints/${ENDPOINT_ID}/subscriptions/${EVENT_TYPE}`, {
  method: 'DELETE',
  headers: { 'X-Api-Key': API_KEY },
});
console.log(response.status, await response.text());
