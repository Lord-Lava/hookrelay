// Type-only (the generated contract types): erased from every bundle, so no code of src/server
// reaches a client component that imports this module.
import type { components } from '#server/backend/types.gen.ts';
import { brand } from '#lib/brand.ts';

/**
 * Status labels of docs/design/dashboard.md section D.7: the text is always present, and the tone
 * (a status colour of tokens.css) and the glyph (a shape) repeat it, so a state is never told by
 * colour alone (decision #71; the shared glyph set of the marketing design system, 3.6). Step F.4 needs the invitation status, F.5 the
 * environment and the API key status, F.6 the delivery, cycle, attempt and endpoint states and the
 * error-code legend of section F.6. A value this table does not know (a newer backend) is shown as
 * it is, in the neutral tone with the hollow ring. Pure; safe for client components.
 */

export type StatusTone = 'success' | 'warning' | 'danger' | 'info' | 'neutral';

/**
 * The glyph's shape (section D.7): `check` a ring with a check (done, active), `clock` a ring with
 * clock hands (waiting for a later try, expired, disabled), `cross` a square with a cross (failed for
 * good), `ring` a hollow ring (not started, open, or a value this table does not know), `half` a
 * ring split in half (in progress), `bar` a ring with a bar (stopped: cancelled, aborted, revoked),
 * `question` a ring with a question mark (result unknown), `none` for a badge that names no state
 * (an environment).
 */
export type StatusGlyph = 'check' | 'clock' | 'cross' | 'ring' | 'half' | 'bar' | 'question' | 'none';

export interface StatusLabel {
  readonly label: string;
  readonly tone: StatusTone;
  readonly glyph: StatusGlyph;
}

const INVITATION_STATUS: Readonly<Record<string, StatusLabel>> = {
  PENDING: { label: 'Pending', tone: 'neutral', glyph: 'ring' },
  EXPIRED: { label: 'Expired', tone: 'warning', glyph: 'clock' },
};

export function invitationStatusLabel(status: string): StatusLabel {
  return Object.hasOwn(INVITATION_STATUS, status)
    ? (INVITATION_STATUS[status] as StatusLabel)
    : { label: status, tone: 'neutral', glyph: 'ring' };
}

/**
 * `InvitationDelivery.status` of docs/openapi.yaml, the state of an invitation's newest invitation
 * email (docs/EMAIL_PLAN.md section 10.1), as `npm run gen:api` generates it.
 */
export type InvitationDeliveryStatus = components['schemas']['InvitationDelivery']['status'];

/** One label per status of the contract: a new status fails `npm run typecheck` until it has one. */
const INVITATION_DELIVERY: Readonly<Record<InvitationDeliveryStatus, StatusLabel>> = {
  QUEUED: { label: 'Queued', tone: 'info', glyph: 'clock' },
  SENT: { label: 'Sent', tone: 'success', glyph: 'check' },
  FAILED: { label: 'Failed', tone: 'danger', glyph: 'cross' },
  NOT_SENT: { label: 'Not sent', tone: 'neutral', glyph: 'ring' },
};

/**
 * The state of an invitation's email (docs/EMAIL_PLAN.md section 10.2). "Sent" means the email
 * provider accepted the message; delivery to the inbox is not confirmed.
 */
export function invitationDeliveryLabel(status: string): StatusLabel {
  return known(INVITATION_DELIVERY, status);
}

const ENVIRONMENT: Readonly<Record<string, StatusLabel>> = {
  development: { label: 'Development', tone: 'neutral', glyph: 'none' },
  staging: { label: 'Staging', tone: 'neutral', glyph: 'none' },
  production: { label: 'Production', tone: 'neutral', glyph: 'none' },
};

/** A project's environment: a neutral badge, the environment has no colour meaning (section D.7). */
export function environmentLabel(environment: string): StatusLabel {
  return Object.hasOwn(ENVIRONMENT, environment)
    ? (ENVIRONMENT[environment] as StatusLabel)
    : { label: environment, tone: 'neutral', glyph: 'none' };
}

/** An API key is Active until it is revoked (`ApiKey.revokedAt`, section D.7). */
export function apiKeyStatusLabel(revoked: boolean): StatusLabel {
  return revoked ? { label: 'Revoked', tone: 'neutral', glyph: 'bar' } : { label: 'Active', tone: 'success', glyph: 'check' };
}

const DELIVERY_STATUS: Readonly<Record<string, StatusLabel>> = {
  PENDING: { label: 'Pending', tone: 'neutral', glyph: 'ring' },
  IN_PROGRESS: { label: 'In progress', tone: 'neutral', glyph: 'half' },
  RETRY_SCHEDULED: { label: 'Retry scheduled', tone: 'warning', glyph: 'clock' },
  DELIVERED: { label: 'Delivered', tone: 'success', glyph: 'check' },
  DEAD_LETTERED: { label: 'Dead-lettered', tone: 'danger', glyph: 'cross' },
  CANCELLED: { label: 'Cancelled', tone: 'neutral', glyph: 'bar' },
};

function known(table: Readonly<Record<string, StatusLabel>>, value: string): StatusLabel {
  return Object.hasOwn(table, value) ? (table[value] as StatusLabel) : { label: value, tone: 'neutral', glyph: 'ring' };
}

/** `Delivery.status`, and a cycle's `terminalStatus` (step F.6, section D.7). */
export function deliveryStatusLabel(status: string): StatusLabel {
  return known(DELIVERY_STATUS, status);
}

/** `DeliveryCycle.terminalStatus`: absent while the cycle is open. */
export function cycleResultLabel(terminalStatus: string | null): StatusLabel {
  return terminalStatus === null ? { label: 'Open', tone: 'neutral', glyph: 'ring' } : known(DELIVERY_STATUS, terminalStatus);
}

/** `WebhookEndpoint.enabled` (section D.7). */
export function endpointStateLabel(enabled: boolean): StatusLabel {
  return enabled ? { label: 'Enabled', tone: 'success', glyph: 'check' } : { label: 'Disabled', tone: 'warning', glyph: 'clock' };
}

const ATTEMPT_OUTCOME: Readonly<Record<string, StatusLabel>> = {
  STARTED: { label: 'Started', tone: 'neutral', glyph: 'ring' },
  SUCCEEDED: { label: 'Succeeded', tone: 'success', glyph: 'check' },
  RETRYABLE_FAILURE: { label: 'Failed, will retry', tone: 'warning', glyph: 'clock' },
  PERMANENT_FAILURE: { label: 'Failed permanently', tone: 'danger', glyph: 'cross' },
  UNKNOWN: { label: 'Result unknown', tone: 'warning', glyph: 'question' },
  ABORTED: { label: 'Aborted', tone: 'neutral', glyph: 'bar' },
};

/** `DeliveryAttempt.outcome` (section D.7). */
export function attemptOutcomeLabel(outcome: string): StatusLabel {
  return known(ATTEMPT_OUTCOME, outcome);
}

const DNS = 'The host name could not be resolved (retried).';
const INTERNAL_RETRY = `${brand.productName} retried internally before the attempt could finish or start.`;
const NOT_PREPARED = `${brand.productName} could not prepare the request (retried after about 60 seconds).`;

/**
 * The error-code legend of design section F.6: the codes of the backend (`DeliveryErrorCodes`,
 * `TransportException`), which docs/openapi.yaml lists as free strings until the contract change of
 * decision Q-D7 documents them.
 */
const ERROR_CODES: Readonly<Record<string, string>> = {
  HTTP_3XX: 'The receiver answered with a redirect; redirects are not followed (permanent).',
  HTTP_4XX: 'The receiver answered 4XX (permanent).',
  HTTP_408: 'The receiver answered 408 Request Timeout (retried).',
  HTTP_429: 'The receiver answered 429 Too Many Requests (retried, honouring Retry-After).',
  HTTP_5XX: 'The receiver answered 5XX (retried).',
  TIMEOUT: 'Connecting, the TLS handshake or reading the response timed out (retried).',
  // This code and RESPONSE_READ_FAILED can be on a delivered delivery: past the status line, the outcome follows the status.
  TOTAL_DEADLINE_EXCEEDED: 'The attempt ran past its total time limit (retried); when the limit passed while the response body was being read, the outcome follows the status.',
  RESPONSE_READ_FAILED: "The receiver's status arrived but its response body could not be read (the outcome follows the status).",
  TLS_FAILURE: "The receiver's certificate or TLS handshake was rejected (permanent).",
  DNS_FAILURE: DNS,
  DNS_TIMEOUT: DNS,
  DNS_INTERRUPTED: DNS,
  DNS_CAPACITY_UNAVAILABLE: DNS,
  TRANSPORT_FAILURE: 'The connection was refused, reset or returned no valid response (retried).',
  SSRF_REJECTED: `The URL or its address is not allowed by ${brand.productName}'s outbound policy (permanent).`,
  RETRY_EXHAUSTED: 'Every attempt of the cycle failed.',
  RETRY_HORIZON_EXPIRED: 'No retry fitted before the cycle deadline.',
  ENDPOINT_DISABLED_HORIZON_EXPIRED: 'The cycle deadline passed while the endpoint was disabled.',
  ENDPOINT_DELETED: 'The endpoint was deleted.',
  LEASE_EXPIRED: INTERNAL_RETRY,
  LEASE_BUDGET_EXHAUSTED: INTERNAL_RETRY,
  WORKER_SATURATED: INTERNAL_RETRY,
  SIGNING_UNAVAILABLE: NOT_PREPARED,
  FANOUT_BODY_MISSING: `${brand.productName} could not prepare the request because the delivery's stored body is missing (permanent).`,
  PREFLIGHT_FAILED: NOT_PREPARED,
};

export interface ErrorCodeLegend {
  /** The code as the backend wrote it, shown in mono text. */
  readonly code: string;
  readonly meaning: string;
  readonly recognised: boolean;
}

/** An attempt's `errorCode` or a delivery's `lastErrorCode` with its sentence; an unknown code stays raw. */
export function errorCodeLegend(code: string): ErrorCodeLegend {
  return Object.hasOwn(ERROR_CODES, code)
    ? { code, meaning: ERROR_CODES[code] as string, recognised: true }
    : { code, meaning: 'Unrecognised code', recognised: false };
}

/** The audit log's action labels of docs/design/dashboard.md section F.7 (step F.7). */
const AUDIT_ACTIONS: Readonly<Record<string, string>> = {
  ORGANIZATION_CREATED: 'Created the organization',
  ORGANIZATION_RENAMED: 'Renamed the organization',
  ORGANIZATION_DEACTIVATED: 'Deactivated the organization',
  MEMBERSHIP_ADDED: 'Added a member',
  MEMBERSHIP_ROLE_CHANGED: "Changed a member's role",
  MEMBERSHIP_REMOVED: 'Removed a member',
  MEMBERSHIP_LEFT: 'Left the organization',
  USER_DELETED: 'Deleted their account',
  INVITATION_CREATED: 'Invited someone',
  INVITATION_REVOKED: 'Revoked an invitation',
  INVITATION_ACCEPTED: 'Accepted an invitation',
  PROJECT_CREATED: 'Created a project',
  PROJECT_RENAMED: 'Renamed a project',
  API_KEY_CREATED: 'Created an API key',
  API_KEY_REVOKED: 'Revoked an API key',
  ENDPOINT_CREATED: 'Created an endpoint',
  ENDPOINT_UPDATED: 'Changed an endpoint',
  ENDPOINT_ENABLED: 'Enabled an endpoint',
  ENDPOINT_DISABLED: 'Disabled an endpoint',
  ENDPOINT_DELETED: 'Deleted an endpoint',
  ENDPOINT_SECRET_ROTATED: 'Rotated a signing secret',
  SUBSCRIPTION_ADDED: 'Subscribed an endpoint',
  SUBSCRIPTION_REMOVED: 'Unsubscribed an endpoint',
  DELIVERY_REPLAYED: 'Replayed a delivery',
};

export interface AuditActionLabel {
  readonly label: string;
  /** False for a code this table does not know (a newer backend): the page shows it raw, in mono. */
  readonly recognised: boolean;
}

/** An audit row's `action`; any other code is shown raw (section F.7). */
export function auditActionLabel(action: string): AuditActionLabel {
  return Object.hasOwn(AUDIT_ACTIONS, action) ? { label: AUDIT_ACTIONS[action] as string, recognised: true } : { label: action, recognised: false };
}

/**
 * An audit row's actor (docs/FRONTEND_PLAN.md F.7 H, design E.19): a user's email, "Deleted user"
 * for a user without one (account deletion pending or done), the product name for the system and
 * "Operator" for the operator.
 */
export function auditActorLabel(actor: { readonly type: string; readonly email: string | null }): string {
  if (actor.type === 'SYSTEM') {
    return brand.productName;
  }
  if (actor.type === 'OPERATOR') {
    return 'Operator';
  }
  return actor.email ?? 'Deleted user';
}

const AUDIT_TARGETS: Readonly<Record<string, string>> = {
  ORGANIZATION: 'Organization',
  MEMBERSHIP: 'Member',
  USER: 'User',
  INVITATION: 'Invitation',
  PROJECT: 'Project',
  API_KEY: 'API key',
  ENDPOINT: 'Endpoint',
  DELIVERY: 'Delivery',
};

/** An audit row's `targetType` as a noun ("Member 5d1c…"); an unknown type stays raw. */
export function auditTargetLabel(targetType: string): string {
  return Object.hasOwn(AUDIT_TARGETS, targetType) ? (AUDIT_TARGETS[targetType] as string) : targetType;
}

/** An audit row's `details` as "key value" text pairs (design E.19: "from admin to developer"). */
export function auditDetailsText(details: readonly (readonly [name: string, value: string])[]): string {
  return details.map(([name, value]) => `${name} ${value}`).join(' ');
}
