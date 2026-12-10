'use client';

import { useRef, useState, useTransition } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button, classes } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import { CellSecondary, DataTable } from '#components/DataTable/DataTable.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { RoleSelect } from '#components/RoleSelect/RoleSelect.tsx';
import type { FormState } from '#lib/form-state.ts';
import { lostCapabilityTexts, ROLE_LABELS, roleRank } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';

import styles from './MemberTable.module.css';

export interface MemberRow {
  readonly userId: string;
  /** The display name, else the email, else "Deleted user". */
  readonly name: string;
  /** Shown under the name when it differs from it. */
  readonly email: string | null;
  readonly self: boolean;
  readonly role: Role;
  /** The roles the actor may set (rank and self rules); empty: the role is shown as text. */
  readonly roleOptions: readonly Role[];
  readonly removable: boolean;
  readonly joinedAt: string;
}

type MemberAction = (formData: FormData) => Promise<FormState>;

export interface MemberTableProps {
  readonly organizationName: string;
  readonly rows: readonly MemberRow[];
  readonly changeRole: MemberAction;
  readonly remove: MemberAction;
  readonly leave: () => Promise<FormState>;
}

type Pending =
  | { readonly kind: 'remove'; readonly row: MemberRow }
  | { readonly kind: 'leave'; readonly row: MemberRow }
  | { readonly kind: 'lower'; readonly row: MemberRow; readonly role: Role };

function form(entries: Record<string, string>): FormData {
  const data = new FormData();
  for (const [name, value] of Object.entries(entries)) {
    data.set(name, value);
  }
  return data;
}

/**
 * The members table of docs/design/dashboard.md E.6 with the confirmations of D-UI6 (section F.3):
 * a lower role, a removal and leaving each ask first, with Cancel focused; a higher role saves at
 * once. Results appear in the status region above the table (no toasts, section D.17). Controls
 * the actor's role cannot use are not rendered; the backend's 403 is still shown.
 */
export function MemberTable({ organizationName, rows, changeRole, remove, leave }: MemberTableProps) {
  const [status, setStatus] = useState<{ readonly tone: 'success' | 'danger'; readonly text: string } | null>(null);
  const [pendingChange, setPendingChange] = useState<Pending | null>(null);
  const [dialogError, setDialogError] = useState<string | undefined>(undefined);
  const [busy, startTransition] = useTransition();
  const statusRef = useRef<HTMLDivElement>(null);
  const focusStatusOnClose = useRef(false);

  /** A result without a dialog; `focus` moves focus to the message (an error, or the own role). */
  function announce(tone: 'success' | 'danger', text: string, focus: boolean): void {
    setStatus({ tone, text });
    if (focus) {
      requestAnimationFrame(() => statusRef.current?.focus());
    }
  }

  /**
   * A dialog's result: the message is set now, and focus moves to it only once the dialog has
   * closed (nothing outside a modal dialog can take focus while it is open).
   */
  function announceAfterDialog(text: string, focus: boolean): void {
    setStatus({ tone: 'success', text });
    focusStatusOnClose.current = focus;
  }

  function send(change: Pending): void {
    startTransition(async () => {
      const result =
        change.kind === 'remove'
          ? await remove(form({ userId: change.row.userId }))
          : change.kind === 'leave'
            ? await leave()
            : await changeRole(form({ userId: change.row.userId, role: change.role }));
      if (result.status === 'error') {
        setDialogError(result.message ?? 'The change was not saved.');
        return;
      }
      if (change.kind === 'remove') {
        announceAfterDialog(`${change.row.name} was removed.`, true);
      } else if (change.kind === 'lower') {
        announceAfterDialog(change.row.self ? `Your role is now ${ROLE_LABELS[change.role]}.` : `${change.row.name} is now ${ROLE_LABELS[change.role]}.`, change.row.self);
      }
      setPendingChange(null);
      setDialogError(undefined);
    });
  }

  function saveRole(row: MemberRow, role: Role): void {
    if (roleRank(role) < roleRank(row.role)) {
      setDialogError(undefined);
      setPendingChange({ kind: 'lower', row, role });
      return;
    }
    startTransition(async () => {
      const result = await changeRole(form({ userId: row.userId, role }));
      if (result.status === 'error') {
        announce('danger', result.message ?? 'The change was not saved.', true);
      } else {
        announce('success', `${row.name} is now ${ROLE_LABELS[role]}.`, false);
      }
    });
  }

  const dialog = pendingChange === null ? null : dialogCopy(pendingChange, organizationName);

  return (
    <>
      <div ref={statusRef} tabIndex={-1} role="status" className={styles['status']}>
        {status === null ? null : (
          <Banner tone={status.tone}>
            <p>{status.text}</p>
          </Banner>
        )}
      </div>
      <DataTable
        id="members-caption"
        caption="Members"
        captionHidden
        columns={['Member', 'Role', 'Joined', 'Actions']}
        hiddenColumns={['Actions']}
        className={styles['table']}
      >
        {rows.map((row) => (
          <tr key={row.userId}>
            <th scope="row">
              {row.name}
              {row.self ? ' (you)' : ''}
              {row.email === null || row.email === row.name ? null : <CellSecondary>{row.email}</CellSecondary>}
            </th>
            <td>
              {row.roleOptions.length === 0 ? (
                ROLE_LABELS[row.role]
              ) : (
                <RoleSelect
                  id={`role-${row.userId}`}
                  label={row.self ? 'Your role' : `Role of ${row.name}`}
                  current={row.role}
                  options={row.roleOptions}
                  disabled={busy}
                  onSave={(role) => saveRole(row, role)}
                />
              )}
            </td>
            <td>
              <RelativeTime dateTime={row.joinedAt} />
            </td>
            <td>
              {row.self ? (
                <button
                  type="button"
                  className={classes(button.ghostDanger, button.compact)}
                  onClick={() => {
                    setDialogError(undefined);
                    setPendingChange({ kind: 'leave', row });
                  }}
                >
                  Leave
                </button>
              ) : row.removable ? (
                <button
                  type="button"
                  className={classes(button.ghostDanger, button.compact)}
                  onClick={() => {
                    setDialogError(undefined);
                    setPendingChange({ kind: 'remove', row });
                  }}
                >
                  Remove<span className="visuallyHidden"> {row.name}</span>
                </button>
              ) : null}
            </td>
          </tr>
        ))}
      </DataTable>
      <ConfirmDialog
        open={dialog !== null}
        title={dialog?.title ?? ''}
        confirmLabel={dialog?.confirm ?? ''}
        pendingLabel={dialog?.pending ?? ''}
        pending={busy}
        error={dialogError}
        onCancel={() => setPendingChange(null)}
        onClosed={() => {
          if (focusStatusOnClose.current) {
            focusStatusOnClose.current = false;
            statusRef.current?.focus();
          }
        }}
        onConfirm={() => {
          if (pendingChange !== null) {
            send(pendingChange);
          }
        }}
      >
        {dialog?.body}
      </ConfirmDialog>
    </>
  );
}

/** The exact strings of docs/design/dashboard.md section F.3. */
function dialogCopy(change: Pending, organization: string) {
  if (change.kind === 'remove') {
    return {
      title: `Remove ${change.row.name} from ${organization}?`,
      body: <p>They lose access to {organization} at once. Open invitations they created are revoked too.</p>,
      confirm: 'Remove member',
      pending: 'Removing…',
    };
  }
  if (change.kind === 'leave') {
    return {
      title: `Leave ${organization}?`,
      body: (
        <p>
          You lose access to {organization} at once. To come back, an owner or admin must invite you again. Open invitations you
          created are revoked.
        </p>
      ),
      confirm: 'Leave organization',
      pending: 'Leaving…',
    };
  }
  const from = ROLE_LABELS[change.row.role];
  const to = ROLE_LABELS[change.role];
  const lost = lostCapabilityTexts(change.row.role, change.role);
  const list = (
    <ul>
      {lost.map((text) => (
        <li key={text}>{text}</li>
      ))}
    </ul>
  );
  if (change.row.self) {
    return {
      title: `Change your role to ${to}?`,
      body: (
        <>
          <p>
            You change from {from} to {to} and will no longer be able to:
          </p>
          {list}
          <p>You cannot raise your own role again; another owner or admin must do it.</p>
        </>
      ),
      confirm: 'Change my role',
      pending: 'Changing…',
    };
  }
  return {
    title: `Change ${change.row.name}'s role to ${to}?`,
    body: (
      <>
        <p>
          {change.row.name} changes from {from} to {to} and will no longer be able to:
        </p>
        {list}
      </>
    ),
    confirm: 'Change role',
    pending: 'Changing…',
  };
}
