/**
 * What a Server Action returns to the form that called it (docs/design/dashboard.md sections D.9
 * and D.17): a status message, field errors keyed by the form field's name, and the submitted
 * values, so a form that failed keeps them. Plain data only: nothing here may hold a token.
 */
export interface FormState {
  readonly status: 'idle' | 'error' | 'success';
  /** The status line after success, or the error summary's sentence when no field is to blame. */
  readonly message?: string;
  readonly fieldErrors?: Readonly<Record<string, string>>;
  readonly values?: Readonly<Record<string, string>>;
}

export const IDLE_FORM: FormState = { status: 'idle' };

/**
 * The invitation form's result: on success, the invited address, the role and the expiry for the
 * confirmation banner (design E.7). It holds no link: the backend emails it (docs/EMAIL_PLAN.md E3).
 */
export interface InvitationFormState extends FormState {
  readonly created?: {
    readonly email: string;
    readonly roleLabel: string;
    readonly expiresAt: string;
  };
}

/** The outcome of accepting an invitation (FRONTEND_PLAN F.4 H.3, design E.8); success redirects. */
export type AcceptOutcome =
  | { readonly kind: 'idle' | 'signed-out' | 'no-token' | 'invalid' | 'email-mismatch' | 'already-member' | 'email-not-verified' | 'limit' }
  | { readonly kind: 'rate-limited'; readonly retryAfterSeconds: number }
  | { readonly kind: 'error'; readonly requestId: string };
