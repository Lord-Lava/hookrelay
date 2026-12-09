import { getBff } from '#server/bff.ts';
import { handleCallback } from '#server/oidc/handlers.ts';

export const dynamic = 'force-dynamic';

export function GET(request: Request): Promise<Response> {
  return handleCallback(request, getBff());
}
