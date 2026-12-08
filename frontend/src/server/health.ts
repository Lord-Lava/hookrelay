import 'server-only';

import { plainTextResponse } from '#lib/plain-text.ts';

/** The container health answer (docs/FRONTEND_PLAN.md section 7): 200 "ok", no data, no session. */
export function healthResponse(): Response {
  return plainTextResponse('ok', 200);
}
