import { noticesResponse } from '#server/notices.ts';

// Read on every request from the file the image ships, never prerendered: `next build` runs before
// the build stage writes the notices.
export const dynamic = 'force-dynamic';

export function GET(): Promise<Response> {
  return noticesResponse();
}
