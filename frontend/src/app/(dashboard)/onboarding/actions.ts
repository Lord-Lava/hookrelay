'use server';

import { redirect } from 'next/navigation';

import type { FormState } from '#lib/form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { createOrganization } from '#server/dal/organizations.ts';
import { actionContext } from '#server/dal/pages.ts';
import { logAction } from '#server/dal/session.ts';
import { parseOrganizationName, problemState, unexpectedState } from '#server/forms.ts';

/**
 * Creates an organization (docs/FRONTEND_PLAN.md section 6, `/onboarding`); the caller becomes its
 * owner and lands on its overview. The session is verified again here; only the validated name is
 * sent.
 */
export async function createOrganizationAction(_previous: FormState, formData: FormData): Promise<FormState> {
  const context = await actionContext();
  const parsed = parseOrganizationName(formData);
  if (!parsed.ok) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return parsed.state;
  }
  let organizationId: string;
  try {
    const result = await createOrganization(context.call, parsed.value);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'organization-create', context.requestId, { name: parsed.value });
    }
    organizationId = result.value.id;
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId, { name: parsed.value });
    }
    throw error;
  }
  await logAction('ok', 201, context.started, context.session.subject);
  redirect(`/organizations/${organizationId}`);
}
