import { getBff } from '#server/bff.ts';
import { handleLogin } from '#server/oidc/handlers.ts';

// Never prerendered or cached: every sign-in start creates its own login transaction.
export const dynamic = 'force-dynamic';

export function GET(request: Request): Promise<Response> {
  return handleLogin(request, getBff());
}
