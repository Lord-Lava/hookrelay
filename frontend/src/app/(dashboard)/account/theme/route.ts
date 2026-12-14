import { getBff } from '#server/bff.ts';
import { handleThemeChoice } from '#server/theme.ts';

// POST only (a GET answers 405): proxy.ts checks the Origin first, and the handler checks it again.
export const dynamic = 'force-dynamic';

export function POST(request: Request): Promise<Response> {
  return handleThemeChoice(request, getBff());
}
