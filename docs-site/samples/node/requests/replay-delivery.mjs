// Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with Node.js's built-in
// fetch. API_BASE is the API's base URL, API_KEY your project API key, DELIVERY_ID the delivery's
// ID and IDEMPOTENCY_KEY your own ID for this replay, for example incident-4711-replay. Send the
// same IDEMPOTENCY_KEY and reason again to repeat the replay safely.
const { API_BASE, API_KEY, DELIVERY_ID, IDEMPOTENCY_KEY } = process.env;
if (!IDEMPOTENCY_KEY) {
  console.error('Set IDEMPOTENCY_KEY to your own ID for this replay, for example incident-4711-replay.');
  process.exit(1);
}

const response = await fetch(`${API_BASE}/v1/deliveries/${DELIVERY_ID}/replay`, {
  method: 'POST',
  headers: {
    'X-Api-Key': API_KEY,
    'Content-Type': 'application/json',
    'Idempotency-Key': IDEMPOTENCY_KEY,
  },
  body: '{"reason":"receiver fixed"}',
});
console.log(response.status, await response.text());
