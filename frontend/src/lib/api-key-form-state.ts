import type { FormState } from '#lib/form-state.ts';

/**
 * The API key form's result (docs/design/dashboard.md E.12 and D.12): on success, the new key's
 * name and its secret, shown once. The secret lives only in this result and the form's component
 * state; the form never sends a previous result back to the server (the action takes the form
 * data only), so the secret travels in exactly one HTTP response.
 */
export interface ApiKeyFormState extends FormState {
  readonly created?: {
    readonly name: string;
    readonly secret: string;
  };
}
