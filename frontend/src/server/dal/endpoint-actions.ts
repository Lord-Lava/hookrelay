import 'server-only';

import type { FormState } from '#lib/form-state.ts';
import type { CreateEndpointFormState, ReplayOutcome, RotateSecretFormState } from '#lib/operations-form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { replayDelivery } from '#server/dal/deliveries.ts';
import { createEndpoint, rotateEndpointSecret } from '#server/dal/endpoints.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import type { ResourceIds } from '#server/dal/resource-pages.ts';
import { problemState, unexpectedState } from '#server/forms.ts';
import type { ActionOutcome } from '#server/log.ts';
import { parseEndpoint, parseReplay, replayProblemOutcome, unexpectedReplay } from '#server/operations-forms.ts';

/**
 * The decisions of the Server Actions that disclose a signing secret or start a replay
 * (docs/FRONTEND_PLAN.md F.6 H.4 and H.5; design E.14, E.15 and E.17), without Next.js: the actions
 * in src/app supply the session's console calls, the IDs of their path and their one log line, and
 * refresh the page afterwards. A secret is in the result only: the log line takes the outcome and
 * status, nothing else (the pattern of dal/api-key-actions.ts).
 */

export interface OperationActionContext {
  readonly call: ConsoleCaller;
  readonly requestId: string;
  /** Writes the action's one log line (`logAction` of dal/session.ts). */
  readonly log: (outcome: ActionOutcome, status: number) => Promise<void> | void;
}

const NOT_FROM_ENDPOINTS_PAGE: FormState = { status: 'error', message: 'This form can only be sent from a project’s endpoints page.' };
const NOT_FROM_ENDPOINT_PAGE: FormState = { status: 'error', message: 'This change can only be made from an endpoint’s page.' };

/** Creates an endpoint in the project of the action's path (`null` when the path holds none). */
export async function createEndpointFromForm(
  context: OperationActionContext,
  projectId: string | null,
  formData: FormData,
): Promise<CreateEndpointFormState> {
  const parsed = parseEndpoint(formData);
  if (projectId === null || !parsed.ok) {
    await context.log('invalid_request', 400);
    return parsed.ok ? NOT_FROM_ENDPOINTS_PAGE : parsed.state;
  }
  const values = { url: parsed.value.url, description: parsed.value.description };
  try {
    const result = await createEndpoint(context.call, projectId, {
      url: parsed.value.url,
      description: parsed.value.description === '' ? null : parsed.value.description,
    });
    if (!result.ok) {
      await context.log('backend_error', result.problem.status);
      return problemState(result.problem, 'endpoint-create', context.requestId, values);
    }
    await context.log('ok', 201);
    return { status: 'success', created: { id: result.value.endpoint.id, url: result.value.endpoint.url, signingSecret: result.value.signingSecret } };
  } catch (error) {
    if (isBackendError(error)) {
      await context.log('backend_error', 502);
      return unexpectedState(context.requestId, values);
    }
    throw error;
  }
}

/** Rotates the signing secret of the endpoint of the action's path (`null` when the path holds none). */
export async function rotateSecretFromPath(context: OperationActionContext, ids: ResourceIds | null): Promise<RotateSecretFormState> {
  if (ids === null) {
    await context.log('invalid_request', 400);
    return NOT_FROM_ENDPOINT_PAGE;
  }
  try {
    const result = await rotateEndpointSecret(context.call, ids.projectId, ids.resourceId);
    if (!result.ok) {
      await context.log('backend_error', result.problem.status);
      return problemState(result.problem, 'endpoint-rotate', context.requestId);
    }
    await context.log('ok', 200);
    return { status: 'success', rotated: { url: result.value.url, signingSecret: result.value.signingSecret } };
  } catch (error) {
    if (isBackendError(error)) {
      await context.log('backend_error', 502);
      return unexpectedState(context.requestId);
    }
    throw error;
  }
}

/**
 * Replays the delivery of the action's path with the form's idempotency key and reason (F.6 H.4):
 * 202 is "Replay started", 200 "This replay was already started" (the same form sent twice), every
 * refusal its sentence.
 */
export async function replayFromForm(
  context: OperationActionContext,
  ids: ResourceIds | null,
  formData: FormData,
): Promise<ReplayOutcome> {
  const parsed = parseReplay(formData);
  if (ids === null || parsed === null) {
    await context.log('invalid_request', 400);
    return { kind: 'refused', tone: 'danger', message: 'This replay can only be started from a delivery’s page.' };
  }
  if (!parsed.ok) {
    await context.log('invalid_request', 400);
    return parsed.outcome;
  }
  try {
    const result = await replayDelivery(context.call, ids.projectId, ids.resourceId, parsed.value);
    if (!result.ok) {
      await context.log('backend_error', result.problem.status);
      return replayProblemOutcome(result.problem, context.requestId);
    }
    await context.log('ok', result.value.replayed ? 202 : 200);
    return result.value.replayed
      ? { kind: 'started', cycleNumber: result.value.cycleNumber }
      : { kind: 'already-started', cycleNumber: result.value.cycleNumber };
  } catch (error) {
    if (isBackendError(error)) {
      await context.log('backend_error', 502);
      return unexpectedReplay(context.requestId);
    }
    throw error;
  }
}
