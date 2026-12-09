import 'server-only';

import type { ApiKeyFormState } from '#lib/api-key-form-state.ts';
import type { FormState } from '#lib/form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { createApiKey } from '#server/dal/apiKeys.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import { problemState, unexpectedState } from '#server/forms.ts';
import type { ActionOutcome } from '#server/log.ts';
import { parseApiKeyName } from '#server/project-forms.ts';

/**
 * The decisions of the API key creation Server Action (docs/FRONTEND_PLAN.md section 6, design
 * E.12), without Next.js: the action in src/app supplies the session's console calls, the project
 * of its path and its one log line, and refreshes the page after a creation. The secret is in the
 * result only: the log line takes the outcome and status, nothing else.
 */

export interface ApiKeyActionContext {
  readonly call: ConsoleCaller;
  readonly requestId: string;
  /** Writes the action's one log line (`logAction` of dal/session.ts). */
  readonly log: (outcome: ActionOutcome, status: number) => Promise<void> | void;
}

/** The answer to a call whose path holds no project: only the API keys page sends these actions. */
export const NOT_FROM_PAGE: FormState = { status: 'error', message: 'This change can only be made from a project’s API keys page.' };

/** Creates a key in the project of the action's path (`null` when the path holds none). */
export async function createApiKeyFromForm(context: ApiKeyActionContext, projectId: string | null, formData: FormData): Promise<ApiKeyFormState> {
  const parsed = parseApiKeyName(formData);
  if (projectId === null || !parsed.ok) {
    await context.log('invalid_request', 400);
    return parsed.ok ? NOT_FROM_PAGE : parsed.state;
  }
  try {
    const result = await createApiKey(context.call, projectId, parsed.value);
    if (!result.ok) {
      await context.log('backend_error', result.problem.status);
      return problemState(result.problem, 'api-key-create', context.requestId, { name: parsed.value });
    }
    await context.log('ok', 201);
    return { status: 'success', created: { name: result.value.apiKey.name, secret: result.value.secret } };
  } catch (error) {
    if (isBackendError(error)) {
      await context.log('backend_error', 502);
      return unexpectedState(context.requestId, { name: parsed.value });
    }
    throw error;
  }
}
