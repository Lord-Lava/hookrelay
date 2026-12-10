import { getBff } from '#server/bff.ts';
import { handleInvitationStash } from '#server/invitations/stash.ts';

// POST only (a GET answers 405): proxy.ts checks the Origin first, and the handler checks it again.
export const dynamic = 'force-dynamic';

export function POST(request: Request): Promise<Response> {
  return handleInvitationStash(request, getBff());
}
