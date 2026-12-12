// A minimal webhook receiver with Node.js's built-in http module (no dependencies): it reads the raw
// body, verifies the signature, ignores repeated webhook-id values and acknowledges at once.
// Run: WEBHOOK_SECRET='whsec_...' node receiver.mjs (listens on port 8080, or PORT; expose it through
// public HTTPS on port 443, for example with a tunnel of your choice).
import { createServer } from 'node:http';
import { verify } from './verify.mjs';

const secret = process.env.WEBHOOK_SECRET;
if (!secret) {
  throw new Error('set WEBHOOK_SECRET to the endpoint signing secret');
}
const MAX_BODY_BYTES = 300 * 1024;
// In production keep processed ids in your database, in the same transaction as the work.
const processed = new Set();

// Header values come from the network: log them as JSON strings with everything outside printable
// ASCII escaped (control characters, DEL, the C1 controls, line separators and bidirectional
// controls), so a value cannot forge a log line, send terminal escape sequences or reorder the text.
function forLog(value) {
  return JSON.stringify(value).replace(/[^\x20-\x7e]/g,
    (character) => `\\u${character.charCodeAt(0).toString(16).padStart(4, '0')}`);
}

createServer((request, response) => {
  if (request.method !== 'POST') {
    response.writeHead(405).end();
    return;
  }
  const chunks = [];
  let size = 0;
  request.on('data', (chunk) => {
    size += chunk.length;
    if (size > MAX_BODY_BYTES) {
      response.writeHead(413).end();
      request.destroy();
      return;
    }
    chunks.push(chunk);
  });
  request.on('end', () => {
    const id = String(request.headers['webhook-id'] ?? '');
    const valid = verify(secret, id, String(request.headers['webhook-timestamp'] ?? ''), Buffer.concat(chunks),
      String(request.headers['webhook-signature'] ?? ''));
    if (!valid) {
      response.writeHead(401).end();
      return;
    }
    response.writeHead(204).end();
    if (!processed.has(id)) {
      processed.add(id);
      console.log('received delivery', forLog(id));
    }
  });
}).listen(Number(process.env.PORT ?? 8080));
