'use server';

import { refresh } from 'next/cache';

import type { FormState } from '#lib/form-state.ts';
import type { DeactivationState } from '#lib/offboarding-form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { deactivateFromForm } from '#server/dal/organization-actions.ts';
import { renameOrganization } from '#server/dal/organizations.ts';
import { actionContext } from '#server/dal/pages.ts';
import { logAction, organizationIdFromPath } from '#server/dal/session.ts';
import { parseOrganizationName, problemState, unexpectedState } from '#server/forms.ts';

/**
 * Renames the organization of the page's path (design E.5, ORG_UPDATE). The organization ID comes
 * from the request path the proxy forwarded, never from the form; the backend answers 403 when the
 * role does not allow it and 404 for another organization.
 */
export async function renameOrganizationAction(_previous: FormState, formData: FormData): Promise<FormState> {
  const context = await actionContext();
  const organizationId = await organizationIdFromPath();
  const parsed = parseOrganizationName(formData);
  if (organizationId === null || !parsed.ok) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return parsed.ok ? { status: 'error', message: 'This form can only be sent from an organization’s settings page.' } : parsed.state;
  }
  try {
    const result = await renameOrganization(context.call, organizationId, parsed.value);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'organization-rename', context.requestId, { name: parsed.value });
    }
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId, { name: parsed.value });
    }
    throw error;
  }
  await logAction('ok', 200, context.started, context.session.subject);
  refresh();
  return { status: 'success', message: 'Organization name saved.' };
}

/**
 * Deactivates the organization of the page's path after the typed name (design E.5, ORG_DEACTIVATE:
 * owners); the decisions are in dal/organization-actions.ts. The page is not refreshed afterwards:
 * the organization's routes answer 404 from the commit on, and the form shows the result instead.
 */
export async function deactivateOrganizationAction(_previous: DeactivationState, formData: FormData): Promise<DeactivationState> {
  const context = await actionContext();
  return deactivateFromForm(
    {
      call: context.call,
      requestId: context.requestId,
      log: (outcome, status) => logAction(outcome, status, context.started, context.session.subject),
    },
    await organizationIdFromPath(),
    formData,
  );
}
