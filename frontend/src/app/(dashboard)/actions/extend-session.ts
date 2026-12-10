'use server';

import type { IdleDeadline } from '#lib/idle-session.ts';
import { getBff } from '#server/bff.ts';
import { extendIdleSession, logAction } from '#server/dal/session.ts';

/**
 * "Stay signed in" of the idle warning (docs/FRONTEND_PLAN.md F.9 H): verifies the session, touches
 * it without the 60-second throttle and answers the new remaining time, or `ended`. The absolute
 * deadline never moves, so near it the answer stays inside the warning window. An ordinary Server
 * Action: the proxy's exact Origin check applies to its POST.
 */
export async function extendSession(): Promise<IdleDeadline> {
  const started = getBff().clock();
  const { deadline, subject } = await extendIdleSession();
  await logAction(deadline.session === 'live' ? 'ok' : 'session_ended', deadline.session === 'live' ? 200 : 401, started, subject);
  return deadline;
}
