// Read one delivery (GET /v1/deliveries/{deliveryId}) with Node.js's built-in fetch. API_BASE is
// the API's base URL, API_KEY your project API key and DELIVERY_ID the delivery's ID.
const { API_BASE, API_KEY, DELIVERY_ID } = process.env;

const response = await fetch(`${API_BASE}/v1/deliveries/${DELIVERY_ID}`, {
  method: 'GET',
  headers: { 'X-Api-Key': API_KEY },
});
console.log(response.status, await response.text());
