'use server';

import { redirect } from 'next/navigation';

import type { FormState } from '#lib/form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { actionContext } from '#server/dal/pages.ts';
import { createProject } from '#server/dal/projects.ts';
import { logAction, organizationIdFromPath } from '#server/dal/session.ts';
import { problemState, unexpectedState } from '#server/forms.ts';
import { parseProject } from '#server/project-forms.ts';

/**
 * Creates a project in the organization of the page's path (design E.9, PROJECT_MANAGE) and opens
 * it. The organization ID comes from the request path, never from the form; the backend answers
 * 403 when the role does not allow it and 409 when the name is taken in that environment or the
 * organization holds the most projects allowed.
 */
export async function createProjectAction(_previous: FormState, formData: FormData): Promise<FormState> {
  const context = await actionContext();
  const organizationId = await organizationIdFromPath();
  const parsed = parseProject(formData);
  if (organizationId === null || !parsed.ok) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return parsed.ok ? { status: 'error', message: 'This form can only be sent from an organization’s new project page.' } : parsed.state;
  }
  const values = { name: parsed.value.name, environment: parsed.value.environment };
  let projectId: string;
  try {
    const result = await createProject(context.call, organizationId, parsed.value);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'project-create', context.requestId, values);
    }
    projectId = result.value.id;
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId, values);
    }
    throw error;
  }
  await logAction('ok', 201, context.started, context.session.subject);
  redirect(`/projects/${projectId}`);
}
