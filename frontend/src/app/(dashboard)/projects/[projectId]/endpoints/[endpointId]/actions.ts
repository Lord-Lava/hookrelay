'use server';

import { refresh } from 'next/cache';
import { redirect } from 'next/navigation';

import type { FormState } from '#lib/form-state.ts';
import type { RotateSecretFormState } from '#lib/operations-form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { rotateSecretFromPath } from '#server/dal/endpoint-actions.ts';
import { deleteEndpoint, setEndpointEnabled, updateEndpoint } from '#server/dal/endpoints.ts';
import { actionContext } from '#server/dal/pages.ts';
import type { ActionContext } from '#server/dal/pages.ts';
import { endpointIdsFromPath } from '#server/dal/resource-pages.ts';
import type { ResourceIds } from '#server/dal/resource-pages.ts';
import { logAction } from '#server/dal/session.ts';
import { subscribe, unsubscribe } from '#server/dal/subscriptions.ts';
import { problemState, unexpectedState } from '#server/forms.ts';
import type { FormContext } from '#server/forms.ts';
import { parseEndpoint, parseEventType } from '#server/operations-forms.ts';

/**
 * The changes of an endpoint's page (docs/FRONTEND_PLAN.md section 6, design E.15; ENDPOINT_WRITE:
 * owners, admins and developers): details, enabling and disabling, rotation (the new secret once,
 * in the result only), deletion and subscriptions. The project and the endpoint come from the
 * request path, never from the form; the backend decides the role, so a viewer's crafted call gets
 * its 403, shown as "You do not have permission".
 */

const NOT_FROM_PAGE: FormState = { status: 'error', message: 'This change can only be made from an endpoint’s page.' };

type Change = (context: ActionContext, ids: ResourceIds) => Promise<{ readonly result: BackendResult<unknown>; readonly success: FormState }>;

/**
 * Runs one change of the endpoint of the path: its one log line, the problem's sentence (with the
 * form's values, so a refused form keeps them), a refresh on success.
 */
async function change(
  problemContext: FormContext,
  run: Change,
  invalid: FormState | undefined,
  formValues: Readonly<Record<string, string>> = {},
): Promise<FormState> {
  const context = await actionContext();
  const ids = await endpointIdsFromPath();
  if (ids === null || invalid !== undefined) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return invalid ?? NOT_FROM_PAGE;
  }
  try {
    const { result, success } = await run(context, ids);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, problemContext, context.requestId, formValues);
    }
    await logAction('ok', 200, context.started, context.session.subject);
    refresh();
    return success;
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId, formValues);
    }
    throw error;
  }
}

/** The URL and description (design E.15, "Save changes"). */
export async function updateEndpointAction(formData: FormData): Promise<FormState> {
  const parsed = parseEndpoint(formData);
  return change(
    'endpoint-update',
    async (context, ids) => {
      const value = parsed.ok ? parsed.value : { url: '', description: '' };
      return {
        result: await updateEndpoint(context.call, ids.projectId, ids.resourceId, value),
        success: { status: 'success', message: 'Endpoint saved.' },
      };
    },
    parsed.ok ? undefined : parsed.state,
    parsed.ok ? { url: parsed.value.url, description: parsed.value.description } : {},
  );
}

/** Enables (`enabled=true`) or disables (`enabled=false`) the endpoint. */
export async function setEndpointStateAction(formData: FormData): Promise<FormState> {
  const enabled = formData.get('enabled');
  return change(
    'endpoint-state',
    async (context, ids) => ({
      result: await setEndpointEnabled(context.call, ids.projectId, ids.resourceId, enabled === 'true'),
      success: { status: 'success' },
    }),
    enabled === 'true' || enabled === 'false' ? undefined : NOT_FROM_PAGE,
  );
}

/** Rotates the signing secret; the new one is in this result only (dal/endpoint-actions.ts). */
export async function rotateSecretAction(): Promise<RotateSecretFormState> {
  const context = await actionContext();
  const state = await rotateSecretFromPath(
    {
      call: context.call,
      requestId: context.requestId,
      log: (outcome, status) => logAction(outcome, status, context.started, context.session.subject),
    },
    await endpointIdsFromPath(),
  );
  if (state.rotated !== undefined) {
    refresh();
  }
  return state;
}

/** Subscribes the endpoint to the form's event type. */
export async function subscribeAction(formData: FormData): Promise<FormState> {
  const parsed = parseEventType(formData);
  return change(
    'subscription-add',
    async (context, ids) => {
      const eventType = parsed.ok ? parsed.value : '';
      return {
        result: await subscribe(context.call, ids.projectId, ids.resourceId, eventType),
        success: { status: 'success', message: `Subscribed to ${eventType}.` },
      };
    },
    parsed.ok ? undefined : parsed.state,
    parsed.ok ? { eventType: parsed.value } : {},
  );
}

/** Removes the subscription to the form's event type (no dialog: it is reversible). */
export async function unsubscribeAction(formData: FormData): Promise<FormState> {
  const parsed = parseEventType(formData);
  return change(
    'subscription-remove',
    async (context, ids) => {
      const eventType = parsed.ok ? parsed.value : '';
      return {
        result: await unsubscribe(context.call, ids.projectId, ids.resourceId, eventType),
        success: { status: 'success', message: `Unsubscribed from ${eventType}.` },
      };
    },
    parsed.ok ? undefined : NOT_FROM_PAGE,
  );
}

/**
 * Deletes the endpoint and goes to the endpoints list, which says so ("Endpoint deleted. Queued
 * deliveries to it were cancelled."); a failure stays in the dialog.
 */
export async function deleteEndpointAction(): Promise<FormState> {
  const context = await actionContext();
  const ids = await endpointIdsFromPath();
  if (ids === null) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return NOT_FROM_PAGE;
  }
  try {
    const result = await deleteEndpoint(context.call, ids.projectId, ids.resourceId);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'endpoint-delete', context.requestId);
    }
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId);
    }
    throw error;
  }
  await logAction('ok', 204, context.started, context.session.subject);
  redirect(`/projects/${ids.projectId}/endpoints?deleted=1`);
}
