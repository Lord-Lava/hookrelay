'use client';

import { useFormStatus } from 'react-dom';

import { button } from '#components/Button/Button.tsx';
import { TextField } from '#components/Field/Field.tsx';
import { CONFIRMATION_FIELD, CONFIRMATION_MAX_LENGTH } from '#lib/typed-confirmation.ts';

import styles from './TypedConfirmation.module.css';

export interface TypedConfirmationProps {
  readonly id: string;
  /** "Type delete my account to confirm" / "Type the organization name, <name>, to confirm" (design F.3). */
  readonly label: string;
  readonly submitLabel: string;
  /** The button's label while the action runs ("Deleting…"). */
  readonly pendingLabel: string;
  readonly error?: string | undefined;
  /** What the user typed before a refused submission (kept, design D.9). */
  readonly defaultValue?: string | undefined;
}

/**
 * The typed confirmation of docs/design/dashboard.md D.11 (step F.7), inside its form: a text field
 * labelled with the exact text to type (`autocomplete="off"`, no spelling check) and the danger
 * button, which stays enabled; a mismatch is the Server Action's field error ("Type the text
 * exactly as shown."), and the backend checks again. Used for account deletion and organization
 * deactivation only.
 */
export function TypedConfirmation({ id, label, submitLabel, pendingLabel, error, defaultValue }: TypedConfirmationProps) {
  const { pending } = useFormStatus();
  return (
    <div className={styles['confirmation']}>
      <TextField
        id={id}
        name={CONFIRMATION_FIELD}
        label={label}
        error={error}
        defaultValue={defaultValue}
        maxLength={CONFIRMATION_MAX_LENGTH}
        autoComplete="off"
        spellCheck={false}
      />
      <button type="submit" className={button.danger} disabled={pending}>
        {pending ? pendingLabel : submitLabel}
      </button>
    </div>
  );
}
