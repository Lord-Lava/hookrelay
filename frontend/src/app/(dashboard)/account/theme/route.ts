import { getBff } from '#server/bff.ts';
import { handleThemeChoice, handleThemeReturn } from '#server/theme.ts';

// POST sets the theme: proxy.ts checks the Origin first, and the handler checks it again. GET only
// leads back to the form (a sign-in's return after a post without a session) and changes nothing.
export const dynamic = 'force-dynamic';

export function GET(request: Request): Response {
  return handleThemeReturn(request, getBff());
}

export function POST(request: Request): Promise<Response> {
  return handleThemeChoice(request, getBff());
}
