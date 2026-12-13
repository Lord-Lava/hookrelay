// Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with Node.js's built-in
// fetch. API_BASE is the API's base URL, API_KEY your project API key and DELIVERY_ID the
// delivery's ID. Send the same Idempotency-Key and reason again to repeat the replay safely.
import { randomUUID } from 'node:crypto';

const { API_BASE, API_KEY, DELIVERY_ID } = process.env;

const response = await fetch(`${API_BASE}/v1/deliveries/${DELIVERY_ID}/replay`, {
  method: 'POST',
  headers: {
    'X-Api-Key': API_KEY,
    'Content-Type': 'application/json',
    'Idempotency-Key': randomUUID(),
  },
  body: '{"reason":"receiver fixed"}',
});
console.log(response.status, await response.text());
