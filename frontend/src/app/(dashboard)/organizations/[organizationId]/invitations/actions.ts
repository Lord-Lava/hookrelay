'use server';

import { refresh } from 'next/cache';

import type { FormState, InvitationFormState } from '#lib/form-state.ts';
import { ROLE_LABELS } from '#lib/roles.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { createInvitation, revokeInvitation } from '#server/dal/invitations.ts';
import { actionContext } from '#server/dal/pages.ts';
import { logAction, organizationIdFromPath } from '#server/dal/session.ts';
import { parseId, parseInvitation, problemState, unexpectedState } from '#server/forms.ts';

/**
 * The invitation changes of the invitations page (docs/FRONTEND_PLAN.md section 6, design E.7).
 * The backend emails the accept link to the invited address; neither the backend's answer nor this
 * action's result holds it (docs/EMAIL_PLAN.md E3). Resending is a new creation for the same
 * address and role. The organization comes from the request path.
 */

const NOT_FROM_PAGE: FormState = { status: 'error', message: 'This change can only be made from the invitations page.' };

/**
 * Takes the form data only: a Server Action called through `useActionState` with a previous-state
 * parameter receives that state back from the browser on the next submit (F.4 review, F5-1), which
 * this action does not need. InvitationForm keeps its state on the client; the invitations table's
 * Resend calls this action with the row's address and role.
 */
export async function createInvitationAction(formData: FormData): Promise<InvitationFormState> {
  const context = await actionContext();
  const organizationId = await organizationIdFromPath();
  const parsed = parseInvitation(formData);
  if (organizationId === null || !parsed.ok) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return organizationId === null ? NOT_FROM_PAGE : parsed.ok ? NOT_FROM_PAGE : parsed.state;
  }
  const values = { email: parsed.value.email, role: parsed.value.role };
  try {
    const result = await createInvitation(context.call, organizationId, parsed.value);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'invitation-create', context.requestId, values);
    }
    await logAction('ok', 201, context.started, context.session.subject);
    refresh();
    return {
      status: 'success',
      created: {
        email: result.value.invitation.email,
        roleLabel: ROLE_LABELS[result.value.invitation.role],
        expiresAt: result.value.invitation.expiresAt,
      },
    };
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId, values);
    }
    throw error;
  }
}

export async function revokeInvitationAction(formData: FormData): Promise<FormState> {
  const context = await actionContext();
  const organizationId = await organizationIdFromPath();
  const invitationId = parseId(formData, 'invitationId');
  if (organizationId === null || invitationId === null) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return NOT_FROM_PAGE;
  }
  try {
    const result = await revokeInvitation(context.call, organizationId, invitationId);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'invitation-revoke', context.requestId);
    }
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId);
    }
    throw error;
  }
  await logAction('ok', 204, context.started, context.session.subject);
  refresh();
  return { status: 'success' };
}
