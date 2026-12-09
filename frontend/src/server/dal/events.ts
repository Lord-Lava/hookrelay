import 'server-only';

import { formatJson, parsePreservingNumbers } from '#lib/json-source.ts';
import { consolePath } from '#server/backend/client.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { BackendError } from '#server/backend/problems.ts';
import { eventSchema } from '#server/backend/project-resource-schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * An event of a project through the console (docs/AUTH_PLAN.md A.6; docs/FRONTEND_PLAN.md F.6 H.2
 * and H.3). The answer is parsed from its text with every number kept as its original literal
 * (`#lib/json-source.ts`), and the page receives the data only as formatted text, so `0.10`,
 * `1E+400` and a 40-digit amount keep their digits, and nothing of it can become markup: the page
 * renders the text as a text child (`JsonText`).
 */

export interface EventView {
  readonly id: string;
  readonly eventType: string;
  /** The `Idempotency-Key` the event was sent with; null when there was none. */
  readonly idempotencyKey: string | null;
  readonly createdAt: string;
  /** `data` as JSON text with two-space indentation and every number's original digits. */
  readonly dataText: string;
}

/** `GET …/events/{id}`: 404 for an unknown event, another project's and one the retention job deleted. */
export async function getEvent(call: ConsoleCaller, projectId: string, eventId: string): Promise<BackendResult<EventView>> {
  const result = await call({
    method: 'GET',
    path: consolePath`/v1/console/projects/${projectId}/events/${eventId}`,
    parse: parsePreservingNumbers,
    schema: eventSchema,
  });
  if (result.ok && (result.value.projectId !== projectId.toLowerCase() || result.value.id !== eventId.toLowerCase())) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, (event) => ({
    id: event.id,
    eventType: event.eventType,
    idempotencyKey: event.idempotencyKey ?? null,
    createdAt: event.createdAt,
    dataText: formatJson(event.data),
  }));
}
