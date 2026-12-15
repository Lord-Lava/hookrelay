import { getBff } from '#server/bff.ts';
import { handleSignInUnavailable } from '#server/oidc/handlers.ts';

// Answered on every request: the page names the request ID and the validated page to try again.
export const dynamic = 'force-dynamic';

export function GET(request: Request): Response {
  return handleSignInUnavailable(request, getBff());
}
