import type { FormState } from '#lib/form-state.ts';

/**
 * The results of the two typed confirmations of step F.7 (docs/design/dashboard.md D.11, E.5 and
 * E.20). Plain data for the client: never a token, the ID token included.
 */

/** An organization that blocks the account's deletion: the caller is its only owner. */
export interface SoleOwnedOrganization {
  readonly id: string;
  /** From the caller's memberships; null when none matches the ID (design E.20: "An organization you own"). */
  readonly name: string | null;
}

/** The account deletion form's result; a deletion the backend accepted redirects instead. */
export interface AccountDeletionState extends FormState {
  /** 409 `last-owner`: the organizations that need another owner first; the session stays. */
  readonly soleOwnerOf?: readonly SoleOwnedOrganization[];
}

/** The deactivation form's result: on success, what was revoked (design E.5). */
export interface DeactivationState extends FormState {
  readonly deactivated?: {
    readonly organizationName: string;
    readonly revokedApiKeys: number;
    readonly revokedInvitations: number;
  };
}

/** "1 API key" / "3 API keys" (design F.4: singular and plural forms, no "(s)"). */
export function countOf(count: number, singular: string, plural: string): string {
  return `${new Intl.NumberFormat('en-IN').format(count)} ${count === 1 ? singular : plural}`;
}

/** The sentence after a deactivation (design E.5). */
export function deactivationSentence(result: NonNullable<DeactivationState['deactivated']>): string {
  const keys = countOf(result.revokedApiKeys, 'API key', 'API keys');
  const invitations = countOf(result.revokedInvitations, 'invitation', 'invitations');
  return `${result.organizationName} is deactivated. ${keys} and ${invitations} were revoked. Deliveries already queued still complete.`;
}

/**
 * The end-session `state` of an account deletion whose answer did not arrive in time: Keycloak
 * returns it to `/signed-out`, which then says the deletion may still be completing (F.7 O).
 */
export const DELETION_UNCONFIRMED_STATE = 'deletion-unconfirmed';
