'use server';

import type { IdleDeadline } from '#lib/idle-session.ts';
import { getBff } from '#server/bff.ts';
import { logAction, peekIdleDeadline } from '#server/dal/session.ts';

/**
 * The idle warning's read-only Server Action (docs/FRONTEND_PLAN.md F.9 H): how many milliseconds
 * remain until the earlier of the session's idle and absolute deadlines, by the server's clock, or
 * `ended`. It peeks at the store (no `lastSeenAt` update, no token refresh), so asking never keeps
 * a session alive. A POST like every Server Action, so the proxy's exact Origin check applies.
 */
export async function getIdleDeadline(): Promise<IdleDeadline> {
  const started = getBff().clock();
  const deadline = await peekIdleDeadline();
  await logAction(deadline.session === 'live' ? 'ok' : 'session_ended', deadline.session === 'live' ? 200 : 401, started);
  return deadline;
}
