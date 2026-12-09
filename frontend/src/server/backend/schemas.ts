import 'server-only';

import { z } from 'zod';

import { CURSOR_PATTERN } from '#server/backend/client.ts';
import type { components } from '#server/backend/types.gen.ts';

/**
 * zod schemas of the console responses the dashboard reads (docs/FRONTEND_PLAN.md section 5.4:
 * every backend value is validated before use). Each schema is pinned to the type that
 * openapi-typescript generated from docs/openapi.yaml, so `npm run typecheck` fails when the
 * contract and the schema drift apart.
 */

export const memberRoleSchema = z.enum(['owner', 'admin', 'developer', 'viewer']);

export const consoleMembershipSchema = z.object({
  organizationId: z.uuid(),
  organizationName: z.string().max(120),
  role: memberRoleSchema,
});

/** `GET /v1/console/me` (step A.2 of docs/AUTH_PLAN.md, memberships from A.3). */
export const consoleMeSchema = z.object({
  id: z.uuid(),
  email: z.string().max(320).nullable(),
  emailVerified: z.boolean(),
  displayName: z.string().max(120).nullable(),
  memberships: z.array(consoleMembershipSchema).max(100),
});

export type ConsoleMe = z.infer<typeof consoleMeSchema>;

const instant = z.iso.datetime({ offset: true });
const nextCursor = z.string().regex(CURSOR_PATTERN).nullable();

/** An organization as one of its members sees it, with the caller's role (step A.3). */
export const organizationSchema = z.object({
  id: z.uuid(),
  name: z.string().min(1).max(120),
  role: memberRoleSchema,
  createdAt: instant,
});

/** `GET /v1/console/organizations`: a bounded list of at most 100 (the membership limit). */
export const organizationListSchema = z.object({
  organizations: z.array(organizationSchema).max(100),
});

export const memberSchema = z.object({
  userId: z.uuid(),
  email: z.string().max(320).nullable(),
  displayName: z.string().max(120).nullable(),
  role: memberRoleSchema,
  joinedAt: instant,
});

/** `GET …/members`: a keyset page (at most the requested limit, at most 100). */
export const memberListSchema = z.object({
  members: z.array(memberSchema).max(100),
  nextCursor,
});

export const invitationCreatorSchema = z.object({
  userId: z.uuid().nullable(),
  email: z.string().max(320).nullable(),
});

/** An open invitation (step A.4); it never carries the token. */
export const invitationSchema = z.object({
  id: z.uuid(),
  email: z.string().min(3).max(320),
  role: memberRoleSchema,
  status: z.enum(['PENDING', 'EXPIRED']),
  createdAt: instant,
  expiresAt: instant,
  createdBy: invitationCreatorSchema,
});

export const invitationListSchema = z.object({
  invitations: z.array(invitationSchema).max(100),
  nextCursor,
});

/** The 201 of invitation creation: the only response that ever holds the accept link. */
export const createdInvitationSchema = z.object({
  invitation: invitationSchema,
  acceptUrl: z.string().max(2048),
});

export const invitationAcceptedSchema = z.object({
  organizationId: z.uuid(),
  organizationName: z.string().min(1).max(120),
  role: memberRoleSchema,
});

type Exact<A, B> = [A] extends [B] ? ([B] extends [A] ? true : false) : false;

/** Compile-time checks against the generated contract types. */
export const contractChecks: readonly [
  Exact<ConsoleMe, components['schemas']['ConsoleMe']>,
  Exact<z.infer<typeof consoleMembershipSchema>, components['schemas']['ConsoleMembership']>,
  Exact<z.infer<typeof organizationSchema>, components['schemas']['Organization']>,
  Exact<z.infer<typeof organizationListSchema>, components['schemas']['OrganizationList']>,
  Exact<z.infer<typeof memberSchema>, components['schemas']['Member']>,
  Exact<z.infer<typeof memberListSchema>, components['schemas']['MemberList']>,
  Exact<z.infer<typeof invitationSchema>, components['schemas']['Invitation']>,
  Exact<z.infer<typeof invitationListSchema>, components['schemas']['InvitationList']>,
  Exact<z.infer<typeof createdInvitationSchema>, components['schemas']['CreatedInvitation']>,
  Exact<z.infer<typeof invitationAcceptedSchema>, components['schemas']['InvitationAccepted']>,
] = [true, true, true, true, true, true, true, true, true, true];
