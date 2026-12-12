// Verify a webhook signature with Node.js's built-in crypto module (no dependencies).
// Pass the raw request body bytes, never re-serialized JSON.
import { createHmac, timingSafeEqual } from 'node:crypto';

const TOLERANCE_SECONDS = 300;

/**
 * Returns true only for a valid signature with a fresh timestamp.
 *
 * @param {string} secret the endpoint's signing secret, `whsec_` followed by base64
 * @param {string} id the `webhook-id` header
 * @param {string} timestamp the `webhook-timestamp` header (Unix seconds)
 * @param {Buffer} rawBody the raw request body
 * @param {string} signatureHeader the `webhook-signature` header
 * @param {number} nowSeconds the current Unix time in seconds (the system clock by default)
 */
export function verify(secret, id, timestamp, rawBody, signatureHeader,
  nowSeconds = Math.floor(Date.now() / 1000)) {
  if (!/^\d+$/.test(timestamp) || Math.abs(nowSeconds - Number(timestamp)) > TOLERANCE_SECONDS) {
    return false;
  }
  // Node's "base64" decoding accepts the standard and the legacy URL-safe alphabet.
  const key = Buffer.from(secret.slice('whsec_'.length), 'base64');
  const expected = createHmac('sha256', key)
    .update(`${id}.${timestamp}.`)
    .update(rawBody)
    .digest();
  return signatureHeader.split(' ').some((item) => {
    if (!item.startsWith('v1,')) {
      return false;
    }
    const received = Buffer.from(item.slice(3), 'base64');
    return received.length === expected.length && timingSafeEqual(received, expected);
  });
}
