import type { FormState, InvitationFormState } from '#lib/form-state.ts';
import type { Role } from '#lib/roles.ts';

/**
 * What a confirmed action of the invitations table sends and shows (design E.7, docs/EMAIL_PLAN.md
 * section 10.2), without React: Revoke sends the invitation's ID to the revocation action; Resend
 * repeats the creation with the row's address and role, which replaces the open invitation. The
 * actions are parameters, so the unit tests can record what each one receives.
 */

export type RowActionKind = 'revoke' | 'resend';

/** The row fields an action reads. */
export interface RowActionTarget {
  readonly id: string;
  readonly email: string;
  readonly role: Role;
}

export interface RowActions {
  readonly revoke: (formData: FormData) => Promise<FormState>;
  /** The creation action: a new invitation to the row's address and role replaces the open one. */
  readonly resend: (formData: FormData) => Promise<InvitationFormState>;
}

/** The dialog's error, or the status message to show once the dialog has closed. */
export type RowActionOutcome = { readonly kind: 'error'; readonly message: string } | { readonly kind: 'done'; readonly status: string };

/** Runs the action the dialog confirmed for `target` and words its outcome (copy of design section F.3). */
export async function runRowAction(kind: RowActionKind, target: RowActionTarget, actions: RowActions): Promise<RowActionOutcome> {
  const data = new FormData();
  if (kind === 'revoke') {
    data.set('invitationId', target.id);
  } else {
    data.set('email', target.email);
    data.set('role', target.role);
  }
  const result = kind === 'revoke' ? await actions.revoke(data) : await actions.resend(data);
  if (result.status === 'error') {
    return { kind: 'error', message: result.message ?? (kind === 'revoke' ? 'The invitation was not revoked.' : 'The invitation was not sent again.') };
  }
  return {
    kind: 'done',
    status: kind === 'revoke' ? `Invitation for ${target.email} revoked.` : `Invitation sent to ${target.email} again. The earlier link no longer works.`,
  };
}
