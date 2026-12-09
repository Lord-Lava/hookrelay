'use client';

import { useRef, useState } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { CellSecondary, DataTable } from '#components/DataTable/DataTable.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { RevokeButton } from '#components/RevokeButton/RevokeButton.tsx';
import { StatusBadge } from '#components/StatusBadge/StatusBadge.tsx';
import type { FormState } from '#lib/form-state.ts';
import { apiKeyStatusLabel } from '#lib/labels.ts';

import styles from './ApiKeyTable.module.css';

/** A key's row as the page shows it: metadata only, the public prefix and never the secret. */
export interface ApiKeyRow {
  readonly id: string;
  readonly name: string;
  readonly keyPrefix: string;
  readonly createdAt: string;
  /** Null for a key an operator created ("Operator"); an email of null is a deleted account. */
  readonly createdBy: { readonly email: string | null } | null;
  readonly lastUsedAt: string | null;
  readonly revokedAt: string | null;
  /** Null when an operator or the organization's deactivation revoked it ("by" is left out). */
  readonly revokedBy: { readonly email: string | null } | null;
}

export interface ApiKeyTableProps {
  readonly rows: readonly ApiKeyRow[];
  /** Whether the role may revoke (API_KEY_MANAGE; display only, the backend decides). */
  readonly canRevoke: boolean;
  readonly revoke: (formData: FormData) => Promise<FormState>;
}

function userText(user: { readonly email: string | null }): string {
  return user.email ?? 'a deleted user';
}

/**
 * The API keys of design E.12: name, the key's public prefix (`hr_live_<prefix>_…`), who created it
 * and when, when it was last used (accurate to about a minute) and its status; revocation asks
 * first (D-UI6, the copy of section F.3) and its result appears in the status region above.
 */
export function ApiKeyTable({ rows, canRevoke, revoke }: ApiKeyTableProps) {
  const [status, setStatus] = useState<string | null>(null);
  const statusRef = useRef<HTMLDivElement>(null);

  return (
    <>
      <div ref={statusRef} tabIndex={-1} role="status" className={styles['status']}>
        {status === null ? null : (
          <Banner tone="success">
            <p>{status}</p>
          </Banner>
        )}
      </div>
      <DataTable
        id="api-keys-caption"
        caption="API keys"
        captionHidden
        columns={['Name', 'Key', 'Created by', 'Last used', 'Status', 'Actions']}
        hiddenColumns={['Actions']}
        className={styles['table']}
      >
        {rows.map((row) => (
          <tr key={row.id}>
            <th scope="row" className={styles['name']}>
              {row.name}
            </th>
            <td>
              <code className={styles['prefix']}>hr_live_{row.keyPrefix}_…</code>
            </td>
            <td>
              {row.createdBy === null ? 'Operator' : (row.createdBy.email ?? 'Deleted user')}
              <CellSecondary>
                <RelativeTime dateTime={row.createdAt} />
              </CellSecondary>
            </td>
            <td>{row.lastUsedAt === null ? 'Never' : <RelativeTime dateTime={row.lastUsedAt} />}</td>
            <td>
              <StatusBadge status={apiKeyStatusLabel(row.revokedAt !== null)} />
              {row.revokedAt === null ? null : (
                <CellSecondary>
                  Revoked <RelativeTime dateTime={row.revokedAt} />
                  {row.revokedBy === null ? null : ` by ${userText(row.revokedBy)}`}
                </CellSecondary>
              )}
            </td>
            <td>
              {canRevoke && row.revokedAt === null ? (
                <RevokeButton
                  resourceName={row.name}
                  title={`Revoke API key "${row.name}"?`}
                  effect="Requests that use this key are refused from the next request on. This cannot be undone; create a new key if a service still needs access."
                  confirmLabel="Revoke key"
                  pendingLabel="Revoking…"
                  revoke={() => {
                    const data = new FormData();
                    data.set('apiKeyId', row.id);
                    return revoke(data);
                  }}
                  onRevoked={() => {
                    setStatus(`API key "${row.name}" revoked.`);
                    requestAnimationFrame(() => statusRef.current?.focus());
                  }}
                />
              ) : null}
            </td>
          </tr>
        ))}
      </DataTable>
    </>
  );
}
