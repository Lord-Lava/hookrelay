'use client';

import { useRef } from 'react';

import { button, classes } from '#components/Button/Button.tsx';
import { isRole, ROLE_LABELS } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';

import styles from './RoleSelect.module.css';

export interface RoleSelectProps {
  readonly id: string;
  /** "Role of Chen Wu" or "Your role" (visually hidden; the column header names it for sight). */
  readonly label: string;
  readonly current: Role;
  /** The roles of the rank rule; nothing else is offered (display only: the backend decides). */
  readonly options: readonly Role[];
  readonly disabled: boolean;
  readonly onSave: (role: Role) => void;
}

/**
 * A member's role control (docs/design/dashboard.md E.6): a native select and "Save". It needs
 * JavaScript, because a lower role is confirmed first (D-UI6); the Server Action validates the
 * role again, and the backend refuses a role the rank rule does not allow (its 403 is shown).
 */
export function RoleSelect({ id, label, current, options, disabled, onSave }: RoleSelectProps) {
  const select = useRef<HTMLSelectElement>(null);
  return (
    <span className={styles['roleSelect']}>
      <label htmlFor={id} className="visuallyHidden">
        {label}
      </label>
      <select id={id} ref={select} defaultValue={current} className={styles['select']} disabled={disabled}>
        {options.map((role) => (
          <option key={role} value={role}>
            {ROLE_LABELS[role]}
          </option>
        ))}
      </select>
      <button
        type="button"
        className={classes(button.secondary, button.compact)}
        disabled={disabled}
        onClick={() => {
          const value = select.current?.value;
          if (isRole(value)) {
            onSave(value);
          }
        }}
      >
        Save<span className="visuallyHidden"> ({label})</span>
      </button>
    </span>
  );
}
