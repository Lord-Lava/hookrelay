'use client';

import { useRef, useState, useTransition } from 'react';
import type { ReactNode } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button, classes } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import { DataTable } from '#components/DataTable/DataTable.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import type { FormState, InvitationFormState } from '#lib/form-state.ts';
import { invitationDeliveryLabel, invitationStatusLabel } from '#lib/labels.ts';
import type { InvitationDeliveryStatus } from '#lib/labels.ts';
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
  /** The state of the invitation's email (the contract's `InvitationDelivery.status`). */
  readonly delivery: InvitationDeliveryStatus;
  /** The rank rule on the invitation's role (display only). */
  readonly revocable: boolean;
  /** Whether the actor may replace it with a new invitation to the same role (display only). */
  readonly resendable: boolean;
}

export interface InvitationTableProps {
  readonly rows: readonly InvitationRow[];
  readonly revoke: (formData: FormData) => Promise<FormState>;
  /** The creation action: a new invitation to the row's address and role replaces the open one. */
  readonly resend: (formData: FormData) => Promise<InvitationFormState>;
  /**
   * Shown instead of the table when there is no open invitation (the first-use empty state). The
   * table renders it itself, so its status region, and a revocation's message in it, survive the
   * revocation of the last invitation.
   */
  readonly empty?: ReactNode;
}

/** What the confirm dialog asks about. */
interface Pending {
  readonly row: InvitationRow;
  readonly kind: 'revoke' | 'resend';
}

/**
 * The open invitations of design E.7 with the state of each one's email (docs/EMAIL_PLAN.md section
 * 10.2); revoking and resending ask first (D-UI6, copy of section F.3).
 */
export function InvitationTable({ rows, revoke, resend, empty }: InvitationTableProps) {
  const [status, setStatus] = useState<string | null>(null);
  const [target, setTarget] = useState<Pending | null>(null);
  const [error, setError] = useState<string | undefined>(undefined);
  const [busy, startTransition] = useTransition();
  const statusRef = useRef<HTMLDivElement>(null);
  const focusStatusOnClose = useRef(false);

  function confirm({ row, kind }: Pending): void {
    startTransition(async () => {
      const data = new FormData();
      if (kind === 'revoke') {
        data.set('invitationId', row.id);
      } else {
        data.set('email', row.email);
        data.set('role', row.role);
      }
      const result = kind === 'revoke' ? await revoke(data) : await resend(data);
      if (result.status === 'error') {
        setError(result.message ?? (kind === 'revoke' ? 'The invitation was not revoked.' : 'The invitation was not sent again.'));
        return;
      }
      focusStatusOnClose.current = true;
      setTarget(null);
      setStatus(kind === 'revoke' ? `Invitation for ${row.email} revoked.` : `Invitation sent to ${row.email} again. The earlier link no longer works.`);
    });
  }

  function ask(row: InvitationRow, kind: Pending['kind']): void {
    setError(undefined);
    setTarget({ row, kind });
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
          columns={['Email', 'Role', 'Status', 'Delivery', 'By', 'Expires', 'Actions']}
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
              <td>
                <StatusBadge status={invitationDeliveryLabel(row.delivery)} />
                {row.delivery === 'SENT' ? (
                  <span className="visuallyHidden">: accepted by the email provider; delivery to the inbox is not confirmed</span>
                ) : null}
              </td>
              <td>{row.createdByEmail ?? 'Deleted user'}</td>
              <td>
                <RelativeTime dateTime={row.expiresAt} past={false} />
              </td>
              <td>
                <div className={styles['actions']}>
                  {row.resendable ? (
                    <button type="button" className={classes(button.ghost, button.compact)} onClick={() => ask(row, 'resend')}>
                      Resend<span className="visuallyHidden"> the invitation to {row.email}</span>
                    </button>
                  ) : null}
                  {row.revocable ? (
                    <button type="button" className={classes(button.ghostDanger, button.compact)} onClick={() => ask(row, 'revoke')}>
                      Revoke<span className="visuallyHidden"> the invitation for {row.email}</span>
                    </button>
                  ) : null}
                </div>
              </td>
            </tr>
          ))}
        </DataTable>
      )}
      {rows.length === 0 ? null : (
        <p className={styles['note']}>
          Sent means the email provider accepted the invitation email; delivery to the inbox is not confirmed.
        </p>
      )}
      <ConfirmDialog
        open={target !== null}
        title={
          target === null
            ? ''
            : target.kind === 'revoke'
              ? `Revoke the invitation for ${target.row.email}?`
              : `Send a new link to ${target.row.email}?`
        }
        confirmLabel={target?.kind === 'resend' ? 'Send new link' : 'Revoke invitation'}
        pendingLabel={target?.kind === 'resend' ? 'Sending…' : 'Revoking…'}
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
        {target?.kind === 'resend' ? (
          <p>The earlier link stops working.</p>
        ) : (
          <p>The invitation link stops working at once. You can invite this address again later.</p>
        )}
      </ConfirmDialog>
    </>
  );
}
