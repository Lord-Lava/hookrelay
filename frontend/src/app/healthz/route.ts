import { healthResponse } from '#server/health.ts';

// Answered on every request, never prerendered, so Cache-Control: no-store reaches the client as set.
export const dynamic = 'force-dynamic';

export function GET(): Response {
  return healthResponse();
}
