'use server';

import { refresh } from 'next/cache';

import type { ApiKeyFormState } from '#lib/api-key-form-state.ts';
import type { FormState } from '#lib/form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { createApiKey, revokeApiKey } from '#server/dal/apiKeys.ts';
import { actionContext } from '#server/dal/pages.ts';
import { projectIdFromPath } from '#server/dal/project-pages.ts';
import { logAction } from '#server/dal/session.ts';
import { parseId, problemState, unexpectedState } from '#server/forms.ts';
import { parseApiKeyName } from '#server/project-forms.ts';

/**
 * The API key changes of the API keys page (docs/FRONTEND_PLAN.md section 6, design E.12;
 * API_KEY_MANAGE: owners, admins and developers). Creation returns the secret once, in this
 * action's result only: the BFF never stores or logs it (one log line per action, with the outcome
 * and status only), and the response, like every response of the proxy, is `Cache-Control:
 * no-store`. The project comes from the request path; the backend decides the role, so a viewer's
 * crafted call gets its 403, shown as "You do not have permission".
 */

const NOT_FROM_PAGE: FormState = { status: 'error', message: 'This change can only be made from a project’s API keys page.' };

export async function createApiKeyAction(formData: FormData): Promise<ApiKeyFormState> {
  const context = await actionContext();
  const projectId = await projectIdFromPath();
  const parsed = parseApiKeyName(formData);
  if (projectId === null || !parsed.ok) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return parsed.ok ? NOT_FROM_PAGE : parsed.state;
  }
  try {
    const result = await createApiKey(context.call, projectId, parsed.value);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'api-key-create', context.requestId, { name: parsed.value });
    }
    await logAction('ok', 201, context.started, context.session.subject);
    refresh();
    return { status: 'success', created: { name: result.value.apiKey.name, secret: result.value.secret } };
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, context.started, context.session.subject);
      return unexpectedState(context.requestId, { name: parsed.value });
    }
    throw error;
  }
}

export async function revokeApiKeyAction(formData: FormData): Promise<FormState> {
  const context = await actionContext();
  const projectId = await projectIdFromPath();
  const apiKeyId = parseId(formData, 'apiKeyId');
  if (projectId === null || apiKeyId === null) {
    await logAction('invalid_request', 400, context.started, context.session.subject);
    return NOT_FROM_PAGE;
  }
  try {
    const result = await revokeApiKey(context.call, projectId, apiKeyId);
    if (!result.ok) {
      await logAction('backend_error', result.problem.status, context.started, context.session.subject);
      return problemState(result.problem, 'api-key-revoke', context.requestId);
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
