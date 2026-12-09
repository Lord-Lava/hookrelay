'use server';

import { refresh } from 'next/cache';

import type { CreateEndpointFormState } from '#lib/operations-form-state.ts';
import { createEndpointFromForm } from '#server/dal/endpoint-actions.ts';
import { actionContext } from '#server/dal/pages.ts';
import { projectIdFromPath } from '#server/dal/project-pages.ts';
import { logAction } from '#server/dal/session.ts';

/**
 * Creates an endpoint of the page's project (docs/FRONTEND_PLAN.md F.6, design E.14;
 * ENDPOINT_WRITE: owners, admins and developers). The signing secret is returned once, in this
 * action's result only: the BFF never stores or logs it (one log line per action, with the outcome
 * and status only), and the response, like every response of the proxy, is `Cache-Control:
 * no-store`. The project comes from the request path; the backend decides the role and validates
 * the URL (scheme, port, SSRF policy). The decisions are in dal/endpoint-actions.ts, unit-tested.
 */
export async function createEndpointAction(formData: FormData): Promise<CreateEndpointFormState> {
  const context = await actionContext();
  const state = await createEndpointFromForm(
    {
      call: context.call,
      requestId: context.requestId,
      log: (outcome, status) => logAction(outcome, status, context.started, context.session.subject),
    },
    await projectIdFromPath(),
    formData,
  );
  if (state.created !== undefined) {
    refresh();
  }
  return state;
}
