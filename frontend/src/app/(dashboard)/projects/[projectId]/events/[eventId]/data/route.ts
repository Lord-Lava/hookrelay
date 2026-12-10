import { getBff } from '#server/bff.ts';
import { handleEventData } from '#server/event-data.ts';

// GET only (any other method answers 405): the whole text of an event's data for "Show all" and
// "Download JSON" (`#server/event-data.ts`); the event page itself sends at most 64 KiB of it.
export const dynamic = 'force-dynamic';

export async function GET(request: Request, context: { params: Promise<{ projectId: string; eventId: string }> }): Promise<Response> {
  return handleEventData(request, getBff(), await context.params);
}
