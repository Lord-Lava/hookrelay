import 'server-only';

import { z } from 'zod';

import { isEventType } from '#lib/event-types.ts';
import type { ReplayOutcome } from '#lib/operations-form-state.ts';
import type { BackendProblem } from '#server/backend/problems.ts';
import type { Parsed } from '#server/forms.ts';
import { PERMISSION_DENIED } from '#server/forms.ts';
import { tryAgainIn } from '#lib/format.ts';
import { brand } from '#lib/brand.ts';

/**
 * zod validation of the endpoint, subscription and replay forms (docs/FRONTEND_PLAN.md F.6 D and
 * H.4; design E.14, E.15 and E.17) and the replay outcomes of a console problem. The forms only
 * hint at the rules (an `https://` URL); the backend validates the URL itself (scheme, port, SSRF
 * policy) and its 400 is shown on the field. Pure, so it is unit-tested; the Server Actions only
 * read `FormData`, call these, call one DAL function and return the result.
 */

const CONTROL = /\p{Cc}/u;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const WHITESPACE = /\s/u;

function field(formData: FormData, name: string): string {
  const value = formData.get(name);
  return typeof value === 'string' ? value : '';
}

const codePoints = (value: string): number => Array.from(value).length;

const urlSchema = z
  .string()
  .trim()
  .min(1, { error: 'Enter the endpoint URL.' })
  .refine((value) => /^https:\/\//i.test(value), { error: `Enter an HTTPS URL that ${brand.productName} may call.` })
  .refine((value) => value.length <= 2048, { error: 'Use at most 2,048 characters.' })
  .refine((value) => !WHITESPACE.test(value) && !CONTROL.test(value), { error: 'Remove spaces and line breaks from the URL.' });

const descriptionSchema = z
  .string()
  .trim()
  .refine((value) => codePoints(value) <= 160, { error: 'Use at most 160 characters.' })
  .refine((value) => !CONTROL.test(value), { error: 'Remove line breaks and other control characters from the description.' });

const endpointSchema = z.object({ url: urlSchema, description: descriptionSchema });

/** The first message of each field, keyed by the form field's name. */
function fieldErrors(error: z.ZodError): Record<string, string> {
  const errors: Record<string, string> = {};
  for (const issue of error.issues) {
    errors[String(issue.path[0] ?? 'url')] ??= issue.message;
  }
  return errors;
}

/**
 * The endpoint form (design E.14 and E.15): the URL and an optional description of at most 160
 * characters, both trimmed. An empty description is `''`: creation sends `null`, a change sends the
 * empty string, which removes it.
 */
export function parseEndpoint(formData: FormData): Parsed<{ readonly url: string; readonly description: string }> {
  const values = { url: field(formData, 'url'), description: field(formData, 'description') };
  const result = endpointSchema.safeParse(values);
  return result.success
    ? { ok: true, value: result.data }
    : { ok: false, state: { status: 'error', fieldErrors: fieldErrors(result.error), values } };
}

/** The subscription form (design E.15): an event type of the console's pattern. */
export function parseEventType(formData: FormData, name = 'eventType'): Parsed<string> {
  const raw = field(formData, name);
  const eventType = raw.trim();
  if (eventType === '') {
    return { ok: false, state: { status: 'error', fieldErrors: { [name]: 'Enter an event type.' }, values: { [name]: raw } } };
  }
  if (!isEventType(eventType)) {
    return {
      ok: false,
      state: {
        status: 'error',
        fieldErrors: { [name]: 'Use lower-case letters and digits separated by dots, for example order.created.' },
        values: { [name]: raw },
      },
    };
  }
  return { ok: true, value: eventType };
}

export interface ReplayRequestForm {
  readonly idempotencyKey: string;
  /** Null when the field is empty or blank: the backend records `manual-replay`. */
  readonly reason: string | null;
}

const reasonSchema = z
  .string()
  .refine((value) => codePoints(value) <= 160, { error: 'Use at most 160 characters.' })
  .refine((value) => !CONTROL.test(value), { error: 'Remove line breaks and other control characters from the reason.' });

/**
 * The replay form (F.6 H.4): the hidden `idempotencyKey` (a UUID the page generated when it
 * rendered, so the same form submitted twice is one replay) and an optional reason of at most 160
 * characters as sent. Null for a form without a valid key (not the page's form).
 */
export function parseReplay(formData: FormData): { readonly ok: true; readonly value: ReplayRequestForm } | { readonly ok: false; readonly outcome: ReplayOutcome } | null {
  const key = field(formData, 'idempotencyKey');
  if (!UUID.test(key)) {
    return null;
  }
  const raw = field(formData, 'reason');
  const checked = reasonSchema.safeParse(raw);
  if (!checked.success) {
    return { ok: false, outcome: { kind: 'invalid', message: checked.error.issues[0]?.message ?? 'Check the reason.', reason: raw } };
  }
  const reason = raw.trim();
  return { ok: true, value: { idempotencyKey: key.toLowerCase(), reason: reason === '' ? null : reason } };
}

/** The backend's detail for a replay of a delivery whose endpoint is disabled (`EndpointDisabledException`). */
export const ENDPOINT_DISABLED_DETAIL = "The delivery's endpoint is disabled; enable it before replaying";

const SIGNING_UNAVAILABLE = 'Signing service is temporarily unavailable';
const REPLAY_LIMIT = 'Project replay limit exceeded';
const PROBLEM = 'urn:hookrelay:problem:';

/**
 * A refused replay as the outcome the page shows (design E.17 and F.5). 409 shows the backend's
 * fixed sentence (a disabled endpoint, a delivery that is not dead-lettered, an event outside the
 * 30-day retention window, the key reused with another reason), marked when the endpoint is
 * disabled so the page offers the way to it; 429 and 503 name the wait from `Retry-After`. Never the problem's type or title.
 */
export function replayProblemOutcome(problem: BackendProblem, requestId: string): ReplayOutcome {
  const wait = (fallback: number): number => problem.retryAfterSeconds ?? fallback;
  if (problem.status === 403) {
    return { kind: 'refused', tone: 'danger', message: PERMISSION_DENIED };
  }
  if (problem.status === 409) {
    if (problem.detail === ENDPOINT_DISABLED_DETAIL) {
      return { kind: 'refused', tone: 'danger', message: `${ENDPOINT_DISABLED_DETAIL}.`, endpointDisabled: true };
    }
    const detail = (problem.detail ?? 'This delivery cannot be replayed now').replace(/\.$/, '');
    return { kind: 'refused', tone: 'danger', message: `${detail}.` };
  }
  if (problem.status === 429) {
    return problem.type === `${PROBLEM}console-rate-limited` || problem.detail !== REPLAY_LIMIT
      ? { kind: 'refused', tone: 'warning', message: `Too many requests. ${tryAgainIn(wait(60))}` }
      : { kind: 'refused', tone: 'warning', message: `Too many replays for this project. ${tryAgainIn(wait(60))}` };
  }
  if (problem.status === 503) {
    return problem.detail === SIGNING_UNAVAILABLE
      ? { kind: 'refused', tone: 'warning', message: `${brand.productName} cannot sign deliveries right now. ${tryAgainIn(wait(5))}` }
      : { kind: 'refused', tone: 'warning', message: `${brand.productName} is temporarily unavailable. ${tryAgainIn(wait(5))}` };
  }
  if (problem.status === 404) {
    return { kind: 'refused', tone: 'danger', message: 'This delivery no longer exists, or its endpoint was deleted.' };
  }
  if (problem.status === 400) {
    return { kind: 'refused', tone: 'danger', message: 'Check the reason: at most 160 characters, without line breaks.' };
  }
  return unexpectedReplay(requestId);
}

/** A replay that failed unexpectedly (5xx, a timeout, an answer outside the contract). */
export function unexpectedReplay(requestId: string): ReplayOutcome {
  return {
    kind: 'refused',
    tone: 'danger',
    message: `Something went wrong. Try again. If it keeps happening, contact support with this request ID: ${requestId}.`,
  };
}
