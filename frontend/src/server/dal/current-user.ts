import 'server-only';

import type { ConsoleMe } from '#server/backend/schemas.ts';

/** What a page may know about the signed-in user: display data only, never a token or an ID token claim. */
export interface CurrentUser {
  readonly id: string;
  readonly email: string | null;
  readonly emailVerified: boolean;
  readonly displayName: string | null;
  readonly memberships: readonly {
    readonly organizationId: string;
    readonly organizationName: string;
    readonly role: ConsoleMe['memberships'][number]['role'];
  }[];
}

/** Builds the DTO field by field (docs/FRONTEND_PLAN.md section 5.4), so nothing else can ride along. */
export function toCurrentUser(me: ConsoleMe): CurrentUser {
  return {
    id: me.id,
    email: me.email,
    emailVerified: me.emailVerified,
    displayName: me.displayName,
    memberships: me.memberships.map((membership) => ({
      organizationId: membership.organizationId,
      organizationName: membership.organizationName,
      role: membership.role,
    })),
  };
}
