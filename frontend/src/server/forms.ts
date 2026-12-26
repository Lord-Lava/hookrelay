import 'server-only';

import { z } from 'zod';

import type { FormState } from '#lib/form-state.ts';
import { ROLES } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';
import type { BackendProblem } from '#server/backend/problems.ts';
import { tryAgainIn } from '#lib/format.ts';
import { brand } from '#lib/brand.ts';

/**
 * Validation of the Server Actions' form data and the sentences for console problems in forms
 * (docs/FRONTEND_PLAN.md F.4 H.1: forms validate on the server with zod; docs/design/dashboard.md
 * section F.5). Pure, so it is unit-tested; the actions in src/app only read `FormData`, call
 * these, call one DAL function and return a {@link FormState}.
 */

const CONTROL = /\p{Cc}/u;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
/**
 * Printable ASCII without white space and `@`, and without the backend's address-header characters
 * `,;<>"()[]\:` (`EmailAddresses.STRUCTURAL`; features re-review N1), so the form refuses what the
 * backend would answer with a 400.
 */
const EMAIL =
  /^[\x21\x23-\x27\x2A\x2B\x2D-\x39\x3D\x3F\x41-\x5A\x5E-\x7E]+@[\x21\x23-\x27\x2A\x2B\x2D-\x39\x3D\x3F\x41-\x5A\x5E-\x7E]+$/;

function field(formData: FormData, name: string): string {
  const value = formData.get(name);
  return typeof value === 'string' ? value : '';
}

export type Parsed<T> = { readonly ok: true; readonly value: T } | { readonly ok: false; readonly state: FormState };

function failure(fieldErrors: Record<string, string>, values: Record<string, string>): { ok: false; state: FormState } {
  return { ok: false, state: { status: 'error', fieldErrors, values } };
}

/**
 * The organization name of onboarding and settings: 1 to 120 characters after trimming, counted
 * in Unicode code points as the backend counts them (not UTF-16 units: an emoji is one).
 */
export function parseOrganizationName(formData: FormData): Parsed<string> {
  const raw = field(formData, 'name');
  const name = raw.trim();
  if (name === '') {
    return failure({ name: 'Enter an organization name.' }, { name: raw });
  }
  if (Array.from(name).length > 120) {
    return failure({ name: 'Use at most 120 characters.' }, { name: raw });
  }
  if (CONTROL.test(name)) {
    return failure({ name: 'Remove line breaks and other control characters from the name.' }, { name: raw });
  }
  return { ok: true, value: name };
}

const roleSchema = z.enum(ROLES);

/**
 * The invitation form: an address of 3 to 320 printable ASCII characters with one `@` and no
 * address-header character, and a role.
 */
export function parseInvitation(formData: FormData): Parsed<{ readonly email: string; readonly role: Role }> {
  const rawEmail = field(formData, 'email');
  const rawRole = field(formData, 'role');
  const email = rawEmail.trim();
  const errors: Record<string, string> = {};
  if (email.length < 3 || email.length > 320 || !EMAIL.test(email)) {
    errors['email'] = 'Enter an email address, like name@example.com.';
  }
  const role = roleSchema.safeParse(rawRole);
  if (!role.success) {
    errors['role'] = 'Choose a role.';
  }
  if (Object.keys(errors).length > 0 || !role.success) {
    return failure(errors, { email: rawEmail, role: rawRole });
  }
  return { ok: true, value: { email, role: role.data } };
}

/** A UUID field (a member's user ID, an invitation ID); never used before this check. */
export function parseId(formData: FormData, name: string): string | null {
  const value = field(formData, name);
  return UUID.test(value) ? value.toLowerCase() : null;
}

/** A role field: only the four roles of the API pass; the backend still applies the rank rule. */
export function parseRole(formData: FormData, name = 'role'): Role | null {
  const role = roleSchema.safeParse(field(formData, name));
  return role.success ? role.data : null;
}

/** The form that a console problem applies to; it picks the sentence of design section F.5. */
export type FormContext =
  | 'organization-create'
  | 'organization-rename'
  | 'organization-deactivate'
  | 'invitation-create'
  | 'invitation-revoke'
  | 'member-change'
  | 'member-remove'
  | 'member-leave'
  | 'project-create'
  | 'project-rename'
  | 'api-key-create'
  | 'api-key-revoke'
  | 'endpoint-create'
  | 'endpoint-update'
  | 'endpoint-state'
  | 'endpoint-rotate'
  | 'endpoint-delete'
  | 'subscription-add'
  | 'subscription-remove';

export const PERMISSION_DENIED = 'You do not have permission. Your role does not allow this action.';

const PROBLEM = 'urn:hookrelay:problem:';

function seconds(problem: BackendProblem, fallback: number): number {
  return problem.retryAfterSeconds ?? fallback;
}

/** The fields of a 400 the form shows next to its controls (the API's own sentences). */
function knownFieldErrors(problem: BackendProblem, fields: readonly string[]): Record<string, string> {
  const errors: Record<string, string> = {};
  for (const [name, message] of Object.entries(problem.errors ?? {})) {
    if (fields.includes(name)) {
      errors[name] = message;
    }
  }
  return errors;
}

const FORM_FIELDS: Readonly<Record<FormContext, readonly string[]>> = {
  'organization-create': ['name'],
  'organization-rename': ['name'],
  'organization-deactivate': [],
  'invitation-create': ['email', 'role'],
  'invitation-revoke': [],
  'member-change': ['role'],
  'member-remove': [],
  'member-leave': [],
  'project-create': ['name', 'environment'],
  'project-rename': ['name'],
  'api-key-create': ['name'],
  'api-key-revoke': [],
  'endpoint-create': ['url', 'description'],
  'endpoint-update': ['url', 'description'],
  'endpoint-state': [],
  'endpoint-rotate': [],
  'endpoint-delete': [],
  'subscription-add': ['eventType'],
  'subscription-remove': [],
};

/** The 503 of the signing service (docs/openapi.yaml `SigningUnavailable`), apart from a database 503. */
const SIGNING_UNAVAILABLE = 'Signing service is temporarily unavailable';

/** The field a 400 without a field map is about (design E.14: the backend's URL validation). */
const FALLBACK_FIELD: Partial<Record<FormContext, readonly [field: string, message: string]>> = {
  // The backend's address rule answers 400 with a fixed detail and no field map
  'invitation-create': ['email', 'Enter an email address, like name@example.com.'],
  'endpoint-create': ['url', `Enter an HTTPS URL that ${brand.productName} may call.`],
  'endpoint-update': ['url', `Enter an HTTPS URL that ${brand.productName} may call.`],
  'subscription-add': ['eventType', 'Use lower-case letters and digits separated by dots, for example order.created.'],
};

/**
 * A console problem as the form's error state. Never the problem's type URI, title or a stack;
 * the backend's `detail` only where section F.5 shows it (its fixed sentences, for example "Too
 * many pending invitations"). `requestId` goes into the unexpected-error sentence.
 */
export function problemState(
  problem: BackendProblem,
  context: FormContext,
  requestId: string,
  values: Readonly<Record<string, string>> = {},
): FormState {
  const state = (message: string, fieldErrors?: Record<string, string>): FormState => ({
    status: 'error',
    message,
    ...(fieldErrors === undefined ? {} : { fieldErrors }),
    values,
  });
  const type = problem.type;
  if (problem.status === 403) {
    return state(PERMISSION_DENIED);
  }
  if (problem.status === 429) {
    return state(`Too many requests. ${tryAgainIn(seconds(problem, 60))}`);
  }
  if (problem.status === 503) {
    return problem.detail === SIGNING_UNAVAILABLE
      ? state(`${brand.productName} cannot create signing secrets right now. ${tryAgainIn(seconds(problem, 5))}`)
      : state(`${brand.productName} is temporarily unavailable. ${tryAgainIn(seconds(problem, 5))}`);
  }
  if (problem.status === 413) {
    return state('This request is too large.');
  }
  if (problem.status === 404) {
    return state('This item no longer exists. Reload the page to see the current list.');
  }
  if (problem.status === 409) {
    if (type === `${PROBLEM}last-owner`) {
      return state('An organization must keep at least one owner. Make another member an owner first.');
    }
    if (type === `${PROBLEM}organization-limit-reached`) {
      const detail = (problem.detail ?? 'Organization limit reached').replace(/\.$/, '');
      return state(`You cannot create more organizations. ${detail}.`);
    }
    if (type === `${PROBLEM}already-member`) {
      const email = values['email']?.trim();
      return state(email ? `${email} is already a member.` : 'This person is already a member.');
    }
    if (type === `${PROBLEM}invitation-address-unavailable`) {
      return state('An invitation cannot be created for this address.');
    }
    if (type === `${PROBLEM}api-key-limit-reached`) {
      return state('This project has the most active API keys allowed. Revoke a key you no longer use, then try again.');
    }
    return state(problem.detail ?? 'This change conflicts with the current state. Reload the page and try again.');
  }
  if (problem.status === 400) {
    const fieldErrors = knownFieldErrors(problem, FORM_FIELDS[context]);
    const fallback = FALLBACK_FIELD[context];
    if (Object.keys(fieldErrors).length === 0 && fallback !== undefined) {
      fieldErrors[fallback[0]] = fallback[1];
    }
    if (Object.keys(fieldErrors).length === 0 && context === 'endpoint-state' && problem.detail !== null) {
      // A fixed sentence of the API: "Rotate the signing secret before enabling this endpoint".
      return state(`${problem.detail.replace(/\.$/, '')}.`);
    }
    return Object.keys(fieldErrors).length > 0
      ? state('Check the highlighted fields.', fieldErrors)
      : state('Check the highlighted fields.');
  }
  return unexpectedState(requestId, values);
}

/** The form state of an unexpected failure (5xx, timeout, an answer outside the contract). */
export function unexpectedState(requestId: string, values: Readonly<Record<string, string>> = {}): FormState {
  return {
    status: 'error',
    message: `Something went wrong. Try again. If it keeps happening, contact support with this request ID: ${requestId}.`,
    values,
  };
}
