// Send one event (POST /v1/events) with Node.js's built-in fetch. API_BASE is the API's base URL
// and API_KEY your project API key. Send the same Idempotency-Key again to repeat the request
// safely.
import { randomUUID } from 'node:crypto';

const { API_BASE, API_KEY } = process.env;

const response = await fetch(`${API_BASE}/v1/events`, {
  method: 'POST',
  headers: {
    'X-Api-Key': API_KEY,
    'Content-Type': 'application/json',
    'Idempotency-Key': randomUUID(),
  },
  body: '{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}',
});
console.log(response.status, await response.text());
