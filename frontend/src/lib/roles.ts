/**
 * Membership roles as the pages show them (docs/AUTH_PLAN.md section 6.2, docs/design/dashboard.md
 * section F.3). Pure and safe for client components: labels, the rank order and the sentences of
 * the "Change role" dialog. The permission matrix itself lives in src/server/permissions.ts, which
 * test/permissions.test.ts compares with these sentences.
 */

export const ROLES = ['owner', 'admin', 'developer', 'viewer'] as const;

export type Role = (typeof ROLES)[number];

export const ROLE_LABELS: Readonly<Record<Role, string>> = {
  owner: 'Owner',
  admin: 'Admin',
  developer: 'Developer',
  viewer: 'Viewer',
};

const RANKS: Readonly<Record<Role, number>> = { owner: 4, admin: 3, developer: 2, viewer: 1 };

/** `Role.rank()` of the backend: owner 4, admin 3, developer 2, viewer 1. */
export function roleRank(role: Role): number {
  return RANKS[role];
}

export function isRole(value: unknown): value is Role {
  return typeof value === 'string' && (ROLES as readonly string[]).includes(value);
}

/** One thing a member can no longer do after a lower role (a permission, or the owner's rank rule). */
export interface CapabilityLoss {
  /** The permission of docs/AUTH_PLAN.md section 6.1, or RANK_* for the owner-only rank rule. */
  readonly permission: string;
  readonly text: string;
  /** Only shown once the step that builds the feature has shipped (billing is step F.8). */
  readonly shownFrom?: 'F.8';
}

/** What each role loses when it moves one rank down (design section F.3's table). */
const ONE_STEP_LOSSES: Readonly<Record<Exclude<Role, 'viewer'>, readonly CapabilityLoss[]>> = {
  owner: [
    { permission: 'ORG_DEACTIVATE', text: 'deactivate the organization' },
    { permission: 'RANK_MANAGE_OWNERS_AND_ADMINS', text: 'change or remove owners and admins' },
    { permission: 'RANK_INVITE_OWNERS_AND_ADMINS', text: 'invite owners and admins' },
    { permission: 'BILLING_MANAGE', text: 'manage billing', shownFrom: 'F.8' },
  ],
  admin: [
    { permission: 'ORG_UPDATE', text: 'rename the organization' },
    { permission: 'MEMBER_MANAGE', text: 'manage members' },
    { permission: 'INVITATION_MANAGE', text: 'manage invitations' },
    { permission: 'AUDIT_READ', text: 'read the audit log' },
    { permission: 'PROJECT_MANAGE', text: 'create and rename projects' },
    { permission: 'BILLING_READ', text: 'read billing', shownFrom: 'F.8' },
  ],
  developer: [
    { permission: 'API_KEY_MANAGE', text: 'create and revoke API keys' },
    { permission: 'ENDPOINT_WRITE', text: 'change endpoints and subscriptions' },
    { permission: 'DELIVERY_REPLAY', text: 'replay deliveries' },
  ],
};

/** Every capability lost from `from` down to `to`: the union of the one-step rows it spans. */
export function capabilityLosses(from: Role, to: Role): readonly CapabilityLoss[] {
  const losses: CapabilityLoss[] = [];
  for (const role of ROLES) {
    if (role !== 'viewer' && roleRank(role) <= roleRank(from) && roleRank(role) > roleRank(to)) {
      losses.push(...ONE_STEP_LOSSES[role]);
    }
  }
  return losses;
}

/** The sentences the "Change role" dialog lists, without features that have not shipped yet. */
export function lostCapabilityTexts(from: Role, to: Role): readonly string[] {
  return capabilityLosses(from, to)
    .filter((loss) => loss.shownFrom === undefined)
    .map((loss) => loss.text);
}
