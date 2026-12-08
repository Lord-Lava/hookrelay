import 'server-only';

import { z } from 'zod';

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

type Exact<A, B> = [A] extends [B] ? ([B] extends [A] ? true : false) : false;

/** Compile-time checks against the generated contract types. */
export const contractChecks: readonly [
  Exact<ConsoleMe, components['schemas']['ConsoleMe']>,
  Exact<z.infer<typeof consoleMembershipSchema>, components['schemas']['ConsoleMembership']>,
] = [true, true];
