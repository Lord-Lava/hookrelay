/**
 * Status labels of docs/design/dashboard.md section D.7: the text is always present and the tone
 * (a status colour of tokens.css) only repeats it. Step F.4 needs the invitation status, F.5 the
 * environment and the API key status; later steps add the delivery, attempt and endpoint statuses
 * here. A value this table does not know (a newer backend) is shown as it is, in the neutral tone.
 * Pure; safe for client components.
 */

export type StatusTone = 'success' | 'warning' | 'danger' | 'info' | 'neutral';

export interface StatusLabel {
  readonly label: string;
  readonly tone: StatusTone;
}

const INVITATION_STATUS: Readonly<Record<string, StatusLabel>> = {
  PENDING: { label: 'Pending', tone: 'neutral' },
  EXPIRED: { label: 'Expired', tone: 'warning' },
};

export function invitationStatusLabel(status: string): StatusLabel {
  return Object.hasOwn(INVITATION_STATUS, status)
    ? (INVITATION_STATUS[status] as StatusLabel)
    : { label: status, tone: 'neutral' };
}

const ENVIRONMENT: Readonly<Record<string, StatusLabel>> = {
  development: { label: 'Development', tone: 'neutral' },
  staging: { label: 'Staging', tone: 'neutral' },
  production: { label: 'Production', tone: 'neutral' },
};

/** A project's environment: a neutral badge, the environment has no colour meaning (section D.7). */
export function environmentLabel(environment: string): StatusLabel {
  return Object.hasOwn(ENVIRONMENT, environment)
    ? (ENVIRONMENT[environment] as StatusLabel)
    : { label: environment, tone: 'neutral' };
}

/** An API key is Active until it is revoked (`ApiKey.revokedAt`, section D.7). */
export function apiKeyStatusLabel(revoked: boolean): StatusLabel {
  return revoked ? { label: 'Revoked', tone: 'neutral' } : { label: 'Active', tone: 'success' };
}
