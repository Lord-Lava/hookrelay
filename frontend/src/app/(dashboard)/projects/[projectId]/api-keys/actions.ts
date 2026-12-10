'use server';

import { refresh } from 'next/cache';

import type { ApiKeyFormState } from '#lib/api-key-form-state.ts';
import type { FormState } from '#lib/form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { createApiKeyFromForm, NOT_FROM_PAGE } from '#server/dal/api-key-actions.ts';
import { revokeApiKey } from '#server/dal/apiKeys.ts';
import { actionContext } from '#server/dal/pages.ts';
import { projectIdFromPath } from '#server/dal/project-pages.ts';
import { logAction } from '#server/dal/session.ts';
import { parseId, problemState, unexpectedState } from '#server/forms.ts';

/**
 * The API key changes of the API keys page (docs/FRONTEND_PLAN.md section 6, design E.12;
 * API_KEY_MANAGE: owners, admins and developers). Creation returns the secret once, in this
 * action's result only: the BFF never stores or logs it (one log line per action, with the outcome
 * and status only), and the response, like every response of the proxy, is `Cache-Control:
 * no-store`. The project comes from the request path; the backend decides the role, so a viewer's
 * crafted call gets its 403, shown as "You do not have permission". Creation's decisions are in
 * dal/api-key-actions.ts, which is unit-tested.
 */

export async function createApiKeyAction(formData: FormData): Promise<ApiKeyFormState> {
  const context = await actionContext();
  const state = await createApiKeyFromForm(
    {
      call: context.call,
      requestId: context.requestId,
      log: (outcome, status) => logAction(outcome, status, context.started, context.session.subject),
    },
    await projectIdFromPath(),
    formData,
  );
  if (state.created !== undefined) {
    refresh();
  }
  return state;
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
