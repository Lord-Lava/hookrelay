'use server';

import { refresh } from 'next/cache';
import { redirect } from 'next/navigation';

import type { FormState } from '#lib/form-state.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { changeMemberRole, removeMember } from '#server/dal/members.ts';
import { actionContext } from '#server/dal/pages.ts';
import type { ActionContext } from '#server/dal/pages.ts';
import { getCurrentUser, logAction, organizationIdFromPath } from '#server/dal/session.ts';
import { parseId, parseRole, problemState, unexpectedState } from '#server/forms.ts';
import type { FormContext } from '#server/forms.ts';

/**
 * The member changes of the members page (docs/FRONTEND_PLAN.md section 6, design E.6 and F.3).
 * Each verifies the session again, takes the organization from the request path, validates the
 * user ID and role, and sends exactly that; the backend applies the rank and self rules and the
 * last-owner invariant, and its 403 becomes "You do not have permission".
 */

const NOT_FROM_PAGE: FormState = { status: 'error', message: 'This change can only be made from the members page.' };

async function run(
  context: ActionContext,
  formContext: FormContext,
  send: () => Promise<BackendResult<unknown>>,
  successStatus: number,
): Promise<FormState | null> {
  try {
    const result = await send();
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, formContext, context.requestId);
    }
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId);
    }
    throw error;
  }
  await logAction('ok', successStatus, context.started, context.session.subject);
  return null;
}

/** `PATCH …/members/{userId}` with the chosen role. */
export async function changeMemberRoleAction(formData: FormData): Promise<FormState> {
  const context = await actionContext();
  const organizationId = await organizationIdFromPath();
  const userId = parseId(formData, 'userId');
  const role = parseRole(formData);
  if (organizationId === null || userId === null || role === null) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return organizationId === null ? NOT_FROM_PAGE : { status: 'error', message: 'Choose a role.' };
  }
  const failure = await run(context, 'member-change', () => changeMemberRole(context.call, organizationId, userId, role), 200);
  if (failure !== null) {
    return failure;
  }
  refresh();
  return { status: 'success' };
}

/** `DELETE …/members/{userId}` for another member (the rank rule applies in the backend). */
export async function removeMemberAction(formData: FormData): Promise<FormState> {
  const context = await actionContext();
  const organizationId = await organizationIdFromPath();
  const userId = parseId(formData, 'userId');
  if (organizationId === null || userId === null) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return NOT_FROM_PAGE;
  }
  const failure = await run(context, 'member-remove', () => removeMember(context.call, organizationId, userId), 204);
  if (failure !== null) {
    return failure;
  }
  refresh();
  return { status: 'success' };
}

/** Leaving: `DELETE …/members/{own user ID}`, the ID from `GET /v1/console/me`, never the form. */
export async function leaveOrganizationAction(): Promise<FormState> {
  const context = await actionContext();
  const organizationId = await organizationIdFromPath();
  if (organizationId === null) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return NOT_FROM_PAGE;
  }
  const user = await getCurrentUser();
  const failure = await run(context, 'member-leave', () => removeMember(context.call, organizationId, user.id), 204);
  if (failure !== null) {
    return failure;
  }
  redirect('/organizations?left=1');
}
