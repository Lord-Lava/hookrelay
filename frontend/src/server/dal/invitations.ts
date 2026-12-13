import 'server-only';

import { isInvitationToken } from '#lib/invitation-token.ts';
import type { Role } from '#lib/roles.ts';
import { consolePath, withKeysetPage } from '#server/backend/client.ts';
import type { BackendResult, KeysetPage } from '#server/backend/client.ts';
import {
  createdInvitationSchema,
  invitationAcceptedSchema,
  invitationListSchema,
} from '#server/backend/schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * Invitations (docs/AUTH_PLAN.md A.4): the open invitations of an organization as a keyset list
 * with the state of each one's email, creation (HookRelay emails the accept link to the invited
 * address; no response holds it, docs/EMAIL_PLAN.md E3), revocation and acceptance. The token is
 * never logged and never part of a URL the BFF requests.
 */

/** The state of an invitation's newest invitation email (docs/EMAIL_PLAN.md section 10.1). */
export type InvitationDeliveryStatus = 'QUEUED' | 'SENT' | 'FAILED' | 'NOT_SENT';

export interface InvitationView {
  readonly id: string;
  readonly email: string;
  readonly role: Role;
  readonly status: 'PENDING' | 'EXPIRED';
  readonly createdAt: string;
  readonly expiresAt: string;
  /** The inviter's email; null for an inviter whose account deletion is pending or done. */
  readonly createdByEmail: string | null;
  /** The invitation email's state; SENT means the provider accepted it, not that it arrived. */
  readonly delivery: InvitationDeliveryStatus;
}

export interface InvitationPage {
  readonly invitations: readonly InvitationView[];
  readonly nextCursor: string | null;
}

export interface CreatedInvitationView {
  readonly invitation: InvitationView;
}

export interface AcceptedInvitationView {
  readonly organizationId: string;
  readonly organizationName: string;
  readonly role: Role;
}

/** The invitations page of docs/FRONTEND_PLAN.md section 6 sends `limit=50`. */
export const INVITATION_PAGE_LIMIT = 50;

interface InvitationRecord {
  readonly id: string;
  readonly email: string;
  readonly role: Role;
  readonly status: 'PENDING' | 'EXPIRED';
  readonly createdAt: string;
  readonly expiresAt: string;
  readonly createdBy: { readonly email: string | null };
  readonly delivery: { readonly status: InvitationDeliveryStatus };
}

function toView(invitation: InvitationRecord): InvitationView {
  return {
    id: invitation.id,
    email: invitation.email,
    role: invitation.role,
    status: invitation.status,
    createdAt: invitation.createdAt,
    expiresAt: invitation.expiresAt,
    createdByEmail: invitation.createdBy.email,
    delivery: invitation.delivery.status,
  };
}

/** `GET …/invitations?limit&cursor`: open invitations (pending and expired-unrevoked), newest first. */
export async function listInvitations(
  call: ConsoleCaller,
  organizationId: string,
  page: KeysetPage,
): Promise<BackendResult<InvitationPage>> {
  const result = await call({
    method: 'GET',
    path: withKeysetPage(consolePath`/v1/console/organizations/${organizationId}/invitations`, page),
    schema: invitationListSchema,
  });
  return mapResult(result, (list) => ({ invitations: list.invitations.map(toView), nextCursor: list.nextCursor }));
}

/**
 * `POST …/invitations`: a new invitation, whose email HookRelay sends to the address; an open one
 * to the same address is replaced (its link stops working), which is also how the page resends.
 */
export async function createInvitation(
  call: ConsoleCaller,
  organizationId: string,
  request: { readonly email: string; readonly role: Role },
): Promise<BackendResult<CreatedInvitationView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/organizations/${organizationId}/invitations`,
    body: { email: request.email, role: request.role },
    schema: createdInvitationSchema,
  });
  return mapResult(result, (created) => ({ invitation: toView(created.invitation) }));
}

/** `DELETE …/invitations/{id}`: the link stops working at once. */
export function revokeInvitation(
  call: ConsoleCaller,
  organizationId: string,
  invitationId: string,
): Promise<BackendResult<undefined>> {
  return call<undefined>({
    method: 'DELETE',
    path: consolePath`/v1/console/organizations/${organizationId}/invitations/${invitationId}`,
    schema: null,
  });
}

/** `POST /v1/console/invitations/accept` with the token in the body (never in a URL). */
export async function acceptInvitation(call: ConsoleCaller, token: string): Promise<BackendResult<AcceptedInvitationView>> {
  if (!isInvitationToken(token)) {
    throw new TypeError('acceptInvitation: not an invitation token');
  }
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/invitations/accept`,
    body: { token },
    schema: invitationAcceptedSchema,
  });
  return mapResult(result, (accepted) => ({
    organizationId: accepted.organizationId,
    organizationName: accepted.organizationName,
    role: accepted.role,
  }));
}
