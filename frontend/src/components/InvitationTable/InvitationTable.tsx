'use client';

import { useRef, useState, useTransition } from 'react';
import type { ReactNode } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button, classes } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import { DataTable } from '#components/DataTable/DataTable.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import type { FormState } from '#lib/form-state.ts';
import { invitationStatusLabel } from '#lib/labels.ts';
import { ROLE_LABELS } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';

import styles from './InvitationTable.module.css';

export interface InvitationRow {
  readonly id: string;
  readonly email: string;
  readonly role: Role;
  readonly status: string;
  readonly createdByEmail: string | null;
  readonly expiresAt: string;
  /** The rank rule on the invitation's role (display only). */
  readonly revocable: boolean;
}

export interface InvitationTableProps {
  readonly rows: readonly InvitationRow[];
  readonly revoke: (formData: FormData) => Promise<FormState>;
  /**
   * Shown instead of the table when there is no open invitation (the first-use empty state). The
   * table renders it itself, so its status region, and a revocation's message in it, survive the
   * revocation of the last invitation.
   */
  readonly empty?: ReactNode;
}

/** The open invitations of design E.7; revoking asks first (D-UI6, copy of section F.3). */
export function InvitationTable({ rows, revoke, empty }: InvitationTableProps) {
  const [status, setStatus] = useState<string | null>(null);
  const [target, setTarget] = useState<InvitationRow | null>(null);
  const [error, setError] = useState<string | undefined>(undefined);
  const [busy, startTransition] = useTransition();
  const statusRef = useRef<HTMLDivElement>(null);
  const focusStatusOnClose = useRef(false);

  function confirm(row: InvitationRow): void {
    startTransition(async () => {
      const data = new FormData();
      data.set('invitationId', row.id);
      const result = await revoke(data);
      if (result.status === 'error') {
        setError(result.message ?? 'The invitation was not revoked.');
        return;
      }
      focusStatusOnClose.current = true;
      setTarget(null);
      setStatus(`Invitation for ${row.email} revoked.`);
    });
  }

  return (
    <>
      <div ref={statusRef} tabIndex={-1} role="status" className={styles['status']}>
        {status === null ? null : (
          <Banner tone="success">
            <p>{status}</p>
          </Banner>
        )}
      </div>
      {rows.length === 0 && empty !== undefined ? (
        empty
      ) : (
        <DataTable
          id="invitations-caption"
          caption="Open invitations"
          columns={['Email', 'Role', 'Status', 'By', 'Expires', 'Actions']}
          hiddenColumns={['Actions']}
          className={styles['table']}
        >
          {rows.map((row) => (
            <tr key={row.id}>
              <th scope="row">{row.email}</th>
              <td>{ROLE_LABELS[row.role]}</td>
              <td>
                <StatusBadge status={invitationStatusLabel(row.status)} />
              </td>
              <td>{row.createdByEmail ?? 'Deleted user'}</td>
              <td>
                <RelativeTime dateTime={row.expiresAt} past={false} />
              </td>
              <td>
                {row.revocable ? (
                  <button
                    type="button"
                    className={classes(button.ghostDanger, button.compact)}
                    onClick={() => {
                      setError(undefined);
                      setTarget(row);
                    }}
                  >
                    Revoke<span className="visuallyHidden"> the invitation for {row.email}</span>
                  </button>
                ) : null}
              </td>
            </tr>
          ))}
        </DataTable>
      )}
      <ConfirmDialog
        open={target !== null}
        title={target === null ? '' : `Revoke the invitation for ${target.email}?`}
        confirmLabel="Revoke invitation"
        pendingLabel="Revoking…"
        pending={busy}
        error={error}
        onCancel={() => setTarget(null)}
        // The revoked row and its button are gone: focus goes to the status message once the dialog has closed.
        onClosed={() => {
          if (focusStatusOnClose.current) {
            focusStatusOnClose.current = false;
            statusRef.current?.focus();
          }
        }}
        onConfirm={() => {
          if (target !== null) {
            confirm(target);
          }
        }}
      >
        <p>The invitation link stops working at once. You can invite this address again later.</p>
      </ConfirmDialog>
    </>
  );
}
