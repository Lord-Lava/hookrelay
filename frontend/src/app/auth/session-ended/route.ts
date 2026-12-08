import { getBff } from '#server/bff.ts';
import { handleSessionEnded } from '#server/oidc/handlers.ts';

// The one state-changing GET besides the callback: it only clears a cookie that names no live session.
export const dynamic = 'force-dynamic';

export function GET(request: Request): Response {
  return handleSessionEnded(request, getBff());
}
