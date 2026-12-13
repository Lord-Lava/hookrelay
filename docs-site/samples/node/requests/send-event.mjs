// Send one event (POST /v1/events) with Node.js's built-in fetch. API_BASE is the API's base URL,
// API_KEY your project API key and IDEMPOTENCY_KEY your own ID for this event, for example
// order-1234-created. Send the same IDEMPOTENCY_KEY again to repeat the request safely.
const { API_BASE, API_KEY, IDEMPOTENCY_KEY } = process.env;
if (!IDEMPOTENCY_KEY) {
  console.error('Set IDEMPOTENCY_KEY to your own ID for this event, for example order-1234-created.');
  process.exit(1);
}

const response = await fetch(`${API_BASE}/v1/events`, {
  method: 'POST',
  headers: {
    'X-Api-Key': API_KEY,
    'Content-Type': 'application/json',
    'Idempotency-Key': IDEMPOTENCY_KEY,
  },
  body: '{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}',
});
console.log(response.status, await response.text());
