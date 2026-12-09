'use server';

import { refresh } from 'next/cache';

import type { FormState } from '#lib/form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { actionContext } from '#server/dal/pages.ts';
import { projectIdFromPath } from '#server/dal/project-pages.ts';
import { renameProject } from '#server/dal/projects.ts';
import { logAction } from '#server/dal/session.ts';
import { problemState, unexpectedState } from '#server/forms.ts';
import { parseProjectName } from '#server/project-forms.ts';

/**
 * Renames the project of the page's path (design E.11, PROJECT_MANAGE). The project ID comes from
 * the request path, never from the form; the backend answers 403 when the role does not allow it,
 * 404 for another organization's project and 409 when the name is taken in its environment.
 */
export async function renameProjectAction(_previous: FormState, formData: FormData): Promise<FormState> {
  const context = await actionContext();
  const projectId = await projectIdFromPath();
  const parsed = parseProjectName(formData);
  if (projectId === null || !parsed.ok) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return parsed.ok ? { status: 'error', message: 'This form can only be sent from a project’s settings page.' } : parsed.state;
  }
  try {
    const result = await renameProject(context.call, projectId, parsed.value);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'project-rename', context.requestId, { name: parsed.value });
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
  return { status: 'success', message: 'Project name saved.' };
}
