// A provider's signed event for the tests and the integration suite, signed with node:crypto as
// docs.svix.com/receiving/verifying-payloads/how-manual describes, not with the Worker's own code.
import { createHmac, randomUUID } from 'node:crypto';

export function signedEvent(secret: string, event: unknown, at: number, id = `msg_${randomUUID()}`): { body: string; headers: Record<string, string> } {
  const body = JSON.stringify(event);
  const timestamp = String(Math.floor(at / 1000));
  const signature = createHmac('sha256', Buffer.from(secret.slice('whsec_'.length), 'base64')).update(`${id}.${timestamp}.${body}`).digest('base64');
  return { body, headers: { 'Content-Type': 'application/json', 'svix-id': id, 'svix-timestamp': timestamp, 'svix-signature': `v1,${signature}` } };
}
