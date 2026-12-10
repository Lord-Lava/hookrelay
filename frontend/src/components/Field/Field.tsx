import type { ReactNode } from 'react';

import styles from './Field.module.css';

interface FieldFrameProps {
  readonly id: string;
  readonly label: ReactNode;
  readonly hint?: string | undefined;
  readonly error?: string | undefined;
  readonly children: ReactNode;
}

/** The IDs a control names in `aria-describedby`: its hint and its error, when present. */
export function describedBy(id: string, hint: string | undefined, error: string | undefined): string | undefined {
  const ids = [hint === undefined ? null : `${id}-hint`, error === undefined ? null : `${id}-error`].filter(
    (value): value is string => value !== null,
  );
  return ids.length === 0 ? undefined : ids.join(' ');
}

function FieldFrame({ id, label, hint, error, children }: FieldFrameProps) {
  return (
    <div className={styles['field']}>
      <label htmlFor={id} className={styles['label']}>
        {label}
      </label>
      {hint === undefined ? null : (
        <p id={`${id}-hint`} className={styles['hint']}>
          {hint}
        </p>
      )}
      {children}
      {error === undefined ? null : (
        <p id={`${id}-error`} className={styles['error']}>
          <span className="visuallyHidden">Error: </span>
          {error}
        </p>
      )}
    </div>
  );
}

export interface TextFieldProps {
  readonly id: string;
  readonly name: string;
  /** Text, or text with a set-apart value (the typed confirmation's organization name, F.7). */
  readonly label: ReactNode;
  readonly hint?: string;
  readonly error?: string | undefined;
  readonly type?: 'text' | 'email';
  readonly defaultValue?: string | undefined;
  readonly required?: boolean;
  readonly maxLength?: number;
  readonly autoComplete?: string;
  /** False for text that is not prose (a typed confirmation, F.7); email fields are never checked. */
  readonly spellCheck?: boolean;
  /** "none" and "off" for text that must be typed exactly (F.7 UI review U2): phone keyboards neither capitalise nor correct it. */
  readonly autoCapitalize?: 'none';
  readonly autoCorrect?: 'off';
}

/** A text or email field with its label, hint and error wired through `aria-describedby`. */
export function TextField({ id, name, label, hint, error, type = 'text', defaultValue, required = false, maxLength, autoComplete, spellCheck, autoCapitalize, autoCorrect }: TextFieldProps) {
  return (
    <FieldFrame id={id} label={label} hint={hint} error={error}>
      <input
        id={id}
        name={name}
        type={type}
        className={styles['control']}
        defaultValue={defaultValue}
        required={required}
        maxLength={maxLength}
        autoComplete={autoComplete}
        spellCheck={type === 'email' ? false : spellCheck}
        autoCapitalize={autoCapitalize}
        autoCorrect={autoCorrect}
        aria-describedby={describedBy(id, hint, error)}
        aria-invalid={error === undefined ? undefined : true}
      />
    </FieldFrame>
  );
}

export interface SelectFieldProps {
  readonly id: string;
  readonly name: string;
  readonly label: string;
  readonly hint?: string;
  readonly error?: string | undefined;
  readonly options: readonly { readonly value: string; readonly label: string }[];
  readonly defaultValue?: string | undefined;
  readonly required?: boolean;
}

/**
 * A native `select` with its label, hint and error. React applies a select's `defaultValue` only
 * when it mounts, and React resets a form after its action, which returns the select to that first
 * value: the select is keyed by its default, so a failed submission's value (a new default) mounts
 * a select that keeps it through the reset.
 */
export function SelectField({ id, name, label, hint, error, options, defaultValue, required = false }: SelectFieldProps) {
  return (
    <FieldFrame id={id} label={label} hint={hint} error={error}>
      <select
        key={defaultValue ?? ''}
        id={id}
        name={name}
        className={styles['control']}
        defaultValue={defaultValue}
        required={required}
        aria-describedby={describedBy(id, hint, error)}
        aria-invalid={error === undefined ? undefined : true}
      >
        {options.map((option) => (
          <option key={option.value} value={option.value}>
            {option.label}
          </option>
        ))}
      </select>
    </FieldFrame>
  );
}

/** The class of a bare control (the role select of a member row). */
export const controlClass = styles['control'] ?? '';
