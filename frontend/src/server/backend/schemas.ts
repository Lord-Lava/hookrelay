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

/**
 * The state of an invitation's newest invitation email (docs/EMAIL_PLAN.md section 10.1). SENT is
 * the email provider's acceptance, not proof of delivery to the inbox.
 */
export const invitationDeliverySchema = z.object({
  status: z.enum(['QUEUED', 'SENT', 'FAILED', 'NOT_SENT']),
  updatedAt: instant.nullable(),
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
  delivery: invitationDeliverySchema,
});

export const invitationListSchema = z.object({
  invitations: z.array(invitationSchema).max(100),
  nextCursor,
});

/** The 201 of invitation creation; the accept link goes to the invited address by email only (E3). */
export const createdInvitationSchema = z.object({
  invitation: invitationSchema,
});

export const invitationAcceptedSchema = z.object({
  organizationId: z.uuid(),
  organizationName: z.string().min(1).max(120),
  role: memberRoleSchema,
});

/**
 * A display name of 1 to `max` characters as the console counts them: Unicode code points (the
 * backend's `codePointCount`, and JSON Schema's `maxLength`), not UTF-16 units, so a name of
 * emoji or other astral characters that the backend accepted is never refused here.
 */
function displayName(max: number) {
  return z
    .string()
    .min(1)
    .max(max * 2)
    .refine((value) => Array.from(value).length <= max);
}

export const environmentSchema = z.enum(['development', 'staging', 'production']);

/** A project of an organization (step A.5); the environment never changes. */
export const projectSchema = z.object({
  id: z.uuid(),
  organizationId: z.uuid(),
  name: displayName(120),
  environment: environmentSchema,
  createdAt: instant,
});

/** `GET …/projects`: bounded by `hookrelay.console.projects.max-per-organization` (not paged). */
export const projectListSchema = z.object({
  projects: z.array(projectSchema).max(1000),
});

export const apiKeyUserSchema = z.object({
  userId: z.uuid(),
  email: z.string().max(320).nullable(),
});

/** The public part of a key between `hr_live_` and the next underscore (docs/openapi.yaml `ApiKey.keyPrefix`). */
export const API_KEY_PREFIX_PATTERN = /^[A-Za-z0-9]{4,16}$/;

/** A key created through the console: `hr_live_<12 letters or digits>_<43 base64url characters>`. */
export const API_KEY_SECRET_PATTERN = /^hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}$/;

/** An API key's metadata (step A.5): never the secret or its hash. */
export const apiKeySchema = z.object({
  id: z.uuid(),
  name: displayName(80),
  keyPrefix: z.string().regex(API_KEY_PREFIX_PATTERN),
  createdAt: instant,
  createdBy: apiKeyUserSchema.nullable(),
  lastUsedAt: instant.nullable(),
  revokedAt: instant.nullable(),
  revokedBy: apiKeyUserSchema.nullable(),
});

/** `GET …/api-keys`: a keyset page, newest first. */
export const apiKeyListSchema = z.object({
  apiKeys: z.array(apiKeySchema).max(100),
  nextCursor,
});

/** The 201 of key creation: the only response that ever holds the secret. */
export const createdApiKeySchema = z.object({
  apiKey: apiKeySchema,
  secret: z.string().regex(API_KEY_SECRET_PATTERN),
});

/** The 202 of `DELETE /v1/console/me` (step A.7): the Keycloak user is deleted later by the job. */
export const accountDeletionPendingSchema = z.object({
  status: z.literal('DELETION_PENDING'),
});

/** The 200 of `POST …/deactivate` (step A.7): what the deactivation revoked. */
export const organizationDeactivationSchema = z.object({
  deactivatedAt: instant,
  revokedApiKeys: z.int().min(0),
  revokedInvitations: z.int().min(0),
});

export const auditActorSchema = z.object({
  type: z.enum(['USER', 'OPERATOR', 'SYSTEM']),
  userId: z.uuid().nullable(),
  email: z.string().max(320).nullable(),
});

/**
 * `AuditEvent.details`: the API's allowlisted pairs (at most 2,048 bytes there). Bounded again
 * here, because the page renders them: at most 16 pairs of a short code-like name and a value of
 * at most 200 characters; anything else is an answer outside the contract.
 */
const auditDetailsSchema = z
  .record(z.string().regex(/^[A-Za-z][A-Za-z0-9_]{0,47}$/), z.string().max(200))
  .refine((details) => Object.keys(details).length <= 16);

/** One row of the organization's audit log (step A.3; docs/openapi.yaml `AuditEvent`). */
export const auditEventSchema = z.object({
  id: z.uuid(),
  action: z.string().min(1).max(48),
  targetType: z.string().min(1).max(24),
  targetId: z.uuid().nullable(),
  projectId: z.uuid().nullable(),
  actor: auditActorSchema,
  details: auditDetailsSchema,
  requestId: z.string().max(64).nullable(),
  createdAt: instant,
});

/** `GET …/audit-events`: a keyset page, newest first. */
export const auditEventListSchema = z.object({
  events: z.array(auditEventSchema).max(100),
  nextCursor,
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
  Exact<z.infer<typeof invitationDeliverySchema>, components['schemas']['InvitationDelivery']>,
  Exact<z.infer<typeof invitationSchema>, components['schemas']['Invitation']>,
  Exact<z.infer<typeof invitationListSchema>, components['schemas']['InvitationList']>,
  Exact<z.infer<typeof createdInvitationSchema>, components['schemas']['CreatedInvitation']>,
  Exact<z.infer<typeof invitationAcceptedSchema>, components['schemas']['InvitationAccepted']>,
  Exact<z.infer<typeof environmentSchema>, components['schemas']['Environment']>,
  Exact<z.infer<typeof projectSchema>, components['schemas']['Project']>,
  Exact<z.infer<typeof projectListSchema>, components['schemas']['ProjectList']>,
  Exact<z.infer<typeof apiKeyUserSchema>, components['schemas']['ApiKeyUser']>,
  Exact<z.infer<typeof apiKeySchema>, components['schemas']['ApiKey']>,
  Exact<z.infer<typeof apiKeyListSchema>, components['schemas']['ApiKeyList']>,
  Exact<z.infer<typeof createdApiKeySchema>, components['schemas']['CreatedApiKey']>,
  Exact<z.infer<typeof accountDeletionPendingSchema>, components['schemas']['AccountDeletionPending']>,
  Exact<z.infer<typeof organizationDeactivationSchema>, components['schemas']['OrganizationDeactivation']>,
  Exact<z.infer<typeof auditActorSchema>, components['schemas']['AuditActor']>,
  Exact<z.infer<typeof auditEventSchema>, components['schemas']['AuditEvent']>,
  Exact<z.infer<typeof auditEventListSchema>, components['schemas']['AuditEventList']>,
] = [true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true];
