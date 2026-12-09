'use server';

import { refresh } from 'next/cache';

import type { ReplayOutcome } from '#lib/operations-form-state.ts';
import { replayFromForm } from '#server/dal/endpoint-actions.ts';
import { actionContext } from '#server/dal/pages.ts';
import { deliveryIdsFromPath } from '#server/dal/resource-pages.ts';
import { logAction } from '#server/dal/session.ts';

/**
 * Replays the delivery of the page's path (docs/FRONTEND_PLAN.md F.6 H.4, design E.17;
 * DELIVERY_REPLAY: owners, admins and developers) with the form's idempotency key and reason. The
 * project and the delivery come from the request path; the backend decides the role, the state and
 * the quota. The page refreshes after a new cycle or a repeat, so the cycles list shows it.
 */
export async function replayDeliveryAction(formData: FormData): Promise<ReplayOutcome> {
  const context = await actionContext();
  const outcome = await replayFromForm(
    {
      call: context.call,
      requestId: context.requestId,
      log: (result, status) => logAction(result, status, context.started, context.session.subject),
    },
    await deliveryIdsFromPath(),
    formData,
  );
  if (outcome.kind === 'started' || outcome.kind === 'already-started') {
    refresh();
  }
  return outcome;
}
