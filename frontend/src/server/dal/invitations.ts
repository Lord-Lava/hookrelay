import 'server-only';

import { isInvitationToken } from '#lib/invitation-token.ts';
import type { Role } from '#lib/roles.ts';
import { consolePath, withKeysetPage } from '#server/backend/client.ts';
import type { BackendResult, KeysetPage } from '#server/backend/client.ts';
import { BackendError } from '#server/backend/problems.ts';
import {
  createdInvitationSchema,
  invitationAcceptedSchema,
  invitationListSchema,
} from '#server/backend/schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * Invitations (docs/AUTH_PLAN.md A.4): the open invitations of an organization as a keyset list,
 * creation (the only answer that holds the accept link, shown once), revocation and acceptance.
 * The token is never logged and never part of a URL the BFF requests.
 */

export interface InvitationView {
  readonly id: string;
  readonly email: string;
  readonly role: Role;
  readonly status: 'PENDING' | 'EXPIRED';
  readonly createdAt: string;
  readonly expiresAt: string;
  /** The inviter's email; null for an inviter whose account deletion is pending or done. */
  readonly createdByEmail: string | null;
}

export interface InvitationPage {
  readonly invitations: readonly InvitationView[];
  readonly nextCursor: string | null;
}

export interface CreatedInvitationView {
  readonly invitation: InvitationView;
  /** `<dashboard origin>/invitations/accept#token=hri_…`, checked against the configured origin. */
  readonly acceptUrl: string;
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
  };
}

/**
 * The accept link must be the dashboard's own accept page with a well-formed token in the
 * fragment; any other value is a broken contract (the backend's dashboard-base-url equals the
 * dashboard origin, scripts/verify-compose-prod.py), never a link to show.
 */
export function isAcceptUrl(value: string, dashboardOrigin: string): boolean {
  const prefix = `${dashboardOrigin}/invitations/accept#token=`;
  return value.startsWith(prefix) && isInvitationToken(value.slice(prefix.length));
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

/** `POST …/invitations`: a new invitation; an open one to the same address is replaced. */
export async function createInvitation(
  call: ConsoleCaller,
  organizationId: string,
  request: { readonly email: string; readonly role: Role },
  dashboardOrigin: string,
): Promise<BackendResult<CreatedInvitationView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/organizations/${organizationId}/invitations`,
    body: { email: request.email, role: request.role },
    schema: createdInvitationSchema,
  });
  if (result.ok && !isAcceptUrl(result.value.acceptUrl, dashboardOrigin)) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, (created) => ({ invitation: toView(created.invitation), acceptUrl: created.acceptUrl }));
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
