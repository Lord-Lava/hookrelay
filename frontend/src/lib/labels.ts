/**
 * Status labels of docs/design/dashboard.md section D.7: the text is always present and the tone
 * (a status colour of tokens.css) only repeats it. Step F.4 needs the invitation status; later steps
 * add the delivery, attempt and endpoint statuses here. A value this table does not know (a newer
 * backend) is shown as it is, in the neutral tone. Pure; safe for client components.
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
