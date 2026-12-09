/**
 * What a Server Action returns to the form that called it (docs/design/dashboard.md sections D.9
 * and D.17): a status message, field errors keyed by the form field's name, and the submitted
 * values, so a form that failed keeps them. Plain data only: nothing here may hold a token, and a
 * one-time value (the invitation link) travels in its own result type.
 */
export interface FormState {
  readonly status: 'idle' | 'error' | 'success';
  /** The status line after success, or the error summary's sentence when no field is to blame. */
  readonly message?: string;
  readonly fieldErrors?: Readonly<Record<string, string>>;
  readonly values?: Readonly<Record<string, string>>;
}

export const IDLE_FORM: FormState = { status: 'idle' };

/** The invitation form's result: on success, the accept link, shown once (design E.7 and D.12). */
export interface InvitationFormState extends FormState {
  readonly created?: {
    readonly acceptUrl: string;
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
