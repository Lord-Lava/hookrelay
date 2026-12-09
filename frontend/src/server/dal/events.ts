import 'server-only';

import { formatJsonWithin, parsePreservingNumbers, PREVIEW_BYTES, previewUtf8 } from '#lib/json-source.ts';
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
 * renders the text as a text child (`JsonText`). The text is indented only within
 * `FORMAT_BUDGET_BYTES` (4 MiB) and compact otherwise, and a browser receives at most its first
 * 64 KiB with the page ({@link eventDataPreview}); "Show all" and "Download JSON" read the whole
 * text from the event's data route (`#server/event-data.ts`), which reads the event again.
 */

export interface EventView {
  readonly id: string;
  readonly eventType: string;
  /** The `Idempotency-Key` the event was sent with; null when there was none. */
  readonly idempotencyKey: string | null;
  readonly createdAt: string;
  /** `data` as JSON text with every number's original digits, indented when {@link indented}. */
  readonly dataText: string;
  /** False when indenting would pass the 4 MiB budget and {@link dataText} is the compact form. */
  readonly indented: boolean;
}

/** What the event page sends to the browser of the data: never more than the preview. */
export interface EventDataPreview {
  /** The text itself, or its first 64 KiB of UTF-8 cut at a code-point boundary. */
  readonly preview: string;
  readonly truncated: boolean;
  /** The UTF-8 length of the whole text. */
  readonly totalBytes: number;
  readonly indented: boolean;
}

/** The props of `JsonText` for an event: the preview, its size and form, never the whole text. */
export function eventDataPreview(event: Pick<EventView, 'dataText' | 'indented'>): EventDataPreview {
  const { preview, truncated, totalBytes } = previewUtf8(event.dataText, PREVIEW_BYTES);
  return { preview, truncated, totalBytes, indented: event.indented };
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
  return mapResult(result, (event) => {
    const formatted = formatJsonWithin(event.data);
    return {
      id: event.id,
      eventType: event.eventType,
      idempotencyKey: event.idempotencyKey ?? null,
      createdAt: event.createdAt,
      dataText: formatted.text,
      indented: formatted.indented,
    };
  });
}
