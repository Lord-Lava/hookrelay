import 'server-only';

import type { DeactivationState } from '#lib/offboarding-form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import type { BackendProblem } from '#server/backend/problems.ts';
import { deactivateOrganization, getOrganization } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import { PERMISSION_DENIED, problemState, unexpectedState } from '#server/forms.ts';
import type { ActionOutcome } from '#server/log.ts';
import { CONFIRMATION_FIELD, CONFIRMATION_MAX_LENGTH, CONFIRMATION_MISMATCH, parseTypedConfirmation } from '#server/offboarding-forms.ts';

/**
 * The decisions of the organization deactivation Server Action (docs/FRONTEND_PLAN.md F.7 H and I;
 * design E.5), without Next.js, so they are unit-tested. The typed name is compared with the
 * organization's current name on the server first, and the backend compares `confirmName` again
 * under the organization's lock; the role is the backend's decision (ORG_DEACTIVATE, owners), so
 * an admin's crafted call gets its 403.
 */

export interface DeactivationActionContext {
  readonly call: ConsoleCaller;
  readonly requestId: string;
  /** Writes the action's one log line (`logAction` of dal/session.ts): outcome and status only. */
  readonly log: (outcome: ActionOutcome, status: number) => Promise<void> | void;
}

/** The answer to a call whose path holds no organization: only the settings page sends this action. */
export const NOT_FROM_SETTINGS: DeactivationState = {
  status: 'error',
  message: 'This change can only be made from an organization’s settings page.',
};

function mismatch(typed: string): DeactivationState {
  return { status: 'error', fieldErrors: { [CONFIRMATION_FIELD]: CONFIRMATION_MISMATCH }, values: { [CONFIRMATION_FIELD]: typed } };
}

/** A refused deactivation's message (docs/design/dashboard.md F.5). */
function refusal(problem: BackendProblem, requestId: string, typed: string): DeactivationState {
  const values = { [CONFIRMATION_FIELD]: typed };
  if (problem.status === 400) {
    // The backend's own comparison failed: the name changed since the page was loaded.
    return mismatch(typed);
  }
  if (problem.status === 403) {
    return { status: 'error', message: PERMISSION_DENIED, values };
  }
  if (problem.status === 404) {
    return { status: 'error', message: 'This organization no longer exists, or it is deactivated already.', values };
  }
  return problemState(problem, 'organization-deactivate', requestId, values);
}

/**
 * Deactivates the organization of the action's path after the typed name: a mismatch is a field
 * error and no deactivation call; success returns what was revoked, for the page's banner.
 */
export async function deactivateFromForm(
  context: DeactivationActionContext,
  organizationId: string | null,
  formData: FormData,
): Promise<DeactivationState> {
  if (organizationId === null) {
    await context.log('invalid_request', 400);
    return NOT_FROM_SETTINGS;
  }
  const typedValue = formData.get(CONFIRMATION_FIELD);
  // What the form shows again after a refusal: at most what the field takes (the result goes to the browser).
  const typed = (typeof typedValue === 'string' ? typedValue : '').slice(0, CONFIRMATION_MAX_LENGTH);
  try {
    const organization = await getOrganization(context.call, organizationId);
    if (!organization.ok) {
      await context.log('backend_error', organization.problem.status);
      return refusal(organization.problem, context.requestId, typed);
    }
    const parsed = parseTypedConfirmation(formData, organization.value.name);
    if (!parsed.ok) {
      await context.log('invalid_request', 400);
      return parsed.state;
    }
    const result = await deactivateOrganization(context.call, organizationId, parsed.value);
    if (!result.ok) {
      await context.log('backend_error', result.problem.status);
      return refusal(result.problem, context.requestId, typed);
    }
    await context.log('ok', 200);
    return {
      status: 'success',
      deactivated: {
        organizationName: organization.value.name,
        revokedApiKeys: result.value.revokedApiKeys,
        revokedInvitations: result.value.revokedInvitations,
      },
    };
  } catch (error) {
    if (isBackendError(error)) {
      await context.log('backend_error', 502);
      return unexpectedState(context.requestId, { [CONFIRMATION_FIELD]: typed });
    }
    throw error;
  }
}
