import { getBff } from '#server/bff.ts';
import { handleLogin, handleLoginHead, handleLoginOptions } from '#server/oidc/handlers.ts';

// Never prerendered or cached: every sign-in start creates its own login transaction.
export const dynamic = 'force-dynamic';

export function GET(request: Request): Promise<Response> {
  return handleLogin(request, getBff());
}

// Exported so that Next.js does not answer HEAD with GET, which would create a login transaction.
export function HEAD(request: Request): Response {
  return handleLoginHead(request, getBff());
}

export function OPTIONS(): Response {
  return handleLoginOptions();
}
